mod capture;
mod hooks;
mod input;
mod overlay;
mod protocol;

use std::io::{self, BufRead, Write};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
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

fn write_json_line(out: &Mutex<io::Stdout>, value: &serde_json::Value) {
    if let Ok(mut guard) = out.lock() {
        let _ = serde_json::to_writer(&mut *guard, value);
        let _ = guard.write_all(b"\n");
        let _ = guard.flush();
    }
}

fn main() {
    unsafe {
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }

    let stdout = Arc::new(Mutex::new(io::stdout()));
    let emit: EventEmitter = {
        let out = Arc::clone(&stdout);
        Arc::new(move |val: serde_json::Value| write_json_line(&out, &val))
    };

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
        let stdout = Arc::clone(&stdout);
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
                    write_json_line(&stdout, &json!(response));
                }
            })
            .expect("spawn input worker")
    };

    let (vx, vy, vw, vh) = virtual_desktop_bounds();
    emit(json!({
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
                write_json_line(&stdout, &json!(Response::err(None, format!("bad json: {e}"))));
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
                write_json_line(&stdout, &json!(Response::ok(id, json!({ "bye": true }))));
                break;
            }
        };
        write_json_line(&stdout, &json!(response));
    }

    guard.abort();
    drop(input_tx);
    let _ = input_worker.join();
    capture.stop_stream();
    overlay.stop();
    hooks.stop();
}
