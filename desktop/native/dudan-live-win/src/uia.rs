mod cache;
mod tree;

pub use cache::invalidate;
use std::collections::HashSet;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};
pub(crate) use tree::Node;
use tree::Scope;

use serde::Serialize;
use windows::core::Interface;
use windows::Win32::Foundation::{HWND, POINT, RECT};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED,
};
use windows::Win32::UI::Accessibility::*;
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetForegroundWindow, GetWindowRect, IsIconic, IsWindow, IsWindowVisible, GA_ROOT,
};

use crate::input::{process_name_for_hwnd, virtual_desktop_bounds, window_title};
use crate::privacy;
use crate::protocol::{RectDto, UiElementDto};

const DEFAULT_MAX_ELEMENTS: usize = 200;
const MAX_ELEMENTS_CAP: usize = 512;
const DEFAULT_BUDGET_MS: u64 = 145;
const CHECK_BUDGET_MS: u64 = 65;
const MIN_BUDGET_MS: u64 = 20;
const MAX_BUDGET_MS: u64 = 250;
const MAX_VISITED_NODES: usize = 16384;
pub(crate) const MAX_TREE_DEPTH: u8 = 96;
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
    pub ambiguous: bool,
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

// Only plain data crosses the worker boundary. Never hold the table lock
// during a provider call: a timeout must be able to take the rows immediately.
#[derive(Default)]
struct ScanProgress {
    window: OnceLock<(String, String, RectDto)>,
    table: Mutex<tree::Table>,
}

impl ScanProgress {
    fn timeout(&self, hwnd: i64, limit: usize, elapsed: Duration) -> UiElementsResult {
        let (active_window, active_process, window_rect) =
            self.window.get().cloned().unwrap_or_default();
        let mut elements = self.table.lock().unwrap().snapshot().finish();
        let total = elements.len();
        elements.truncate(limit);
        let ms = elapsed.as_millis() as u64;
        UiElementsResult {
            hwnd,
            active_window,
            active_process,
            window_rect,
            elements,
            total,
            truncated: true,
            timed_out: true,
            uia_ms: ms,
            capture_ms: ms,
        }
    }
}

enum UiaJob {
    List {
        hwnd: usize,
        max_elements: usize,
        focused_only: bool,
        deadline: Instant,
        progress: Arc<ScanProgress>,
        use_cache: bool,
        reply: mpsc::Sender<Result<UiElementsResult, String>>,
    },
    Validate {
        hwnd: usize,
        point: Option<(i32, i32)>,
        name: Option<String>,
        control_type: Option<String>,
        deadline: Instant,
        reply: mpsc::Sender<Result<ValidateUiElementResult, String>>,
    },
    Shutdown,
}

type WorkItem = (UiaJob, Option<Reservation>);

struct Worker {
    tx: mpsc::SyncSender<WorkItem>,
    busy_on: Arc<AtomicUsize>,
}

// Release the slot on all exits, including an expired job or disconnected worker.
struct Reservation(Arc<AtomicUsize>);

impl Drop for Reservation {
    fn drop(&mut self) {
        self.0.store(0, Ordering::Release);
    }
}

/// Keep the primary worker's short-lived cache hot. A second MTA accepts scans
/// while the first is unwinding a timed-out call. Focus and validation stay separate.
pub struct UiaService {
    scans: [Option<Worker>; 2],
    checks: Option<Worker>,
    stalled: Mutex<cache::Backoff>,
}

impl UiaService {
    pub fn new() -> Self {
        Self {
            scans: [spawn_uia_worker(), spawn_uia_worker()],
            checks: spawn_uia_worker(),
            stalled: Mutex::default(),
        }
    }

    fn send(&self, mut job: UiaJob) -> Result<(), String> {
        let (workers, hwnd) = match &job {
            UiaJob::Validate { hwnd, .. }
            | UiaJob::List {
                hwnd,
                focused_only: true,
                ..
            } => (std::slice::from_ref(&self.checks), *hwnd),
            UiaJob::List { hwnd, .. } => (self.scans.as_slice(), *hwnd),
            UiaJob::Shutdown => unreachable!(),
        };
        for worker in workers.iter().flatten() {
            if worker
                .busy_on
                .compare_exchange(0, hwnd, Ordering::AcqRel, Ordering::Acquire)
                .is_err()
            {
                continue;
            }
            match worker
                .tx
                .try_send((job, Some(Reservation(worker.busy_on.clone()))))
            {
                Ok(()) => return Ok(()),
                Err(
                    mpsc::TrySendError::Full((request, _))
                    | mpsc::TrySendError::Disconnected((request, _)),
                ) => job = request,
            }
        }
        Err("uia worker busy".into())
    }

    pub fn shutdown(&self) {
        for worker in self.scans.iter().chain([&self.checks]).flatten() {
            let _ = worker.tx.try_send((UiaJob::Shutdown, None));
        }
    }

    pub fn list_elements(
        &self,
        hwnd_opt: Option<i64>,
        max_elements: Option<usize>,
        timeout_ms: Option<u64>,
        focused_only: bool,
    ) -> Result<UiElementsResult, String> {
        let limit = max_elements
            .unwrap_or(DEFAULT_MAX_ELEMENTS)
            .clamp(1, MAX_ELEMENTS_CAP);
        self.scan(
            target_handle(hwnd_opt)?,
            limit,
            timeout_ms,
            focused_only,
            true,
        )
    }

    fn scan(
        &self,
        hwnd: HWND,
        limit: usize,
        timeout_ms: Option<u64>,
        focused_only: bool,
        use_cache: bool,
    ) -> Result<UiElementsResult, String> {
        let started = Instant::now();
        let progress = Arc::new(ScanProgress::default());
        let budget = Duration::from_millis(
            timeout_ms
                .unwrap_or(DEFAULT_BUDGET_MS)
                .clamp(MIN_BUDGET_MS, MAX_BUDGET_MS),
        );
        let (reply_tx, reply_rx) = mpsc::channel();
        let target = hwnd.0 as usize;
        {
            // Reserve under the same lock as the check. A hung provider must
            // never occupy the spare, even after its timed backoff expires.
            let mut stalled = self.stalled.lock().unwrap();
            if !focused_only
                && (stalled.blocked(target, started)
                    || self
                        .scans
                        .iter()
                        .flatten()
                        .any(|worker| worker.busy_on.load(Ordering::Acquire) == target))
            {
                return Ok(progress.timeout(hwnd.0 as i64, limit, started.elapsed()));
            }
            self.send(UiaJob::List {
                hwnd: target,
                max_elements: limit,
                focused_only,
                use_cache,
                progress: progress.clone(),
                deadline: started + budget,
                reply: reply_tx,
            })?;
        }
        match reply_rx.recv_timeout(budget.saturating_sub(started.elapsed())) {
            Ok(res) => res,
            Err(_) => {
                if !focused_only {
                    self.stalled
                        .lock()
                        .unwrap()
                        .record(hwnd.0 as usize, Instant::now());
                }
                Ok(progress.timeout(hwnd.0 as i64, limit, started.elapsed()))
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
        let trimmed = query.trim();
        if trimmed.is_empty() {
            return Err("empty ui query".into());
        }
        let limit = max_elements.unwrap_or(10).clamp(1, MAX_ELEMENTS_CAP);
        let scan = self.scan(
            target_handle(hwnd_opt)?,
            MAX_VISITED_NODES,
            timeout_ms,
            false,
            false,
        )?;
        Ok(find_matches(scan, trimmed, control_type.as_deref(), limit))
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
        let hwnd = target_handle(hwnd_opt)?;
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
                .unwrap_or(CHECK_BUDGET_MS)
                .clamp(MIN_BUDGET_MS, MAX_BUDGET_MS),
        );
        let (reply_tx, reply_rx) = mpsc::channel();
        self.send(UiaJob::Validate {
            hwnd: hwnd.0 as usize,
            point,
            name,
            control_type,
            deadline: started + budget,
            reply: reply_tx,
        })?;
        match reply_rx.recv_timeout(budget.saturating_sub(started.elapsed())) {
            Ok(res) => res,
            Err(_) => {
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

fn target_handle(hwnd_opt: Option<i64>) -> Result<HWND, String> {
    let hwnd = match hwnd_opt {
        Some(h) if h > 0 => HWND(h as usize as *mut std::ffi::c_void),
        _ => unsafe { GetForegroundWindow() },
    };
    if hwnd.0.is_null() || !unsafe { IsWindow(Some(hwnd)).as_bool() } {
        return Err("target window unavailable".into());
    }
    Ok(hwnd)
}

fn resolve_and_guard_target_hwnd(
    hwnd_opt: Option<i64>,
) -> Result<(HWND, String, String, RectDto), String> {
    if !privacy::unlocked() {
        return Err(privacy::BLOCKED.into());
    }
    let hwnd = target_handle(hwnd_opt)?;
    if privacy::frame::notification(hwnd) {
        return Err(privacy::BLOCKED.into());
    }
    let process = process_name_for_hwnd(hwnd);
    let title = window_title(hwnd);
    if process.is_empty() || !privacy::permitted(&title, &process) || !privacy::shareable(hwnd) {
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

fn spawn_uia_worker() -> Option<Worker> {
    let busy_on = Arc::new(AtomicUsize::new(0));
    let (tx, rx) = mpsc::sync_channel::<WorkItem>(1);
    let spawned = thread::Builder::new()
        .name("dudan-live-uia".to_string())
        .spawn(move || unsafe {
            if CoInitializeEx(None, COINIT_MULTITHREADED).is_err() {
                return;
            }
            let mut automation = Automation::new();
            let mut snapshots = cache::Cache::default();
            loop {
                let received = rx.recv_timeout(cache::IDLE);
                snapshots.expire();
                let (job, reservation) = match received {
                    Ok(job) => job,
                    Err(mpsc::RecvTimeoutError::Disconnected) => break,
                    Err(mpsc::RecvTimeoutError::Timeout) => continue,
                };
                if automation.is_none() && !matches!(job, UiaJob::Shutdown) {
                    automation = Automation::new();
                }
                match job {
                    UiaJob::Shutdown => break,
                    UiaJob::List {
                        hwnd,
                        max_elements,
                        focused_only,
                        progress,
                        use_cache,
                        deadline,
                        reply,
                    } => {
                        if Instant::now() >= deadline {
                            continue;
                        }
                        let budget = deadline.saturating_duration_since(Instant::now());
                        let res = match automation.as_ref() {
                            Some(auto) => collect_window_elements(
                                auto,
                                HWND(hwnd as *mut std::ffi::c_void),
                                max_elements,
                                budget,
                                focused_only,
                                use_cache.then_some(&mut snapshots),
                                &progress,
                            ),
                            None => Err("ui automation unavailable".into()),
                        };
                        drop(reservation);
                        let _ = reply.send(res);
                    }
                    UiaJob::Validate {
                        hwnd,
                        point,
                        name,
                        control_type,
                        deadline,
                        reply,
                    } => {
                        if Instant::now() >= deadline {
                            continue;
                        }
                        let budget = deadline.saturating_duration_since(Instant::now());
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
                        drop(reservation);
                        let _ = reply.send(res);
                    }
                }
            }
            drop(snapshots);
            drop(automation);
            CoUninitialize();
        });
    if spawned.is_ok() {
        Some(Worker { tx, busy_on })
    } else {
        None
    }
}

pub(crate) unsafe fn create_automation() -> Option<IUIAutomation> {
    if let Ok(auto2) =
        CoCreateInstance::<_, IUIAutomation2>(&CUIAutomation8, None, CLSCTX_INPROC_SERVER)
    {
        // Cap individual cross-process COM provider calls so sluggish apps cannot freeze us.
        let _ = auto2.SetConnectionTimeout(50);
        let _ = auto2.SetTransactionTimeout(220);
        if let Ok(auto) = auto2.cast::<IUIAutomation>() {
            return Some(auto);
        }
    }
    CoCreateInstance::<_, IUIAutomation>(&CUIAutomation, None, CLSCTX_INPROC_SERVER).ok()
}

// All COM objects here are created, used and released on the same MTA worker.
struct Automation {
    client: IUIAutomation,
    surface_type: IUIAutomationCacheRequest,
    single: IUIAutomationCacheRequest,
    subtree: IUIAutomationCacheRequest,
}

impl Automation {
    unsafe fn front_surface(&self, hwnd: HWND) -> HWND {
        crate::window_catalog::front_surface(hwnd, |candidate| {
            if !privacy::shareable(candidate) {
                return None;
            }
            self.client
                .ElementFromHandleBuildCache(candidate, &self.surface_type)
                .ok()?
                .CachedControlType()
                .ok()
        })
    }

    unsafe fn new() -> Option<Self> {
        let client = create_automation()?;
        let surface_type = client.CreateCacheRequest().ok()?;
        surface_type.AddProperty(UIA_ControlTypePropertyId).ok()?;
        surface_type
            .SetAutomationElementMode(AutomationElementMode_None)
            .ok()?;
        let single = point_cache_request(&client).ok()?;
        let subtree = build_cache_request(&client).ok()?;
        subtree.SetTreeScope(TreeScope_Subtree).ok()?;
        // Filter offscreen rows before marshalling names and IDs across processes.
        let visible = client
            .CreatePropertyCondition(UIA_IsOffscreenPropertyId, &false.into())
            .ok()?;
        let filter = client
            .CreateAndCondition(&client.ControlViewCondition().ok()?, &visible)
            .ok()?;
        subtree.SetTreeFilter(&filter).ok()?;
        subtree
            .SetAutomationElementMode(AutomationElementMode_None)
            .ok()?;
        Some(Self {
            client,
            surface_type,
            single,
            subtree,
        })
    }
}

pub(crate) unsafe fn build_cache_request(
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
    req.AddProperty(UIA_RuntimeIdPropertyId)?;
    req.AddProperty(UIA_AriaRolePropertyId)?;
    req.AddProperty(UIA_IsPasswordPropertyId)?;
    req.AddProperty(UIA_IsDialogPropertyId)?;
    req.AddProperty(UIA_WindowIsModalPropertyId)?;
    req.AddProperty(UIA_HeadingLevelPropertyId)?;
    req.SetTreeScope(TreeScope_Element)?;
    Ok(req)
}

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

// Focus is global. Trace it to a native root before exposing even the element name.
// A missing parent, another app taking focus or a slow provider yields no match.
unsafe fn focused_in_window(
    auto: &Automation,
    hwnd: HWND,
    request: &IUIAutomationCacheRequest,
    deadline: Instant,
) -> Option<UiElementDto> {
    if GetForegroundWindow() != hwnd {
        return None;
    }
    let focus = auto.client.GetFocusedElementBuildCache(request).ok()?;
    let walker = auto.client.ControlViewWalker().ok()?;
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
            let layer = surface_layer(hwnd);
            let hwnd = hwnd.0 as i64;
            let (x, y, width, height) = virtual_desktop_bounds();
            let elem = Node::read(&focus, hwnd, layer).target(
                hwnd,
                &Scope {
                    viewport: RectDto {
                        x,
                        y,
                        width,
                        height,
                    },
                    ..Default::default()
                },
            )?;
            return elem.focused.then_some(elem);
        }
        node = walker.GetParentElementBuildCache(&node, request).ok()?;
    }
    None
}

// Only an independently owned top-level surface gets an implicit layer.
// UIA child windows within that surface must supply their own dialog evidence.
pub(crate) unsafe fn surface_layer(root: HWND) -> u8 {
    use windows::Win32::UI::Input::KeyboardAndMouse::IsWindowEnabled;
    use windows::Win32::UI::WindowsAndMessaging::{
        GetWindow, GetWindowLongW, GWL_STYLE, GW_OWNER, WS_POPUP,
    };
    let Ok(owner) = GetWindow(root, GW_OWNER) else {
        return 0;
    };
    if IsWindowEnabled(owner).as_bool() && GetWindowLongW(root, GWL_STYLE) as u32 & WS_POPUP.0 != 0
    {
        2
    } else {
        1
    }
}

unsafe fn collect_window_elements(
    auto: &Automation,
    hwnd: HWND,
    max_elements: usize,
    budget: Duration,
    focused_only: bool,
    cache: Option<&mut cache::Cache>,
    progress: &ScanProgress,
) -> Result<UiElementsResult, String> {
    let started = Instant::now();
    let deadline = started + budget;
    let hwnd_val = hwnd.0 as usize as i64;
    let (_, title, process, win_rect) = resolve_and_guard_target_hwnd(Some(hwnd_val))?;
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

    if focused_only {
        let elements: Vec<_> = focused_in_window(auto, hwnd, &auto.single, deadline)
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
    let surface = auto.front_surface(hwnd);
    let (surface_title, rect) = if surface == hwnd {
        (title.clone(), win_rect)
    } else {
        let (_, surface_title, _, rect) = resolve_and_guard_target_hwnd(Some(surface.0 as i64))?;
        (surface_title, rect)
    };
    let (x, y, width, height) = virtual_desktop_bounds();
    let viewport = tree::intersect(
        rect,
        RectDto {
            x,
            y,
            width,
            height,
        },
    )
    .unwrap_or_default();
    let layer = surface_layer(surface);
    let scope = Scope {
        viewport,
        layer,
        dialog: if layer != 0 {
            clean_element_name(&surface_title)
        } else {
            String::new()
        },
        ..Default::default()
    };
    let _ = progress
        .window
        .set((title.clone(), process.clone(), win_rect));
    // Leave room to sort and return partial rows before the RPC deadline.
    let scan_deadline = deadline - Duration::from_millis(8).min(budget / 3);
    let batch = if let Some(cache) = cache {
        cache.read(auto, surface, scope, scan_deadline, progress)
    } else {
        tree::batch(auto, surface, scope, scan_deadline, progress).map(|t| {
            let partial = t.truncated;
            (t.finish(), partial)
        })
    };
    let (mut elements, partial) = batch.unwrap_or_else(|_| (Vec::new(), true));
    let now = Instant::now();
    let timed_out = now >= deadline || partial && (now >= scan_deadline || elements.is_empty());
    let total = elements.len();
    let truncated = timed_out || partial || total > max_elements;
    elements.truncate(max_elements);
    let ms = started.elapsed().as_millis() as u64;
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

fn match_score(el: &UiElementDto, needle: &str) -> Option<(std::cmp::Reverse<u8>, u8)> {
    let lower = el.name.to_lowercase();
    let quality = if needle.is_empty() || lower == needle {
        0
    } else if lower.starts_with(needle) {
        1
    } else if lower.contains(needle) {
        2
    } else {
        return None;
    };
    Some((std::cmp::Reverse(el.layer), quality))
}

pub fn rank_ui_matches(
    elements: Vec<UiElementDto>,
    query: &str,
    control_type: Option<&str>,
    limit: usize,
) -> Vec<UiElementDto> {
    let needle = query.trim().to_lowercase();
    let filter = control_type.map(str::trim).filter(|s| !s.is_empty());
    let mut scored: Vec<_> = elements
        .into_iter()
        .filter(|el| {
            filter.map_or(el.control_type != "heading", |role| {
                el.control_type.eq_ignore_ascii_case(role)
            })
        })
        .filter_map(|el| Some((match_score(&el, &needle)?, el)))
        .collect();
    scored.sort_by_key(|(score, _)| *score);
    scored.into_iter().take(limit).map(|(_, el)| el).collect()
}

fn unique_match(matches: &[UiElementDto], query: &str) -> Option<UiElementDto> {
    let needle = query.trim().to_lowercase();
    let first = matches.first()?;
    if matches
        .get(1)
        .is_some_and(|second| match_score(second, &needle) == match_score(first, &needle))
    {
        return None;
    }
    Some(first.clone())
}

fn find_matches(
    scan: UiElementsResult,
    query: &str,
    control_type: Option<&str>,
    max_elements: usize,
) -> FindUiElementResult {
    let mut matches = rank_ui_matches(scan.elements, query, control_type, max_elements.max(2));
    let ambiguous = matches.len() > 1 && unique_match(&matches, query).is_none();
    let matched = if scan.truncated || scan.timed_out {
        None
    } else {
        unique_match(&matches, query)
    };
    matches.truncate(max_elements);
    FindUiElementResult {
        hwnd: scan.hwnd,
        query: query.to_string(),
        elements: matches,
        matched,
        ambiguous,
        timed_out: scan.timed_out,
        uia_ms: scan.uia_ms,
        capture_ms: scan.capture_ms,
    }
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

// Query action patterns only for point/focus probes. Fetching them for every
// element in a large subtree would penalize the planner's control inventory.
const ACTION_PATTERNS: [UIA_PROPERTY_ID; 4] = [
    UIA_IsInvokePatternAvailablePropertyId,
    UIA_IsTogglePatternAvailablePropertyId,
    UIA_IsSelectionItemPatternAvailablePropertyId,
    UIA_IsExpandCollapsePatternAvailablePropertyId,
];

pub(crate) unsafe fn point_cache_request(
    auto: &IUIAutomation,
) -> windows::core::Result<IUIAutomationCacheRequest> {
    let request = build_cache_request(auto)?;
    for id in ACTION_PATTERNS {
        request.AddProperty(id)?;
    }
    Ok(request)
}

// Some providers lose the hit while building the cache. Retry the read
// once, separating lookup from population. The caller still checks ownership,
// identity, visibility and the deadline before accepting either result.
pub(crate) unsafe fn element_at(
    client: &IUIAutomation,
    pos: POINT,
    request: &IUIAutomationCacheRequest,
    deadline: Instant,
) -> windows::core::Result<IUIAutomationElement> {
    match client.ElementFromPointBuildCache(pos, request) {
        Err(_) if Instant::now() < deadline => client.ElementFromPoint(pos)?.BuildUpdatedCache(request),
        result => result,
    }
}

impl Node {
    pub(crate) unsafe fn read_hit(element: &IUIAutomationElement, hwnd: i64, layer: u8) -> Self {
        let mut node = Self::read(element, hwnd, layer);
        if node.role.is_empty() && ACTION_PATTERNS.iter().any(|id| {
            element.GetCachedPropertyValue(*id)
                .is_ok_and(|value| bool::try_from(&value) == Ok(true))
        }) {
            node.role = "custom";
        }
        node
    }

    pub(crate) fn contains(&self, point: (i32, i32)) -> bool {
        tree::contains(self.rect, point)
    }

    pub(crate) fn actionable(&self, expected: Option<&str>) -> bool {
        !matches!(self.role, "" | "heading") && !self.is_composite_part(expected)
    }
}

// A text run or icon is not a target. Never walk through a different
// actionable control, except the native editor/arrow of a composite.
fn resolve_hit(
    chain: impl IntoIterator<Item = Node>,
    hwnd: i64,
    point: (i32, i32),
    name: Option<&str>,
    role: Option<&str>,
    viewport: RectDto,
) -> Result<UiElementDto, &'static str> {
    let expected = name.map(str::trim).filter(|s| !s.is_empty());
    let role = role.map(str::trim).filter(|s| !s.is_empty());
    let scope = Scope {
        viewport,
        ..Default::default()
    };
    if expected.is_none() && role.is_none() {
        return Err("not_found");
    }
    for node in chain {
        if node.password || node.disabled {
            return Err("disabled");
        }
        if node.hidden {
            return Err("offscreen");
        }
        if matches!(node.role, "" | "heading") {
            continue;
        }
        if !tree::contains(node.rect, point) {
            return Err("outside_target");
        }
        if node.is_composite_part(role) {
            continue;
        }
        let Some(mut item) = node.target(hwnd, &scope) else {
            return Err("not_found");
        };
        if !tree::contains(item.rect, point) {
            return Err("outside_target");
        }
        if role.is_some_and(|r| !item.control_type.eq_ignore_ascii_case(r)) {
            return Err("control_type_mismatch");
        }
        if let Some(label) = expected {
            if !matches_enclosing_control(
                &item,
                label,
                role.unwrap_or(&item.control_type),
                point.0,
                point.1,
            ) {
                return Err("name_mismatch");
            }
        }
        // Keep the exact pixel that was just checked, even on a clipped link.
        (item.center_x, item.center_y) = point;
        return Ok(item);
    }
    Err("not_found")
}

unsafe fn point_target(
    auto: &Automation,
    hwnd: HWND,
    point: (i32, i32),
    name: Option<&str>,
    role: Option<&str>,
    deadline: Instant,
) -> Result<UiElementDto, &'static str> {
    use windows::Win32::UI::WindowsAndMessaging::WindowFromPoint;
    let pos = POINT {
        x: point.0,
        y: point.1,
    };
    let surface = auto.front_surface(hwnd);
    let layer = surface_layer(surface);
    let owns_pixel = || GetAncestor(WindowFromPoint(pos), GA_ROOT) == surface;
    if !owns_pixel() {
        return Err("window_changed");
    }
    let (_, _, _, viewport) =
        resolve_and_guard_target_hwnd(Some(surface.0 as i64)).map_err(|_| "window_changed")?;
    let hit = element_at(&auto.client, pos, &auto.single, deadline).map_err(|_| "not_found")?;
    let walker = auto.client.RawViewWalker().map_err(|_| "uia_unavailable")?;
    let mut current = Some(hit);
    let mut wrong_window = false;
    let chain = std::iter::from_fn(|| {
        if Instant::now() >= deadline {
            return None;
        }
        let element = current.take()?;
        let native = element.CachedNativeWindowHandle().unwrap_or_default();
        if !native.0.is_null() && GetAncestor(native, GA_ROOT) != surface {
            wrong_window = true;
            return None;
        }
        let node = Node::read_hit(&element, surface.0 as i64, layer);
        if native != surface && !node.actionable(role) {
            current = walker
                .GetParentElementBuildCache(&element, &auto.single)
                .ok();
        }
        Some(node)
    })
    .take(MAX_TREE_DEPTH as usize);
    let result = resolve_hit(chain, surface.0 as i64, point, name, role, viewport);
    if wrong_window || !owns_pixel() {
        return Err("window_changed");
    }
    if Instant::now() >= deadline {
        return Err("timed_out");
    }
    result
}

unsafe fn run_validate_element(
    auto: &Automation,
    hwnd: HWND,
    point: Option<(i32, i32)>,
    name: Option<&str>,
    control_type: Option<&str>,
    budget: Duration,
) -> Result<ValidateUiElementResult, String> {
    let started = Instant::now();
    let result = if let Some(point) = point {
        point_target(auto, hwnd, point, name, control_type, started + budget)
    } else {
        let q = name.unwrap_or("").trim();
        let scan = collect_window_elements(
            auto,
            hwnd,
            MAX_VISITED_NODES,
            budget,
            false,
            None,
            &ScanProgress::default(),
        )?;
        let matches = rank_ui_matches(scan.elements, q, control_type, 2);
        if scan.timed_out {
            Err("timed_out")
        } else if scan.truncated {
            Err("incomplete")
        } else if matches.is_empty() {
            Err("not_found")
        } else {
            unique_match(&matches, q).ok_or("ambiguous")
        }
    };
    let ms = started.elapsed().as_millis() as u64;
    Ok(ValidateUiElementResult {
        valid: result.is_ok(),
        hwnd: hwnd.0 as i64,
        reason: result.as_ref().err().map(|r| r.to_string()),
        element: result.ok(),
        uia_ms: ms,
        capture_ms: ms,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[ignore = "read-only measurement on an already open foreground window"]
    fn foreground_timings() {
        measure(None);
    }

    #[test]
    #[ignore = "read-only measurement on an already open document, reports counts only"]
    fn document_timings() {
        let service = UiaService::new();
        let mut best = None;
        let mut count = (0, 0, 0);
        let mut scanned = 0;
        let mut failed = 0;
        let mut timed_out = 0;
        for w in crate::input::list_windows()
            .into_iter()
            .filter(|w| !w.minimized)
        {
            let hwnd = Some(w.hwnd as i64);
            let Ok(result) = service.list_elements(hwnd, Some(512), Some(250), false) else {
                failed += 1;
                continue;
            };
            scanned += 1;
            timed_out += usize::from(result.timed_out);
            let links = result
                .elements
                .iter()
                .filter(|e| e.control_type == "link")
                .count();
            let docs = result
                .elements
                .iter()
                .filter(|e| e.control_type == "document")
                .count();
            let score = (links, docs, result.elements.len());
            if score > count {
                count = score;
                best = hwnd;
            }
        }
        println!("scanned={scanned} failed={failed} timed_out={timed_out} links={} documents={} controls={}", count.0, count.1, count.2);
        service.shutdown();
        if best.is_some() {
            measure(best);
        }
    }

    fn measure(hwnd: Option<i64>) {
        let service = UiaService::new();
        use std::sync::atomic::Ordering;
        let mut times = Vec::new();
        let mut misses = Vec::new();
        let mut counts = Vec::new();
        let mut timeouts = 0;
        let mut identified = 0;
        let mut truncated = 0;
        let mut links = 0;
        for i in 0..30 {
            if i > 0 {
                thread::sleep(Duration::from_secs(1));
            }
            let hits = cache::HITS.load(Ordering::Relaxed);
            let start = Instant::now();
            let result = service
                .list_elements(hwnd, Some(512), Some(DEFAULT_BUDGET_MS), false)
                .unwrap();
            let elapsed = start.elapsed().as_micros();
            times.push(elapsed);
            if cache::HITS.load(Ordering::Relaxed) == hits {
                misses.push(elapsed);
            }
            counts.push(result.elements.len());
            truncated += usize::from(result.truncated);
            links += result
                .elements
                .iter()
                .filter(|e| e.control_type == "link")
                .count();
            identified += result
                .elements
                .iter()
                .filter(|e| e.runtime_id.is_some())
                .count();
            timeouts += usize::from(result.timed_out);
        }
        service.shutdown();
        let cold = times[0];
        times.sort();
        misses.sort();
        if !misses.is_empty() {
            let n = misses.len();
            println!(
                "hits={} misses={n} miss_p50_us={} miss_p95_us={}",
                times.len() - n,
                misses[(n - 1) / 2],
                misses[(95 * n - 1) / 100]
            );
        }
        println!("links={links} truncated={truncated} identified={identified} n={} cold_us={} mean_us={} p50_us={} p95_us={} timeouts={} controls={}..{}",
            times.len(), cold, times.iter().sum::<u128>() / times.len() as u128,
            times[14], times[28], timeouts, counts.iter().min().unwrap(), counts.iter().max().unwrap());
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
    fn cleans_and_truncates_element_names_safely_on_unicode() {
        assert_eq!(clean_element_name("  Save\n\tDraft  "), "Save Draft");
        let long = "é".repeat(150);
        let cleaned = clean_element_name(&long);
        assert_eq!(cleaned.chars().count(), 120);
    }

    #[test]
    fn ranks_exact_then_prefix_then_substring_matches_with_type_filter() {
        let make = |id: u32, name: &str, ct: &str, focused: bool| UiElementDto {
            layer: 0,
            dialog: String::new(),
            ancestor: String::new(),
            runtime_id: None,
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
            layer: 0,
            dialog: String::new(),
            ancestor: String::new(),
            runtime_id: None,
            id: 1,
            name: "Open report".into(),
            control_type: "button".into(),
            rect: RectDto {
                x: -40,
                y: 10,
                width: 80,
                height: 24,
            },
            center_x: 0,
            center_y: 22,
            focused: false,
            hwnd: 4,
        };
        assert!(matches_enclosing_control(
            &parent,
            "Open report",
            "button",
            -10,
            22
        ));
        assert!(!matches_enclosing_control(
            &parent, "Open", "button", -10, 22
        ));
        assert!(!matches_enclosing_control(
            &parent,
            "Open report",
            "link",
            -10,
            22
        ));
        assert!(!matches_enclosing_control(
            &parent,
            "Open report",
            "button",
            40,
            22
        ));
    }

    #[test]
    fn rect_on_desktop_handles_negative_multimonitor_coords() {
        let desk = RectDto {
            x: -1920,
            y: 0,
            width: 4480,
            height: 1440,
        };
        let rect = RectDto {
            x: -500,
            y: 200,
            width: 100,
            height: 32,
        };
        assert_eq!(tree::intersect(desk, rect), Some(rect));
        assert!(tree::intersect(desk, RectDto { x: -3000, ..rect }).is_none());
        assert!(tree::intersect(
            desk,
            RectDto {
                width: 2,
                height: 2,
                ..rect
            }
        )
        .is_none());
    }
}
