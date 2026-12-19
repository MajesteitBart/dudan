//! Short-lived UI Automation evidence, owned by a single MTA thread. Never
//! retain a COM pointer on the input thread or wait for UIA in the hooks.
use crate::{hooks::EventEmitter, input, privacy, uia, watchdog::Watchdog};
use serde_json::{json, Value};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{mpsc, Arc, OnceLock};
use std::time::{Duration, Instant};
use windows::core::Interface;
use windows::Win32::Foundation::POINT;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED,
};
use windows::Win32::UI::Accessibility::*;
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetForegroundWindow, GetWindow, WindowFromPoint, GA_ROOT, GW_OWNER,
};

pub(crate) const STALE: &str = "stale frame: input target changed";
type Point = Option<(i32, i32)>;
const ACTION_PATTERNS: [UIA_PROPERTY_ID; 4] = [
    UIA_IsInvokePatternAvailablePropertyId,
    UIA_IsTogglePatternAvailablePropertyId,
    UIA_IsSelectionItemPatternAvailablePropertyId,
    UIA_IsExpandCollapsePatternAvailablePropertyId,
];

#[derive(Debug, Clone, PartialEq, Eq)]
struct Node {
    role: i32,
    name: String,
    bounds: (i32, i32, i32, i32),
    dialog: bool,
    custom_action: bool,
}

impl Node {
    fn action(&self) -> Option<&'static str> {
        uia::control_type_label(UIA_CONTROLTYPE_ID(self.role))
            .or(self.custom_action.then_some("custom"))
    }

    fn contains(&self, point: Point) -> bool {
        let (l, t, r, b) = self.bounds;
        point.is_none_or(|(x, y)| (l..r).contains(&x) && (t..b).contains(&y))
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct Target {
    point: Point,
    foreground: u64,
    root: u64,
    // Leaf first. Keep intermediate controls too, including nested dialogs
    // and document ancestors which can change without a new Win32 window.
    path: Vec<Node>,
}

impl Target {
    fn describe(&self, token: u64, gen: u64) -> Result<Value, String> {
        let leaf = self.path.first().ok_or(STALE)?;
        let control = self
            .path
            .iter()
            .find(|node| node.action().is_some())
            .unwrap_or(leaf);
        if !control.contains(self.point) || !leaf.contains(self.point) {
            return Err(STALE.into());
        }
        let dialog = self.path.iter().find(|n| n.dialog).map(|n| n.name.as_str());
        let (x, y, right, bottom) = control.bounds;
        Ok(json!({
            "token": token, "gen": gen, "hwnd": self.root, "foreground": self.foreground,
            "leaf": leaf.name, "name": control.name, "role": control.action().unwrap_or("unknown"),
            "rect": {"x": x, "y": y, "width": right.saturating_sub(x), "height": bottom.saturating_sub(y)},
            "dialog": dialog.unwrap_or_default(),
        }))
    }
}

struct Observation<E = IUIAutomationElement> {
    target: Target,
    elements: Vec<E>,
}

struct Saved<E = IUIAutomationElement> {
    token: u64,
    gen: u64,
    observation: Observation<E>,
}

impl<E> Saved<E> {
    fn matches(
        &self,
        token: u64,
        gen: u64,
        rebind: bool,
        current: &Observation<E>,
        same_element: impl Fn(&E, &E) -> bool,
    ) -> bool {
        self.token == token
            && (self.gen == gen || rebind && gen > self.gen)
            && self.observation.target == current.target
            && self.observation.elements.len() == current.elements.len()
            && self
                .observation
                .elements
                .iter()
                .zip(&current.elements)
                .all(|(a, b)| same_element(a, b))
    }
}

struct Inspector {
    auto: IUIAutomation,
    request: IUIAutomationCacheRequest,
    walker: IUIAutomationTreeWalker,
}

impl Inspector {
    unsafe fn new() -> windows::core::Result<Self> {
        let auto: IUIAutomation2 = CoCreateInstance(&CUIAutomation8, None, CLSCTX_INPROC_SERVER)?;
        auto.SetConnectionTimeout(50)?;
        auto.SetTransactionTimeout(60)?;
        let auto: IUIAutomation = auto.cast()?;
        let request = auto.CreateCacheRequest()?;
        for id in [
            UIA_NamePropertyId,
            UIA_ControlTypePropertyId,
            UIA_BoundingRectanglePropertyId,
            UIA_IsEnabledPropertyId,
            UIA_IsOffscreenPropertyId,
            UIA_NativeWindowHandlePropertyId,
            UIA_IsDialogPropertyId,
            UIA_HasKeyboardFocusPropertyId,
        ] {
            request.AddProperty(id)?;
        }
        for id in ACTION_PATTERNS {
            request.AddProperty(id)?;
        }
        request.SetTreeScope(TreeScope_Element)?;
        let walker = auto.ControlViewWalker()?;
        Ok(Self {
            auto,
            request,
            walker,
        })
    }

    unsafe fn observe(&self, point: Point, deadline: Instant) -> Result<Observation, String> {
        if !privacy::unlocked_cached() {
            return Err(privacy::BLOCKED.into());
        }
        let foreground = GetForegroundWindow();
        let root = match point {
            Some((x, y)) => GetAncestor(WindowFromPoint(POINT { x, y }), GA_ROOT),
            None => foreground,
        };
        // A parallel focus probe can land between deactivation and activation.
        // It grants no input and must not stop the capture worker's fresh read.
        if root.0.is_null() || foreground.0.is_null() {
            return Err(STALE.into());
        }
        if privacy::frame::notification(root)
            || privacy::frame::notification(foreground)
            || !privacy::shareable(root)
            || privacy::is_protected_process(&input::process_name_for_hwnd(root))
        {
            return Err(privacy::BLOCKED.into());
        }
        let mut elem = match point {
            Some((x, y)) => self
                .auto
                .ElementFromPointBuildCache(POINT { x, y }, &self.request),
            None => self.auto.GetFocusedElementBuildCache(&self.request),
        }
        .map_err(|_| STALE)?;
        if point.is_none() && !elem.CachedHasKeyboardFocus().is_ok_and(|v| v.as_bool()) {
            return Err(STALE.into());
        }
        let mut path = vec![];
        let mut elements = vec![];
        for _ in 0..32 {
            if Instant::now() >= deadline || !elem.CachedIsEnabled().is_ok_and(|v| v.as_bool()) {
                return Err(STALE.into());
            }
            let hwnd = elem.CachedNativeWindowHandle().map_err(|_| STALE)?;
            if !hwnd.0.is_null() && GetAncestor(hwnd, GA_ROOT) != root {
                return Err(STALE.into());
            }
            let role = elem.CachedControlType().map_err(|_| STALE)?;
            let r = elem.CachedBoundingRectangle().map_err(|_| STALE)?;
            let dialog = elem
                .cast::<IUIAutomationElement9>()
                .and_then(|e| e.CachedIsDialog())
                .is_ok_and(|v| v.as_bool())
                || role == UIA_WindowControlTypeId
                    && (hwnd != root || GetWindow(root, GW_OWNER).is_ok());
            // Providers can expose actionable panes or custom controls. Read
            // pattern availability only. Never invoke a pattern to click.
            let custom_action = uia::control_type_label(role).is_none()
                && ACTION_PATTERNS.iter().any(|id| {
                    elem.GetCachedPropertyValue(*id)
                        .is_ok_and(|value| bool::try_from(&value) == Ok(true))
                });
            let node = Node {
                role: role.0,
                name: uia::clean_element_name(&elem.CachedName().map_err(|_| STALE)?.to_string()),
                bounds: (r.left, r.top, r.right, r.bottom),
                dialog,
                custom_action,
            };
            if (path.is_empty() || node.action().is_some())
                && elem.CachedIsOffscreen().map_err(|_| STALE)?.as_bool()
            {
                return Err(STALE.into());
            }
            path.push(node);
            elements.push(elem.clone());
            if hwnd == root {
                if GetForegroundWindow() != foreground {
                    return Err(STALE.into());
                }
                let target = Target {
                    point,
                    foreground: foreground.0 as usize as u64,
                    root: root.0 as usize as u64,
                    path,
                };
                return Ok(Observation { target, elements });
            }
            elem = self
                .walker
                .GetParentElementBuildCache(&elem, &self.request)
                .map_err(|_| STALE)?;
        }
        Err(STALE.into())
    }
}

struct Job {
    gen: u64,
    point: Point,
    prior: Option<u64>,
    check: bool,
    deadline: Instant,
    reply: mpsc::Sender<Result<Value, String>>,
}

static INSPECTOR: OnceLock<Watchdog<Job>> = OnceLock::new();
static INVALID_THROUGH: AtomicU64 = AtomicU64::new(0);

pub fn invalidate_through(gen: u64) {
    INVALID_THROUGH.fetch_max(gen, Ordering::AcqRel);
}

pub fn initialize(guard: Arc<input::InputGuard>, emit: EventEmitter) {
    INSPECTOR.get_or_init(|| Watchdog::new("target", guard, emit, worker));
}

// An approval may outlive the apartment that observed its target. Never
// restart the counter at one when replacing the inspector or helper.
fn next_token() -> u64 {
    static TOKEN: OnceLock<AtomicU64> = OnceLock::new();
    TOKEN.get_or_init(|| {
        let start = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default();
        AtomicU64::new(start.as_nanos() as u64)
    }).fetch_add(1, Ordering::Relaxed)
}

fn worker(receiver: mpsc::Receiver<Job>) {
    if unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) }.is_err() {
        return;
    }
    if let Ok(inspector) = unsafe { Inspector::new() } {
        let mut saved: Option<Saved> = None;
        loop {
            // One target at most, long enough for a pending approval. Drop
            // idle UIA references on their owning apartment.
            let job = match receiver.recv_timeout(Duration::from_secs(65)) {
                Ok(job) => job,
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
                Err(mpsc::RecvTimeoutError::Timeout) => {
                    saved = None;
                    continue;
                }
            };
            let result = (|| {
                if Instant::now() >= job.deadline {
                    return Err(STALE.into());
                }
                let current = unsafe { inspector.observe(job.point, job.deadline) }?;
                if let Some(prior) = job.prior {
                    let previous = saved.as_ref().ok_or(STALE)?;
                    // Rebinding across a normal approval pause is allowed.
                    // Evidence predating a failed window operation is not.
                    if previous.gen <= INVALID_THROUGH.load(Ordering::Acquire) {
                        return Err(STALE.into());
                    }
                    if !previous.matches(prior, job.gen, !job.check, &current, |a, b| {
                        unsafe { inspector.auto.CompareElements(a, b) }
                            .is_ok_and(|same| same.as_bool())
                    }) {
                        return Err(STALE.into());
                    }
                }
                if job.check {
                    return Ok(Value::Null);
                }
                let token = next_token();
                let response = current.target.describe(token, job.gen)?;
                saved = Some(Saved {
                    token,
                    gen: job.gen,
                    observation: current,
                });
                Ok(response)
            })();
            let _ = job.reply.send(result);
        }
    }
    unsafe { CoUninitialize() };
}

fn request(gen: u64, point: Point, prior: Option<u64>, check: bool) -> Result<Value, String> {
    INSPECTOR.get().ok_or(STALE)?.request(gen, crate::watchdog::Work::Inspect, |deadline, reply| {
        Job { gen, point, prior, check, deadline, reply }
    })
}

pub fn inspect(gen: u64, point: Point, prior: Option<u64>) -> Result<Value, String> {
    request(gen, point, prior, false)
}

pub fn verify(gen: u64, point: Point, token: Option<u64>) -> Result<(), String> {
    request(gen, point, Some(token.ok_or(STALE)?), true).map(|_| ())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_dead_inspector_releases_its_ticket_and_the_next_inspection_uses_a_new_apartment() {
        let guard = Arc::new(input::InputGuard::new());
        guard.hooks_ready.store(true, Ordering::Release);
        guard.begin_acting_for_generation(true, Some(11)).unwrap();
        let old_token = next_token();
        let inspector = Watchdog::new("target", guard.clone(), Arc::new(|event| {
            assert_eq!(event["reason"], "disconnected");
            assert_eq!(event["worker"], "target");
        }), |jobs: mpsc::Receiver<Job>| {
            for job in jobs {
                if job.gen == 11 {
                    return; // lost COM apartment before a reply
                }
                let _ = job.reply.send(chart().target.describe(next_token(), job.gen));
            }
        });
        let inspect = |gen| inspector.request(gen, crate::watchdog::Work::Inspect, |deadline, reply| {
            Job { gen, point: None, prior: None, check: false, deadline, reply }
        });
        assert!(inspect(11).is_err());
        assert!(guard.is_aborted());
        assert!(inspect(11).is_err());
        guard.begin_acting_for_generation(true, Some(12)).unwrap();
        let hit = inspect(12).unwrap();
        assert_eq!(hit["name"], "Tides");
        assert_ne!(hit["token"], old_token);
    }

    fn chart() -> Observation<u32> {
        let node = |role: UIA_CONTROLTYPE_ID, name: &str, dialog| Node {
            role: role.0,
            name: name.into(),
            bounds: (-90, 0, 40, 100),
            dialog,
            custom_action: false,
        };
        Observation {
            target: Target {
                point: Some((-40, 12)),
                foreground: 66,
                root: 66,
                path: vec![
                    node(UIA_ImageControlTypeId, "Wave", false),
                    node(UIA_ButtonControlTypeId, "Tides", false),
                    node(UIA_PaneControlTypeId, "Chart settings", true),
                    node(UIA_DocumentControlTypeId, "Harbor East", false),
                    node(UIA_WindowControlTypeId, "Pelagic Atlas", false),
                ],
            },
            elements: vec![1, 2, 3, 4, 5],
        }
    }

    #[test]
    fn resolves_the_nearest_action_and_its_containing_dialog() {
        let mut target = chart().target;
        let description = target.describe(7, 42).unwrap();
        assert_eq!(description["leaf"], "Wave");
        assert_eq!(description["name"], "Tides");
        assert_eq!(description["role"], "button");
        assert_eq!(description["dialog"], "Chart settings");
        assert_eq!(description["rect"]["x"], -90);
        assert_eq!(description["rect"]["width"], 130);
        target.path[1].bounds.0 = 0;
        assert!(target.describe(7, 42).is_err());
    }

    #[test]
    fn a_custom_action_is_closer_than_an_enclosing_list_item() {
        let mut target = chart().target;
        target.path[1].role = UIA_CustomControlTypeId.0;
        target.path[1].custom_action = true;
        target.path[2].role = UIA_ListItemControlTypeId.0;
        let description = target.describe(7, 42).unwrap();
        assert_eq!(description["name"], "Tides");
        assert_eq!(description["role"], "custom");
    }

    #[test]
    fn a_replaced_child_button_dialog_or_document_invalidates_the_hit() {
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: chart(),
        };
        let matches = |new: &Observation<u32>| saved.matches(7, 42, false, new, PartialEq::eq);
        assert!(matches(&chart()));
        for i in 0..5 {
            let mut changed = chart();
            changed.elements[i] += 20;
            assert!(!matches(&changed), "new runtime identity at {i}");
            let mut renamed = chart();
            renamed.target.path[i].name.push('!');
            assert!(!matches(&renamed), "new name at {i}");
        }
        let mut moved = chart();
        moved.target.point = Some((-20, 12));
        assert!(!matches(&moved));
        moved.target.point = None;
        assert!(!matches(&moved));
    }

    #[test]
    fn key_input_requires_the_same_focus_and_generation() {
        let mut before = chart();
        before.target.point = None;
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: before,
        };
        let mut next = chart();
        next.target.point = None;
        assert!(saved.matches(7, 42, false, &next, PartialEq::eq));
        assert!(!saved.matches(8, 42, false, &next, PartialEq::eq));
        assert!(!saved.matches(7, 43, false, &next, PartialEq::eq));
        assert!(saved.matches(7, 43, true, &next, PartialEq::eq));
        next.elements[0] = 900;
        assert!(!saved.matches(7, 43, true, &next, PartialEq::eq));
        assert!(!saved.matches(7, 42, false, &next, PartialEq::eq));
    }
}
