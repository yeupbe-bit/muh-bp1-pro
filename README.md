# BP1 Control

Unofficial Android controller for **Baseus Bass BP1 Pro** earbuds. It speaks
the classic-Bluetooth SPP control protocol used by the Baseus Home app, so
audio keeps flowing over the normal Bluetooth audio connection.

The protocol notes come from
[github.com/ryann-g/bp1pro-linux](https://github.com/ryann-g/bp1pro-linux)
(MIT, see `LICENSE.txt`).

## Features

- Connect / disconnect the bonded BP1 Pro over RFCOMM (SPP UUID, then
  channels 1, 2, 3, 8) with automatic reconnect while connected.
- Live battery for left earbud, right earbud and charging case, with a low
  battery notification.
- Noise control: Off / Cancel / Transparent and cancelling strength 0..100.
- 8D / spatial sound: Off / Music / Cinema.
- 8 EQ presets (tap to select, press and hold to rename) and an experimental
  8-band custom EQ upload.
- In-ear detection and low-latency game mode switches.
- Gesture mapping (single / double / triple / long x left / right / both)
  with a list of the last saved bindings.
- Hex log of sent and received frames.

## Build

Requirements: JDK 17 and an Android SDK with platform 35 (Android Studio
works). Pick one of these:

- **Android Studio**: open the project folder and run it on a device or build
  the debug variant.
- **Gradle 8.9** (the version the GitHub Actions workflow installs):

  ```sh
  gradle assembleDebug
  ```

- **Gradle wrapper** (optional, generates `gradlew` and the wrapper jar):

  ```sh
  gradle wrapper --gradle-version 8.9
  ./gradlew assembleDebug
  ```

The APK is written to `build/outputs/apk/debug/bp1-debug.apk`.

## Use

1. Pair the earbuds in Android Bluetooth settings.
2. Allow the Nearby devices permission when the app asks (needed to talk to
   a bonded Bluetooth device).
3. Tap **Connect**. The Baseus app locks the control channel, so close it on
   other phones while connecting.
4. Turn on **In-ear detection** / **Low-latency game mode** only after the
   status shows Connected.

## Launcher icon

All icons come from the owner's logo `bp1prologo.png` (the dark charging
case with the white "b", the seam and the green LED, transparent background).
`tools/make_icons.py` scales it down with high-quality resampling and leaves
about 10% padding on each side so round and squircle launcher masks do not
cut the case. It writes `src/main/res/mipmap-*/ic_launcher.png`
(48 / 72 / 96 / 144 / 192 px) and `icon/ic_launcher-512.png`. The workflow
`.github/workflows/icons.yml` runs the script and commits the icons when the
logo or the script changes.
