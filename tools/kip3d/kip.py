"""Furry 3D Kip, built procedurally in Blender (bpy). Run with the bpy venv python.

python kip.py still  --view front|three|close --pose idle|wave --out file.png [--res 900] [--spp 128]
python kip.py anim   --outdir dir [--res 540] [--spp 48] [--start 0] [--end N]
"""
import bpy, math, sys, os, argparse
from mathutils import Vector, Matrix, Euler

TAU = math.tau
def cl(v, a, b): return max(a, min(b, v))
def lerp(a, b, k): return a + (b - a) * k
def ease(k): return 2*k*k if k < .5 else 1 - ((-2*k+2)**2)/2
def eo(k): return 1 - (1-k)**3
def seg(t, a, b): return cl((t-a)/(b-a), 0, 1)
def hexlin(h, a=1.0):
    h = h.lstrip('#'); c = [int(h[i:i+2], 16)/255 for i in (0, 2, 4)]
    f = lambda u: u/12.92 if u <= 0.04045 else ((u+0.055)/1.055)**2.4
    return (*[f(u) for u in c], a)

K, KD, KL, INK = '#ffb23f', '#e48a1f', '#ffd27d', '#1d1b19'
BELLY = '#ffe0a3'
CHEEK = '#ff7a6b'
GLOW = '#5fd3c6'
U = 1/40.0  # one canvas unit of the 2D rig in metres

# body ellipsoid (canvas: centre (0,-40), rx 40, ry 38)
BC = Vector((0, 0, 1.0)); BR = Vector((1.0, 0.86, 0.95))

def surf(x, z, inset=0.0):
    """Point on the front of the body ellipsoid at (x,z) and its normal."""
    q = (x/BR.x)**2 + ((z-BC.z)/BR.z)**2
    y = -BR.y*math.sqrt(max(0.0, 1-q))
    p = Vector((x, y, z))
    n = Vector((x/BR.x**2, y/BR.y**2, (z-BC.z)/BR.z**2)).normalized()
    return p - n*inset, n

# ---------------------------------------------------------------- materials
def node_tree(mat):
    mat.use_nodes = True
    nt = mat.node_tree
    for n in list(nt.nodes): nt.nodes.remove(n)
    return nt, nt.nodes, nt.links

def math_node(nodes, links, op, a, b=None, clamp=False):
    m = nodes.new('ShaderNodeMath'); m.operation = op; m.use_clamp = clamp
    for i, v in enumerate((a, b)):
        if v is None: continue
        if isinstance(v, (int, float)): m.inputs[i].default_value = v
        else: links.new(v, m.inputs[i])
    return m.outputs[0]

def mix_col(nodes, links, fac, c1, c2):
    m = nodes.new('ShaderNodeMix'); m.data_type = 'RGBA'; m.blend_type = 'MIX'
    if isinstance(fac, (int, float)): m.inputs['Factor'].default_value = fac
    else: links.new(fac, m.inputs['Factor'])
    for sock, c in ((m.inputs[6], c1), (m.inputs[7], c2)):
        if isinstance(c, tuple): sock.default_value = c
        else: links.new(c, sock)
    return m.outputs[2]

def kip_colour(nodes, links):
    """Body colour field in object space: marigold with a light top, cream belly, pink cheeks."""
    tc = nodes.new('ShaderNodeTexCoord')
    sep = nodes.new('ShaderNodeSeparateXYZ'); links.new(tc.outputs['Object'], sep.inputs[0])
    x, y, z = sep.outputs[0], sep.outputs[1], sep.outputs[2]
    # vertical gradient KD (bottom) -> K -> KL (top-left highlight)
    gz = math_node(nodes, links, 'MULTIPLY_ADD', z, 0.55)  # z*.55 + b
    gz.node.inputs[2].default_value = -0.05
    gz = math_node(nodes, links, 'ADD', gz, math_node(nodes, links, 'MULTIPLY', x, -0.12), clamp=True)
    base = mix_col(nodes, links, math_node(nodes, links, 'MINIMUM', math_node(nodes, links, 'MULTIPLY', gz, 2.0), 1.0),
                   hexlin(KD), hexlin(K))
    hi = math_node(nodes, links, 'SUBTRACT', gz, 0.75, clamp=False)
    hi = math_node(nodes, links, 'MULTIPLY', hi, 2.2, clamp=True)
    base = mix_col(nodes, links, math_node(nodes, links, 'MULTIPLY', hi, 0.6), base, hexlin(KL))
    # belly: ellipse in x/z, front only
    ex = math_node(nodes, links, 'DIVIDE', x, 0.56)
    ez = math_node(nodes, links, 'DIVIDE', math_node(nodes, links, 'SUBTRACT', z, 0.60), 0.40)
    f = math_node(nodes, links, 'ADD', math_node(nodes, links, 'POWER', ex, 2.0), math_node(nodes, links, 'POWER', ez, 2.0))
    bm = math_node(nodes, links, 'SUBTRACT', 1.0, f)
    bm = math_node(nodes, links, 'MULTIPLY', bm, 3.0, clamp=True)
    front = math_node(nodes, links, 'MULTIPLY', math_node(nodes, links, 'SUBTRACT', -0.15, y), 4.0, clamp=True)
    bm = math_node(nodes, links, 'MULTIPLY', bm, front)
    col = mix_col(nodes, links, math_node(nodes, links, 'MULTIPLY', bm, 0.78), base, hexlin(BELLY))
    # cheeks: soft spots at |x|=.6, z=1.02, front
    ax = math_node(nodes, links, 'ABSOLUTE', x)
    dx = math_node(nodes, links, 'SUBTRACT', ax, 0.62)
    dz = math_node(nodes, links, 'SUBTRACT', z, 1.0)
    d = math_node(nodes, links, 'ADD', math_node(nodes, links, 'POWER', math_node(nodes, links, 'DIVIDE', dx, 0.21), 2.0),
                  math_node(nodes, links, 'POWER', math_node(nodes, links, 'DIVIDE', dz, 0.145), 2.0))
    cm = math_node(nodes, links, 'MULTIPLY', math_node(nodes, links, 'SUBTRACT', 1.0, d), 1.6, clamp=True)
    cm = math_node(nodes, links, 'MULTIPLY', cm, front)
    col = mix_col(nodes, links, math_node(nodes, links, 'MULTIPLY', cm, 0.88), col, hexlin(CHEEK))
    return col

def fur_material(name, solid=None):
    mat = bpy.data.materials.new(name)
    nt, nodes, links = node_tree(mat)
    out = nodes.new('ShaderNodeOutputMaterial')
    col = kip_colour(nodes, links) if solid is None else None
    if col is None:
        rgb = nodes.new('ShaderNodeRGB'); rgb.outputs[0].default_value = hexlin(solid); col = rgb.outputs[0]
    hi = nodes.new('ShaderNodeHairInfo')
    # darker roots, lighter tips for depth
    shade = nodes.new('ShaderNodeMapRange'); links.new(hi.outputs['Intercept'], shade.inputs[0])
    shade.inputs[3].default_value = 0.55; shade.inputs[4].default_value = 1.08
    mul = nodes.new('ShaderNodeMix'); mul.data_type = 'RGBA'; mul.blend_type = 'MULTIPLY'
    mul.inputs['Factor'].default_value = 1.0
    links.new(col, mul.inputs[6])
    cr = nodes.new('ShaderNodeCombineColor')
    for i in range(3): links.new(shade.outputs[0], cr.inputs[i])
    links.new(cr.outputs[0], mul.inputs[7])
    # per-strand random brightness
    rnd = nodes.new('ShaderNodeMapRange'); links.new(hi.outputs['Random'], rnd.inputs[0])
    rnd.inputs[3].default_value = 0.88; rnd.inputs[4].default_value = 1.06
    mul2 = nodes.new('ShaderNodeMix'); mul2.data_type = 'RGBA'; mul2.blend_type = 'MULTIPLY'
    mul2.inputs['Factor'].default_value = 1.0
    links.new(mul.outputs[2], mul2.inputs[6])
    cr2 = nodes.new('ShaderNodeCombineColor')
    for i in range(3): links.new(rnd.outputs[0], cr2.inputs[i])
    links.new(cr2.outputs[0], mul2.inputs[7])
    hsv = nodes.new('ShaderNodeHueSaturation'); hsv.inputs['Saturation'].default_value = 1.3
    hsv.inputs['Value'].default_value = 1.15
    links.new(mul2.outputs[2], hsv.inputs['Color'])
    fcol = hsv.outputs[0]
    hair = nodes.new('ShaderNodeBsdfHairPrincipled')
    hair.parametrization = 'COLOR'
    links.new(fcol, hair.inputs['Color'])
    hair.inputs['Roughness'].default_value = 0.42
    hair.inputs['Radial Roughness'].default_value = 0.75
    hair.inputs['Coat'].default_value = 0.35
    # blend a little diffuse so short fur reads soft and saturated
    dif = nodes.new('ShaderNodeBsdfDiffuse'); links.new(fcol, dif.inputs['Color'])
    mix = nodes.new('ShaderNodeMixShader'); mix.inputs[0].default_value = 0.5
    links.new(hair.outputs[0], mix.inputs[1]); links.new(dif.outputs[0], mix.inputs[2])
    links.new(mix.outputs[0], out.inputs['Surface'])
    return mat

def skin_material(name, solid=None, sheen=0.6, sss=0.08, tint=KL, dark=0.42):
    mat = bpy.data.materials.new(name)
    nt, nodes, links = node_tree(mat)
    out = nodes.new('ShaderNodeOutputMaterial')
    bsdf = nodes.new('ShaderNodeBsdfPrincipled')
    if solid is None:
        c = kip_colour(nodes, links)
        links.new(mix_col(nodes, links, dark, (0, 0, 0, 1), c), bsdf.inputs['Base Color'])
    else:
        bsdf.inputs['Base Color'].default_value = hexlin(solid)
    bsdf.inputs['Roughness'].default_value = 0.85
    bsdf.inputs['Sheen Weight'].default_value = sheen
    bsdf.inputs['Sheen Roughness'].default_value = 0.4
    bsdf.inputs['Sheen Tint'].default_value = hexlin(tint)
    bsdf.inputs['Subsurface Weight'].default_value = sss
    links.new(bsdf.outputs[0], out.inputs['Surface'])
    return mat

def gloss_material(name, colour, rough=0.08, coat=1.0, emit=None, strength=0.0):
    mat = bpy.data.materials.new(name)
    nt, nodes, links = node_tree(mat)
    out = nodes.new('ShaderNodeOutputMaterial')
    bsdf = nodes.new('ShaderNodeBsdfPrincipled')
    bsdf.inputs['Base Color'].default_value = hexlin(colour)
    bsdf.inputs['Roughness'].default_value = rough
    bsdf.inputs['Coat Weight'].default_value = coat
    if emit:
        bsdf.inputs['Emission Color'].default_value = hexlin(emit)
        bsdf.inputs['Emission Strength'].default_value = strength
    links.new(bsdf.outputs[0], out.inputs['Surface'])
    return mat

def emit_material(name, colour, strength):
    mat = bpy.data.materials.new(name)
    nt, nodes, links = node_tree(mat)
    out = nodes.new('ShaderNodeOutputMaterial')
    em = nodes.new('ShaderNodeEmission'); em.inputs[0].default_value = hexlin(colour); em.inputs[1].default_value = strength
    links.new(em.outputs[0], out.inputs['Surface'])
    return mat

# ---------------------------------------------------------------- helpers
def empty(name, parent=None, loc=(0, 0, 0)):
    o = bpy.data.objects.new(name, None); bpy.context.scene.collection.objects.link(o)
    o.parent = parent; o.location = loc
    return o

def uvsphere(name, loc, radii, mat, parent=None, seg=64, rings=32, smooth=True):
    bpy.ops.mesh.primitive_uv_sphere_add(segments=seg, ring_count=rings, radius=1, location=(0, 0, 0))
    o = bpy.context.active_object; o.name = name
    o.data.transform(Matrix.Diagonal((*radii, 1)))
    if smooth:
        for p in o.data.polygons: p.use_smooth = True
    o.data.materials.append(mat)
    o.parent = parent; o.location = loc
    return o

def curve_obj(name, mat, depth, parent=None, res=6):
    cu = bpy.data.curves.new(name, 'CURVE'); cu.dimensions = '3D'
    cu.bevel_depth = depth; cu.bevel_resolution = res; cu.use_fill_caps = True
    cu.resolution_u = 16
    o = bpy.data.objects.new(name, cu); bpy.context.scene.collection.objects.link(o)
    o.data.materials.append(mat); o.parent = parent
    return o

def set_bezier(o, pts, taper=None):
    cu = o.data
    if not cu.splines:
        sp = cu.splines.new('BEZIER'); sp.bezier_points.add(len(pts)-1)
    sp = cu.splines[0]
    P = [Vector(p) for p in pts]
    n = len(P)
    for i, bp in enumerate(sp.bezier_points):
        bp.handle_left_type = bp.handle_right_type = 'FREE'
        prv = P[i-1] if i > 0 else P[i] - (P[i+1]-P[i])
        nxt = P[i+1] if i < n-1 else P[i] + (P[i]-P[i-1])
        tan = (nxt - prv) * 0.5
        dl = ((P[i]-P[i-1]).length if i > 0 else (P[i+1]-P[i]).length) / 3
        dr = ((P[i+1]-P[i]).length if i < n-1 else (P[i]-P[i-1]).length) / 3
        t = tan.normalized() if tan.length > 1e-6 else Vector((0, 0, 1))
        bp.co = P[i]; bp.handle_left = P[i] - t*dl; bp.handle_right = P[i] + t*dr
        bp.radius = taper[i] if taper else 1.0

LITE = False

def add_fur(obj, name, mat_slot, count, length, children, radius, clump=0.25, rough=0.02, droop=0.3,
            vg_density=None, vg_length=None, seed=1, kink=0.0):
    if LITE:
        children = max(3, children//6); radius *= 2.2
    mod = obj.modifiers.new(name, 'PARTICLE_SYSTEM')
    ps = mod.particle_system; s = ps.settings; s.name = name
    s.type = 'HAIR'; s.use_advanced_hair = True
    s.count = count; s.hair_length = length
    s.emit_from = 'FACE'; s.distribution = 'RAND'; s.use_even_distribution = True
    s.normal_factor = 1.0; s.object_align_factor = (0, 0, -droop); s.factor_random = 0.08
    s.hair_step = 5; s.display_step = 3; s.render_step = 4
    s.child_type = 'INTERPOLATED'; s.child_percent = 2; s.rendered_child_count = children
    s.child_radius = 0.2; s.child_roundness = 0.6
    s.clump_factor = clump; s.clump_shape = -0.2
    s.roughness_1 = rough; s.roughness_1_size = 0.2
    s.roughness_2 = rough * 1.5; s.roughness_2_size = 0.5; s.roughness_2_threshold = 0.3
    s.roughness_endpoint = rough * 0.8; s.roughness_end_shape = 1.2
    s.length_random = 0.25
    if kink:
        s.kink = 'CURL'; s.kink_amplitude = kink; s.kink_frequency = 1.5
    s.root_radius = 1.0; s.tip_radius = 0.0; s.radius_scale = radius; s.use_close_tip = True
    s.material_slot = mat_slot
    s.hair_length = length
    s.object_align_factor = (0, 0, -droop*s.normal_factor)
    s.factor_random = 0.15*s.normal_factor
    ps.seed = seed
    if vg_density: ps.vertex_group_density = vg_density
    if vg_length: ps.vertex_group_length = vg_length
    return ps

def ik(S, T, L1, L2, pole):
    """Two-bone IK; noodle arms stretch when the target is out of reach."""
    d = (T-S).length
    if d > (L1+L2)*0.98:
        k = d/((L1+L2)*0.98); L1 *= k; L2 *= k
    d = max(d, abs(L1-L2)+1e-3)
    dirv = (T-S).normalized()
    a = (L1*L1 - L2*L2 + d*d)/(2*d); hgt = math.sqrt(max(0.0, L1*L1 - a*a))
    pp = pole - dirv*pole.dot(dirv)
    pp = pp.normalized() if pp.length > 1e-6 else Vector((0, 0, -1))
    return S + dirv*a + pp*hgt, T

# ---------------------------------------------------------------- scene
class Kip:
    def __init__(self):
        bpy.ops.wm.read_factory_settings(use_empty=True)
        sc = bpy.context.scene
        self.sc = sc
        self.build_materials()
        self.build_rig()
        self.build_body()
        self.build_face()
        self.build_limbs()
        self.build_antenna()
        self.build_glasses()
        self.build_laptop()
        self.build_sign()
        self.build_props()
        self.build_cable()
        self.build_world()

    def build_materials(self):
        self.m_skin = skin_material('KipSkin')
        self.m_fur = fur_material('KipFur')
        self.m_foot = skin_material('KipFootSkin', solid=KD)
        self.m_footfur = fur_material('KipFootFur', solid=KD)
        self.m_arm = skin_material('KipArm', solid=KD, sheen=0.25, sss=0.0, tint=K)
        self.m_armfur = fur_material('KipArmFur', solid=K)
        self.m_hand = skin_material('KipHandSkin', solid=KL)
        self.m_handfur = fur_material('KipHandFur', solid=KL)
        self.m_ink = gloss_material('Ink', INK, rough=0.06, coat=1.0)
        self.m_mouth = gloss_material('Mouth', '#5a1d14', rough=0.3, coat=0.5)
        self.m_tongue = gloss_material('Tongue', '#ff8b8b', rough=0.35, coat=0.3)
        self.m_catch = emit_material('Catchlight', '#ffffff', 6.0)
        self.m_stalk = gloss_material('Stalk', KD, rough=0.35, coat=0.6)
        self.m_glow = gloss_material('Glow', GLOW, rough=0.1, coat=1.0, emit=GLOW, strength=2.2)
        self.m_core = emit_material('Core', GLOW, 2.0)
        self.m_halo = emit_material('Halo', GLOW, 2.0)
        self.m_brass = gloss_material('Brass', '#c9a24a', rough=0.25, coat=0.0)
        self.m_brass.node_tree.nodes['Principled BSDF'].inputs['Metallic'].default_value = 1.0
        g = bpy.data.materials.new('Glass'); nt, nodes, links = node_tree(g)
        out = nodes.new('ShaderNodeOutputMaterial'); b = nodes.new('ShaderNodeBsdfPrincipled')
        b.inputs['Base Color'].default_value = (1, 1, 1, 1); b.inputs['Roughness'].default_value = 0.12
        b.inputs['Transmission Weight'].default_value = 1.0; b.inputs['IOR'].default_value = 1.45
        links.new(b.outputs[0], out.inputs['Surface']); self.m_glass = g

    def build_rig(self):
        self.root = empty('root')
        self.lean = empty('lean', self.root)
        self.squash = empty('squash', self.lean)

    def build_body(self):
        bpy.ops.mesh.primitive_uv_sphere_add(segments=160, ring_count=80, radius=1)
        b = bpy.context.active_object; b.name = 'KipBody'
        b.data.transform(Matrix.Diagonal((*BR, 1)))
        b.data.transform(Matrix.Translation(BC))
        for p in b.data.polygons: p.use_smooth = True
        b.data.materials.append(self.m_skin); b.data.materials.append(self.m_fur)
        b.parent = self.squash
        self.body = b
        # vertex groups: fur density (kept off eyes and mouth), length (short face, long crown)
        vd = b.vertex_groups.new(name='density'); vl = b.vertex_groups.new(name='length')
        vt = b.vertex_groups.new(name='tuft'); ve = b.vertex_groups.new(name='ears')
        earpts = [Vector((s*0.70, -0.05, 1.68)) for s in (-1, 1)]
        eyes = [surf(s*0.325, 1.30)[0] for s in (-1, 1)]
        mouth = surf(0.0, 0.89)[0]
        crown = Vector((0, -0.05, BC.z + BR.z))
        for v in b.data.vertices:
            p = v.co
            de = min((p-e).length for e in eyes); dm = (p-mouth).length
            dens = cl((de-0.145)/0.05, 0, 1) * cl((dm-0.04)/0.05, 0, 1)
            # bare ground contact
            dens *= cl((p.z-0.04)/0.08, 0, 1)
            vd.add([v.index], dens, 'REPLACE')
            face = cl(1 - (min(de, dm) - 0.18)/0.25, 0, 1)
            ln = lerp(1.0, 0.45, face)
            dc = (p - crown).length
            ln *= lerp(1.0, 1.35, cl(1 - dc/0.6, 0, 1))
            vl.add([v.index], cl(ln/1.4, 0, 1), 'REPLACE')
            vt.add([v.index], cl(1 - dc/0.2, 0, 1)**2, 'REPLACE')
            de2 = min((p-e).length for e in earpts)
            ve.add([v.index], cl(1 - de2/0.2, 0, 1)**1.5, 'REPLACE')
        add_fur(b, 'BodyFur', 'KipFur', count=14000, length=0.11*1.4, children=40, radius=0.0045,
                clump=0.18, rough=0.012, droop=0.55, vg_density='density', vg_length='length', seed=7)
        add_fur(b, 'Tuft', 'KipFur', count=160, length=0.26, children=10, radius=0.006,
                clump=0.75, rough=0.015, droop=0.3, vg_density='tuft', seed=3, kink=0.05)

    def build_face(self):
        sq = self.squash
        self.eyes = []; self.catch = []; self.happy = []; self.closed = []
        for s in (-1, 1):
            p, n = surf(s*0.325, 1.30, inset=0.035)
            e = uvsphere('Eye'+('L' if s < 0 else 'R'), p, (0.13, 0.08, 0.175), self.m_ink, sq, seg=48, rings=24)
            e.rotation_mode = 'QUATERNION'
            e.rotation_quaternion = Vector((0, -1, 0)).rotation_difference(n)
            self.eyes.append(e)
            # catchlights like the 2D design: large upper-right, small lower-left
            c1 = uvsphere('CatchA', (0.045, -0.072, 0.07), (0.035, 0.012, 0.035), self.m_catch, e, seg=16, rings=8)
            c2 = uvsphere('CatchB', (-0.045, -0.07, -0.07), (0.017, 0.008, 0.017), self.m_catch, e, seg=12, rings=6)
            self.catch += [c1, c2]
            # happy "^" eye
            h = curve_obj('Happy', self.m_ink, 0.028, sq)
            pts = []
            for u in (-1, 0, 1):
                q, nn = surf(s*0.325 + u*0.13, 1.30 + (0.1 if u == 0 else -0.05) , inset=-0.035)
                pts.append(q)
            set_bezier(h, pts)
            h.hide_render = True
            self.happy.append(h)
            c = curve_obj('Closed', self.m_ink, 0.026, sq)
            pts = []
            for u in (-1, 0, 1):
                q, nn = surf(s*0.325 + u*0.125, 1.27 + (-0.07 if u == 0 else 0.0), inset=-0.035)
                pts.append(q)
            set_bezier(c, pts, taper=[0.7, 1.0, 0.7])
            c.hide_render = True
            self.closed.append(c)
        # mouth: smile curve + open mouth
        self.smile = curve_obj('Smile', self.m_ink, 0.026, sq)
        self.mouth = uvsphere('MouthOpen', surf(0, 0.90, inset=-0.035)[0], (0.13, 0.05, 0.09), self.m_mouth, sq)
        self.tongue = uvsphere('Tongue', (0, -0.03, -0.035), (0.08, 0.04, 0.045), self.m_tongue, self.mouth, seg=24, rings=12)
        self.mouth.hide_render = True; self.tongue.hide_render = True

    def build_limbs(self):
        self.feet = []
        for s in (-1, 1):
            f = uvsphere('Foot', (s*0.45, -0.12, 0.10), (0.27, 0.33, 0.14), self.m_foot, self.root)
            f.data.materials.append(self.m_footfur)
            add_fur(f, 'FootFur', 'KipFootFur', count=1600, length=0.06, children=20, radius=0.004,
                    clump=0.15, rough=0.01, droop=0.2, seed=11+s)
            self.feet.append(f)
        self.arms = []; self.hands = []; self.armmesh = []
        for s in (-1, 1):
            a = curve_obj('Arm', self.m_arm, 0.105, self.squash)
            h = uvsphere('Hand', (0, 0, 0), (0.135, 0.135, 0.135), self.m_hand, self.squash)
            h.data.materials.append(self.m_handfur)
            add_fur(h, 'HandFur', 'KipHandFur', count=900, length=0.05, children=20, radius=0.0035,
                    clump=0.15, rough=0.01, droop=0.1, seed=21+s)
            a.hide_render = True
            am = bpy.data.objects.new('ArmMesh', bpy.data.meshes.new('ArmMesh')); self.sc.collection.objects.link(am)
            am.parent = self.squash; am.data.materials.append(self.m_arm); am.data.materials.append(self.m_armfur)
            self.armmesh.append(am)
            self.arms.append(a); self.hands.append(h)

    def build_antenna(self):
        self.stalk = curve_obj('Stalk', self.m_stalk, 0.028, self.squash)
        # glass bead with a glowing core: the status light
        self.ball = uvsphere('Ball', (0, 0, 2.3), (0.155, 0.155, 0.155), self.m_glass, self.squash)
        self.core = uvsphere('Core', (0, 0, 0), (0.10, 0.10, 0.10), self.m_core, self.ball, seg=32, rings=16)
        # little brass collar where the stalk meets the head, a nod to the charm's keyring
        bpy.ops.mesh.primitive_torus_add(major_radius=0.06, minor_radius=0.03, major_segments=48, minor_segments=16)
        self.collar = bpy.context.active_object; self.collar.data.materials.append(self.m_brass)
        for p in self.collar.data.polygons: p.use_smooth = True
        self.collar.parent = self.squash; self.collar.location = (0, -0.04, BC.z + BR.z + 0.09)
        bpy.ops.mesh.primitive_torus_add(major_radius=0.24, minor_radius=0.012, major_segments=64, minor_segments=8)
        self.halo = bpy.context.active_object; self.halo.data.materials.append(self.m_halo)
        self.halo.parent = self.ball; self.halo.rotation_euler = (math.pi/2, 0, 0)
        L = bpy.data.lights.new('BallLight', 'POINT'); L.energy = 4; L.color = hexlin(GLOW)[:3]
        L.shadow_soft_size = 0.1
        self.ball_light = bpy.data.objects.new('BallLight', L); self.sc.collection.objects.link(self.ball_light)
        self.ball_light.parent = self.ball

    def build_laptop(self):
        """A Kip-sized laptop on the floor in front of him; the lid back faces the camera."""
        alu = gloss_material('Alu', '#9aa0a8', rough=0.35, coat=0.0)
        alu.node_tree.nodes['Principled BSDF'].inputs['Metallic'].default_value = 1.0
        keys = gloss_material('Keys', '#22252a', rough=0.6, coat=0.0)
        scr = emit_material('Screen', '#cfe6ff', 1.2)
        logo = emit_material('Logo', GLOW, 3.0)
        root = empty('Laptop', self.root, (0, -1.38, 0.0)); root.scale = (1.15, 1.15, 1.15)
        def box(name, size, loc, mat, parent, bevel=0.02):
            bpy.ops.mesh.primitive_cube_add(size=1)
            o = bpy.context.active_object; o.name = name
            o.scale = size; o.location = loc; o.parent = parent; o.data.materials.append(mat)
            bv = o.modifiers.new('bv', 'BEVEL'); bv.width = bevel; bv.segments = 3
            return o
        base = box('LapBase', (1.05, 0.62, 0.05), (0, 0.0, 0.03), alu, root)
        kb = box('LapKeys', (0.9, 0.3, 0.012), (0, 0.06, 0.06), keys, root, bevel=0.004)
        hinge = empty('LapHinge', root, (0, -0.30, 0.05))
        hinge.rotation_euler = (math.radians(-12), 0, 0)
        lid = box('LapLid', (1.05, 0.035, 0.66), (0, 0, 0.33), alu, hinge)
        sc = box('LapScreen', (0.95, 0.004, 0.56), (0, 0.02, 0.34), scr, hinge, bevel=0.0)
        bpy.ops.mesh.primitive_cylinder_add(radius=0.07, depth=0.006, vertices=32)
        lg = bpy.context.active_object; lg.data.materials.append(logo); lg.parent = hinge
        lg.location = (0, -0.02, 0.36); lg.rotation_euler = (math.pi/2, 0, 0)
        L = bpy.data.lights.new('ScreenLight', 'AREA'); L.energy = 60; L.size = 0.9; L.color = (0.8, 0.9, 1.0)
        lo = bpy.data.objects.new('ScreenLight', L); self.sc.collection.objects.link(lo)
        lo.parent = hinge; lo.location = (0, 0.06, 0.34); lo.rotation_euler = (-math.pi/2, 0, 0)
        self.laptop = root
        self.laptop_parts = [root] + list(root.children_recursive)
        self.set_laptop(False)

    def build_sign(self):
        """Blank white card held in both hands; the watch draws the question text on it."""
        paper = gloss_material('Card', '#fbf7ef', rough=0.7, coat=0.0)
        bpy.ops.mesh.primitive_cube_add(size=1)
        o = bpy.context.active_object; o.name = 'Sign'; o.data.materials.append(paper)
        self.sign_root = empty('SignRoot', self.squash)
        o.scale = (1.7, 0.03, 0.52); o.parent = self.sign_root
        bv = o.modifiers.new('bv', 'BEVEL'); bv.width = 0.06; bv.segments = 4
        green = emit_material('CheckGreen', '#00c853', 1.0); redm = emit_material('XRed', '#ff1a10', 1.0)
        grey = gloss_material('Divider', '#b9b2a4', rough=0.7, coat=0.0)
        y = -0.03
        self.sign_check = empty('CheckRoot', self.sign_root, (-0.3, y, 0.0))
        ck = curve_obj('Check', green, 0.034, self.sign_check, res=4)
        set_bezier(ck, [(-0.13, 0, 0.0), (-0.04, 0, -0.1), (0.15, 0, 0.13)])
        for sp in ck.data.splines:
            for bp in sp.bezier_points: bp.handle_left_type = bp.handle_right_type = 'VECTOR'
        self.sign_x = empty('XRoot', self.sign_root, (0.3, y, 0.0))
        for pts in (((-0.12, 0, -0.12), (0.12, 0, 0.12)), ((-0.12, 0, 0.12), (0.12, 0, -0.12))):
            xc = curve_obj('X', redm, 0.034, self.sign_x, res=4); set_bezier(xc, list(pts))
        dv = curve_obj('Divider', grey, 0.008, self.sign_root, res=2)
        set_bezier(dv, [(0, y, -0.19), (0, y, 0.19)])
        self.sign_yesno = [self.sign_check, self.sign_x, dv]
        # The other face of the card: one green play button, for "resume what you were listening to".
        self.sign_play = empty('PlayRoot', self.sign_root, (0.02, y - 0.005, 0.0))
        tri = bpy.data.meshes.new('Play')
        tri.from_pydata([(-0.11, 0, -0.15), (-0.11, 0, 0.15), (0.16, 0, 0.0)], [], [(0, 1, 2)])
        po = bpy.data.objects.new('Play', tri); bpy.context.scene.collection.objects.link(po)
        po.data.materials.append(green); po.parent = self.sign_play
        sol = po.modifiers.new('sol', 'SOLIDIFY'); sol.thickness = 0.02
        rim = curve_obj('PlayRim', green, 0.012, self.sign_play, res=2)
        rim.data.splines.new('POLY').points.add(3)
        for i, (px, pz) in enumerate([(-0.11, -0.15), (-0.11, 0.15), (0.16, 0.0), (-0.11, -0.15)]):
            rim.data.splines[0].points[i].co = (px, 0, pz, 1)
        self.sign = o
        self.sign_parts = [self.sign_root] + list(self.sign_root.children_recursive)
        for q in self.sign_parts: q.hide_render = True

    def build_props(self):
        paper = gloss_material('Paper', '#fbf7ef', rough=0.75, coat=0.0)
        # letter with ruled scribble lines
        lm = bpy.data.materials.new('Letter'); nt, nodes, links = node_tree(lm)
        out = nodes.new('ShaderNodeOutputMaterial'); b = nodes.new('ShaderNodeBsdfPrincipled')
        tc = nodes.new('ShaderNodeTexCoord'); wv = nodes.new('ShaderNodeTexWave')
        wv.wave_type = 'BANDS'; wv.bands_direction = 'Z'; wv.inputs['Scale'].default_value = 3.2
        wv.inputs['Distortion'].default_value = 2.0; wv.inputs['Detail'].default_value = 2
        links.new(tc.outputs['Generated'], wv.inputs['Vector'])
        ramp = nodes.new('ShaderNodeValToRGB')
        ramp.color_ramp.elements[0].position = 0.06; ramp.color_ramp.elements[0].color = hexlin('#7a8592')
        ramp.color_ramp.elements[1].position = 0.12; ramp.color_ramp.elements[1].color = hexlin('#fbf7ef')
        links.new(wv.outputs['Fac'], ramp.inputs[0]); links.new(ramp.outputs[0], b.inputs['Base Color'])
        b.inputs['Roughness'].default_value = 0.8; links.new(b.outputs[0], out.inputs['Surface'])
        def card(name, size, mat, parent, bevel=0.01):
            bpy.ops.mesh.primitive_cube_add(size=1)
            o = bpy.context.active_object; o.name = name; o.scale = size; o.parent = parent
            o.data.materials.append(mat)
            if bevel:
                bv = o.modifiers.new('bv', 'BEVEL'); bv.width = bevel; bv.segments = 2
            return o
        self.letter = empty('LetterRoot', self.squash)
        card('LetterSheet', (0.95, 0.012, 0.62), lm, self.letter)
        self.letter_flip = empty('LetterFlip', self.letter, (0, -0.012, 0.31))
        f = card('LetterPage', (0.95, 0.008, 0.62), lm, self.letter_flip); f.location = (0, 0, -0.31)
        # desk calendar: red binding, two pages (one flipping up over the top), month labels
        red = gloss_material('CalRed', '#ff5a4f', rough=0.4, coat=0.3)
        ink = self.m_ink
        self.cal = empty('CalRoot', self.squash); self.cal.scale = (0.85, 0.85, 0.85)
        card('CalBack', (0.9, 0.04, 0.78), paper, self.cal).location = (0, 0.03, 0)
        card('CalBind', (0.92, 0.07, 0.12), red, self.cal, bevel=0.02).location = (0, 0, 0.42)
        def page(parent, name):
            pg = card(name, (0.86, 0.012, 0.72), paper, parent); pg.location = (0, 0, -0.38)
            hdr = card(name+'Hdr', (0.86, 0.014, 0.16), red, parent, bevel=0.0); hdr.location = (0, -0.002, -0.10)
            cu = bpy.data.curves.new(name+'Txt', 'FONT'); cu.body = 'JAN'; cu.align_x = 'CENTER'; cu.align_y = 'CENTER'
            cu.size = 0.30; cu.extrude = 0.004
            tx = bpy.data.objects.new(name+'Txt', cu); self.sc.collection.objects.link(tx)
            tx.data.materials.append(ink); tx.parent = parent; tx.location = (0, -0.012, -0.37); tx.rotation_euler = (math.pi/2, 0, 0)
            # dots for days
            for r in range(3):
                for c in range(5):
                    bpy.ops.mesh.primitive_uv_sphere_add(radius=0.018, segments=8, ring_count=6)
                    d = bpy.context.active_object; d.data.materials.append(self.m_ink); d.parent = parent
                    d.location = (-0.28 + c*0.14, -0.012, -0.56 - r*0.065)
            return tx
        under = empty('CalUnder', self.cal, (0, -0.03, 0.40)); self.cal_under_txt = page(under, 'CalU')
        self.cal_flip = empty('CalFlip', self.cal, (0, -0.045, 0.40)); self.cal_flip_txt = page(self.cal_flip, 'CalF')
        # smart-home bulb on a pull cord hanging from above
        self.bulb_root = empty('BulbRoot', self.root, (1.0, -0.55, 2.5))
        cord = curve_obj('Cord', gloss_material('Cord', '#d8d2c4', rough=0.6, coat=0), 0.012, self.bulb_root)
        set_bezier(cord, [(0, 0, 2.0), (0, 0, 0.0)])
        self.bulb_glass = emit_material('BulbGlow', '#ffe8a8', 0.0)
        bulb = uvsphere('Bulb', (0, 0, -0.12), (0.17, 0.17, 0.2), self.bulb_glass, self.bulb_root)
        cap = uvsphere('BulbCap', (0, 0, 0.06), (0.09, 0.09, 0.08), self.m_brass, self.bulb_root, seg=24, rings=12)
        self.pull = curve_obj('PullCord', gloss_material('Cord2', '#d8d2c4', rough=0.6, coat=0), 0.008, self.bulb_root)
        self.pull_bead = uvsphere('PullBead', (0, 0, 0), (0.05, 0.05, 0.05), self.m_brass, self.bulb_root, seg=16, rings=8)
        Lb = bpy.data.lights.new('BulbLight', 'POINT'); Lb.energy = 0; Lb.color = (1.0, 0.85, 0.55); Lb.shadow_soft_size = 0.2
        self.bulb_light = bpy.data.objects.new('BulbLight', Lb); self.sc.collection.objects.link(self.bulb_light)
        self.bulb_light.parent = self.bulb_root; self.bulb_light.location = (0, 0, -0.15)
        # swirl eyes for the error state
        self.swirls = []
        for sg in (-1, 1):
            c = curve_obj('Swirl', self.m_ink, 0.016, self.squash)
            self.swirls.append(c); c.hide_render = True
        qcu = bpy.data.curves.new('QMark', 'FONT'); qcu.body = '?'; qcu.align_x = 'CENTER'; qcu.align_y = 'CENTER'
        qcu.size = 1.25; qcu.extrude = 0.06; qcu.bevel_depth = 0.02; qcu.bevel_resolution = 3
        self.qmark = bpy.data.objects.new('QMark', qcu); self.sc.collection.objects.link(self.qmark)
        self.qmark.data.materials.append(emit_material('QYellow', '#ffc400', 0.85))
        self.qmark.parent = self.root; self.qmark.hide_render = True
        self.prop_sets = dict(letter=[self.letter] + list(self.letter.children_recursive),
                              cal=[self.cal] + list(self.cal.children_recursive),
                              bulb=[self.bulb_root] + list(self.bulb_root.children_recursive))

    def build_cable(self):
        """Charging cable, as in the 2D charge state: plugged into Kip's right side, draping to the
        floor and running off to the right, with green sparks travelling along it into Kip."""
        d = Vector((0.82, -0.48, -0.36)).normalized()
        p = BC + Vector((BR.x*d.x, BR.y*d.y, BR.z*d.z))
        n = Vector((d.x/BR.x, d.y/BR.y, d.z/BR.z)).normalized()
        self.socket = empty('Socket', self.squash, p)
        self.socket.rotation_euler = Vector((0, 0, 1)).rotation_difference(n).to_euler()
        grey = gloss_material('CableGrey', '#9aa0a8', rough=0.35, coat=0.4)
        dark = gloss_material('PlugGrey', '#6b7078', rough=0.3, coat=0.6)
        bpy.ops.mesh.primitive_cylinder_add(radius=0.085, depth=0.24, vertices=24)
        plug = bpy.context.active_object; plug.name = 'Plug'; plug.parent = self.socket
        plug.location = (0, 0, 0.08); plug.data.materials.append(dark)
        bv = plug.modifiers.new('bv', 'BEVEL'); bv.width = 0.02; bv.segments = 3
        for poly in plug.data.polygons: poly.use_smooth = True
        boot = uvsphere('PlugBoot', (0, 0, 0.23), (0.06, 0.06, 0.08), grey, self.socket, seg=16, rings=8)
        self.cable = curve_obj('Cable', grey, 0.042)
        spark = emit_material('Spark', '#00e62e', 1.1)
        self.sparks = [uvsphere(f'Spark{i}', (0, 0, 0), (0.08, 0.08, 0.08), spark, None, seg=12, rings=6) for i in range(3)]
        # charger puck on the floor, so the cable ends inside the picture
        bpy.ops.mesh.primitive_cylinder_add(radius=0.2, depth=0.1, vertices=32)
        puck = bpy.context.active_object; puck.name = 'Charger'; puck.data.materials.append(dark)
        puck.location = (1.72, -0.25, 0.05)
        bv = puck.modifiers.new('bv', 'BEVEL'); bv.width = 0.03; bv.segments = 3
        for poly in puck.data.polygons: poly.use_smooth = True
        led = uvsphere('ChargerLED', (1.72, -0.45, 0.075), (0.03, 0.03, 0.02), emit_material('LED', '#00e62e', 1.3), None, seg=12, rings=6)
        self.charger = [puck, led]
        self.cable_parts = [self.cable, plug, boot, puck, led] + self.sparks

    def set_prop_scales(self, S):
        """Bridges grow props in and shrink them out: S maps prop name -> 0..1."""
        k = lambda n: max(1e-3, S.get(n, 1.0))
        self.letter.scale = (k('letter'),)*3
        c = 0.85*k('cal'); self.cal.scale = (c, c, c)
        self.laptop.scale = (k('laptop'),)*3
        self.sign_root.scale = (k('sign'),)*3
        q = self.qmark.scale.x*k('qmark'); self.qmark.scale = (q, q, q)
        self.bulb_root.location.z += 2.6*(1 - k('bulb'))
        self.socket.scale = (k('cable'),)*3
        self.cable.data.bevel_depth = 0.042*k('cable')
        for o in self.charger: o.scale = (k('cable'),)*3
        for sp in self.sparks: sp.scale = sp.scale*k('cable')

    def set_cable(self, P):
        ph = P.get('cable')
        for o in self.cable_parts: o.hide_render = ph is None
        if ph is None: return
        bpy.context.view_layer.update()
        m = self.socket.matrix_world
        a = m @ Vector((0, 0, 0.27)); out = (m.to_3x3() @ Vector((0, 0, 1))).normalized()
        b = a + out*0.30 + Vector((0.10, 0, -0.08))
        pts = [a, b, Vector((1.25, -0.50, 0.05)), Vector((1.56, -0.28, 0.06))]
        set_bezier(self.cable, pts)
        # sample the curve for the sparks, from the far end towards Kip
        from mathutils.geometry import interpolate_bezier
        bp = self.cable.data.splines[0].bezier_points; poly = []
        for i in range(len(bp)-1):
            seg_ = interpolate_bezier(bp[i].co, bp[i].handle_right, bp[i+1].handle_left, bp[i+1].co, 24)
            poly += seg_[:-1] if i < len(bp)-2 else seg_
        cum = [0.0]
        for i in range(1, len(poly)): cum.append(cum[-1] + (poly[i]-poly[i-1]).length)
        visible = cum[-1]
        for k, sp in enumerate(self.sparks):
            u = (ph*2 + k/3) % 1.0
            dist = visible*(1-u)
            j = next((i for i, c in enumerate(cum) if c >= dist), len(cum)-1)
            sp.location = poly[j]
            sz = math.sin(math.pi*u)**0.5
            sp.scale = (sz, sz, sz)

    MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC']

    def set_props(self, P):
        for k, objs in self.prop_sets.items():
            on = P.get(k) is not None
            for o in objs: o.hide_render = not on
        L = P.get('letter')
        if L is not None:
            self.letter.location = Vector((0, -1.12, 0.70)) + Vector(L.get('off', (0, 0, 0)))
            self.letter.rotation_euler = (L.get('tilt', -0.15), 0, 0)
            self.letter_flip.rotation_euler = (-math.pi*L.get('flip', 0.0), 0, 0)
            self.letter_flip.scale = (1, 1, max(0.02, 1 - seg(L.get('flip', 0.0), 0.45, 0.92)))
        C = P.get('cal')
        if C is not None:
            self.cal.location = Vector((0, -1.15, 0.42)) + Vector(C.get('off', (0, 0, 0)))
            self.cal.rotation_euler = (C.get('tilt', -0.12), 0, 0)
            m = C.get('month', 0)
            self.cal_flip_txt.data.body = self.MONTHS[m % 12]
            self.cal_under_txt.data.body = self.MONTHS[(m+1) % 12]
            fl = C.get('flip', 0.0)
            self.cal_flip.rotation_euler = (-math.pi*0.92*fl, 0, 0)
            for o in [self.cal_flip] + list(self.cal_flip.children_recursive): o.hide_render = fl >= 0.999
        Q = P.get('qmark')
        self.qmark.hide_render = Q is None
        if Q is not None:
            sc_ = Q.get('scale', 1.0)
            self.qmark.location = Q.get('loc', (1.15, -0.4, 2.15))
            self.qmark.rotation_euler = (math.pi/2, 0, Q.get('rot', 0.0))
            self.qmark.scale = (sc_, sc_, sc_)
        B = P.get('bulb')
        if B is not None:
            pull = B.get('pull', 0.0); lvl = B.get('on', 0.0)
            self.bulb_root.location = (1.0, -0.55, 2.5 - 0.06*pull)
            bead = Vector((-0.05, 0, -1.05 - 0.22*pull))
            set_bezier(self.pull, [(0.06, 0, 0.0), (0.0, 0, -0.5), tuple(bead)])
            self.pull_bead.location = bead
            em = self.bulb_glass.node_tree.nodes['Emission']; em.inputs[1].default_value = 0.3 + 14*lvl
            self.bulb_light.data.energy = 220*lvl
        sw = P['eye'] == 'swirl'
        for i, c in enumerate(self.swirls):
            c.hide_render = not sw
            if sw:
                sg = -1 if i == 0 else 1
                c0, n = surf(sg*0.325, 1.30, inset=-0.04)
                rot = P.get('swirl_rot', 0.0)*sg
                pts = []
                for j in range(26):
                    a = j*0.55 + rot; r = 0.012 + j*0.0058
                    pts.append(c0 + Vector((r*math.cos(a), -0.004*j*0, r*math.sin(a)*1.25)))
                cu = c.data
                if not cu.splines:
                    sp = cu.splines.new('POLY'); sp.points.add(len(pts)-1)
                sp = cu.splines[0]
                for j, q in enumerate(pts): sp.points[j].co = (q.x, q.y, q.z, 1)

    def set_laptop(self, on):
        for o in self.laptop_parts:
            o.hide_render = not on
            if o.type == 'LIGHT': o.hide_render = not on

    def build_glasses(self):
        sq = self.squash
        fr = gloss_material('Frame', '#2a1a12', rough=0.2, coat=1.0)
        nt = fr.node_tree; b = nt.nodes['Principled BSDF']
        # tortoiseshell: noise mottling between dark brown and amber
        tex = nt.nodes.new('ShaderNodeTexNoise'); tex.inputs['Scale'].default_value = 40; tex.inputs['Detail'].default_value = 6
        ramp = nt.nodes.new('ShaderNodeValToRGB')
        ramp.color_ramp.elements[0].position = 0.42; ramp.color_ramp.elements[0].color = hexlin('#1a0f0a')
        ramp.color_ramp.elements[1].position = 0.62; ramp.color_ramp.elements[1].color = hexlin('#8a4a1c')
        nt.links.new(tex.outputs['Fac'], ramp.inputs[0]); nt.links.new(ramp.outputs[0], b.inputs['Base Color'])
        lens = bpy.data.materials.new('Lens'); lt, ln, ll = node_tree(lens)
        o = ln.new('ShaderNodeOutputMaterial'); lb = ln.new('ShaderNodeBsdfPrincipled')
        lb.inputs['Roughness'].default_value = 0.02; lb.inputs['Transmission Weight'].default_value = 1.0
        lb.inputs['IOR'].default_value = 1.15; ll.new(lb.outputs[0], o.inputs['Surface'])
        self.g_root = empty('GlassesRoot', sq, (0, -0.93, 1.30))
        self.g_hinges = []
        for sg in (-1, 1):
            bpy.ops.mesh.primitive_torus_add(major_radius=0.185, minor_radius=0.025, major_segments=64, minor_segments=12)
            rim = bpy.context.active_object; rim.data.materials.append(fr)
            for p in rim.data.polygons: p.use_smooth = True
            rim.parent = self.g_root; rim.location = (sg*0.33, 0.04, 0.0)
            rim.rotation_euler = (math.pi/2, 0, sg*0.28)
            bpy.ops.mesh.primitive_cylinder_add(radius=0.178, depth=0.008, vertices=48)
            le = bpy.context.active_object; le.data.materials.append(lens); le.parent = rim
            hinge = empty('Hinge', self.g_root, (sg*0.52, 0.11, 0.02))
            t = curve_obj('Temple', fr, 0.018, hinge)
            set_bezier(t, [(0, 0, 0), (sg*0.22, 0.28, 0.01), (sg*0.42, 0.78, 0.02)])
            self.g_hinges.append(hinge)
        br = curve_obj('Bridge', fr, 0.016, self.g_root)
        set_bezier(br, [(-0.16, 0.0, 0.03), (0, -0.03, 0.08), (0.16, 0.0, 0.03)])
        self.g_parts = [c for c in self.g_root.children_recursive]
        self.set_glasses(None)

    def set_glasses(self, G):
        """G None: hidden. Else dict(off=(x,y,z) offset from the worn position, fold 0..1, tilt rad)."""
        vis = G is not None
        for o in self.g_parts: o.hide_render = not vis
        if not vis: return
        self.g_root.location = Vector((0, -0.93, 1.30)) + Vector(G.get('off', (0, 0, 0)))
        self.g_root.rotation_euler = (G.get('tilt', 0.0), 0, 0)
        for i, h in enumerate(self.g_hinges):
            sg = -1 if i == 0 else 1
            h.rotation_euler = (0, 0, sg*G.get('fold', 0.0)*1.45)

    def grab_target(self, P, sg):
        G = P.get('glasses') or {}
        return Vector((0, -0.93, 1.30)) + Vector(G.get('off', (0, 0, 0))) + Vector((sg*0.56, -0.02, -0.02))

    def set_status(self, colour, level, halo):
        """colour hex, level 0..1 glow, halo 0..1 ring pulse phase (0 hides it)."""
        em = self.m_core.node_tree.nodes['Emission']
        off = hexlin('#3a3330')
        c = hexlin(colour)
        em.inputs[0].default_value = tuple(off[i]*(1-level) + c[i]*level for i in range(3)) + (1,)
        em.inputs[1].default_value = 0.1 + 1.3*level
        self.ball_light.data.color = c[:3]; self.ball_light.data.energy = 14*level
        self.ball_light.hide_render = level < 0.02
        hm = self.m_halo.node_tree.nodes['Emission']
        hm.inputs[0].default_value = c
        hm.inputs[1].default_value = 1.6*level*(1-halo) if halo > 0 else 0
        self.halo.hide_render = halo <= 0 or level < 0.05
        sc = 0.65 + 1.0*halo
        self.halo.scale = (sc, sc, sc)
        # tint the glass bead with the status colour so the light reads bold, not pastel
        gb = self.m_glass.node_tree.nodes['Principled BSDF']
        t = 0.9*level
        gb.inputs['Base Color'].default_value = tuple(1*(1-t) + c[i]*t for i in range(3)) + (1,)

    def build_world(self):
        sc = self.sc
        w = bpy.data.worlds.new('W'); sc.world = w; w.use_nodes = True
        bg = w.node_tree.nodes['Background']; bg.inputs[0].default_value = (0.004, 0.004, 0.005, 1); bg.inputs[1].default_value = 1
        # floor
        bpy.ops.mesh.primitive_plane_add(size=40, location=(0, 0, 0))
        fl = bpy.context.active_object; fl.name = 'Floor'
        fm = bpy.data.materials.new('Floor'); nt, nodes, links = node_tree(fm)
        out = nodes.new('ShaderNodeOutputMaterial'); bsdf = nodes.new('ShaderNodeBsdfPrincipled')
        bsdf.inputs['Base Color'].default_value = (0.008, 0.007, 0.008, 1); bsdf.inputs['Roughness'].default_value = 0.45
        links.new(bsdf.outputs[0], out.inputs['Surface']); fl.data.materials.append(fm)
        self.floor = fl
        def area(name, loc, energy, size, colour, target=(0, 0, 1.1)):
            L = bpy.data.lights.new(name, 'AREA'); L.energy = energy; L.size = size; L.color = colour
            o = bpy.data.objects.new(name, L); sc.collection.objects.link(o); o.location = loc
            d = Vector(target) - Vector(loc); o.rotation_euler = d.to_track_quat('-Z', 'Y').to_euler()
            return o
        area('Key', (-3.2, -4.0, 4.2), 900, 3.0, (1.0, 0.93, 0.85))
        area('Fill', (4.0, -3.5, 1.6), 220, 4.0, (0.85, 0.9, 1.0))
        area('RimL', (-2.8, 3.2, 3.2), 700, 1.6, (1.0, 0.85, 0.7))
        area('RimR', (2.8, 3.0, 2.8), 650, 1.6, (0.75, 0.9, 1.0))
        area('Top', (0, 0.5, 5.5), 250, 2.5, (1, 1, 1))
        cam = bpy.data.cameras.new('Cam'); cam.lens = 85; cam.sensor_width = 36
        co = bpy.data.objects.new('Cam', cam); sc.collection.objects.link(co); sc.camera = co
        self.cam = co
        r = sc.render; r.engine = 'CYCLES'; sc.cycles.device = 'CPU'
        sc.cycles.use_denoising = True; sc.cycles.use_adaptive_sampling = True
        sc.cycles.max_bounces = 6; sc.cycles.transparent_max_bounces = 8
        sc.view_settings.view_transform = 'AgX'
        try: sc.view_settings.look = 'AgX - Medium High Contrast'
        except Exception: pass
        r.image_settings.file_format = 'PNG'

    def set_camera(self, view):
        tgt = Vector((0, 0, 1.12))
        if view == 'front': az, el, dist, lens = 0, 8, 8.4, 85
        elif view == 'three': az, el, dist, lens = -32, 12, 8.4, 85
        elif view == 'close': az, el, dist, tgt, lens = -12, 6, 5.8, Vector((0, 0, 1.42)), 85
        elif view == 'watch': az, el, dist, lens = 0, 6, 10.4, 85
        a, e = math.radians(az), math.radians(el)
        loc = tgt + Vector((math.sin(a)*math.cos(e), -math.cos(a)*math.cos(e), math.sin(e)))*dist
        self.cam.location = loc; self.cam.data.lens = lens
        self.cam.rotation_euler = (tgt-loc).to_track_quat('-Z', 'Y').to_euler()

    # ------------------------------------------------------------ posing
    def apply(self, P, ant_th):
        s = U
        self.root.location = (0, 0, -P['y']*s)
        self.lean.rotation_euler = (0, P['lean'], 0)
        self.squash.scale = (1-P['sq']*.6, 1-P['sq']*.3, 1+P['sq'])
        for i, f in enumerate(self.feet):
            off = P['fL'] if i == 0 else P['fR']
            f.location.z = 0.10 - off[1]*s
        # eyes
        happy = P['eye'] == 'happy'; closed = P['eye'] == 'closed'
        for i, e in enumerate(self.eyes):
            sg = -1 if i == 0 else 1
            p, n = surf(sg*0.325 + P['lookX']*0.07, 1.30 - P['lookY']*0.07, inset=0.035)
            e.location = p
            e.rotation_quaternion = Vector((0, -1, 0)).rotation_difference(n)
            e.scale = (P['eyeScale'], 1, P['eyeScale']*max(0.06, 1-P['blink']))
            e.hide_render = happy or closed or P['eye'] == 'swirl'
        for c in self.catch: c.hide_render = happy or closed or P['blink'] > 0.5 or P['eye'] == 'swirl'
        for h in self.happy: h.hide_render = not happy
        for c in self.closed: c.hide_render = not closed
        # mouth
        m = P['mouth']
        if m > 0.06:
            self.smile.hide_render = True; self.mouth.hide_render = False; self.tongue.hide_render = False
            w = (4+4*m)*U*1.15; hh = (1.5+6*m)*U*1.15
            self.mouth.scale = (w/0.13, 1, hh/0.09)
        else:
            self.smile.hide_render = False; self.mouth.hide_render = True; self.tongue.hide_render = True
            sm = P['smile']
            pts = [surf(-0.16, 0.92, -0.045)[0], surf(0, 0.92 - 0.14*sm, -0.05)[0], surf(0.16, 0.92, -0.045)[0]]
            pts[1].y -= 0.0
            set_bezier(self.smile, pts, taper=[0.8, 1.0, 0.8])
        # arms (2D rig: shoulders (+-34,-34), L1 16, L2 15)
        for i, side in enumerate(('L', 'R')):
            sg = -1 if side == 'L' else 1
            spec = P['armL'] if side == 'L' else P['armR']
            S = Vector((sg*0.80, -0.30, 0.86))
            L1, L2 = 16*s*1.05, 15*s*1.05
            if isinstance(spec, dict):
                e, h = Vector(spec['e']), Vector(spec['h'])
            elif len(spec) == 3 or spec == 'G':
                T = Vector(spec) if spec != 'G' else self.grab_target(P, sg)
                e, h = ik(S, T, L1, L2, Vector((sg*1.0, 0.2, -0.7)))
            else:
                a1, a2 = spec
                fw = P['fwdL'] if side == 'L' else P['fwdR']
                e = S + Vector((sg*L1*math.sin(a1), -0.06 - 0.5*fw, -L1*math.cos(a1)))
                h = e + Vector((sg*L2*math.sin(a1+a2), -0.08 - 0.6*fw, -L2*math.cos(a1+a2)))
            S_in = S + Vector((-sg*0.12, 0.08, 0.02))
            set_bezier(self.arms[i], [S_in, S, e, h], taper=[1.0, 1.0, 0.95, 0.9])
            self.hands[i].location = h
        bpy.context.view_layer.update()
        dg = bpy.context.evaluated_depsgraph_get()
        for i, am in enumerate(self.armmesh):
            me = bpy.data.meshes.new_from_object(self.arms[i].evaluated_get(dg))
            me.materials.clear(); me.materials.append(self.m_arm); me.materials.append(self.m_armfur)
            for poly in me.polygons: poly.use_smooth = True
            old = am.data; am.data = me
            if old.users == 0: bpy.data.meshes.remove(old)
            if not am.particle_systems:
                add_fur(am, 'ArmFur', 'KipArmFur', count=1400, length=0.045, children=20, radius=0.0035,
                        clump=0.12, rough=0.008, droop=0.15, seed=31+i)
        # antenna
        th = ant_th
        base = Vector((0, -0.04, BC.z + BR.z - 0.06))
        L = 17*s*1.15
        tip = base + Vector((L*math.sin(th), 0, L*math.cos(th) + 0.06))
        mid = base + Vector((0.25*L*math.sin(th), 0, 0.55*L))
        set_bezier(self.stalk, [base, mid, tip])
        self.ball.location = tip + Vector((0.12*math.sin(th), 0, 0.12*math.cos(th)))
        self.set_glasses(P.get('glasses'))
        self.set_laptop(P.get('laptop', False))
        self.set_props(P)
        self.set_cable(P)
        self.set_prop_scales(P.get('pscale', {}))
        sg_ = P.get('sign')
        for q in self.sign_parts: q.hide_render = sg_ is None
        if sg_ is not None:
            self.sign_root.location = (0, -1.12, 0.62 + sg_)
            pk = P.get('signpick', 0.0)  # -1 check highlighted, +1 X highlighted
            cs = 0.9 + 0.2*max(0.0, -pk); xs = 0.9 + 0.2*max(0.0, pk)
            self.sign_check.scale = (cs, cs, cs); self.sign_x.scale = (xs, xs, xs)
            play = P.get('signplay', False)
            for r in self.sign_yesno:
                for q in [r] + list(r.children_recursive): q.hide_render = play
            for q in [self.sign_play] + list(self.sign_play.children_recursive): q.hide_render = not play
            ps = 1.0 + 0.08*P.get('playpulse', 0.0); self.sign_play.scale = (ps, ps, ps)

    def render(self, path, res, spp):
        r = self.sc.render; r.resolution_x = r.resolution_y = res; r.resolution_percentage = 100
        self.sc.cycles.samples = spp
        r.filepath = path
        bpy.ops.render.render(write_still=True)

# ---------------------------------------------------------------- poses (port of the 2D rig's idle/wave)
def base():
    return dict(y=0, sq=0, lean=0, blink=0, eye='n', eyeScale=1, mouth=0, smile=0.8, ant=0, lookX=0, lookY=0,
                fwdL=0, fwdR=0, status=None, glasses=None, letter=None, cal=None, bulb=None, qmark=None,
                fL=(0, 0), fR=(0, 0), armL=(.42, .18), armR=(.42, .18))

def blinkOf(t, per, off):
    p = (t+off) % per
    return p/.07 if p < .07 else (1-(p-.07)/.09 if p < .16 else 0)

def pose_idle_wave(t):
    """The idle loop's wave beat. t in seconds of the 2D idle clock."""
    P = base()
    P['sq'] += .014*math.sin(t*2.2)
    P['blink'] = blinkOf(t, 3.7, .4)
    w = (t+3.2) % 7
    if 4 < w < 6.4:
        k = ease(seg(w, 4, 4.35))*(1-ease(seg(w, 6, 6.4)))
        P['armR'] = (lerp(.42, 2.45, k) - .15*math.sin(seg(w, 4, 4.2)*math.pi), lerp(.18, .55+.5*math.sin((w-4)*13), k))
        P['lean'] = -.05*k
        if k > .6: P['eye'] = 'happy'
        P['mouth'] = .28*k
        P['y'] = -1.5*k*abs(math.sin((w-4)*6.5))
        # 3D extra: lift the other arm a touch and tilt for personality
        P['armL'] = (lerp(.42, .62, k), lerp(.18, .5, k))
    return P

def pose_rest(t):
    """Resting pose between uses: settled low, arms folded on the belly, eyes closed, slow breaths,
    antenna drooping, with a sleepy peek every ~9 s."""
    P = base()
    br = math.sin(t*TAU*2/9)
    P['sq'] = -0.055 + 0.022*br; P['y'] = 0.4
    P['lean'] = 0.035 + 0.012*math.sin(t*TAU/9)
    P['armL'] = (0.28 + 0.03*br, -1.75); P['armR'] = (0.30 + 0.03*br, -1.72)
    P['fwdL'] = P['fwdR'] = 0.62
    P['eye'] = 'closed'; P['smile'] = 0.45; P['ant'] = 0.42
    pk = t % 9.0
    if 6.0 < pk < 7.6:
        k = ease(seg(pk, 6.0, 6.25))*(1-ease(seg(pk, 7.3, 7.6)))
        if k > 0.15:
            P['eye'] = 'n'; P['blink'] = lerp(0.85, 0.45, k); P['lookX'] = 0.5*k; P['lookY'] = -0.2*k
    return P

def pose_notify(t):
    """Resting, then a notification lights the antenna; Kip wakes, looks up at it, perks up and waves."""
    t_on = 0.8
    if t < t_on:
        P = pose_rest(t + 2.0); P['status'] = ('#ff4f9a', 0.0, 0); return P
    u = t - t_on
    lvl = min(1.0, u/0.15); halo = (u*1.2) % 1.0
    if u < 0.5:
        # light comes on while still asleep, a little twitch
        P = pose_rest(t + 2.0); P['ant'] = 0.42 - 0.6*seg(u, 0, 0.2)
        P['status'] = ('#ff4f9a', lvl, halo); return P
    P = base(); k = ease(seg(u, 0.5, 1.0))
    r = pose_rest(t + 2.0)
    for key in ('sq', 'lean', 'y'): P[key] = lerp(r[key], 0.0, k)
    P['armL'] = (lerp(r['armL'][0], .42, k), lerp(r['armL'][1], .18, k))
    P['armR'] = (lerp(r['armR'][0], .42, k), lerp(r['armR'][1], .18, k))
    P['fwdL'] = P['fwdR'] = lerp(0.62, 0.0, k)
    P['eye'] = 'n' if k > 0.2 else 'closed'
    P['eyeScale'] = lerp(1.0, 1.18, seg(u, 0.6, 0.9)); P['blink'] = lerp(0.6, 0.0, k)
    # look up at the antenna, then at you
    look_up = seg(u, 0.6, 0.85)*(1-seg(u, 1.7, 1.95))
    P['lookY'] = -0.9*look_up; P['lookX'] = 0.25*look_up
    P['ant'] = 0.0; P['mouth'] = 0.3*look_up
    # perk up hop
    hop = seg(u, 0.85, 1.25)
    P['y'] = -6*math.sin(math.pi*hop) if 0 < hop < 1 else 0
    P['sq'] += -0.08*math.sin(math.pi*seg(u, 0.7, 0.85)) + 0.06*math.sin(math.pi*hop)
    # wave at you
    w = seg(u, 1.6, 3.2)
    if w > 0:
        kw = ease(seg(w, 0, 0.2))*(1-ease(seg(w, 0.8, 1.0)))
        P['armR'] = (lerp(.42, 2.45, kw), lerp(.18, .55+.5*math.sin((u-1.6)*13), kw))
        P['lean'] = -.05*kw
        if kw > .6: P['eye'] = 'happy'
        P['mouth'] = max(P['mouth'], .28*kw); P['eyeScale'] = lerp(1.18, 1.0, kw)
    P['status'] = ('#ff4f9a', lvl, halo)
    return P

GLASS_DUR = 1.9

def _belly_carry(u):
    """Glasses path for put-on, u in [0, 1.15]: out of the belly fur, unfold, up to the face."""
    if u < 0.32: return None
    if u < 0.6:
        k = ease(seg(u, 0.32, 0.6))
        return dict(off=(0, lerp(0.30, -0.22, k), lerp(-0.62, -0.58, k)), fold=1.0 - 0.2*k, tilt=0.5)
    k = ease(seg(u, 0.6, 1.15))
    return dict(off=(0, lerp(-0.22, 0.0, k) - 0.18*math.sin(math.pi*k), lerp(-0.58, 0.0, k)),
                fold=lerp(0.8, 0.0, ease(seg(u, 0.6, 0.85))), tilt=lerp(0.5, 0.0, k))

def pose_glasses_on(t):
    P = base(); P['sq'] += .012*math.sin(t*2.2)
    u = cl(t, 0, GLASS_DUR)
    G = _belly_carry(min(u, 1.15))
    belly = (0, -0.9, 0.66)
    if u < 0.32:
        k = ease(seg(u, 0.0, 0.3))
        P['lookY'] = 0.8*k; P['lookX'] = 0
        P['armL'] = (lerp(.42, .3, k), lerp(.18, -1.6, k)); P['armR'] = (lerp(.42, .3, k), lerp(.18, -1.6, k))
        P['fwdL'] = P['fwdR'] = 0.55*k
        P['smile'] = 0.6
    elif u < 1.15:
        P['armL'] = P['armR'] = 'G'
        P['lookY'] = lerp(0.8, 0.0, seg(u, 0.5, 1.0)); P['lookX'] = 0.0
        P['eyeScale'] = 1.0 + 0.1*seg(u, 0.4, 0.6)
        P['smile'] = 0.6
    else:
        rel = ease(seg(u, 1.15, 1.35))
        P['armL'] = (lerp(1.1, .42, rel), lerp(-0.6, .18, rel))
        push = seg(u, 1.35, 1.75)
        if push > 0:
            kp = math.sin(math.pi*push)
            P['armR'] = (0.42, 0.18) if kp < 0.02 else (lerp(0.0, 0.0, 0), 0)  # placeholder, replaced below
            T = Vector((0.0, -1.02, 1.24))
            r = Vector((0.75, -0.55, 0.62))
            P['armR'] = tuple(r.lerp(T, kp))
            G = dict(off=(0, 0, 0.03*math.sin(math.pi*seg(push, 0.35, 0.8)))) 
        else:
            P['armR'] = (lerp(1.1, .42, rel), lerp(-0.6, .18, rel))
        G = G or dict()
        P['eyeScale'] = 1.1
        P['blink'] = blinkOf(u, 10, 10-1.25)
        P['smile'] = lerp(0.6, 1.0, seg(u, 1.6, 1.9))
        if u > 1.7: P['eye'] = 'n'
    P['glasses'] = G
    P['status'] = ('#b28cff', 0.6, 0)
    return P

def pose_glasses_idle(t):
    """Default-with-glasses: the base the intellectual-work states start from."""
    P = base(); P['sq'] += .014*math.sin(t*2.2)
    P['blink'] = blinkOf(t, 3.7, .4); P['eyeScale'] = 1.1
    P['lookX'] = 0.35*math.sin(t*0.9); P['lookY'] = -0.15
    P['armL'] = (.5, .3); P['armR'] = (.5, .3)
    G = dict()
    p = t % 6.0
    if 3.6 < p < 4.4:
        kp = math.sin(math.pi*seg(p, 3.6, 4.4))
        P['armR'] = tuple(Vector((0.75, -0.55, 0.62)).lerp(Vector((0.0, -1.02, 1.24)), kp))
        G = dict(off=(0, 0, 0.025*kp)); P['lookX'] = 0
    nod = seg(p, 4.6, 5.2)
    P['lean'] = 0.0; P['y'] = -1.2*math.sin(math.pi*nod)
    P['glasses'] = G
    P['status'] = ('#b28cff', 0.6, 0)
    return P

def pose_glasses_off(t):
    """Reverse of putting them on: lift off the face, fold, tuck back into the belly fur."""
    u = 1.15 - cl(t, 0, 1.15)
    P = pose_glasses_on(u)
    if u < 0.32:
        P['glasses'] = None
    P['blink'] = 0
    return P

def pose_glasses_demo(t):
    if t < GLASS_DUR: return pose_glasses_on(t)
    t -= GLASS_DUR
    if t < 3.2: return pose_glasses_idle(t + 2.2)
    t -= 3.2
    if t < 1.15: return pose_glasses_off(t)
    P = base(); P['status'] = ('#b28cff', 0.6, 0); P['sq'] += .014*math.sin(t*2.2)
    return P

def pose_typing(t):
    """Looping 3 s: glasses on, typing at the laptop, a pause to read, a nod, an Enter flourish.
    Shared by email, search, note and task."""
    P = base(); per = 3.0; u = (t % per)/per; ph = u*TAU
    P['sq'] += .012*math.sin(ph*2); P['eyeScale'] = 1.1
    P['glasses'] = dict(); P['laptop'] = True
    P['lookY'] = 0.75; P['lookX'] = 0.25*math.sin(ph*3)
    P['blink'] = blinkOf(t % per, per, 1.1)
    P['smile'] = 0.5
    typing = u < 0.66
    def tap(f, off):
        return max(0.0, math.sin(TAU*(f*u*per) + off))**3
    hL = Vector((-0.26, -1.26, 0.12)); hR = Vector((0.26, -1.26, 0.12))
    if typing:
        hL += Vector((0.03*math.sin(ph*7), 0.02*math.sin(ph*5), 0.06*tap(5, 0)))
        hR += Vector((0.03*math.sin(ph*6+1), 0.02*math.sin(ph*4), 0.06*tap(5, math.pi)))
        P['mouth'] = 0.0; P['lean'] = 0.015*math.sin(ph*5)
    else:
        k = seg(u, 0.66, 1.0)
        # read what he wrote, nod, then a big Enter tap with the right hand
        P['lookX'] = lerp(-0.6, 0.6, seg(k, 0.0, 0.5)); P['lookY'] = 0.65
        nod = math.sin(math.pi*seg(k, 0.5, 0.7))
        P['y'] = -1.0*nod
        lift = math.sin(math.pi*seg(k, 0.6, 0.95))
        hR += Vector((0.06*lift, 0.05*lift, 0.35*lift*(1 - seg(k, 0.85, 0.95)) ))
        if k > 0.86: P['smile'] = 0.9; P['eye'] = 'happy' if k < 0.98 else 'n'
    P['armL'] = tuple(hL); P['armR'] = tuple(hR)
    P['status'] = ('#ff9e6b', 0.6, 0)
    return P

def pose_wake(t):
    """1.5 s loop: crouch, spring up arms raised, land with a squash. Antenna flashes white."""
    P = base(); p = t % 1.5; P['eyeScale'] = 1.2; P['mouth'] = .45
    if p < .28:
        k = ease(p/.28); P['sq'] = -.12*k; P['y'] = 1.5*k; P['armL'] = P['armR'] = (.42-.2*k, .4)
    elif p < .72:
        k = (p-.28)/.44; P['y'] = -6*math.sin(math.pi*k); P['sq'] = .1*(1-k)-.02
        P['sq'] = lerp(-.12, P['sq'], ease(seg(p, .26, .42)))  # no one-frame squash-to-stretch pop at takeoff
        a = lerp(.3, 2.5, eo(seg(k, 0, .4))); P['armL'] = P['armR'] = (a, .2); P['eye'] = 'happy'
    else:
        k = seg(p, .72, 1); P['sq'] = -.1*math.sin(math.pi*min(1, k*2))*(1-k)
        a = lerp(2.5, .42, eo(k)); P['armL'] = P['armR'] = (a, .2)
    P['status'] = ('#ffffff', 0.4 + 0.6*max(0, math.sin(math.pi*seg(p, .28, .72))), seg(p, .28, 1.0))
    return P

def voice(t):
    return cl(.45+.3*math.sin(t*7.1)+.22*math.sin(t*13.3+1)+.18*math.sin(t*2.7), 0, 1)

def pose_listen(t):
    """Leans in, hand cupped to its ear, little nods following your voice. Loops every 4 s."""
    P = base(); v = voice(t*math.pi/2)  # periodic-ish
    per = 4.0; ph = (t % per)/per*TAU
    P['sq'] += .012*math.sin(ph*2); P['lean'] = .13 + .02*math.sin(ph)
    P['lookX'] = .75; P['lookY'] = -.25; P['eyeScale'] = 1.12; P['smile'] = .35
    P['y'] = 1.2*max(0, math.sin(ph*4)); P['blink'] = blinkOf(t % per, per, 1.0)
    P['armR'] = (1.02, -0.36, 1.32 + 0.02*math.sin(ph*4))
    P['ant'] = -.25
    P['status'] = ('#4aa3ff', 0.55 + 0.35*abs(math.sin(ph*4)), 0)
    return P

def pose_speak(t):
    """Mouth follows speech, hand gestures on the beats. Loops every 4.8 s."""
    P = base(); per = 4.8; tt = t % per; ph = tt/per*TAU
    a = cl(abs(math.sin(ph*12))*.65 + .35*abs(math.sin(ph*5+1)), 0, 1)*(0.1 if 2.9 < tt < 3.3 else 1)
    P['sq'] += .008*math.sin(ph*3); P['mouth'] = a*.9; P['smile'] = .7; P['y'] = -a*.8
    P['lean'] = .04*math.sin(ph*2); P['lookX'] = .25*math.sin(ph); P['blink'] = blinkOf(tt, per, 0.6)
    b1 = math.sin(seg(tt % 1.6, 0, .5)*math.pi); b2 = math.sin(seg((tt+.8) % 2.4, 0, .6)*math.pi)
    P['armL'] = (.5+1.1*b1, .2+.9*b1); P['armR'] = (.42+.7*b2, .18+.8*b2)
    if 4.1 < tt < 4.6: P['eye'] = 'happy'
    P['status'] = ('#ffd24a', 0.5 + 0.5*a, 0)
    return P

def pose_confused(t):
    """Big obvious confusion: deep head tilt, one hand scratching its head, the other in a shrug,
    mismatched eyes, wobbly mouth, and a big 3D question mark popping up and bobbing. 3 s loop."""
    P = base(); per = 3.0; tt = t % per; ph = tt/per*TAU
    pop = eo(seg(tt, 0.0, 0.35))*(1 - ease(seg(tt, 2.7, 3.0)))
    tilt = ease(seg(tt, 0.0, 0.3))*(1 - ease(seg(tt, 2.7, 3.0)))
    P['lean'] = -0.32*tilt + 0.03*math.sin(ph*2)
    P['sq'] = 0.012*math.sin(ph*2) + 0.05*math.sin(math.pi*seg(tt, 0.0, 0.3))
    P['lookX'] = 0.7*tilt; P['lookY'] = -0.6*tilt
    P['eyeScale'] = 1.0 + 0.22*tilt
    P['smile'] = -0.35; P['mouth'] = 0.12 + 0.06*math.sin(ph*6) if tilt > 0.5 else 0
    scratch = math.sin(tt*TAU*3)*tilt
    P['armR'] = (0.62 + 0.06*scratch, -0.35, 1.78 + 0.04*scratch)
    shrug = math.sin(math.pi*seg(tt, 0.9, 1.5)) + math.sin(math.pi*seg(tt, 1.9, 2.5))
    P['armL'] = (1.35 + 0.35*shrug, -1.45); P['y'] = -2.5*shrug
    P['blink'] = blinkOf(tt, per, 1.7); P['ant'] = 0.6*tilt + 0.15*math.sin(ph*3)
    P['qmark'] = dict(scale=0.25 + 0.95*pop + 0.06*math.sin(ph*4),
                      loc=(1.12, -0.45, 1.95 + 0.1*math.sin(ph*2)), rot=0.35*math.sin(ph*2))
    if pop < 0.02: P['qmark'] = None
    P['status'] = ('#ffd24a', 0.6 + 0.3*abs(math.sin(ph*3)), 0)
    return P

def pose_approve(t):
    """Holds up a blank card (the watch writes the question on it), looks from yes to no,
    tapping a foot. 2.6 s loop."""
    P = base(); per = 2.6; tt = t % per
    side = 1 if tt >= 1.3 else -1; k = eo(seg(tt % 1.3, 0, .2))
    P['lookX'] = side*.85*k - side*.85*(1-k); P['lookY'] = .1; P['eyeScale'] = 1.12; P['smile'] = .25
    P['blink'] = blinkOf(tt, per, 1.1); P['sq'] += .008*math.sin(tt/per*TAU)
    bob = math.sin(tt/per*TAU*2)*0.03
    P['armL'] = (-0.84, -1.13, 0.62+bob); P['armR'] = (0.84, -1.13, 0.62+bob); P['sign'] = bob
    P['signpick'] = side*k
    f = (tt % .65)/.65; P['fR'] = (0, -3*max(0, math.sin(f*TAU)))
    P['status'] = ('#ffd24a', 0.5 + 0.4*abs(math.sin(tt/per*TAU*2)), 0)
    return P

def pose_resume(t):
    """Holds up the card's play side: headphones just connected, tap to pick up where you left off.
    Looks at you, hopeful, bobbing the card. 2.6 s loop."""
    P = base(); per = 2.6; tt = t % per
    P['lookX'] = 0.12*math.sin(tt/per*TAU); P['lookY'] = .1; P['eyeScale'] = 1.1; P['smile'] = .45
    P['blink'] = blinkOf(tt, per, 1.6); P['sq'] += .008*math.sin(tt/per*TAU)
    bob = math.sin(tt/per*TAU*2)*0.03
    P['armL'] = (-0.84, -1.13, 0.62+bob); P['armR'] = (0.84, -1.13, 0.62+bob); P['sign'] = bob
    P['signplay'] = True; P['playpulse'] = 0.5 + 0.5*math.sin(tt/per*TAU*2)
    f = (tt % 1.3)/1.3; P['fR'] = (0, -3*max(0, math.sin(f*TAU)))
    P['status'] = ('#4ade80', 0.5 + 0.4*abs(math.sin(tt/per*TAU*2)), 0)
    return P

def pose_done(t):
    """Crouch, jump with arms up, happy landing (the watch adds confetti). 1.875 s loop."""
    P = base(); p = (t % 1.875)*(1.9/1.875); P['eye'] = 'happy'; P['mouth'] = .55  # 45 frames at 24 fps
    if p < .3:
        k = ease(p/.3); P['sq'] = -.13*k; P['armL'] = P['armR'] = (.42-.25*k, .5)
    elif p < .95:
        k = (p-.3)/.65; P['y'] = -9*math.sin(math.pi*k); P['sq'] = .1*(1-k*2)
        P['sq'] = lerp(-.13, P['sq'], ease(seg(p, .28, .44)))  # no one-frame squash-to-stretch pop at takeoff
        a = lerp(.3, 2.7, eo(seg(k, 0, .3))); P['armL'] = P['armR'] = (a, .1); P['lean'] = .12*math.sin(k*TAU)
    else:
        k = seg(p, .95, 1.4); P['sq'] = -.11*math.sin(math.pi*min(1, k*1.5))*(1-k)
        a = lerp(2.7, .42, eo(k)); w = ease(seg(p, 1.4, 1.9))  # settle back into the crouch's start pose
        P['armL'] = P['armR'] = (a, lerp(.2, .5, w)); P['mouth'] = lerp(.3, .55, w)
    P['status'] = ('#4ade80', 1.0, (p % 0.95)/0.95 if p > .3 else 0)
    return P

def _glasses_base(t, per):
    P = base(); tt = t % per; ph = tt/per*TAU
    P['sq'] += .012*math.sin(ph*2); P['eyeScale'] = 1.1; P['glasses'] = dict()
    P['blink'] = blinkOf(tt, per, 0.9)
    return P, tt, ph

def pose_think(t):
    """Glasses on, tapping its chin, eyes wandering up (the watch adds thought bubbles). 3 s loop."""
    P, tt, ph = _glasses_base(t, 3.0)
    P['lean'] = -.05*math.sin(ph); P['lookX'] = -.5 + .35*math.sin(ph*2); P['lookY'] = -.85; P['smile'] = .1
    tap = max(0.0, math.sin(tt*TAU*3))**2 * (1 if tt < 2.0 else 0)
    P['armR'] = (0.28, -1.0, 0.82 + 0.05*tap); P['armL'] = (-0.55, -1.0, 0.55)
    P['ant'] = .15*math.sin(ph)
    P['status'] = ('#b28cff', 0.45 + 0.35*(0.5+0.5*math.sin(ph*3)), 0)
    return P

def pose_read(t):
    """Glasses on, holding a letter, eyes scanning line by line, turning the page. 5 s loop."""
    P, tt, ph = _glasses_base(t, 5.0)
    per = 1.2; ln = int(min(tt, 4.79)/per); u = (tt % per)/per
    P['lookX'] = lerp(-.8, .8, u/.85) if u < .85 else lerp(.8, -.8, (u-.85)/.15)
    P['lookY'] = .15 + ln*.18; P['smile'] = .4
    fl = seg(tt, 4.4, 5.0); P['letter'] = dict(flip=ease(fl) if fl < 1 else 0.0)
    P['lookY'] = lerp(P['lookY'], .15, ease(fl)); P['lookX'] = lerp(P['lookX'], -.8, ease(fl))
    P['armL'] = (-0.56, -1.12, 0.66); P['armR'] = (0.56, -1.12, 0.66)
    if fl > 0:
        k = math.sin(math.pi*fl); P['armR'] = (lerp(0.56, 0.1, k), -1.2, 0.66 + 0.35*k)
    P['status'] = ('#ff9e6b', 0.6, 0)
    return P

CAL_IN = 1.4
def pose_cal_in(t):
    """One-shot: reaches into its belly fur and pulls out the desk calendar, holds it up."""
    P, tt, ph = _glasses_base(min(t, CAL_IN), 99)
    u = cl(t, 0, CAL_IN)
    if u < 0.4:
        k = ease(seg(u, 0, 0.35)); P['lookY'] = 0.8*k
        P['armL'] = (lerp(.5, .3, k), lerp(.3, -1.6, k)); P['armR'] = P['armL']; P['fwdL'] = P['fwdR'] = 0.55*k
    else:
        k = ease(seg(u, 0.4, 1.1))
        P['cal'] = dict(off=(0, lerp(0.45, 0.0, k), lerp(-0.1, 0.0, k)), tilt=lerp(0.6, -0.12, k), month=0)
        P['armL'] = (-0.42, lerp(-0.85, -1.18, k), lerp(0.40, 0.30, k)); P['armR'] = (0.42, lerp(-0.85, -1.18, k), lerp(0.40, 0.30, k))
        P['lookY'] = lerp(0.8, 0.35, k)
        if u > 1.15: P['eye'] = 'happy' if u < 1.35 else 'n'
    P['status'] = ('#ff9e6b', 0.6, 0)
    return P

def pose_cal(t):
    """Loop: flips the desk calendar up one month every 0.6 s, a full year in 7.2 s."""
    P, tt, ph = _glasses_base(t, 7.2)
    m = int(tt/0.6); u = (tt % 0.6)/0.6
    fl = ease(seg(u, 0.25, 0.85))
    P['cal'] = dict(month=m, flip=fl)
    P['armL'] = (-0.42, -1.18, 0.30)
    P['armR'] = (lerp(0.42, 0.1, math.sin(math.pi*seg(u, 0.1, 0.9))), -1.25, 0.30 + 0.5*math.sin(math.pi*seg(u, 0.15, 0.85)))
    P['lookY'] = 0.35 - 0.3*math.sin(math.pi*fl); P['lookX'] = 0.1*math.sin(ph*6); P['smile'] = 0.55
    P['status'] = ('#ff9e6b', 0.6, 0)
    return P

def pose_battlow(t):
    """Antenna flashes red, Kip droops sadly, a little sigh. 3 s loop."""
    P = base(); per = 3.0; tt = t % per; ph = tt/per*TAU
    P['sq'] = -0.05 + 0.02*math.sin(ph); P['y'] = 0.3
    P['lean'] = 0.06*math.sin(ph + 0.4)
    P['blink'] = 0.42 + 0.05*math.sin(ph); P['lookY'] = 0.6; P['lookX'] = -0.15
    P['smile'] = -0.55; P['ant'] = 0.55 + 0.08*math.sin(ph)
    sigh = math.sin(math.pi*seg(tt, 1.6, 2.4))
    P['sq'] += 0.04*sigh; P['mouth'] = 0.12*sigh if sigh > 0.5 else 0
    P['armL'] = (0.12, 0.05); P['armR'] = (0.12, 0.05)
    on = (tt % 0.75) < 0.35
    P['status'] = ('#ff0a00', 1.0 if on else 0.1, ((tt % 0.75)/0.35) if on else 0)
    return P

def pose_charge(t):
    """Antenna pulses green, Kip bounces with excitement, happy eyes. 2 s loop."""
    P = base(); per = 2.0; tt = t % per; ph = tt/per*TAU
    b = abs(math.sin(ph*2))
    P['y'] = -5*b; P['sq'] = 0.06*(1-b) - 0.03
    P['eye'] = 'happy' if (tt % 1.0) < 0.75 else 'n'; P['eyeScale'] = 1.2; P['mouth'] = 0.5 + 0.1*b
    a = 1.9 + 0.5*math.sin(ph*4)
    P['armL'] = (a, .25); P['armR'] = (a, .25)
    P['lean'] = 0.06*math.sin(ph*2)
    pulse = 0.5 + 0.5*math.sin(ph*2 - math.pi/2)
    P['status'] = ('#00e62e', 0.35 + 0.65*pulse, (tt % 1.0))
    P['cable'] = tt/per  # charging cable with sparks flowing in, one cycle per loop
    return P

def pose_offline(t):
    """No signal: hand shading its eyes, scanning left and right, a little worried. 4 s loop."""
    P = base(); per = 4.0; tt = t % per; ph = tt/per*TAU
    scan = math.sin(ph)
    P['lean'] = 0.12*scan; P['lookX'] = 0.9*scan; P['lookY'] = -0.2
    P['smile'] = -0.25; P['blink'] = blinkOf(tt, per, 1.6)
    P['armR'] = (0.35, -1.0, 1.55); P['armL'] = (.42, .18)
    P['ant'] = 0.5*math.sin(ph*2)
    P['y'] = 1.0*abs(math.sin(ph*2))
    P['status'] = ('#6b7280', 0.25 + 0.5*(1 if (tt % 1.0) < 0.15 else 0), 0)
    return P

def pose_error(t):
    """Something broke: swirl eyes, swaying dizzily (the watch adds circling stars). 2.375 s loop."""
    P = base(); per = 2.375; tt = t % per; ph = tt/per*TAU  # 57 frames: a whole number at 24 fps
    P['eye'] = 'swirl'; P['swirl_rot'] = ph*3
    P['lean'] = 0.14*math.sin(ph); P['y'] = 0.6*abs(math.cos(ph))
    P['smile'] = -0.3; P['mouth'] = 0.0
    P['armL'] = (0.9 + 0.3*math.sin(ph), 0.6); P['armR'] = (0.9 - 0.3*math.sin(ph), 0.6)
    P['ant'] = -0.4*math.sin(ph)
    P['status'] = ('#ff3b30', 0.15 + 0.85*(1 if math.sin(ph*5) > 0.6 else 0), 0)
    return P

def pose_home(t):
    """Smart home: reaches up and pulls the light cord, the bulb lights the room, then off again. 4 s loop."""
    P = base(); per = 4.0; tt = t % per; ph = tt/per*TAU
    P['sq'] += 0.012*math.sin(ph*2)
    def pull_at(t0):
        return math.sin(math.pi*seg(tt, t0, t0+0.35))
    p1 = pull_at(0.6); p2 = pull_at(2.6)
    pull = max(p1, p2)
    on = 1.0 if 0.8 <= tt < 2.8 else 0.0
    reach = max(seg(tt, 0.2, 0.55)*(1-seg(tt, 1.1, 1.4)), seg(tt, 2.2, 2.55)*(1-seg(tt, 3.1, 3.4)))
    bead = Vector((1.0-0.05, -0.62, 2.5-0.06*pull-1.05-0.22*pull))
    rest = Vector((0.75, -0.55, 0.62))
    P['armR'] = tuple(rest.lerp(bead, ease(reach)))
    P['lookX'] = 0.55; P['lookY'] = -0.8*reach - 0.3
    P['lean'] = 0.05*reach
    P['y'] = -2.0*pull
    if 0.95 < tt < 2.2:
        P['eye'] = 'happy'; P['mouth'] = 0.35; P['lookY'] = -0.2
    P['bulb'] = dict(pull=pull, on=on)
    P['status'] = ('#ffd24a', 0.4 + 0.5*on, 0)
    return P

def pose_hero(t=0.0):
    P = base(); P['armL'] = (.55, .35); P['armR'] = (.62, .25); P['lean'] = .03; P['smile'] = .9
    return P

class Antenna:
    def __init__(self): self.th = 0; self.v = 0; self.px = None; self.pvx = 0
    def step(self, P, dt):
        bx = 77*math.sin(P['lean'])
        if self.px is None: self.px = bx
        vx = (bx-self.px)/dt; ax = (vx-self.pvx)/dt; self.px = bx; self.pvx = vx
        acc = -90*(self.th-(P['ant']-P['lean']*.4)) - 7*self.v - cl(ax, -4000, 4000)*.006
        self.v += acc*dt; self.th = cl(self.th+self.v*dt, -1.2, 1.2)
        return self.th

# ---------------------------------------------------------------- transitions
# Every loop clip starts at frame 0 and can be left at a few "exit" frames. A transition plays
#   A until its next exit -> A__outK (blends to A's hub) -> [glasses_on/off] -> B__in (hub to B) -> B
# so no two frames shown back to back are ever far apart. Hubs: N (idle, no glasses) and G (glasses).
BRIDGE_FRAMES = 8          # 1/3 s at 24 fps
EXIT_EVERY = 0.5           # seconds between exit frames of a loop
HUB_N = lambda: pose_idle_wave(0.0)
HUB_G = lambda: pose_glasses_idle(0.0)
GLASSES = {'glasses_idle', 'think', 'typing', 'read', 'cal_in', 'cal'}
LOOPS = dict(idle=7.0, wake=1.5, listen=4.0, speak=4.8, confused=3.0, approve=2.6, resume=2.6, done=1.875,
             glasses_idle=6.0, think=3.0, typing=3.0, read=5.0, cal=7.2, home=4.0, battlow=3.0,
             charge=2.0, offline=4.0, error=2.375, rest=9.0)
PROPS = ('letter', 'cal', 'bulb', 'qmark', 'sign', 'laptop', 'cable')

def arm_pts(P, side):
    """Elbow and hand of one arm, as Kip.apply places them."""
    sg = -1 if side == 'L' else 1
    spec = P['armL'] if side == 'L' else P['armR']
    if isinstance(spec, dict): return Vector(spec['e']), Vector(spec['h'])
    S = Vector((sg*0.80, -0.30, 0.86)); L1, L2 = 16*U*1.05, 15*U*1.05
    if len(spec) == 3 or spec == 'G':
        if spec == 'G':
            G = P.get('glasses') or {}
            T = Vector((0, -0.93, 1.30)) + Vector(G.get('off', (0, 0, 0))) + Vector((sg*0.56, -0.02, -0.02))
        else: T = Vector(spec)
        return ik(S, T, L1, L2, Vector((sg*1.0, 0.2, -0.7)))
    a1, a2 = spec; fw = P['fwdL'] if side == 'L' else P['fwdR']
    e = S + Vector((sg*L1*math.sin(a1), -0.06 - 0.5*fw, -L1*math.cos(a1)))
    return e, e + Vector((sg*L2*math.sin(a1+a2), -0.08 - 0.6*fw, -L2*math.cos(a1+a2)))

def _lerp_any(a, b, k):
    if isinstance(a, (int, float)) and isinstance(b, (int, float)) and not isinstance(a, bool): return lerp(a, b, k)
    if isinstance(a, tuple) and isinstance(b, tuple) and len(a) == len(b) and all(isinstance(x, (int, float)) for x in a + b):
        return tuple(lerp(x, y, k) for x, y in zip(a, b))
    if isinstance(a, dict) and isinstance(b, dict):
        return {n: (_lerp_any(a[n], b[n], k) if n in a and n in b else (a if n in a else b)[n]) for n in set(a) | set(b)}
    return a if k < 0.5 else b

def _status(P):
    return P['status'] or ('#5fd3c6', 0.6, 0)

def blend(A, B, k):
    """Pose between A (k=0) and B (k=1). Props only one side has grow or shrink; eyes swap behind a blink."""
    k = cl(k, 0.0, 1.0); P = base()
    for n in set(A) | set(B):
        if n in ('armL', 'armR', 'status', 'eye', 'pscale', 'glasses') or n in PROPS: continue
        if n in A and n in B: P[n] = _lerp_any(A[n], B[n], k)
        else: P[n] = A.get(n, B.get(n))
    for side in ('L', 'R'):
        ea, ha = arm_pts(A, side); eb, hb = arm_pts(B, side)
        P['arm' + side] = dict(e=tuple(ea.lerp(eb, k)), h=tuple(ha.lerp(hb, k)))
    ca, la, xa = _status(A); cb, lb, xb = _status(B)
    ra, rb = hexlin(ca), hexlin(cb)
    mix = [lerp(ra[i], rb[i], k) for i in range(3)]
    srgb = lambda v: (v*12.92 if v <= 0.0031308 else 1.055*v**(1/2.4) - 0.055)
    P['status'] = ('#%02x%02x%02x' % tuple(int(cl(srgb(v), 0, 1)*255 + 0.5) for v in mix), lerp(la, lb, k), lerp(xa, xb, k) if xa > 0 and xb > 0 else (xa if k < 0.5 else xb))
    if A['eye'] != B['eye']:
        P['eye'] = A['eye'] if k < 0.5 else B['eye']
        P['blink'] = max(P['blink'], 1 - abs(k - 0.5)/0.22) if abs(k - 0.5) < 0.22 else P['blink']
    else: P['eye'] = A['eye']
    ga, gb = A.get('glasses'), B.get('glasses')
    P['glasses'] = _lerp_any(ga, gb, k) if ga is not None and gb is not None else (ga if k < 0.5 else gb)
    sc = {}
    absent = lambda v: v is None or v is False
    for n in PROPS:
        va, vb = A.get(n), B.get(n)
        if absent(va) and absent(vb): P[n] = False if n == 'laptop' else None; continue
        if not absent(va) and not absent(vb): P[n] = _lerp_any(va, vb, k); continue
        P[n] = vb if absent(va) else va
        sc[n] = ease(k) if absent(va) else ease(1 - k)
        sc[n] *= (B if absent(va) else A).get('pscale', {}).get(n, 1.0)
    P['pscale'] = sc
    return P

def hub_of(clip): return HUB_G if clip in GLASSES else HUB_N

# exits moved a few frames off a blink or a page flip, where leaving would show a tiny tick
EXIT_NUDGE = {('typing', 4): 3, ('cal', 8): 3}

def exits(clip):
    """Exit times of a loop clip, in seconds; each one is an exact frame."""
    n = max(1, round(LOOPS[clip]/EXIT_EVERY))
    return [(round(i*LOOPS[clip]/n*24) + EXIT_NUDGE.get((clip, i), 0))/24 for i in range(n)]

def bridge_out(clip, t_exit):
    """Leaves CLIP at t_exit and settles into its hub over BRIDGE_FRAMES frames (A keeps moving meanwhile)."""
    fn, hub = POSES[clip], hub_of(clip)
    def pose(t):  # t: seconds since the exit frame
        k = (t*24 + 1)/(BRIDGE_FRAMES + 1)
        return blend(fn(t_exit + t), hub(), ease(k))
    return pose

def bridge_in(clip):
    """Leaves the hub and arrives at CLIP's frame 0 (B already moving, so its motion carries on)."""
    fn, hub = POSES[clip], hub_of(clip)
    T = BRIDGE_FRAMES/24
    def pose(t):
        k = (t*24 + 1)/(BRIDGE_FRAMES + 1)
        return blend(hub(), fn(t - T), ease(k))  # last frame is B(-1/24), right before B's frame 0
    return pose

def pinned(fn, dur, start=None, end=None, ramp=0.3):
    """A one-shot whose first and last moments are eased onto hub poses, so it joins them exactly."""
    def pose(t):
        P = fn(t)
        if start is not None and t < ramp: P = blend(start(), P, ease(t/ramp))
        if end is not None and t > dur - ramp: P = blend(P, end(), ease((t - (dur - ramp))/ramp))
        return P
    return pose

POSES = dict(wave=pose_idle_wave, rest=pose_rest, notify=pose_notify, glasses_on=pose_glasses_on,
             glasses_idle=pose_glasses_idle, glasses_off=pose_glasses_off, glasses_demo=pose_glasses_demo, typing=pose_typing, idle=pose_idle_wave, wake=pose_wake, listen=pose_listen,
             speak=pose_speak, confused=pose_confused, approve=pose_approve, resume=pose_resume, done=pose_done,
             think=pose_think, read=pose_read, cal_in=pose_cal_in, cal=pose_cal, battlow=pose_battlow,
             charge=pose_charge, offline=pose_offline, error=pose_error, home=pose_home)
# One-shots that join hubs: glasses_on N->G, glasses_off G->N, cal_in G->cal, notify N->N.
POSES['glasses_on'] = pinned(pose_glasses_on, GLASS_DUR, HUB_N, HUB_G)
POSES['glasses_off'] = pinned(pose_glasses_off, 1.15, HUB_G, HUB_N)
POSES['cal_in'] = pinned(pose_cal_in, 1.4, HUB_G, None)
POSES['notify'] = pinned(pose_notify, 4.4, HUB_N, HUB_N)

def register_bridges():
    """Adds <clip>__in and <clip>__out<i> poses; returns {name: frames}."""
    out = {}
    for c in LOOPS:
        POSES[c + '__in'] = bridge_in(c); out[c + '__in'] = BRIDGE_FRAMES
        for i, te in enumerate(exits(c)):
            POSES[f'{c}__out{i}'] = bridge_out(c, te); out[f'{c}__out{i}'] = BRIDGE_FRAMES
    return out
BRIDGES = register_bridges()
CLIP_DURS = dict(LOOPS, glasses_on=1.9, glasses_off=1.15, cal_in=1.4, notify=4.4)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('mode'); ap.add_argument('--view', default='front'); ap.add_argument('--pose', default='hero')
    ap.add_argument('--t', type=float, default=1.9); ap.add_argument('--out', default='/tmp/kip.png')
    ap.add_argument('--outdir', default='/tmp/kipanim'); ap.add_argument('--res', type=int, default=900)
    ap.add_argument('--spp', type=int, default=128); ap.add_argument('--start', type=int, default=0)
    ap.add_argument('--end', type=int, default=-1); ap.add_argument('--fps', type=int, default=24)
    ap.add_argument('--t0', type=float, default=0.6); ap.add_argument('--dur', type=float, default=3.8)
    ap.add_argument('--transparent', action='store_true'); ap.add_argument('--status', default='idle'); ap.add_argument('--gpu', action='store_true'); ap.add_argument('--lite', action='store_true'); ap.add_argument('--step', type=int, default=1)
    a = ap.parse_args()
    if a.mode == 'bridges':
        for n in BRIDGES: print(n)
        return
    if a.mode == 'manifest':
        # kip3d/bridges.txt for the launcher: '<bridge> in <clip>' or '<bridge> out <clip> <exit frame>'
        lines = []
        for c in LOOPS:
            lines.append(f'{c}__in in {c}')
            for i, te in enumerate(exits(c)): lines.append(f'{c}__out{i} out {c} {round(te*24)}')
        with open(a.out, 'w') as fh: fh.write('\n'.join(lines) + '\n')
        return
    global LITE
    LITE = a.lite
    kip = Kip()
    if a.gpu:
        prefs = bpy.context.preferences.addons['cycles'].preferences
        prefs.compute_device_type = 'METAL'
        prefs.get_devices()
        for d in prefs.devices: d.use = (d.type == 'METAL')
        kip.sc.cycles.device = 'GPU'
        print('GPU devices:', [(d.name, d.type, d.use) for d in prefs.devices])
    if a.transparent:
        kip.sc.render.film_transparent = True; kip.floor.is_shadow_catcher = True
        kip.sc.render.image_settings.color_mode = 'RGBA'
    if a.mode == 'still':
        kip.set_camera(a.view)
        if a.pose in POSES:
            fn = POSES[a.pose]
            ant = Antenna(); th = 0
            for i in range(int(a.t*60)): th = ant.step(fn(i/60), 1/60)
            P = fn(a.t)
        else:
            P = pose_hero(); th = -0.12
        kip.apply(P, th)
        st = dict(off=('#5fd3c6', 0.0, 0), idle=('#5fd3c6', 0.6, 0), notify=('#ff4f9a', 1.0, 0.35))[a.status]
        kip.set_status(*(P['status'] or st))
        kip.render(a.out, a.res, a.spp)
    elif a.mode == 'tips':
        # Antenna ball position in each exported frame (every --step'th frame, as export_assets.py), no rendering.
        # Writes x y r per line, as fractions of the frame (origin top-left), for tinting the status light.
        # --pose ALL writes <outdir>/<clip>/tips.txt for every clip and bridge folder that exists there.
        from bpy_extras.object_utils import world_to_camera_view
        kip.set_camera(a.view); r = kip.sc.render; r.resolution_x = r.resolution_y = a.res
        cam = kip.sc.camera; dg = bpy.context.evaluated_depsgraph_get()
        def track(name, dur):
            n = int(dur*a.fps); ant = Antenna(); th = 0; sub = 4; dt = 1/(a.fps*sub)
            fn = POSES[name]; lines = []
            for i in range(120): th = ant.step(fn(a.t0 - 2 + i/60), 1/60)
            for f in range(n):
                t = a.t0 + f/a.fps
                for j in range(sub): th = ant.step(fn(t + j*dt), dt)
                if f % a.step: continue
                P = fn(t); kip.apply(P, th); dg.update()
                m = kip.ball.matrix_world; c = m.translation
                edge = c + cam.matrix_world.to_3x3().normalized() @ Vector((0.155*m.to_scale().x, 0, 0))
                pc = world_to_camera_view(kip.sc, cam, c); pe = world_to_camera_view(kip.sc, cam, edge)
                lines.append(f'{pc.x:.4f} {1-pc.y:.4f} {abs(pe.x-pc.x):.4f}')
            return '\n'.join(lines) + '\n'
        if a.pose == 'ALL':
            jobs = dict(CLIP_DURS); jobs.update({b: BRIDGE_FRAMES/24 + 0.01 for b in BRIDGES})
            for name, dur in jobs.items():
                d = os.path.join(a.outdir, name)
                if os.path.isdir(d):
                    with open(os.path.join(d, 'tips.txt'), 'w') as fh: fh.write(track(name, dur))
                    print('tips', name, flush=True)
        else:
            with open(a.out, 'w') as fh: fh.write(track(a.pose, a.dur))
    else:
        kip.set_camera(a.view)
        os.makedirs(a.outdir, exist_ok=True)
        n = int(a.dur*a.fps); end = n if a.end < 0 else a.end
        ant = Antenna(); th = 0; sub = 4; dt = 1/(a.fps*sub)
        # warm up the spring
        fn = POSES[a.pose]
        for i in range(120): th = ant.step(fn(a.t0 - 2 + i/60), 1/60)
        for f in range(n):
            t = a.t0 + f/a.fps
            for j in range(sub): th = ant.step(fn(t + j*dt), dt)
            if f < a.start or f >= end: continue
            if os.path.exists(os.path.join(a.outdir, f'f{f:04d}.png')): continue
            P = fn(t); kip.apply(P, th)
            kip.set_status(*(P['status'] or ('#5fd3c6', 0.6, 0)))
            kip.render(os.path.join(a.outdir, f'f{f:04d}.png'), a.res, a.spp)

if __name__ == '__main__':
    main()
