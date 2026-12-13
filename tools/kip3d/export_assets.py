"""Turns rendered clips (out_watch/<clip>/fNNNN.png, 24 fps, alpha) into the launcher's assets:
app/src/main/assets/kip3d/<clip>/NNN.webp at 24 fps, lossy WebP with alpha.

  python export_assets.py --frames out_watch --assets ../app/src/main/assets/kip3d
  bash export_tips.sh ../../app/src/main/assets/kip3d   # then the antenna positions (it wipes clip folders)
"""
import argparse, glob, os, shutil
from PIL import Image

CLIPS = ['idle', 'wake', 'listen', 'speak', 'confused', 'approve', 'resume', 'done', 'glasses_on', 'glasses_idle',
         'glasses_off', 'think', 'typing', 'read', 'cal_in', 'cal', 'home', 'battlow', 'charge',
         'offline', 'error', 'rest', 'notify']

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--frames', default='out_watch'); ap.add_argument('--assets', required=True)
    ap.add_argument('--step', type=int, default=1, help='keep every Nth frame (1 = all 24 fps; must match Kip3D.FPS)')
    ap.add_argument('--quality', type=int, default=75)
    ap.add_argument('--only-bridges', action='store_true', help='export just the bridge clips')
    a = ap.parse_args()
    total = 0
    # transition bridges (<clip>__in, <clip>__outN) rendered by render_bridges.sh
    bridges = sorted(d for d in os.listdir(a.frames) if '__' in d and os.path.isdir(os.path.join(a.frames, d)))
    if a.only_bridges: CLIPS[:] = []
    for c in CLIPS + bridges:
        src = sorted(glob.glob(os.path.join(a.frames, c, 'f*.png')))
        if not src: print('MISSING', c); continue
        if '__' in c and len(src) < 8: print('INCOMPLETE', c); continue
        dst = os.path.join(a.assets, c)
        shutil.rmtree(dst, ignore_errors=True); os.makedirs(dst)
        size = 0
        for i, f in enumerate(src[::a.step]):
            out = os.path.join(dst, f'{i:03d}.webp')
            Image.open(f).convert('RGBA').save(out, 'WEBP', quality=a.quality, method=6)
            size += os.path.getsize(out)
        total += size
        print(f'{c:13s} {len(src[::a.step]):4d} frames {size/1024:7.0f} KB')
    print(f'total {total/1024/1024:.1f} MB')

if __name__ == '__main__':
    main()
