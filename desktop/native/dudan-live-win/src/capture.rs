use std::collections::VecDeque;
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
use crate::input::{active_window_info, cursor_pos, list_windows};
use crate::protocol::{FramePayload, MonitorInfo, RingMeta};

const MAX_RING_BYTES: usize = 64 * 1024 * 1024; // 64 MB RAM cap for 5-min rolling ring
const MAX_RING_FRAMES: usize = 240;

pub fn enumerate_monitors() -> Vec<MonitorInfo> {
    unsafe extern "system" fn mon_proc(
        hmon: HMONITOR,
        _hdc: HDC,
        _rect: *mut RECT,
        lparam: LPARAM,
    ) -> BOOL {
        let out = &mut *(lparam.0 as *mut Vec<MonitorInfo>);
        let mut info = MONITORINFOEXW::default();
        info.monitorInfo.cbSize = std::mem::size_of::<MONITORINFOEXW>() as u32;
        if GetMonitorInfoW(hmon, &mut info.monitorInfo as *mut _ as *mut _).as_bool() {
            let r = info.monitorInfo.rcMonitor;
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
            out.push(MonitorInfo {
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
            });
        }
        BOOL(1)
    }

    let mut monitors = Vec::new();
    unsafe {
        let _ = EnumDisplayMonitors(
            None,
            None,
            Some(mon_proc),
            LPARAM(&mut monitors as *mut Vec<MonitorInfo> as isize),
        );
    }
    if monitors.is_empty() {
        monitors.push(MonitorInfo {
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
        });
    }
    monitors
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
                        // DXGI duplication returns unrotated surfaces. For any non-identity
                        // display rotation (90, 180, or 270 deg) or dimension mismatch, return
                        // None so capture falls back cleanly to upright GDI.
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

    /// Returns `Ok(true)` when a new frame was copied into `self.last_bgra`, `Ok(false)` when unchanged,
    /// and `Err(())` when DXGI duplication must be dropped (e.g. ACCESS_LOST).
    fn grab(&mut self, timeout_ms: u32) -> Result<bool, ()> {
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
                for y in 0..self.height as usize {
                    let src = std::slice::from_raw_parts(src_base.add(y * pitch), row_bytes);
                    let dst = &mut self.last_bgra[y * row_bytes..(y + 1) * row_bytes];
                    dst.copy_from_slice(src);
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

/// Fast GDI BitBlt capture for any monitor region (respects WDA_EXCLUDEFROMCAPTURE on Win10 2004+).
fn capture_gdi_monitor(mon: &MonitorInfo, out_bgra: &mut Vec<u8>) -> Result<(u32, u32), String> {
    let w = mon.width.max(1);
    let h = mon.height.max(1);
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
            mon.x,
            mon.y,
            SRCCOPY | CAPTUREBLT,
        )
        .is_ok();
        let total = (w as usize) * (h as usize) * 4;
        if blt_ok && !bits.is_null() {
            out_bgra.resize(total, 0);
            std::ptr::copy_nonoverlapping(bits as *const u8, out_bgra.as_mut_ptr(), total);
        }
        SelectObject(mem_dc, old);
        let _ = DeleteObject(hbm.into());
        let _ = DeleteDC(mem_dc);
        let _ = ReleaseDC(None, screen_dc);
        if !blt_ok {
            return Err("BitBlt failed".to_string());
        }
        Ok((w as u32, h as u32))
    }
}

/// Downscales BGRA top-down image to RGB (longest edge <= max_dim so portrait monitors also stay
/// compact and crisp) and computes a 64-bit dHash plus a 32x18 luma fingerprint.
fn downscale_bgra_to_rgb_and_fingerprints(
    bgra: &[u8],
    src_w: u32,
    src_h: u32,
    max_dim: u32,
) -> (Vec<u8>, u32, u32, u64, Vec<u8>) {
    let (target_w, target_h) = if max_dim > 0 && src_w.max(src_h) > max_dim {
        if src_w >= src_h {
            let tw = max_dim.max(1);
            let th = ((src_h as u64 * tw as u64 + (src_w as u64 / 2)) / src_w.max(1) as u64)
                .max(1) as u32;
            (tw, th)
        } else {
            let th = max_dim.max(1);
            let tw = ((src_w as u64 * th as u64 + (src_h as u64 / 2)) / src_h.max(1) as u64)
                .max(1) as u32;
            (tw, th)
        }
    } else {
        (src_w.max(1), src_h.max(1))
    };

    let mut rgb = vec![0u8; (target_w as usize) * (target_h as usize) * 3];
    let scale_x = src_w as f32 / target_w as f32;
    let scale_y = src_h as f32 / target_h as f32;

    if target_w == src_w && target_h == src_h {
        for i in 0..(src_w as usize * src_h as usize) {
            let si = i * 4;
            let di = i * 3;
            rgb[di] = bgra[si + 2];
            rgb[di + 1] = bgra[si + 1];
            rgb[di + 2] = bgra[si];
        }
    } else {
        // Fast 2x2 / area-averaged bilinear sample for crisp readable UI text.
        for y in 0..target_h {
            let sy0 = ((y as f32) * scale_y) as u32;
            let sy1 = (((y as f32 + 0.5) * scale_y) as u32).min(src_h - 1);
            let row0 = (sy0 as usize) * (src_w as usize) * 4;
            let row1 = (sy1 as usize) * (src_w as usize) * 4;
            let dst_row = (y as usize) * (target_w as usize) * 3;
            for x in 0..target_w {
                let sx0 = ((x as f32) * scale_x) as u32;
                let sx1 = (((x as f32 + 0.5) * scale_x) as u32).min(src_w - 1);
                let i00 = row0 + (sx0 as usize) * 4;
                let i01 = row0 + (sx1 as usize) * 4;
                let i10 = row1 + (sx0 as usize) * 4;
                let i11 = row1 + (sx1 as usize) * 4;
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
                let b = (bgra[i00] as u16
                    + bgra[i01] as u16
                    + bgra[i10] as u16
                    + bgra[i11] as u16)
                    >> 2;
                let di = dst_row + (x as usize) * 3;
                rgb[di] = r as u8;
                rgb[di + 1] = g as u8;
                rgb[di + 2] = b as u8;
            }
        }
    }

    // 9x8 dHash for compact identity string + 32x18 grid for fast delta scoring.
    let mut dhash_luma = [0u8; 72];
    for gy in 0..8usize {
        let py = ((gy * target_h as usize) / 8).min(target_h as usize - 1);
        for gx in 0..9usize {
            let px = ((gx * target_w as usize) / 9).min(target_w as usize - 1);
            let idx = (py * target_w as usize + px) * 3;
            dhash_luma[gy * 9 + gx] =
                ((rgb[idx] as u16 * 77 + rgb[idx + 1] as u16 * 150 + rgb[idx + 2] as u16 * 29) >> 8)
                    as u8;
        }
    }
    let mut hash: u64 = 0;
    let mut bit = 0u32;
    for gy in 0..8usize {
        for gx in 0..8usize {
            if dhash_luma[gy * 9 + gx] > dhash_luma[gy * 9 + gx + 1] {
                hash |= 1u64 << bit;
            }
            bit += 1;
        }
    }

    let mut thumb = Vec::with_capacity(32 * 18);
    for gy in 0..18usize {
        let py = ((gy * target_h as usize) / 18).min(target_h as usize - 1);
        for gx in 0..32usize {
            let px = ((gx * target_w as usize) / 32).min(target_w as usize - 1);
            let idx = (py * target_w as usize + px) * 3;
            let y_val = ((rgb[idx] as u16 * 77 + rgb[idx + 1] as u16 * 150 + rgb[idx + 2] as u16 * 29)
                >> 8) as u8;
            thumb.push(y_val);
        }
    }

    (rgb, target_w, target_h, hash, thumb)
}

fn encode_jpeg(rgb: &[u8], width: u32, height: u32, quality: u8) -> Result<Vec<u8>, String> {
    let mut out = Vec::with_capacity((width as usize * height as usize) / 6);
    let encoder = Encoder::new(&mut out, quality.clamp(35, 95));
    encoder
        .encode(rgb, width as u16, height as u16, ColorType::Rgb)
        .map_err(|e| format!("jpeg encode failed: {e}"))?;
    Ok(out)
}

fn thumb_changed(prev: &[u8], next: &[u8]) -> bool {
    if prev.len() != next.len() || prev.is_empty() {
        return true;
    }
    let mut changed_cells = 0usize;
    let mut total_diff = 0u64;
    for (&a, &b) in prev.iter().zip(next.iter()) {
        let d = a.abs_diff(b);
        total_diff += d as u64;
        if d >= 10 {
            changed_cells += 1;
        }
    }
    changed_cells >= 3 || (total_diff as f64 / prev.len() as f64) >= 1.5
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

struct RingEntry {
    payload: FramePayload,
    raw_bytes: usize,
}

pub struct CaptureService {
    frame_seq: AtomicU64,
    ring: Mutex<VecDeque<RingEntry>>,
    ring_bytes: Mutex<usize>,
    dxgi: Mutex<Option<DxgiMonitor>>,
    gdi_scratch: Mutex<Vec<u8>>,
    stream_running: Arc<AtomicBool>,
    stream_thread: Mutex<Option<thread::JoinHandle<()>>>,
}

impl CaptureService {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            frame_seq: AtomicU64::new(1),
            ring: Mutex::new(VecDeque::new()),
            ring_bytes: Mutex::new(0),
            dxgi: Mutex::new(None),
            gdi_scratch: Mutex::new(Vec::new()),
            stream_running: Arc::new(AtomicBool::new(false)),
            stream_thread: Mutex::new(None),
        })
    }

    fn push_ring(&self, payload: FramePayload, ring_seconds: u64) {
        let raw_bytes = payload.jpeg_b64.len();
        let cutoff = payload.ts_ms.saturating_sub(ring_seconds.max(30) * 1000);
        let mut ring = self.ring.lock().unwrap();
        let mut total = self.ring_bytes.lock().unwrap();
        ring.push_back(RingEntry { payload, raw_bytes });
        *total += raw_bytes;
        while ring.len() > MAX_RING_FRAMES
            || *total > MAX_RING_BYTES
            || ring.front().is_some_and(|e| e.payload.ts_ms < cutoff)
        {
            if let Some(old) = ring.pop_front() {
                *total = total.saturating_sub(old.raw_bytes);
            } else {
                break;
            }
        }
    }

    pub fn ring_list(&self, limit: Option<usize>) -> Vec<RingMeta> {
        let ring = self.ring.lock().unwrap();
        let take = limit.unwrap_or(ring.len());
        ring.iter()
            .rev()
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
        ring.iter()
            .rev()
            .find(|e| e.payload.frame_id == frame_id)
            .map(|e| e.payload.clone())
    }

    pub fn snapshot(
        &self,
        monitor_idx: Option<usize>,
        max_width: u32,
        quality: u8,
        include_windows: bool,
        push_to_ring: bool,
        ring_seconds: u64,
    ) -> Result<(FramePayload, Vec<u8>), String> {
        let started = Instant::now();
        let monitors = enumerate_monitors();
        let (cx, cy) = cursor_pos();
        let idx = monitor_idx
            .filter(|&i| i < monitors.len())
            .unwrap_or_else(|| monitor_for_point(&monitors, cx, cy));
        let mon = &monitors[idx];

        let mut backend = "dxgi";
        let (rgb, out_w, out_h, hash, thumb) = {
            let mut dxgi_guard = self.dxgi.lock().unwrap();
            let needs_open = match dxgi_guard.as_ref() {
                Some(d) => {
                    d.mon_x != mon.x
                        || d.mon_y != mon.y
                        || d.width != mon.width as u32
                        || d.height != mon.height as u32
                }
                None => true,
            };
            if needs_open {
                *dxgi_guard = DxgiMonitor::open(mon);
            }

            let dxgi_result = if let Some(d) = dxgi_guard.as_mut() {
                match d.grab(16) {
                    Ok(true) => Some(downscale_bgra_to_rgb_and_fingerprints(
                        &d.last_bgra,
                        d.width,
                        d.height,
                        max_width,
                    )),
                    Ok(false) if !d.last_bgra.is_empty() => {
                        // Nothing changed since last DXGI frame: reuse cached desktop pixels!
                        Some(downscale_bgra_to_rgb_and_fingerprints(
                            &d.last_bgra,
                            d.width,
                            d.height,
                            max_width,
                        ))
                    }
                    Ok(false) => None, // First frame hadn't changed yet; grab once with GDI
                    Err(()) => {
                        *dxgi_guard = None;
                        None
                    }
                }
            } else {
                None
            };

            if let Some(res) = dxgi_result {
                res
            } else {
                backend = "gdi";
                let mut scratch = self.gdi_scratch.lock().unwrap();
                let (w, h) = capture_gdi_monitor(mon, &mut scratch)?;
                downscale_bgra_to_rgb_and_fingerprints(&scratch, w, h, max_width)
            }
        };

        let jpeg = encode_jpeg(&rgb, out_w, out_h, quality)?;
        let (active_window, active_process) = active_window_info();
        let windows = if include_windows {
            Some(list_windows())
        } else {
            None
        };
        let payload = FramePayload {
            frame_id: self.frame_seq.fetch_add(1, Ordering::Relaxed),
            ts_ms: now_ms(),
            monitor_index: idx,
            origin_x: mon.x,
            origin_y: mon.y,
            screen_width: mon.width,
            screen_height: mon.height,
            image_width: out_w,
            image_height: out_h,
            active_window,
            active_process,
            cursor_x: cx,
            cursor_y: cy,
            hash: format!("{hash:016x}"),
            capture_ms: started.elapsed().as_millis() as u64,
            backend: backend.to_string(),
            jpeg_b64: BASE64.encode(&jpeg),
            windows,
            monitors: if include_windows {
                Some(monitors.clone())
            } else {
                None
            },
        };
        if push_to_ring {
            let mut ring_copy = payload.clone();
            ring_copy.windows = None;
            ring_copy.monitors = None;
            self.push_ring(ring_copy, ring_seconds);
        }
        Ok((payload, thumb))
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
                let mut last_thumb: Vec<u8> = Vec::new();
                let mut last_window = String::new();
                let mut last_monitor = usize::MAX;
                while running.load(Ordering::Acquire) {
                    let loop_start = Instant::now();
                    if let Ok((payload, thumb)) =
                        me.snapshot(None, max_width, quality, false, false, ring_seconds)
                    {
                        let changed = last_monitor != payload.monitor_index
                            || last_window != payload.active_window
                            || thumb_changed(&last_thumb, &thumb);
                        if changed {
                            last_monitor = payload.monitor_index;
                            last_window = payload.active_window.clone();
                            last_thumb = thumb;
                            me.push_ring(payload.clone(), ring_seconds);
                            emit(json!({
                                "event": "frame_changed",
                                "frame": payload,
                            }));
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

    pub fn stop_stream(&self) {
        self.stream_running.store(false, Ordering::Release);
        if let Some(handle) = self.stream_thread.lock().unwrap().take() {
            let _ = handle.join();
        }
    }
}

fn is_dxgi_surface_upright(
    out_rotation: DXGI_MODE_ROTATION,
    dupl_rotation: DXGI_MODE_ROTATION,
    mode_w: u32,
    mode_h: u32,
    mon_w: i32,
    mon_h: i32,
) -> bool {
    let upright_rot = |rot: DXGI_MODE_ROTATION| {
        rot == DXGI_MODE_ROTATION_IDENTITY || rot == DXGI_MODE_ROTATION_UNSPECIFIED
    };
    upright_rot(out_rotation)
        && upright_rot(dupl_rotation)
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
    fn dxgi_rejects_rotated_displays_including_180_degree_same_dimensions() {
        assert!(is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_IDENTITY,
            DXGI_MODE_ROTATION_IDENTITY,
            2560,
            1440,
            2560,
            1440
        ));
        assert!(is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_UNSPECIFIED,
            DXGI_MODE_ROTATION_IDENTITY,
            2560,
            1440,
            2560,
            1440
        ));
        // 180-degree rotated display keeps identical width/height but produces upside-down DXGI frames.
        assert!(!is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_ROTATE180,
            DXGI_MODE_ROTATION_IDENTITY,
            2560,
            1440,
            2560,
            1440
        ));
        assert!(!is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_IDENTITY,
            DXGI_MODE_ROTATION_ROTATE180,
            2560,
            1440,
            2560,
            1440
        ));
        // 90 and 270 degree rotations must also fall back to GDI.
        assert!(!is_dxgi_surface_upright(
            DXGI_MODE_ROTATION_ROTATE90,
            DXGI_MODE_ROTATION_ROTATE90,
            2560,
            1440,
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
        let (rgb, ow, oh, hash, thumb) = downscale_bgra_to_rgb_and_fingerprints(&bgra, w, h, 160);
        assert_eq!((ow, oh), (160, 90));
        assert_eq!(rgb.len(), (160 * 90 * 3) as usize);
        assert_eq!(thumb.len(), 32 * 18);
        assert!(!thumb_changed(&thumb, &thumb));
        let mut mutated = thumb.clone();
        for b in mutated.iter_mut().take(12) {
            *b = b.saturating_add(40);
        }
        assert!(thumb_changed(&thumb, &mutated));
        let jpg = encode_jpeg(&rgb, ow, oh, 80).unwrap();
        assert!(jpg.starts_with(&[0xFF, 0xD8]));
        assert_ne!(hash, 0);
    }

    #[test]
    fn portrait_and_mixed_dpi_monitor_rect_classification() {
        // Portrait monitor left of primary + primary + high-DPI right monitor.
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

        // Maximized window on primary Monitor 0 has Windows -8px invisible shadow border:
        // top-left (-8,-8) sits in Monitor 1, yet largest-area overlap MUST assign it to Monitor 0!
        assert_eq!(monitor_for_rect(&monitors, -8, -8, 2576, 1408), 0);
        // Window on left portrait Monitor 1 (negative X).
        assert_eq!(monitor_for_rect(&monitors, -1440, 200, 1440, 1200), 1);
        // Window on right 200%-DPI Monitor 2.
        assert_eq!(monitor_for_rect(&monitors, 2600, 100, 1600, 900), 2);

        // Portrait monitor downscale must bound longest edge (height) to 1280 -> 720x1280.
        let bgra = vec![128u8; 1440 * 2560 * 4];
        let (_, tw, th, _, _) = downscale_bgra_to_rgb_and_fingerprints(&bgra, 1440, 2560, 1280);
        assert_eq!((tw, th), (720, 1280));
    }
}
