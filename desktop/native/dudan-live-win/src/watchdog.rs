//! A hung cross-process call cannot safely be interrupted. Retire its mailbox,
//! revoke ownership, and give the next generation a separate worker. Never
//! resubmit the failed request, even if its reply arrives a moment later.
use crate::{hooks::EventEmitter, input::InputGuard, uia};
use serde_json::json;
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

struct Slot<J> {
    epoch: u64,
    active: Option<(mpsc::SyncSender<J>, JoinHandle<()>)>,
    retired: Vec<JoinHandle<()>>,
}

pub struct Watchdog<J> {
    name: &'static str,
    guard: Arc<InputGuard>,
    emit: EventEmitter,
    worker: Arc<dyn Fn(mpsc::Receiver<J>) + Send + Sync>,
    slot: Mutex<Slot<J>>,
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
            slot: Mutex::new(Slot {
                epoch: 0,
                active: None,
                retired: Vec::new(),
            }),
        }
    }

    pub fn request<T>(
        &self,
        gen: u64,
        timeout: Duration,
        make: impl FnOnce(Instant, mpsc::Sender<Result<T, String>>) -> J,
    ) -> Result<T, String> {
        let deadline = Instant::now() + timeout;
        let (reply, result) = mpsc::channel();
        let epoch = {
            let mut slot = self.slot.lock().unwrap();
            self.guard.check_action_allowed(Some(gen))?;
            if slot.active.is_none() {
                slot.retired.retain(|handle| !handle.is_finished());
                if slot.retired.len() >= 3 {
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
                Err(mpsc::TrySendError::Full(_)) => return Err("worker busy".into()),
                Err(mpsc::TrySendError::Disconnected(_)) => {
                    return Err(self.retire(&mut slot, gen, "disconnected"));
                }
            }
            slot.epoch
        };
        let received = result.recv_timeout(deadline.saturating_duration_since(Instant::now()));
        let mut slot = self.slot.lock().unwrap();
        if slot.epoch != epoch {
            return Err("worker replaced".into());
        }
        match received {
            Ok(value) => value,
            Err(mpsc::RecvTimeoutError::Timeout) => Err(self.retire(&mut slot, gen, "timeout")),
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                Err(self.retire(&mut slot, gen, "disconnected"))
            }
        }
    }

    fn retire(&self, slot: &mut Slot<J>, gen: u64, reason: &str) -> String {
        self.guard.cancel_for_generation(Some(gen));
        crate::target::invalidate_through(gen);
        uia::invalidate();
        slot.epoch += 1;
        if let Some((_, handle)) = slot.active.take().filter(|_| reason == "timeout") {
            slot.retired.push(handle);
        }
        // A provider can remain inside Windows forever. Bound abandoned
        // threads and ask the supervising client to recycle this process.
        slot.retired.retain(|handle| !handle.is_finished());
        (self.emit)(json!({
            "event": "worker_restart", "worker": self.name, "reason": reason,
            "gen": gen, "epoch": slot.epoch, "recycle": slot.retired.len() >= 3
        }));
        format!("{} worker {reason}", self.name)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::Ordering;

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
        let request = |gen, budget| worker.request(gen, budget, |_, reply| (gen, reply));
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
