//! Recording session: pacing, muxing, replay buffer, audio mixing and stats.

use crate::config::{parse_config, ValidatedConfig};
use crate::frame_pacing::FramePacing;
use crate::mixer::AudioMixer;
use framex_controller::{AdaptiveController, ControllerConfig, ThermalStatus};
use framex_muxer::{AudioConfig, FragmentWriter, MuxError, VideoConfig, AUDIO_FRAME_SAMPLES};
use framex_replay::{replay_capacity_bytes, RingBuffer, StoredSample, TrackKind};
use serde::Serialize;
use std::collections::VecDeque;
use std::fs::{self, File};
use std::io::BufWriter;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, SyncSender};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread::JoinHandle;
use std::time::{SystemTime, UNIX_EPOCH};

const MAX_PENDING_MUX_SAMPLES: usize = 4_000;
const MAX_MUX_QUEUE_COMMANDS: usize = 512;
const MAX_FRAME_DURATION_US: u32 = 2_000_000;
const DEFAULT_LAST_FRAME_DURATION_US: u32 = 16_667;
const MAX_POOLED_SAMPLE_BUFFERS: usize = 32;
const MAX_POOLED_SAMPLE_CAPACITY: usize = 2 * 1024 * 1024;

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionState {
    Prepared,
    Recording,
    Stopped,
    Failed,
}

impl SessionState {
    pub fn as_str(self) -> &'static str {
        match self {
            SessionState::Prepared => "prepared",
            SessionState::Recording => "recording",
            SessionState::Stopped => "stopped",
            SessionState::Failed => "failed",
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct Stats {
    pub state: String,
    pub uptime_ms: u64,
    pub game_fps_estimated: u32,
    pub recorded_fps: f32,
    pub bitrate_current_kbps: u32,
    pub bitrate_target_kbps: u32,
    pub queue_depth: u32,
    pub frames_dropped: u64,
    pub frames_encoded: u64,
    pub thermal_status: String,
    pub thermal_temp_c: Option<f32>,
    pub replay_buffer_used_kb: u64,
    pub replay_buffer_capacity_kb: u64,
    pub replay_saved_count: u64,
    pub output_file: String,
    pub codec_mime: String,
    pub resolution: String,
    pub fps_mode: String,
    pub audio_enabled: bool,
    pub last_bitrate_change_reason: String,
    pub error: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ReplaySummary {
    pub path: String,
    pub duration_ms: u64,
    pub sample_count: usize,
    pub size_bytes: u64,
}

#[derive(Debug, Clone)]
pub struct ReplayPlan {
    pub video: VideoConfig,
    pub audio: Option<AudioConfig>,
    pub samples: Vec<StoredSample>,
    pub duration_ms: u64,
    pub start_pts_us: i64,
}

#[derive(Clone, Default)]
struct SamplePool {
    free: Arc<Mutex<Vec<Vec<u8>>>>,
}

impl SamplePool {
    fn new() -> Self {
        Self {
            free: Arc::new(Mutex::new(Vec::with_capacity(MAX_POOLED_SAMPLE_BUFFERS))),
        }
    }

    fn take_copy(&self, slice: &[u8]) -> Vec<u8> {
        let mut buf = self
            .free
            .lock()
            .ok()
            .and_then(|mut pool| pool.pop())
            .unwrap_or_else(|| Vec::with_capacity(slice.len().max(4_096)));
        buf.clear();
        buf.extend_from_slice(slice);
        buf
    }

    fn recycle(&self, mut buf: Vec<u8>) {
        if buf.capacity() == 0 || buf.capacity() > MAX_POOLED_SAMPLE_CAPACITY {
            return;
        }
        buf.clear();
        if let Ok(mut pool) = self.free.lock() {
            if pool.len() < MAX_POOLED_SAMPLE_BUFFERS {
                pool.push(buf);
            }
        }
    }
}

struct PendingVideo {
    pts_us: i64,
    is_keyframe: bool,
    data: Vec<u8>,
}

enum MuxSample {
    Video {
        pts_us: i64,
        duration_us: u32,
        is_sync: bool,
        data: Vec<u8>,
    },
    Audio {
        pts_us: i64,
        sample_count: u32,
        data: Vec<u8>,
    },
}

impl MuxSample {
    fn into_data(self) -> Vec<u8> {
        match self {
            MuxSample::Video { data, .. } | MuxSample::Audio { data, .. } => data,
        }
    }
}

enum MuxCommand {
    Sample(MuxSample),
    Finish,
}

struct MuxWorker {
    sender: Option<SyncSender<MuxCommand>>,
    handle: Option<JoinHandle<()>>,
    error: Arc<Mutex<Option<String>>>,
}

impl MuxWorker {
    fn spawn(
        mut writer: FragmentWriter<BufWriter<File>>,
        pool: SamplePool,
    ) -> Result<Self, String> {
        let (sender, receiver) = mpsc::sync_channel::<MuxCommand>(MAX_MUX_QUEUE_COMMANDS);
        let error = Arc::new(Mutex::new(None));
        let worker_error = Arc::clone(&error);
        let handle = std::thread::Builder::new()
            .name("framex-mux".to_string())
            .spawn(move || {
                while let Ok(MuxCommand::Sample(sample)) = receiver.recv() {
                    let result = write_mux_sample(&mut writer, &sample);
                    pool.recycle(sample.into_data());
                    if let Err(err) = result {
                        if let Ok(mut slot) = worker_error.lock() {
                            if slot.is_none() {
                                *slot = Some(format!("cannot write sample: {err}"));
                            }
                        }
                        // Drain until Finish so the sender never blocks and
                        // queued samples are discarded after a write failure.
                        while let Ok(command) = receiver.recv() {
                            match command {
                                MuxCommand::Sample(discarded) => {
                                    pool.recycle(discarded.into_data());
                                }
                                MuxCommand::Finish => break,
                            }
                        }
                        break;
                    }
                }
                if let Err(err) = writer.flush() {
                    if let Ok(mut slot) = worker_error.lock() {
                        if slot.is_none() {
                            *slot = Some(format!("cannot flush MP4: {err}"));
                        }
                    }
                }
            })
            .map_err(|err| format!("cannot start mux worker: {err}"))?;
        Ok(Self {
            sender: Some(sender),
            handle: Some(handle),
            error,
        })
    }

    fn send(&self, sample: MuxSample) -> Result<(), String> {
        let Some(sender) = self.sender.as_ref() else {
            return Err("mux worker has stopped".to_string());
        };
        sender
            .send(MuxCommand::Sample(sample))
            .map_err(|_| "mux worker has stopped".to_string())
    }

    fn peek_error(&self) -> Option<String> {
        self.error.lock().ok().and_then(|slot| slot.clone())
    }

    fn take_error(&self) -> Option<String> {
        self.error.lock().ok().and_then(|mut slot| slot.take())
    }

    fn shutdown(&mut self) -> Option<String> {
        if let Some(sender) = self.sender.take() {
            let _ = sender.send(MuxCommand::Finish);
        }
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
        self.take_error()
    }
}

impl Drop for MuxWorker {
    fn drop(&mut self) {
        let _ = self.shutdown();
    }
}

pub struct Session {
    config: ValidatedConfig,
    state: SessionState,
    output_file: String,
    started_at_ms: Option<u64>,
    stopped_uptime_ms: u64,
    pacing: FramePacing,
    mixer: Arc<Mutex<AudioMixer>>,
    recording: Arc<AtomicBool>,
    controller: AdaptiveController,
    config_video: Option<VideoConfig>,
    config_audio: Option<AudioConfig>,
    muxer: Option<MuxWorker>,
    sample_pool: SamplePool,
    pending_mux_samples: VecDeque<MuxSample>,
    prev_video: Option<PendingVideo>,
    video_pts_offset_us: Option<i64>,
    last_video_duration_us: u32,
    ring: Option<RingBuffer>,
    replay_saved_count: u64,
    last_error: String,
    fatal: bool,
}

fn write_mux_sample<W: std::io::Write>(
    muxer: &mut FragmentWriter<W>,
    sample: &MuxSample,
) -> Result<(), MuxError> {
    match sample {
        MuxSample::Video {
            pts_us,
            duration_us,
            is_sync,
            data,
        } => muxer.write_video(*pts_us, *duration_us, *is_sync, data),
        MuxSample::Audio {
            pts_us,
            sample_count,
            data,
        } => muxer.write_audio(*pts_us, *sample_count, data),
    }
}

fn round_to_tenth(value: f32) -> f32 {
    (value * 10.0).round() / 10.0
}

impl Session {
    pub fn new(config_json: &str) -> Result<Self, String> {
        let config = parse_config(config_json)?;
        if let Some(parent) = Path::new(&config.output_file).parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent)
                    .map_err(|err| format!("cannot create output directory: {err}"))?;
            }
        }
        let pacing = FramePacing::new(config.fps_mode);
        let mixer = Arc::new(Mutex::new(AudioMixer::new(
            config.audio_mic,
            config.audio_internal,
        )));
        let recording = Arc::new(AtomicBool::new(false));
        let controller = AdaptiveController::new(ControllerConfig::for_target(config.bitrate_kbps));
        let output_file = config.output_file.clone();
        Ok(Self {
            config,
            state: SessionState::Prepared,
            output_file,
            started_at_ms: None,
            stopped_uptime_ms: 0,
            pacing,
            mixer,
            recording,
            controller,
            config_video: None,
            config_audio: None,
            muxer: None,
            sample_pool: SamplePool::new(),
            pending_mux_samples: VecDeque::new(),
            prev_video: None,
            video_pts_offset_us: None,
            last_video_duration_us: DEFAULT_LAST_FRAME_DURATION_US,
            ring: None,
            replay_saved_count: 0,
            last_error: String::new(),
            fatal: false,
        })
    }

    pub fn config(&self) -> &ValidatedConfig {
        &self.config
    }

    pub fn state(&self) -> SessionState {
        self.state
    }

    pub fn output_file(&self) -> &str {
        &self.output_file
    }

    pub fn last_error(&self) -> String {
        self.last_error.clone()
    }

    pub fn set_last_error(&mut self, message: String) {
        self.last_error = message;
    }

    pub fn mixer_handle(&self) -> Arc<Mutex<AudioMixer>> {
        Arc::clone(&self.mixer)
    }

    pub fn recording_flag(&self) -> Arc<AtomicBool> {
        Arc::clone(&self.recording)
    }

    fn lock_mixer(&self) -> MutexGuard<'_, AudioMixer> {
        self.mixer
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn fail(&mut self, message: String) {
        if self.last_error.is_empty() {
            self.last_error = message;
        }
        self.fatal = true;
        if self.state == SessionState::Recording {
            self.state = SessionState::Failed;
            self.recording.store(false, Ordering::Release);
        }
    }

    pub fn start(&mut self, _projection_token: i32, now_ms: u64) -> Result<(), String> {
        if self.state == SessionState::Recording {
            return Err("session is already recording".to_string());
        }
        if self.state == SessionState::Stopped || self.state == SessionState::Failed {
            return Err("session is already finished".to_string());
        }
        if let Some(parent) = Path::new(&self.output_file).parent() {
            if !parent.as_os_str().is_empty() {
                if let Err(err) = fs::create_dir_all(parent) {
                    let message = format!("cannot create output directory: {err}");
                    self.fail(message.clone());
                    return Err(message);
                }
            }
        }
        if self.config.replay_enabled {
            let capacity =
                replay_capacity_bytes(self.controller.target_kbps(), self.config.replay_seconds);
            match RingBuffer::new(capacity) {
                Ok(ring) => self.ring = Some(ring),
                Err(err) => {
                    let message = format!("cannot allocate replay buffer: {err}");
                    self.fail(message.clone());
                    return Err(message);
                }
            }
        }
        self.started_at_ms = Some(now_ms);
        self.stopped_uptime_ms = 0;
        self.state = SessionState::Recording;
        self.recording.store(true, Ordering::Release);
        Ok(())
    }

    pub fn configure_video(
        &mut self,
        mime: &str,
        width: i32,
        height: i32,
        csd0: &[u8],
        csd1: &[u8],
    ) -> Result<(), String> {
        let width = u16::try_from(width)
            .ok()
            .filter(|value| *value > 0)
            .ok_or_else(|| format!("invalid video width: {width}"))?;
        let height = u16::try_from(height)
            .ok()
            .filter(|value| *value > 0)
            .ok_or_else(|| format!("invalid video height: {height}"))?;
        let raw_video = VideoConfig {
            mime: mime.to_string(),
            width,
            height,
            csd0: csd0.to_vec(),
            csd1: csd1.to_vec(),
        };
        let video =
            framex_muxer::normalize_video_config(&raw_video).map_err(|err| err.to_string())?;
        framex_muxer::build_init_segment(&video, None).map_err(|err| err.to_string())?;
        self.config_video = Some(video);
        self.try_open_muxer(false)
    }

    pub fn configure_audio(
        &mut self,
        mime: &str,
        sample_rate: i32,
        channels: i32,
        asc: &[u8],
    ) -> Result<(), String> {
        if !mime.starts_with("audio/") {
            return Err(format!("unsupported audio mime type: {mime}"));
        }
        if !(8_000..=192_000).contains(&sample_rate) {
            return Err(format!("invalid audio sample rate: {sample_rate}"));
        }
        if !(1..=8).contains(&channels) {
            return Err(format!("invalid audio channel count: {channels}"));
        }
        if asc.is_empty() {
            return Err("AAC AudioSpecificConfig is empty".to_string());
        }
        self.config_audio = Some(AudioConfig {
            mime: mime.to_string(),
            sample_rate: sample_rate as u32,
            channels: channels as u16,
            asc: asc.to_vec(),
        });
        self.try_open_muxer(false)
    }

    fn try_open_muxer(&mut self, force: bool) -> Result<(), String> {
        if self.muxer.is_some() {
            return Ok(());
        }
        let video = match self.config_video.clone() {
            Some(video) => video,
            None => {
                return if force {
                    Err("video configuration is missing".to_string())
                } else {
                    Ok(())
                };
            }
        };
        let audio = if self.config.audio_enabled {
            match self.config_audio.clone() {
                Some(audio) => Some(audio),
                None if force => None,
                None => return Ok(()),
            }
        } else {
            None
        };

        if let Some(parent) = Path::new(&self.output_file).parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent)
                    .map_err(|err| format!("cannot create output directory: {err}"))?;
            }
        }
        let file = File::create(&self.output_file)
            .map_err(|err| format!("cannot create output file: {err}"))?;
        let writer = BufWriter::with_capacity(256 * 1024, file);
        let mut muxer = FragmentWriter::new(writer, &video, audio.as_ref())
            .map_err(|err| format!("cannot write MP4 header: {err}"))?;
        muxer
            .flush()
            .map_err(|err| format!("cannot flush MP4 header: {err}"))?;
        let worker = MuxWorker::spawn(muxer, self.sample_pool.clone())?;

        while let Some(sample) = self.pending_mux_samples.pop_front() {
            if let Err(err) = worker.send(sample) {
                return Err(format!("cannot write pending sample: {err}"));
            }
        }
        self.muxer = Some(worker);
        Ok(())
    }

    fn queue_or_write_mux(&mut self, sample: MuxSample) {
        if self.muxer.is_none() {
            if let Err(err) = self.try_open_muxer(false) {
                self.fail(err);
                return;
            }
        }
        if let Some(worker) = self.muxer.as_ref() {
            if let Err(err) = worker.send(sample) {
                self.fail(err);
            }
        } else if self.pending_mux_samples.len() < MAX_PENDING_MUX_SAMPLES {
            self.pending_mux_samples.push_back(sample);
        }
    }

    fn check_mux_error(&mut self) {
        if self.fatal {
            return;
        }
        let error = self.muxer.as_ref().and_then(|worker| worker.peek_error());
        if let Some(message) = error {
            self.fail(message);
        }
    }

    /// Submits one encoded video access unit. Returns true when the sample was
    /// kept (or dropped by Fixed pacing is false).
    pub fn submit_video(&mut self, data: Vec<u8>, pts_us: i64, flags: i32) -> bool {
        self.submit_video_inner(Some(data), &[], pts_us, flags)
    }

    /// Slice entry point for zero-copy DirectByteBuffer callers.
    pub fn submit_video_slice(&mut self, data: &[u8], pts_us: i64, flags: i32) -> bool {
        self.submit_video_inner(None, data, pts_us, flags)
    }

    fn submit_video_inner(
        &mut self,
        owned: Option<Vec<u8>>,
        slice: &[u8],
        pts_us: i64,
        flags: i32,
    ) -> bool {
        self.check_mux_error();
        let data_ref: &[u8] = match owned.as_deref() {
            Some(vec) => vec,
            None => slice,
        };
        if self.state != SessionState::Recording || data_ref.is_empty() {
            return false;
        }
        let is_keyframe = (flags & 1) != 0;
        if self.pacing.should_drop(pts_us, is_keyframe) {
            return false;
        }

        let offset = match self.video_pts_offset_us {
            Some(existing) => existing,
            None => {
                self.video_pts_offset_us = Some(pts_us);
                self.lock_mixer().set_origin_pts_us(pts_us);
                pts_us
            }
        };
        let normalized_pts = (pts_us - offset).max(0);

        let owned_data = match owned {
            Some(vec) => vec,
            None => self.sample_pool.take_copy(slice),
        };

        if let Some(ring) = self.ring.as_mut() {
            ring.push_raw(
                TrackKind::Video,
                normalized_pts,
                0,
                is_keyframe,
                &owned_data,
            );
        }

        if let Some(prev) = self.prev_video.take() {
            let delta = normalized_pts - prev.pts_us;
            let duration = if delta > 0 {
                (delta as u64).min(MAX_FRAME_DURATION_US as u64) as u32
            } else {
                DEFAULT_LAST_FRAME_DURATION_US
            };
            self.last_video_duration_us = duration.max(1);
            let sample = MuxSample::Video {
                pts_us: prev.pts_us,
                duration_us: self.last_video_duration_us,
                is_sync: prev.is_keyframe,
                data: prev.data,
            };
            self.queue_or_write_mux(sample);
        }
        self.prev_video = Some(PendingVideo {
            pts_us: normalized_pts,
            is_keyframe,
            data: owned_data,
        });
        self.state == SessionState::Recording
    }

    /// Submits one encoded AAC access unit with presentation time in
    /// microseconds from the start of the recording.
    pub fn submit_audio(&mut self, data: Vec<u8>, pts_us: i64, sample_count: u32) -> bool {
        self.submit_audio_inner(Some(data), &[], pts_us, sample_count)
    }

    /// Slice entry point for zero-copy DirectByteBuffer callers.
    pub fn submit_audio_slice(&mut self, data: &[u8], pts_us: i64, sample_count: u32) -> bool {
        self.submit_audio_inner(None, data, pts_us, sample_count)
    }

    fn submit_audio_inner(
        &mut self,
        owned: Option<Vec<u8>>,
        slice: &[u8],
        pts_us: i64,
        sample_count: u32,
    ) -> bool {
        self.check_mux_error();
        let data_ref: &[u8] = match owned.as_deref() {
            Some(vec) => vec,
            None => slice,
        };
        if self.state != SessionState::Recording
            || data_ref.is_empty()
            || !self.config.audio_enabled
        {
            return false;
        }
        let pts = pts_us.max(0);
        let count = if sample_count == 0 {
            AUDIO_FRAME_SAMPLES
        } else {
            sample_count
        };
        let owned_data = match owned {
            Some(vec) => vec,
            None => self.sample_pool.take_copy(slice),
        };
        if let Some(ring) = self.ring.as_mut() {
            ring.push_raw(TrackKind::Audio, pts, count, true, &owned_data);
        }
        let sample = MuxSample::Audio {
            pts_us: pts,
            sample_count: count,
            data: owned_data,
        };
        self.queue_or_write_mux(sample);
        self.state == SessionState::Recording
    }

    /// Receives raw PCM from the microphone (Oboe) or internal playback
    /// capture with monotonic timestamp (`pts_us`).
    pub fn on_audio_pcm(&mut self, data: &[u8], pts_us: i64, is_mic: bool) {
        if self.state != SessionState::Recording {
            return;
        }
        let monotonic_pts = if pts_us > 0 { Some(pts_us) } else { None };
        self.lock_mixer().push_with_pts(is_mic, data, monotonic_pts);
    }

    pub fn drain_audio(&mut self, max_samples: usize) -> Vec<i16> {
        self.lock_mixer().drain_mixed(max_samples)
    }

    pub fn drain_audio_into(&mut self, max_samples: usize, out: &mut Vec<i16>) {
        self.lock_mixer().drain_mixed_into(max_samples, out);
    }

    /// Drops audio from this recording when the AAC encoder or all capture
    /// sources fail before the muxer header is written.
    pub fn disable_audio(&mut self) {
        if self.muxer.is_some() {
            return;
        }
        self.config.audio_enabled = false;
        self.config_audio = None;
        self.pending_mux_samples
            .retain(|sample| matches!(sample, MuxSample::Video { .. }));
        let _ = self.try_open_muxer(false);
    }

    pub fn report_queue_depth(&mut self, depth: u32, now_ms: u64) {
        let _ = self.controller.on_queue_sample(now_ms, depth);
    }

    pub fn report_thermal(&mut self, status: &str, temp_c: Option<f32>) {
        let parsed = ThermalStatus::parse_lossy(status);
        let _ = self.controller.on_thermal(parsed, temp_c);
    }

    pub fn finish(&mut self, now_ms: u64) -> Result<(), String> {
        if self.state == SessionState::Stopped {
            return Ok(());
        }
        if self.state == SessionState::Prepared {
            self.state = SessionState::Stopped;
            self.recording.store(false, Ordering::Release);
            return Ok(());
        }
        self.recording.store(false, Ordering::Release);

        if let Some(prev) = self.prev_video.take() {
            let sample = MuxSample::Video {
                pts_us: prev.pts_us,
                duration_us: self.last_video_duration_us,
                is_sync: prev.is_keyframe,
                data: prev.data,
            };
            if let Some(muxer) = self.muxer.as_ref() {
                if let Err(err) = muxer.send(sample) {
                    if !self.fatal {
                        self.fail(err);
                    }
                }
            } else {
                self.pending_mux_samples.push_back(sample);
            }
        }
        if self.muxer.is_none() && self.config_video.is_some() {
            if let Err(err) = self.try_open_muxer(true) {
                if !self.fatal {
                    self.fail(err);
                }
            }
        }
        if let Some(mut worker) = self.muxer.take() {
            if let Some(err) = worker.peek_error() {
                if !self.fatal {
                    self.fail(err);
                }
            }
            if let Some(err) = worker.shutdown() {
                if !self.fatal {
                    self.fail(err);
                }
            }
        }
        self.stopped_uptime_ms = self
            .started_at_ms
            .map(|started| now_ms.saturating_sub(started))
            .unwrap_or(0);
        self.state = if self.fatal {
            SessionState::Failed
        } else {
            SessionState::Stopped
        };
        if self.fatal {
            let message = if self.last_error.is_empty() {
                "recording failed".to_string()
            } else {
                self.last_error.clone()
            };
            return Err(message);
        }
        Ok(())
    }

    /// Copies the newest replay window out of the mmap ring while the session
    /// lock is held. Callers can then render the plan to disk without blocking
    /// live recording.
    pub fn extract_replay(&self) -> Result<ReplayPlan, String> {
        let ring = self
            .ring
            .as_ref()
            .ok_or_else(|| "instant replay buffer is not allocated".to_string())?;
        let video = self
            .config_video
            .clone()
            .ok_or_else(|| "video configuration is not ready yet".to_string())?;
        let window_us = self.config.replay_seconds as i64 * 1_000_000;
        let extraction = ring.extract_last(window_us);
        if extraction.samples.is_empty() {
            return Err("replay buffer is empty".to_string());
        }
        let has_audio = extraction
            .samples
            .iter()
            .any(|sample| sample.track == TrackKind::Audio);
        let audio = if self.config.audio_enabled && has_audio {
            self.config_audio.clone()
        } else {
            None
        };
        Ok(ReplayPlan {
            video,
            audio,
            samples: extraction.samples,
            duration_ms: extraction.duration_ms,
            start_pts_us: extraction.start_pts_us,
        })
    }

    /// Writes a replay plan into a fresh fast-start fragmented MP4. Every replay
    /// file starts at timestamp zero and begins with a video keyframe.
    pub fn render_replay(plan: &ReplayPlan, output_path: &str) -> Result<ReplaySummary, String> {
        if output_path.trim().is_empty() {
            return Err("output path is empty".to_string());
        }
        if let Some(parent) = Path::new(output_path).parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent)
                    .map_err(|err| format!("cannot create replay directory: {err}"))?;
            }
        }

        let video_pts: Vec<i64> = plan
            .samples
            .iter()
            .filter(|sample| sample.track == TrackKind::Video)
            .map(|sample| sample.pts_us)
            .collect();
        let count = video_pts.len();
        if count == 0 {
            return Err("replay has no video samples".to_string());
        }
        let mut durations = vec![DEFAULT_LAST_FRAME_DURATION_US; count];
        for index in 0..count.saturating_sub(1) {
            let delta = video_pts[index + 1] - video_pts[index];
            durations[index] = delta.clamp(1, MAX_FRAME_DURATION_US as i64) as u32;
        }
        if count >= 2 {
            durations[count - 1] = durations[count - 2].max(1);
        }

        let file =
            File::create(output_path).map_err(|err| format!("cannot create replay file: {err}"))?;
        let writer = BufWriter::with_capacity(256 * 1024, file);
        let mut muxer = FragmentWriter::new(writer, &plan.video, plan.audio.as_ref())
            .map_err(|err| format!("cannot write replay header: {err}"))?;

        let mut video_index = 0usize;
        for sample in &plan.samples {
            let pts_us = (sample.pts_us - plan.start_pts_us).max(0);
            match sample.track {
                TrackKind::Video => {
                    let duration = durations
                        .get(video_index)
                        .copied()
                        .unwrap_or(DEFAULT_LAST_FRAME_DURATION_US);
                    muxer
                        .write_video(pts_us, duration, sample.is_keyframe, &sample.data)
                        .map_err(|err| format!("cannot write replay video: {err}"))?;
                    video_index += 1;
                }
                TrackKind::Audio => {
                    if plan.audio.is_some() {
                        let frames = if sample.aux == 0 {
                            AUDIO_FRAME_SAMPLES
                        } else {
                            sample.aux
                        };
                        muxer
                            .write_audio(pts_us, frames, &sample.data)
                            .map_err(|err| format!("cannot write replay audio: {err}"))?;
                    }
                }
            }
        }
        muxer
            .flush()
            .map_err(|err| format!("cannot flush replay file: {err}"))?;
        drop(muxer);

        let size_bytes = fs::metadata(output_path)
            .map(|meta| meta.len())
            .unwrap_or(0);
        Ok(ReplaySummary {
            path: output_path.to_string(),
            duration_ms: plan.duration_ms,
            sample_count: plan.samples.len(),
            size_bytes,
        })
    }

    pub fn save_replay(&mut self, output_path: &str) -> Result<ReplaySummary, String> {
        let plan = self.extract_replay()?;
        let summary = Self::render_replay(&plan, output_path)?;
        self.replay_saved_count += 1;
        Ok(summary)
    }

    pub fn note_replay_saved(&mut self) {
        self.replay_saved_count += 1;
    }

    pub fn get_stats(&self, now_ms: u64) -> Stats {
        let uptime_ms = if self.state == SessionState::Recording {
            self.started_at_ms
                .map(|started| now_ms.saturating_sub(started))
                .unwrap_or(0)
        } else {
            self.stopped_uptime_ms
        };
        let (used_kb, capacity_kb) = match &self.ring {
            Some(ring) => (ring.used_kb(), (ring.capacity_bytes() as u64) / 1024),
            None => (0, 0),
        };
        let error = if !self.last_error.is_empty() {
            Some(self.last_error.clone())
        } else {
            self.muxer.as_ref().and_then(|worker| worker.peek_error())
        };
        Stats {
            state: self.state.as_str().to_string(),
            uptime_ms,
            game_fps_estimated: self.pacing.game_fps_rounded(),
            recorded_fps: round_to_tenth(self.pacing.recorded_fps()),
            bitrate_current_kbps: self.controller.current_kbps(),
            bitrate_target_kbps: self.controller.target_kbps(),
            queue_depth: self.controller.queue_depth(),
            frames_dropped: self.pacing.frames_dropped(),
            frames_encoded: self.pacing.frames_encoded(),
            thermal_status: self.controller.thermal_status().as_str().to_string(),
            thermal_temp_c: self.controller.thermal_temp_c(),
            replay_buffer_used_kb: used_kb,
            replay_buffer_capacity_kb: capacity_kb,
            replay_saved_count: self.replay_saved_count,
            output_file: self.output_file.clone(),
            codec_mime: self
                .config_video
                .as_ref()
                .map(|video| video.mime.clone())
                .unwrap_or_default(),
            resolution: self.config.resolution.label().to_string(),
            fps_mode: self.config.fps_mode.label(),
            audio_enabled: self.config.audio_enabled,
            last_bitrate_change_reason: self
                .controller
                .last_change()
                .map(|change| change.reason.to_string())
                .unwrap_or_default(),
            error,
        }
    }

    pub fn stats_json(&self, now_ms: u64) -> String {
        serde_json::to_string(&self.get_stats(now_ms)).unwrap_or_else(|_| "{}".to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    struct TempDir {
        path: std::path::PathBuf,
    }

    impl TempDir {
        fn new(label: &str) -> Self {
            let id = TEST_COUNTER.fetch_add(1, Ordering::SeqCst);
            let path = std::env::temp_dir().join(format!(
                "framex_core_test_{label}_{}_{}",
                std::process::id(),
                id
            ));
            fs::create_dir_all(&path).unwrap();
            Self { path }
        }

        fn file(&self, name: &str) -> String {
            self.path.join(name).to_string_lossy().to_string()
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.path);
        }
    }

    fn config_json(dir: &TempDir, fps_mode: &str) -> String {
        let out = dir.file("recording.mp4");
        format!(
            r#"{{"resolution":"1080p","fps_mode":"{fps_mode}","codec":"h264","audio":{{"enabled":false,"mic":false,"internal":false}},"instant_replay":{{"enabled":true,"seconds":15}},"output_dir":"{}","output_file":"{out}"}}"#,
            dir.path.to_string_lossy(),
        )
    }

    fn top_level_kinds(data: &[u8]) -> Vec<[u8; 4]> {
        let mut kinds = Vec::new();
        let mut pos = 0usize;
        while pos + 8 <= data.len() {
            let size = u32::from_be_bytes(data[pos..pos + 4].try_into().unwrap()) as usize;
            assert!(size >= 8, "invalid box size {size}");
            let kind: [u8; 4] = data[pos + 4..pos + 8].try_into().unwrap();
            kinds.push(kind);
            pos += size;
        }
        kinds
    }

    fn total_trun_samples(data: &[u8]) -> usize {
        let mut total = 0usize;
        let mut pos = 0usize;
        while pos + 8 <= data.len() {
            let size = u32::from_be_bytes(data[pos..pos + 4].try_into().unwrap()) as usize;
            if &data[pos + 4..pos + 8] == b"moof" {
                let moof = &data[pos + 8..pos + size];
                let mut m = 0usize;
                while m + 8 <= moof.len() {
                    let msize = u32::from_be_bytes(moof[m..m + 4].try_into().unwrap()) as usize;
                    if &moof[m + 4..m + 8] == b"traf" {
                        let traf = &moof[m + 8..m + msize];
                        let mut t = 0usize;
                        while t + 8 <= traf.len() {
                            let tsize =
                                u32::from_be_bytes(traf[t..t + 4].try_into().unwrap()) as usize;
                            if &traf[t + 4..t + 8] == b"trun" {
                                total +=
                                    u32::from_be_bytes(traf[t + 12..t + 16].try_into().unwrap())
                                        as usize;
                            }
                            t += tsize;
                        }
                    }
                    m += msize;
                }
            }
            pos += size;
        }
        total
    }

    fn sps() -> Vec<u8> {
        vec![0x67, 0x64, 0x00, 0x1f, 0xac, 0xd9]
    }

    fn pps() -> Vec<u8> {
        vec![0x68, 0xee, 0x3c, 0x80]
    }

    fn configure(session: &mut Session) {
        session
            .configure_video("video/avc", 1280, 720, &sps(), &pps())
            .unwrap();
    }

    #[test]
    fn records_vfr_video_and_writes_fast_start_mp4() {
        let dir = TempDir::new("vfr");
        let mut session = Session::new(&config_json(&dir, "auto")).unwrap();
        session.start(7, 1_000).unwrap();
        configure(&mut session);

        let pts = [1_000_000i64, 1_008_333, 1_016_667, 1_033_333, 1_050_000];
        for (index, pts_us) in pts.iter().enumerate() {
            let flags = if index == 0 { 1 } else { 0 };
            assert!(session.submit_video(vec![index as u8 + 1; 300], *pts_us, flags));
        }
        // Second start is rejected; submit after finish is ignored.
        assert!(session.start(7, 1_100).is_err());
        let now = 1_000 + 5_050;
        session.finish(now).unwrap();
        assert!(!session.submit_video(vec![9; 8], 2_000_000, 0));
        assert_eq!(session.state(), SessionState::Stopped);

        let bytes = fs::read(session.output_file()).unwrap();
        let kinds = top_level_kinds(&bytes);
        assert_eq!(kinds[0], *b"ftyp");
        assert_eq!(kinds[1], *b"moov");
        let first_moof = kinds.iter().position(|k| k == b"moof").unwrap();
        assert!(first_moof > 1);
        assert!(!kinds[..first_moof].contains(b"mdat"));
        assert!(kinds.iter().filter(|k| *k == b"moof").count() >= 1);
        assert_eq!(total_trun_samples(&bytes), 5);

        let stats = session.get_stats(now);
        assert_eq!(stats.state, "stopped");
        assert_eq!(stats.frames_encoded, 5);
        assert_eq!(stats.frames_dropped, 0);
        assert_eq!(stats.uptime_ms, 5_050);
        assert_eq!(stats.bitrate_current_kbps, 8_000);
        assert_eq!(stats.bitrate_target_kbps, 8_000);
        assert_eq!(stats.resolution, "1080p");
        assert_eq!(stats.fps_mode, "auto");
        assert_eq!(stats.codec_mime, "video/avc");
        assert_eq!(stats.output_file, session.output_file());
        assert!(stats.recorded_fps > 30.0);
        assert!(stats.replay_buffer_used_kb > 0);
        assert!(stats.error.is_none());

        let replay_path = dir.file("replay.mp4");
        let summary = session.save_replay(&replay_path).unwrap();
        assert_eq!(summary.sample_count, 5);
        assert!(summary.duration_ms >= 40);
        assert_eq!(session.get_stats(now).replay_saved_count, 1);
        let replay_bytes = fs::read(&replay_path).unwrap();
        let replay_kinds = top_level_kinds(&replay_bytes);
        assert_eq!(replay_kinds[0], *b"ftyp");
        assert_eq!(replay_kinds[1], *b"moov");
        assert!(replay_kinds.iter().filter(|k| *k == b"moof").count() >= 1);
        assert_eq!(total_trun_samples(&replay_bytes), 5);
        // Replay starts at timestamp zero instead of the original PTS offset.
        let first_moof_pos = replay_bytes
            .windows(8)
            .position(|window| &window[4..8] == b"moof")
            .unwrap()
            - 4;
        let tfdt_pos = replay_bytes[first_moof_pos..]
            .windows(4)
            .position(|window| window == b"tfdt")
            .unwrap()
            + first_moof_pos
            + 4;
        let tfdt = u64::from_be_bytes(
            replay_bytes[tfdt_pos + 4..tfdt_pos + 12]
                .try_into()
                .unwrap(),
        );
        assert_eq!(tfdt, 0);
    }

    #[test]
    fn fixed_fps_mode_skips_frames_but_keeps_keyframes() {
        let dir = TempDir::new("fixed");
        let mut session = Session::new(&config_json(&dir, "60")).unwrap();
        session.start(0, 0).unwrap();
        configure(&mut session);

        let mut kept = 0;
        let mut dropped = 0;
        for i in 0..48i64 {
            let pts = i * 8_333;
            // Mark an early non-periodic frame as a keyframe to prove it survives.
            let is_key = i == 0 || i == 3;
            let accepted =
                session.submit_video(vec![1; 32], 5_000_000 + pts, if is_key { 1 } else { 0 });
            if accepted {
                kept += 1;
            } else {
                dropped += 1;
            }
        }
        let stats = session.get_stats(0);
        assert_eq!(stats.frames_encoded, kept as u64);
        assert_eq!(stats.frames_dropped, dropped as u64);
        assert!((22..=27).contains(&kept), "kept {kept}");
        assert!(dropped > 15);
        session.finish(1_000).unwrap();

        let bytes = fs::read(session.output_file()).unwrap();
        assert_eq!(total_trun_samples(&bytes), kept);
    }

    #[test]
    fn mixes_audio_applies_queue_and_thermal_control_and_replays_both_tracks() {
        let dir = TempDir::new("audio");
        let json = format!(
            r#"{{"resolution":"1080p","fps_mode":"auto","codec":"auto","audio":{{"enabled":true,"mic":true,"internal":true}},"instant_replay":{{"enabled":true,"seconds":20}},"output_dir":"{}","output_file":"{}"}}"#,
            dir.path.to_string_lossy(),
            dir.file("av.mp4")
        );
        let mut session = Session::new(&json).unwrap();
        session.start(0, 0).unwrap();
        configure(&mut session);
        session
            .configure_audio("audio/mp4a-latm", 48_000, 2, &[0x11, 0x90])
            .unwrap();

        let frame_pts = [0i64, 16_667, 33_333, 50_000];
        for (index, pts) in frame_pts.iter().enumerate() {
            assert!(session.submit_video(
                vec![index as u8 + 1; 300],
                *pts,
                if index == 0 { 1 } else { 0 }
            ));
        }

        let mut mic = Vec::new();
        let mut internal = Vec::new();
        for value in [1_000i16, -1_000, 2_000, 2_000] {
            mic.extend_from_slice(&value.to_le_bytes());
            internal.extend_from_slice(&value.to_le_bytes());
        }
        session.on_audio_pcm(&mic, 0, true);
        session.on_audio_pcm(&internal, 0, false);
        let mixed = session.drain_audio(16);
        assert_eq!(mixed, vec![2_000, -2_000, 4_000, 4_000]);

        assert!(session.submit_audio(vec![0x21; 700], 0, 1_024));
        assert!(session.submit_audio(vec![0x22; 700], 21_333, 1_024));

        // Sustained queue pressure cuts the target by ten percent.
        session.report_queue_depth(5, 1_000);
        session.report_queue_depth(5, 1_600);
        let after_queue = session.get_stats(1_600);
        assert_eq!(after_queue.bitrate_current_kbps, 7_200);
        assert_eq!(after_queue.last_bitrate_change_reason, "queue_depth_high");
        assert_eq!(after_queue.queue_depth, 5);

        // Entering a hot thermal state cuts another twenty percent.
        session.report_thermal("fair", Some(42.0));
        assert!(session.get_stats(1_600).thermal_temp_c == Some(42.0));
        session.report_thermal("serious", Some(47.2));
        let hot = session.get_stats(1_700);
        assert_eq!(hot.thermal_status, "serious");
        assert_eq!(hot.bitrate_current_kbps, 5_760);
        assert_eq!(hot.last_bitrate_change_reason, "thermal");
        assert!(hot.replay_buffer_used_kb > 0);

        session.finish(2_000).unwrap();
        let bytes = fs::read(session.output_file()).unwrap();
        let kinds = top_level_kinds(&bytes);
        assert_eq!(kinds[0], *b"ftyp");
        assert_eq!(kinds[1], *b"moov");
        assert!(bytes.windows(4).any(|window| window == b"mp4a"));
        assert!(bytes.windows(4).any(|window| window == b"avc1"));
        assert_eq!(total_trun_samples(&bytes), 6);

        let replay_path = dir.file("av_replay.mp4");
        let summary = session.save_replay(&replay_path).unwrap();
        assert_eq!(summary.sample_count, 6);
        let replay_bytes = fs::read(&replay_path).unwrap();
        let replay_kinds = top_level_kinds(&replay_bytes);
        assert_eq!(replay_kinds[0], *b"ftyp");
        assert_eq!(replay_kinds[1], *b"moov");
        assert_eq!(total_trun_samples(&replay_bytes), 6);
        assert!(replay_bytes.windows(4).any(|window| window == b"mp4a"));
        assert!(summary.size_bytes > 100);
    }

    #[test]
    fn finish_falls_back_to_video_only_when_audio_config_never_arrives() {
        let dir = TempDir::new("fallback");
        let json = format!(
            r#"{{"resolution":"720p","audio":{{"enabled":true,"mic":true,"internal":true}},"instant_replay":{{"enabled":false}},"output_dir":"{}","output_file":"{}"}}"#,
            dir.path.to_string_lossy(),
            dir.file("video_only.mp4")
        );
        let mut session = Session::new(&json).unwrap();
        session.start(0, 0).unwrap();
        configure(&mut session);
        assert!(session.submit_video(vec![1; 40], 0, 1));
        assert!(session.submit_video(vec![2; 40], 16_667, 0));
        // Audio samples are buffered while waiting for the AAC config.
        assert!(session.submit_audio(vec![3; 20], 0, 1_024));
        assert!(session.submit_video(vec![4; 40], 33_334, 0));
        session.finish(50_000).unwrap();

        let stats = session.get_stats(60_000);
        assert_eq!(stats.state, "stopped");
        assert_eq!(stats.frames_encoded, 3);
        assert_eq!(stats.bitrate_current_kbps, 4_500);
        let bytes = fs::read(session.output_file()).unwrap();
        assert!(bytes.windows(4).any(|window| window == b"avc1"));
        assert!(!bytes.windows(4).any(|window| window == b"mp4a"));
        // Three video samples plus the audio sample was skipped.
        assert_eq!(total_trun_samples(&bytes), 3);

        // Replay is disabled, so saving returns an error without touching the file.
        assert!(session.save_replay(&dir.file("nope.mp4")).is_err());
    }

    #[test]
    fn accepts_hevc_annexb_config_and_normalizes_samples_and_replay_plan() {
        let dir = TempDir::new("hevc_annexb");
        let mut session = Session::new(&config_json(&dir, "auto")).unwrap();
        session.start(0, 0).unwrap();
        let mut csd0 = Vec::new();
        for nal in [
            &[0x40u8, 0x01, 0x0c, 0x01, 0xff, 0xff, 0x01, 0x60][..],
            &[
                0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x03, 0x00, 0x90, 0x00, 0x00, 0x03, 0x00,
                0x00, 0x03, 0x00, 0x5d, 0xac, 0x59,
            ][..],
            &[0x44, 0x01, 0xc1, 0x72, 0xb4, 0x62, 0x40][..],
        ] {
            csd0.extend_from_slice(&[0, 0, 0, 1]);
            csd0.extend_from_slice(nal);
        }
        session
            .configure_video("video/hevc", 1080, 1920, &csd0, &[])
            .unwrap();
        assert!(session.submit_video(vec![0, 0, 0, 1, 0x26, 0x01, 0xaa, 0xbb], 0, 1));
        assert!(session.submit_video(vec![0, 0, 0, 1, 0x02, 0x01, 0xcc], 16_667, 0));
        let plan = session.extract_replay().unwrap();
        assert_eq!(plan.video.mime, "video/hevc");
        assert!(plan.video.csd0.len() >= 23);
        assert_eq!(plan.video.csd0[0], 1);
        assert!(plan.video.csd1.is_empty());
        session.finish(50_000).unwrap();

        let bytes = fs::read(session.output_file()).unwrap();
        let boxes = top_level_kinds(&bytes);
        assert_eq!(boxes[0], *b"ftyp");
        assert_eq!(boxes[1], *b"moov");
        assert!(bytes.windows(4).any(|window| window == b"hvcC"));
        assert_eq!(boxes.iter().filter(|kind| *kind == b"moof").count(), 1);
        assert_eq!(total_trun_samples(&bytes), 2);
        let first_mdat = bytes
            .windows(4)
            .position(|window| window == b"mdat")
            .unwrap();
        assert_eq!(
            &bytes[first_mdat + 4..first_mdat + 12],
            &[0, 0, 0, 4, 0x26, 0x01, 0xaa, 0xbb]
        );
    }

    #[test]
    fn start_allocates_replay_ring_and_rejects_bad_inputs() {
        let dir = TempDir::new("guards");
        assert!(Session::new("not json").is_err());
        let bad = Session::new(r#"{"resolution":"4320p","output_dir":"/tmp"}"#);
        assert!(bad.is_err());

        let mut session = Session::new(&config_json(&dir, "auto")).unwrap();
        // Stopping before start is a quiet no-op.
        assert!(session.finish(10).is_ok());
        assert_eq!(session.state(), SessionState::Stopped);
        assert!(session.start(0, 10).is_err());

        let mut session = Session::new(&config_json(&dir, "auto")).unwrap();
        assert!(!session.submit_video(vec![1; 8], 0, 1));
        session.start(0, 0).unwrap();
        let stats = session.get_stats(0);
        assert_eq!(stats.state, "recording");
        assert_eq!(stats.replay_buffer_capacity_kb, 18_432_000 / 1024);

        assert!(session
            .configure_video("video/avc", 0, 720, &sps(), &pps())
            .is_err());
        assert!(session
            .configure_video("video/avc", 1280, 720, &[0, 0, 0, 1], &pps())
            .is_err());
        assert!(session
            .configure_video("video/av1", 1280, 720, &[1; 24], &[])
            .is_err());
        assert!(session
            .configure_audio("audio/mp4a-latm", 48_000, 2, &[])
            .is_err());
        assert!(session
            .configure_audio("video/avc", 48_000, 2, &[0x11, 0x90])
            .is_err());
        assert!(session
            .configure_audio("audio/mp4a-latm", 10, 2, &[0x11, 0x90])
            .is_err());
        assert!(session
            .configure_audio("audio/mp4a-latm", 48_000, 0, &[0x11, 0x90])
            .is_err());
        // Failures did not leave a half-written recording behind.
        assert!(!Path::new(session.output_file()).exists());
        session.finish(100).unwrap();

        // An empty buffer cannot produce a replay.
        assert!(session.save_replay(&dir.file("empty.mp4")).is_err());
        assert_eq!(session.get_stats(100).replay_saved_count, 0);
        assert!(Session::render_replay(
            &ReplayPlan {
                video: VideoConfig {
                    mime: "video/avc".into(),
                    width: 1280,
                    height: 720,
                    csd0: sps(),
                    csd1: pps(),
                },
                audio: None,
                samples: Vec::new(),
                duration_ms: 0,
                start_pts_us: 0,
            },
            &dir.file("none.mp4"),
        )
        .is_err());
    }

    #[test]
    fn sample_pool_reuses_buffers_and_caps_oversized_capacity() {
        let pool = SamplePool::new();
        let buf = pool.take_copy(&[1, 2, 3, 4]);
        let cap = buf.capacity();
        assert_eq!(buf, vec![1, 2, 3, 4]);
        pool.recycle(buf);

        let reused = pool.take_copy(&[9, 8]);
        assert_eq!(reused, vec![9, 8]);
        assert!(reused.capacity() >= cap);
        pool.recycle(reused);

        let oversized = Vec::with_capacity(MAX_POOLED_SAMPLE_CAPACITY + 1024);
        pool.recycle(oversized);
        let guard = pool.free.lock().unwrap();
        for item in guard.iter() {
            assert!(item.capacity() <= MAX_POOLED_SAMPLE_CAPACITY);
        }
    }
}
