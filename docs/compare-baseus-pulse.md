# Comparison: Baseus Pulse vs BP1 Control

Baseus Pulse is the app at https://github.com/EduDominguezR/app-bp1-pro. It controls the Baseus Bass BP1 Pro over Bluetooth Low Energy (BLE). BP1 Control (this app) uses classic Bluetooth SPP/RFCOMM.

License note: Baseus Pulse has no `LICENSE` file, so all rights are reserved by default. This document takes ideas and behaviour notes only. We do not copy code or assets from Baseus Pulse.

## 1. Feature table

| Feature | Baseus Pulse | BP1 Control | Who is ahead |
|---|---|---|---|
| Transport | BLE GATT, service `53527aa4-29f7-ae11-4e74-997334782568` | Classic Bluetooth SPP/RFCOMM, channels 1, 2, 3, 8 | Different; Pulse uses less power, BP1 Control works on the classic link the phone already uses for audio |
| Battery, left/right/case | Percentages with explicit states (in case, charging, stale, unknown, error); unknown never shown as 0% | Percentages for left, right and case, plus a low-battery notification | Pulse on state clarity |
| Battery delivery | Pushed by the earbuds; no on-demand command documented | Pushed by the earbuds (`AA02`, `AA27`) | Tie |
| ANC | Normal / ANC / Transparency, with strength; shows requested vs confirmed mode and reflects earbud touch changes | Off / Cancel / Transparent, strength 0..100 | Pulse on requested-vs-confirmed feedback |
| Game mode (low latency) | Yes | Yes (`BA24`) | Tie |
| Hardware EQ presets | 4 presets | 8 presets | BP1 Control |
| Custom EQ upload to earbuds | No | Yes, 8-band custom EQ upload (`BA31`) | BP1 Control |
| Software EQ | 10-band DSP with preamp and limiter, but only on the app's own test tone | None | Pulse on feature count, but it does not change other apps' audio |
| Sound effects (bass boost, LDAC, dynamic sound) | No | Yes (`BA53`/`BA54`, `BA74`/`BA75`, `BA91`/`BA92`) | BP1 Control |
| 8D / spatial sound | No | Yes (`BA42`/`BA43`) | BP1 Control |
| Gestures | No | Yes, single/double/triple/long for left, right and both | BP1 Control |
| In-ear detection | No | Yes (`BA25`/`BA26`) | BP1 Control |
| Reconnect | Manual connect screen | Automatic reconnect while wanted | BP1 Control |
| Connect popup / notification | Yes, can be turned off in settings | Low-battery notification only | Pulse |
| Model identification | By BLE name plus GATT service; generic image if unconfirmed | No model identification | Pulse |
| Themes | Deep Obsidian and Liquid Glass (dark styles) | One dark theme | Pulse |
| Advanced diagnostics | BLE frame log with masked MAC, export to text, off by default | Hex log of sent and received frames | Pulse on privacy and export |
| Local preferences | DataStore, no MAC stored (per README) | SharedPreferences (`auto`) | Pulse uses a modern store |
| Android support | Android 7.0 (API 24) and up | Android 12 (API 31) and up | Pulse on device reach |
| Tests | Unit tests for protocol, session reducer, model id, DSP, theme migration | No automated tests in repo | Pulse |
| Launcher icon | App icon (not documented in detail) | Transparent adaptive icon, case at about 64% of canvas | BP1 Control |

## 2. What Baseus Pulse does better, and how much work each would take

- Requested-vs-confirmed ANC state with a clear "sent but not confirmed" status. Medium work: add a status field per command in `Bp1Protocol` callers and the UI, using the ack bytes we already decode (`AA54`, `AA75`, `AA92`).
- Explicit battery states instead of a bare percentage. Medium work: change battery handling in `MainActivity` to keep an enum state (in case, charging, stale, unknown, error) and never treat unknown as 0%.
- Popup and notification when the earbuds connect, with a setting to turn it off. Small work: reuse the existing notification channel code and add a preference.
- Model identification by name and service, with a generic image when unsure. Small-to-medium work: match the Bluetooth name and show a fallback image; no protocol change.
- Advanced diagnostics with masked MAC and export. Medium work: extend the existing hex log with a mask and an export action.
- DataStore preferences. Medium work: replace `SharedPreferences` with DataStore and migrate keys.
- Support for Android 7+. Large work: lower `minSdk`, handle older permission models and Bluetooth APIs.
- Unit tests. Medium work: add a JVM test module for `Bp1Protocol` and the stream parser.

## 3. What BP1 Control has that Baseus Pulse does not

- Bass boost switch (`BA53`/`BA54`).
- LDAC switch (`BA74`/`BA75`).
- Dynamic sound selector with levels 1..3 (`BA91`/`BA92`).
- 8D / spatial sound, Off / Music / Cinema (`BA42`/`BA43`).
- In-ear detection switch (`BA25`/`BA26`).
- Low-latency game mode (`BA24`).
- Gesture mapping for single, double, triple and long taps on left, right and both (`BA22`).
- 8 EQ presets plus an experimental 8-band custom EQ upload (`BA31`).
- Automatic reconnect while connected and wanted.
- Low-battery notification.
- Noise control strength 0..100 with presets (`BA33`/`BA34`).
- Hex log of sent and received frames.
- Transparent adaptive launcher icon.

## 4. Protocol notes worth knowing

- Baseus Pulse uses BLE GATT; BP1 Control uses classic SPP/RFCOMM. They do not share a transport, so a feature port is a protocol port, not a copy.
- Baseus Pulse cites an open question on EQ presets: `BA42` versus `BA43`. BP1 Control uses `BA42`/`BA43` for spatial sound, and `BA31` for EQ. Treat the `BA42`/`BA43` EQ question as unverified until tested on real hardware.
- Baseus Pulse states that battery cannot be polled on demand; values arrive when the earbuds send them (on connect, or when the case opens or closes). BP1 Control already relies on pushed `AA02` and `AA27` frames.

## 5. Bugs or weak points in Baseus Pulse we should not copy

- The README says no MAC address is stored, but the code keeps `last_mac` in DataStore and shows the MAC on the connection screen.
- `parseAck` returns a generic ACK for any payload of two bytes or less, and `handleIncomingPacket` runs it three times for every packet. One short ack can mark ANC, game mode and EQ as "sent without confirmation" even when it belongs to none of them.
- Command status is set to "sending" before the packet is sent, and an unconfirmed result is assumed after a fixed delay. A late specific ack can be missed.
- `parseBatteryResponse` treats `AA27` as a three-field battery frame (left, right, case). The documented BP1 Pro frames are `AA02 <left> 00 <right> 01` for earbuds and `AA27 <case>` for the case, so this parsing does not match real traffic.
- `encodeBatteryQuery` sends `AA27`, which the project's own README says is not a documented on-demand query.
- The software EQ only processes the app's own test tone and does not affect other apps' audio. Presenting it as an equalizer can mislead users.
- The project has no `LICENSE` file, so default copyright applies.

## 6. Shortlist of changes for BP1 Control, ranked

1. Add requested-vs-confirmed state for ANC, bass boost, LDAC and dynamic sound. Effort: medium.
2. Make battery states explicit (in case, charging, stale, unknown, error) instead of treating 0 as empty. Effort: medium.
3. Add a connect popup and notification with a setting to turn it off. Effort: small.
4. Add masked, exportable diagnostics for the hex log. Effort: medium.
5. Lower `minSdk` only after a real device test matrix; otherwise keep Android 12. Effort: large.

Take ideas from Baseus Pulse, not code. Its licence status is "all rights reserved" until a `LICENSE` file is added.
