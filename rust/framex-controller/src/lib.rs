//! Adaptive bitrate and thermal guard for FrameX.
//!
//! Queue depth is sampled from the encoder backlog. Pressure is rate limited in
//! time so a single stutter does not move the bitrate, and thermal cuts only
//! fire when the device enters a hot state.

use std::fmt;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ThermalStatus {
    Nominal,
    Fair,
    Serious,
    Critical,
}

impl ThermalStatus {
    pub fn as_str(self) -> &'static str {
        match self {
            ThermalStatus::Nominal => "nominal",
            ThermalStatus::Fair => "fair",
            ThermalStatus::Serious => "serious",
            ThermalStatus::Critical => "critical",
        }
    }

    pub fn parse_lossy(value: &str) -> Self {
        match value.trim().to_ascii_lowercase().as_str() {
            "nominal" | "none" => ThermalStatus::Nominal,
            "fair" | "light" => ThermalStatus::Fair,
            "serious" | "moderate" | "severe" => ThermalStatus::Serious,
            "critical" | "emergency" | "shutdown" => ThermalStatus::Critical,
            _ => ThermalStatus::Nominal,
        }
    }

    pub fn is_warning(self) -> bool {
        matches!(
            self,
            ThermalStatus::Fair | ThermalStatus::Serious | ThermalStatus::Critical
        )
    }

    pub fn is_hot(self) -> bool {
        matches!(self, ThermalStatus::Serious | ThermalStatus::Critical)
    }
}

impl fmt::Display for ThermalStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BitrateChange {
    pub from_kbps: u32,
    pub to_kbps: u32,
    pub reason: &'static str,
}

#[derive(Debug, Clone, Copy)]
pub struct ControllerConfig {
    pub target_kbps: u32,
    pub min_kbps: u32,
    pub queue_high: u32,
    pub queue_low: u32,
    pub high_hold_ms: u64,
    pub low_hold_ms: u64,
    pub step_down_pct: u32,
    pub step_up_pct: u32,
    pub thermal_cut_pct: u32,
    pub thermal_temp_limit_c: f32,
}

impl ControllerConfig {
    pub fn for_target(target_kbps: u32) -> Self {
        let target = target_kbps.max(200);
        Self {
            target_kbps: target,
            min_kbps: (target / 4).max(200),
            queue_high: 3,
            queue_low: 1,
            high_hold_ms: 500,
            low_hold_ms: 2_000,
            step_down_pct: 10,
            step_up_pct: 5,
            thermal_cut_pct: 20,
            thermal_temp_limit_c: 45.0,
        }
    }
}

pub struct AdaptiveController {
    config: ControllerConfig,
    current_kbps: u32,
    queue_depth: u32,
    high_since_ms: Option<u64>,
    low_since_ms: Option<u64>,
    thermal_status: ThermalStatus,
    thermal_temp_c: Option<f32>,
    thermal_cut_active: bool,
    last_change: Option<BitrateChange>,
}

impl AdaptiveController {
    pub fn new(config: ControllerConfig) -> Self {
        let current_kbps = config
            .target_kbps
            .clamp(config.min_kbps, config.target_kbps.max(config.min_kbps));
        Self {
            config,
            current_kbps,
            queue_depth: 0,
            high_since_ms: None,
            low_since_ms: None,
            thermal_status: ThermalStatus::Nominal,
            thermal_temp_c: None,
            thermal_cut_active: false,
            last_change: None,
        }
    }

    pub fn config(&self) -> ControllerConfig {
        self.config
    }

    pub fn current_kbps(&self) -> u32 {
        self.current_kbps
    }

    pub fn target_kbps(&self) -> u32 {
        self.config.target_kbps
    }

    pub fn queue_depth(&self) -> u32 {
        self.queue_depth
    }

    pub fn thermal_status(&self) -> ThermalStatus {
        self.thermal_status
    }

    pub fn thermal_temp_c(&self) -> Option<f32> {
        self.thermal_temp_c
    }

    pub fn last_change(&self) -> Option<&BitrateChange> {
        self.last_change.as_ref()
    }

    fn apply(&mut self, new_kbps: u32, reason: &'static str) -> Option<BitrateChange> {
        let clamped = new_kbps.clamp(self.config.min_kbps, self.config.target_kbps);
        if clamped == self.current_kbps {
            return None;
        }
        let change = BitrateChange {
            from_kbps: self.current_kbps,
            to_kbps: clamped,
            reason,
        };
        self.current_kbps = clamped;
        self.last_change = Some(change.clone());
        Some(change)
    }

    /// Feeds one queue-depth observation. Returns a bitrate change when a
    /// sustained threshold has been reached.
    pub fn on_queue_sample(&mut self, now_ms: u64, depth: u32) -> Option<BitrateChange> {
        self.queue_depth = depth;

        if depth > self.config.queue_high {
            self.low_since_ms = None;
            let since = *self.high_since_ms.get_or_insert(now_ms);
            if now_ms.saturating_sub(since) >= self.config.high_hold_ms {
                let next = self.current_kbps * (100 - self.config.step_down_pct) / 100;
                let change = self.apply(next, "queue_depth_high");
                self.high_since_ms = Some(now_ms);
                return change;
            }
            return None;
        }

        if depth < self.config.queue_low {
            self.high_since_ms = None;
            let since = *self.low_since_ms.get_or_insert(now_ms);
            if now_ms.saturating_sub(since) >= self.config.low_hold_ms
                && !self.thermal_cut_active
                && self.current_kbps < self.config.target_kbps
            {
                let next = (self.current_kbps * (100 + self.config.step_up_pct) / 100)
                    .min(self.config.target_kbps);
                let change = self.apply(next, "queue_depth_low");
                self.low_since_ms = Some(now_ms);
                return change;
            }
            return None;
        }

        self.high_since_ms = None;
        self.low_since_ms = None;
        None
    }

    /// Reports thermal state. Entering a hot state cuts bitrate once by the
    /// configured percentage; repeated reports while hot do not stack.
    pub fn on_thermal(
        &mut self,
        status: ThermalStatus,
        temp_c: Option<f32>,
    ) -> Option<BitrateChange> {
        self.thermal_status = status;
        if let Some(temp) = temp_c {
            self.thermal_temp_c = Some(temp);
        }
        let temp_breach = temp_c
            .map(|temp| temp > self.config.thermal_temp_limit_c)
            .unwrap_or(false);
        let hot = status.is_hot() || temp_breach;
        if hot && !self.thermal_cut_active {
            self.thermal_cut_active = true;
            self.low_since_ms = None;
            let next = self.current_kbps * (100 - self.config.thermal_cut_pct) / 100;
            return self.apply(next, "thermal");
        }
        if !hot && self.thermal_cut_active {
            self.thermal_cut_active = false;
            self.low_since_ms = None;
        }
        None
    }

    pub fn is_thermal_cut_active(&self) -> bool {
        self.thermal_cut_active
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn controller() -> AdaptiveController {
        AdaptiveController::new(ControllerConfig::for_target(8_000))
    }

    #[test]
    fn config_derives_minimum_floor() {
        let cfg = ControllerConfig::for_target(8_000);
        assert_eq!(cfg.target_kbps, 8_000);
        assert_eq!(cfg.min_kbps, 2_000);
        assert_eq!(cfg.high_hold_ms, 500);
        assert_eq!(cfg.low_hold_ms, 2_000);
        let small = ControllerConfig::for_target(200);
        assert_eq!(small.min_kbps, 200);
    }

    #[test]
    fn high_queue_must_hold_before_cutting_ten_percent() {
        let mut ctl = controller();
        assert!(ctl.on_queue_sample(0, 4).is_none());
        assert!(ctl.on_queue_sample(499, 4).is_none());
        let change = ctl.on_queue_sample(500, 4).unwrap();
        assert_eq!(change.from_kbps, 8_000);
        assert_eq!(change.to_kbps, 7_200);
        assert_eq!(change.reason, "queue_depth_high");
        assert_eq!(ctl.current_kbps(), 7_200);

        // Sustained pressure cuts again after another full hold window.
        assert!(ctl.on_queue_sample(750, 5).is_none());
        assert!(ctl.on_queue_sample(999, 5).is_none());
        let second = ctl.on_queue_sample(1_000, 5).unwrap();
        assert_eq!(second.from_kbps, 7_200);
        assert_eq!(second.to_kbps, 6_480);
    }

    #[test]
    fn brief_queue_spike_does_not_change_bitrate() {
        let mut ctl = controller();
        assert!(ctl.on_queue_sample(0, 6).is_none());
        assert!(ctl.on_queue_sample(300, 2).is_none());
        assert!(ctl.on_queue_sample(800, 6).is_none());
        assert!(ctl.on_queue_sample(1_000, 6).is_none());
        assert_eq!(ctl.current_kbps(), 8_000);
        assert!(ctl.last_change().is_none());
    }

    #[test]
    fn low_queue_raises_five_percent_after_two_seconds_and_caps_at_target() {
        let mut ctl = controller();
        // A full target bitrate has nowhere to climb.
        assert!(ctl.on_queue_sample(0, 0).is_none());
        assert!(ctl.on_queue_sample(2_500, 0).is_none());
        assert_eq!(ctl.current_kbps(), 8_000);

        // Pressure lowers the bitrate first.
        assert!(ctl.on_queue_sample(3_000, 5).is_none());
        let down = ctl.on_queue_sample(3_500, 5).unwrap();
        assert_eq!(down.to_kbps, 7_200);

        // Now an empty queue for two full seconds raises it by five percent.
        assert!(ctl.on_queue_sample(4_000, 0).is_none());
        assert!(ctl.on_queue_sample(5_999, 0).is_none());
        let up = ctl.on_queue_sample(6_000, 0).unwrap();
        assert_eq!(up.from_kbps, 7_200);
        assert_eq!(up.to_kbps, 7_560);
        assert_eq!(up.reason, "queue_depth_low");

        // Further idle windows climb by five percent each and cap at target.
        assert!(ctl.on_queue_sample(8_000, 0).unwrap().to_kbps == 7_938);
        let capped = ctl.on_queue_sample(10_000, 0).unwrap();
        assert_eq!(capped.from_kbps, 7_938);
        assert_eq!(capped.to_kbps, 8_000);
        assert!(ctl.on_queue_sample(12_500, 0).is_none());
        assert_eq!(ctl.current_kbps(), 8_000);
    }

    #[test]
    fn bitrate_never_drops_below_floor() {
        let mut ctl = controller();
        let mut now = 0u64;
        let mut changes = 0;
        loop {
            let change = ctl.on_queue_sample(now, 8);
            now += 500;
            if let Some(change) = change {
                changes += 1;
                assert!(change.to_kbps >= 2_000);
                if ctl.current_kbps() == 2_000 {
                    break;
                }
            }
            assert!(now < 1_000_000, "controller never reached the floor");
        }
        assert!(changes >= 7);
        assert_eq!(ctl.current_kbps(), 2_000);
        assert!(ctl.on_queue_sample(now + 10_000, 8).is_none());
        assert_eq!(ctl.current_kbps(), 2_000);
    }

    #[test]
    fn hot_thermal_state_cuts_once_and_blocks_recovery_until_cool() {
        let mut ctl = controller();
        assert!(ctl.on_thermal(ThermalStatus::Fair, Some(42.0)).is_none());
        assert_eq!(ctl.thermal_status(), ThermalStatus::Fair);
        assert_eq!(ctl.thermal_status().as_str(), "fair");
        assert!(ctl.thermal_status().is_warning());
        assert!(!ctl.thermal_status().is_hot());

        let cut = ctl.on_thermal(ThermalStatus::Serious, Some(46.5)).unwrap();
        assert_eq!(cut.from_kbps, 8_000);
        assert_eq!(cut.to_kbps, 6_400);
        assert_eq!(cut.reason, "thermal");
        assert!(ctl.is_thermal_cut_active());

        // Staying hot does not stack additional cuts.
        assert!(ctl.on_thermal(ThermalStatus::Serious, Some(48.0)).is_none());
        assert!(ctl
            .on_thermal(ThermalStatus::Critical, Some(50.0))
            .is_none());
        assert_eq!(ctl.current_kbps(), 6_400);

        // Low queue cannot raise bitrate while the thermal cut is active.
        assert!(ctl.on_queue_sample(0, 0).is_none());
        assert!(ctl.on_queue_sample(3_000, 0).is_none());
        assert_eq!(ctl.current_kbps(), 6_400);

        // Cooling re-enables recovery.
        assert!(ctl.on_thermal(ThermalStatus::Nominal, Some(38.0)).is_none());
        assert!(!ctl.is_thermal_cut_active());
        assert!(ctl.on_queue_sample(3_500, 0).is_none());
        let up = ctl.on_queue_sample(5_500, 0).unwrap();
        assert_eq!(up.to_kbps, 6_720);
    }

    #[test]
    fn temperature_above_limit_cuts_even_when_status_is_nominal() {
        let mut ctl = controller();
        let cut = ctl.on_thermal(ThermalStatus::Nominal, Some(45.5)).unwrap();
        assert_eq!(cut.reason, "thermal");
        assert_eq!(cut.to_kbps, 6_400);
        assert_eq!(ctl.thermal_temp_c(), Some(45.5));
    }

    #[test]
    fn thermal_status_parses_platform_strings() {
        assert_eq!(ThermalStatus::parse_lossy("LIGHT"), ThermalStatus::Fair);
        assert_eq!(
            ThermalStatus::parse_lossy("moderate"),
            ThermalStatus::Serious
        );
        assert_eq!(ThermalStatus::parse_lossy("severe"), ThermalStatus::Serious);
        assert_eq!(
            ThermalStatus::parse_lossy("critical"),
            ThermalStatus::Critical
        );
        assert_eq!(
            ThermalStatus::parse_lossy("unknown"),
            ThermalStatus::Nominal
        );
    }
}
