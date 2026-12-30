//! Variable frame rate pacing.
//!
//! Auto mode never drops a frame: encoder timestamps flow straight through.
//! Fixed modes are hints that skip frames whose timestamp lands inside the
//! previous frame's interval. Keyframes are never dropped because later
//! inter-coded frames depend on them.

use crate::config::FpsMode;
use std::collections::VecDeque;

const FPS_WINDOW_US: i64 = 1_000_000;

/// Pure decision helper used by the pacer and by tests.
pub fn should_drop_frame(
    mode: FpsMode,
    pts_us: i64,
    last_kept_pts_us: Option<i64>,
    is_keyframe: bool,
) -> bool {
    match mode {
        FpsMode::Auto => false,
        FpsMode::Fixed(fps) => {
            if is_keyframe {
                return false;
            }
            match last_kept_pts_us {
                Some(last) => {
                    let interval = (1_000_000i64 / fps.max(1) as i64).max(1);
                    pts_us - last < interval
                }
                None => false,
            }
        }
    }
}

fn prune_window(window: &mut VecDeque<i64>, latest: i64) {
    let floor = latest - FPS_WINDOW_US;
    while let Some(front) = window.front().copied() {
        if front < floor && window.len() > 2 {
            window.pop_front();
        } else {
            break;
        }
    }
}

fn window_fps(window: &VecDeque<i64>) -> f32 {
    if window.len() < 2 {
        return 0.0;
    }
    let first = *window.front().unwrap_or(&0);
    let last = *window.back().unwrap_or(&0);
    let span = last - first;
    if span <= 0 {
        return 0.0;
    }
    (window.len() - 1) as f32 * 1_000_000.0 / span as f32
}

pub struct FramePacing {
    mode: FpsMode,
    last_kept_pts_us: Option<i64>,
    frames_encoded: u64,
    frames_dropped: u64,
    seen_window: VecDeque<i64>,
    kept_window: VecDeque<i64>,
}

impl FramePacing {
    pub fn new(mode: FpsMode) -> Self {
        Self {
            mode,
            last_kept_pts_us: None,
            frames_encoded: 0,
            frames_dropped: 0,
            seen_window: VecDeque::with_capacity(256),
            kept_window: VecDeque::with_capacity(256),
        }
    }

    pub fn mode(&self) -> FpsMode {
        self.mode
    }

    pub fn frames_encoded(&self) -> u64 {
        self.frames_encoded
    }

    pub fn frames_dropped(&self) -> u64 {
        self.frames_dropped
    }

    pub fn recorded_fps(&self) -> f32 {
        window_fps(&self.kept_window)
    }

    pub fn game_fps_estimated(&self) -> f32 {
        window_fps(&self.seen_window)
    }

    pub fn game_fps_rounded(&self) -> u32 {
        self.game_fps_estimated().round().max(0.0) as u32
    }

    /// Observes one encoded frame timestamp and returns true when it should be
    /// skipped instead of written to the container.
    pub fn should_drop(&mut self, pts_us: i64, is_keyframe: bool) -> bool {
        if let Some(last) = self.seen_window.back().copied() {
            if pts_us < last {
                // Encoder restarted or timestamps jumped back: start a new window.
                self.seen_window.clear();
            }
        }
        self.seen_window.push_back(pts_us);
        prune_window(&mut self.seen_window, pts_us);

        // A large backwards jump also invalidates the pacing anchor.
        if let Some(last) = self.last_kept_pts_us {
            if pts_us < last - 1_000_000 {
                self.last_kept_pts_us = None;
            }
        }

        let drop = should_drop_frame(self.mode, pts_us, self.last_kept_pts_us, is_keyframe);
        if drop {
            self.frames_dropped += 1;
            return true;
        }

        self.frames_encoded += 1;
        self.last_kept_pts_us = Some(pts_us);
        self.kept_window.push_back(pts_us);
        prune_window(&mut self.kept_window, pts_us);
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn generate_pts(fps: i64, count: usize) -> Vec<i64> {
        (0..count)
            .map(|i| (i as i64 * 1_000_000 + fps / 2) / fps)
            .collect()
    }

    #[test]
    fn auto_mode_never_drops_any_frame() {
        let mut pacer = FramePacing::new(FpsMode::Auto);
        let pts = generate_pts(120, 242);
        let mut kept = 0;
        for &t in &pts {
            if !pacer.should_drop(t, false) {
                kept += 1;
            }
        }
        assert_eq!(kept, pts.len());
        assert_eq!(pacer.frames_dropped(), 0);
        assert_eq!(pacer.frames_encoded(), pts.len() as u64);
        assert!((pacer.recorded_fps() - 120.0).abs() < 0.5);
        assert!((pacer.game_fps_estimated() - 120.0).abs() < 0.5);
        assert_eq!(pacer.game_fps_rounded(), 120);
    }

    #[test]
    fn fixed_60_from_120fps_input_writes_about_sixty_frames() {
        let mut pacer = FramePacing::new(FpsMode::Fixed(60));
        let pts = generate_pts(120, 242);
        let mut kept = Vec::new();
        for &t in &pts {
            if !pacer.should_drop(t, false) {
                kept.push(t);
            }
        }
        // 242 input frames = 2.008 s at 120 fps, so roughly 120 kept frames.
        assert!((119..=122).contains(&kept.len()), "kept {}", kept.len());
        assert!((pacer.recorded_fps() - 60.0).abs() < 1.5);
        assert!((pacer.game_fps_estimated() - 120.0).abs() < 1.0);
        assert!(pacer.frames_dropped() > 100);
        // Kept timestamps preserve the exact original presentation times.
        assert_eq!(kept[0], 0);
        for pair in kept.windows(2) {
            assert!(pair[1] - pair[0] >= 1_000_000 / 60);
            assert!(pts.contains(&pair[0]));
        }
    }

    #[test]
    fn fixed_90_keeps_90fps_stream_untouched() {
        let mut pacer = FramePacing::new(FpsMode::Fixed(90));
        let pts = generate_pts(90, 91);
        let mut kept = 0;
        for &t in &pts {
            if !pacer.should_drop(t, false) {
                kept += 1;
            }
        }
        assert_eq!(kept, pts.len());
        assert_eq!(pacer.frames_dropped(), 0);
        assert!((pacer.recorded_fps() - 90.0).abs() < 0.75);
    }

    #[test]
    fn fixed_120_games_running_at_90_keep_every_frame() {
        let mut pacer = FramePacing::new(FpsMode::Fixed(120));
        let pts = generate_pts(90, 100);
        for &t in &pts {
            assert!(!pacer.should_drop(t, false));
        }
        assert_eq!(pacer.frames_dropped(), 0);
        assert!((pacer.recorded_fps() - 90.0).abs() < 0.75);
    }

    #[test]
    fn keyframes_are_never_dropped_even_inside_the_interval() {
        assert!(!should_drop_frame(FpsMode::Fixed(60), 5_000, Some(0), true));
        assert!(should_drop_frame(FpsMode::Fixed(60), 5_000, Some(0), false));
        assert!(!should_drop_frame(
            FpsMode::Fixed(60),
            16_666,
            Some(0),
            false
        ));
        assert!(!should_drop_frame(FpsMode::Auto, 1_000, Some(0), false));
        assert!(!should_drop_frame(FpsMode::Fixed(60), 1_000, None, false));

        let mut pacer = FramePacing::new(FpsMode::Fixed(60));
        assert!(!pacer.should_drop(0, true));
        assert!(!pacer.should_drop(1_000, true));
        assert_eq!(pacer.frames_dropped(), 0);
        // Non-keyframes inside the interval after the newest keyframe are
        // skipped; the first frame outside it is kept.
        assert!(pacer.should_drop(2_000, false));
        assert!(pacer.should_drop(16_000, false));
        assert!(!pacer.should_drop(17_666, false));
        assert!(!pacer.should_drop(20_000, true));
    }

    #[test]
    fn fps_windows_decay_after_a_stall_and_recover() {
        let mut pacer = FramePacing::new(FpsMode::Auto);
        for t in generate_pts(60, 61) {
            pacer.should_drop(t, false);
        }
        assert!((pacer.recorded_fps() - 60.0).abs() < 0.5);
        assert!((pacer.game_fps_estimated() - 60.0).abs() < 0.5);

        // A multi-second stall leaves only two timestamps, so fps collapses.
        pacer.should_drop(7_000_000, false);
        assert!(pacer.game_fps_estimated() < 1.0);
        assert!(pacer.recorded_fps() < 1.0);

        // A fresh one-second window restores the estimate.
        for i in 1..=60 {
            pacer.should_drop(7_000_000 + i * 16_667, false);
        }
        assert!((pacer.game_fps_estimated() - 60.0).abs() < 0.75);
        assert!((pacer.recorded_fps() - 60.0).abs() < 0.75);
        assert_eq!(pacer.game_fps_rounded(), 60);
    }
}
