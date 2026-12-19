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
use windows::Win32::Foundation::{LPARAM, RECT};
use windows::Win32::Graphics::Direct3D11::{
    D3D11CreateDevice, ID3D11Device, ID3D11DeviceContext, ID3D11Texture2D, D3D11_CPU_ACCESS_READ,
    D3D11_CREATE_DEVICE_BGRA_SUPPORT, D3D11_MAPPED_SUBRESOURCE, D3D11_MAP_READ,
    D3D11_SDK_VERSION, D3D11_TEXTURE2D_DESC, D3D11_USAGE_STAGING,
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
    GetDC, GetMonitorInfoW, ReleaseDC, SelectObject, BITMAPINFO, BITMAPINFOHEADER, BI_RGB,
    CAPTUREBLT, DIB_RGB_COLORS, HDC, HMONITOR, MONITORINFOEXW, SRCCOPY,
};
use windows::Win32::UI::HiDpi::{GetDpiForMonitor, MDT_EFFECTIVE_DPI};

use crate::hooks::EventEmitter;
use crate::target_view::{View, Views};
use crate::input::{active_window_info, cursor_pos, list_windows};
use crate::privacy::{self, frame::UNAVAILABLE, BLOCKED};
use crate::protocol::{FramePayload, MonitorInfo, RectDto, RingMeta};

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
        self.remaining_steps > 0 && self.started.elapsed() <= self.ttl
            && self.fence.as_ref().is_none_or(|floor| self.id >= floor.load(Ordering::Acquire))
            && self.view.as_ref().is_none_or(|v| v.strong_count() > 0)
    }

    pub(crate) fn planning_view(&self) -> Result<Option<Arc<View>>, String> {
        self.view.as_ref()
            .map(|view| view.upgrade().ok_or_else(|| crate::target::STALE.to_string()))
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

struct DxgiMonitor {
    mon_x: i32,
    mon_y: i32,
    width: u32,
    height: u32,
    _device: ID3D11Device,
    context: ID3D11DeviceContext,
    dupl: IDXGIOutputDuplication,
    staging: ID3D11Texture2D,
    last_bgra: Vec<u8>,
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
                        let mut context: Option<ID3D11DeviceContext> = None;
                        D3D11CreateDevice(
                            &adapter,
                            windows::Win32::Graphics::Direct3D::D3D_DRIVER_TYPE_UNKNOWN,
                            windows::Win32::Foundation::HMODULE::default(),
                            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                            None,
                            D3D11_SDK_VERSION,
                            Some(&mut device),
                            None,
                            Some(&mut context),
                        )
                        .ok()?;
                        let device = device?;
                        let context = context?;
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
                        let tex_desc = D3D11_TEXTURE2D_DESC {
                            Width: w,
                            Height: h,
                            MipLevels: 1,
                            ArraySize: 1,
                            Format: d.ModeDesc.Format,
                            SampleDesc: windows::Win32::Graphics::Dxgi::Common::DXGI_SAMPLE_DESC {
                                Count: 1,
                                Quality: 0,
                            },
                            Usage: D3D11_USAGE_STAGING,
                            BindFlags: 0,
                            CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
                            MiscFlags: 0,
                        };
                        let mut staging: Option<ID3D11Texture2D> = None;
                        device
                            .CreateTexture2D(&tex_desc, None, Some(&mut staging))
                            .ok()?;
                        return Some(Self {
                            mon_x: mon.x,
                            mon_y: mon.y,
                            width: w,
                            height: h,
                            _device: device,
                            context,
                            dupl,
                            staging: staging?,
                            last_bgra: Vec::new(),
                        });
                    }
                }
            }
            None
        }
    }

    fn grab(&mut self, timeout_ms: u32, incremental: bool) -> Result<bool, ()> {
        unsafe {
            let mut info = DXGI_OUTDUPL_FRAME_INFO::default();
            let mut resource = None;
            match self.dupl.AcquireNextFrame(timeout_ms, &mut info, &mut resource) {
                Ok(()) => {}
                Err(e) if e.code() == DXGI_ERROR_WAIT_TIMEOUT => return Ok(false),
                Err(_) => return Err(()),
            }
            let copy_res = (|| -> Result<(), ()> {
                let res = resource.ok_or(())?;
                let tex: ID3D11Texture2D = res.cast().map_err(|_| ())?;
                let mut desc = D3D11_TEXTURE2D_DESC::default();
                tex.GetDesc(&mut desc);
                if desc.Width != self.width || desc.Height != self.height {
                    return Err(());
                }
                let regions = (incremental && !self.last_bgra.is_empty())
                    .then(|| crate::reflex::damage::regions(&self.dupl, self.width, self.height))
                    .flatten();
                self.context.CopyResource(&self.staging, &tex);
                let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
                self.context
                    .Map(&self.staging, 0, D3D11_MAP_READ, 0, Some(&mut mapped))
                    .map_err(|_| ())?;
                let row_bytes = (self.width * 4) as usize;
                let total = row_bytes * self.height as usize;
                self.last_bgra.resize(total, 0);
                let src_base = mapped.pData as *const u8;
                let pitch = mapped.RowPitch as usize;
                let full = [RECT { left: 0, top: 0, right: self.width as i32, bottom: self.height as i32 }];
                for r in regions.as_deref().unwrap_or(&full) {
                    let offset = r.left as usize * 4;
                    let len = (r.right - r.left) as usize * 4;
                    for y in r.top as usize..r.bottom as usize {
                        let src = std::slice::from_raw_parts(src_base.add(y * pitch + offset), len);
                        let start = y * row_bytes + offset;
                        self.last_bgra[start..start + len].copy_from_slice(src);
                    }
                }
                self.context.Unmap(&self.staging, 0);
                Ok(())
            })();
            let _ = self.dupl.ReleaseFrame();
            copy_res?;
            Ok(true)
        }
    }
}

/// Fast GDI BitBlt capture for any virtual-desktop rectangle (respects WDA_EXCLUDEFROMCAPTURE on Win10 2004+).
pub(crate) fn capture_gdi_rect(
    x: i32,
    y: i32,
    width: i32,
    height: i32,
    out_bgra: &mut Vec<u8>,
    layered: bool,
) -> Result<(u32, u32), String> {
    let w = width.max(1);
    let h = height.max(1);
    unsafe {
        let screen_dc = GetDC(None);
        if screen_dc.0.is_null() {
            return Err("GetDC failed".to_string());
        }
        let mem_dc = CreateCompatibleDC(Some(screen_dc));
        if mem_dc.0.is_null() {
            let _ = ReleaseDC(None, screen_dc);
            return Err("CreateCompatibleDC failed".to_string());
        }
        let bmi = BITMAPINFO {
            bmiHeader: BITMAPINFOHEADER {
                biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                biWidth: w,
                biHeight: -h, // top-down DIB
                biPlanes: 1,
                biBitCount: 32,
                biCompression: BI_RGB.0,
                ..Default::default()
            },
            ..Default::default()
        };
        let mut bits: *mut std::ffi::c_void = std::ptr::null_mut();
        let hbm = CreateDIBSection(Some(mem_dc), &bmi, DIB_RGB_COLORS, &mut bits, None, 0)
            .map_err(|e| {
                let _ = DeleteDC(mem_dc);
                let _ = ReleaseDC(None, screen_dc);
                format!("CreateDIBSection failed: {e}")
            })?;
        let old = SelectObject(mem_dc, hbm.into());
        let blt_ok = BitBlt(
            mem_dc,
            0,
            0,
            w,
            h,
            Some(screen_dc),
            x,
            y,
            if layered { SRCCOPY | CAPTUREBLT } else { SRCCOPY },
        )
        .is_ok();
        let total = (w as usize) * (h as usize) * 4;
        let copied = blt_ok && !bits.is_null() && windows::Win32::Graphics::Gdi::GdiFlush().as_bool();
        if copied {
            out_bgra.resize(total, 0);
            std::ptr::copy_nonoverlapping(bits as *const u8, out_bgra.as_mut_ptr(), total);
        }
        SelectObject(mem_dc, old);
        let _ = DeleteObject(hbm.into());
        let _ = DeleteDC(mem_dc);
        let _ = ReleaseDC(None, screen_dc);
        if !copied {
            return Err("BitBlt failed".to_string());
        }
        Ok((w as u32, h as u32))
    }
}

fn capture_gdi_monitor(mon: &MonitorInfo, out_bgra: &mut Vec<u8>) -> Result<(u32, u32), String> {
    capture_gdi_rect(mon.x, mon.y, mon.width, mon.height, out_bgra, true)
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

    fn should_emit(&self, monitor: &MonitorInfo, hwnd: u64, title: &str) -> bool {
        if self.last_monitor.as_ref() != Some(monitor)
            || self.last_hwnd != hwnd
            || self.last_window != title
            || self
                .last_emit
                .is_none_or(|t| t.elapsed() >= STREAM_HEARTBEAT_INTERVAL)
            || self.current.len() != self.previous.len()
        {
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

    fn emitted(&mut self, monitor: &MonitorInfo, hwnd: u64, title: &str) {
        self.failures.reset();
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

pub struct CaptureService {
    frame_seq: AtomicU64,
    first_valid_ticket: Arc<AtomicU64>,
    views: Mutex<Views>,
    ring: Mutex<VecDeque<RingEntry>>,
    ring_bytes: Mutex<usize>,
    dxgi: Mutex<HashMap<usize, DxgiSlot>>,
    gdi_scratch: Mutex<Vec<u8>>,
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
            dxgi: Mutex::new(HashMap::new()),
            gdi_scratch: Mutex::new(Vec::new()),
            demo_mode: AtomicBool::new(false),
            stream_running: Arc::new(AtomicBool::new(false)),
            stream_thread: Mutex::new(None),
        })
    }

    pub fn next_frame_id(&self) -> u64 {
        self.frame_seq.fetch_add(1, Ordering::Relaxed)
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

    fn push_ring(&self, payload: FramePayload, ring_seconds: u64) {
        let raw_bytes = payload.jpeg_b64.len() + payload.tile_hashes.len() * 4;
        let expires_ms = payload.ts_ms.saturating_add(ring_seconds.clamp(1, 300) * 1000);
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
        self.first_valid_ticket.fetch_max(self.frame_seq.load(Ordering::Acquire), Ordering::Release);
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

    /// Acquires raw BGRA for monitor `idx` (using the per-monitor DXGI cache with GDI fallback)
    /// and invokes `f(&bgra, width, height, backend)` with zero extra full-frame copies.
    /// When `gdi_crop` is provided and DXGI is unavailable, GDI BitBlts ONLY the cropped rect.
    pub(crate) fn with_monitor_bgra<R>(
        &self,
        monitors: &[MonitorInfo],
        idx: usize,
        warm_timeout_ms: u32,
        gdi_crop: Option<(i32, i32, u32, u32)>,
        incremental: bool,
        f: impl FnOnce(&[u8], u32, u32, bool, &'static str) -> Result<R, String>,
    ) -> Result<R, String> {
        let mon = &monitors[idx];
        // Keep the recorded layered bar and cursor out of our own planning snapshots.
        if self.demo_mode.load(Ordering::Acquire) {
            let mut scratch = self.gdi_scratch.lock().unwrap();
            let (w, h) = capture_gdi_rect(mon.x, mon.y, mon.width, mon.height, &mut scratch, false)?;
            return f(&scratch, w, h, false, "gdi");
        }
        let mut dxgi_map = self.dxgi.lock().unwrap();
        dxgi_map.retain(|&k, _| k < monitors.len());

        let needs_open = dxgi_map
            .get(&idx)
            .map(|slot| !slot.matches_and_valid(mon))
            .unwrap_or(true);
        if needs_open {
            dxgi_map.remove(&idx);
            match DxgiMonitor::open(mon) {
                Some(opened) => {
                    dxgi_map.insert(idx, DxgiSlot::Ready(opened));
                }
                None => {
                    // Cache unavailable monitors (e.g. rotated portrait displays) so we never
                    // burn 40-80ms probing D3D11/DXGI on every frame.
                    dxgi_map.insert(
                        idx,
                        DxgiSlot::Unavailable {
                            mon_x: mon.x,
                            mon_y: mon.y,
                            width: mon.width,
                            height: mon.height,
                            retry_after: Instant::now() + Duration::from_secs(30),
                        },
                    );
                }
            }
        }

        let mut dxgi_failed = false;
        let mut needs_cold_seed = false;
        if let Some(DxgiSlot::Ready(d)) = dxgi_map.get_mut(&idx) {
            let timeout = if d.last_bgra.is_empty() {
                16
            } else {
                warm_timeout_ms
            };
            match d.grab(timeout, incremental) {
                Ok(true) => {
                    return f(&d.last_bgra, d.width, d.height, false, "dxgi");
                }
                Ok(false) if !d.last_bgra.is_empty() => {
                    return f(&d.last_bgra, d.width, d.height, false, "dxgi");
                }
                Ok(false) => {
                    // DXGI duplication opened cleanly, desktop is simply static right now.
                    // Seed `d.last_bgra` once from GDI so subsequent frames are instant DXGI!
                    needs_cold_seed = true;
                }
                Err(()) => {
                    dxgi_failed = true;
                }
            }
        }
        if dxgi_failed {
            dxgi_map.remove(&idx);
        }

        if needs_cold_seed {
            let mut scratch = self.gdi_scratch.lock().unwrap();
            let (w, h) = capture_gdi_monitor(mon, &mut scratch)?;
            if let Some(DxgiSlot::Ready(d)) = dxgi_map.get_mut(&idx) {
                if d.width == w && d.height == h {
                    d.last_bgra.clone_from(&scratch);
                    return f(&d.last_bgra, d.width, d.height, false, "dxgi");
                }
            }
            drop(dxgi_map);
            return f(&scratch, w, h, false, "gdi");
        }

        drop(dxgi_map);
        let mut scratch = self.gdi_scratch.lock().unwrap();
        if let Some((cx, cy, cw, ch)) = gdi_crop {
            let (w, h) = capture_gdi_rect(cx, cy, cw as i32, ch as i32, &mut scratch, true)?;
            f(&scratch, w, h, true, "gdi")
        } else {
            let (w, h) = capture_gdi_monitor(mon, &mut scratch)?;
            f(&scratch, w, h, false, "gdi")
        }
    }

    // DXGI can return the previous desktop even after a toast has disappeared.
    // Use it for local change detection only. Bracket a fresh, synchronous copy
    // with two visibility checks, then mask before downsampling or compression.
    pub(crate) fn masked_bgra(
        &self,
        area: RectDto,
        hwnd: u64,
        whole: bool,
        pixels: &mut Vec<u8>,
    ) -> Result<(RectDto, Vec<RectDto>, u64, (i32, i32)), String> {
        let mask = privacy::frame::Mask::observe(area, hwnd, whole)?;
        let crop = mask.crop();
        let ts_ms = now_ms();
        let cursor = cursor_pos();
        capture_gdi_rect(
            crop.x, crop.y, crop.width, crop.height, pixels,
            !self.demo_mode.load(Ordering::Acquire),
        ).map_err(|_| UNAVAILABLE)?;
        let after = privacy::frame::Mask::observe(area, hwnd, whole)?;
        let strict = std::env::var("DUDAN_LIVE_STRICT_MASK").as_deref() == Ok("1");
        let masked = mask.apply(&after, pixels, strict)?;
        Ok((crop, masked, ts_ms, cursor))
    }

    fn private_frame(
        &self,
        area: RectDto,
        hwnd: u64,
        whole: bool,
        max_width: u32,
    ) -> Result<(RectDto, Vec<u8>, u32, u32, Vec<RectDto>, u64, u64, (i32, i32)), String> {
        let mut pixels = self.gdi_scratch.lock().unwrap();
        let (crop, masked, ts_ms, cursor) = self.masked_bgra(area, hwnd, whole, &mut pixels)?;
        let frame_id = self.next_frame_id();
        let (w, h) = (crop.width as u32, crop.height as u32);
        let (rgb, ow, oh) = downscale_bgra_region_to_rgb(&pixels, w, h, 0, 0, w, h, max_width);
        Ok((crop, rgb, ow, oh, masked, frame_id, ts_ms, cursor))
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
        if !privacy::unlocked() {
            return Err(BLOCKED.into());
        }
        let started = Instant::now();
        let (active_hwnd, active_window, active_process) = active_window_info();
        if privacy::frame::protected(active_hwnd, &active_process) {
            return Err(BLOCKED.into());
        }

        let monitors = enumerate_monitors();
        let idx = monitor_idx
            .filter(|&i| i < monitors.len())
            .or_else(|| crop.map(|r| monitor_for_rect(&monitors, r.x, r.y, r.width, r.height)))
            .unwrap_or_else(|| {
                crate::input::active_window_monitor(&monitors)
                    .unwrap_or_else(|| {
                        let (cx, cy) = cursor_pos();
                        monitor_for_point(&monitors, cx, cy)
                    })
            });
        let mon = &monitors[idx];

        let (x, y, _, _, width, height) = match crop {
            Some(r) => clamp_crop_to_monitor(mon, r),
            None => (mon.x, mon.y, 0, 0, mon.width as u32, mon.height as u32),
        };
        let area = RectDto { x, y, width: width as i32, height: height as i32 };
        let (region, rgb, out_w, out_h, masked_regions, frame_id, ts_ms, (cx, cy)) =
            self.private_frame(area, active_hwnd, whole_screen, max_width)?;
        let jpeg = encode_jpeg(&rgb, out_w, out_h, quality).map_err(|_| UNAVAILABLE)?;
        let windows = if include_windows {
            Some(list_windows())
        } else {
            None
        };
        let payload = FramePayload {
            foreground_hwnd: active_hwnd,
            frame_id,
            ts_ms,
            tile_hashes: if crop.is_none() {
                tile_hashes(&rgb, out_w, out_h)
            } else {
                Vec::new()
            },
            monitor_index: idx,
            origin_x: region.x,
            origin_y: region.y,
            screen_width: region.width,
            screen_height: region.height,
            masked_regions: masked_regions.len(),
            whole_screen,
            image_width: out_w,
            image_height: out_h,
            active_window,
            active_process,
            cursor_x: cx,
            cursor_y: cy,
            hash: jpeg_fingerprint(&jpeg),
            capture_ms: started.elapsed().as_millis() as u64,
            backend: "gdi".to_string(),
            jpeg_b64: BASE64.encode(&jpeg),
            windows,
            monitors: if include_windows {
                Some(monitors.clone())
            } else {
                None
            },
        };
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
        if gen.is_some() || !whole_screen && crop.is_none() {
            let view = View::new(&payload, rgb, masked_regions, !self.demo_mode.load(Ordering::Acquire));
            let mut views = self.views.lock().unwrap();
            if gen.is_some() {
                ticket.view = Some(views.pin_snapshot(view));
                ticket.fence = Some(self.first_valid_ticket.clone());
            } else {
                views.remember(view);
            }
        }
        Ok((payload, ticket))
    }

    /// Skip downscaling, JPEG and Base64 on quiet screens. Assign IDs while holding
    /// the capture lock so slow compression cannot reorder stream and snapshot frames.
    fn poll_stream_frame(
        &self,
        max_width: u32,
        quality: u8,
        changes: &mut StreamChanges,
    ) -> Result<Option<FramePayload>, String> {
        if !privacy::unlocked() {
            return Err(BLOCKED.into());
        }
        let started = Instant::now();
        let (active_hwnd, active_window, active_process) = active_window_info();
        if privacy::frame::protected(active_hwnd, &active_process) {
            return Err(BLOCKED.into());
        }

        let monitors = enumerate_monitors();
        let idx = crate::input::active_window_monitor(&monitors)
            .unwrap_or_else(|| {
                let (cx, cy) = cursor_pos();
                monitor_for_point(&monitors, cx, cy)
            });
        let mon = &monitors[idx];

        let changed = self.with_monitor_bgra(&monitors, idx, 0, None, false, |bgra, w, h, _, _| {
            changes.sample(bgra, w, h);
            Ok(changes.should_emit(mon, active_hwnd, &active_window))
        }).map_err(|_| UNAVAILABLE)?;
        if !changed {
            return Ok(None);
        }
        let area = RectDto { x: mon.x, y: mon.y, width: mon.width, height: mon.height };
        let (region, rgb, out_w, out_h, masked_regions, frame_id, ts_ms, (cx, cy)) =
            self.private_frame(area, active_hwnd, false, max_width)?;
        let jpeg = encode_jpeg(&rgb, out_w, out_h, quality).map_err(|_| UNAVAILABLE)?;
        let payload = FramePayload {
            foreground_hwnd: active_hwnd,
            frame_id,
            ts_ms,
            tile_hashes: tile_hashes(&rgb, out_w, out_h),
            monitor_index: idx,
            origin_x: region.x,
            origin_y: region.y,
            screen_width: region.width,
            screen_height: region.height,
            masked_regions: masked_regions.len(),
            whole_screen: false,
            image_width: out_w,
            image_height: out_h,
            active_window,
            active_process,
            cursor_x: cx,
            cursor_y: cy,
            hash: jpeg_fingerprint(&jpeg),
            capture_ms: started.elapsed().as_millis() as u64,
            backend: "gdi".to_string(),
            jpeg_b64: BASE64.encode(&jpeg),
            windows: None,
            monitors: Some(monitors.clone()),
        };
        let view = View::new(&payload, rgb, masked_regions, !self.demo_mode.load(Ordering::Acquire));
        self.views.lock().unwrap().remember(view);
        changes.emitted(mon, active_hwnd, &payload.active_window);
        Ok(Some(payload))
    }

    fn stream_error(&self, reason: &str, changes: &mut StreamChanges, emit: &EventEmitter) {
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
        assert_eq!(rx.try_recv().unwrap(), json!({"event": "capture_transient"}));
        assert!(rx.try_recv().is_err());
        assert!(capture.stream_running.load(Ordering::Acquire));
        assert!(changes.should_emit(&mon, 7, "Document"));
        assert_eq!(capture.check_ticket(&old).unwrap_err(), "stale frame");
        assert_eq!(capture.authorize_id(Some(old.id)).unwrap_err(), privacy::frame::TRANSIENT);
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
        assert_eq!(capture.capture_error(&error, &mut planner), privacy::frame::TRANSIENT);
        changes.emitted(&stream_monitor(), 8, "Document");
        assert!(changes.failures.since.is_none());
        assert!(planner.since.is_some());
    }

    #[test]
    fn unavailable_grace_is_bounded_and_never_delays_protection() {
        let mut failures = CaptureFailures::default();
        let start = Instant::now();
        for ms in [0, 80, 320, 640, 999] {
            assert_eq!(failures.classify(UNAVAILABLE, start + Duration::from_millis(ms)),
                privacy::frame::TRANSIENT);
        }
        assert_eq!(failures.classify(UNAVAILABLE, start + Duration::from_secs(1)), BLOCKED);
        assert_eq!(failures.classify(UNAVAILABLE, start), privacy::frame::TRANSIENT);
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
                let (rgb, ow, oh) =
                    downscale_bgra_region_to_rgb(pixels, w, h, 0, 0, w, h, 960);
                (tile_hashes(&rgb, ow, oh), ow as usize, oh as usize)
            };
            let (blank, ow, oh) = overview(&pixels);
            gate.sample(&pixels, w as u32, h as u32);
            gate.emitted(&mon, 7, "Canvas");
            let mut times = Vec::new();
            for step in 0..100 {
                let x = if step == 99 { w - 12 } else { step * 73 % (w - 12) };
                let y = if step == 99 { h - 12 } else { step * 151 % (h - 12) };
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
