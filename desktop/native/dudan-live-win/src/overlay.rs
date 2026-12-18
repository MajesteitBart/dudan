use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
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
    DEFAULT_CHARSET, DIB_RGB_COLORS, DT_CALCRECT, DT_END_ELLIPSIS, DT_LEFT, DT_NOPREFIX,
    DT_SINGLELINE, DT_VCENTER, FF_DONTCARE, FW_SEMIBOLD, HBITMAP, HDC, HFONT, HGDIOBJ,
    OUT_DEFAULT_PRECIS, TRANSPARENT,
};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetMessageW, GetWindowRect,
    GetWindowThreadProcessId, IsIconic, IsWindow, IsWindowVisible, KillTimer, PostMessageW,
    PostQuitMessage, RegisterClassW, SetTimer, SetWindowDisplayAffinity, ShowWindow,
    TranslateMessage, UpdateLayeredWindowIndirect, MSG, SW_HIDE, SW_SHOWNOACTIVATE, ULW_ALPHA,
    UPDATELAYEREDWINDOWINFO, WDA_EXCLUDEFROMCAPTURE, WDA_NONE, WM_APP, WM_DISPLAYCHANGE,
    WM_DPICHANGED, WM_QUIT, WM_TIMER, WNDCLASSW, WS_EX_LAYERED, WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW,
    WS_EX_TOPMOST, WS_EX_TRANSPARENT, WS_POPUP,
};

#[path = "annotation_anchor.rs"]
mod annotation_anchor;
use annotation_anchor::{Observation, Position, Tracker};

use crate::capture::enumerate_monitors;
use crate::input::{cursor_pos, InputGuard};
use crate::protocol::{AnnotationDto, Command, MonitorInfo, RectDto};

static DISPLAYS_CHANGED: AtomicBool = AtomicBool::new(true);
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
    owner: u32,
    pub exists: bool,
    pub visible: bool,
    pub minimized: bool,
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

fn resolve_annotation_bounds(
    dto: &AnnotationDto,
    window: Option<WindowAnchorState>,
    element: Option<Position>,
) -> Option<RectDto> {
    if !dto.anchor_hwnd.is_some_and(|h| h != 0) {
        return dto.element.is_none().then_some(RectDto {
            x: dto.x,
            y: dto.y,
            width: dto.w,
            height: dto.h,
        });
    }
    let st = window?;
    if !st.exists || !st.visible || st.minimized {
        return None;
    }
    match (dto.element.as_ref(), element) {
        (Some(_), Some(Position::Visible(rect))) => Some(rect),
        (Some(_), _) => None,
        (None, _) => annotation_anchor::window_bounds(dto, st),
    }
}

unsafe fn query_window_anchor_state(hwnd_raw: i64) -> WindowAnchorState {
    let hwnd = HWND(hwnd_raw as _);
    let mut owner = 0;
    if hwnd_raw == 0
        || !IsWindow(Some(hwnd)).as_bool()
        || GetWindowThreadProcessId(hwnd, Some(&mut owner)) == 0
    {
        return WindowAnchorState {
            owner: 0,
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
        owner,
        exists: true,
        visible: visible
            && got_rect
            && crate::privacy::shareable(hwnd)
            && crate::privacy::unlocked_cached(),
        minimized,
        left: rect.left,
        top: rect.top,
        right: rect.right,
        bottom: rect.bottom,
    }
}

#[derive(Clone, Debug)]
struct LiveAnnotation {
    owner: u32,
    dto: AnnotationDto,
    created_at: Instant,
    element: Option<Observation>,
    presented: bool,
}

impl LiveAnnotation {
    fn belongs_to(&self, state: WindowAnchorState) -> bool {
        state.exists && self.owner != 0 && state.owner == self.owner
    }

    fn expired(&self, now: Instant) -> bool {
        self.dto.ttl_ms.is_some_and(|ttl| {
            ttl != 0
                && now.saturating_duration_since(self.created_at).as_millis() >= u128::from(ttl)
        })
    }

    fn clear_last(marks: &mut Vec<Self>) {
        if let Some(last) = marks.pop() {
            if let Some(group) = last.dto.group {
                marks.retain(|a| a.dto.group.as_ref() != Some(&group));
            }
        }
    }

    fn selected_by(&self, selector: &AnnotationDto) -> bool {
        if !selector.id.is_empty() {
            return self.dto.id == selector.id;
        }
        let group = selector.group.as_ref();
        (group.is_some() || !selector.kind.is_empty())
            && group.is_none_or(|value| self.dto.group.as_ref() == Some(value))
            && (selector.kind.is_empty() || self.dto.kind == selector.kind)
    }
}

#[derive(Clone, Debug, PartialEq)]
struct ResolvedAnnotation {
    index: usize,
    control: bool,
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
        if self.control && matches!(self.kind.as_str(), "pin" | "callout" | "arrow") {
            return self.label_on(mon);
        }
        self.x.saturating_add(self.w.max(1)) > mon.x
            && self.x < mon.x + mon.width
            && self.y.saturating_add(self.h.max(1)) > mon.y
            && self.y < mon.y + mon.height
    }

    fn label_on(&self, mon: &MonitorInfo) -> bool {
        let x = self.x.saturating_add(self.w / 2);
        let y = self.y.saturating_add(self.h / 2);
        (mon.x..mon.x + mon.width).contains(&x) && (mon.y..mon.y + mon.height).contains(&y)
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
        requested: Instant,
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
    // The target travels with the actual input, with no preceding overlay RPC.
    pub fn glance_for(&self, command: &Command) {
        let target = match command {
            Command::Move { x, y, .. }
            | Command::Click { x, y, .. }
            | Command::Scroll {
                x: Some(x),
                y: Some(y),
                ..
            } => Some((*x, *y)),
            Command::Drag { x2, y2, .. } => Some((*x2, *y2)),
            Command::Stroke { points, .. } => points.last().copied(),
            _ => None,
        };
        if target.is_some() {
            let _ = self.tx.send(OverlayMsg::Update(OverlaySpec {
                target,
                highlight: None,
                annotations: None,
            }));
            self.wake();
        }
    }

    pub fn nudge(&self) {
        let _ = self.tx.send(OverlayMsg::Nudge);
        self.wake();
    }

    fn wake(&self) {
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
                let mut runner = OverlayRunner::new(hinst, hwnd, guard, emit.clone());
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
                                OverlayMsg::Annotations {
                                    annotations,
                                    mode,
                                    requested,
                                } => {
                                    runner.apply_annotations(
                                        annotations,
                                        mode.as_deref(),
                                        requested,
                                    );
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
        let _ = self.tx.send(OverlayMsg::Annotations {
            annotations,
            mode,
            requested: Instant::now(),
        });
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
    if matches!(msg, WM_DISPLAYCHANGE | WM_DPICHANGED) {
        DISPLAYS_CHANGED.store(true, Ordering::Release);
    }
    DefWindowProcW(hwnd, msg, wparam, lparam)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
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

    unsafe fn present(&self, hwnd: HWND, dst_x: i32, dst_y: i32, dirty: Option<RECT>) -> bool {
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
        let mut info = UPDATELAYEREDWINDOWINFO {
            cbSize: std::mem::size_of::<UPDATELAYEREDWINDOWINFO>() as u32,
            pptDst: &dst,
            psize: &size,
            hdcSrc: self.mem_dc,
            pptSrc: &src,
            pblend: &blend,
            dwFlags: ULW_ALPHA,
            prcDirty: dirty.as_ref().map_or(std::ptr::null(), std::ptr::from_ref),
            ..Default::default()
        };
        if UpdateLayeredWindowIndirect(hwnd, &info).as_bool() {
            return true;
        }
        // A display transition may invalidate the previous layer dimensions.
        if dirty.is_none() {
            return false;
        }
        info.prcDirty = std::ptr::null();
        UpdateLayeredWindowIndirect(hwnd, &info).as_bool()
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

// Keep the static artwork in the DIB. Only save the few pixels under the companion,
// so moving it can restore a crossed mark without repainting every annotation.
struct PointerPatch {
    rect: DirtyRect,
    pixels: Vec<u8>,
}

impl PointerPatch {
    fn save(canvas: &Canvas<'_>, (x, y): (i32, i32), scale: f32) -> Self {
        let rect = DirtyRect {
            x0: (x - (TIP_X * scale).ceil() as i32).clamp(0, canvas.w - 1),
            y0: (y - (TIP_Y * scale).ceil() as i32).clamp(0, canvas.h - 1),
            x1: (x + ((32.0 - TIP_X) * scale).ceil() as i32).clamp(0, canvas.w - 1),
            y1: (y + ((32.0 - TIP_Y) * scale).ceil() as i32).clamp(0, canvas.h - 1),
        };
        let row_bytes = (rect.x1 - rect.x0 + 1) as usize * 4;
        let mut pixels = Vec::with_capacity(row_bytes * (rect.y1 - rect.y0 + 1) as usize);
        for y in rect.y0..=rect.y1 {
            let at = (y * canvas.w + rect.x0) as usize * 4;
            pixels.extend_from_slice(&canvas.px[at..at + row_bytes]);
        }
        Self { rect, pixels }
    }

    fn restore(self, canvas: &mut Canvas<'_>) -> DirtyRect {
        let row_bytes = (self.rect.x1 - self.rect.x0 + 1) as usize * 4;
        for (i, row) in self.pixels.chunks_exact(row_bytes).enumerate() {
            let at = ((self.rect.y0 + i as i32) * canvas.w + self.rect.x0) as usize * 4;
            canvas.px[at..at + row_bytes].copy_from_slice(row);
        }
        self.rect
    }
}

impl DirtyRect {
    fn union(self, b: Self) -> Self {
        Self {
            x0: self.x0.min(b.x0),
            y0: self.y0.min(b.y0),
            x1: self.x1.max(b.x1),
            y1: self.y1.max(b.y1),
        }
    }

    fn overlaps(self, b: Self) -> bool {
        self.x0 <= b.x1 && self.x1 >= b.x0 && self.y0 <= b.y1 && self.y1 >= b.y0
    }
}

fn damage(rects: impl Iterator<Item = DirtyRect>) -> Option<RECT> {
    rects.reduce(DirtyRect::union).map(|r| RECT {
        left: r.x0,
        top: r.y0,
        right: r.x1 + 1,
        bottom: r.y1 + 1,
    })
}

#[derive(PartialEq)]
struct Artwork {
    monitor: MonitorInfo,
    marks: Vec<ResolvedAnnotation>,
    highlight: Option<RectDto>,
    accent: u32,
}

// Only clear changed footprints. Preserve layer order by repainting any overlapping
// neighbours too, including chains where a third mark touches the second.
fn expand_damage(dirty: &mut Vec<DirtyRect>, regions: &[Option<DirtyRect>], redraw: &mut [bool]) {
    let mut i = 0;
    while i < dirty.len() {
        for (area, paint) in regions.iter().zip(redraw.iter_mut()) {
            if !*paint {
                if let Some(area) = area.filter(|r| r.overlaps(dirty[i])) {
                    *paint = true;
                    dirty.push(area);
                }
            }
        }
        i += 1;
    }
}

struct PaintedArtwork {
    artwork: Artwork,
    regions: Vec<Option<DirtyRect>>,
}

impl Artwork {
    unsafe fn paint(
        self,
        surface: &mut LayeredSurface,
        previous: Option<&PaintedArtwork>,
        cache: &mut TextCache,
        presented: impl Fn(usize) -> bool,
        dirty: &mut Vec<DirtyRect>,
    ) -> (PaintedArtwork, Vec<usize>) {
        let mon = &self.monitor;
        let mut painted = Vec::new();
        let previous =
            previous.filter(|old| old.artwork.highlight.is_none() && self.highlight.is_none());
        let mut regions = Vec::with_capacity(self.marks.len());
        let mut redraw = Vec::with_capacity(self.marks.len());
        // Bind a footprint to each visible item. A moving, fading or newly
        // added item must not make unrelated, stationary items redraw.
        let mut changed = Vec::new();
        if let Some(old) = previous {
            for (ann, area) in old.artwork.marks.iter().zip(&old.regions) {
                if !self.marks.contains(ann) {
                    changed.extend(*area);
                }
            }
        } else {
            changed.extend_from_slice(&surface.dirty);
        }
        let mut measure = Canvas {
            w: mon.width,
            h: mon.height,
            px: &mut [],
            dirty: &mut Vec::new(),
        };
        for ann in &self.marks {
            if let Some(region) = previous
                .and_then(|old| {
                    old.artwork
                        .marks
                        .iter()
                        .position(|a| a == ann)
                        .map(|i| old.regions[i])
                })
                .filter(|_| presented(ann.index))
            {
                regions.push(region);
                redraw.push(false);
            } else {
                cache.draw_mark(&mut measure, ann, mon);
                let area = measure.dirty.drain(..).reduce(DirtyRect::union);
                changed.extend(area);
                regions.push(area);
                redraw.push(true);
            }
        }
        expand_damage(&mut changed, &regions, &mut redraw);
        dirty.extend_from_slice(&changed);
        surface.dirty = changed;
        surface.clear_dirty();
        let mut canvas = surface.as_canvas();
        if let Some(rect) = self.highlight {
            canvas.stroke_rounded_rect(
                rect.x - mon.x,
                rect.y - mon.y,
                rect.width,
                rect.height,
                8.0,
                2.0,
                self.accent,
                0.92,
            );
        }
        dirty.extend_from_slice(canvas.dirty);
        for (ann, paint) in self.marks.iter().zip(redraw) {
            if paint {
                let before = canvas.dirty.len();
                cache.draw_mark(&mut canvas, ann, mon);
                if canvas.dirty.len() > before && !presented(ann.index) {
                    painted.push(ann.index);
                }
                canvas.dirty.truncate(before);
            }
        }
        canvas.dirty.extend(regions.iter().flatten().copied());

        (
            PaintedArtwork {
                artwork: self,
                regions,
            },
            painted,
        )
    }
}

struct MonitorSurfaceSlot {
    artwork: Option<PaintedArtwork>,
    pointer: Option<PointerPatch>,
    hwnd: HWND,
    owned_hwnd: bool,
    surface: Option<LayeredSurface>,
    visible: bool,
}

impl MonitorSurfaceSlot {
    unsafe fn hide(&mut self) {
        self.artwork = None;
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
    fonts: HashMap<i32, HFONT>,
    masks: HashMap<(String, i32, i32), CachedGlyphMask>,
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
            fonts: HashMap::new(),
            masks: HashMap::new(),
        }
    }

    unsafe fn measure_width(text: &str, font: HFONT) -> i32 {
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
        scale: f32,
        max_width: i32,
        note: bool,
    ) -> &CachedGlyphMask {
        let font_size = dp(if note { 14 } else { 12 }, scale);
        let h = dp(if note { 30 } else { 24 }, scale);
        let key = (text.to_string(), h, max_width);
        if self.masks.len() > 80 && !self.masks.contains_key(&key) {
            self.masks.clear();
        }
        let font = *self
            .fonts
            .entry(font_size)
            .or_insert_with(|| Self::make_font(font_size, FW_SEMIBOLD.0 as i32));
        self.masks.entry(key).or_insert_with(|| {
            let w = (Self::measure_width(text, font) + dp(4, scale)).clamp(1, max_width.max(1));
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
                        DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX | DT_END_ELLIPSIS,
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

    unsafe fn draw_mark(
        &mut self,
        canvas: &mut Canvas<'_>,
        ann: &ResolvedAnnotation,
        mon: &MonitorInfo,
    ) {
        let label = ann
            .label
            .as_deref()
            .filter(|_| ann.label_on(mon))
            .map(|text| {
                let scale = annotation_scale(mon);
                let width = (mon.width - dp(36, scale)).min(dp(760, scale));
                self.get_or_rasterize(text, scale, width, ann.kind == "callout")
            });
        draw_annotation(canvas, ann, mon, label);
    }

    unsafe fn destroy(&mut self) {
        for (_, font) in self.fonts.drain() {
            if !font.0.is_null() {
                let _ = DeleteObject(font.into());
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
    // A canvas without pixels measures the exact clipped extent using the same
    // geometry as the real draw, without blending or allocating a monitor bitmap.
    fn mark_dirty(&mut self, x0: i32, y0: i32, x1: i32, y1: i32) -> bool {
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
            return !self.px.is_empty();
        }
        false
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
        if !self.mark_dirty(min_x, min_y, max_x, max_y) {
            return;
        }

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
        if !self.mark_dirty(min_x, min_y, max_x, max_y) {
            return;
        }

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
        if !self.mark_dirty(min_x, min_y, max_x, max_y) {
            return;
        }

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

    // Subdivide by arc length. A long row should not enclose the rows above and below.
    fn stroke_ellipse(
        &mut self,
        cx: f32,
        cy: f32,
        rx: f32,
        ry: f32,
        scale: f32,
        rgb: u32,
        alpha: f32,
    ) {
        let steps = ((rx.max(ry) * 2.0).ceil() as usize).clamp(32, 512);
        let mut last = (cx + rx, cy);
        for i in 1..=steps {
            let angle = std::f32::consts::TAU * i as f32 / steps as f32;
            let next = (cx + rx * angle.cos(), cy + ry * angle.sin());
            self.draw_line(last.0, last.1, next.0, next.1, 2.5 * scale, rgb, alpha);
            last = next;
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
        if !self.mark_dirty(min_x, min_y, max_x, max_y) {
            return;
        }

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

    fn draw_arrow(&mut self, x1: f32, y1: f32, x2: f32, y2: f32, rgb: u32, alpha: f32, scale: f32) {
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
        self.draw_line(
            x1,
            y1 + 1.5,
            x2,
            y2 + 1.5,
            4.4 * scale,
            0x000000,
            0.30 * alpha,
        );
        // Main shaft
        self.draw_line(x1, y1, x2, y2, 2.8 * scale, rgb, 0.96 * alpha);
        // Arrowhead wings
        let head_len = (13.0 * scale).min(len * 0.45).max(7.0 * scale);
        let wing = 6.5 * scale;
        let bx = x2 - ux * head_len;
        let by = y2 - uy * head_len;
        let px = -uy;
        let py = ux;
        self.draw_line(
            x2,
            y2,
            bx + px * wing,
            by + py * wing,
            2.8 * scale,
            rgb,
            0.98 * alpha,
        );
        self.draw_line(
            x2,
            y2,
            bx - px * wing,
            by - py * wing,
            2.8 * scale,
            rgb,
            0.98 * alpha,
        );
        self.fill_circle(x2, y2, 3.0, 0xFFFFFF, 0.92 * alpha);
    }

    fn blit_text_mask(&mut self, x: i32, y: i32, mask: &CachedGlyphMask, rgb: u32, alpha: f32) {
        if mask.w <= 0 || mask.h <= 0 || alpha <= 0.002 {
            return;
        }
        if !self.mark_dirty(x, y, x + mask.w - 1, y + mask.h - 1) {
            return;
        }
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

fn dp(value: i32, scale: f32) -> i32 {
    (value as f32 * scale).round() as i32
}

fn annotation_scale(mon: &MonitorInfo) -> f32 {
    (mon.dpi_x as f32 / 96.0).clamp(1.0, 4.0)
}

fn draw_annotation(
    canvas: &mut Canvas<'_>,
    ann: &ResolvedAnnotation,
    mon: &MonitorInfo,
    label: Option<&CachedGlyphMask>,
) {
    // UIA and screenshot bounds are already physical pixels. Scale only the decoration.
    let x = ann.x - mon.x;
    let y = ann.y - mon.y;
    let scale = annotation_scale(mon);
    let px = |n| dp(n, scale);
    let color = ann.color;
    let alpha = ann.alpha;
    let mut label_anchor = (x + ann.w / 2, y - px(9));
    let mut below = y + ann.h + px(16);
    let mut leader = None;
    match ann.kind.as_str() {
        "circle" => {
            let rx = ann.w as f32 * 0.5;
            let ry = ann.h as f32 * 0.5;
            canvas.stroke_ellipse(
                x as f32 + rx,
                y as f32 + ry,
                rx + 4.0 * scale,
                ry + 4.0 * scale,
                scale,
                color,
                0.96 * alpha,
            );
        }
        "underline" => {
            let line_y = (y + ann.h - px(2)) as f32;
            canvas.draw_line(
                x as f32,
                line_y,
                (x + ann.w) as f32,
                line_y,
                3.0 * scale,
                color,
                alpha,
            );
        }
        "arrow" => {
            let (tail, tip) = if ann.control || (ann.w == 0 && ann.h == 0) {
                let x = x + ann.w / 2;
                let dx = if x < px(50) { px(42) } else { -px(42) };
                if y < px(70) {
                    let tip = y + ann.h;
                    ((x + dx, tip + px(34)), (x, tip))
                } else {
                    ((x + dx, y - px(34)), (x, y))
                }
            } else {
                ((x, y), (x + ann.w, y + ann.h))
            };
            canvas.draw_arrow(
                tail.0 as f32,
                tail.1 as f32,
                tip.0 as f32,
                tip.1 as f32,
                color,
                alpha,
                scale,
            );
            if tail.1 > tip.1 {
                label_anchor = (tail.0, 0);
                below = tail.1 + px(4);
            } else {
                label_anchor = (tail.0, tail.1 - px(4));
            }
        }
        "callout" | "pin" => {
            // Keep the text inside the target legible. Pin its leading edge or
            // connect a note directly to the nearest horizontal edge.
            let (x, y) = if !ann.control {
                (x, y)
            } else if ann.kind == "pin" {
                (if x < px(13) { x + ann.w } else { x }, y + ann.h / 2)
            } else {
                let top_room = label.map_or(0, |mask| mask.h) + px(22);
                (x + ann.w / 2, if y < top_room { y + ann.h } else { y })
            };
            let r = if ann.kind == "pin" { 7.0 } else { 4.0 } * scale;
            canvas.fill_circle(x as f32, y as f32, r * 1.6, color, 0.25 * alpha);
            canvas.fill_circle(x as f32, y as f32, r, color, 0.98 * alpha);
            canvas.fill_circle(x as f32, y as f32, r * 0.4, 0xFFFFFF, 0.98 * alpha);
            label_anchor = (x, y - px(16));
            if ann.kind == "callout" {
                if ann.control && y != ann.y - mon.y {
                    label_anchor.1 = 0;
                }
                leader = Some((x, y));
            }
        }
        _ => {
            canvas.fill_rounded_rect(x, y, ann.w, ann.h, 8.0 * scale, color, 0.13 * alpha);
            canvas.stroke_rounded_rect(
                x,
                y,
                ann.w,
                ann.h,
                8.0 * scale,
                2.3 * scale,
                color,
                0.94 * alpha,
            );
        }
    }
    if let Some(mask) = label {
        let margin = px(6);
        let w = mask.w + px(20);
        let h = mask.h;
        let left = (label_anchor.0 - w / 2).clamp(margin, (canvas.w - w - margin).max(margin));
        let above = label_anchor.1 - h;
        let top = if above < margin { below } else { above }
            .clamp(margin, (canvas.h - h - margin).max(margin));
        if let Some((x, y)) = leader {
            canvas.draw_line(
                x as f32,
                y as f32,
                (left + w / 2) as f32,
                (top + h / 2) as f32,
                1.8 * scale,
                color,
                0.85 * alpha,
            );
        }
        let radius = 5.0 * scale;
        canvas.fill_rounded_rect(left, top + px(2), w, h, radius, 0, 0.28 * alpha);
        canvas.fill_rounded_rect(left, top, w, h, radius, 0x0a0a0a, 0.95 * alpha);
        canvas.blit_text_mask(left + px(10), top, mask, DUDAN_LAVENDER_WHITE, alpha);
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
    tracker: Option<Tracker>,
    emit: crate::hooks::EventEmitter,
    started_at: Instant,
    monitors: Vec<MonitorInfo>,
    slots: Vec<MonitorSurfaceSlot>,
    text_cache: TextCache,
    timer_running: bool,
    pointing: bool,
    glance: Option<(Instant, f32, f32)>,
    gaze: (f32, f32),
}

impl OverlayRunner {
    unsafe fn new(
        hinst: HINSTANCE,
        primary_hwnd: HWND,
        guard: Arc<InputGuard>,
        emit: crate::hooks::EventEmitter,
    ) -> Self {
        let now = Instant::now();
        let primary_slot = MonitorSurfaceSlot {
            artwork: None,
            pointer: None,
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
            tracker: None,
            emit,
            started_at: now,
            monitors: Vec::new(),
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

    unsafe fn normalize_annotation(
        &mut self,
        mut dto: AnnotationDto,
        requested: Instant,
    ) -> LiveAnnotation {
        let mut owner = 0;
        if let Some(h) = dto.anchor_hwnd.filter(|&h| h != 0) {
            let st = query_window_anchor_state(h);
            if st.exists
                && !crate::privacy::is_protected_process(&crate::input::process_name_for_hwnd(
                    HWND(h as _),
                ))
            {
                owner = st.owner;
                if dto.rel_x.is_none() && dto.rel_y.is_none() && st.visible && !st.minimized {
                    dto.rel_x = dto.x.checked_sub(st.left);
                    dto.rel_y = dto.y.checked_sub(st.top);
                    dto.anchor_width = st.right.checked_sub(st.left);
                    dto.anchor_height = st.bottom.checked_sub(st.top);
                }
            }
        }
        let element = dto.element.as_ref().filter(|_| owner != 0).map(|expected| {
            self.tracker
                .get_or_insert_with(Tracker::start)
                .bind(&dto, owner, expected)
        });
        LiveAnnotation {
            owner,
            dto,
            created_at: requested,
            element,
            presented: false,
        }
    }

    unsafe fn apply_annotations(
        &mut self,
        incoming: Vec<AnnotationDto>,
        mode: Option<&str>,
        requested: Instant,
    ) {
        match mode
            .unwrap_or("replace")
            .trim()
            .to_ascii_lowercase()
            .as_str()
        {
            "clear" => {
                self.annotations.clear();
                self.text_cache.masks.clear();
            }
            "remove_last" => LiveAnnotation::clear_last(&mut self.annotations),
            "remove" => {
                self.annotations
                    .retain(|a| !incoming.iter().any(|selector| a.selected_by(selector)));
            }
            "upsert" => {
                for dto in incoming {
                    let live = self.normalize_annotation(dto, requested);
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
                    let live = self.normalize_annotation(dto, requested);
                    self.annotations.push(live);
                }
            }
        }
    }

    unsafe fn apply_spec(&mut self, mut spec: OverlaySpec) {
        if let Some(anns) = spec.annotations.take() {
            self.apply_annotations(anns, Some("replace"), Instant::now());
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
        self.text_cache.masks.clear();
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
                artwork: None,
                pointer: None,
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
            let keep = !ann.expired(now)
                && !ann
                    .element
                    .as_ref()
                    .is_some_and(|e| e.read(now) == Position::Gone)
                && ann.dto.anchor_hwnd.filter(|&h| h != 0).is_none_or(|h| {
                    let st = *anchor_cache
                        .entry(h)
                        .or_insert_with(|| query_window_anchor_state(h));
                    ann.belongs_to(st)
                });
            if !keep && !ann.presented {
                (self.emit)(
                    serde_json::json!({"event": "annotation_dropped", "annotation_id": ann.dto.id}),
                );
            }
            keep
        });

        for (index, ann) in self.annotations.iter().enumerate() {
            let anchor_st = ann
                .dto
                .anchor_hwnd
                .filter(|&h| h != 0)
                .and_then(|h| anchor_cache.get(&h).copied());
            let observed = ann.element.as_ref().map(|e| e.read(now));
            let Some(rect) = resolve_annotation_bounds(&ann.dto, anchor_st, observed) else {
                continue;
            };
            if let Some(hwnd) = ann.dto.anchor_hwnd.filter(|&h| h != 0) {
                if !annotation_anchor::uncovered(hwnd, rect) {
                    continue;
                }
            }
            let age_ms = now.saturating_duration_since(ann.created_at).as_millis() as f32;
            let fade_in = (0.75 + age_ms / 200.0).min(1.0);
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
                index,
                control: ann.dto.element.is_some(),
                x: rect.x,
                y: rect.y,
                w: rect.width,
                h: rect.height,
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

        if DISPLAYS_CHANGED.swap(false, Ordering::AcqRel) || self.monitors.is_empty() {
            self.monitors = enumerate_monitors();
            self.ensure_monitor_slots(self.monitors.len());
        }
        let monitors = &self.monitors;

        let t = now.saturating_duration_since(self.started_at).as_secs_f32();
        let mut first_presentations = Vec::new();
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
                slot.pointer = None;
                slot.artwork = None;
                slot.surface = LayeredSurface::create(mon.width, mon.height);
            }
            let Some(surface) = slot.surface.as_mut() else {
                continue;
            };

            let artwork = Artwork {
                monitor: mon.clone(),
                marks: resolved_annotations
                    .iter()
                    .filter(|a| a.intersects_monitor(mon))
                    .cloned()
                    .collect(),
                highlight: highlight.copied(),
                accent: self.theme.accent_rgb,
            };
            let full = !slot.visible
                || slot
                    .artwork
                    .as_ref()
                    .is_none_or(|old| old.artwork.monitor != *mon);
            let repaint = full
                || slot
                    .artwork
                    .as_ref()
                    .is_none_or(|old| old.artwork != artwork)
                || artwork
                    .marks
                    .iter()
                    .any(|a| !self.annotations[a.index].presented);
            if !repaint && on_monitor.is_none() && slot.pointer.is_none() {
                continue;
            }
            let old_pointer = slot
                .pointer
                .take()
                .map(|patch| patch.restore(&mut surface.as_canvas()));
            let mut dirty: Vec<DirtyRect> = old_pointer.into_iter().collect();
            let mut painted = Vec::new();
            if repaint {
                let previous = slot.artwork.as_ref().filter(|_| !full);
                let result = artwork.paint(
                    surface,
                    previous,
                    &mut self.text_cache,
                    |index| self.annotations[index].presented,
                    &mut dirty,
                );
                slot.artwork = Some(result.0);
                painted = result.1;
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
                let mut canvas = surface.as_canvas();
                let patch = PointerPatch::save(&canvas, target, scale);
                let before = canvas.dirty.len();
                draw_pointer(&mut canvas, target, scale, self.gaze, blink, press);
                canvas.dirty.truncate(before);
                dirty.push(patch.rect);
                slot.pointer = Some(patch);
            }
            let region = if full {
                None
            } else {
                damage(dirty.into_iter())
            };
            if !surface.present(slot.hwnd, mon.x, mon.y, region) {
                slot.hide();
                continue;
            }
            if !slot.visible {
                let _ = ShowWindow(slot.hwnd, SW_SHOWNOACTIVATE);
                slot.visible = true;
            }
            self.pointing |= slot.visible && on_monitor.is_some();
            first_presentations.extend(painted);
        }
        // Only count an actual painted layer after a composition boundary. The
        // overlay has its own thread, independent of hooks and the input queue.
        if !first_presentations.is_empty() && windows::Win32::Graphics::Dwm::DwmFlush().is_ok() {
            let presented_at = Instant::now();
            for index in first_presentations {
                let ann = &mut self.annotations[index];
                if !ann.presented {
                    ann.presented = true;
                    (self.emit)(serde_json::json!({
                        "event": "annotation_visible",
                        "annotation_id": ann.dto.id,
                        "render_ms": presented_at.duration_since(ann.created_at).as_millis() as u64,
                    }));
                }
            }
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
            group: None,
            element: None,
            anchor_width: None,
            anchor_height: None,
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
        let resolve_annotation_position = |a: &AnnotationDto, window| {
            resolve_annotation_bounds(a, window, None).map(|r| (r.x, r.y))
        };
        let win_initial = WindowAnchorState {
            owner: 7,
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

    fn synthetic_mark() -> LiveAnnotation {
        LiveAnnotation {
            owner: 7,
            dto: serde_json::from_str(
                r#"{"id":"a","kind":"circle","group":"left","x":200,"y":300,
                "w":200,"h":60,"anchor_hwnd":33,"rel_x":100,"rel_y":200,
                "anchor_width":1000,"anchor_height":600,"ttl_ms":500}"#,
            )
            .unwrap(),
            created_at: Instant::now(),
            element: None,
            presented: false,
        }
    }

    #[test]
    fn resized_window_scales_the_original_offsets_and_extent_without_drift() {
        let mark = synthetic_mark();
        let mut window = WindowAnchorState {
            owner: 7,
            exists: true,
            visible: true,
            minimized: false,
            left: -1920,
            top: -900,
            right: -420,
            bottom: -600,
        };
        assert_eq!(
            resolve_annotation_bounds(&mark.dto, Some(window), None),
            Some(RectDto {
                x: -1770,
                y: -800,
                width: 300,
                height: 30
            })
        );
        assert!(mark.belongs_to(window));
        assert!(
            !mark.belongs_to(WindowAnchorState { owner: 8, ..window }),
            "reused HWND"
        );
        window.right = -920;
        window.bottom = -300;
        assert_eq!(
            resolve_annotation_bounds(&mark.dto, Some(window), None),
            Some(RectDto {
                x: -1820,
                y: -700,
                width: 200,
                height: 60
            })
        );
    }

    #[test]
    fn scrolling_an_element_replaces_all_four_bounds_and_never_uses_an_old_offset() {
        let mut mark = synthetic_mark();
        mark.dto.element = Some(crate::protocol::AnnotationElement {
            name: "Kiln 3".into(),
            control_type: "listitem".into(),
        });
        let mut window = WindowAnchorState {
            owner: 7,
            exists: true,
            visible: true,
            minimized: false,
            left: -1100,
            top: -100,
            right: -100,
            bottom: 800,
        };
        for y in [520, 311, 100] {
            let rect = RectDto {
                x: -1020,
                y,
                width: 541,
                height: 42,
            };
            assert_eq!(
                resolve_annotation_bounds(&mark.dto, Some(window), Some(Position::Visible(rect))),
                Some(rect)
            );
        }
        for state in [None, Some(Position::Hidden), Some(Position::Gone)] {
            assert_eq!(
                resolve_annotation_bounds(&mark.dto, Some(window), state),
                None
            );
        }
        window.visible = false;
        let old = RectDto {
            x: -1020,
            y: 100,
            width: 541,
            height: 42,
        };
        assert_eq!(
            resolve_annotation_bounds(&mark.dto, Some(window), Some(Position::Visible(old))),
            None
        );
    }

    #[test]
    fn expiry_and_selective_removal_do_not_affect_unrelated_marks() {
        let mut mark = synthetic_mark();
        let mut selector = mark.dto.clone();
        selector.id.clear();
        selector.group = None;
        assert!(mark.selected_by(&selector));
        selector.kind = "box".into();
        assert!(!mark.selected_by(&selector));
        selector.kind.clear();
        assert!(!mark.selected_by(&selector));
        selector.group = Some("right".into());
        assert!(!mark.selected_by(&selector));
        selector.group = Some("left".into());
        assert!(mark.selected_by(&selector));
        let at = |ms| mark.created_at + std::time::Duration::from_millis(ms);
        assert!(!mark.expired(at(499)));
        assert!(mark.expired(at(500)));
        for ttl in [None, Some(0)] {
            mark.dto.ttl_ms = ttl;
            assert!(!mark.expired(at(3_600_000)));
        }
    }

    #[test]
    fn clearing_the_latest_set_preserves_other_marks_even_when_the_shape_matches() {
        let mut unrelated = synthetic_mark();
        unrelated.dto.group = None;
        let mut marks = vec![synthetic_mark(), unrelated, synthetic_mark()];
        LiveAnnotation::clear_last(&mut marks);
        assert_eq!(marks.len(), 1);
        assert_eq!(marks[0].dto.group, None);
        LiveAnnotation::clear_last(&mut marks);
        assert!(marks.is_empty());
    }

    #[test]
    fn a_mark_spanning_mixed_dpi_displays_has_only_one_label() {
        let left = MonitorInfo {
            index: 1,
            primary: false,
            x: -1200,
            y: -200,
            width: 1200,
            height: 900,
            name: "Left".into(),
            dpi_x: 144,
            dpi_y: 144,
            scale_percent: 150,
        };
        let right = MonitorInfo {
            index: 0,
            primary: true,
            x: 0,
            y: 0,
            width: 1600,
            height: 900,
            name: "Right".into(),
            dpi_x: 96,
            dpi_y: 96,
            scale_percent: 100,
        };
        let mut ann = ResolvedAnnotation {
            control: false,
            index: 0,
            kind: "box".into(),
            x: -55,
            y: 50,
            w: 100,
            h: 40,
            label: Some("Late".into()),
            color: DUDAN_COBALT,
            alpha: 1.0,
        };
        assert!(ann.intersects_monitor(&left) && ann.intersects_monitor(&right));
        assert!(ann.label_on(&left) && !ann.label_on(&right));
        ann.x += 5;
        assert!(!ann.label_on(&left) && ann.label_on(&right));
        assert_eq!(dp(14, annotation_scale(&left)), 21);
        assert_eq!(dp(14, annotation_scale(&right)), 14);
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
    fn all_six_annotation_kinds_render_cleanly() {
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
                ("underline", 80, 190, 160, 30),
            ] {
                let ann = ResolvedAnnotation {
                    control: false,
                    index: 0,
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
                draw_annotation(&mut canvas, &ann, &mon, None);
            }
        }
        let non_zero = px.chunks_exact(4).filter(|c| c[3] > 0).count();
        assert!(non_zero > 1200);
        assert!(!dirty.is_empty());
    }

    // Two memory DIBs only. No HWND, screen capture, composition, or input.
    #[test]
    fn moving_one_control_matches_a_full_redraw_without_repainting_the_other_five() {
        let mon = MonitorInfo {
            index: 1,
            primary: false,
            x: 0,
            y: 0,
            width: 1000,
            height: 545,
            name: "sample".into(),
            dpi_x: 144,
            dpi_y: 144,
            scale_percent: 150,
        };
        let scene = |dy: i32| Artwork {
            monitor: mon.clone(),
            accent: DUDAN_COBALT,
            highlight: None,
            marks: ["circle", "box", "arrow", "pin", "underline", "callout"]
                .into_iter()
                .enumerate()
                .map(|(i, kind)| ResolvedAnnotation {
                    control: true,
                    index: i,
                    kind: kind.into(),
                    x: 45 + (i as i32 % 3) * 325,
                    y: 110 + (i as i32 / 3) * 225 + if i == 0 { dy } else { 0 },
                    w: 260,
                    h: 55,
                    color: DUDAN_COBALT,
                    alpha: 1.0,
                    label: match i {
                        0 => Some("Review".into()),
                        2 => Some("Here".into()),
                        5 => Some("Cooling until noon".into()),
                        _ => None,
                    },
                })
                .collect(),
        };
        unsafe {
            let mut reference = LayeredSurface::create(mon.width, mon.height).unwrap();
            let mut retained = LayeredSurface::create(mon.width, mon.height).unwrap();
            let mut cache = TextCache::new();
            let mut baseline = Vec::new();
            let mut updates = Vec::new();
            let mut previous = None;
            for dy in 0..=30 {
                let mut dirty = Vec::new();
                let start = Instant::now();
                let (_, painted) =
                    scene(dy).paint(&mut reference, None, &mut cache, |_| false, &mut Vec::new());
                baseline.push(start.elapsed().as_micros());
                assert_eq!(painted, [0, 1, 2, 3, 4, 5]);
                let start = Instant::now();
                let (next, presented) = scene(dy).paint(
                    &mut retained,
                    previous.as_ref(),
                    &mut cache,
                    |_| dy > 0,
                    &mut dirty,
                );
                if dy > 0 {
                    updates.push(start.elapsed().as_micros());
                    assert!(presented.is_empty());
                    assert_eq!(dirty.len(), 2);
                    assert!(dirty.iter().all(|r| r.x1 < 350 && r.y1 < 250));
                }
                assert!(
                    reference.as_canvas().px == retained.as_canvas().px,
                    "stale pixels after step {dy}"
                );
                previous = Some(next);
            }
            eprintln!("Offscreen 150% six marks (us): {baseline:?}; moving one (us): {updates:?}");
        }
    }

    #[test]
    fn only_overlapping_neighbours_repaint_when_a_mark_moves() {
        let span = |x0, x1| DirtyRect {
            x0,
            x1,
            y0: 0,
            y1: 40,
        };
        let mut dirty = vec![span(10, 30), span(100, 120)];
        let regions = [
            Some(span(32, 50)),
            Some(span(26, 35)),
            Some(span(55, 80)),
            None,
            Some(span(110, 135)),
        ];
        let mut redraw = vec![false; regions.len()];
        expand_damage(&mut dirty, &regions, &mut redraw);
        assert_eq!(redraw, [true, true, false, false, true]);
        assert_eq!(dirty.len(), 5);
    }

    #[test]
    fn measurement_matches_drawing_and_keeps_control_text_clear_at_the_top_edge() {
        let mon = MonitorInfo {
            index: 1,
            primary: false,
            x: -640,
            y: -100,
            width: 640,
            height: 360,
            name: "sample".into(),
            dpi_x: 144,
            dpi_y: 144,
            scale_percent: 150,
        };
        let mask = CachedGlyphMask {
            w: 200,
            h: 45,
            alpha: vec![255; 200 * 45],
        };
        for kind in ["pin", "arrow", "callout", "underline", "circle", "box"] {
            let ann = ResolvedAnnotation {
                index: 0,
                control: true,
                kind: kind.into(),
                x: -440,
                y: -95,
                w: 240,
                h: 55,
                label: Some("Status".into()),
                color: DUDAN_COBALT,
                alpha: 1.0,
            };
            let mut measure = Canvas {
                w: 640,
                h: 360,
                px: &mut [],
                dirty: &mut Vec::new(),
            };
            draw_annotation(&mut measure, &ann, &mon, Some(&mask));
            let mut pixels = vec![0u8; 640 * 360 * 4];
            let mut paint = Canvas {
                w: 640,
                h: 360,
                px: &mut pixels,
                dirty: &mut Vec::new(),
            };
            draw_annotation(&mut paint, &ann, &mon, Some(&mask));
            assert_eq!(measure.dirty, paint.dirty);
            assert!(!paint.dirty.is_empty());
            if kind != "box" {
                assert_eq!(
                    paint.px[(32 * 640 + 320) * 4 + 3],
                    0,
                    "obscured text with {kind}"
                );
            }
        }
    }

    #[test]
    fn pointer_damage_restores_the_underlying_mark_and_uses_exclusive_edges() {
        let w = 640;
        let h = 360;
        let original = vec![110u8; (w * h * 4) as usize];
        let mut pixels = original.clone();
        let mut dirty = vec![];
        let mut canvas = Canvas {
            w,
            h,
            px: &mut pixels,
            dirty: &mut dirty,
        };
        let mut changes = vec![];
        for tip in [(122, 102), (132, 104)] {
            let patch = PointerPatch::save(&canvas, tip, 1.5);
            draw_pointer(&mut canvas, tip, 1.5, (0.25, 0.1), 1.0, 0.5);
            assert_ne!(canvas.px, original.as_slice());
            changes.push(patch.restore(&mut canvas));
            assert_eq!(canvas.px, original.as_slice());
        }
        let rect = damage(changes.into_iter()).unwrap();
        assert_eq!((rect.left, rect.top), (120, 88));
        assert_eq!((rect.right, rect.bottom), (180, 140));
        assert!(damage(std::iter::empty()).is_none());
    }

    #[test]
    fn pointer_target_is_forwarded_without_a_window_or_input_rpc() {
        let (tx, rx) = mpsc::channel();
        let nudger = OverlayNudger { tx, hwnd_raw: 0 };
        nudger.glance_for(&Command::Press {
            chord: "enter".into(),
        });
        assert!(rx.try_recv().is_err());
        nudger.glance_for(&Command::Stroke {
            points: vec![(-445, 83), (-113, 122)],
            speed: None,
        });
        let OverlayMsg::Update(spec) = rx.try_recv().unwrap() else {
            panic!("missing target")
        };
        assert_eq!(spec.target, Some((-113, 122)));
        assert!(spec.annotations.is_none() && spec.highlight.is_none());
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
