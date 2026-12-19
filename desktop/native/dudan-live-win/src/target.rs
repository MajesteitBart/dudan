//! Short-lived UI Automation evidence, owned by a single MTA thread. Never
//! retain a COM pointer on the input thread or wait for UIA in the hooks.
use crate::protocol::RectDto;
use crate::target_view::{Approach, View};
use crate::uia::Node;
use crate::{hooks::EventEmitter, input, privacy, uia, watchdog::Watchdog};
use serde_json::{json, Value};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};
use windows::Win32::Foundation::POINT;
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};
use windows::Win32::UI::Accessibility::*;
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetForegroundWindow, WindowFromPoint, GA_ROOT,
};

pub(crate) const STALE: &str = "stale frame: input target changed";

// Only these enums can cross the diagnostic boundary. Never include a
// provider's names, runtime IDs, window handles, key chords or coordinates.
#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Reason {
    Token,
    Gen,
    Foreground,
    Root,
    Role,
    ReadOnly,
    PathLen,
    AnchorRole,
    AnchorName,
    AnchorRuntime,
    SameElement,
    Rect,
    Focus,
    Point,
    Provider,
    Deadline,
    Unavailable,
    Window,
    Region,
    Capture,
    Hover,
    Inspector,
    View,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Anchor {
    Leaf,
    Control,
    Row,
    Dialog,
    Document,
    Root,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub(crate) struct Rejection {
    pub target_reason: Reason,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub target_anchor: Option<Anchor>,
}

impl Reason {
    fn at(self, anchor: Anchor) -> Rejection {
        Rejection {
            target_reason: self,
            target_anchor: Some(anchor),
        }
    }
}

// The worker and watchdog use Result<_, String>. Carry the fixed fields
// through that channel, restoring the legacy error at the RPC boundary.
impl From<Reason> for String {
    fn from(reason: Reason) -> Self {
        Rejection {
            target_reason: reason,
            target_anchor: None,
        }
        .into()
    }
}

impl From<Rejection> for String {
    fn from(rejection: Rejection) -> Self {
        format!("{STALE}{}", json!(rejection))
    }
}

impl Rejection {
    pub(crate) fn decode(error: &str) -> Option<Self> {
        let detail = error.strip_prefix(STALE)?;
        if detail.is_empty() {
            return Some(Self {
                target_reason: Reason::Inspector,
                target_anchor: None,
            });
        }
        serde_json::from_str(detail).ok()
    }
}

type Point = Option<(i32, i32)>;

impl Node {
    fn is_row(&self) -> bool {
        self.structural_row || matches!(self.role, "listitem" | "treeitem")
    }

    // A row can reveal a different action under the pointer on hover.
    // Only compact named controls can replace their decorative children.
    pub(crate) fn allows_hover_repaint(&self) -> bool {
        !self.name.is_empty()
            && matches!(
                self.role,
                "button" | "link" | "checkbox" | "radio" | "menuitem"
            )
    }
}

struct Target {
    point: Point,
    foreground: u64,
    root: u64,
    // Leaf first. For composite widgets only, the planner can identify the
    // enclosing control instead of its native arrow/editor.
    expected_role: Option<String>,
    read_only: Option<bool>,
    path: Vec<Node>,
}

impl Target {
    fn control(&self) -> usize {
        self.path
            .iter()
            .position(|node| node.actionable(self.expected_role.as_deref()))
            .unwrap_or(0)
    }

    fn opaque_hit(&self) -> bool {
        let leaf = &self.path[0];
        self.point.is_some()
            && leaf.runtime.is_none()
            && matches!(leaf.role, "" | "custom")
            && leaf.layer == 0
            // An untyped leaf can resolve to its document when the
            // provider omits the custom action pattern. Never walk past
            // an actual button, link or other actionable ancestor.
            && (self.control() == 0 || self.path[self.control()].role == "document")
    }

    fn region_control(&self) -> &Node {
        &self.path[if self.opaque_hit() { 0 } else { self.control() }]
    }

    fn anchors(&self, surface: bool) -> impl Iterator<Item = (usize, &Node)> {
        let control = self.control();
        let row = self
            .path
            .iter()
            .enumerate()
            .skip(1)
            .find_map(|(i, node)| node.is_row().then_some(i));
        let keep_leaf = self.point.is_none() || !self.path[control].allows_hover_repaint();
        self.path.iter().enumerate().filter(move |(i, node)| {
            surface
                || *i == control
                || Some(*i) == row
                || *i + 1 == self.path.len()
                || node.layer != 0
                || node.role == "document"
                || *i == 0 && keep_leaf
        })
    }

    fn describe(&self, token: u64, gen: u64) -> Result<Value, String> {
        let leaf = self.path.first().ok_or(Reason::PathLen)?;
        let control = &self.path[self.control()];
        if self.point.is_some_and(|p| !control.contains(p)) {
            return Err(Reason::Rect.into());
        }
        let dialog = self.path.iter().find(|n| n.layer != 0);
        Ok(json!({
            "token": token, "gen": gen, "hwnd": self.root, "foreground": self.foreground,
            "leaf": leaf.name, "name": control.name,
            "role": if control.role.is_empty() { "unknown" } else { control.role },
            "rect": control.rect, "runtime_id": control.runtime,
            "dialog": dialog.map(|n| n.name.as_str()).unwrap_or_default(),
            "in_dialog": dialog.is_some(), "dialog_id": dialog.and_then(|n| n.runtime),
            "documents": self.path.iter().filter(|n| n.role == "document")
                .filter_map(|n| n.runtime).collect::<Vec<_>>(),
            "read_only": self.read_only,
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

#[derive(Clone, Copy, PartialEq, Eq)]
enum Proof {
    Rebind,
    Native,
    Pinned,
}

impl<E> Saved<E> {
    fn compare(
        &self,
        token: u64,
        gen: u64,
        proof: Proof,
        current: &Observation<E>,
        same_element: impl Fn(&E, &E) -> bool,
    ) -> Result<(), Rejection> {
        let before = &self.observation.target;
        let after = &current.target;
        let mismatch = if self.token != token {
            Some(Reason::Token)
        } else if !(self.gen == gen || proof == Proof::Rebind && gen > self.gen) {
            Some(Reason::Gen)
        } else if before.point != after.point {
            Some(Reason::Point)
        } else if before.foreground != after.foreground {
            Some(Reason::Foreground)
        } else if before.root != after.root {
            Some(Reason::Root)
        } else if before.expected_role != after.expected_role {
            Some(Reason::Role)
        } else if before.read_only != after.read_only {
            Some(Reason::ReadOnly)
        } else if before.path.is_empty() || after.path.is_empty() {
            Some(Reason::PathLen)
        } else if before.point.is_none() && (!before.path[0].focused || !after.path[0].focused) {
            Some(Reason::Focus)
        } else {
            None
        };
        if let Some(target_reason) = mismatch {
            return Err(Rejection {
                target_reason,
                target_anchor: None,
            });
        }
        // Only a pinned pixel check can stand in for a provider-created
        // leaf with no ID. Keep every enclosing ancestor as an anchor.
        let surface = proof == Proof::Pinned && before.opaque_hit() && after.opaque_hit();
        let old_control = if surface { 0 } else { before.control() };
        let new_control = if surface { 0 } else { after.control() };
        // A decorative icon may repaint in place. A new child under the
        // pointer, even inside a link, can intercept the click.
        if before.point.is_some() && before.path[old_control].allows_hover_repaint() {
            let old = &before.path[0];
            let new = &after.path[0];
            if (old_control == 0) != (new_control == 0)
                || old_control != 0 && (old.role != new.role || old.rect != new.rect)
            {
                return Err(Reason::Hover.at(Anchor::Leaf));
            }
        }
        let mut next = after.anchors(surface);
        for (i, old) in before.anchors(surface) {
            let anchor = if i == old_control {
                Anchor::Control
            } else if i + 1 == before.path.len() {
                Anchor::Root
            } else if old.layer != 0 {
                Anchor::Dialog
            } else if old.role == "document" {
                Anchor::Document
            } else if old.is_row() {
                Anchor::Row
            } else {
                Anchor::Leaf
            };
            let Some((j, new)) = next.next() else {
                return Err(Reason::PathLen.at(anchor));
            };
            if surface && i == 0 {
                if !new.name.is_empty() && old.name != new.name {
                    return Err(Reason::AnchorName.at(anchor));
                }
                if old.rect != new.rect || !before.point.is_some_and(|p| old.contains(p)) {
                    return Err(Reason::Rect.at(anchor));
                }
                continue;
            }
            if (i == old_control) != (j == new_control)
                || old.role != new.role
                || old.is_row() != new.is_row()
                || old.layer != new.layer
            {
                return Err(Reason::AnchorRole.at(anchor));
            }
            if old.name != new.name {
                return Err(Reason::AnchorName.at(anchor));
            }
            if old.runtime != new.runtime {
                return Err(Reason::AnchorRuntime.at(anchor));
            }
            if !same_element(&self.observation.elements[i], &current.elements[j]) {
                return Err(Reason::SameElement.at(anchor));
            }
            // Only pointer input has a destination pixel. A focused control
            // may reflow while remaining the same native keyboard target.
            if i == old_control
                && before
                    .point
                    .is_some_and(|p| !old.contains(p) || !new.contains(p))
            {
                return Err(Reason::Rect.at(anchor));
            }
        }
        if next.next().is_some() {
            return Err(Reason::PathLen.at(Anchor::Root));
        }
        Ok(())
    }
}

struct Inspector {
    auto: IUIAutomation,
    request: IUIAutomationCacheRequest,
    walker: IUIAutomationTreeWalker,
}

impl Inspector {
    unsafe fn new() -> windows::core::Result<Self> {
        let auto = uia::create_automation().ok_or_else(windows::core::Error::empty)?;
        let request = uia::point_cache_request(&auto)?;
        request.AddProperty(UIA_ValueIsReadOnlyPropertyId)?;
        let walker = auto.RawViewWalker()?;
        Ok(Self {
            auto,
            request,
            walker,
        })
    }

    unsafe fn observe(
        &self,
        point: Point,
        expected_role: Option<String>,
        deadline: Instant,
    ) -> Result<Observation, String> {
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
            return Err(Reason::Root.into());
        }
        if privacy::frame::notification(root)
            || privacy::frame::notification(foreground)
            || !privacy::shareable(root)
            || privacy::is_protected_process(&input::process_name_for_hwnd(root))
        {
            return Err(privacy::BLOCKED.into());
        }
        let mut elem = match point {
            Some((x, y)) => uia::element_at(&self.auto, POINT { x, y }, &self.request, deadline),
            None => self.auto.GetFocusedElementBuildCache(&self.request),
        }
        .map_err(|_| Reason::Provider)?;
        if point.is_none() && !elem.CachedHasKeyboardFocus().is_ok_and(|v| v.as_bool()) {
            return Err(Reason::Focus.into());
        }
        // Ignore UIA's default false for providers without a value pattern.
        // Query only the read-only flag, never the contents of the field.
        let read_only = if point.is_none() {
            elem.GetCachedPropertyValueEx(UIA_ValueIsReadOnlyPropertyId, true)
                .ok()
                .and_then(|v| bool::try_from(&v).ok())
        } else {
            None
        };
        let mut path = vec![];
        let mut elements = vec![];
        let surface_layer = uia::surface_layer(root);
        for _ in 0..uia::MAX_TREE_DEPTH {
            if Instant::now() >= deadline {
                return Err(Reason::Deadline.into());
            }
            let hwnd = elem
                .CachedNativeWindowHandle()
                .map_err(|_| Reason::Provider)?;
            if !hwnd.0.is_null() && GetAncestor(hwnd, GA_ROOT) != root {
                return Err(Reason::Root.into());
            }
            // A missing control type cannot establish a safe path. Layer
            // classification itself must agree with the planner's inventory.
            elem.CachedControlType().map_err(|_| Reason::Provider)?;
            let node = Node::read_hit(&elem, root.0 as i64, surface_layer);
            if node.password
                || node.disabled
                || node.hidden && (path.is_empty() || node.actionable(None))
            {
                return Err(Reason::Unavailable.into());
            }
            path.push(node);
            elements.push(elem.clone());
            if hwnd == root {
                if GetForegroundWindow() != foreground
                    || point.is_some_and(|(x, y)| {
                        GetAncestor(WindowFromPoint(POINT { x, y }), GA_ROOT) != root
                    })
                {
                    return Err(Reason::Foreground.into());
                }
                let target = Target {
                    point,
                    foreground: foreground.0 as usize as u64,
                    root: root.0 as usize as u64,
                    expected_role,
                    read_only,
                    path,
                };
                return Ok(Observation { target, elements });
            }
            elem = self
                .walker
                .GetParentElementBuildCache(&elem, &self.request)
                .map_err(|_| Reason::Provider)?;
        }
        Err(Reason::PathLen.into())
    }
}

pub(crate) enum Input {
    Press { navigation_or_zoom: bool },
    Typing,
    Down((i32, i32), Option<Approach>),
}

impl Input {
    pub(crate) fn press(keys: &[(u16, bool)]) -> Self {
        use windows::Win32::UI::Input::KeyboardAndMouse::*;
        // Match the entire parsed chord. Extra modifiers can turn a
        // navigation key into a shortcut that changes the selected item.
        let navigation_or_zoom = match keys {
            [(key, _)] => matches!(
                VIRTUAL_KEY(*key),
                VK_TAB
                    | VK_LEFT
                    | VK_RIGHT
                    | VK_UP
                    | VK_DOWN
                    | VK_HOME
                    | VK_END
                    | VK_PRIOR
                    | VK_NEXT
                    | VK_ESCAPE
            ),
            [(modifier, _), (key, _)] => match VIRTUAL_KEY(*modifier) {
                VK_LSHIFT | VK_RSHIFT => *key == VK_TAB.0,
                VK_LCONTROL | VK_RCONTROL => {
                    matches!(VIRTUAL_KEY(*key), VK_OEM_PLUS | VK_OEM_MINUS | VK_0)
                }
                _ => false,
            },
            _ => false,
        };
        Self::Press { navigation_or_zoom }
    }

    pub(crate) fn needs_region(&self, control: &Node, leaf: &Node) -> bool {
        !matches!(
            self,
            Self::Press {
                navigation_or_zoom: true
            }
        ) || control.runtime.is_none()
            || leaf.runtime.is_none()
    }
}

struct Job {
    gen: u64,
    point: Point,
    prior: Option<u64>,
    expected_role: Option<String>,
    input: Option<Input>,
    view: Option<Arc<View>>,
    deadline: Instant,
    reply: mpsc::Sender<Result<Value, String>>,
}

static INSPECTOR: OnceLock<Watchdog<Job>> = OnceLock::new();
static INVALID_THROUGH: AtomicU64 = AtomicU64::new(0);

// Mirror only the saved point's geometry so the input thread can check the
// row before moving, without another provider call. The apartment still
// owns the elements and must redeem this exact token before button-down.
struct PointerBounds {
    token: u64,
    gen: u64,
    point: (i32, i32),
    rect: RectDto,
}

static POINTER: Mutex<Option<PointerBounds>> = Mutex::new(None);

pub(crate) fn pointer_bounds(
    token: Option<u64>,
    gen: u64,
    point: (i32, i32),
) -> Result<RectDto, String> {
    let saved = POINTER.lock().map_err(|_| Reason::Inspector)?;
    let hit = saved
        .as_ref()
        .filter(|hit| Some(hit.token) == token)
        .ok_or(Reason::Token)?;
    if hit.gen != gen {
        return Err(Reason::Gen.into());
    }
    if hit.point != point {
        return Err(Reason::Point.into());
    }
    Ok(hit.rect)
}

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
    TOKEN
        .get_or_init(|| {
            let start = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default();
            AtomicU64::new(start.as_nanos() as u64)
        })
        .fetch_add(1, Ordering::Relaxed)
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
                    return Err(Reason::Deadline.into());
                }
                let role = if job.prior.is_some() {
                    saved
                        .as_ref()
                        .ok_or(Reason::Token)?
                        .observation
                        .target
                        .expected_role
                        .clone()
                } else {
                    job.expected_role
                };
                let proof = if job.input.is_none() {
                    Proof::Rebind
                } else if job.view.is_some() {
                    Proof::Pinned
                } else {
                    Proof::Native
                };
                let observe = || -> Result<Observation, String> {
                    let current =
                        unsafe { inspector.observe(job.point, role.clone(), job.deadline) }?;
                    let Some(prior) = job.prior else {
                        return Ok(current);
                    };
                    let previous = saved.as_ref().ok_or(Reason::Token)?;
                    // Rebinding across a normal approval pause is allowed.
                    // Evidence predating a failed window operation is not.
                    if previous.gen <= INVALID_THROUGH.load(Ordering::Acquire) {
                        return Err(Reason::Gen.into());
                    }
                    previous.compare(prior, job.gen, proof, &current, |a, b| {
                        unsafe { inspector.auto.CompareElements(a, b) }
                            .is_ok_and(|same| same.as_bool())
                    })?;
                    Ok(current)
                };
                let current = observe()?;
                if let Some(input) = job.input {
                    let control = current.target.region_control();
                    if let Some(view) = job
                        .view
                        .filter(|_| input.needs_region(control, &current.target.path[0]))
                    {
                        if let Input::Down(_, approach) = input {
                            let original = saved
                                .as_ref()
                                .ok_or(Reason::Token)?
                                .observation
                                .target
                                .region_control();
                            view.after_move(
                                approach.ok_or(Reason::View)?,
                                original.rect,
                                control,
                                || {
                                    // Keep the original token and watchdog deadline. This
                                    // second hit is a read, never another pointer move.
                                    let next = observe()?;
                                    if next.target.region_control().rect != control.rect {
                                        return Err(Reason::Rect.into());
                                    }
                                    Ok(())
                                },
                            )?;
                        } else {
                            view.check_focus(control)?;
                        }
                    }
                    // A provider call or screen read may have yielded to a
                    // popup. Recheck the native owner after the last wait.
                    let root = unsafe { GetForegroundWindow() };
                    if root.0 as usize as u64 != current.target.foreground
                        || job.point.is_some_and(|(x, y)| unsafe {
                            GetAncestor(WindowFromPoint(POINT { x, y }), GA_ROOT).0 as usize as u64
                                != current.target.root
                        })
                    {
                        return Err(Reason::Foreground.into());
                    }
                    return Ok(Value::Null);
                }
                let token = next_token();
                let response = current.target.describe(token, job.gen)?;
                let bounds = if let Some(point) = job.point {
                    let hit = current.target.region_control();
                    if !hit.contains(point) {
                        return Err(Reason::Rect.into());
                    }
                    Some(PointerBounds {
                        token,
                        gen: job.gen,
                        point,
                        rect: hit.rect,
                    })
                } else {
                    None
                };
                {
                    let mut pointer = POINTER.lock().map_err(|_| Reason::Inspector)?;
                    if Instant::now() >= job.deadline {
                        return Err(Reason::Deadline.into());
                    }
                    *pointer = bounds;
                }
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

fn request(
    gen: u64,
    point: Point,
    prior: Option<u64>,
    expected_role: Option<String>,
    input: Option<Input>,
    view: Option<Arc<View>>,
) -> Result<Value, String> {
    INSPECTOR.get().ok_or(Reason::Inspector)?.request(
        gen,
        crate::watchdog::Work::Inspect,
        |deadline, reply| Job {
            gen,
            point,
            prior,
            expected_role,
            input,
            view,
            deadline,
            reply,
        },
    )
}

pub fn inspect(gen: u64, point: Point, prior: Option<u64>) -> Result<Value, String> {
    inspect_as(gen, point, prior, None)
}

pub fn inspect_as(
    gen: u64,
    point: Point,
    prior: Option<u64>,
    role: Option<String>,
) -> Result<Value, String> {
    request(gen, point, prior, role, None, None)
}

pub fn verify(
    gen: u64,
    input: Input,
    token: Option<u64>,
    view: Option<Arc<View>>,
) -> Result<(), String> {
    let point = match &input {
        Input::Down(p, _) => Some(*p),
        Input::Press { .. } | Input::Typing => None,
    };
    request(
        gen,
        point,
        Some(token.ok_or(Reason::Token)?),
        None,
        Some(input),
        view,
    )
    .map(|_| ())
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
        let inspector = Watchdog::new(
            "target",
            guard.clone(),
            Arc::new(|event| {
                assert_eq!(event["reason"], "disconnected");
                assert_eq!(event["worker"], "target");
            }),
            |jobs: mpsc::Receiver<Job>| {
                for job in jobs {
                    if job.gen == 11 {
                        return; // lost COM apartment before a reply
                    }
                    let _ = job
                        .reply
                        .send(chart().target.describe(next_token(), job.gen));
                }
            },
        );
        let inspect = |gen| {
            inspector.request(gen, crate::watchdog::Work::Inspect, |deadline, reply| Job {
                gen,
                point: None,
                prior: None,
                expected_role: None,
                input: None,
                view: None,
                deadline,
                reply,
            })
        };
        assert!(inspect(11).is_err());
        assert!(guard.is_aborted());
        assert!(inspect(11).is_err());
        guard.begin_acting_for_generation(true, Some(12)).unwrap();
        let hit = inspect(12).unwrap();
        assert_eq!(hit["name"], "Tides");
        assert_ne!(hit["token"], old_token);
    }

    fn chart() -> Observation<u32> {
        let node = |role: UIA_CONTROLTYPE_ID, name: &str, dialog: bool| Node {
            role: uia::control_type_label(role).unwrap_or(""),
            name: name.into(),
            rect: crate::protocol::RectDto {
                x: -90,
                y: 0,
                width: 130,
                height: 100,
            },
            layer: u8::from(dialog),
            ..Default::default()
        };
        Observation {
            target: Target {
                point: Some((-40, 12)),
                foreground: 66,
                root: 66,
                expected_role: None,
                read_only: None,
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
    fn a_pointer_cannot_borrow_the_row_from_another_token_generation_or_point() {
        let point = (-40, 12);
        let rect = chart().target.region_control().rect;
        *POINTER.lock().unwrap() = Some(PointerBounds {
            token: 7,
            gen: 42,
            point,
            rect,
        });
        assert_eq!(pointer_bounds(Some(7), 42, point), Ok(rect));
        assert_eq!(
            pointer_bounds(Some(8), 42, point),
            Err(Reason::Token.into())
        );
        assert_eq!(pointer_bounds(Some(7), 43, point), Err(Reason::Gen.into()));
        assert_eq!(
            pointer_bounds(Some(7), 42, (-41, 12)),
            Err(Reason::Point.into())
        );
        *POINTER.lock().unwrap() = None;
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
        target.path[1].rect.x = 0;
        assert!(target.describe(7, 42).is_err());
    }

    #[test]
    fn a_nested_window_only_becomes_a_dialog_anchor_when_modal() {
        let nested = |modal| {
            let mut item = chart();
            item.target.path[1].role = "listitem";
            item.target.path[1].runtime = Some(22);
            let window = &mut item.target.path[2];
            window.layer = Node::control_layer(UIA_WindowControlTypeId, "", false, modal, 0);
            window.runtime = Some(33);
            item
        };
        let planned = Saved {
            token: 7,
            gen: 42,
            observation: nested(false),
        };
        let current = nested(false);
        let hit = current.target.describe(7, 42).unwrap();
        assert_eq!(hit["role"], "listitem");
        assert_eq!(hit["runtime_id"], 22);
        assert_eq!(hit["in_dialog"], false);
        assert!(planned
            .compare(7, 42, Proof::Native, &current, PartialEq::eq)
            .is_ok());

        let modal = nested(true);
        let hit = modal.target.describe(7, 42).unwrap();
        assert_eq!(hit["in_dialog"], true);
        assert_eq!(hit["dialog_id"], 33);
        assert!(planned
            .compare(7, 42, Proof::Native, &modal, PartialEq::eq)
            .is_err());
        let inside = Saved {
            observation: modal,
            ..planned
        };
        assert!(inside
            .compare(7, 42, Proof::Native, &nested(true), PartialEq::eq)
            .is_ok());
    }

    #[test]
    fn deep_composite_hits_resolve_the_same_control_as_the_inventory() {
        let mut target = chart().target;
        target.path[0].role = "edit";
        target.path[1].role = "combobox";
        target.path[1].runtime = Some(43);
        for _ in 0..48 {
            target.path.insert(1, Node::default());
        }
        assert_eq!(target.describe(7, 42).unwrap()["role"], "edit");
        target.expected_role = Some("combobox".into());
        let hit = target.describe(7, 42).unwrap();
        assert_eq!(hit["role"], "combobox");
        assert_eq!(hit["runtime_id"], 43);
        target.path[20].role = "link";
        assert!(target.describe(7, 42).is_err());
        target.path[20].rect = target.path[0].rect;
        assert_eq!(target.describe(7, 42).unwrap()["role"], "link");
    }

    #[test]
    fn a_custom_action_is_closer_than_an_enclosing_list_item() {
        let mut target = chart().target;
        target.path[1].role = "custom";
        target.path[2].role = "listitem";
        let description = target.describe(7, 42).unwrap();
        assert_eq!(description["name"], "Tides");
        assert_eq!(description["role"], "custom");
    }

    #[test]
    fn a_reused_checkbox_must_still_belong_to_the_same_row() {
        for (role, structural_row) in [
            ("listitem", false),
            ("treeitem", false),
            ("", true),
            ("custom", true),
        ] {
            for point in [Some((-40, 12)), None] {
                let checkbox = || {
                    let mut item = focused_button();
                    item.target.point = point;
                    item.target.path[0].role = "checkbox";
                    item.target.path[1].layer = 0;
                    item.target.path[1].role = role;
                    item.target.path[1].structural_row = structural_row;
                    item.target.path[1].runtime = point.map(|_| 3);
                    item
                };
                let saved = Saved {
                    token: 7,
                    gen: 42,
                    observation: checkbox(),
                };
                let verify = |next: &Observation<u32>| {
                    saved.compare(7, 42, Proof::Pinned, next, PartialEq::eq)
                };
                let mut next = checkbox();
                assert_eq!(verify(&next), Ok(()));
                next.target.path[1].name = "Another item".into();
                assert_eq!(verify(&next), Err(Reason::AnchorName.at(Anchor::Row)));
                next = checkbox();
                next.target.path[1].runtime = Some(31);
                assert_eq!(verify(&next), Err(Reason::AnchorRuntime.at(Anchor::Row)));
                next = checkbox();
                next.elements[1] += 10;
                assert_eq!(verify(&next), Err(Reason::SameElement.at(Anchor::Row)));
            }
        }
    }

    #[test]
    fn hover_can_repaint_the_icon_and_insert_wrappers_but_not_change_the_action() {
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: chart(),
        };
        let mut hover = chart();
        hover.elements[0] = 123;
        hover.target.path[0].name = "Highlighted wave".into();
        hover.target.path[1].rect.width -= 8;
        hover.target.path.insert(1, Node::default());
        hover.elements.insert(1, 456);
        hover.target.path.insert(3, Node::default());
        hover.elements.insert(3, 789);
        assert!(saved
            .compare(7, 42, Proof::Native, &hover, PartialEq::eq)
            .is_ok());
        hover.target.path[1].role = "button";
        assert!(saved
            .compare(7, 42, Proof::Native, &hover, PartialEq::eq)
            .is_err());
        hover.target.path[1].role = "";
        hover.target.path[3].layer = 1;
        assert!(saved
            .compare(7, 42, Proof::Native, &hover, PartialEq::eq)
            .is_err());
    }

    #[test]
    fn hover_cannot_insert_a_new_child_over_the_link() {
        let mut link = chart();
        link.target.path.remove(0);
        link.elements.remove(0);
        link.target.path[0].role = "link";
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: link,
        };
        let mut hover = chart();
        hover.target.path[1].role = "link";
        hover.target.path[0].rect = crate::protocol::RectDto {
            x: -48,
            y: 4,
            width: 16,
            height: 16,
        };
        assert_eq!(hover.target.control(), 1);
        assert!(saved
            .compare(7, 42, Proof::Native, &hover, PartialEq::eq)
            .is_err());
    }

    #[test]
    fn hovering_a_named_row_cannot_redirect_the_click_to_a_new_small_icon() {
        for role in ["listitem", "treeitem"] {
            let mut row = chart();
            row.target.path.remove(0);
            row.elements.remove(0);
            row.target.path[0].role = role;
            let saved = Saved {
                token: 7,
                gen: 42,
                observation: row,
            };
            assert!(saved
                .compare(7, 42, Proof::Native, &saved.observation, PartialEq::eq)
                .is_ok());
            let mut hover = chart();
            hover.target.path[1].role = role;
            let icon = &mut hover.target.path[0];
            icon.rect = crate::protocol::RectDto {
                x: -48,
                y: 4,
                width: 16,
                height: 16,
            };
            assert!(icon.contains((-40, 12)));
            assert_eq!(hover.target.control(), 1);
            assert!(saved
                .compare(7, 42, Proof::Native, &hover, PartialEq::eq)
                .is_err());
        }
    }

    #[test]
    fn a_replaced_button_dialog_or_document_invalidates_the_hit() {
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: chart(),
        };
        let matches = |new: &Observation<u32>| {
            saved
                .compare(7, 42, Proof::Native, new, PartialEq::eq)
                .is_ok()
        };
        assert!(matches(&chart()));
        for i in 1..5 {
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
    fn rejection_reports_the_failing_anchor_without_provider_text() {
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: chart(),
        };
        let mut current = chart();
        current.target.path[3].name = "Private title".into();
        let failure = saved
            .compare(7, 42, Proof::Native, &current, PartialEq::eq)
            .unwrap_err();
        assert_eq!(failure, Reason::AnchorName.at(Anchor::Document));
        let wire = json!(crate::protocol::Response::err(Some(18), failure));
        assert_eq!(
            wire,
            json!({
                "id":18, "ok":false, "error":STALE,
                "target_reason":"anchor_name", "target_anchor":"document",
            })
        );
        let region = json!(crate::protocol::Response::err(Some(19), Reason::Region));
        assert_eq!(
            region,
            json!({"id":19, "ok":false, "error":STALE, "target_reason":"region"})
        );
        let unrelated = json!(crate::protocol::Response::err(Some(20), "stale frame"));
        assert_eq!(
            unrelated,
            json!({"id":20, "ok":false, "error":"stale frame"})
        );
    }

    #[test]
    fn a_canvas_can_rebuild_its_opaque_hit_but_cannot_replace_its_owner() {
        let surface = |role: &'static str| {
            let mut canvas = chart();
            canvas.target.path.remove(0);
            canvas.elements.remove(0);
            canvas.target.path[0].role = role;
            // A disabled or missing action pattern can flip a provider's
            // description between "unknown" and "custom".
            canvas.target.path[1].layer = 0;
            canvas.target.path[2].runtime = Some(80);
            canvas
        };
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: surface(""),
        };
        let mut next = surface("custom");
        next.elements[0] = 90;
        next.target.path[0].name.clear();
        let matches = |now: &Observation<u32>| {
            saved
                .compare(7, 42, Proof::Pinned, now, PartialEq::eq)
                .is_ok()
        };
        assert!(saved
            .compare(7, 42, Proof::Native, &next, PartialEq::eq)
            .is_err());
        assert!(saved
            .compare(7, 43, Proof::Rebind, &next, PartialEq::eq)
            .is_err());
        assert!(matches(&next));
        next.target.path[0].rect.width -= 1;
        assert!(!matches(&next));
        next.target.path[0].rect.width += 1;
        next.target.path[0].runtime = Some(71);
        assert!(!matches(&next));
        next.target.path[0].runtime = None;
        next.target.path[0].role = "button";
        assert!(!matches(&next));
        next.target.path[0].role = "";
        assert!(matches(&next));
        next.target.path[1].layer = 1;
        assert!(!matches(&next));
        next.target.path[1].layer = 0;
        next.elements[1] += 1;
        assert!(!matches(&next));
        next.elements[1] -= 1;
        next.target.path[2].runtime = Some(81);
        assert!(!matches(&next));
        next.target.path[2].runtime = Some(80);
        next.target.root += 1;
        assert!(!matches(&next));
        next.target.root -= 1;
        next.target.foreground += 1;
        assert!(!matches(&next));
    }

    #[test]
    fn a_named_opaque_hit_cannot_change_its_action_under_the_pointer() {
        let surface = |name: &str| {
            let mut item = chart();
            item.target.path.remove(0);
            item.elements.remove(0);
            item.target.path[0].role = "custom";
            item.target.path[0].name = name.into();
            item.target.path[1].layer = 0;
            item
        };
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: surface("Follow"),
        };
        let compare = |name| saved.compare(7, 42, Proof::Pinned, &surface(name), PartialEq::eq);
        assert_eq!(compare("Follow"), Ok(()));
        assert_eq!(compare(""), Ok(()));
        assert_eq!(
            compare("Unfollow"),
            Err(Reason::AnchorName.at(Anchor::Control))
        );
        let blank = Saved {
            observation: surface(""),
            ..saved
        };
        assert_eq!(
            blank.compare(7, 42, Proof::Pinned, &surface("Follow"), PartialEq::eq),
            Err(Reason::AnchorName.at(Anchor::Control))
        );
    }

    #[test]
    fn focused_button_can_reflow_without_retargeting_a_key() {
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: focused_button(),
        };
        let mut next = focused_button();
        let rect = &mut next.target.path[0].rect;
        rect.x += 1;
        rect.y -= 2;
        rect.width += 8;
        assert_eq!(
            saved.compare(7, 42, Proof::Native, &next, PartialEq::eq),
            Ok(())
        );
        let zoom = Input::press(&[(0xA2, false), (0xBB, false)]);
        let button = &next.target.path[0];
        assert!(!zoom.needs_region(button, button));
        assert!(Input::Typing.needs_region(button, button));
        assert!(Input::Down((-40, 12), None).needs_region(button, button));
        next.target.path[0].runtime = None;
        assert!(zoom.needs_region(next.target.region_control(), &next.target.path[0]));
    }

    #[test]
    fn a_control_id_cannot_stand_in_for_a_missing_focused_child_id() {
        let mut focus = chart().target;
        focus.point = None;
        focus.path[0].focused = true;
        focus.path[1].runtime = Some(2);
        assert_eq!(focus.control(), 1);
        let zoom = Input::press(&[(0xA2, false), (0xBB, false)]);
        assert!(zoom.needs_region(focus.region_control(), &focus.path[0]));
        focus.path[0].runtime = Some(1);
        assert!(!zoom.needs_region(focus.region_control(), &focus.path[0]));
        focus.path[1].runtime = None;
        assert!(zoom.needs_region(focus.region_control(), &focus.path[0]));
    }

    fn focused_button() -> Observation<u32> {
        let mut focus = chart();
        focus.target.point = None;
        focus.target.path.remove(0);
        focus.elements.remove(0);
        focus.target.path[0].focused = true;
        focus.target.path[0].runtime = Some(2);
        focus.target.path[2].runtime = Some(4);
        focus
    }

    #[test]
    fn a_key_requires_the_focused_element_and_every_document_and_dialog() {
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: focused_button(),
        };
        let failure = |now: &Observation<u32>| {
            saved
                .compare(7, 42, Proof::Native, now, PartialEq::eq)
                .unwrap_err()
        };
        let mut next = focused_button();
        next.target.path[0].focused = false;
        assert_eq!(failure(&next).target_reason, Reason::Focus);
        next.target.path[0].focused = true;
        next.elements[0] += 1;
        assert_eq!(failure(&next), Reason::SameElement.at(Anchor::Control));
        next = focused_button();
        next.target.path[0].runtime = Some(9);
        assert_eq!(failure(&next), Reason::AnchorRuntime.at(Anchor::Control));
        next = focused_button();
        next.target.path[2].runtime = Some(9);
        assert_eq!(failure(&next), Reason::AnchorRuntime.at(Anchor::Document));
        next = focused_button();
        next.elements[2] += 1;
        assert_eq!(failure(&next), Reason::SameElement.at(Anchor::Document));
        next = focused_button();
        next.elements[1] += 1;
        assert_eq!(failure(&next), Reason::SameElement.at(Anchor::Dialog));
        next = focused_button();
        next.target.foreground += 1;
        assert_eq!(failure(&next).target_reason, Reason::Foreground);
    }

    #[test]
    fn capture_advances_the_frame_counter_only_a_new_instruction_revokes_focus() {
        let capture = crate::capture::CaptureService::new();
        let guard = input::InputGuard::new();
        guard.hooks_ready.store(true, Ordering::Release);
        guard.begin_acting_for_generation(true, Some(42)).unwrap();
        let saved = Saved {
            token: 7,
            gen: guard.current_gen(),
            observation: focused_button(),
        };
        let ticket = crate::capture::Ticket::single_use(capture.next_frame_id(), saved.gen);
        let next_frame = capture.next_frame_id();
        assert!(next_frame > ticket.id);
        assert!(ticket
            .validate(Some(ticket.id), Some(guard.current_gen()))
            .is_ok());
        let check = || {
            saved.compare(
                7,
                guard.current_gen(),
                Proof::Native,
                &focused_button(),
                PartialEq::eq,
            )
        };
        assert_eq!(check(), Ok(()));
        guard.begin_acting_for_generation(true, Some(43)).unwrap();
        assert_eq!(check().unwrap_err().target_reason, Reason::Gen);
        assert!(guard.check_action_allowed(Some(ticket.gen)).is_err());
    }

    #[test]
    fn key_input_requires_the_same_focus_and_generation() {
        let mut before = chart();
        before.target.point = None;
        before.target.path[0].focused = true;
        let saved = Saved {
            token: 7,
            gen: 42,
            observation: before,
        };
        let mut next = chart();
        next.target.point = None;
        next.target.path[0].focused = true;
        assert!(saved
            .compare(7, 42, Proof::Native, &next, PartialEq::eq)
            .is_ok());
        assert!(saved
            .compare(8, 42, Proof::Native, &next, PartialEq::eq)
            .is_err());
        assert!(saved
            .compare(7, 43, Proof::Native, &next, PartialEq::eq)
            .is_err());
        assert!(saved
            .compare(7, 43, Proof::Rebind, &next, PartialEq::eq)
            .is_ok());
        next.target.read_only = Some(true);
        assert!(saved
            .compare(7, 42, Proof::Native, &next, PartialEq::eq)
            .is_err());
        next.target.read_only = None;
        next.elements[0] = 900;
        assert!(saved
            .compare(7, 43, Proof::Rebind, &next, PartialEq::eq)
            .is_err());
        assert!(saved
            .compare(7, 42, Proof::Native, &next, PartialEq::eq)
            .is_err());
    }
}
