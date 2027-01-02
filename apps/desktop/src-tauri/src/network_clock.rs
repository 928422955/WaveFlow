use crate::{Control, Duration, Instant, Snapshot};

pub(crate) enum Change {
    Seek(f64),
    Loop(bool),
    Step,
}

impl Change {
    pub(crate) fn from_control(action: &Control) -> Option<Self> {
        match action {
            Control::Seek(position) => Some(Self::Seek(*position)),
            Control::LoopRange(range) => Some(Self::Loop(range.is_some())),
            Control::FrameBack | Control::PreviousSubtitle | Control::NextSubtitle => {
                Some(Self::Step)
            }
            _ => None,
        }
    }
}

#[derive(Default)]
pub(crate) struct NetworkClock {
    position: Option<f64>,
    duration: f64,
    target: Option<(f64, Instant)>,
    looping: bool,
    behind_since: Option<Instant>,
    corrected_at: Option<f64>,
}

impl NetworkClock {
    pub(crate) fn command(&mut self, change: Change, now: Instant) {
        match change {
            Change::Seek(position) => self.target = Some((position.max(0.0), now)),
            Change::Loop(enabled) => self.looping = enabled,
            Change::Step => self.target = None,
        }
        self.position = None;
        self.behind_since = None;
        self.corrected_at = None;
    }

    pub(crate) fn observe(&mut self, snap: &mut Snapshot, now: Instant) -> Option<f64> {
        if !snap.network || self.looping || snap.failed || snap.stale_opening {
            return None;
        }
        if snap.duration > 0.0 {
            self.duration = snap.duration;
        } else {
            snap.duration = self.duration;
        }
        if !snap.loaded || snap.ended {
            if !snap.ended
                && let Some(position) = self.position
            {
                snap.position = position;
            }
            return None;
        }
        if let Some((target, sent)) = self.target {
            let elapsed = now.saturating_duration_since(sent).as_secs_f64();
            let travel = if snap.paused {
                0.0
            } else {
                elapsed * snap.speed
            };
            if snap.seeking
                || snap.buffering
                || !(target - 0.12..=target + travel + 0.12).contains(&snap.position)
            {
                snap.seeking = true;
                return None;
            }
            self.target = None;
        }
        if snap.seeking {
            if let Some(position) = self.position {
                snap.position = position;
            }
            return None;
        }
        let Some(position) = self.position.filter(|last| snap.position < *last) else {
            self.position = Some(snap.position);
            self.behind_since = None;
            if self
                .corrected_at
                .is_some_and(|point| snap.position >= point + 30.0)
            {
                self.corrected_at = None;
            }
            return None;
        };
        let drift = position - snap.position;
        snap.position = position;
        if snap.buffering || drift < 0.5 {
            self.behind_since = None;
            return None;
        }
        snap.buffering = true;
        let since = *self.behind_since.get_or_insert(now);
        if self.corrected_at.is_some() || now.duration_since(since) < Duration::from_millis(350) {
            return None;
        }
        self.corrected_at = Some(position);
        Some(position)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    fn sample(position: f64) -> Snapshot {
        Snapshot {
            network: true,
            loaded: true,
            duration: 120.0,
            speed: 1.0,
            position,
            ..Default::default()
        }
    }

    #[test]
    fn stall_and_transient_old_clock_do_not_rewind_or_seek() {
        let now = Instant::now();
        let mut clock = NetworkClock::default();
        clock.observe(&mut sample(48.0), now);
        for (position, buffering) in [(49.25, true), (0.0, true), (38.0, false)] {
            let mut snap = sample(position);
            snap.buffering = buffering;
            assert_eq!(clock.observe(&mut snap, now), None);
            assert_eq!(snap.position, 49.25);
        }
        let mut recovered = sample(49.5);
        assert_eq!(
            clock.observe(&mut recovered, now + Duration::from_secs(1)),
            None
        );
        assert_eq!(recovered.position, 49.5);
        assert!(!recovered.buffering);
    }

    #[test]
    fn persistent_rewind_requests_one_exact_correction_after_buffering() {
        let start = Instant::now();
        let mut clock = NetworkClock::default();
        clock.observe(&mut sample(62.0), start);
        for (millis, expected) in [(0, None), (120, None), (600, Some(62.0)), (1500, None)] {
            let mut snap = sample(51.0);
            let now = start + Duration::from_millis(millis);
            assert_eq!(clock.observe(&mut snap, now), expected);
            assert!(snap.buffering);
            assert_eq!(snap.position, 62.0);
        }
        let mut recovered = sample(62.03);
        assert_eq!(
            clock.observe(&mut recovered, start + Duration::from_secs(2)),
            None
        );
        assert!(!recovered.buffering);
    }

    #[test]
    fn bouncing_at_same_point_does_not_repeat_correction() {
        let start = Instant::now();
        let mut clock = NetworkClock::default();
        let mut corrections = Vec::new();
        for cycle in 0..10 {
            let now = start + Duration::from_secs(cycle);
            let mut active = sample(62.0 + cycle as f64 * 0.02);
            clock.observe(&mut active, now);
            for delay in [0, 500] {
                let mut stale = sample(51.0);
                let repair = clock.observe(&mut stale, now + Duration::from_millis(delay));
                assert_eq!(stale.position, active.position);
                corrections.extend(repair);
            }
        }
        assert_eq!(corrections, [62.0]);
    }

    #[test]
    fn seek_old_reply_loop_and_frame_controls_do_not_trigger_correction() {
        let now = Instant::now();
        let mut clock = NetworkClock::default();
        clock.observe(&mut sample(100.0), now);
        clock.command(Change::Seek(10.0), now);
        clock.observe(&mut sample(100.0), now);
        let mut target = sample(10.0);
        assert_eq!(clock.observe(&mut target, now), None);
        assert_eq!(target.position, 10.0);
        for action in [
            Control::PreviousSubtitle,
            Control::FrameBack,
            Control::LoopRange(Some([3.0, 14.0])),
        ] {
            clock.observe(&mut sample(13.9), now);
            clock.command(Change::from_control(&action).unwrap(), now);
            let mut earlier = sample(3.0);
            assert_eq!(clock.observe(&mut earlier, now), None);
            assert_eq!(earlier.position, 3.0);
        }
    }
}
