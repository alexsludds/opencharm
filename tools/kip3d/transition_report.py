"""Draws transition_test.py's result: a from-clip x to-state grid, before and after the bridges.

    python transition_report.py report/transitions.json report/transitions.png
"""
import json, sys
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
from matplotlib.colors import ListedColormap, BoundaryNorm

rows = json.load(open(sys.argv[1])); out = sys.argv[2]
LABEL = {'notify+idle': 'nudge', 'cal_in+cal': 'calendar', 'rest': 'rest', 'typing': 'typing'}
srcs = list(dict.fromkeys(r['src'] for r in rows))
cols = sorted({(r['dst'], r['urgent']) for r in rows}, key=lambda c: (c[1], c[0]))
cname = [('⚡ ' if u else '') + LABEL.get(d, d) + (' (mute)' if u and d == 'rest' else '') for d, u in cols]
# ordinal bins: smooth / slight / clear / big jump  (seam vs. Kip's own motion around it)
bins = [0, 1.5, 3, 6, 1e9]
cmap = ListedColormap(['#cce3fd', '#84b9f3', '#2370cd', '#0e3d7e']); norm = BoundaryNorm(bins, 4)
fig, axes = plt.subplots(1, 2, figsize=(17, 8.6), dpi=130)
for ax, key, title in [(axes[0], 'before', 'Before: cut straight to the next clip'),
                       (axes[1], 'after', 'After: bridges (⚡ = instant squash cut)')]:
    import numpy as np
    M = np.full((len(srcs), len(cols)), np.nan)
    for r in rows:
        v = r[key]
        if v is not None: M[srcs.index(r['src']), cols.index((r['dst'], r['urgent']))] = v
    ax.imshow(np.ma.masked_invalid(M), cmap=cmap, norm=norm, aspect='auto')
    for i in range(len(srcs)):
        for j in range(len(cols)):
            v = M[i, j]
            if np.isnan(v):
                if srcs[i] == cols[j][0] and not cols[j][1]: ax.text(j, i, '·', ha='center', va='center', color='#9a9a9a', fontsize=8)
                else: ax.text(j, i, '?', ha='center', va='center', color='#9a9a9a', fontsize=7)
            elif v > 1.5:
                ax.text(j, i, f'{v:.0f}', ha='center', va='center', fontsize=6.5, color='white' if v > 3 else '#1b1b1b')
    ax.set_xticks(range(len(cols))); ax.set_xticklabels(cname, rotation=60, ha='right', fontsize=8)
    ax.set_yticks(range(len(srcs))); ax.set_yticklabels(srcs, fontsize=8)
    ax.set_xticks(np.arange(-.5, len(cols)), minor=True); ax.set_yticks(np.arange(-.5, len(srcs)), minor=True)
    ax.grid(which='minor', color='white', linewidth=2); ax.tick_params(which='minor', length=0)
    for s in ax.spines.values(): s.set_visible(False)
    n = int(np.nansum(M > 1.5)); tot = int(np.sum(~np.isnan(M)))
    ax.set_title(f'{title}\n{n} of {tot} transitions jump', fontsize=11, loc='left')
    ax.set_xlabel('to (state, via its clip)', fontsize=9); ax.set_ylabel('from (clip playing)', fontsize=9)
from matplotlib.patches import Patch
fig.legend(handles=[Patch(color=c, label=l) for c, l in zip(cmap.colors, ['smooth (seam ≤ 1.5× Kip\'s own motion)', 'slight jump (1.5–3×)', 'clear jump (3–6×)', 'big jump (> 6×)'])],
           loc='lower center', ncol=4, frameon=False, fontsize=9)
fig.text(0.01, 0.005, 'Worst seam over every frame the old clip could be left at. Numbers: how many times bigger the jump is than the motion around it.  · same clip, ? not rendered yet',
         fontsize=7.5, color='#555')
plt.tight_layout(rect=(0, 0.06, 1, 1)); plt.savefig(out)
print('wrote', out)
