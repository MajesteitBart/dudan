mod capture;
mod control;
mod hooks;
mod input;
mod motion;
mod overlay;
mod privacy;
mod protocol;
mod reflex;
mod synthetic_smoke;
mod target;
mod target_view;
mod uia;
mod watchdog;
mod window_catalog;

use std::collections::VecDeque;
use std::io::{self, BufWriter, Write};
use std::sync::mpsc;
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::Duration;

use serde_json::json;
use windows::Win32::Media::{timeBeginPeriod, timeEndPeriod};
use windows::Win32::UI::HiDpi::{
    SetProcessDpiAwarenessContext, DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2,
};

use crate::capture::{enumerate_monitors, monitor_for_point, CaptureService, Ticket};
use crate::hooks::{EventEmitter, HookHandle};
use crate::input::{
    active_window_info, active_window_monitor, arrange_window, click, cursor_pos, drag,
    focus_window, launch_app, move_cursor, press_chord, scroll, stroke, type_text,
    virtual_desktop_bounds, Action, CursorSpeed, InputGuard,
};
use crate::overlay::{OverlayHandle, OverlaySpec, OverlayTheme};
use crate::protocol::{Command, Envelope, Response};
use crate::uia::UiaService;
use crate::watchdog::{Watchdog, WindowCall, Work};

type WindowOperation = Box<dyn FnOnce() + Send>;

const RPC_QUEUE_CAPACITY: usize = 256;
const CONTROL_EVENT_CAPACITY: usize = 256;

/// Requests 1ms Windows multimedia timer resolution for the lifetime of the helper so
/// `thread::sleep(Duration::from_millis(2))` sleeps ~2ms instead of rounding up to 15.6ms ticks.
struct HighResTimerGuard {
    active: bool,
}

impl HighResTimerGuard {
    fn new() -> Self {
        let rc = unsafe { timeBeginPeriod(1) };
        Self { active: rc == 0 }
    }
}

impl Drop for HighResTimerGuard {
    fn drop(&mut self) {
        if self.active {
            unsafe {
                let _ = timeEndPeriod(1);
            }
        }
    }
}

fn is_protected_control_event(val: &serde_json::Value) -> bool {
    matches!(
        val.get("event").and_then(|v| v.as_str()),
        Some("hotkey_up" | "hotkey_cancel" | "kill_esc_twice" | "send_now" | "overlay_stop_click"
            | "revoked" | "worker_restart")
    ) || val["reason"] == privacy::BLOCKED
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

    fn block_stream(&self, capture: &CaptureService, emit: &EventEmitter) {
        let active = capture.stop_stream();
        self.lock.lock().unwrap().latest_frame = None;
        if active {
            emit(json!({"event":"user_takeover","reason":privacy::BLOCKED}));
        }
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
            let replace_takeover = value["event"] == "user_takeover";
            if let Some(evict_idx) = st.control_events.iter().position(|v| {
                !is_protected_control_event(v)
                    && (replace_takeover || v["event"] != "user_takeover")
            }) {
                st.control_events.remove(evict_idx);
            } else if !is_protected_control_event(&value) && !replace_takeover {
                return;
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
        Self::spawn(false)
    }

    fn spawn(priority: bool) -> Self {
        let queue = WriterQueue::new(RPC_QUEUE_CAPACITY, CONTROL_EVENT_CAPACITY);
        let q = Arc::clone(&queue);
        let join = thread::Builder::new()
            .name(if priority { "dudan-live-priority" } else { "dudan-live-stdout" }.into())
            .spawn(move || {
                if priority {
                    run_stdout_writer(q, io::stderr());
                } else {
                    run_stdout_writer(q, io::stdout().lock());
                }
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
    let priority = std::env::args_os().any(|arg| arg == "--priority-control")
        .then(|| StdoutWriter::spawn(true));
    if std::env::args_os().skip(1).any(|arg| arg == "--synthetic-smoke") {
        // Exercise the real transport without starting hooks, capture or input.
        let control_thread = priority.as_ref().map(|writer| {
            control::revocations(Arc::new(InputGuard::new()), writer.hook_emitter())
        });
        return synthetic_smoke::run(control_thread);
    }
    if unsafe { SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2) }.is_err()
    {
        return;
    }

    let _timer_guard = HighResTimerGuard::new();

    let stdout = StdoutWriter::spawn_stdout();
    // Keep standalone JSONL clients compatible. Dudan reserves stderr for
    // small control events so a frame mid-flush cannot delay a takeover.
    let control_out = priority.as_ref().unwrap_or(&stdout);
    let hook_emit = control_out.hook_emitter();
    let guard = Arc::new(InputGuard::new());
    let frame_emit: EventEmitter = {
        let guard = Arc::clone(&guard);
        let frames = stdout.frame_emitter();
        let control = hook_emit.clone();
        let queue = stdout.rpc_queue();
        Arc::new(move |event| {
            let blocked = event["reason"] == privacy::BLOCKED;
            if blocked || event["event"] == privacy::frame::TRANSIENT {
                if blocked {
                    guard.abort();
                }
                queue.lock.lock().unwrap().latest_frame = None;
                control(event);
            } else {
                frames(event);
            }
        })
    };
    let capture = CaptureService::new();
    let uia = Arc::new(UiaService::new());
    let hooks = HookHandle::start(Arc::clone(&guard), hook_emit.clone(), "rctrl");
    let overlay = OverlayHandle::start(Arc::clone(&guard), hook_emit.clone());
    let control_thread = priority.as_ref().map(|_| {
        let nudger = overlay.nudger();
        let emit = hook_emit.clone();
        control::revocations(guard.clone(), Arc::new(move |event| {
            emit(event);
            nudger.nudge();
        }))
    });
    let mut theme = OverlayTheme::default();
    target::initialize(guard.clone(), hook_emit.clone());
    let windows = Arc::new(Watchdog::new(
        "window", guard.clone(), hook_emit.clone(),
        |commands: mpsc::Receiver<WindowOperation>| {
            for command in commands {
                command();
            }
        },
    ));

    // Slow PrintWindow, UI Automation and OCR calls must never delay a cancel
    // on stdin. The worker exclusively owns the active planning ticket / turn lease.
    let stopping = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let (input_tx, input_rx) = mpsc::sync_channel::<Envelope>(16);
    let (snapshot_tx, snapshot_rx) = mpsc::sync_channel::<Envelope>(4);
    let spawn_worker = |name: &str, input_rx: mpsc::Receiver<Envelope>| {
        let control = hook_emit.clone();
        let windows = windows.clone();
        let guard = Arc::clone(&guard);
        let capture = Arc::clone(&capture);
        let stopping = Arc::clone(&stopping);
        let out_queue = stdout.rpc_queue();
        let nudger = overlay.nudger();
        thread::Builder::new()
            .name(name.into())
            .spawn(move || {
                let mut ticket: Option<Ticket> = None;
                let mut failures = capture::CaptureFailures::default();
                while let Ok(env) = input_rx.recv() {
                    if stopping.load(std::sync::atomic::Ordering::Acquire) {
                        break;
                    }
                    let id = env.id;
                    let generation = env.gen.unwrap_or_else(|| guard.current_gen());
                    nudger.glance_for(&env.cmd);
                    let changes_ui = !matches!(env.cmd, Command::AuthorizeTurn { .. } | Command::Snapshot { .. } | Command::InspectTarget { .. });
                    let typing = matches!(&env.cmd, Command::TypeText { .. });
                    let mut result = if matches!(env.cmd,
                        Command::FocusWindow { .. } | Command::ArrangeWindow { .. } | Command::LaunchApp { .. }
                    ) {
                        // Transfer (never clone) the ticket. A late reply cannot put it
                        // back into the input queue or overwrite a replacement lease.
                        let guard = guard.clone();
                        let capture = capture.clone();
                        let mut owned = ticket.take();
                        let progress = Arc::new(WindowCall::default());
                        let work = match &env.cmd {
                            Command::LaunchApp { .. } => Work::Launch(&progress),
                            Command::FocusWindow { .. } => Work::Focus(&progress),
                            _ => Work::Arrange,
                        };
                        let dispatched = progress.clone();
                        windows.request(generation, work, |_, reply| {
                            Box::new(move || {
                                let result = worker_command(
                                    env, &guard, &capture, &mut owned, &mut Default::default(), Some(&dispatched),
                                );
                                let _ = reply.send(result.map(|data| (data, owned)));
                            })
                        }).map(|(data, next)| {
                            ticket = next;
                            data
                        })
                    } else {
                        worker_command(env, &guard, &capture, &mut ticket, &mut failures, None)
                    };
                    if ticket.as_ref().is_some_and(|t| guard.check_action_allowed(Some(t.gen)).is_err()) {
                        ticket = None;
                    }
                    if changes_ui {
                        capture.input_completed();
                        uia::invalidate();
                    }
                    if stopping.load(std::sync::atomic::Ordering::Acquire) {
                        break;
                    }
                    if matches!(&result, Err(error) if error == privacy::BLOCKED)
                        || matches!(&result, Ok(data) if data["reason"] == privacy::BLOCKED)
                    {
                        guard.cancel_for_generation(Some(generation));
                        ticket = None;
                        out_queue.block_stream(&capture, &control);
                        if typing {
                            result = Err("typing_interrupted".into());
                        }
                    }
                    nudger.nudge();
                    let response = match result {
                        Ok(data) => Response::ok(id, data),
                        Err(msg) => Response::err(id, msg),
                    };
                    out_queue.send_rpc(json!(response));
                }
            })
            .expect("spawn input worker")
    };
    let input_worker = spawn_worker("dudan-live-input", input_rx);
    // Read-only snapshots and focus probes never acquire or replace the input worker's ticket.
    let snapshot_worker = spawn_worker("dudan-live-snapshot", snapshot_rx);

    // Dedicated UIA RPC worker so UIA queries never block stdin `Cancel` or in-flight input.
    let (uia_tx, uia_rx) = mpsc::sync_channel::<Envelope>(8);
    let uia_worker = {
        let control = hook_emit.clone();
        let uia = Arc::clone(&uia);
        let guard = Arc::clone(&guard);
        let capture = Arc::clone(&capture);
        let stopping = Arc::clone(&stopping);
        let out_queue = stdout.rpc_queue();
        thread::Builder::new()
            .name("dudan-live-uia-rpc".into())
            .spawn(move || {
                while let Ok(env) = uia_rx.recv() {
                    if stopping.load(std::sync::atomic::Ordering::Acquire) {
                        break;
                    }
                    let id = env.id;
                    let result = match env.cmd {
                        Command::ListUiElements {
                            hwnd,
                            max_elements,
                            timeout_ms,
                            focused_only,
                        } => uia
                            .list_elements(hwnd, max_elements, timeout_ms, focused_only)
                            .map(|r| json!(r)),
                        Command::FindUiElement {
                            hwnd,
                            query,
                            control_type,
                            max_elements,
                            timeout_ms,
                        } => uia
                            .find_element(hwnd, query, control_type, max_elements, timeout_ms)
                            .map(|r| json!(r)),
                        Command::ValidateUiElement {
                            hwnd,
                            x,
                            y,
                            name,
                            control_type,
                            timeout_ms,
                        } => uia
                            .validate_element(hwnd, x, y, name, control_type, timeout_ms)
                            .map(|r| json!(r)),
                        _ => Err("unsupported uia command".into()),
                    };
                    if stopping.load(std::sync::atomic::Ordering::Acquire) {
                        break;
                    }
                    if matches!(&result, Err(error) if error == privacy::BLOCKED) {
                        guard.abort();
                        out_queue.block_stream(&capture, &control);
                    }
                    let response = match result {
                        Ok(data) => Response::ok(id, data),
                        Err(msg) => Response::err(id, msg),
                    };
                    out_queue.send_rpc(json!(response));
                }
            })
            .expect("spawn uia rpc worker")
    };

    let (vx, vy, vw, vh) = virtual_desktop_bounds();
    stdout.send(json!({
        "event": "ready",
        "control_thread": control_thread,
        "guard_version": 1,
        "version": env!("CARGO_PKG_VERSION"),
        "capabilities": [
            "high_res_timer",
            "input_activity",
            "target_guard",
            "target_region",
            "dxgi_multi_monitor_cache",
            "snapshot_crop",
            "frame_privacy",
            "ring_clear",
            "authorize_turn",
            "uia",
            "uia_focus",
            "reflex_el",
            "arrange_window",
            "launch_app",
            "stroke",
            "overlay_annotations",
            "annotation_frames",
            "input_glance",
            "multi_monitor_overlay"
        ],
        "virtual_screen": { "x": vx, "y": vy, "width": vw, "height": vh },
        "monitors": enumerate_monitors(),
    }));

    for env in control::commands(Arc::clone(&guard), control_out.rpc_queue(), overlay.nudger()) {
        let id = env.id;
        let gen = env.gen;
        let response = match env.cmd {
            Command::InputActivity { session } => Response::ok(id, hooks.activity(session)),
            Command::DesktopUnlocked => {
                let unlocked = privacy::unlocked();
                if !unlocked {
                    guard.abort();
                    overlay.nudge();
                    stdout.queue.block_stream(&capture, &hook_emit);
                }
                Response::ok(id, json!({"unlocked": unlocked}))
            }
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
            Command::SetActing { .. } | Command::Cancel => unreachable!("handled on the control reader"),
            cmd @ (Command::AuthorizeTurn { .. }
            | Command::InspectTarget { .. }
            | Command::Snapshot { .. }
            | Command::ReflexEl { .. }
            | Command::Move { .. }
            | Command::Click { .. }
            | Command::Drag { .. }
            | Command::Stroke { .. }
            | Command::Scroll { .. }
            | Command::TypeText { .. }
            | Command::Press { .. }
            | Command::FocusWindow { .. }
            | Command::ArrangeWindow { .. }
            | Command::LaunchApp { .. }) => {
                let (queue, worker) = if independent_observation(&cmd, gen) {
                    (&snapshot_tx, "snapshot")
                } else {
                    (&input_tx, "input")
                };
                match queue.try_send(Envelope { cmd, ..env }) {
                    Ok(()) => continue,
                    Err(mpsc::TrySendError::Full(_)) => Response::err(id, "input worker busy"),
                    Err(mpsc::TrySendError::Disconnected(_)) => {
                        let through = guard.cancel_for_generation(None);
                        hook_emit(json!({
                            "event": "worker_restart", "worker": worker, "reason": "disconnected",
                            "gen": through, "recycle": true
                        }));
                        Response::err(id, "input worker unavailable")
                    }
                }
            }
            cmd @ (Command::ListUiElements { .. }
            | Command::FindUiElement { .. }
            | Command::ValidateUiElement { .. }) => {
                if uia_tx
                    .try_send(Envelope {
                        id,
                        gen,
                        cmd,
                        target_token: None,
                        source_frame: env.source_frame,
                        lease_id: env.lease_id,
                    })
                    .is_err()
                {
                    Response::err(id, "uia worker busy")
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
                capture.stop_stream();
                stdout.queue.lock.lock().unwrap().latest_frame = None;
                if privacy::unlocked() {
                    capture.start_stream(
                        max_width,
                        quality,
                        interval_ms,
                        ring_seconds,
                        Arc::clone(&frame_emit),
                    );
                    Response::ok(id, json!({ "streaming": true }))
                } else {
                    guard.abort();
                    Response::err(id, privacy::BLOCKED)
                }
            }
            Command::StopStream => {
                capture.stop_stream();
                stdout.queue.lock.lock().unwrap().latest_frame = None;
                Response::ok(id, json!({ "streaming": false }))
            }
            Command::RingList { .. } | Command::RingGet { .. } if !privacy::unlocked() => {
                guard.abort();
                stdout.queue.block_stream(&capture, &hook_emit);
                Response::err(id, privacy::BLOCKED)
            }
            Command::RingList { limit } => {
                Response::ok(id, json!({ "frames": capture.ring_list(limit) }))
            }
            Command::RingGet { frame_id } => match capture.ring_get(frame_id) {
                Some(frame) => Response::ok(id, json!(frame)),
                None => Response::err(id, "frame not found"),
            },
            Command::RingClear => {
                capture.clear_ring();
                Response::ok(id, json!({ "cleared": true }))
            }
            Command::ListWindows => {
                let windows = if privacy::unlocked() {
                    window_catalog::list(&enumerate_monitors())
                } else {
                    Vec::new()
                };
                Response::ok(id, json!({"windows": windows}))
            }
            Command::CursorInfo => {
                let (x, y) = cursor_pos();
                let monitors = enumerate_monitors();
                let mon_idx = monitor_for_point(&monitors, x, y);
                let fg_mon = active_window_monitor(&monitors).unwrap_or(mon_idx);
                let (fg_hwnd, active_window, active_process) = active_window_info();
                let (safe_hwnd, safe_window, safe_process) =
                    if privacy::is_protected_process(&active_process) {
                        (0, String::new(), String::new())
                    } else {
                        (fg_hwnd, active_window, active_process)
                    };
                Response::ok(
                    id,
                    json!({
                        "x": x,
                        "y": y,
                        "monitor_index": mon_idx,
                        "active_window_monitor": fg_mon,
                        "foreground_hwnd": safe_hwnd,
                        "active_window": safe_window,
                        "active_process": safe_process,
                        "monitors": monitors,
                    }),
                )
            }
            Command::OverlayUpdate { target_x, target_y, highlight, annotations, .. } => {
                overlay.update(OverlaySpec {
                    target: target_x.zip(target_y),
                    highlight,
                    annotations,
                });
                Response::ok(id, json!({ "updated": true }))
            }
            Command::OverlayAnnotations { annotations, mode } => {
                let count = annotations.len();
                overlay.set_annotations(annotations, mode);
                Response::ok(id, json!({ "updated": true, "count": count }))
            }
            Command::OverlayAudio { level } => {
                if id.is_none() {
                    continue;
                }
                Response::ok(id, json!({ "level": level }))
            }
            Command::SendKey { request, enabled } => {
                if hooks.send_key(request, enabled) {
                    Response::ok(id, json!({}))
                } else {
                    Response::err(id, "Enter unavailable")
                }
            }
            Command::OverlayCapture { enabled } => {
                capture.demo_mode.store(enabled, std::sync::atomic::Ordering::Release);
                theme.allow_capture = enabled;
                overlay.set_theme(theme.clone());
                Response::ok(id, json!({}))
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

    stopping.store(true, std::sync::atomic::Ordering::Release);
    guard.abort();
    capture.stop_stream();
    drop(input_tx);
    drop(snapshot_tx);
    drop(uia_tx);
    let _ = input_worker.join();
    let _ = snapshot_worker.join();
    let _ = uia_worker.join();
    uia.shutdown();
    hooks.stop();
    overlay.stop();
    if let Some(writer) = priority {
        writer.shutdown();
    }
    stdout.shutdown();
}

fn independent_observation(cmd: &Command, gen: Option<u64>) -> bool {
    (gen.is_none() && matches!(cmd, Command::Snapshot { .. }))
        || matches!(cmd, Command::InspectTarget { point: None, prior: None, .. })
}

fn worker_command(
    env: Envelope,
    guard: &InputGuard,
    capture: &CaptureService,
    latest: &mut Option<Ticket>,
    failures: &mut capture::CaptureFailures,
    window_call: Option<&WindowCall>,
) -> Result<serde_json::Value, String> {
    let Envelope {
        gen,
        cmd,
        source_frame,
        lease_id,
        target_token,
        ..
    } = env;

    if let Command::InspectTarget { point, prior, control_type } = cmd {
        guard.check_action_allowed(gen)?;
        let result = target::inspect_as(gen.ok_or("missing instruction")?, point, prior, control_type)?;
        guard.check_action_allowed(gen)?;
        return Ok(result);
    }

    if let Command::AuthorizeTurn {
        max_steps,
        ttl_ms,
        allow_hwnd_change,
    } = cmd
    {
        guard.check_action_allowed(gen)?;
        *latest = None;
        if !privacy::unlocked() {
            return Err(privacy::BLOCKED.into());
        }
        let (fg_hwnd, active_window, active_process) = active_window_info();
        if privacy::frame::protected(fg_hwnd, &active_process) {
            return Err(privacy::BLOCKED.into());
        }
        guard.check_action_allowed(gen)?;
        let g = gen.ok_or("missing instruction")?;
        let steps = max_steps.unwrap_or(16).clamp(1, 64);
        let ttl = Duration::from_millis(ttl_ms.unwrap_or(8_000).clamp(500, 15_000));
        let allow_change = allow_hwnd_change.unwrap_or(false);
        let id = capture.authorize_id(source_frame)?;
        let mut ticket = Ticket::lease(id, g, steps, ttl, fg_hwnd, allow_change);
        if let Some(frame) = source_frame {
            capture.pin_source(&mut ticket, frame)?;
        }
        let stream_age = capture.stream_age_ms(source_frame, fg_hwnd);
        let cursor = stream_age.map(|_| cursor_pos());
        guard.check_action_allowed(gen)?;
        *latest = Some(ticket);
        return Ok(json!({
            "lease_id": id,
            "stream_source": source_frame,
            "stream_age_ms": stream_age,
            "stream_cursor_x": cursor.map(|p| p.0),
            "stream_cursor_y": cursor.map(|p| p.1),
            "frame_id": id,
            "gen": g,
            "foreground_hwnd": fg_hwnd,
            "active_window": active_window,
            "active_process": active_process,
            "max_steps": steps,
            "ttl_ms": ttl.as_millis() as u64,
            "allow_hwnd_change": allow_change,
            "ts_ms": capture::now_ms(),
        }));
    }

    if let Command::Snapshot {
        monitor,
        max_width,
        quality,
        include_windows,
        crop,
        whole_screen,
        lease_steps,
        allow_hwnd_change,
    } = cmd
    {
        if gen.is_some() {
            guard.check_action_allowed(gen)?;
            *latest = None;
        }
        if whole_screen && (gen.is_some() || crop.is_some() || include_windows) {
            return Err(privacy::BLOCKED.into());
        }
        let (frame, ticket) = capture
            .snapshot(
                monitor,
                max_width,
                quality,
                include_windows,
                crop.as_ref(),
                whole_screen,
                gen,
                lease_steps,
                allow_hwnd_change,
            )
            .map_err(|reason| capture.capture_error(&reason, failures))?;
        failures.reset();
        if gen.is_some() {
            guard.check_action_allowed(gen)?;
            *latest = Some(ticket);
        }
        return Ok(json!(frame));
    }

    guard.check_action_allowed(gen)?;
    let token_id = lease_id.or(source_frame);
    let ticket = latest.take().ok_or("planning frame required")?;
    ticket.validate(token_id, gen)?;
    capture.check_ticket(&ticket)?;

    if !privacy::unlocked() {
        return Err(privacy::BLOCKED.into());
    }
    let (fg_hwnd, fg_title, fg_process) = active_window_info();
    if privacy::is_protected_process(&fg_process) {
        return Err(privacy::BLOCKED.into());
    }

    // Enforce foreground HWND binding on pointer/keyboard commands (and foreground arrange)
    // so an unexpected window switch / popup immediately revokes a multi-step lease.
    let checks_foreground = match &cmd {
        Command::FocusWindow { .. } | Command::LaunchApp { .. } => false,
        Command::ArrangeWindow { hwnd, .. } => hwnd.is_none(),
        _ => true,
    };
    if checks_foreground {
        ticket.validate_foreground(fg_hwnd)?;
    }
    if target_token.is_none() && matches!(cmd, Command::Click { .. } | Command::Drag { .. }
        | Command::Stroke { .. } | Command::TypeText { .. } | Command::Press { .. })
    {
        return Err("stale frame: input target required".into());
    }

    if let Some(view) = ticket.planning_view()? {
        view.check_source(source_frame)?;
        if target_token.is_some() && !view.same_window(fg_hwnd, &fg_title, &fg_process) {
            return Err(target::Reason::Window.into());
        }
        let point = match &cmd {
            // Click keeps this crop for the duration of its pointer approach.
            // It performs the same preflight inside input::click.
            Command::Drag { x1, y1, .. } => Some((*x1, *y1)),
            Command::Stroke { points, .. } => points.first().copied(),
            _ => None,
        };
        if point.is_some() {
            view.check(point, None)?;
        }
    }
    let action = Action {
        guard,
        ticket: &ticket,
        target_token,
    };
    let mut focused_hwnd_update: Option<u64> = None;
    let mut is_launch = false;
    let typed = matches!(&cmd, Command::TypeText { .. });

    let response_data = match cmd {
        Command::ReflexEl { rule } => return Ok(reflex::run(rule, &action, capture)),
        Command::Move { x, y, speed } => {
            move_cursor(x, y, CursorSpeed::parse(speed.as_deref()), &action)?;
            json!({})
        }
        Command::Click {
            x,
            y,
            button,
            count,
            speed,
        } => {
            click(
                x,
                y,
                button.as_deref(),
                count.unwrap_or(1),
                CursorSpeed::parse(speed.as_deref()),
                &action,
            )?;
            json!({})
        }
        Command::Drag {
            x1,
            y1,
            x2,
            y2,
            button,
            speed,
        } => {
            drag(
                x1,
                y1,
                x2,
                y2,
                button.as_deref(),
                CursorSpeed::parse(speed.as_deref()),
                &action,
            )?;
            json!({})
        }
        Command::Stroke { points, speed } => {
            stroke(&points, CursorSpeed::parse(speed.as_deref()), &action)?;
            json!({})
        }
        Command::Scroll { x, y, dx, dy } => {
            scroll(x, y, dx, dy, &action)?;
            json!({})
        }
        Command::TypeText { text } => {
            // After typing starts, a failure may mean partial delivery. Never classify it as a
            // stale planning frame that the caller can retry from the beginning.
            type_text(&text, &action, fg_hwnd).map_err(|err| {
                if err == privacy::BLOCKED || err == input::TYPING_UNVERIFIED || target::Rejection::decode(&err).is_some() {
                    err
                } else {
                    "typing_interrupted".to_string()
                }
            })?;
            json!({})
        }
        Command::Press { chord } => {
            press_chord(&chord, &action)?;
            json!({})
        }
        Command::FocusWindow { query, hwnd } => {
            let win = focus_window(query.as_deref(), hwnd, &action, window_call.ok_or("missing focus watchdog")?)?;
            if win.focused {
                focused_hwnd_update = Some(win.hwnd);
            }
            json!(win)
        }
        Command::ArrangeWindow {
            hwnd,
            layout,
            monitor_index,
        } => arrange_window(hwnd, &layout, monitor_index, &action)?,
        Command::LaunchApp { target } => {
            is_launch = true;
            launch_app(&target, &action, window_call.ok_or("missing launch watchdog")?)?
        }
        _ => return Err("unsupported input".into()),
    };

    // Ownership can change between the last batch check and acknowledgement.
    guard.check_action_allowed(gen).map_err(|error| {
        if typed { "typing_interrupted".into() } else { error }
    })?;
    if let Some(mut next_ticket) = ticket.consume_step() {
        let keep = if is_launch {
            next_ticket.allow_hwnd_change
        } else if let Some(new_hwnd) = focused_hwnd_update {
            if !next_ticket.allow_hwnd_change {
                next_ticket.bound_hwnd = Some(new_hwnd);
            }
            true
        } else {
            true
        };
        if keep {
            *latest = Some(next_ticket);
        }
    }
    Ok(response_data)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Duration, Instant};

    #[test]
    fn only_observations_without_an_input_ticket_bypass_the_input_queue() {
        for (request, read_only) in [
            (json!({"cmd":"snapshot","include_windows":true}), true),
            (json!({"cmd":"snapshot","crop":{"x":-20,"y":0,"width":20,"height":10}}), true),
            (json!({"cmd":"snapshot","gen":1}), false),
            (json!({"cmd":"snapshot","gen":1,"lease_steps":8}), false),
            (json!({"cmd":"authorize_turn","gen":2}), false),
            (json!({"cmd":"press","chord":"home"}), false),
            (json!({"cmd":"inspect_target","gen":3}), true),
            (json!({"cmd":"inspect_target","gen":3,"prior":7}), false),
            (json!({"cmd":"inspect_target","gen":3,"point":[-1,12]}), false),
        ] {
            let env: Envelope = serde_json::from_value(request).unwrap();
            assert_eq!(independent_observation(&env.cmd, env.gen), read_only);
        }
    }

    #[test]
    fn legacy_and_unbound_commands_cannot_reach_the_os() {
        let guard = InputGuard::new();
        guard
            .hooks_ready
            .store(true, std::sync::atomic::Ordering::Release);
        guard.begin_acting_for_generation(true, Some(3)).unwrap();
        let capture = CaptureService::new();
        for cmd in [
            json!({"cmd":"press","gen":3,"chord":"a"}),
            json!({"cmd":"reflex_el","gen":3,"rule":{"hwnd":1,"title":"Test","monitor":0,"rect":{"x":2,"y":3,"width":20,"height":20},"element":{"name":"Option","role":"listitem"},"seconds":1,"limit":1}}),
            json!({"cmd":"type_text","text":"demo","source_frame":1}),
            json!({"cmd":"click","x":1,"y":1,"gen":4,"source_frame":1}),
            json!({"cmd":"drag","x1":0,"x2":1,"y1":0,"y2":1,"gen":3,"source_frame":1}),
            json!({"cmd":"stroke","points":[[0,0],[1,1],[2,0]],"speed":"fast","gen":3,"source_frame":1}),
            json!({"cmd":"focus_window","gen":3,"source_frame":1,"query":"demo"}),
            json!({"cmd":"arrange_window","gen":3,"source_frame":1,"layout":"left"}),
            json!({"cmd":"launch_app","gen":3,"source_frame":1,"target":"notepad"}),
            json!({"cmd":"authorize_turn","gen":2}),
            json!({"cmd":"snapshot","gen":2}),
        ] {
            let env: Envelope = serde_json::from_value(cmd).unwrap();
            assert!(worker_command(env, &guard, &capture, &mut None, &mut Default::default(), None).is_err());
        }
        assert!(
            serde_json::from_value::<Envelope>(json!({"cmd":"mouse_down","x":0,"y":0})).is_err()
        );
    }

    #[test]
    fn multi_step_lease_revokes_on_cancel_or_foreground_mismatch() {
        let guard = InputGuard::new();
        guard
            .hooks_ready
            .store(true, std::sync::atomic::Ordering::Release);
        guard.begin_acting_for_generation(true, Some(5)).unwrap();
        let capture = CaptureService::new();

        // Seed a lease bound to an unreachable HWND (0xDEAD_BEEF) so foreground check MUST fail
        // and revoke the lease without touching OS input.
        let mut latest = Some(Ticket::lease(
            99,
            5,
            4,
            Duration::from_secs(5),
            0xDEAD_BEEF,
            false,
        ));
        let press_env: Envelope = serde_json::from_value(json!({
            "cmd": "press",
            "gen": 5,
            "lease_id": 99,
            "chord": "a"
        }))
        .unwrap();
        let err = worker_command(press_env, &guard, &capture, &mut latest, &mut Default::default(), None).unwrap_err();
        assert!(
            err == "foreground_changed" || err == privacy::BLOCKED,
            "unexpected error: {err}"
        );
        assert!(latest.is_none(), "lease must be revoked immediately on mismatch");

        // Cancel immediately blocks any subsequent command even with a valid ticket.
        let mut latest2 = Some(Ticket::lease(100, 5, 4, Duration::from_secs(5), 0, true));
        guard.cancel_for_generation(Some(5));
        let press_env2: Envelope = serde_json::from_value(json!({
            "cmd": "press",
            "gen": 5,
            "lease_id": 100,
            "chord": "a"
        }))
        .unwrap();
        assert!(worker_command(press_env2, &guard, &capture, &mut latest2, &mut Default::default(), None).is_err());
    }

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
    fn non_blocking_emitter_preserves_terminal_hotkey_events_when_stalled_and_isolated_from_frames()
    {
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

        hook_emit(json!({ "event": "hotkey_down", "ts_ms": 1 }));
        {
            let (lock, cv) = &*entered;
            let mut flag = lock.lock().unwrap();
            while !*flag {
                let (next, res) = cv.wait_timeout(flag, Duration::from_secs(2)).unwrap();
                flag = next;
                assert!(
                    !res.timed_out(),
                    "stdout writer thread should have begun writing"
                );
            }
        }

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
        assert!(
            cancel_idx >= 1,
            "hotkey_cancel must arrive after hotkey_down"
        );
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
