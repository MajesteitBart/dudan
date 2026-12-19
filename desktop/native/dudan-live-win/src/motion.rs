//! Mouse takeover uses only external displacement. Agent motion updates the reference
//! position without adding distance. Gesture detection does not depend on debug logging.
use serde::Serialize;
use serde_json::{json, Value};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use windows::Win32::UI::WindowsAndMessaging::*;

const LEG_PX: i32 = 36;
const WINDOW_MS: u32 = 650;

#[derive(Default)]
struct Axis {
    pending: i32,
    direction: i32,
    starts: [Option<u32>; 3],
    pending_since: u32,
    last_move: u32,
}

impl Axis {
    fn step(&mut self, delta: i32, now: u32) -> u8 {
        // Drifting farther along a completed stroke cannot extend its lifetime.
        if self.starts[0].is_some_and(|start| now.wrapping_sub(start) > WINDOW_MS) {
            self.starts = [None; 3];
            self.direction = 0;
        }
        // A stray nudge must not backdate the next stroke or offset its distance.
        if delta != 0 {
            if now.wrapping_sub(self.last_move) > WINDOW_MS / 3
                || now.wrapping_sub(self.pending_since) > WINDOW_MS
                || (self.direction == 0 && self.pending.signum() != delta.signum())
            {
                self.pending = 0;
            }
            self.last_move = now;
        }
        if self.pending == 0 && delta != 0 {
            self.pending_since = now;
        }
        self.pending = self.pending.saturating_add(delta);
        // Keep the most recent extreme as the origin of the return leg.
        if self.pending.signum() == self.direction {
            self.pending = 0;
        } else if self.pending.unsigned_abs() >= LEG_PX as u32 {
            self.direction = self.pending.signum();
            self.starts.rotate_right(1);
            self.starts[0] = Some(self.pending_since);
            self.pending = 0;
        }
        self.starts
            .iter()
            .flatten()
            .filter(|&&start| now.wrapping_sub(start) <= WINDOW_MS)
            .count() as u8
    }
}

#[derive(Default)]
pub struct Motion {
    previous: Option<(i32, i32)>,
    generation: Option<u64>,
    axes: [Axis; 2],
}

#[derive(Serialize, Debug)]
pub struct Sample {
    ts_ms: u64,
    kind: &'static str,
    source: &'static str,
    generation: Option<u64>,
    x: i32,
    y: i32,
    dx: i32,
    dy: i32,
    wheel: i16,
    count: u32,
    legs: u8,
}

impl Sample {
    pub fn interrupts(&self) -> bool {
        self.generation.is_some() && (self.kind != "move" || self.legs >= 3)
    }
}

impl Motion {
    pub fn seed(&mut self) {
        if self.previous.is_none() {
            self.previous = crate::input::checked_cursor().ok();
        }
    }

    pub fn observe(
        &mut self,
        generation: Option<u64>,
        own: bool,
        msg: u32,
        ms: &MSLLHOOKSTRUCT,
        ts_ms: u64,
    ) -> Option<Sample> {
        if self.generation != generation {
            self.axes = Default::default();
            self.generation = generation;
        }
        let (x, y) = (ms.pt.x, ms.pt.y);
        let previous = self.previous.replace((x, y));
        if own {
            return None;
        }
        let (px, py) = previous.unwrap_or((x, y));
        let (dx, dy) = (x.saturating_sub(px), y.saturating_sub(py));
        let kind = match msg {
            WM_MOUSEMOVE => "move",
            WM_LBUTTONDOWN => "left_down",
            WM_LBUTTONUP => "left_up",
            WM_RBUTTONDOWN => "right_down",
            WM_RBUTTONUP => "right_up",
            WM_MBUTTONDOWN => "middle_down",
            WM_MBUTTONUP => "middle_up",
            WM_XBUTTONDOWN => "side_down",
            WM_XBUTTONUP => "side_up",
            WM_MOUSEWHEEL => "wheel",
            WM_MOUSEHWHEEL => "horizontal_wheel",
            _ => "other",
        };
        let legs = if msg == WM_MOUSEMOVE && generation.is_some() {
            self.axes[0]
                .step(dx, ms.time)
                .max(self.axes[1].step(dy, ms.time))
        } else {
            0
        };
        Some(Sample {
            ts_ms,
            kind,
            source: if ms.flags & LLMHF_INJECTED != 0 {
                "other_injected"
            } else {
                "unmarked"
            },
            generation,
            x,
            y,
            dx,
            dy,
            legs,
            count: 1,
            wheel: if matches!(msg, WM_MOUSEWHEEL | WM_MOUSEHWHEEL) {
                (ms.mouseData >> 16) as i16
            } else {
                0
            },
        })
    }
}

// Pulled from the command thread. No per-move IPC and no waiting in either hook.
#[derive(Default)]
pub struct Activity {
    until: AtomicU64,
    batch: Mutex<Batch>,
}
#[derive(Default)]
struct Batch {
    session: u64,
    keys: u32,
    samples: Vec<Sample>,
    dropped: u32,
}

impl Activity {
    pub fn enabled(&self, now: u64) -> bool {
        now < self.until.load(Ordering::Relaxed)
    }

    pub fn key_down(&self, now: u64) {
        if self.enabled(now) {
            if let Ok(mut batch) = self.batch.try_lock() {
                batch.keys += 1;
            }
        }
    }

    pub fn record(&self, mut sample: Sample) {
        if !self.enabled(sample.ts_ms) {
            return;
        }
        let Ok(mut batch) = self.batch.try_lock() else {
            return;
        };
        if let Some(last) = batch.samples.last_mut() {
            if sample.kind == "move"
                && last.kind == "move"
                && last.generation == sample.generation
                && last.source == sample.source
                && last.legs == sample.legs
                && last.ts_ms / 40 == sample.ts_ms / 40
            {
                sample.dx = sample.dx.saturating_add(last.dx);
                sample.dy = sample.dy.saturating_add(last.dy);
                sample.count += last.count;
                *last = sample;
                return;
            }
        }
        if batch.samples.len() < 64 {
            batch.samples.push(sample);
        } else {
            batch.dropped += 1;
        }
    }

    pub fn take(&self, session: u64, now: u64) -> Value {
        let mut batch = self.batch.lock().unwrap();
        let same = batch.session == session && self.enabled(now);
        let old = std::mem::replace(
            &mut *batch,
            Batch {
                session,
                ..Default::default()
            },
        );
        self.until.store(now + 600, Ordering::Relaxed);
        drop(batch);
        if !same || (old.keys == 0 && old.samples.is_empty()) {
            return Value::Null;
        }
        json!({"samples":old.samples,"keyDownCount":old.keys,"dropped":old.dropped,
               "legPx":LEG_PX,"requiredLegs":3,"windowMs":WINDOW_MS})
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use windows::Win32::Foundation::POINT;

    fn point(x: i32, y: i32, time: u32) -> MSLLHOOKSTRUCT {
        MSLLHOOKSTRUCT {
            pt: POINT { x, y },
            time,
            ..Default::default()
        }
    }

    fn movement(m: &mut Motion, gen: u64, x: i32, y: i32, t: u32) -> Sample {
        m.observe(Some(gen), false, WM_MOUSEMOVE, &point(x, y, t), t as u64)
            .unwrap()
    }

    #[test]
    fn bumps_long_sweeps_and_single_reversals_do_not_interrupt() {
        let mut m = Motion::default();
        for (i, x) in [0, 0, 1, -2, 2, 0, 5, 11, 45, 300, 1200, 1199, 1100, 0, -200]
            .into_iter()
            .enumerate()
        {
            assert!(!movement(&mut m, 1, x, 0, i as u32 * 15).interrupts());
        }
    }

    #[test]
    fn a_fresh_shake_after_a_nudge_or_old_sweep_stops_on_the_third_stroke() {
        for (setup, first, sign) in [
            (vec![(3, 1000)], 1450, 1),
            (vec![(25, 1000)], 1040, -1),
            (vec![(50, 1000), (2, 1500)], 1800, 1),
        ] {
            let mut axis = Axis::default();
            for (dx, t) in setup {
                assert!(axis.step(dx, t) < 3);
            }
            assert_eq!(axis.step(12 * sign, first), 0);
            assert_eq!(axis.step(33 * sign, first + 80), 1);
            assert_eq!(axis.step(-45 * sign, first + 160), 2);
            assert_eq!(axis.step(45 * sign, first + 250), 3);
        }
    }

    #[test]
    fn deliberate_shake_works_across_axes_and_small_deltas() {
        for vertical in [true, false] {
            let mut m = Motion::default();
            for (i, pos) in [0, 12, 24, 36, 24, 12, 0, 12, 24, 36]
                .into_iter()
                .enumerate()
            {
                let (x, y) = if vertical { (0, pos) } else { (-pos, 0) };
                assert_eq!(
                    movement(&mut m, 1, x, y, i as u32 * 60).interrupts(),
                    i == 9
                );
            }
        }
    }

    #[test]
    fn slow_motion_old_actions_and_agent_warps_do_not_complete_a_shake() {
        let mut m = Motion::default();
        for (gen, x, t) in [
            (1, 0, 0),
            (1, 60, 10),
            (1, 0, 90),
            (1, 50, 710),
            (2, 0, 720),
            (2, 50, 800),
        ] {
            assert!(!movement(&mut m, gen, x, 0, t).interrupts());
        }
        assert!(m
            .observe(Some(2), true, WM_MOUSEMOVE, &point(-900, 0, 810), 810)
            .is_none());
        let next = movement(&mut m, 2, -899, 0, 820);
        assert_eq!(next.dx, 1);
        assert!(!next.interrupts());
        assert!(movement(&mut m, 2, -940, 0, 900).interrupts());
    }

    #[test]
    fn buttons_and_wheels_are_immediate_and_idle_events_never_interrupt() {
        for msg in [
            WM_LBUTTONDOWN,
            WM_RBUTTONUP,
            WM_XBUTTONDOWN,
            WM_MOUSEHWHEEL,
            WM_MOUSEWHEEL,
        ] {
            let mut m = Motion::default();
            let mut event = point(0, 0, 0);
            event.mouseData = (-120i16 as u32) << 16;
            assert!(!m.observe(None, false, msg, &event, 1).unwrap().interrupts());
            let sample = m.observe(Some(1), false, msg, &event, 2).unwrap();
            assert!(sample.interrupts());
            if msg == WM_MOUSEWHEEL {
                assert_eq!(sample.wheel, -120);
            }
        }
    }

    #[test]
    fn debugging_batches_moves_counts_keys_and_discards_stale_intervals() {
        let a = Activity::default();
        let mut m = Motion::default();
        a.key_down(10);
        assert_eq!(a.take(1, 20), Value::Null);
        a.key_down(25);
        for x in 0..6 {
            a.record(movement(&mut m, 1, x, 0, 26 + x as u32));
        }
        let data = a.take(1, 50);
        assert_eq!(data["keyDownCount"], 1);
        assert_eq!(data["samples"][0]["count"], 6);
        assert_eq!(data["samples"][0]["dx"], 5);
        a.key_down(60);
        assert_eq!(a.take(2, 70), Value::Null);
        a.key_down(100);
        assert_eq!(a.take(2, 800), Value::Null);
    }
}
