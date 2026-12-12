#!/usr/bin/env bash
# Runs the launcher's screen tests on a connected emulator, recording the
# screen. Used by .github/workflows/emulator.yml; works locally too
# (start a 466x466 API 27 emulator, build with
#  ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest, then run this).
set -u
OUT=screens
mkdir -p "$OUT"
adb shell wm density 300
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant dev.opencharm.app android.permission.RECORD_AUDIO
adb shell pm grant dev.opencharm.app android.permission.ACCESS_COARSE_LOCATION
adb shell cmd notification allow_listener dev.opencharm.app/dev.opencharm.app.MediaListener || true

# Start on Kip, not the stock home screen.
adb shell cmd package set-home-activity dev.opencharm.app/.LauncherActivity || true
adb shell am start -W -n dev.opencharm.app/.LauncherActivity
sleep 4

# screenrecord stops at 3 minutes, so record back-to-back segments until the test ends.
rm -f .stoprec
( for i in 1 2 3; do
    [ -f .stoprec ] && break
    adb shell screenrecord --bit-rate 2000000 --time-limit 170 /sdcard/run$i.mp4
  done ) &
REC=$!
sleep 2
adb shell am instrument -w -r dev.opencharm.app.test/androidx.test.runner.AndroidJUnitRunner | tee instrument.log
sleep 2
touch .stoprec
adb shell pkill -INT screenrecord || true
wait $REC 2>/dev/null || true
sleep 2
adb pull /sdcard/Android/data/dev.opencharm.app/files/screens/. "$OUT/" || true
for i in 1 2 3; do adb pull /sdcard/run$i.mp4 "$OUT/run$i.mp4" 2>/dev/null || true; done
# The battery and performance log from this run, summarised (the emulator has no real battery).
adb pull /sdcard/Android/data/dev.opencharm.app/files/telemetry/. "$OUT/telemetry/" >/dev/null 2>&1 || true
python3 tools/telemetry_report.py "$OUT/telemetry" || true
grep -q "OK (" instrument.log
