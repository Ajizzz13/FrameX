//! Stereo PCM mixer for microphone and internal playback capture.
//!
//! Both sources arrive as interleaved stereo 16-bit little-endian PCM at
//! 48 kHz. When monotonic timestamps (`pts_us > 0`) are supplied, both tracks
//! are aligned to the video `CLOCK_MONOTONIC` origin and smoothed against
//! crystal/HAL clock drift so audio never starts early or drifts out of sync.

use std::collections::VecDeque;

const SAMPLE_RATE: i64 = 48_000;
const CHANNELS: usize = 2;
/// Cap per-source backlog at two seconds of 48 kHz stereo audio.
const MAX_QUEUED_SAMPLES: usize = 48_000 * 2 * 2;
/// If one source is enabled but silent, release the other after 0.25 s stereo
/// so the AAC encoder keeps running without stalling.
const STARVATION_RELEASE_SAMPLES: usize = 24_000;
/// Smoothed drift deadband before trimming/padding audio frames (20 ms).
const DRIFT_DEADBAND_US: i64 = 20_000;
/// Maximum silence bridge per discontinuity (1 second).
const MAX_GAP_PAD_FRAMES: usize = 48_000;

fn frames_to_us(frames: usize) -> i64 {
    (frames as i64) * 1_000_000 / SAMPLE_RATE
}

fn us_to_frames(us: i64) -> usize {
    if us <= 0 {
        0
    } else {
        ((us * SAMPLE_RATE + 500_000) / 1_000_000) as usize
    }
}

struct SourceTrack {
    enabled: bool,
    queue: VecDeque<i16>,
    head_pts_us: Option<i64>,
    next_expected_pts_us: Option<i64>,
    drift_ewma_us: i64,
}

impl SourceTrack {
    fn new(enabled: bool) -> Self {
        Self {
            enabled,
            queue: VecDeque::with_capacity(16_384),
            head_pts_us: None,
            next_expected_pts_us: None,
            drift_ewma_us: 0,
        }
    }

    fn trim_to_cap(&mut self) {
        if self.queue.len() > MAX_QUEUED_SAMPLES {
            let mut overflow = self.queue.len() - MAX_QUEUED_SAMPLES;
            if overflow % CHANNELS != 0 {
                overflow += 1;
            }
            let overflow = overflow.min(self.queue.len());
            self.queue.drain(..overflow);
            if let Some(head) = self.head_pts_us.as_mut() {
                *head += frames_to_us(overflow / CHANNELS);
            }
        }
    }

    fn align_front_to_origin(&mut self, origin_pts_us: i64) {
        if !self.enabled {
            return;
        }
        let Some(head) = self.head_pts_us else {
            return;
        };
        if head < origin_pts_us {
            let drop_frames = us_to_frames(origin_pts_us - head);
            let drop_samples = (drop_frames * CHANNELS).min(self.queue.len());
            let drop_even = drop_samples - (drop_samples % CHANNELS);
            if drop_even > 0 {
                self.queue.drain(..drop_even);
                let dropped_us = frames_to_us(drop_even / CHANNELS);
                self.head_pts_us = Some(head + dropped_us);
                if self.queue.is_empty() {
                    self.head_pts_us = Some(origin_pts_us);
                    if let Some(exp) = self.next_expected_pts_us.as_mut() {
                        if *exp < origin_pts_us {
                            *exp = origin_pts_us;
                        }
                    }
                }
            }
        } else if head > origin_pts_us {
            let pad_frames = us_to_frames(head - origin_pts_us).min(MAX_GAP_PAD_FRAMES);
            for _ in 0..(pad_frames * CHANNELS) {
                self.queue.push_front(0);
            }
            self.head_pts_us = Some(origin_pts_us);
        }
    }

    fn push(&mut self, data: &[u8], pts_us: Option<i64>, mixed_cursor_pts_us: Option<i64>) {
        if !self.enabled || data.len() < 2 {
            return;
        }
        let Some(ts) = pts_us else {
            // Un-timestamped path (unit tests / legacy callers).
            for chunk in data.chunks_exact(2) {
                self.queue
                    .push_back(i16::from_le_bytes([chunk[0], chunk[1]]));
            }
            self.trim_to_cap();
            return;
        };

        let raw_frames = data.len() / (CHANNELS * 2);
        if raw_frames == 0 {
            return;
        }
        let mut start_frame = 0usize;

        if self.next_expected_pts_us.is_none() {
            let mut effective_ts = ts;
            if let Some(cursor) = mixed_cursor_pts_us {
                if effective_ts < cursor {
                    let skip = us_to_frames(cursor - effective_ts);
                    if skip >= raw_frames {
                        return;
                    }
                    start_frame = skip;
                    effective_ts += frames_to_us(skip);
                } else if effective_ts > cursor {
                    let pad_frames = us_to_frames(effective_ts - cursor).min(MAX_GAP_PAD_FRAMES);
                    for _ in 0..(pad_frames * CHANNELS) {
                        self.queue.push_back(0);
                    }
                    effective_ts = cursor;
                }
            }
            self.head_pts_us = Some(effective_ts);
            self.next_expected_pts_us = Some(effective_ts);
        } else if let Some(mut exp) = self.next_expected_pts_us {
            if self.queue.is_empty() {
                if let Some(cursor) = mixed_cursor_pts_us {
                    if exp < cursor {
                        exp = cursor;
                        self.head_pts_us = Some(cursor);
                    }
                }
            }
            let delta = ts - exp;
            if delta.abs() > 100_000 {
                self.drift_ewma_us = delta;
            } else {
                self.drift_ewma_us = (self.drift_ewma_us * 15 + delta) / 16;
            }

            if self.drift_ewma_us > DRIFT_DEADBAND_US {
                let pad_frames = us_to_frames(self.drift_ewma_us).min(MAX_GAP_PAD_FRAMES);
                for _ in 0..(pad_frames * CHANNELS) {
                    self.queue.push_back(0);
                }
                if self.head_pts_us.is_none() {
                    self.head_pts_us = Some(exp);
                }
                exp += frames_to_us(pad_frames);
                self.drift_ewma_us = 0;
            } else if self.drift_ewma_us < -DRIFT_DEADBAND_US {
                let drop_frames = us_to_frames(-self.drift_ewma_us).min(raw_frames);
                start_frame = drop_frames;
                exp -= frames_to_us(drop_frames);
                self.drift_ewma_us = 0;
            }
            self.next_expected_pts_us = Some(exp);
        }

        let remaining_frames = raw_frames.saturating_sub(start_frame);
        if remaining_frames > 0 {
            let byte_offset = start_frame * CHANNELS * 2;
            let sample_bytes = &data[byte_offset..byte_offset + remaining_frames * CHANNELS * 2];
            for chunk in sample_bytes.chunks_exact(2) {
                self.queue
                    .push_back(i16::from_le_bytes([chunk[0], chunk[1]]));
            }
            if let Some(exp) = self.next_expected_pts_us.as_mut() {
                *exp += frames_to_us(remaining_frames);
            }
        }
        self.trim_to_cap();
    }

    fn consume_advance(&mut self, samples_consumed: usize) {
        if samples_consumed == 0 {
            return;
        }
        if let Some(head) = self.head_pts_us.as_mut() {
            *head += frames_to_us(samples_consumed / CHANNELS);
        }
    }
}

pub struct AudioMixer {
    mic: SourceTrack,
    internal: SourceTrack,
    origin_pts_us: Option<i64>,
    mixed_cursor_pts_us: Option<i64>,
    monotonic_active: bool,
}

impl AudioMixer {
    pub fn new(mic_enabled: bool, internal_enabled: bool) -> Self {
        Self {
            mic: SourceTrack::new(mic_enabled),
            internal: SourceTrack::new(internal_enabled),
            origin_pts_us: None,
            mixed_cursor_pts_us: None,
            monotonic_active: false,
        }
    }

    pub fn mic_enabled(&self) -> bool {
        self.mic.enabled
    }

    pub fn internal_enabled(&self) -> bool {
        self.internal.enabled
    }

    pub fn pending_samples(&self) -> usize {
        self.mic.queue.len() + self.internal.queue.len()
    }

    /// Anchors the audio timeline to the monotonic timestamp of video frame 0.
    pub fn set_origin_pts_us(&mut self, origin_pts_us: i64) {
        if self.origin_pts_us.is_some() {
            return;
        }
        self.origin_pts_us = Some(origin_pts_us);
        if self.mixed_cursor_pts_us.is_none() {
            self.mixed_cursor_pts_us = Some(origin_pts_us);
        }
        self.mic.align_front_to_origin(origin_pts_us);
        self.internal.align_front_to_origin(origin_pts_us);
    }

    pub fn has_origin(&self) -> bool {
        self.origin_pts_us.is_some()
    }

    /// Buffers one PCM chunk without an explicit timestamp (stream-order mode).
    pub fn push(&mut self, is_mic: bool, data: &[u8]) {
        self.push_with_pts(is_mic, data, None);
    }

    /// Buffers one PCM chunk with an optional monotonic capture timestamp (µs).
    pub fn push_with_pts(&mut self, is_mic: bool, data: &[u8], pts_us: Option<i64>) {
        if let Some(ts) = pts_us {
            if ts > 0 {
                self.monotonic_active = true;
            }
        }
        let effective_pts = pts_us.filter(|ts| *ts > 0);
        let cursor = self.mixed_cursor_pts_us.or(self.origin_pts_us);
        if is_mic {
            self.mic.push(data, effective_pts, cursor);
            if let Some(origin) = self.origin_pts_us {
                if self.mixed_cursor_pts_us == Some(origin) {
                    self.mic.align_front_to_origin(origin);
                }
            }
        } else {
            self.internal.push(data, effective_pts, cursor);
            if let Some(origin) = self.origin_pts_us {
                if self.mixed_cursor_pts_us == Some(origin) {
                    self.internal.align_front_to_origin(origin);
                }
            }
        }
    }

    /// Drains up to `max_samples` interleaved stereo samples into `out`.
    pub fn drain_mixed_into(&mut self, max_samples: usize, out: &mut Vec<i16>) {
        out.clear();
        let limit = max_samples - (max_samples % CHANNELS);
        if limit == 0 {
            return;
        }
        // Wait for the first video frame before emitting monotonic audio so
        // early capture buffers before video start can be trimmed to t=0.
        if self.monotonic_active && self.origin_pts_us.is_none() {
            return;
        }

        let mic_len = if self.mic.enabled {
            self.mic.queue.len()
        } else {
            0
        };
        let internal_len = if self.internal.enabled {
            self.internal.queue.len()
        } else {
            0
        };

        if !self.mic.enabled && !self.internal.enabled {
            return;
        }

        if self.mic.enabled && !self.internal.enabled {
            let count = mic_len.min(limit);
            out.extend(self.mic.queue.drain(..count));
            self.mic.consume_advance(count);
            self.advance_mixed_cursor(count);
            return;
        }

        if !self.mic.enabled && self.internal.enabled {
            let count = internal_len.min(limit);
            out.extend(self.internal.queue.drain(..count));
            self.internal.consume_advance(count);
            self.advance_mixed_cursor(count);
            return;
        }

        if mic_len > 0 && internal_len > 0 {
            let raw = mic_len.min(internal_len).min(limit);
            let count = raw - (raw % CHANNELS);
            out.reserve(count);
            for _ in 0..count {
                let mixed = self.mic.queue.pop_front().unwrap_or(0) as i32
                    + self.internal.queue.pop_front().unwrap_or(0) as i32;
                out.push(mixed.clamp(i16::MIN as i32, i16::MAX as i32) as i16);
            }
            self.mic.consume_advance(count);
            self.internal.consume_advance(count);
            self.advance_mixed_cursor(count);
            return;
        }

        if mic_len > 0 {
            if mic_len < STARVATION_RELEASE_SAMPLES {
                return;
            }
            let count = mic_len.min(limit);
            let count = count - (count % CHANNELS);
            out.extend(self.mic.queue.drain(..count));
            self.mic.consume_advance(count);
            self.advance_mixed_cursor(count);
            return;
        }

        if internal_len < STARVATION_RELEASE_SAMPLES {
            return;
        }
        let count = internal_len.min(limit);
        let count = count - (count % CHANNELS);
        out.extend(self.internal.queue.drain(..count));
        self.internal.consume_advance(count);
        self.advance_mixed_cursor(count);
    }

    fn advance_mixed_cursor(&mut self, samples_consumed: usize) {
        if samples_consumed == 0 {
            return;
        }
        if let Some(cursor) = self.mixed_cursor_pts_us.as_mut() {
            *cursor += frames_to_us(samples_consumed / CHANNELS);
        }
    }

    /// Drains up to `max_samples` interleaved stereo samples (two per frame).
    /// An odd limit is rounded down so callers never split a stereo frame.
    pub fn drain_mixed(&mut self, max_samples: usize) -> Vec<i16> {
        let mut out = Vec::new();
        self.drain_mixed_into(max_samples, &mut out);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bytes(samples: &[i16]) -> Vec<u8> {
        let mut out = Vec::with_capacity(samples.len() * 2);
        for sample in samples {
            out.extend_from_slice(&sample.to_le_bytes());
        }
        out
    }

    #[test]
    fn sums_mic_and_internal_with_saturation() {
        let mut mixer = AudioMixer::new(true, true);
        mixer.push(true, &bytes(&[1_000, -1_000, 30_000, -30_000]));
        mixer.push(false, &bytes(&[2_000, 2_000, 30_000, -30_000]));
        let mixed = mixer.drain_mixed(16);
        assert_eq!(mixed, vec![3_000, 1_000, i16::MAX, i16::MIN]);
        assert_eq!(mixer.pending_samples(), 0);
        assert!(mixer.drain_mixed(16).is_empty());
    }

    #[test]
    fn disabled_sources_are_ignored() {
        let mut mixer = AudioMixer::new(true, false);
        mixer.push(false, &bytes(&[5_000, 5_000]));
        assert!(mixer.drain_mixed(8).is_empty());
        mixer.push(true, &bytes(&[1_234, 4_321]));
        // A single enabled source passes through without waiting.
        assert_eq!(mixer.drain_mixed(2), vec![1_234, 4_321]);
        assert!(mixer.drain_mixed(2).is_empty());

        let mut mixer = AudioMixer::new(false, true);
        mixer.push(true, &bytes(&[9, 9]));
        mixer.push(false, &bytes(&[7, 8]));
        assert_eq!(mixer.drain_mixed(8), vec![7, 8]);
    }

    #[test]
    fn waits_for_both_sources_until_starvation_threshold() {
        let mut mixer = AudioMixer::new(true, true);
        mixer.push(true, &bytes(&vec![100; 1_000]));
        assert!(mixer.drain_mixed(2_000).is_empty());
        mixer.push(false, &bytes(&vec![50; 400]));
        // Only complete pairs are mixed; 400 samples come out, mic keeps 600.
        let mixed = mixer.drain_mixed(2_000);
        assert_eq!(mixed.len(), 400);
        assert!(mixed.iter().all(|s| *s == 150));

        // Internal source stays silent: after starvation threshold mic releases alone.
        mixer.push(true, &bytes(&vec![200; 25_000]));
        let released = mixer.drain_mixed(30_000);
        assert_eq!(released.len(), 600 + 25_000);
    }

    #[test]
    fn limits_output_to_requested_samples_even_count() {
        let mut mixer = AudioMixer::new(true, true);
        mixer.push(true, &bytes(&[10; 20]));
        mixer.push(false, &bytes(&[5; 20]));
        let first = mixer.drain_mixed(7);
        assert_eq!(first.len(), 6);
        assert!(first.iter().all(|s| *s == 15));
        let remaining = mixer.drain_mixed(100);
        assert_eq!(remaining.len(), 14);
        assert!(mixer.drain_mixed(100).is_empty());
    }

    #[test]
    fn ignores_odd_byte_tails_and_empty_chunks() {
        let mut mixer = AudioMixer::new(true, false);
        mixer.push(true, &[]);
        mixer.push(true, &[0x01]);
        assert_eq!(mixer.pending_samples(), 0);
        mixer.push(true, &[0x39, 0x30, 0xff]);
        assert_eq!(mixer.pending_samples(), 1);
        assert_eq!(mixer.drain_mixed(2), vec![0x3039]);
    }

    #[test]
    fn backlog_is_capped_to_two_seconds() {
        let mut mixer = AudioMixer::new(true, false);
        mixer.push(true, &vec![0u8; 400_000]);
        assert_eq!(mixer.pending_samples(), MAX_QUEUED_SAMPLES);
    }

    #[test]
    fn aligns_monotonic_audio_to_video_origin_and_bridges_gaps() {
        let mut mixer = AudioMixer::new(true, false);
        // 100 ms of audio (4800 stereo frames = 9600 i16 samples) starts at 1_000_000 us.
        let early_frames = vec![42i16; 4_800 * 2];
        mixer.push_with_pts(true, &bytes(&early_frames), Some(1_000_000));
        // Held back until video frame 0 arrives.
        assert!(mixer.drain_mixed(20_000).is_empty());

        // Video frame 0 starts 50 ms later at 1_050_000 us: the early 50 ms (2400 frames = 4800 samples) is trimmed!
        mixer.set_origin_pts_us(1_050_000);
        let aligned = mixer.drain_mixed(20_000);
        assert_eq!(aligned.len(), 2_400 * 2);
        assert!(aligned.iter().all(|s| *s == 42));

        // Now simulate a 150 ms capture gap (next expected = 1_100_000 us, actual = 1_250_000 us).
        let after_gap = vec![77i16; 480 * 2];
        mixer.push_with_pts(true, &bytes(&after_gap), Some(1_250_000));
        let drained = mixer.drain_mixed(30_000);
        // 150 ms silence (7200 frames) + 10 ms real audio (480 frames).
        assert_eq!(drained.len(), (7_200 + 480) * 2);
        assert!(drained[..7_200 * 2].iter().all(|s| *s == 0));
        assert!(drained[7_200 * 2..].iter().all(|s| *s == 77));
    }
}
