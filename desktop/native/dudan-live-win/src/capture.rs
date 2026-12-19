use std::cell::RefCell;
use std::collections::{HashMap, VecDeque};
use std::hash::{DefaultHasher, Hasher};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use jpeg_encoder::{ColorType, Encoder};
use serde_json::json;
use windows::core::{Interface, BOOL};
use windows::Win32::Foundation::{HWND, LPARAM, RECT};
use windows::Win32::Graphics::Direct3D11::{
    D3D11CreateDevice, ID3D11Device, D3D11_CREATE_DEVICE_BGRA_SUPPORT, D3D11_SDK_VERSION,
};
use windows::Win32::Graphics::Dxgi::Common::{
    DXGI_MODE_ROTATION, DXGI_MODE_ROTATION_IDENTITY, DXGI_MODE_ROTATION_UNSPECIFIED,
};
use windows::Win32::Graphics::Dxgi::{
    CreateDXGIFactory1, IDXGIFactory1, IDXGIOutput1, IDXGIOutputDuplication,
    DXGI_ERROR_WAIT_TIMEOUT, DXGI_OUTDUPL_FRAME_INFO,
};
use windows::Win32::Graphics::Gdi::{
    BitBlt, CreateCompatibleDC, CreateDIBSection, DeleteDC, DeleteObject, EnumDisplayMonitors,
    GdiFlush, GetDC, GetMonitorInfoW, ReleaseDC, SelectObject, BITMAPINFO, BITMAPINFOHEADER,
    BI_RGB, CAPTUREBLT, DIB_RGB_COLORS, HBITMAP, HDC, HGDIOBJ, HMONITOR, MONITORINFOEXW, SRCCOPY,
};
use windows::Win32::UI::HiDpi::{GetDpiForMonitor, MDT_EFFECTIVE_DPI};

use crate::hooks::EventEmitter;
use crate::input::{active_window_info, cursor_pos};
use crate::privacy::{self, frame::UNAVAILABLE, BLOCKED};
use crate::protocol::{FramePayload, MonitorInfo, RectDto, RingMeta};
use crate::target_view::{View, Views};

const MAX_RING_BYTES: usize = 64 * 1024 * 1024; // 64 MB RAM cap for 5-min rolling ring
const MAX_RING_FRAMES: usize = 240;
const STREAM_HEARTBEAT_INTERVAL: Duration = Duration::from_secs(5);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WorkRect {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

#[derive(Debug, Clone)]
pub struct MonitorLayout {
    pub info: MonitorInfo,
    pub work: WorkRect,
}

pub fn enumerate_monitor_layouts() -> Vec<MonitorLayout> {
    unsafe extern "system" fn mon_proc(
        hmon: HMONITOR,
        _hdc: HDC,
        _rect: *mut RECT,
        lparam: LPARAM,
    ) -> BOOL {
        let out = &mut *(lparam.0 as *mut Vec<MonitorLayout>);
        let mut info = MONITORINFOEXW::default();
        info.monitorInfo.cbSize = std::mem::size_of::<MONITORINFOEXW>() as u32;
        if GetMonitorInfoW(hmon, &mut info.monitorInfo as *mut _ as *mut _).as_bool() {
            let r = info.monitorInfo.rcMonitor;
            let w = info.monitorInfo.rcWork;
            let nul = info
                .szDevice
                .iter()
                .position(|&c| c == 0)
                .unwrap_or(info.szDevice.len());
            let name = String::from_utf16_lossy(&info.szDevice[..nul]);
            let mut dpi_x: u32 = 96;
            let mut dpi_y: u32 = 96;
            let _ = GetDpiForMonitor(hmon, MDT_EFFECTIVE_DPI, &mut dpi_x, &mut dpi_y);
            if dpi_x == 0 {
                dpi_x = 96;
            }
            if dpi_y == 0 {
                dpi_y = 96;
            }
            let scale_percent = ((dpi_x * 100 + 48) / 96).max(50);
            out.push(MonitorLayout {
                info: MonitorInfo {
                    index: out.len(),
                    primary: (info.monitorInfo.dwFlags & 1) != 0,
                    x: r.left,
                    y: r.top,
                    width: (r.right - r.left).max(1),
                    height: (r.bottom - r.top).max(1),
                    name,
                    dpi_x,
                    dpi_y,
                    scale_percent,
                },
                work: WorkRect {
                    left: w.left,
                    top: w.top,
                    right: w.right.max(w.left + 1),
                    bottom: w.bottom.max(w.top + 1),
                },
            });
        }
        BOOL(1)
    }

    let mut layouts = Vec::new();
    unsafe {
        let _ = EnumDisplayMonitors(
            None,
            None,
            Some(mon_proc),
            LPARAM(&mut layouts as *mut Vec<MonitorLayout> as isize),
        );
    }
    if layouts.is_empty() {
        layouts.push(MonitorLayout {
            info: MonitorInfo {
                index: 0,
                primary: true,
                x: 0,
                y: 0,
                width: 1920,
                height: 1080,
                name: "DISPLAY1".to_string(),
                dpi_x: 96,
                dpi_y: 96,
                scale_percent: 100,
            },
            work: WorkRect {
                left: 0,
                top: 0,
                right: 1920,
                bottom: 1040,
            },
        });
    }
    layouts
}

pub fn enumerate_monitors() -> Vec<MonitorInfo> {
    enumerate_monitor_layouts()
        .into_iter()
        .map(|m| m.info)
        .collect()
}

pub fn monitor_for_point(monitors: &[MonitorInfo], x: i32, y: i32) -> usize {
    monitors
        .iter()
        .position(|m| x >= m.x && x < m.x + m.width && y >= m.y && y < m.y + m.height)
        .or_else(|| monitors.iter().position(|m| m.primary))
        .unwrap_or(0)
}

/// Assigns a window rect to the monitor with the largest intersection area (falling back to the
/// rect center). Avoids misclassifying maximized windows whose -8 px shadow border extends onto
/// a left-hand monitor.
pub fn monitor_for_rect(monitors: &[MonitorInfo], x: i32, y: i32, w: i32, h: i32) -> usize {
    if monitors.is_empty() {
        return 0;
    }
    let rx1 = x.saturating_add(w.max(1));
    let ry1 = y.saturating_add(h.max(1));
    let mut best_idx: Option<usize> = None;
    let mut best_area: i64 = 0;
    for (idx, m) in monitors.iter().enumerate() {
        let ox = (rx1.min(m.x + m.width) - x.max(m.x)).max(0) as i64;
        let oy = (ry1.min(m.y + m.height) - y.max(m.y)).max(0) as i64;
        let area = ox * oy;
        if area > best_area {
            best_area = area;
            best_idx = Some(idx);
        }
    }
    if let Some(idx) = best_idx {
        return idx;
    }
    let cx = x.saturating_add(w / 2);
    let cy = y.saturating_add(h / 2);
    monitor_for_point(monitors, cx, cy)
}

#[derive(Debug, Clone)]
pub struct Ticket {
    pub id: u64,
    pub gen: u64,
    pub started: Instant,
    pub ttl: Duration,
    pub remaining_steps: u32,
    pub bound_hwnd: Option<u64>,
    pub allow_hwnd_change: bool,
    pub(crate) view: Option<std::sync::Weak<View>>,
    pub(crate) fence: Option<Arc<AtomicU64>>,
}

impl Ticket {
    pub fn single_use(id: u64, gen: u64) -> Self {
        Self {
            id,
            gen,
            started: Instant::now(),
            ttl: Duration::from_secs(15),
            view: None,
            fence: None,
            remaining_steps: 1,
            bound_hwnd: None,
            allow_hwnd_change: true,
        }
    }

    pub fn lease(
        id: u64,
        gen: u64,
        max_steps: u32,
        ttl: Duration,
        fg_hwnd: u64,
        allow_hwnd_change: bool,
    ) -> Self {
        Self {
            id,
            gen,
            started: Instant::now(),
            ttl,
            view: None,
            fence: None,
            remaining_steps: max_steps.clamp(1, 64),
            bound_hwnd: if allow_hwnd_change || fg_hwnd == 0 {
                None
            } else {
                Some(fg_hwnd)
            },
            allow_hwnd_change,
        }
    }

    pub fn fresh(&self) -> bool {
        self.remaining_steps > 0
            && self.started.elapsed() <= self.ttl
            && self
                .fence
                .as_ref()
                .is_none_or(|floor| self.id >= floor.load(Ordering::Acquire))
            && self.view.as_ref().is_none_or(|v| v.strong_count() > 0)
    }

    pub(crate) fn planning_view(&self) -> Result<Option<Arc<View>>, String> {
        self.view
            .as_ref()
            .map(|view| {
                view.upgrade()
                    .ok_or_else(|| String::from(crate::target::Reason::View))
            })
            .transpose()
    }

    pub fn validate(&self, id: Option<u64>, gen: Option<u64>) -> Result<(), String> {
        if id != Some(self.id) || gen != Some(self.gen) || !self.fresh() {
            return Err("stale frame".into());
        }
        Ok(())
    }

    pub fn validate_foreground(&self, current_fg_hwnd: u64) -> Result<(), String> {
        if let Some(expected) = self.bound_hwnd {
            if expected != 0 && current_fg_hwnd != expected {
                return Err("foreground_changed".into());
            }
        }
        Ok(())
    }

    /// Consumes one authorized step. Returns `Some(updated)` if steps remain.
    pub fn consume_step(mut self) -> Option<Self> {
        self.remaining_steps = self.remaining_steps.saturating_sub(1);
        if self.remaining_steps > 0 && self.fresh() {
            Some(self)
        } else {
            None
        }
    }
}

#[derive(PartialEq, Eq, Debug)]
enum Damage {
    Poll,
    Quiet,
    OutsideCrop,
    Read,
}

fn damage_in_crop(regions: &[RECT], mon_x: i32, mon_y: i32, crop: RectDto) -> Damage {
    let x = crop.x - mon_x;
    let y = crop.y - mon_y;
    if regions
        .iter()
        .any(|r| r.right > x && r.bottom > y && r.left < x + crop.width && r.top < y + crop.height)
    {
        Damage::Read
    } else {
        Damage::OutsideCrop
    }
}

struct DxgiMonitor {
    mon_x: i32,
    mon_y: i32,
    width: u32,
    height: u32,
    _device: ID3D11Device,
    dupl: IDXGIOutputDuplication,
}

impl DxgiMonitor {
    fn matches(&self, mon: &MonitorInfo) -> bool {
        self.mon_x == mon.x
            && self.mon_y == mon.y
            && self.width == mon.width as u32
            && self.height == mon.height as u32
    }

    fn open(mon: &MonitorInfo) -> Option<Self> {
        unsafe {
            let factory: IDXGIFactory1 = CreateDXGIFactory1().ok()?;
            let mut adapter_idx = 0u32;
            while let Ok(adapter) = factory.EnumAdapters1(adapter_idx) {
                adapter_idx += 1;
                let mut out_idx = 0u32;
                while let Ok(output) = adapter.EnumOutputs(out_idx) {
                    out_idx += 1;
                    let Ok(desc) = output.GetDesc() else {
                        continue;
                    };
                    let r = desc.DesktopCoordinates;
                    if r.left == mon.x
                        && r.top == mon.y
                        && (r.right - r.left) == mon.width
                        && (r.bottom - r.top) == mon.height
                    {
                        // Reject rotated displays BEFORE creating a D3D11 device or output duplication!
                        if !is_dxgi_rotation_upright(desc.Rotation) {
                            return None;
                        }
                        let mut device: Option<ID3D11Device> = None;
                        D3D11CreateDevice(
                            &adapter,
                            windows::Win32::Graphics::Direct3D::D3D_DRIVER_TYPE_UNKNOWN,
                            windows::Win32::Foundation::HMODULE::default(),
                            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                            None,
                            D3D11_SDK_VERSION,
                            Some(&mut device),
                            None,
                            None,
                        )
                        .ok()?;
                        let device = device?;
                        let output1: IDXGIOutput1 = output.cast().ok()?;
                        let dupl = output1.DuplicateOutput(&device).ok()?;
                        let d = dupl.GetDesc();
                        let w = d.ModeDesc.Width.max(1);
                        let h = d.ModeDesc.Height.max(1);
                        if !is_dxgi_surface_upright(
                            desc.Rotation,
                            d.Rotation,
                            w,
                            h,
                            mon.width,
                            mon.height,
                        ) {
                            return None;
                        }
                        return Some(Self {
                            mon_x: mon.x,
                            mon_y: mon.y,
                            width: w,
                            height: h,
                            _device: device,
                            dupl,
                        });
                    }
                }
            }
            None
        }
    }

    // Duplication can lag behind a disappearing private surface. It only
    // reports damage here. No texture readback, staging copy or pixel export.
    fn damage(&self, crop: Option<RectDto>) -> Result<Damage, ()> {
        unsafe {
            let mut info = DXGI_OUTDUPL_FRAME_INFO::default();
            let mut resource = None;
            match self.dupl.AcquireNextFrame(0, &mut info, &mut resource) {
                Ok(()) => {}
                Err(e) if e.code() == DXGI_ERROR_WAIT_TIMEOUT => return Ok(Damage::Quiet),
                Err(_) => return Err(()),
            }
            // A pointer-only update has no presentation or dirty/move metadata.
            let damage = if info.LastPresentTime == 0 && info.TotalMetadataBufferSize == 0 {
                Damage::Quiet
            } else if let Some(crop) = crop {
                crate::reflex::damage::regions(&self.dupl, self.width, self.height)
                    .map_or(Damage::Read, |regions| {
                        damage_in_crop(&regions, self.mon_x, self.mon_y, crop)
                    })
            } else {
                Damage::Read
            };
            self.dupl.ReleaseFrame().map_err(|_| ())?;
            Ok(damage)
        }
    }
}

// The stream, guarded input worker and read-only snapshot worker are long-lived
// threads. Each owns its DC and DIB, including cleanup on the creating thread.
// Never expose GDI pointers across threads or take a capture lock.
thread_local! {
    static GDI: RefCell<Option<GdiSurface>> = const { RefCell::new(None) };
    #[cfg(test)]
    static ALLOCATIONS: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
}

// The desktop DC belongs to one read only. Keep the compatible memory DC
// and DIB on the worker, even when the display device changes between reads.
struct ScreenDc(HDC);

impl ScreenDc {
    fn acquire() -> Result<Self, String> {
        let dc = unsafe { GetDC(None) };
        if dc.is_invalid() {
            return Err(UNAVAILABLE.into());
        }
        Ok(Self(dc))
    }
}

impl Drop for ScreenDc {
    fn drop(&mut self) {
        unsafe {
            let _ = ReleaseDC(None, self.0);
        }
    }
}

struct GdiSurface {
    memory: HDC,
    bitmap: HBITMAP,
    old: HGDIOBJ,
    bits: *mut u8,
    width: i32,
    height: i32,
}

impl Drop for GdiSurface {
    fn drop(&mut self) {
        unsafe {
            if !self.old.is_invalid() {
                SelectObject(self.memory, self.old);
            }
            if !self.memory.is_invalid() {
                let _ = DeleteDC(self.memory);
            }
            if !self.bitmap.is_invalid() {
                let _ = DeleteObject(self.bitmap.into());
            }
        }
    }
}

fn timed_copy<T>(copy: impl FnOnce() -> T) -> (Instant, T) {
    let observed = Instant::now();
    (observed, copy())
}

impl GdiSurface {
    fn new(width: i32, height: i32) -> Result<Self, String> {
        if width <= 0 || height <= 0 || i64::from(width) * i64::from(height) > isize::MAX as i64 / 4
        {
            return Err(UNAVAILABLE.into());
        }
        let mut surface = Self {
            memory: HDC::default(),
            bitmap: HBITMAP::default(),
            old: HGDIOBJ::default(),
            bits: std::ptr::null_mut(),
            width,
            height,
        };
        let bmi = BITMAPINFO {
            bmiHeader: BITMAPINFOHEADER {
                biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                biWidth: width,
                biHeight: -height,
                biPlanes: 1,
                biBitCount: 32,
                biCompression: BI_RGB.0,
                ..Default::default()
            },
            ..Default::default()
        };
        unsafe {
            surface.memory = CreateCompatibleDC(None);
            if surface.memory.is_invalid() {
                return Err(UNAVAILABLE.into());
            }
            let mut bits = std::ptr::null_mut();
            surface.bitmap = CreateDIBSection(
                Some(surface.memory),
                &bmi,
                DIB_RGB_COLORS,
                &mut bits,
                None,
                0,
            )
            .map_err(|_| UNAVAILABLE)?;
            surface.bits = bits.cast();
            surface.old = SelectObject(surface.memory, surface.bitmap.into());
            if surface.old.is_invalid() || bits.is_null() {
                return Err(UNAVAILABLE.into());
            }
        }
        #[cfg(test)]
        ALLOCATIONS.set(ALLOCATIONS.get() + 1);
        Ok(surface)
    }

    fn read_screen(
        &mut self,
        x: i32,
        y: i32,
        layered: bool,
    ) -> Result<(Instant, &mut [u8]), String> {
        let screen = ScreenDc::acquire()?;
        self.blit(screen.0, x, y, layered)
    }

    fn blit(
        &mut self,
        source: HDC,
        x: i32,
        y: i32,
        layered: bool,
    ) -> Result<(Instant, &mut [u8]), String> {
        unsafe {
            let (observed, result) = timed_copy(|| {
                BitBlt(
                    self.memory,
                    0,
                    0,
                    self.width,
                    self.height,
                    Some(source),
                    x,
                    y,
                    if layered {
                        SRCCOPY | CAPTUREBLT
                    } else {
                        SRCCOPY
                    },
                )
            });
            result.map_err(|_| UNAVAILABLE)?;
            if !GdiFlush().as_bool() {
                return Err(UNAVAILABLE.into());
            }
            // Top-down 32bpp rows have no padding. GDI has finished writing
            // and cannot touch the DIB again until the exclusive borrow ends.
            Ok((
                observed,
                std::slice::from_raw_parts_mut(
                    self.bits,
                    self.width as usize * self.height as usize * 4,
                ),
            ))
        }
    }
}

fn with_surface<R>(
    width: i32,
    height: i32,
    read: impl FnOnce(&mut GdiSurface) -> Result<R, String>,
) -> Result<R, String> {
    GDI.with_borrow_mut(|slot| {
        if slot
            .as_ref()
            .is_none_or(|s| s.width != width || s.height != height)
        {
            *slot = None;
            *slot = Some(GdiSurface::new(width, height)?);
        }
        let result = read(slot.as_mut().unwrap());
        // A display reset can invalidate a DC. Never retry using old pixels.
        if result.is_err() {
            *slot = None;
        }
        result
    })
}

// Only the native target check uses this local, unencoded patch. The caller
// masks its copy, never this surface, so the surface must not outlive the call.
// Patch sizes change on every check, so a cached surface would gain nothing.
pub(crate) fn capture_gdi_rect(
    x: i32,
    y: i32,
    width: i32,
    height: i32,
    out_bgra: &mut Vec<u8>,
    layered: bool,
) -> Result<(), String> {
    let mut surface = GdiSurface::new(width, height)?;
    let (_, pixels) = surface.read_screen(x, y, layered)?;
    out_bgra.clear();
    out_bgra.extend_from_slice(pixels);
    Ok(())
}

/// Compare against the last emission, so small changes can accumulate. At 1080p
/// even a 12x12 indicator covers nine samples. Cap the grid on large displays.
#[derive(Default)]
struct StreamChanges {
    failures: CaptureFailures,
    previous: Vec<[u8; 3]>,
    current: Vec<[u8; 3]>,
    last_window: String,
    last_hwnd: u64,
    last_monitor: Option<MonitorInfo>,
    last_emit: Option<Instant>,
    last_crop: Option<RectDto>,
    last_scene: Option<Arc<StreamScene>>,
    last_pixels: Vec<u8>,
    last_id: u64,
    idle_polls: u32,
    dxgi: HashMap<usize, DxgiSlot>,
}

impl StreamChanges {
    fn sample(&mut self, bgra: &[u8], width: u32, height: u32) {
        let w = width as usize;
        let h = height as usize;
        let dx = w.div_ceil(1024).max(4);
        let dy = h.div_ceil(1024).max(4);
        self.current.clear();
        self.current.reserve(w.div_ceil(dx) * h.div_ceil(dy));
        for y in (0..h).step_by(dy) {
            for x in (0..w).step_by(dx) {
                let i = (y * w + x) * 4;
                self.current.push([bgra[i], bgra[i + 1], bgra[i + 2]]);
            }
        }
    }

    fn refresh_due(&self, monitor: &MonitorInfo, hwnd: u64, title: &str) -> bool {
        self.last_monitor.as_ref() != Some(monitor)
            || self.last_hwnd != hwnd
            || self.last_window != title
            || self
                .last_emit
                .is_none_or(|t| t.elapsed() >= STREAM_HEARTBEAT_INTERVAL)
    }

    fn should_emit(&self, monitor: &MonitorInfo, hwnd: u64, title: &str) -> bool {
        if self.refresh_due(monitor, hwnd, title) || self.current.len() != self.previous.len() {
            return true;
        }

        let mut changed = 0;
        for (a, b) in self.previous.iter().zip(&self.current) {
            if a[0].abs_diff(b[0]) >= 10 || a[1].abs_diff(b[1]) >= 10 || a[2].abs_diff(b[2]) >= 10 {
                changed += 1;
                if changed >= 9 {
                    return true;
                }
            }
        }
        false
    }

    fn desktop_damage(&mut self, monitors: &[MonitorInfo], idx: usize, demo: bool) -> Damage {
        if demo {
            self.dxgi.clear();
            return Damage::Poll;
        }
        let mon = &monitors[idx];
        self.dxgi
            .retain(|&i, slot| i < monitors.len() && slot.matches_and_valid(&monitors[i]));
        let opened = !self.dxgi.contains_key(&idx);
        let slot = self.dxgi.entry(idx).or_insert_with(|| {
            DxgiMonitor::open(mon).map_or_else(
                || DxgiSlot::Unavailable {
                    mon_x: mon.x,
                    mon_y: mon.y,
                    width: mon.width,
                    height: mon.height,
                    retry_after: Instant::now() + Duration::from_secs(30),
                },
                DxgiSlot::Ready,
            )
        });
        match slot {
            DxgiSlot::Ready(d) => match d.damage(self.last_crop) {
                // No prior signal on this duplication session covers the
                // time since the last GDI read. Establish a new baseline.
                Ok(_) if opened => Damage::Read,
                Ok(dirty) => dirty,
                Err(()) => {
                    self.dxgi.remove(&idx);
                    Damage::Read
                }
            },
            DxgiSlot::Unavailable { .. } => Damage::Poll,
        }
    }

    // A sparse sample may suppress a history entry, but must never certify
    // equality for a planner lease. Only compare already masked bytes here.
    fn should_encode(
        &mut self,
        proof: &StreamProof,
        observed: Instant,
        monitor: &MonitorInfo,
        hwnd: u64,
        title: &str,
        region: RectDto,
        pixels: &[u8],
    ) -> bool {
        let same_crop = self.last_crop == Some(region);
        if same_crop && self.last_pixels == pixels && !self.refresh_due(monitor, hwnd, title) {
            self.idle_polls = self.idle_polls.saturating_add(1);
            proof.confirm(self.last_id, observed, self.last_scene.clone());
            return false;
        }
        proof.clear();
        self.idle_polls = 0;
        self.sample(pixels, region.width as u32, region.height as u32);
        !same_crop || self.should_emit(monitor, hwnd, title)
    }

    fn interval(&self, step: Duration) -> Duration {
        if self.idle_polls >= 4 {
            // Slow down when idle, but never poll faster than the caller asked.
            step.max(Duration::from_millis(100))
        } else {
            step
        }
    }

    fn emitted(&mut self, monitor: &MonitorInfo, hwnd: u64, title: &str) {
        self.failures.reset();
        self.idle_polls = 0;
        std::mem::swap(&mut self.previous, &mut self.current);
        self.last_monitor = Some(monitor.clone());
        self.last_hwnd = hwnd;
        title.clone_into(&mut self.last_window);
        self.last_emit = Some(Instant::now());
    }
}

/// Row-major 48px tiles of the overview, before JPEG quantization. Compare
/// any two retained frames, even if intermediate events were coalesced.
pub(crate) fn tile_hashes(rgb: &[u8], width: u32, height: u32) -> Vec<u32> {
    const TILE: usize = 48;
    let (w, h) = (width as usize, height as usize);
    let mut hashes = Vec::with_capacity(w.div_ceil(TILE) * h.div_ceil(TILE));
    for y in (0..h).step_by(TILE) {
        for x in (0..w).step_by(TILE) {
            let mut hash = DefaultHasher::new();
            for row in y..(y + TILE).min(h) {
                let start = (row * w + x) * 3;
                hash.write(&rgb[start..start + TILE.min(w - x) * 3]);
            }
            hashes.push(hash.finish() as u32);
        }
    }
    hashes
}

/// Clamps a virtual-desktop crop rect into a monitor's bounds, returning
/// `(screen_origin_x, screen_origin_y, rel_x, rel_y, width, height)`.
pub fn clamp_crop_to_monitor(mon: &MonitorInfo, crop: &RectDto) -> (i32, i32, u32, u32, u32, u32) {
    let mon_right = mon.x.saturating_add(mon.width.max(1));
    let mon_bottom = mon.y.saturating_add(mon.height.max(1));
    let x0 = crop.x.clamp(mon.x, mon_right - 1);
    let y0 = crop.y.clamp(mon.y, mon_bottom - 1);
    let x1 = crop
        .x
        .saturating_add(crop.width.max(1))
        .clamp(x0 + 1, mon_right);
    let y1 = crop
        .y
        .saturating_add(crop.height.max(1))
        .clamp(y0 + 1, mon_bottom);
    let rx = (x0 - mon.x) as u32;
    let ry = (y0 - mon.y) as u32;
    let rw = (x1 - x0).max(1) as u32;
    let rh = (y1 - y0).max(1) as u32;
    (x0, y0, rx, ry, rw, rh)
}

/// Downscales a sub-region `(reg_x, reg_y, reg_w, reg_h)` of a BGRA top-down image to RGB
/// (longest edge <= max_dim).
pub(crate) fn downscale_bgra_region_to_rgb(
    bgra: &[u8],
    src_w: u32,
    src_h: u32,
    reg_x: u32,
    reg_y: u32,
    reg_w: u32,
    reg_h: u32,
    max_dim: u32,
) -> (Vec<u8>, u32, u32) {
    let rx = reg_x.min(src_w.saturating_sub(1));
    let ry = reg_y.min(src_h.saturating_sub(1));
    let rw = reg_w.max(1).min(src_w.saturating_sub(rx).max(1));
    let rh = reg_h.max(1).min(src_h.saturating_sub(ry).max(1));

    let (target_w, target_h) = if max_dim > 0 && rw.max(rh) > max_dim {
        if rw >= rh {
            let tw = max_dim.max(1);
            let th = ((rh as u64 * tw as u64 + (rw as u64 / 2)) / rw.max(1) as u64).max(1) as u32;
            (tw, th)
        } else {
            let th = max_dim.max(1);
            let tw = ((rw as u64 * th as u64 + (rh as u64 / 2)) / rh.max(1) as u64).max(1) as u32;
            (tw, th)
        }
    } else {
        (rw, rh)
    };

    let mut rgb = vec![0u8; (target_w as usize) * (target_h as usize) * 3];
    let stride = (src_w as usize) * 4;

    if target_w == rw && target_h == rh {
        for y in 0..rh as usize {
            let src_row = (ry as usize + y) * stride + (rx as usize) * 4;
            let dst_row = y * (target_w as usize) * 3;
            for x in 0..rw as usize {
                let si = src_row + x * 4;
                let di = dst_row + x * 3;
                rgb[di] = bgra[si + 2];
                rgb[di + 1] = bgra[si + 1];
                rgb[di + 2] = bgra[si];
            }
        }
    } else {
        let scale_x = rw as f32 / target_w as f32;
        let scale_y = rh as f32 / target_h as f32;
        let max_sx = rx + rw - 1;
        let max_sy = ry + rh - 1;
        // Compute column offsets once per capture, outside the per-row loop that
        // holds the duplication surface. Keep the existing sampling grid exactly.
        let columns: Vec<_> = (0..target_w)
            .map(|x| {
                let sx0 = (rx + ((x as f32) * scale_x) as u32).min(max_sx);
                let sx1 = (rx + (((x as f32 + 0.5) * scale_x) as u32)).min(max_sx);
                (sx0 as usize * 4, sx1 as usize * 4)
            })
            .collect();
        for y in 0..target_h {
            let sy0 = (ry + ((y as f32) * scale_y) as u32).min(max_sy);
            let sy1 = (ry + (((y as f32 + 0.5) * scale_y) as u32)).min(max_sy);
            let row0 = (sy0 as usize) * stride;
            let row1 = (sy1 as usize) * stride;
            let dst_row = (y as usize) * (target_w as usize) * 3;
            for (x, &(left, right)) in columns.iter().enumerate() {
                let i00 = row0 + left;
                let i01 = row0 + right;
                let i10 = row1 + left;
                let i11 = row1 + right;
                let r = (bgra[i00 + 2] as u16
                    + bgra[i01 + 2] as u16
                    + bgra[i10 + 2] as u16
                    + bgra[i11 + 2] as u16)
                    >> 2;
                let g = (bgra[i00 + 1] as u16
                    + bgra[i01 + 1] as u16
                    + bgra[i10 + 1] as u16
                    + bgra[i11 + 1] as u16)
                    >> 2;
                let b = (bgra[i00] as u16 + bgra[i01] as u16 + bgra[i10] as u16 + bgra[i11] as u16)
                    >> 2;
                let di = dst_row + x * 3;
                rgb[di] = r as u8;
                rgb[di + 1] = g as u8;
                rgb[di + 2] = b as u8;
            }
        }
    }

    (rgb, target_w, target_h)
}

// Local deduplication needs to distinguish small control changes invisible to a coarse dHash.
fn jpeg_fingerprint(jpeg: &[u8]) -> String {
    let mut hash = DefaultHasher::new();
    hash.write(jpeg);
    format!("{:016x}", hash.finish())
}

fn encode_jpeg(rgb: &[u8], width: u32, height: u32, quality: u8) -> Result<Vec<u8>, String> {
    let mut out = Vec::with_capacity(64 * 1024);
    let encoder = Encoder::new(&mut out, quality.clamp(35, 95));
    encoder
        .encode(rgb, width as u16, height as u16, ColorType::Rgb)
        .map_err(|e| format!("jpeg encode failed: {e}"))?;
    Ok(out)
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

struct RingEntry {
    payload: FramePayload,
    raw_bytes: usize,
    expires_ms: u64,
}

enum DxgiSlot {
    Ready(DxgiMonitor),
    Unavailable {
        mon_x: i32,
        mon_y: i32,
        width: i32,
        height: i32,
        retry_after: Instant,
    },
}

impl DxgiSlot {
    fn matches_and_valid(&self, mon: &MonitorInfo) -> bool {
        match self {
            Self::Ready(d) => d.matches(mon),
            Self::Unavailable {
                mon_x,
                mon_y,
                width,
                height,
                retry_after,
            } => {
                *mon_x == mon.x
                    && *mon_y == mon.y
                    && *width == mon.width
                    && *height == mon.height
                    && Instant::now() < *retry_after
            }
        }
    }
}

// Each worker has its own grace period. A successful stream frame must not
// hide a persistently failing planner read (or vice versa).
#[derive(Default)]
pub struct CaptureFailures {
    since: Option<Instant>,
}

impl CaptureFailures {
    pub fn reset(&mut self) {
        self.since = None;
    }

    pub(crate) fn classify(&mut self, reason: &str, now: Instant) -> &'static str {
        if reason == UNAVAILABLE {
            let first = *self.since.get_or_insert(now);
            if now.duration_since(first) < Duration::from_secs(1) {
                return privacy::frame::TRANSIENT;
            }
        }
        self.reset();
        match reason {
            privacy::frame::TRANSIENT => privacy::frame::TRANSIENT,
            privacy::frame::SYSTEM_PANEL => privacy::frame::SYSTEM_PANEL,
            _ => BLOCKED,
        }
    }
}

struct SnapshotGuard<'a>(&'a AtomicU64);

impl Drop for SnapshotGuard<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::Release);
    }
}

// Keep the scene that accompanied the emitted JPEG, even when later polls
// confirm identical pixels. A window excluded from capture can still move.
struct StreamScene {
    area: RectDto,
    hwnd: u64,
    monitors: Vec<MonitorInfo>,
    mask: privacy::frame::Mask,
    signature: u64,
}

#[derive(Clone)]
struct Confirmation {
    id: u64,
    observed: Instant,
    scene: Arc<StreamScene>,
}

// Publish the ID, timestamp and scene together. No lock is held during
// capture, encoding or the lease's window walk.
#[derive(Default)]
struct StreamProof(Mutex<Option<Confirmation>>);

impl StreamProof {
    fn clear(&self) {
        *self.0.lock().unwrap() = None;
    }

    fn confirm(&self, id: u64, observed: Instant, scene: Option<Arc<StreamScene>>) {
        *self.0.lock().unwrap() = scene.map(|scene| Confirmation {
            id,
            observed,
            scene,
        });
    }

    fn current(&self, id: u64) -> Option<Confirmation> {
        self.0
            .lock()
            .unwrap()
            .as_ref()
            .filter(|v| v.id == id)
            .cloned()
    }
}

struct CapturedFrame {
    payload: FramePayload,
    pinned: Option<std::sync::Weak<View>>,
}

pub struct CaptureService {
    frame_seq: AtomicU64,
    first_valid_ticket: Arc<AtomicU64>,
    views: Mutex<Views>,
    ring: Mutex<VecDeque<RingEntry>>,
    ring_bytes: Mutex<usize>,
    snapshots: AtomicU64,
    first_stream_frame: AtomicU64,
    stream_proof: StreamProof,
    pub demo_mode: AtomicBool,
    stream_running: Arc<AtomicBool>,
    stream_thread: Mutex<Option<thread::JoinHandle<()>>>,
}

impl CaptureService {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            frame_seq: AtomicU64::new(1),
            first_valid_ticket: Arc::new(AtomicU64::new(1)),
            views: Mutex::new(Views::default()),
            ring: Mutex::new(VecDeque::new()),
            ring_bytes: Mutex::new(0),
            snapshots: AtomicU64::new(0),
            first_stream_frame: AtomicU64::new(0),
            stream_proof: StreamProof::default(),
            demo_mode: AtomicBool::new(false),
            stream_running: Arc::new(AtomicBool::new(false)),
            stream_thread: Mutex::new(None),
        })
    }

    pub fn next_frame_id(&self) -> u64 {
        self.frame_seq.fetch_add(1, Ordering::Relaxed)
    }

    pub fn input_completed(&self) {
        // Applies across planner runs too. Even a visually silent input
        // requires a post-input capture before we can reuse a stream JPEG.
        self.first_stream_frame
            .fetch_max(self.frame_seq.load(Ordering::Acquire), Ordering::Release);
    }

    fn current_stream(&self, id: u64) -> Option<Confirmation> {
        if !self.stream_running.load(Ordering::Acquire)
            || id < self.first_stream_frame.load(Ordering::Acquire)
            || id < self.first_valid_ticket.load(Ordering::Acquire)
        {
            return None;
        }
        self.stream_proof.current(id)
    }

    pub fn stream_age_ms(&self, source: Option<u64>, hwnd: u64) -> Option<u64> {
        self.validated_age(source?, hwnd, |scene| {
            let monitors = enumerate_monitors();
            if monitors != scene.monitors {
                return None;
            }
            let mut candidates = Vec::new();
            let mask = privacy::frame::Mask::observe_with_inventory(
                scene.area,
                hwnd,
                false,
                Some(&mut candidates),
            )
            .ok()?;
            let windows =
                crate::window_catalog::inventory(&monitors, HWND(hwnd as usize as _), candidates);
            Some((mask, crate::window_catalog::signature(&windows)))
        })
    }

    fn validated_age(
        &self,
        id: u64,
        hwnd: u64,
        observe: impl FnOnce(&StreamScene) -> Option<(privacy::frame::Mask, u64)>,
    ) -> Option<u64> {
        let proof = self.current_stream(id)?;
        let age = proof.observed.elapsed().as_millis() as u64;
        if age > 120 || proof.scene.hwnd != hwnd {
            return None;
        }
        let (mask, signature) = observe(&proof.scene)?;
        if mask != proof.scene.mask
            || signature != proof.scene.signature
            || !Arc::ptr_eq(&self.current_stream(id)?.scene, &proof.scene)
        {
            return None;
        }
        // Kotlin adds the entire RPC time, including the walk above.
        Some(age)
    }

    pub fn authorize_id(&self, source_frame: Option<u64>) -> Result<u64, String> {
        // Allocate first so a concurrent discard also fences this new lease.
        let id = self.next_frame_id();
        if source_frame.is_some_and(|source| {
            source < self.first_valid_ticket.load(Ordering::Acquire) || source >= id
        }) {
            return Err(privacy::frame::TRANSIENT.into());
        }
        Ok(id)
    }

    // The stream and read-only worker cannot clear the input worker's ticket.
    // Fence older observations without cancelling the current instruction.
    pub fn capture_error(&self, reason: &str, failures: &mut CaptureFailures) -> &'static str {
        let error = failures.classify(reason, Instant::now());
        if error == privacy::frame::TRANSIENT {
            self.first_valid_ticket
                .fetch_max(self.frame_seq.load(Ordering::Acquire), Ordering::Release);
        }
        error
    }

    pub(crate) fn pin_source(&self, ticket: &mut Ticket, frame: u64) -> Result<(), String> {
        ticket.view = Some(self.views.lock().unwrap().pin_source(frame)?);
        ticket.fence = Some(self.first_valid_ticket.clone());
        Ok(())
    }

    pub fn check_ticket(&self, ticket: &Ticket) -> Result<(), String> {
        if ticket.id < self.first_valid_ticket.load(Ordering::Acquire) {
            return Err("stale frame".into());
        }
        Ok(())
    }

    fn push_ring(&self, mut payload: FramePayload, ring_seconds: u64) {
        // Background titles are for local live discovery only.
        payload.windows = None;
        let raw_bytes = payload.jpeg_b64.len() + payload.tile_hashes.len() * 4;
        let expires_ms = payload
            .ts_ms
            .saturating_add(ring_seconds.clamp(1, 300) * 1000);
        let mut ring = self.ring.lock().unwrap();
        let mut total = self.ring_bytes.lock().unwrap();
        ring.push_back(RingEntry {
            payload,
            raw_bytes,
            expires_ms,
        });
        *total += raw_bytes;
        let now = now_ms();
        while ring.len() > MAX_RING_FRAMES
            || *total > MAX_RING_BYTES
            || ring.front().is_some_and(|e| e.expires_ms < now)
        {
            if let Some(old) = ring.pop_front() {
                *total = total.saturating_sub(old.raw_bytes);
            } else {
                break;
            }
        }
    }

    pub fn clear_ring(&self) {
        self.first_valid_ticket
            .fetch_max(self.frame_seq.load(Ordering::Acquire), Ordering::Release);
        *self.views.lock().unwrap() = Views::default();
        let mut ring = self.ring.lock().unwrap();
        ring.clear();
        *self.ring_bytes.lock().unwrap() = 0;
    }

    pub fn ring_list(&self, limit: Option<usize>) -> Vec<RingMeta> {
        let ring = self.ring.lock().unwrap();
        let now = now_ms();
        let take = limit.unwrap_or(ring.len());
        ring.iter()
            .rev()
            .filter(|e| e.expires_ms >= now)
            .take(take)
            .map(|e| RingMeta {
                frame_id: e.payload.frame_id,
                ts_ms: e.payload.ts_ms,
                monitor_index: e.payload.monitor_index,
                active_window: e.payload.active_window.clone(),
                active_process: e.payload.active_process.clone(),
                image_width: e.payload.image_width,
                image_height: e.payload.image_height,
                bytes: e.raw_bytes,
            })
            .collect()
    }

    pub fn ring_get(&self, frame_id: u64) -> Option<FramePayload> {
        let ring = self.ring.lock().unwrap();
        let now = now_ms();
        ring.iter()
            .rev()
            .find(|e| e.payload.frame_id == frame_id && e.expires_ms >= now)
            .map(|e| e.payload.clone())
    }

    // A changed desktop needs one bracketed crop, including in demo mode.
    // DXGI never supplies pixels to the encoder. Reuse the post-copy privacy
    // walk for window discovery only after the mask has been applied.
    fn capture_frame(
        &self,
        monitor_idx: Option<usize>,
        max_width: u32,
        quality: u8,
        include_windows: bool,
        crop: Option<&RectDto>,
        whole_screen: bool,
        pin: bool,
        mut stream: Option<&mut StreamChanges>,
    ) -> Result<Option<CapturedFrame>, String> {
        if !privacy::unlocked() {
            return Err(BLOCKED.into());
        }
        let started = Instant::now();
        let (hwnd, active_window, active_process) = active_window_info();
        if privacy::frame::protected(hwnd, &active_process) {
            return Err(BLOCKED.into());
        }
        let monitors = enumerate_monitors();
        let idx = monitor_idx
            .filter(|&i| i < monitors.len())
            .or_else(|| crop.map(|r| monitor_for_rect(&monitors, r.x, r.y, r.width, r.height)))
            .unwrap_or_else(|| {
                crate::input::active_window_monitor(&monitors).unwrap_or_else(|| {
                    let (cx, cy) = cursor_pos();
                    monitor_for_point(&monitors, cx, cy)
                })
            });
        let mon = &monitors[idx];
        let (x, y, _, _, width, height) = match crop {
            Some(r) => clamp_crop_to_monitor(mon, r),
            None => (mon.x, mon.y, 0, 0, mon.width as u32, mon.height as u32),
        };
        let area = RectDto {
            x,
            y,
            width: width as i32,
            height: height as i32,
        };
        let demo = self.demo_mode.load(Ordering::Acquire);
        if let Some(changes) = stream.as_deref_mut() {
            // A read-only snapshot, input or a transient can supersede an
            // in-flight stream frame even when its pixels never change.
            if changes.last_id < self.first_stream_frame.load(Ordering::Acquire)
                || changes.last_id < self.first_valid_ticket.load(Ordering::Acquire)
            {
                changes.last_emit = None;
            }
            let checked = Instant::now();
            let damage = changes.desktop_damage(&monitors, idx, demo);
            // A new dialog can expand the crop even when all damage lies outside it.
            if !changes.refresh_due(mon, hwnd, &active_window)
                && (damage == Damage::Quiet
                    || (damage == Damage::OutsideCrop
                        && changes.last_scene.as_ref().map(|s| &s.mask)
                            == Some(&privacy::frame::Mask::observe(area, hwnd, false)?)))
            {
                changes.idle_polls = changes.idle_polls.saturating_add(1);
                // A suppressed sub-grid change must stay unconfirmed.
                if self.stream_proof.current(changes.last_id).is_some() {
                    self.stream_proof
                        .confirm(changes.last_id, checked, changes.last_scene.clone());
                }
                return Ok(None);
            }
            if damage != Damage::Poll || changes.refresh_due(mon, hwnd, &active_window) {
                self.stream_proof.clear();
            }
            if self.yield_to_snapshot(changes) {
                return Ok(None);
            }
        }

        let mask = privacy::frame::Mask::observe(area, hwnd, whole_screen)?;
        let region = mask.crop();
        with_surface(region.width, region.height, |surface| {
            let mon = &monitors[idx];
            // Reserve before copying so concurrent transients fence this read.
            let frame_id = self.next_frame_id();
            let ts_ms = now_ms();
            let (cx, cy) = cursor_pos();
            let (observed, pixels) = surface.read_screen(region.x, region.y, !demo)?;
            let mut candidates = Vec::new();
            let after = privacy::frame::Mask::observe_with_inventory(
                area,
                hwnd,
                whole_screen,
                include_windows.then_some(&mut candidates),
            )?;
            let strict = std::env::var("DUDAN_LIVE_STRICT_MASK").as_deref() == Ok("1");
            let masked_regions = mask.apply(&after, pixels, strict)?;
            if frame_id < self.first_valid_ticket.load(Ordering::Acquire) {
                return Err(privacy::frame::TRANSIENT.into());
            }
            let (w, h) = (region.width as u32, region.height as u32);
            let mut cached = None;
            if let Some(changes) = stream.as_deref_mut() {
                if !changes.should_encode(
                    &self.stream_proof,
                    observed,
                    mon,
                    hwnd,
                    &active_window,
                    region,
                    pixels,
                ) || self.yield_to_snapshot(changes)
                {
                    return Ok(None);
                }
                if changes.last_crop == Some(region) && changes.last_pixels == pixels {
                    cached = self.ring_get(changes.last_id);
                }
            }

            // The current masked RGB is also the native input witness. Rebuild
            // it even on a heartbeat that can reuse the previous JPEG.
            let (rgb, image_width, image_height) =
                downscale_bgra_region_to_rgb(pixels, w, h, 0, 0, w, h, max_width);
            if stream
                .as_deref_mut()
                .is_some_and(|s| self.yield_to_snapshot(s))
            {
                return Ok(None);
            }
            let windows = include_windows.then(|| {
                crate::window_catalog::inventory(&monitors, HWND(hwnd as usize as _), candidates)
            });
            if stream
                .as_deref_mut()
                .is_some_and(|s| self.yield_to_snapshot(s))
            {
                return Ok(None);
            }
            let payload = FramePayload {
                foreground_hwnd: hwnd,
                frame_id,
                ts_ms,
                tile_hashes: Vec::new(),
                monitor_index: idx,
                origin_x: region.x,
                origin_y: region.y,
                screen_width: region.width,
                screen_height: region.height,
                masked_regions: masked_regions.len(),
                whole_screen,
                image_width,
                image_height,
                active_window,
                active_process,
                cursor_x: cx,
                cursor_y: cy,
                hash: String::new(),
                capture_ms: 0,
                backend: "gdi".to_string(),
                jpeg_b64: String::new(),
                windows,
                monitors: include_windows.then(|| monitors.clone()),
            };
            let mut captured = self.finish_frame(
                payload,
                rgb,
                masked_regions,
                cached,
                quality,
                !demo,
                crop.is_none(),
                pin,
            )?;
            if let Some(changes) = stream {
                changes.last_crop = Some(region);
                changes.last_id = frame_id;
                changes.last_pixels.clear();
                changes.last_pixels.extend_from_slice(pixels);
                changes.emitted(mon, hwnd, &captured.payload.active_window);
                // A union mask is safe to send but cannot serve as a stable
                // baseline for subsequent unchanged confirmations.
                changes.last_scene = captured
                    .payload
                    .windows
                    .as_ref()
                    .filter(|_| mask == after)
                    .map(|windows| {
                        Arc::new(StreamScene {
                            area,
                            hwnd,
                            monitors,
                            mask,
                            signature: crate::window_catalog::signature(windows),
                        })
                    });
                self.stream_proof
                    .confirm(frame_id, observed, changes.last_scene.clone());
            }
            captured.payload.capture_ms = started.elapsed().as_millis() as u64;
            Ok(Some(captured))
        })
    }

    fn finish_frame(
        &self,
        mut payload: FramePayload,
        rgb: Vec<u8>,
        hidden: Vec<RectDto>,
        cached: Option<FramePayload>,
        quality: u8,
        layered: bool,
        overview: bool,
        pin: bool,
    ) -> Result<CapturedFrame, String> {
        let (w, h) = (payload.image_width, payload.image_height);
        if let Some(frame) = cached.filter(|f| (f.image_width, f.image_height) == (w, h)) {
            payload.tile_hashes = frame.tile_hashes;
            payload.hash = frame.hash;
            payload.jpeg_b64 = frame.jpeg_b64;
        } else {
            let jpeg = encode_jpeg(&rgb, w, h, quality).map_err(|_| UNAVAILABLE)?;
            if overview {
                payload.tile_hashes = tile_hashes(&rgb, w, h);
            }
            payload.hash = jpeg_fingerprint(&jpeg);
            payload.jpeg_b64 = BASE64.encode(&jpeg);
        }
        let mut pinned = None;
        if pin || overview && !payload.whole_screen {
            let view = View::new(&payload, rgb, hidden, layered);
            let mut views = self.views.lock().unwrap();
            if pin {
                pinned = Some(views.pin_snapshot(view));
            } else {
                views.remember(view);
            }
        }
        Ok(CapturedFrame { payload, pinned })
    }

    fn yield_to_snapshot(&self, changes: &mut StreamChanges) -> bool {
        if self.snapshots.load(Ordering::Acquire) == 0 {
            return false;
        }
        self.stream_proof.clear();
        // Damage was already consumed. Force a new bracket on the next poll.
        changes.last_emit = None;
        true
    }

    pub fn snapshot(
        &self,
        monitor_idx: Option<usize>,
        max_width: u32,
        quality: u8,
        include_windows: bool,
        crop: Option<&RectDto>,
        whole_screen: bool,
        gen: Option<u64>,
        lease_steps: Option<u32>,
        allow_hwnd_change: Option<bool>,
    ) -> Result<(FramePayload, Ticket), String> {
        self.snapshots.fetch_add(1, Ordering::AcqRel);
        let _guard = SnapshotGuard(&self.snapshots);
        let CapturedFrame { payload, pinned } = self
            .capture_frame(
                monitor_idx,
                max_width,
                quality,
                include_windows,
                crop,
                whole_screen,
                gen.is_some(),
                None,
            )?
            .ok_or(UNAVAILABLE)?;
        let frame_id = payload.frame_id;
        let active_hwnd = payload.foreground_hwnd;
        if gen.is_none() && !whole_screen && crop.is_none() {
            self.first_stream_frame
                .fetch_max(frame_id, Ordering::Release);
        }
        let mut ticket = match lease_steps {
            Some(steps) if steps > 1 => Ticket::lease(
                frame_id,
                gen.unwrap_or(0),
                steps,
                Duration::from_secs(15),
                active_hwnd,
                allow_hwnd_change.unwrap_or(false),
            ),
            _ => Ticket::single_use(frame_id, gen.unwrap_or(0)),
        };
        if let Some(view) = pinned {
            ticket.view = Some(view);
            ticket.fence = Some(self.first_valid_ticket.clone());
        }
        Ok((payload, ticket))
    }

    fn poll_stream_frame(
        &self,
        max_width: u32,
        quality: u8,
        changes: &mut StreamChanges,
    ) -> Result<Option<FramePayload>, String> {
        self.capture_frame(
            None,
            max_width,
            quality,
            true,
            None,
            false,
            false,
            Some(changes),
        )
        .map(|frame| frame.map(|f| f.payload))
    }

    fn stream_error(&self, reason: &str, changes: &mut StreamChanges, emit: &EventEmitter) {
        self.stream_proof.clear();
        // Even if the window snaps back to identical pixels, obtain a new masked frame.
        changes.last_emit = None;
        match self.capture_error(reason, &mut changes.failures) {
            privacy::frame::TRANSIENT => emit(json!({"event": privacy::frame::TRANSIENT})),
            privacy::frame::SYSTEM_PANEL => {}
            _ => {
                self.stream_running.store(false, Ordering::Release);
                self.clear_ring();
                emit(json!({"event": "user_takeover", "reason": BLOCKED}));
            }
        }
    }

    pub fn start_stream(
        self: &Arc<Self>,
        max_width: u32,
        quality: u8,
        interval_ms: u64,
        ring_seconds: u64,
        emit: EventEmitter,
    ) {
        self.stop_stream();
        self.stream_running.store(true, Ordering::Release);
        let me = Arc::clone(self);
        let running = Arc::clone(&self.stream_running);
        let step = Duration::from_millis(interval_ms.clamp(80, 2000));

        let handle = thread::Builder::new()
            .name("dudan-live-stream".to_string())
            .spawn(move || {
                let mut changes = StreamChanges::default();
                while running.load(Ordering::Acquire) {
                    let loop_start = Instant::now();
                    match me.poll_stream_frame(max_width, quality, &mut changes) {
                        Ok(Some(payload)) => {
                            let event = json!({
                                "event": "frame_changed",
                                "completed_ms": now_ms(),
                                "frame": &payload,
                            });
                            me.push_ring(payload, ring_seconds);
                            emit(event);
                        }
                        Ok(None) => {}
                        Err(err) => {
                            me.stream_error(&err, &mut changes, &emit);
                            if !running.load(Ordering::Acquire) {
                                break;
                            }
                        }
                    }
                    let step = changes.interval(step);
                    let elapsed = loop_start.elapsed();
                    if elapsed < step {
                        thread::sleep(step - elapsed);
                    }
                }
            })
            .expect("spawn stream thread");
        *self.stream_thread.lock().unwrap() = Some(handle);
    }

    pub fn stop_stream(&self) -> bool {
        let was_running = self.stream_running.swap(false, Ordering::AcqRel);
        if let Some(handle) = self.stream_thread.lock().unwrap().take() {
            let _ = handle.join();
        }
        self.stream_proof.clear();
        self.clear_ring();
        was_running
    }
}

fn is_dxgi_rotation_upright(rot: DXGI_MODE_ROTATION) -> bool {
    rot == DXGI_MODE_ROTATION_IDENTITY || rot == DXGI_MODE_ROTATION_UNSPECIFIED
}

fn is_dxgi_surface_upright(
    out_rotation: DXGI_MODE_ROTATION,
    dupl_rotation: DXGI_MODE_ROTATION,
    mode_w: u32,
    mode_h: u32,
    mon_w: i32,
    mon_h: i32,
) -> bool {
    is_dxgi_rotation_upright(out_rotation)
        && is_dxgi_rotation_upright(dupl_rotation)
        && mon_w > 0
        && mon_h > 0
        && mode_w == mon_w as u32
        && mode_h == mon_h as u32
}

#[cfg(test)]
mod tests {
    use super::*;
    use windows::Win32::Graphics::Dxgi::Common::{
        DXGI_MODE_ROTATION_ROTATE180, DXGI_MODE_ROTATION_ROTATE270, DXGI_MODE_ROTATION_ROTATE90,
    };

    fn test_scene() -> Arc<StreamScene> {
        let area = RectDto {
            x: 0,
            y: 0,
            width: 320,
            height: 180,
        };
        Arc::new(StreamScene {
            area,
            hwnd: 7,
            monitors: vec![stream_monitor()],
            mask: privacy::frame::Mask::synthetic(area),
            signature: 123,
        })
    }

    #[test]
    fn proof_includes_time_spent_copying_and_encoding() {
        let (observed, started) = timed_copy(Instant::now);
        assert!(observed <= started);
        let capture = CaptureService::new();
        capture.stream_running.store(true, Ordering::Release);
        let id = capture.next_frame_id();
        // Simulate a slow copy and encode without sleeping.
        let before_copy = observed - Duration::from_millis(150);
        capture
            .stream_proof
            .confirm(id, before_copy, Some(test_scene()));
        assert_eq!(capture.current_stream(id).unwrap().observed, before_copy);
        assert_eq!(
            capture.validated_age(id, 7, |_| panic!("expired proof")),
            None
        );
    }

    #[test]
    fn a_lease_requires_the_same_window_signature_and_privacy_mask() {
        let capture = CaptureService::new();
        capture.stream_running.store(true, Ordering::Release);
        let id = capture.next_frame_id();
        capture
            .stream_proof
            .confirm(id, Instant::now(), Some(test_scene()));
        let validate = |hwnd, signature, dx| {
            capture.validated_age(id, hwnd, |scene| {
                let area = RectDto {
                    x: scene.area.x + dx,
                    ..scene.area
                };
                Some((privacy::frame::Mask::synthetic(area), signature))
            })
        };
        assert!(validate(7, 123, 0).is_some());
        assert_eq!(validate(7, 124, 0), None);
        assert_eq!(validate(7, 123, 1), None);
        assert_eq!(validate(8, 123, 0), None);
        assert_eq!(capture.validated_age(id, 7, |_| None), None);
        assert_eq!(
            capture.validated_age(id, 7, |scene| {
                capture.input_completed();
                Some((privacy::frame::Mask::synthetic(scene.area), scene.signature))
            }),
            None
        );
    }

    #[test]
    fn stored_jpeg_registers_a_pinnable_view_under_the_new_frame_id() {
        let capture = CaptureService::new();
        let frame = FramePayload {
            frame_id: capture.next_frame_id(),
            ts_ms: now_ms(),
            monitor_index: 0,
            foreground_hwnd: 7,
            active_window: "Editor".into(),
            active_process: "writer".into(),
            origin_x: 0,
            origin_y: 0,
            screen_width: 40,
            screen_height: 30,
            image_width: 40,
            image_height: 30,
            cursor_x: 1,
            cursor_y: 2,
            masked_regions: 0,
            whole_screen: false,
            windows: None,
            monitors: None,
            tile_hashes: vec![],
            capture_ms: 0,
            backend: "gdi".into(),
            hash: String::new(),
            jpeg_b64: String::new(),
        };
        let rgb: Vec<_> = (0..40 * 30 * 3).map(|i| i as u8).collect();
        let initial = capture
            .finish_frame(
                frame.clone(),
                rgb.clone(),
                vec![],
                None,
                78,
                true,
                true,
                false,
            )
            .unwrap();
        let original = initial.payload.jpeg_b64.clone();
        capture.push_ring(initial.payload, 10);
        let cached = capture.ring_get(frame.frame_id).unwrap();
        let id = capture.next_frame_id();
        let next = FramePayload {
            frame_id: id,
            active_window: "Updated".into(),
            ..frame
        };
        // Changing quality makes an accidental re-encode observable.
        let sent = capture
            .finish_frame(next, rgb, vec![], Some(cached), 25, true, true, false)
            .unwrap();
        assert_eq!(sent.payload.jpeg_b64, original);
        let mut ticket = Ticket::single_use(capture.authorize_id(Some(id)).unwrap(), 4);
        capture.pin_source(&mut ticket, id).unwrap();
        let pinned = ticket.planning_view().unwrap().unwrap();
        assert_ne!(ticket.id, id);
        assert!(pinned.check_source(Some(id)).is_ok());
        assert!(pinned.check_source(Some(ticket.id)).is_err());
        assert!(pinned.check_source(Some(capture.next_frame_id())).is_err());
        assert!(ticket
            .planning_view()
            .unwrap()
            .unwrap()
            .same_window(7, "Updated", "writer"));
        assert!(ticket.fresh());
    }

    #[test]
    fn exact_masked_pixels_confirm_a_frame_but_a_sub_grid_change_does_not() {
        let proof = StreamProof::default();
        let mon = stream_monitor();
        let region = RectDto {
            x: 0,
            y: 0,
            width: 320,
            height: 180,
        };
        let mut pixels = vec![40; 320 * 180 * 4];
        let mut changes = StreamChanges::default();
        assert!(changes.should_encode(&proof, Instant::now(), &mon, 7, "Editor", region, &pixels));
        changes.last_pixels = pixels.clone();
        changes.last_id = 7;
        changes.last_scene = Some(test_scene());
        changes.last_crop = Some(region);
        changes.emitted(&mon, 7, "Editor");
        assert!(!changes.should_encode(&proof, Instant::now(), &mon, 7, "Editor", region, &pixels));
        assert!(proof.current(7).is_some());
        pixels[4] = 220;
        assert!(!changes.should_encode(&proof, Instant::now(), &mon, 7, "Editor", region, &pixels));
        assert!(proof.current(7).is_none());
        pixels[4] = 40;
        assert!(changes.should_encode(&proof, Instant::now(), &mon, 8, "Editor", region, &pixels));
        assert!(proof.current(7).is_none());
    }

    #[test]
    fn only_a_current_stream_proof_can_accompany_a_new_lease() {
        let capture = CaptureService::new();
        capture.stream_running.store(true, Ordering::Release);
        let id = capture.next_frame_id();
        assert!(capture.current_stream(id).is_none());
        capture
            .stream_proof
            .confirm(id, Instant::now(), Some(test_scene()));
        assert!(capture.current_stream(id).is_some());
        assert!(capture.current_stream(id + 1).is_none());
        let mut changes = StreamChanges::default();
        capture.snapshots.store(1, Ordering::Release);
        assert!(capture.yield_to_snapshot(&mut changes));
        assert!(capture.current_stream(id).is_none());
        capture
            .stream_proof
            .confirm(id, Instant::now(), Some(test_scene()));
        capture.capture_error(privacy::frame::TRANSIENT, &mut CaptureFailures::default());
        assert!(capture.current_stream(id).is_none());
        assert!(capture.authorize_id(Some(id)).is_err());
        let next = capture.next_frame_id();
        capture
            .stream_proof
            .confirm(next, Instant::now(), Some(test_scene()));
        assert!(capture.current_stream(next).is_some());
        capture.input_completed();
        capture
            .stream_proof
            .confirm(next, Instant::now(), Some(test_scene()));
        assert!(capture.current_stream(next).is_none());
        let next = capture.next_frame_id();
        capture
            .stream_proof
            .confirm(next, Instant::now(), Some(test_scene()));
        assert!(capture.current_stream(next).is_some());
        capture.stop_stream();
        assert!(capture.current_stream(next).is_none());
    }

    #[test]
    fn dirty_regions_are_monitor_relative_and_idle_cadence_recovers_on_a_change() {
        let crop = RectDto {
            x: -1800,
            y: -82,
            width: 800,
            height: 600,
        };
        let mut r = RECT {
            left: 80,
            top: 21,
            right: 120,
            bottom: 24,
        };
        assert_eq!(damage_in_crop(&[r], -1920, -100, crop), Damage::OutsideCrop);
        r.right += 1;
        assert_eq!(damage_in_crop(&[r], -1920, -100, crop), Damage::Read);
        let mut changes = StreamChanges {
            idle_polls: 4,
            ..Default::default()
        };
        let active = Duration::from_millis(80);
        assert_eq!(changes.interval(active), Duration::from_millis(100));
        changes.emitted(&stream_monitor(), 7, "Editor");
        assert_eq!(changes.interval(active), active);
    }

    #[test]
    fn dib_allocations_follow_size_and_workers_do_not_block_one_another() {
        // Only memory DCs, even for the source. Hold the stream borrow open
        // until the other worker has finished its own copy.
        let (ready, waiting) = std::sync::mpsc::channel();
        let (release, held) = std::sync::mpsc::channel();
        let stream = thread::spawn(move || {
            with_surface(40, 30, |surface| {
                ready.send(surface.bitmap.0 as usize).unwrap();
                held.recv_timeout(Duration::from_secs(5)).unwrap();
                Ok(())
            })
            .unwrap()
        });
        let stream_bitmap = waiting.recv().unwrap();
        let source = GdiSurface::new(40, 30).unwrap();
        let before = ALLOCATIONS.get();
        for width in [40, 40, 40, 20, 20] {
            with_surface(width, 30, |surface| {
                assert_ne!(stream_bitmap, surface.bitmap.0 as usize);
                assert_eq!(
                    surface.blit(source.memory, 0, 0, false)?.1.len(),
                    width as usize * 30 * 4
                );
                Ok(())
            })
            .unwrap();
        }
        assert_eq!(ALLOCATIONS.get() - before, 2);
        release.send(()).unwrap();
        stream.join().unwrap();
    }

    #[test]
    fn concurrent_memory_capture_and_snapshot_timings() {
        // Synthetic DIBs exercise BitBlt, flush, downscale, tiling and JPEG
        // without ever acquiring a screen DC or touching the active desktop.
        let barrier = Arc::new(std::sync::Barrier::new(2));
        let run = |start: Arc<std::sync::Barrier>, stream: bool| {
            let (w, h) = (1280, 720);
            let source = GdiSurface::new(w, h).unwrap();
            let bytes =
                unsafe { std::slice::from_raw_parts_mut(source.bits, (w * h * 4) as usize) };
            for (i, pixel) in bytes.chunks_exact_mut(4).enumerate() {
                let v = ((i / 41 + i / w as usize / 15) % 256) as u8;
                pixel.copy_from_slice(&[v, v / 2, 255 - v, 255]);
            }
            let before = ALLOCATIONS.get();
            let mut timings = Vec::new();
            for _ in 0..10 {
                start.wait();
                let at = Instant::now();
                with_surface(w, h, |surface| {
                    let (_, pixels) = surface.blit(source.memory, 0, 0, false)?;
                    if stream {
                        assert_eq!(pixels, bytes);
                    } else {
                        let (rgb, ow, oh) = downscale_bgra_region_to_rgb(
                            pixels, w as u32, h as u32, 0, 0, w as u32, h as u32, 960,
                        );
                        assert!(!tile_hashes(&rgb, ow, oh).is_empty());
                        assert!(!encode_jpeg(&rgb, ow, oh, 78)?.is_empty());
                    }
                    Ok(())
                })
                .unwrap();
                timings.push(at.elapsed().as_micros());
            }
            assert_eq!(
                ALLOCATIONS.get() - before,
                1,
                "one DIB per concurrent worker"
            );
            timings
        };
        let other = barrier.clone();
        let stream = thread::spawn(move || run(other, true));
        let snapshots = run(barrier, false);
        println!("Concurrent 1280x720 synthetic DIB us, stream copy + comparison {:?}, snapshot through JPEG {:?}",
            stream.join().unwrap(), snapshots);
    }

    #[test]
    fn foreground_change_discards_the_ticket_and_streams_again_on_identical_pixels() {
        let capture = CaptureService::new();
        capture.stream_running.store(true, Ordering::Release);
        let mon = stream_monitor();
        let mut changes = StreamChanges::default();
        changes.emitted(&mon, 7, "Document");
        assert!(!changes.should_emit(&mon, 7, "Document"));
        let old = Ticket::single_use(capture.next_frame_id(), 1);
        let (tx, rx) = std::sync::mpsc::channel();
        let emit: EventEmitter = Arc::new(move |event| tx.send(event).unwrap());
        let error = privacy::frame::check_foreground(7, 8).unwrap_err();
        capture.stream_error(&error, &mut changes, &emit);
        assert_eq!(
            rx.try_recv().unwrap(),
            json!({"event": "capture_transient"})
        );
        assert!(rx.try_recv().is_err());
        assert!(capture.stream_running.load(Ordering::Acquire));
        assert!(changes.should_emit(&mon, 7, "Document"));
        assert_eq!(capture.check_ticket(&old).unwrap_err(), "stale frame");
        assert_eq!(
            capture.authorize_id(Some(old.id)).unwrap_err(),
            privacy::frame::TRANSIENT
        );
        let fresh = Ticket::single_use(capture.next_frame_id(), 1);
        capture.check_ticket(&fresh).unwrap();
        assert!(capture.authorize_id(Some(fresh.id)).is_ok());
        assert!(capture.authorize_id(Some(u64::MAX)).is_err());
        assert!(capture.authorize_id(None).is_ok());
    }

    #[test]
    fn null_foreground_during_activation_retries_in_stream_and_snapshot() {
        let error = privacy::frame::check_foreground(0, 0).unwrap_err();
        assert_eq!(error, UNAVAILABLE);
        let capture = CaptureService::new();
        capture.stream_running.store(true, Ordering::Release);
        let mut changes = StreamChanges::default();
        let mut planner = CaptureFailures::default();
        let emit: EventEmitter = Arc::new(|event| {
            assert_eq!(event, json!({"event": "capture_transient"}));
        });
        capture.stream_error(&error, &mut changes, &emit);
        assert!(capture.stream_running.load(Ordering::Acquire));
        assert_eq!(
            capture.capture_error(&error, &mut planner),
            privacy::frame::TRANSIENT
        );
        changes.emitted(&stream_monitor(), 8, "Document");
        assert!(changes.failures.since.is_none());
        assert!(planner.since.is_some());
    }

    #[test]
    fn unavailable_grace_is_bounded_and_never_delays_protection() {
        let mut failures = CaptureFailures::default();
        let start = Instant::now();
        for ms in [0, 80, 320, 640, 999] {
            assert_eq!(
                failures.classify(UNAVAILABLE, start + Duration::from_millis(ms)),
                privacy::frame::TRANSIENT
            );
        }
        assert_eq!(
            failures.classify(UNAVAILABLE, start + Duration::from_secs(1)),
            BLOCKED
        );
        assert_eq!(
            failures.classify(UNAVAILABLE, start),
            privacy::frame::TRANSIENT
        );
        assert_eq!(failures.classify(BLOCKED, start), BLOCKED);
    }

    #[test]
    fn protected_and_unknown_capture_failures_stop_visual_delivery() {
        for error in [BLOCKED, "unexpected internal failure"] {
            let capture = CaptureService::new();
            capture.stream_running.store(true, Ordering::Release);
            let emit: EventEmitter = Arc::new(|event| {
                assert_eq!(event["reason"], BLOCKED);
                assert!(event.get("frame").is_none());
            });
            capture.stream_error(error, &mut StreamChanges::default(), &emit);
            assert!(!capture.stream_running.load(Ordering::Acquire));
        }
    }

    #[test]
    fn a_capture_failure_during_inspection_still_fences_the_final_dispatch() {
        let capture = CaptureService::new();
        let mut ticket = Ticket::single_use(capture.next_frame_id(), 42);
        ticket.fence = Some(capture.first_valid_ticket.clone());
        assert!(ticket.fresh());
        capture.capture_error(privacy::frame::TRANSIENT, &mut CaptureFailures::default());
        assert!(!ticket.fresh());
    }

    #[test]
    fn ticket_validates_id_generation_and_expiry() {
        let mut t = Ticket::single_use(5, 7);
        assert!(t.validate(Some(5), Some(7)).is_ok());
        assert!(t.validate(None, Some(7)).is_err());
        assert!(t.validate(Some(6), Some(7)).is_err());
        assert!(t.validate(Some(5), Some(8)).is_err());
        t.started -= Duration::from_secs(16);
        assert!(t.validate(Some(5), Some(7)).is_err());
    }

    #[test]
    fn multi_step_lease_enforces_steps_ttl_and_foreground_hwnd() {
        let lease = Ticket::lease(10, 4, 3, Duration::from_secs(5), 0xABCD, false);
        assert!(lease.validate(Some(10), Some(4)).is_ok());
        assert!(lease.validate_foreground(0xABCD).is_ok());
        assert!(lease.validate_foreground(0x9999).is_err());

        let step2 = lease.consume_step().expect("2 steps left");
        assert_eq!(step2.remaining_steps, 2);
        let step3 = step2.consume_step().expect("1 step left");
        assert_eq!(step3.remaining_steps, 1);
        assert!(step3.consume_step().is_none());
    }

    #[test]
    fn stream_detects_small_controls_even_between_old_samples_and_at_screen_edges() {
        let (w, h) = (1920usize, 1080usize);
        let mon = stream_monitor();
        let mut changes = StreamChanges::default();
        let mut bgra = vec![120u8; w * h * 4];
        changes.sample(&bgra, w as u32, h as u32);
        assert!(changes.should_emit(&mon, 7, "Editor"));
        changes.emitted(&mon, 7, "Editor");

        // All grid phases, plus a corner touching the final row/column.
        for (x, y) in (0..64)
            .map(|i| (120 + i % 8, 121 + i / 8))
            .chain([(w - 92, h - 46)])
        {
            for row in y..y + 46 {
                for col in x..x + 92 {
                    let i = (row * w + col) * 4;
                    // Nearly identical luma, different hue.
                    bgra[i..i + 3].copy_from_slice(&[200, 104, 120]);
                }
            }
            changes.sample(&bgra, w as u32, h as u32);
            assert!(changes.should_emit(&mon, 7, "Editor"), "missed {x},{y}");
            for row in y..y + 46 {
                bgra[(row * w + x) * 4..(row * w + x + 92) * 4].fill(120);
            }
        }
    }

    #[test]
    fn moving_indicator_is_localized_in_landscape_and_odd_portrait_layouts() {
        for (w, h) in [(1920usize, 1080usize), (911, 1601)] {
            let mon = MonitorInfo {
                width: w as i32,
                height: h as i32,
                ..stream_monitor()
            };
            let mut gate = StreamChanges::default();
            let mut pixels = vec![40u8; w * h * 4];
            let overview = |pixels: &[u8]| {
                let (w, h) = (w as u32, h as u32);
                let (rgb, ow, oh) = downscale_bgra_region_to_rgb(pixels, w, h, 0, 0, w, h, 960);
                (tile_hashes(&rgb, ow, oh), ow as usize, oh as usize)
            };
            let (blank, ow, oh) = overview(&pixels);
            gate.sample(&pixels, w as u32, h as u32);
            gate.emitted(&mon, 7, "Canvas");
            let mut times = Vec::new();
            for step in 0..100 {
                let x = if step == 99 {
                    w - 12
                } else {
                    step * 73 % (w - 12)
                };
                let y = if step == 99 {
                    h - 12
                } else {
                    step * 151 % (h - 12)
                };
                for row in y..y + 12 {
                    let start = (row * w + x) * 4;
                    pixels[start..start + 48].fill(200);
                }
                let start = Instant::now();
                gate.sample(&pixels, w as u32, h as u32);
                assert!(gate.should_emit(&mon, 7, "Canvas"));
                let (tiles, _, _) = overview(&pixels);
                let index = ((y + 6) * oh / h / 48) * ow.div_ceil(48) + (x + 6) * ow / w / 48;
                assert_ne!(blank[index], tiles[index]);
                times.push(start.elapsed().as_secs_f64() * 1000.0);
                assert!(blank.iter().zip(&tiles).filter(|(a, b)| a != b).count() <= 4);
                gate.emitted(&mon, 7, "Canvas");
                pixels.fill(40);
            }
            times.sort_by(f64::total_cmp);
            println!(
                "{w}x{h} n=100 gate + scale + tile hashes ms mean={:.3} median={:.3} p95={:.3}",
                times.iter().sum::<f64>() / 100.0,
                (times[49] + times[50]) / 2.0,
                times[94]
            );
        }
    }

    #[test]
    fn ring_expires_during_a_quiet_stream_and_clears_its_byte_count() {
        let capture = CaptureService::new();
        let sample = crate::synthetic_smoke::frame(&stream_monitor(), 11, 96, 80, false).unwrap();
        assert_eq!(sample.tile_hashes.len(), 2);
        capture.push_ring(sample, 1);
        assert_eq!(capture.ring_list(None).len(), 1);
        assert!(capture.ring_get(11).is_some());
        capture.ring.lock().unwrap().front_mut().unwrap().expires_ms = 0;
        assert!(capture.ring_list(None).is_empty());
        assert!(capture.ring_get(11).is_none());
        capture.clear_ring();
        assert_eq!(*capture.ring_bytes.lock().unwrap(), 0);
    }

    fn stream_monitor() -> MonitorInfo {
        MonitorInfo {
            index: 0,
            primary: true,
            x: 0,
            y: 0,
            width: 1920,
            height: 1080,
            name: "DISPLAY1".into(),
            dpi_x: 96,
            dpi_y: 96,
            scale_percent: 100,
        }
    }

    #[test]
    fn stream_skips_jpeg_for_static_frames_noise_and_caret_but_refreshes_context() {
        let mon = stream_monitor();
        let mut changes = StreamChanges::default();
        let mut bgra = vec![120u8; 320 * 180 * 4];
        changes.sample(&bgra, 320, 180);
        changes.emitted(&mon, 7, "Editor");
        changes.sample(&bgra, 320, 180);
        assert!(!changes.should_emit(&mon, 7, "Editor"));
        for y in 0..32 {
            bgra[y * 320 * 4..y * 320 * 4 + 8].fill(255);
        }
        for pixel in bgra.chunks_exact_mut(4) {
            pixel[1] = 121;
            pixel[3] = 0;
        }
        changes.sample(&bgra, 320, 180);
        assert!(!changes.should_emit(&mon, 7, "Editor"));
        assert!(changes.should_emit(&mon, 8, "Editor"));
        assert!(changes.should_emit(&mon, 7, "Inbox"));
        assert!(changes.should_emit(
            &MonitorInfo {
                x: -1920,
                ..mon.clone()
            },
            7,
            "Editor"
        ));
        changes.last_emit = Some(Instant::now() - STREAM_HEARTBEAT_INTERVAL);
        assert!(changes.should_emit(&mon, 7, "Editor"));
    }

    #[test]
    fn crop_clamps_to_negative_monitor_bounds_and_downscales_region() {
        let mon = MonitorInfo {
            index: 1,
            primary: false,
            x: -1920,
            y: 0,
            width: 1920,
            height: 1080,
            name: "DISPLAY2".into(),
            dpi_x: 96,
            dpi_y: 96,
            scale_percent: 100,
        };
        let crop = RectDto {
            x: -2000,
            y: 100,
            width: 500,
            height: 400,
        };
        let (ox, oy, rx, ry, rw, rh) = clamp_crop_to_monitor(&mon, &crop);
        assert_eq!((ox, oy, rx, ry, rw, rh), (-1920, 100, 0, 100, 420, 400));

        let bgra = vec![200u8; 320 * 180 * 4];
        let (rgb, ow, oh) = downscale_bgra_region_to_rgb(&bgra, 320, 180, 40, 20, 160, 80, 80);
        assert_eq!((ow, oh), (80, 40));
        assert_eq!(rgb.len(), (80 * 40 * 3) as usize);
    }

    #[test]
    fn dxgi_rejects_rotated_displays_including_180_degree_same_dimensions() {
        assert!(is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_IDENTITY,
            DXGI_MODE_ROTATION_IDENTITY,
            2560,
            1440,
            2560,
            1440
        ));
        assert!(!is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_ROTATE180,
            DXGI_MODE_ROTATION_IDENTITY,
            2560,
            1440,
            2560,
            1440
        ));
        assert!(!is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_ROTATE90,
            DXGI_MODE_ROTATION_IDENTITY,
            1440,
            2560,
            1440,
            2560
        ));
        assert!(!is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_ROTATE270,
            DXGI_MODE_ROTATION_IDENTITY,
            1440,
            2560,
            1440,
            2560
        ));
    }

    #[test]
    fn downscales_and_encodes_synthetic_bgra() {
        let w = 320u32;
        let h = 180u32;
        let mut bgra = vec![0u8; (w * h * 4) as usize];
        for y in 0..h {
            for x in 0..w {
                let i = ((y * w + x) * 4) as usize;
                bgra[i] = (x % 256) as u8;
                bgra[i + 1] = (y % 256) as u8;
                bgra[i + 2] = 180;
                bgra[i + 3] = 255;
            }
        }
        let (rgb, ow, oh) = downscale_bgra_region_to_rgb(&bgra, w, h, 0, 0, w, h, 160);
        assert_eq!((ow, oh), (160, 90));
        assert_eq!(rgb.len(), (160 * 90 * 3) as usize);
        let jpg = encode_jpeg(&rgb, ow, oh, 80).unwrap();
        assert!(jpg.starts_with(&[0xFF, 0xD8]));
        let hash = jpeg_fingerprint(&jpg);
        bgra[..w as usize * 4 * 16].fill(0);
        let (changed, _, _) = downscale_bgra_region_to_rgb(&bgra, w, h, 0, 0, w, h, 160);
        assert_ne!(
            hash,
            jpeg_fingerprint(&encode_jpeg(&changed, ow, oh, 80).unwrap())
        );
    }

    #[test]
    fn portrait_and_mixed_dpi_monitor_rect_classification() {
        let monitors = vec![
            MonitorInfo {
                index: 0,
                primary: true,
                x: 0,
                y: 0,
                width: 2560,
                height: 1440,
                name: "DISPLAY1".to_string(),
                dpi_x: 144,
                dpi_y: 144,
                scale_percent: 150,
            },
            MonitorInfo {
                index: 1,
                primary: false,
                x: -1440,
                y: -425,
                width: 1440,
                height: 2560,
                name: "DISPLAY2".to_string(),
                dpi_x: 96,
                dpi_y: 96,
                scale_percent: 100,
            },
            MonitorInfo {
                index: 2,
                primary: false,
                x: 2560,
                y: 0,
                width: 3840,
                height: 2160,
                name: "DISPLAY3".to_string(),
                dpi_x: 192,
                dpi_y: 192,
                scale_percent: 200,
            },
        ];

        assert_eq!(monitor_for_rect(&monitors, -8, -8, 2576, 1408), 0);
        assert_eq!(monitor_for_rect(&monitors, -1440, 200, 1440, 1200), 1);
        assert_eq!(monitor_for_rect(&monitors, 2600, 100, 1600, 900), 2);

        let bgra = vec![128u8; 1440 * 2560 * 4];
        let (_, tw, th) = downscale_bgra_region_to_rgb(&bgra, 1440, 2560, 0, 0, 1440, 2560, 1280);
        assert_eq!((tw, th), (720, 1280));
    }
}
