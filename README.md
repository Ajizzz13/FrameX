<p align="center">
  <img src="docs/app-icon.svg" alt="FrameX icon" width="96" height="96" />
</p>

<h1 align="center">FrameX</h1>

<p align="center">
  <a href="https://github.com/Ajizzz13/FrameX/actions/workflows/build.yml"><img src="https://github.com/Ajizzz13/FrameX/actions/workflows/build.yml/badge.svg" alt="Build" /></a>
  <a href="https://github.com/Ajizzz13/FrameX/releases/latest"><img src="https://img.shields.io/github/v/release/Ajizzz13/FrameX?label=release&amp;color=2997FF" alt="Latest release" /></a>
  <a href="https://github.com/Ajizzz13/FrameX/releases"><img src="https://img.shields.io/github/downloads/Ajizzz13/FrameX/total?label=downloads&amp;color=2997FF" alt="Downloads" /></a>
  <img src="https://img.shields.io/badge/Android-10%2B%20(API%2029%2B)-3DDC84?logo=android&amp;logoColor=white" alt="Android 10+ (API 29+)" />
  <img src="https://img.shields.io/badge/Kotlin%20%2B%20Rust-1D1D1F?logo=rust&amp;logoColor=white" alt="Kotlin and Rust" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-PolyForm%20Noncommercial%201.0.0-blue" alt="PolyForm Noncommercial License 1.0.0" /></a>
</p>

Screen recorder for Android built around a zero-copy capture path, variable frame rate timestamps, adaptive bitrate, and an in-memory instant replay buffer.

FrameX records the screen through a `VirtualDisplay` that renders straight into a hardware `MediaCodec` input surface. The encoded stream is muxed into fragmented MP4 by a Rust engine, so a recording opens instantly and variable frame timing survives intact. A Kotlin and Compose shell handles permissions, projection consent, audio capture, and the control surface.

## What it does

- **Zero-copy video path**: `MediaProjection` feeds a `VirtualDisplay` backed by the hardware encoder surface. Frame pixels are not copied through the CPU on the normal path.
- **Variable frame rate**: presentation timestamps from the encoder are preserved, so a 90 fps or 120 fps game stays smooth instead of being forced into a fixed 60 fps grid. Fixed 60, 90, and 120 modes are available as pacing hints.
- **Display refresh control**: choose Auto, 60, 90, 120, or 144 Hz for the `VirtualDisplay`. On Android 14 and newer the selected rate is requested through `VirtualDisplayConfig.Builder.setRequestedRefreshRate`, and Auto follows the highest physical display mode. On older Android versions the virtual display keeps the system default refresh rate.
- **Hardware codecs**: HEVC and H.264 with automatic fallback from HEVC to H.264 when the device rejects the first choice. HEVC codec configuration from MediaCodec is accepted in hvcC or Annex B form and normalized to hvcC before muxing.
- **Adaptive bitrate**: encoder queue depth and thermal signals adjust the target bitrate while recording. Thermal throttling shows a warning badge and never stops the recording on its own.
- **Instant replay**: a configurable 15, 30, or 60 second ring buffer in native memory saves the recent fragments to a separate MP4 while the main recording keeps running.
- **Audio**: low-latency microphone capture through Oboe in C++, internal playback capture through the platform playback capture API, mixed in the Rust engine before AAC encoding.
- **Fragmented MP4**: fast-start output written by the Rust muxer, with one `moof` and `mdat` pair per sample.
- **Foreground service**: recording continues while the app is in the background, with Stop and Save replay actions in the notification.
- **English and Indonesian UI**: localized strings, light and dark themes that follow the system or can be pinned manually.

## Project layout

```text
app/                         Android application
  src/main/java/io/framex/app/
    bridge/                  JNI declarations for the Rust engine
    audio/                   Oboe, playback capture, AAC encoder wrappers
    recorder/                Service, repository, formatting, models
    ui/                      Compose theme, tokens, icons, recorder screen
  src/main/cpp/              Oboe microphone capture, RGBA to I420 fallback
  src/main/res/              Localized resources, theme, launcher icon
  src/test/                  JVM unit tests
rust/                        Cargo workspace
  framex-core/               Session state, config, pacing, mixer, JNI bridge
  framex-muxer/              Fragmented MP4 writer
  framex-replay/             Memory-mapped ring buffer
  framex-controller/         Adaptive bitrate and thermal controller
scripts/build-rust-android.sh  Cross-compiles libframex_core.so for each ABI
.github/workflows/build.yml    CI: format, clippy, tests, lint, APK build
docs/DESIGN.md                 Design tokens and contrast ratios
THIRD_PARTY_NOTICES.md         Third-party licenses
```

## Requirements

- Android SDK platform 35 and build tools 35.0.0
- Android NDK r26b (`26.1.10909125`) and CMake 3.22.1
- JDK 17
- Rust stable with the `aarch64-linux-android`, `armv7-linux-androideabi`, and `x86_64-linux-android` targets

The application targets Android 15 (API 35) and supports Android 10 (API 29) and newer.

## Build

Point the build at your SDK and NDK, then compile the native engine and the app:

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/26.1.10909125"
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
./scripts/build-rust-android.sh
./gradlew testDebugUnitTest lintDebug assembleRelease
```

The release APK is written to `app/build/outputs/apk/release/`. The build script copies `libframex_core.so` into `app/src/main/jniLibs` for `arm64-v8a`, `armeabi-v7a`, and `x86_64`. C++ sources for the Oboe audio bridge are compiled by Gradle through CMake and Prefab.

To sign a release build with your own key, set `FRAMEX_KEYSTORE_PATH`, `FRAMEX_KEYSTORE_PASSWORD`, `FRAMEX_KEY_ALIAS`, and `FRAMEX_KEY_PASSWORD` before invoking Gradle. Without those variables the release build falls back to the debug signing config so the APK stays installable for testing.

### Continuous integration

Every push to `main`, version tag (`v*`), and pull request runs two jobs on GitHub Actions:

1. **Rust engine**: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, and `cargo test --workspace`.
2. **Android APK**: installs the NDK and CMake, cross-compiles the Rust libraries, runs `./gradlew testDebugUnitTest lintDebug assembleRelease`, packages the universal APK with a `.sha256` checksum, and uploads both as an artifact.

When the four release signing secrets (`FRAMEX_KEYSTORE_BASE64`, `FRAMEX_KEYSTORE_PASSWORD`, `FRAMEX_KEY_ALIAS`, and `FRAMEX_KEY_PASSWORD`) are configured, pushing to `main` (if the `v<versionName>` release does not exist yet) or pushing a `v*` tag automatically publishes a GitHub Release with the signed universal APK and its SHA-256 checksum.

The workflows can also be started manually from the Actions tab.

## How recording works

1. The activity asks for microphone permission when a microphone source is enabled, then launches the system screen capture consent dialog.
2. `RecordingService` starts as a foreground service, creates the projection, and initializes a native session with a JSON config.
3. A hardware video encoder is configured in surface input mode with realtime priority and an operating rate that matches the selected mode or, in Auto, the display capability capped at 120 fps. Its codec specific data is passed to the native session, which normalizes Annex B HEVC parameter sets to hvcC and opens the fragmented MP4 header.
4. A `VirtualDisplay` renders into the encoder surface at the selected refresh rate. On Android 14 and newer FrameX builds a `VirtualDisplayConfig` and invokes the hidden `MediaProjection.createVirtualDisplay(VirtualDisplayConfig.Builder, ...)` overload through HiddenApiBypass; if that call fails it logs a fallback event and uses the public overload. Before Android 14 the public overload uses the system default refresh rate. Encoded access units are copied out, the encoder buffer is released, and the sample is submitted to Rust with its original timestamp and flags. The Rust muxer writes fragments on a dedicated worker thread, so disk I/O stays off the encoder callback path; Annex B samples are length-prefixed as they are written.
5. Audio sources feed 48 kHz stereo PCM into the Rust mixer. The mixed audio is drained back to Kotlin, encoded to AAC, and submitted alongside video.
6. Encoder queue depth and thermal status are reported to the controller, which can lower or raise the video bitrate without touching the timeline.
7. On stop, the service drains pending samples, closes the muxer, and copies the temporary MP4 into public storage through MediaStore. The event log and saved file line show the public path, for example `Movies/FrameX/rec_20261230_120000.mp4`. If Movies is unavailable, `Download/FrameX` is tried in the downloads collection; the private temporary file is removed after the publish attempt and a storage error is shown if both collections fail.

Instant replay renders the recent fragments from the ring buffer into a private temporary MP4, publishes it to the same public folder, removes the temporary file, and then updates the event list and notification with the public path. Saving a replay leaves the main recording running.

## Permissions and limitations

- **Screen capture**: the system consent dialog is required for every recording session. If consent is denied, FrameX shows a short explanation and does not start the service.
- **Microphone**: optional. Recording works with internal audio only, microphone only, both, or neither.
- **Internal audio**: playback capture only receives apps that permit capture, and the source must be enabled. Some apps and DRM-protected content will stay silent by design.
- **Encoder support**: the available codecs depend on the device. FrameX falls back to H.264 when HEVC cannot be configured, and reports a clear error if no supported encoder can start.
- **Storage**: finished recordings and replays are copied to public `Movies/FrameX` with `Download/FrameX` as fallback using MediaStore, so no broad storage permission is needed on Android 10 and newer. While recording, the active file stays in app private storage; publishing requires free space for one public copy before the temporary file is removed.
- **Virtual display refresh**: the public `MediaProjection` API has no refresh rate parameter. FrameX requests refresh rates on Android 14 and newer through HiddenApiBypass (`org.lsposed.hiddenapibypass:hiddenapibypass:6.1`, Apache 2.0). The platform may round the requested rate to a divisor of the panel refresh rate or ignore it; the event log reports the active rate or the fallback. Android 10 to 13 always use the system default because the public capture surface has no refresh rate control. Distribution on Google Play is subject to that store's policy on non-SDK interfaces.

## Tests

- Rust unit tests cover config validation, frame pacing, the audio mixer, fragmented MP4 output, HEVC Annex B to hvcC conversion, Annex B sample normalization, session state transitions, replay extraction, and the adaptive bitrate controller.
- JVM unit tests cover duration and size formatting, public media path formatting, stats parsing, refresh rate option resolution, settings locking, saved path reporting, event log ordering, and theme mode persistence.
- Compose interaction tests run on Robolectric and click through the recorder screen: start, theme cycling, every setup chip including 90, 120, and 144 Hz refresh rates, audio and replay toggles, stop, save replay, replay saved feedback, thermal warning while recording, error guidance, and dismiss.
- Instrumented device tests are not part of the repository because recording behavior depends on hardware encoders and projection consent.

## License

FrameX source code is licensed under the PolyForm Noncommercial License 1.0.0 (noncommercial use only). See `LICENSE` and `THIRD_PARTY_NOTICES.md` for third-party components.
