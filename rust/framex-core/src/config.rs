//! Recording configuration parsing and validation.

use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Resolution {
    P720,
    P1080,
}

impl Resolution {
    pub fn label(self) -> &'static str {
        match self {
            Resolution::P720 => "720p",
            Resolution::P1080 => "1080p",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FpsMode {
    Auto,
    Fixed(u32),
}

impl FpsMode {
    pub fn label(self) -> String {
        match self {
            FpsMode::Auto => "auto".to_string(),
            FpsMode::Fixed(fps) => fps.to_string(),
        }
    }

    /// Frame rate hint passed to the encoder and virtual display. Auto uses 60
    /// only as a hint while timestamps stay untouched.
    pub fn hint_fps(self) -> u32 {
        match self {
            FpsMode::Auto => 60,
            FpsMode::Fixed(fps) => fps,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CodecPreference {
    Auto,
    Hevc,
    H264,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BitrateMode {
    Vbr,
    Cbr,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct AudioSection {
    pub enabled: bool,
    pub mic: bool,
    pub internal: bool,
}

impl Default for AudioSection {
    fn default() -> Self {
        Self {
            enabled: true,
            mic: true,
            internal: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct ReplaySection {
    pub enabled: bool,
    pub seconds: u32,
}

impl Default for ReplaySection {
    fn default() -> Self {
        Self {
            enabled: false,
            seconds: 30,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct RecordingConfig {
    pub resolution: String,
    pub fps_mode: String,
    pub codec: String,
    pub bitrate_mode: String,
    pub bitrate_kbps: u32,
    pub audio: AudioSection,
    pub instant_replay: ReplaySection,
    pub container: String,
    pub output_dir: String,
    /// Optional explicit destination path chosen by the Android layer.
    pub output_file: String,
}

impl Default for RecordingConfig {
    fn default() -> Self {
        Self {
            resolution: "1080p".to_string(),
            fps_mode: "auto".to_string(),
            codec: "auto".to_string(),
            bitrate_mode: "vbr".to_string(),
            bitrate_kbps: 0,
            audio: AudioSection::default(),
            instant_replay: ReplaySection::default(),
            container: "mp4".to_string(),
            output_dir: String::new(),
            output_file: String::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidatedConfig {
    pub resolution: Resolution,
    pub fps_mode: FpsMode,
    pub codec: CodecPreference,
    pub bitrate_mode: BitrateMode,
    pub bitrate_kbps: u32,
    pub bitrate_auto: bool,
    pub audio_enabled: bool,
    pub audio_mic: bool,
    pub audio_internal: bool,
    pub replay_enabled: bool,
    pub replay_seconds: u32,
    pub output_file: String,
}

pub fn default_bitrate_kbps(resolution: Resolution) -> u32 {
    match resolution {
        Resolution::P720 => 4_500,
        Resolution::P1080 => 8_000,
    }
}

fn parse_resolution(value: &str) -> Result<Resolution, String> {
    match value.trim().to_ascii_lowercase().as_str() {
        "720p" | "720" | "hd" => Ok(Resolution::P720),
        "1080p" | "1080" | "fhd" => Ok(Resolution::P1080),
        other => Err(format!("unsupported resolution: {other}")),
    }
}

fn parse_fps_mode(value: &str) -> Result<FpsMode, String> {
    let lower = value.trim().to_ascii_lowercase();
    if lower == "auto" || lower.is_empty() {
        return Ok(FpsMode::Auto);
    }
    let digits = lower.trim_start_matches('f');
    let fps: u32 = digits
        .parse()
        .map_err(|_| format!("unsupported fps mode: {value}"))?;
    if !(24..=240).contains(&fps) {
        return Err(format!("fps mode out of range: {fps}"));
    }
    Ok(FpsMode::Fixed(fps))
}

fn parse_codec(value: &str) -> Result<CodecPreference, String> {
    match value.trim().to_ascii_lowercase().as_str() {
        "auto" | "" => Ok(CodecPreference::Auto),
        "hevc" | "h265" | "h.265" => Ok(CodecPreference::Hevc),
        "h264" | "avc" | "h.264" => Ok(CodecPreference::H264),
        "av1" | "av01" => Err("codec av1 is not supported in this build".to_string()),
        other => Err(format!("unsupported codec: {other}")),
    }
}

fn parse_bitrate_mode(value: &str) -> Result<BitrateMode, String> {
    match value.trim().to_ascii_lowercase().as_str() {
        "vbr" | "" => Ok(BitrateMode::Vbr),
        "cbr" => Ok(BitrateMode::Cbr),
        other => Err(format!("unsupported bitrate mode: {other}")),
    }
}

fn timestamp_suffix() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

impl RecordingConfig {
    pub fn validate(&self) -> Result<ValidatedConfig, String> {
        let resolution = parse_resolution(&self.resolution)?;
        let fps_mode = parse_fps_mode(&self.fps_mode)?;
        let codec = parse_codec(&self.codec)?;
        let bitrate_mode = parse_bitrate_mode(&self.bitrate_mode)?;

        let container = self.container.trim().to_ascii_lowercase();
        if !container.is_empty() && container != "mp4" && container != "fmp4" {
            return Err(format!("unsupported container: {container}"));
        }

        let directory = self.output_dir.trim();
        if directory.is_empty() {
            return Err("output_dir is empty".to_string());
        }
        let output_file = {
            let explicit = self.output_file.trim();
            if !explicit.is_empty() {
                explicit.to_string()
            } else {
                let dir = directory.trim_end_matches('/');
                format!("{dir}/rec_{}.mp4", timestamp_suffix())
            }
        };

        let bitrate_auto = self.bitrate_kbps == 0;
        let bitrate_kbps = if bitrate_auto {
            default_bitrate_kbps(resolution)
        } else {
            self.bitrate_kbps.clamp(500, 100_000)
        };

        let replay_seconds = self.instant_replay.seconds.clamp(15, 60);
        let mut audio_mic = self.audio.mic;
        let mut audio_internal = self.audio.internal;
        if !self.audio.enabled {
            audio_mic = false;
            audio_internal = false;
        }

        Ok(ValidatedConfig {
            resolution,
            fps_mode,
            codec,
            bitrate_mode,
            bitrate_kbps,
            bitrate_auto,
            audio_enabled: self.audio.enabled,
            audio_mic,
            audio_internal,
            replay_enabled: self.instant_replay.enabled,
            replay_seconds,
            output_file,
        })
    }
}

pub fn parse_config(config_json: &str) -> Result<ValidatedConfig, String> {
    let config: RecordingConfig =
        serde_json::from_str(config_json).map_err(|err| format!("invalid config JSON: {err}"))?;
    config.validate()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_match_product_baseline() {
        let config = RecordingConfig {
            output_dir: "/tmp/framex-default".to_string(),
            ..RecordingConfig::default()
        };
        let cfg = config.validate().unwrap();
        assert_eq!(cfg.resolution, Resolution::P1080);
        assert_eq!(cfg.fps_mode, FpsMode::Auto);
        assert_eq!(cfg.codec, CodecPreference::Auto);
        assert_eq!(cfg.bitrate_mode, BitrateMode::Vbr);
        assert_eq!(cfg.bitrate_kbps, 8_000);
        assert!(cfg.bitrate_auto);
        assert!(cfg.audio_enabled);
        assert!(cfg.audio_mic);
        assert!(cfg.audio_internal);
        assert!(!cfg.replay_enabled);
        assert_eq!(cfg.replay_seconds, 30);
        assert!(cfg.output_file.ends_with(".mp4"));
    }

    #[test]
    fn parses_full_prd_shaped_json() {
        let json = r#"{
            "resolution": "720p",
            "fps_mode": "120",
            "codec": "hevc",
            "bitrate_mode": "cbr",
            "bitrate_kbps": 6000,
            "audio": {"enabled": true, "mic": false, "internal": true},
            "instant_replay": {"enabled": true, "seconds": 60},
            "container": "mp4",
            "output_dir": "/data/user/0/io.framex.app/files/recordings",
            "output_file": "/data/user/0/io.framex.app/files/recordings/rec_custom.mp4"
        }"#;
        let cfg = parse_config(json).unwrap();
        assert_eq!(cfg.resolution, Resolution::P720);
        assert_eq!(cfg.fps_mode, FpsMode::Fixed(120));
        assert_eq!(cfg.codec, CodecPreference::Hevc);
        assert_eq!(cfg.bitrate_mode, BitrateMode::Cbr);
        assert!(!cfg.bitrate_auto);
        assert_eq!(cfg.bitrate_kbps, 6_000);
        assert!(!cfg.audio_mic);
        assert!(cfg.audio_internal);
        assert_eq!(cfg.replay_seconds, 60);
        assert_eq!(
            cfg.output_file,
            "/data/user/0/io.framex.app/files/recordings/rec_custom.mp4"
        );
    }

    #[test]
    fn missing_fields_fall_back_to_defaults() {
        let cfg = parse_config(r#"{"resolution":"720p","output_dir":"/tmp/framex"}"#).unwrap();
        assert_eq!(cfg.resolution, Resolution::P720);
        assert_eq!(cfg.bitrate_kbps, 4_500);
        assert_eq!(cfg.fps_mode, FpsMode::Auto);
        assert!(cfg.audio_enabled);
        assert_eq!(cfg.replay_seconds, 30);
        assert!(cfg.output_file.starts_with("/tmp/framex/rec_"));
    }

    #[test]
    fn clamps_replay_window_and_bitrate() {
        let json = r#"{"instant_replay":{"enabled":true,"seconds":5},"bitrate_kbps":10,"output_dir":"/tmp/x"}"#;
        let cfg = parse_config(json).unwrap();
        assert_eq!(cfg.replay_seconds, 15);
        assert_eq!(cfg.bitrate_kbps, 500);

        let json = r#"{"instant_replay":{"enabled":true,"seconds":600},"bitrate_kbps":999999,"output_dir":"/tmp/x"}"#;
        let cfg = parse_config(json).unwrap();
        assert_eq!(cfg.replay_seconds, 60);
        assert_eq!(cfg.bitrate_kbps, 100_000);
    }

    #[test]
    fn disabling_audio_clears_both_sources() {
        let json =
            r#"{"audio":{"enabled":false,"mic":true,"internal":true},"output_dir":"/tmp/x"}"#;
        let cfg = parse_config(json).unwrap();
        assert!(!cfg.audio_enabled);
        assert!(!cfg.audio_mic);
        assert!(!cfg.audio_internal);
    }

    #[test]
    fn rejects_invalid_values() {
        for json in [
            r#"{"resolution":"4k","output_dir":"/tmp/x"}"#,
            r#"{"fps_mode":"999","output_dir":"/tmp/x"}"#,
            r#"{"fps_mode":"cinema","output_dir":"/tmp/x"}"#,
            r#"{"codec":"vp9","output_dir":"/tmp/x"}"#,
            r#"{"codec":"av1","output_dir":"/tmp/x"}"#,
            r#"{"bitrate_mode":"crf","output_dir":"/tmp/x"}"#,
            r#"{"container":"mkv","output_dir":"/tmp/x"}"#,
            r#"{"resolution":"1080p"}"#,
            r#"not json"#,
        ] {
            assert!(parse_config(json).is_err(), "expected failure for {json}");
        }
    }

    #[test]
    fn parse_lossy_aliases() {
        assert_eq!(parse_resolution("FHD").unwrap(), Resolution::P1080);
        assert_eq!(parse_fps_mode("f90").unwrap(), FpsMode::Fixed(90));
        assert_eq!(parse_codec("AVC").unwrap(), CodecPreference::H264);
        assert_eq!(FpsMode::Fixed(90).hint_fps(), 90);
        assert_eq!(FpsMode::Auto.hint_fps(), 60);
        assert_eq!(FpsMode::Fixed(90).label(), "90");
        assert_eq!(FpsMode::Auto.label(), "auto");
        assert_eq!(Resolution::P720.label(), "720p");
        assert_eq!(Resolution::P1080.label(), "1080p");
    }
}
