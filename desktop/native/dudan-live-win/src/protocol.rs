use serde::{Deserialize, Serialize};

#[derive(Debug, Deserialize)]
pub struct Envelope {
    #[serde(default)]
    pub id: Option<u64>,
    #[serde(default)]
    pub gen: Option<u64>,
    #[serde(default)]
    pub source_frame: Option<u64>,
    #[serde(default)]
    pub lease_id: Option<u64>,
    #[serde(default)]
    pub target_token: Option<u64>,
    #[serde(flatten)]
    pub cmd: Command,
}

#[derive(Debug, Clone, Copy, Default, Deserialize, Serialize, PartialEq, Eq)]
pub struct RectDto {
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
}

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq, Eq)]
pub struct AnnotationElement {
    pub name: String,
    pub control_type: String,
}

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq, Eq)]
pub struct AnnotationDto {
    pub id: String,
    pub kind: String, // circle, box, underline, arrow, callout, pin
    pub group: Option<String>,
    pub element: Option<AnnotationElement>,
    pub anchor_width: Option<i32>,
    pub anchor_height: Option<i32>,
    pub x: i32,
    pub y: i32,
    #[serde(default)]
    pub w: i32,
    #[serde(default)]
    pub h: i32,
    #[serde(default)]
    pub label: Option<String>,
    #[serde(default)]
    pub color_hex: Option<String>,
    #[serde(default)]
    pub anchor_hwnd: Option<i64>,
    #[serde(default)]
    pub rel_x: Option<i32>,
    #[serde(default)]
    pub rel_y: Option<i32>,
    #[serde(default)]
    pub ttl_ms: Option<u64>,
}

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq, Eq)]
pub struct UiElementDto {
    #[serde(default)]
    pub layer: u8,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub ancestor: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub dialog: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<u32>,
    pub id: u32,
    pub name: String,
    pub control_type: String,
    pub rect: RectDto,
    pub center_x: i32,
    pub center_y: i32,
    pub focused: bool,
    pub hwnd: i64,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum Command {
    Ping,
    DesktopUnlocked,
    InspectTarget {
        control_type: Option<String>,
        point: Option<(i32, i32)>,
        prior: Option<u64>,
    },
    InputActivity { session: u64 },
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
    /// Fast lightweight action lease (~1ms foreground metadata check) authorizing a bounded
    /// multi-step batch on `(gen, foreground_hwnd)` without forcing a full JPEG snapshot first.
    #[serde(alias = "input_lease")]
    AuthorizeTurn {
        #[serde(default)]
        max_steps: Option<u32>,
        #[serde(default)]
        ttl_ms: Option<u64>,
        #[serde(default)]
        allow_hwnd_change: Option<bool>,
    },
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
        #[serde(default)]
        crop: Option<RectDto>,
        #[serde(default)]
        whole_screen: bool,
        #[serde(default)]
        lease_steps: Option<u32>,
        #[serde(default)]
        allow_hwnd_change: Option<bool>,
    },
    RingList {
        #[serde(default)]
        limit: Option<usize>,
    },
    RingGet {
        frame_id: u64,
    },
    RingClear,
    ListWindows,
    CursorInfo,
    ListUiElements {
        #[serde(default)]
        hwnd: Option<i64>,
        #[serde(default)]
        focused_only: bool,
        #[serde(default)]
        max_elements: Option<usize>,
        #[serde(default)]
        timeout_ms: Option<u64>,
    },
    FindUiElement {
        #[serde(default)]
        hwnd: Option<i64>,
        query: String,
        #[serde(default)]
        control_type: Option<String>,
        #[serde(default)]
        max_elements: Option<usize>,
        #[serde(default)]
        timeout_ms: Option<u64>,
    },
    ValidateUiElement {
        #[serde(default)]
        hwnd: Option<i64>,
        #[serde(default)]
        x: Option<i32>,
        #[serde(default)]
        y: Option<i32>,
        #[serde(default)]
        name: Option<String>,
        #[serde(default)]
        control_type: Option<String>,
        #[serde(default)]
        timeout_ms: Option<u64>,
    },
    ReflexEl {
        rule: crate::reflex::Rule,
    },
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
    Stroke {
        points: Vec<(i32, i32)>,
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
        #[serde(default)]
        query: Option<String>,
        #[serde(default)]
        hwnd: Option<i64>,
    },
    ArrangeWindow {
        #[serde(default)]
        hwnd: Option<i64>,
        layout: String,
        #[serde(default)]
        monitor_index: Option<i32>,
    },
    LaunchApp {
        target: String,
    },
    OverlayUpdate {
        #[serde(default)]
        target_x: Option<i32>,
        #[serde(default)]
        target_y: Option<i32>,
        #[serde(default)]
        highlight: Option<RectDto>,
        #[serde(default)]
        annotations: Option<Vec<AnnotationDto>>,
    },
    OverlayAnnotations {
        #[serde(default)]
        annotations: Vec<AnnotationDto>,
        #[serde(default)]
        mode: Option<String>,
    },
    OverlayAudio {
        level: f32,
    },
    SendKey { request: u64, enabled: bool },
    OverlayCapture { enabled: bool },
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

#[derive(Debug, Clone, Serialize, Hash)]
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
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub tile_hashes: Vec<u32>,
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
    pub masked_regions: usize,
    pub whole_screen: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub windows: Option<Vec<crate::window_catalog::Entry>>,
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
    #[serde(flatten)]
    pub rejection: Option<crate::target::Rejection>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<serde_json::Value>,
}

impl Response {
    pub fn ok(id: Option<u64>, data: serde_json::Value) -> Self {
        Self {
            id,
            ok: true,
            error: None,
            rejection: None,
            data: Some(data),
        }
    }

    pub fn err(id: Option<u64>, msg: impl Into<String>) -> Self {
        let msg = msg.into();
        let rejection = crate::target::Rejection::decode(&msg);
        Self {
            id,
            ok: false,
            error: Some(if rejection.is_some() { crate::target::STALE.into() } else { msg }),
            rejection,
            data: None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn focused_read_is_opt_in() {
        for expected in [false, true] {
            let mut request = serde_json::json!({ "cmd": "list_ui_elements", "hwnd": 123 });
            if expected {
                request["focused_only"] = true.into();
            }
            let Command::ListUiElements { focused_only, .. } =
                serde_json::from_value(request).unwrap()
            else {
                panic!("unexpected command");
            };
            assert_eq!(focused_only, expected);
        }
    }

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

    #[test]
    fn ui_element_dto_round_trips_expected_json_shape() {
        let el = UiElementDto {
            layer: 1, dialog: "Review".into(), ancestor: "Choices".into(), runtime_id: Some(7),
            id: 7,
            name: "Submit".into(),
            control_type: "button".into(),
            rect: RectDto {
                x: 100,
                y: 200,
                width: 80,
                height: 32,
            },
            center_x: 140,
            center_y: 216,
            focused: true,
            hwnd: 0x1234,
        };
        let wire = serde_json::to_value(&el).unwrap();
        assert_eq!(wire["id"], 7);
        assert_eq!(wire["name"], "Submit");
        assert_eq!(wire["control_type"], "button");
        assert_eq!(wire["rect"]["x"], 100);
        assert_eq!(wire["rect"]["width"], 80);
        assert_eq!(wire["center_x"], 140);
        assert_eq!(wire["center_y"], 216);
        assert_eq!(wire["focused"], true);
        assert_eq!(wire["hwnd"], 0x1234);
        let parsed: UiElementDto = serde_json::from_value(wire).unwrap();
        assert_eq!(parsed, el);
    }

    #[test]
    fn new_commands_deserialize_with_backward_compatible_defaults() {
        let auth: Envelope = serde_json::from_str(
            r#"{"id":1,"gen":5,"cmd":"authorize_turn","max_steps":8,"ttl_ms":6000}"#,
        )
        .unwrap();
        assert!(matches!(
            auth.cmd,
            Command::AuthorizeTurn {
                max_steps: Some(8),
                ttl_ms: Some(6000),
                allow_hwnd_change: None
            }
        ));

        let lease_alias: Envelope =
            serde_json::from_str(r#"{"id":2,"gen":5,"cmd":"input_lease"}"#).unwrap();
        assert!(matches!(lease_alias.cmd, Command::AuthorizeTurn { .. }));

        let focus_legacy: Envelope =
            serde_json::from_str(r#"{"cmd":"focus_window","query":"chrome"}"#).unwrap();
        assert!(matches!(
            focus_legacy.cmd,
            Command::FocusWindow {
                query: Some(_),
                hwnd: None
            }
        ));

        let focus_hwnd: Envelope =
            serde_json::from_str(r#"{"cmd":"focus_window","hwnd":999}"#).unwrap();
        assert!(matches!(
            focus_hwnd.cmd,
            Command::FocusWindow {
                query: None,
                hwnd: Some(999)
            }
        ));

        let arrange: Envelope = serde_json::from_str(
            r#"{"cmd":"arrange_window","layout":"left","monitor_index":1}"#,
        )
        .unwrap();
        assert!(matches!(
            arrange.cmd,
            Command::ArrangeWindow {
                hwnd: None,
                monitor_index: Some(1),
                ..
            }
        ));

        let launch: Envelope =
            serde_json::from_str(r#"{"cmd":"launch_app","target":"https://github.com"}"#).unwrap();
        assert!(matches!(launch.cmd, Command::LaunchApp { .. }));

        let ann: Envelope = serde_json::from_str(
            r#"{"cmd":"overlay_annotations","annotations":[{"id":"a1","kind":"circle","x":10,"y":20,"w":40,"h":40,"anchor_hwnd":123,"rel_x":5,"rel_y":6,"ttl_ms":5000}]}"#,
        )
        .unwrap();
        assert!(matches!(ann.cmd, Command::OverlayAnnotations { .. }));

        let ring_clear: Envelope = serde_json::from_str(r#"{"cmd":"ring_clear"}"#).unwrap();
        assert!(matches!(ring_clear.cmd, Command::RingClear));

        let snap: Envelope = serde_json::from_str(
            r#"{"cmd":"snapshot","crop":{"x":10,"y":20,"width":400,"height":300}}"#,
        )
        .unwrap();
        assert!(matches!(snap.cmd, Command::Snapshot { crop: Some(_), .. }));
    }
}
