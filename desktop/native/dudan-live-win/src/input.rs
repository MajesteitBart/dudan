use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::Mutex;
use std::thread;
use std::time::{Duration, Instant};

use windows::core::{BOOL, PWSTR};
use windows::Win32::Foundation::{HWND, LPARAM, POINT, RECT};
use windows::Win32::System::Threading::{
    OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_FORMAT, PROCESS_QUERY_LIMITED_INFORMATION,
};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    GetAsyncKeyState, SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT,
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, MOUSEEVENTF_ABSOLUTE,
    MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN,
    MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP,
    MOUSEEVENTF_VIRTUALDESK, MOUSEEVENTF_WHEEL, MOUSEINPUT, VIRTUAL_KEY,
};
use windows::Win32::UI::WindowsAndMessaging::{
    EnumWindows, GetCursorPos, GetForegroundWindow, GetSystemMetrics, GetWindowRect,
    GetWindowTextLengthW, GetWindowTextW, GetWindowThreadProcessId, IsIconic, IsWindowVisible,
    SetForegroundWindow, SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN, SM_XVIRTUALSCREEN,
    SM_YVIRTUALSCREEN,
};

use crate::capture::{enumerate_monitors, monitor_for_rect, PointerProof, Ticket};
use crate::privacy::{self, Foreground};
use crate::protocol::{MonitorInfo, WindowInfo};

/// Magic `dwExtraInfo` tag stamped on every event Dudan injects so our low-level hooks
/// ignore Dudan's own input and only trip on real physical user mouse/keyboard input.
pub const DUDAN_EXTRA_INFO: usize = 0x4455_4441; // "DUDA"

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CursorSpeed {
    Slow,
    Normal,
    Fast,
    Instant,
}

impl CursorSpeed {
    pub fn parse(raw: Option<&str>) -> Self {
        match raw.unwrap_or("fast").trim().to_ascii_lowercase().as_str() {
            "slow" => Self::Slow,
            "normal" => Self::Normal,
            "instant" => Self::Instant,
            _ => Self::Fast,
        }
    }

    fn steps_and_delay(self, dist: f64) -> (u32, u64) {
        match self {
            Self::Instant => (1, 0),
            Self::Fast => {
                if dist < 24.0 {
                    (1, 0)
                } else {
                    (((dist / 65.0).clamp(4.0, 14.0)) as u32, 4)
                }
            }
            Self::Normal => {
                if dist < 16.0 {
                    (1, 0)
                } else {
                    (((dist / 35.0).clamp(8.0, 24.0)) as u32, 6)
                }
            }
            Self::Slow => {
                if dist < 12.0 {
                    (1, 0)
                } else {
                    (((dist / 20.0).clamp(14.0, 38.0)) as u32, 8)
                }
            }
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct TrailPoint {
    pub x: f32,
    pub y: f32,
    pub at: Instant,
}

#[derive(Debug, Clone, Copy)]
pub struct RippleEvent {
    pub x: i32,
    pub y: i32,
    pub button: ClickButton,
    pub at: Instant,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ClickButton {
    Left,
    Right,
    Middle,
}

impl ClickButton {
    pub fn parse(raw: Option<&str>) -> Self {
        match raw.unwrap_or("left").trim().to_ascii_lowercase().as_str() {
            "right" | "secondary" => Self::Right,
            "middle" => Self::Middle,
            _ => Self::Left,
        }
    }
}

#[derive(Debug, Clone)]
pub struct TypingProgress {
    pub text: String,
    pub typing: bool,
    pub updated_at: Instant,
}

#[derive(Default)]
struct MotionQueue {
    trail: VecDeque<TrailPoint>,
    ripples: Vec<RippleEvent>,
    typing: Option<TypingProgress>,
}

pub struct InputGuard {
    pub aborted: AtomicBool,
    pub acting: AtomicBool,
    pub min_gen: AtomicU64,
    pub hooks_ready: AtomicBool,
    dispatch: Mutex<()>,
    injecting: AtomicU64,
    target: AtomicU64,
    revoked: AtomicU64,
    stop_btn_x: AtomicI32,
    stop_btn_y: AtomicI32,
    stop_btn_r: AtomicI32,
    motion: Mutex<MotionQueue>,
}

impl InputGuard {
    pub fn new() -> Self {
        Self {
            aborted: AtomicBool::new(false),
            acting: AtomicBool::new(false),
            min_gen: AtomicU64::new(0),
            hooks_ready: AtomicBool::new(false),
            dispatch: Mutex::new(()),
            injecting: AtomicU64::new(0),
            target: AtomicU64::new(0),
            revoked: AtomicU64::new(0),
            stop_btn_x: AtomicI32::new(0),
            stop_btn_y: AtomicI32::new(0),
            stop_btn_r: AtomicI32::new(0),
            motion: Mutex::new(MotionQueue::default()),
        }
    }

    pub fn current_gen(&self) -> u64 {
        self.min_gen.load(Ordering::Acquire)
    }

    pub fn cancel_for_generation(&self, gen: Option<u64>) -> u64 {
        let _lock = self.dispatch.lock().unwrap();
        if let Some(g) = gen {
            if g < self.min_gen.fetch_max(g, Ordering::AcqRel) {
                return self.current_gen();
            }
        }
        self.abort();
        self.clear_typing_progress();
        self.current_gen()
    }

    pub fn begin_acting_for_generation(
        &self,
        acting: bool,
        gen: Option<u64>,
    ) -> Result<bool, String> {
        let _lock = self.dispatch.lock().unwrap();
        if !acting {
            if gen.is_some_and(|g| g < self.current_gen()) {
                return Ok(false);
            }
            self.min_gen
                .fetch_max(gen.unwrap_or_default(), Ordering::AcqRel);
            self.abort();
            self.clear_typing_progress();
            return Ok(true);
        }
        let g = gen.ok_or("missing instruction")?;
        if g <= self.current_gen() || !self.hooks_ready.load(Ordering::Acquire) {
            return Err("unavailable or stale instruction".into());
        }
        let epoch = self.revoked.load(Ordering::Acquire);
        self.min_gen.store(g, Ordering::Release);
        self.aborted.store(false, Ordering::Release);
        self.acting.store(true, Ordering::Release);
        if epoch != self.revoked.load(Ordering::Acquire) {
            self.abort();
            return Err("takeover".into());
        }
        self.check_action_allowed(gen)?;
        Ok(true)
    }

    pub fn check_action_allowed(&self, gen: Option<u64>) -> Result<(), String> {
        if gen != Some(self.current_gen())
            || !self.hooks_ready.load(Ordering::Acquire)
            || !self.acting.load(Ordering::Acquire)
            || self.is_aborted()
        {
            return Err("instruction no longer owns input".into());
        }
        Ok(())
    }

    fn with_ownership<T>(
        &self,
        gen: u64,
        dispatch: impl FnOnce() -> Result<T, String>,
    ) -> Result<T, String> {
        let _lock = self.dispatch.lock().unwrap();
        self.check_action_allowed(Some(gen))?;
        dispatch()
    }

    // Hook callbacks must never wait for the worker inside SendInput.
    pub fn injection_live(&self, hwnd: u64) -> bool {
        self.target.load(Ordering::Acquire) == hwnd
            && hwnd != 0
            && self
                .check_action_allowed(Some(self.injecting.load(Ordering::Acquire)))
                .is_ok()
    }

    pub fn set_stop_button(&self, x: i32, y: i32, r: i32) {
        self.stop_btn_x.store(x, Ordering::Release);
        self.stop_btn_y.store(y, Ordering::Release);
        self.stop_btn_r.store(r.max(0), Ordering::Release);
    }

    pub fn clear_stop_button(&self) {
        self.stop_btn_r.store(0, Ordering::Release);
    }

    pub fn hit_stop_button(&self, x: i32, y: i32) -> bool {
        let r = self.stop_btn_r.load(Ordering::Acquire);
        if r <= 0 {
            return false;
        }
        let cx = self.stop_btn_x.load(Ordering::Acquire);
        let cy = self.stop_btn_y.load(Ordering::Acquire);
        let dx = (x - cx) as i64;
        let dy = (y - cy) as i64;
        let hit_r = (r + 5) as i64;
        dx * dx + dy * dy <= hit_r * hit_r
    }

    pub fn set_typing_progress(&self, text: String, typing: bool) {
        if let Ok(mut q) = self.motion.lock() {
            q.typing = Some(TypingProgress {
                text,
                typing,
                updated_at: Instant::now(),
            });
        }
    }

    pub fn clear_typing_progress(&self) {
        if let Ok(mut q) = self.motion.lock() {
            q.typing = None;
        }
    }

    pub fn typing_snapshot(&self) -> Option<TypingProgress> {
        self.motion.lock().ok().and_then(|q| q.typing.clone())
    }

    pub fn record_trail(&self, x: i32, y: i32) {
        if let Ok(mut q) = self.motion.lock() {
            q.trail.push_back(TrailPoint {
                x: x as f32,
                y: y as f32,
                at: Instant::now(),
            });
            while q.trail.len() > 48 {
                q.trail.pop_front();
            }
        }
    }

    pub fn record_ripple(&self, x: i32, y: i32, button: Option<&str>) {
        if let Ok(mut q) = self.motion.lock() {
            q.ripples.push(RippleEvent {
                x,
                y,
                button: ClickButton::parse(button),
                at: Instant::now(),
            });
            if q.ripples.len() > 16 {
                let extra = q.ripples.len() - 16;
                q.ripples.drain(0..extra);
            }
        }
    }

    pub fn drain_motion(
        &self,
        out_trail: &mut Vec<TrailPoint>,
        out_ripples: &mut Vec<RippleEvent>,
    ) {
        if let Ok(mut q) = self.motion.lock() {
            out_trail.extend(q.trail.drain(..));
            out_ripples.append(&mut q.ripples);
        }
    }

    pub fn abort(&self) {
        self.revoked.fetch_add(1, Ordering::AcqRel);
        self.aborted.store(true, Ordering::Release);
        self.acting.store(false, Ordering::Release);
    }

    pub fn is_aborted(&self) -> bool {
        self.aborted.load(Ordering::Acquire)
    }
}

pub fn cursor_pos() -> (i32, i32) {
    checked_cursor().unwrap_or_default()
}

pub fn checked_cursor() -> Result<(i32, i32), String> {
    let mut pt = POINT::default();
    unsafe { GetCursorPos(&mut pt) }.map_err(|_| "cursor unavailable")?;
    Ok((pt.x, pt.y))
}

pub fn virtual_desktop_bounds() -> (i32, i32, i32, i32) {
    unsafe {
        let vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
        let vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
        let vw = GetSystemMetrics(SM_CXVIRTUALSCREEN).max(1);
        let vh = GetSystemMetrics(SM_CYVIRTUALSCREEN).max(1);
        (vx, vy, vw, vh)
    }
}

/// Exact Win32 `MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK` pixel-center mapping across
/// multi-monitor virtual desktops (including negative origins and mixed DPI physical rects).
pub fn to_abs_virtual_in_bounds(x: i32, y: i32, vx: i32, vy: i32, vw: i32, vh: i32) -> (i32, i32) {
    let vw64 = vw.max(1) as i64;
    let vh64 = vh.max(1) as i64;
    let lx = (x - vx).clamp(0, vw.max(1) - 1) as i64;
    let ly = (y - vy).clamp(0, vh.max(1) - 1) as i64;
    let ax = ((lx * 65536 + 32768) / vw64).clamp(0, 65535) as i32;
    let ay = ((ly * 65536 + 32768) / vh64).clamp(0, 65535) as i32;
    (ax, ay)
}

fn to_abs_virtual(x: i32, y: i32) -> (i32, i32) {
    let (vx, vy, vw, vh) = virtual_desktop_bounds();
    to_abs_virtual_in_bounds(x, y, vx, vy, vw, vh)
}

pub struct Action<'a> {
    pub guard: &'a InputGuard,
    pub ticket: &'a Ticket,
    pub pointer: Option<PointerProof>,
}
impl std::ops::Deref for Action<'_> {
    type Target = InputGuard;
    fn deref(&self) -> &InputGuard {
        self.guard
    }
}

impl Action<'_> {
    fn check(&self, point: Option<(i32, i32)>, at_cursor: bool) -> Result<(), String> {
        self.check_action_allowed(Some(self.ticket.gen))?;
        let fg = &self.ticket.fg;
        if !self.ticket.fresh() || Foreground::read(Some(fg.index), false)? != *fg {
            return Err("foreground changed".into());
        }
        if let Some((x, y)) = point {
            if !fg.hit(x, y) || (at_cursor && checked_cursor()? != (x, y)) {
                return Err("target obscured or outside foreground".into());
            }
        }
        Ok(())
    }

    fn commit<T>(&self, f: impl FnOnce() -> Result<T, String>) -> Result<T, String> {
        self.with_ownership(self.ticket.gen, || {
            if !self.ticket.fresh()
                || unsafe { GetForegroundWindow().0 as u64 } != self.ticket.fg.hwnd
            {
                return Err("stale frame".into());
            }
            // A modifier held before arming can change what a click or typed key does.
            if [0x10, 0x11, 0x12, 0x5b, 0x5c]
                .iter()
                .any(|key| unsafe { GetAsyncKeyState(*key) < 0 })
            {
                return Err("physical modifier held".into());
            }
            self.target.store(self.ticket.fg.hwnd, Ordering::Release);
            self.injecting.store(self.ticket.gen, Ordering::Release);
            let result = self
                .check_action_allowed(Some(self.ticket.gen))
                .and_then(|_| f());
            self.injecting.store(0, Ordering::Release);
            result
        })
    }

    fn send(
        &self,
        inputs: &[INPUT],
        point: Option<(i32, i32)>,
        at_cursor: bool,
    ) -> Result<(), String> {
        if inputs.is_empty() {
            return Ok(());
        }
        self.check_action_allowed(Some(self.ticket.gen))?;
        // Motion can expose a new control under a stationary pointer.
        // Recheck the rendered pixels before the approved gesture or scroll.
        if at_cursor {
            if let Some(proof) = &self.pointer {
                proof.check(self.ticket, point.ok_or("missing pointer target")?)?;
            } else {
                self.ticket.recheck(None)?;
            }
        }
        self.check(point, at_cursor)?;
        self.commit(|| deliver(inputs, raw_send))
    }
}

fn raw_send(inputs: &[INPUT]) -> usize {
    unsafe { SendInput(inputs, std::mem::size_of::<INPUT>() as i32) as usize }
}

// Only synthetic releases for the prefix Windows actually accepted. Never
// replay an uncertain click, move, key-down or wheel event after an error.
fn deliver(inputs: &[INPUT], mut send: impl FnMut(&[INPUT]) -> usize) -> Result<(), String> {
    let sent = send(inputs);
    if sent == inputs.len() {
        return Ok(());
    }
    let mut held = Vec::new();
    for input in inputs.iter().take(sent) {
        unsafe {
            if input.r#type == INPUT_KEYBOARD {
                let key = input.Anonymous.ki;
                if key.dwFlags.contains(KEYEVENTF_KEYUP) {
                    held.pop();
                } else {
                    held.push(key_input(
                        key.wVk.0,
                        key.wScan,
                        key.dwFlags | KEYEVENTF_KEYUP,
                    ));
                }
            } else {
                let flags = input.Anonymous.mi.dwFlags;
                for button in ["left", "middle", "right"] {
                    let (down, up) = button_flags(Some(button));
                    if flags.contains(down) {
                        held.push(mouse_input(0, 0, 0, up));
                    }
                    if flags.contains(up) {
                        held.pop();
                    }
                }
            }
        }
    }
    for release in held.iter().rev() {
        send(std::slice::from_ref(release));
    }
    Err("partial input delivery".into())
}

fn mouse_input(
    dx: i32,
    dy: i32,
    mouse_data: u32,
    flags: windows::Win32::UI::Input::KeyboardAndMouse::MOUSE_EVENT_FLAGS,
) -> INPUT {
    INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx,
                dy,
                mouseData: mouse_data,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: DUDAN_EXTRA_INFO,
            },
        },
    }
}

fn key_input(
    vk: u16,
    scan: u16,
    flags: windows::Win32::UI::Input::KeyboardAndMouse::KEYBD_EVENT_FLAGS,
) -> INPUT {
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: VIRTUAL_KEY(vk),
                wScan: scan,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: DUDAN_EXTRA_INFO,
            },
        },
    }
}

pub fn move_cursor(x: i32, y: i32, speed: CursorSpeed, guard: &Action<'_>) -> Result<(), String> {
    if guard.is_aborted() {
        return Err("aborted".to_string());
    }
    if !guard.ticket.fg.hit(x, y) {
        return Err("invalid pointer target".into());
    }
    let (sx, sy) = checked_cursor()?;
    guard.record_trail(sx, sy);
    let dist = (((x - sx) as f64).powi(2) + ((y - sy) as f64).powi(2)).sqrt();
    let (steps, delay_ms) = if guard.ticket.fg.contains(sx, sy) {
        speed.steps_and_delay(dist)
    } else {
        (1, 0)
    };
    for i in 1..=steps {
        if guard.is_aborted() {
            return Err("aborted".to_string());
        }
        let t = i as f64 / steps as f64;
        // Smooth ease-out curve so motion feels natural and stops crisply on target.
        let eased = 1.0 - (1.0 - t).powi(2);
        let cx = sx + ((x - sx) as f64 * eased).round() as i32;
        let cy = sy + ((y - sy) as f64 * eased).round() as i32;
        guard.record_trail(cx, cy);
        let (ax, ay) = to_abs_virtual(cx, cy);
        guard.send(
            &[mouse_input(
                ax,
                ay,
                0,
                MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
            )],
            Some((cx, cy)),
            false,
        )?;
        if delay_ms > 0 && i < steps {
            thread::sleep(Duration::from_millis(delay_ms));
        }
    }
    guard.record_trail(x, y);
    Ok(())
}

fn validate_button(button: Option<&str>) -> Result<(), String> {
    match button
        .unwrap_or("left")
        .trim()
        .to_ascii_lowercase()
        .as_str()
    {
        "left" | "primary" | "right" | "secondary" | "middle" => Ok(()),
        _ => Err("invalid pointer button".into()),
    }
}

fn button_flags(
    button: Option<&str>,
) -> (
    windows::Win32::UI::Input::KeyboardAndMouse::MOUSE_EVENT_FLAGS,
    windows::Win32::UI::Input::KeyboardAndMouse::MOUSE_EVENT_FLAGS,
) {
    match button
        .unwrap_or("left")
        .trim()
        .to_ascii_lowercase()
        .as_str()
    {
        "right" | "secondary" => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
        "middle" => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
        _ => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
    }
}

pub fn click(
    x: i32,
    y: i32,
    button: Option<&str>,
    count: u32,
    speed: CursorSpeed,
    guard: &Action<'_>,
) -> Result<(), String> {
    if !(1..=3).contains(&count) {
        return Err("invalid click count".into());
    }
    validate_button(button)?;
    move_cursor(x, y, speed, guard)?;
    // One approved gesture has one target proof and one SendInput call. An intervening
    // selection repaint must not split a double-click into two independent actions.
    let (ax, ay) = to_abs_virtual(x, y);
    let inputs = click_batch(ax, ay, button, count);
    guard.send(&inputs, Some((x, y)), true)?;
    guard.record_ripple(x, y, button);
    Ok(())
}

fn click_batch(ax: i32, ay: i32, button: Option<&str>, count: u32) -> Vec<INPUT> {
    let (down, up) = button_flags(button);
    let flags = MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
    [
        mouse_input(ax, ay, 0, down | flags),
        mouse_input(ax, ay, 0, up | flags),
    ]
    .repeat(count as usize)
}

fn mouse_down(
    x: i32,
    y: i32,
    button: Option<&str>,
    speed: CursorSpeed,
    guard: &Action<'_>,
) -> Result<(), String> {
    move_cursor(x, y, speed, guard)?;
    guard.record_ripple(x, y, button);
    let (down, _) = button_flags(button);
    let (ax, ay) = to_abs_virtual(x, y);
    guard.send(
        &[mouse_input(
            ax,
            ay,
            0,
            down | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
        )],
        Some((x, y)),
        true,
    )
}

// Keep the release independent of the UI Automation provider. A hung
// foreground process must not hold the button after local takeover.
fn with_release(
    work: impl FnOnce() -> Result<(), String> + Send,
    revoked: impl Fn() -> bool,
    release: impl FnOnce() -> Result<(), String>,
) -> Result<(), String> {
    thread::scope(|scope| {
        let (done, wait) = std::sync::mpsc::channel();
        let worker = thread::Builder::new()
            .name("dudan-live-drag".into())
            .spawn_scoped(scope, move || {
                let _ = done.send(work());
            });
        let result = if worker.is_err() {
            Err("drag unavailable".into())
        } else {
            loop {
                match wait.recv_timeout(Duration::from_millis(5)) {
                    Ok(value) => break value,
                    Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                        break Err("drag failed".into())
                    }
                    Err(_) if revoked() => break Err("drag cancelled".into()),
                    Err(_) => continue,
                }
            }
        };
        result.and(release())
    })
}

pub fn drag(
    x1: i32,
    y1: i32,
    x2: i32,
    y2: i32,
    button: Option<&str>,
    speed: CursorSpeed,
    guard: &Action<'_>,
) -> Result<(), String> {
    validate_button(button)?;
    if !guard.ticket.fg.hit(x2, y2) {
        return Err("invalid drag target".into());
    }
    mouse_down(x1, y1, button, speed, guard)?;
    let drag_speed = if speed == CursorSpeed::Instant {
        CursorSpeed::Fast
    } else {
        speed
    };
    with_release(
        || {
            let _apartment = privacy::Apartment::enter()?;
            thread::sleep(Duration::from_millis(25));
            move_cursor(x2, y2, drag_speed, guard)
        },
        || !guard.ticket.fresh() || guard.check_action_allowed(Some(guard.ticket.gen)).is_err(),
        || {
            let (_, up) = button_flags(button);
            deliver(&[mouse_input(0, 0, 0, up)], raw_send)
        },
    )
}

pub fn scroll(
    x: Option<i32>,
    y: Option<i32>,
    dx: i32,
    dy: i32,
    guard: &Action<'_>,
) -> Result<(), String> {
    if guard.is_aborted() {
        return Err("aborted".to_string());
    }
    if let (Some(tx), Some(ty)) = (x, y) {
        move_cursor(tx, ty, CursorSpeed::Fast, guard)?;
    }
    let point = match (x, y) {
        (Some(tx), Some(ty)) => (tx, ty),
        (None, None) => checked_cursor()?,
        _ => return Err("incomplete scroll target".into()),
    };
    let mut events = Vec::new();
    if dy != 0 {
        let delta = dy.checked_mul(120).ok_or("invalid scroll")? as u32;
        events.push(mouse_input(0, 0, delta, MOUSEEVENTF_WHEEL));
    }
    if dx != 0 {
        let delta = dx.checked_mul(120).ok_or("invalid scroll")? as u32;
        events.push(mouse_input(0, 0, delta, MOUSEEVENTF_HWHEEL));
    }
    guard.send(&events, Some(point), true)
}

pub fn type_text(text: &str, guard: &Action<'_>) -> Result<(), String> {
    if guard.is_aborted() {
        return Err("aborted".to_string());
    }
    let visible: String = text
        .chars()
        .map(|c| {
            if c == '\n' || c == '\r' || c == '\t' {
                ' '
            } else {
                c
            }
        })
        .collect();
    let show_bubble = visible.trim().chars().count() >= 1;
    let total_chars = text.chars().count();
    let smooth_pacing = show_bubble && total_chars <= 56;
    let mut shown = String::with_capacity(visible.len().min(64));

    if show_bubble {
        guard.set_typing_progress(String::new(), true);
    }

    let mut batch = Vec::with_capacity(64);
    for ch in text.chars() {
        if guard.is_aborted() {
            guard.clear_typing_progress();
            return Err("aborted".to_string());
        }
        match ch {
            '\n' => {
                // Insert a soft line break (Shift+Enter) rather than bare Return so typing
                // multiline text into chat composers never submits unconfirmed messages.
                batch.extend_from_slice(&line_break_inputs());
                shown.push(' ');
            }
            '\r' => {}
            '\t' => {
                batch.push(key_input(0x09, 0, Default::default()));
                batch.push(key_input(0x09, 0, KEYEVENTF_KEYUP));
                shown.push(' ');
            }
            _ => {
                let mut buf = [0u16; 2];
                for unit in ch.encode_utf16(&mut buf).iter().copied() {
                    batch.push(key_input(0, unit, KEYEVENTF_UNICODE));
                    batch.push(key_input(0, unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
                }
                shown.push(ch);
            }
        }
        if smooth_pacing {
            guard.send(&batch, None, false)?;
            batch.clear();
            guard.set_typing_progress(format_typing_tail(&shown, 42), true);
            thread::sleep(Duration::from_millis(12));
        } else if !batch.is_empty() {
            guard.send(&batch, None, false)?;
            batch.clear();
            if show_bubble {
                guard.set_typing_progress(format_typing_tail(&shown, 42), true);
            }
            thread::sleep(Duration::from_millis(6));
        }
    }
    if !batch.is_empty() {
        guard.send(&batch, None, false)?;
    }
    if show_bubble {
        guard.set_typing_progress(format_typing_tail(&shown, 42), false);
    }
    Ok(())
}

fn line_break_inputs() -> [INPUT; 4] {
    [
        key_input(0x10, 0, Default::default()), // VK_SHIFT down
        key_input(0x0D, 0, Default::default()), // VK_RETURN down
        key_input(0x0D, 0, KEYEVENTF_KEYUP),    // VK_RETURN up
        key_input(0x10, 0, KEYEVENTF_KEYUP),    // VK_SHIFT up
    ]
}

fn format_typing_tail(raw: &str, max_chars: usize) -> String {
    let clean = raw.trim_start();
    let count = clean.chars().count();
    if count <= max_chars {
        clean.to_string()
    } else {
        let tail: String = clean.chars().skip(count - (max_chars - 1)).collect();
        format!("…{tail}")
    }
}

/// Complete Win32 virtual key parser supporting any keyboard chord (modifiers + key).
pub fn parse_vk(token: &str) -> Option<(u16, bool)> {
    let t = token.trim().to_ascii_lowercase();
    let extended = |vk: u16| (vk, true);
    let normal = |vk: u16| (vk, false);
    if t.len() == 1 {
        let b = t.as_bytes()[0];
        if b.is_ascii_lowercase() {
            return Some(normal((b - b'a' + 0x41) as u16));
        }
        if b.is_ascii_digit() {
            return Some(normal(b as u16));
        }
    }
    match t.as_str() {
        "ctrl" | "control" | "lctrl" => Some(normal(0xA2)),
        "rctrl" | "rightctrl" | "right_ctrl" => Some(extended(0xA3)),
        "alt" | "option" | "lalt" => Some(normal(0xA4)),
        "ralt" | "rightalt" | "right_alt" | "altgr" => Some(extended(0xA5)),
        "shift" | "lshift" => Some(normal(0xA0)),
        "rshift" | "rightshift" | "right_shift" => Some(normal(0xA1)),
        "win" | "meta" | "super" | "cmd" | "command" | "lwin" => Some(extended(0x5B)),
        "rwin" | "rightwin" => Some(extended(0x5C)),
        "enter" | "return" | "ret" => Some(normal(0x0D)),
        "esc" | "escape" => Some(normal(0x1B)),
        "tab" => Some(normal(0x09)),
        "space" | "spacebar" => Some(normal(0x20)),
        "backspace" | "bksp" | "bs" => Some(normal(0x08)),
        "delete" | "del" => Some(extended(0x2E)),
        "insert" | "ins" => Some(extended(0x2D)),
        "home" => Some(extended(0x24)),
        "end" => Some(extended(0x23)),
        "pageup" | "pgup" | "page_up" => Some(extended(0x21)),
        "pagedown" | "pgdn" | "page_down" => Some(extended(0x22)),
        "up" | "arrowup" | "arrow_up" => Some(extended(0x26)),
        "down" | "arrowdown" | "arrow_down" => Some(extended(0x28)),
        "left" | "arrowleft" | "arrow_left" => Some(extended(0x25)),
        "right" | "arrowright" | "arrow_right" => Some(extended(0x27)),
        "f1" => Some(normal(0x70)),
        "f2" => Some(normal(0x71)),
        "f3" => Some(normal(0x72)),
        "f4" => Some(normal(0x73)),
        "f5" => Some(normal(0x74)),
        "f6" => Some(normal(0x75)),
        "f7" => Some(normal(0x76)),
        "f8" => Some(normal(0x77)),
        "f9" => Some(normal(0x78)),
        "f10" => Some(normal(0x79)),
        "f11" => Some(normal(0x7A)),
        "f12" => Some(normal(0x7B)),
        "f13" => Some(normal(0x7C)),
        "f14" => Some(normal(0x7D)),
        "f15" => Some(normal(0x7E)),
        "f16" => Some(normal(0x7F)),
        "f17" => Some(normal(0x80)),
        "f18" => Some(normal(0x81)),
        "f19" => Some(normal(0x82)),
        "f20" => Some(normal(0x83)),
        "f21" => Some(normal(0x84)),
        "f22" => Some(normal(0x85)),
        "f23" => Some(normal(0x86)),
        "f24" => Some(normal(0x87)),
        "plus" | "=" | "equals" | "equal" => Some(normal(0xBB)),
        "minus" | "-" | "dash" => Some(normal(0xBD)),
        "comma" | "," => Some(normal(0xBC)),
        "period" | "." | "dot" => Some(normal(0xBE)),
        "slash" | "/" => Some(normal(0xBF)),
        "backslash" | "\\" => Some(normal(0xDC)),
        "semicolon" | ";" => Some(normal(0xBA)),
        "quote" | "'" | "apostrophe" => Some(normal(0xDE)),
        "lbracket" | "[" | "openbracket" => Some(normal(0xDB)),
        "rbracket" | "]" | "closebracket" => Some(normal(0xDD)),
        "grave" | "`" | "backquote" | "tilde" => Some(normal(0xC0)),
        "capslock" | "caps_lock" => Some(normal(0x14)),
        "printscreen" | "prtsc" | "snapshot" => Some(extended(0x2C)),
        "pause" | "break" => Some(normal(0x13)),
        "apps" | "menu" | "contextmenu" => Some(extended(0x5D)),
        "browser_back" | "back" => Some(extended(0xA6)),
        "browser_forward" | "forward" => Some(extended(0xA7)),
        "browser_refresh" => Some(extended(0xA8)),
        "volume_mute" | "mute" => Some(extended(0xAD)),
        "volume_down" => Some(extended(0xAE)),
        "volume_up" => Some(extended(0xAF)),
        "media_next" => Some(extended(0xB0)),
        "media_prev" => Some(extended(0xB1)),
        "media_stop" => Some(extended(0xB2)),
        "media_play_pause" | "play_pause" => Some(extended(0xB3)),
        _ => None,
    }
}

pub fn press_chord(chord: &str, guard: &Action<'_>) -> Result<(), String> {
    if guard.is_aborted() {
        return Err("aborted".to_string());
    }
    let parts: Vec<&str> = chord
        .split('+')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    if parts.is_empty() {
        return Err("empty key chord".to_string());
    }
    if parts.len() > 8 {
        return Err("key chord too long".into());
    }
    let mut keys = Vec::with_capacity(parts.len());
    for part in parts {
        let parsed = parse_vk(part).ok_or("unknown key")?;
        keys.push(parsed);
    }
    let mut events = Vec::with_capacity(keys.len() * 2);
    for &(vk, ext) in &keys {
        let flags = if ext {
            KEYEVENTF_EXTENDEDKEY
        } else {
            Default::default()
        };
        events.push(key_input(vk, 0, flags));
    }
    for &(vk, ext) in keys.iter().rev() {
        let flags = if ext {
            KEYEVENTF_EXTENDEDKEY | KEYEVENTF_KEYUP
        } else {
            KEYEVENTF_KEYUP
        };
        events.push(key_input(vk, 0, flags));
    }
    guard.send(&events, None, false)
}

pub fn process_name_for_hwnd(hwnd: HWND) -> String {
    let mut pid: u32 = 0;
    unsafe {
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
    }
    if pid == 0 {
        return String::new();
    }
    unsafe {
        let Ok(handle) = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) else {
            return String::new();
        };
        let mut buf = [0u16; 512];
        let mut len = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(
            handle,
            PROCESS_NAME_FORMAT(0),
            PWSTR(buf.as_mut_ptr()),
            &mut len,
        )
        .is_ok();
        let _ = windows::Win32::Foundation::CloseHandle(handle);
        if !ok || len == 0 {
            return String::new();
        }
        let full = String::from_utf16_lossy(&buf[..len as usize]);
        full.rsplit(['\\', '/']).next().unwrap_or(&full).to_string()
    }
}

pub fn window_title(hwnd: HWND) -> String {
    unsafe {
        let len = GetWindowTextLengthW(hwnd);
        if !(1..=32767).contains(&len) {
            return String::new();
        }
        let mut buf = vec![0u16; (len + 1) as usize];
        let copied = GetWindowTextW(hwnd, &mut buf);
        if copied <= 0 || copied != len || GetWindowTextLengthW(hwnd) != copied {
            return String::new();
        }
        String::from_utf16_lossy(&buf[..copied as usize])
    }
}

pub fn active_window_monitor(monitors: &[MonitorInfo]) -> Option<usize> {
    let hwnd = unsafe { GetForegroundWindow() };
    if hwnd.0.is_null() {
        return None;
    }
    let mut rect = RECT::default();
    if unsafe { GetWindowRect(hwnd, &mut rect) }.is_err() {
        return None;
    }
    Some(monitor_for_rect(
        monitors,
        rect.left,
        rect.top,
        (rect.right - rect.left).max(1),
        (rect.bottom - rect.top).max(1),
    ))
}

pub fn list_windows() -> Vec<WindowInfo> {
    struct State {
        fg: HWND,
        monitors: Vec<MonitorInfo>,
        items: Vec<WindowInfo>,
    }
    unsafe extern "system" fn enum_proc(hwnd: HWND, lparam: LPARAM) -> BOOL {
        let state = &mut *(lparam.0 as *mut State);
        if !IsWindowVisible(hwnd).as_bool() {
            return BOOL(1);
        }
        let mut pid = 0;
        if GetWindowThreadProcessId(hwnd, Some(&mut pid)) == 0 || pid == 0 {
            return BOOL(1);
        }
        let title = window_title(hwnd);
        if title.trim().is_empty() {
            return BOOL(1);
        }
        let mut rect = RECT::default();
        if GetWindowRect(hwnd, &mut rect).is_err() {
            return BOOL(1);
        }
        let w = rect.right - rect.left;
        let h = rect.bottom - rect.top;
        let minimized = IsIconic(hwnd).as_bool();
        if !minimized && (w < 40 || h < 20) {
            return BOOL(1);
        }
        let process = process_name_for_hwnd(hwnd);
        if !privacy::permitted(&title, &process) || !privacy::shareable(hwnd) {
            return BOOL(1);
        }
        let monitor_index = monitor_for_rect(&state.monitors, rect.left, rect.top, w, h);
        state.items.push(WindowInfo {
            pid,
            hwnd: hwnd.0 as usize as u64,
            title,
            process,
            x: rect.left,
            y: rect.top,
            width: w,
            height: h,
            monitor_index,
            focused: hwnd == state.fg,
            minimized,
        });
        BOOL(1)
    }

    let mut state = State {
        fg: unsafe { GetForegroundWindow() },
        monitors: enumerate_monitors(),
        items: Vec::new(),
    };
    unsafe {
        if state.monitors.is_empty()
            || EnumWindows(Some(enum_proc), LPARAM(&mut state as *mut State as isize)).is_err()
        {
            return vec![];
        }
    }
    state.items
}

pub fn focus_window(query: &str, guard: &Action<'_>) -> Result<WindowInfo, String> {
    let needle = query.trim().to_lowercase();
    if needle.is_empty() {
        return Err("empty window query".into());
    }
    let mut candidates = list_windows().into_iter().filter(|w| {
        !w.minimized
            && w.monitor_index == guard.ticket.fg.index
            && (w.title.to_lowercase().contains(&needle)
                || w.process.to_lowercase().contains(&needle))
    });
    let mut target = candidates.next().ok_or("no eligible target")?;
    if candidates.next().is_some() {
        return Err("ambiguous target".into());
    }
    let hwnd = HWND(target.hwnd as _);
    if !privacy::safe_focus_target(hwnd) {
        return Err(privacy::BLOCKED.into());
    }
    guard.check(None, false)?;
    let mut pid = 0;
    let mut rect = RECT::default();
    if unsafe {
        GetWindowThreadProcessId(hwnd, Some(&mut pid)) == 0
            || !IsWindowVisible(hwnd).as_bool()
            || IsIconic(hwnd).as_bool()
            || GetWindowRect(hwnd, &mut rect).is_err()
    } || pid != target.pid
        || (
            rect.left,
            rect.top,
            rect.right - rect.left,
            rect.bottom - rect.top,
        ) != (target.x, target.y, target.width, target.height)
        || window_title(hwnd) != target.title
        || process_name_for_hwnd(hwnd) != target.process
        || !privacy::shareable(hwnd)
    {
        return Err("target changed".into());
    }
    guard.commit(|| unsafe {
        if !SetForegroundWindow(hwnd).as_bool() || GetForegroundWindow() != hwnd {
            return Err("focus failed".into());
        }
        Ok(())
    })?;
    target.focused = true;
    Ok(target)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn approved_multi_click_is_one_batch_and_partial_delivery_only_releases() {
        for count in 1..=3 {
            let inputs = click_batch(12, 14, None, count);
            let mut batches = vec![];
            deliver(&inputs, |events| {
                batches.push(events.len());
                events.len()
            })
            .unwrap();
            assert_eq!(batches, [2 * count as usize]);
            let mut attempts = vec![];
            assert!(deliver(&inputs, |events| {
                attempts.push(events.len());
                if attempts.len() == 1 {
                    return events.len() - 1;
                }
                assert!(unsafe { events[0].Anonymous.mi.dwFlags.contains(MOUSEEVENTF_LEFTUP) });
                1
            })
            .is_err());
            assert_eq!(attempts, [2 * count as usize, 1]);
        }
    }

    #[test]
    fn parses_common_and_extended_keys() {
        assert_eq!(parse_vk("ctrl"), Some((0xA2, false)));
        assert_eq!(parse_vk("rctrl"), Some((0xA3, true)));
        assert_eq!(parse_vk("c"), Some((0x43, false)));
        assert_eq!(parse_vk("enter"), Some((0x0D, false)));
        assert_eq!(parse_vk("return"), Some((0x0D, false)));
        assert_eq!(parse_vk("pgdn"), Some((0x22, true)));
        assert_eq!(parse_vk("f12"), Some((0x7B, false)));
        assert_eq!(parse_vk("browser_back"), Some((0xA6, true)));
        assert_eq!(parse_vk("win"), Some((0x5B, true)));
        assert_eq!(parse_vk("nope_key"), None);
    }

    #[test]
    fn cursor_speed_parsing() {
        assert_eq!(CursorSpeed::parse(Some("slow")), CursorSpeed::Slow);
        assert_eq!(CursorSpeed::parse(Some("normal")), CursorSpeed::Normal);
        assert_eq!(CursorSpeed::parse(Some("instant")), CursorSpeed::Instant);
        assert_eq!(CursorSpeed::parse(None), CursorSpeed::Fast);
    }

    #[test]
    fn virtual_desktop_abs_mapping_exact_for_left_negative_and_mixed_dpi_monitors() {
        // Setup 1: Primary 4K landscape + portrait side monitor:
        // Left portrait (-1440,-425) 1440x2560 + Primary (0,0) 2560x1440 -> virtual (-1440,-425) 4000x2560.
        let (vx, vy, vw, vh) = (-1440, -425, 4000, 2560);
        for &(tx, ty) in &[
            (-1440, -425),
            (-1439, -424),
            (-720, 855),
            (-1, 2134),
            (0, 0),
            (1280, 720),
            (2559, 1439),
        ] {
            let (ax, ay) = to_abs_virtual_in_bounds(tx, ty, vx, vy, vw, vh);
            let inv_x = vx + ((ax as i64 * vw as i64) / 65536) as i32;
            let inv_y = vy + ((ay as i64 * vh as i64) / 65536) as i32;
            assert_eq!((inv_x, inv_y), (tx, ty), "exact round-trip for ({tx},{ty})");
        }

        // Setup 2: Three mixed-DPI monitors (Left 125% 1920x1080 at -1920,0; Primary 150% 2560x1440 at 0,0; Right 200% 3840x2160 at 2560,0).
        let (vx2, vy2, vw2, vh2) = (-1920, 0, 8320, 2160);
        for &(tx, ty) in &[
            (-1920, 0),
            (-960, 540),
            (-1, 1079),
            (0, 0),
            (2559, 1439),
            (2560, 0),
            (4480, 1080),
            (6399, 2159),
        ] {
            let (ax, ay) = to_abs_virtual_in_bounds(tx, ty, vx2, vy2, vw2, vh2);
            let inv_x = vx2 + ((ax as i64 * vw2 as i64) / 65536) as i32;
            let inv_y = vy2 + ((ay as i64 * vh2 as i64) / 65536) as i32;
            assert_eq!(
                (inv_x, inv_y),
                (tx, ty),
                "mixed-DPI round-trip for ({tx},{ty})"
            );
        }
    }

    #[test]
    fn input_guard_generation_rejects_stale_actions_and_stale_cleanup() {
        let guard = InputGuard::new();
        guard.hooks_ready.store(true, Ordering::Release);
        assert_eq!(guard.current_gen(), 0);
        assert!(guard.begin_acting_for_generation(true, Some(1)).unwrap());
        assert!(guard.acting.load(Ordering::Acquire));
        assert!(guard.check_action_allowed(Some(1)).is_ok());

        // Barge-in cancel advances min_gen to 2 and aborts gen 1 immediately.
        assert_eq!(guard.cancel_for_generation(Some(2)), 2);
        assert!(guard.is_aborted());
        assert!(!guard.acting.load(Ordering::Acquire));
        assert!(guard.check_action_allowed(Some(1)).is_err());
        assert!(guard.begin_acting_for_generation(true, Some(1)).is_err());

        // A cancelled generation cannot be re-armed by a late queued command.
        assert!(guard.begin_acting_for_generation(true, Some(2)).is_err());
        assert!(guard.begin_acting_for_generation(true, Some(3)).unwrap());
        assert_eq!(guard.cancel_for_generation(Some(1)), 3);
        assert!(!guard.begin_acting_for_generation(false, Some(1)).unwrap());
        assert!(guard.check_action_allowed(Some(3)).is_ok());
        assert!(guard.check_action_allowed(Some(4)).is_err());
        assert!(guard.check_action_allowed(None).is_err());
        guard.abort();
        assert!(guard.begin_acting_for_generation(true, Some(3)).is_err());
        assert!(guard.check_action_allowed(Some(3)).is_err());
    }

    #[test]
    fn cancellation_between_preflight_and_dispatch_never_delivers() {
        use std::sync::{Arc, Barrier};
        for iteration in 0..100 {
            let guard = Arc::new(InputGuard::new());
            assert!(guard.begin_acting_for_generation(true, Some(1)).is_err());
            guard.hooks_ready.store(true, Ordering::Release);
            guard.begin_acting_for_generation(true, Some(1)).unwrap();
            let barrier = Arc::new(Barrier::new(2));
            let worker = {
                let guard = guard.clone();
                let barrier = barrier.clone();
                thread::spawn(move || {
                    guard.check_action_allowed(Some(1)).unwrap();
                    barrier.wait();
                    barrier.wait();
                    guard.with_ownership(1, || panic!("late input"))
                })
            };
            barrier.wait();
            match iteration % 3 {
                0 => guard.abort(),
                1 => {
                    guard.cancel_for_generation(Some(1));
                }
                _ => {
                    guard.begin_acting_for_generation(false, Some(1)).unwrap();
                }
            }
            assert!(guard.begin_acting_for_generation(true, Some(1)).is_err());
            guard.begin_acting_for_generation(true, Some(2)).unwrap();
            barrier.wait();
            let result: Result<(), String> = worker.join().unwrap();
            assert!(result.is_err());
            assert!(guard.check_action_allowed(Some(2)).is_ok());
        }
    }

    #[test]
    fn partial_chord_releases_only_accepted_keys_in_reverse_order() {
        let mut releases = vec![];
        let result = deliver(&line_break_inputs(), |batch| {
            if batch.len() > 1 {
                return 2;
            }
            let key = unsafe { batch[0].Anonymous.ki };
            assert!(key.dwFlags.contains(KEYEVENTF_KEYUP));
            releases.push(key.wVk.0);
            1
        });
        assert!(result.is_err());
        assert_eq!(releases, vec![0x0d, 0x10]);
    }

    #[test]
    fn drag_releases_during_stalled_preflight() {
        let (signal, waiting) = std::sync::mpsc::channel();
        let result = with_release(
            move || {
                waiting
                    .recv_timeout(Duration::from_secs(2))
                    .expect("release must not wait for UIA");
                Ok(())
            },
            || true,
            || {
                signal.send(()).unwrap();
                Ok(())
            },
        );
        assert!(result.is_err());
    }

    #[test]
    fn cancelled_drag_and_partial_click_only_release() {
        let mut count = 0;
        assert!(with_release(
            || Err("aborted".into()),
            || false,
            || {
                count += 1;
                Ok(())
            }
        )
        .is_err());
        assert_eq!(count, 1);
        let click = [
            mouse_input(0, 0, 0, MOUSEEVENTF_LEFTDOWN),
            mouse_input(0, 0, 0, MOUSEEVENTF_LEFTUP),
        ];
        assert!(deliver(&click, |batch| {
            if batch.len() == 1 {
                count += 1;
                assert_eq!(unsafe { batch[0].Anonymous.mi.dwFlags }, MOUSEEVENTF_LEFTUP);
            }
            1
        })
        .is_err());
        assert_eq!(count, 2);
    }

    #[test]
    fn multiline_type_newline_uses_shift_enter_not_bare_return() {
        let seq = line_break_inputs();
        unsafe {
            assert_eq!(seq[0].Anonymous.ki.wVk.0, 0x10); // VK_SHIFT down
            assert_eq!(seq[0].Anonymous.ki.dwFlags.0, 0);
            assert_eq!(seq[1].Anonymous.ki.wVk.0, 0x0D); // VK_RETURN down
            assert_eq!(seq[1].Anonymous.ki.dwFlags.0, 0);
            assert_eq!(seq[2].Anonymous.ki.wVk.0, 0x0D); // VK_RETURN up
            assert_eq!(seq[2].Anonymous.ki.dwFlags, KEYEVENTF_KEYUP);
            assert_eq!(seq[3].Anonymous.ki.wVk.0, 0x10); // VK_SHIFT up
            assert_eq!(seq[3].Anonymous.ki.dwFlags, KEYEVENTF_KEYUP);
        }
    }
}
