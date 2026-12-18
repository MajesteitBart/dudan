//! Keep revocation on the stdin reader. Even stopping a capture stream can
//! join a busy thread, so the reader must never run or wait on capture work.
use crate::input::InputGuard;
use crate::overlay::OverlayNudger;
use crate::protocol::{Command, Envelope, Response};
use crate::WriterQueue;
use serde_json::json;
use std::io::{self, BufRead};
use std::sync::{mpsc, Arc};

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
                output.send_rpc(json!(response));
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
        // Process all generation transitions in wire order. A queued arm
        // must never overtake a later cancellation, even one without a gen.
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
