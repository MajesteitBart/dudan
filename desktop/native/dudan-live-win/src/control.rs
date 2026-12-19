//! stdin carries ordinary RPCs. The Windows client also has a revoke-only
//! channel that works even halfway through an incomplete JSON line.
use crate::hooks::EventEmitter;
use crate::input::InputGuard;
use crate::overlay::OverlayNudger;
use crate::protocol::{Command, Envelope, Response};
use crate::WriterQueue;
use serde_json::json;
use std::io::{self, BufRead};
use std::sync::{mpsc, Arc};
use windows::Win32::System::Threading::GetCurrentThreadId;
use windows::Win32::UI::WindowsAndMessaging::{GetMessageW, PeekMessageW, MSG, PM_NOREMOVE, WM_APP};

// Keep in sync with HelperTransport. No command on this queue can arm input.
const REVOKE: u32 = WM_APP + 0xd4;

pub fn revocations(guard: Arc<InputGuard>, emit: EventEmitter) -> u32 {
    let (ready, thread_id) = mpsc::channel();
    std::thread::Builder::new()
        .name("dudan-live-revoke".into())
        .spawn(move || unsafe {
            let mut msg = MSG::default();
            // Create the message queue before publishing its thread id.
            let _ = PeekMessageW(&mut msg, None, 0, 0, PM_NOREMOVE);
            let _ = ready.send(GetCurrentThreadId());
            while GetMessageW(&mut msg, None, 0, 0).0 > 0 {
                if msg.message == REVOKE {
                    let gen = guard.cancel_for_generation(Some(msg.wParam.0 as u64));
                    crate::uia::invalidate();
                    emit(json!({"event":"revoked","gen":gen,"request":msg.lParam.0}));
                }
            }
            guard.abort();
        })
        .expect("spawn revocation reader");
    thread_id.recv().expect("revocation channel ready")
}

pub fn commands(
    guard: Arc<InputGuard>,
    output: Arc<WriterQueue>,
    overlay: OverlayNudger,
) -> mpsc::Receiver<Envelope> {
    let (queue, commands) = mpsc::sync_channel(64);
    std::thread::Builder::new()
        .name("dudan-live-control".into())
        .spawn(move || {
            read(io::stdin().lock(), &guard, queue, |response| {
                overlay.nudge();
                // A full stdout queue must never stop the control reader.
                output.push_control_event(json!(response));
            });
        })
        .expect("spawn control reader");
    commands
}

fn read(
    input: impl BufRead,
    guard: &InputGuard,
    queue: mpsc::SyncSender<Envelope>,
    mut respond: impl FnMut(Response),
) {
    for line in input.lines().map_while(Result::ok) {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        let Ok(env) = serde_json::from_str::<Envelope>(line) else {
            respond(Response::err(None, "invalid helper command"));
            continue;
        };
        let id = env.id;
        // The guard serializes these transitions with out-of-band revocations.
        // A delayed arm cannot reclaim a cancelled generation.
        match env.cmd {
            Command::SetActing { acting } => {
                let result = guard.begin_acting_for_generation(acting, env.gen);
                crate::uia::invalidate();
                respond(match result {
                    Ok(applied) => Response::ok(
                        id,
                        json!({"acting": acting, "applied": applied, "gen": guard.current_gen()}),
                    ),
                    Err(e) => Response::err(id, e),
                });
            }
            Command::Cancel => {
                let gen = guard.cancel_for_generation(env.gen);
                crate::uia::invalidate();
                respond(Response::ok(id, json!({"aborted": true, "gen": gen})));
            }
            Command::Shutdown => {
                guard.abort();
                let _ = queue.send(env);
                return;
            }
            _ => match queue.try_send(env) {
                Ok(()) => {}
                Err(mpsc::TrySendError::Disconnected(_)) => break,
                Err(mpsc::TrySendError::Full(_)) => {
                    guard.abort();
                    respond(Response::err(id, "helper queue full"));
                }
            },
        }
    }
    // Closing stdin also revokes queued input before the main loop drains it.
    guard.abort();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::Ordering;

    #[test]
    fn a_revoke_can_arrive_before_the_corresponding_arm_and_never_arms_input() {
        use std::time::Duration;
        use windows::Win32::Foundation::{LPARAM, WPARAM};
        use windows::Win32::UI::WindowsAndMessaging::{PostThreadMessageW, WM_QUIT};
        let guard = Arc::new(InputGuard::new());
        guard.hooks_ready.store(true, Ordering::Release);
        guard.begin_acting_for_generation(true, Some(11)).unwrap();
        let (tx, rx) = mpsc::channel();
        let id = revocations(guard.clone(), Arc::new(move |event| tx.send(event).unwrap()));
        // No stdin, stdout, hooks or window. This posts only to our private test thread.
        let revoke = |gen| {
            unsafe { PostThreadMessageW(id, REVOKE, WPARAM(gen), LPARAM(9)).unwrap() };
            let ack = rx.recv_timeout(Duration::from_secs(2)).unwrap();
            assert_eq!(ack["event"], "revoked");
            assert_eq!(ack["request"], 9);
        };
        revoke(12);
        assert!(guard.is_aborted());
        assert!(guard.begin_acting_for_generation(true, Some(12)).is_err());
        guard.begin_acting_for_generation(true, Some(13)).unwrap();
        revoke(12);
        assert!(guard.check_action_allowed(Some(13)).is_ok());
        unsafe { PostThreadMessageW(id, WM_QUIT, WPARAM(0), LPARAM(0)).unwrap() };
    }

    #[test]
    fn cancellation_bypasses_a_stalled_capture_and_fences_old_input() {
        let guard = InputGuard::new();
        guard.hooks_ready.store(true, Ordering::Release);
        let (queue, waiting) = mpsc::sync_channel(2);
        let input = br#"{"id":1,"cmd":"set_acting","acting":true,"gen":11}
{"id":2,"cmd":"stop_stream"}
{"id":3,"cmd":"press","gen":11,"chord":"home"}
{"id":4,"cmd":"cancel","gen":12}
{"id":5,"cmd":"set_acting","acting":true,"gen":11}
{"id":6,"cmd":"set_acting","acting":true,"gen":13}"#;
        let mut replies = Vec::new();
        read(&input[..], &guard, queue, |reply| {
            replies.push((reply.id.unwrap(), reply.ok));
            if reply.id == Some(4) {
                assert!(guard.is_aborted());
                assert_eq!(guard.current_gen(), 12);
            }
            if reply.id == Some(6) {
                assert!(guard.check_action_allowed(Some(13)).is_ok());
                assert!(guard.check_action_allowed(Some(11)).is_err());
            }
        });
        assert_eq!(replies, [(1, true), (4, true), (5, false), (6, true)]);
        assert!(guard.is_aborted(), "EOF releases control");
        assert!(matches!(waiting.recv().unwrap().cmd, Command::StopStream));
        assert!(matches!(waiting.recv().unwrap().cmd, Command::Press { .. }));
    }
}
