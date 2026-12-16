use serde::{Deserialize, Serialize};

#[derive(Debug, Deserialize)]
pub struct Envelope {
    #[serde(default)]
    pub id: Option<u64>,
    #[serde(default)]
    pub gen: Option<u64>,
    pub source_frame: Option<u64>,
    #[serde(flatten)]
    pub cmd: Command,
}

#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct RectDto {
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum Command {
    Ping,
    DesktopUnlocked,
    Configure {
        #[serde(default)]
        hotkey: Option<String>,
        #[serde(default)]
        overlay_ink: Option<u32>,
        #[serde(default)]
        overlay_bg: Option<u32>,
        #[serde(default)]
        overlay_accent: Option<u32>,
    },
    SetActing {
        acting: bool,
    },
    Cancel,
    StartStream {
        #[serde(default = "default_max_width")]
        max_width: u32,
        #[serde(default = "default_quality")]
        quality: u8,
        #[serde(default = "default_interval_ms")]
        interval_ms: u64,
        #[serde(default = "default_ring_seconds")]
        ring_seconds: u64,
    },
    StopStream,
    Snapshot {
        #[serde(default)]
        monitor: Option<usize>,
        #[serde(default = "default_max_width")]
        max_width: u32,
        #[serde(default = "default_quality")]
        quality: u8,
        #[serde(default)]
        include_windows: bool,
    },
    RingList {
        #[serde(default)]
        limit: Option<usize>,
    },
    RingGet {
        frame_id: u64,
    },
    ListWindows,
    CursorInfo,
    Move {
        x: i32,
        y: i32,
        #[serde(default)]
        speed: Option<String>,
    },
    Click {
        x: i32,
        y: i32,
        #[serde(default)]
        button: Option<String>,
        #[serde(default)]
        count: Option<u32>,
        #[serde(default)]
        speed: Option<String>,
    },
    Drag {
        x1: i32,
        y1: i32,
        x2: i32,
        y2: i32,
        #[serde(default)]
        button: Option<String>,
        #[serde(default)]
        speed: Option<String>,
    },
    Scroll {
        #[serde(default)]
        x: Option<i32>,
        #[serde(default)]
        y: Option<i32>,
        #[serde(default)]
        dx: i32,
        #[serde(default)]
        dy: i32,
    },
    TypeText {
        text: String,
    },
    Press {
        chord: String,
    },
    FocusWindow {
        query: String,
    },
    OverlayUpdate {
        state: String,
        #[serde(default)]
        caption: Option<String>,
        #[serde(default)]
        target_x: Option<i32>,
        #[serde(default)]
        target_y: Option<i32>,
        #[serde(default)]
        from_x: Option<i32>,
        #[serde(default)]
        from_y: Option<i32>,
        #[serde(default)]
        highlight: Option<RectDto>,
        #[serde(default)]
        countdown_ms: Option<u64>,
        #[serde(default)]
        countdown_total_ms: Option<u64>,
        #[serde(default)]
        monitor: Option<usize>,
        #[serde(default)]
        sub_pill: Option<String>,
        #[serde(default)]
        bubble_text: Option<String>,
        #[serde(default)]
        bubble_typing: Option<bool>,
    },
    OverlayAudio {
        level: f32,
    },
    OverlayClear,
    Shutdown,
}

fn default_max_width() -> u32 {
    1280
}
fn default_quality() -> u8 {
    78
}
fn default_interval_ms() -> u64 {
    250
}
fn default_ring_seconds() -> u64 {
    300
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct MonitorInfo {
    pub index: usize,
    pub primary: bool,
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
    pub name: String,
    pub dpi_x: u32,
    pub dpi_y: u32,
    pub scale_percent: u32,
}

#[derive(Debug, Clone, Serialize)]
pub struct WindowInfo {
    #[allow(dead_code)]
    #[serde(skip)]
    pub pid: u32,
    pub hwnd: u64,
    pub title: String,
    pub process: String,
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
    pub monitor_index: usize,
    pub focused: bool,
    pub minimized: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct FramePayload {
    pub foreground_hwnd: u64,
    pub frame_id: u64,
    pub ts_ms: u64,
    pub monitor_index: usize,
    pub origin_x: i32,
    pub origin_y: i32,
    pub screen_width: i32,
    pub screen_height: i32,
    pub image_width: u32,
    pub image_height: u32,
    pub active_window: String,
    pub active_process: String,
    pub cursor_x: i32,
    pub cursor_y: i32,
    pub hash: String,
    pub capture_ms: u64,
    pub backend: String,
    pub jpeg_b64: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub windows: Option<Vec<WindowInfo>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub monitors: Option<Vec<MonitorInfo>>,
}

#[derive(Debug, Clone, Serialize)]
pub struct RingMeta {
    pub frame_id: u64,
    pub ts_ms: u64,
    pub monitor_index: usize,
    pub active_window: String,
    pub active_process: String,
    pub image_width: u32,
    pub image_height: u32,
    pub bytes: usize,
}

#[derive(Debug, Serialize)]
pub struct Response {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id: Option<u64>,
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<serde_json::Value>,
}

impl Response {
    pub fn ok(id: Option<u64>, data: serde_json::Value) -> Self {
        Self {
            id,
            ok: true,
            error: None,
            data: Some(data),
        }
    }

    pub fn err(id: Option<u64>, msg: impl Into<String>) -> Self {
        Self {
            id,
            ok: false,
            error: Some(msg.into()),
            data: None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn window_info_serializes_title_and_process_without_pid() {
        let window = WindowInfo {
            hwnd: 1,
            pid: 2,
            title: "Zen Browser".into(),
            process: "zen.exe".into(),
            x: 0,
            y: 0,
            width: 300,
            height: 200,
            monitor_index: 0,
            focused: true,
            minimized: false,
        };
        let wire = serde_json::to_value(window).unwrap();
        assert_eq!(wire["title"], "Zen Browser");
        assert_eq!(wire["process"], "zen.exe");
        assert!(wire.get("pid").is_none());
    }
}
