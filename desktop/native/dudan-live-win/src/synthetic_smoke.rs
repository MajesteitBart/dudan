//! A separate JSONL endpoint. Never construct desktop services or forward commands to them.
use crate::protocol::{Command, Envelope, FramePayload, MonitorInfo, Response};
use crate::StdoutWriter;
use base64::{engine::general_purpose::STANDARD, Engine};
use jpeg_encoder::{ColorType, Encoder};
use serde_json::json;
use std::io::{self, BufRead};
use std::time::{SystemTime, UNIX_EPOCH};

pub fn run(control_thread: Option<u32>) {
    let stdout = StdoutWriter::spawn_stdout();
    let monitor = MonitorInfo {
        index: 0,
        primary: true,
        x: -64,
        y: 0,
        width: 64,
        height: 32,
        name: "Synthetic".into(),
        dpi_x: 96,
        dpi_y: 96,
        scale_percent: 100,
    };
    stdout.send(json!({
        "event": "ready", "version": env!("CARGO_PKG_VERSION"), "guard_version": 1,
        "control_thread": control_thread,
        "fixture": "dudan-synthetic-smoke-v1",
        "capabilities": ["frame_privacy"],
        "virtual_screen": {"x": monitor.x, "y": monitor.y, "width": monitor.width, "height": monitor.height},
        "monitors": [&monitor],
    }));
    let mut frame_id = 0;
    for line in io::stdin().lock().lines().map_while(Result::ok) {
        if line.trim().is_empty() {
            continue;
        }
        let env: Envelope = match serde_json::from_str(&line) {
            Ok(env) => env,
            Err(e) => {
                stdout.send(json!(Response::err(None, format!("bad json: {e}"))));
                continue;
            }
        };
        let id = env.id;
        let response = match env.cmd {
            Command::Ping => Response::ok(
                id,
                json!({"version": env!("CARGO_PKG_VERSION"), "monitors": [&monitor]}),
            ),
            Command::Snapshot {
                monitor: None | Some(0),
                max_width,
                quality,
                include_windows,
                ..
            } => {
                frame_id += 1;
                match frame(&monitor, frame_id, max_width, quality, include_windows) {
                    Ok(data) => Response::ok(id, json!(data)),
                    Err(e) => Response::err(id, e.to_string()),
                }
            }
            Command::RingList { .. } => Response::ok(id, json!({"frames": []})),
            Command::RingGet { .. } => Response::err(id, "frame not found"),
            Command::RingClear => Response::ok(id, json!({"cleared": true})),
            Command::Shutdown => {
                stdout.send(json!(Response::ok(id, json!({"bye": true}))));
                break;
            }
            _ => Response::err(id, "disabled in synthetic smoke mode"),
        };
        stdout.send(json!(response));
    }
    stdout.shutdown();
}

pub(crate) fn frame(
    mon: &MonitorInfo,
    id: u64,
    max_width: u32,
    quality: u8,
    include_windows: bool,
) -> Result<FramePayload, jpeg_encoder::EncodingError> {
    let width = max_width.clamp(1, mon.width as u32) as u16;
    let height = (width / 2).max(1);
    let rgb = [24, 96, 180].repeat(usize::from(width) * usize::from(height));
    let mut jpeg = Vec::new();
    Encoder::new(&mut jpeg, quality.clamp(1, 100)).encode(&rgb, width, height, ColorType::Rgb)?;
    Ok(FramePayload {
        tile_hashes: crate::capture::tile_hashes(&rgb, width.into(), height.into()),
        foreground_hwnd: 42,
        frame_id: id,
        ts_ms: SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64,
        monitor_index: mon.index,
        origin_x: mon.x,
        origin_y: mon.y,
        screen_width: mon.width,
        screen_height: mon.height,
        image_width: width.into(),
        image_height: height.into(),
        active_window: String::new(),
        active_process: String::new(),
        cursor_x: -32,
        cursor_y: 16,
        capture_ms: 0,
        hash: "ab".repeat(32),
        backend: "foreground".into(),
        jpeg_b64: STANDARD.encode(jpeg),
        masked_regions: 0,
        whole_screen: false,
        windows: None,
        monitors: include_windows.then(|| vec![mon.clone()]),
    })
}
