"""Plays rendered Kip clips back-to-back the way the watch launcher will, and writes a video.

It mirrors the launcher's playback rules (see CLIPS / STATES):
  * every state maps to a clip; looping clips loop, one-shot clips play once then hand over
  * entering a glasses state from a non-glasses state plays glasses_on first;
    leaving one plays glasses_off first; calendar plays cal_in before the cal loop
  * clip changes crossfade over 0.38 s, the same blend the 2D renderer uses
  * the face: true black, round 466 px screen, dim bezel ring, clock on top, status line under Kip

Usage (from tools/kip3d, frames in out_watch/<clip>/fNNNN.png with alpha):
  python watch_preview.py --frames out_watch --out out_watch/kip_watch_demo.mp4 \
      --seq "rest:3 nudge:4.4 idle:3 listen:3 think:3 email:4 done:2 idle:2 battlow:3 charge:3 rest:3"
"""
import argparse, glob, os, subprocess, sys
from PIL import Image, ImageDraw, ImageFont

FPS = 24
BLEND = 0.38
SIZE = 466

# clip name, loops?, uses glasses?
CLIPS = {
    'idle': (True, False), 'wake': (True, False), 'listen': (True, False), 'speak': (True, False),
    'confused': (True, False), 'approve': (True, False), 'done': (True, False),
    'glasses_on': (False, True), 'glasses_idle': (True, True), 'glasses_off': (False, False),
    'think': (True, True), 'typing': (True, True), 'read': (True, True),
    'cal_in': (False, True), 'cal': (True, True), 'home': (True, False),
    'battlow': (True, False), 'charge': (True, False), 'offline': (True, False), 'error': (True, False),
    'rest': (True, False), 'notify': (False, False),
}
# launcher state id -> (clip sequence; the last one is held/looped), status line
STATES = {
    'idle': (['idle'], 'Hi'), 'wake': (['wake'], 'Yes?'), 'listen': (['listen'], 'Listening'),
    'speak': (['speak'], 'Speaking'), 'confused': (['confused'], 'Say again?'),
    'approve': (['approve'], 'Send it?'), 'done': (['done'], 'Done'),
    'think': (['think'], 'Thinking'), 'email': (['typing'], 'Writing an email'),
    'search': (['typing'], 'Searching'), 'note': (['typing'], 'Noting it down'),
    'task': (['typing'], 'Working on it'), 'read': (['read'], 'Reading'),
    'cal': (['cal_in', 'cal'], 'Checking your calendar'), 'home': (['home'], 'Lights on'),
    'nudge': (['notify', 'idle'], 'Something for you'), 'battlow': (['battlow'], 'Battery low'),
    'charge': (['charge'], 'Charging'), 'offline': (['offline'], 'No signal'),
    'error': (['error'], 'Something broke'), 'rest': (['rest'], ''), 'ambient': (['rest'], ''),
}

class Clip:
    def __init__(self, root, name):
        self.files = sorted(glob.glob(os.path.join(root, name, 'f*.png')))
        if not self.files: raise SystemExit(f'no frames for clip {name} in {root}/{name}')
        self.loop = CLIPS[name][0]; self.name = name; self.cache = {}
    @property
    def dur(self): return len(self.files)/FPS
    def frame(self, t):
        i = int(t*FPS)
        i = i % len(self.files) if self.loop else min(i, len(self.files)-1)
        if i not in self.cache:
            self.cache = {k: v for k, v in self.cache.items() if abs(k-i) < 4}
            self.cache[i] = Image.open(self.files[i]).convert('RGBA')
        return self.cache[i]

def font(px):
    for f in ['/System/Library/Fonts/Supplemental/Arial Rounded Bold.ttf', '/System/Library/Fonts/Helvetica.ttc',
              '/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf']:
        if os.path.exists(f): return ImageFont.truetype(f, px)
    return ImageFont.load_default()

def face(sprite, status, clock, f_clock, f_status):
    s = SIZE; img = Image.new('RGBA', (s, s), (0, 0, 0, 255)); d = ImageDraw.Draw(img)
    u = s/200
    d.ellipse([(100-94)*u, (100-94)*u, (100+94)*u, (100+94)*u], outline=(21, 21, 21, 255), width=max(2, int(3*u)))
    d.text((100*u, 22*u), clock, fill=(207, 207, 207, 255), font=f_clock, anchor='mm')
    if sprite is not None:
        h = int(160*u); sp = sprite.resize((h, h), Image.LANCZOS)
        img.alpha_composite(sp, (int(100*u - h/2), int(96*u - h/2)))
    if status: d.text((100*u, 177*u), status, fill=(233, 233, 233, 255), font=f_status, anchor='mm')
    mask = Image.new('L', (s, s), 0); ImageDraw.Draw(mask).ellipse([0, 0, s-1, s-1], fill=255)
    out = Image.new('RGB', (s, s), (0, 0, 0)); out.paste(img.convert('RGB'), (0, 0), mask)
    return out

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--frames', default='out_watch'); ap.add_argument('--out', default='out_watch/kip_watch_demo.mp4')
    ap.add_argument('--seq', default='rest:3 nudge:4.4 idle:3 listen:3 think:3 email:4 done:2 idle:2 battlow:3 charge:3 rest:3')
    ap.add_argument('--clock', default='10:09')
    a = ap.parse_args()
    seq = [(x.split(':')[0], float(x.split(':')[1])) for x in a.seq.split()]
    clips = {}
    def get(n):
        if n not in clips: clips[n] = Clip(a.frames, n)
        return clips[n]
    # timeline: list of segments (clip, length, status); one-shots play their full length
    segs = []; glasses = False
    for state, secs in seq:
        names, status = STATES[state]
        wants = CLIPS[names[0]][1]
        pre = ['glasses_on'] if (wants and not glasses) else (['glasses_off'] if (glasses and not wants) else [])
        for n in pre + names[:-1]:
            segs.append((n, get(n).dur, status if n not in ('glasses_on', 'glasses_off') else segs[-1][2] if segs else status))
        last = names[-1]
        held = secs if CLIPS[last][0] else get(last).dur
        segs.append((last, held, status)); glasses = CLIPS[last][1]
    f_clock = font(int(9*SIZE/200)); f_status = font(int(8.5*SIZE/200))
    tmp = a.out + '.frames'; os.makedirs(tmp, exist_ok=True)
    n = 0; prev = None
    for idx, (name, length, status) in enumerate(segs):
        clip = get(name); frames = int(round(length*FPS))
        for i in range(frames):
            t = i/FPS
            sp = clip.frame(t)
            if prev is not None and t < BLEND:
                k = t/BLEND; k = 2*k*k if k < .5 else 1-((-2*k+2)**2)/2
                pc, pt = prev
                sp = Image.blend(pc.frame(pt + t), sp, k)
            face(sp, status, a.clock, f_clock, f_status).save(os.path.join(tmp, f'{n:05d}.png')); n += 1
        prev = (clip, length)
    subprocess.run(['ffmpeg', '-nostdin', '-y', '-loglevel', 'error', '-framerate', str(FPS), '-i', os.path.join(tmp, '%05d.png'),
                    '-c:v', 'libx264', '-pix_fmt', 'yuv420p', '-crf', '18', a.out], check=True)
    gif = os.path.splitext(a.out)[0] + '.gif'
    subprocess.run(['ffmpeg', '-nostdin', '-y', '-loglevel', 'error', '-i', a.out, '-vf',
                    'fps=15,scale=320:-1:flags=lanczos,split[x][y];[x]palettegen[p];[y][p]paletteuse', gif], check=True)
    print('wrote', a.out, gif, n, 'frames')

if __name__ == '__main__':
    main()
