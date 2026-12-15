//! Lightweight lock-screen and password-manager protection.
use std::mem::size_of;
use windows::core::PWSTR;
use windows::Win32::Foundation::{HANDLE, HWND};
use windows::Win32::System::{RemoteDesktop::*, StationsAndDesktops::*};
use windows::Win32::UI::WindowsAndMessaging::GetWindowDisplayAffinity;

pub const BLOCKED: &str = "capture_blocked";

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

pub fn unlocked() -> bool {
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
