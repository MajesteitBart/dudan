//! Build a positive list of visible task pixels in physical virtual-desktop space.
//! Window discovery for focus deliberately omits small, untitled and tool windows.
//! The privacy pass must see them, including ones from the same process.
use super::{is_protected_process, shareable};
#[cfg(test)]
mod tests;
use crate::protocol::RectDto;
use crate::window_catalog::Candidate;
use std::mem::size_of;
use windows::core::BOOL;
use windows::Win32::Foundation::{GetLastError, SetLastError, ERROR_SUCCESS, HWND, LPARAM, RECT};
use windows::Win32::Graphics::Dwm::{
    DwmGetWindowAttribute, DWMWA_CLOAKED, DWMWA_EXTENDED_FRAME_BOUNDS,
};
use windows::Win32::UI::WindowsAndMessaging::{
    EnumWindows, GetAncestor, GetClassNameW, GetForegroundWindow, GetWindowLongW, GetWindowRect,
    GetWindowThreadProcessId, IsIconic, IsWindow, IsWindowVisible, GA_ROOTOWNER, GWL_EXSTYLE,
    WS_EX_LAYERED, WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW, WS_EX_TOPMOST, WS_EX_TRANSPARENT,
};

pub const UNAVAILABLE: &str = "frame_mask_unavailable";
pub const TRANSIENT: &str = "capture_transient";
pub const SYSTEM_PANEL: &str = "system_panel_hidden";

pub fn protected(hwnd: u64, process: &str) -> bool {
    is_protected_process(process) || (hwnd != 0 && !shareable(HWND(hwnd as usize as _)))
}

pub(crate) fn check_foreground(expected: u64, current: u64) -> Result<(), String> {
    if current != expected {
        Err(TRANSIENT.into())
    } else if current == 0 {
        Err(UNAVAILABLE.into())
    } else {
        Ok(())
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct Bounds(i32, i32, i32, i32);

impl Bounds {
    fn intersect(self, other: Self) -> Option<Self> {
        let r = Self(
            self.0.max(other.0),
            self.1.max(other.1),
            self.2.min(other.2),
            self.3.min(other.3),
        );
        (r.0 < r.2 && r.1 < r.3).then_some(r)
    }

    fn union(self, other: Self) -> Self {
        Self(
            self.0.min(other.0),
            self.1.min(other.1),
            self.2.max(other.2),
            self.3.max(other.3),
        )
    }

    fn inset(self, n: i32) -> Self {
        Self(
            self.0.saturating_add(n),
            self.1.saturating_add(n),
            self.2.saturating_sub(n),
            self.3.saturating_sub(n),
        )
    }

    // Subtract a foreground object without exposing the gaps between two task windows.
    fn subtract(self, other: Self, remaining: &mut Vec<Self>) {
        let Some(Self(l, t, r, b)) = self.intersect(other) else {
            remaining.push(self);
            return;
        };
        remaining.extend(
            [
                Self(self.0, self.1, self.2, t),
                Self(self.0, b, self.2, self.3),
                Self(self.0, t, l, b),
                Self(r, t, self.2, b),
            ]
            .into_iter()
            .filter(|a| a.0 < a.2 && a.1 < a.3),
        );
    }

    fn rect(self) -> RectDto {
        RectDto {
            x: self.0,
            y: self.1,
            width: self.2 - self.0,
            height: self.3 - self.1,
        }
    }
}

impl From<RECT> for Bounds {
    fn from(r: RECT) -> Self {
        Self(r.left, r.top, r.right, r.bottom)
    }
}

#[derive(Clone, Debug)]
struct Window {
    id: u64,
    root: u64,
    pid: u32,
    bounds: Bounds,
    visible_frame: Bounds,
    private: bool,
    desktop: bool,
    ex_style: u32,
    cloaked: bool,
}

// Windows shell surfaces can take focus (Win+N) and do not consistently have
// text, owners or the tool-window style. Never consult localized titles.
fn system_panel(class: &str) -> bool {
    matches!(
        class,
        "Windows.UI.Core.CoreWindow"
            | "Windows.UI.Composition.DesktopWindowContentBridge"
            | "Shell_TrayWnd"
            | "Shell_SecondaryTrayWnd"
            | "NotifyIconOverflowWindow"
            | "TrayNotifyWnd"
            | "ControlCenterWindow"
            | "XamlExplorerHostIslandWindow"
            | "NativeHWNDHost"
            | "ActionCenterWindow"
            | "NotificationCenterWindow"
            | "MultitaskingViewFrame"
            | "TaskSwitcherWnd"
    )
}

fn notification_surface(class: &str) -> bool {
    system_panel(class) || matches!(class, "ToastWnd" | "ToastWindow" | "tooltips_class32")
}

fn class_name(hwnd: HWND) -> Option<String> {
    let mut name = [0u16; 256];
    let len = unsafe { GetClassNameW(hwnd, &mut name) };
    (len > 0).then(|| String::from_utf16_lossy(&name[..len as usize]))
}

pub fn notification(hwnd: HWND) -> bool {
    class_name(hwnd).is_none_or(|name| notification_surface(&name))
}

fn potentially_translucent(style: u32) -> bool {
    style & (WS_EX_LAYERED.0 | WS_EX_TRANSPARENT.0) != 0
}

fn floating(style: u32) -> bool {
    potentially_translucent(style)
        || style & (WS_EX_TOPMOST.0 | WS_EX_NOACTIVATE.0 | WS_EX_TOOLWINDOW.0) != 0
}

fn windows(whole: bool, candidates: Option<&mut Vec<Candidate>>) -> Result<Vec<Window>, String> {
    struct State<'a> {
        candidates: Option<&'a mut Vec<Candidate>>,
        z_order: usize,
        whole: bool,
        rows: Vec<Window>,
        destroyed: bool,
    }
    unsafe extern "system" fn visit(hwnd: HWND, param: LPARAM) -> BOOL {
        let state = &mut *(param.0 as *mut State);
        let z_order = state.z_order;
        state.z_order += 1;
        if !IsWindowVisible(hwnd).as_bool() {
            return BOOL(1);
        }
        if IsIconic(hwnd).as_bool() {
            if let Some(out) = &mut state.candidates {
                out.push(Candidate {
                    hwnd,
                    z_order,
                    observed: None,
                });
            }
            return BOOL(1);
        }
        let mut pid = 0;
        if GetWindowThreadProcessId(hwnd, Some(&mut pid)) == 0 || pid == 0 {
            state.destroyed = !IsWindow(Some(hwnd)).as_bool();
            return BOOL(0);
        }
        // Our click-through annotation surface spans a monitor. Windows excludes
        // it from capture, or in demo mode BitBlt omits layered surfaces.
        if pid == std::process::id() {
            return BOOL(1);
        }
        let mut rect = RECT::default();
        if GetWindowRect(hwnd, &mut rect).is_err() {
            state.destroyed = !IsWindow(Some(hwnd)).as_bool();
            return BOOL(0);
        }
        if rect.left >= rect.right || rect.top >= rect.bottom {
            return BOOL(1);
        }
        let mut cloaked = 0u32;
        let known = DwmGetWindowAttribute(
            hwnd,
            DWMWA_CLOAKED,
            std::ptr::addr_of_mut!(cloaked).cast(),
            size_of::<u32>() as u32,
        )
        .is_ok();
        let mut frame = RECT::default();
        let framed = DwmGetWindowAttribute(
            hwnd,
            DWMWA_EXTENDED_FRAME_BOUNDS,
            std::ptr::addr_of_mut!(frame).cast(),
            size_of::<RECT>() as u32,
        )
        .is_ok();
        // Zero is also a valid style. Never treat a failed query as proof of opacity.
        SetLastError(ERROR_SUCCESS);
        let ex_style = GetWindowLongW(hwnd, GWL_EXSTYLE) as u32;
        let style_known = ex_style != 0 || GetLastError() == ERROR_SUCCESS;
        let root = GetAncestor(hwnd, GA_ROOTOWNER).0 as usize as u64;
        let bounds = Bounds::from(rect);
        let visible_frame = if framed {
            Bounds::from(frame)
        } else {
            bounds.inset(12)
        };
        let class = class_name(hwnd);
        if class.is_none() && !IsWindow(Some(hwnd)).as_bool() {
            state.destroyed = true;
            return BOOL(0);
        }
        let private = !known
            || !style_known
            || class.as_deref().is_none_or(notification_surface)
            || !shareable(hwnd)
            || (state.whole && {
                let process = crate::input::process_name_for_hwnd(hwnd);
                process.is_empty() || is_protected_process(&process)
            });
        if !private && cloaked == 0 {
            if let Some(out) = &mut state.candidates {
                out.push(Candidate {
                    hwnd,
                    z_order,
                    observed: Some((pid, rect)),
                });
            }
        }
        state.rows.push(Window {
            id: hwnd.0 as usize as u64,
            root,
            pid,
            bounds: bounds.union(visible_frame),
            visible_frame,
            private,
            desktop: matches!(class.as_deref(), Some("Progman" | "WorkerW")),
            cloaked: cloaked != 0,
            ex_style,
        });
        BOOL(1)
    }
    let mut state = State {
        candidates,
        z_order: 0,
        whole,
        rows: Vec::new(),
        destroyed: false,
    };
    unsafe { EnumWindows(Some(visit), LPARAM(&mut state as *mut State as isize)) }
        .map_err(|_| if state.destroyed { TRANSIENT } else { UNAVAILABLE })?;
    Ok(state.rows)
}

#[derive(Debug, PartialEq, Eq)]
pub struct Mask {
    crop: Bounds,
    hidden: Vec<Bounds>,
}

impl Mask {
    #[cfg(test)]
    pub(crate) fn synthetic(crop: RectDto) -> Self {
        Self {
            crop: Bounds(crop.x, crop.y, crop.x + crop.width, crop.y + crop.height),
            hidden: vec![],
        }
    }

    pub fn observe(area: RectDto, foreground: u64, whole: bool) -> Result<Self, String> {
        Self::observe_with_inventory(area, foreground, whole, None)
    }

    pub(crate) fn observe_with_inventory(
        area: RectDto,
        foreground: u64,
        whole: bool,
        candidates: Option<&mut Vec<Candidate>>,
    ) -> Result<Self, String> {
        let rows = windows(whole, candidates);
        let focused = unsafe { GetForegroundWindow() };
        check_foreground(foreground, focused.0 as usize as u64)?;
        let rows = rows?;
        let bounds = Bounds(
            area.x,
            area.y,
            area.x.saturating_add(area.width),
            area.y.saturating_add(area.height),
        );
        Self::plan(bounds, foreground, &rows, whole).map_err(|reason| {
            if !unsafe { IsWindow(Some(focused)).as_bool() } {
                TRANSIENT.to_string()
            } else if !shareable(focused) {
                super::BLOCKED.to_string()
            } else if class_name(focused).as_deref().is_some_and(system_panel) {
                SYSTEM_PANEL.to_string()
            } else {
                reason.to_string()
            }
        })
    }

    // EnumWindows returns topmost first. Only the focused ownership group can
    // expand the crop. A second unowned document in the same process cannot.
    fn plan(area: Bounds, foreground: u64, rows: &[Window], whole: bool) -> Result<Self, &'static str> {
        let target = rows
            .iter()
            .find(|w| w.id == foreground && !w.private && !w.cloaked)
            .ok_or(UNAVAILABLE)?;
        let task = |w: &Window| {
            w.pid == target.pid
                && (w.id == foreground || (target.root != 0 && w.root == target.root))
        };
        let mut crop = None;
        let mut visible = Vec::new();
        let mut covers = Vec::new();
        let mut deferred = Vec::new();
        for (z, w) in rows.iter().enumerate().filter(|(_, w)| !w.cloaked) {
            let Some(rect) = w.bounds.intersect(area) else {
                continue;
            };
            if !w.private && !w.desktop && task(w) && !whole {
                if let Some(inner) = w.visible_frame.intersect(area) {
                    crop = Some(crop.map_or(inner, |b: Bounds| b.union(inner)));
                    let mut parts = vec![inner];
                    // Rounded DWM corners can show the desktop behind a window.
                    let Bounds(l, t, r, b) = w.visible_frame;
                    let edge = 16.min(((r - l) / 4).min((b - t) / 4));
                    let corners = [
                        Bounds(l, t, l + edge, t + edge),
                        Bounds(r - edge, t, r, t + edge),
                        Bounds(l, b - edge, l + edge, b),
                        Bounds(r - edge, b - edge, r, b),
                    ];
                    for cover in covers.iter().chain(&corners) {
                        parts = subtract(parts, *cover);
                    }
                    if potentially_translucent(w.ex_style) {
                        deferred.push((&rows[z + 1..], parts));
                    } else {
                        visible.extend(parts);
                    }
                }
            } else if w.private || !whole || (floating(w.ex_style) && !task(w)) {
                // Expand before clipping so shadows and antialiasing cannot
                // bleed into the task during downsampling or JPEG compression.
                covers.push(rect.inset(-8));
            }
        }
        if whole {
            return Ok(Self {
                crop: area,
                hidden: covers,
            });
        }
        // A layered task surface can reveal lower windows. Allow the desktop
        // and the task's own windows behind it, unless marked private.
        for (below, mut parts) in deferred {
            for w in below {
                if parts.is_empty() {
                    break;
                }
                if w.cloaked || (!w.private && (w.desktop || task(w))) {
                    continue;
                }
                let cover = w.bounds.inset(-8);
                if parts.iter().any(|part| part.intersect(cover).is_some()) {
                    parts = subtract(parts, cover);
                }
            }
            visible.extend(parts);
        }
        // An explicitly selected second monitor may have no task window yet.
        // Leave the planner its coordinate system and local focus options only.
        let crop = crop.unwrap_or(area);
        let mut hidden = vec![crop];
        for rect in visible {
            hidden = subtract(hidden, rect);
        }
        Ok(Self { crop, hidden })
    }

    pub fn crop(&self) -> RectDto {
        self.crop.rect()
    }

    pub fn apply(&self, after: &Self, bgra: &mut [u8], strict: bool) -> Result<Vec<RectDto>, String> {
        if self.crop != after.crop || (strict && self != after) {
            return Err(TRANSIENT.into());
        }
        let area = self.crop();
        if bgra.len() != area.width as usize * area.height as usize * 4 {
            return Err(UNAVAILABLE.into());
        }
        let mut hidden = Vec::new();
        for mask in self
            .hidden
            .iter()
            .chain(after.hidden.iter().filter(|r| !self.hidden.contains(r)))
        {
            if let Some(bounds) = mask.intersect(self.crop) {
                hidden.push(bounds.rect());
            }
        }
        mask_region(area, &hidden, bgra);
        Ok(hidden)
    }
}

// Apply the same exclusions to a smaller local validation crop. Only the
// count of masked rectangles crosses the helper boundary.
pub(crate) fn mask_region(area: RectDto, hidden: &[RectDto], bgra: &mut [u8]) {
    let bounds = |r: RectDto| Bounds(r.x, r.y, r.x.saturating_add(r.width), r.y.saturating_add(r.height));
    for mask in hidden {
        let Some(Bounds(l, t, r, b)) = bounds(*mask).intersect(bounds(area)) else {
            continue;
        };
        for y in t..b {
            let offset = (y - area.y) as usize * area.width as usize;
            bgra[(offset + (l - area.x) as usize) * 4..(offset + (r - area.x) as usize) * 4]
                .fill(0);
        }
    }
}

fn subtract(parts: Vec<Bounds>, cover: Bounds) -> Vec<Bounds> {
    let mut out = Vec::new();
    for rect in parts {
        rect.subtract(cover, &mut out);
    }
    out
}

#[test]
fn only_known_changes_are_transient() {
    assert_eq!(check_foreground(7, 0).unwrap_err(), TRANSIENT);
    assert_eq!(check_foreground(0, 0).unwrap_err(), UNAVAILABLE);
    let before = Mask { crop: Bounds(0, 0, 4, 2), hidden: vec![] };
    for crop in [Bounds(1, 0, 5, 2), Bounds(0, 0, 2, 2)] {
        let after = Mask { crop, hidden: vec![] };
        assert_eq!(before.apply(&after, &mut [1; 32], false).unwrap_err(), TRANSIENT);
    }
    assert_eq!(before.apply(&before, &mut [], false).unwrap_err(), UNAVAILABLE);
}
