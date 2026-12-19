use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Mutex;
use std::thread;
use std::time::{Duration, Instant};

use serde_json::json;
use windows::core::{w, BOOL, PCWSTR, PWSTR};
use windows::Win32::Foundation::{HWND, LPARAM, POINT, RECT};
use windows::Win32::Graphics::Dwm::{DwmGetWindowAttribute, DWMWA_CLOAKED};
use windows::Win32::System::Threading::{
    AttachThreadInput, GetCurrentThreadId, OpenProcess, QueryFullProcessImageNameW,
    PROCESS_NAME_FORMAT, PROCESS_QUERY_LIMITED_INFORMATION,
};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    GetKeyState, GetKeyboardLayout, MapVirtualKeyExW, SendInput, VkKeyScanExW, HKL, INPUT,
    INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT, KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP,
    KEYEVENTF_UNICODE, MAPVK_VK_TO_CHAR, MAPVK_VK_TO_VSC, MOUSEEVENTF_ABSOLUTE,
    MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN,
    MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_MOVE_NOCOALESCE, MOUSEEVENTF_RIGHTDOWN,
    MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_VIRTUALDESK, MOUSEEVENTF_WHEEL, MOUSEINPUT, VIRTUAL_KEY,
};
use windows::Win32::UI::Shell::{
    SHGetFolderPathW, ShellExecuteW, CSIDL_COMMON_PROGRAMS, CSIDL_PROGRAMS, SHGFP_TYPE_CURRENT,
};
use windows::Win32::UI::WindowsAndMessaging::{
    BringWindowToTop, EnumWindows, GetCursorPos, GetForegroundWindow, GetSystemMetrics,
    GetWindowRect, GetWindowTextLengthW, GetWindowTextW, GetWindowThreadProcessId, IsIconic,
    IsWindow, IsWindowVisible, SetForegroundWindow, SetWindowPos, ShowWindow, HWND_TOP,
    SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN, SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN,
    SWP_FRAMECHANGED, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE, SWP_NOZORDER, SW_MAXIMIZE,
    SW_MINIMIZE, SW_RESTORE, SW_SHOW, SW_SHOWNORMAL,
};

use crate::capture::{
    enumerate_monitor_layouts, enumerate_monitors, monitor_for_rect, Ticket, WorkRect,
};
use crate::privacy;
use crate::target::Input;
use crate::watchdog::WindowCall;
use crate::protocol::{MonitorInfo, RectDto, WindowInfo};

mod apps_folder;
#[path = "verified_typing.rs"]
mod verified_typing;
pub(crate) use verified_typing::UNVERIFIED as TYPING_UNVERIFIED;

/// `dwExtraInfo` tag stamped on every event Dudan injects so our low-level hooks
/// ignore Dudan's own input and only trip on real physical user mouse/keyboard input.
// Every low-level keyboard and mouse hook sees events from every running helper.
// An idle instance must never discard another instance's input as its own stale work.
// Windows keeps only the low 32 bits of MOUSEINPUT.dwExtraInfo by the time WH_MOUSE_LL
// sees it, so the whole tag must fit in 32 bits: a 'D' marker byte plus 24 bits of the
// process id. Windows process ids are multiples of four, so drop the two zero bits.
fn input_tag(pid: u32) -> usize {
    (0x4400_0000 | ((pid >> 2) & 0x00FF_FFFF)) as usize
}

pub fn injection_tag() -> usize {
    input_tag(std::process::id())
}

/// True only for an event this helper injected itself. Compare the low 32 bits because
/// mouse hooks never see more, and require the OS injected flag so a physical event can
/// never pass as Dudan's own.
pub fn is_own_injection(extra_info: usize, injected_flag: bool) -> bool {
    injected_flag && extra_info as u32 == injection_tag() as u32
}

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

    pub fn steps_and_delay(self, dist: f64) -> (u32, u64) {
        match self {
            Self::Instant => (1, 0),
            Self::Fast => {
                if dist < 24.0 {
                    (1, 0)
                } else {
                    // With 1ms timer resolution, 3–8 steps at 2ms/step yields a crisp ~10–22ms move.
                    (((dist / 160.0).round().clamp(3.0, 8.0)) as u32, 2)
                }
            }
            Self::Normal => {
                if dist < 16.0 {
                    (1, 0)
                } else {
                    (((dist / 55.0).round().clamp(6.0, 16.0)) as u32, 4)
                }
            }
            Self::Slow => {
                if dist < 12.0 {
                    (1, 0)
                } else {
                    (((dist / 30.0).round().clamp(12.0, 28.0)) as u32, 6)
                }
            }
        }
    }
}


pub struct InputGuard {
    pub aborted: AtomicBool,
    pub acting: AtomicBool,
    pub min_gen: AtomicU64,
    pub hooks_ready: AtomicBool,
    // Serializes generation transitions only. Never held across OS calls.
    control: Mutex<()>,
    injecting: AtomicU64,
    revoked: AtomicU64,
    pub last_click: Mutex<Option<Instant>>,
}

impl InputGuard {
    pub fn new() -> Self {
        Self {
            aborted: AtomicBool::new(false),
            acting: AtomicBool::new(false),
            min_gen: AtomicU64::new(0),
            hooks_ready: AtomicBool::new(false),
            control: Mutex::new(()),
            injecting: AtomicU64::new(0),
            revoked: AtomicU64::new(0),
            last_click: Mutex::new(None),
        }
    }

    pub fn current_gen(&self) -> u64 {
        self.min_gen.load(Ordering::Acquire)
    }

    pub fn cancel_for_generation(&self, gen: Option<u64>) -> u64 {
        let _lock = self.control.lock().unwrap();
        if let Some(g) = gen {
            if g < self.min_gen.fetch_max(g, Ordering::AcqRel) {
                return self.current_gen();
            }
        }
        self.abort();
        self.current_gen()
    }

    pub fn begin_acting_for_generation(
        &self,
        acting: bool,
        gen: Option<u64>,
    ) -> Result<bool, String> {
        let _lock = self.control.lock().unwrap();
        if !acting {
            if gen.is_some_and(|g| g < self.current_gen()) {
                return Ok(false);
            }
            self.min_gen
                .fetch_max(gen.unwrap_or_default(), Ordering::AcqRel);
            self.abort();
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
        // The input worker already serializes commands. Cancellation must
        // revoke the hook's permission even if dispatch never returns.
        self.check_action_allowed(Some(gen))?;
        dispatch()
    }

    // Hook callbacks must never wait for the worker inside SendInput.
    pub fn injection_live(&self) -> bool {
        self.check_action_allowed(Some(self.injecting.load(Ordering::Acquire)))
            .is_ok()
    }


    pub fn abort(&self) {
        self.revoked.fetch_add(1, Ordering::AcqRel);
        self.aborted.store(true, Ordering::Release);
        self.acting.store(false, Ordering::Release);
        privacy::invalidate_unlock_cache();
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
    pub target_token: Option<u64>,
}
impl std::ops::Deref for Action<'_> {
    type Target = InputGuard;
    fn deref(&self) -> &InputGuard {
        self.guard
    }
}

impl Action<'_> {
    /// Authoritative check at action start: always verifies desktop unlock live (priming the
    /// 100ms foreground-bound cache for intermediate steps).
    pub fn check_start(&self) -> Result<(), String> {
        self.check_action_allowed(Some(self.ticket.gen))?;
        if !self.ticket.fresh() {
            return Err("stale frame".into());
        }
        if !privacy::unlocked() {
            return Err(privacy::BLOCKED.into());
        }
        Ok(())
    }

    /// Fast per-step check: ALWAYS verifies `guard` revocation/generation/freshness, and uses
    /// the 100ms foreground-bound unlock cache (which re-checks live on desktop/HWND change).
    fn check_step(&self) -> Result<(), String> {
        self.check_action_allowed(Some(self.ticket.gen))?;
        if !self.ticket.fresh() {
            return Err("stale frame".into());
        }
        if !privacy::unlocked_cached() {
            return Err(privacy::BLOCKED.into());
        }
        // A privacy probe can itself cross a process boundary.
        self.check_action_allowed(Some(self.ticket.gen))
    }

    pub(crate) fn commit<T>(&self, f: impl FnOnce() -> Result<T, String>) -> Result<T, String> {
        self.with_ownership(self.ticket.gen, || {
            if !self.ticket.fresh() {
                return Err("stale frame".into());
            }
            if !privacy::unlocked_cached() {
                return Err(privacy::BLOCKED.into());
            }
            self.injecting.fetch_max(self.ticket.gen, Ordering::AcqRel);
            let result = self
                .check_action_allowed(Some(self.ticket.gen))
                .and_then(|_| f());
            // A timed-out shell call can finish after a replacement command
            // started injecting. Only clear our own generation's marker.
            let _ = self.injecting.compare_exchange(
                self.ticket.gen, 0, Ordering::AcqRel, Ordering::Acquire,
            );
            result
        })
    }

    fn verify_target(&self, input: Input) -> Result<(), String> {
        self.check_step()?;
        // Never hold dispatch across provider calls. commit re-checks ownership
        // and ticket freshness after UIA returns, immediately before SendInput.
        crate::target::verify(
            self.ticket.gen, input, self.target_token, self.ticket.planning_view()?,
        )
    }

    fn send(&self, inputs: &[INPUT], target: Option<Input>) -> Result<(), String> {
        if inputs.is_empty() {
            return Ok(());
        }
        if let Some(input) = target {
            self.verify_target(input)?;
        } else {
            self.check_step()?;
        }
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
                dwExtraInfo: injection_tag(),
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
                dwExtraInfo: injection_tag(),
            },
        },
    }
}

pub fn move_cursor(x: i32, y: i32, speed: CursorSpeed, guard: &Action<'_>) -> Result<(), String> {
    approach_cursor(x, y, speed, guard).map(|_| ())
}

// Click, drag and stroke share one pre-move capture and the same final
// proof. The crop is never used for ordinary pointer motion or scrolling.
fn approach_target(x: i32, y: i32, speed: CursorSpeed, guard: &Action<'_>) -> Result<Input, String> {
    let mut approach = guard.ticket.planning_view()?
        .map(|view| {
            let rect = crate::target::pointer_bounds(guard.target_token, guard.ticket.gen, (x, y))?;
            view.before_move((x, y), rect)
        })
        .transpose()?;
    let moved = approach_cursor(x, y, speed, guard)?;
    if let Some(proof) = &mut approach {
        proof.moved = moved;
    }
    Ok(Input::Down((x, y), approach))
}

fn approach_cursor(x: i32, y: i32, speed: CursorSpeed, guard: &Action<'_>) -> Result<bool, String> {
    guard.check_start()?;
    let (sx, sy) = checked_cursor()?;
    let dist = (((x - sx) as f64).powi(2) + ((y - sy) as f64).powi(2)).sqrt();
    let (steps, delay_ms) = speed.steps_and_delay(dist);
    let (vx, vy, vw, vh) = virtual_desktop_bounds();
    for i in 1..=steps {
        if guard.is_aborted() {
            return Err("aborted".to_string());
        }
        let t = i as f64 / steps as f64;
        // Smooth ease-out curve so motion feels natural and stops crisply on target.
        let eased = 1.0 - (1.0 - t).powi(2);
        let cx = sx + ((x - sx) as f64 * eased).round() as i32;
        let cy = sy + ((y - sy) as f64 * eased).round() as i32;
        let (ax, ay) = to_abs_virtual_in_bounds(cx, cy, vx, vy, vw, vh);
        guard.send(
            &[mouse_input(
                ax,
                ay,
                0,
                MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
            )],
            None,
        )?;
        if delay_ms > 0 && i < steps {
            thread::sleep(Duration::from_millis(delay_ms));
        }
    }
    Ok((sx, sy) != (x, y))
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
    let target = approach_target(x, y, speed, guard)?;
    // One approved gesture has one target proof and one SendInput call. An intervening
    // selection repaint must not split a double-click into two independent actions.
    let (ax, ay) = to_abs_virtual(x, y);
    let inputs = click_batch(ax, ay, button, count);
    guard.send(&inputs, Some(target))?;
    if let Ok(mut click) = guard.last_click.lock() {
        *click = Some(Instant::now());
    }
    Ok(())
}

fn click_batch(ax: i32, ay: i32, button: Option<&str>, count: u32) -> Vec<INPUT> {
    let (down, up) = button_flags(button);
    let flags = MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
    [
        // An incidental nudge no longer cancels the gesture. Reassert the target
        // in the same input as button-down, including on repeated clicks.
        mouse_input(ax, ay, 0, down | flags | MOUSEEVENTF_MOVE),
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
    let target = approach_target(x, y, speed, guard)?;
    if let Ok(mut click) = guard.last_click.lock() {
        *click = Some(Instant::now());
    }
    let (down, _) = button_flags(button);
    let (ax, ay) = to_abs_virtual(x, y);
    guard.send(
        &[mouse_input(
            ax,
            ay,
            0,
            down | MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
        )],
        Some(target),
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
    with_drag(x1, y1, button, speed, guard, |drag_speed| {
        move_cursor(x2, y2, drag_speed, guard)
    })
}

fn with_drag(
    x1: i32,
    y1: i32,
    button: Option<&str>,
    speed: CursorSpeed,
    guard: &Action<'_>,
    motion: impl FnOnce(CursorSpeed) -> Result<(), String> + Send,
) -> Result<(), String> {
    validate_button(button)?;
    mouse_down(x1, y1, button, speed, guard)?;
    let drag_speed = if speed == CursorSpeed::Instant {
        CursorSpeed::Fast
    } else {
        speed
    };
    with_release(
        || {
            thread::sleep(Duration::from_millis(15));
            motion(drag_speed)
        },
        || !guard.ticket.fresh() || guard.check_action_allowed(Some(guard.ticket.gen)).is_err(),
        || {
            let (_, up) = button_flags(button);
            deliver(&[mouse_input(0, 0, 0, up)], raw_send)
        },
    )
}

// Validate the full path before pressing the button. Preserve each bend even if Windows
// would normally combine consecutive mouse moves into a single WM_MOUSEMOVE.
fn stroke_moves(
    points: &[(i32, i32)],
    (vx, vy, vw, vh): (i32, i32, i32, i32),
) -> Result<Vec<INPUT>, String> {
    if !(2..=64).contains(&points.len()) {
        return Err("invalid stroke length".into());
    }
    if points.iter().any(|&(x, y)| {
        !(0..vw).contains(&x.saturating_sub(vx)) || !(0..vh).contains(&y.saturating_sub(vy))
    }) {
        return Err("stroke outside desktop".into());
    }
    let flags = MOUSEEVENTF_MOVE
        | MOUSEEVENTF_ABSOLUTE
        | MOUSEEVENTF_VIRTUALDESK
        | MOUSEEVENTF_MOVE_NOCOALESCE;
    Ok(points[1..]
        .iter()
        .map(|&(x, y)| {
            let (ax, ay) = to_abs_virtual_in_bounds(x, y, vx, vy, vw, vh);
            mouse_input(ax, ay, 0, flags)
        })
        .collect())
}

pub fn stroke(points: &[(i32, i32)], speed: CursorSpeed, guard: &Action<'_>) -> Result<(), String> {
    let moves = stroke_moves(points, virtual_desktop_bounds())?;
    let (x, y) = points[0];
    with_drag(x, y, None, speed, guard, |drag_speed| {
        let delay_ms = match drag_speed {
            CursorSpeed::Slow => 6,
            CursorSpeed::Normal => 4,
            CursorSpeed::Fast | CursorSpeed::Instant => 2,
        };
        for (i, event) in moves.iter().enumerate() {
            if i > 0 {
                thread::sleep(Duration::from_millis(delay_ms));
            }
            guard.commit(|| {
                let hwnd = unsafe { GetForegroundWindow() }.0 as usize as u64;
                guard.ticket.validate_foreground(hwnd)?;
                deliver(std::slice::from_ref(event), raw_send)
            })?;
        }
        Ok(())
    })
}

pub fn scroll(
    x: Option<i32>,
    y: Option<i32>,
    dx: i32,
    dy: i32,
    guard: &Action<'_>,
) -> Result<(), String> {
    guard.check_start()?;
    match (x, y) {
        (Some(tx), Some(ty)) => move_cursor(tx, ty, CursorSpeed::Fast, guard)?,
        (None, None) => {
            checked_cursor()?;
        }
        _ => return Err("incomplete scroll target".into()),
    };
    let mut events = Vec::new();
    if let (Some(tx), Some(ty)) = (x, y) {
        let (ax, ay) = to_abs_virtual(tx, ty);
        events.push(mouse_input(ax, ay, 0, MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK));
    }
    if dy != 0 {
        let delta = dy.checked_mul(120).ok_or("invalid scroll")? as u32;
        events.push(mouse_input(0, 0, delta, MOUSEEVENTF_WHEEL));
    }
    if dx != 0 {
        let delta = dx.checked_mul(120).ok_or("invalid scroll")? as u32;
        events.push(mouse_input(0, 0, delta, MOUSEEVENTF_HWHEEL));
    }
    guard.send(&events, None)
}

const VK_HOLD_MS: u64 = 6;
const VK_GAP_MS: u64 = 8;
const SHIFT_SETTLE_MS: u64 = 10;
const UNICODE_TYPE_PAUSE_MS: u64 = 22;

fn foreground_keyboard_layout() -> HKL {
    unsafe {
        let fg = GetForegroundWindow();
        let tid = if !fg.0.is_null() {
            GetWindowThreadProcessId(fg, None)
        } else {
            0
        };
        let hkl = GetKeyboardLayout(tid);
        if !hkl.0.is_null() {
            hkl
        } else {
            GetKeyboardLayout(0)
        }
    }
}

/// Maps a printable BMP character to native virtual-key `INPUT` events (with hardware scan codes)
/// for the foreground window's keyboard layout (`hkl`).
///
/// Returns `None` for non-BMP chars, control chars, chords requiring Ctrl/Alt/AltGr, and dead keys
/// (both via `MAPVK_VK_TO_CHAR` dead-key bit and an explicit guard for US-International dead-key
/// punctuation `' " ` ~ ^`), so `type_text` falls back safely to `KEYEVENTF_UNICODE`.
fn try_vk_inputs(ch: char, hkl: HKL) -> Option<Vec<INPUT>> {
    if hkl.0.is_null() {
        return None;
    }
    let code = ch as u32;
    if code < 0x20 || code > 0xFFFF || ch.is_control() {
        return None;
    }
    // Defense-in-depth guard against US-International / European dead keys, including shifted
    // dead keys like `^` (Shift+6) whose unshifted MAPVK_VK_TO_CHAR lookup does not set bit 31.
    if matches!(ch, '\'' | '"' | '`' | '~' | '^') {
        return None;
    }

    let res = unsafe { VkKeyScanExW(code as u16, hkl) };
    if res == -1 {
        return None;
    }
    let vk = (res as u16) & 0xFF;
    let shift_state = ((res as u16) >> 8) & 0xFF;
    if vk == 0 || vk == 0xFF || shift_state > 1 {
        return None;
    }

    // Reject dead keys on the active layout (bit 31 set) or unmapped virtual keys.
    let mapped = unsafe { MapVirtualKeyExW(vk as u32, MAPVK_VK_TO_CHAR, Some(hkl)) };
    if mapped == 0 || (mapped & 0x8000_0000) != 0 {
        return None;
    }

    let scan = unsafe { MapVirtualKeyExW(vk as u32, MAPVK_VK_TO_VSC, Some(hkl)) } as u16;
    let need_shift = shift_state == 1;
    let mut inputs = Vec::with_capacity(if need_shift { 4 } else { 2 });
    let shift_scan = if need_shift {
        unsafe { MapVirtualKeyExW(0x10, MAPVK_VK_TO_VSC, Some(hkl)) as u16 }
    } else {
        0
    };
    if need_shift {
        inputs.push(key_input(0x10, shift_scan, Default::default()));
    }
    inputs.push(key_input(vk, scan, Default::default()));
    inputs.push(key_input(vk, scan, KEYEVENTF_KEYUP));
    if need_shift {
        inputs.push(key_input(0x10, shift_scan, KEYEVENTF_KEYUP));
    }
    Some(inputs)
}

/// Dispatches a single character's virtual-key sequence (`[down, up]` or
/// `[shift_down, down, up, shift_up]`) with realistic key-hold and Shift-settle gaps so WinUI 3 /
/// RichEditD2DPT never loses Shift state or drops zero-duration pulses, while guaranteeing
/// reverse-order `KEYEVENTF_KEYUP` release of any held key if aborted mid-character.
fn deliver_paced_vk_sequence(
    inputs: &[INPUT],
    is_aborted: impl Fn() -> bool,
    mut send_checked: impl FnMut(&[INPUT]) -> Result<(), String>,
    mut send_release: impl FnMut(&[INPUT]),
    mut sleep_ms: impl FnMut(u64),
) -> Result<(), String> {
    let mut held: Vec<INPUT> = Vec::with_capacity(2);
    let len = inputs.len();

    let release_all = |held: &mut Vec<INPUT>, send_release: &mut dyn FnMut(&[INPUT])| {
        while let Some(rel) = held.pop() {
            send_release(std::slice::from_ref(&rel));
        }
    };

    for (idx, input) in inputs.iter().enumerate() {
        let ki = unsafe { input.Anonymous.ki };
        let is_up = ki.dwFlags.contains(KEYEVENTF_KEYUP);

        if idx > 0 {
            let prev_ki = unsafe { inputs[idx - 1].Anonymous.ki };
            let prev_is_up = prev_ki.dwFlags.contains(KEYEVENTF_KEYUP);
            let delay = if len == 4 && idx == 1 {
                // Shift down -> key down: let WinUI / TSF latch Shift before key press.
                SHIFT_SETTLE_MS
            } else if len == 4 && idx == 3 {
                // Key up -> Shift up: keep Shift latched until key release settles.
                SHIFT_SETTLE_MS
            } else if !prev_is_up && is_up {
                // Key down -> key up: realistic hold pulse so WinUI never drops 0ms taps.
                VK_HOLD_MS
            } else {
                0
            };
            if delay > 0 {
                sleep_ms(delay);
            }
        }

        if !is_up {
            if is_aborted() {
                release_all(&mut held, &mut send_release);
                return Err("aborted".to_string());
            }
            if let Err(err) = send_checked(std::slice::from_ref(input)) {
                release_all(&mut held, &mut send_release);
                return Err(err);
            }
            held.push(key_input(
                ki.wVk.0,
                ki.wScan,
                ki.dwFlags | KEYEVENTF_KEYUP,
            ));
        } else {
            match send_checked(std::slice::from_ref(input)) {
                Ok(()) => {
                    let _ = held.pop();
                }
                Err(err) => {
                    // Always release held keys (including this key-up) even after takeover/abort.
                    release_all(&mut held, &mut send_release);
                    return Err(err);
                }
            }
        }
    }

    Ok(())
}

fn send_paced_vk_sequence(inputs: &[INPUT], guard: &Action<'_>) -> Result<(), String> {
    // The full target was verified before this string started. Typing can
    // resize a field, dirty a title or move focus to the next cell. Keep
    // checking the lease and foreground for every event, including key-up.
    deliver_paced_vk_sequence(
        inputs,
        || guard.is_aborted(),
        |slice| {
            guard.commit(|| {
                let hwnd = unsafe { GetForegroundWindow() }.0 as usize as u64;
                guard.ticket.validate_foreground(hwnd)?;
                deliver(slice, raw_send)
            })
        },
        |slice| {
            let _ = raw_send(slice);
        },
        |ms| thread::sleep(Duration::from_millis(ms)),
    )
}

// Only this already-authorized string may outlive the planning frame. A pause in delivery,
// takeover, lock or foreground change must stop it. Never renew the original multi-step ticket.
fn advance_typing(ticket: &mut Ticket, foreground: u64) -> Result<(), String> {
    if !ticket.fresh() || foreground == 0 || ticket.bound_hwnd != Some(foreground) {
        return Err("typing_interrupted".into());
    }
    ticket.started = Instant::now();
    Ok(())
}

/// Batch literal text in a verified UIA field. Otherwise use per-character typing with
/// native virtual-key injection for standard layout characters
/// (paced key-hold + Shift-settle with 1ms timer resolution) and paced `KEYEVENTF_UNICODE`
/// fallback (22ms/code-unit) for dead keys, accented/non-ASCII characters, and surrogate pairs so
/// Windows 11 WinUI 3 / RichEditD2DPT editors (such as Notepad) never drop, shift-corrupt, or
/// coalesce `VK_PACKET` bursts.
pub fn type_text(
    text: &str,
    action: &Action<'_>,
    foreground: u64,
) -> Result<(), String> {
    action.check_start()?;
    if verified_typing::try_type(text, action, foreground)? {
        return Ok(());
    }
    let mut typing = Ticket::lease(
        action.ticket.id,
        action.ticket.gen,
        1,
        Duration::from_secs(2),
        foreground,
        false,
    );
    let chars: Vec<char> = text.chars().filter(|&c| c != '\r').collect();
    let total_chars = chars.len();
    let hkl = foreground_keyboard_layout();
    let caps_lock_on = unsafe { (GetKeyState(0x14) & 1) != 0 };

    let mut prev_was_vk = false;
    for (idx, &ch) in chars.iter().enumerate() {
        let hwnd = unsafe { GetForegroundWindow() }.0 as usize as u64;
        advance_typing(&mut typing, hwnd)?;
        let guard = &Action {
            guard: action.guard,
            ticket: &typing,
            target_token: None,
        };
        if guard.is_aborted() {
            return Err("aborted".to_string());
        }
        let is_last = idx + 1 == total_chars;
        match ch {
            '\n' => {
                let inputs = line_break_inputs();
                send_paced_vk_sequence(&inputs, guard)?;
                prev_was_vk = true;
                if !is_last {
                    thread::sleep(Duration::from_millis(VK_GAP_MS));
                }
            }
            '\t' => {
                let tab_scan =
                    unsafe { MapVirtualKeyExW(0x09, MAPVK_VK_TO_VSC, Some(hkl)) as u16 };
                let inputs = [
                    key_input(0x09, tab_scan, Default::default()),
                    key_input(0x09, tab_scan, KEYEVENTF_KEYUP),
                ];
                send_paced_vk_sequence(&inputs, guard)?;
                prev_was_vk = true;
                if !is_last {
                    thread::sleep(Duration::from_millis(VK_GAP_MS));
                }
            }
            _ => {
                let vk_inputs = if caps_lock_on && ch.is_alphabetic() {
                    None
                } else {
                    try_vk_inputs(ch, hkl)
                };
                if let Some(char_inputs) = vk_inputs {
                    send_paced_vk_sequence(&char_inputs, guard)?;
                    prev_was_vk = true;
                    if !is_last {
                        thread::sleep(Duration::from_millis(VK_GAP_MS));
                    }
                } else {
                    // When transitioning from a VK key to a VK_PACKET Unicode event, give WinUI 3
                    // an extra settle margin so the preceding VK key-up finishes draining first.
                    if prev_was_vk {
                        thread::sleep(Duration::from_millis(VK_GAP_MS));
                        if guard.is_aborted() {
                            return Err("aborted".to_string());
                        }
                    }
                    let mut buf = [0u16; 2];
                    let units = ch.encode_utf16(&mut buf);
                    for (u_idx, &unit) in units.iter().enumerate() {
                        if u_idx > 0 && guard.is_aborted() {
                            return Err("aborted".to_string());
                        }
                        let unit_inputs = [
                            key_input(0, unit, KEYEVENTF_UNICODE),
                            key_input(0, unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP),
                        ];
                        send_paced_vk_sequence(&unit_inputs, guard)?;
                        thread::sleep(Duration::from_millis(UNICODE_TYPE_PAUSE_MS));
                    }
                    prev_was_vk = false;
                }
            }
        }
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


/// Complete Win32 virtual key parser supporting any keyboard chord (modifiers + key).
pub fn parse_vk(token: &str) -> Option<(u16, bool)> {
    let lower = token.trim().to_ascii_lowercase();
    let t = lower.strip_prefix("vk_").unwrap_or(&lower);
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
    match t {
        "back" if lower == "vk_back" => Some(normal(0x08)),
        "menu" if lower == "vk_menu" => Some(normal(0xA4)),
        "multiply" => Some(normal(0x6A)),
        "add" => Some(normal(0x6B)),
        "subtract" => Some(normal(0x6D)),
        "decimal" => Some(normal(0x6E)),
        "divide" => Some(extended(0x6F)),
        name if name.starts_with("numpad") && name.len() == 7 => name[6..]
            .parse::<u16>()
            .ok()
            .map(|digit| normal(0x60 + digit)),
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
        "plus" | "+" | "=" | "equals" | "equal" | "oem_plus" => Some(normal(0xBB)),
        "minus" | "-" | "dash" | "oem_minus" => Some(normal(0xBD)),
        "comma" | "," => Some(normal(0xBC)),
        "period" | "." | "dot" => Some(normal(0xBE)),
        "slash" | "/" | "oem_2" => Some(normal(0xBF)),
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

fn parse_chord(chord: &str) -> Result<Vec<(u16, bool)>, String> {
    parse_chord_with_layout(chord, |symbol| unsafe {
        VkKeyScanExW(symbol as u16, foreground_keyboard_layout())
    })
}

fn parse_chord_with_layout(
    chord: &str,
    lookup: impl Fn(char) -> i16,
) -> Result<Vec<(u16, bool)>, String> {
    let mut keys: Vec<(u16, bool)> = Vec::new();
    let mut rest = chord.trim();
    loop {
        let (part, tail) = if rest == "+" {
            (rest, None)
        } else if let Some((head, tail)) = rest.split_once('+') {
            (head, Some(tail.trim()))
        } else {
            (rest, None)
        };
        // Literal symbols can require Shift on the foreground layout. Never synthesize
        // Ctrl or Alt, or silently substitute a keypad operator in a shortcut.
        let part = part.trim();
        let key = if part == "*" || (keys.is_empty() && (part == "+" || part.eq_ignore_ascii_case("plus"))) {
            let mapped = lookup(if part == "*" { '*' } else { '+' }) as u16;
            let vk = mapped & 0xFF;
            if mapped >> 8 > 1 || vk == 0 || (0x60..=0x6F).contains(&vk) {
                return Err("unknown_key".into());
            }
            if mapped >> 8 == 1 && !keys.iter().any(|key| matches!(key.0, 0xA0 | 0xA1)) {
                keys.push((0xA0, false));
            }
            (vk, false)
        } else {
            parse_vk(part).ok_or("unknown_key")?
        };
        if keys.len() >= 5 || keys.contains(&key)
            || (tail.is_some() && !matches!(key.0, 0xA0..=0xA5 | 0x5B | 0x5C))
        {
            return Err("invalid_chord".into());
        }
        keys.push(key);
        match tail {
            Some(next) => rest = next,
            None => return Ok(keys),
        }
    }
}

pub fn press_chord(chord: &str, guard: &Action<'_>) -> Result<(), String> {
    guard.check_start()?;
    let keys = parse_chord(chord)?;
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
    guard.send(&events, Some(Input::press(&keys)))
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

pub fn active_window_info() -> (u64, String, String) {
    let hwnd = unsafe { GetForegroundWindow() };
    if hwnd.0.is_null() {
        return (0, String::new(), String::new());
    }
    (
        hwnd.0 as usize as u64,
        if privacy::frame::notification(hwnd) {
            String::new()
        } else {
            window_title(hwnd)
        },
        process_name_for_hwnd(hwnd),
    )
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
        // Task View leaves windows from other virtual desktops marked visible.
        // They are not candidates for voice focus, transcription hints or planner context.
        let mut cloaked = 0u32;
        if DwmGetWindowAttribute(
            hwnd,
            DWMWA_CLOAKED,
            std::ptr::addr_of_mut!(cloaked).cast(),
            std::mem::size_of::<u32>() as u32,
        )
        .is_ok()
            && cloaked != 0
        {
            return BOOL(1);
        }
        let mut pid = 0;
        if GetWindowThreadProcessId(hwnd, Some(&mut pid)) == 0 || pid == 0 {
            return BOOL(1);
        }
        if privacy::frame::notification(hwnd) {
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

fn window_info_from_hwnd(hwnd: HWND) -> Result<WindowInfo, String> {
    if hwnd.0.is_null() || !unsafe { IsWindow(Some(hwnd)).as_bool() } {
        return Err("window not found".into());
    }
    let mut pid = 0u32;
    unsafe {
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
    }
    let title = window_title(hwnd);
    let process = process_name_for_hwnd(hwnd);
    if !privacy::permitted(&title, &process) || !privacy::shareable(hwnd) {
        return Err(privacy::BLOCKED.into());
    }
    let mut rect = RECT::default();
    let _ = unsafe { GetWindowRect(hwnd, &mut rect) };
    let w = (rect.right - rect.left).max(0);
    let h = (rect.bottom - rect.top).max(0);
    let monitors = enumerate_monitors();
    let monitor_index = monitor_for_rect(&monitors, rect.left, rect.top, w, h);
    let fg = unsafe { GetForegroundWindow() };
    let minimized = unsafe { IsIconic(hwnd).as_bool() };
    Ok(WindowInfo {
        pid,
        hwnd: hwnd.0 as usize as u64,
        title,
        process,
        x: rect.left,
        y: rect.top,
        width: w,
        height: h,
        monitor_index,
        focused: fg == hwnd,
        minimized,
    })
}

// While attached, a hung foreign GUI thread can also block the user's keyboard.
// Mark the whole interval including attach/detach so a timeout during any of
// these calls recycles the helper immediately. Drop also covers early errors.
struct AttachedInput<'a> {
    current: u32,
    threads: [u32; 2],
    progress: &'a WindowCall,
}

impl Drop for AttachedInput<'_> {
    fn drop(&mut self) {
        for tid in self.threads.into_iter().rev().filter(|&tid| tid != 0) {
            unsafe { let _ = AttachThreadInput(self.current, tid, false); }
        }
        self.progress.detached();
    }
}

/// Brings `hwnd` reliably to the foreground, falling back to `AttachThreadInput` +
/// `BringWindowToTop` + `SetForegroundWindow` when Windows' foreground lock resists.
unsafe fn force_foreground_window(hwnd: HWND, guard: &Action<'_>, progress: &WindowCall) -> Result<bool, String> {
    if IsIconic(hwnd).as_bool() {
        guard.check_step()?;
        let _ = ShowWindow(hwnd, SW_RESTORE);
    }
    guard.check_step()?;
    let _ = SetForegroundWindow(hwnd);
    if GetForegroundWindow() == hwnd {
        return Ok(true);
    }

    let fg = GetForegroundWindow();
    let cur_tid = GetCurrentThreadId();
    let fg_tid = if !fg.0.is_null() {
        GetWindowThreadProcessId(fg, None)
    } else {
        0
    };
    let target_tid = GetWindowThreadProcessId(hwnd, None);

    guard.check_step()?;
    progress.enter()?;
    let mut attached = AttachedInput { current: cur_tid, threads: [0; 2], progress };
    for (index, tid) in [fg_tid, target_tid].into_iter().enumerate() {
        if tid != 0 && tid != cur_tid && !attached.threads.contains(&tid) {
            guard.check_step()?;
            if AttachThreadInput(cur_tid, tid, true).as_bool() {
                attached.threads[index] = tid;
            }
        }
    }
    if attached.threads == [0; 2] {
        progress.detached();
    }
    guard.check_step()?;
    let _ = BringWindowToTop(hwnd);
    if !IsIconic(hwnd).as_bool() {
        guard.check_step()?;
        let _ = ShowWindow(hwnd, SW_SHOW);
    }
    guard.check_step()?;
    let _ = SetWindowPos(hwnd, Some(HWND_TOP), 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
    guard.check_step()?;
    let _ = SetForegroundWindow(hwnd);
    Ok(GetForegroundWindow() == hwnd)
}

pub fn focus_window(
    query: Option<&str>,
    hwnd_opt: Option<i64>,
    guard: &Action<'_>,
    progress: &WindowCall,
) -> Result<WindowInfo, String> {
    guard.check_start()?;
    let target_hwnd = if let Some(h) = hwnd_opt.filter(|&h| h > 0) {
        let candidate = HWND(h as usize as *mut std::ffi::c_void);
        let _ = window_info_from_hwnd(candidate)?;
        candidate
    } else if let Some(q) = query {
        let needle = q.trim().to_lowercase();
        if needle.is_empty() {
            return Err("empty window query".into());
        }
        let mut matches: Vec<WindowInfo> = list_windows()
            .into_iter()
            .filter(|w| {
                w.title.to_lowercase().contains(&needle)
                    || w.process.to_lowercase().contains(&needle)
            })
            .collect();
        if matches.is_empty() {
            return Err(format!("no window matching \"{q}\""));
        }
        matches.sort_by_key(|w| (w.minimized, !w.focused));
        HWND(matches.remove(0).hwnd as usize as *mut std::ffi::c_void)
    } else {
        return Err("hwnd or query required".into());
    };

    let focused = unsafe { force_foreground_window(target_hwnd, guard, progress) }?;
    let mut info = window_info_from_hwnd(target_hwnd)?;
    info.focused = focused || unsafe { GetForegroundWindow() == target_hwnd };
    Ok(info)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WindowLayout {
    Left,
    Right,
    TopHalf,
    BottomHalf,
    TopLeft,
    TopRight,
    BottomLeft,
    BottomRight,
    Center,
    Maximize,
    Minimize,
    Restore,
    MoveMonitor,
}

impl WindowLayout {
    pub fn parse(raw: &str) -> Result<Self, String> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "left" | "left_half" => Ok(Self::Left),
            "right" | "right_half" => Ok(Self::Right),
            "top_half" | "top" => Ok(Self::TopHalf),
            "bottom_half" | "bottom" => Ok(Self::BottomHalf),
            "top_left" => Ok(Self::TopLeft),
            "top_right" => Ok(Self::TopRight),
            "bottom_left" => Ok(Self::BottomLeft),
            "bottom_right" => Ok(Self::BottomRight),
            "center" => Ok(Self::Center),
            "maximize" | "max" => Ok(Self::Maximize),
            "minimize" | "min" => Ok(Self::Minimize),
            "restore" => Ok(Self::Restore),
            "move_monitor" => Ok(Self::MoveMonitor),
            other => Err(format!("unsupported window layout '{other}'")),
        }
    }
}

/// Computes the exact target window rect inside a monitor's work area (`rcWork`), respecting
/// taskbars and negative multi-monitor coordinates. Returns `None` for show-state-only commands
/// (`maximize`, `minimize`, `restore`).
pub fn compute_arranged_rect(
    layout: WindowLayout,
    work: WorkRect,
    current_rect: Option<WorkRect>,
) -> Option<RectDto> {
    let w = (work.right - work.left).max(1);
    let h = (work.bottom - work.top).max(1);
    let half_w = w / 2;
    let half_h = h / 2;

    match layout {
        WindowLayout::Left => Some(RectDto {
            x: work.left,
            y: work.top,
            width: half_w.max(1),
            height: h,
        }),
        WindowLayout::Right => Some(RectDto {
            x: work.left + half_w,
            y: work.top,
            width: (w - half_w).max(1),
            height: h,
        }),
        WindowLayout::TopHalf => Some(RectDto {
            x: work.left,
            y: work.top,
            width: w,
            height: half_h.max(1),
        }),
        WindowLayout::BottomHalf => Some(RectDto {
            x: work.left,
            y: work.top + half_h,
            width: w,
            height: (h - half_h).max(1),
        }),
        WindowLayout::TopLeft => Some(RectDto {
            x: work.left,
            y: work.top,
            width: half_w.max(1),
            height: half_h.max(1),
        }),
        WindowLayout::TopRight => Some(RectDto {
            x: work.left + half_w,
            y: work.top,
            width: (w - half_w).max(1),
            height: half_h.max(1),
        }),
        WindowLayout::BottomLeft => Some(RectDto {
            x: work.left,
            y: work.top + half_h,
            width: half_w.max(1),
            height: (h - half_h).max(1),
        }),
        WindowLayout::BottomRight => Some(RectDto {
            x: work.left + half_w,
            y: work.top + half_h,
            width: (w - half_w).max(1),
            height: (h - half_h).max(1),
        }),
        WindowLayout::Center => {
            let cw = ((w as i64 * 3) / 4).clamp(320.min(w as i64), w as i64) as i32;
            let ch = ((h as i64 * 4) / 5).clamp(240.min(h as i64), h as i64) as i32;
            Some(RectDto {
                x: work.left + (w - cw) / 2,
                y: work.top + (h - ch) / 2,
                width: cw,
                height: ch,
            })
        }
        WindowLayout::MoveMonitor => {
            let (cw, ch) = match current_rect {
                Some(cur) => {
                    let raw_w = (cur.right - cur.left).max(200);
                    let raw_h = (cur.bottom - cur.top).max(160);
                    (raw_w.min(w), raw_h.min(h))
                }
                None => (((w as i64 * 3) / 4) as i32, ((h as i64 * 4) / 5) as i32),
            };
            Some(RectDto {
                x: work.left + (w - cw) / 2,
                y: work.top + (h - ch) / 2,
                width: cw.max(1),
                height: ch.max(1),
            })
        }
        WindowLayout::Maximize | WindowLayout::Minimize | WindowLayout::Restore => None,
    }
}

pub fn arrange_window(
    hwnd_opt: Option<i64>,
    layout_str: &str,
    monitor_index: Option<i32>,
    guard: &Action<'_>,
) -> Result<serde_json::Value, String> {
    guard.check_start()?;
    let layout = WindowLayout::parse(layout_str)?;
    let target_hwnd = match hwnd_opt {
        Some(h) if h > 0 => HWND(h as usize as *mut std::ffi::c_void),
        _ => unsafe { GetForegroundWindow() },
    };
    let info = window_info_from_hwnd(target_hwnd)?;

    let layouts = enumerate_monitor_layouts();
    if layouts.is_empty() {
        return Err("no monitors available".into());
    }
    let target_mon_idx = match monitor_index {
        Some(idx) if idx >= 0 && (idx as usize) < layouts.len() => idx as usize,
        Some(_) => return Err("monitor_index out of range".into()),
        None => info.monitor_index.min(layouts.len() - 1),
    };
    let work = layouts[target_mon_idx].work;
    let cur = WorkRect {
        left: info.x,
        top: info.y,
        right: info.x.saturating_add(info.width),
        bottom: info.y.saturating_add(info.height),
    };
    let desired_rect = compute_arranged_rect(layout, work, Some(cur));

    guard.check_step()?;
    unsafe {
        match layout {
            WindowLayout::Minimize => {
                let _ = ShowWindow(target_hwnd, SW_MINIMIZE);
            }
            WindowLayout::Restore => {
                let _ = ShowWindow(target_hwnd, SW_RESTORE);
            }
            WindowLayout::Maximize => {
                if target_mon_idx != info.monitor_index {
                    let _ = ShowWindow(target_hwnd, SW_RESTORE);
                    let w = (work.right - work.left).max(1);
                    let h = (work.bottom - work.top).max(1);
                    guard.check_step()?;
                    let _ = SetWindowPos(
                        target_hwnd,
                        None,
                        work.left,
                        work.top,
                        w,
                        h,
                        SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED,
                    );
                }
                guard.check_step()?;
                let _ = ShowWindow(target_hwnd, SW_MAXIMIZE);
            }
            _ => {
                if let Some(rect) = desired_rect {
                    let _ = ShowWindow(target_hwnd, SW_RESTORE);
                    guard.check_step()?;
                    SetWindowPos(
                        target_hwnd,
                        None,
                        rect.x,
                        rect.y,
                        rect.width,
                        rect.height,
                        SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED,
                    )
                    .map_err(|_| "SetWindowPos failed".to_string())?;
                }
            }
        }
    }

    // Crossing monitors with different DPI scales can trigger Per-Monitor DPI v2 WM_DPICHANGED
    // rescaling right after the first SetWindowPos. Wait ~15ms and re-apply the exact target rect.
    if target_mon_idx != info.monitor_index {
        if let Some(rect) = desired_rect {
            thread::sleep(Duration::from_millis(15));
            guard.check_step()?;
            unsafe {
                SetWindowPos(
                    target_hwnd,
                    None,
                    rect.x,
                    rect.y,
                    rect.width,
                    rect.height,
                    SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED,
                )
                .map_err(|_| "SetWindowPos failed".to_string())?;
            }
        }
    }

    let updated = window_info_from_hwnd(target_hwnd).unwrap_or(info);
    let final_rect = desired_rect.unwrap_or(RectDto {
        x: updated.x,
        y: updated.y,
        width: updated.width,
        height: updated.height,
    });
    Ok(json!({
        "arranged": true,
        "hwnd": updated.hwnd,
        "layout": layout_str.trim().to_ascii_lowercase(),
        "monitor_index": target_mon_idx,
        "rect": final_rect,
        "title": updated.title,
        "process": updated.process,
    }))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidatedLaunch {
    pub normalized_target: String,
    pub shell_target: String,
    pub kind: &'static str,
}

// Resolve a display name against installed Start menu entries. Never pass a model's
// text to the shell as a command, file path, shortcut path or protocol handler.
fn find_shortcuts(dir: &Path, name: &str, depth: u8, matches: &mut Vec<PathBuf>) {
    use std::os::windows::fs::MetadataExt;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let Ok(meta) = entry.metadata() else { continue };
        if meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
            continue;
        }
        let path = entry.path();
        if meta.is_dir() && depth > 0 {
            find_shortcuts(&path, name, depth - 1, matches);
        } else if meta.is_file()
            && path.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("lnk"))
            && path.file_stem().and_then(|stem| stem.to_str())
                .is_some_and(|stem| stem.to_lowercase() == name)
        {
            matches.push(path);
        }
        if matches.len() > 1 {
            break;
        }
    }
}

const APP_NOT_FOUND: &str = "app not found in Start menu";
const APP_AMBIGUOUS: &str = "ambiguous app name";

fn safe_app_name(name: &str) -> bool {
    name.len() <= 120 && name.starts_with(char::is_alphanumeric)
        && name.chars().all(|c| c.is_alphanumeric() || matches!(c, ' ' | '-' | '_' | '+'))
}

fn resolve_app(name: &str, roots: &[PathBuf]) -> Result<String, String> {
    if !safe_app_name(name) {
        return Err("unsupported or unsafe launch target".into());
    }
    let mut shortcuts = std::collections::HashMap::new();
    for root in roots {
        let mut matches = Vec::new();
        find_shortcuts(root, name, 5, &mut matches);
        for path in matches {
            // Start merges matching relative paths, with the user's shortcut first.
            let relative = path.strip_prefix(root).ok().and_then(Path::to_str)
                .ok_or("invalid shortcut path")?;
            shortcuts.entry(relative.to_lowercase()).or_insert(path);
        }
    }
    let mut paths = shortcuts.into_values();
    let path = paths.next().ok_or(APP_NOT_FOUND)?;
    if paths.next().is_some() {
        return Err(APP_AMBIGUOUS.into());
    }
    path.into_os_string().into_string().map_err(|_| "invalid shortcut path".into())
}

fn start_menu_roots() -> Vec<PathBuf> {
    let mut roots = Vec::new();
    for folder in [CSIDL_PROGRAMS, CSIDL_COMMON_PROGRAMS] {
        let mut path = [0u16; 260];
        let result = unsafe {
            SHGetFolderPathW(
                None,
                folder as i32,
                None,
                SHGFP_TYPE_CURRENT.0 as u32,
                &mut path,
            )
        };
        if result.is_err() {
            continue;
        }
        let len = path.iter().position(|&c| c == 0).unwrap_or(path.len());
        let programs = String::from_utf16_lossy(&path[..len]);
        if !Path::new(&programs).is_absolute() {
            continue;
        }
        roots.push(PathBuf::from(programs));
    }
    roots
}
fn validate_launch_target(raw: &str, roots: &[PathBuf]) -> Result<ValidatedLaunch, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 2048 {
        return Err("invalid launch target".into());
    }
    if trimmed.chars().any(|c| c.is_control()) {
        return Err("control characters forbidden in launch target".into());
    }

    let lower = trimmed.to_ascii_lowercase();

    // 1. Safe HTTP / HTTPS URLs.
    if lower.starts_with("https://") || lower.starts_with("http://") {
        let rest = if lower.starts_with("https://") {
            &trimmed[8..]
        } else {
            &trimmed[7..]
        };
        let host = rest.split(['/', '?', '#']).next().unwrap_or("");
        if host.is_empty() || host.starts_with('.') {
            return Err("invalid url host".into());
        }
        if trimmed.chars().any(|c| {
            c.is_whitespace()
                || matches!(c, '"' | '\'' | '<' | '>' | '`' | '{' | '}' | '|' | '\\' | '^')
        }) {
            return Err("unsafe characters in url".into());
        }
        return Ok(ValidatedLaunch {
            normalized_target: trimmed.to_string(),
            shell_target: trimmed.to_string(),
            kind: "url",
        });
    }

    let shell_target = resolve_app(&trimmed.to_lowercase(), roots)?;
    Ok(ValidatedLaunch {
        normalized_target: lower,
        shell_target,
        kind: "app",
    })
}

pub fn launch_app(target: &str, guard: &Action<'_>, progress: &WindowCall) -> Result<serde_json::Value, String> {
    guard.check_start()?;
    let roots = start_menu_roots();
    let spec = match validate_launch_target(target, &roots) {
        Ok(spec) => spec,
        Err(e) if e == APP_NOT_FOUND => return apps_folder::launch(target.trim(), &roots, guard, progress),
        Err(e) if e == APP_AMBIGUOUS => return apps_folder::suggestions(target.trim()),
        Err(e) => return Err(e),
    };
    launch_shell_target(spec, guard, progress)
}

fn launch_shell_target(spec: ValidatedLaunch, guard: &Action<'_>, progress: &WindowCall) -> Result<serde_json::Value, String> {
    let wide_target: Vec<u16> = spec
        .shell_target
        .encode_utf16()
        .chain(std::iter::once(0))
        .collect();

    guard.commit(|| unsafe {
        progress.enter()?;
        let res = ShellExecuteW(
            None,
            w!("open"),
            PCWSTR(wide_target.as_ptr()),
            PCWSTR::null(),
            PCWSTR::null(),
            SW_SHOWNORMAL,
        );
        if (res.0 as isize) <= 32 {
            return Err(format!("ShellExecuteW failed ({})", res.0 as isize));
        }
        Ok(())
    })?;

    Ok(json!({
        "launched": true,
        "target": spec.normalized_target,
        "resolved": spec.shell_target,
        "kind": spec.kind,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_navigation_and_zoom_chords_can_follow_focus_through_reflow() {
        let button = crate::uia::Node {
            role: "button",
            runtime: Some(12),
            focused: true,
            ..Default::default()
        };
        let checks_region = |chord| {
            let keys =
                parse_chord_with_layout(chord, |_| panic!("unexpected layout lookup")).unwrap();
            Input::press(&keys).needs_region(&button, &button)
        };
        for chord in [
            "enter", "return", "ret", "space", "spacebar", "ctrl+enter", "shift+space",
            "delete", "backspace", "a", "ctrl+x", "shift+delete", "ctrl+tab", "alt+left",
            "ctrl+shift+0", "shift+home", "0", "minus",
        ] {
            assert!(checks_region(chord), "{chord}");
        }
        for chord in [
            "tab", "shift+tab", "left", "right", "up", "down", "home", "end", "pageup",
            "pagedown", "esc", "ctrl+plus", "ctrl++", "ctrl+minus", "ctrl+0",
        ] {
            assert!(!checks_region(chord), "{chord}");
        }
    }

    #[test]
    fn approved_multi_click_is_one_batch_and_partial_delivery_only_releases() {
        for count in 1..=3 {
            let inputs = click_batch(12, 14, None, count);
            for click in inputs.chunks_exact(2) {
                let down = unsafe { click[0].Anonymous.mi };
                assert!(down.dwFlags.contains(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE));
                assert_eq!((down.dx, down.dy), (12, 14));
            }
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
    fn operator_keys_and_chords_are_one_batch() {
        for (name, key) in [
            ("VK_MULTIPLY", (0x6A, false)),
            ("VK_ADD", (0x6B, false)),
            ("VK_SUBTRACT", (0x6D, false)),
            ("VK_DIVIDE", (0x6F, true)),
            ("-", (0xBD, false)),
            ("/", (0xBF, false)),
            ("VK_OEM_2", (0xBF, false)),
        ] {
            assert_eq!(parse_chord(name), Ok(vec![key]));
        }
        assert_eq!(parse_chord("ctrl++"), Ok(vec![(0xA2, false), (0xBB, false)]));
        assert_eq!(parse_chord("ctrl+/"), Ok(vec![(0xA2, false), (0xBF, false)]));
        assert_eq!(parse_chord("shift+/"), Ok(vec![(0xA0, false), (0xBF, false)]));
        assert_eq!(parse_chord("ctrl+slash"), parse_chord("ctrl+/"));
        assert_eq!(parse_chord("shift+slash"), parse_chord("shift+/"));
        let layout = |symbol| if symbol == '*' { 0x138 } else { 0x1BB };
        assert_eq!(parse_chord_with_layout("*", layout), Ok(vec![(0xA0, false), (0x38, false)]));
        assert_eq!(parse_chord_with_layout("+", layout), Ok(vec![(0xA0, false), (0xBB, false)]));
        assert_eq!(parse_chord_with_layout("*", |_| 0xDC), Ok(vec![(0xDC, false)]));
        assert!(parse_chord_with_layout("*", |_| -1).is_err());
        assert_eq!(parse_vk("VK_NUMPAD8"), Some((0x68, false)));
        assert_eq!(parse_vk("VK_DECIMAL"), Some((0x6E, false)));
        for invalid in ["", "ctrl+", "ctrl++r", "ctrl+ctrl+x", "r+enter", "ctrl+unknown"] {
            assert!(parse_chord(invalid).is_err());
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
    fn cursor_speed_parsing_and_fast_budget() {
        assert_eq!(CursorSpeed::parse(Some("slow")), CursorSpeed::Slow);
        assert_eq!(CursorSpeed::parse(Some("normal")), CursorSpeed::Normal);
        assert_eq!(CursorSpeed::parse(Some("instant")), CursorSpeed::Instant);
        assert_eq!(CursorSpeed::parse(None), CursorSpeed::Fast);

        let (steps, delay) = CursorSpeed::Fast.steps_and_delay(1200.0);
        assert!((3..=8).contains(&steps));
        assert!((2..=3).contains(&delay));
        assert!(steps as u64 * delay <= 24);
    }

    #[test]
    fn arrange_window_work_area_math_handles_taskbar_and_negative_monitors() {
        // Secondary left monitor with negative X and bottom taskbar (40px)
        let work = WorkRect {
            left: -1920,
            top: 0,
            right: 0,
            bottom: 1040,
        };
        assert_eq!(
            compute_arranged_rect(WindowLayout::Left, work, None),
            Some(RectDto {
                x: -1920,
                y: 0,
                width: 960,
                height: 1040
            })
        );
        assert_eq!(
            compute_arranged_rect(WindowLayout::Right, work, None),
            Some(RectDto {
                x: -960,
                y: 0,
                width: 960,
                height: 1040
            })
        );
        assert_eq!(
            compute_arranged_rect(WindowLayout::TopHalf, work, None),
            Some(RectDto {
                x: -1920,
                y: 0,
                width: 1920,
                height: 520
            })
        );
        assert_eq!(
            compute_arranged_rect(WindowLayout::BottomHalf, work, None),
            Some(RectDto {
                x: -1920,
                y: 520,
                width: 1920,
                height: 520
            })
        );
        // Move oversized window to smaller monitor clamps dimensions and centers
        let cur = WorkRect {
            left: 0,
            top: 0,
            right: 2560,
            bottom: 1400,
        };
        assert_eq!(
            compute_arranged_rect(WindowLayout::MoveMonitor, work, Some(cur)),
            Some(RectDto {
                x: -1920,
                y: 0,
                width: 1920,
                height: 1040
            })
        );
        // Move smaller window preserves size and centers inside work area
        let small = WorkRect {
            left: 100,
            top: 100,
            right: 900,
            bottom: 700,
        };
        assert_eq!(
            compute_arranged_rect(WindowLayout::MoveMonitor, work, Some(small)),
            Some(RectDto {
                x: -1920 + (1920 - 800) / 2,
                y: (1040 - 600) / 2,
                width: 800,
                height: 600
            })
        );
        // ShowWindow-only layouts return None
        assert_eq!(compute_arranged_rect(WindowLayout::Maximize, work, None), None);
        assert_eq!(compute_arranged_rect(WindowLayout::Minimize, work, None), None);
        assert_eq!(compute_arranged_rect(WindowLayout::Restore, work, None), None);
        assert!(WindowLayout::parse("invalid_tile").is_err());
    }

    #[test]
    fn desktop_helpers_can_identify_their_own_input() {
        // Windows process ids are multiples of four. Neighbouring helpers need distinct tags.
        assert_ne!(input_tag(44), input_tag(48));
        for pid in [4, 44, 48, std::process::id(), u32::MAX & !3] {
            let tag = input_tag(pid);
            assert_eq!(tag as u64 >> 32, 0, "tag {tag:#x} must survive 32-bit mouse truncation");
            assert_eq!(tag >> 24, 0x44);
        }
        assert!(is_own_injection(injection_tag(), true));
        assert!(!is_own_injection(injection_tag(), false), "physical input never passes as own");
        assert!(!is_own_injection(input_tag(std::process::id() + 4), true));
        let mouse = mouse_input(0, 0, 0, MOUSEEVENTF_MOVE);
        assert_eq!(unsafe { mouse.Anonymous.mi.dwExtraInfo }, injection_tag());
    }

    // Struct checks cannot catch what Windows changes between SendInput and the hook.
    // Send real tagged input through real low-level hooks and classify what they receive.
    // The probe hooks swallow the events, so the cursor and focused app never see them.
    #[test]
    fn real_hooks_recognise_own_mouse_and_key_input() {
        if std::env::var("DUDAN_REAL_DESKTOP_TEST").as_deref() != Ok("1") {
            eprintln!("SKIPPED real hook check: requires DUDAN_REAL_DESKTOP_TEST=1 on a disposable desktop");
            return;
        }

        use std::sync::atomic::AtomicUsize;
        use std::sync::mpsc;
        use windows::Win32::Foundation::{LRESULT, WPARAM};
        use windows::Win32::System::LibraryLoader::GetModuleHandleW;
        use windows::Win32::UI::Input::KeyboardAndMouse::KEYBD_EVENT_FLAGS;
        use windows::Win32::UI::WindowsAndMessaging::{
            CallNextHookEx, GetMessageW, PostThreadMessageW, SetWindowsHookExW,
            UnhookWindowsHookEx, KBDLLHOOKSTRUCT, LLKHF_INJECTED, LLMHF_INJECTED, MSG,
            MSLLHOOKSTRUCT, WH_KEYBOARD_LL, WH_MOUSE_LL, WM_QUIT,
        };

        const PROBE_VK: u32 = 0x87; // F24 has no default action in Windows.
        static MOUSE_EXTRA: AtomicUsize = AtomicUsize::new(0);
        static LEGACY_EXTRA: AtomicUsize = AtomicUsize::new(0);
        static MOUSE_OWN: AtomicBool = AtomicBool::new(false);
        static KEY_OWN: AtomicBool = AtomicBool::new(false);
        static KEY_SEEN: AtomicBool = AtomicBool::new(false);

        unsafe extern "system" fn mouse_probe(code: i32, w: WPARAM, l: LPARAM) -> LRESULT {
            if code >= 0 {
                let ms = &*(l.0 as *const MSLLHOOKSTRUCT);
                let injected = (ms.flags & LLMHF_INJECTED) != 0;
                let low = ms.dwExtraInfo as u32;
                if injected && low == injection_tag() as u32 {
                    MOUSE_OWN.store(is_own_injection(ms.dwExtraInfo, injected), Ordering::SeqCst);
                    MOUSE_EXTRA.store(ms.dwExtraInfo, Ordering::SeqCst);
                    return LRESULT(1);
                }
                if injected && low == std::process::id() {
                    LEGACY_EXTRA.store(ms.dwExtraInfo, Ordering::SeqCst);
                    return LRESULT(1);
                }
            }
            CallNextHookEx(None, code, w, l)
        }

        unsafe extern "system" fn key_probe(code: i32, w: WPARAM, l: LPARAM) -> LRESULT {
            if code >= 0 {
                let kb = &*(l.0 as *const KBDLLHOOKSTRUCT);
                let injected = (kb.flags & LLKHF_INJECTED).0 != 0;
                if injected && kb.vkCode == PROBE_VK && kb.dwExtraInfo as u32 == injection_tag() as u32 {
                    KEY_OWN.store(is_own_injection(kb.dwExtraInfo, injected), Ordering::SeqCst);
                    KEY_SEEN.store(true, Ordering::SeqCst);
                    return LRESULT(1);
                }
            }
            CallNextHookEx(None, code, w, l)
        }

        let (ready, hooked) = mpsc::channel();
        let pump = thread::spawn(move || unsafe {
            let module = GetModuleHandleW(None).ok().map(Into::into);
            let mouse = SetWindowsHookExW(WH_MOUSE_LL, Some(mouse_probe), module, 0).unwrap();
            let key = SetWindowsHookExW(WH_KEYBOARD_LL, Some(key_probe), module, 0).unwrap();
            ready.send(GetCurrentThreadId()).unwrap();
            let mut msg = MSG::default();
            while GetMessageW(&mut msg, None, 0, 0).as_bool() {}
            let _ = UnhookWindowsHookEx(mouse);
            let _ = UnhookWindowsHookEx(key);
        });
        let pump_thread = hooked.recv_timeout(Duration::from_secs(5)).unwrap();

        // A zero-distance move never reaches low-level hooks. The probe swallows this one.
        let mut legacy = mouse_input(1, 0, 0, MOUSEEVENTF_MOVE);
        legacy.Anonymous.mi.dwExtraInfo =
            ((0x4455_4441_u64 << 32) | u64::from(std::process::id())) as usize;
        let inputs = [
            mouse_input(1, 0, 0, MOUSEEVENTF_MOVE),
            key_input(PROBE_VK as u16, 0, KEYBD_EVENT_FLAGS(0)),
            key_input(PROBE_VK as u16, 0, KEYEVENTF_KEYUP),
            legacy,
        ];
        let sent = unsafe { SendInput(&inputs, std::mem::size_of::<INPUT>() as i32) };
        let deadline = Instant::now() + Duration::from_secs(3);
        while sent > 0
            && Instant::now() < deadline
            && (MOUSE_EXTRA.load(Ordering::SeqCst) == 0 || !KEY_SEEN.load(Ordering::SeqCst))
        {
            thread::sleep(Duration::from_millis(10));
        }
        unsafe {
            let _ = PostThreadMessageW(pump_thread, WM_QUIT, WPARAM(0), LPARAM(0));
        }
        pump.join().unwrap();

        if sent == 0 {
            // A locked or non-interactive session refuses injection. Nothing was proven.
            eprintln!("SKIPPED real hook check: SendInput was refused by this session");
            return;
        }
        eprintln!(
            "hook saw own mouse tag {:#x}; a 64-bit tag {:#x} arrived as {:#x}",
            MOUSE_EXTRA.load(Ordering::SeqCst),
            (0x4455_4441_u64 << 32) | u64::from(std::process::id()),
            LEGACY_EXTRA.load(Ordering::SeqCst),
        );
        assert_ne!(MOUSE_EXTRA.load(Ordering::SeqCst), 0, "mouse hook never saw the injected move");
        assert!(MOUSE_OWN.load(Ordering::SeqCst), "own mouse input was classified as foreign");
        assert!(KEY_SEEN.load(Ordering::SeqCst), "keyboard hook never saw the injected key");
        assert!(KEY_OWN.load(Ordering::SeqCst), "own key input was classified as foreign");
    }

    #[test]
    fn exact_start_menu_name_only_and_ambiguous_names_fail_closed() {
        let dir = std::env::temp_dir().join(format!("dudan-launch-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let group = dir.join("Utilities");
        std::fs::create_dir(&group).unwrap();
        let shortcut = group.join("Paper Kite.lnk");
        std::fs::write(&shortcut, []).unwrap();
        std::fs::write(dir.join("Paper Kite.exe"), []).unwrap();
        let roots = std::slice::from_ref(&dir);
        assert_eq!(validate_launch_target("Paper KITE", roots).unwrap().shell_target, shortcut.to_str().unwrap());
        for invalid in ["paper", "paper kite.lnk", "../paper kite", "paper kite;run", "paper kite.exe"] {
            assert!(resolve_app(invalid, roots).is_err());
        }
        std::fs::write(dir.join("Paper Kite.lnk"), []).unwrap();
        assert_eq!(resolve_app("paper kite", roots).unwrap_err(), "ambiguous app name");
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn start_menu_merges_the_same_relative_shortcut_and_prefers_the_user_entry() {
        let dir = std::env::temp_dir().join(format!("dudan-merged-launch-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let roots = [dir.join("User"), dir.join("Common")];
        let user = roots[0].join("Utilities").join("Paper Kite.lnk");
        let common = roots[1].join("utilities").join("Paper Kite.LNK");
        for path in [&user, &common] {
            std::fs::create_dir_all(path.parent().unwrap()).unwrap();
            std::fs::write(path, []).unwrap();
        }
        assert_eq!(resolve_app("paper kite", &roots).unwrap(), user.to_str().unwrap());
        std::fs::write(roots[1].join("Paper Kite.lnk"), []).unwrap();
        assert_eq!(resolve_app("paper kite", &roots).unwrap_err(), "ambiguous app name");
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn launch_app_safety_validation_allows_safe_targets_and_rejects_injection() {
        for safe in [
            "https://github.com/MajesteitBart/dudan/pulls?state=open&sort=updated",
            "http://localhost:3000/test",
            "https://example.org/collections?q=timber",
        ] {
            assert!(
                validate_launch_target(safe, &[]).is_ok(),
                "expected '{safe}' to be allowed"
            );
        }

        for dangerous in [
            "",
            "   ",
            "ms-settings:",
            "cmd.exe",
            "cmd",
            "powershell",
            "pwsh",
            "mshta",
            "custom:target",
            "unknown application that is not installed",
            "notepad.exe & calc.exe",
            "notepad; whoami",
            "chrome | calc",
            "C:\\Windows\\System32\\cmd.exe",
            "\\\\evil-server\\share\\payload.exe",
            "file:///C:/Windows/System32/calc.exe",
            "javascript:alert(1)",
            "ms-settings:display & calc",
            "https://example.com/\" --evil",
            "https://example.com/a\ncalc",
            "https://example.com/a`whoami`",
            "https://",
            "script.ps1",
            "run.bat",
            "payload.lnk",
        ] {
            assert!(
                validate_launch_target(dangerous, &[]).is_err(),
                "expected '{dangerous}' to be rejected"
            );
        }
    }

    #[test]
    fn virtual_desktop_abs_mapping_exact_for_left_negative_and_mixed_dpi_monitors() {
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
    fn cancellation_and_rearm_do_not_wait_for_a_stalled_dispatch() {
        let guard = InputGuard::new();
        guard.hooks_ready.store(true, Ordering::Release);
        guard.begin_acting_for_generation(true, Some(11)).unwrap();
        let (entered, started) = std::sync::mpsc::channel();
        let (resume, wait) = std::sync::mpsc::channel();
        thread::scope(|scope| {
            let current = &guard;
            let stalled = scope.spawn(move || {
                current.with_ownership(11, || {
                    current.injecting.store(11, Ordering::Release);
                    entered.send(()).unwrap();
                    wait.recv_timeout(Duration::from_secs(2)).map_err(|_| "cancel blocked")?;
                    assert!(!current.injection_live());
                    Ok(())
                })
            });
            started.recv_timeout(Duration::from_secs(2)).unwrap();
            assert!(guard.injection_live());
            assert_eq!(guard.cancel_for_generation(Some(12)), 12);
            assert!(!guard.injection_live());
            assert!(guard.begin_acting_for_generation(true, Some(13)).unwrap());
            resume.send(()).expect("cancel waited for the input worker");
            stalled.join().unwrap().unwrap();
            assert!(guard.check_action_allowed(Some(13)).is_ok());
        });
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
    fn stroke_keeps_bends_and_validates_every_point_before_pressing() {
        let bounds = (-100, 0, 200, 100);
        let path = [(-50, 20), (10, 30), (40, 50), (-50, 20)];
        let moves = stroke_moves(&path, bounds).unwrap();
        assert_eq!(moves.len(), path.len() - 1);
        for (event, &(x, y)) in moves.iter().zip(&path[1..]) {
            let mouse = unsafe { event.Anonymous.mi };
            assert_eq!(
                (mouse.dx, mouse.dy),
                to_abs_virtual_in_bounds(x, y, -100, 0, 200, 100)
            );
            assert_eq!(
                mouse.dwFlags,
                MOUSEEVENTF_MOVE
                    | MOUSEEVENTF_ABSOLUTE
                    | MOUSEEVENTF_VIRTUALDESK
                    | MOUSEEVENTF_MOVE_NOCOALESCE
            );
        }
        assert!(stroke_moves(&path[..1], bounds).is_err());
        assert!(stroke_moves(&path[..2], bounds).is_ok());
        assert!(stroke_moves(&[(0, 0); 64], bounds).is_ok());
        assert!(stroke_moves(&[(0, 0); 65], bounds).is_err());
        assert!(stroke_moves(&[(0, 0), (100, 0), (0, 0)], bounds).is_err());
        assert!(stroke_moves(&[(i32::MAX, 0), (0, 0)], bounds).is_err());
    }

    #[test]
    fn takeover_during_drag_releases_once_and_fences_the_pending_queue() {
        let guard = InputGuard::new();
        guard.hooks_ready.store(true, Ordering::Release);
        guard.begin_acting_for_generation(true, Some(41)).unwrap();
        let delivered = Mutex::new(vec![]);
        let dispatch = |name| guard.with_ownership(41, || {
            delivered.lock().unwrap().push(name);
            Ok(())
        });
        let (queue, worker) = std::sync::mpsc::channel();
        for event in ["drag", "click", "key"] {
            queue.send(event).unwrap();
        }
        drop(queue);
        dispatch("down").unwrap();
        let (released, wait) = std::sync::mpsc::channel();
        let current = &guard;
        let result = with_release(
            move || {
                dispatch("move")?;
                current.abort();
                wait.recv_timeout(Duration::from_secs(2)).unwrap();
                // New ownership cannot revive the old worker's queued steps.
                current.begin_acting_for_generation(true, Some(42)).unwrap();
                for event in worker {
                    assert!(dispatch(event).is_err());
                }
                Err("cancelled".into())
            },
            || guard.check_action_allowed(Some(41)).is_err(),
            || {
                delivered.lock().unwrap().push("up");
                released.send(()).unwrap();
                Ok(())
            },
        );
        assert!(result.is_err());
        assert_eq!(*delivered.lock().unwrap(), ["down", "move", "up"]);
        assert!(guard.check_action_allowed(Some(42)).is_ok());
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
    fn typing_progress_renews_only_while_active_in_the_same_window() {
        let mut ticket = Ticket::lease(7, 42, 1, Duration::from_secs(2), 123, false);
        for _ in 0..20 {
            ticket.started -= Duration::from_secs(1);
            advance_typing(&mut ticket, 123).unwrap();
        }
        assert!(advance_typing(&mut ticket, 456).is_err());
        assert!(advance_typing(&mut ticket, 0).is_err());
        ticket.started -= Duration::from_secs(3);
        assert!(advance_typing(&mut ticket, 123).is_err());
    }

    #[test]
    fn multiline_type_newline_uses_shift_enter_not_bare_return() {
        let seq = line_break_inputs();
        assert_eq!(seq.len(), 4);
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

    #[test]
    fn try_vk_inputs_maps_ascii_and_falls_back_for_dead_keys_and_unicode() {
        let hkl = unsafe { GetKeyboardLayout(0) };
        assert!(!hkl.0.is_null(), "active keyboard layout must be non-null");

        // Plain lowercase letters, digits, and space map to native VK down + up with scan codes.
        for ch in ['a', 'h', 'z', '0', '3', ' '] {
            let inputs = try_vk_inputs(ch, hkl)
                .unwrap_or_else(|| panic!("expected VK mapping for '{ch}'"));
            assert_eq!(inputs.len(), 2, "expected unshifted down+up for '{ch}'");
            unsafe {
                let down = inputs[0].Anonymous.ki;
                let up = inputs[1].Anonymous.ki;
                assert_ne!(down.wVk.0, 0);
                assert_eq!(down.wVk.0, up.wVk.0);
                assert_eq!(down.wScan, up.wScan);
                assert_ne!(down.wScan, 0, "expected hardware scan code for '{ch}'");
                assert!(!down.dwFlags.contains(KEYEVENTF_UNICODE));
                assert!(!down.dwFlags.contains(KEYEVENTF_KEYUP));
                assert!(up.dwFlags.contains(KEYEVENTF_KEYUP));
                assert!(!up.dwFlags.contains(KEYEVENTF_UNICODE));
                assert_eq!(down.dwExtraInfo, injection_tag());
                assert_eq!(up.dwExtraInfo, injection_tag());
            }
        }

        // Uppercase ASCII letters wrap key press in VK_SHIFT down/up.
        for ch in ['A', 'D', 'Z'] {
            let inputs = try_vk_inputs(ch, hkl)
                .unwrap_or_else(|| panic!("expected shifted VK mapping for '{ch}'"));
            assert_eq!(inputs.len(), 4, "expected Shift+key sequence for '{ch}'");
            unsafe {
                assert_eq!(inputs[0].Anonymous.ki.wVk.0, 0x10);
                assert!(!inputs[0].Anonymous.ki.dwFlags.contains(KEYEVENTF_KEYUP));
                assert_ne!(inputs[1].Anonymous.ki.wVk.0, 0);
                assert!(!inputs[1].Anonymous.ki.dwFlags.contains(KEYEVENTF_KEYUP));
                assert_eq!(inputs[2].Anonymous.ki.wVk.0, inputs[1].Anonymous.ki.wVk.0);
                assert!(inputs[2].Anonymous.ki.dwFlags.contains(KEYEVENTF_KEYUP));
                assert_eq!(inputs[3].Anonymous.ki.wVk.0, 0x10);
                assert!(inputs[3].Anonymous.ki.dwFlags.contains(KEYEVENTF_KEYUP));
            }
        }

        // US-International dead-key punctuation always falls back to KEYEVENTF_UNICODE.
        for ch in ['\'', '"', '`', '~', '^'] {
            assert!(
                try_vk_inputs(ch, hkl).is_none(),
                "dead-key punctuation '{ch}' must fall back to Unicode"
            );
        }

        // Non-ASCII characters, surrogate-pair emoji, and control chars fall back to Unicode.
        for ch in ['é', 'ë', '€', '😀', '中', '\n', '\t', '\0', '\x7f'] {
            assert!(
                try_vk_inputs(ch, hkl).is_none(),
                "character {:?} must fall back to None",
                ch
            );
        }

        // Null HKL safely returns None.
        assert!(try_vk_inputs('a', HKL(std::ptr::null_mut())).is_none());
    }

    #[test]
    fn paced_vk_sequence_releases_held_keys_in_reverse_order_on_abort() {
        let hkl = unsafe { GetKeyboardLayout(0) };
        let shifted = try_vk_inputs('A', hkl).expect("expected shifted sequence for 'A'");
        assert_eq!(shifted.len(), 4);

        // Case 1: abort right after ShiftDown + KeyDown (before KeyUp).
        let mut sent = 0usize;
        let mut releases = Vec::new();
        let mut delays = Vec::new();
        let res = deliver_paced_vk_sequence(
            &shifted,
            || false,
            |_slice| {
                sent += 1;
                if sent == 3 {
                    Err("takeover".into())
                } else {
                    Ok(())
                }
            },
            |slice| {
                let ki = unsafe { slice[0].Anonymous.ki };
                assert!(ki.dwFlags.contains(KEYEVENTF_KEYUP));
                releases.push(ki.wVk.0);
            },
            |ms| delays.push(ms),
        );
        assert!(res.is_err());
        let expected_vk = unsafe { shifted[1].Anonymous.ki.wVk.0 };
        assert_eq!(releases, vec![expected_vk, 0x10]);
        assert_eq!(delays, vec![SHIFT_SETTLE_MS, VK_HOLD_MS]);

        // Case 2: clean completion records expected Shift settle + hold delays and no emergency release.
        let mut clean_delays = Vec::new();
        let mut emergency_releases = 0usize;
        deliver_paced_vk_sequence(
            &shifted,
            || false,
            |_| Ok(()),
            |_| emergency_releases += 1,
            |ms| clean_delays.push(ms),
        )
        .unwrap();
        assert_eq!(emergency_releases, 0);
        assert_eq!(
            clean_delays,
            vec![SHIFT_SETTLE_MS, VK_HOLD_MS, SHIFT_SETTLE_MS]
        );
    }

    #[test]
    fn compute_arranged_rect_covers_quadrants_center_and_layout_aliases() {
        let work = WorkRect {
            left: -2560,
            top: 40,
            right: 0,
            bottom: 1440,
        };
        assert_eq!(
            compute_arranged_rect(WindowLayout::TopLeft, work, None),
            Some(RectDto {
                x: -2560,
                y: 40,
                width: 1280,
                height: 700,
            })
        );
        assert_eq!(
            compute_arranged_rect(WindowLayout::TopRight, work, None),
            Some(RectDto {
                x: -1280,
                y: 40,
                width: 1280,
                height: 700,
            })
        );
        assert_eq!(
            compute_arranged_rect(WindowLayout::BottomLeft, work, None),
            Some(RectDto {
                x: -2560,
                y: 740,
                width: 1280,
                height: 700,
            })
        );
        assert_eq!(
            compute_arranged_rect(WindowLayout::BottomRight, work, None),
            Some(RectDto {
                x: -1280,
                y: 740,
                width: 1280,
                height: 700,
            })
        );
        assert_eq!(
            compute_arranged_rect(WindowLayout::Center, work, None),
            Some(RectDto {
                x: -2560 + (2560 - 1920) / 2,
                y: 40 + (1400 - 1120) / 2,
                width: 1920,
                height: 1120,
            })
        );
        assert_eq!(WindowLayout::parse("left_half").unwrap(), WindowLayout::Left);
        assert_eq!(WindowLayout::parse("right_half").unwrap(), WindowLayout::Right);
        assert_eq!(WindowLayout::parse("top_left").unwrap(), WindowLayout::TopLeft);
        assert_eq!(
            WindowLayout::parse("bottom_right").unwrap(),
            WindowLayout::BottomRight
        );
        assert_eq!(WindowLayout::parse("center").unwrap(), WindowLayout::Center);
        assert_eq!(
            WindowLayout::parse("move_monitor").unwrap(),
            WindowLayout::MoveMonitor
        );
    }
}
