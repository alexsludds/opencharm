# Charging dock and travel clip for the APPLLP 4 Pro

![dock front, dock back, travel clip](preview.png)

## Why the stock charger keeps dropping out

The magnetic head is small and light, and its cable works as a lever on it. Nothing
locates the watch except the magnet, so a tug on the cable or a bump on the desk rocks
the head and lifts one pin for a few milliseconds. Charging just restarts, but USB data
(adb, updates) drops. Swapping in a "stronger magnet" cable doesn't fix the lever
problem, and LOKMAT's own replacement cable is sold out with 2/5 reviews.

## The idea

Keep the stock head, because its pins are guaranteed to match the watch, and take every
job away from the magnet except making contact:

- the head is press-fit into a pocket, so it can't slide or tilt;
- it sits 0.3 mm proud of the floor (`preload`), so the watch's weight pushes the pogo pins in;
- the watch drops into a cup with a lead-in chamfer and self-centres;
- slots for the lugs and the keychain link key it so it only goes in the right way round;
- the cable runs through a zig-zag strain relief, so a tug stops there, not at the head;
- coins or nuts in the base make the dock heavy enough not to skate around.

Two parts from one parametric file, `charm_charging_dock.scad`:

| Part | Use | Print |
|---|---|---|
| `dock` | desk / nightstand, face tilted 18° back | PETG or PLA, 0.2 mm, no supports needed for the cup |
| `clip` | pocket charging from a power bank; two arcs grip the body and a bridge holds the head on the back | TPU 95A (best) or PETG |

The STLs here use guessed head dimensions. **Measure first** (calipers): the head's
length, width and height without pins, cable diameter, where the pins sit relative to the
watch centre, and the watch body diameter. Set them at the top of the file, then export
with `openscad -D 'part="dock"' -o dock.stl charm_charging_dock.scad`. Print a
`head_clear` test first; 0.1 is tight, 0.25 is loose.

## Data over USB

The dock fixes the physical drops. For updates, also use adb over Wi-Fi so a cable
blip can never kill a push:

```sh
adb tcpip 5555            # once, while on USB
adb connect <watch-ip>:5555
```

Wireless adb resets after a reboot on Android 8.1, so re-run `adb tcpip` over USB then.

## Options considered and rejected

- **Qi retrofit**: the watch has no receive coil and the back is full of sensors and
  the pogo pads. It means opening a sealed watch and losing water resistance. No.
- **Stronger-magnet replacement cable**: no published pinout or magnet spec for these, and
  it doesn't fix the cable lever. Not worth it on its own.
- **Custom pogo cradle** (e.g. Adafruit's 4-pin 0.1" magnetic USB cable, $4.95, which
  carries D+/D−): only works if the watch's pads happen to be on a 2.54 mm pitch. Worth
  revisiting once the pad pitch is measured; the dock's head pocket can be swapped for it.
