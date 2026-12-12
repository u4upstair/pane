<p align="center">
  <img src="assets/logo.png" width="120" alt="Pane logo">
</p>

<h1 align="center">Pane</h1>
<p align="center">Your Mac, on this screen.<br>An open-source Android receiver that lets a Mac mirror its display to your phone or tablet over Wi‑Fi.</p>

---

Pane makes your Android device show up in the Mac's **Control Center → Screen Mirroring** list.
Pick it, and your Mac's screen appears on the phone.

## Features

- **Up to 4K.** The phone asks the Mac for the best picture its hardware H.264 decoder can really handle
  (3840×2160 where supported, 60 fps where supported) and falls back automatically when it can't.
- **Fits any screen.** The picture shape follows the phone's real screen, the picture is always letter-boxed
  correctly, and the app UI adapts to portrait, landscape, tablets, foldables and split-screen.
- **Picture quality:** Auto, 1080p, 1440p or 4K, on the home screen and in the streaming overlay.
  AirPlay lets the Mac choose the stream size and it only reads the receiver's wishes when it connects, so
  changing quality while mirroring ends the connection (the receiver stays visible) and you choose the phone
  in Screen Mirroring once more. Pane cannot reconnect the Mac by itself.
- **Sound on the Mac or on Pane.** Choose where the Mac's audio plays, before connecting or while mirroring.
  *Pane* (default) plays it on the phone (speaker, wired or Bluetooth headphones) and the Mac's volume slider controls it.
  *Mac* keeps it on the Mac: Pane stops decoding and playing audio and stops advertising itself as a speaker.
  Whether macOS reacts to this change in the middle of a session depends on the macOS version; every
  transition is written to the Diagnostics log.
- **Pinch to zoom.** Pinch, drag to pan, double-tap to jump between 1× and 2.5× (up to 6×). The picture never
  leaves the screen. A single tap still shows or hides the controls.
- **Comes back cleanly.** Leaving the app and returning shows the latest Mac screen at once instead of a black
  picture: the decoder keeps running in the background and the last frame is held, with a screenshot as a safety net.
- **A friendly, animated home screen.** A purple hero card whose colour follows the state (off, waiting, connecting),
  a bold title with the state word in a white box on a living squiggle, and the four squares of the logo
  breathing, circling or racing depending on what the receiver is doing. Picture and Sound are big tiles
  that bounce when selected. Everything rises into place on arrival and respects the system's
  "remove animations" setting. The technical log is still there under the sliders button for bug reports.
- Low-latency hardware decoding, no account, no cloud, no ads.

## Install

Download the latest `Pane-vX.Y.Z.apk` from the [Releases](../../releases) page, allow installing from
unknown sources for your browser or file manager, and open it. Each release lists a SHA‑256 checksum
(`sha256sum Pane-vX.Y.Z.apk`). Requires Android 8.0 (API 26) or newer.

## Build and run

1. Open the `Pane` folder in Android Studio (Hedgehog or newer) and let Gradle sync.
2. Install **NDK (Side by side)** and **CMake** from *Settings → Languages & Frameworks → Android SDK → SDK Tools*
   (needed for the native FairPlay code).
3. Enable USB debugging on the phone, plug it in, press **Run**.
4. In the app tap **Start receiving**, keep the phone and the Mac on the same Wi‑Fi network
   (no guest network, no client isolation), then choose the phone in the Mac's Screen Mirroring menu.

Command line: `./gradlew :app:assembleDebug` (needs the Android SDK, NDK and CMake). For a signed release build,
copy `keystore.properties.example` to `keystore.properties` and run `./gradlew :app:assembleRelease`.
Pushing a tag such as `v0.4.0` builds and publishes a signed APK through GitHub Actions
(see `.github/workflows/release.yml`; it needs the repository secrets `PANE_KEYSTORE_BASE64`,
`PANE_KEYSTORE_PASSWORD`, `PANE_KEY_ALIAS` and `PANE_KEY_PASSWORD`).

## How 4K works

The Mac sizes its mirror stream to the display the receiver advertises in `GET /info`.
`DisplayProfile.kt` picks that size:

1. Start from the phone's real screen shape (aspect ratio).
2. Apply the quality setting (Auto = native resolution, capped at 4K).
3. Ask `MediaCodecList` whether the phone's H.264 decoder supports that size and frame rate;
   if not, step down (3840 → 3200 → 2560 → 1920 → 1600 → 1280 pixels on the long edge).

4K H.264 at 60 fps can use tens of Mbit/s, so a 5 GHz / Wi‑Fi 5 or 6 network is strongly recommended.
If video stutters, lower the picture quality.

## Project layout

| Path | What it does |
| --- | --- |
| `MainActivity.kt` | Home screen, streaming overlay, rotation/resize handling, freeze-frame |
| `ZoomController.kt` | Pinch, pan, double-tap zoom and the tap that toggles the overlay |
| `TileSelector.kt`, `WaveView.kt`, `PaneGlyph.kt` | Home screen: animated tile selector, squiggle, logo glyph |
| `SegmentedControl.kt`, `MaxWidthLinearLayout.kt` | Segmented control and width-capped panel of the streaming overlay |
| `AudioOutput.kt` | The "sound on Mac or Pane" setting |
| `DiagnosticsActivity.kt` | Technical log + share buttons |
| `ReceiverState.kt` | Shared state (off / ready / connecting / streaming) the UI listens to |
| `DisplayProfile.kt` | Picture size, frame rate and quality setting |
| `ReceiverCore.kt` | mDNS advertisement (`_airplay._tcp`, `_raop._tcp`) and Wi‑Fi multicast lock |
| `RtspServer.kt` | AirPlay control channel on TCP 7000 (`/info`, `fp-setup`, `SETUP`, `TEARDOWN` for single streams or the whole session, ...) |
| `FairPlay.kt`, `Playfair.kt`, `cpp/` | FairPlay handshake and key decryption (ported from UxPlay) |
| `MirrorServer.kt` | Receives and decrypts the video stream |
| `VideoOutput.kt` | Hardware H.264 decoder drawing onto the screen; parks instead of releasing when the app is in the background |
| `AudioReceiver.kt` | Decrypts, decodes (AAC-ELD / AAC-LC) and plays the mirroring audio |
| `TimingClient.kt` | Answers the Mac's timing requests |
| `res/` | Responsive layouts (`layout/`, `layout-land/`, `values-sw600dp/`, `values-sw840dp/`), logo and icon |

## Known limits

- Picture quality cannot change live: the Mac needs one click in Screen Mirroring after "Reconnect". Only a macOS companion app could avoid that.
- Audio is AAC (the format macOS uses for mirroring). ALAC is not supported because Android has no ALAC decoder. Video and sound are not
  actively synchronised, so expect a small offset (a fraction of a second).
- H.264 only (no HEVC).
- The receiver runs while the app is open; there is no background service yet.
- Tested against the open-source UxPlay behaviour the protocol code is based on. macOS versions differ:
  please open an issue with the Diagnostics log if your Mac does not list the phone or shows no picture.

## Security

There is no pairing or password: while the receiver is running, any device on the same Wi‑Fi can start a
mirroring session. Use Pane on networks you trust and press **Stop** when you are done.
See [SECURITY.md](SECURITY.md).

## Contributing

Issues and pull requests are welcome. Good first areas: audio/video sync, ALAC, a foreground service,
HEVC support, a custom device name setting.

Before publishing under your own name, change the package / application id `dev.pane.receiver`
(`app/build.gradle.kts`, `AndroidManifest.xml`, the Kotlin `package` lines and the JNI function name
`Java_dev_pane_receiver_Playfair_decrypt` in `app/src/main/cpp/playfair_jni.c` must all match).

## License

**GPL‑3.0.** Pane includes FairPlay code ported from [UxPlay](https://github.com/FDH2/UxPlay)
(GPL‑3, see `app/src/main/cpp/playfair/LICENSE.md`), so the whole project has to be released under
the GPL‑3.0 as well. The full text is in [`LICENSE`](LICENSE).

"AirPlay", "Mac" and "macOS" are trademarks of Apple Inc. Pane is an independent project and is not
affiliated with or endorsed by Apple.
