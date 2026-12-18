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
pub(super) struct Node {
    pub role: &'static str,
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

    pub unsafe fn read(el: &IUIAutomationElement, hwnd: i64) -> Self {
        let ct = el.CachedControlType().unwrap_or_default();
        let aria = el.CachedAriaRole().unwrap_or_default().to_string();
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
        let layer = match aria.as_str() {
            "menu" => 3,
            "dialog" | "alertdialog" => 1,
            _ if ct == UIA_MenuControlTypeId => 3,
            _ if el
                .GetCachedPropertyValue(UIA_IsDialogPropertyId)
                .ok()
                .and_then(|v| bool::try_from(&v).ok())
                .unwrap_or(false) =>
            {
                1
            }
            _ => 0,
        };
        let r = el.CachedBoundingRectangle().unwrap_or_default();
        let password = el.CachedIsPassword().is_ok_and(|v| v.as_bool());
        let name = if password {
            String::new()
        } else {
            clean_element_name(&el.CachedName().unwrap_or_default().to_string())
        };
        Self {
            role,
            name,
            layer,
            password,
            rect: RectDto {
                x: r.left,
                y: r.top,
                width: r.right.saturating_sub(r.left),
                height: r.bottom.saturating_sub(r.top),
            },
            runtime: if role.is_empty() {
                None
            } else {
                runtime_id(el, hwnd)
            },
            hidden: !el.CachedIsOffscreen().is_ok_and(|v| !v.as_bool()),
            disabled: !el.CachedIsEnabled().is_ok_and(|v| v.as_bool()),
            focused: el.CachedHasKeyboardFocus().is_ok_and(|v| v.as_bool()),
        }
    }

    pub fn target(&self, hwnd: i64, scope: &Scope) -> Option<UiElementDto> {
        if self.hidden
            || self.disabled
            || self.password
            || self.role.is_empty()
            || (self.name.is_empty()
                && !self.focused
                && !matches!(self.role, "edit" | "combobox" | "document" | "unknown"))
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
    let mut table = Table::default();
    let mut stack = vec![(root, scope, 0usize)];
    let mut visited = 0;
    while let Some((element, scope, depth)) = stack.pop() {
        if Instant::now() >= deadline || visited >= MAX_VISITED_NODES {
            table.truncated = true;
            break;
        }
        visited += 1;
        let node = Node::read(&element, hwnd.0 as i64);
        let Some(next) = table.visit(&node, hwnd.0 as i64, &scope) else {
            continue;
        };
        if let Ok(children) = element.GetCachedChildren() {
            let count = children.Length()?.max(0) as usize;
            if depth >= MAX_TREE_DEPTH as usize {
                table.truncated |= count > 0;
                continue;
            }
            let take = count.min(MAX_VISITED_NODES.saturating_sub(visited + stack.len()));
            table.truncated |= take < count;
            for i in (0..take).rev() {
                if Instant::now() >= deadline {
                    table.truncated = true;
                    break;
                }
                stack.push((children.GetElement(i as i32)?, next.clone(), depth + 1));
            }
        }
    }
    Ok(table)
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
    fn unlabelled_surface_probe_stays_on_the_hit_child() {
        let hit = |child| {
            resolve_hit([child, node("document", "", 200)], 42, (-1655, 210), None, None, WINDOW)
        };
        let surface = hit(node("", "", 205)).unwrap();
        assert_eq!(surface.control_type, "unknown");
        assert_eq!(surface.rect.y, 205);
        assert!(hit(node("heading", "Section", 205)).is_err());
        assert!(hit(Node { password: true, ..node("", "", 205) }).is_err());
        assert_eq!(hit(node("button", "Next", 205)).unwrap().control_type, "button");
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
