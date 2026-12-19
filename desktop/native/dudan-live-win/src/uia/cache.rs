//! Short-lived per-window observations for bursts of reads. At planner cadence
//! entries expire between reads, so subscribing to each subtree adds work with
//! no reuse. Input and generation changes explicitly invalidate all rows.
use super::*;
use std::sync::atomic::{AtomicU64, Ordering};
use windows::Win32::UI::WindowsAndMessaging::GetWindowThreadProcessId;

#[cfg(test)]
pub(super) static HITS: AtomicU64 = AtomicU64::new(0);

const SLOTS: usize = 3;
const MAX_AGE: Duration = Duration::from_millis(150);
pub(super) const IDLE: Duration = Duration::from_millis(500);
static REVISION: AtomicU64 = AtomicU64::new(0);

pub fn invalidate() {
    REVISION.fetch_add(1, Ordering::Release);
}

#[derive(PartialEq)]
struct Key {
    hwnd: HWND,
    thread: u32,
    pid: u32,
    viewport: RectDto,
    layer: u8,
}

struct Entry {
    key: Key,
    revision: u64,
    observed: Instant,
    rows: Option<Vec<UiElementDto>>,
}

impl Entry {
    fn current(&self, revision: u64) -> Option<&Vec<UiElementDto>> {
        self.rows
            .as_ref()
            .filter(|_| self.revision == revision && self.observed.elapsed() < MAX_AGE)
    }
}

#[derive(Default)]
pub(super) struct Cache([Option<Entry>; SLOTS]);

impl Cache {
    pub fn expire(&mut self) {
        for entry in &mut self.0 {
            if entry.as_ref().is_some_and(|e| e.observed.elapsed() >= IDLE) {
                *entry = None;
            }
        }
    }

    pub unsafe fn read(
        &mut self,
        auto: &Automation,
        hwnd: HWND,
        scope: Scope,
        deadline: Instant,
        progress: &ScanProgress,
    ) -> windows::core::Result<(Vec<UiElementDto>, bool)> {
        let mut pid = 0;
        let thread = GetWindowThreadProcessId(hwnd, Some(&mut pid));
        let key = Key {
            hwnd,
            thread,
            pid,
            viewport: scope.viewport,
            layer: scope.layer,
        };
        let slot = self
            .0
            .iter()
            .position(|e| e.as_ref().is_some_and(|e| e.key == key))
            .or_else(|| self.0.iter().position(Option::is_none))
            .unwrap_or_else(|| {
                self.0
                    .iter()
                    .enumerate()
                    .min_by_key(|(_, e)| e.as_ref().map(|e| e.observed))
                    .unwrap()
                    .0
            });
        if self.0[slot].as_ref().is_none_or(|e| e.key != key) {
            self.0[slot] = Some(Entry {
                key,
                revision: 0,
                observed: Instant::now(),
                rows: None,
            });
        }
        let entry = self.0[slot].as_mut().unwrap();
        let revision = REVISION.load(Ordering::Acquire);
        if let Some(rows) = entry.current(revision) {
            #[cfg(test)]
            HITS.fetch_add(1, Ordering::Relaxed);
            return Ok((rows.clone(), false));
        }
        entry.rows = None;
        entry.observed = Instant::now();
        let table = tree::batch(auto, hwnd, scope, deadline, progress)?;
        let partial = table.truncated;
        let rows = table.finish();
        if !partial && revision == REVISION.load(Ordering::Acquire) {
            entry.revision = revision;
            entry.rows = Some(rows.clone());
        }
        Ok((rows, partial))
    }
}

// Do not queue more work for a stalled provider while its previous call
// unwinds. Other HWNDs and fresh point validation remain available.
#[derive(Default)]
pub(super) struct Backoff(std::collections::VecDeque<(usize, Instant)>);

impl Backoff {
    pub fn blocked(&mut self, hwnd: usize, now: Instant) -> bool {
        self.0.retain(|(_, until)| *until > now);
        self.0.iter().any(|(target, _)| *target == hwnd)
    }

    pub fn record(&mut self, hwnd: usize, now: Instant) {
        if self.0.len() >= 16 {
            self.0.pop_front();
        }
        self.0.push_back((hwnd, now + Duration::from_millis(350)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_stalled_provider_does_not_block_another_and_can_recover() {
        let mut backoff = Backoff::default();
        let now = Instant::now();
        backoff.record(4, now);
        assert!(backoff.blocked(4, now));
        assert!(!backoff.blocked(7, now));
        assert!(!backoff.blocked(4, now + Duration::from_millis(351)));
    }

    #[test]
    fn changed_or_expired_window_cannot_reuse_rows() {
        let mut entry = Entry {
            key: Key {
                hwnd: HWND::default(),
                thread: 1,
                pid: 7,
                viewport: RectDto::default(),
                layer: 0,
            },
            revision: 3,
            observed: Instant::now(),
            rows: Some(Vec::new()),
        };
        assert!(entry.current(3).is_some());
        assert!(entry.current(4).is_none());
        entry.observed -= MAX_AGE;
        assert!(entry.current(3).is_none());
        entry.observed -= IDLE;
        let mut cache = Cache([None, Some(entry), None]);
        cache.expire();
        assert!(cache.0[1].is_none());
    }
}
