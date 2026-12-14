#!/usr/bin/env bash
# Adds "Kip Hub" to /Applications (or ~/Applications if that can't be written), so the hub opens from Launchpad, Spotlight or the Dock:
#
#   curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/install_hub.sh | bash
#
# Each launch fetches the newest hub (falling back to the last copy) and opens it in your browser.
set -euo pipefail
RAW="https://raw.githubusercontent.com/alexsludds/opencharm/main"
DIR=/Applications; [ -w "$DIR" ] || DIR="$HOME/Applications"
APP="$DIR/Kip Hub.app"
# An older install in ~/Applications would show up twice in Launchpad.
[ "$DIR" = /Applications ] && rm -rf "$HOME/Applications/Kip Hub.app"
HOME_DIR="$HOME/.opencharm"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources" "$HOME_DIR"
chmod 700 "$HOME_DIR"
cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleName</key><string>Kip Hub</string>
  <key>CFBundleIdentifier</key><string>dev.opencharm.hub</string>
  <key>CFBundleExecutable</key><string>kip-hub</string>
  <key>CFBundleIconFile</key><string>kip</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSUIElement</key><false/>
</dict></plist>
PLIST
cat > "$APP/Contents/MacOS/kip-hub" <<'RUN'
#!/bin/bash
D="$HOME/.opencharm"; RAW="https://raw.githubusercontent.com/alexsludds/opencharm/main/tools"
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
for f in setup_gui.py setup.sh; do curl -fsSL -o "$D/$f.new" "$RAW/$f" 2>/dev/null && mv "$D/$f.new" "$D/$f"; rm -f "$D/$f.new"; done
# Kip's picture in the hub's header, kept current too.
curl -fsSL -o "$D/kip.png.new" "https://raw.githubusercontent.com/alexsludds/opencharm/main/app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" 2>/dev/null && mv "$D/kip.png.new" "$D/kip.png"; rm -f "$D/kip.png.new"
[ -f "$D/setup_gui.py" ] || { osascript -e 'display alert "Kip Hub needs the internet the first time it opens."'; exit 1; }
# An older hub still running would keep this one from opening, so stop it first.
pkill -f "$D/setup_gui.py" 2>/dev/null
exec /usr/bin/python3 "$D/setup_gui.py"
RUN
chmod +x "$APP/Contents/MacOS/kip-hub"
if curl -fsSL -o "$HOME_DIR/kip.png" "$RAW/app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" 2>/dev/null; then
  sips -s format icns "$HOME_DIR/kip.png" --out "$APP/Contents/Resources/kip.icns" >/dev/null 2>&1 || true
fi
echo "Kip Hub is in $DIR. Open it from Launchpad or Spotlight; drag it to the Dock to keep it there."
open -R "$APP" 2>/dev/null || true
