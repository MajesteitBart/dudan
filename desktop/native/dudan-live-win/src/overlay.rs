use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::mpsc::{self, Sender};
use std::sync::Arc;
use std::thread;
use std::time::Instant;

use windows::core::w;
use windows::Win32::Foundation::{
    COLORREF, HINSTANCE, HWND, LPARAM, LRESULT, POINT, RECT, SIZE, WPARAM,
};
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
    SW_HIDE, SW_SHOWNOACTIVATE, ULW_ALPHA, WDA_EXCLUDEFROMCAPTURE, WDA_NONE, WM_APP, WM_QUIT,
    WM_TIMER, WNDCLASSW, WS_EX_LAYERED, WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW, WS_EX_TOPMOST,
    WS_EX_TRANSPARENT, WS_POPUP,
};

use crate::capture::enumerate_monitors;
use crate::input::{cursor_pos, InputGuard};
use crate::protocol::{AnnotationDto, MonitorInfo, RectDto};

const WM_OVERLAY_UPDATE: u32 = WM_APP + 7;
const TIMER_ANIM_ID: usize = 1;
const ANIM_INTERVAL_MS: u32 = 16; // ~60 fps while visible; killed when idle (0% CPU at rest)
const MAX_ANNOTATIONS: usize = 32;

const DUDAN_COBALT: u32 = 0x3B82F6;
const DUDAN_LAVENDER_WHITE: u32 = 0xEEF0FF;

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
    pub allow_capture: bool,
    pub ink_rgb: u32,
    pub bg_rgb: u32,
    pub accent_rgb: u32,
}

impl Default for OverlayTheme {
    fn default() -> Self {
        Self {
            allow_capture: std::env::var("DUDAN_LIVE_ALLOW_CAPTURE_OVERLAY").as_deref() == Ok("1"),
            ink_rgb: 0xF3F5F8,
            bg_rgb: 0x12151C,
            accent_rgb: 0x0285FF,
        }
    }
}

#[derive(Clone, Debug)]
pub struct OverlaySpec {
    pub target: Option<(i32, i32)>,
    pub highlight: Option<RectDto>,
    pub annotations: Option<Vec<AnnotationDto>>,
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
    join: Option<thread::JoinHandle<()>>,
}

unsafe fn create_overlay_hwnd(hinst: HINSTANCE, allow_capture: bool) -> HWND {
    let hwnd = CreateWindowExW(
        WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE | WS_EX_TOPMOST | WS_EX_TOOLWINDOW,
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

    // Exclude from screen capture by default so snapshots never see Dudan's own overlay.
    // Opt-in demo recordings can set DUDAN_LIVE_ALLOW_CAPTURE_OVERLAY=1 to capture the live overlay on video.
    if !hwnd.0.is_null() && !allow_capture {
        let _ = SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE);
    }
    hwnd
}

impl OverlayHandle {
    pub fn start(guard: Arc<InputGuard>, emit: crate::hooks::EventEmitter) -> Self {
        let (tx, rx) = mpsc::channel::<OverlayMsg>();
        let (ready_tx, ready_rx) = mpsc::channel::<usize>();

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

                let hwnd = create_overlay_hwnd(hinst, OverlayTheme::default().allow_capture);
                let _ = ready_tx.send(hwnd.0 as usize);
                let mut runner = OverlayRunner::new(hinst, hwnd, guard);
                let mut pointing = false;
                let mut msg = MSG::default();

                while GetMessageW(&mut msg, None, 0, 0).as_bool() {
                    if msg.message == WM_OVERLAY_UPDATE {
                        let mut should_render = false;
                        while let Ok(item) = rx.try_recv() {
                            match item {
                                OverlayMsg::SetTheme(t) => {
                                    if runner.theme.allow_capture != t.allow_capture {
                                        let affinity = if t.allow_capture {
                                            WDA_NONE
                                        } else {
                                            WDA_EXCLUDEFROMCAPTURE
                                        };
                                        for slot in &runner.slots {
                                            let _ = SetWindowDisplayAffinity(slot.hwnd, affinity);
                                        }
                                    }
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
                    if pointing != runner.pointing {
                        pointing = runner.pointing;
                        emit(serde_json::json!({"event": "pointer_visible", "visible": pointing}));
                    }
                }
                runner.shutdown();
            })
            .expect("spawn overlay thread");

        let hwnd_raw = ready_rx.recv().unwrap_or(0);
        Self {
            tx,
            hwnd_raw,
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

    unsafe fn present(&self, hwnd: HWND, dst_x: i32, dst_y: i32) -> bool {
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
        let presented = UpdateLayeredWindow(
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
        presented.is_ok()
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
                            let lum =
                                ((slice[i] as u16 + slice[i + 1] as u16 + slice[i + 2] as u16) / 3)
                                    as u8;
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
        self.draw_line(
            x2,
            y2,
            bx + px * wing,
            by + py * wing,
            2.8,
            rgb,
            0.98 * alpha,
        );
        self.draw_line(
            x2,
            y2,
            bx - px * wing,
            by - py * wing,
            2.8,
            rgb,
            0.98 * alpha,
        );
        self.fill_circle(x2, y2, 3.0, 0xFFFFFF, 0.92 * alpha);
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
    canvas.fill_rounded_rect(lx, ly, lw, lh, 11.0, 0x0a0a0a, 0.94 * alpha);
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
            let cx = if ann.w > 0 {
                rx as f32 + ann.w as f32 * 0.5
            } else {
                rx as f32
            };
            let cy = if ann.h > 0 {
                ry as f32 + ann.h as f32 * 0.5
            } else {
                ry as f32
            };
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
                (
                    rx as f32,
                    ry as f32,
                    (rx + ann.w) as f32,
                    (ry + ann.h) as f32,
                )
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
                canvas.fill_rounded_rect(
                    cx - 2,
                    cy + 1,
                    cw + 4,
                    ch + 4,
                    15.0,
                    0x000000,
                    0.30 * alpha,
                );
                canvas.fill_rounded_rect(cx, cy, cw, ch, 14.0, 0x0a0a0a, 0.95 * alpha);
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
                draw_annotation_label_pill(canvas, rx + 14, ry - 12, text, tw, color, alpha, masks);
            }
        }
        _ => {
            // Default: "box"
            let bw = ann.w.max(24);
            let bh = ann.h.max(20);
            canvas.fill_rounded_rect(rx, ry, bw, bh, 8.0, color, 0.13 * alpha);
            canvas.stroke_rounded_rect(rx, ry, bw, bh, 8.0, 2.3, color, 0.94 * alpha);
            if let (Some(ref text), Some(tw)) = (&ann.label, label_width) {
                draw_annotation_label_pill(canvas, rx, ry - 28, text, tw, color, alpha, masks);
            }
        }
    }
}

// Dudan Soft is a 32-bit Windows CUR with a 40-byte BITMAPINFOHEADER.
// Draw it on the click-through surface only while the helper owns the pointer.
// Its hotspot stays fixed through a press, including at non-integer display scales.
const POINTER: &[u8; 4286] = include_bytes!("dudan.cur");
const TIP_X: f32 = POINTER[10] as f32;
const TIP_Y: f32 = POINTER[12] as f32;

// The OS renders its cursor above all layered windows. Leave room for it without
// changing the user's cursor scheme. Mirror the offset at the monitor's right edge.
fn companion_tip(x: i32, y: i32, w: i32, h: i32, scale: f32) -> (i32, i32) {
    let dp = |n: f32| (n * scale).ceil() as i32;
    let left = if x + dp(54.0) <= w {
        x + dp(22.0)
    } else {
        x - dp(46.0)
    };
    (
        left.max(dp(1.0)),
        (y - dp(6.0)).clamp(dp(9.0), (h - dp(23.0)).max(dp(9.0))),
    )
}

// Interpolate premultiplied samples so the transparent rim stays smooth at laptop DPI.
fn pointer_pixel(u: f32, v: f32) -> (u32, f32) {
    let (x, y) = (u as usize, v as usize);
    let (fx, fy) = (u.fract(), v.fract());
    let mut color = [0.0; 3];
    let mut alpha = 0.0;
    for (row, wy) in [(y, 1.0 - fy), ((y + 1).min(31), fy)] {
        for (col, wx) in [(x, 1.0 - fx), ((x + 1).min(31), fx)] {
            let i = 62 + ((31 - row) * 32 + col) * 4;
            let weight = POINTER[i + 3] as f32 * wx * wy;
            alpha += weight;
            for k in 0..3 {
                color[k] += POINTER[i + k] as f32 * weight;
            }
        }
    }
    let [b, g, r] = color.map(|c| (c / alpha.max(0.001)).round() as u8);
    (u32::from_be_bytes([0, r, g, b]), alpha / 255.0)
}

fn draw_pointer(
    canvas: &mut Canvas<'_>,
    target: (i32, i32),
    scale: f32,
    gaze: (f32, f32),
    blink: f32,
    press: f32,
) {
    let zoom = scale * (1.0 - press * 0.095);
    let (tx, ty) = target;
    let left = tx - (TIP_X * zoom).ceil() as i32;
    let top = ty - (TIP_Y * zoom).ceil() as i32;
    let right = tx + ((32.0 - TIP_X) * zoom).ceil() as i32;
    let bottom = ty + ((32.0 - TIP_Y) * zoom).ceil() as i32;
    canvas.mark_dirty(left, top, right, bottom);
    for y in top..bottom {
        let v = (y - ty) as f32 / zoom + TIP_Y;
        if !(0.0..32.0).contains(&v) {
            continue;
        }
        for x in left..right {
            let u = (x - tx) as f32 / zoom + TIP_X;
            if !(0.0..32.0).contains(&u) {
                continue;
            }
            // Bottom-up BGRA. Use the original texture, replacing only the moving eyes.
            let (mut rgb, alpha) = pointer_pixel(u, v);
            let (cx, radius) = if u < 15.6 { (11.8, 3.8) } else { (19.1, 3.4) };
            let dx = (u - cx) / radius;
            let dy = (v - 13.15) / (radius * 1.14);
            if dx * dx + dy * dy < 1.08 {
                let open_y = dy / blink.max(0.08);
                let px = dx - 0.43 * gaze.0;
                let py = open_y - 0.41 * gaze.1;
                rgb = if dx * dx + open_y * open_y > 1.0 {
                    0x201397
                } else if (px - 0.16).hypot(py + 0.26) < 0.165 {
                    0xffffff
                } else if px * px + py * py < 0.36 {
                    0x211b25
                } else if dy > 0.62 {
                    0xdbcac6
                } else {
                    0xfff6ec
                };
            }
            canvas.blend_pixel(x, y, rgb, alpha);
        }
    }
}

struct OverlayRunner {
    hinst: HINSTANCE,
    primary_hwnd: HWND,
    guard: Arc<InputGuard>,
    theme: OverlayTheme,
    spec: Option<OverlaySpec>,
    annotations: Vec<LiveAnnotation>,
    started_at: Instant,
    slots: Vec<MonitorSurfaceSlot>,
    text_cache: TextCache,
    timer_running: bool,
    pointing: bool,
    glance: Option<(Instant, f32, f32)>,
    gaze: (f32, f32),
}

impl OverlayRunner {
    unsafe fn new(hinst: HINSTANCE, primary_hwnd: HWND, guard: Arc<InputGuard>) -> Self {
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
            theme: OverlayTheme::default(),
            spec: None,
            annotations: Vec::new(),
            started_at: now,
            slots: vec![primary_slot],
            text_cache: TextCache::new(),
            timer_running: false,
            pointing: false,
            glance: None,
            gaze: (0.0, 0.0),
        }
    }

    fn is_active(&self) -> bool {
        !self.annotations.is_empty()
            || self.spec.as_ref().is_some_and(|s| s.highlight.is_some())
            || self.guard.acting.load(Ordering::Acquire)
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
        // A move can finish in a single frame. Keep the initial direction briefly
        // without delaying input or drawing a marker on the destination.
        if let Some((tx, ty)) = spec.target {
            let (x, y) = cursor_pos();
            self.glance = Some((Instant::now(), (tx - x) as f32, (ty - y) as f32));
        }
        self.spec = Some(spec);
    }

    unsafe fn clear(&mut self) {
        self.pointing = false;
        self.spec = None;
        self.annotations.clear();
        self.gaze = (0.0, 0.0);
        self.glance = None;
        self.stop_timer();
        for slot in &mut self.slots {
            slot.hide();
        }
    }

    unsafe fn start_timer(&mut self) {
        if !self.timer_running && !self.primary_hwnd.0.is_null() {
            let _ = SetTimer(
                Some(self.primary_hwnd),
                TIMER_ANIM_ID,
                ANIM_INTERVAL_MS,
                None,
            );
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
            let hwnd = create_overlay_hwnd(self.hinst, self.theme.allow_capture);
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
        for slot in &mut self.slots {
            slot.destroy();
        }
        self.text_cache.destroy();
    }

    unsafe fn tick_and_render(&mut self) {
        self.pointing = false;
        if self.primary_hwnd.0.is_null() {
            return;
        }
        let now = Instant::now();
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

        if !self.is_active() {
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

        let t = now.saturating_duration_since(self.started_at).as_secs_f32();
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

        let cursor = self.guard.acting.load(Ordering::Acquire).then(cursor_pos);
        let press = self
            .guard
            .last_click
            .lock()
            .ok()
            .and_then(|c| *c)
            .map(|at| (now.saturating_duration_since(at).as_secs_f32() / 0.22).min(1.0))
            .map(|u| (u * std::f32::consts::PI).sin())
            .unwrap_or_default();
        let blink = 1.0 - 0.9 * (((t % 3.8) / 0.16).min(1.0) * std::f32::consts::PI).sin();
        for (mon_idx, mon) in monitors.iter().enumerate() {
            let on_monitor = cursor.filter(|&(x, y)| {
                x >= mon.x && y >= mon.y && x < mon.x + mon.width && y < mon.y + mon.height
            });
            let highlight = self
                .spec
                .as_ref()
                .and_then(|s| s.highlight.as_ref())
                .filter(|r| {
                    r.x + r.width >= mon.x
                        && r.x <= mon.x + mon.width
                        && r.y + r.height >= mon.y
                        && r.y <= mon.y + mon.height
                });
            if on_monitor.is_none()
                && highlight.is_none()
                && !resolved_annotations
                    .iter()
                    .any(|a| a.intersects_monitor(mon))
            {
                self.slots[mon_idx].hide();
                continue;
            }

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

            if let Some(rect) = highlight {
                canvas.stroke_rounded_rect(
                    rect.x - mon.x,
                    rect.y - mon.y,
                    rect.width,
                    rect.height,
                    8.0,
                    2.0,
                    self.theme.accent_rgb,
                    0.92,
                );
            }
            // 2b. Multi-monitor + HWND-anchored desktop annotations!
            for (ann, &lw) in resolved_annotations.iter().zip(ann_label_widths.iter()) {
                if ann.intersects_monitor(mon) {
                    draw_annotation(&mut canvas, ann, mon, t, lw, &self.text_cache.masks);
                }
            }

            if let Some((x, y)) = on_monitor {
                let scale = (mon.dpi_x as f32 / 96.0).clamp(1.0, 4.0);
                let target = companion_tip(x - mon.x, y - mon.y, mon.width, mon.height, scale);
                let (dx, dy) = self
                    .glance
                    .filter(|(at, _, _)| now.saturating_duration_since(*at).as_millis() < 500)
                    .map(|(_, dx, dy)| (dx, dy))
                    .unwrap_or((-60.0 * scale, -24.0 * scale));
                let distance = dx.hypot(dy).max(1.0);
                let reach = 0.63 * (distance / (42.0 * scale)).tanh();
                self.gaze.0 += (reach * dx / distance - self.gaze.0) * 0.27;
                self.gaze.1 += (reach * dy / distance - self.gaze.1) * 0.27;
                draw_pointer(&mut canvas, target, scale, self.gaze, blink, press);
            }
            drop(canvas);
            slot.visible = surface.present(slot.hwnd, mon.x, mon.y);
            self.pointing |= slot.visible && on_monitor.is_some();
        }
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
        assert_eq!(
            resolve_annotation_position(&ann, Some(win_initial)),
            Some((140, 280))
        );

        // Window dragged onto secondary monitor with negative X
        let win_moved = WindowAnchorState {
            left: -1400,
            top: 50,
            right: -600,
            bottom: 650,
            ..win_initial
        };
        assert_eq!(
            resolve_annotation_position(&ann, Some(win_moved)),
            Some((-1360, 130))
        );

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
        assert_eq!(
            resolve_annotation_position(&unanchored, None),
            Some((200, 300))
        );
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
    fn all_five_annotation_kinds_render_cleanly() {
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
        }
        let non_zero = px.chunks_exact(4).filter(|c| c[3] > 0).count();
        assert!(non_zero > 1200);
        assert!(!dirty.is_empty());
    }

    #[test]
    fn companion_keeps_clear_of_windows_cursor_and_screen_edges() {
        for scale in [1.0, 1.25, 1.5, 2.0] {
            for (x, y) in [(0, 0), (799, 599), (400, 300)] {
                let (tx, ty) = companion_tip(x, y, 800, 600, scale);
                assert!(tx >= scale.ceil() as i32 && tx + (31.0 * scale).ceil() as i32 <= 800);
                assert!(
                    ty >= (9.0 * scale).ceil() as i32 && ty + (23.0 * scale).ceil() as i32 <= 600
                );
                assert!(tx > x + (18.0 * scale) as i32 || tx + ((31.0 * scale) as i32) < x);
            }
        }
    }

    #[test]
    fn soft_cursor_preserves_the_tip_through_scaling_and_press() {
        assert_eq!((TIP_X, TIP_Y), (1.0, 9.0));
        for (x, y) in [(12, 40), (0, 0), (99, 99)] {
            for zoom in [1.0, 1.25, 2.0] {
                for press in [0.0, 1.0] {
                    let mut px = vec![0u8; 100 * 100 * 4];
                    let mut dirty = Vec::new();
                    let mut canvas = Canvas {
                        w: 100,
                        h: 100,
                        px: &mut px,
                        dirty: &mut dirty,
                    };
                    draw_pointer(&mut canvas, (x, y), zoom, (0.0, 0.0), 1.0, press);
                    let tip = ((y * 100 + x) * 4) as usize;
                    assert!(px[tip] > px[tip + 2] && px[tip + 3] > 240);
                    assert_eq!(dirty.len(), 1);
                    assert!(dirty[0].x0 >= 0 && dirty[0].x1 < 100);
                    if (x, y) == (12, 40) {
                        assert!(px.chunks_exact(4).any(|p| p[2] == 255 && p[1] > 235));
                    }
                }
            }
        }
    }
}
