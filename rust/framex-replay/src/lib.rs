//! Memory-mapped circular buffer for instant replay.
//!
//! Encoded samples live in a preallocated anonymous mmap region. Metadata sits
//! on the heap, so extraction never copies more than the requested replay
//! window.

use std::collections::VecDeque;

use memmap2::MmapMut;

const LENGTH_PREFIX_BYTES: usize = 4;
const MIN_CAPACITY_BYTES: usize = 1024 * 1024;
const MIN_SANE_CAPACITY_BYTES: usize = 128 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrackKind {
    Video = 0,
    Audio = 1,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StoredSample {
    pub track: TrackKind,
    pub pts_us: i64,
    /// Audio only: number of PCM samples represented by this AAC frame.
    pub aux: u32,
    pub is_keyframe: bool,
    pub data: Vec<u8>,
}

impl StoredSample {
    pub fn video(pts_us: i64, is_keyframe: bool, data: Vec<u8>) -> Self {
        Self {
            track: TrackKind::Video,
            pts_us,
            aux: 0,
            is_keyframe,
            data,
        }
    }

    pub fn audio(pts_us: i64, sample_count: u32, data: Vec<u8>) -> Self {
        Self {
            track: TrackKind::Audio,
            pts_us,
            aux: sample_count,
            is_keyframe: true,
            data,
        }
    }
}

/// Buffer size in bytes: bitrate * 1024 / 8 * seconds * 1.2 headroom.
pub fn replay_capacity_bytes(bitrate_kbps: u32, seconds: u32) -> usize {
    let raw = (bitrate_kbps as u64) * 1024 * (seconds.max(1) as u64) / 8;
    let with_headroom = raw + raw / 5;
    let clamped = with_headroom.clamp(MIN_CAPACITY_BYTES as u64, MIN_SANE_CAPACITY_BYTES as u64);
    clamped as usize
}

#[derive(Debug, Clone)]
struct Record {
    offset: usize,
    len: u32,
    track: TrackKind,
    pts_us: i64,
    aux: u32,
    is_keyframe: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Extraction {
    pub samples: Vec<StoredSample>,
    pub duration_ms: u64,
    pub start_pts_us: i64,
    pub end_pts_us: i64,
}

pub struct RingBuffer {
    arena: MmapMut,
    capacity: usize,
    records: VecDeque<Record>,
    write_pos: usize,
    live_bytes: usize,
}

impl RingBuffer {
    /// Allocates an anonymous mmap arena. Fresh pages are committed lazily by
    /// the kernel as samples land in them.
    pub fn new(capacity_bytes: usize) -> std::io::Result<Self> {
        let capacity = capacity_bytes.max(MIN_CAPACITY_BYTES);
        let arena = MmapMut::map_anon(capacity)?;
        Ok(Self {
            arena,
            capacity,
            records: VecDeque::new(),
            write_pos: 0,
            live_bytes: 0,
        })
    }

    pub fn capacity_bytes(&self) -> usize {
        self.capacity
    }

    pub fn used_bytes(&self) -> usize {
        self.live_bytes
    }

    pub fn used_kb(&self) -> u64 {
        (self.live_bytes as u64) / 1024
    }

    pub fn len(&self) -> usize {
        self.records.len()
    }

    pub fn is_empty(&self) -> bool {
        self.records.is_empty()
    }

    pub fn clear(&mut self) {
        self.records.clear();
        self.write_pos = 0;
        self.live_bytes = 0;
    }

    fn record_total(&self, rec: &Record) -> usize {
        LENGTH_PREFIX_BYTES + rec.len as usize
    }

    /// Stores a sample. Returns false when the sample is larger than the whole
    /// arena or `data` is empty.
    pub fn push(&mut self, sample: &StoredSample) -> bool {
        self.push_raw(
            sample.track,
            sample.pts_us,
            sample.aux,
            sample.is_keyframe,
            &sample.data,
        )
    }

    /// Zero-copy slice entry point into the mmap arena.
    pub fn push_raw(
        &mut self,
        track: TrackKind,
        pts_us: i64,
        aux: u32,
        is_keyframe: bool,
        data: &[u8],
    ) -> bool {
        let len = data.len();
        if len == 0 || len > u32::MAX as usize {
            return false;
        }
        let total = LENGTH_PREFIX_BYTES + len;
        if total > self.capacity {
            return false;
        }
        if self.write_pos + total > self.capacity {
            let old_write_pos = self.write_pos;
            // Evict any remaining tail records in [old_write_pos .. capacity) so
            // `records` remains strictly ordered behind `write_pos` after wrapping.
            while let Some(front) = self.records.front() {
                if front.offset >= old_write_pos {
                    let rec = self.records.pop_front().unwrap();
                    let rec_total = self.record_total(&rec);
                    self.live_bytes = self.live_bytes.saturating_sub(rec_total);
                } else {
                    break;
                }
            }
            self.write_pos = 0;
        }

        let end = self.write_pos + total;
        loop {
            let over_budget = self.live_bytes + total > self.capacity;
            let overlaps_front = match self.records.front() {
                Some(rec) => {
                    let rec_start = rec.offset;
                    let rec_end = rec.offset + self.record_total(rec);
                    self.write_pos < rec_end && rec_start < end
                }
                None => false,
            };
            if !over_budget && !overlaps_front {
                break;
            }
            match self.records.pop_front() {
                Some(rec) => {
                    let rec_total = self.record_total(&rec);
                    self.live_bytes = self.live_bytes.saturating_sub(rec_total);
                }
                None => break,
            }
        }

        let start = self.write_pos;
        self.arena[start..start + LENGTH_PREFIX_BYTES].copy_from_slice(&(len as u32).to_le_bytes());
        self.arena[start + LENGTH_PREFIX_BYTES..start + total].copy_from_slice(data);
        self.records.push_back(Record {
            offset: start,
            len: len as u32,
            track,
            pts_us,
            aux,
            is_keyframe,
        });
        self.live_bytes += total;
        self.write_pos = (start + total) % self.capacity;
        true
    }

    fn materialize(&self, rec: &Record) -> StoredSample {
        let start = rec.offset + LENGTH_PREFIX_BYTES;
        let end = start + rec.len as usize;
        StoredSample {
            track: rec.track,
            pts_us: rec.pts_us,
            aux: rec.aux,
            is_keyframe: rec.is_keyframe,
            data: self.arena[start..end].to_vec(),
        }
    }

    /// Returns the newest contiguous window ending at the latest video sample.
    /// Video starts at the newest keyframe at or before the window cutoff so
    /// every returned video sample can be decoded independently.
    pub fn extract_last(&self, window_us: i64) -> Extraction {
        let window_us = window_us.max(0);
        let latest_video_pts = self
            .records
            .iter()
            .rev()
            .find(|rec| rec.track == TrackKind::Video)
            .map(|rec| rec.pts_us);

        let end_pts_us = match latest_video_pts {
            Some(pts) => pts,
            None => match self.records.back() {
                Some(rec) => rec.pts_us,
                None => {
                    return Extraction {
                        samples: Vec::new(),
                        duration_ms: 0,
                        start_pts_us: 0,
                        end_pts_us: 0,
                    }
                }
            },
        };

        let cutoff = end_pts_us.saturating_sub(window_us);
        let mut chosen_keyframe: Option<i64> = None;
        let mut earliest_keyframe: Option<i64> = None;
        for rec in &self.records {
            if rec.track == TrackKind::Video && rec.is_keyframe {
                if earliest_keyframe.is_none() {
                    earliest_keyframe = Some(rec.pts_us);
                }
                if rec.pts_us <= cutoff {
                    chosen_keyframe = Some(match chosen_keyframe {
                        Some(current) => current.max(rec.pts_us),
                        None => rec.pts_us,
                    });
                }
            }
        }

        let start_pts_us = match chosen_keyframe.or(earliest_keyframe) {
            Some(pts) => pts,
            None => match self.records.front() {
                Some(rec) => rec.pts_us.min(cutoff),
                None => cutoff,
            },
        };

        let mut samples = Vec::new();
        let mut first_video_pts: Option<i64> = None;
        let mut last_video_pts: Option<i64> = None;
        for rec in &self.records {
            if rec.pts_us < start_pts_us {
                continue;
            }
            if rec.track == TrackKind::Video {
                if first_video_pts.is_none() {
                    first_video_pts = Some(rec.pts_us);
                }
                last_video_pts = Some(rec.pts_us);
            }
            samples.push(self.materialize(rec));
        }

        let end = last_video_pts.unwrap_or(end_pts_us);
        let duration_ms = match first_video_pts {
            Some(first) => (end - first).max(0) as u64 / 1000,
            None => 0,
        };

        Extraction {
            samples,
            duration_ms,
            start_pts_us,
            end_pts_us: end,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn video(pts_us: i64, keyframe: bool, tag: u8) -> StoredSample {
        StoredSample::video(pts_us, keyframe, vec![tag; 32])
    }

    #[test]
    fn capacity_formula_matches_bitrate_and_headroom() {
        assert_eq!(replay_capacity_bytes(8000, 30), 36_864_000);
        assert_eq!(replay_capacity_bytes(8000, 60), 73_728_000);
        // Tiny requests still reserve a usable floor.
        assert_eq!(replay_capacity_bytes(100, 15), MIN_CAPACITY_BYTES);
        // Very high bitrate requests are clamped to avoid excessive RAM usage.
        assert_eq!(replay_capacity_bytes(100_000, 60), MIN_SANE_CAPACITY_BYTES);
    }

    #[test]
    fn extraction_starts_at_keyframe_before_cutoff() {
        let mut ring = RingBuffer::new(1024 * 1024).unwrap();
        // Keyframes every 2 seconds, frames every 250 ms, total span 10 s.
        for step in 0..=40 {
            let pts_us = step * 250_000;
            let keyframe = step % 8 == 0;
            ring.push(&video(pts_us, keyframe, step as u8));
        }
        assert_eq!(ring.len(), 41);

        let extraction = ring.extract_last(3_000_000);
        // Latest video is at 10.0 s, cutoff 7.0 s, newest keyframe at or before is 6.0 s.
        assert_eq!(extraction.start_pts_us, 6_000_000);
        assert_eq!(extraction.end_pts_us, 10_000_000);
        assert_eq!(extraction.duration_ms, 4_000);
        assert_eq!(extraction.samples.len(), 17);
        assert_eq!(extraction.samples[0].pts_us, 6_000_000);
        assert!(extraction.samples[0].is_keyframe);
        assert_eq!(extraction.samples.last().unwrap().pts_us, 10_000_000);
    }

    #[test]
    fn extraction_falls_back_to_earliest_keyframe_when_buffer_is_short() {
        let mut ring = RingBuffer::new(1024 * 1024).unwrap();
        ring.push(&video(100_000, true, 1));
        ring.push(&video(200_000, false, 2));
        ring.push(&video(300_000, false, 3));
        let extraction = ring.extract_last(30_000_000);
        assert_eq!(extraction.start_pts_us, 100_000);
        assert_eq!(extraction.duration_ms, 200);
        assert_eq!(extraction.samples.len(), 3);
    }

    #[test]
    fn ring_wraps_without_corrupting_newest_samples() {
        let mut ring = RingBuffer::new(1024 * 1024).unwrap();
        let capacity = ring.capacity_bytes();
        let payload_len = 64 * 1024;
        let capacity_records = capacity / (LENGTH_PREFIX_BYTES + payload_len);
        let total = capacity_records * 3 + 7;
        for i in 0..total {
            let mut data = vec![(i % 251) as u8; payload_len];
            data[0] = 0xAA;
            data[payload_len - 1] = 0x55;
            let sample = StoredSample::video(i as i64 * 16_667, i % 5 == 0, data);
            assert!(ring.push(&sample));
            assert!(ring.used_bytes() <= capacity);
        }
        assert_eq!(ring.len(), capacity_records);

        let extraction = ring.extract_last(60_000_000);
        for sample in &extraction.samples {
            assert_eq!(sample.data.len(), payload_len);
            assert_eq!(sample.data[0], 0xAA);
            assert_eq!(sample.data[payload_len - 1], 0x55);
            let tag = (sample.data[1]) as usize;
            let idx = (sample.pts_us / 16_667) as usize;
            assert_eq!(tag, idx % 251);
        }
        let last = extraction.samples.last().unwrap();
        assert_eq!(last.pts_us, (total - 1) as i64 * 16_667);
        // The newest keyframe is retained so replay starts on a sync sample.
        let first_video = extraction
            .samples
            .iter()
            .find(|s| s.track == TrackKind::Video)
            .unwrap();
        assert!(first_video.is_keyframe);
        assert_eq!(first_video.pts_us % (5 * 16_667), 0);
    }

    #[test]
    fn mixes_audio_samples_and_filters_by_start_pts() {
        let mut ring = RingBuffer::new(1024 * 1024).unwrap();
        ring.push(&video(0, false, 1));
        ring.push(&StoredSample::audio(0, 1024, vec![9; 8]));
        ring.push(&video(500_000, false, 2));
        ring.push(&StoredSample::audio(500_000, 1024, vec![9; 8]));
        ring.push(&video(1_000_000, true, 3));
        ring.push(&StoredSample::audio(1_000_000, 1024, vec![9; 8]));
        ring.push(&video(1_500_000, false, 4));

        let extraction = ring.extract_last(800_000);
        // Latest 1.5 s, cutoff 0.7 s, keyframe at 1.0 s is chosen.
        assert_eq!(extraction.start_pts_us, 1_000_000);
        assert_eq!(extraction.samples.len(), 3);
        assert_eq!(extraction.samples[0].track, TrackKind::Video);
        assert_eq!(extraction.samples[0].pts_us, 1_000_000);
        assert!(extraction.samples[0].is_keyframe);
        assert_eq!(extraction.samples[1].track, TrackKind::Audio);
        assert_eq!(extraction.samples[1].aux, 1024);
        assert_eq!(extraction.samples[1].data, vec![9; 8]);
        assert_eq!(extraction.samples[2].track, TrackKind::Video);
        assert_eq!(extraction.samples[2].pts_us, 1_500_000);
        assert_eq!(extraction.duration_ms, 500);
    }

    #[test]
    fn rejects_oversized_or_empty_samples() {
        let mut ring = RingBuffer::new(1024 * 1024).unwrap();
        assert!(!ring.push(&StoredSample::video(0, true, Vec::new())));
        assert!(!ring.push(&StoredSample::video(0, true, vec![0u8; 1024 * 1024 + 16])));
        assert!(ring.is_empty());
        let empty = ring.extract_last(1_000_000);
        assert!(empty.samples.is_empty());
    }
}
