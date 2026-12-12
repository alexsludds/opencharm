"""Checks every 3D Kip transition for jumps, as the launcher plays them.

    python transition_test.py --assets ../../app/src/main/assets/kip3d --out report/

Any launcher state can preempt any other (Director picks the face by priority), so the graph is
complete. Edges are taken between the clips states map to (Kip3D.STATES): leaving every loop clip
at every frame for every target. For each one this rebuilds the frame sequence Kip3D would show
and measures each seam, i.e. each step where one clip hands over to the next:

  before  the cut used until now: the old clip at that frame, then the new clip's first frame
          (the squash-and-spring that hid some of it is not counted)
  after   the bridge route: loop to its next exit frame, out-bridge, glasses on/off, in-bridge,
          target; urgent states (listen, mute, alarm, approve) squash-cut into their in-bridge

A seam is a jump when the picture changes more than max(FLOOR, RATIO x the motion on either side
of it): a hand-over is invisible when it is no bigger than Kip's own movement around it.
Difference = mean absolute RGBA difference at 96 px, in percent.
"""
import argparse, glob, json, os
import numpy as np
from PIL import Image

STATES = {
    'idle': ['idle'], 'wake': ['wake'], 'listen': ['listen'], 'speak': ['speak'], 'confused': ['confused'],
    'approve': ['approve'], 'done': ['done'], 'think': ['think'], 'email': ['typing'], 'search': ['typing'],
    'note': ['typing'], 'task': ['typing'], 'read': ['read'], 'cal': ['cal_in', 'cal'], 'home': ['home'],
    'nudge': ['notify', 'idle'], 'battlow': ['battlow'], 'charge': ['charge'], 'offline': ['offline'],
    'error': ['error'], 'ambient': ['rest'], 'sleep': ['rest'], 'call': ['speak'], 'music': ['idle'],
    'weather': ['idle'], 'nav': ['think'], 'timer': ['think'], 'alarm': ['wake'], 'auth': ['confused'],
    'mute': ['rest'],
}
URGENT = set()  # mirror Kip3D.URGENT; --urgent listen,mute,alarm,approve to test instant cuts
GLASSES = {'glasses_on', 'glasses_idle', 'think', 'typing', 'read', 'cal_in', 'cal'}
LOOPS = ['idle', 'wake', 'listen', 'speak', 'confused', 'approve', 'done', 'glasses_idle', 'think', 'typing',
         'read', 'cal', 'home', 'battlow', 'charge', 'offline', 'error', 'rest']
FLOOR, RATIO = 1.2, 1.5
SIZE = 96


class Frames:
    def __init__(self, root):
        self.root = root; self.cache = {}

    def __call__(self, name):
        if name not in self.cache:
            fs = sorted(glob.glob(os.path.join(self.root, name, '*.webp')))
            arr = []
            for f in fs:
                a = np.asarray(Image.open(f).convert('RGBA').resize((SIZE, SIZE), Image.BILINEAR), dtype=np.float32)/255
                arr.append(np.concatenate([a[..., :3]*a[..., 3:], a[..., 3:]], -1))
            self.cache[name] = np.stack(arr) if arr else None
        return self.cache[name]


def diff(x, y): return float(np.abs(x - y).mean())*100


def seam(prev2, a, b, next2):
    """Size of the a->b hand-over relative to the motion just before and after it."""
    j = diff(a, b)
    around = max(diff(prev2, a) if prev2 is not None else 0.0, diff(b, next2) if next2 is not None else 0.0)
    return j, j / max(FLOOR/RATIO, around)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--assets', required=True); ap.add_argument('--out', default='report')
    ap.add_argument('--urgent', default='')
    a = ap.parse_args()
    URGENT.update(x for x in a.urgent.split(',') if x)
    F = Frames(a.assets)
    man = {}
    p = os.path.join(a.assets, 'bridges.txt')
    if os.path.exists(p):
        for line in open(p):
            f = line.split()
            if len(f) >= 3 and F(f[0]) is not None:
                if f[1] == 'in': man.setdefault(f[2], {})['in'] = f[0]
                else: man.setdefault(f[2], {}).setdefault('out', []).append((int(f[3]), f[0]))
    targets = {}
    for s, seq in STATES.items(): targets.setdefault((tuple(seq), s in URGENT), []).append(s)
    os.makedirs(a.out, exist_ok=True)
    rows = []
    for A in LOOPS:
        FA = F(A)
        if FA is None: continue
        outs = sorted(man.get(A, {}).get('out', []))
        for (seq, urgent), states in targets.items():
            if seq[-1] == A and len(seq) == 1: continue
            T0 = seq[0]
            hubA, wants = A in GLASSES, T0 in GLASSES
            glass = 'glasses_on' if wants and not hubA else 'glasses_off' if hubA and not wants else None
            worst_b = worst_a = 0.0; jb = ja = 0.0; where_b = where_a = None; missing = []
            for i in range(len(FA)):
                # before: A[i] -> (glasses) -> target frame 0
                first = glass or T0
                Fn = F(first)
                j, r = seam(FA[i-1], FA[i], Fn[0], Fn[1] if len(Fn) > 1 else None)
                if r > worst_b: worst_b, jb, where_b = r, j, f'{A}[{i}] -> {first}[0]'
                # after
                chain = []
                if urgent:
                    start = FA[i]; prev = FA[i-1]
                    tin = man.get(T0, {}).get('in') if T0 in man else None
                    chain = ([tin] if tin else []) + list(seq)
                    if T0 in man and not tin: missing.append(T0 + '__in')
                else:
                    if not outs: missing.append(A + '__out'); break
                    e, ob = next(((e, b) for e, b in outs if e >= i), (outs[0][0] + len(FA), outs[0][1]))
                    k = (e - 1) % len(FA)
                    prev, start = FA[k-1], FA[k]
                    chain = [ob] + ([glass] if glass else [])
                    if T0 in LOOPS:
                        tin = man.get(T0, {}).get('in')
                        if not tin: missing.append(T0 + '__in')
                        else: chain.append(tin)
                    chain += list(seq)
                cur_prev, cur = prev, start
                for c in chain:
                    Fc = F(c)
                    if Fc is None: missing.append(c); break
                    j, r = seam(cur_prev, cur, Fc[0], Fc[1] if len(Fc) > 1 else None)
                    if r > worst_a: worst_a, ja, where_a = r, j, f'{c} entry (from frame {i} of {A})'
                    cur_prev, cur = (Fc[-2] if len(Fc) > 1 else cur), Fc[-1]
                    if c == seq[-1]: break
            rows.append(dict(src=A, dst='+'.join(seq), states=states, urgent=urgent,
                             before=round(worst_b, 2), before_jump=round(jb, 2), before_at=where_b,
                             after=round(worst_a, 2) if not missing else None, after_jump=round(ja, 2), after_at=where_a,
                             missing=sorted(set(missing))))
    json.dump(rows, open(os.path.join(a.out, 'transitions.json'), 'w'), indent=1)
    bad_b = [r for r in rows if r['before'] > RATIO]
    done = [r for r in rows if r['after'] is not None]
    bad_a = [r for r in done if r['after'] > RATIO]
    print(f'{len(rows)} clip-level edges ({sum(len(r["states"]) for r in rows)} state edges counted by target)')
    print(f'before: {len(bad_b)} edges jump (worst seam over {RATIO}x the motion around it)')
    print(f'after:  {len(bad_a)} of {len(done)} measurable edges jump; {len(rows)-len(done)} not measurable yet')
    print(f'        of which instant (squash-cut) edges: {sum(r["urgent"] for r in bad_a)}')
    for r in sorted([r for r in bad_a if not r['urgent']], key=lambda r: -r['after'])[:25]:
        print(f"  {r['src']:>12} -> {r['dst']:<14} {r['after']:5.2f}x ({r['after_jump']:.2f}%) at {r['after_at']}")
    return rows


if __name__ == '__main__':
    main()
