# Android Auto on SDL dashes (experimental, Android)

With the **Motorize-compatible** (SDL) profile, Pillion can show **Android Auto** on the dash instead of
mirroring the phone screen. Pillion acts as an Android Auto *head unit*:

```
Google Android Auto ──AAP over TLS, 127.0.0.1:5277──▶ Pillion (head unit)
                                                       │ H.264 → MediaCodec decoder
                                                       ▼
                                   AndroidAutoDisplay (SdlRemoteDisplay)
                                                       │ SDL re-encodes (dash's resolution/bitrate)
                                                       ▼
                                    Tracer dash (Wi-Fi TCP or USB) ◀── joystick → Android Auto keys
```

Compared with screen mirroring:
- **No MediaProjection.** Nothing captures the phone screen, so it keeps running with the screen off.
- **Native layout for the dash.** Android Auto lays its UI out at the dash's aspect ratio (it streams
  800×480 with margins that leave a 16:9 800×450 area for a 640×360 dash), instead of a squashed phone screen.
- **Real controls.** The bike's joystick becomes Android Auto input, not ADB `input keyevent`:

  | Bike control | SDL name sent by the Tracer 9 GT (2026) | Android Auto |
  |---|---|---|
  | Joystick up / down | `PRESET_4` / `PRESET_5` | rotary −1 / +1 (moves the focus through lists) |
  | Joystick left / right | `PRESET_2` / `PRESET_3` | D-pad left / right |
  | Joystick press | `PRESET_1` | select (D-pad centre) |
  | Other button, short / long | `PRESET_0` | Back / Home |
  | Hold to leave the cast screen | `PRESET_6` (long) | not mapped; the dash uses it itself |

  Other dashes may send media-style names (`TUNEUP`/`TUNEDOWN`, `SEEKLEFT`/`SEEKRIGHT`, `OK`,
  `CUSTOM_BUTTON`) or navigation names (`NAV_PAN_*`, `NAV_CENTER_LOCATION`). These are mapped the same way.

- SDL only delivers presses for buttons the app subscribes to. When the dash activates Pillion, Pillion
  subscribes to every button the dash advertises and logs the list (`sdl: dash buttons = …`).
- Audio isn't routed through Pillion: Android Auto keeps playing media and guidance on the phone, so it
  goes to the Bluetooth helmet as usual. The Assistant microphone isn't supported yet.
- Pillion reports the driving status as *unrestricted* and follows the phone's dark mode for night mode.

## Setup

1. **Head-unit certificate.** Android Auto only accepts head units that present a Google-signed
   certificate. Pillion doesn't ship one. For a local build, put the PEM certificate and the PKCS#8 private
   key at `androidApp/src/main/assets/aa/aa_cert` and `androidApp/src/main/assets/aa/aa_privkey` and keep them
   out of git, for example with `.git/info/exclude`. Without them, the Settings switch is disabled.
2. **Enable Android Auto's head unit server.** You have to do this again after every reboot and after
   every Android Auto update:
   1. Open the Android Auto settings and tap **Version** 10 times to unlock developer settings.
   2. In developer settings, turn on **Add new cars to Android Auto** (older versions call it *Unknown
      sources*).
   3. In the ⋮ menu, tap **Start head unit server**.
3. In Pillion: **Settings → Android Auto → Show Android Auto on the dash**. Set up the link the same way as
   for mirroring: join the bike's Wi-Fi (Settings → Wi-Fi link) or use USB. Then tap **Start**. No
   screen-capture prompt appears.
4. Activate the app on the dash (HOME-hold, the same as for Motorize). When the dash activates Pillion,
   Pillion connects to Android Auto and the dash shows it.

**Text size.** The *Android Auto text size (dpi)* slider sets the density Pillion advertises. A lower dpi
gives bigger text and fewer items. The default is 140. Restart the session after changing it.

## Why the head unit server (Android Auto 17.4+)

Older open-source head units start Android Auto themselves through "self mode" intents
(`WirelessStartupActivity`/`Receiver`). Since Android Auto 16.4/17.4 those entry points are disabled or
not exported. The developer **head unit server** is the path that still works: Android Auto listens on
`127.0.0.1:5277`, and Pillion connects to it. Until the server is running, Pillion's status reads *Start
the head unit server in Android Auto*, and Pillion keeps retrying with backoff (1.5 s up to 12 s).

The phone is bound to the bike's Wi-Fi with `bindProcessToNetwork`. Loopback isn't affected: Android's
`local` routing table is checked before the per-network rules.

## Testing without the bike

A dev-only activity runs the whole Android Auto stack on the phone and renders it into a 640×360 box. It
has buttons for the joystick:

```
adb shell am start -n app.pillion/app.pillion.android.aa.AaPreviewActivity
```

Logs use the `Pillion` logcat tag with an `aa:` prefix. *Share debug logs* also includes them.

## Implementation

The protocol is a clean-room implementation in Kotlin. It uses no protobuf runtime and no generated
classes.

| Piece | Where |
|---|---|
| Protobuf wire writer/reader | `composeApp/.../aa/Proto.kt` |
| AAP framing + fragment reassembly | `composeApp/.../aa/AapFrame.kt` |
| Message ids, builders, service discovery, margins | `composeApp/.../aa/AaMessages.kt` |
| Session logic (channel open, media setup/ack, focus, sensors, input binding) | `composeApp/.../aa/AaSessionLogic.kt` |
| Socket, version exchange, TLS (SSLEngine/Conscrypt), read loop, writer thread | `androidApp/.../aa/AaHeadUnitSession.kt` |
| H.264 decoder → surface | `androidApp/.../aa/AaVideoDecoder.kt` |
| SDL dash content | `androidApp/.../aa/AndroidAutoDisplay.kt` |
| Settings, session ownership, bike buttons, night mode | `androidApp/.../aa/AndroidAuto.kt` |

The session goes through these steps:
1. Version request (v1.2) in clear text.
2. TLS handshake. Pillion is the TLS client, and the TLS records travel inside clear `SSL_HANDSHAKE`
   frames.
3. Auth-complete.
4. From then on, every frame is one encrypted TLS record.

Pillion advertises these services: sensors (driving status, night), H.264 video, keys plus the rotary,
one system-audio sink, and the microphone. Android Auto refuses a head unit that has no audio sink. The
audio is acknowledged and then discarded.

## Known limits

- The head unit server has to be started by hand in Android Auto, again after every reboot or update.
- The Tracer gives SDL 512 kbit/s at 640×360. Pillion streams at 20 fps so each frame stays sharper.
- No touch input, because the Tracer dash has no touchscreen, and no Assistant microphone.
