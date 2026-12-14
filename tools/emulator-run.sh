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
adb shell appops set dev.opencharm.app SYSTEM_ALERT_WINDOW allow
adb shell pm grant dev.opencharm.app android.permission.ACCESS_COARSE_LOCATION
adb shell pm grant dev.opencharm.app android.permission.ACCESS_FINE_LOCATION
adb shell cmd notification allow_listener dev.opencharm.app/dev.opencharm.app.MediaListener || true

# Start on Kip, not the stock home screen.
adb shell cmd package set-home-activity dev.opencharm.app/.LauncherActivity || true
adb shell am start -W -n dev.opencharm.app/.LauncherActivity
sleep 4

adb shell screenrecord --bit-rate 2000000 --time-limit 180 /sdcard/run.mp4 &
REC=$!
sleep 2
adb shell am instrument -w -r dev.opencharm.app.test/androidx.test.runner.AndroidJUnitRunner | tee instrument.log
sleep 2
adb shell pkill -INT screenrecord || true
wait $REC 2>/dev/null || true
sleep 2
adb pull /sdcard/Android/data/dev.opencharm.app/files/screens/. "$OUT/" || true
adb pull /sdcard/run.mp4 "$OUT/run.mp4" || true
# The battery and performance log from this run, summarised (the emulator has no real battery).
adb pull /sdcard/Android/data/dev.opencharm.app/files/telemetry/. "$OUT/telemetry/" >/dev/null 2>&1 || true
python3 tools/telemetry_report.py "$OUT/telemetry" || true

# An update must bring Kip back by itself, even from the stock home screen. Replacing the app kills
# it, and Android then starts it in the background, where startService is refused.
SETUP="content call --uri content://dev.opencharm.setup --method"
SETUP_OK=yes
adb shell am force-stop dev.opencharm.app # the first call must work while Kip is still starting
setup() { local want="$1" out; shift; out="$(adb shell "$SETUP $*" 2>&1)"; echo "setup $1: $out"; case "$out" in *"$want"*) ;; *) SETUP_OK=no ;; esac; }
setup "result=ok" token --arg "$(printf 'Test-Token_AbC' | base64)"
setup "result=ok" wifi --arg "$(printf 'No Such Net' | base64):$(printf 'password1' | base64)"
setup "token=true paired=false" status
setup "signal=0,whatsapp=1" plugins --arg signal=0,whatsapp=1
setup "result=ok signal=1" plugins --arg signal=1
setup "unknown plugin" plugins --arg nope=1
setup "result=ok" pair
sleep 3; adb exec-out screencap -p > "$OUT/setup-pair.png" || true

adb logcat -c
adb shell input keyevent KEYCODE_HOME
adb install -r app/build/outputs/apk/debug/app-debug.apk
BACK=no
for _ in $(seq 1 30); do
  adb shell dumpsys activity activities | grep -E "mResumedActivity|ResumedActivity:" | grep -q "dev.opencharm.app/.LauncherActivity" && { BACK=yes; break; }
  sleep 1
done
adb exec-out screencap -p > "$OUT/after-update.png" || true
adb logcat -d -b crash | tail -40
echo "Kip came back after the update: $BACK"
grep -q "OK (" instrument.log && [ "$BACK" = yes ] && [ "$SETUP_OK" = yes ] && ! adb logcat -d -b crash | grep -q "dev.opencharm.app"
