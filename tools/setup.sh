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

# Add-ons: optional apps, also installable later with ADDONS_ONLY=1 (Kip Hub's Install and sign-in buttons).
# google = sign in to a Google account on the watch (for Play Store apps; no add-on needs it).
addons() {
  [ -n "$ADDONS" ] || return 0
  bold "Add-ons"
  has_google() { local n; n="$(sh_ dumpsys account | grep "Account {name=" | grep -c "type=com.google}" || true)"; [ "${n:-0}" -gt 0 ]; }
  have_app() { local n; n="$(sh_ pm list packages "$1" | grep -cx "package:$1" || true)"; [ "${n:-0}" -gt 0 ]; }
  # Waits up to 15 minutes for something the user does on the watch.
  wait_for() { local i; for i in $(seq 1 180); do "$@" && return 0; sleep 5; done; return 1; }
  kip_open() { case "$(kip open --arg "$1")" in ok) return 0 ;; *) warn "Kip wasn't on screen. Press the watch's button to bring Kip back, then try again."; return 1 ;; esac; }
  case ",$ADDONS," in *,google,*)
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
  # Pocket Casts publishes its phone app on GitHub too, so it needs no Google account.
  case ",$ADDONS," in *,pocketcasts,*) get_apk au.com.shiftyjelly.pocketcasts "Pocket Casts" "$(gh_apk Automattic/pocket-casts-android '/app-[0-9.]+\.apk$')" ;; esac
  # Picklebos is only on Google Play: open its page on the watch and wait for the tap on Install.
  case ",$ADDONS," in *,picklebos,*)
    if have_app com.picklebos.app; then ok "Picklebos already installed"
    elif ! has_google; then warn "Picklebos comes from Google Play. Add a Google account to the watch first, then install it again."
    elif [ "$(kip open --arg store:com.picklebos.app)" = ok ]; then
      echo "  Tap Install on the watch. Setup waits here."
      if wait_for have_app com.picklebos.app; then ok "Picklebos installed. Open it on the watch to sign in."; else warn "Picklebos didn't arrive. Try again later."; fi
    else warn "Kip wasn't on screen. Press the watch's button to bring Kip back, then try again."; fi ;;
  esac
  # Kip plays music itself from Jellyfin: sign Kip in too. Kip keeps only the token the server gives back.
  if [ -n "$JF_URL" ] && [ -n "$JF_PASS" ]; then
    r="$(kip jellyfin --arg "$(b64 "$JF_URL"):$(b64 "$JF_USER"):$(b64 "$JF_PASS")")"
    case "$r" in ok) ok "Kip signed in to your music on $JF_URL" ;; *) warn "Kip couldn't sign in to Jellyfin: ${r#failed }" ;; esac
  fi
  if [ -n "$ABS_URL" ] && [ -n "$ABS_PASS" ]; then
    r="$(kip audiobookshelf --arg "$(b64 "$ABS_URL"):$(b64 "$ABS_USER"):$(b64 "$ABS_PASS")")"
    case "$r" in ok) ok "Kip signed in to your audiobooks on $ABS_URL" ;; *) warn "Kip couldn't sign in to Audiobookshelf: ${r#failed }" ;; esac
  fi
  if [ -n "$PC_EMAIL" ] && [ -n "$PC_PASS" ]; then
    r="$(kip pocketcasts --arg "$(b64 "$PC_EMAIL"):$(b64 "$PC_PASS")")"
    case "$r" in ok) ok "Kip signed in to your Pocket Casts account" ;; *) warn "Kip couldn't sign in to Pocket Casts: ${r#failed }" ;; esac
  fi
  case ",$ADDONS," in *,jellify,*) [ -z "$JF_URL" ] || jellify_login ;; esac
  case ",$ADDONS," in *,audiobookshelf,*) [ -z "$ABS_URL" ] || abs_login ;; esac
  case ",$ADDONS," in *,pocketcasts,*) [ -z "$PC_EMAIL" ] || pc_login ;; esac
  JF_PASS=""; ABS_PASS=""; PC_PASS=""
  echo "  Swipe left or right on Kip for your players. Sign in to any that still ask."
}

# Shared by the sign-ins below. They tap where each app's fields are on the LOKMAT's 466 px screen at its own
# density, because these apps' screens can't be read through uiautomator (a WebView, and Jetpack Compose).
tap_type() { sh_ input tap "$1" "$2" >/dev/null; sleep 1; type_secret "$3"; sh_ input keyevent 111 >/dev/null; sleep 1; } # 111: hide the keyboard
# Types without the text showing in this Mac's process list: it goes through adb's stdin, base64-encoded.
# Pastes through Kip's clipboard (then clears it): typed keys lose or move Shift on this watch, so "@" became "2".
# Falls back to typing on a Kip too old to paste.
type_secret() {
  if [ "$(kip clip --arg "$(b64 "$1")")" = ok ]; then sh_ input keyevent 279 >/dev/null; sleep 1; kip clip >/dev/null
  else printf 'input text "$(echo %s | base64 -d | sed "s/ /%%s/g")"\n' "$(b64 "$1")" | command adb shell >/dev/null 2>&1; fi
}
focus_of() { sh_ dumpsys window | sed -n 's/.*mCurrentFocus=Window{[^ ]* [^ ]* \([^}]*\)}.*/\1/p' | head -1; }
# Red, green, blue at x y of the screen, from a raw screencap (12-byte header, then RGBA rows).
pixel() { command adb exec-out screencap 2>/dev/null | dd bs=1 skip=$((12 + ($2 * 466 + $1) * 4)) count=3 2>/dev/null | od -An -tu1 | tr -s ' ' | sed 's/^ //'; }
open_addon() { sh_ input keyevent 224 >/dev/null; sh_ am force-stop "$1" >/dev/null; sleep 1; [ "$(kip open --arg "app:$1")" = ok ] && sleep 8; }

# Audiobookshelf: Connect, server address, Submit, then username, password, Submit.
abs_login() {
  have_app com.audiobookshelf.app || return 0
  if ! open_addon com.audiobookshelf.app; then warn "Couldn't open Audiobookshelf. Update Kip, then run the add-ons again."; return 0; fi
  sh_ input tap 232 342 >/dev/null; sleep 3                       # Connect
  tap_type 232 172 "$ABS_URL"; sh_ input tap 388 251 >/dev/null; sleep 6   # server, Submit
  tap_type 232 163 "$ABS_USER"; tap_type 232 231 "$ABS_PASS"; ABS_PASS=""
  sh_ input tap 363 311 >/dev/null; sleep 6                       # Submit
  set -- $(pixel 60 386)
  if [ "${1:-0}" -gt 45 ] && [ "${1:-0}" -gt $(( ${2:-0} + 15 )) ]; then
    warn "Audiobookshelf didn't sign in. Check the address (the watch must reach it; a Tailscale name works) and your username and password."
  elif [ "$(focus_of)" = "com.audiobookshelf.app/com.audiobookshelf.app.MainActivity" ]; then ok "Audiobookshelf signed in to $ABS_URL (check it on the watch)"
  else warn "Audiobookshelf showed something unexpected. Open it on the watch to check."; fi
  sh_ input keyevent 3 >/dev/null
}

# Pocket Casts account (optional: it plays podcasts without one; signing in brings your subscriptions).
pc_login() {
  have_app au.com.shiftyjelly.pocketcasts || return 0
  if ! open_addon au.com.shiftyjelly.pocketcasts; then warn "Couldn't open Pocket Casts. Update Kip, then run the add-ons again."; return 0; fi
  case "$(focus_of)" in *OnboardingActivity*) ;; *) ok "Pocket Casts is already set up (open it to check your account)"; sh_ input keyevent 3 >/dev/null; return 0 ;; esac
  sh_ input tap 233 414 >/dev/null; sleep 3                       # Log in
  sh_ input keyevent 111 >/dev/null; sleep 1
  tap_type 232 125 "$PC_EMAIL"; tap_type 232 214 "$PC_PASS"; PC_PASS=""
  sh_ input tap 232 347 >/dev/null                                 # Continue with email
  local i; for i in $(seq 1 10); do sleep 2; case "$(focus_of)" in *OnboardingActivity*) ;; *) break ;; esac; done
  case "$(focus_of)" in
    *OnboardingActivity*) warn "Pocket Casts didn't accept that email or password." ;;
    *) ok "Pocket Casts signed in" ;;
  esac
  sh_ input keyevent 3 >/dev/null
}

# Signs Jellify in to Jellyfin by filling its sign-in screens, which are too big to use on the watch.
# The screen is shrunk while this runs. What you typed goes over USB to the watch only.
jellify_login() {
  local dens i
  have_app com.cosmonautical.jellify || return 0
  dens="$(sh_ wm density | sed -n 's/^Physical density: //p')"
  # Fields by Jellify's test ids, so this doesn't depend on its wording or language.
  ui_xy() { # test id -> "x y" of its centre, or nothing
    sh_ "uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; cat /data/local/tmp/ui.xml; rm -f /data/local/tmp/ui.xml" \
      | tr '>' '\n' | grep "resource-id=\"[^\"]*$1\"" | head -1 | sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p' \
      | awk '{ printf "%d %d", ($1+$3)/2, ($2+$4)/2 }' || true
  }
  wait_ui() { local j xy; for j in $(seq 1 30); do xy="$(ui_xy "$1")"; [ -n "$xy" ] && { printf '%s' "$xy"; return 0; }; sleep 2; done; return 1; }
  # Types without the text showing in this Mac's process list: it goes through adb's stdin, base64-encoded.
  fill() { local xy; xy="$(wait_ui "$1")" || return 1; sh_ input tap $xy >/dev/null; sleep 1; type_secret "$2"; sh_ input keyevent 111 >/dev/null; sleep 1; } # 111: hide the keyboard
  restore() { [ -z "$dens" ] || sh_ wm density "$dens" >/dev/null; sh_ input keyevent 3 >/dev/null; }
  sh_ input keyevent 224 >/dev/null
  [ -z "$dens" ] || sh_ wm density $((dens * 6 / 10)) >/dev/null
  if [ "$(kip open --arg app:com.cosmonautical.jellify)" != ok ]; then restore; warn "Couldn't open Jellify. Update Kip, then run the add-ons again."; return 0; fi
  sleep 4
  if [ -z "$(wait_ui server_address_input)" ]; then
    restore; ok "Jellify is already signed in (or showed something else; open it to check)"; return 0
  fi
  if fill server_address_input "$JF_URL" && sh_ input tap $(wait_ui connect_button) >/dev/null \
     && fill username_input "$JF_USER" && fill password_input "$JF_PASS" && sh_ input tap $(wait_ui sign_in_button) >/dev/null; then
    for i in $(seq 1 15); do sleep 2; [ -z "$(ui_xy server_authentication_screen)" ] && break; done
    if [ -z "$(ui_xy server_authentication_screen)" ]; then ok "Jellify signed in to $JF_URL"
    else warn "Jellify didn't accept that username or password. Check them and run the add-ons again."; fi
  else warn "Jellify couldn't reach $JF_URL. Check the address (use the Tailscale name if you're away) and run the add-ons again."; fi
  JF_PASS=""; restore
}

bold "Your details (press Enter to skip one that's already set)"
WIFI_NAME=""; WIFI_PASS=""; TOKEN=""; TP_USER=""; TP_PASS=""; PLUGINS=""; ADDONS="${ADDONS:-}"; JF_URL=""; JF_USER=""; JF_PASS=""
ABS_URL=""; ABS_USER=""; ABS_PASS=""; PC_EMAIL=""; PC_PASS=""
if [ -n "${SETUP_FD:-}" ]; then # from setup_gui.py, through a pipe
  IFS= read -r WIFI_NAME <&"$SETUP_FD"; IFS= read -r WIFI_PASS <&"$SETUP_FD"; IFS= read -r TOKEN <&"$SETUP_FD"
  IFS= read -r TP_USER <&"$SETUP_FD"; IFS= read -r TP_PASS <&"$SETUP_FD"
  IFS= read -r PLUGINS <&"$SETUP_FD" || true # such as signal=1,lights=0
  IFS= read -r ADDONS <&"$SETUP_FD" || true  # such as google,pocketcasts,jellify
  IFS= read -r JF_URL <&"$SETUP_FD" || true; IFS= read -r JF_USER <&"$SETUP_FD" || true; IFS= read -r JF_PASS <&"$SETUP_FD" || true
  IFS= read -r ABS_URL <&"$SETUP_FD" || true; IFS= read -r ABS_USER <&"$SETUP_FD" || true; IFS= read -r ABS_PASS <&"$SETUP_FD" || true
  IFS= read -r PC_EMAIL <&"$SETUP_FD" || true; IFS= read -r PC_PASS <&"$SETUP_FD" || true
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
