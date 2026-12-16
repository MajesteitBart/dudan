use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::Arc;
use std::thread;
use std::time::Instant;

use windows::core::w;
use windows::Win32::Foundation::{COLORREF, HINSTANCE, HWND, LPARAM, LRESULT, POINT, RECT, SIZE, WPARAM};
use windows::Win32::Graphics::Gdi::{
    CreateCompatibleDC, CreateDIBSection, CreateFontW, DeleteDC, DeleteObject, DrawTextW, GetDC,
    ReleaseDC, SelectObject, SetBkMode, SetTextColor, AC_SRC_ALPHA, AC_SRC_OVER, BITMAPINFO,
    BITMAPINFOHEADER, BI_RGB, BLENDFUNCTION, CLEARTYPE_QUALITY, CLIP_DEFAULT_PRECIS,
    DEFAULT_CHARSET, DIB_RGB_COLORS, DT_CALCRECT, DT_LEFT, DT_NOPREFIX, DT_SINGLELINE, DT_VCENTER,
    FF_DONTCARE, FW_BOLD, FW_SEMIBOLD, HBITMAP, HDC, HFONT, HGDIOBJ, OUT_DEFAULT_PRECIS,
    TRANSPARENT,
};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetMessageW, GetWindowRect,
    IsIconic, IsWindow, IsWindowVisible, KillTimer, PostMessageW, PostQuitMessage, RegisterClassW,
    SetTimer, SetWindowDisplayAffinity, ShowWindow, TranslateMessage, UpdateLayeredWindow, MSG,
    SW_HIDE, SW_SHOWNOACTIVATE, ULW_ALPHA, WDA_EXCLUDEFROMCAPTURE, WM_APP, WM_QUIT, WM_TIMER,
    WNDCLASSW, WS_EX_LAYERED, WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW, WS_EX_TOPMOST,
    WS_EX_TRANSPARENT, WS_POPUP,
};

use crate::capture::{enumerate_monitors, monitor_for_point};
use crate::input::{cursor_pos, ClickButton, InputGuard, RippleEvent, TrailPoint};
use crate::protocol::{AnnotationDto, MonitorInfo, RectDto};

const WM_OVERLAY_UPDATE: u32 = WM_APP + 7;
const TIMER_ANIM_ID: usize = 1;
const ANIM_INTERVAL_MS: u32 = 16; // ~60 fps while visible; killed when idle (0% CPU at rest)
const RIPPLE_LIFETIME_SECS: f32 = 0.48;
const TRAIL_LIFETIME_SECS: f32 = 0.18;
const MAX_ANNOTATIONS: usize = 32;

// Dudan signature brand palette (from dudan_mark.png & dudan-app-icon.png)
const DUDAN_MIDNIGHT: u32 = 0x0B1020;
const DUDAN_COBALT: u32 = 0x3B82F6;
const DUDAN_VIOLET: u32 = 0x8B5CF6;
const DUDAN_INDIGO_RIM: u32 = 0x6366F1;
const DUDAN_LAVENDER_WHITE: u32 = 0xEEF0FF;

fn typing_linger_secs(text: &str) -> f32 {
    let chars = text.chars().count() as f32;
    (2.2 + chars * 0.058).clamp(2.4, 7.2)
}

pub fn parse_color_hex(raw: Option<&str>, fallback: u32) -> u32 {
    let Some(s) = raw else {
        return fallback;
    };
    let clean = s
        .trim()
        .trim_start_matches('#')
        .trim_start_matches("0x")
        .trim_start_matches("0X");
    if clean.len() == 6 {
        u32::from_str_radix(clean, 16).unwrap_or(fallback)
    } else if clean.len() == 8 {
        // Accept RRGGBBAA or AARRGGBB -> take top 6 hex digits if RRGGBBAA-like, fallback safe
        u32::from_str_radix(&clean[..6], 16).unwrap_or(fallback)
    } else {
        fallback
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct WindowAnchorState {
    pub exists: bool,
    pub visible: bool,
    pub minimized: bool,
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

/// Pure position resolver for desktop annotations. When `anchor_hwnd` is set, dynamically
/// computes `(win_rect.left + rel_x, win_rect.top + rel_y)` and returns `None` when the
/// anchored window is closed, invisible, or minimized.
pub fn resolve_annotation_position(
    ann: &AnnotationDto,
    anchor: Option<WindowAnchorState>,
) -> Option<(i32, i32)> {
    if ann.anchor_hwnd.is_some_and(|h| h != 0) {
        let st = anchor?;
        if !st.exists || !st.visible || st.minimized {
            return None;
        }
        let rx = ann.rel_x.unwrap_or(0);
        let ry = ann.rel_y.unwrap_or(0);
        Some((st.left.saturating_add(rx), st.top.saturating_add(ry)))
    } else {
        Some((ann.x, ann.y))
    }
}

unsafe fn query_window_anchor_state(hwnd_raw: i64) -> WindowAnchorState {
    if hwnd_raw <= 0 {
        return WindowAnchorState {
            exists: false,
            visible: false,
            minimized: false,
            left: 0,
            top: 0,
            right: 0,
            bottom: 0,
        };
    }
    let hwnd = HWND(hwnd_raw as usize as *mut std::ffi::c_void);
    if !IsWindow(Some(hwnd)).as_bool() {
        return WindowAnchorState {
            exists: false,
            visible: false,
            minimized: false,
            left: 0,
            top: 0,
            right: 0,
            bottom: 0,
        };
    }
    let visible = IsWindowVisible(hwnd).as_bool();
    let minimized = IsIconic(hwnd).as_bool();
    let mut rect = RECT::default();
    let got_rect = GetWindowRect(hwnd, &mut rect).is_ok();
    WindowAnchorState {
        exists: true,
        visible: visible && got_rect,
        minimized,
        left: rect.left,
        top: rect.top,
        right: rect.right,
        bottom: rect.bottom,
    }
}

#[derive(Clone, Debug)]
struct LiveAnnotation {
    dto: AnnotationDto,
    created_at: Instant,
}

#[derive(Clone, Debug)]
struct ResolvedAnnotation {
    kind: String,
    x: i32,
    y: i32,
    w: i32,
    h: i32,
    label: Option<String>,
    color: u32,
    alpha: f32,
}

impl ResolvedAnnotation {
    fn intersects_monitor(&self, mon: &MonitorInfo) -> bool {
        let pad = 260;
        let x0 = self.x.min(self.x.saturating_add(self.w)) - pad;
        let x1 = self.x.max(self.x.saturating_add(self.w)) + pad;
        let y0 = self.y.min(self.y.saturating_add(self.h)) - pad;
        let y1 = self.y.max(self.y.saturating_add(self.h)) + pad;
        x1 >= mon.x && x0 <= mon.x + mon.width && y1 >= mon.y && y0 <= mon.y + mon.height
    }
}

#[derive(Clone, Debug)]
pub struct OverlayTheme {
    pub ink_rgb: u32,
    pub bg_rgb: u32,
    pub accent_rgb: u32,
}

impl Default for OverlayTheme {
    fn default() -> Self {
        Self {
            ink_rgb: 0xF3F5F8,
            bg_rgb: 0x12151C,
            accent_rgb: 0x0285FF,
        }
    }
}

#[derive(Clone, Debug)]
pub struct OverlaySpec {
    pub state: String,
    pub caption: String,
    pub target: Option<(i32, i32)>,
    pub from: Option<(i32, i32)>,
    pub highlight: Option<RectDto>,
    pub countdown_ms: Option<u64>,
    pub countdown_total_ms: Option<u64>,
    pub monitor: Option<usize>,
    pub sub_pill: Option<String>,
    pub bubble_text: Option<String>,
    pub bubble_typing: Option<bool>,
    pub annotations: Option<Vec<AnnotationDto>>,
    pub toast_title: Option<String>,
    pub toast_body: Option<String>,
    pub toast_badge: Option<String>,
    pub active_rules: Option<Vec<String>>,
    pub mic_paused: Option<bool>,
}

enum OverlayMsg {
    SetTheme(OverlayTheme),
    Update(OverlaySpec),
    Annotations {
        annotations: Vec<AnnotationDto>,
        mode: Option<String>,
    },
    Nudge,
    Clear,
    Shutdown,
}

#[derive(Clone)]
pub struct OverlayNudger {
    tx: Sender<OverlayMsg>,
    hwnd_raw: usize,
}

impl OverlayNudger {
    pub fn nudge(&self) {
        let _ = self.tx.send(OverlayMsg::Nudge);
        if self.hwnd_raw != 0 {
            unsafe {
                let hwnd = HWND(self.hwnd_raw as *mut std::ffi::c_void);
                let _ = PostMessageW(Some(hwnd), WM_OVERLAY_UPDATE, WPARAM(0), LPARAM(0));
            }
        }
    }
}

pub struct OverlayHandle {
    tx: Sender<OverlayMsg>,
    hwnd_raw: usize,
    audio_bits: Arc<AtomicU32>,
    join: Option<thread::JoinHandle<()>>,
}

unsafe fn create_overlay_hwnd(hinst: HINSTANCE) -> HWND {
    let hwnd = CreateWindowExW(
        WS_EX_LAYERED
            | WS_EX_TRANSPARENT
            | WS_EX_NOACTIVATE
            | WS_EX_TOPMOST
            | WS_EX_TOOLWINDOW,
        w!("DudanLiveOverlayClass"),
        w!("Dudan Live Overlay"),
        WS_POPUP,
        0,
        0,
        1,
        1,
        None,
        None,
        Some(hinst),
        None,
    )
    .unwrap_or_default();

    // Critical: exclude EVERY overlay HWND from screen capture so planners never see
    // our orb, pills, annotations, toasts, typing bubble, cursor badge, ripples, or edge glow.
    // Exclude from screen capture by default so snapshots never see Dudan's own overlay.
    // Opt-in demo recordings can set DUDAN_LIVE_ALLOW_CAPTURE_OVERLAY=1 to capture the live overlay on video.
    if !hwnd.0.is_null() && std::env::var("DUDAN_LIVE_ALLOW_CAPTURE_OVERLAY").as_deref() != Ok("1") {
        let _ = SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE);
    }
    hwnd
}

impl OverlayHandle {
    pub fn start(guard: Arc<InputGuard>) -> Self {
        let (tx, rx) = mpsc::channel::<OverlayMsg>();
        let (ready_tx, ready_rx) = mpsc::channel::<usize>();
        let audio_bits = Arc::new(AtomicU32::new(0.0f32.to_bits()));
        let audio_reader = Arc::clone(&audio_bits);

        let join = thread::Builder::new()
            .name("dudan-live-overlay".to_string())
            .spawn(move || unsafe {
                let hinst: HINSTANCE = GetModuleHandleW(None).unwrap_or_default().into();
                let class_name = w!("DudanLiveOverlayClass");
                let wc = WNDCLASSW {
                    lpfnWndProc: Some(wnd_proc),
                    hInstance: hinst,
                    lpszClassName: class_name,
                    ..Default::default()
                };
                let _ = RegisterClassW(&wc);

                let hwnd = create_overlay_hwnd(hinst);
                let _ = ready_tx.send(hwnd.0 as usize);
                let mut runner = OverlayRunner::new(hinst, hwnd, guard, audio_reader);
                let mut msg = MSG::default();

                while GetMessageW(&mut msg, None, 0, 0).as_bool() {
                    if msg.message == WM_OVERLAY_UPDATE {
                        let mut should_render = false;
                        while let Ok(item) = rx.try_recv() {
                            match item {
                                OverlayMsg::SetTheme(t) => {
                                    runner.theme = t;
                                    if runner.is_active() {
                                        should_render = true;
                                    }
                                }
                                OverlayMsg::Update(spec) => {
                                    runner.apply_spec(spec);
                                    should_render = true;
                                }
                                OverlayMsg::Annotations { annotations, mode } => {
                                    runner.apply_annotations(annotations, mode.as_deref());
                                    should_render = true;
                                }
                                OverlayMsg::Nudge => {
                                    runner.ingest_motion();
                                    should_render = true;
                                }
                                OverlayMsg::Clear => {
                                    runner.clear();
                                    should_render = false;
                                }
                                OverlayMsg::Shutdown => {
                                    runner.shutdown();
                                    if !hwnd.0.is_null() {
                                        let _ = DestroyWindow(hwnd);
                                    }
                                    PostQuitMessage(0);
                                    should_render = false;
                                    break;
                                }
                            }
                        }
                        if should_render {
                            runner.tick_and_render();
                        }
                    } else if msg.message == WM_TIMER && msg.wParam.0 == TIMER_ANIM_ID {
                        runner.tick_and_render();
                    } else {
                        let _ = TranslateMessage(&msg);
                        DispatchMessageW(&msg);
                    }
                }
                runner.shutdown();
            })
            .expect("spawn overlay thread");

        let hwnd_raw = ready_rx.recv().unwrap_or(0);
        Self {
            tx,
            hwnd_raw,
            audio_bits,
            join: Some(join),
        }
    }

    fn wake(&self) {
        if self.hwnd_raw != 0 {
            unsafe {
                let hwnd = HWND(self.hwnd_raw as *mut std::ffi::c_void);
                let _ = PostMessageW(Some(hwnd), WM_OVERLAY_UPDATE, WPARAM(0), LPARAM(0));
            }
        }
    }

    pub fn set_theme(&self, theme: OverlayTheme) {
        let _ = self.tx.send(OverlayMsg::SetTheme(theme));
        self.wake();
    }

    pub fn update(&self, spec: OverlaySpec) {
        let _ = self.tx.send(OverlayMsg::Update(spec));
        self.wake();
    }

    pub fn set_annotations(&self, annotations: Vec<AnnotationDto>, mode: Option<String>) {
        let _ = self.tx.send(OverlayMsg::Annotations { annotations, mode });
        self.wake();
    }

    pub fn set_audio_level(&self, level: f32) {
        let clamped = if level.is_finite() {
            level.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.audio_bits.store(clamped.to_bits(), Ordering::Relaxed);
    }

    pub fn nudger(&self) -> OverlayNudger {
        OverlayNudger {
            tx: self.tx.clone(),
            hwnd_raw: self.hwnd_raw,
        }
    }

    pub fn nudge(&self) {
        let _ = self.tx.send(OverlayMsg::Nudge);
        self.wake();
    }

    pub fn clear(&self) {
        self.audio_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
        let _ = self.tx.send(OverlayMsg::Clear);
        self.wake();
    }

    pub fn stop(mut self) {
        let _ = self.tx.send(OverlayMsg::Shutdown);
        if self.hwnd_raw != 0 {
            unsafe {
                let hwnd = HWND(self.hwnd_raw as *mut std::ffi::c_void);
                let _ = PostMessageW(Some(hwnd), WM_OVERLAY_UPDATE, WPARAM(0), LPARAM(0));
                let _ = PostMessageW(Some(hwnd), WM_QUIT, WPARAM(0), LPARAM(0));
            }
        }
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
    }
}

unsafe extern "system" fn wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    DefWindowProcW(hwnd, msg, wparam, lparam)
}

fn state_accent_color(state: &str, accent: u32) -> u32 {
    match state {
        "waiting" => 0xFFFFFF,   // clean frosted white
        "listening" => 0xF59E0B, // warm amber while voice is captured
        "thinking" => 0x38BDF8,  // sky
        "working" | "acting" => accent,
        "confirm" => 0xF97316,   // warning orange
        "error" => 0xEF4444,     // coral red
        "done" => 0x22C55E,      // emerald
        _ => accent,
    }
}

fn ripple_color(button: ClickButton, accent: u32) -> u32 {
    match button {
        ClickButton::Left => accent,
        ClickButton::Right => 0xA855F7,
        ClickButton::Middle => 0x38BDF8,
    }
}

fn has_presence_orb(state: &str) -> bool {
    matches!(state, "working" | "acting" | "thinking" | "confirm")
}

fn is_waveform_state(state: &str) -> bool {
    matches!(state, "waiting" | "listening")
}

#[derive(Clone, Copy, Debug)]
struct DirtyRect {
    x0: i32,
    y0: i32,
    x1: i32,
    y1: i32,
}

struct LayeredSurface {
    w: i32,
    h: i32,
    mem_dc: HDC,
    hbm: HBITMAP,
    old_bm: HGDIOBJ,
    bits: *mut u8,
    px_len: usize,
    dirty: Vec<DirtyRect>,
}

impl LayeredSurface {
    unsafe fn create(w: i32, h: i32) -> Option<Self> {
        let w = w.max(1);
        let h = h.max(1);
        let screen_dc = GetDC(None);
        let mem_dc = CreateCompatibleDC(Some(screen_dc));
        let _ = ReleaseDC(None, screen_dc);
        if mem_dc.0.is_null() {
            return None;
        }
        let bmi = BITMAPINFO {
            bmiHeader: BITMAPINFOHEADER {
                biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                biWidth: w,
                biHeight: -h,
                biPlanes: 1,
                biBitCount: 32,
                biCompression: BI_RGB.0,
                ..Default::default()
            },
            ..Default::default()
        };
        let mut bits: *mut std::ffi::c_void = std::ptr::null_mut();
        let Ok(hbm) = CreateDIBSection(Some(mem_dc), &bmi, DIB_RGB_COLORS, &mut bits, None, 0)
        else {
            let _ = DeleteDC(mem_dc);
            return None;
        };
        if bits.is_null() {
            let _ = DeleteObject(hbm.into());
            let _ = DeleteDC(mem_dc);
            return None;
        }
        let old_bm = SelectObject(mem_dc, hbm.into());
        let px_len = (w as usize) * (h as usize) * 4;
        std::ptr::write_bytes(bits as *mut u8, 0, px_len);
        Some(Self {
            w,
            h,
            mem_dc,
            hbm,
            old_bm,
            bits: bits as *mut u8,
            px_len,
            dirty: Vec::with_capacity(64),
        })
    }

    unsafe fn clear_dirty(&mut self) {
        if self.dirty.is_empty() {
            return;
        }
        let px = std::slice::from_raw_parts_mut(self.bits, self.px_len);
        let stride = (self.w as usize) * 4;
        for r in self.dirty.drain(..) {
            let x0 = r.x0.clamp(0, self.w - 1) as usize;
            let x1 = r.x1.clamp(0, self.w - 1) as usize;
            let y0 = r.y0.clamp(0, self.h - 1) as usize;
            let y1 = r.y1.clamp(0, self.h - 1) as usize;
            if x0 > x1 || y0 > y1 {
                continue;
            }
            let row_bytes = (x1 - x0 + 1) * 4;
            let col_off = x0 * 4;
            for y in y0..=y1 {
                let start = y * stride + col_off;
                px[start..start + row_bytes].fill(0);
            }
        }
    }

    unsafe fn as_canvas(&mut self) -> Canvas<'_> {
        let px = std::slice::from_raw_parts_mut(self.bits, self.px_len);
        Canvas {
            w: self.w,
            h: self.h,
            px,
            dirty: &mut self.dirty,
        }
    }

    unsafe fn present(&self, hwnd: HWND, dst_x: i32, dst_y: i32) {
        let screen_dc = GetDC(None);
        let dst = POINT { x: dst_x, y: dst_y };
        let src = POINT { x: 0, y: 0 };
        let size = SIZE {
            cx: self.w,
            cy: self.h,
        };
        let blend = BLENDFUNCTION {
            BlendOp: AC_SRC_OVER as u8,
            BlendFlags: 0,
            SourceConstantAlpha: 255,
            AlphaFormat: AC_SRC_ALPHA as u8,
        };
        let _ = ShowWindow(hwnd, SW_SHOWNOACTIVATE);
        let _ = UpdateLayeredWindow(
            hwnd,
            Some(screen_dc),
            Some(&dst),
            Some(&size),
            Some(self.mem_dc),
            Some(&src),
            COLORREF(0),
            Some(&blend),
            ULW_ALPHA,
        );
        let _ = ReleaseDC(None, screen_dc);
    }

    unsafe fn destroy(&mut self) {
        if !self.mem_dc.0.is_null() {
            SelectObject(self.mem_dc, self.old_bm);
            let _ = DeleteObject(self.hbm.into());
            let _ = DeleteDC(self.mem_dc);
            self.mem_dc = HDC::default();
            self.hbm = HBITMAP::default();
            self.bits = std::ptr::null_mut();
        }
    }
}

impl Drop for LayeredSurface {
    fn drop(&mut self) {
        unsafe {
            self.destroy();
        }
    }
}

struct MonitorSurfaceSlot {
    hwnd: HWND,
    owned_hwnd: bool,
    surface: Option<LayeredSurface>,
    visible: bool,
}

impl MonitorSurfaceSlot {
    unsafe fn hide(&mut self) {
        if self.visible && !self.hwnd.0.is_null() {
            let _ = ShowWindow(self.hwnd, SW_HIDE);
            self.visible = false;
        }
    }

    unsafe fn destroy(&mut self) {
        self.hide();
        if let Some(mut s) = self.surface.take() {
            s.destroy();
        }
        if self.owned_hwnd && !self.hwnd.0.is_null() {
            let _ = DestroyWindow(self.hwnd);
            self.hwnd = HWND::default();
        }
    }
}

struct CachedGlyphMask {
    w: i32,
    h: i32,
    alpha: Vec<u8>,
}

struct TextCache {
    pill_font: HFONT,
    sub_font: HFONT,
    badge_font: HFONT,
    bubble_font: HFONT,
    masks: HashMap<(String, i32, i32, i32), CachedGlyphMask>,
}

impl TextCache {
    unsafe fn make_font(px: i32, weight: i32) -> HFONT {
        CreateFontW(
            -px,
            0,
            0,
            0,
            weight,
            0,
            0,
            0,
            DEFAULT_CHARSET,
            OUT_DEFAULT_PRECIS,
            CLIP_DEFAULT_PRECIS,
            CLEARTYPE_QUALITY,
            FF_DONTCARE.0 as u32,
            w!("Segoe UI"),
        )
    }

    unsafe fn new() -> Self {
        Self {
            pill_font: Self::make_font(16, FW_SEMIBOLD.0 as i32),
            sub_font: Self::make_font(14, FW_SEMIBOLD.0 as i32),
            badge_font: Self::make_font(12, FW_SEMIBOLD.0 as i32),
            bubble_font: Self::make_font(28, FW_BOLD.0 as i32),
            masks: HashMap::new(),
        }
    }

    fn font_for(&self, font_size: i32) -> HFONT {
        match font_size {
            s if s >= 24 => self.bubble_font,
            s if s >= 16 => self.pill_font,
            s if s >= 14 => self.sub_font,
            _ => self.badge_font,
        }
    }

    unsafe fn measure_width(&self, text: &str, font_size: i32) -> i32 {
        if text.is_empty() {
            return 0;
        }
        let font = self.font_for(font_size);
        let screen_dc = GetDC(None);
        let mem_dc = CreateCompatibleDC(Some(screen_dc));
        let old_font = SelectObject(mem_dc, font.into());
        let mut wide: Vec<u16> = text.encode_utf16().collect();
        let mut rect = RECT::default();
        let _ = DrawTextW(
            mem_dc,
            &mut wide,
            &mut rect,
            DT_LEFT | DT_SINGLELINE | DT_NOPREFIX | DT_CALCRECT,
        );
        SelectObject(mem_dc, old_font);
        let _ = DeleteDC(mem_dc);
        let _ = ReleaseDC(None, screen_dc);
        (rect.right - rect.left).max(0)
    }

    unsafe fn get_or_rasterize(
        &mut self,
        text: &str,
        w: i32,
        h: i32,
        font_size: i32,
    ) -> &CachedGlyphMask {
        let key = (text.to_string(), w, h, font_size);
        if self.masks.len() > 80 && !self.masks.contains_key(&key) {
            self.masks.clear();
        }
        let font = self.font_for(font_size);
        self.masks.entry(key).or_insert_with(|| {
            let mut alpha = vec![0u8; (w.max(1) as usize) * (h.max(1) as usize)];
            if !text.is_empty() && w > 0 && h > 0 {
                let screen_dc = GetDC(None);
                let mem_dc = CreateCompatibleDC(Some(screen_dc));
                let bmi = BITMAPINFO {
                    bmiHeader: BITMAPINFOHEADER {
                        biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                        biWidth: w,
                        biHeight: -h,
                        biPlanes: 1,
                        biBitCount: 32,
                        biCompression: BI_RGB.0,
                        ..Default::default()
                    },
                    ..Default::default()
                };
                let mut bits: *mut std::ffi::c_void = std::ptr::null_mut();
                if let Ok(hbm) =
                    CreateDIBSection(Some(mem_dc), &bmi, DIB_RGB_COLORS, &mut bits, None, 0)
                {
                    let old_bm = SelectObject(mem_dc, hbm.into());
                    let old_font = SelectObject(mem_dc, font.into());
                    let _ = SetBkMode(mem_dc, TRANSPARENT);
                    let _ = SetTextColor(mem_dc, COLORREF(0x00FF_FFFF));
                    let mut wide: Vec<u16> = text.encode_utf16().collect();
                    let mut rect = RECT {
                        left: 0,
                        top: 0,
                        right: w,
                        bottom: h,
                    };
                    let _ = DrawTextW(
                        mem_dc,
                        &mut wide,
                        &mut rect,
                        DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX,
                    );
                    if !bits.is_null() {
                        let slice = std::slice::from_raw_parts(
                            bits as *const u8,
                            (w as usize) * (h as usize) * 4,
                        );
                        for idx in 0..(w as usize * h as usize) {
                            let i = idx * 4;
                            let lum = ((slice[i] as u16
                                + slice[i + 1] as u16
                                + slice[i + 2] as u16)
                                / 3) as u8;
                            alpha[idx] = lum;
                        }
                    }
                    SelectObject(mem_dc, old_font);
                    SelectObject(mem_dc, old_bm);
                    let _ = DeleteObject(hbm.into());
                }
                let _ = DeleteDC(mem_dc);
                let _ = ReleaseDC(None, screen_dc);
            }
            CachedGlyphMask { w, h, alpha }
        })
    }

    unsafe fn destroy(&mut self) {
        for f in [
            &mut self.pill_font,
            &mut self.sub_font,
            &mut self.badge_font,
            &mut self.bubble_font,
        ] {
            if !f.0.is_null() {
                let _ = DeleteObject((*f).into());
                *f = HFONT::default();
            }
        }
        self.masks.clear();
    }
}

impl Drop for TextCache {
    fn drop(&mut self) {
        unsafe {
            self.destroy();
        }
    }
}

struct Canvas<'a> {
    w: i32,
    h: i32,
    px: &'a mut [u8], // premultiplied BGRA
    dirty: &'a mut Vec<DirtyRect>,
}

impl<'a> Canvas<'a> {
    #[inline]
    fn mark_dirty(&mut self, x0: i32, y0: i32, x1: i32, y1: i32) {
        let cx0 = x0.max(0);
        let cy0 = y0.max(0);
        let cx1 = x1.min(self.w - 1);
        let cy1 = y1.min(self.h - 1);
        if cx0 <= cx1 && cy0 <= cy1 {
            self.dirty.push(DirtyRect {
                x0: cx0,
                y0: cy0,
                x1: cx1,
                y1: cy1,
            });
        }
    }

    #[inline]
    fn blend_pixel(&mut self, x: i32, y: i32, rgb: u32, alpha: f32) {
        if x < 0 || y < 0 || x >= self.w || y >= self.h || alpha <= 0.002 {
            return;
        }
        let a = alpha.clamp(0.0, 1.0);
        let sr = ((rgb >> 16) & 0xFF) as f32;
        let sg = ((rgb >> 8) & 0xFF) as f32;
        let sb = (rgb & 0xFF) as f32;

        let idx = ((y as usize) * (self.w as usize) + (x as usize)) * 4;
        let db = self.px[idx] as f32;
        let dg = self.px[idx + 1] as f32;
        let dr = self.px[idx + 2] as f32;
        let da = self.px[idx + 3] as f32 / 255.0;

        let inv = 1.0 - a;
        let out_a = (a + da * inv).clamp(0.0, 1.0);
        let out_r = (sr * a + dr * inv).clamp(0.0, 255.0);
        let out_g = (sg * a + dg * inv).clamp(0.0, 255.0);
        let out_b = (sb * a + db * inv).clamp(0.0, 255.0);

        self.px[idx] = out_b.round() as u8;
        self.px[idx + 1] = out_g.round() as u8;
        self.px[idx + 2] = out_r.round() as u8;
        self.px[idx + 3] = (out_a * 255.0).round() as u8;
    }

    fn fill_rounded_rect(
        &mut self,
        x0: i32,
        y0: i32,
        rw: i32,
        rh: i32,
        radius: f32,
        rgb: u32,
        alpha: f32,
    ) {
        if rw <= 0 || rh <= 0 || alpha <= 0.002 {
            return;
        }
        let r = radius.min(rw as f32 / 2.0).min(rh as f32 / 2.0);
        let cx = x0 as f32 + rw as f32 / 2.0;
        let cy = y0 as f32 + rh as f32 / 2.0;
        let hx = rw as f32 / 2.0 - r;
        let hy = rh as f32 / 2.0 - r;

        let min_x = (x0 - 1).max(0);
        let max_x = (x0 + rw + 1).min(self.w - 1);
        let min_y = (y0 - 1).max(0);
        let max_y = (y0 + rh + 1).min(self.h - 1);
        if min_x > max_x || min_y > max_y {
            return;
        }
        self.mark_dirty(min_x, min_y, max_x, max_y);

        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let px = (x as f32 + 0.5 - cx).abs() - hx;
                let py = (y as f32 + 0.5 - cy).abs() - hy;
                let d = (px.max(0.0).hypot(py.max(0.0))) + px.max(py).min(0.0) - r;
                let cov = (0.5 - d).clamp(0.0, 1.0);
                if cov > 0.0 {
                    self.blend_pixel(x, y, rgb, alpha * cov);
                }
            }
        }
    }

    fn stroke_rounded_rect(
        &mut self,
        x0: i32,
        y0: i32,
        rw: i32,
        rh: i32,
        radius: f32,
        thickness: f32,
        rgb: u32,
        alpha: f32,
    ) {
        if rw <= 0 || rh <= 0 || alpha <= 0.002 {
            return;
        }
        let r = radius.min(rw as f32 / 2.0).min(rh as f32 / 2.0);
        let cx = x0 as f32 + rw as f32 / 2.0;
        let cy = y0 as f32 + rh as f32 / 2.0;
        let hx = rw as f32 / 2.0 - r;
        let hy = rh as f32 / 2.0 - r;
        let pad = (thickness + 2.0).ceil() as i32;

        let min_x = (x0 - pad).max(0);
        let max_x = (x0 + rw + pad).min(self.w - 1);
        let min_y = (y0 - pad).max(0);
        let max_y = (y0 + rh + pad).min(self.h - 1);
        if min_x > max_x || min_y > max_y {
            return;
        }
        self.mark_dirty(min_x, min_y, max_x, max_y);

        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let px = (x as f32 + 0.5 - cx).abs() - hx;
                let py = (y as f32 + 0.5 - cy).abs() - hy;
                let d = (px.max(0.0).hypot(py.max(0.0))) + px.max(py).min(0.0) - r;
                let ring = d.abs() - thickness / 2.0;
                let cov = (0.5 - ring).clamp(0.0, 1.0);
                if cov > 0.0 {
                    self.blend_pixel(x, y, rgb, alpha * cov);
                }
            }
        }
    }

    fn fill_circle(&mut self, cx: f32, cy: f32, radius: f32, rgb: u32, alpha: f32) {
        if radius <= 0.1 || alpha <= 0.002 {
            return;
        }
        let min_x = (cx - radius - 2.0).floor().max(0.0) as i32;
        let max_x = (cx + radius + 2.0).ceil().min((self.w - 1) as f32) as i32;
        let min_y = (cy - radius - 2.0).floor().max(0.0) as i32;
        let max_y = (cy + radius + 2.0).ceil().min((self.h - 1) as f32) as i32;
        if min_x > max_x || min_y > max_y {
            return;
        }
        self.mark_dirty(min_x, min_y, max_x, max_y);

        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let d = (x as f32 + 0.5 - cx).hypot(y as f32 + 0.5 - cy) - radius;
                let cov = (0.5 - d).clamp(0.0, 1.0);
                if cov > 0.0 {
                    self.blend_pixel(x, y, rgb, alpha * cov);
                }
            }
        }
    }

    fn stroke_circle(
        &mut self,
        cx: f32,
        cy: f32,
        radius: f32,
        thickness: f32,
        rgb: u32,
        alpha: f32,
    ) {
        if radius <= 0.2 || thickness <= 0.1 || alpha <= 0.002 {
            return;
        }
        let pad = radius + thickness + 2.0;
        let min_x = (cx - pad).floor().max(0.0) as i32;
        let max_x = (cx + pad).ceil().min((self.w - 1) as f32) as i32;
        let min_y = (cy - pad).floor().max(0.0) as i32;
        let max_y = (cy + pad).ceil().min((self.h - 1) as f32) as i32;
        if min_x > max_x || min_y > max_y {
            return;
        }
        self.mark_dirty(min_x, min_y, max_x, max_y);

        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let d = ((x as f32 + 0.5 - cx).hypot(y as f32 + 0.5 - cy) - radius).abs()
                    - thickness / 2.0;
                let cov = (0.5 - d).clamp(0.0, 1.0);
                if cov > 0.0 {
                    self.blend_pixel(x, y, rgb, alpha * cov);
                }
            }
        }
    }

    fn draw_line(
        &mut self,
        x1: f32,
        y1: f32,
        x2: f32,
        y2: f32,
        thickness: f32,
        rgb: u32,
        alpha: f32,
    ) {
        if alpha <= 0.002 {
            return;
        }
        let dx = x2 - x1;
        let dy = y2 - y1;
        let len_sq = dx * dx + dy * dy;
        if len_sq < 0.5 {
            return;
        }
        let pad = (thickness + 2.0).ceil() as i32;
        let min_x = (x1.min(x2) as i32 - pad).max(0);
        let max_x = (x1.max(x2) as i32 + pad).min(self.w - 1);
        let min_y = (y1.min(y2) as i32 - pad).max(0);
        let max_y = (y1.max(y2) as i32 + pad).min(self.h - 1);
        if min_x > max_x || min_y > max_y {
            return;
        }
        self.mark_dirty(min_x, min_y, max_x, max_y);

        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let px = x as f32 + 0.5;
                let py = y as f32 + 0.5;
                let t = (((px - x1) * dx + (py - y1) * dy) / len_sq).clamp(0.0, 1.0);
                let dist = (px - (x1 + t * dx)).hypot(py - (y1 + t * dy)) - thickness / 2.0;
                let cov = (0.5 - dist).clamp(0.0, 1.0);
                if cov > 0.0 {
                    self.blend_pixel(x, y, rgb, alpha * cov);
                }
            }
        }
    }

    fn draw_arrow(&mut self, x1: f32, y1: f32, x2: f32, y2: f32, rgb: u32, alpha: f32) {
        let dx = x2 - x1;
        let dy = y2 - y1;
        let len = dx.hypot(dy);
        if len < 2.0 {
            self.fill_circle(x2, y2, 5.0, rgb, alpha);
            return;
        }
        let ux = dx / len;
        let uy = dy / len;
        // Soft shadow under shaft
        self.draw_line(x1, y1 + 1.5, x2, y2 + 1.5, 4.4, 0x000000, 0.30 * alpha);
        // Main shaft
        self.draw_line(x1, y1, x2, y2, 2.8, rgb, 0.96 * alpha);
        // Arrowhead wings
        let head_len = 13.0_f32.min(len * 0.45).max(7.0);
        let wing = 6.5_f32;
        let bx = x2 - ux * head_len;
        let by = y2 - uy * head_len;
        let px = -uy;
        let py = ux;
        self.draw_line(x2, y2, bx + px * wing, by + py * wing, 2.8, rgb, 0.98 * alpha);
        self.draw_line(x2, y2, bx - px * wing, by - py * wing, 2.8, rgb, 0.98 * alpha);
        self.fill_circle(x2, y2, 3.0, 0xFFFFFF, 0.92 * alpha);
    }

    /// Renders Dudan's signature brand mark floating above the pill:
    /// deep midnight frosted badge with cobalt-to-violet gradient rim, crisp white/ice-lavender
    /// lowercase `d` letterform with angled top stem, and the animated glowing blue-to-violet iris orb.
    fn draw_dudan_orb(&mut self, cx: f32, cy: f32, radius: f32, t: f32, confirm_mode: bool) {
        let outer = radius + 12.0;
        let min_x = (cx - outer).floor().max(0.0) as i32;
        let max_x = (cx + outer).ceil().min((self.w - 1) as f32) as i32;
        let min_y = (cy - outer).floor().max(0.0) as i32;
        let max_y = (cy + outer).ceil().min((self.h - 1) as f32) as i32;
        if min_x > max_x || min_y > max_y {
            return;
        }
        self.mark_dirty(min_x, min_y, max_x, max_y);

        let breath = 1.0 + 0.03 * (t * 2.8).sin();
        let r_badge = radius * breath;
        let (aura_left, aura_right) = if confirm_mode {
            (0xEA580C, 0xFBBF24)
        } else {
            (DUDAN_COBALT, DUDAN_VIOLET)
        };

        let s = radius / 22.0;
        let bowl_cx = cx - 0.6 * s;
        let bowl_cy = cy + 3.4 * s;
        let bowl_r_out = 11.4 * s;
        let bowl_r_in = 6.2 * s;
        let stem_x0 = bowl_cx + bowl_r_in;
        let stem_x1 = bowl_cx + bowl_r_out;
        let stem_y_bot = bowl_cy;
        let stem_y_top_left = cy - 10.6 * s;
        let stem_y_top_right = cy - 14.0 * s;

        let iris_ox = (t * 2.2).cos() * 0.7 * s;
        let iris_oy = (t * 2.2).sin() * 0.5 * s;
        let iris_cx = bowl_cx + 0.5 * s + iris_ox;
        let iris_cy = bowl_cy + 0.2 * s + iris_oy;
        let iris_r = 4.6 * s;

        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let px = x as f32 + 0.5;
                let py = y as f32 + 0.5;
                let dx = px - cx;
                let dy = py - cy;

                let half = r_badge;
                let corner = r_badge * 0.56;
                let qx = dx.abs() - (half - corner);
                let qy = dy.abs() - (half - corner);
                let d_badge = qx.max(0.0).hypot(qy.max(0.0)) + qx.max(qy).min(0.0) - corner;

                if d_badge > 10.0 {
                    continue;
                }

                let grad_t = ((dx + half) / (2.0 * half)).clamp(0.0, 1.0);
                let rim_rgb = lerp_rgb(aura_left, aura_right, grad_t);

                if d_badge > 0.0 {
                    let h = (1.0 - d_badge / 10.0).clamp(0.0, 1.0);
                    let halo_a = (0.34 + 0.08 * (t * 2.8).sin()) * h * h;
                    self.blend_pixel(x, y, rim_rgb, halo_a);
                }

                let badge_cov = (0.5 - d_badge).clamp(0.0, 1.0);
                if badge_cov > 0.0 {
                    let bg_t = ((py - (cy - half)) / (2.0 * half)).clamp(0.0, 1.0);
                    let body = lerp_rgb(0x11172E, 0x070B17, bg_t);
                    self.blend_pixel(x, y, body, 0.96 * badge_cov);

                    let rim_d = d_badge.abs() - 0.85;
                    let rim_cov = (0.5 - rim_d).clamp(0.0, 1.0);
                    if rim_cov > 0.0 {
                        self.blend_pixel(x, y, rim_rgb, 0.92 * rim_cov);
                    }

                    let db = (px - bowl_cx).hypot(py - bowl_cy);
                    let d_ring = (db - (bowl_r_out + bowl_r_in) * 0.5).abs()
                        - (bowl_r_out - bowl_r_in) * 0.5;

                    let stem_slope_y = if stem_x1 > stem_x0 {
                        let frac = ((px - stem_x0) / (stem_x1 - stem_x0)).clamp(0.0, 1.0);
                        stem_y_top_left + (stem_y_top_right - stem_y_top_left) * frac
                    } else {
                        stem_y_top_left
                    };
                    let d_stem_x =
                        (px - (stem_x0 + stem_x1) * 0.5).abs() - (stem_x1 - stem_x0) * 0.5;
                    let d_stem_top = stem_slope_y - py;
                    let d_stem_bot = py - stem_y_bot;
                    let d_stem = d_stem_x.max(d_stem_top).max(d_stem_bot);

                    let d_letter = d_ring.min(d_stem);

                    if d_letter > 0.0 && d_letter < 3.6 {
                        let gh = (1.0 - d_letter / 3.6).clamp(0.0, 1.0);
                        self.blend_pixel(x, y, rim_rgb, 0.34 * gh * gh * badge_cov);
                    }

                    let letter_cov = (0.5 - d_letter).clamp(0.0, 1.0);
                    if letter_cov > 0.0 {
                        let lt = ((py - stem_y_top_right)
                            / (bowl_cy + bowl_r_out - stem_y_top_right))
                            .clamp(0.0, 1.0);
                        let letter_rgb = lerp_rgb(0xFFFFFF, 0xDCE1F9, lt * 0.75);
                        self.blend_pixel(x, y, letter_rgb, 0.99 * letter_cov);
                    }

                    let d_hole = db - (bowl_r_in + 0.4);
                    let hole_cov = (0.5 - d_hole).clamp(0.0, 1.0);
                    if hole_cov > 0.0 {
                        self.blend_pixel(x, y, 0x0A1542, 0.96 * hole_cov);
                        let di = (px - iris_cx).hypot(py - iris_cy) - iris_r;
                        let iris_cov = (0.5 - di).clamp(0.0, 1.0);
                        if iris_cov > 0.0 {
                            let gx =
                                ((px - (iris_cx - iris_r)) / (2.0 * iris_r)).clamp(0.0, 1.0);
                            let gy =
                                ((py - (iris_cy - iris_r)) / (2.0 * iris_r)).clamp(0.0, 1.0);
                            let base_iris = lerp_rgb(
                                aura_left,
                                aura_right,
                                (gx * 0.65 + (1.0 - gy) * 0.35).clamp(0.0, 1.0),
                            );
                            let spec_d = (px - (iris_cx + iris_r * 0.32))
                                .hypot(py - (iris_cy - iris_r * 0.34))
                                / (iris_r * 0.85);
                            let spec = (1.0 - spec_d).clamp(0.0, 1.0);
                            let iris_rgb = lerp_rgb(base_iris, 0xF5EEFF, spec * spec * 0.85);
                            self.blend_pixel(x, y, iris_rgb, 0.99 * iris_cov * hole_cov);
                        }
                    }
                }
            }
        }
    }

    fn stroke_rounded_rect_gradient(
        &mut self,
        x0: i32,
        y0: i32,
        rw: i32,
        rh: i32,
        radius: f32,
        thickness: f32,
        left_rgb: u32,
        right_rgb: u32,
        alpha: f32,
    ) {
        if rw <= 0 || rh <= 0 || alpha <= 0.002 {
            return;
        }
        let r = radius.min(rw as f32 / 2.0).min(rh as f32 / 2.0);
        let cx = x0 as f32 + rw as f32 / 2.0;
        let cy = y0 as f32 + rh as f32 / 2.0;
        let hx = rw as f32 / 2.0 - r;
        let hy = rh as f32 / 2.0 - r;
        let pad = (thickness + 2.0).ceil() as i32;

        let min_x = (x0 - pad).max(0);
        let max_x = (x0 + rw + pad).min(self.w - 1);
        let min_y = (y0 - pad).max(0);
        let max_y = (y0 + rh + pad).min(self.h - 1);
        if min_x > max_x || min_y > max_y {
            return;
        }
        self.mark_dirty(min_x, min_y, max_x, max_y);
        let wf = rw.max(1) as f32;

        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let px = (x as f32 + 0.5 - cx).abs() - hx;
                let py = (y as f32 + 0.5 - cy).abs() - hy;
                let d = (px.max(0.0).hypot(py.max(0.0))) + px.max(py).min(0.0) - r;
                let ring = d.abs() - thickness / 2.0;
                let cov = (0.5 - ring).clamp(0.0, 1.0);
                if cov > 0.0 {
                    let frac = ((x - x0) as f32 / wf).clamp(0.0, 1.0);
                    let rgb = lerp_rgb(left_rgb, right_rgb, frac);
                    self.blend_pixel(x, y, rgb, alpha * cov);
                }
            }
        }
    }

    fn draw_edge_glow(&mut self, depth: i32, rgb: u32, peak_alpha: f32, rim_alpha: f32) {
        if depth <= 1 || (peak_alpha <= 0.003 && rim_alpha <= 0.003) {
            return;
        }
        let d = depth.min(self.w / 2).min(self.h / 2);
        if d <= 0 {
            return;
        }
        let depth_f = d as f32;
        let w = self.w;
        let h = self.h;

        let mut lut = [0.0f32; 64];
        let lut_len = (d as usize).min(lut.len());
        for (dist, slot) in lut.iter_mut().take(lut_len).enumerate() {
            let u = 1.0 - (dist as f32 / depth_f);
            let body = peak_alpha * u * u * u;
            let rim = if dist == 0 {
                rim_alpha
            } else if dist == 1 {
                rim_alpha * 0.58
            } else if dist == 2 {
                rim_alpha * 0.22
            } else {
                0.0
            };
            *slot = (body + rim).clamp(0.0, 0.85);
        }

        self.mark_dirty(0, 0, w - 1, d - 1);
        for y in 0..d {
            for x in 0..w {
                let dist = y.min(x).min(w - 1 - x) as usize;
                let a = if dist < lut_len { lut[dist] } else { 0.0 };
                if a > 0.003 {
                    self.blend_pixel(x, y, rgb, a);
                }
            }
        }

        self.mark_dirty(0, h - d, w - 1, h - 1);
        for y in (h - d)..h {
            let dy = h - 1 - y;
            for x in 0..w {
                let dist = dy.min(x).min(w - 1 - x) as usize;
                let a = if dist < lut_len { lut[dist] } else { 0.0 };
                if a > 0.003 {
                    self.blend_pixel(x, y, rgb, a);
                }
            }
        }

        if h > 2 * d {
            self.mark_dirty(0, d, d - 1, h - d - 1);
            for y in d..(h - d) {
                for x in 0..d {
                    let a = lut[x as usize];
                    if a > 0.003 {
                        self.blend_pixel(x, y, rgb, a);
                    }
                }
            }

            self.mark_dirty(w - d, d, w - 1, h - d - 1);
            for y in d..(h - d) {
                for x in (w - d)..w {
                    let dist = (w - 1 - x) as usize;
                    let a = lut[dist];
                    if a > 0.003 {
                        self.blend_pixel(x, y, rgb, a);
                    }
                }
            }
        }
    }

    fn blit_text_mask(&mut self, x: i32, y: i32, mask: &CachedGlyphMask, rgb: u32, alpha: f32) {
        if mask.w <= 0 || mask.h <= 0 || alpha <= 0.002 {
            return;
        }
        self.mark_dirty(x, y, x + mask.w - 1, y + mask.h - 1);
        for py in 0..mask.h {
            let row = (py as usize) * (mask.w as usize);
            for px in 0..mask.w {
                let lum = mask.alpha[row + px as usize];
                if lum > 4 {
                    self.blend_pixel(x + px, y + py, rgb, (lum as f32 / 255.0) * alpha);
                }
            }
        }
    }

    fn blit_text_mask_shimmer(
        &mut self,
        x: i32,
        y: i32,
        mask: &CachedGlyphMask,
        rgb: u32,
        base_alpha: f32,
        shimmer_pos: f32,
    ) {
        if mask.w <= 0 || mask.h <= 0 || base_alpha <= 0.002 {
            return;
        }
        self.mark_dirty(x, y, x + mask.w - 1, y + mask.h - 1);
        let wf = mask.w.max(1) as f32;
        for py in 0..mask.h {
            let row = (py as usize) * (mask.w as usize);
            for px in 0..mask.w {
                let lum = mask.alpha[row + px as usize];
                if lum > 4 {
                    let nx = px as f32 / wf;
                    let dist = (nx - shimmer_pos).abs();
                    let wave = (1.0 - dist / 0.24).clamp(0.0, 1.0);
                    let a = (base_alpha * (0.72 + 0.28 * wave * wave)).clamp(0.0, 1.0);
                    self.blend_pixel(x + px, y + py, rgb, (lum as f32 / 255.0) * a);
                }
            }
        }
    }
}

fn lerp_rgb(a: u32, b: u32, t: f32) -> u32 {
    let t = t.clamp(0.0, 1.0);
    let ar = ((a >> 16) & 0xFF) as f32;
    let ag = ((a >> 8) & 0xFF) as f32;
    let ab = (a & 0xFF) as f32;
    let br = ((b >> 16) & 0xFF) as f32;
    let bg = ((b >> 8) & 0xFF) as f32;
    let bb = (b & 0xFF) as f32;
    let r = (ar + (br - ar) * t).round().clamp(0.0, 255.0) as u32;
    let g = (ag + (bg - ag) * t).round().clamp(0.0, 255.0) as u32;
    let bl = (ab + (bb - ab) * t).round().clamp(0.0, 255.0) as u32;
    (r << 16) | (g << 8) | bl
}

/// Crisp vector mic or pause icon on the left side of the hands-free listening pill.
fn draw_mic_or_pause_icon(
    canvas: &mut Canvas<'_>,
    cx: f32,
    cy: f32,
    paused: bool,
    active_voice: bool,
) {
    if paused {
        // Two crisp vertical pause bars
        let x0 = cx.round() as i32;
        let y0 = cy.round() as i32;
        canvas.fill_rounded_rect(x0 - 5, y0 - 6, 3, 12, 1.5, 0x94A3B8, 0.92);
        canvas.fill_rounded_rect(x0 + 2, y0 - 6, 3, 12, 1.5, 0x94A3B8, 0.92);
        return;
    }
    let rgb = if active_voice { 0xFBBF24 } else { 0xC7D2FE };
    if active_voice {
        canvas.fill_circle(cx, cy, 10.0, 0xF59E0B, 0.16);
    }
    let x0 = cx.round() as i32;
    let y0 = cy.round() as i32;
    // Mic capsule
    canvas.fill_rounded_rect(x0 - 3, y0 - 7, 6, 10, 3.0, rgb, 0.95);
    // Mic cradle arc & stand
    canvas.draw_line(cx - 5.5, cy + 1.0, cx - 5.5, cy + 3.0, 1.4, rgb, 0.85);
    canvas.draw_line(cx + 5.5, cy + 1.0, cx + 5.5, cy + 3.0, 1.4, rgb, 0.85);
    canvas.draw_line(cx - 5.0, cy + 3.8, cx + 5.0, cy + 3.8, 1.4, rgb, 0.85);
    canvas.draw_line(cx, cy + 4.2, cx, cy + 7.2, 1.4, rgb, 0.85);
    canvas.draw_line(cx - 3.0, cy + 7.4, cx + 3.0, cy + 7.4, 1.4, rgb, 0.85);
}

fn draw_annotation_label_pill(
    canvas: &mut Canvas<'_>,
    x: i32,
    y: i32,
    text: &str,
    text_w: i32,
    accent: u32,
    alpha: f32,
    masks: &HashMap<(String, i32, i32, i32), CachedGlyphMask>,
) {
    let lh = 24;
    let lw = (text_w + 18).clamp(32, (canvas.w - 16).max(32));
    let lx = x.clamp(6, (canvas.w - lw - 6).max(6));
    let ly = y.clamp(6, (canvas.h - lh - 6).max(6));
    canvas.fill_rounded_rect(lx - 1, ly + 1, lw + 2, lh + 2, 12.0, 0x000000, 0.28 * alpha);
    canvas.fill_rounded_rect(lx, ly, lw, lh, 11.0, 0x0E1426, 0.94 * alpha);
    canvas.stroke_rounded_rect(lx, ly, lw, lh, 11.0, 1.25, accent, 0.90 * alpha);
    let key = (text.to_string(), text_w, lh, 12);
    if let Some(mask) = masks.get(&key) {
        canvas.blit_text_mask(lx + 9, ly, mask, DUDAN_LAVENDER_WHITE, 0.98 * alpha);
    }
}

fn draw_annotation(
    canvas: &mut Canvas<'_>,
    ann: &ResolvedAnnotation,
    mon: &MonitorInfo,
    t: f32,
    label_width: Option<i32>,
    masks: &HashMap<(String, i32, i32, i32), CachedGlyphMask>,
) {
    let rx = ann.x - mon.x;
    let ry = ann.y - mon.y;
    let color = ann.color;
    let alpha = ann.alpha;
    let pulse = 1.0 + 0.04 * (t * 4.5).sin();

    match ann.kind.as_str() {
        "circle" => {
            let radius = if ann.w > 0 || ann.h > 0 {
                (ann.w.max(ann.h) as f32 * 0.5).max(16.0)
            } else {
                24.0
            };
            let cx = if ann.w > 0 { rx as f32 + ann.w as f32 * 0.5 } else { rx as f32 };
            let cy = if ann.h > 0 { ry as f32 + ann.h as f32 * 0.5 } else { ry as f32 };
            canvas.fill_circle(cx, cy, radius * pulse, color, 0.13 * alpha);
            canvas.stroke_circle(cx, cy, radius * pulse, 2.5, color, 0.94 * alpha);
            if let (Some(ref text), Some(tw)) = (&ann.label, label_width) {
                draw_annotation_label_pill(
                    canvas,
                    (cx - tw as f32 * 0.5 - 9.0).round() as i32,
                    (cy - radius - 30.0).round() as i32,
                    text,
                    tw,
                    color,
                    alpha,
                    masks,
                );
            }
        }
        "arrow" => {
            let (x1, y1, x2, y2) = if ann.w == 0 && ann.h == 0 {
                ((rx - 42) as f32, (ry - 34) as f32, rx as f32, ry as f32)
            } else {
                (rx as f32, ry as f32, (rx + ann.w) as f32, (ry + ann.h) as f32)
            };
            canvas.draw_arrow(x1, y1, x2, y2, color, alpha);
            if let (Some(ref text), Some(tw)) = (&ann.label, label_width) {
                draw_annotation_label_pill(
                    canvas,
                    x1.round() as i32 - (tw + 18) / 2,
                    y1.round() as i32 - 28,
                    text,
                    tw,
                    color,
                    alpha,
                    masks,
                );
            }
        }
        "callout" => {
            canvas.fill_circle(rx as f32, ry as f32, 7.0 * pulse, color, 0.24 * alpha);
            canvas.fill_circle(rx as f32, ry as f32, 4.0, color, 0.98 * alpha);
            canvas.fill_circle(rx as f32, ry as f32, 1.8, 0xFFFFFF, 0.98 * alpha);
            let card_x = (rx + 14).clamp(8, (canvas.w - 180).max(8));
            let card_y = (ry - 34).clamp(8, (canvas.h - 40).max(8));
            canvas.draw_line(
                rx as f32,
                ry as f32,
                card_x as f32 + 4.0,
                card_y as f32 + 15.0,
                1.8,
                color,
                0.82 * alpha,
            );
            if let (Some(ref text), Some(tw)) = (&ann.label, label_width) {
                let cw = (tw + 24).clamp(48, (canvas.w - 16).max(48));
                let ch = 30;
                let cx = card_x.clamp(6, (canvas.w - cw - 6).max(6));
                let cy = card_y.clamp(6, (canvas.h - ch - 6).max(6));
                canvas.fill_rounded_rect(cx - 2, cy + 1, cw + 4, ch + 4, 15.0, 0x000000, 0.30 * alpha);
                canvas.fill_rounded_rect(cx, cy, cw, ch, 14.0, 0x101629, 0.95 * alpha);
                canvas.stroke_rounded_rect(cx, cy, cw, ch, 14.0, 1.4, color, 0.92 * alpha);
                let key = (text.to_string(), tw, ch, 14);
                if let Some(mask) = masks.get(&key) {
                    canvas.blit_text_mask(cx + 12, cy, mask, DUDAN_LAVENDER_WHITE, 0.98 * alpha);
                }
            }
        }
        "pin" => {
            canvas.fill_circle(rx as f32, ry as f32, 13.0 * pulse, color, 0.22 * alpha);
            canvas.fill_circle(rx as f32, ry as f32, 8.5, color, 0.96 * alpha);
            canvas.fill_circle(rx as f32, ry as f32, 3.2, 0xFFFFFF, 0.98 * alpha);
            if let (Some(ref text), Some(tw)) = (&ann.label, label_width) {
                draw_annotation_label_pill(
                    canvas,
                    rx + 14,
                    ry - 12,
                    text,
                    tw,
                    color,
                    alpha,
                    masks,
                );
            }
        }
        _ => {
            // Default: "box"
            let bw = ann.w.max(24);
            let bh = ann.h.max(20);
            canvas.fill_rounded_rect(rx, ry, bw, bh, 8.0, color, 0.13 * alpha);
            canvas.stroke_rounded_rect(rx, ry, bw, bh, 8.0, 2.3, color, 0.94 * alpha);
            if let (Some(ref text), Some(tw)) = (&ann.label, label_width) {
                draw_annotation_label_pill(
                    canvas,
                    rx,
                    ry - 28,
                    text,
                    tw,
                    color,
                    alpha,
                    masks,
                );
            }
        }
    }
}

struct OverlayRunner {
    hinst: HINSTANCE,
    primary_hwnd: HWND,
    guard: Arc<InputGuard>,
    audio_bits: Arc<AtomicU32>,
    theme: OverlayTheme,
    spec: Option<OverlaySpec>,
    annotations: Vec<LiveAnnotation>,
    state_changed_at: Instant,
    started_at: Instant,
    slots: Vec<MonitorSurfaceSlot>,
    text_cache: TextCache,
    timer_running: bool,
    smooth_audio: f32,
    badge_alpha: f32,
    last_agent_pos: Option<(f32, f32)>,
    trail: VecDeque<TrailPoint>,
    ripples: Vec<RippleEvent>,
}

impl OverlayRunner {
    unsafe fn new(
        hinst: HINSTANCE,
        primary_hwnd: HWND,
        guard: Arc<InputGuard>,
        audio_bits: Arc<AtomicU32>,
    ) -> Self {
        let now = Instant::now();
        let primary_slot = MonitorSurfaceSlot {
            hwnd: primary_hwnd,
            owned_hwnd: false,
            surface: None,
            visible: false,
        };
        Self {
            hinst,
            primary_hwnd,
            guard,
            audio_bits,
            theme: OverlayTheme::default(),
            spec: None,
            annotations: Vec::new(),
            state_changed_at: now,
            started_at: now,
            slots: vec![primary_slot],
            text_cache: TextCache::new(),
            timer_running: false,
            smooth_audio: 0.0,
            badge_alpha: 0.0,
            last_agent_pos: None,
            trail: VecDeque::with_capacity(48),
            ripples: Vec::with_capacity(16),
        }
    }

    fn has_toast(&self) -> bool {
        self.spec.as_ref().is_some_and(|s| {
            s.toast_title
                .as_deref()
                .map(str::trim)
                .is_some_and(|t| !t.is_empty())
                || s.toast_body
                    .as_deref()
                    .map(str::trim)
                    .is_some_and(|t| !t.is_empty())
        })
    }

    fn is_active(&self) -> bool {
        self.spec.is_some()
            || !self.annotations.is_empty()
            || self.has_toast()
            || self.guard.acting.load(Ordering::Acquire)
            || self.badge_alpha > 0.01
            || !self.ripples.is_empty()
    }

    unsafe fn normalize_annotation(&self, mut dto: AnnotationDto) -> LiveAnnotation {
        if let Some(h) = dto.anchor_hwnd.filter(|&h| h != 0) {
            if dto.rel_x.is_none() && dto.rel_y.is_none() {
                let st = query_window_anchor_state(h);
                if st.exists && st.visible && !st.minimized {
                    dto.rel_x = Some(dto.x - st.left);
                    dto.rel_y = Some(dto.y - st.top);
                }
            }
        }
        LiveAnnotation {
            dto,
            created_at: Instant::now(),
        }
    }

    unsafe fn apply_annotations(&mut self, incoming: Vec<AnnotationDto>, mode: Option<&str>) {
        match mode
            .unwrap_or("replace")
            .trim()
            .to_ascii_lowercase()
            .as_str()
        {
            "clear" => {
                self.annotations.clear();
            }
            "remove" => {
                let ids: Vec<String> = incoming.into_iter().map(|a| a.id).collect();
                self.annotations.retain(|a| !ids.contains(&a.dto.id));
            }
            "upsert" => {
                for dto in incoming {
                    let live = self.normalize_annotation(dto);
                    if let Some(existing) = self
                        .annotations
                        .iter_mut()
                        .find(|a| !live.dto.id.is_empty() && a.dto.id == live.dto.id)
                    {
                        *existing = live;
                    } else {
                        if self.annotations.len() >= MAX_ANNOTATIONS {
                            self.annotations.remove(0);
                        }
                        self.annotations.push(live);
                    }
                }
            }
            _ => {
                self.annotations.clear();
                for dto in incoming.into_iter().take(MAX_ANNOTATIONS) {
                    self.annotations.push(self.normalize_annotation(dto));
                }
            }
        }
    }

    unsafe fn apply_spec(&mut self, mut spec: OverlaySpec) {
        if let Some(anns) = spec.annotations.take() {
            self.apply_annotations(anns, Some("replace"));
        }
        if spec.state.eq_ignore_ascii_case("idle") {
            let has_toast = spec
                .toast_title
                .as_deref()
                .map(str::trim)
                .is_some_and(|t| !t.is_empty())
                || spec
                    .toast_body
                    .as_deref()
                    .map(str::trim)
                    .is_some_and(|t| !t.is_empty());
            if !has_toast {
                self.spec = None;
                self.guard.clear_stop_button();
                return;
            }
        }
        let changed = self
            .spec
            .as_ref()
            .map(|prev| !prev.state.eq_ignore_ascii_case(&spec.state))
            .unwrap_or(true);
        if changed {
            self.state_changed_at = Instant::now();
            if !is_waveform_state(&spec.state) {
                self.smooth_audio = 0.0;
                self.audio_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
            }
            if spec.state.eq_ignore_ascii_case("waiting")
                || spec.state.eq_ignore_ascii_case("listening")
            {
                self.guard.clear_typing_progress();
            }
        }
        self.spec = Some(spec);
    }

    fn ingest_motion(&mut self) {
        let mut new_trail = Vec::new();
        let mut new_ripples = Vec::new();
        self.guard.drain_motion(&mut new_trail, &mut new_ripples);
        for pt in new_trail {
            self.trail.push_back(pt);
        }
        while self.trail.len() > 48 {
            self.trail.pop_front();
        }
        self.ripples.extend(new_ripples);
    }

    unsafe fn clear(&mut self) {
        self.spec = None;
        self.annotations.clear();
        self.smooth_audio = 0.0;
        self.badge_alpha = 0.0;
        self.last_agent_pos = None;
        self.trail.clear();
        self.ripples.clear();
        self.guard.clear_stop_button();
        self.guard.clear_typing_progress();
        self.stop_timer();
        for slot in &mut self.slots {
            slot.hide();
        }
    }

    unsafe fn start_timer(&mut self) {
        if !self.timer_running && !self.primary_hwnd.0.is_null() {
            let _ = SetTimer(Some(self.primary_hwnd), TIMER_ANIM_ID, ANIM_INTERVAL_MS, None);
            self.timer_running = true;
        }
    }

    unsafe fn stop_timer(&mut self) {
        if self.timer_running && !self.primary_hwnd.0.is_null() {
            let _ = KillTimer(Some(self.primary_hwnd), TIMER_ANIM_ID);
            self.timer_running = false;
        }
    }

    unsafe fn ensure_monitor_slots(&mut self, count: usize) {
        while self.slots.len() < count {
            let hwnd = create_overlay_hwnd(self.hinst);
            self.slots.push(MonitorSurfaceSlot {
                hwnd,
                owned_hwnd: true,
                surface: None,
                visible: false,
            });
        }
        while self.slots.len() > count.max(1) {
            if let Some(mut extra) = self.slots.pop() {
                extra.destroy();
            }
        }
    }

    unsafe fn shutdown(&mut self) {
        self.stop_timer();
        self.guard.clear_stop_button();
        for slot in &mut self.slots {
            slot.destroy();
        }
        self.text_cache.destroy();
    }

    unsafe fn tick_and_render(&mut self) {
        if self.primary_hwnd.0.is_null() {
            return;
        }
        let now = Instant::now();
        self.ingest_motion();

        self.ripples
            .retain(|r| now.saturating_duration_since(r.at).as_secs_f32() < RIPPLE_LIFETIME_SECS);
        while let Some(front) = self.trail.front() {
            if now.saturating_duration_since(front.at).as_secs_f32() > TRAIL_LIFETIME_SECS {
                self.trail.pop_front();
            } else {
                break;
            }
        }

        // Expire TTL annotations and resolve HWND-anchored coordinates once per unique HWND.
        let mut anchor_cache: HashMap<i64, WindowAnchorState> = HashMap::new();
        let mut resolved_annotations: Vec<ResolvedAnnotation> =
            Vec::with_capacity(self.annotations.len());
        self.annotations.retain(|ann| {
            let age_ms = now.saturating_duration_since(ann.created_at).as_millis() as u64;
            if let Some(ttl) = ann.dto.ttl_ms {
                if ttl > 0 && age_ms >= ttl {
                    return false;
                }
            }
            if let Some(h) = ann.dto.anchor_hwnd.filter(|&h| h != 0) {
                let st = *anchor_cache
                    .entry(h)
                    .or_insert_with(|| query_window_anchor_state(h));
                if !st.exists {
                    return false; // anchored window closed -> remove automatically
                }
            }
            true
        });

        for ann in &self.annotations {
            let anchor_st = ann
                .dto
                .anchor_hwnd
                .filter(|&h| h != 0)
                .and_then(|h| anchor_cache.get(&h).copied());
            let Some((ax, ay)) = resolve_annotation_position(&ann.dto, anchor_st) else {
                continue; // minimized or hidden window -> hide cleanly until restored
            };
            let age_ms = now.saturating_duration_since(ann.created_at).as_millis() as f32;
            let fade_in = (age_ms / 140.0).clamp(0.0, 1.0);
            let fade_out = match ann.dto.ttl_ms {
                Some(ttl) if ttl > 250 => {
                    let rem = (ttl as f32 - age_ms).max(0.0);
                    (rem / 240.0).clamp(0.0, 1.0)
                }
                _ => 1.0,
            };
            let color = parse_color_hex(ann.dto.color_hex.as_deref(), DUDAN_COBALT);
            resolved_annotations.push(ResolvedAnnotation {
                kind: ann.dto.kind.trim().to_ascii_lowercase(),
                x: ax,
                y: ay,
                w: ann.dto.w,
                h: ann.dto.h,
                label: ann
                    .dto
                    .label
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string),
                color,
                alpha: (fade_in * fade_out).clamp(0.0, 1.0),
            });
        }

        let waveform_active = self
            .spec
            .as_ref()
            .map(|s| is_waveform_state(&s.state))
            .unwrap_or(false);
        if waveform_active {
            let raw = f32::from_bits(self.audio_bits.load(Ordering::Relaxed)).clamp(0.0, 1.0);
            if raw > self.smooth_audio {
                self.smooth_audio += (raw - self.smooth_audio) * 0.48;
            } else {
                self.smooth_audio *= 0.85;
            }
        } else {
            self.smooth_audio = 0.0;
        }

        let acting = self.guard.acting.load(Ordering::Acquire);
        if acting {
            let (cur_x, cur_y) = cursor_pos();
            let (tx, ty) = (cur_x as f32, cur_y as f32);
            self.last_agent_pos = Some(match self.last_agent_pos {
                Some((px, py)) if self.badge_alpha > 0.05 => {
                    (px + (tx - px) * 0.65, py + (ty - py) * 0.65)
                }
                _ => (tx, ty),
            });
            self.badge_alpha = (self.badge_alpha + 0.26).min(1.0);
        } else if self.guard.is_aborted() {
            self.badge_alpha = 0.0;
            self.last_agent_pos = None;
            self.trail.clear();
        } else if self.badge_alpha > 0.0 {
            self.badge_alpha = (self.badge_alpha - 0.14).max(0.0);
            if self.badge_alpha <= 0.01 {
                self.last_agent_pos = None;
            }
        }

        if !self.is_active() {
            self.guard.clear_stop_button();
            self.stop_timer();
            for slot in &mut self.slots {
                slot.hide();
            }
            return;
        }

        self.start_timer();

        let monitors = enumerate_monitors();
        if monitors.is_empty() {
            return;
        }
        self.ensure_monitor_slots(monitors.len());

        let pill_mon_idx = self
            .spec
            .as_ref()
            .and_then(|s| s.monitor.filter(|&i| i < monitors.len()))
            .unwrap_or_else(|| {
                if let Some((tx, ty)) = self.spec.as_ref().and_then(|s| s.target) {
                    monitor_for_point(&monitors, tx, ty)
                } else if let Some(last_r) = self.ripples.last() {
                    monitor_for_point(&monitors, last_r.x, last_r.y)
                } else if let Some((ax, ay)) =
                    self.last_agent_pos.filter(|_| self.badge_alpha > 0.02)
                {
                    monitor_for_point(&monitors, ax.round() as i32, ay.round() as i32)
                } else {
                    let (cx, cy) = cursor_pos();
                    monitor_for_point(&monitors, cx, cy)
                }
            });

        let t = now.saturating_duration_since(self.started_at).as_secs_f32();
        let state_age = now
            .saturating_duration_since(self.state_changed_at)
            .as_secs_f32();

        // Pre-rasterize annotation label masks once across all monitors.
        let mut ann_label_widths: Vec<Option<i32>> = Vec::with_capacity(resolved_annotations.len());
        for ann in &resolved_annotations {
            if let Some(ref txt) = ann.label {
                let (font_size, h) = if ann.kind == "callout" {
                    (14, 30)
                } else {
                    (12, 24)
                };
                let tw = self.text_cache.measure_width(txt, font_size).clamp(16, 360) + 4;
                let _ = self.text_cache.get_or_rasterize(txt, tw, h, font_size);
                ann_label_widths.push(Some(tw));
            } else {
                ann_label_widths.push(None);
            }
        }

        // Pre-rasterize agent cursor badge text.
        let badge_text = "dudan";
        let badge_text_w = if self.badge_alpha > 0.02 {
            let w = self.text_cache.measure_width(badge_text, 12).clamp(32, 80) + 4;
            let _ = self.text_cache.get_or_rasterize(badge_text, w, 22, 12);
            Some(w)
        } else {
            None
        };

        // Resolve live typing bubble once.
        let mut active_bubble: Option<(String, bool)> = None;
        if let Some(tp) = self.guard.typing_snapshot() {
            let age = now.saturating_duration_since(tp.updated_at).as_secs_f32();
            let linger = typing_linger_secs(&tp.text);
            if tp.typing || age <= linger {
                if !tp.text.is_empty() || tp.typing {
                    active_bubble = Some((tp.text, tp.typing));
                }
            } else {
                self.guard.clear_typing_progress();
            }
        }
        if active_bubble.is_none() {
            if let Some(ref spec) = self.spec {
                if let Some(ref txt) = spec.bubble_text {
                    if !txt.trim().is_empty() || spec.bubble_typing == Some(true) {
                        active_bubble = Some((txt.clone(), spec.bubble_typing.unwrap_or(false)));
                    }
                }
            }
        }

        let mut stop_registered = false;

        for (mon_idx, mon) in monitors.iter().enumerate() {
            let is_pill_mon = mon_idx == pill_mon_idx;
            let has_mon_annotations = resolved_annotations
                .iter()
                .any(|a| a.intersects_monitor(mon));
            let has_mon_ripples = self.ripples.iter().any(|r| {
                r.x >= mon.x - 60
                    && r.x <= mon.x + mon.width + 60
                    && r.y >= mon.y - 60
                    && r.y <= mon.y + mon.height + 60
            });
            let has_mon_badge = self.badge_alpha > 0.02
                && self.last_agent_pos.is_some_and(|(gx, gy)| {
                    gx >= (mon.x - 80) as f32
                        && gx <= (mon.x + mon.width + 80) as f32
                        && gy >= (mon.y - 80) as f32
                        && gy <= (mon.y + mon.height + 80) as f32
                });
            let has_mon_highlight = self.spec.as_ref().is_some_and(|s| {
                s.highlight.as_ref().is_some_and(|r| {
                    r.x + r.width >= mon.x
                        && r.x <= mon.x + mon.width
                        && r.y + r.height >= mon.y
                        && r.y <= mon.y + mon.height
                }) || s.target.is_some_and(|(tx, ty)| {
                    tx >= mon.x - 40
                        && tx <= mon.x + mon.width + 40
                        && ty >= mon.y - 40
                        && ty <= mon.y + mon.height + 40
                })
            });

            let need_draw = is_pill_mon
                || has_mon_annotations
                || has_mon_ripples
                || has_mon_badge
                || has_mon_highlight;

            if !need_draw {
                self.slots[mon_idx].hide();
                continue;
            }

            // Prepare pill/sub-pill/rules/toast/bubble plans ONLY on pill monitor.
            let show_pill_ui = is_pill_mon
                && self
                    .spec
                    .as_ref()
                    .is_some_and(|s| !s.state.eq_ignore_ascii_case("idle"));

            let main_pill_plan = if show_pill_ui {
                let spec = self.spec.as_ref().unwrap();
                let show_orb = has_presence_orb(&spec.state);
                let show_wave = is_waveform_state(&spec.state);
                let show_mic = show_wave;
                let show_stop = matches!(
                    spec.state.as_str(),
                    "waiting" | "listening" | "thinking" | "working" | "acting" | "confirm"
                );

                let caption = if active_bubble.is_some()
                    && (spec.state == "acting" || spec.state == "working")
                {
                    "Working".to_string()
                } else if spec.caption.trim().is_empty() {
                    match spec.state.as_str() {
                        "waiting" => "Talk or type".to_string(),
                        "listening" => "Listening".to_string(),
                        "working" | "acting" => "Working".to_string(),
                        _ => format!("Dudan Live · {}", spec.state),
                    }
                } else {
                    spec.caption.clone()
                };

                let measured = self.text_cache.measure_width(&caption, 16).clamp(52, 460);
                let pill_h = if show_wave { 42 } else { 38 };
                let left_pad = if show_mic { 38 } else { 18 };
                let right_area = match (show_wave, show_stop) {
                    (true, true) => 84,
                    (true, false) => 50,
                    (false, true) => 42,
                    (false, false) => 18,
                };
                let min_w = if show_wave { 268 } else { 116 };
                let pill_w = (left_pad + measured + right_area).clamp(min_w, (mon.width - 64).max(min_w));
                let text_w = (measured + 8)
                    .min(pill_w - left_pad - right_area + 8)
                    .max(40);
                let _ = self.text_cache.get_or_rasterize(&caption, text_w, pill_h, 16);

                let sub_plan = spec.sub_pill.as_deref().and_then(|raw| {
                    let s = raw.trim();
                    if s.is_empty() {
                        return None;
                    }
                    let sw_m = self.text_cache.measure_width(s, 14).clamp(60, 420);
                    let sub_w = (sw_m + 34).clamp(110, (mon.width - 96).max(110));
                    let sub_tw = (sw_m + 6).min(sub_w - 28).max(40);
                    let _ = self.text_cache.get_or_rasterize(s, sub_tw, 34, 14);
                    Some((s.to_string(), sub_w, sub_tw))
                });

                let rules_plan = spec.active_rules.as_ref().and_then(|rules| {
                    let clean: Vec<&str> = rules
                        .iter()
                        .map(|r| r.trim())
                        .filter(|r| !r.is_empty())
                        .collect();
                    if clean.is_empty() {
                        return None;
                    }
                    let shown: Vec<&str> = clean.iter().take(3).copied().collect();
                    let extra = clean.len().saturating_sub(shown.len());
                    let summary = if extra > 0 {
                        format!("Rules: {} +{}", shown.join(" · "), extra)
                    } else {
                        format!("Rules: {}", shown.join(" · "))
                    };
                    let rw_m = self.text_cache.measure_width(&summary, 12).clamp(60, 420);
                    let rw = (rw_m + 26).clamp(90, (mon.width - 96).max(90));
                    let rtw = (rw_m + 4).min(rw - 20).max(40);
                    let _ = self.text_cache.get_or_rasterize(&summary, rtw, 24, 12);
                    Some((summary, rw, rtw))
                });

                Some((
                    caption, pill_w, pill_h, left_pad, text_w, show_orb, show_wave, show_mic,
                    show_stop, sub_plan, rules_plan,
                ))
            } else {
                None
            };

            let toast_plan = if is_pill_mon {
                self.spec.as_ref().and_then(|spec| {
                    let title = spec
                        .toast_title
                        .as_deref()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string);
                    let body = spec
                        .toast_body
                        .as_deref()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string);
                    if title.is_none() && body.is_none() {
                        return None;
                    }
                    let badge = spec
                        .toast_badge
                        .as_deref()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string);
                    let badge_w = badge.as_ref().map(|b| {
                        let w = self.text_cache.measure_width(b, 12).clamp(24, 100) + 4;
                        let _ = self.text_cache.get_or_rasterize(b, w, 20, 12);
                        w
                    });
                    let title_w = title.as_ref().map(|tt| {
                        let w = self.text_cache.measure_width(tt, 14).clamp(40, 320) + 6;
                        let _ = self.text_cache.get_or_rasterize(tt, w, 22, 14);
                        w
                    });
                    let body_w = body.as_ref().map(|tb| {
                        let w = self.text_cache.measure_width(tb, 12).clamp(40, 340) + 6;
                        let _ = self.text_cache.get_or_rasterize(tb, w, 20, 12);
                        w
                    });
                    Some((badge, badge_w, title, title_w, body, body_w))
                })
            } else {
                None
            };

            let bubble_plan = if is_pill_mon {
                active_bubble.as_ref().map(|(txt, typing)| {
                    let measured = if txt.is_empty() {
                        0
                    } else {
                        self.text_cache
                            .measure_width(txt, 28)
                            .clamp(16, (mon.width - 180).max(200))
                    };
                    let dot_extra = if *typing { 30 } else { 0 };
                    let bw = (24 + measured + dot_extra + 24).clamp(84, (mon.width - 96).max(84));
                    let bh = 58;
                    let text_w = (measured + 10).max(8);
                    if !txt.is_empty() {
                        let _ = self.text_cache.get_or_rasterize(txt, text_w, bh, 28);
                    }
                    (txt.clone(), *typing, bw, bh, text_w, measured)
                })
            } else {
                None
            };

            let slot = &mut self.slots[mon_idx];
            if slot.hwnd.0.is_null() {
                continue;
            }
            let need_new = slot
                .surface
                .as_ref()
                .map(|s| s.w != mon.width || s.h != mon.height)
                .unwrap_or(true);
            if need_new {
                slot.surface = LayeredSurface::create(mon.width, mon.height);
            }
            let Some(surface) = slot.surface.as_mut() else {
                continue;
            };

            surface.clear_dirty();
            let mut canvas = surface.as_canvas();

            // 1. Subtle breathing screen-edge glow on active pill monitor.
            if show_pill_ui {
                if let Some(ref spec) = self.spec {
                    let accent_rgb = state_accent_color(&spec.state, self.theme.accent_rgb);
                    draw_state_edge_glow(
                        &mut canvas,
                        &spec.state,
                        accent_rgb,
                        t,
                        state_age,
                        self.smooth_audio,
                    );
                }
            }

            // 2. Highlight box, directional drag line, and target reticle (multi-monitor aware).
            if let Some(ref spec) = self.spec {
                let dot_rgb = state_accent_color(&spec.state, self.theme.accent_rgb);
                if let Some(ref rect) = spec.highlight {
                    let rx = rect.x - mon.x;
                    let ry = rect.y - mon.y;
                    if rx + rect.width >= 0 && rx <= mon.width && ry + rect.height >= 0 && ry <= mon.height {
                        canvas.fill_rounded_rect(rx, ry, rect.width, rect.height, 8.0, dot_rgb, 0.12);
                        canvas.stroke_rounded_rect(
                            rx,
                            ry,
                            rect.width,
                            rect.height,
                            8.0,
                            2.0,
                            dot_rgb,
                            0.92,
                        );
                    }
                }

                if let (Some((fx, fy)), Some((tx, ty))) = (spec.from, spec.target) {
                    canvas.draw_line(
                        (fx - mon.x) as f32,
                        (fy - mon.y) as f32,
                        (tx - mon.x) as f32,
                        (ty - mon.y) as f32,
                        2.2,
                        dot_rgb,
                        0.55,
                    );
                }

                if let Some((tx, ty)) = spec.target {
                    let rx = (tx - mon.x) as f32;
                    let ry = (ty - mon.y) as f32;
                    if rx >= -30.0 && rx <= (mon.width + 30) as f32 && ry >= -30.0 && ry <= (mon.height + 30) as f32 {
                        let pulse = 1.0 + 0.08 * (t * 6.0).sin();
                        canvas.fill_circle(rx, ry, 20.0 * pulse, dot_rgb, 0.12);
                        canvas.stroke_circle(rx, ry, 15.5 * pulse, 2.2, dot_rgb, 0.90);
                        canvas.fill_circle(rx, ry, 3.4, 0xFFFFFF, 0.95);
                    }
                }
            }

            // 2b. Multi-monitor + HWND-anchored desktop annotations!
            for (ann, &lw) in resolved_annotations.iter().zip(ann_label_widths.iter()) {
                if ann.intersects_monitor(mon) {
                    draw_annotation(&mut canvas, ann, mon, t, lw, &self.text_cache.masks);
                }
            }

            // 3. Expanding click ripples.
            for ripple in &self.ripples {
                let age = now.saturating_duration_since(ripple.at).as_secs_f32();
                if age >= RIPPLE_LIFETIME_SECS {
                    continue;
                }
                let rx = (ripple.x - mon.x) as f32;
                let ry = (ripple.y - mon.y) as f32;
                if rx >= -50.0 && rx <= (mon.width + 50) as f32 && ry >= -50.0 && ry <= (mon.height + 50) as f32 {
                    let color = ripple_color(ripple.button, self.theme.accent_rgb);
                    draw_click_ripple(&mut canvas, rx, ry, age, color);
                }
            }

            // 4. Custom Dudan agent cursor badge & motion trail while Dudan drives the mouse.
            if self.badge_alpha > 0.02 {
                let accent = self.theme.accent_rgb;
                if self.trail.len() >= 2 {
                    for pair in self.trail.iter().zip(self.trail.iter().skip(1)) {
                        let (a, b) = pair;
                        let age = now.saturating_duration_since(b.at).as_secs_f32();
                        let life = (1.0 - age / TRAIL_LIFETIME_SECS).clamp(0.0, 1.0);
                        if life <= 0.02 {
                            continue;
                        }
                        let ax = a.x - mon.x as f32;
                        let ay = a.y - mon.y as f32;
                        let bx = b.x - mon.x as f32;
                        let by = b.y - mon.y as f32;
                        let dist = (bx - ax).hypot(by - ay);
                        if dist >= 1.5 && dist <= 450.0 {
                            canvas.draw_line(
                                ax,
                                ay,
                                bx,
                                by,
                                1.2 + 3.0 * life,
                                accent,
                                0.42 * life * life * self.badge_alpha,
                            );
                        }
                    }
                }

                if let Some((gx, gy)) = self.last_agent_pos {
                    let cx = gx - mon.x as f32;
                    let cy = gy - mon.y as f32;
                    if cx >= -40.0
                        && cy >= -40.0
                        && cx <= (mon.width + 40) as f32
                        && cy <= (mon.height + 40) as f32
                    {
                        let ring_r = 9.5 + 1.0 * (t * 5.8).sin();
                        canvas.fill_circle(cx, cy, 14.5, accent, 0.11 * self.badge_alpha);
                        canvas.stroke_circle(cx, cy, ring_r, 1.8, accent, 0.88 * self.badge_alpha);

                        if let Some(tw) = badge_text_w {
                            let bh = 22;
                            let bw = tw + 24;
                            let mut bx = (cx + 16.0).round() as i32;
                            let mut by = (cy + 18.0).round() as i32;
                            if bx + bw > mon.width - 8 {
                                bx = (cx - 14.0).round() as i32 - bw;
                            }
                            if by + bh > mon.height - 8 {
                                by = (cy - 14.0).round() as i32 - bh;
                            }
                            bx = bx.clamp(4, (mon.width - bw - 4).max(4));
                            by = by.clamp(4, (mon.height - bh - 4).max(4));

                            canvas.fill_rounded_rect(
                                bx - 1,
                                by,
                                bw + 2,
                                bh + 2,
                                11.5,
                                0x000000,
                                0.26 * self.badge_alpha,
                            );
                            canvas.fill_rounded_rect(
                                bx,
                                by,
                                bw,
                                bh,
                                11.0,
                                DUDAN_MIDNIGHT,
                                0.94 * self.badge_alpha,
                            );
                            canvas.stroke_rounded_rect_gradient(
                                bx,
                                by,
                                bw,
                                bh,
                                11.0,
                                1.2,
                                DUDAN_COBALT,
                                DUDAN_VIOLET,
                                0.90 * self.badge_alpha,
                            );
                            let dot_x = (bx + 11) as f32;
                            let dot_y = (by + bh / 2) as f32;
                            canvas.fill_circle(dot_x, dot_y, 5.2, DUDAN_VIOLET, 0.30 * self.badge_alpha);
                            canvas.fill_circle(dot_x, dot_y, 3.2, DUDAN_COBALT, 0.98 * self.badge_alpha);
                            canvas.fill_circle(
                                dot_x + 0.8,
                                dot_y - 0.8,
                                1.4,
                                0xE9D5FF,
                                0.92 * self.badge_alpha,
                            );

                            let key = (badge_text.to_string(), tw, 22, 12);
                            if let Some(mask) = self.text_cache.masks.get(&key) {
                                canvas.blit_text_mask(
                                    bx + 19,
                                    by,
                                    mask,
                                    DUDAN_LAVENDER_WHITE,
                                    self.badge_alpha,
                                );
                            }
                        }
                    }
                }
            }

            // 5. Top-center hands-free pill, floating `d` orb, sub-pill, active rules chip, and typing bubble.
            let mut stack_bottom_y = 18;
            if let (
                Some(ref spec),
                Some((
                    caption,
                    pill_w,
                    pill_h,
                    left_pad,
                    text_w,
                    show_orb,
                    show_wave,
                    show_mic,
                    show_stop,
                    sub_plan,
                    rules_plan,
                )),
            ) = (&self.spec, main_pill_plan)
            {
                let pill_x = (mon.width - pill_w) / 2;
                let pill_y = if show_orb { 58 } else { 18 };
                let pill_r = (pill_h as f32) / 2.0;

                let (pill_bg, rim_left, rim_right, rim_alpha) = match spec.state.as_str() {
                    "waiting" => (0x151B2E, DUDAN_COBALT, DUDAN_VIOLET, 0.52),
                    "listening" => (0x1B1A2A, 0xF59E0B, DUDAN_VIOLET, 0.72),
                    "confirm" => (0x241918, 0xEA580C, 0xFBBF24, 0.78),
                    "error" => (0x27151C, 0xEF4444, 0xF43F5E, 0.72),
                    "done" => (0x112224, 0x22C55E, DUDAN_COBALT, 0.62),
                    _ => (0x101629, DUDAN_COBALT, DUDAN_VIOLET, 0.68),
                };

                canvas.fill_rounded_rect(
                    pill_x - 3,
                    pill_y + 1,
                    pill_w + 6,
                    pill_h + 5,
                    pill_r + 3.0,
                    0x000000,
                    0.24,
                );
                canvas.fill_rounded_rect(pill_x, pill_y, pill_w, pill_h, pill_r, pill_bg, 0.88);
                canvas.stroke_rounded_rect_gradient(
                    pill_x,
                    pill_y,
                    pill_w,
                    pill_h,
                    pill_r,
                    1.25,
                    rim_left,
                    rim_right,
                    rim_alpha,
                );

                // Mic / Pause icon on left of waiting/listening pill.
                if show_mic {
                    draw_mic_or_pause_icon(
                        &mut canvas,
                        (pill_x + 20) as f32,
                        (pill_y + pill_h / 2) as f32,
                        spec.mic_paused.unwrap_or(false),
                        spec.state == "listening",
                    );
                }

                if let (Some(rem), Some(total)) = (spec.countdown_ms, spec.countdown_total_ms) {
                    if total > 0 {
                        let frac = (rem as f32 / total as f32).clamp(0.0, 1.0);
                        let bar_w = ((pill_w - 38) as f32 * frac).round() as i32;
                        if bar_w > 2 {
                            canvas.fill_rounded_rect(
                                pill_x + 19,
                                pill_y + pill_h - 4,
                                bar_w,
                                3,
                                1.5,
                                0xF97316,
                                0.95,
                            );
                        }
                    }
                }

                let key = (caption, text_w, pill_h, 16);
                if let Some(mask) = self.text_cache.masks.get(&key) {
                    canvas.blit_text_mask(
                        pill_x + left_pad,
                        pill_y,
                        mask,
                        DUDAN_LAVENDER_WHITE,
                        0.99,
                    );
                }

                if show_wave {
                    let wave_right = if show_stop {
                        pill_x + pill_w - 46
                    } else {
                        pill_x + pill_w - 18
                    };
                    let wave_rgb = if spec.state == "listening" {
                        0xFBBF24
                    } else {
                        0xC7D2FE
                    };
                    let level = if spec.mic_paused.unwrap_or(false) {
                        0.05
                    } else if spec.state == "listening" {
                        self.smooth_audio.max(0.22)
                    } else {
                        self.smooth_audio * 0.7
                    };
                    draw_waveform_bars(
                        &mut canvas,
                        wave_right,
                        pill_y + pill_h / 2,
                        t,
                        level,
                        wave_rgb,
                    );
                }

                if show_stop {
                    let btn_r = if show_wave { 13.0 } else { 12.0 };
                    let btn_cx = (pill_x + pill_w) as f32 - btn_r - 7.5;
                    let btn_cy = (pill_y + pill_h / 2) as f32;
                    draw_stop_button(&mut canvas, btn_cx, btn_cy, btn_r);
                    self.guard.set_stop_button(
                        mon.x + btn_cx.round() as i32,
                        mon.y + btn_cy.round() as i32,
                        btn_r.round() as i32,
                    );
                    stop_registered = true;
                }

                if show_orb {
                    let orb_cx = (mon.width / 2) as f32;
                    let orb_cy = (pill_y - 20) as f32;
                    canvas.draw_dudan_orb(orb_cx, orb_cy, 22.0, t, spec.state == "confirm");
                }

                stack_bottom_y = pill_y + pill_h;

                if let Some((sub_text, sub_w, sub_tw)) = sub_plan {
                    let sub_h = 34;
                    let sub_x = (mon.width - sub_w) / 2;
                    let sub_y = stack_bottom_y + 8;
                    canvas.fill_rounded_rect(
                        sub_x - 2,
                        sub_y + 1,
                        sub_w + 4,
                        sub_h + 4,
                        19.0,
                        0x000000,
                        0.20,
                    );
                    canvas.fill_rounded_rect(sub_x, sub_y, sub_w, sub_h, 17.0, 0x13192B, 0.86);
                    canvas.stroke_rounded_rect_gradient(
                        sub_x,
                        sub_y,
                        sub_w,
                        sub_h,
                        17.0,
                        1.05,
                        DUDAN_COBALT,
                        DUDAN_VIOLET,
                        0.46,
                    );
                    let shimmer = ((t * 0.65).fract() * 1.4) - 0.2;
                    let sub_key = (sub_text, sub_tw, sub_h, 14);
                    if let Some(mask) = self.text_cache.masks.get(&sub_key) {
                        canvas.blit_text_mask_shimmer(
                            sub_x + 17,
                            sub_y,
                            mask,
                            DUDAN_LAVENDER_WHITE,
                            0.96,
                            shimmer,
                        );
                    }
                    stack_bottom_y = sub_y + sub_h;
                }

                // Subtle active-rules indicator chip below pill/sub-pill.
                if let Some((rules_text, rw, rtw)) = rules_plan {
                    let rh = 24;
                    let rx = (mon.width - rw) / 2;
                    let ry = stack_bottom_y + 6;
                    canvas.fill_rounded_rect(rx, ry, rw, rh, 12.0, 0x0F172A, 0.82);
                    canvas.stroke_rounded_rect(rx, ry, rw, rh, 12.0, 1.0, DUDAN_INDIGO_RIM, 0.45);
                    let rkey = (rules_text, rtw, rh, 12);
                    if let Some(mask) = self.text_cache.masks.get(&rkey) {
                        canvas.blit_text_mask(rx + 13, ry, mask, 0xCBD5E1, 0.94);
                    }
                    stack_bottom_y = ry + rh;
                }
            }

            // 5b. Discreet top-right Clark / agent status toast pill.
            if let Some((badge, badge_w, title, title_w, body, body_w)) = toast_plan {
                let top_row_w = badge_w.map(|w| w + 22).unwrap_or(0)
                    + title_w.unwrap_or(0);
                let content_w = top_row_w.max(body_w.unwrap_or(0)).clamp(120, 380);
                let tw = (content_w + 28).min((mon.width - 40).max(120));
                let th = if title.is_some() && body.is_some() { 58 } else { 38 };
                let tx = (mon.width - tw - 20).max(16);
                let ty = 18;

                canvas.fill_rounded_rect(tx - 2, ty + 2, tw + 4, th + 4, 16.0, 0x000000, 0.28);
                canvas.fill_rounded_rect(tx, ty, tw, th, 14.0, 0x101629, 0.92);
                canvas.stroke_rounded_rect_gradient(
                    tx,
                    ty,
                    tw,
                    th,
                    14.0,
                    1.2,
                    DUDAN_COBALT,
                    DUDAN_VIOLET,
                    0.72,
                );

                let mut cur_x = tx + 14;
                let row1_y = ty + 8;
                if let (Some(ref btxt), Some(bw_m)) = (&badge, badge_w) {
                    let chip_w = bw_m + 14;
                    canvas.fill_rounded_rect(cur_x, row1_y + 1, chip_w, 20, 10.0, DUDAN_VIOLET, 0.26);
                    canvas.stroke_rounded_rect(cur_x, row1_y + 1, chip_w, 20, 10.0, 1.0, DUDAN_VIOLET, 0.78);
                    let key = (btxt.clone(), bw_m, 20, 12);
                    if let Some(mask) = self.text_cache.masks.get(&key) {
                        canvas.blit_text_mask(cur_x + 7, row1_y + 1, mask, 0xE9D5FF, 0.98);
                    }
                    cur_x += chip_w + 8;
                }
                if let (Some(ref ttxt), Some(tw_m)) = (&title, title_w) {
                    let key = (ttxt.clone(), tw_m, 22, 14);
                    if let Some(mask) = self.text_cache.masks.get(&key) {
                        canvas.blit_text_mask(cur_x, row1_y, mask, DUDAN_LAVENDER_WHITE, 0.98);
                    }
                }
                if let (Some(ref btxt), Some(bw_m)) = (&body, body_w) {
                    let body_y = if title.is_some() || badge.is_some() {
                        ty + 32
                    } else {
                        ty + 9
                    };
                    let key = (btxt.clone(), bw_m, 20, 12);
                    if let Some(mask) = self.text_cache.masks.get(&key) {
                        canvas.blit_text_mask(tx + 14, body_y, mask, 0xCBD5E1, 0.92);
                    }
                }
            }

            // 6. Bold obsidian-midnight live on-screen typing / message capsule.
            if let Some((txt, typing, bw, bh, text_w, measured)) = bubble_plan {
                let bx = (mon.width - bw) / 2;
                let by = stack_bottom_y + 14;
                let br = (bh as f32) / 2.0;

                canvas.fill_rounded_rect(bx - 3, by + 2, bw + 6, bh + 6, br + 3.0, 0x000000, 0.34);
                canvas.fill_rounded_rect(bx, by, bw, bh, br, 0x060913, 0.95);
                canvas.stroke_rounded_rect_gradient(
                    bx,
                    by,
                    bw,
                    bh,
                    br,
                    1.1,
                    DUDAN_COBALT,
                    DUDAN_VIOLET,
                    0.32,
                );

                if !txt.is_empty() {
                    let bkey = (txt, text_w, bh, 28);
                    if let Some(mask) = self.text_cache.masks.get(&bkey) {
                        canvas.blit_text_mask(bx + 24, by, mask, 0xFFFFFF, 0.99);
                    }
                }

                if typing {
                    let dot_cx = if measured > 0 {
                        (bx + 24 + measured + 15) as f32
                    } else {
                        (bx + bw / 2) as f32
                    };
                    let dot_cy = (by + bh / 2) as f32;
                    let dot_r = 9.0 + 0.5 * (t * 7.5).sin();
                    canvas.fill_circle(dot_cx, dot_cy, dot_r, 0xFFFFFF, 0.98);
                }
            }

            drop(canvas);
            surface.present(slot.hwnd, mon.x, mon.y);
            slot.visible = true;
        }

        if !stop_registered {
            self.guard.clear_stop_button();
        }
    }
}

fn draw_stop_button(canvas: &mut Canvas<'_>, cx: f32, cy: f32, radius: f32) {
    canvas.fill_circle(cx, cy, radius, 0xFFFFFF, 0.97);
    let sq = (radius * 0.66).round() as i32;
    let x0 = cx.round() as i32 - sq / 2;
    let y0 = cy.round() as i32 - sq / 2;
    canvas.fill_rounded_rect(x0, y0, sq, sq, 2.2, 0x161D33, 0.96);
}

fn draw_state_edge_glow(
    canvas: &mut Canvas<'_>,
    state: &str,
    rgb: u32,
    t: f32,
    state_age: f32,
    audio_level: f32,
) {
    let breath = 0.5 + 0.5 * (t * 2.4).sin();
    match state {
        "waiting" => {
            let peak = 0.05 + 0.03 * breath + 0.10 * audio_level;
            let rim = 0.14 + 0.06 * breath + 0.22 * audio_level;
            let glow_rgb = if audio_level > 0.16 {
                0xF59E0B
            } else {
                DUDAN_INDIGO_RIM
            };
            canvas.draw_edge_glow(14, glow_rgb, peak, rim);
        }
        "listening" => {
            let peak = 0.14 + 0.05 * breath + 0.11 * audio_level;
            let rim = 0.36 + 0.12 * breath + 0.24 * audio_level;
            canvas.draw_edge_glow(24, rgb, peak, rim);
        }
        "thinking" => {
            let peak = 0.11 + 0.05 * breath;
            let rim = 0.30 + 0.12 * breath;
            canvas.draw_edge_glow(20, DUDAN_INDIGO_RIM, peak, rim);
        }
        "working" | "acting" => {
            let peak = 0.14 + 0.05 * breath;
            let rim = 0.38 + 0.14 * breath;
            let edge_rgb = lerp_rgb(DUDAN_COBALT, DUDAN_VIOLET, breath);
            canvas.draw_edge_glow(24, edge_rgb, peak, rim);
        }
        "confirm" => {
            let urgent = 0.5 + 0.5 * (t * 6.0).sin();
            let peak = 0.18 + 0.09 * urgent;
            let rim = 0.50 + 0.24 * urgent;
            canvas.draw_edge_glow(28, rgb, peak, rim);
        }
        "done" => {
            let fade = (1.0 - state_age / 0.65).clamp(0.0, 1.0);
            if fade > 0.02 {
                canvas.draw_edge_glow(20, rgb, 0.14 * fade, 0.34 * fade);
            }
        }
        "error" => {
            let fade = (1.0 - state_age / 0.75).clamp(0.0, 1.0);
            if fade > 0.02 {
                canvas.draw_edge_glow(24, rgb, 0.20 * fade, 0.46 * fade);
            }
        }
        _ => {}
    }
}

fn draw_click_ripple(canvas: &mut Canvas<'_>, x: f32, y: f32, age_secs: f32, rgb: u32) {
    let p = (age_secs / RIPPLE_LIFETIME_SECS).clamp(0.0, 1.0);
    if p >= 1.0 {
        return;
    }
    let ease = 1.0 - (1.0 - p).powi(3);

    if p < 0.40 {
        let wf = 1.0 - p / 0.40;
        canvas.fill_circle(x, y, 8.0 + 14.0 * ease, rgb, 0.16 * wf);
    }

    let r1 = 6.0 + 38.0 * ease;
    let t1 = 2.8 - 1.6 * p;
    let a1 = 0.92 * (1.0 - p).powf(1.35);
    canvas.stroke_circle(x, y, r1, t1, rgb, a1);

    if age_secs > 0.07 {
        let p2 = ((age_secs - 0.07) / (RIPPLE_LIFETIME_SECS - 0.07)).clamp(0.0, 1.0);
        let e2 = 1.0 - (1.0 - p2).powi(3);
        let r2 = 4.0 + 24.0 * e2;
        let t2 = 1.8 - 0.9 * p2;
        let a2 = 0.62 * (1.0 - p2).powf(1.4);
        canvas.stroke_circle(x, y, r2, t2, DUDAN_VIOLET, a2);
    }

    if age_secs < 0.15 {
        let cf = 1.0 - age_secs / 0.15;
        canvas.fill_circle(x, y, 4.5 * cf + 1.0, 0xFFFFFF, 0.88 * cf);
    }
}

/// 4-bar live voice waveform placed beside the circular stop button.
fn draw_waveform_bars(
    canvas: &mut Canvas<'_>,
    right_x: i32,
    center_y: i32,
    t: f32,
    audio_level: f32,
    rgb: u32,
) {
    const WEIGHTS: [f32; 4] = [0.54, 0.95, 1.0, 0.58];
    const PHASES: [f32; 4] = [0.0, 1.4, 2.7, 4.1];
    let bar_w = 3;
    let step = 6;
    let start_x = right_x - (3 * step + bar_w);

    for i in 0..4 {
        let idle = 0.14 + 0.10 * (0.5 + 0.5 * (t * 3.8 + PHASES[i]).sin());
        let voice = audio_level
            * WEIGHTS[i]
            * (0.65 + 0.35 * (0.5 + 0.5 * (t * 13.0 + PHASES[i] * 1.6).sin()));
        let level = (idle + voice).clamp(0.14, 1.0);
        let bh = (4.0 + 14.0 * level).round() as i32;
        let bx = start_x + (i as i32) * step;
        let by = center_y - bh / 2;
        canvas.fill_rounded_rect(bx, by, bar_w, bh, 1.5, rgb, 0.92);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn annotation_reanchoring_tracks_window_moves_and_hides_when_minimized_or_closed() {
        let ann = AnnotationDto {
            id: "blocker-1".into(),
            kind: "circle".into(),
            x: 200,
            y: 300,
            w: 48,
            h: 48,
            label: Some("Blocking review".into()),
            color_hex: Some("#F59E0B".into()),
            anchor_hwnd: Some(0x1234),
            rel_x: Some(40),
            rel_y: Some(80),
            ttl_ms: Some(10_000),
        };
        let win_initial = WindowAnchorState {
            exists: true,
            visible: true,
            minimized: false,
            left: 100,
            top: 200,
            right: 900,
            bottom: 800,
        };
        assert_eq!(resolve_annotation_position(&ann, Some(win_initial)), Some((140, 280)));

        // Window dragged onto secondary monitor with negative X
        let win_moved = WindowAnchorState {
            left: -1400,
            top: 50,
            right: -600,
            bottom: 650,
            ..win_initial
        };
        assert_eq!(resolve_annotation_position(&ann, Some(win_moved)), Some((-1360, 130)));

        // Minimized -> hidden (None)
        let win_min = WindowAnchorState {
            minimized: true,
            ..win_moved
        };
        assert_eq!(resolve_annotation_position(&ann, Some(win_min)), None);

        // Closed -> hidden (None)
        let win_closed = WindowAnchorState {
            exists: false,
            visible: false,
            ..win_moved
        };
        assert_eq!(resolve_annotation_position(&ann, Some(win_closed)), None);

        // Unanchored annotation uses static screen coords
        let unanchored = AnnotationDto {
            anchor_hwnd: None,
            ..ann
        };
        assert_eq!(resolve_annotation_position(&unanchored, None), Some((200, 300)));
    }

    #[test]
    fn parses_hex_colors_safely() {
        assert_eq!(parse_color_hex(Some("#F59E0B"), 0), 0xF59E0B);
        assert_eq!(parse_color_hex(Some("3B82F6"), 0), 0x3B82F6);
        assert_eq!(parse_color_hex(Some("0xEF4444"), 0), 0xEF4444);
        assert_eq!(parse_color_hex(Some("invalid"), 0x112233), 0x112233);
        assert_eq!(parse_color_hex(None, 0x112233), 0x112233);
    }

    #[test]
    fn all_five_annotation_kinds_and_mic_icon_render_cleanly() {
        let w = 400;
        let h = 260;
        let mut px = vec![0u8; (w * h * 4) as usize];
        let mut dirty = Vec::new();
        let mon = MonitorInfo {
            index: 0,
            primary: true,
            x: 0,
            y: 0,
            width: w,
            height: h,
            name: "DISPLAY1".into(),
            dpi_x: 96,
            dpi_y: 96,
            scale_percent: 100,
        };
        let empty_masks = HashMap::new();
        {
            let mut canvas = Canvas {
                w,
                h,
                px: &mut px,
                dirty: &mut dirty,
            };
            for (kind, x, y, aw, ah) in [
                ("circle", 50, 50, 40, 40),
                ("box", 120, 40, 70, 40),
                ("arrow", 220, 40, 60, 40),
                ("callout", 80, 150, 0, 0),
                ("pin", 260, 150, 0, 0),
            ] {
                let ann = ResolvedAnnotation {
                    kind: kind.into(),
                    x,
                    y,
                    w: aw,
                    h: ah,
                    label: None,
                    color: DUDAN_COBALT,
                    alpha: 1.0,
                };
                assert!(ann.intersects_monitor(&mon));
                draw_annotation(&mut canvas, &ann, &mon, 0.5, None, &empty_masks);
            }
            draw_mic_or_pause_icon(&mut canvas, 340.0, 60.0, false, true);
            draw_mic_or_pause_icon(&mut canvas, 340.0, 110.0, true, false);
        }
        let non_zero = px.chunks_exact(4).filter(|c| c[3] > 0).count();
        assert!(non_zero > 1200);
        assert!(!dirty.is_empty());
    }

    #[test]
    fn edge_glow_only_paints_perimeter_and_dirty_clear_restores_zero() {
        let w = 160;
        let h = 100;
        let mut px = vec![0u8; (w * h * 4) as usize];
        let mut dirty = Vec::new();
        {
            let mut canvas = Canvas {
                w,
                h,
                px: &mut px,
                dirty: &mut dirty,
            };
            canvas.draw_edge_glow(16, 0x0285FF, 0.20, 0.45);
        }

        assert!(px[3] > 50, "top-left corner should have visible glow alpha");
        let center_idx = ((h / 2) * w + (w / 2)) as usize * 4;
        assert_eq!(px[center_idx + 3], 0, "center must remain unobstructed");
        assert_eq!(dirty.len(), 4);

        let stride = (w as usize) * 4;
        for r in dirty.drain(..) {
            let row_bytes = (r.x1 - r.x0 + 1) as usize * 4;
            let col_off = r.x0 as usize * 4;
            for y in r.y0..=r.y1 {
                let start = (y as usize) * stride + col_off;
                px[start..start + row_bytes].fill(0);
            }
        }
        assert!(px.iter().all(|&b| b == 0));
    }

    #[test]
    fn orb_ripple_waveform_and_stop_button_render_cleanly() {
        let w = 220;
        let h = 160;
        let mut px = vec![0u8; (w * h * 4) as usize];
        let mut dirty = Vec::new();
        {
            let mut canvas = Canvas {
                w,
                h,
                px: &mut px,
                dirty: &mut dirty,
            };
            canvas.draw_dudan_orb(110.0, 42.0, 22.0, 0.7, false);
            draw_click_ripple(&mut canvas, 80.0, 110.0, 0.12, DUDAN_COBALT);
            draw_waveform_bars(&mut canvas, 175, 110, 0.5, 0.75, 0xFFFFFF);
            draw_stop_button(&mut canvas, 198.0, 110.0, 12.0);
        }
        let non_zero = px.chunks_exact(4).filter(|c| c[3] > 0).count();
        assert!(non_zero > 900);
        assert!(!dirty.is_empty());
        assert!(typing_linger_secs("Hi") >= 2.3);
        assert!(
            typing_linger_secs("This is a much longer sentence that takes several seconds to read")
                >= 5.0
        );
    }

    #[test]
    fn optional_visual_preview_export() {
        let Ok(out_dir) = std::env::var("DUDAN_OVERLAY_PREVIEW_DIR") else {
            return;
        };
        let _ = std::fs::create_dir_all(&out_dir);
        let w = 960;
        let h = 420;
        let theme = OverlayTheme::default();
        let mut text_cache = unsafe { TextCache::new() };

        let save_composite = |name: &str, overlay_bgra: &[u8], light_bg: bool| {
            let mut rgb = vec![0u8; (w * h * 3) as usize];
            for y in 0..h {
                for x in 0..w {
                    let (bg_r, bg_g, bg_b) = if light_bg {
                        (246.0f32, 248.0f32, 251.0f32)
                    } else {
                        let grid = if x % 48 == 0 || y % 48 == 0 { 7.0 } else { 0.0 };
                        (20.0 + grid, 23.0 + grid, 30.0 + grid)
                    };
                    let si = ((y * w + x) * 4) as usize;
                    let sb = overlay_bgra[si] as f32;
                    let sg = overlay_bgra[si + 1] as f32;
                    let sr = overlay_bgra[si + 2] as f32;
                    let sa = overlay_bgra[si + 3] as f32 / 255.0;
                    let di = ((y * w + x) * 3) as usize;
                    rgb[di] = (sr + bg_r * (1.0 - sa)).clamp(0.0, 255.0).round() as u8;
                    rgb[di + 1] = (sg + bg_g * (1.0 - sa)).clamp(0.0, 255.0).round() as u8;
                    rgb[di + 2] = (sb + bg_b * (1.0 - sa)).clamp(0.0, 255.0).round() as u8;
                }
            }
            let mut jpg = Vec::new();
            let enc = jpeg_encoder::Encoder::new(&mut jpg, 93);
            enc.encode(&rgb, w as u16, h as u16, jpeg_encoder::ColorType::Rgb)
                .unwrap();
            std::fs::write(format!("{out_dir}/{name}.jpg"), jpg).unwrap();
        };

        {
            let mut px = vec![0u8; (w * h * 4) as usize];
            let mut dirty = Vec::new();
            let cap = "Talk or type";
            let sub = "Explore CAPTCHA examples";
            let cw = unsafe { text_cache.measure_width(cap, 16) };
            let pill_w = (38 + cw + 84).max(268);
            let pill_h = 42;
            let pill_x = (w - pill_w) / 2;
            let pill_y = 28;
            let sw = unsafe { text_cache.measure_width(sub, 14) };
            let sub_w = sw + 34;
            unsafe {
                let _ = text_cache.get_or_rasterize(cap, cw + 8, pill_h, 16);
                let _ = text_cache.get_or_rasterize(sub, sw + 6, 34, 14);
            }
            let mut canvas = Canvas {
                w,
                h,
                px: &mut px,
                dirty: &mut dirty,
            };
            draw_state_edge_glow(&mut canvas, "waiting", 0xFFFFFF, 0.5, 0.5, 0.08);
            canvas.fill_rounded_rect(
                pill_x - 3,
                pill_y + 1,
                pill_w + 6,
                pill_h + 5,
                24.0,
                0x000000,
                0.22,
            );
            canvas.fill_rounded_rect(pill_x, pill_y, pill_w, pill_h, 21.0, 0x151B2E, 0.88);
            canvas.stroke_rounded_rect_gradient(
                pill_x,
                pill_y,
                pill_w,
                pill_h,
                21.0,
                1.25,
                DUDAN_COBALT,
                DUDAN_VIOLET,
                0.58,
            );
            draw_mic_or_pause_icon(
                &mut canvas,
                (pill_x + 20) as f32,
                (pill_y + pill_h / 2) as f32,
                false,
                false,
            );
            if let Some(m) = text_cache.masks.get(&(cap.to_string(), cw + 8, pill_h, 16)) {
                canvas.blit_text_mask(pill_x + 38, pill_y, m, DUDAN_LAVENDER_WHITE, 0.99);
            }
            draw_waveform_bars(
                &mut canvas,
                pill_x + pill_w - 46,
                pill_y + pill_h / 2,
                0.5,
                0.35,
                0xC7D2FE,
            );
            draw_stop_button(
                &mut canvas,
                (pill_x + pill_w) as f32 - 20.5,
                (pill_y + pill_h / 2) as f32,
                13.0,
            );

            let sub_x = (w - sub_w) / 2;
            let sub_y = pill_y + pill_h + 8;
            canvas.fill_rounded_rect(
                sub_x - 2,
                sub_y + 1,
                sub_w + 4,
                38,
                19.0,
                0x000000,
                0.18,
            );
            canvas.fill_rounded_rect(sub_x, sub_y, sub_w, 34, 17.0, 0x13192B, 0.86);
            canvas.stroke_rounded_rect_gradient(
                sub_x,
                sub_y,
                sub_w,
                34,
                17.0,
                1.05,
                DUDAN_COBALT,
                DUDAN_VIOLET,
                0.48,
            );
            if let Some(m) = text_cache.masks.get(&(sub.to_string(), sw + 6, 34, 14)) {
                canvas.blit_text_mask_shimmer(
                    sub_x + 17,
                    sub_y,
                    m,
                    DUDAN_LAVENDER_WHITE,
                    0.96,
                    0.45,
                );
            }
            save_composite("dudan_waiting_distilled", &px, true);
        }

        for (name, typing) in [("dudan_typing_active", true), ("dudan_typing_done", false)] {
            let mut px = vec![0u8; (w * h * 4) as usize];
            let mut dirty = Vec::new();
            let cap = "Working";
            let msg = "Hi, live viewers!";
            let cw = unsafe { text_cache.measure_width(cap, 16) };
            let pill_w = (18 + cw + 42).max(116);
            let pill_h = 38;
            let pill_x = (w - pill_w) / 2;
            let pill_y = 62;
            let mw = unsafe { text_cache.measure_width(msg, 28) };
            let bw = 24 + mw + (if typing { 30 } else { 0 }) + 24;
            let bh = 58;
            let bx = (w - bw) / 2;
            let by = pill_y + pill_h + 14;
            unsafe {
                let _ = text_cache.get_or_rasterize(cap, cw + 8, pill_h, 16);
                let _ = text_cache.get_or_rasterize(msg, mw + 10, bh, 28);
            }
            let mut canvas = Canvas {
                w,
                h,
                px: &mut px,
                dirty: &mut dirty,
            };
            draw_state_edge_glow(&mut canvas, "acting", theme.accent_rgb, 0.9, 0.9, 0.0);
            canvas.fill_rounded_rect(
                pill_x - 3,
                pill_y + 1,
                pill_w + 6,
                pill_h + 5,
                22.0,
                0x000000,
                0.24,
            );
            canvas.fill_rounded_rect(pill_x, pill_y, pill_w, pill_h, 19.0, 0x101629, 0.88);
            canvas.stroke_rounded_rect_gradient(
                pill_x,
                pill_y,
                pill_w,
                pill_h,
                19.0,
                1.25,
                DUDAN_COBALT,
                DUDAN_VIOLET,
                0.68,
            );
            if let Some(m) = text_cache.masks.get(&(cap.to_string(), cw + 8, pill_h, 16)) {
                canvas.blit_text_mask(pill_x + 18, pill_y, m, DUDAN_LAVENDER_WHITE, 0.99);
            }
            draw_stop_button(
                &mut canvas,
                (pill_x + pill_w) as f32 - 19.5,
                (pill_y + pill_h / 2) as f32,
                12.0,
            );
            canvas.draw_dudan_orb((w / 2) as f32, (pill_y - 20) as f32, 22.0, 0.9, false);

            canvas.fill_rounded_rect(bx - 3, by + 2, bw + 6, bh + 6, 32.0, 0x000000, 0.34);
            canvas.fill_rounded_rect(bx, by, bw, bh, 29.0, 0x060913, 0.95);
            canvas.stroke_rounded_rect_gradient(
                bx,
                by,
                bw,
                bh,
                29.0,
                1.1,
                DUDAN_COBALT,
                DUDAN_VIOLET,
                0.32,
            );
            if let Some(m) = text_cache.masks.get(&(msg.to_string(), mw + 10, bh, 28)) {
                canvas.blit_text_mask(bx + 24, by, m, 0xFFFFFF, 0.99);
            }
            if typing {
                canvas.fill_circle(
                    (bx + 24 + mw + 15) as f32,
                    (by + bh / 2) as f32,
                    9.0,
                    0xFFFFFF,
                    0.98,
                );
            }
            save_composite(name, &px, false);
        }
    }
}
