# opencharm

A native Android launcher that turns a small round Android watch (built for
the LOKMAT APPLLP 4 Pro: 466×466 AMOLED, Android 8.1) into a phone-free
assistant charm. Kip, an original cartoon character, lives on the screen and
acts out what the agent is doing.

Backends plug in behind one interface. Meta Muse comes first, as a Muse
"community gadget" speaking Meta's published gadget protocol
([muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk),
Apache-2.0).

## Set up a watch

Follow [docs/INSTALL.md](docs/INSTALL.md): turn on USB debugging on the watch, open
Kip Hub on a Mac, fill in your Wi-Fi and Muse token, and pair in the Muse app. Come back to
Kip Hub any time, over the cable or Wi-Fi, to change settings, logins and add-ons.

## Layout

| Path | What it is |
|---|---|
| `muse-core/` | Pure Kotlin/JVM port of the Muse gadget protocol: BLE setup framing, pairing v5, Noise XX, envelopes, the VM link session, the device API. |
| `app/` | The Android launcher (needs the Android SDK; built in CI). |
| `nav/` | Maps and walking directions: search (Photon, Nominatim), walking routes (Valhalla, OSRM), and following a route with buzzes before each turn. Free OpenStreetMap services, no keys. |
| `tools/make_vectors.py` | Makes byte-for-byte test vectors from Meta's Python SDK. |
| `tools/fake_vm.py` | A local Muse VM built on Meta's Python SDK, for the interop test. |

## Testing the protocol port

```sh
gradle :muse-core:test                                   # vector tests
gradle :muse-core:test -DmuseSdk=../muse-gadget-sdk \
       -Dpython=.venv/bin/python                         # plus a full session against Meta's SDK
```

The vector tests check the Kotlin code byte for byte against Meta's Python
reference (pairing records, Noise handshake and transport frames, BLE
chunks). The interop test runs a whole session (handshake, `link.register`,
an invoke, a chat with streamed events) against a VM played by Meta's SDK.
