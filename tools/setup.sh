#!/usr/bin/env bash
# One-command setup for the opencharm watch, run on a Mac (or Linux):
#
#   curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup.sh | bash
#
# It installs adb if needed, waits for the watch, installs the latest
# launcher release (checksum verified), makes it device owner so updates
# install silently, grants its permissions, makes it the home screen, and
# installs Tailscale. Safe to run again: steps already done are skipped.
# Works with the emulator too (start it first; set ANDROID_SERIAL if more
# than one device is connected).
set -euo pipefail

REPO="alexsludds/opencharm"
PKG="dev.opencharm.app"
TS_PKG="com.tailscale.ipn"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

bold() { printf '\n\033[1m%s\033[0m\n' "$*"; }
ok()   { printf '  \033[32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[33m!\033[0m %s\n' "$*"; }
die()  { printf '  \033[31m✗\033[0m %s\n' "$*"; exit 1; }
ask()  { local a; read -r -p "  $1 [Enter to continue] " a </dev/tty || true; }
sh_()  { adb shell "$@" | tr -d '\r'; }

bold "1/7  adb"
if ! command -v adb >/dev/null; then
  if command -v brew >/dev/null; then brew install --cask android-platform-tools
  else die "Install adb first (https://developer.android.com/tools/releases/platform-tools)"; fi
fi
ok "$(adb version | head -1)"

bold "2/7  Connect the watch"
if ! adb get-state >/dev/null 2>&1; then
  cat <<'EOF'
  On the watch: Settings > About > tap "Build number" 7 times,
  then Settings > Developer options > turn on "USB debugging".
  Put it on the charging cradle connected to this computer,
  and accept the "Allow USB debugging?" prompt on the watch.
EOF
  printf '  Waiting for the watch'
  until adb get-state >/dev/null 2>&1; do printf '.'; sleep 2; done; echo
fi
MODEL="$(sh_ getprop ro.product.model)"; SDK="$(sh_ getprop ro.build.version.sdk)"
ok "Connected: $MODEL (Android API $SDK)"
[ "$SDK" -ge 27 ] || die "This launcher needs Android 8.1 (API 27) or newer"

bold "3/7  Download the latest release"
API="https://api.github.com/repos/$REPO/releases/latest"
JSON="$(curl -fsSL "$API")" || die "Couldn't reach GitHub"
TAG="$(printf '%s' "$JSON" | sed -n 's/.*"tag_name": *"\([^"]*\)".*/\1/p' | head -1)"
url_of() { printf '%s' "$JSON" | grep -o "\"browser_download_url\": *\"[^\"]*$1\"" | sed 's/.*"\(https[^"]*\)"/\1/' | head -1; }
curl -fsSL -o "$WORK/opencharm.apk" "$(url_of '/opencharm\.apk')"
curl -fsSL -o "$WORK/opencharm.apk.sha256" "$(url_of '/opencharm\.apk\.sha256')"
WANT="$(cut -d' ' -f1 "$WORK/opencharm.apk.sha256")"
HAVE="$( (shasum -a 256 "$WORK/opencharm.apk" 2>/dev/null || sha256sum "$WORK/opencharm.apk") | cut -d' ' -f1)"
[ "$WANT" = "$HAVE" ] || die "Checksum mismatch for $TAG; not installing"
ok "$TAG downloaded and checksum verified"

bold "4/7  Install the launcher"
if ! adb install -r "$WORK/opencharm.apk" >"$WORK/install.log" 2>&1; then
  if grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE "$WORK/install.log"; then
    warn "An older copy signed with a different key is installed."
    ask "Uninstall it (its settings are lost) and continue?"
    adb shell dpm remove-active-admin "$PKG/.AdminReceiver" >/dev/null 2>&1 || true
    adb uninstall "$PKG" >/dev/null
    adb install -r "$WORK/opencharm.apk" >/dev/null
  else cat "$WORK/install.log"; die "Install failed"; fi
fi
ok "Installed"

bold "5/7  Device owner (silent updates and kiosk)"
if sh_ dumpsys device_policy | grep -q "admin=ComponentInfo{$PKG/"; then
  ok "Already device owner"
else
  OUT="$(adb shell dpm set-device-owner "$PKG/.AdminReceiver" 2>&1 | tr -d '\r' || true)"
  if printf '%s' "$OUT" | grep -qi success; then ok "Device owner set"
  elif printf '%s' "$OUT" | grep -qi account; then
    warn "Android refuses while accounts are signed in on the watch."
    echo "  Settings > Accounts: remove every account, then run this script again."
    echo "  (Add your Google account back afterwards.)"
    die "Stopped before device owner"
  else
    warn "$OUT"; warn "Continuing without device owner: updates will ask for a tap."
  fi
fi

bold "6/7  Permissions and home screen"
for p in RECORD_AUDIO ACCESS_COARSE_LOCATION READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE; do
  adb shell pm grant "$PKG" "android.permission.$p" 2>/dev/null || true
done
adb shell cmd notification allow_listener "$PKG/$PKG.MediaListener" >/dev/null 2>&1 || true
adb shell cmd package set-home-activity "$PKG/.LauncherActivity" >/dev/null 2>&1 || true
adb shell am start -n "$PKG/.LauncherActivity" >/dev/null
ok "Microphone, notifications and storage granted; Kip is the home screen"

TTS="$(sh_ settings get secure tts_default_synth)"
if [ -z "$TTS" ] || [ "$TTS" = "null" ]; then
  warn "No text-to-speech engine is set. Offline voice needs one:"
  echo "  install \"Speech Services by Google\" from the Play Store page opening on the watch."
  adb shell am start -a android.intent.action.VIEW -d "market://details?id=com.google.android.tts" >/dev/null 2>&1 || true
  ask "When it's installed,"
else ok "Text-to-speech engine: $TTS"; fi

bold "7/7  Tailscale (reach your NAS from anywhere)"
if sh_ pm list packages "$TS_PKG" | grep -q "$TS_PKG"; then
  ok "Tailscale already installed"
else
  if curl -fsSL -o "$WORK/tailscale.apk" "https://pkgs.tailscale.com/stable/tailscale-android-universal-latest.apk" 2>/dev/null \
     && adb install -r "$WORK/tailscale.apk" >/dev/null 2>&1; then
    ok "Tailscale installed"
  else
    warn "Couldn't download Tailscale directly; opening its Play Store page on the watch."
    adb shell am start -a android.intent.action.VIEW -d "market://details?id=$TS_PKG" >/dev/null 2>&1 || true
    ask "Press Install on the watch. When it's installed,"
  fi
fi
adb shell monkey -p "$TS_PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
echo "  Sign in to Tailscale on the watch (it shows a code or link to approve)."
echo "  Kip turns on Tailscale's always-on VPN by itself once it's signed in."
ask "When you've signed in,"
adb shell am start -n "$PKG/.LauncherActivity" >/dev/null

bold "Done"
cat <<EOF
  Kip is running $TAG. New releases install by themselves on Wi-Fi or the charger,
  and roll back if a new build crashes.
  Next: swipe up on Kip > Pairing and accounts > Muse and TP-Link to pair.
  Signal, WhatsApp and 2FA codes: see docs/INSTALL.md.
EOF
