//! Transform a cached accessibility tree without any live provider calls.
use super::*;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use windows::Win32::System::Ole::{
    SafeArrayAccessData, SafeArrayGetDim, SafeArrayGetElemsize, SafeArrayGetLBound,
    SafeArrayGetUBound, SafeArrayUnaccessData,
};
use windows::Win32::System::Variant::{VT_ARRAY, VT_I4};

pub(super) fn intersect(a: RectDto, b: RectDto) -> Option<RectDto> {
    let x = a.x.max(b.x);
    let y = a.y.max(b.y);
    let width =
        a.x.saturating_add(a.width)
            .min(b.x.saturating_add(b.width))
            .saturating_sub(x);
    let height =
        a.y.saturating_add(a.height)
            .min(b.y.saturating_add(b.height))
            .saturating_sub(y);
    (width >= 4 && height >= 4).then_some(RectDto {
        x,
        y,
        width,
        height,
    })
}

pub(super) fn contains(rect: RectDto, (x, y): (i32, i32)) -> bool {
    (rect.x..rect.x.saturating_add(rect.width)).contains(&x)
        && (rect.y..rect.y.saturating_add(rect.height)).contains(&y)
}

fn identity(hwnd: i64, data: impl Hash) -> u32 {
    let mut hash = DefaultHasher::new();
    (hwnd, data).hash(&mut hash);
    // IDs must survive Kotlin Int and the planner's positive decimal grammar.
    ((hash.finish() as u32) & i32::MAX as u32).max(1)
}

unsafe fn runtime_id(element: &IUIAutomationElement, hwnd: i64) -> Option<u32> {
    let value = element
        .GetCachedPropertyValue(UIA_RuntimeIdPropertyId)
        .ok()?;
    if value.vt() != VT_ARRAY | VT_I4 {
        return None;
    }
    // The VARIANT owns the SAFEARRAY. Only read an initialized vector of 32-bit integers.
    let array = value.Anonymous.Anonymous.Anonymous.parray;
    if array.is_null() || SafeArrayGetDim(array) != 1 || SafeArrayGetElemsize(array) != 4 {
        return None;
    }
    let count = i64::from(SafeArrayGetUBound(array, 1).ok()?)
        - i64::from(SafeArrayGetLBound(array, 1).ok()?)
        + 1;
    if !(1..=128).contains(&count) {
        return None;
    }
    let mut data = std::ptr::null_mut();
    SafeArrayAccessData(array, &mut data).ok()?;
    let id = (!data.is_null()).then(|| {
        identity(
            hwnd,
            std::slice::from_raw_parts(data.cast::<i32>(), count as usize),
        )
    });
    let _ = SafeArrayUnaccessData(array);
    id
}

#[derive(Default)]
pub(crate) struct Node {
    pub role: &'static str,
    pub structural_row: bool,
    pub name: String,
    pub rect: RectDto,
    pub runtime: Option<u32>,
    pub focused: bool,
    pub hidden: bool,
    pub disabled: bool,
    pub password: bool,
    pub layer: u8,
}

impl Node {
    pub fn is_composite_part(&self, expected: Option<&str>) -> bool {
        matches!((self.role, expected), ("edit", Some("combobox")))
            || (self.name.is_empty()
                && matches!(
                    (self.role, expected),
                    ("button", Some("combobox" | "button"))
                ))
    }

    // Providers can use Window for ordinary layout containers, including
    // children with their own HWND. Only the root inherits native ownership.
    pub(crate) fn control_layer(
        ct: UIA_CONTROLTYPE_ID,
        aria: &str,
        is_dialog: bool,
        is_modal: bool,
        root_layer: u8,
    ) -> u8 {
        if aria == "menu" || ct == UIA_MenuControlTypeId {
            3
        } else if is_dialog || is_modal || matches!(aria, "dialog" | "alertdialog") {
            root_layer.max(1)
        } else {
            root_layer
        }
    }

    pub unsafe fn read(el: &IUIAutomationElement, hwnd: i64, surface_layer: u8) -> Self {
        let ct = el.CachedControlType().unwrap_or_default();
        let aria = el.CachedAriaRole().unwrap_or_default().to_string();
        // Keep structural rows as identity evidence without promoting a
        // non-actionable container to a new planner target.
        let structural_row = ct == UIA_DataItemControlTypeId || aria == "row";
        let mut role = control_type_label(ct).unwrap_or("");
        if role.is_empty() {
            role = match aria.as_str() {
                "link" => "link",
                "button" => "button",
                "textbox" | "searchbox" => "edit",
                "heading" => "heading",
                "listitem" | "option" => "listitem",
                "menuitem" | "menuitemcheckbox" | "menuitemradio" => "menuitem",
                "treeitem" => "treeitem",
                "tab" => "tab",
                "combobox" => "combobox",
                _ if el
                    .GetCachedPropertyValue(UIA_HeadingLevelPropertyId)
                    .ok()
                    .and_then(|v| i32::try_from(&v).ok())
                    .is_some_and(|v| (HeadingLevel1.0..=HeadingLevel9.0).contains(&v)) =>
                {
                    "heading"
                }
                _ => "",
            };
        }
        let flag = |id| {
            el.GetCachedPropertyValue(id)
                .is_ok_and(|value| bool::try_from(&value) == Ok(true))
        };
        let root_layer = if surface_layer != 0
            && el
                .CachedNativeWindowHandle()
                .is_ok_and(|h| h.0 as i64 == hwnd)
        {
            surface_layer
        } else {
            0
        };
        let layer = Self::control_layer(
            ct,
            &aria,
            flag(UIA_IsDialogPropertyId),
            flag(UIA_WindowIsModalPropertyId),
            root_layer,
        );
        let r = el.CachedBoundingRectangle().unwrap_or_default();
        let password = el.CachedIsPassword().is_ok_and(|v| v.as_bool());
        let name = if password {
            String::new()
        } else {
            clean_element_name(&el.CachedName().unwrap_or_default().to_string())
        };
        Self {
            role,
            structural_row,
            name,
            layer,
            password,
            rect: RectDto {
                x: r.left,
                y: r.top,
                width: r.right.saturating_sub(r.left),
                height: r.bottom.saturating_sub(r.top),
            },
            runtime: if role.is_empty() && layer == 0 && !structural_row {
                None
            } else {
                runtime_id(el, hwnd)
            },
            hidden: !el.CachedIsOffscreen().is_ok_and(|v| !v.as_bool()),
            disabled: !el.CachedIsEnabled().is_ok_and(|v| v.as_bool()),
            focused: el.CachedHasKeyboardFocus().is_ok_and(|v| v.as_bool()),
        }
    }

    pub(super) fn target(&self, hwnd: i64, scope: &Scope) -> Option<UiElementDto> {
        if self.hidden
            || self.disabled
            || self.password
            || self.role.is_empty()
            || (self.name.is_empty()
                && !self.focused
                && !matches!(self.role, "edit" | "combobox" | "document"))
        {
            return None;
        }
        let rect = intersect(self.rect, scope.viewport)?;
        let id = self
            .runtime
            .unwrap_or_else(|| identity(hwnd, (self.role, &self.name, self.rect.x, self.rect.y)));
        Some(UiElementDto {
            id,
            name: self.name.clone(),
            control_type: self.role.into(),
            rect,
            center_x: rect.x + rect.width / 2,
            center_y: rect.y + rect.height / 2,
            focused: self.focused,
            hwnd,
            layer: scope.layer.max(self.layer),
            ancestor: scope.ancestor.clone(),
            dialog: scope.dialog.clone(),
            runtime_id: self.runtime,
        })
    }
}

#[derive(Clone, Default)]
pub(super) struct Scope {
    pub viewport: RectDto,
    pub layer: u8,
    pub ancestor: String,
    pub dialog: String,
    pub in_document: bool,
}

impl Scope {
    fn descend(&self, node: &Node) -> Option<Self> {
        if node.password {
            return None;
        }
        let mut next = self.clone();
        if node.layer != 0 && !node.hidden {
            next.layer = next.layer.max(node.layer);
            next.dialog = node.name.clone();
        }
        // Group wrappers frequently have empty bounds. Only document viewports
        // clip descendants. Fly-outs may extend beyond the control that opened them.
        if node.role == "document" {
            next.in_document = true;
            if node.rect.width > 0 && node.rect.height > 0 {
                next.viewport = intersect(self.viewport, node.rect)?;
            }
        }
        if !node.name.is_empty() && !node.hidden && intersect(self.viewport, node.rect).is_some() {
            next.ancestor = node.name.clone();
        }
        Some(next)
    }
}

#[derive(Default)]
pub(super) struct Table {
    rows: Vec<(bool, UiElementDto)>,
    ids: HashSet<u32>,
    pub truncated: bool,
}

impl Table {
    fn visit(&mut self, node: &Node, hwnd: i64, scope: &Scope) -> Option<Scope> {
        if let Some(mut item) = node.target(hwnd, scope) {
            // A provider can omit or repeat RuntimeId. Never collapse two lookalikes.
            while !self.ids.insert(item.id) {
                item.id = (item.id % i32::MAX as u32) + 1;
            }
            self.rows.push((scope.in_document, item));
        }
        scope.descend(node)
    }

    pub fn snapshot(&self) -> Self {
        Self {
            rows: self.rows.clone(),
            truncated: self.truncated,
            ..Default::default()
        }
    }

    pub fn finish(mut self) -> Vec<UiElementDto> {
        self.rows.sort_by_key(|(doc, el)| {
            (
                std::cmp::Reverse(el.layer),
                !el.focused,
                !doc,
                matches!(el.control_type.as_str(), "heading" | "document"),
            )
        });
        self.rows.into_iter().map(|(_, item)| item).collect()
    }
}

pub(super) unsafe fn batch(
    auto: &Automation,
    hwnd: HWND,
    scope: Scope,
    deadline: Instant,
    progress: &ScanProgress,
) -> windows::core::Result<Table> {
    if Instant::now() >= deadline {
        return Ok(Table {
            truncated: true,
            ..Default::default()
        });
    }
    let root = auto
        .client
        .ElementFromHandleBuildCache(hwnd, &auto.subtree)?;
    let id = hwnd.0 as i64;
    let surface_layer = scope.layer;
    let table = walk(
        root,
        id,
        scope,
        deadline,
        progress,
        |el| Node::read(el, id, surface_layer),
        |element| {
            // A successful null array is an empty leaf. A failed cache read
            // must leave the result incomplete, never an apparent unique hit.
            let children = match element.GetCachedChildren() {
                Ok(array) => Some(array),
                Err(error) if error.code().is_ok() => None,
                Err(error) => return Err(error),
            };
            let count = match &children {
                Some(array) => array.Length()?.max(0),
                None => 0,
            };
            Ok((0..count).map(move |i| children.as_ref().unwrap().GetElement(i)))
        },
    );
    Ok(table)
}

fn walk<E, I>(
    root: E,
    hwnd: i64,
    scope: Scope,
    deadline: Instant,
    progress: &ScanProgress,
    read: impl Fn(&E) -> Node,
    mut children: impl FnMut(E) -> windows::core::Result<I>,
) -> Table
where
    I: Iterator<Item = windows::core::Result<E>>,
{
    let mut stack = vec![(root, scope, 0u8)];
    let mut visited = 0;
    let mut truncated = false;
    while let Some((element, scope, depth)) = stack.pop() {
        if Instant::now() >= deadline || visited >= MAX_VISITED_NODES {
            truncated = true;
            break;
        }
        visited += 1;
        let node = read(&element);
        // Static text may provide context but never contributes a target row.
        let next = if node.role.is_empty() {
            scope.descend(&node)
        } else {
            progress.table.lock().unwrap().visit(&node, hwnd, &scope)
        };
        let Some(next) = next else { continue };
        let Ok(children) = children(element) else {
            truncated = true;
            continue;
        };
        let offset = stack.len();
        for child in children {
            if Instant::now() >= deadline
                || visited + stack.len() >= MAX_VISITED_NODES
                || depth >= MAX_TREE_DEPTH
            {
                truncated = true;
                break;
            }
            match child {
                Ok(child) => stack.push((child, next.clone(), depth + 1)),
                Err(_) => truncated = true,
            }
        }
        // Keep provider order when popping siblings from the stack.
        stack[offset..].reverse();
    }
    let mut table = progress.table.lock().unwrap().snapshot();
    table.truncated = truncated;
    table
}

#[cfg(test)]
mod tests {
    use super::*;

    const WINDOW: RectDto = RectDto {
        x: -1800,
        y: 0,
        width: 1200,
        height: 900,
    };

    fn node(role: &'static str, name: &str, y: i32) -> Node {
        Node {
            name: name.into(),
            role,
            rect: RectDto {
                x: -1660,
                y,
                width: 160,
                height: 30,
            },
            ..Default::default()
        }
    }

    #[test]
    fn deep_cached_document_keeps_interactive_controls_with_thousands_of_text_nodes() {
        let start = Instant::now();
        let mut text_nodes = 0;
        let table = walk(
            (UIA_DocumentControlTypeId, 0),
            42,
            Scope {
                viewport: WINDOW,
                ..Default::default()
            },
            start + Duration::from_millis(DEFAULT_BUDGET_MS),
            &ScanProgress::default(),
            |(kind, _)| {
                let role = control_type_label(*kind).unwrap_or("");
                node(role, role, 205)
            },
            |(kind, level)| {
                let mut children = Vec::new();
                if kind == UIA_DocumentControlTypeId || kind == UIA_GroupControlTypeId {
                    children.resize(200, UIA_TextControlTypeId);
                    text_nodes += children.len();
                    if level < 39 {
                        children.push(UIA_GroupControlTypeId);
                    } else {
                        children.extend([
                            UIA_ButtonControlTypeId,
                            UIA_HyperlinkControlTypeId,
                            UIA_EditControlTypeId,
                        ]);
                    }
                }
                Ok(children.into_iter().map(move |kind| Ok((kind, level + 1))))
            },
        );
        assert!(!table.truncated);
        assert_eq!(text_nodes, 8_000);
        let rows = table.finish();
        assert_eq!(
            rows.iter()
                .map(|r| r.control_type.as_str())
                .collect::<Vec<_>>(),
            ["button", "link", "edit", "document"]
        );
    }

    #[test]
    fn failed_branch_cannot_make_a_sibling_look_unique() {
        let table = walk(
            0,
            42,
            Scope {
                viewport: WINDOW,
                ..Default::default()
            },
            Instant::now() + Duration::from_secs(1),
            &ScanProgress::default(),
            |id| {
                if *id == 3 {
                    node("button", "Mark", 205)
                } else {
                    Node::default()
                }
            },
            |id| {
                let children = match id {
                    0 => vec![1, 2],
                    1 => {
                        return Err(windows::core::Error::from_hresult(
                            windows::Win32::Foundation::E_FAIL,
                        ))
                    }
                    2 => vec![3],
                    _ => vec![],
                };
                Ok(children.into_iter().map(Ok))
            },
        );
        assert!(table.truncated);
        assert_eq!(table.finish()[0].name, "Mark");
    }

    #[test]
    fn timeout_keeps_progress_and_a_stall_cannot_consume_both_workers() {
        fn worker() -> (Worker, mpsc::Receiver<WorkItem>) {
            let (tx, rx) = mpsc::sync_channel(1);
            (
                Worker {
                    tx,
                    busy_on: Arc::default(),
                },
                rx,
            )
        }
        let (primary, jobs) = worker();
        let (spare, others) = worker();
        let service = UiaService {
            scans: [Some(primary), Some(spare)],
            checks: None,
            stalled: Mutex::default(),
        };
        let (resume, wait) = mpsc::channel();
        let (ready, released) = mpsc::channel();
        let provider = thread::spawn(move || {
            let (
                UiaJob::List {
                    progress, reply, ..
                },
                reservation,
            ) = jobs.recv().unwrap()
            else {
                panic!()
            };
            progress
                .window
                .set(("Survey".into(), "fixture".into(), WINDOW))
                .unwrap();
            walk(
                0,
                42,
                Scope {
                    viewport: WINDOW,
                    ..Default::default()
                },
                Instant::now() + Duration::from_secs(2),
                &progress,
                |id| match id {
                    3 => node("link", "View chart", 205),
                    _ => Node::default(),
                },
                |id| {
                    let children = match id {
                        0 => vec![1, 2],
                        1 => vec![3],
                        2 => {
                            wait.recv().unwrap();
                            vec![]
                        }
                        _ => vec![],
                    };
                    Ok(children.into_iter().map(Ok))
                },
            );
            drop(reservation);
            assert!(reply.send(Err("late".into())).is_err());
            ready.send(()).unwrap();
            jobs
        });
        let result = service
            .scan(HWND(42 as _), 8, Some(100), false, true)
            .unwrap();
        assert!(result.timed_out && result.truncated);
        assert_eq!(result.elements.len(), 1);
        assert_eq!(result.active_window, "Survey");
        assert_eq!(result.active_process, "fixture");
        assert_eq!(result.window_rect, WINDOW);
        let found = find_matches(result, "View chart", None, 1);
        assert_eq!(found.elements[0].name, "View chart");
        assert!(found.matched.is_none());

        // Expire the timed backoff while the first worker is still blocked.
        // A second scan on that HWND cannot consume the spare.
        assert!(!service
            .stalled
            .lock()
            .unwrap()
            .blocked(42, Instant::now() + Duration::from_secs(1)));
        assert!(service
            .scan(HWND(42 as _), 8, Some(100), false, true)
            .unwrap()
            .elements
            .is_empty());
        let next = |rx: mpsc::Receiver<WorkItem>, target: usize| {
            let worker = thread::spawn(move || {
                let (UiaJob::List { hwnd, reply, .. }, _reservation) =
                    rx.recv_timeout(Duration::from_secs(1)).unwrap()
                else {
                    panic!()
                };
                let mut result = ScanProgress::default().timeout(hwnd as i64, 8, Duration::ZERO);
                result.timed_out = false;
                result.truncated = false;
                reply.send(Ok(result)).unwrap();
            });
            let fresh = service
                .scan(HWND(target as _), 8, Some(200), false, true)
                .unwrap();
            assert!(!fresh.timed_out);
            assert_eq!(fresh.hwnd, target as i64);
            worker.join().unwrap();
        };
        next(others, 77);
        resume.send(()).unwrap();
        released.recv().unwrap();
        next(provider.join().unwrap(), 42);
    }

    #[test]
    fn a_point_without_a_control_identity_cannot_authorize_input() {
        assert!(resolve_hit(
            [node("button", "Next", 205)],
            42,
            (-1655, 210),
            None,
            None,
            WINDOW
        )
        .is_err());
    }

    #[test]
    fn large_unfamiliar_document_keeps_visible_links_and_their_clipped_centers() {
        let root = Scope {
            viewport: WINDOW,
            ..Default::default()
        };
        let mut table = Table::default();
        for n in 0..250 {
            table.visit(&node("button", &format!("Instrument {n}"), 8), 42, &root);
        }
        let doc = Node {
            rect: RectDto {
                x: -1700,
                y: 180,
                width: 800,
                height: 550,
            },
            ..node("document", "Deep sea transects", 180)
        };
        let page = table.visit(&doc, 42, &root).unwrap();
        let group = table
            .visit(&node("", "Diving log", 200), 42, &page)
            .unwrap();
        for n in 0..4000 {
            table.visit(
                &node("link", &format!("Submerged {n}"), 740 + n * 32),
                42,
                &group,
            );
        }
        let id = identity(42, [42, 18, 3]);
        let link = Node {
            runtime: Some(id),
            ..node("link", "Hydrothermal vents", 160)
        };
        table.visit(&link, 42, &group);
        table.visit(&node("heading", "Plateau", 260), 42, &page);
        table.visit(&node("edit", "Filter", 290), 42, &page);
        table.visit(&node("listitem", "Dive 43", 325), 42, &page);
        table.visit(
            &Node {
                hidden: true,
                ..node("link", "Hidden", 400)
            },
            42,
            &page,
        );
        let es = table.finish();
        assert_eq!(es.len(), 255);
        assert_eq!(es[0].name, "Hydrothermal vents");
        assert_eq!(es[0].ancestor, "Diving log");
        assert_eq!(es[0].rect.height, 10);
        assert_eq!((es[0].center_x, es[0].center_y), (-1580, 185));
        assert!(es.iter().any(|e| e.control_type == "heading"));
        assert_eq!(
            Node {
                runtime: Some(id),
                ..node("link", "Moved", 380)
            }
            .target(42, &group)
            .unwrap()
            .id,
            es[0].id
        );
        assert_ne!(id, identity(43, [42, 18, 3]));
    }

    #[test]
    fn only_a_dialog_signal_or_owned_root_elevates_a_window_in_the_inventory() {
        let frame = Scope {
            viewport: WINDOW,
            ..Default::default()
        };
        for (aria, dialog, modal, root_layer, expected) in [
            ("", false, false, 0, 0),
            ("", false, true, 0, 1),
            ("", true, false, 0, 1),
            ("dialog", false, false, 0, 1),
            ("alertdialog", false, false, 0, 1),
            ("", false, false, 1, 1),
            ("", false, false, 2, 2),
            ("menu", false, false, 2, 3),
        ] {
            let window = Node {
                layer: Node::control_layer(
                    UIA_WindowControlTypeId,
                    aria,
                    dialog,
                    modal,
                    root_layer,
                ),
                ..node("", "Navigation", 20)
            };
            let scope = frame.descend(&window).unwrap();
            let row = node("listitem", "Depth", 35).target(7, &scope).unwrap();
            assert_eq!(row.layer, expected);
            assert_eq!(row.dialog, if expected == 0 { "" } else { "Navigation" });
        }
    }

    #[test]
    fn layers_beat_focus_and_equal_names_remain_ambiguous_before_truncation() {
        let root = Scope {
            viewport: WINDOW,
            ..Default::default()
        };
        let mut table = Table::default();
        table.visit(
            &Node {
                focused: true,
                ..node("button", "Mark", 30)
            },
            7,
            &root,
        );
        let dialog = table
            .visit(
                &Node {
                    layer: 1,
                    ..node("", "Mark sample", 40)
                },
                7,
                &root,
            )
            .unwrap();
        table.visit(&node("button", "Mark", 65), 7, &dialog);
        let menu = table
            .visit(
                &Node {
                    layer: 3,
                    ..node("", "Pick depth", 90)
                },
                7,
                &dialog,
            )
            .unwrap();
        table.visit(&node("menuitem", "Mark", 105), 7, &menu);
        let rows = table.finish();
        assert_eq!(rows[1].dialog, "Mark sample");
        let matches = rank_ui_matches(rows, "mark", None, 10);
        assert_eq!(
            unique_match(&matches, "mark").unwrap().control_type,
            "menuitem"
        );
        let mut twins = vec![matches[0].clone(), matches[0].clone()];
        twins[1].focused = true;
        twins[1].id += 1;
        assert!(unique_match(&twins, "mark").is_none());
    }

    #[test]
    fn nested_text_and_icons_resolve_only_inside_the_intended_control() {
        for role in [
            "button", "combobox", "tab", "treeitem", "listitem", "menuitem", "link",
        ] {
            let chain = [
                node("", "Glyph", 205),
                node("", "", 205),
                node(role, "Depth", 200),
            ];
            let result =
                resolve_hit(chain, 42, (-1655, 210), Some("Depth"), Some(role), WINDOW).unwrap();
            assert_eq!(result.control_type, role);
            assert_eq!(result.center_x, -1655);
        }
        let hit = |chain| {
            resolve_hit(
                chain,
                42,
                (-1655, 210),
                Some("Depth"),
                Some("combobox"),
                WINDOW,
            )
        };
        assert!(hit([node("edit", "", 200), node("combobox", "Depth", 200)]).is_ok());
        assert!(hit([node("edit", "32 m", 200), node("combobox", "Depth", 200)]).is_ok());
        assert!(hit([node("link", "Open", 200), node("combobox", "Depth", 200)]).is_err());
        assert!(hit([node("", "", 200), node("combobox", "Depth", 220)]).is_err());
        assert!(hit([
            node("", "", 200),
            Node {
                disabled: true,
                ..node("combobox", "Depth", 200)
            }
        ])
        .is_err());
    }

    #[test]
    fn wikipedia_plain_text_is_not_a_link_even_if_the_words_match() {
        let page = Scope {
            viewport: WINDOW,
            in_document: true,
            ..Default::default()
        };
        let mut table = Table::default();
        table.visit(&node("", "Golf Variant", 100), 99, &page);
        table.visit(&node("heading", "Golf Variant", 120), 99, &page);
        table.visit(&node("link", "Golf Variant", 240), 99, &page);
        let matches = rank_ui_matches(table.finish(), "Golf Variant", None, 2);
        let target = unique_match(&matches, "Golf Variant").unwrap();
        assert_eq!(target.center_y, 255);
        assert!(resolve_hit(
            [node("", "Golf Variant", 100), node("document", "", 100)],
            99,
            (-1655, 110),
            Some("Golf Variant"),
            Some("link"),
            WINDOW
        )
        .is_err());
    }

    #[test]
    fn password_branch_and_off_document_text_never_become_context() {
        let root = Scope {
            viewport: WINDOW,
            ..Default::default()
        };
        let mut table = Table::default();
        assert!(table
            .visit(
                &Node {
                    password: true,
                    ..node("edit", "Secret", 10)
                },
                42,
                &root
            )
            .is_none());
        let next = table.visit(&node("", "Outside", 920), 42, &root).unwrap();
        assert!(next.ancestor.is_empty());
        assert!(table.finish().is_empty());
    }
}
