use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::thread;
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::json;
use windows::Win32::Foundation::{LPARAM, LRESULT, WPARAM};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::System::SystemInformation::GetTickCount;
use windows::Win32::System::Threading::GetCurrentThreadId;
use windows::Win32::UI::Input::KeyboardAndMouse::GetAsyncKeyState;
use windows::Win32::UI::WindowsAndMessaging::{
    CallNextHookEx, DispatchMessageW, GetMessageW, PostThreadMessageW, SetWindowsHookExW,
    TranslateMessage, UnhookWindowsHookEx, KBDLLHOOKSTRUCT, LLKHF_INJECTED, LLMHF_INJECTED,
    MSG, MSLLHOOKSTRUCT, WH_KEYBOARD_LL, WH_MOUSE_LL, WM_KEYDOWN, WM_KEYUP,
    WM_LBUTTONUP, WM_MBUTTONUP, WM_MOUSEMOVE, WM_QUIT, WM_RBUTTONUP, WM_SYSKEYDOWN, WM_SYSKEYUP, WM_XBUTTONUP,
};

use crate::input::{is_own_injection, parse_vk, InputGuard};

pub type EventEmitter = Arc<dyn Fn(serde_json::Value) + Send + Sync>;

#[derive(Clone, Copy)]
struct HotkeySpec {
    vk: u16,
    ctrl: bool,
    alt: bool,
    shift: bool,
}

impl HotkeySpec {
    fn encode(self) -> u32 {
        (self.vk as u32)
            | (if self.ctrl { 1 << 16 } else { 0 })
            | (if self.alt { 1 << 17 } else { 0 })
            | (if self.shift { 1 << 18 } else { 0 })
    }

    fn decode(bits: u32) -> Self {
        Self {
            vk: (bits & 0xFFFF) as u16,
            ctrl: (bits & (1 << 16)) != 0,
            alt: (bits & (1 << 17)) != 0,
            shift: (bits & (1 << 18)) != 0,
        }
    }

    fn parse(raw: &str) -> Option<Self> {
        let mut ctrl = false;
        let mut alt = false;
        let mut shift = false;
        let mut main_vk: Option<u16> = None;
        let parts: Vec<&str> = raw
            .split('+')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect();
        if parts.is_empty() {
            return None;
        }
        if parts.len() == 1 {
            let (vk, _) = parse_vk(parts[0])?;
            return Some(Self {
                vk,
                ctrl: false,
                alt: false,
                shift: false,
            });
        }
        for (idx, part) in parts.iter().enumerate() {
            let lower = part.to_ascii_lowercase();
            let is_last = idx + 1 == parts.len();
            if !is_last {
                match lower.as_str() {
                    "ctrl" | "control" => ctrl = true,
                    "alt" => alt = true,
                    "shift" => shift = true,
                    _ => return None,
                }
            } else {
                let (vk, _) = parse_vk(part)?;
                main_vk = Some(vk);
            }
        }
        Some(Self {
            vk: main_vk?,
            ctrl,
            alt,
            shift,
        })
    }

    fn is_bare_modifier(self) -> bool {
        !self.ctrl && !self.alt && !self.shift && is_modifier_vk(self.vk)
    }
}

const MODIFIER_VKS: [u16; 8] = [
    0xA0, // VK_LSHIFT
    0xA1, // VK_RSHIFT
    0xA2, // VK_LCONTROL
    0xA3, // VK_RCONTROL
    0xA4, // VK_LMENU
    0xA5, // VK_RMENU
    0x5B, // VK_LWIN
    0x5C, // VK_RWIN
];

fn is_modifier_vk(vk: u16) -> bool {
    matches!(vk, 0x10..=0x12 | 0xA0..=0xA5 | 0x5B | 0x5C)
}

fn is_same_modifier_as_spec(spec_vk: u16, mod_vk: u16) -> bool {
    mod_vk == spec_vk
        || (spec_vk == 0x10 && matches!(mod_vk, 0xA0 | 0xA1))
        || (spec_vk == 0x11 && matches!(mod_vk, 0xA2 | 0xA3))
        || (spec_vk == 0x12 && matches!(mod_vk, 0xA4 | 0xA5))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum HotkeyAction {
    None,
    Down,
    Up,
    CancelChord,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct HotkeyOutcome {
    action: HotkeyAction,
    matched_hotkey: bool,
}

struct HotkeyState {
    bits: AtomicU32,
    active: AtomicBool,
    chorded: AtomicBool,
}

impl HotkeyState {
    fn new(spec: HotkeySpec) -> Self {
        Self {
            bits: AtomicU32::new(spec.encode()),
            active: AtomicBool::new(false),
            chorded: AtomicBool::new(false),
        }
    }

    fn set_spec(&self, spec: HotkeySpec) {
        self.bits.store(spec.encode(), Ordering::Release);
        self.active.store(false, Ordering::Release);
        self.chorded.store(false, Ordering::Release);
    }

    fn clear(&self) {
        self.bits.store(0, Ordering::Release);
        self.active.store(false, Ordering::Release);
        self.chorded.store(false, Ordering::Release);
    }

    fn handle_key(
        &self,
        vk: u16,
        is_key_down: bool,
        is_key_up: bool,
        is_vk_down: impl Fn(u16) -> bool,
    ) -> HotkeyOutcome {
        let bits = self.bits.load(Ordering::Acquire);
        if bits == 0 {
            return HotkeyOutcome {
                action: HotkeyAction::None,
                matched_hotkey: false,
            };
        }
        let spec = HotkeySpec::decode(bits);

        if vk == spec.vk {
            if is_key_down {
                // Ignore OS key-repeat while the hotkey is already held so we never re-emit
                // `hotkey_down` or wipe an active chord cancellation.
                if self.active.load(Ordering::Acquire) {
                    return HotkeyOutcome {
                        action: HotkeyAction::None,
                        matched_hotkey: true,
                    };
                }
                if spec.is_bare_modifier() {
                    let other_mod_down = MODIFIER_VKS
                        .iter()
                        .copied()
                        .any(|m| !is_same_modifier_as_spec(spec.vk, m) && is_vk_down(m));
                    if other_mod_down {
                        return HotkeyOutcome {
                            action: HotkeyAction::None,
                            matched_hotkey: false,
                        };
                    }
                } else {
                    let mods_ok = (!spec.ctrl || is_vk_down(0x11))
                        && (!spec.alt || is_vk_down(0x12))
                        && (!spec.shift || is_vk_down(0x10));
                    if !mods_ok {
                        return HotkeyOutcome {
                            action: HotkeyAction::None,
                            matched_hotkey: false,
                        };
                    }
                }
                self.chorded.store(false, Ordering::Release);
                if !self.active.swap(true, Ordering::AcqRel) {
                    return HotkeyOutcome {
                        action: HotkeyAction::Down,
                        matched_hotkey: true,
                    };
                }
                return HotkeyOutcome {
                    action: HotkeyAction::None,
                    matched_hotkey: true,
                };
            } else if is_key_up {
                if self.active.swap(false, Ordering::AcqRel) {
                    let was_chorded = self.chorded.swap(false, Ordering::AcqRel);
                    return HotkeyOutcome {
                        action: if was_chorded {
                            HotkeyAction::None
                        } else {
                            HotkeyAction::Up
                        },
                        matched_hotkey: true,
                    };
                }
                self.chorded.store(false, Ordering::Release);
                return HotkeyOutcome {
                    action: HotkeyAction::None,
                    matched_hotkey: false,
                };
            }
        } else if is_key_down && spec.is_bare_modifier() && self.active.load(Ordering::Acquire) {
            // Another key was pressed while holding a bare modifier hotkey (for example
            // Right-Ctrl+C): cancel push-to-talk immediately and suppress `hotkey_up` on release.
            if !self.chorded.swap(true, Ordering::AcqRel) {
                return HotkeyOutcome {
                    action: HotkeyAction::CancelChord,
                    matched_hotkey: false,
                };
            }
        }

        HotkeyOutcome {
            action: HotkeyAction::None,
            matched_hotkey: false,
        }
    }
}

// Consume one physical Enter press (including repeats and key-up) while a send is visible.
// Injected input, including our eventual guarded Enter, never goes through this latch.
#[derive(Default)]
struct SendKey {
    request: AtomicU64,
    expires: AtomicU64,
    held: AtomicBool,
}

impl SendKey {
    fn set(&self, id: u64, enabled: bool) {
        if enabled {
            // The UI can wait at most a minute. Don't capture Enter forever if it disconnects.
            self.expires.store(now_ms() + 60_000, Ordering::Release);
            self.request.store(id, Ordering::Release);
        } else {
            let _ = self.request.compare_exchange(id, 0, Ordering::AcqRel, Ordering::Acquire);
        }
    }

    fn armed(&self) -> bool {
        self.request.load(Ordering::Acquire) != 0 && now_ms() < self.expires.load(Ordering::Acquire)
    }

    fn handle(&self, down: bool) -> Option<u64> {
        if !down {
            return self.held.swap(false, Ordering::AcqRel).then_some(0);
        }
        if self.held.load(Ordering::Acquire) {
            return Some(0);
        }
        let id = self.request.load(Ordering::Acquire);
        if id == 0 || now_ms() >= self.expires.load(Ordering::Acquire) {
            return None;
        }
        self.held.store(true, Ordering::Release);
        Some(id)
    }
}

thread_local! {
    static MOTION: std::cell::RefCell<crate::motion::Motion> = Default::default();
}

struct HookContext {
    activity: crate::motion::Activity,
    send_key: SendKey,
    guard: Arc<InputGuard>,
    emit: EventEmitter,
    hotkey: HotkeyState,
    last_esc_ms: AtomicU64,
}

static CTX: OnceLock<Arc<HookContext>> = OnceLock::new();

pub struct HookHandle {
    thread_id: u32,
    join: Option<thread::JoinHandle<()>>,
    ctx: Arc<HookContext>,
}

impl HookHandle {
    pub fn start(guard: Arc<InputGuard>, emit: EventEmitter, initial_hotkey: &str) -> Self {
        let default_spec = HotkeySpec::parse(initial_hotkey).unwrap_or(HotkeySpec {
            vk: 0xA3, // VK_RCONTROL
            ctrl: false,
            alt: false,
            shift: false,
        });
        let ctx = CTX
            .get_or_init(|| {
                Arc::new(HookContext {
                    activity: Default::default(),
                    guard,
                    emit,
                    hotkey: HotkeyState::new(default_spec),
                    last_esc_ms: AtomicU64::new(0),
                    send_key: SendKey::default(),
                })
            })
            .clone();
        ctx.hotkey.set_spec(default_spec);

        let live = Arc::clone(&ctx.guard);
        let (tx, rx) = std::sync::mpsc::channel::<u32>();
        let join = thread::Builder::new()
            .name("dudan-live-hooks".to_string())
            .spawn(move || unsafe {
                let tid = GetCurrentThreadId();
                let hmod = GetModuleHandleW(None).ok();
                let kh = SetWindowsHookExW(WH_KEYBOARD_LL, Some(kb_proc), hmod.map(Into::into), 0)
                    .unwrap_or_default();
                let mh = SetWindowsHookExW(WH_MOUSE_LL, Some(mouse_proc), hmod.map(Into::into), 0)
                    .unwrap_or_default();

                live.hooks_ready
                    .store(!kh.0.is_null() && !mh.0.is_null(), Ordering::Release);
                let _ = tx.send(tid);
                let mut msg = MSG::default();
                while GetMessageW(&mut msg, None, 0, 0).as_bool() {
                    let _ = TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
                live.hooks_ready.store(false, Ordering::Release);
                live.abort();
                if !kh.0.is_null() {
                    let _ = UnhookWindowsHookEx(kh);
                }
                if !mh.0.is_null() {
                    let _ = UnhookWindowsHookEx(mh);
                }
            })
            .expect("spawn hooks thread");

        let thread_id = rx.recv().unwrap_or(0);
        Self {
            thread_id,
            join: Some(join),
            ctx,
        }
    }

    pub fn activity(&self, session: u64) -> serde_json::Value {
        self.ctx.activity.take(session, now_ms())
    }

    pub fn send_key(&self, request: u64, enabled: bool) -> bool {
        if enabled && (!self.ctx.guard.hooks_ready.load(Ordering::Acquire) || unsafe { is_down(0x0D) }) {
            return false;
        }
        self.ctx.send_key.set(request, enabled);
        true
    }

    pub fn set_hotkey(&self, raw: &str) -> Result<(), String> {
        if raw.trim().is_empty() || raw.eq_ignore_ascii_case("none") {
            self.ctx.hotkey.clear();
            return Ok(());
        }
        let spec = HotkeySpec::parse(raw).ok_or_else(|| format!("invalid hotkey '{raw}'"))?;
        self.ctx.hotkey.set_spec(spec);
        Ok(())
    }

    pub fn stop(mut self) {
        if self.thread_id != 0 {
            unsafe {
                let _ = PostThreadMessageW(self.thread_id, WM_QUIT, WPARAM(0), LPARAM(0));
            }
        }
        if let Some(join) = self.join.take() {
            let _ = join.join();
        }
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

// Both hook timestamps and GetTickCount use the wrapping Windows uptime clock.
// Measure before serialization and IPC, including the delay reaching the hook.
fn halt_timing(event_tick: u32, halt_tick: u32, halt_ms: u64) -> (u64, u32) {
    let elapsed = halt_tick.wrapping_sub(event_tick);
    // Keep a genuine rollover, but never backdate takeover by a whole tick
    // cycle if a hook timestamp is slightly ahead or otherwise implausible.
    let elapsed = if elapsed <= 5_000 { elapsed } else { 0 };
    (halt_ms.saturating_sub(u64::from(elapsed)), elapsed)
}

impl HookContext {
    fn takeover(&self, reason: &str, event_tick: u32, detail: impl serde::Serialize) {
        self.guard.abort();
        let halted = unsafe { GetTickCount() };
        let halted_ms = now_ms();
        let (event_ms, elapsed) = halt_timing(event_tick, halted, halted_ms);
        let mut detail = json!(detail);
        detail["haltedMs"] = json!(halted_ms);
        detail["haltLatencyMs"] = json!(elapsed);
        (self.emit)(json!({
            "event": "user_takeover", "reason": reason, "ts_ms": event_ms, "detail": detail
        }));
    }
}

unsafe fn is_down(vk: i32) -> bool {
    (GetAsyncKeyState(vk) as u16 & 0x8000) != 0
}

unsafe extern "system" fn kb_proc(code: i32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    if code >= 0 {
        if let Some(ctx) = CTX.get() {
            let kb = &*(lparam.0 as *const KBDLLHOOKSTRUCT);
            let injected = is_own_injection(kb.dwExtraInfo, (kb.flags & LLKHF_INJECTED).0 != 0);
            if injected
                && matches!(wparam.0 as u32, WM_KEYDOWN | WM_SYSKEYDOWN)
                && !ctx.guard.injection_live()
            {
                // This may be a delayed event from an already revoked generation.
                // Suppress it without cancelling a replacement command.
                return LRESULT(1);
            }
            if !injected {
                let msg = wparam.0 as u32;
                let vk = kb.vkCode as u16;
                let is_key_down = msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN;
                let is_key_up = msg == WM_KEYUP || msg == WM_SYSKEYUP;
                let ts = now_ms();

                if vk == 0x0D && (kb.flags & LLKHF_INJECTED).0 == 0 && (is_key_down || is_key_up) {
                    if let Some(request) = ctx.send_key.handle(is_key_down) {
                        if request != 0 {
                            (ctx.emit)(json!({"event":"send_now", "request":request}));
                        }
                        return LRESULT(1);
                    }
                }

                // 1. Esc twice within 1000 ms is the hard kill switch regardless of state.
                let send_escape = vk == 0x1B && (kb.flags & LLKHF_INJECTED).0 == 0 && ctx.send_key.armed();
                if is_key_down && vk == 0x1B {
                    let prev = ctx.last_esc_ms.swap(ts, Ordering::AcqRel);
                    if prev > 0 && ts.saturating_sub(prev) <= 1000 {
                        ctx.last_esc_ms.store(0, Ordering::Release);
                        ctx.guard.abort();
                        (ctx.emit)(json!({ "event": "kill_esc_twice", "ts_ms": ts }));
                    }
                }

                // Keep Esc from dismissing the draft while the user is stopping a send.
                if send_escape {
                    return LRESULT(1);
                }

                // 2. Live push-to-talk hotkey (with bare-modifier chord cancellation).
                let outcome = ctx
                    .hotkey
                    .handle_key(vk, is_key_down, is_key_up, |m| is_down(m as i32));
                match outcome.action {
                    HotkeyAction::Down => {
                        (ctx.emit)(json!({ "event": "hotkey_down", "ts_ms": ts }));
                    }
                    HotkeyAction::Up => {
                        (ctx.emit)(json!({ "event": "hotkey_up", "ts_ms": ts }));
                    }
                    HotkeyAction::CancelChord => {
                        (ctx.emit)(json!({
                            "event": "hotkey_cancel",
                            "reason": "chord",
                            "ts_ms": ts
                        }));
                    }
                    HotkeyAction::None => {}
                }
                let matched_hotkey = outcome.matched_hotkey;

                if is_key_down && !matched_hotkey {
                    ctx.activity.key_down(ts);
                }
                // 3. Any other physical key while Dudan is actively operating yields control immediately.
                if is_key_down && !matched_hotkey && ctx.guard.acting.load(Ordering::Acquire) {
                    let source = if (kb.flags & LLKHF_INJECTED).0 != 0 { "other_injected" } else { "unmarked" };
                    ctx.takeover("keyboard", kb.time, json!({"kind":"key_down", "source":source}));
                }
            }
        }
    }
    CallNextHookEx(None, code, wparam, lparam)
}

unsafe extern "system" fn mouse_proc(code: i32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    if code >= 0 {
        if let Some(ctx) = CTX.get() {
            let ms = &*(lparam.0 as *const MSLLHOOKSTRUCT);
            let injected = is_own_injection(ms.dwExtraInfo, (ms.flags & LLMHF_INJECTED) != 0);
            if injected
                && !matches!(
                    wparam.0 as u32,
                    WM_LBUTTONUP | WM_RBUTTONUP | WM_MBUTTONUP | WM_XBUTTONUP
                )
                && !ctx.guard.injection_live()
            {
                return LRESULT(1);
            }
            let generation = ctx.guard.acting.load(Ordering::Acquire).then(|| ctx.guard.current_gen());
            let ts = now_ms();
            MOTION.with(|state| {
                let mut motion = state.borrow_mut();
                if generation.is_none() && !ctx.activity.enabled(ts) {
                    *motion = Default::default();
                    return;
                }
                motion.seed();
                let Some(sample) = motion.observe(generation, injected, wparam.0 as u32, ms, ts) else {
                    return;
                };
                if sample.interrupts() {
                    // A shake qualifies on recognition, not at the first movement.
                    let tick = if wparam.0 as u32 == WM_MOUSEMOVE { GetTickCount() } else { ms.time };
                    ctx.takeover("mouse", tick, &sample);
                }
                ctx.activity.record(sample);
            });
        }
    }
    CallNextHookEx(None, code, wparam, lparam)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn halt_latency_includes_hook_queue_delay_and_handles_tick_wrap() {
        assert_eq!(halt_timing(10, 65, 900), (845, 55));
        assert_eq!(halt_timing(u32::MAX - 2, 1, 900), (896, 4));
        assert_eq!(halt_timing(72, 72, 900), (900, 0));
    }

    #[test]
    fn inverted_or_implausible_hook_ticks_do_not_backdate_takeover() {
        assert_eq!(halt_timing(73, 72, 9_000), (9_000, 0));
        assert_eq!(halt_timing(1, 5_002, 9_000), (9_000, 0));
        assert_eq!(halt_timing(1, 5_001, 9_000), (4_000, 5_000));
    }

    #[test]
    fn enter_does_not_leak_or_repeat_across_send_prompts() {
        let key = SendKey::default();
        assert_eq!(key.handle(true), None);
        key.set(7, true);
        assert_eq!(key.handle(true), Some(7));
        key.set(7, false);
        assert_eq!(key.handle(true), Some(0));
        assert_eq!(key.handle(false), Some(0));
        assert_eq!(key.handle(true), None);
        key.set(8, true);
        key.set(7, false);
        assert_eq!(key.handle(true), Some(8));
    }

    #[test]
    fn parses_hotkey_specs() {
        let single = HotkeySpec::parse("rctrl").unwrap();
        assert_eq!(single.vk, 0xA3);
        assert!(!single.ctrl);

        let chord = HotkeySpec::parse("Ctrl+Shift+Space").unwrap();
        assert_eq!(chord.vk, 0x20);
        assert!(chord.ctrl && chord.shift && !chord.alt);
        let decoded = HotkeySpec::decode(chord.encode());
        assert_eq!(decoded.vk, 0x20);
        assert!(decoded.ctrl && decoded.shift && !decoded.alt);
        assert!(single.is_bare_modifier());
        assert!(!chord.is_bare_modifier());
        assert!(!HotkeySpec::parse("f9").unwrap().is_bare_modifier());
    }

    #[test]
    fn bare_right_ctrl_hold_and_release_emits_down_then_up() {
        let state = HotkeyState::new(HotkeySpec::parse("rctrl").unwrap());
        let no_mods = |_vk: u16| false;

        let down = state.handle_key(0xA3, true, false, no_mods);
        assert_eq!(
            down,
            HotkeyOutcome {
                action: HotkeyAction::Down,
                matched_hotkey: true
            }
        );

        // Key repeat while held must not re-emit `Down`.
        let repeat = state.handle_key(0xA3, true, false, no_mods);
        assert_eq!(
            repeat,
            HotkeyOutcome {
                action: HotkeyAction::None,
                matched_hotkey: true
            }
        );

        let up = state.handle_key(0xA3, false, true, no_mods);
        assert_eq!(
            up,
            HotkeyOutcome {
                action: HotkeyAction::Up,
                matched_hotkey: true
            }
        );
    }

    #[test]
    fn right_ctrl_chord_cancels_ptt_and_suppresses_hotkey_up() {
        let state = HotkeyState::new(HotkeySpec::parse("rctrl").unwrap());
        let no_mods = |_vk: u16| false;

        assert_eq!(
            state.handle_key(0xA3, true, false, no_mods).action,
            HotkeyAction::Down
        );
        // Pressing 'C' while Right Ctrl is held cancels push-to-talk once.
        let c_down = state.handle_key(0x43, true, false, no_mods);
        assert_eq!(
            c_down,
            HotkeyOutcome {
                action: HotkeyAction::CancelChord,
                matched_hotkey: false,
            }
        );
        // Pressing 'V' or Right Ctrl key-repeat while still held does not re-cancel or re-arm.
        assert_eq!(
            state.handle_key(0x56, true, false, no_mods).action,
            HotkeyAction::None
        );
        assert_eq!(
            state.handle_key(0xA3, true, false, no_mods).action,
            HotkeyAction::None
        );
        // Releasing Right Ctrl after a chord MUST suppress `Up`.
        assert_eq!(
            state.handle_key(0xA3, false, true, no_mods),
            HotkeyOutcome {
                action: HotkeyAction::None,
                matched_hotkey: true,
            }
        );

        // Next standalone Right Ctrl press works normally.
        assert_eq!(
            state.handle_key(0xA3, true, false, no_mods).action,
            HotkeyAction::Down
        );
        assert_eq!(
            state.handle_key(0xA3, false, true, no_mods).action,
            HotkeyAction::Up
        );
    }

    #[test]
    fn right_ctrl_while_other_modifier_held_does_not_start_ptt() {
        let state = HotkeyState::new(HotkeySpec::parse("rctrl").unwrap());
        let shift_down = |vk: u16| vk == 0xA0;

        let down = state.handle_key(0xA3, true, false, shift_down);
        assert_eq!(
            down,
            HotkeyOutcome {
                action: HotkeyAction::None,
                matched_hotkey: false
            }
        );

        let up = state.handle_key(0xA3, false, true, shift_down);
        assert_eq!(
            up,
            HotkeyOutcome {
                action: HotkeyAction::None,
                matched_hotkey: false
            }
        );
    }

    #[test]
    fn non_modifier_and_chord_hotkeys_are_not_cancelled_by_other_keys() {
        let f9 = HotkeyState::new(HotkeySpec::parse("f9").unwrap());
        let no_mods = |_vk: u16| false;
        assert_eq!(
            f9.handle_key(0x78, true, false, no_mods).action,
            HotkeyAction::Down
        );
        assert_eq!(
            f9.handle_key(0x43, true, false, no_mods).action,
            HotkeyAction::None
        );
        assert_eq!(
            f9.handle_key(0x78, false, true, no_mods).action,
            HotkeyAction::Up
        );

        let chord = HotkeyState::new(HotkeySpec::parse("Ctrl+Shift+Space").unwrap());
        let ctrl_shift = |vk: u16| vk == 0x11 || vk == 0x10;
        assert_eq!(
            chord.handle_key(0x20, true, false, ctrl_shift).action,
            HotkeyAction::Down
        );
        assert_eq!(
            chord.handle_key(0x43, true, false, ctrl_shift).action,
            HotkeyAction::None
        );
        assert_eq!(
            chord.handle_key(0x20, false, true, ctrl_shift).action,
            HotkeyAction::Up
        );
    }
}
