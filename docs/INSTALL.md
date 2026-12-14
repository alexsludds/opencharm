# Installing opencharm on the watch

## Before you start

You need:

- The watch, its charging cradle and a Mac. Tested on the LOKMAT APPLLP 4 Pro
  (Android 8.1, 466x466).
- Your Wi-Fi name and password.
- The Muse app on your phone.
- A free Muse SDK token. Log in at [gadgets.muse.ai](https://gadgets.muse.ai), open the
  SDK tokens page, accept the terms and generate one. Pairing fails without it. Treat it
  like a password: don't paste it into chats, issues or screenshots.

Don't sign in to any accounts on the watch yet. Android won't make Kip device owner while
an account is signed in. You can add them afterwards.

## 1. Turn on USB debugging

On the LOKMAT, tapping **Build number** may not unlock Developer options. Use the chip
maker's engineering menu instead:

1. Open the watch's phone dialer and type `*#*#83781#*#*`. The menu opens on the last `*`,
   without pressing call.
2. Go to **Debug & Log** and turn on **USB Debug**. Change nothing else in there: other
   settings can break the watch.

If the code does nothing, install **Shortcut Creator** (`com.alextern.shortcuthelper`)
from the Play Store, choose **Settings > Developer options**, and tap the triangle at the
top right to open the hidden page. This comes from
[a guide for an older watch](https://github.com/eisaev/SuperSUInstaller) with a similar
chip, and hasn't been tried on the LOKMAT. If you sign in to Google for the Play Store,
remove that account again before step 2.

On other watches, the usual way is Settings > About > tap **Build number** 7 times, then
Settings > Developer options > **USB debugging**.

## 2. Open Kip Hub

Press the watch firmly onto the cradle and plug the cradle **straight into the Mac**, not
through a hub. Then paste this into Terminal once, to add **Kip Hub** to your Applications:

```sh
curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/install_hub.sh | bash
```

Open Kip Hub from Launchpad or Spotlight (drag it to the Dock to keep it handy). Each time it
opens it fetches the newest version and shows a page in your browser. To run it without
installing, use `curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup_gui.py | python3 -`.

The hub isn't only for setup: open it any time to see the watch's battery, build and
connection, and to install, sign in to and remove add-ons, switch plugins, and change Wi-Fi and
the Muse token. Every button does its one thing straight away; there's no Save. After the first
wired setup it also works over Wi-Fi when the watch is on the same network (or on Tailscale).
Steps that need the cable say so: the full setup, uninstalling, and signing the apps themselves in.

The first time, the hub opens on **Watch & setup**. Pick your Wi-Fi from the networks the watch
can see, paste the Wi-Fi password and Muse SDK token, and press **Run full setup**. What you type goes straight
to the watch over USB; it isn't saved or sent anywhere else. Networks that also ask for a
username aren't supported: join those on the watch.

Tick the plugins you want: Signal, WhatsApp, Codes, Lights, Listening and Timers. Lights shows
optional TP-Link fields. Setup ends with a list of what's left to do for the plugins you chose,
such as linking Signal. You can change plugins later on the watch: swipe up > **Plugins**.

**Show** next to a password or the token lets you check what you typed.

Tap **Allow** if the watch asks about USB debugging. Setup then installs Kip, makes it
device owner and the home screen, joins Wi-Fi, installs Tailscale, saves the token and opens
pairing. Device owner lets Kip install its own updates.

The cradle can drop the connection for a second or two. Setup waits and retries. If it
still stops, press the watch down and run it again; finished steps are skipped.

## 3. Pair with Muse

When the setup window says so, in the Muse app:

1. Go to **Settings > Devices > Developer mode > Allow community devices**.
2. Add a device and pick `MuseGadgetXXXXXX`.
3. At the Wi-Fi step, pick the network the watch is on. If it asks for a password, Kip
   ignores what you enter.

Setup finishes by itself once the watch is paired. To pair again later, open
**Pairing and accounts > Muse and TP-Link** on the watch.

## 4. Sign in to Tailscale (optional)

Tailscale lets the watch reach your NAS from anywhere. Open it from
**Pairing and accounts > Tailscale** and sign in with your tailnet. Kip then turns on its
always-on VPN by itself.

Use the NAS's Tailscale name (for example `http://nas:8096` with MagicDNS) in the apps
below, so the same address works at home and away.

## If something goes wrong

| What you see | What to do |
| --- | --- |
| The Mac doesn't see the watch | Reseat it, plug the cradle straight into the Mac, and check `adb devices`. If macOS sees a "Spreadtrum Phone" but adb lists nothing, USB debugging is still off. |
| `unauthorized` in `adb devices` | Tap **Allow** on the watch. |
| "The gadget doesn't have an SDK token" | Open the setup window again and paste the token. |
| Muse offers a network called "Cellular" and crashes | Kip is older than build 7. Update it under **Updates** in the panel. |
| Setup stops before device owner | Remove every account in Settings > Accounts and run setup again. |

## Doing step 2 by hand

Download `opencharm.apk` from the latest
[release](https://github.com/alexsludds/opencharm/releases/latest), then:

```sh
brew install android-platform-tools
adb devices            # accept the prompt on the watch
adb install -r opencharm.apk
adb shell dpm set-device-owner dev.opencharm.app/.AdminReceiver
adb shell cmd notification allow_listener dev.opencharm.app/dev.opencharm.app.MediaListener
adb shell pm grant dev.opencharm.app android.permission.RECORD_AUDIO
adb shell pm grant dev.opencharm.app android.permission.ACCESS_COARSE_LOCATION
adb shell cmd package set-home-activity dev.opencharm.app/.LauncherActivity
```

After this first install the watch updates itself; see [RELEASES.md](RELEASES.md).

To undo everything:

```sh
adb shell dpm remove-active-admin dev.opencharm.app/.AdminReceiver
adb uninstall dev.opencharm.app
```

## 5. Lights

In settings, enter your TP-Link (Kasa) login once. At home the watch talks to the
plugs and bulbs directly on Wi-Fi; away from home it goes through the Kasa cloud.
Ask Muse "turn off the living room lights".

## 6. Add-ons: Google, podcasts, music and audiobooks

Open **Add-ons** in Kip Hub and press **Install** on the ones you want: **Pocket Casts** for
podcasts, **Audiobookshelf** for audiobooks and **Jellyfin** (with the Jellify app) for music. All three come from their official GitHub
releases, so none needs a Google account. A **Google account** (under **Watch & setup**) is there for other Play Store
apps, but Google's sign-in page may not load on the LOKMAT's old built-in web engine.

Each card's gear opens its settings: your Jellyfin server, your Audiobookshelf server or,
optionally, a Pocket Casts email account. **Sign in** signs Kip in; with the watch on the cable
and the box ticked, the hub also signs the app itself in on the watch, so you never type on its
keyboard. Each card shows whether the app is on the watch and whether Kip is signed in; on the
cable the hub reads that from the watch itself. Over Wi-Fi, Kip downloads the apps itself;
**Uninstall** needs the cable, and also signs Kip out of that service.

Then swipe up on Kip and open **Listening**. Open each app from there and sign in to your
server by its Tailscale name (for example `http://nas:8096`), and pair earbuds under
**Earbuds**. While something plays, Kip wears headphones and the button pauses and
resumes. Ask Muse to play, skip, go back 30 seconds, or "open my audiobooks".

## 7. Signal and WhatsApp

Install the app on the watch and link it to your existing account as a second
device, so your number and chats stay on the iPhone too:

- **Signal:** on the watch choose "Link to an existing account" and scan the code
  with Signal on the iPhone (Settings > Linked devices). Signal decides whether a
  device may link; if it refuses on the watch's screen size, tell me.
- **WhatsApp:** on the watch choose "Link to existing account" (companion mode) and
  scan with WhatsApp on the iPhone (Settings > Linked devices). WhatsApp supports
  Android 6 and up.

The launcher reads their notifications (granted in step 2). Replies are dictated and
transcribed on the watch, which needs a speech recognizer: install the Google app
from the Play Store and download your language for offline speech
(Settings > Languages > Offline speech recognition). Messages never go to the agent.

Turn either plugin on or off in the panel under Plugins.

## 8. Two-factor codes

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
| Tap on "Approve in the Muse app" | Hide it. Approving itself happens on the phone |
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

## Setting up from Terminal instead

The setup window runs `tools/setup.sh`. To use the script by itself, for example over a remote
login with no browser, run this. It asks for the same details in Terminal:

```sh
curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup.sh | bash
```
