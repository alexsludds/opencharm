#!/usr/bin/env bash
# Pulls Kip's battery and performance log off the watch, plus Android's own battery
# and frame stats, and prints a summary. Run on the Mac with the watch on USB (or
# adb over Wi-Fi/Tailscale: adb connect <watch>:5555).
#
#   tools/telemetry.sh            # pull into ./telemetry-YYYYMMDD-HHMM and summarise
#   tools/telemetry.sh --reset    # also reset Android's battery stats afterwards,
#                                 # so the next pull covers a clean period
set -euo pipefail
PKG=dev.opencharm.app
OUT="telemetry-$(date +%Y%m%d-%H%M)"
mkdir -p "$OUT"
adb wait-for-device
echo "Pulling Kip's log…"
adb pull "/sdcard/Android/data/$PKG/files/telemetry/." "$OUT/log/" >/dev/null
echo "Android battery stats (per-app CPU, wake locks, radio, screen)…"
adb shell dumpsys batterystats --charged "$PKG" > "$OUT/batterystats.txt" || true
adb shell dumpsys batterystats --checkin > "$OUT/batterystats-checkin.csv" || true
echo "Frame stats and memory…"
adb shell dumpsys gfxinfo "$PKG" > "$OUT/gfxinfo.txt" || true
adb shell dumpsys meminfo "$PKG" > "$OUT/meminfo.txt" || true
adb shell dumpsys deviceidle > "$OUT/deviceidle.txt" || true
if [ "${1:-}" = "--reset" ]; then adb shell dumpsys batterystats --reset >/dev/null; echo "Battery stats reset."; fi
python3 "$(dirname "$0")/telemetry_report.py" "$OUT/log" | tee "$OUT/report.txt"
echo
echo "Everything is in $OUT/"
