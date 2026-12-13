#!/usr/bin/env bash
# One-command setup for the opencharm watch, run on a Mac (or Linux):
#
#   curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup.sh | bash
#
# It asks for your Wi-Fi and Muse SDK token, then does the rest by itself:
# installs adb if needed, waits for the watch, installs the latest launcher
# release (checksum verified), makes it device owner so updates install
# silently, grants its permissions, makes it the home screen, joins Wi-Fi,
# installs Tailscale and opens Muse pairing. What you type goes straight to
# the watch over USB; it isn't shown, saved or sent anywhere else.
# Safe to run again: steps already done are skipped.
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
# The LOKMAT's cradle drops USB for a second or two now and then, so wait before each step.
online() { local i; for i in $(seq 1 60); do adb get-state >/dev/null 2>&1 && return 0; sleep 1; done
           die "Lost the watch. Press it firmly onto the cradle and run this again."; }
secret() { local a; read -r -s -p "  $1: " a </dev/tty || true; echo >/dev/tty; printf '%s' "$a"; }
b64()  { printf '%s' "$1" | base64 | tr -d '\n'; }
# Asks Kip to do a setup step. The command goes through stdin so nothing typed shows in this computer's process list.
kip()  { local i out; for i in 1 2 3 4 5; do online
           out="$(printf 'content call --uri content://dev.opencharm.setup --method %s\n' "$*" | command adb shell 2>/dev/null | tr -d '\r')"
           case "$out" in *result=*) out="${out#*result=}"; printf '%s' "${out%%\}*}"; return 0 ;; esac; sleep 2; done; printf 'no answer'; }
sh_()  { online; adb shell "$@" | tr -d '\r'; }

# Add-ons: optional apps, also installable later with ADDONS_ONLY=1 (the setup window's "Install add-ons").
# google = sign in to a Google account on the watch (needed for Play Store add-ons).
addons() {
  [ -n "$ADDONS" ] || return 0
  bold "Add-ons"
  has_google() { local n; n="$(sh_ dumpsys account | grep "Account {name=" | grep -c "type=com.google}" || true)"; [ "${n:-0}" -gt 0 ]; }
  have_app() { local n; n="$(sh_ pm list packages "$1" | grep -cx "package:$1" || true)"; [ "${n:-0}" -gt 0 ]; }
  # Waits up to 15 minutes for something the user does on the watch.
  wait_for() { local i; for i in $(seq 1 180); do "$@" && return 0; sleep 5; done; return 1; }
  kip_open() { case "$(kip open --arg "$1")" in ok) return 0 ;; *) warn "Kip wasn't on screen. Press the watch's button to bring Kip back, then try again."; return 1 ;; esac; }
  case ",$ADDONS," in *,google,*|*,pocketcasts,*)
    if has_google; then ok "Signed in to Google"
    elif kip_open google; then
      echo "  Sign in to your Google account on the watch now. Setup waits here."
      if wait_for has_google; then ok "Signed in to Google"; else warn "No Google account yet. Run the add-ons again once you've signed in."; fi
    fi ;;
  esac
  gh_apk() { curl -fsSL "https://api.github.com/repos/$1/releases" 2>/dev/null | grep -o '"browser_download_url": *"[^"]*"' | cut -d'"' -f4 | grep -E "$2" | head -1; }
  get_apk() { # package, name, url; official GitHub releases only
    if have_app "$1"; then ok "$2 already installed"; return; fi
    if [ -n "$3" ] && curl -fsSL -o "$WORK/$1.apk" "$3" 2>/dev/null \
      && { adb install -r "$WORK/$1.apk" >/dev/null 2>&1 || { online; adb install -r "$WORK/$1.apk" >/dev/null 2>&1; }; }; then ok "$2 installed"
    else warn "Couldn't install $2. Try the add-ons again later."; fi
    rm -f "$WORK/$1.apk"
  }
  case ",$ADDONS," in *,jellify,*) get_apk com.cosmonautical.jellify "Jellify (music from Jellyfin)" "$(gh_apk Jellify-Music/App 'arm64-v8a-release\.apk$')" ;; esac
  case ",$ADDONS," in *,audiobookshelf,*) get_apk com.audiobookshelf.app "Audiobookshelf" "$(gh_apk advplyr/audiobookshelf-app '/app-release\.apk$')" ;; esac
  case ",$ADDONS," in *,pocketcasts,*)
    if have_app au.com.shiftyjelly.pocketcasts; then ok "Pocket Casts already installed"
    elif ! has_google; then warn "Pocket Casts needs a Google account on the watch first"
    elif kip_open store:au.com.shiftyjelly.pocketcasts; then
      echo "  Tap Install on the watch's Play Store page. Setup waits here."
      if wait_for have_app au.com.shiftyjelly.pocketcasts; then ok "Pocket Casts installed"; else warn "Pocket Casts isn't installed yet"; fi
    fi ;;
  esac
  echo "  Sign in to each app on the watch: swipe up on Kip > Listening."
}

bold "Your details (press Enter to skip one that's already set)"
WIFI_NAME=""; WIFI_PASS=""; TOKEN=""; TP_USER=""; TP_PASS=""; PLUGINS=""; ADDONS="${ADDONS:-}"
if [ -n "${SETUP_FD:-}" ]; then # from setup_gui.py, through a pipe
  IFS= read -r WIFI_NAME <&"$SETUP_FD"; IFS= read -r WIFI_PASS <&"$SETUP_FD"; IFS= read -r TOKEN <&"$SETUP_FD"
  IFS= read -r TP_USER <&"$SETUP_FD"; IFS= read -r TP_PASS <&"$SETUP_FD"
  IFS= read -r PLUGINS <&"$SETUP_FD" || true # such as signal=1,lights=0
  IFS= read -r ADDONS <&"$SETUP_FD" || true  # such as google,pocketcasts,jellify
  eval "exec $SETUP_FD<&-"
  ok "Received from the setup window"
elif [ "${ADDONS_ONLY:-}" != 1 ]; then
  read -r -p "  Wi-Fi name: " WIFI_NAME </dev/tty || true
  [ -z "$WIFI_NAME" ] || WIFI_PASS="$(secret "Wi-Fi password (hidden; Enter if it has none)")"
  TOKEN="$(secret "Muse SDK token from gadgets.muse.ai (hidden)")"
fi
TOKEN="$(printf '%s' "$TOKEN" | tr -d '[:space:]')"

bold "1/8  adb"
if ! command -v adb >/dev/null; then
  if command -v brew >/dev/null; then brew install --cask android-platform-tools
  else die "Install adb first (https://developer.android.com/tools/releases/platform-tools)"; fi
fi
ok "$(adb version | head -1)"
# With "curl | bash" this script is bash's input, and adb would swallow the rest of it.
adb() { command adb "$@" </dev/null; }

bold "2/8  Connect the watch"
if ! adb get-state >/dev/null 2>&1; then
  cat <<'EOF'
  On the watch: open the phone dialer and type *#*#83781#*#*
  then Debug & Log > turn on "USB Debug" (change nothing else there).
  On other watches: Settings > About > tap "Build number" 7 times,
  then Settings > Developer options > "USB debugging".
  Press it firmly onto the charging cradle, plugged straight into this
  computer, and tap Allow if the watch asks about USB debugging.
EOF
  printf '  Waiting for the watch'
  until adb get-state >/dev/null 2>&1; do printf '.'; sleep 2; done; echo
fi
MODEL="$(sh_ getprop ro.product.model)"; SDK="$(sh_ getprop ro.build.version.sdk)"
ok "Connected: $MODEL (Android API $SDK)"
[ "$SDK" -ge 27 ] || die "This launcher needs Android 8.1 (API 27) or newer"

if [ "${ADDONS_ONLY:-}" = 1 ]; then
  sh_ pm list packages "$PKG" | grep -q "package:$PKG\$" || die "Kip isn't on this watch yet. Run the full setup first."
  addons; bold "Done"; exit 0
fi

bold "3/8  Download the latest release"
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

bold "4/8  Install the launcher"
# A drop can lose adb's answer even when the install worked, so compare what is on the watch.
installed() { [ "$(sh_ "sha256sum \$(pm path $PKG | cut -d: -f2)" 2>/dev/null | cut -d' ' -f1)" = "$WANT" ]; }
install_apk() {
  local i
  for i in 1 2 3 4; do
    installed && return 0
    online
    adb install -r "$WORK/opencharm.apk" >"$WORK/install.log" 2>&1 && return 0
    if grep -q 'INSTALL_' "$WORK/install.log"; then return 1; fi # Android refused it: not a dropped cable
    echo "  The connection dropped; trying again"; sleep 2
  done
  installed
}
if ! install_apk; then
  if grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE "$WORK/install.log"; then
    warn "An older copy signed with a different key is installed."
    [ -z "${SETUP_FD:-}" ] || die "Run tools/setup.sh in Terminal, which asks before removing it."
    ask "Uninstall it (its settings are lost) and continue?"
    adb shell dpm remove-active-admin "$PKG/.AdminReceiver" >/dev/null 2>&1 || true
    adb uninstall "$PKG" >/dev/null
    adb install -r "$WORK/opencharm.apk" >/dev/null
  else cat "$WORK/install.log"; die "Install failed"; fi
fi
ok "Installed"

bold "5/8  Device owner (silent updates and kiosk)"
if sh_ dumpsys device_policy | grep -q "admin=ComponentInfo{$PKG/"; then
  ok "Already device owner"
else
  OUT="$(sh_ dpm set-device-owner "$PKG/.AdminReceiver" 2>&1 || true)"
  if printf '%s' "$OUT" | grep -qi success || sh_ dumpsys device_policy | grep -q "admin=ComponentInfo{$PKG/"; then ok "Device owner set"
  elif printf '%s' "$OUT" | grep -qi account; then
    warn "Android refuses while accounts are signed in on the watch."
    echo "  Settings > Accounts: remove every account, then run this script again."
    echo "  (Add your Google account back afterwards.)"
    die "Stopped before device owner"
  else
    warn "$OUT"; warn "Continuing without device owner: updates will ask for a tap."
  fi
fi

bold "6/8  Permissions and home screen"
online
for p in RECORD_AUDIO ACCESS_COARSE_LOCATION READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE; do
  adb shell pm grant "$PKG" "android.permission.$p" 2>/dev/null || true
done
adb shell cmd notification allow_listener "$PKG/$PKG.MediaListener" >/dev/null 2>&1 || true
adb shell cmd package set-home-activity "$PKG/.LauncherActivity" >/dev/null 2>&1 || true
# Lets Kip cover the firmware's "SOS not enabled" message during long holds.
adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true
# Keep Muse connected while the watch sleeps, so approvals and messages still reach it.
adb shell dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1 || true
online
adb shell am start -n "$PKG/.LauncherActivity" >/dev/null
sh_ cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | grep -q "$PKG/" \
  || die "The connection dropped before Kip became the home screen. Run this again."
ok "Microphone, notifications and storage granted; Kip is the home screen"

TTS="$(sh_ settings get secure tts_default_synth)"
if { [ -z "$TTS" ] || [ "$TTS" = "null" ]; } && sh_ pm path com.google.android.tts | grep -q package:; then
  # Muse sends replies as text, so Kip reads them aloud with the watch's own engine.
  sh_ settings put secure tts_default_synth com.google.android.tts
  TTS="$(sh_ settings get secure tts_default_synth)"
fi
if [ -z "$TTS" ] || [ "$TTS" = "null" ]; then
  warn "No text-to-speech engine is set. Offline voice needs one:"
  echo "  install \"Speech Services by Google\" from the Play Store later."
else ok "Text-to-speech engine: $TTS"; fi

bold "7/8  Wi-Fi and Tailscale"
tries=0
while [ -n "$WIFI_NAME" ]; do
  GOT="$(kip wifi --arg "$(b64 "$WIFI_NAME"):$(b64 "$WIFI_PASS")")"
  up=no
  if [ "$GOT" = ok ]; then
    for _ in $(seq 1 20); do sleep 2; case "$(kip status)" in *wifi=true*) up=yes; break ;; esac; done
  fi
  [ "$up" = no ] || { ok "On Wi-Fi"; break; }
  tries=$((tries+1)); warn "The watch couldn't join \"$WIFI_NAME\" ($GOT)."
  [ -z "${SETUP_FD:-}" ] || die "Check the Wi-Fi password, go back and try again."
  [ "$tries" -lt 3 ] || { warn "Join it on the watch instead: swipe up on Kip > Pairing and accounts > Wi-Fi."; break; }
  read -r -p "  Wi-Fi name: " WIFI_NAME </dev/tty || true
  [ -z "$WIFI_NAME" ] || WIFI_PASS="$(secret "Wi-Fi password (hidden)")"
done
if sh_ pm list packages "$TS_PKG" | grep -q "$TS_PKG"; then ok "Tailscale already installed"
elif curl -fsSL -o "$WORK/tailscale.apk" "https://pkgs.tailscale.com/stable/tailscale-android-universal-latest.apk" 2>/dev/null \
  && { adb install -r "$WORK/tailscale.apk" >/dev/null 2>&1 || { online; adb install -r "$WORK/tailscale.apk" >/dev/null 2>&1; }; }; then ok "Tailscale installed"
else warn "Couldn't install Tailscale; get it from the Play Store later."; fi

bold "8/8  Muse"
if [ -n "$TOKEN" ]; then
  GOT="$(kip token --arg "$(b64 "$TOKEN")")"; TOKEN=""
  if [ "$GOT" = ok ]; then ok "SDK token saved on the watch"; else die "The watch didn't save the token ($GOT). Run this again."; fi
fi
if [ -n "$PLUGINS" ]; then
  case "$(kip plugins --arg "$PLUGINS")" in ok*) ok "Plugins set" ;; *) warn "Couldn't set the plugins. Choose them on the watch: swipe up on Kip > Plugins." ;; esac
fi
if [ -n "$TP_USER" ]; then
  if [ "$(kip tplink --arg "$(b64 "$TP_USER"):$(b64 "$TP_PASS")")" = ok ]; then ok "TP-Link login saved on the watch"; else warn "The TP-Link login wasn't saved"; fi
  TP_PASS=""
fi
STATE="$(kip status)"
case "$STATE" in
  *paired=true*) ok "Already paired with Muse" ;;
  *token=true*)
    kip pair >/dev/null
    cat <<'TXT'
  The watch is ready to pair. In the Muse app on your phone:
    Settings > Devices > Developer mode > Allow community devices,
    then add a device and pick MuseGadget. At the Wi-Fi step, pick the
    network the watch is on.
TXT
    printf '  Waiting for the Muse app'
    paired=no
    for _ in $(seq 1 200); do case "$(kip status)" in *paired=true*) paired=yes; break ;; esac; printf '.'; sleep 3; done; echo
    if [ "$paired" = yes ]; then ok "Paired with Muse"
    else warn "Not paired yet. On the watch: Pairing and accounts > Muse and TP-Link > Pair with the Muse app."; fi ;;
  *) warn "No SDK token on the watch, so it can't pair with Muse. Get one at https://gadgets.muse.ai and run this again." ;;
esac
online
adb shell am start -n "$PKG/.LauncherActivity" >/dev/null

addons

bold "Done"
cat <<TXT
  Kip is running $TAG. New releases install by themselves on Wi-Fi or the charger,
  and roll back if a new build crashes.
  Optional: sign in to Tailscale from Kip's panel > Pairing and accounts.
  Signal, WhatsApp and 2FA codes: see docs/INSTALL.md.
TXT
