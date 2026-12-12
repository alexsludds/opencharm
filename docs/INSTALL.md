# Installing opencharm on the watch

## Quick way: one command

Turn on USB debugging on the watch (Settings > About > tap Build number 7 times,
then Developer options > USB debugging), put it on the cradle, and paste this into
Terminal on your Mac:

```sh
curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup.sh | bash
```

It installs adb if needed, installs the latest release (checksum checked), makes
Kip device owner and the home screen, grants permissions, checks for an offline
voice, and installs Tailscale. Run it again any time; finished steps are skipped.
The manual steps below do the same thing by hand.


Tested target: LOKMAT APPLLP 4 Pro (Android 8.1, 466x466). Steps run from a Mac.

## 1. Get the APK

Download `opencharm.apk` from the latest
[release](https://github.com/alexsludds/opencharm/releases/latest). After this first
install the watch updates itself; see [RELEASES.md](RELEASES.md).

## 2. Turn on ADB on the watch

1. Settings > About > tap **Build number** seven times.
2. Settings > Developer options > turn on **USB debugging**.
3. Connect the charging cable to the Mac (the LOKMAT cradle carries data).

On the Mac:

```sh
brew install android-platform-tools
adb devices            # accept the prompt on the watch
```

## 3. Remove accounts (needed for device owner)

`dpm set-device-owner` refuses if any account is signed in on the watch.
Settings > Accounts: remove every account. You can add Google back after step 5.

## 4. Install and make it the launcher

```sh
adb install -r opencharm.apk
adb shell dpm set-device-owner dev.opencharm.app/.AdminReceiver
adb shell cmd notification allow_listener dev.opencharm.app/dev.opencharm.app.MediaListener
adb shell pm grant dev.opencharm.app android.permission.RECORD_AUDIO
adb shell pm grant dev.opencharm.app android.permission.ACCESS_COARSE_LOCATION
adb shell cmd package set-home-activity dev.opencharm.app/.LauncherActivity
```

Press the crown. Kip should appear. Being device owner lets the launcher pin itself
(kiosk mode), so the stock watch face can't take over.

To undo everything:

```sh
adb shell dpm remove-active-admin dev.opencharm.app/.AdminReceiver
adb uninstall dev.opencharm.app
```

## 5. Pair with Muse

1. Swipe up on Kip to open the panel, then Pairing and accounts > Muse and TP-Link.
2. Paste your SDK token from gadgets.muse.ai (Community devices), or
   tap **Pair with the Muse app**. The watch advertises as `MuseGadgetXXXXXX`.
3. In the Muse app on the iPhone: Devices > Add community device, pick the watch.
4. Kip waves when the link is up. Hold the crown and talk; let go to send.

## 6. Lights

In settings, enter your TP-Link (Kasa) login once. At home the watch talks to the
plugs and bulbs directly on Wi-Fi; away from home it goes through the Kasa cloud.
Ask Muse "turn off the living room lights".

## 7. Tailscale (your NAS, from anywhere)

Install Tailscale on the watch from the Play Store and sign in with your tailnet.
Then make it always-on so the NAS is reachable whenever the watch has data:
Settings > Network > VPN > Tailscale > turn on **Always-on VPN**
(in kiosk mode, open settings with `adb shell am start -a android.settings.VPN_SETTINGS`).

Use the NAS's Tailscale name (for example `http://nas:8096` with MagicDNS) in the apps
below, so the same address works at home and away.

## 8. Podcasts, music and audiobooks

```sh
adb install pocketcasts.apk      # or install from the Play Store on the watch
```

Sign in to Pocket Casts on the watch so your queue syncs. Pair Bluetooth earbuds in
Settings > Bluetooth (open settings with `adb shell am start -a android.settings.SETTINGS`
while kiosk mode is on). When something is playing, Kip wears headphones and the
crown pauses and resumes. Ask Muse to skip, go back 30 seconds, or play.

If Pocket Casts misbehaves on 8.1, AntennaPod is a free fallback with the same controls.

Music: install **Finamp** (native Jellyfin music app) and sign in to your Jellyfin
server by its Tailscale name. Download albums for offline play.

Audiobooks: install **Audiobookshelf** and sign in to your server the same way.
The launcher's crown and voice controls work with both.

## 9. Signal and WhatsApp

Install the app on the watch and link it to your existing account as a second
device, so your number and chats stay on the iPhone too:

- **Signal:** on the watch choose "Link to an existing account" and scan the code
  with Signal on the iPhone (Settings > Linked devices). Signal decides whether a
  device may link; if it refuses on the watch's screen size, tell me.
- **WhatsApp:** on the watch choose "Link to existing account" (companion mode) and
  scan with WhatsApp on the iPhone (Settings > Linked devices). WhatsApp supports
  Android 6 and up.

The launcher reads their notifications (granted in step 4). Replies are dictated and
transcribed on the watch, which needs a speech recognizer: install the Google app
from the Play Store and download your language for offline speech
(Settings > Languages > Offline speech recognition). Messages never go to the agent.

Turn either plugin on or off in the panel under Plugins.

## 10. Two-factor codes

The Codes plugin keeps your authenticator codes on the watch, sealed by the
Android Keystore, and shows them only after a PIN. They are never sent to the agent
or any server, and the codes screen blocks screenshots.

1. Export your accounts from your authenticator on the iPhone:
   - **Ente Auth:** Settings > Data > Export codes > Plain text.
   - **2FAS:** Settings > Backup > Export, without a password.
2. Copy the file to the Mac, then push it to the watch:
   ```sh
   adb push ente-codes.txt /sdcard/Download/opencharm-2fa.txt      # or
   adb push 2fas-backup.2fas /sdcard/Download/opencharm-2fa.2fas
   adb shell pm grant dev.opencharm.app android.permission.WRITE_EXTERNAL_STORAGE
   ```
3. On the watch: panel > Plugins > Codes > Set a PIN, then Import codes. The file
   is overwritten and deleted after import. Delete the copy on your Mac too.
4. Codes: panel > Plugins > Codes > Show codes (PIN, then swipe between accounts).

Texted codes: forward texts to the watch's number (iOS Shortcut). When one carries a
code, Kip knocks on the glass with "Code from …"; tap and enter the PIN to see it.
Sign-in approvals: install Duo, Microsoft Authenticator or Okta on the watch and add it
as a device; a prompt shows Kip's sign, and after the PIN the app opens to approve.

## Controls

| Input | Does |
| --- | --- |
| Hold the crown or the screen | Talk; let go to send |
| Tap left / right during "needs your yes" | Yes / No |
| Quick crown press | Pause/play when music is on; "yes" on an approval |
| Swipe up | The panel: toggles, brightness, volume, plugins, updates, settings |
| Quick crown press with a message up | Read it aloud |
| Hold the crown with a message up | Dictate a reply (sent after 3 s; tap to cancel) |

## Battery and performance log

Kip keeps a small local log of battery level, charge state, temperature and current, how long
each feature was active (screen, animation, mic, speech, music), Kip's frame rate and dropped
frames, CPU, memory and data use. It samples once a minute with the screen on and every 15
minutes with it off, never wakes the watch to do it, and keeps 30 days. It holds no message
text, names or codes. The panel's Updates page shows battery used per hour.

To audit it, plug the watch into the Mac and run:

```
tools/telemetry.sh
```

That pulls the log plus Android's own battery stats (per-app CPU, wake locks, radio), frame
stats and memory into a `telemetry-<date>` folder and prints a summary. Add `--reset` to reset
Android's battery stats afterwards, so the next pull covers a clean period.
