# Releases and auto-update

Every push to `main` builds a signed APK and publishes it as a GitHub Release
tagged `build-N`. The watch checks the latest release every 15 minutes, downloads
it on Wi-Fi or while charging, verifies its SHA-256, waits until Kip is idle, and
installs it. Because the launcher is device owner, the install needs no tap; without
device owner Android shows a one-tap prompt. Settings has "Check for an update now".

## One-time setup: the release key

Android only accepts an update signed with the same key as the installed app, so
the key must stay the same forever. Make it once on your Mac and store it in the
repo's Actions secrets (keep a copy in your password manager too):

```sh
keytool -genkeypair -v -keystore opencharm-release.jks -alias opencharm \
  -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=opencharm"
# pick a password when asked; use the same one for the key

gh secret set RELEASE_KEYSTORE_B64 --repo alexsludds/opencharm < <(base64 -i opencharm-release.jks)
gh secret set RELEASE_KEYSTORE_PASSWORD --repo alexsludds/opencharm   # paste the password
```

Then install the first release by hand (`adb install -r opencharm.apk` from the
Releases page). Builds from the Actions tab of branches are signed with a
throwaway debug key and won't update a release install, and vice versa.
