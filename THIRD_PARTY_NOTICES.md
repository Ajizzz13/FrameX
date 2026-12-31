# Third-party notices

FrameX is distributed under the PolyForm Noncommercial License 1.0.0 (see `LICENSE`). The application and its native engine use or adapt the following third-party components.

## Oboe

Low-latency audio stream library used for microphone capture on Android.

- Project: Oboe (`com.google.oboe:oboe:1.9.3`)
- License: Apache License 2.0
- Copyright: The Android Open Source Project

## HiddenApiBypass

Used on Android 14 and newer to request a virtual display refresh rate through the platform's hidden `MediaProjection.createVirtualDisplay(VirtualDisplayConfig.Builder, ...)` overload.

- Project: HiddenApiBypass (`org.lsposed.hiddenapibypass:hiddenapibypass:6.1`)
- License: Apache License 2.0
- Copyright: LSPosed contributors

## AndroidX and Kotlin

The Android shell uses AndroidX Core, Activity Compose, Lifecycle, Jetpack Compose, Material 3, Kotlin, and kotlinx.coroutines.

- Licenses: Apache License 2.0
- Copyright: The Android Open Source Project, JetBrains s.r.o., and the respective contributors

## Inter typeface

The bundled variable font in `app/src/main/res/font/inter_variable.ttf` is Inter.

- License: SIL Open Font License 1.1
- Full license text: `licenses/Inter-OFL.txt`
- Copyright: The Inter Project Authors

## Rust crates

`rust/Cargo.lock` pins the exact versions. Direct and transitive dependencies include:

| Crate | Version | License |
| --- | --- | --- |
| jni | 0.21.1 | MIT or Apache-2.0 |
| jni-sys | 0.3.1, 0.4.1 | MIT or Apache-2.0 |
| jni-sys-macros | 0.4.1 | MIT or Apache-2.0 |
| cesu8 | 1.1.0 | Apache-2.0 or MIT |
| combine | 4.6.10 | MIT |
| bytes | 1.12.2 | MIT |
| serde | 1.0.230 | MIT or Apache-2.0 |
| serde_core | 1.0.230 | MIT or Apache-2.0 |
| serde_derive | 1.0.230 | MIT or Apache-2.0 |
| serde_json | 1.0.157 | MIT or Apache-2.0 |
| itoa | 1.0.19 | MIT or Apache-2.0 |
| memchr | 2.8.4 | Unlicense or MIT |
| zmij | 1.0.23 | MIT |
| memmap2 | 0.9.12 | MIT or Apache-2.0 |
| libc | 0.2.192 | MIT or Apache-2.0 |
| log | 0.4.35 | MIT or Apache-2.0 |
| cfg-if | 1.0.5 | MIT or Apache-2.0 |
| thiserror | 1.0.69 | MIT or Apache-2.0 |
| thiserror-impl | 1.0.69 | MIT or Apache-2.0 |
| proc-macro2 | 1.0.113 | MIT or Apache-2.0 |
| quote | 1.0.47 | MIT or Apache-2.0 |
| syn | 2.0.119, 3.0.12 | MIT or Apache-2.0 |
| unicode-ident | 1.0.27 | MIT OR Apache-2.0 OR Unicode-3.0 |

Build-time and platform-specific transitive crates in the lockfile (including `walkdir`, `same-file`, `winapi-util`, and the `windows-*` family) are used under their respective MIT, Apache-2.0, or BSD-3-Clause licenses.

## libyuv

The optional CPU conversion fallback in `app/src/main/cpp/yuv_fallback.cpp` is a small self-contained RGBA to I420 converter written for FrameX, so no libyuv source or binary is currently bundled. If libyuv (BSD-3-Clause, Copyright The libyuv Project Authors) is linked in a future build, its license text must be included here and in the APK notices.

## Test-only dependency

`org.json:json:20231013` is used by JVM unit tests only and is not packaged in the APK. It is distributed under the JSON License (Copyright JSON.org).
