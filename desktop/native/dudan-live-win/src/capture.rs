use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::privacy::{self, Apartment, Foreground, PointerControl, BLOCKED};
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use jpeg_encoder::{ColorType, Encoder};
use serde_json::json;
use windows::core::BOOL;
use windows::Win32::Foundation::{HWND, LPARAM, RECT};
use windows::Win32::Graphics::Gdi::{
    CreateCompatibleDC, CreateDIBSection, DeleteDC, DeleteObject, EnumDisplayMonitors, GdiFlush,
    GetMonitorInfoW, SelectObject, BITMAPINFO, BITMAPINFOHEADER, BI_RGB, DIB_RGB_COLORS, HDC,
    HMONITOR, MONITORINFOEXW,
};
use windows::Win32::Storage::Xps::{PrintWindow, PRINT_WINDOW_FLAGS};
use windows::Win32::UI::HiDpi::{GetDpiForMonitor, MDT_EFFECTIVE_DPI};

use crate::hooks::EventEmitter;
use crate::input::checked_cursor;
use crate::protocol::{FramePayload, MonitorInfo, RingMeta};

const MAX_RING_BYTES: usize = 64 * 1024 * 1024; // 64 MB RAM cap for 5-min rolling ring
const MAX_RING_FRAMES: usize = 240;

pub fn enumerate_monitors() -> Vec<MonitorInfo> {
    checked_monitors().unwrap_or_default()
}

pub fn checked_monitors() -> Result<Vec<MonitorInfo>, String> {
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
            if GetDpiForMonitor(hmon, MDT_EFFECTIVE_DPI, &mut dpi_x, &mut dpi_y).is_err()
                || dpi_x == 0
                || dpi_y == 0
                || name.is_empty()
                || r.right <= r.left
                || r.bottom <= r.top
            {
                out.clear();
                return BOOL(0);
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
        } else {
            out.clear();
            return BOOL(0);
        }
        BOOL(1)
    }

    let mut monitors = Vec::new();
    unsafe {
        if !EnumDisplayMonitors(
            None,
            None,
            Some(mon_proc),
            LPARAM(&mut monitors as *mut Vec<MonitorInfo> as isize),
        )
        .as_bool()
            || monitors.is_empty()
        {
            return Err(BLOCKED.into());
        }
    }
    Ok(monitors)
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

/// Print only the foreground HWND into a fresh memory surface. Never read a
/// desktop DC, fall back to desktop duplication or reuse an earlier frame.
fn render(fg: &Foreground) -> Result<Vec<u8>, String> {
    let (w, h) = (fg.w, fg.h);
    unsafe {
        let mem_dc = CreateCompatibleDC(None);
        if mem_dc.0.is_null() {
            return Err(BLOCKED.into());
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
            .map_err(|_| {
                let _ = DeleteDC(mem_dc);
                BLOCKED
            })?;
        let old = SelectObject(mem_dc, hbm.into());
        let total = w as usize * h as usize * 4;
        let mut pixels = Vec::new();
        if !old.0.is_null() && !bits.is_null() {
            std::ptr::write_bytes(bits.cast::<u8>(), 0, total);
            // PW_CLIENTONLY | PW_RENDERFULLCONTENT. A failed or blank render is never shared.
            if PrintWindow(HWND(fg.hwnd as _), mem_dc, PRINT_WINDOW_FLAGS(3)).as_bool()
                && GdiFlush().as_bool()
            {
                pixels = std::slice::from_raw_parts(bits.cast::<u8>(), total).to_vec();
            }
            SelectObject(mem_dc, old);
        }
        let _ = DeleteObject(hbm.into());
        let _ = DeleteDC(mem_dc);
        if pixels.is_empty() {
            return Err(BLOCKED.into());
        }
        Ok(pixels)
    }
}

fn on_black_monitor(fg: &Foreground, pixels: &[u8]) -> Result<Vec<u8>, String> {
    let m = &fg.monitors[fg.index];
    let size = i64::from(m.width) * i64::from(m.height);
    if !(1..=32_000_000).contains(&size) {
        return Err(BLOCKED.into());
    }
    let mut surface = vec![0; size as usize * 4];
    let left = fg.x.max(m.x);
    let right = (fg.x + fg.w).min(m.x + m.width);
    if right <= left {
        return Err(BLOCKED.into());
    }
    let bytes = (right - left) as usize * 4;
    for y in fg.y.max(m.y)..(fg.y + fg.h).min(m.y + m.height) {
        let src = ((y - fg.y) * fg.w + (left - fg.x)) as usize * 4;
        let dst = ((y - m.y) * m.width + (left - m.x)) as usize * 4;
        surface[dst..dst + bytes].copy_from_slice(&pixels[src..src + bytes]);
    }
    Ok(surface)
}

pub struct Ticket {
    pub id: u64,
    pub gen: u64,
    pub fg: Foreground,
    pub started: Instant,
    hash: String,
}

impl Ticket {
    pub fn fresh(&self) -> bool {
        self.started.elapsed() <= Duration::from_secs(5)
    }
    pub fn validate(&self, id: Option<u64>, gen: Option<u64>) -> Result<(), String> {
        if id != Some(self.id) || gen != Some(self.gen) || !self.fresh() {
            return Err("stale frame".into());
        }
        Ok(())
    }
    fn check_foreground(&self) -> Result<(), String> {
        if !self.fresh() || Foreground::read(Some(self.fg.index), true)? != self.fg {
            return Err("foreground changed".into());
        }
        Ok(())
    }

    pub fn recheck(&self, destination: Option<(i32, i32)>) -> Result<Option<PointerProof>, String> {
        self.check_foreground()?;
        let pointer = if let Some(to) = destination {
            let from = checked_cursor()?;
            Some((
                to,
                PointerControl::read(&self.fg, to),
                (from != to)
                    .then(|| PointerControl::read(&self.fg, from))
                    .flatten()
                    .map(|c| (from, c)),
            ))
        } else {
            None
        };
        // Always bind the pre-motion render to the original approved digest.
        let pixels = render(&self.fg)?;
        if privacy::fingerprint(&self.fg, &pixels).map_err(|_| BLOCKED)? != self.hash {
            return Err("foreground changed".into());
        }
        Ok(pointer.map(|(point, target, origin)| PointerProof {
            point,
            target,
            origin,
            pixels,
        }))
    }
}

// Scoped to one command. Never update this baseline after a hover or a first click.
pub struct PointerProof {
    point: (i32, i32),
    target: Option<PointerControl>,
    origin: Option<((i32, i32), PointerControl)>,
    pixels: Vec<u8>,
}

impl PointerProof {
    pub fn check(&self, ticket: &Ticket, point: (i32, i32)) -> Result<(), String> {
        let fg = &ticket.fg;
        if self.point != point || checked_cursor()? != point {
            return Err("pointer changed".into());
        }
        ticket.check_foreground()?;
        let pixels = render(fg)?;
        if pixels != self.pixels {
            let origin = self.origin.as_ref().and_then(|(p, old)| {
                (PointerControl::read(fg, *p).as_ref() == Some(old)).then_some(old)
            });
            if !self.repaint_allowed(fg, &pixels, origin) {
                return Err("foreground changed".into());
            }
            if !privacy::inspect_pixels(&pixels, fg.w, fg.h).unwrap_or(false) {
                return Err(BLOCKED.into());
            }
            // OCR can take time. Do not send to a different render on its return.
            ticket.check_foreground()?;
            if render(fg)? != pixels {
                return Err("foreground changed".into());
            }
        }
        if !self.matches_target(point, PointerControl::read(fg, point).as_ref()) {
            return Err("pointer control changed".into());
        }
        Ok(())
    }

    fn matches_target(&self, point: (i32, i32), current: Option<&PointerControl>) -> bool {
        point == self.point && self.target.as_ref() == current
    }

    fn repaint_allowed(
        &self,
        fg: &Foreground,
        pixels: &[u8],
        origin: Option<&PointerControl>,
    ) -> bool {
        let Some(target) = self.target.as_ref() else {
            return false;
        };
        if pixels.len() != self.pixels.len() || pixels.len() != fg.w as usize * fg.h as usize * 4 {
            return false;
        }
        let controls = [Some(target), origin].map(|c| c.filter(|item| item.permits_repaint()));
        let stride = fg.w as usize * 4;
        for (row, (before, after)) in self
            .pixels
            .chunks_exact(stride)
            .zip(pixels.chunks_exact(stride))
            .enumerate()
        {
            if before == after {
                continue;
            }
            let y = fg.y + row as i32;
            for (col, (a, b)) in before
                .chunks_exact(4)
                .zip(after.chunks_exact(4))
                .enumerate()
            {
                if a == b {
                    continue;
                }
                let x = fg.x + col as i32;
                let Some(control) = controls.iter().flatten().find(|c| c.contains(x, y)) else {
                    return false;
                };
                // Recoloring may change contrast or invert text. Reject adding or
                // erasing a sharp edge within the control, even under a reused UIA ID.
                let offset = row * stride + col * 4;
                for (dx, dy) in [(-1, 0), (1, 0), (0, -1), (0, 1)] {
                    let nx = x.saturating_add(dx);
                    let ny = y.saturating_add(dy);
                    if !control.contains(nx, ny)
                        || nx < fg.x
                        || ny < fg.y
                        || nx >= fg.x + fg.w
                        || ny >= fg.y + fg.h
                    {
                        continue;
                    }
                    let n = (ny - fg.y) as usize * stride + (nx - fg.x) as usize * 4;
                    let contrast = |image: &[u8]| {
                        (0..3)
                            .map(|i| image[offset + i].abs_diff(image[n + i]))
                            .max()
                            .unwrap()
                    };
                    let (old, new) = (contrast(&self.pixels), contrast(pixels));
                    if old.min(new) <= 8 && old.max(new) >= 32 {
                        return false;
                    }
                }
            }
        }
        true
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
            let th = ((src_h as u64 * tw as u64 + (src_w as u64 / 2)) / src_w.max(1) as u64).max(1)
                as u32;
            (tw, th)
        } else {
            let th = max_dim.max(1);
            let tw = ((src_w as u64 * th as u64 + (src_h as u64 / 2)) / src_h.max(1) as u64).max(1)
                as u32;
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
                let b = (bgra[i00] as u16 + bgra[i01] as u16 + bgra[i10] as u16 + bgra[i11] as u16)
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
            dhash_luma[gy * 9 + gx] = ((rgb[idx] as u16 * 77
                + rgb[idx + 1] as u16 * 150
                + rgb[idx + 2] as u16 * 29)
                >> 8) as u8;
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
            let y_val = ((rgb[idx] as u16 * 77
                + rgb[idx + 1] as u16 * 150
                + rgb[idx + 2] as u16 * 29)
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
    expires: Instant,
}

pub struct CaptureService {
    frame_seq: AtomicU64,
    ring: Mutex<VecDeque<RingEntry>>,
    ring_bytes: Mutex<usize>,
    stream: Mutex<Option<Arc<()>>>,
}

impl CaptureService {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            frame_seq: AtomicU64::new(1),
            ring: Mutex::new(VecDeque::new()),
            ring_bytes: Mutex::new(0),
            stream: Mutex::new(None),
        })
    }

    fn push_ring(&self, payload: FramePayload, ring_seconds: u64) {
        let raw_bytes = payload.jpeg_b64.len();
        let cutoff = payload
            .ts_ms
            .saturating_sub(ring_seconds.clamp(1, 300) * 1000);
        let mut ring = self.ring.lock().unwrap();
        let mut total = self.ring_bytes.lock().unwrap();
        let expires = Instant::now() + Duration::from_secs(ring_seconds.clamp(1, 300));
        ring.push_back(RingEntry {
            payload,
            raw_bytes,
            expires,
        });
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
            .filter(|e| e.expires > Instant::now())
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
            .find(|e| e.payload.frame_id == frame_id && e.expires > Instant::now())
            .map(|e| e.payload.clone())
    }

    pub fn snapshot(
        &self,
        monitor_idx: Option<usize>,
        max_width: u32,
        quality: u8,
        include_windows: bool,
        gen: Option<u64>,
    ) -> Result<(FramePayload, Vec<u8>, Ticket), String> {
        let started = Instant::now();
        let ts_ms = now_ms();
        let _apartment = Apartment::enter()?;
        let fg = Foreground::read(monitor_idx, true)?;
        let mon = &fg.monitors[fg.index];
        let (cx, cy) = checked_cursor()?;
        let pixels = render(&fg)?;
        if !privacy::inspect_pixels(&pixels, fg.w, fg.h).unwrap_or(false) {
            return Err(BLOCKED.into());
        }
        let hash = privacy::fingerprint(&fg, &pixels).map_err(|_| BLOCKED)?;
        let surface = on_black_monitor(&fg, &pixels)?;
        let (rgb, out_w, out_h, _, thumb) = downscale_bgra_to_rgb_and_fingerprints(
            &surface,
            mon.width as u32,
            mon.height as u32,
            max_width.clamp(1, 4096),
        );
        let jpeg = encode_jpeg(&rgb, out_w, out_h, quality)?;
        let payload = FramePayload {
            foreground_hwnd: fg.hwnd,
            frame_id: self.frame_seq.fetch_add(1, Ordering::Relaxed),
            ts_ms,
            monitor_index: fg.index,
            origin_x: mon.x,
            origin_y: mon.y,
            screen_width: mon.width,
            screen_height: mon.height,
            image_width: out_w,
            image_height: out_h,
            active_window: String::new(),
            active_process: String::new(),
            cursor_x: cx,
            cursor_y: cy,
            hash: hash.clone(),
            capture_ms: started.elapsed().as_millis() as u64,
            backend: "foreground".into(),
            jpeg_b64: BASE64.encode(&jpeg),
            windows: None,
            monitors: include_windows.then(|| fg.monitors.clone()),
        };
        if Foreground::read(monitor_idx, true)? != fg || started.elapsed() > Duration::from_secs(5)
        {
            return Err(BLOCKED.into());
        }
        let ticket = Ticket {
            id: payload.frame_id,
            gen: gen.unwrap_or_default(),
            fg,
            started,
            hash,
        };
        Ok((payload, thumb, ticket))
    }

    pub fn start_stream(
        self: &Arc<Self>,
        max_width: u32,
        quality: u8,
        interval_ms: u64,
        ring_seconds: u64,
        emit: EventEmitter,
    ) {
        let token = Arc::new(());
        {
            let mut active = self.stream.lock().unwrap();
            *active = Some(Arc::clone(&token));
            self.clear_ring();
        }
        let me = Arc::clone(self);
        let step = Duration::from_millis(interval_ms.clamp(80, 2000));

        thread::Builder::new()
            .name("dudan-live-stream".to_string())
            .spawn(move || {
                let mut last_thumb: Vec<u8> = Vec::new();
                let mut last_window = 0;
                let mut last_monitor = usize::MAX;
                let current = |active: &Option<Arc<()>>| {
                    active.as_ref().is_some_and(|s| Arc::ptr_eq(s, &token))
                };
                while current(&me.stream.lock().unwrap()) {
                    let loop_start = Instant::now();
                    if let Ok((payload, thumb, _)) =
                        me.snapshot(None, max_width, quality, false, None)
                    {
                        let changed = last_monitor != payload.monitor_index
                            || last_window != payload.foreground_hwnd
                            || thumb_changed(&last_thumb, &thumb);
                        let active = me.stream.lock().unwrap();
                        if !current(&active) {
                            break;
                        }
                        if changed {
                            last_monitor = payload.monitor_index;
                            last_window = payload.foreground_hwnd;
                            last_thumb = thumb;
                            me.push_ring(payload.clone(), ring_seconds);
                            emit(json!({
                                "event": "frame_changed",
                                "frame": payload,
                            }));
                        }
                    } else {
                        let mut active = me.stream.lock().unwrap();
                        if current(&active) {
                            *active = None;
                            me.clear_ring();
                            emit(
                                json!({"event":"user_takeover","reason":BLOCKED,"ts_ms":now_ms()}),
                            );
                        }
                        break;
                    }
                    let elapsed = loop_start.elapsed();
                    if elapsed < step {
                        thread::sleep(step - elapsed);
                    }
                }
            })
            .expect("spawn stream thread");
    }

    fn clear_ring(&self) {
        let mut ring = self.ring.lock().unwrap();
        ring.clear();
        *self.ring_bytes.lock().unwrap() = 0;
    }

    pub fn stop_stream(&self) -> bool {
        // Never join an unresponsive window on the cancellation reader. A
        // detached capture can neither publish nor populate a later session.
        let mut active = self.stream.lock().unwrap();
        let was_running = active.take().is_some();
        self.clear_ring();
        was_running
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn synthetic_window() -> Foreground {
        Foreground {
            hwnd: 10,
            pid: 33,
            focus: 25,
            runtime: vec![1, 2],
            title: "test".into(),
            process: "editor.exe".into(),
            x: -3,
            y: 1,
            w: 5,
            h: 2,
            index: 0,
            monitors: vec![MonitorInfo {
                index: 0,
                primary: false,
                x: -4,
                y: 0,
                width: 4,
                height: 4,
                name: "left".into(),
                dpi_x: 120,
                dpi_y: 120,
                scale_percent: 125,
            }],
        }
    }

    fn pointer_proof() -> PointerProof {
        PointerProof {
            point: (-2, 1),
            target: Some(PointerControl {
                runtime: vec![4, 5],
                kind: windows::Win32::UI::Accessibility::UIA_ListItemControlTypeId.0,
                name: "Report".into(),
                automation_id: "row-1".into(),
                bounds: RECT {
                    left: -3,
                    top: 1,
                    right: 0,
                    bottom: 3,
                },
            }),
            origin: None,
            pixels: vec![240; 5 * 2 * 4],
        }
    }

    #[test]
    fn hover_and_selection_recolor_the_same_item_without_rebasing() {
        let fg = synthetic_window();
        let mut proof = pointer_proof();
        proof.pixels[4..8].fill(10); // label
        for (background, label) in [(220, 10), (50, 255)] {
            let mut next = proof.pixels.clone();
            next[..12].fill(background);
            next[20..32].fill(background);
            next[4..8].fill(label);
            assert!(proof.repaint_allowed(&fg, &next, None));
            next[16] ^= 1;
            assert!(!proof.repaint_allowed(&fg, &next, None));
        }
    }

    #[test]
    fn hover_exit_needs_a_verified_origin_and_target() {
        let mut fg = synthetic_window();
        fg.monitors[0].width = 6;
        let mut proof = pointer_proof();
        let mut origin = proof.target.clone().unwrap();
        origin.bounds.left = 0;
        origin.bounds.right = 2;
        origin.runtime.push(2);
        let mut next = proof.pixels.clone();
        next[12..20].fill(225);
        assert!(!proof.repaint_allowed(&fg, &next, None));
        assert!(proof.repaint_allowed(&fg, &next, Some(&origin)));
        proof.target = None;
        assert!(!proof.repaint_allowed(&fg, &next, Some(&origin)));
    }

    #[test]
    fn changed_control_or_new_glyph_at_target_blocks_dispatch() {
        let fg = synthetic_window();
        let mut proof = pointer_proof();
        let original = proof.target.clone().unwrap();
        assert!(proof.matches_target(proof.point, Some(&original)));
        assert!(!proof.matches_target((-1, 1), Some(&original)));
        assert!(!proof.matches_target(proof.point, None));
        for change in 0..5 {
            let mut replaced = original.clone();
            match change {
                0 => replaced.runtime.push(42),
                1 => replaced.name = "Delete".into(),
                2 => replaced.bounds.left -= 1,
                3 => replaced.kind += 1,
                _ => replaced.automation_id.clear(),
            }
            assert!(!proof.matches_target(proof.point, Some(&replaced)));
        }
        let mut next = proof.pixels.clone();
        next[4..8].fill(0);
        assert!(!proof.repaint_allowed(&fg, &next, None));
        next[4..8].fill(230);
        proof.target.as_mut().unwrap().bounds.right = 2000;
        assert!(!proof.repaint_allowed(&fg, &next, None));
        proof.target.as_mut().unwrap().bounds = original.bounds;
        proof.target.as_mut().unwrap().name.clear();
        assert!(!proof.repaint_allowed(&fg, &next, None));
    }

    #[test]
    fn only_intersection_of_foreground_and_selected_monitor_is_visible() {
        let fg = synthetic_window();
        let pixels = vec![255; 5 * 2 * 4];
        let surface = on_black_monitor(&fg, &pixels).unwrap();
        for row in 0..4 {
            for column in 0..4 {
                let offset = (row * 4 + column) * 4;
                let visible = (1..=2).contains(&row) && column > 0;
                assert_eq!(surface[offset], if visible { 255 } else { 0 });
                assert_eq!(fg.contains(column as i32 - 4, row as i32), visible);
            }
        }
        assert!(!fg.contains(0, 1));
    }

    #[test]
    fn mismatched_instruction_monitor_and_expired_frame_fail_closed() {
        let mut t = Ticket {
            id: 5,
            gen: 7,
            fg: synthetic_window(),
            started: Instant::now(),
            hash: String::new(),
        };
        assert!(t.validate(Some(5), Some(7)).is_ok());
        assert!(t.validate(None, Some(7)).is_err());
        assert!(t.validate(Some(6), Some(7)).is_err());
        assert!(t.validate(Some(5), Some(8)).is_err());
        let mut changed = t.fg.clone();
        changed.monitors[0].dpi_x = 144;
        assert!(changed != t.fg);
        changed.monitors.clear();
        assert!(changed != t.fg);
        t.started -= Duration::from_secs(6);
        assert!(t.validate(Some(5), Some(7)).is_err());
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
