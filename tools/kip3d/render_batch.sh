#!/bin/bash
# Usage: bash render_batch.sh <pose> <seconds>   e.g. bash render_batch.sh typing 3.0
# Watch-quality, Mac GPU, transparent PNG frames (for the watch) + a GIF/MP4 preview on black.
set -e
cd "$(dirname "$0")"
POSE=$1; DUR=$2
PY=./venv/bin/python
$PY kip.py anim --gpu --lite --transparent --view watch --pose $POSE --res 320 --spp 16 --t0 0 --dur $DUR --outdir out_watch/$POSE
ffmpeg -nostdin -y -loglevel error -f lavfi -i color=black:s=320x320:r=24 -framerate 24 -i out_watch/$POSE/f%04d.png \
  -filter_complex "[0][1]overlay=shortest=1,format=yuv420p" -c:v libx264 -crf 18 out_watch/kip_$POSE.mp4
ffmpeg -nostdin -y -loglevel error -i out_watch/kip_$POSE.mp4 -vf "split[a][b];[a]palettegen[p];[b][p]paletteuse" -loop 0 out_watch/kip_$POSE.gif
echo "DONE $POSE"
