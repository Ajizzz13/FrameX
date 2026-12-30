//! Stereo PCM mixer for microphone and internal playback capture.
//!
//! Both sources arrive as interleaved stereo 16-bit little-endian PCM at
//! 48 kHz. Samples are summed with saturation; when only one source is enabled
//! it passes through untouched.

use std::collections::VecDeque;

/// Cap per-source backlog at two seconds of 48 kHz stereo audio.
const MAX_QUEUED_SAMPLES: usize = 48_000 * 2 * 2;
/// If one source is enabled but silent, release the other after 0.5 s so the
/// AAC encoder keeps running.
const STARVATION_RELEASE_SAMPLES: usize = 24_000;

pub struct AudioMixer {
    mic_enabled: bool,
    internal_enabled: bool,
    mic: VecDeque<i16>,
    internal: VecDeque<i16>,
}

impl AudioMixer {
    pub fn new(mic_enabled: bool, internal_enabled: bool) -> Self {
        Self {
            mic_enabled,
            internal_enabled,
            mic: VecDeque::new(),
            internal: VecDeque::new(),
        }
    }

    pub fn mic_enabled(&self) -> bool {
        self.mic_enabled
    }

    pub fn internal_enabled(&self) -> bool {
        self.internal_enabled
    }

    pub fn pending_samples(&self) -> usize {
        self.mic.len() + self.internal.len()
    }

    fn trim(queue: &mut VecDeque<i16>) {
        if queue.len() > MAX_QUEUED_SAMPLES {
            let overflow = queue.len() - MAX_QUEUED_SAMPLES;
            queue.drain(..overflow);
        }
    }

    fn push_pcm(queue: &mut VecDeque<i16>, data: &[u8]) {
        for chunk in data.chunks_exact(2) {
            queue.push_back(i16::from_le_bytes([chunk[0], chunk[1]]));
        }
        Self::trim(queue);
    }

    /// Buffers one PCM chunk from the microphone or internal playback source.
    pub fn push(&mut self, is_mic: bool, data: &[u8]) {
        if data.len() < 2 {
            return;
        }
        if is_mic {
            if self.mic_enabled {
                Self::push_pcm(&mut self.mic, data);
            }
        } else if self.internal_enabled {
            Self::push_pcm(&mut self.internal, data);
        }
    }

    fn take(queue: &mut VecDeque<i16>, count: usize) -> Vec<i16> {
        queue.drain(..count).collect()
    }

    /// Drains up to `max_samples` interleaved stereo samples (two per frame).
    /// An odd limit is rounded down so callers never split a stereo frame.
    pub fn drain_mixed(&mut self, max_samples: usize) -> Vec<i16> {
        let limit = max_samples - (max_samples % 2);
        if limit == 0 {
            return Vec::new();
        }
        let mic_len = if self.mic_enabled { self.mic.len() } else { 0 };
        let internal_len = if self.internal_enabled {
            self.internal.len()
        } else {
            0
        };

        if !self.mic_enabled && !self.internal_enabled {
            return Vec::new();
        }

        if self.mic_enabled && !self.internal_enabled {
            let count = mic_len.min(limit);
            return Self::take(&mut self.mic, count);
        }

        if !self.mic_enabled && self.internal_enabled {
            let count = internal_len.min(limit);
            return Self::take(&mut self.internal, count);
        }

        if mic_len > 0 && internal_len > 0 {
            let count = mic_len.min(internal_len).min(limit);
            let mut out = Vec::with_capacity(count);
            for _ in 0..count {
                let mixed = self.mic.pop_front().unwrap_or(0) as i32
                    + self.internal.pop_front().unwrap_or(0) as i32;
                out.push(mixed.clamp(i16::MIN as i32, i16::MAX as i32) as i16);
            }
            return out;
        }

        if mic_len > 0 {
            if mic_len < STARVATION_RELEASE_SAMPLES {
                return Vec::new();
            }
            let count = mic_len.min(limit);
            return Self::take(&mut self.mic, count);
        }

        if internal_len < STARVATION_RELEASE_SAMPLES {
            return Vec::new();
        }
        let count = internal_len.min(limit);
        Self::take(&mut self.internal, count)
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
        assert_eq!(mixer.drain_mixed(2), vec![1_234]);
        assert_eq!(mixer.drain_mixed(2), vec![4_321]);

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
        // Only complete pairs are mixed; 400 frames come out, mic keeps 600.
        let mixed = mixer.drain_mixed(2_000);
        assert_eq!(mixed.len(), 400);
        assert!(mixed.iter().all(|s| *s == 150));

        // Internal source stays silent: after 0.5 s backlog mic releases alone.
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
}
