//! Observations use physical pixels (the helper is per-monitor V2 aware).
//! Keep input's title-based focus rules independent of this broader inventory.
use crate::capture::monitor_for_rect;
use crate::input::{process_name_for_hwnd, window_title};
use crate::privacy;
use crate::protocol::{MonitorInfo, WindowInfo};
use serde::Serialize;
use std::hash::{DefaultHasher, Hash, Hasher};
use windows::core::BOOL;
use windows::Win32::Foundation::{HWND, LPARAM, RECT};
use windows::Win32::Graphics::Dwm::{DwmGetWindowAttribute, DWMWA_CLOAKED};
use windows::Win32::Graphics::Gdi::{
    GetMonitorInfoW, MonitorFromWindow, MONITORINFO, MONITOR_DEFAULTTONEAREST,
};
use windows::Win32::UI::Accessibility::{UIA_ToolTipControlTypeId, UIA_CONTROLTYPE_ID};
use windows::Win32::UI::Input::KeyboardAndMouse::IsWindowEnabled;
use windows::Win32::UI::WindowsAndMessaging::*;

#[derive(Debug, Clone, Serialize, Hash)]
pub struct Entry {
    #[serde(flatten)]
    window: WindowInfo,
    z_order: usize,
    owner: u64,
    layer: &'static str,
}

pub(crate) fn signature(entries: &[Entry]) -> u64 {
    // Includes handle, relative stacking, owner, bounds, minimized state and title.
    // The raw EnumWindows index also counts hidden windows, so any hidden window
    // created anywhere would shift it. The rank within this filtered list cannot.
    let mut hash = DefaultHasher::new();
    entries.len().hash(&mut hash);
    for (rank, entry) in entries.iter().enumerate() {
        rank.hash(&mut hash);
        entry.window.hash(&mut hash);
        entry.owner.hash(&mut hash);
        entry.layer.hash(&mut hash);
    }
    hash.finish()
}

// The privacy walk has already filtered visible surfaces and measured their
// rectangles. Minimized windows still need their restored placement.
pub(crate) struct Candidate {
    pub hwnd: HWND,
    pub z_order: usize,
    pub observed: Option<(u32, RECT)>,
}

fn screen_rect(mut normal: RECT, monitor: &MONITORINFO, tool: bool) -> RECT {
    // WINDOWPLACEMENT uses workspace coordinates except for tool windows.
    if !tool {
        let dx = monitor.rcWork.left - monitor.rcMonitor.left;
        let dy = monitor.rcWork.top - monitor.rcMonitor.top;
        normal.left = normal.left.saturating_add(dx);
        normal.right = normal.right.saturating_add(dx);
        normal.top = normal.top.saturating_add(dy);
        normal.bottom = normal.bottom.saturating_add(dy);
    }
    normal
}

unsafe fn bounds(hwnd: HWND, minimized: bool, tool: bool) -> Option<RECT> {
    if minimized {
        // GetWindowRect on a minimized window commonly returns (-32000,-32000).
        let mut placement = WINDOWPLACEMENT {
            length: size_of::<WINDOWPLACEMENT>() as u32,
            ..Default::default()
        };
        GetWindowPlacement(hwnd, &mut placement).ok()?;
        let mut monitor = MONITORINFO {
            cbSize: size_of::<MONITORINFO>() as u32,
            ..Default::default()
        };
        let display = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
        if !GetMonitorInfoW(display, &mut monitor).as_bool() {
            return None;
        }
        return Some(screen_rect(placement.rcNormalPosition, &monitor, tool));
    }
    let mut rect = RECT::default();
    GetWindowRect(hwnd, &mut rect).ok()?;
    Some(rect)
}

unsafe fn visible(hwnd: HWND) -> bool {
    let mut cloaked = 0u32;
    IsWindowVisible(hwnd).as_bool()
        && (DwmGetWindowAttribute(
            hwnd,
            DWMWA_CLOAKED,
            std::ptr::addr_of_mut!(cloaked).cast(),
            size_of::<u32>() as u32,
        )
        .is_err()
            || cloaked == 0)
}

pub unsafe fn layer(hwnd: HWND) -> &'static str {
    let mut buf = [0u16; 32];
    let len = GetClassNameW(hwnd, &mut buf) as usize;
    let owner = GetWindow(hwnd, GW_OWNER).ok();
    // Standard Win32 menu and dialog class atoms, independent of application.
    match String::from_utf16_lossy(&buf[..len]).as_str() {
        "#32768" => "menu",
        "#32770" => "dialog",
        _ if owner.is_some_and(|parent| !IsWindowEnabled(parent).as_bool()) => "dialog",
        _ if owner.is_some() && GetWindowLongW(hwnd, GWL_STYLE) as u32 & WS_POPUP.0 != 0 => "popup",
        _ => "window",
    }
}

fn interactive_surface(
    kind: &str,
    owned: bool,
    root_type: impl FnOnce() -> Option<UIA_CONTROLTYPE_ID>,
) -> bool {
    // A tooltip can be an enabled owned popup. It should never replace the
    // controls beneath it. Only inspect candidates that could take priority.
    kind == "menu" || (kind != "window" && owned && root_type() != Some(UIA_ToolTipControlTypeId))
}

// A native drop-down can be a separate top-level window without taking focus.
// Only consider the foreground thread's own interactive surfaces above it.
pub unsafe fn front_surface(
    hwnd: HWND,
    mut root_type: impl FnMut(HWND) -> Option<UIA_CONTROLTYPE_ID>,
) -> HWND {
    if hwnd != GetForegroundWindow() {
        return hwnd;
    }
    let thread = GetWindowThreadProcessId(hwnd, None);
    let mut next = GetTopWindow(None);
    for _ in 0..512 {
        let Ok(candidate) = next else { break };
        if candidate == hwnd {
            break;
        }
        next = GetWindow(candidate, GW_HWNDNEXT);
        if GetWindowThreadProcessId(candidate, None) != thread
            || !visible(candidate)
            || privacy::frame::notification(candidate)
            || IsIconic(candidate).as_bool()
            || !IsWindowEnabled(candidate).as_bool()
            || GetWindowLongW(candidate, GWL_EXSTYLE) as u32 & WS_EX_TRANSPARENT.0 != 0
        {
            continue;
        }
        let kind = layer(candidate);
        if interactive_surface(
            kind,
            GetWindow(candidate, GW_OWNER).ok() == Some(hwnd),
            || root_type(candidate),
        ) {
            return candidate;
        }
    }
    hwnd
}

pub fn list(monitors: &[MonitorInfo]) -> Vec<Entry> {
    unsafe extern "system" fn collect(hwnd: HWND, param: LPARAM) -> BOOL {
        let handles = &mut *(param.0 as *mut Vec<HWND>);
        handles.push(hwnd);
        BOOL(1)
    }
    let mut handles = Vec::<HWND>::new();
    unsafe {
        if EnumWindows(
            Some(collect),
            LPARAM(std::ptr::addr_of_mut!(handles) as isize),
        )
        .is_err()
        {
            return vec![];
        }
        let candidates = handles.into_iter().enumerate()
            .map(|(z_order, hwnd)| Candidate { hwnd, z_order, observed: None });
        inventory(monitors, GetForegroundWindow(), candidates)
    }
}

pub(crate) fn inventory(
    monitors: &[MonitorInfo], foreground: HWND, candidates: impl IntoIterator<Item = Candidate>,
) -> Vec<Entry> {
    unsafe {
        candidates.into_iter()
            .filter_map(|candidate| {
                let Candidate { hwnd, z_order, observed } = candidate;
                let mut pid = 0;
                GetWindowThreadProcessId(hwnd, Some(&mut pid));
                if !visible(hwnd) || pid == 0 || pid == std::process::id()
                    || privacy::frame::notification(hwnd) || !privacy::shareable(hwnd)
                {
                    return None;
                }
                let (minimized, rect) = if let Some((observed_pid, rect)) = observed {
                    if observed_pid != pid {
                        return None;
                    }
                    (false, rect)
                } else {
                    let minimized = IsIconic(hwnd).as_bool();
                    let tool = GetWindowLongW(hwnd, GWL_EXSTYLE) as u32 & WS_EX_TOOLWINDOW.0 != 0;
                    (minimized, bounds(hwnd, minimized, tool)?)
                };
                let width = rect.right.saturating_sub(rect.left);
                let height = rect.bottom.saturating_sub(rect.top);
                if width <= 0 || height <= 0 {
                    return None;
                }
                let process = process_name_for_hwnd(hwnd);
                let title = window_title(hwnd);
                if process.is_empty() || !privacy::permitted(&title, &process) {
                    return None;
                }
                Some(Entry {
                    window: WindowInfo {
                        pid,
                        hwnd: hwnd.0 as u64,
                        title,
                        process,
                        x: rect.left,
                        y: rect.top,
                        width,
                        height,
                        monitor_index: monitor_for_rect(
                            monitors, rect.left, rect.top, width, height,
                        ),
                        focused: hwnd == foreground,
                        minimized,
                    },
                    z_order,
                    owner: GetWindow(hwnd, GW_OWNER).map_or(0, |h| h.0 as u64),
                    layer: layer(hwnd),
                })
            })
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lease_signature_covers_changes_that_need_no_pixel_damage() {
        let entry = Entry {
            window: WindowInfo {
                pid: 3, hwnd: 4, title: "Draft".into(), process: "writer".into(),
                x: -40, y: 1, width: 200, height: 100, monitor_index: 0,
                focused: false, minimized: false,
            },
            z_order: 2, owner: 0, layer: "window",
        };
        let original = signature(std::slice::from_ref(&entry));
        for change in [
            |e: &mut Entry| e.window.hwnd += 1,
            |e: &mut Entry| e.window.x += 1,
            |e: &mut Entry| e.window.height += 1,
            |e: &mut Entry| e.window.minimized = true,
            |e: &mut Entry| e.window.title.push('!'),
        ] {
            let mut changed = entry.clone();
            change(&mut changed);
            assert_ne!(original, signature(&[changed]));
        }
        assert_ne!(original, signature(&[]));
    }

    #[test]
    fn lease_signature_ignores_hidden_windows_but_not_restacking() {
        let window = |hwnd: u64, z_order: usize| Entry {
            window: WindowInfo {
                pid: 3, hwnd, title: "Draft".into(), process: "writer".into(),
                x: 0, y: 0, width: 200, height: 100, monitor_index: 0,
                focused: false, minimized: false,
            },
            z_order, owner: 0, layer: "window",
        };
        let front = window(4, 2);
        let back = window(5, 3);
        let original = signature(&[front.clone(), back.clone()]);
        // A hidden window created above both shifts every raw index.
        assert_eq!(original, signature(&[window(4, 3), window(5, 4)]));
        assert_ne!(original, signature(&[back, front]));
    }

    #[test]
    fn tooltip_above_an_owned_list_does_not_take_over_the_scan_or_hit_test() {
        use windows::Win32::UI::Accessibility::UIA_ListControlTypeId;
        let surfaces = [UIA_ToolTipControlTypeId, UIA_ListControlTypeId];
        let front = surfaces
            .into_iter()
            .find(|ty| interactive_surface("popup", true, || Some(*ty)));
        assert_eq!(front, Some(UIA_ListControlTypeId));
        assert!(!interactive_surface("window", true, || panic!()));
        assert!(!interactive_surface("popup", false, || panic!()));
        assert!(interactive_surface("menu", false, || panic!()));
    }

    #[test]
    fn restored_window_keeps_negative_pixels_and_accounts_for_left_taskbar() {
        let mut display = MONITORINFO::default();
        display.rcMonitor.left = -2560;
        display.rcWork.left = -2480;
        let normal = RECT {
            left: -2550,
            top: 40,
            right: -1250,
            bottom: 900,
        };
        let restored = screen_rect(normal, &display, false);
        assert_eq!((restored.left, restored.right), (-2470, -1170));
        assert_eq!(screen_rect(normal, &display, true).left, -2550);
    }
}
