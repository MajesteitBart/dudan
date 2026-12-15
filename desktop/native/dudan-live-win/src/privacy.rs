//! All titles, control names and recognized text stay inside the helper.
use crate::capture::{checked_monitors, monitor_for_rect};
use crate::input::{process_name_for_hwnd, window_title};
use crate::protocol::MonitorInfo;
use std::mem::size_of;
use windows::core::{HSTRING, PWSTR};
use windows::Globalization::Language;
use windows::Graphics::Imaging::{BitmapPixelFormat, SoftwareBitmap};
use windows::Media::Ocr::OcrEngine;
use windows::Security::Cryptography::{
    Core::{HashAlgorithmNames, HashAlgorithmProvider},
    CryptographicBuffer,
};
use windows::Win32::Foundation::{HANDLE, HWND, POINT, RECT};
use windows::Win32::Graphics::Gdi::ClientToScreen;
use windows::Win32::System::{
    Com::{CoCreateInstance, CLSCTX_INPROC_SERVER},
    Ole::*,
    RemoteDesktop::*,
    StationsAndDesktops::*,
    WinRT::{RoInitialize, RoUninitialize, RO_INIT_MULTITHREADED},
};
use windows::Win32::UI::{Accessibility::*, WindowsAndMessaging::*};

pub const BLOCKED: &str = "capture_blocked";

pub struct Apartment;
impl Apartment {
    pub fn enter() -> Result<Self, String> {
        unsafe { RoInitialize(RO_INIT_MULTITHREADED) }.map_err(|_| BLOCKED)?;
        Ok(Self)
    }
}
impl Drop for Apartment {
    fn drop(&mut self) {
        unsafe { RoUninitialize() }
    }
}

fn sensitive(text: &str) -> bool {
    let lower = text.to_lowercase();
    let compact: String = lower.chars().filter(|c| c.is_alphanumeric()).collect();
    [
        "dudan",
        "bitwarden",
        "keepass",
        "1password",
        "lastpass",
        "dashlane",
        "protonpass",
        "nordpass",
        "infisical",
        "vault",
        "password",
        "passcode",
        "passkey",
        "wachtwoord",
        "toegangscode",
        "private",
        "sensitive",
        "gevoelig",
        "strictlypersonal",
        "persoonlijk",
        "donotshare",
        "privé",
        "incognito",
        "inprivate",
        "confidential",
        "vertrouwelijk",
        "secret",
        "geheim",
        "credential",
        "authenticator",
        "verificationcode",
        "securitycode",
        "onetimecode",
        "twofactor",
        "recoverycode",
        "recoveryphrase",
        "seedphrase",
        "herstelcode",
        "verificatiecode",
        "inloggen",
        "signin",
        "login",
        "aanmelden",
        "windowssecurity",
        "windowsbeveiliging",
        "logonui",
        "lockapp",
        "consentexe",
        "credentialuibroker",
        "useraccountcontrol",
        "apikey",
        "accesskey",
        "accesstoken",
        "refreshtoken",
        "bearer",
        "authorization",
        "creditcard",
        "cardnumber",
        "bankrekening",
        "banking",
        "iban",
        "cvv",
        "skproj",
        "skant",
        "githubpat",
        "sshkey",
        "environmentvariables",
        "patient",
        "medicalrecord",
        "socialsecurity",
        "burgerservicenummer",
        "authcode",
        "2fa",
        "multifactor",
        "securitykey",
        "pinlogin",
        "pincode",
        "onetimepassword",
        "authenticationcode",
        "recoverykey",
        "keychain",
        "bankaccount",
        "betalingsgegevens",
        "paymentdetails",
        "cardholder",
        "authy",
        "yubico",
    ]
    .iter()
    .any(|needle| compact.contains(needle))
        || [
            ".env",
            ".pem",
            "ghp_",
            "xoxb-",
            "xoxp-",
            "akia",
            "ssh-rsa",
            "ssh-ed25519",
            "sk-",
            "otp:",
            "pin:",
            "token",
            "•••",
            "***",
        ]
        .iter()
        .any(|s| lower.contains(s))
        || lower
            .split(|c: char| !c.is_ascii_alphanumeric() && !matches!(c, '_' | '-'))
            .any(|word| {
                (word.len() >= 24
                    && word.contains(|c: char| c.is_ascii_digit())
                    && word.contains(|c: char| c.is_ascii_alphabetic()))
                    || (word.len() >= 6 && word.bytes().all(|c| c.is_ascii_digit()))
            })
        || lower
            .split(|c: char| !c.is_ascii_digit() && c != ' ' && c != '-')
            .any(|s| s.bytes().filter(u8::is_ascii_digit).count() >= 13)
}

pub fn permitted(title: &str, process: &str) -> bool {
    !title.trim().is_empty()
        && !process.trim().is_empty()
        && !sensitive(title)
        && !sensitive(process)
        && !matches!(
            process.to_ascii_lowercase().as_str(),
            "java.exe"
                | "javaw.exe"
                | "cmd.exe"
                | "powershell.exe"
                | "pwsh.exe"
                | "windowsterminal.exe"
                | "conhost.exe"
                | "mstsc.exe"
                | "anydesk.exe"
                | "teamviewer.exe"
                | "msrdc.exe"
                | "rustdesk.exe"
                | "rdclient.windows.exe"
        )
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
    let mut affinity = u32::MAX;
    unsafe { GetWindowDisplayAffinity(hwnd, &mut affinity).is_ok() && affinity == 0 }
}

pub fn safe_focus_target(hwnd: HWND) -> bool {
    unsafe {
        let Ok(ui): windows::core::Result<IUIAutomation> =
            CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER)
        else {
            return false;
        };
        controls_safe(&ui, hwnd).unwrap_or(false)
    }
}

unsafe fn controls_safe(ui: &IUIAutomation, hwnd: HWND) -> windows::core::Result<bool> {
    let root = ui.ElementFromHandle(hwnd)?;
    let cache = ui.CreateCacheRequest()?;
    cache.AddProperty(UIA_IsPasswordPropertyId)?;
    cache.AddProperty(UIA_NamePropertyId)?;
    let controls = root.FindAllBuildCache(TreeScope_Subtree, &ui.CreateTrueCondition()?, &cache)?;
    let count = controls.Length()?;
    if !(1..=4096).contains(&count) {
        return Ok(false);
    }
    for i in 0..count {
        let item = controls.GetElement(i)?;
        if item.CachedIsPassword()?.as_bool() || sensitive(&item.CachedName()?.to_string()) {
            return Ok(false);
        }
    }
    Ok(true)
}

// A browser can change its focused field without changing its HWND.
unsafe fn inspect_controls(hwnd: HWND, deep: bool) -> windows::core::Result<Vec<i32>> {
    let ui: IUIAutomation = CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER)?;
    let focused = ui.GetFocusedElement()?;
    if focused.CurrentIsPassword()?.as_bool() || sensitive(&focused.CurrentName()?.to_string()) {
        return Ok(vec![]);
    }
    if deep && !controls_safe(&ui, hwnd)? {
        return Ok(vec![]);
    }
    runtime_id(&focused)
}

unsafe fn runtime_id(element: &IUIAutomationElement) -> windows::core::Result<Vec<i32>> {
    let ids = element.GetRuntimeId()?;

    if ids.is_null() {
        return Ok(vec![]);
    }
    let result = (|| {
        if SafeArrayGetDim(ids) != 1 || SafeArrayGetElemsize(ids) != 4 {
            return Ok(vec![]);
        }
        let first = SafeArrayGetLBound(ids, 1)?;
        let last = SafeArrayGetUBound(ids, 1)?;
        if !(0..64).contains(&last.saturating_sub(first)) {
            return Ok(vec![]);
        }
        let mut runtime = Vec::new();
        for index in first..=last {
            let mut id = 0i32;
            SafeArrayGetElement(ids, &index, (&mut id as *mut i32).cast())?;
            runtime.push(id);
        }
        Ok(runtime)
    })();
    SafeArrayDestroy(ids)?;
    result
}

// A UIA runtime ID alone can survive virtualization of a list row.
#[derive(Clone, PartialEq)]
pub struct PointerControl {
    pub runtime: Vec<i32>,
    pub kind: i32,
    pub name: String,
    pub automation_id: String,
    pub bounds: RECT,
}

impl PointerControl {
    pub fn contains(&self, x: i32, y: i32) -> bool {
        let r = self.bounds;
        (r.left..r.right).contains(&x) && (r.top..r.bottom).contains(&y)
    }

    pub fn read(fg: &Foreground, (x, y): (i32, i32)) -> Option<Self> {
        if !fg.hit(x, y) {
            return None;
        }
        unsafe {
            let ui: IUIAutomation =
                CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER).ok()?;
            let element = ui.ElementFromPoint(POINT { x, y }).ok()?;
            if element.CurrentProcessId().ok()? as u32 != fg.pid
                || element.CurrentIsPassword().ok()?.as_bool()
                || !element.CurrentIsEnabled().ok()?.as_bool()
                || element.CurrentIsOffscreen().ok()?.as_bool()
            {
                return None;
            }
            let control = Self {
                runtime: runtime_id(&element).ok()?,
                kind: element.CurrentControlType().ok()?.0,
                name: element.CurrentName().ok()?.to_string(),
                automation_id: element.CurrentAutomationId().ok()?.to_string(),
                bounds: element.CurrentBoundingRectangle().ok()?,
            };
            (!control.runtime.is_empty() && control.contains(x, y) && !sensitive(&control.name))
                .then_some(control)
        }
    }

    // Large containers and unnamed surfaces provide no semantic evidence for a repaint.
    pub fn permits_repaint(&self) -> bool {
        let r = self.bounds;
        !self.name.trim().is_empty()
            && [
                UIA_ButtonControlTypeId,
                UIA_HyperlinkControlTypeId,
                UIA_ListItemControlTypeId,
                UIA_MenuItemControlTypeId,
                UIA_TabItemControlTypeId,
                UIA_TreeItemControlTypeId,
                UIA_DataItemControlTypeId,
                UIA_CheckBoxControlTypeId,
                UIA_RadioButtonControlTypeId,
                UIA_TextControlTypeId,
                UIA_ComboBoxControlTypeId,
            ]
            .contains(&UIA_CONTROLTYPE_ID(self.kind))
            && (1..=1024).contains(&r.right.saturating_sub(r.left))
            && (1..=128).contains(&r.bottom.saturating_sub(r.top))
    }
}

#[derive(Clone, PartialEq, Eq)]
pub struct Foreground {
    pub hwnd: u64,
    pub pid: u32,
    pub focus: u64,
    pub runtime: Vec<i32>,
    pub title: String,
    pub process: String,
    pub x: i32,
    pub y: i32,
    pub w: i32,
    pub h: i32,
    pub monitors: Vec<MonitorInfo>,
    pub index: usize,
}

impl Foreground {
    pub fn read(request: Option<usize>, deep: bool) -> Result<Self, String> {
        if !unlocked() {
            return Err(BLOCKED.into());
        }
        let monitors = checked_monitors()?;
        unsafe {
            let hwnd = GetForegroundWindow();
            let mut pid = 0;
            let tid = GetWindowThreadProcessId(hwnd, Some(&mut pid));
            if hwnd.0.is_null()
                || tid == 0
                || pid == 0
                || !IsWindowVisible(hwnd).as_bool()
                || IsIconic(hwnd).as_bool()
                || !shareable(hwnd)
            {
                return Err(BLOCKED.into());
            }
            let title = window_title(hwnd);
            let process = process_name_for_hwnd(hwnd);
            if !permitted(&title, &process) {
                return Err(BLOCKED.into());
            }
            let mut gui = GUITHREADINFO {
                cbSize: size_of::<GUITHREADINFO>() as u32,
                ..Default::default()
            };
            GetGUIThreadInfo(tid, &mut gui).map_err(|_| BLOCKED)?;
            if gui.hwndActive != hwnd
                || gui.hwndFocus.0.is_null()
                || GetAncestor(gui.hwndFocus, GA_ROOT) != hwnd
                || (!gui.hwndCapture.0.is_null() && GetAncestor(gui.hwndCapture, GA_ROOT) != hwnd)
            {
                return Err(BLOCKED.into());
            }
            let runtime = inspect_controls(hwnd, deep).map_err(|_| BLOCKED)?;
            if runtime.is_empty() {
                return Err(BLOCKED.into());
            }
            let mut r = RECT::default();
            GetClientRect(hwnd, &mut r).map_err(|_| BLOCKED)?;
            let mut origin = POINT::default();
            if !ClientToScreen(hwnd, &mut origin).as_bool() {
                return Err(BLOCKED.into());
            }
            let (x, y) = (origin.x, origin.y);
            let (w, h) = (r.right, r.bottom);
            let right = x.checked_add(w).ok_or(BLOCKED)?;
            let bottom = y.checked_add(h).ok_or(BLOCKED)?;
            let index = monitor_for_rect(&monitors, x, y, w, h);
            let m = monitors.get(index).ok_or(BLOCKED)?;
            if request.is_some_and(|i| i != index)
                || w <= 0
                || h <= 0
                || w as i64 * h as i64 > 32_000_000
                || right <= m.x
                || bottom <= m.y
                || x >= m.x + m.width
                || y >= m.y + m.height
                || !unlocked()
                || GetForegroundWindow() != hwnd
            {
                return Err(BLOCKED.into());
            }
            Ok(Self {
                hwnd: hwnd.0 as u64,
                pid,
                runtime,
                focus: gui.hwndFocus.0 as u64,
                title,
                process,
                x,
                y,
                w,
                h,
                monitors,
                index,
            })
        }
    }

    pub fn contains(&self, x: i32, y: i32) -> bool {
        let m = &self.monitors[self.index];
        (m.x..m.x + m.width).contains(&x)
            && (m.y..m.y + m.height).contains(&y)
            && (self.x..self.x + self.w).contains(&x)
            && (self.y..self.y + self.h).contains(&y)
    }

    pub fn hit(&self, x: i32, y: i32) -> bool {
        self.contains(x, y)
            && unsafe {
                GetAncestor(WindowFromPoint(POINT { x, y }), GA_ROOT).0 as u64 == self.hwnd
            }
    }
}

pub fn fingerprint(fg: &Foreground, pixels: &[u8]) -> windows::core::Result<String> {
    let algo = HashAlgorithmProvider::OpenAlgorithm(&HashAlgorithmNames::Sha256()?)?;
    // A moved window can have identical pixels and entirely different targets.
    let digest = algo.CreateHash()?;
    let identity = format!(
        "{:?}",
        (
            fg.hwnd,
            fg.pid,
            fg.focus,
            &fg.runtime,
            &fg.title,
            &fg.process,
            fg.x,
            fg.y,
            fg.w,
            fg.h,
            &fg.monitors
        )
    );
    digest.Append(&CryptographicBuffer::CreateFromByteArray(
        identity.as_bytes(),
    )?)?;
    digest.Append(&CryptographicBuffer::CreateFromByteArray(pixels)?)?;
    let hash = digest.GetValueAndReset()?;
    Ok(CryptographicBuffer::EncodeToHexString(&hash)?.to_string())
}

pub fn inspect_pixels(pixels: &[u8], w: i32, h: i32) -> windows::core::Result<bool> {
    let engine =
        OcrEngine::TryCreateFromLanguage(&Language::CreateLanguage(&HSTRING::from("en-US"))?)
            .or_else(|_| {
                OcrEngine::TryCreateFromLanguage(&Language::CreateLanguage(&HSTRING::from(
                    "nl-NL",
                ))?)
            })?;
    let bitmap = SoftwareBitmap::CreateCopyFromBuffer(
        &CryptographicBuffer::CreateFromByteArray(pixels)?,
        BitmapPixelFormat::Bgra8,
        w,
        h,
    )?;
    let text = engine.RecognizeAsync(&bitmap)?.join()?.Text()?.to_string();
    Ok(!text.trim().is_empty() && !sensitive(&text))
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
    fn protected_and_unknown_content_denied() {
        for s in [
            "Dudan Settings",
            "P a s s w o r d",
            "API_KEY",
            "sk-proj-abc",
            "ghp_example",
            "Privévenster",
            "Incognito",
            "credit card",
            "1234 5678 9012 3456",
            "bearer xyz",
            "••••",
            "Wachtwoord",
            "One-time code",
            "client secret",
            "123456",
        ] {
            assert!(sensitive(s), "{s}");
        }
        for p in [
            "",
            "Bitwarden.exe",
            "KeePassXC.exe",
            "Dudan.exe",
            "LockApp.exe",
            "javaw.exe",
        ] {
            assert!(!permitted("Untitled", p));
        }
        assert!(!permitted("", "notepad.exe"));
        assert!(permitted("Untitled - Notepad", "notepad.exe"));
    }
}
