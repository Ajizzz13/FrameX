//! FrameX native engine.
//!
//! Kotlin owns MediaProjection, the hardware video encoder and the AAC
//! encoder. This crate owns the recording session state: VFR pacing, audio
//! mixing, the mmap replay ring, the fragmented MP4 writer, adaptive bitrate
//! decisions and the JNI surface consumed by `FrameXNative`.

pub mod config;
pub mod frame_pacing;
pub mod jni_bridge;
pub mod mixer;
pub mod session;
