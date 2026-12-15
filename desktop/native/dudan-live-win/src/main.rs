mod capture;
mod hooks;
mod input;
mod overlay;
mod protocol;

use std::collections::VecDeque;
use std::io::{self, BufRead, BufWriter, Write};
use std::sync::mpsc;
use std::sync::{Arc, Condvar, Mutex};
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

const RPC_QUEUE_CAPACITY: usize = 256;
const CONTROL_EVENT_CAPACITY: usize = 256;

fn is_protected_control_event(val: &serde_json::Value) -> bool {
    matches!(
        val.get("event").and_then(|v| v.as_str()),
        Some("hotkey_up" | "hotkey_cancel" | "kill_esc_twice")
    )
}

struct WriterState {
    rpcs: VecDeque<serde_json::Value>,
    control_events: VecDeque<serde_json::Value>,
    latest_frame: Option<serde_json::Value>,
    shutdown: bool,
    closed: bool,
}

struct WriterQueue {
    lock: Mutex<WriterState>,
    data_cv: Condvar,
    space_cv: Condvar,
    rpc_capacity: usize,
    control_capacity: usize,
}

impl WriterQueue {
    fn new(rpc_capacity: usize, control_capacity: usize) -> Arc<Self> {
        Arc::new(Self {
            lock: Mutex::new(WriterState {
                rpcs: VecDeque::new(),
                control_events: VecDeque::new(),
                latest_frame: None,
                shutdown: false,
                closed: false,
            }),
            data_cv: Condvar::new(),
            space_cv: Condvar::new(),
            rpc_capacity: rpc_capacity.max(1),
            control_capacity: control_capacity.max(1),
        })
    }

    fn send_rpc(&self, value: serde_json::Value) {
        let mut st = self.lock.lock().unwrap();
        while st.rpcs.len() >= self.rpc_capacity && !st.closed && !st.shutdown {
            st = self.space_cv.wait(st).unwrap();
        }
        if st.closed || st.shutdown {
            return;
        }
        st.rpcs.push_back(value);
        self.data_cv.notify_one();
    }

    /// Strictly non-blocking enqueue for Win32 hook events. Never waits on I/O, never competes
    /// with streamed frames or RPC responses, and preserves terminal hotkey events (`hotkey_up`,
    /// `hotkey_cancel`) when saturated so push-to-talk never gets stuck recording.
    fn push_control_event(&self, value: serde_json::Value) {
        let mut st = self.lock.lock().unwrap();
        if st.closed || st.shutdown {
            return;
        }
        if st.control_events.len() >= self.control_capacity {
            if let Some(evict_idx) = st
                .control_events
                .iter()
                .position(|v| !is_protected_control_event(v))
            {
                st.control_events.remove(evict_idx);
            } else {
                st.control_events.pop_front();
            }
        }
        st.control_events.push_back(value);
        self.data_cv.notify_one();
    }

    /// Coalesces streamed `frame_changed` events to the newest frame only so frames never fill
    /// memory or evict keyboard/mouse control events.
    fn push_frame_event(&self, value: serde_json::Value) {
        let mut st = self.lock.lock().unwrap();
        if st.closed || st.shutdown {
            return;
        }
        st.latest_frame = Some(value);
        self.data_cv.notify_one();
    }
}

struct StdoutWriter {
    queue: Arc<WriterQueue>,
    join: Option<thread::JoinHandle<()>>,
}

impl StdoutWriter {
    fn spawn_stdout() -> Self {
        let queue = WriterQueue::new(RPC_QUEUE_CAPACITY, CONTROL_EVENT_CAPACITY);
        let q = Arc::clone(&queue);
        let join = thread::Builder::new()
            .name("dudan-live-stdout".to_string())
            .spawn(move || {
                let stdout = io::stdout();
                run_stdout_writer(q, stdout.lock());
            })
            .expect("spawn stdout writer");
        Self {
            queue,
            join: Some(join),
        }
    }

    #[cfg(test)]
    fn spawn_with_writer<W: Write + Send + 'static>(
        out: W,
        rpc_capacity: usize,
        control_capacity: usize,
    ) -> Self {
        let queue = WriterQueue::new(rpc_capacity, control_capacity);
        let q = Arc::clone(&queue);
        let join = thread::Builder::new()
            .name("dudan-live-stdout-test".to_string())
            .spawn(move || run_stdout_writer(q, out))
            .expect("spawn test stdout writer");
        Self {
            queue,
            join: Some(join),
        }
    }

    fn rpc_queue(&self) -> Arc<WriterQueue> {
        Arc::clone(&self.queue)
    }

    fn send(&self, value: serde_json::Value) {
        self.queue.send_rpc(value);
    }

    /// Strictly non-blocking emitter for Windows WH_KEYBOARD_LL / WH_MOUSE_LL hooks.
    fn hook_emitter(&self) -> EventEmitter {
        let q = Arc::clone(&self.queue);
        Arc::new(move |val: serde_json::Value| q.push_control_event(val))
    }

    /// Coalesced latest-frame emitter for optional `start_stream` frame notifications.
    fn frame_emitter(&self) -> EventEmitter {
        let q = Arc::clone(&self.queue);
        Arc::new(move |val: serde_json::Value| q.push_frame_event(val))
    }

    fn shutdown(mut self) {
        {
            let mut st = self.queue.lock.lock().unwrap();
            st.shutdown = true;
            self.queue.data_cv.notify_all();
            self.queue.space_cv.notify_all();
        }
        if let Some(join) = self.join.take() {
            let _ = join.join();
        }
    }
}

fn run_stdout_writer<W: Write>(queue: Arc<WriterQueue>, out: W) {
    let mut buf = BufWriter::new(out);
    loop {
        let next = {
            let mut st = queue.lock.lock().unwrap();
            loop {
                if let Some(val) = st.control_events.pop_front() {
                    break Some(val);
                }
                if let Some(val) = st.rpcs.pop_front() {
                    queue.space_cv.notify_all();
                    break Some(val);
                }
                if st.shutdown {
                    st.latest_frame = None;
                    st.closed = true;
                    queue.space_cv.notify_all();
                    break None;
                }
                if let Some(val) = st.latest_frame.take() {
                    break Some(val);
                }
                st = queue.data_cv.wait(st).unwrap();
            }
        };

        let Some(value) = next else {
            break;
        };

        if serde_json::to_writer(&mut buf, &value).is_err()
            || buf.write_all(b"\n").is_err()
            || buf.flush().is_err()
        {
            let mut st = queue.lock.lock().unwrap();
            st.closed = true;
            st.rpcs.clear();
            st.control_events.clear();
            st.latest_frame = None;
            queue.space_cv.notify_all();
            break;
        }
    }
}

fn main() {
    unsafe {
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }

    let stdout = StdoutWriter::spawn_stdout();
    let hook_emit: EventEmitter = stdout.hook_emitter();
    let frame_emit: EventEmitter = stdout.frame_emitter();

    let guard = Arc::new(InputGuard::new());
    let capture = CaptureService::new();
    let hooks = HookHandle::start(Arc::clone(&guard), hook_emit, "rctrl");
    let overlay = OverlayHandle::start(Arc::clone(&guard));
    let mut theme = OverlayTheme::default();

    // Dedicated FIFO input worker so `cancel` / `set_acting(false)` / `overlay_update` / `snapshot`
    // run IMMEDIATELY on the stdin reader thread and can preempt an in-flight click/move/type within <= 4 ms.
    let (input_tx, input_rx) = mpsc::channel::<(Option<u64>, Option<u64>, Command)>();
    let input_worker = {
        let guard = Arc::clone(&guard);
        let out_queue = stdout.rpc_queue();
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
                    out_queue.send_rpc(json!(response));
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
                capture.start_stream(max_width, quality, interval_ms, ring_seconds, Arc::clone(&frame_emit));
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
    fn non_blocking_emitter_preserves_terminal_hotkey_events_when_stalled_and_isolated_from_frames() {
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
            2,
        );
        let hook_emit = writer.hook_emitter();
        let frame_emit = writer.frame_emitter();

        // `hotkey_down` enters the stalled writer thread and blocks inside `write`.
        hook_emit(json!({ "event": "hotkey_down", "ts_ms": 1 }));
        {
            let (lock, cv) = &*entered;
            let mut flag = lock.lock().unwrap();
            while !*flag {
                let (next, res) = cv.wait_timeout(flag, Duration::from_secs(2)).unwrap();
                flag = next;
                assert!(!res.timed_out(), "stdout writer thread should have begun writing");
            }
        }

        // Saturate both the frame slot and the bounded control queue, emit `hotkey_cancel`,
        // then emit more non-terminal events afterwards: hook emitter MUST return immediately
        // and MUST preserve `hotkey_cancel` across overflow.
        let started = Instant::now();
        for idx in 0..32 {
            frame_emit(json!({ "event": "frame_changed", "frame_id": idx }));
        }
        for idx in 0..16 {
            hook_emit(json!({ "event": "user_takeover", "seq": idx }));
        }
        hook_emit(json!({ "event": "hotkey_cancel", "reason": "chord", "ts_ms": 2 }));
        for idx in 16..32 {
            hook_emit(json!({ "event": "user_takeover", "seq": idx }));
        }
        assert!(
            started.elapsed() < Duration::from_millis(50),
            "hook event emitter must never block on stalled stdout"
        );

        // Unblock the writer and shut down cleanly even though `hook_emit` is still alive (like static CTX).
        {
            let (lock, cv) = &*gate;
            *lock.lock().unwrap() = true;
            cv.notify_all();
        }
        writer.shutdown();
        drop(hook_emit);
        drop(frame_emit);

        let output = String::from_utf8(buf.lock().unwrap().clone()).unwrap();
        let lines: Vec<serde_json::Value> = output
            .lines()
            .map(|l| serde_json::from_str(l).unwrap())
            .collect();
        assert_eq!(lines[0]["event"], "hotkey_down");
        let cancel_idx = lines
            .iter()
            .position(|v| v["event"] == "hotkey_cancel")
            .expect("terminal hotkey_cancel must be delivered after queue saturation");
        assert!(cancel_idx >= 1, "hotkey_cancel must arrive after hotkey_down");
        assert_eq!(lines.last().unwrap()["event"], "user_takeover");
        assert_eq!(lines.last().unwrap()["seq"], 31);
    }

    #[test]
    fn writer_exits_cleanly_on_broken_pipe() {
        let writer = StdoutWriter::spawn_with_writer(FailingWriter, 4, 4);
        writer.send(json!({ "ok": true }));
        writer.shutdown();
    }
}
