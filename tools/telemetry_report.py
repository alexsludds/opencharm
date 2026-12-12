#!/usr/bin/env python3
"""Summarises Kip's battery and performance log (the .jsonl files tools/telemetry.sh pulls).

  python3 tools/telemetry_report.py telemetry-20261212-1500/log [--days 7]

Prints, per day and overall:
  * battery used per hour with the screen on, with it off, and overall (off the charger)
  * how long each feature was active (screen, animation, mic, speech, music)
  * Kip's frame rate, dropped frames, draw and decode times
  * CPU use, memory peaks, data sent and received, temperature
  * events: starts, crashes, installs
No third-party packages needed.
"""
import argparse, collections, datetime as dt, glob, json, os, sys


def load(path, days):
    files = sorted(glob.glob(os.path.join(path, '*.jsonl')))
    if days: files = files[-days:]
    rows = []
    for f in files:
        with open(f) as fh:
            for line in fh:
                try: rows.append(json.loads(line))
                except ValueError: pass
    rows.sort(key=lambda r: r.get('t', 0))
    return rows


def pct(xs, p):
    if not xs: return None
    xs = sorted(xs); return xs[min(len(xs) - 1, int(len(xs) * p))]


def hms(ms):
    m = int(ms / 60000); return f'{m // 60}h{m % 60:02d}m'


def summarise(rows, title):
    samples = [r for r in rows if 'bat' in r]
    events = [r for r in rows if 'ev' in r]
    out = [f'== {title}']
    if not samples:
        out.append('  no samples'); return out
    # Battery: attribute each drop to the screen state over that interval.
    used = collections.Counter(); spent = collections.Counter()
    for a, b in zip(samples, samples[1:]):
        if a.get('status') != 'discharging' or b.get('status') != 'discharging': continue
        ms = b['t'] - a['t']; drop = a['bat'] - b['bat']
        if ms <= 0 or ms > 12 * 3600e3 or drop < 0: continue
        scr = b.get('on_ms', {}).get('screen', 0) / max(1, b.get('span_ms', ms))
        for k, share in (('screen on', scr), ('screen off', 1 - scr)):
            used[k] += drop * share; spent[k] += ms * share
        used['overall'] += drop; spent['overall'] += ms
    out.append('  battery used per hour (off the charger):')
    for k in ('overall', 'screen on', 'screen off'):
        if spent[k] >= 10 * 60e3:
            out.append(f'    {k:11s} {used[k] / (spent[k] / 3600e3):5.1f} %/h over {hms(spent[k])}')
        else:
            out.append(f'    {k:11s}   n/a (under 10 min of data)')
    if used['overall'] and spent['overall']:
        rate = used['overall'] / (spent['overall'] / 3600e3)
        if rate > 0: out.append(f'    a full charge lasts about {100 / rate:.0f} h at this rate')
    # Features.
    feats = collections.Counter()
    for r in samples: feats.update(r.get('on_ms', {}))
    span = sum(r.get('span_ms', 0) for r in samples)
    out.append(f'  active time (of {hms(span)} logged while awake):')
    for k, v in feats.most_common(): out.append(f'    {k:8s} {hms(v):>7s}  {100 * v / max(1, span):4.1f}%')
    # Frames.
    fr = sum(r.get('frames', 0) for r in samples); dropped = sum(r.get('dropped', 0) for r in samples)
    anim = feats.get('anim', 0)
    if fr:
        buckets = [0] * 6
        for r in samples:
            for i, v in enumerate(r.get('frame_ms', [])): buckets[i] += v
        draws = [r['draw_ms_avg'] for r in samples if 'draw_ms_avg' in r]
        out.append(f'  Kip frames: {fr} drawn, {fr / max(1, anim / 1000):.1f} fps while animating, '
                   f'{dropped} dropped ({100 * dropped / max(1, fr + dropped):.1f}%)')
        out.append('    frame gaps <20/<40/<60/<100/<250/250+ ms: ' + ' / '.join(str(b) for b in buckets))
        out.append(f'    draw time avg {sum(draws) / len(draws):.1f} ms, worst {max(r.get("draw_ms_max", 0) for r in samples):.1f} ms')
    dec = [r for r in samples if 'decodes' in r]
    if dec:
        n = sum(r['decodes'] for r in dec)
        avg = sum(r['decodes'] * r['decode_ms_avg'] for r in dec) / n
        miss = sum(r.get('misses', 0) for r in samples)
        out.append(f'  3D frame decodes: {n}, avg {avg:.1f} ms, worst {max(r["decode_ms_max"] for r in dec):.1f} ms, '
                   f'{miss} shown late')
    # CPU, memory, network, temperature.
    cpu = sum(r.get('cpu_ms', 0) for r in samples)
    out.append(f'  CPU: {cpu / 1000:.0f} s used, {100 * cpu / max(1, span):.1f}% of one core on average, '
               f'busiest minute {max((r.get("cpu_pct", 0) for r in samples), default=0):.0f}%')
    for k, label in (('pss_mb', 'memory (PSS)'), ('heap_mb', 'Java heap'), ('native_mb', 'native heap')):
        xs = [r[k] for r in samples if k in r]
        if xs: out.append(f'  {label}: median {pct(xs, .5):.0f} MB, peak {max(xs):.0f} MB')
    rx = sum(r.get('rx_b', 0) for r in samples); tx = sum(r.get('tx_b', 0) for r in samples)
    out.append(f'  data: {rx / 1e6:.1f} MB down, {tx / 1e6:.1f} MB up')
    nets = collections.Counter(r.get('net') for r in samples)
    out.append('  network samples: ' + ', '.join(f'{k} {v}' for k, v in nets.most_common()))
    temps = [r['temp_c'] for r in samples if r.get('temp_c')]
    if temps: out.append(f'  battery temperature: median {pct(temps, .5):.1f} C, peak {max(temps):.1f} C')
    cur = [r['current_ua'] for r in samples if 'current_ua' in r and r.get('status') == 'discharging']
    if cur: out.append(f'  discharge current: median {abs(pct(cur, .5)) / 1000:.0f} mA (sign depends on the kernel)')
    ev = collections.Counter(r['ev'] for r in events)
    if ev: out.append('  events: ' + ', '.join(f'{k} {v}' for k, v in sorted(ev.items())))
    for r in events:
        if r['ev'] == 'crash':
            out.append(f'    crash at {dt.datetime.fromtimestamp(r["t"] / 1000):%m-%d %H:%M}: {r.get("d", "")}')
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('path'); ap.add_argument('--days', type=int, default=0)
    a = ap.parse_args()
    rows = load(a.path, a.days)
    if not rows: sys.exit(f'no telemetry in {a.path}')
    by_day = collections.defaultdict(list)
    for r in rows: by_day[dt.datetime.fromtimestamp(r['t'] / 1000).date()].append(r)
    lines = []
    for d in sorted(by_day): lines += summarise(by_day[d], str(d))
    if len(by_day) > 1: lines += summarise(rows, f'all {len(by_day)} days')
    print('\n'.join(lines))


if __name__ == '__main__':
    main()
