//! Lightweight lock-screen and password-manager protection.
pub mod frame;
use std::mem::size_of;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use windows::core::PWSTR;
use windows::Win32::Foundation::{HANDLE, HWND};
use windows::Win32::System::{RemoteDesktop::*, StationsAndDesktops::*};
use windows::Win32::UI::WindowsAndMessaging::{GetForegroundWindow, GetWindowDisplayAffinity};

pub const BLOCKED: &str = "capture_blocked";

const UNLOCK_CACHE_TTL: Duration = Duration::from_millis(100);

#[derive(Clone, Copy)]
struct UnlockCache {
    epoch: u64,
    checked_at: Instant,
    unlocked: bool,
    fg_hwnd: usize,
}

static UNLOCK_CACHE: OnceLock<Mutex<Option<UnlockCache>>> = OnceLock::new();
static UNLOCK_EPOCH: AtomicU64 = AtomicU64::new(0);

fn unlock_cache() -> &'static Mutex<Option<UnlockCache>> {
    UNLOCK_CACHE.get_or_init(|| Mutex::new(None))
}

/// Immediately invalidates the cached unlock result (called on abort, lock, or takeover).
pub fn invalidate_unlock_cache() {
    // Called by low-level hooks. Do not wait on a worker checking the desktop.
    UNLOCK_EPOCH.fetch_add(1, Ordering::AcqRel);
}

/// Only block Windows lock/UAC prompts and dedicated password managers.
pub fn is_protected_process(process: &str) -> bool {
    matches!(
        process.trim().to_ascii_lowercase().as_str(),
        "lockapp.exe"
            | "logonui.exe"
            | "consent.exe"
            | "credentialuibroker.exe"
            | "bitwarden.exe"
            | "keepass.exe"
            | "keepassxc.exe"
            | "1password.exe"
            | "lastpass.exe"
            | "dashlane.exe"
            | "protonpass.exe"
            | "nordpass.exe"
    )
}

pub fn permitted(_title: &str, process: &str) -> bool {
    !is_protected_process(process)
}

fn session_allowed(desktop: &str, active: bool, flags: i32) -> bool {
    desktop.eq_ignore_ascii_case("default") && active && flags == WTS_SESSIONSTATE_UNLOCK as i32
}

fn cache_entry_valid(entry: UnlockCache, now: Instant, fg_hwnd: usize, ttl: Duration) -> bool {
    entry.unlocked
        && entry.fg_hwnd != 0
        && entry.fg_hwnd == fg_hwnd
        && now.saturating_duration_since(entry.checked_at) < ttl
}

/// Live, authoritative check that the interactive desktop is unlocked and active.
/// Updates the short-lived unlock cache on success and clears it on failure.
pub fn unlocked() -> bool {
    let epoch = UNLOCK_EPOCH.load(Ordering::Acquire);
    let result = query_unlocked_live();
    let fg_hwnd = unsafe { GetForegroundWindow().0 as usize };
    if let Ok(mut guard) = unlock_cache().lock() {
        if result && fg_hwnd != 0 {
            *guard = Some(UnlockCache {
                epoch,
                checked_at: Instant::now(),
                unlocked: true,
                fg_hwnd,
            });
        } else {
            *guard = None;
        }
    }
    result
}

/// Fast-path unlock check for high-frequency intermediate input steps (e.g. cursor trajectory
/// steps or typing chunks). Returns cached `true` ONLY if a live check succeeded within the
/// last 100ms AND the foreground HWND has not changed (so any lock screen, UAC secure desktop,
/// or window switch immediately triggers a fresh live check).
pub fn unlocked_cached() -> bool {
    let fg_hwnd = unsafe { GetForegroundWindow().0 as usize };
    if fg_hwnd != 0 {
        if let Ok(guard) = unlock_cache().lock() {
            if let Some(entry) = *guard {
                if entry.epoch == UNLOCK_EPOCH.load(Ordering::Acquire)
                    && cache_entry_valid(entry, Instant::now(), fg_hwnd, UNLOCK_CACHE_TTL)
                {
                    return true;
                }
            }
        }
    }
    unlocked()
}

fn query_unlocked_live() -> bool {
    unsafe {
        let Ok(desk) = OpenInputDesktop(Default::default(), false, DESKTOP_READOBJECTS) else {
            return false;
        };
        let mut name = [0u16; 64];
        let ok = GetUserObjectInformationW(
            HANDLE(desk.0),
            UOI_NAME,
            Some(name.as_mut_ptr().cast()),
            128,
            None,
        )
        .is_ok();
        let _ = CloseDesktop(desk);
        if !ok {
            return false;
        }
        let mut buf = PWSTR::null();
        let mut len = 0;
        if WTSQuerySessionInformationW(
            None,
            WTS_CURRENT_SESSION,
            WTSSessionInfoEx,
            &mut buf,
            &mut len,
        )
        .is_err()
            || buf.is_null()
        {
            return false;
        }
        let info = buf.0.cast::<WTSINFOEXW>();
        let active = len as usize >= size_of::<WTSINFOEXW>()
            && (*info).Level == 1
            && session_allowed(
                String::from_utf16_lossy(&name).trim_end_matches('\0'),
                (*info).Data.WTSInfoExLevel1.SessionState == WTSActive,
                (*info).Data.WTSInfoExLevel1.SessionFlags,
            );
        WTSFreeMemory(buf.0.cast());
        active
    }
}

pub fn shareable(hwnd: HWND) -> bool {
    let mut affinity = 0u32;
    unsafe {
        match GetWindowDisplayAffinity(hwnd, &mut affinity) {
            Ok(()) => affinity == 0,
            Err(_) => true,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn locked_disconnected_unknown_or_secure_desktops_are_blocked() {
        assert!(session_allowed("Default", true, 1));
        assert!(!session_allowed("Default", true, 0));
        assert!(!session_allowed("Default", true, -1));
        assert!(!session_allowed("Default", false, 1));
        assert!(!session_allowed("Winlogon", true, 1));
        assert!(!session_allowed("", true, 1));
    }

    #[test]
    fn unlock_cache_invalidates_on_ttl_or_foreground_change_or_locked_state() {
        let t0 = Instant::now();
        let entry = UnlockCache {
            epoch: 0,
            checked_at: t0,
            unlocked: true,
            fg_hwnd: 0x1234,
        };
        assert!(cache_entry_valid(
            entry,
            t0 + Duration::from_millis(50),
            0x1234,
            Duration::from_millis(100)
        ));
        // Expired TTL forces fresh check
        assert!(!cache_entry_valid(
            entry,
            t0 + Duration::from_millis(100),
            0x1234,
            Duration::from_millis(100)
        ));
        // Foreground HWND change (e.g. LockApp or desktop switch) forces fresh check
        assert!(!cache_entry_valid(
            entry,
            t0 + Duration::from_millis(10),
            0x5678,
            Duration::from_millis(100)
        ));
        // Null foreground HWND never hits cache
        assert!(!cache_entry_valid(
            entry,
            t0 + Duration::from_millis(10),
            0,
            Duration::from_millis(100)
        ));
        // Locked entry never hits cache
        let locked = UnlockCache {
            epoch: 0,
            checked_at: t0,
            unlocked: false,
            fg_hwnd: 0x1234,
        };
        assert!(!cache_entry_valid(
            locked,
            t0 + Duration::from_millis(10),
            0x1234,
            Duration::from_millis(100)
        ));
    }

    #[test]
    fn only_password_managers_and_os_lock_are_blocked() {
        for blocked in [
            "Bitwarden.exe",
            "KeePassXC.exe",
            "1Password.exe",
            "LockApp.exe",
            "Consent.exe",
        ] {
            assert!(!permitted("Window", blocked), "{blocked}");
        }
        for allowed in [
            "chrome.exe",
            "zen.exe",
            "Code.exe",
            "WindowsTerminal.exe",
            "pwsh.exe",
            "dudan.exe",
            "notepad.exe",
            "explorer.exe",
        ] {
            assert!(permitted("Sign in - 123456 - dudan", allowed), "{allowed}");
        }
    }
}
