use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::Arc;
use std::thread;
use std::time::Instant;

use windows::core::w;
use windows::Win32::Foundation::{COLORREF, HWND, LPARAM, LRESULT, POINT, RECT, SIZE, WPARAM};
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
    CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetMessageW, KillTimer,
    PostMessageW, PostQuitMessage, RegisterClassW, SetTimer, SetWindowDisplayAffinity, ShowWindow,
    TranslateMessage, UpdateLayeredWindow, MSG, SW_HIDE, SW_SHOWNOACTIVATE, ULW_ALPHA,
    WDA_EXCLUDEFROMCAPTURE, WM_APP, WM_QUIT, WM_TIMER, WNDCLASSW, WS_EX_LAYERED, WS_EX_NOACTIVATE,
    WS_EX_TOOLWINDOW, WS_EX_TOPMOST, WS_EX_TRANSPARENT, WS_POPUP,
};

use crate::capture::{enumerate_monitors, monitor_for_point};
use crate::input::{cursor_pos, ClickButton, InputGuard, RippleEvent, TrailPoint};
use crate::protocol::RectDto;

const WM_OVERLAY_UPDATE: u32 = WM_APP + 7;
const TIMER_ANIM_ID: usize = 1;
const ANIM_INTERVAL_MS: u32 = 16; // ~60 fps while visible; killed when idle (0% CPU at rest)
const RIPPLE_LIFETIME_SECS: f32 = 0.48;
const TRAIL_LIFETIME_SECS: f32 = 0.18;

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
}

enum OverlayMsg {
    SetTheme(OverlayTheme),
    Update(OverlaySpec),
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

impl OverlayHandle {
    pub fn start(guard: Arc<InputGuard>) -> Self {
        let (tx, rx) = mpsc::channel::<OverlayMsg>();
        let (ready_tx, ready_rx) = mpsc::channel::<usize>();
        let audio_bits = Arc::new(AtomicU32::new(0.0f32.to_bits()));
        let audio_reader = Arc::clone(&audio_bits);

        let join = thread::Builder::new()
            .name("dudan-live-overlay".to_string())
            .spawn(move || unsafe {
                let hinst = GetModuleHandleW(None).unwrap_or_default();
                let class_name = w!("DudanLiveOverlayClass");
                let wc = WNDCLASSW {
                    lpfnWndProc: Some(wnd_proc),
                    hInstance: hinst.into(),
                    lpszClassName: class_name,
                    ..Default::default()
                };
                let _ = RegisterClassW(&wc);

                let hwnd = CreateWindowExW(
                    WS_EX_LAYERED
                        | WS_EX_TRANSPARENT
                        | WS_EX_NOACTIVATE
                        | WS_EX_TOPMOST
                        | WS_EX_TOOLWINDOW,
                    class_name,
                    w!("Dudan Live Overlay"),
                    WS_POPUP,
                    0,
                    0,
                    1,
                    1,
                    None,
                    None,
                    Some(hinst.into()),
                    None,
                )
                .unwrap_or_default();

                // Critical: exclude Dudan's overlay from every screen capture so the planner
                // never sees our orb, pills, typing bubble, cursor badge, ripples, or edge glow.
                if !hwnd.0.is_null() {
                    let _ = SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE);
                }

                let _ = ready_tx.send(hwnd.0 as usize);
                let mut runner = OverlayRunner::new(hwnd, guard, audio_reader);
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
            dirty: Vec::with_capacity(48),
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
        if self.masks.len() > 40 && !self.masks.contains_key(&key) {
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

        // `d` mark geometry centered cleanly inside the badge (scaled relative to radius ~22px).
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

        // Animated glowing Dudan iris orb inside the bowl of the `d`.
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

                // Soft rounded squircle badge matching dudan-app-icon.png silhouette.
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

                // Signature soft periwinkle-violet outer aura halo.
                if d_badge > 0.0 {
                    let h = (1.0 - d_badge / 10.0).clamp(0.0, 1.0);
                    let halo_a = (0.34 + 0.08 * (t * 2.8).sin()) * h * h;
                    self.blend_pixel(x, y, rim_rgb, halo_a);
                }

                let badge_cov = (0.5 - d_badge).clamp(0.0, 1.0);
                if badge_cov > 0.0 {
                    // Deep midnight navy glass body with subtle vertical indigo sheen.
                    let bg_t = ((py - (cy - half)) / (2.0 * half)).clamp(0.0, 1.0);
                    let body = lerp_rgb(0x11172E, 0x070B17, bg_t);
                    self.blend_pixel(x, y, body, 0.96 * badge_cov);

                    // Crisp gradient outer rim (cobalt bottom-left -> luminous violet top-right).
                    let rim_d = d_badge.abs() - 0.85;
                    let rim_cov = (0.5 - rim_d).clamp(0.0, 1.0);
                    if rim_cov > 0.0 {
                        self.blend_pixel(x, y, rim_rgb, 0.92 * rim_cov);
                    }

                    // --- Dudan lowercase `d` glyph ---
                    let db = (px - bowl_cx).hypot(py - bowl_cy);
                    let d_ring = (db - (bowl_r_out + bowl_r_in) * 0.5).abs()
                        - (bowl_r_out - bowl_r_in) * 0.5;

                    // Vertical stem with Dudan's signature diagonal cut across the top.
                    let stem_slope_y = if stem_x1 > stem_x0 {
                        let frac = ((px - stem_x0) / (stem_x1 - stem_x0)).clamp(0.0, 1.0);
                        stem_y_top_left + (stem_y_top_right - stem_y_top_left) * frac
                    } else {
                        stem_y_top_left
                    };
                    let d_stem_x = (px - (stem_x0 + stem_x1) * 0.5).abs() - (stem_x1 - stem_x0) * 0.5;
                    let d_stem_top = stem_slope_y - py;
                    let d_stem_bot = py - stem_y_bot;
                    let d_stem = d_stem_x.max(d_stem_top).max(d_stem_bot);

                    let d_letter = d_ring.min(d_stem);

                    // Subtle blue-violet halo behind the white `d` glyph.
                    if d_letter > 0.0 && d_letter < 3.6 {
                        let gh = (1.0 - d_letter / 3.6).clamp(0.0, 1.0);
                        self.blend_pixel(x, y, rim_rgb, 0.34 * gh * gh * badge_cov);
                    }

                    let letter_cov = (0.5 - d_letter).clamp(0.0, 1.0);
                    if letter_cov > 0.0 {
                        let lt = ((py - stem_y_top_right) / (bowl_cy + bowl_r_out - stem_y_top_right))
                            .clamp(0.0, 1.0);
                        let letter_rgb = lerp_rgb(0xFFFFFF, 0xDCE1F9, lt * 0.75);
                        self.blend_pixel(x, y, letter_rgb, 0.99 * letter_cov);
                    }

                    // Deep indigo socket + glowing cobalt-to-violet Dudan iris sphere inside the bowl.
                    let d_hole = db - (bowl_r_in + 0.4);
                    let hole_cov = (0.5 - d_hole).clamp(0.0, 1.0);
                    if hole_cov > 0.0 {
                        self.blend_pixel(x, y, 0x0A1542, 0.96 * hole_cov);
                        let di = (px - iris_cx).hypot(py - iris_cy) - iris_r;
                        let iris_cov = (0.5 - di).clamp(0.0, 1.0);
                        if iris_cov > 0.0 {
                            let gx = ((px - (iris_cx - iris_r)) / (2.0 * iris_r)).clamp(0.0, 1.0);
                            let gy = ((py - (iris_cy - iris_r)) / (2.0 * iris_r)).clamp(0.0, 1.0);
                            let base_iris = lerp_rgb(aura_left, aura_right, (gx * 0.65 + (1.0 - gy) * 0.35).clamp(0.0, 1.0));
                            // Bright upper-right specular orb highlight like dudan_mark.png.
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

    /// Draws a subtle breathing glow around the monitor's 4 edges, touching only the outer
    /// perimeter strips (zero overlap at corners and ~5% pixel coverage at 1440p).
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

struct OverlayRunner {
    hwnd: HWND,
    guard: Arc<InputGuard>,
    audio_bits: Arc<AtomicU32>,
    theme: OverlayTheme,
    spec: Option<OverlaySpec>,
    state_changed_at: Instant,
    started_at: Instant,
    surface: Option<LayeredSurface>,
    text_cache: TextCache,
    timer_running: bool,
    smooth_audio: f32,
    badge_alpha: f32,
    last_agent_pos: Option<(f32, f32)>,
    trail: VecDeque<TrailPoint>,
    ripples: Vec<RippleEvent>,
}

impl OverlayRunner {
    unsafe fn new(hwnd: HWND, guard: Arc<InputGuard>, audio_bits: Arc<AtomicU32>) -> Self {
        let now = Instant::now();
        Self {
            hwnd,
            guard,
            audio_bits,
            theme: OverlayTheme::default(),
            spec: None,
            state_changed_at: now,
            started_at: now,
            surface: None,
            text_cache: TextCache::new(),
            timer_running: false,
            smooth_audio: 0.0,
            badge_alpha: 0.0,
            last_agent_pos: None,
            trail: VecDeque::with_capacity(48),
            ripples: Vec::with_capacity(16),
        }
    }

    fn is_active(&self) -> bool {
        self.spec.is_some()
            || self.guard.acting.load(Ordering::Acquire)
            || self.badge_alpha > 0.01
            || !self.ripples.is_empty()
    }

    unsafe fn apply_spec(&mut self, spec: OverlaySpec) {
        if spec.state.eq_ignore_ascii_case("idle") {
            self.spec = None;
            self.guard.clear_stop_button();
            return;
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
        self.smooth_audio = 0.0;
        self.badge_alpha = 0.0;
        self.last_agent_pos = None;
        self.trail.clear();
        self.ripples.clear();
        self.guard.clear_stop_button();
        self.guard.clear_typing_progress();
        self.stop_timer();
        if !self.hwnd.0.is_null() {
            let _ = ShowWindow(self.hwnd, SW_HIDE);
        }
    }

    unsafe fn start_timer(&mut self) {
        if !self.timer_running && !self.hwnd.0.is_null() {
            let _ = SetTimer(Some(self.hwnd), TIMER_ANIM_ID, ANIM_INTERVAL_MS, None);
            self.timer_running = true;
        }
    }

    unsafe fn stop_timer(&mut self) {
        if self.timer_running && !self.hwnd.0.is_null() {
            let _ = KillTimer(Some(self.hwnd), TIMER_ANIM_ID);
            self.timer_running = false;
        }
    }

    unsafe fn shutdown(&mut self) {
        self.stop_timer();
        self.guard.clear_stop_button();
        if let Some(mut s) = self.surface.take() {
            s.destroy();
        }
        self.text_cache.destroy();
    }

    unsafe fn tick_and_render(&mut self) {
        if self.hwnd.0.is_null() {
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
            let ex = self.guard.expected_x.load(Ordering::Acquire);
            let ey = self.guard.expected_y.load(Ordering::Acquire);
            let (tx, ty) = if (cur_x - ex).abs() <= 40 && (cur_y - ey).abs() <= 40 {
                (cur_x as f32, cur_y as f32)
            } else {
                (ex as f32, ey as f32)
            };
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
            let _ = ShowWindow(self.hwnd, SW_HIDE);
            return;
        }

        self.start_timer();

        let monitors = enumerate_monitors();
        if monitors.is_empty() {
            return;
        }
        let mon_idx = self
            .spec
            .as_ref()
            .and_then(|s| s.monitor.filter(|&i| i < monitors.len()))
            .unwrap_or_else(|| {
                if let Some((tx, ty)) = self.spec.as_ref().and_then(|s| s.target) {
                    monitor_for_point(&monitors, tx, ty)
                } else if let Some(last_r) = self.ripples.last() {
                    monitor_for_point(&monitors, last_r.x, last_r.y)
                } else if let Some((ax, ay)) = self.last_agent_pos.filter(|_| self.badge_alpha > 0.02)
                {
                    monitor_for_point(&monitors, ax.round() as i32, ay.round() as i32)
                } else {
                    let (cx, cy) = cursor_pos();
                    monitor_for_point(&monitors, cx, cy)
                }
            });
        let mon = &monitors[mon_idx];

        let need_new = self
            .surface
            .as_ref()
            .map(|s| s.w != mon.width || s.h != mon.height)
            .unwrap_or(true);
        if need_new {
            self.surface = LayeredSurface::create(mon.width, mon.height);
        }
        let Some(surface) = self.surface.as_mut() else {
            return;
        };

        surface.clear_dirty();
        let t = now.saturating_duration_since(self.started_at).as_secs_f32();
        let state_age = now
            .saturating_duration_since(self.state_changed_at)
            .as_secs_f32();

        // Resolve live typing bubble: live InputGuard typing overrides or augments spec.bubble_text.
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

        // Pre-measure and rasterize text masks before borrowing canvas.
        let main_pill_plan = if let Some(ref spec) = self.spec {
            let show_orb = has_presence_orb(&spec.state);
            let show_wave = is_waveform_state(&spec.state);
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
            let left_pad = 18;
            let right_area = match (show_wave, show_stop) {
                (true, true) => 84,  // gap + 4-bar waveform + circular stop button
                (true, false) => 50,
                (false, true) => 42, // gap + circular stop button
                (false, false) => 18,
            };
            let min_w = if show_wave { 268 } else { 116 };
            let pill_w = (left_pad + measured + right_area).clamp(min_w, mon.width - 64);
            let text_w = (measured + 8).min(pill_w - left_pad - right_area + 8).max(40);
            let _ = self.text_cache.get_or_rasterize(&caption, text_w, pill_h, 16);

            let sub_plan = spec.sub_pill.as_deref().and_then(|raw| {
                let s = raw.trim();
                if s.is_empty() {
                    return None;
                }
                let sw_m = self.text_cache.measure_width(s, 14).clamp(60, 420);
                let sub_w = (sw_m + 34).clamp(110, mon.width - 96);
                let sub_tw = (sw_m + 6).min(sub_w - 28).max(40);
                let _ = self.text_cache.get_or_rasterize(s, sub_tw, 34, 14);
                Some((s.to_string(), sub_w, sub_tw))
            });

            Some((caption, pill_w, pill_h, text_w, show_orb, show_wave, show_stop, sub_plan))
        } else {
            None
        };

        let bubble_plan = active_bubble.map(|(txt, typing)| {
            let measured = if txt.is_empty() {
                0
            } else {
                self.text_cache.measure_width(&txt, 28).clamp(16, (mon.width - 180).max(200))
            };
            let dot_extra = if typing { 30 } else { 0 };
            let bw = (24 + measured + dot_extra + 24).clamp(84, mon.width - 96);
            let bh = 58;
            let text_w = (measured + 10).max(8);
            if !txt.is_empty() {
                let _ = self.text_cache.get_or_rasterize(&txt, text_w, bh, 28);
            }
            (txt, typing, bw, bh, text_w, measured)
        });

        let badge_text = "dudan";
        let badge_text_w = if self.badge_alpha > 0.02 {
            let w = self.text_cache.measure_width(badge_text, 12).clamp(32, 80) + 4;
            let _ = self.text_cache.get_or_rasterize(badge_text, w, 22, 12);
            Some(w)
        } else {
            None
        };

        let mut canvas = surface.as_canvas();

        // 1. Subtle breathing screen-edge glow while active.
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

        // 2. Highlight box, directional drag line, and target reticle.
        if let Some(ref spec) = self.spec {
            let dot_rgb = state_accent_color(&spec.state, self.theme.accent_rgb);
            if let Some(ref rect) = spec.highlight {
                let rx = rect.x - mon.x;
                let ry = rect.y - mon.y;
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
                let pulse = 1.0 + 0.08 * (t * 6.0).sin();
                canvas.fill_circle(rx, ry, 20.0 * pulse, dot_rgb, 0.12);
                canvas.stroke_circle(rx, ry, 15.5 * pulse, 2.2, dot_rgb, 0.90);
                canvas.fill_circle(rx, ry, 3.4, 0xFFFFFF, 0.95);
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
            let color = ripple_color(ripple.button, self.theme.accent_rgb);
            draw_click_ripple(&mut canvas, rx, ry, age, color);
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
                        canvas.fill_circle(dot_x + 0.8, dot_y - 0.8, 1.4, 0xE9D5FF, 0.92 * self.badge_alpha);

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

        // 5. Dudan-branded floating `d` presence badge, midnight frosted pill, distilled sub-pill, and live typing bubble.
        let mut stop_registered = false;
        let mut stack_bottom_y = 18;

        if let (
            Some(ref spec),
            Some((caption, pill_w, pill_h, text_w, show_orb, show_wave, show_stop, sub_plan)),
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

            // Frosted midnight glass pill with Dudan cobalt-to-violet gradient specular rim.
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

            // Optional countdown bar inside confirm pill.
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

            // Crisp white caption text.
            let key = (caption, text_w, pill_h, 16);
            if let Some(mask) = self.text_cache.masks.get(&key) {
                canvas.blit_text_mask(pill_x + 18, pill_y, mask, DUDAN_LAVENDER_WHITE, 0.99);
            }

            // 4-bar waveform in waiting / listening states.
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
                let level = if spec.state == "listening" {
                    self.smooth_audio.max(0.22)
                } else {
                    self.smooth_audio * 0.7
                };
                draw_waveform_bars(&mut canvas, wave_right, pill_y + pill_h / 2, t, level, wave_rgb);
            }

            // Circular white clickable Stop button [■].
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

            // Floating Dudan `d` presence emblem with animated blue-to-violet orb above the pill!
            if show_orb {
                let orb_cx = (mon.width / 2) as f32;
                let orb_cy = (pill_y - 20) as f32;
                canvas.draw_dudan_orb(orb_cx, orb_cy, 22.0, t, spec.state == "confirm");
            }

            stack_bottom_y = pill_y + pill_h;

            // Optional secondary distilled-task sub-pill below the waiting/listening bar.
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
                    canvas.blit_text_mask_shimmer(sub_x + 17, sub_y, mask, DUDAN_LAVENDER_WHITE, 0.96, shimmer);
                }
                stack_bottom_y = sub_y + sub_h;
            }
        }

        if !stop_registered {
            self.guard.clear_stop_button();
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

            // Solid white circular typing dot ● right after the text — disappears cleanly when done!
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
        surface.present(self.hwnd, mon.x, mon.y);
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
            let glow_rgb = if audio_level > 0.16 { 0xF59E0B } else { DUDAN_INDIGO_RIM };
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
        assert!(typing_linger_secs("This is a much longer sentence that takes several seconds to read") >= 5.0);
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

        // 1. Waiting + Distilled sub-pill on light backdrop (matches Screenshots 2 & 3).
        {
            let mut px = vec![0u8; (w * h * 4) as usize];
            let mut dirty = Vec::new();
            let cap = "Talk or type";
            let sub = "Explore CAPTCHA examples";
            let cw = unsafe { text_cache.measure_width(cap, 16) };
            let pill_w = (18 + cw + 84).max(268);
            let pill_h = 42;
            let pill_x = (w - pill_w) / 2;
            let pill_y = 28;
            let sw = unsafe { text_cache.measure_width(sub, 14) };
            let sub_w = sw + 34;
            unsafe {
                let _ = text_cache.get_or_rasterize(cap, cw + 8, pill_h, 16);
                let _ = text_cache.get_or_rasterize(sub, sw + 6, 34, 14);
            }
            let mut canvas = Canvas { w, h, px: &mut px, dirty: &mut dirty };
            draw_state_edge_glow(&mut canvas, "waiting", 0xFFFFFF, 0.5, 0.5, 0.08);
            canvas.fill_rounded_rect(pill_x - 3, pill_y + 1, pill_w + 6, pill_h + 5, 24.0, 0x000000, 0.22);
            canvas.fill_rounded_rect(pill_x, pill_y, pill_w, pill_h, 21.0, 0x151B2E, 0.88);
            canvas.stroke_rounded_rect_gradient(pill_x, pill_y, pill_w, pill_h, 21.0, 1.25, DUDAN_COBALT, DUDAN_VIOLET, 0.58);
            if let Some(m) = text_cache.masks.get(&(cap.to_string(), cw + 8, pill_h, 16)) {
                canvas.blit_text_mask(pill_x + 18, pill_y, m, DUDAN_LAVENDER_WHITE, 0.99);
            }
            draw_waveform_bars(&mut canvas, pill_x + pill_w - 46, pill_y + pill_h / 2, 0.5, 0.35, 0xC7D2FE);
            draw_stop_button(&mut canvas, (pill_x + pill_w) as f32 - 20.5, (pill_y + pill_h / 2) as f32, 13.0);

            let sub_x = (w - sub_w) / 2;
            let sub_y = pill_y + pill_h + 8;
            canvas.fill_rounded_rect(sub_x - 2, sub_y + 1, sub_w + 4, 38, 19.0, 0x000000, 0.18);
            canvas.fill_rounded_rect(sub_x, sub_y, sub_w, 34, 17.0, 0x13192B, 0.86);
            canvas.stroke_rounded_rect_gradient(sub_x, sub_y, sub_w, 34, 17.0, 1.05, DUDAN_COBALT, DUDAN_VIOLET, 0.48);
            if let Some(m) = text_cache.masks.get(&(sub.to_string(), sw + 6, 34, 14)) {
                canvas.blit_text_mask_shimmer(sub_x + 17, sub_y, m, DUDAN_LAVENDER_WHITE, 0.96, 0.45);
            }
            save_composite("dudan_waiting_distilled", &px, true);
        }

        // 2. Dudan Working + `d` orb + Typing active (dot visible) vs Typing done (dot gone).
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
            let mut canvas = Canvas { w, h, px: &mut px, dirty: &mut dirty };
            draw_state_edge_glow(&mut canvas, "acting", theme.accent_rgb, 0.9, 0.9, 0.0);
            canvas.fill_rounded_rect(pill_x - 3, pill_y + 1, pill_w + 6, pill_h + 5, 22.0, 0x000000, 0.24);
            canvas.fill_rounded_rect(pill_x, pill_y, pill_w, pill_h, 19.0, 0x101629, 0.88);
            canvas.stroke_rounded_rect_gradient(pill_x, pill_y, pill_w, pill_h, 19.0, 1.25, DUDAN_COBALT, DUDAN_VIOLET, 0.68);
            if let Some(m) = text_cache.masks.get(&(cap.to_string(), cw + 8, pill_h, 16)) {
                canvas.blit_text_mask(pill_x + 18, pill_y, m, DUDAN_LAVENDER_WHITE, 0.99);
            }
            draw_stop_button(&mut canvas, (pill_x + pill_w) as f32 - 19.5, (pill_y + pill_h / 2) as f32, 12.0);
            canvas.draw_dudan_orb((w / 2) as f32, (pill_y - 20) as f32, 22.0, 0.9, false);

            canvas.fill_rounded_rect(bx - 3, by + 2, bw + 6, bh + 6, 32.0, 0x000000, 0.34);
            canvas.fill_rounded_rect(bx, by, bw, bh, 29.0, 0x060913, 0.95);
            canvas.stroke_rounded_rect_gradient(bx, by, bw, bh, 29.0, 1.1, DUDAN_COBALT, DUDAN_VIOLET, 0.32);
            if let Some(m) = text_cache.masks.get(&(msg.to_string(), mw + 10, bh, 28)) {
                canvas.blit_text_mask(bx + 24, by, m, 0xFFFFFF, 0.99);
            }
            if typing {
                canvas.fill_circle((bx + 24 + mw + 15) as f32, (by + bh / 2) as f32, 9.0, 0xFFFFFF, 0.98);
            }
            save_composite(name, &px, false);
        }
    }
}
