#!/bin/bash
# Usage: bash render_bridges.sh [python] [part] [parts]
# Renders the transition bridges (<clip>__in, <clip>__out<i>) into out_watch/, skipping frames that
# exist. With part/parts (e.g. 0 2 and 1 2) two machines can split the list.
set -e
cd "$(dirname "$0")"
PY=${1:-./venv/bin/python}; PART=${2:-0}; PARTS=${3:-1}
GPU=""; [ "$(uname)" = "Darwin" ] && GPU="--gpu"
i=0
$PY kip.py bridges 2>/dev/null | grep "__" | while read B; do
  if [ $((i % PARTS)) -eq $PART ]; then
    $PY kip.py anim $GPU --lite --transparent --view watch --pose $B --res 320 --spp 16 --t0 0 --dur 0.34 --outdir out_watch/$B < /dev/null > /dev/null 2>&1
    echo "DONE $B $(ls out_watch/$B | wc -l)"
  fi
  i=$((i+1))
done
