mod capture;
mod hooks;
mod input;
mod overlay;
mod protocol;

use std::io::{self, BufRead, BufWriter, Write};
use std::sync::mpsc;
use std::sync::Arc;
use std::thread;

use serde_json::json;
use windows::Win32::UI::HiDpi::{
    SetProcessDpiAwarenessContext, DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2,
};

use crate::capture::{enumerate_monitors, monitor_for_point, CaptureService};
use crate::hooks::{EventEmitter, HookHandle};
use crate::input::{
    active_window_info, active_window_monitor, click, cursor_pos, drag, focus_window, list_windows,
    mouse_down, mouse_up, move_cursor, press_chord, scroll, type_text, virtual_desktop_bounds,
    CursorSpeed, InputGuard,
};
use crate::overlay::{OverlayHandle, OverlaySpec, OverlayTheme};
use crate::protocol::{Command, Envelope, Response};

const STDOUT_CHANNEL_CAPACITY: usize = 256;

enum OutboundMsg {
    Line(serde_json::Value),
    Shutdown,
}

fn send_json_line(tx: &mpsc::SyncSender<OutboundMsg>, value: serde_json::Value) {
    let _ = tx.send(OutboundMsg::Line(value));
}

struct StdoutWriter {
    tx: Option<mpsc::SyncSender<OutboundMsg>>,
    join: Option<thread::JoinHandle<()>>,
}

impl StdoutWriter {
    fn spawn_stdout() -> Self {
        let (tx, rx) = mpsc::sync_channel::<OutboundMsg>(STDOUT_CHANNEL_CAPACITY);
        let join = thread::Builder::new()
            .name("dudan-live-stdout".to_string())
            .spawn(move || {
                let stdout = io::stdout();
                run_stdout_writer(rx, stdout.lock());
            })
            .expect("spawn stdout writer");
        Self {
            tx: Some(tx),
            join: Some(join),
        }
    }

    #[cfg(test)]
    fn spawn_with_writer<W: Write + Send + 'static>(out: W, capacity: usize) -> Self {
        let (tx, rx) = mpsc::sync_channel::<OutboundMsg>(capacity);
        let join = thread::Builder::new()
            .name("dudan-live-stdout-test".to_string())
            .spawn(move || run_stdout_writer(rx, out))
            .expect("spawn test stdout writer");
        Self {
            tx: Some(tx),
            join: Some(join),
        }
    }

    fn sender(&self) -> mpsc::SyncSender<OutboundMsg> {
        self.tx.as_ref().expect("stdout writer active").clone()
    }

    fn send(&self, value: serde_json::Value) {
        if let Some(tx) = self.tx.as_ref() {
            send_json_line(tx, value);
        }
    }

    /// Returns a strictly non-blocking emitter safe for Windows WH_KEYBOARD_LL / WH_MOUSE_LL hooks.
    fn non_blocking_emitter(&self) -> EventEmitter {
        let tx = self.sender();
        Arc::new(move |val: serde_json::Value| {
            let _ = tx.try_send(OutboundMsg::Line(val));
        })
    }

    fn shutdown(mut self) {
        if let Some(tx) = self.tx.take() {
            let _ = tx.send(OutboundMsg::Shutdown);
        }
        if let Some(join) = self.join.take() {
            let _ = join.join();
        }
    }
}

fn run_stdout_writer<W: Write>(rx: mpsc::Receiver<OutboundMsg>, out: W) {
    let mut buf = BufWriter::new(out);
    while let Ok(msg) = rx.recv() {
        match msg {
            OutboundMsg::Line(value) => {
                if serde_json::to_writer(&mut buf, &value).is_err()
                    || buf.write_all(b"\n").is_err()
                    || buf.flush().is_err()
                {
                    break;
                }
            }
            OutboundMsg::Shutdown => break,
        }
    }
}

fn main() {
    unsafe {
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }

    let stdout = StdoutWriter::spawn_stdout();
    let emit: EventEmitter = stdout.non_blocking_emitter();

    let guard = Arc::new(InputGuard::new());
    let capture = CaptureService::new();
    let hooks = HookHandle::start(Arc::clone(&guard), Arc::clone(&emit), "rctrl");
    let overlay = OverlayHandle::start(Arc::clone(&guard));
    let mut theme = OverlayTheme::default();

    // Dedicated FIFO input worker so `cancel` / `set_acting(false)` / `overlay_update` / `snapshot`
    // run IMMEDIATELY on the stdin reader thread and can preempt an in-flight click/move/type within <= 4 ms.
    let (input_tx, input_rx) = mpsc::channel::<(Option<u64>, Option<u64>, Command)>();
    let input_worker = {
        let guard = Arc::clone(&guard);
        let out_tx = stdout.sender();
        let nudger = overlay.nudger();
        thread::Builder::new()
            .name("dudan-live-input".to_string())
            .spawn(move || {
                while let Ok((id, gen, cmd)) = input_rx.recv() {
                    let response = match cmd {
                        Command::SetActing { acting } => {
                            match guard.begin_acting_for_generation(acting, gen) {
                                Ok(applied) => {
                                    nudger.nudge();
                                    Response::ok(id, json!({ "acting": acting, "applied": applied, "gen": guard.current_gen() }))
                                }
                                Err(e) => Response::err(id, e),
                            }
                        }
                        Command::Move { x, y, speed } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => {
                                let res = move_cursor(x, y, CursorSpeed::parse(speed.as_deref()), &guard);
                                nudger.nudge();
                                match res {
                                    Ok(()) => Response::ok(id, json!({ "x": x, "y": y })),
                                    Err(e) => Response::err(id, e),
                                }
                            }
                        },
                        Command::Click { x, y, button, count, speed } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => {
                                let res = click(
                                    x,
                                    y,
                                    button.as_deref(),
                                    count.unwrap_or(1),
                                    CursorSpeed::parse(speed.as_deref()),
                                    &guard,
                                );
                                nudger.nudge();
                                match res {
                                    Ok(()) => Response::ok(id, json!({ "x": x, "y": y })),
                                    Err(e) => Response::err(id, e),
                                }
                            }
                        },
                        Command::MouseDown { x, y, button, speed } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => {
                                let res = mouse_down(
                                    x,
                                    y,
                                    button.as_deref(),
                                    CursorSpeed::parse(speed.as_deref()),
                                    &guard,
                                );
                                nudger.nudge();
                                match res {
                                    Ok(()) => Response::ok(id, json!({ "down": true })),
                                    Err(e) => Response::err(id, e),
                                }
                            }
                        },
                        Command::MouseUp { x, y, button } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => match mouse_up(x, y, button.as_deref(), &guard) {
                                Ok(()) => Response::ok(id, json!({ "up": true })),
                                Err(e) => Response::err(id, e),
                            },
                        },
                        Command::Drag { x1, y1, x2, y2, button, speed } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => {
                                let res = drag(
                                    x1,
                                    y1,
                                    x2,
                                    y2,
                                    button.as_deref(),
                                    CursorSpeed::parse(speed.as_deref()),
                                    &guard,
                                );
                                nudger.nudge();
                                match res {
                                    Ok(()) => Response::ok(id, json!({ "dragged": true })),
                                    Err(e) => Response::err(id, e),
                                }
                            }
                        },
                        Command::Scroll { x, y, dx, dy } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => match scroll(x, y, dx, dy, &guard) {
                                Ok(()) => Response::ok(id, json!({ "scrolled": true })),
                                Err(e) => Response::err(id, e),
                            },
                        },
                        Command::TypeText { text } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => {
                                let res = type_text(&text, &guard);
                                nudger.nudge();
                                match res {
                                    Ok(()) => Response::ok(id, json!({ "typed": text.chars().count() })),
                                    Err(e) => Response::err(id, e),
                                }
                            }
                        },
                        Command::Press { chord } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => match press_chord(&chord, &guard) {
                                Ok(()) => Response::ok(id, json!({ "pressed": chord })),
                                Err(e) => Response::err(id, e),
                            },
                        },
                        Command::FocusWindow { query } => match guard.check_action_allowed(gen) {
                            Err(e) => Response::err(id, e),
                            Ok(()) => match focus_window(&query) {
                                Ok(win) => Response::ok(id, json!(win)),
                                Err(e) => Response::err(id, e),
                            },
                        },
                        _ => Response::err(id, "unsupported worker command"),
                    };
                    send_json_line(&out_tx, json!(response));
                }
            })
            .expect("spawn input worker")
    };

    let (vx, vy, vw, vh) = virtual_desktop_bounds();
    stdout.send(json!({
        "event": "ready",
        "version": env!("CARGO_PKG_VERSION"),
        "virtual_screen": { "x": vx, "y": vy, "width": vw, "height": vh },
        "monitors": enumerate_monitors(),
    }));

    let stdin = io::stdin();
    for line in stdin.lock().lines() {
        let Ok(raw) = line else {
            break; // Parent closed stdin -> exit cleanly with zero orphans.
        };
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        let env: Envelope = match serde_json::from_str(trimmed) {
            Ok(e) => e,
            Err(e) => {
                stdout.send(json!(Response::err(None, format!("bad json: {e}"))));
                continue;
            }
        };
        let id = env.id;
        let gen = env.gen;
        let response = match env.cmd {
            Command::Ping => Response::ok(
                id,
                json!({
                    "version": env!("CARGO_PKG_VERSION"),
                    "monitors": enumerate_monitors(),
                }),
            ),
            Command::Configure {
                hotkey,
                overlay_ink,
                overlay_bg,
                overlay_accent,
            } => {
                let mut res = Ok(());
                if let Some(hk) = hotkey {
                    res = hooks.set_hotkey(&hk);
                }
                if let Some(c) = overlay_ink {
                    theme.ink_rgb = c;
                }
                if let Some(c) = overlay_bg {
                    theme.bg_rgb = c;
                }
                if let Some(c) = overlay_accent {
                    theme.accent_rgb = c;
                }
                overlay.set_theme(theme.clone());
                match res {
                    Ok(()) => Response::ok(id, json!({ "configured": true })),
                    Err(e) => Response::err(id, e),
                }
            }
            Command::SetActing { acting: false } => {
                // Disarm acting immediately on the reader thread (stale generation is safely ignored).
                match guard.begin_acting_for_generation(false, gen) {
                    Ok(applied) => {
                        overlay.nudge();
                        Response::ok(id, json!({ "acting": false, "applied": applied, "gen": guard.current_gen() }))
                    }
                    Err(e) => Response::err(id, e),
                }
            }
            Command::Cancel => {
                // Preempt any in-flight click/move/drag/type immediately without waiting on input_worker!
                let active_gen = guard.cancel_for_generation(gen);
                overlay.nudge();
                Response::ok(id, json!({ "aborted": true, "gen": active_gen }))
            }
            cmd @ (Command::SetActing { acting: true }
            | Command::Move { .. }
            | Command::Click { .. }
            | Command::MouseDown { .. }
            | Command::MouseUp { .. }
            | Command::Drag { .. }
            | Command::Scroll { .. }
            | Command::TypeText { .. }
            | Command::Press { .. }
            | Command::FocusWindow { .. }) => {
                if input_tx.send((id, gen, cmd)).is_err() {
                    Response::err(id, "input worker closed")
                } else {
                    continue;
                }
            }
            Command::StartStream {
                max_width,
                quality,
                interval_ms,
                ring_seconds,
            } => {
                capture.start_stream(max_width, quality, interval_ms, ring_seconds, Arc::clone(&emit));
                Response::ok(id, json!({ "streaming": true }))
            }
            Command::StopStream => {
                capture.stop_stream();
                Response::ok(id, json!({ "streaming": false }))
            }
            Command::Snapshot {
                monitor,
                max_width,
                quality,
                include_windows,
            } => match capture.snapshot(monitor, max_width, quality, include_windows, true, 300) {
                Ok((frame, _)) => Response::ok(id, json!(frame)),
                Err(e) => Response::err(id, e),
            },
            Command::RingList { limit } => Response::ok(id, json!({ "frames": capture.ring_list(limit) })),
            Command::RingGet { frame_id } => match capture.ring_get(frame_id) {
                Some(frame) => Response::ok(id, json!(frame)),
                None => Response::err(id, format!("frame {frame_id} not found")),
            },
            Command::ListWindows => Response::ok(id, json!({ "windows": list_windows() })),
            Command::CursorInfo => {
                let (x, y) = cursor_pos();
                let monitors = enumerate_monitors();
                let mon_idx = monitor_for_point(&monitors, x, y);
                let fg_mon = active_window_monitor(&monitors).unwrap_or(mon_idx);
                let (title, proc_name) = active_window_info();
                Response::ok(
                    id,
                    json!({
                        "x": x,
                        "y": y,
                        "monitor_index": mon_idx,
                        "active_window_monitor": fg_mon,
                        "active_window": title,
                        "active_process": proc_name,
                        "monitors": monitors,
                    }),
                )
            }
            Command::OverlayUpdate {
                state,
                caption,
                target_x,
                target_y,
                from_x,
                from_y,
                highlight,
                countdown_ms,
                countdown_total_ms,
                monitor,
                sub_pill,
                bubble_text,
                bubble_typing,
            } => {
                overlay.update(OverlaySpec {
                    state,
                    caption: caption.unwrap_or_default(),
                    target: target_x.zip(target_y),
                    from: from_x.zip(from_y),
                    highlight,
                    countdown_ms,
                    countdown_total_ms,
                    monitor,
                    sub_pill,
                    bubble_text,
                    bubble_typing,
                });
                Response::ok(id, json!({ "updated": true }))
            }
            Command::OverlayAudio { level } => {
                overlay.set_audio_level(level);
                if id.is_none() {
                    continue;
                }
                Response::ok(id, json!({ "level": level }))
            }
            Command::OverlayClear => {
                overlay.clear();
                Response::ok(id, json!({ "cleared": true }))
            }
            Command::Shutdown => {
                guard.abort();
                stdout.send(json!(Response::ok(id, json!({ "bye": true }))));
                break;
            }
        };
        stdout.send(json!(response));
    }

    guard.abort();
    hooks.stop();
    drop(input_tx);
    let _ = input_worker.join();
    capture.stop_stream();
    overlay.stop();
    stdout.shutdown();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Condvar, Mutex};
    use std::time::{Duration, Instant};

    struct BlockingWriter {
        gate: Arc<(Mutex<bool>, Condvar)>,
        entered: Arc<(Mutex<bool>, Condvar)>,
        buf: Arc<Mutex<Vec<u8>>>,
    }

    impl Write for BlockingWriter {
        fn write(&mut self, data: &[u8]) -> io::Result<usize> {
            let (entered_lock, entered_cv) = &*self.entered;
            {
                let mut flag = entered_lock.lock().unwrap();
                *flag = true;
                entered_cv.notify_all();
            }
            let (lock, cv) = &*self.gate;
            let mut open = lock.lock().unwrap();
            while !*open {
                open = cv.wait(open).unwrap();
            }
            self.buf.lock().unwrap().extend_from_slice(data);
            Ok(data.len())
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    struct FailingWriter;

    impl Write for FailingWriter {
        fn write(&mut self, _data: &[u8]) -> io::Result<usize> {
            Err(io::Error::new(io::ErrorKind::BrokenPipe, "broken pipe"))
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn non_blocking_emitter_never_blocks_when_writer_is_stalled_and_drains_cleanly() {
        let gate = Arc::new((Mutex::new(false), Condvar::new()));
        let entered = Arc::new((Mutex::new(false), Condvar::new()));
        let buf = Arc::new(Mutex::new(Vec::<u8>::new()));
        let writer = StdoutWriter::spawn_with_writer(
            BlockingWriter {
                gate: Arc::clone(&gate),
                entered: Arc::clone(&entered),
                buf: Arc::clone(&buf),
            },
            2,
        );
        let emit = writer.non_blocking_emitter();

        // First event enters the stalled writer thread and blocks inside `write`.
        emit(json!({ "event": "first" }));
        {
            let (lock, cv) = &*entered;
            let mut flag = lock.lock().unwrap();
            while !*flag {
                let (next, res) = cv.wait_timeout(flag, Duration::from_secs(2)).unwrap();
                flag = next;
                assert!(!res.timed_out(), "stdout writer thread should have begun writing");
            }
        }

        // Fill the bounded queue and overflow it; hook emitter MUST return immediately.
        let started = Instant::now();
        for idx in 0..32 {
            emit(json!({ "event": "burst", "i": idx }));
        }
        assert!(
            started.elapsed() < Duration::from_millis(50),
            "hook event emitter must never block on stalled stdout"
        );

        // Unblock the writer and shut down cleanly even though `emit` is still alive (like static CTX).
        {
            let (lock, cv) = &*gate;
            *lock.lock().unwrap() = true;
            cv.notify_all();
        }
        writer.shutdown();
        drop(emit);

        let output = String::from_utf8(buf.lock().unwrap().clone()).unwrap();
        let lines: Vec<&str> = output.lines().collect();
        assert_eq!(lines.len(), 3, "expected 1 in-flight + 2 buffered events");
        assert!(lines[0].contains("\"first\""));
        assert!(lines[1].contains("\"i\":0"));
        assert!(lines[2].contains("\"i\":1"));
    }

    #[test]
    fn writer_exits_cleanly_on_broken_pipe() {
        let writer = StdoutWriter::spawn_with_writer(FailingWriter, 4);
        writer.send(json!({ "ok": true }));
        writer.shutdown();
    }
}
