#!/bin/bash
# Usage: bash export_tips.sh <assets dir> [python]
# Writes <assets>/<clip>/tips.txt: the antenna ball's x y radius (fractions of the frame, origin top-left)
# for each exported 24 fps frame, computed from the rig without rendering. The launcher uses it to tint
# the status light with a plugin's colour (Signal blue, WhatsApp green, ...). Covers bridge clips too.
set -e
cd "$(dirname "$0")"
ASSETS=$1; PY=${2:-./venv/bin/python}
{ grep -E "^\s*[a-z_]+ [0-9.]+\s*$" render_all.sh; $PY kip.py bridges 2>/dev/null | grep "__" | sed 's/$/ 0.34/'; } | while read POSE DUR; do
  [ -d "$ASSETS/$POSE" ] || continue
  $PY kip.py tips --lite --view watch --pose $POSE --res 320 --t0 0 --dur $DUR --out "$ASSETS/$POSE/tips.txt" < /dev/null > /dev/null 2>&1
  n=$(wc -l < "$ASSETS/$POSE/tips.txt"); m=$(ls "$ASSETS/$POSE"/*.webp | wc -l)
  [ "$n" = "$m" ] || echo "MISMATCH $POSE $n tips, $m frames"
done
echo "tips done"
