//! A hung cross-process call cannot safely be interrupted. Retire its mailbox
//! and never resubmit the request. A read can miss its deadline without
//! revoking the instruction. Window mutations require immediate revocation.
use crate::{hooks::EventEmitter, input::InputGuard, target, uia};
use serde_json::json;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const GRACE: Duration = Duration::from_secs(2);
const MAX_RETIRED: usize = 3;

// Race the deadline against entry into a consequential Windows call.
// If the deadline wins, the retired worker cannot enter the call later.
#[derive(Default)]
pub struct WindowCall(AtomicU8);

impl WindowCall {
    const ENTERED: u8 = 1;
    const EXPIRED: u8 = 2;

    pub fn enter(&self) -> Result<(), String> {
        self.0
            .compare_exchange(0, Self::ENTERED, Ordering::AcqRel, Ordering::Acquire)
            .map(|_| ())
            .map_err(|_| "window operation expired".into())
    }

    pub fn detached(&self) {
        let _ = self
            .0
            .compare_exchange(Self::ENTERED, 0, Ordering::AcqRel, Ordering::Acquire);
    }

    fn expire(&self) -> bool {
        self.0.swap(Self::EXPIRED, Ordering::AcqRel) == Self::ENTERED
    }
}

#[derive(Clone, Copy)]
pub enum Work<'a> {
    Inspect,
    Focus(&'a WindowCall),
    Arrange,
    Launch(&'a WindowCall),
}

impl Work<'_> {
    fn budget(self) -> Duration {
        match self {
            Self::Inspect => Duration::from_millis(200),
            Self::Focus(_) | Self::Arrange => Duration::from_millis(1_500),
            Self::Launch(_) => Duration::from_secs(10),
        }
    }
}

struct Retired {
    epoch: u64,
    since: Instant,
    handle: JoinHandle<()>,
}

struct Slot<J> {
    epoch: u64,
    active: Option<(mpsc::SyncSender<J>, JoinHandle<()>)>,
    retired: Vec<Retired>,
}

pub struct Watchdog<J> {
    name: &'static str,
    guard: Arc<InputGuard>,
    emit: EventEmitter,
    worker: Arc<dyn Fn(mpsc::Receiver<J>) + Send + Sync>,
    slot: Arc<Mutex<Slot<J>>>,
}

impl<J: Send + 'static> Watchdog<J> {
    pub fn new(
        name: &'static str,
        guard: Arc<InputGuard>,
        emit: EventEmitter,
        worker: impl Fn(mpsc::Receiver<J>) + Send + Sync + 'static,
    ) -> Self {
        Self {
            name,
            guard,
            emit,
            worker: Arc::new(worker),
            slot: Arc::new(Mutex::new(Slot {
                epoch: 0,
                active: None,
                retired: Vec::new(),
            })),
        }
    }

    pub fn request<T>(
        &self,
        gen: u64,
        work: Work<'_>,
        make: impl FnOnce(Instant, mpsc::Sender<Result<T, String>>) -> J,
    ) -> Result<T, String> {
        self.request_with_budget(gen, work, work.budget(), make)
    }

    fn request_with_budget<T>(
        &self,
        gen: u64,
        work: Work<'_>,
        timeout: Duration,
        make: impl FnOnce(Instant, mpsc::Sender<Result<T, String>>) -> J,
    ) -> Result<T, String> {
        let deadline = Instant::now() + timeout;
        let (reply, result) = mpsc::channel();
        let epoch = {
            let mut slot = self.slot.lock().unwrap();
            self.guard.check_action_allowed(Some(gen))?;
            if slot.active.is_none() {
                slot.retired.retain(|old| !old.handle.is_finished());
                if slot.retired.len() >= MAX_RETIRED {
                    if matches!(work, Work::Inspect) {
                        return Err(target::STALE.into());
                    }
                    return Err("worker recovery pending".into());
                }
                let (tx, rx) = mpsc::sync_channel(1);
                let run = self.worker.clone();
                let handle = thread::Builder::new()
                    .name(format!("dudan-{}", self.name))
                    .spawn(move || run(rx))
                    .map_err(|_| "worker unavailable")?;
                slot.active = Some((tx, handle));
            }
            let tx = &slot.active.as_ref().unwrap().0;
            match tx.try_send(make(deadline, reply)) {
                Ok(()) => {}
                Err(mpsc::TrySendError::Full(_)) if matches!(work, Work::Inspect) => {
                    return Err(target::STALE.into())
                }
                Err(mpsc::TrySendError::Full(_)) => return Err("worker busy".into()),
                Err(mpsc::TrySendError::Disconnected(_)) => {
                    return Err(self.retire(&mut slot, gen, work, "disconnected"));
                }
            }
            slot.epoch
        };
        let received = result.recv_timeout(deadline.saturating_duration_since(Instant::now()));
        let mut slot = self.slot.lock().unwrap();
        if slot.epoch != epoch {
            if matches!(work, Work::Inspect) {
                return Err(target::STALE.into());
            }
            return Err("worker replaced".into());
        }
        match received {
            Ok(value) => value,
            Err(mpsc::RecvTimeoutError::Timeout) => {
                Err(self.retire(&mut slot, gen, work, "timeout"))
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                Err(self.retire(&mut slot, gen, work, "disconnected"))
            }
        }
    }

    fn retire(&self, slot: &mut Slot<J>, gen: u64, work: Work<'_>, reason: &str) -> String {
        let slow_read = matches!(work, Work::Inspect) && reason == "timeout";
        let attached = matches!(work, Work::Focus(call) if call.expire());
        let launched = matches!(work, Work::Launch(call) if call.expire());
        if !slow_read {
            self.guard.cancel_for_generation(Some(gen));
            target::invalidate_through(gen);
            uia::invalidate();
        }
        slot.epoch += 1;
        if let Some((_, handle)) = slot.active.take().filter(|_| reason == "timeout") {
            slot.retired.push(Retired {
                epoch: slot.epoch,
                since: Instant::now(),
                handle,
            });
        }
        // A provider can remain inside Windows forever. Bound abandoned
        // threads and ask the supervising client to recycle this process.
        slot.retired.retain(|old| !old.handle.is_finished());
        let recycle = attached || (!slow_read && slot.retired.len() >= MAX_RETIRED);
        (self.emit)(json!({
            "event": "worker_restart", "worker": self.name, "reason": reason,
            "gen": gen, "epoch": slot.epoch, "recycle": recycle, "revoked": !slow_read,
            "attached": attached
        }));
        if slow_read {
            self.watch_inspector(gen, slot.epoch);
            return target::STALE.into();
        }
        if launched {
            return "launch_uncertain".into();
        }
        format!("{} worker {reason}", self.name)
    }

    // Missing a frame budget is common while a provider warms up. Drop its
    // apartment now, but revoke only if that specific thread remains hung.
    fn watch_inspector(&self, gen: u64, epoch: u64) {
        let slot = self.slot.clone();
        let guard = self.guard.clone();
        let emit = self.emit.clone();
        let _ = thread::Builder::new()
            .name("dudan-target-grace".into())
            .spawn(move || {
                thread::sleep(GRACE);
                let mut slot = slot.lock().unwrap();
                slot.retired.retain(|old| !old.handle.is_finished());
                if !slot.retired.iter().any(|old| old.epoch == epoch) {
                    return;
                }
                guard.cancel_for_generation(Some(gen));
                target::invalidate_through(gen);
                uia::invalidate();
                let recycle = slot
                    .retired
                    .iter()
                    .filter(|old| old.since.elapsed() >= GRACE)
                    .count()
                    >= MAX_RETIRED;
                emit(json!({
                    "event": "worker_restart", "worker": "target", "reason": "wedged",
                    "gen": gen, "epoch": epoch, "recycle": recycle, "revoked": true
                }));
            });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::Ordering;

    type Job = Box<dyn FnOnce() + Send>;

    fn fixture() -> (
        Arc<InputGuard>,
        Watchdog<Job>,
        mpsc::Receiver<serde_json::Value>,
    ) {
        let guard = Arc::new(InputGuard::new());
        guard.hooks_ready.store(true, Ordering::Release);
        guard.begin_acting_for_generation(true, Some(4)).unwrap();
        let (events, rx) = mpsc::channel();
        let worker = Watchdog::new(
            "test",
            guard.clone(),
            Arc::new(move |event| {
                let _ = events.send(event);
            }),
            |jobs: mpsc::Receiver<Job>| {
                for job in jobs {
                    job();
                }
            },
        );
        (guard, worker, rx)
    }

    #[test]
    fn a_slow_inspector_drops_only_the_observation_and_a_fresh_one_can_finish() {
        let (guard, worker, events) = fixture();
        let result = worker.request(4, Work::Inspect, |_, reply| {
            Box::new(move || {
                thread::sleep(Duration::from_millis(350));
                let _ = reply.send(Ok(1));
            })
        });
        assert_eq!(result.unwrap_err(), target::STALE);
        assert_eq!(events.try_recv().unwrap()["revoked"], false);
        assert_eq!(
            worker.request(4, Work::Inspect, |_, reply| Box::new(move || {
                let _ = reply.send(Ok(2));
            })),
            Ok(2)
        );
        assert!(events
            .recv_timeout(GRACE + Duration::from_millis(100))
            .is_err());
        assert!(guard.check_action_allowed(Some(4)).is_ok());
    }

    #[test]
    fn a_wedged_inspector_revokes_only_after_grace() {
        let (guard, worker, events) = fixture();
        let (open, gate) = mpsc::channel();
        let result = worker.request(4, Work::Inspect, |_, reply| {
            Box::new(move || {
                let _ = gate.recv();
                let _ = reply.send(Ok(1));
            })
        });
        let start = Instant::now();
        assert_eq!(result.unwrap_err(), target::STALE);
        assert!(guard.check_action_allowed(Some(4)).is_ok());
        assert_eq!(events.try_recv().unwrap()["revoked"], false);
        let wedged = events.recv_timeout(GRACE + Duration::from_secs(2)).unwrap();
        assert!(start.elapsed() >= Duration::from_millis(1_950));
        assert_eq!(wedged["revoked"], true);
        assert!(guard.is_aborted());
        open.send(()).unwrap();
    }

    #[test]
    fn a_cold_launch_can_outlast_the_focus_budget() {
        let (_, worker, _) = fixture();
        let progress = Arc::new(WindowCall::default());
        let started = progress.clone();
        assert_eq!(Work::Launch(&progress).budget(), Duration::from_secs(10));
        assert_eq!(
            worker.request(4, Work::Launch(&progress), |_, reply| Box::new(move || {
                started.enter().unwrap();
                thread::sleep(Work::Arrange.budget() + Duration::from_millis(100));
                let _ = reply.send(Ok(()));
            })),
            Ok(())
        );
    }

    #[test]
    fn timing_out_in_activation_is_uncertain_and_timing_out_while_attached_recycles_immediately() {
        for focus in [false, true] {
            let (guard, worker, events) = fixture();
            let progress = Arc::new(WindowCall::default());
            let started = progress.clone();
            let work = if focus {
                Work::Focus(&progress)
            } else {
                Work::Launch(&progress)
            };
            let (open, gate) = mpsc::channel();
            let result =
                worker.request_with_budget(4, work, Duration::from_millis(200), |_, reply| {
                    Box::new(move || {
                        started.enter().unwrap();
                        let _ = gate.recv();
                        let _ = reply.send(Ok(()));
                    })
                });
            assert!(guard.is_aborted());
            let event = events.try_recv().unwrap();
            assert_eq!(event["recycle"], focus);
            assert_eq!(event["attached"], focus);
            assert_eq!(
                result.unwrap_err(),
                if focus {
                    "test worker timeout"
                } else {
                    "launch_uncertain"
                }
            );
            open.send(()).unwrap();
        }
        let pending = WindowCall::default();
        assert!(!pending.expire());
        assert!(
            pending.enter().is_err(),
            "a timed-out lookup cannot launch later"
        );
        let unattached = WindowCall::default();
        unattached.enter().unwrap();
        unattached.detached();
        assert!(!unattached.expire());
    }

    #[test]
    fn a_stalled_window_cannot_hold_up_the_next_generation_or_resume_its_second_step() {
        let guard = Arc::new(InputGuard::new());
        guard.hooks_ready.store(true, Ordering::Release);
        guard.begin_acting_for_generation(true, Some(4)).unwrap();
        let (open, gate) = mpsc::channel();
        let gate = Mutex::new(gate);
        let (events, restarted) = mpsc::channel();
        let (steps, actions) = mpsc::channel();
        let current = guard.clone();
        type TestJob = (u64, mpsc::Sender<Result<u64, String>>);
        let worker = Watchdog::new(
            "window",
            guard.clone(),
            Arc::new(move |e| {
                events.send(e).unwrap();
            }),
            move |jobs: mpsc::Receiver<TestJob>| {
                for (gen, reply) in jobs {
                    if gen == 4 {
                        gate.lock().unwrap().recv().unwrap();
                    }
                    let allowed = current.check_action_allowed(Some(gen)).is_ok();
                    steps.send((gen, allowed)).unwrap();
                    let _ = reply.send(Ok(gen));
                }
            },
        );
        let request = |gen, budget| {
            worker.request_with_budget(gen, Work::Arrange, budget, |_, reply| (gen, reply))
        };
        assert_eq!(
            request(4, Duration::from_millis(50)).unwrap_err(),
            "window worker timeout"
        );
        assert!(guard.is_aborted());
        assert!(guard.begin_acting_for_generation(true, Some(4)).is_err());
        assert_eq!(restarted.try_recv().unwrap()["event"], "worker_restart");
        guard.begin_acting_for_generation(true, Some(5)).unwrap();
        assert_eq!(request(5, Duration::from_secs(2)), Ok(5));
        open.send(()).unwrap();
        assert_eq!(
            actions.recv_timeout(Duration::from_secs(2)).unwrap(),
            (5, true)
        );
        assert_eq!(
            actions.recv_timeout(Duration::from_secs(2)).unwrap(),
            (4, false)
        );
        assert!(guard.check_action_allowed(Some(5)).is_ok());
    }
}
