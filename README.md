# opencharm

**opencharm is a cheap, open and extensible replacement for the Muse Charm: an
off-the-shelf 4G Android watch running Kip, a launcher that lets you leave your phone at home.**
Kip handles your music, podcasts, maps, messages and voice assistant from a charm you clip to
your bag or keys, and anyone can add to it with plugins and add-ons.

<p align="center">
  <img src="docs/img/kip-moods.gif" width="260" alt="Kip on the watch, acting out what the assistant is doing">
</p>

<p align="center">
  <img src="docs/img/kip-moods.jpg" width="720" alt="Kip's moods: listening, thinking, writing an email, reading, checking your calendar, send it?, done, say again?, lights on, battery low, charging, hi">
</p>

### Listen to music, podcasts and audiobooks

![Music, podcasts and audiobooks on the watch](docs/img/player.jpg)
![Now playing, music menu and podcast episode actions](docs/img/listening.jpg)

### Walk anywhere with Maps

![Maps and turn-by-turn walking directions](docs/img/maps.jpg)

### Messages, codes, lights and timers without a phone

![Quick settings, plugins, Signal, messages, 2FA codes and timers](docs/img/phone-free.jpg)

### Set it up and add things from your Mac with Kip Hub

![Kip Hub add-ons store and Jellyfin sign-in](docs/img/kip-hub.jpg)

<p align="center">
  <img src="docs/img/kip-hub-podcasts.jpg" width="520" alt="Kip Hub podcasts page: auto-download per show">
</p>

### Charge it on a printed dock, carry it on a keyring

![Charging dock and travel clip](hardware/charging-dock/preview.jpg)

## Features

- **Kip**, an animated 3D character who shows what the assistant is doing: listening,
  thinking, reading, writing, asking "send it?", done.
- **Voice assistant**: squeeze to talk to Muse. An offline mode handles timers, lights,
  music and messages on the watch with no agent at all.
- **Player** for music, audiobooks and podcasts, with cover-art grids, a progress ring,
  skip buttons, speed, sleep timer, skip silence and volume on the crown.
- **Offline podcasts**: episodes download on Wi-Fi and keep their place through drops and
  restarts.
- **AirPods and other earbuds** connect to the watch by themselves when you start listening.
- **Maps** with search and walking directions, and a buzz on your wrist before each turn.
  Free OpenStreetMap services, no keys.
- **Signal and WhatsApp**: read messages, have them read aloud, and reply by voice.
- **2FA codes** behind a PIN.
- **Lights** for TP-Link Kasa plugs and bulbs, and **timers and alarms**.
- **Over-the-air updates**: the watch installs each new build itself while Kip is idle
  ([how releases work](docs/RELEASES.md)).

## Add-ons

Install them from **Kip Hub** on your Mac, then press the gear to sign in. Kip signs in for
you, so you never type on the watch.

- **Jellyfin** (with the Jellify app): your own music library, streamed from your server.
- **Audiobookshelf**: your audiobooks, with your place kept in sync.
- **Pocket Casts**: your podcast subscriptions and Up Next, with per-show auto-download.
- **Picklebos**: book and cancel courts at Boston's Picklebos clubs, from Google Play (needs a Google
  account on the watch). Sign in on the watch with Continue with Google or an emailed code.

## Plugins

Switch them on in Kip Hub or on the watch (swipe up, then **Plugins**).

- **Signal**
- **WhatsApp**
- **Codes** (2FA)
- **Lights** (TP-Link Kasa)
- **Listening**
- **Timers**
- **Picklebos** (booking alerts and reminders; offers and news stay quiet)

## Hardware and SIM

- **Watch**: LOKMAT APPLLP 4 Pro, a round 4G Android watch (466×466 AMOLED, Android 8.1)
  with a nano-SIM slot, Wi-Fi, GPS and Bluetooth.
- **SIM**: any data SIM that works in your country keeps it online away from Wi-Fi. Wi-Fi
  alone works too. Tailscale is installed during setup so your home server is reachable from
  anywhere.
- **Assistant**: Meta Muse, through Meta's published gadget protocol
  ([muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk), Apache-2.0).
  You need a free Muse SDK token. Other backends can plug in behind the same interface.
- **Printable parts**: a [charging dock and travel clip](hardware/charging-dock/) that
  stop the magnetic charger dropping out, and a [keychain link](hardware/keychain-link/)
  that hangs the watch from a keyring like a charm.

## Set up a watch

Follow [docs/INSTALL.md](docs/INSTALL.md): turn on USB debugging on the watch, open
Kip Hub on a Mac, fill in your Wi-Fi and Muse token, and pair in the Muse app. Come back to
Kip Hub any time, over the cable or Wi-Fi, to change settings, logins and add-ons.

## For developers

| Path | What it is |
|---|---|
| `app/` | The Android launcher (needs the Android SDK; built in CI). |
| `muse-core/` | Pure Kotlin/JVM port of the Muse gadget protocol: BLE setup framing, pairing v5, Noise XX, envelopes, the VM link session, the device API. |
| `library/` | Clients for Jellyfin, Audiobookshelf and Pocket Casts. |
| `nav/` | Maps and walking directions: search (Photon, Nominatim), walking routes (Valhalla, OSRM), and following a route with buzzes before each turn. |
| `otp/`, `kasa/`, `intents/` | 2FA codes, TP-Link Kasa lights, and the offline commands. |
| `hardware/` | OpenSCAD sources and STLs for the dock, clip and keychain link. |
| `tools/setup_gui.py` | Kip Hub. |
| `tools/make_vectors.py` | Makes byte-for-byte test vectors from Meta's Python SDK. |
| `tools/fake_vm.py` | A local Muse VM built on Meta's Python SDK, for the interop test. |

Every push runs the launcher on a watch-shaped emulator and uploads screenshots of each
step (the `emulator` workflow).

### Testing the protocol port

```sh
gradle :muse-core:test                                   # vector tests
gradle :muse-core:test -DmuseSdk=../muse-gadget-sdk \
       -Dpython=.venv/bin/python                         # plus a full session against Meta's SDK
```

The vector tests check the Kotlin code byte for byte against Meta's Python
reference (pairing records, Noise handshake and transport frames, BLE
chunks). The interop test runs a whole session (handshake, `link.register`,
an invoke, a chat with streamed events) against a VM played by Meta's SDK.
