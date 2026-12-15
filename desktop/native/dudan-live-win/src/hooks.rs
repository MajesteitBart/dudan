use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::thread;
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::json;
use windows::Win32::Foundation::{LPARAM, LRESULT, WPARAM};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::System::Threading::GetCurrentThreadId;
use windows::Win32::UI::Input::KeyboardAndMouse::GetAsyncKeyState;
use windows::Win32::UI::WindowsAndMessaging::{
    CallNextHookEx, DispatchMessageW, GetMessageW, PostThreadMessageW, SetWindowsHookExW,
    TranslateMessage, UnhookWindowsHookEx, HHOOK, KBDLLHOOKSTRUCT, LLKHF_INJECTED, LLMHF_INJECTED,
    MSLLHOOKSTRUCT, MSG, WH_KEYBOARD_LL, WH_MOUSE_LL, WM_KEYDOWN, WM_KEYUP, WM_LBUTTONDOWN,
    WM_LBUTTONUP, WM_MBUTTONDOWN, WM_MOUSEMOVE, WM_QUIT, WM_RBUTTONDOWN, WM_SYSKEYDOWN,
    WM_SYSKEYUP,
};

use crate::input::{parse_vk, InputGuard, DUDAN_EXTRA_INFO};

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
        let parts: Vec<&str> = raw.split('+').map(str::trim).filter(|s| !s.is_empty()).collect();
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
}

struct HookContext {
    guard: Arc<InputGuard>,
    emit: EventEmitter,
    hotkey_bits: AtomicU32,
    hotkey_active: AtomicBool,
    last_esc_ms: AtomicU64,
    hotkey_label_vk: AtomicU16,
    swallow_next_lbutton_up: AtomicBool,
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
                    guard,
                    emit,
                    hotkey_bits: AtomicU32::new(default_spec.encode()),
                    hotkey_active: AtomicBool::new(false),
                    last_esc_ms: AtomicU64::new(0),
                    hotkey_label_vk: AtomicU16::new(default_spec.vk),
                    swallow_next_lbutton_up: AtomicBool::new(false),
                })
            })
            .clone();
        ctx.hotkey_bits
            .store(default_spec.encode(), Ordering::Release);
        ctx.hotkey_label_vk
            .store(default_spec.vk, Ordering::Release);

        let (tx, rx) = std::sync::mpsc::channel::<u32>();
        let join = thread::Builder::new()
            .name("dudan-live-hooks".to_string())
            .spawn(move || unsafe {
                let tid = GetCurrentThreadId();
                let _ = tx.send(tid);
                let hmod = GetModuleHandleW(None).ok();
                let kh = SetWindowsHookExW(WH_KEYBOARD_LL, Some(kb_proc), hmod.map(Into::into), 0)
                    .unwrap_or(HHOOK::default());
                let mh = SetWindowsHookExW(WH_MOUSE_LL, Some(mouse_proc), hmod.map(Into::into), 0)
                    .unwrap_or(HHOOK::default());

                let mut msg = MSG::default();
                while GetMessageW(&mut msg, None, 0, 0).as_bool() {
                    let _ = TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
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

    pub fn set_hotkey(&self, raw: &str) -> Result<(), String> {
        if raw.trim().is_empty() || raw.eq_ignore_ascii_case("none") {
            self.ctx.hotkey_bits.store(0, Ordering::Release);
            self.ctx.hotkey_active.store(false, Ordering::Release);
            return Ok(());
        }
        let spec = HotkeySpec::parse(raw).ok_or_else(|| format!("invalid hotkey '{raw}'"))?;
        self.ctx.hotkey_bits.store(spec.encode(), Ordering::Release);
        self.ctx
            .hotkey_label_vk
            .store(spec.vk, Ordering::Release);
        self.ctx.hotkey_active.store(false, Ordering::Release);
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

unsafe fn is_down(vk: i32) -> bool {
    (GetAsyncKeyState(vk) as u16 & 0x8000) != 0
}

unsafe extern "system" fn kb_proc(code: i32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    if code >= 0 {
        if let Some(ctx) = CTX.get() {
            let kb = &*(lparam.0 as *const KBDLLHOOKSTRUCT);
            let injected = kb.dwExtraInfo == DUDAN_EXTRA_INFO || (kb.flags & LLKHF_INJECTED).0 != 0;
            if !injected {
                let msg = wparam.0 as u32;
                let vk = kb.vkCode as u16;
                let is_key_down = msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN;
                let is_key_up = msg == WM_KEYUP || msg == WM_SYSKEYUP;
                let ts = now_ms();

                // 1. Esc twice within 1000 ms is the hard kill switch regardless of state.
                if is_key_down && vk == 0x1B {
                    let prev = ctx.last_esc_ms.swap(ts, Ordering::AcqRel);
                    if prev > 0 && ts.saturating_sub(prev) <= 1000 {
                        ctx.last_esc_ms.store(0, Ordering::Release);
                        ctx.guard.abort();
                        (ctx.emit)(json!({ "event": "kill_esc_twice", "ts_ms": ts }));
                    }
                }

                // 2. Live push-to-talk hotkey.
                let bits = ctx.hotkey_bits.load(Ordering::Acquire);
                let mut matched_hotkey = false;
                if bits != 0 {
                    let spec = HotkeySpec::decode(bits);
                    if vk == spec.vk {
                        if is_key_down {
                            let mods_ok = (!spec.ctrl || is_down(0x11))
                                && (!spec.alt || is_down(0x12))
                                && (!spec.shift || is_down(0x10));
                            if mods_ok {
                                matched_hotkey = true;
                                if !ctx.hotkey_active.swap(true, Ordering::AcqRel) {
                                    (ctx.emit)(json!({ "event": "hotkey_down", "ts_ms": ts }));
                                }
                            }
                        } else if is_key_up && ctx.hotkey_active.swap(false, Ordering::AcqRel) {
                            matched_hotkey = true;
                            (ctx.emit)(json!({ "event": "hotkey_up", "ts_ms": ts }));
                        }
                    }
                }

                // 3. Any other physical key while Dudan is actively operating yields control immediately.
                if is_key_down
                    && !matched_hotkey
                    && vk != 0x1B
                    && ctx.guard.acting.load(Ordering::Acquire)
                {
                    ctx.guard.abort();
                    (ctx.emit)(json!({
                        "event": "user_takeover",
                        "reason": "keyboard",
                        "vk": vk,
                        "ts_ms": ts
                    }));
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
            let injected = ms.dwExtraInfo == DUDAN_EXTRA_INFO || (ms.flags & LLMHF_INJECTED) != 0;
            if !injected {
                let msg = wparam.0 as u32;
                if msg == WM_LBUTTONUP && ctx.swallow_next_lbutton_up.swap(false, Ordering::AcqRel)
                {
                    return LRESULT(1);
                }
                if msg == WM_LBUTTONDOWN && ctx.guard.hit_stop_button(ms.pt.x, ms.pt.y) {
                    if ctx.guard.acting.load(Ordering::Acquire) {
                        ctx.guard.abort();
                    }
                    ctx.swallow_next_lbutton_up.store(true, Ordering::Release);
                    (ctx.emit)(json!({
                        "event": "overlay_stop_click",
                        "x": ms.pt.x,
                        "y": ms.pt.y,
                        "ts_ms": now_ms()
                    }));
                    return LRESULT(1);
                }
                if ctx.guard.acting.load(Ordering::Acquire) {
                    let tripped = match msg {
                        WM_LBUTTONDOWN | WM_RBUTTONDOWN | WM_MBUTTONDOWN => true,
                        WM_MOUSEMOVE => {
                            let ex = ctx.guard.expected_x.load(Ordering::Acquire);
                            let ey = ctx.guard.expected_y.load(Ordering::Acquire);
                            let dx = (ms.pt.x - ex).abs();
                            let dy = (ms.pt.y - ey).abs();
                            dx > 22 || dy > 22
                        }
                        _ => false,
                    };
                    if tripped {
                        ctx.guard.abort();
                        (ctx.emit)(json!({
                            "event": "user_takeover",
                            "reason": "mouse",
                            "x": ms.pt.x,
                            "y": ms.pt.y,
                            "ts_ms": now_ms()
                        }));
                    }
                }
            }
        }
    }
    CallNextHookEx(None, code, wparam, lparam)
}

#[cfg(test)]
mod tests {
    use super::*;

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
    }
}
