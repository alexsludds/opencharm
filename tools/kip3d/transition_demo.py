"""Side-by-side video of a run of state changes: the old squash cut (left) and the bridges (right).

    python transition_demo.py --assets ../../app/src/main/assets/kip3d --out demo.mp4

Built from the app's own frames, following Kip3D's playback rules.
"""
import argparse, math, os, subprocess, tempfile
from PIL import Image, ImageDraw, ImageFont
from transition_test import STATES, GLASSES, Frames

RUN = [('idle', 2.0), ('listen', 2.2), ('think', 2.2), ('email', 2.6), ('approve', 2.2), ('speak', 2.4),
       ('idle', 1.6), ('nudge', 4.6), ('cal', 3.0), ('charge', 2.4), ('ambient', 2.6), ('wake', 1.6), ('idle', 1.4)]
FPS, DUCK, SPRING, FEET = 24, 0.125, 0.34, 0.80


def load_paths(root):
    import glob
    return lambda c: sorted(glob.glob(os.path.join(root, c, '*.webp')))


def bridged(P, man, run):
    """Frame list (clip, index) the bridge route shows."""
    out = []; cur, i = None, 0
    pending = []                     # clips queued after the current one
    for state, hold in run:
        seq = STATES[state]; n = int(hold*FPS)
        if cur is None:
            cur, i = seq[0], 0; pending = seq[1:]
        else:
            # leave the current loop at its next exit (or after the queued one-shots/bridges)
            chain = []
            if cur in man and not pending:
                exits = sorted(man[cur]['out'])
                L = len(P(cur))
                e, ob = next(((e, b) for e, b in exits if e >= i % L), (exits[0][0] + L, exits[0][1]))
                while i % L != e % L: out.append((cur, i % L)); i += 1
                chain.append(ob); hubg = cur in GLASSES
            else:
                chain += [c for c in pending if c not in man]   # finish one-shots
                hubg = (chain[-1] if chain else cur) in GLASSES
            wants = seq[0] in GLASSES
            if wants and not hubg: chain.append('glasses_on')
            if hubg and not wants: chain.append('glasses_off')
            if seq[0] in man: chain.append(man[seq[0]]['in'])
            for c in chain:
                for k in range(len(P(c))): out.append((c, k))
            cur, i = seq[0], 0; pending = seq[1:]
        start = len(out)
        while len(out) - start < n:
            L = len(P(cur))
            if cur not in man and i >= L and pending:   # one-shot ends: hand over
                cur, i = pending[0], 0; pending = pending[1:]; continue
            out.append((cur, i % L if cur in man else min(i, L-1))); i += 1
    return out


def cut(P, man, run):
    """Frame list with squash factors for the old behaviour."""
    out = []; cur, i, pending = None, 0, []
    for state, hold in run:
        seq = STATES[state]; n = int(hold*FPS)
        if cur is not None:
            for k in range(int(DUCK*FPS)):
                L = len(P(cur)); out.append((cur, i % L, 0.18*(k/(DUCK*FPS))**2)); i += 1
            wearing = cur in GLASSES; wants = seq[0] in GLASSES
            pre = ['glasses_on'] if wants and not wearing else ['glasses_off'] if wearing and not wants else []
            seq = pre + seq
        cur, i, pending = seq[0], 0, seq[1:]
        start = len(out); t0 = len(out)
        while len(out) - start < n:
            L = len(P(cur))
            if cur not in man and i >= L and pending:
                cur, i = pending[0], 0; pending = pending[1:]; continue
            u = (len(out) - t0)/FPS
            sq = 0.18*(1-u/SPRING)*math.cos(u/SPRING*7)*(1-u/SPRING) if u < SPRING and start > 0 else 0.0
            out.append((cur, i % L if cur in man else min(i, L-1), sq)); i += 1
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--assets', required=True); ap.add_argument('--out', default='demo.mp4')
    a = ap.parse_args()
    P = load_paths(a.assets)
    man = {}
    for line in open(os.path.join(a.assets, 'bridges.txt')):
        f = line.split()
        if f[1] == 'in': man.setdefault(f[2], {'out': []})['in'] = f[0]
        else: man.setdefault(f[2], {'out': []})['out'].append((int(f[3]), f[0]))
    A = cut(P, man, RUN); B = bridged(P, man, RUN)
    labels = []
    for s, h in RUN: labels += [s]*int(h*FPS)
    n = min(len(A), len(B)); S = 360
    try: font = ImageFont.truetype('/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf', 18)
    except Exception: font = ImageFont.load_default()
    tmp = tempfile.mkdtemp()
    cache = {}
    def img(c, k):
        key = (c, k)
        if key not in cache:
            if len(cache) > 400: cache.clear()
            cache[key] = Image.open(P(c)[k]).convert('RGBA').resize((S, S), Image.LANCZOS)
        return cache[key]
    for f in range(n):
        frame = Image.new('RGB', (2*S, S + 40), (0, 0, 0))
        for col, (c, k, *sq) in enumerate([A[f], B[f]]):
            im = img(c, k); s = sq[0] if sq else 0.0
            if s:
                w, h = int(S*(1 + s*0.6)), int(S*(1 - s))
                im = im.resize((w, h)); x = col*S + (S - w)//2; y = int(S*FEET - h*FEET)
            else: x, y = col*S, 0
            frame.paste(im, (x, y + 40), im)
        d = ImageDraw.Draw(frame)
        d.text((12, 10), 'Before: cut', fill=(200, 200, 200), font=font)
        d.text((S + 12, 10), 'After: bridges', fill=(200, 200, 200), font=font)
        st = labels[min(f, len(labels)-1)]
        d.text((2*S - 12 - d.textlength(st, font=font), 10), st, fill=(120, 200, 255), font=font)
        frame.save(os.path.join(tmp, f'{f:05d}.png'))
    subprocess.run(['ffmpeg', '-nostdin', '-y', '-loglevel', 'error', '-framerate', str(FPS), '-i', os.path.join(tmp, '%05d.png'),
                    '-c:v', 'libx264', '-crf', '18', '-pix_fmt', 'yuv420p', a.out], check=True)
    print('wrote', a.out, n, 'frames')


if __name__ == '__main__':
    main()
