#!/bin/bash
# Usage: bash export_tips.sh <assets dir> [python]
# Writes <assets>/<clip>/tips.txt for every clip and bridge folder: the antenna ball's x y radius
# (fractions of the frame, origin top-left) per exported 24 fps frame, computed from the rig without
# rendering. The launcher uses it to tint the status light with a plugin's colour.
set -e
cd "$(dirname "$0")"
ASSETS=$(cd "$1" && pwd); PY=${2:-./venv/bin/python}
$PY kip.py manifest --out "$ASSETS/bridges.txt" 2>/dev/null
$PY kip.py tips --pose ALL --lite --view watch --res 320 --t0 0 --outdir "$ASSETS" < /dev/null 2>/dev/null | grep -c "^tips" | sed 's/$/ clips tracked/'
for d in "$ASSETS"/*/; do
  n=$(wc -l < "$d/tips.txt" 2>/dev/null || echo 0); m=$(ls "$d"*.webp 2>/dev/null | wc -l)
  [ "$n" = "$m" ] || echo "MISMATCH $(basename $d) $n tips, $m frames"
done
