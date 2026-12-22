use std::collections::{HashSet, VecDeque};
use std::sync::mpsc;
use std::sync::Mutex;
use std::thread;
use std::time::{Duration, Instant};

use serde::Serialize;
use windows::core::Interface;
use windows::Win32::Foundation::{HWND, POINT, RECT};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED,
};
use windows::Win32::System::Variant::VARIANT;
use windows::Win32::UI::Accessibility::{
    CUIAutomation, CUIAutomation8, IUIAutomation, IUIAutomation2, IUIAutomationCacheRequest,
    IUIAutomationElement, TreeScope_Children, TreeScope_Descendants, TreeScope_Element,
    UIA_BoundingRectanglePropertyId, UIA_ButtonControlTypeId, UIA_CheckBoxControlTypeId,
    UIA_ComboBoxControlTypeId, UIA_ControlTypePropertyId, UIA_CustomControlTypeId,
    UIA_DocumentControlTypeId, UIA_EditControlTypeId, UIA_GroupControlTypeId,
    UIA_HasKeyboardFocusPropertyId, UIA_HyperlinkControlTypeId,
    UIA_ImageControlTypeId, UIA_IsEnabledPropertyId, UIA_IsOffscreenPropertyId,
    UIA_ListItemControlTypeId, UIA_MenuItemControlTypeId, UIA_NamePropertyId,
    UIA_NativeWindowHandlePropertyId, UIA_RadioButtonControlTypeId, UIA_ScrollBarControlTypeId,
    UIA_SeparatorControlTypeId, UIA_SplitButtonControlTypeId, UIA_TabItemControlTypeId,
    UIA_TextControlTypeId, UIA_ThumbControlTypeId, UIA_TreeItemControlTypeId, UIA_CONTROLTYPE_ID,
};
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetForegroundWindow, GetWindowRect, IsIconic, IsWindow, IsWindowVisible,
    GA_ROOT,
};

use crate::input::{process_name_for_hwnd, virtual_desktop_bounds, window_title};
use crate::privacy;
use crate::protocol::{RectDto, UiElementDto};

const TRANSACTION_TIMEOUT_MS: u32 = 60;
/// A page with thousands of controls can't list them in one go, and keeps working on the question long after
/// nobody waits for it. Use the slower walk there for a while instead of asking again.
static SLOW_WINDOW: Mutex<Option<(i64, Instant)>> = Mutex::new(None);
const SLOW_WINDOW_FOR: Duration = Duration::from_secs(30);
const DEFAULT_MAX_ELEMENTS: usize = 60;
const MAX_ELEMENTS_CAP: usize = 200;
const DEFAULT_BUDGET_MS: u64 = 65;
const MIN_BUDGET_MS: u64 = 20;
const MAX_BUDGET_MS: u64 = 250;
const MAX_VISITED_NODES: usize = 700;
const MAX_TREE_DEPTH: u8 = 16;
const MAX_NAME_CHARS: usize = 120;

#[derive(Debug, Clone, Serialize)]
pub struct UiElementsResult {
    pub hwnd: i64,
    pub active_window: String,
    pub active_process: String,
    pub window_rect: RectDto,
    pub elements: Vec<UiElementDto>,
    pub total: usize,
    pub truncated: bool,
    pub timed_out: bool,
    pub uia_ms: u64,
    pub capture_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct FindUiElementResult {
    pub hwnd: i64,
    pub query: String,
    pub elements: Vec<UiElementDto>,
    pub matched: Option<UiElementDto>,
    pub timed_out: bool,
    pub uia_ms: u64,
    pub capture_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct ValidateUiElementResult {
    pub valid: bool,
    pub hwnd: i64,
    pub element: Option<UiElementDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
    pub uia_ms: u64,
    pub capture_ms: u64,
}

enum UiaJob {
    List {
        hwnd: usize,
        max_elements: usize,
        focused_only: bool,
        budget: Duration,
        reply: mpsc::Sender<Result<UiElementsResult, String>>,
    },
    Find {
        hwnd: usize,
        query: String,
        control_type: Option<String>,
        max_elements: usize,
        budget: Duration,
        reply: mpsc::Sender<Result<FindUiElementResult, String>>,
    },
    Validate {
        hwnd: usize,
        point: Option<(i32, i32)>,
        name: Option<String>,
        control_type: Option<String>,
        budget: Duration,
        reply: mpsc::Sender<Result<ValidateUiElementResult, String>>,
    },
    Shutdown,
}

/// Dedicated COM MTA UI Automation service. Isolates cross-process COM calls onto a worker
/// thread and enforces strict wall-clock budgets so hung apps never stall stdin or input cancel.
pub struct UiaService {
    tx: Mutex<Option<mpsc::Sender<UiaJob>>>,
}

impl UiaService {
    pub fn new() -> Self {
        let tx = spawn_uia_worker();
        Self { tx: Mutex::new(tx) }
    }

    fn send_or_respawn(&self, job: UiaJob) -> Result<(), String> {
        let mut guard = self.tx.lock().unwrap();
        let job = if let Some(ref tx) = *guard {
            match tx.send(job) {
                Ok(()) => return Ok(()),
                Err(mpsc::SendError(failed_job)) => {
                    *guard = None;
                    failed_job
                }
            }
        } else {
            job
        };
        *guard = spawn_uia_worker();
        if let Some(ref tx) = *guard {
            tx.send(job).map_err(|_| "uia worker unavailable".into())
        } else {
            Err("uia worker unavailable".into())
        }
    }

    fn replace_stalled_worker(&self) {
        let mut guard = self.tx.lock().unwrap();
        // Detach the wedged worker so future calls get a fresh COM MTA thread.
        *guard = spawn_uia_worker();
    }

    pub fn shutdown(&self) {
        let mut guard = self.tx.lock().unwrap();
        if let Some(tx) = guard.take() {
            let _ = tx.send(UiaJob::Shutdown);
        }
    }

    pub fn list_elements(
        &self,
        hwnd_opt: Option<i64>,
        max_elements: Option<usize>,
        timeout_ms: Option<u64>,
        focused_only: bool,
    ) -> Result<UiElementsResult, String> {
        let started = Instant::now();
        let (hwnd, title, process, win_rect) = resolve_and_guard_target_hwnd(hwnd_opt)?;
        let limit = max_elements
            .unwrap_or(DEFAULT_MAX_ELEMENTS)
            .clamp(1, MAX_ELEMENTS_CAP);
        let budget = Duration::from_millis(
            timeout_ms
                .unwrap_or(DEFAULT_BUDGET_MS)
                .clamp(MIN_BUDGET_MS, MAX_BUDGET_MS),
        );
        let (reply_tx, reply_rx) = mpsc::channel();
        self.send_or_respawn(UiaJob::List {
            hwnd: hwnd.0 as usize,
            max_elements: limit,
            focused_only,
            budget,
            reply: reply_tx,
        })?;
        match reply_rx.recv_timeout(budget + Duration::from_millis(30)) {
            Ok(res) => res,
            Err(_) => {
                self.replace_stalled_worker();
                let ms = started.elapsed().as_millis() as u64;
                Ok(UiElementsResult {
                    hwnd: hwnd.0 as usize as i64,
                    active_window: title,
                    active_process: process,
                    window_rect: win_rect,
                    elements: Vec::new(),
                    total: 0,
                    truncated: false,
                    timed_out: true,
                    uia_ms: ms,
                    capture_ms: ms,
                })
            }
        }
    }

    pub fn find_element(
        &self,
        hwnd_opt: Option<i64>,
        query: String,
        control_type: Option<String>,
        max_elements: Option<usize>,
        timeout_ms: Option<u64>,
    ) -> Result<FindUiElementResult, String> {
        let started = Instant::now();
        let trimmed = query.trim().to_string();
        if trimmed.is_empty() {
            return Err("empty ui query".into());
        }
        let (hwnd, _, _, _) = resolve_and_guard_target_hwnd(hwnd_opt)?;
        let limit = max_elements.unwrap_or(10).clamp(1, MAX_ELEMENTS_CAP);
        let budget = Duration::from_millis(
            timeout_ms
                .unwrap_or(DEFAULT_BUDGET_MS)
                .clamp(MIN_BUDGET_MS, MAX_BUDGET_MS),
        );
        let (reply_tx, reply_rx) = mpsc::channel();
        self.send_or_respawn(UiaJob::Find {
            hwnd: hwnd.0 as usize,
            query: trimmed.clone(),
            control_type,
            max_elements: limit,
            budget,
            reply: reply_tx,
        })?;
        match reply_rx.recv_timeout(budget + Duration::from_millis(30)) {
            Ok(res) => res,
            Err(_) => {
                self.replace_stalled_worker();
                let ms = started.elapsed().as_millis() as u64;
                Ok(FindUiElementResult {
                    hwnd: hwnd.0 as usize as i64,
                    query: trimmed,
                    elements: Vec::new(),
                    matched: None,
                    timed_out: true,
                    uia_ms: ms,
                    capture_ms: ms,
                })
            }
        }
    }

    pub fn validate_element(
        &self,
        hwnd_opt: Option<i64>,
        x: Option<i32>,
        y: Option<i32>,
        name: Option<String>,
        control_type: Option<String>,
        timeout_ms: Option<u64>,
    ) -> Result<ValidateUiElementResult, String> {
        let started = Instant::now();
        let (hwnd, _, _, _) = resolve_and_guard_target_hwnd(hwnd_opt)?;
        let point = x.zip(y);
        if point.is_none()
            && name.as_deref().map(str::trim).unwrap_or("").is_empty()
            && control_type
                .as_deref()
                .map(str::trim)
                .unwrap_or("")
                .is_empty()
        {
            return Err("x/y or name/control_type required".into());
        }
        let budget = Duration::from_millis(
            timeout_ms
                .unwrap_or(DEFAULT_BUDGET_MS)
                .clamp(MIN_BUDGET_MS, MAX_BUDGET_MS),
        );
        let (reply_tx, reply_rx) = mpsc::channel();
        self.send_or_respawn(UiaJob::Validate {
            hwnd: hwnd.0 as usize,
            point,
            name,
            control_type,
            budget,
            reply: reply_tx,
        })?;
        match reply_rx.recv_timeout(budget + Duration::from_millis(30)) {
            Ok(res) => res,
            Err(_) => {
                self.replace_stalled_worker();
                let ms = started.elapsed().as_millis() as u64;
                Ok(ValidateUiElementResult {
                    valid: false,
                    hwnd: hwnd.0 as usize as i64,
                    element: None,
                    reason: Some("timed_out".into()),
                    uia_ms: ms,
                    capture_ms: ms,
                })
            }
        }
    }
}

pub(crate) fn resolve_and_guard_target_hwnd(
    hwnd_opt: Option<i64>,
) -> Result<(HWND, String, String, RectDto), String> {
    if !privacy::unlocked() {
        return Err(privacy::BLOCKED.into());
    }
    let hwnd = match hwnd_opt {
        Some(h) if h > 0 => HWND(h as usize as *mut std::ffi::c_void),
        _ => unsafe { GetForegroundWindow() },
    };
    if hwnd.0.is_null() || !unsafe { IsWindow(Some(hwnd)).as_bool() } {
        return Err("target window unavailable".into());
    }
    let process = process_name_for_hwnd(hwnd);
    let title = window_title(hwnd);
    if !privacy::permitted(&title, &process) || !privacy::shareable(hwnd) {
        return Err(privacy::BLOCKED.into());
    }
    let mut rect = RECT::default();
    let win_rect = if unsafe { GetWindowRect(hwnd, &mut rect) }.is_ok() {
        RectDto {
            x: rect.left,
            y: rect.top,
            width: (rect.right - rect.left).max(0),
            height: (rect.bottom - rect.top).max(0),
        }
    } else {
        RectDto {
            x: 0,
            y: 0,
            width: 0,
            height: 0,
        }
    };
    Ok((hwnd, title, process, win_rect))
}

fn spawn_uia_worker() -> Option<mpsc::Sender<UiaJob>> {
    let (tx, rx) = mpsc::channel::<UiaJob>();
    let spawned = thread::Builder::new()
        .name("dudan-live-uia".to_string())
        .spawn(move || unsafe {
            let com_ok = CoInitializeEx(None, COINIT_MULTITHREADED).is_ok();
            let automation = create_automation();
            while let Ok(job) = rx.recv() {
                match job {
                    UiaJob::Shutdown => break,
                    UiaJob::List {
                        hwnd,
                        max_elements,
                        focused_only,
                        budget,
                        reply,
                    } => {
                        let res = match automation.as_ref() {
                            Some(auto) => collect_window_elements(
                                auto,
                                HWND(hwnd as *mut std::ffi::c_void),
                                max_elements,
                                budget,
                                focused_only,
                            ),
                            None => Err("ui automation unavailable".into()),
                        };
                        let _ = reply.send(res);
                    }
                    UiaJob::Find {
                        hwnd,
                        query,
                        control_type,
                        max_elements,
                        budget,
                        reply,
                    } => {
                        let res = match automation.as_ref() {
                            Some(auto) => run_find_element(
                                auto,
                                HWND(hwnd as *mut std::ffi::c_void),
                                &query,
                                control_type.as_deref(),
                                max_elements,
                                budget,
                            ),
                            None => Err("ui automation unavailable".into()),
                        };
                        let _ = reply.send(res);
                    }
                    UiaJob::Validate {
                        hwnd,
                        point,
                        name,
                        control_type,
                        budget,
                        reply,
                    } => {
                        let res = match automation.as_ref() {
                            Some(auto) => run_validate_element(
                                auto,
                                HWND(hwnd as *mut std::ffi::c_void),
                                point,
                                name.as_deref(),
                                control_type.as_deref(),
                                budget,
                            ),
                            None => Err("ui automation unavailable".into()),
                        };
                        let _ = reply.send(res);
                    }
                }
            }
            drop(automation);
            if com_ok {
                CoUninitialize();
            }
        });
    if spawned.is_ok() {
        Some(tx)
    } else {
        None
    }
}

unsafe fn create_automation() -> Option<IUIAutomation> {
    if let Ok(auto2) =
        CoCreateInstance::<_, IUIAutomation2>(&CUIAutomation8, None, CLSCTX_INPROC_SERVER)
    {
        // Cap individual cross-process COM provider calls so sluggish apps cannot freeze us.
        let _ = auto2.SetConnectionTimeout(50);
        let _ = auto2.SetTransactionTimeout(TRANSACTION_TIMEOUT_MS);
        if let Ok(auto) = auto2.cast::<IUIAutomation>() {
            return Some(auto);
        }
    }
    CoCreateInstance::<_, IUIAutomation>(&CUIAutomation, None, CLSCTX_INPROC_SERVER).ok()
}

unsafe fn build_cache_request(
    auto: &IUIAutomation,
) -> windows::core::Result<IUIAutomationCacheRequest> {
    let req = auto.CreateCacheRequest()?;
    req.AddProperty(UIA_NamePropertyId)?;
    req.AddProperty(UIA_ControlTypePropertyId)?;
    req.AddProperty(UIA_BoundingRectanglePropertyId)?;
    req.AddProperty(UIA_IsEnabledPropertyId)?;
    req.AddProperty(UIA_IsOffscreenPropertyId)?;
    req.AddProperty(UIA_HasKeyboardFocusPropertyId)?;
    req.AddProperty(UIA_NativeWindowHandlePropertyId)?;
    req.SetTreeScope(TreeScope_Element)?;
    Ok(req)
}

/// Every type `control_type_label` knows. Naming them keeps text and layout out of the answer.
const CONTROL_TYPES: [UIA_CONTROLTYPE_ID; 12] = [
    UIA_ButtonControlTypeId,
    UIA_SplitButtonControlTypeId,
    UIA_HyperlinkControlTypeId,
    UIA_TabItemControlTypeId,
    UIA_MenuItemControlTypeId,
    UIA_EditControlTypeId,
    UIA_ListItemControlTypeId,
    UIA_CheckBoxControlTypeId,
    UIA_RadioButtonControlTypeId,
    UIA_ComboBoxControlTypeId,
    UIA_TreeItemControlTypeId,
    UIA_DocumentControlTypeId,
];

#[allow(non_upper_case_globals)]
pub fn control_type_label(id: UIA_CONTROLTYPE_ID) -> Option<&'static str> {
    match id {
        UIA_ButtonControlTypeId | UIA_SplitButtonControlTypeId => Some("button"),
        UIA_HyperlinkControlTypeId => Some("link"),
        UIA_TabItemControlTypeId => Some("tab"),
        UIA_MenuItemControlTypeId => Some("menuitem"),
        UIA_EditControlTypeId => Some("edit"),
        UIA_ListItemControlTypeId => Some("listitem"),
        UIA_CheckBoxControlTypeId => Some("checkbox"),
        UIA_RadioButtonControlTypeId => Some("radio"),
        UIA_ComboBoxControlTypeId => Some("combobox"),
        UIA_TreeItemControlTypeId => Some("treeitem"),
        UIA_DocumentControlTypeId => Some("document"),
        _ => None,
    }
}

#[allow(non_upper_case_globals)]
fn is_non_container_leaf(id: UIA_CONTROLTYPE_ID, resolved: bool) -> bool {
    // A resolved push button already represents its text and icon. A COM call
    // per button can exhaust the scan before reaching a sibling form.
    (resolved && id == UIA_ButtonControlTypeId)
        || matches!(
            id,
            UIA_TextControlTypeId
                | UIA_ImageControlTypeId
                | UIA_SeparatorControlTypeId
                | UIA_ScrollBarControlTypeId
                | UIA_ThumbControlTypeId
        )
}

pub fn clean_element_name(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(MAX_NAME_CHARS));
    let mut prev_space = true;
    let mut chars = 0usize;
    for ch in raw.chars() {
        let mapped = if ch.is_whitespace() { ' ' } else { ch };
        if mapped == ' ' {
            if prev_space {
                continue;
            }
            prev_space = true;
        } else {
            prev_space = false;
        }
        if chars >= MAX_NAME_CHARS {
            break;
        }
        out.push(mapped);
        chars += 1;
    }
    out.trim_end().to_string()
}

pub fn rect_on_desktop(rect: &RectDto, desk: (i32, i32, i32, i32)) -> bool {
    if rect.width < 4 || rect.height < 4 {
        return false;
    }
    let (vx, vy, vw, vh) = desk;
    let r_right = rect.x.saturating_add(rect.width);
    let r_bottom = rect.y.saturating_add(rect.height);
    let d_right = vx.saturating_add(vw);
    let d_bottom = vy.saturating_add(vh);
    r_right > vx && rect.x < d_right && r_bottom > vy && rect.y < d_bottom
}

unsafe fn extract_cached_element(
    elem: &IUIAutomationElement,
    hwnd_val: i64,
    desk: (i32, i32, i32, i32),
) -> Option<(UiElementDto, UIA_CONTROLTYPE_ID)> {
    let ct = elem.CachedControlType().ok()?;
    let label = control_type_label(ct)?;
    if !elem.CachedIsEnabled().ok()?.as_bool() {
        return None;
    }
    if elem.CachedIsOffscreen().ok()?.as_bool() {
        return None;
    }
    let r = elem.CachedBoundingRectangle().ok()?;
    let w = r.right.saturating_sub(r.left);
    let h = r.bottom.saturating_sub(r.top);
    let rect = RectDto {
        x: r.left,
        y: r.top,
        width: w,
        height: h,
    };
    if !rect_on_desktop(&rect, desk) {
        return None;
    }
    let focused = elem
        .CachedHasKeyboardFocus()
        .map(|b| b.as_bool())
        .unwrap_or(false);
    let raw_name = elem
        .CachedName()
        .map(|b| b.to_string())
        .unwrap_or_default();
    let name = clean_element_name(&raw_name);
    let allow_empty_name = matches!(label, "edit" | "combobox" | "document") || focused;
    if name.is_empty() && !allow_empty_name {
        return None;
    }
    let center_x = rect.x.saturating_add(rect.width / 2);
    let center_y = rect.y.saturating_add(rect.height / 2);
    Some((
        UiElementDto {
            id: 0, // assigned sequentially after dedup
            name,
            control_type: label.to_string(),
            rect,
            center_x,
            center_y,
            focused,
            hwnd: hwnd_val,
        },
        ct,
    ))
}

// Focus is global. Trace it to a native root before exposing even the element name.
// A missing parent, another app taking focus or a slow provider yields no match.
unsafe fn focused_in_window(
    auto: &IUIAutomation,
    hwnd: HWND,
    request: &IUIAutomationCacheRequest,
    deadline: Instant,
) -> Option<UiElementDto> {
    if GetForegroundWindow() != hwnd {
        return None;
    }
    let focus = auto.GetFocusedElementBuildCache(request).ok()?;
    let walker = auto.ControlViewWalker().ok()?;
    let mut node = focus.clone();
    for _ in 0..MAX_TREE_DEPTH {
        if Instant::now() >= deadline {
            break;
        }
        let native = node.CachedNativeWindowHandle().ok()?;
        if !native.0.is_null() {
            if GetAncestor(native, GA_ROOT) != hwnd || GetForegroundWindow() != hwnd {
                return None;
            }
            let (mut elem, _) =
                extract_cached_element(&focus, hwnd.0 as usize as i64, virtual_desktop_bounds())?;
            elem.id = 1;
            return elem.focused.then_some(elem);
        }
        node = walker.GetParentElementBuildCache(&node, request).ok()?;
    }
    None
}

/// One request for every visible control. Asking container by container spends the whole budget on
/// round trips: a normal web page then shows about 15 of its 100 controls.
unsafe fn all_at_once(
    auto: &IUIAutomation,
    root: &IUIAutomationElement,
    request: &IUIAutomationCacheRequest,
    hwnd: i64,
    desk: (i32, i32, i32, i32),
    max_elements: usize,
    budget: Duration,
) -> Option<(Vec<UiElementDto>, bool)> {
    let of_type = |t: &UIA_CONTROLTYPE_ID| auto.CreatePropertyCondition(UIA_ControlTypePropertyId, &VARIANT::from(t.0));
    let mut wanted = of_type(&CONTROL_TYPES[0]).ok()?;
    for kind in &CONTROL_TYPES[1..] {
        wanted = auto.CreateOrCondition(&wanted, &of_type(kind).ok()?).ok()?;
    }
    let visible = auto.CreatePropertyCondition(UIA_IsOffscreenPropertyId, &VARIANT::from(false)).ok()?;
    let wanted = auto.CreateAndCondition(&wanted, &visible).ok()?;
    let limits = auto.cast::<IUIAutomation2>().ok()?;
    // Leave time for the slower route when this one gets no answer.
    limits.SetTransactionTimeout(budget.as_millis() as u32 * 3 / 4).ok()?;
    let found = root.FindAllBuildCache(TreeScope_Descendants, &wanted, request);
    let _ = limits.SetTransactionTimeout(TRANSACTION_TIMEOUT_MS);
    let found = found.ok()?;
    let mut elements: Vec<UiElementDto> = Vec::new();
    let mut seen = HashSet::new();
    for i in 0..found.Length().ok()? {
        let Some((mut dto, _)) = found.GetElement(i).ok().and_then(|e| extract_cached_element(&e, hwnd, desk)) else {
            continue;
        };
        if elements.len() >= max_elements {
            return Some((elements, true));
        }
        let r = dto.rect;
        if seen.insert((dto.control_type.clone(), dto.name.clone(), r.x, r.y, r.width, r.height)) {
            dto.id = (elements.len() + 1) as u32;
            elements.push(dto);
        }
    }
    (!elements.is_empty()).then_some((elements, false))
}

unsafe fn collect_window_elements(
    auto: &IUIAutomation,
    hwnd: HWND,
    max_elements: usize,
    budget: Duration,
    focused_only: bool,
) -> Result<UiElementsResult, String> {
    let started = Instant::now();
    let deadline = started + budget;
    let hwnd_val = hwnd.0 as usize as i64;
    let title = window_title(hwnd);
    let process = process_name_for_hwnd(hwnd);

    let mut wr = RECT::default();
    let win_rect = if GetWindowRect(hwnd, &mut wr).is_ok() {
        RectDto {
            x: wr.left,
            y: wr.top,
            width: (wr.right - wr.left).max(0),
            height: (wr.bottom - wr.top).max(0),
        }
    } else {
        RectDto {
            x: 0,
            y: 0,
            width: 0,
            height: 0,
        }
    };

    if !IsWindowVisible(hwnd).as_bool() || IsIconic(hwnd).as_bool() {
        let ms = started.elapsed().as_millis() as u64;
        return Ok(UiElementsResult {
            hwnd: hwnd_val,
            active_window: title,
            active_process: process,
            window_rect: win_rect,
            elements: Vec::new(),
            total: 0,
            truncated: false,
            timed_out: false,
            uia_ms: ms,
            capture_ms: ms,
        });
    }

    let desk = virtual_desktop_bounds();
    let elem_req = match build_cache_request(auto) {
        Ok(r) => r,
        Err(_) => {
            let ms = started.elapsed().as_millis() as u64;
            return Ok(UiElementsResult {
                hwnd: hwnd_val,
                active_window: title,
                active_process: process,
                window_rect: win_rect,
                elements: Vec::new(),
                total: 0,
                truncated: false,
                timed_out: false,
                uia_ms: ms,
                capture_ms: ms,
            });
        }
    };
    if focused_only {
        let elements: Vec<_> = focused_in_window(auto, hwnd, &elem_req, deadline)
            .into_iter()
            .collect();
        let ms = started.elapsed().as_millis() as u64;
        return Ok(UiElementsResult {
            hwnd: hwnd_val,
            active_window: title,
            active_process: process,
            window_rect: win_rect,
            total: elements.len(),
            elements,
            truncated: false,
            timed_out: Instant::now() >= deadline,
            uia_ms: ms,
            capture_ms: ms,
        });
    }
    let Ok(control_cond) = auto.ControlViewCondition() else {
        let ms = started.elapsed().as_millis() as u64;
        return Ok(UiElementsResult {
            hwnd: hwnd_val,
            active_window: title,
            active_process: process,
            window_rect: win_rect,
            elements: Vec::new(),
            total: 0,
            truncated: false,
            timed_out: false,
            uia_ms: ms,
            capture_ms: ms,
        });
    };

    let Ok(root) = auto.ElementFromHandleBuildCache(hwnd, &elem_req) else {
        let ms = started.elapsed().as_millis() as u64;
        return Ok(UiElementsResult {
            hwnd: hwnd_val,
            active_window: title,
            active_process: process,
            window_rect: win_rect,
            elements: Vec::new(),
            total: 0,
            truncated: false,
            timed_out: false,
            uia_ms: ms,
            capture_ms: ms,
        });
    };

    // Set before asking, because a request that overruns may never come back to this thread.
    let ask_all = !SLOW_WINDOW.lock().unwrap().is_some_and(|(slow, at)| slow == hwnd_val && at.elapsed() < SLOW_WINDOW_FOR);
    let answer = ask_all.then(|| {
        *SLOW_WINDOW.lock().unwrap() = Some((hwnd_val, Instant::now()));
        let answer = all_at_once(auto, &root, &elem_req, hwnd_val, desk, max_elements, budget);
        if answer.is_some() && started.elapsed() < budget {
            *SLOW_WINDOW.lock().unwrap() = None;
        }
        answer
    });
    if let Some((elements, truncated)) = answer.flatten() {
        let ms = started.elapsed().as_millis() as u64;
        return Ok(UiElementsResult {
            hwnd: hwnd_val,
            active_window: title,
            active_process: process,
            window_rect: win_rect,
            total: elements.len(),
            elements,
            truncated,
            timed_out: false,
            uia_ms: ms,
            capture_ms: ms,
        });
    }

    // The app could not answer in one go. Walk its containers and keep what arrives in time.
    let mut elements: Vec<UiElementDto> = Vec::with_capacity(max_elements.min(64));
    let mut seen: HashSet<(String, String, i32, i32, i32, i32)> = HashSet::new();
    let mut queue: VecDeque<(IUIAutomationElement, u8)> = VecDeque::with_capacity(128);
    queue.push_back((root, 0));

    let mut visited = 0usize;
    let mut timed_out = false;
    let mut truncated = false;

    while let Some((node, depth)) = queue.pop_front() {
        if Instant::now() >= deadline {
            timed_out = true;
            truncated = true;
            break;
        }
        if elements.len() >= max_elements || visited >= MAX_VISITED_NODES {
            truncated = true;
            break;
        }

        // `FindAllBuildCache(TreeScope_Children, ...)` crosses child HWND boundaries
        // (Chromium/Electron `Chrome_RenderWidgetHostHWND`, Explorer `DirectUIHWND`, WebView2)
        // while caching all 7 properties per child in ONE COM round-trip per container.
        let Ok(children) = node.FindAllBuildCache(TreeScope_Children, &control_cond, &elem_req)
        else {
            continue;
        };
        let count = children.Length().unwrap_or(0).max(0);
        for i in 0..count {
            if Instant::now() >= deadline {
                timed_out = true;
                truncated = true;
                break;
            }
            if elements.len() >= max_elements || visited >= MAX_VISITED_NODES {
                truncated = true;
                break;
            }
            let Ok(child) = children.GetElement(i) else {
                continue;
            };
            visited += 1;

            let ct = child
                .CachedControlType()
                .unwrap_or(UIA_CONTROLTYPE_ID(0));

            let element = extract_cached_element(&child, hwnd_val, desk);
            let leaf = is_non_container_leaf(ct, element.is_some());
            if let Some((mut dto, _)) = element {
                let dedup_key = (
                    dto.control_type.clone(),
                    dto.name.clone(),
                    dto.rect.x,
                    dto.rect.y,
                    dto.rect.width,
                    dto.rect.height,
                );
                if seen.insert(dedup_key) {
                    dto.id = (elements.len() + 1) as u32;
                    elements.push(dto);
                }
            }

            if depth + 1 < MAX_TREE_DEPTH && !leaf && queue.len() < 400 {
                queue.push_back((child, depth + 1));
            }
        }
        if timed_out || truncated {
            break;
        }
    }

    let ms = started.elapsed().as_millis() as u64;
    let total = elements.len();
    Ok(UiElementsResult {
        hwnd: hwnd_val,
        active_window: title,
        active_process: process,
        window_rect: win_rect,
        elements,
        total,
        truncated,
        timed_out,
        uia_ms: ms,
        capture_ms: ms,
    })
}

pub fn rank_ui_matches(
    elements: Vec<UiElementDto>,
    query: &str,
    control_type: Option<&str>,
    limit: usize,
) -> Vec<UiElementDto> {
    let needle = query.trim().to_ascii_lowercase();
    let ct_filter = control_type
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());

    let mut scored: Vec<(u8, UiElementDto)> = elements
        .into_iter()
        .filter_map(|el| {
            if let Some(ref ct) = ct_filter {
                if !el.control_type.eq_ignore_ascii_case(ct) {
                    return None;
                }
            }
            let lower = el.name.to_ascii_lowercase();
            let rank = if lower == needle {
                0
            } else if lower.starts_with(&needle) {
                1
            } else if lower.contains(&needle) {
                2
            } else {
                return None;
            };
            Some((rank, el))
        })
        .collect();

    scored.sort_by_key(|(rank, el)| (*rank, !el.focused, el.name.len(), el.id));
    scored
        .into_iter()
        .take(limit)
        .map(|(_, el)| el)
        .collect()
}

unsafe fn run_find_element(
    auto: &IUIAutomation,
    hwnd: HWND,
    query: &str,
    control_type: Option<&str>,
    max_elements: usize,
    budget: Duration,
) -> Result<FindUiElementResult, String> {
    let started = Instant::now();
    let scan = collect_window_elements(
        auto,
        hwnd,
        max_elements.max(80).min(MAX_ELEMENTS_CAP),
        budget,
        false,
    )?;
    let matches = rank_ui_matches(scan.elements, query, control_type, max_elements);
    let matched = matches.first().cloned();
    let ms = started.elapsed().as_millis() as u64;
    Ok(FindUiElementResult {
        hwnd: hwnd.0 as usize as i64,
        query: query.to_string(),
        elements: matches,
        matched,
        timed_out: scan.timed_out,
        uia_ms: ms,
        capture_ms: ms,
    })
}

fn should_resolve_enclosing_control(
    hit_ct: UIA_CONTROLTYPE_ID,
    hit_name: &str,
    expected_name: &str,
    expected_role: &str,
) -> bool {
    let role = expected_role.trim();
    if role.is_empty() {
        return false;
    }
    if hit_ct == UIA_TextControlTypeId || hit_ct == UIA_ImageControlTypeId {
        return true;
    }
    if hit_ct == UIA_GroupControlTypeId || hit_ct == UIA_CustomControlTypeId {
        let trimmed = hit_name.trim();
        return trimmed.is_empty() || trimmed.eq_ignore_ascii_case(expected_name.trim());
    }
    if hit_ct == UIA_EditControlTypeId && role.eq_ignore_ascii_case("combobox") {
        return true;
    }
    if hit_ct == UIA_ButtonControlTypeId
        && hit_name.trim().is_empty()
        && (role.eq_ignore_ascii_case("combobox") || role.eq_ignore_ascii_case("button"))
    {
        return true;
    }
    false
}

fn matches_enclosing_control(
    element: &UiElementDto,
    name: &str,
    role: &str,
    x: i32,
    y: i32,
) -> bool {
    let rect = &element.rect;
    !name.is_empty()
        && element.control_type.eq_ignore_ascii_case(role)
        && element.name.eq_ignore_ascii_case(name)
        && (rect.x..rect.x.saturating_add(rect.width)).contains(&x)
        && (rect.y..rect.y.saturating_add(rect.height)).contains(&y)
}

unsafe fn run_validate_element(
    auto: &IUIAutomation,
    hwnd: HWND,
    point: Option<(i32, i32)>,
    name: Option<&str>,
    control_type: Option<&str>,
    budget: Duration,
) -> Result<ValidateUiElementResult, String> {
    let started = Instant::now();
    let hwnd_val = hwnd.0 as usize as i64;
    let desk = virtual_desktop_bounds();

    if let Some((x, y)) = point {
        let req = match build_cache_request(auto) {
            Ok(r) => r,
            Err(_) => {
                let ms = started.elapsed().as_millis() as u64;
                return Ok(ValidateUiElementResult {
                    valid: false,
                    hwnd: hwnd_val,
                    element: None,
                    reason: Some("uia_unavailable".into()),
                    uia_ms: ms,
                    capture_ms: ms,
                });
            }
        };
        let Ok(elem) = auto.ElementFromPointBuildCache(POINT { x, y }, &req) else {
            let ms = started.elapsed().as_millis() as u64;
            return Ok(ValidateUiElementResult {
                valid: false,
                hwnd: hwnd_val,
                element: None,
                reason: Some("not_found".into()),
                uia_ms: ms,
                capture_ms: ms,
            });
        };

        // Ensure the element under (x, y) does not belong to a protected process.
        if let Ok(native_hwnd) = elem.CachedNativeWindowHandle() {
            if !native_hwnd.0.is_null() {
                let root = GetAncestor(native_hwnd, GA_ROOT);
                let check_hwnd = if root.0.is_null() { native_hwnd } else { root };
                let proc_name = process_name_for_hwnd(check_hwnd);
                if privacy::is_protected_process(&proc_name) || !privacy::shareable(check_hwnd) {
                    return Err(privacy::BLOCKED.into());
                }
            }
        }

        let enabled = elem.CachedIsEnabled().map(|b| b.as_bool()).unwrap_or(false);
        let offscreen = elem
            .CachedIsOffscreen()
            .map(|b| b.as_bool())
            .unwrap_or(true);
        let ct = elem
            .CachedControlType()
            .unwrap_or(UIA_CONTROLTYPE_ID(0));
        let clean_name = clean_element_name(
            &elem
                .CachedName()
                .map(|b| b.to_string())
                .unwrap_or_default(),
        );
        // A control's center often hits its text, icon, decorative wrapper, or an inner
        // part of a composite control (such as an edit box or arrow inside a combobox).
        // Resolve only the first interactive ancestor, within the original time budget and hit bounds.
        if enabled && !offscreen {
            if let (Some(expected), Some(role)) = (name, control_type) {
                if should_resolve_enclosing_control(ct, &clean_name, expected, role) {
                    if let Ok(walker) = auto.ControlViewWalker() {
                        let mut child = elem.clone();
                        for _ in 0..4 {
                            if started.elapsed() >= budget {
                                break;
                            }
                            let Ok(parent) = walker.GetParentElementBuildCache(&child, &req) else {
                                break;
                            };
                            if let Ok(native) = parent.CachedNativeWindowHandle() {
                                if !native.0.is_null() && GetAncestor(native, GA_ROOT) != hwnd {
                                    break;
                                }
                            }
                            if parent.CachedControlType().ok().and_then(control_type_label).is_some() {
                                if let Some((mut control, _)) = extract_cached_element(&parent, hwnd_val, desk) {
                                    if matches_enclosing_control(&control, expected.trim(), role.trim(), x, y) {
                                        let ms = started.elapsed().as_millis() as u64;
                                        control.id = 1;
                                        return Ok(ValidateUiElementResult {
                                            valid: true,
                                            hwnd: hwnd_val,
                                            element: Some(control),
                                            reason: None,
                                            uia_ms: ms,
                                            capture_ms: ms,
                                        });
                                    }
                                }
                                break;
                            }
                            child = parent;
                        }
                    }
                }
            }
        }
        let ct_label = control_type_label(ct).unwrap_or("unknown").to_string();
        let r = elem.CachedBoundingRectangle().unwrap_or_default();
        let rect = RectDto {
            x: r.left,
            y: r.top,
            width: r.right.saturating_sub(r.left).max(0),
            height: r.bottom.saturating_sub(r.top).max(0),
        };
        let focused = elem
            .CachedHasKeyboardFocus()
            .map(|b| b.as_bool())
            .unwrap_or(false);

        let dto = UiElementDto {
            id: 1,
            name: clean_name.clone(),
            control_type: ct_label.clone(),
            rect,
            center_x: rect.x.saturating_add(rect.width / 2),
            center_y: rect.y.saturating_add(rect.height / 2),
            focused,
            hwnd: hwnd_val,
        };

        let mut reason = None;
        if !enabled {
            reason = Some("disabled".into());
        } else if offscreen || !rect_on_desktop(&rect, desk) {
            reason = Some("offscreen".into());
        } else if let Some(expected_ct) = control_type.map(str::trim).filter(|s| !s.is_empty()) {
            if !ct_label.eq_ignore_ascii_case(expected_ct) {
                reason = Some("control_type_mismatch".into());
            }
        }
        if reason.is_none() {
            if let Some(expected_name) = name.map(str::trim).filter(|s| !s.is_empty()) {
                if !clean_name
                    .to_ascii_lowercase()
                    .contains(&expected_name.to_ascii_lowercase())
                {
                    reason = Some("name_mismatch".into());
                }
            }
        }

        let ms = started.elapsed().as_millis() as u64;
        return Ok(ValidateUiElementResult {
            valid: reason.is_none(),
            hwnd: hwnd_val,
            element: Some(dto),
            reason,
            uia_ms: ms,
            capture_ms: ms,
        });
    }

    // Name/control_type validation via fast tree scan.
    let q = name.unwrap_or("").trim();
    let scan = collect_window_elements(auto, hwnd, 80, budget, false)?;
    let found = if !q.is_empty() {
        rank_ui_matches(scan.elements, q, control_type, 1)
            .into_iter()
            .next()
    } else if let Some(ct) = control_type.map(str::trim).filter(|s| !s.is_empty()) {
        scan.elements
            .into_iter()
            .find(|el| el.control_type.eq_ignore_ascii_case(ct))
    } else {
        None
    };

    let ms = started.elapsed().as_millis() as u64;
    Ok(ValidateUiElementResult {
        valid: found.is_some(),
        hwnd: hwnd_val,
        reason: if found.is_some() {
            None
        } else if scan.timed_out {
            Some("timed_out".into())
        } else {
            Some("not_found".into())
        },
        element: found,
        uia_ms: ms,
        capture_ms: ms,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn asks_for_exactly_the_types_it_can_name() {
        assert!(CONTROL_TYPES.iter().all(|t| control_type_label(*t).is_some()));
        assert_eq!((50_000..50_050).filter(|t| control_type_label(UIA_CONTROLTYPE_ID(*t)).is_some()).count(), CONTROL_TYPES.len());
    }

    #[test]
    fn maps_all_interactive_control_types_and_ignores_static_text() {
        assert_eq!(control_type_label(UIA_ButtonControlTypeId), Some("button"));
        assert_eq!(
            control_type_label(UIA_SplitButtonControlTypeId),
            Some("button")
        );
        assert_eq!(control_type_label(UIA_HyperlinkControlTypeId), Some("link"));
        assert_eq!(control_type_label(UIA_TabItemControlTypeId), Some("tab"));
        assert_eq!(
            control_type_label(UIA_MenuItemControlTypeId),
            Some("menuitem")
        );
        assert_eq!(control_type_label(UIA_EditControlTypeId), Some("edit"));
        assert_eq!(
            control_type_label(UIA_ListItemControlTypeId),
            Some("listitem")
        );
        assert_eq!(
            control_type_label(UIA_CheckBoxControlTypeId),
            Some("checkbox")
        );
        assert_eq!(
            control_type_label(UIA_ComboBoxControlTypeId),
            Some("combobox")
        );
        assert_eq!(
            control_type_label(UIA_TreeItemControlTypeId),
            Some("treeitem")
        );
        assert_eq!(
            control_type_label(UIA_DocumentControlTypeId),
            Some("document")
        );
        assert_eq!(control_type_label(UIA_TextControlTypeId), None);
        assert_eq!(control_type_label(UIA_ImageControlTypeId), None);
    }

    #[test]
    fn scan_skips_resolved_button_contents_but_keeps_nested_controls() {
        assert!(is_non_container_leaf(UIA_ButtonControlTypeId, true));
        assert!(!is_non_container_leaf(UIA_ButtonControlTypeId, false));
        assert!(!is_non_container_leaf(UIA_SplitButtonControlTypeId, true));
        assert!(!is_non_container_leaf(UIA_TreeItemControlTypeId, true));
    }

    #[test]
    fn cleans_and_truncates_element_names_safely_on_unicode() {
        assert_eq!(clean_element_name("  Save\n\tDraft  "), "Save Draft");
        let long = "é".repeat(150);
        let cleaned = clean_element_name(&long);
        assert_eq!(cleaned.chars().count(), 120);
    }

    #[test]
    fn ranks_exact_then_prefix_then_substring_matches_with_type_filter() {
        let make = |id: u32, name: &str, ct: &str, focused: bool| UiElementDto {
            id,
            name: name.into(),
            control_type: ct.into(),
            rect: RectDto {
                x: 10,
                y: 10,
                width: 80,
                height: 30,
            },
            center_x: 50,
            center_y: 25,
            focused,
            hwnd: 99,
        };
        let list = vec![
            make(1, "Open Pull Request", "button", false),
            make(2, "Pull", "button", false),
            make(3, "Pull requests", "link", false),
            make(4, "Pull", "tab", false),
        ];
        let all = rank_ui_matches(list.clone(), "pull", None, 10);
        assert_eq!(all.len(), 4);
        assert_eq!(all[0].name, "Pull");
        assert_eq!(all[2].name, "Pull requests");
        assert_eq!(all[3].name, "Open Pull Request");

        let tabs_only = rank_ui_matches(list, "pull", Some("tab"), 10);
        assert_eq!(tabs_only.len(), 1);
        assert_eq!(tabs_only[0].id, 4);
    }

    #[test]
    fn nested_label_must_match_parent_role_name_and_bounds() {
        let parent = UiElementDto {
            id: 1,
            name: "Open report".into(),
            control_type: "button".into(),
            rect: RectDto { x: -40, y: 10, width: 80, height: 24 },
            center_x: 0,
            center_y: 22,
            focused: false,
            hwnd: 4,
        };
        assert!(matches_enclosing_control(&parent, "Open report", "button", -10, 22));
        assert!(!matches_enclosing_control(&parent, "Open", "button", -10, 22));
        assert!(!matches_enclosing_control(&parent, "Open report", "link", -10, 22));
        assert!(!matches_enclosing_control(&parent, "Open report", "button", 40, 22));
    }

    #[test]
    fn composite_part_predicate_allows_expected_children_and_blocks_other_controls() {
        assert!(should_resolve_enclosing_control(UIA_TextControlTypeId, "Save", "Save", "button"));
        assert!(should_resolve_enclosing_control(UIA_ImageControlTypeId, "", "Save", "button"));
        assert!(should_resolve_enclosing_control(UIA_GroupControlTypeId, "", "Save", "button"));
        assert!(should_resolve_enclosing_control(UIA_CustomControlTypeId, "", "Save", "button"));
        assert!(should_resolve_enclosing_control(UIA_CustomControlTypeId, "Save", "Save", "button"));
        assert!(!should_resolve_enclosing_control(UIA_CustomControlTypeId, "Delete", "Save", "button"));
        assert!(!should_resolve_enclosing_control(UIA_GroupControlTypeId, "Delete", "Save", "button"));
        assert!(should_resolve_enclosing_control(UIA_EditControlTypeId, "Naamvak", "Naamvak", "combobox"));
        assert!(should_resolve_enclosing_control(UIA_EditControlTypeId, "", "Naamvak", "combobox"));
        assert!(should_resolve_enclosing_control(UIA_ButtonControlTypeId, "", "Naamvak", "combobox"));
        assert!(should_resolve_enclosing_control(UIA_ButtonControlTypeId, "", "Paste", "button"));
        assert!(!should_resolve_enclosing_control(UIA_ButtonControlTypeId, "Cancel", "Naamvak", "combobox"));
        assert!(!should_resolve_enclosing_control(UIA_HyperlinkControlTypeId, "Open", "Naamvak", "combobox"));
        assert!(!should_resolve_enclosing_control(UIA_EditControlTypeId, "Search", "Search", "button"));
        assert!(!should_resolve_enclosing_control(UIA_ComboBoxControlTypeId, "Naamvak", "Naamvak", "combobox"));
        assert!(!should_resolve_enclosing_control(UIA_TextControlTypeId, "Save", "Save", ""));
    }

    #[test]
    fn rect_on_desktop_handles_negative_multimonitor_coords() {
        let desk = (-1920, 0, 4480, 1440);
        assert!(rect_on_desktop(
            &RectDto {
                x: -500,
                y: 200,
                width: 100,
                height: 32
            },
            desk
        ));
        assert!(!rect_on_desktop(
            &RectDto {
                x: -3000,
                y: 200,
                width: 100,
                height: 32
            },
            desk
        ));
        assert!(!rect_on_desktop(
            &RectDto {
                x: 100,
                y: 100,
                width: 2,
                height: 2
            },
            desk
        ));
    }
}
