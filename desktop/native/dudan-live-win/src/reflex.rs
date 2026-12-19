//! A single reviewed rule runs on the input worker. Stdin cancel, hook takeover
//! and shutdown remain independent. Never hold a dispatch lock while observing.
pub(crate) mod damage;

use crate::capture::{enumerate_monitors, CaptureService, Ticket};
use crate::input::{active_window_info, click, move_cursor, Action, CursorSpeed, InputGuard};
use crate::privacy;
use crate::protocol::{RectDto as Rect, UiElementDto};
use crate::uia::{UiaService, ValidateUiElementResult};
use serde::Deserialize;
use std::time::{Duration, Instant};
use windows::Win32::Foundation::{HWND, POINT, RECT};
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetWindowRect, WindowFromPoint, GA_ROOT,
};

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Rule {
    hwnd: u64,
    title: String,
    monitor: usize,
    rect: Rect,
    element: Identity,
    seconds: u64,
    limit: u32,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct Identity {
    name: String,
    role: String,
    runtime_id: Option<u32>,
}

impl Identity {
    fn named(&self, el: &UiElementDto) -> bool {
        self.role == el.control_type && self.name == el.name
    }

    fn matches(&self, el: &UiElementDto) -> bool {
        self.named(el) && (self.runtime_id.is_none() || self.runtime_id == el.runtime_id)
    }
}

impl Rule {
    fn validate(&self) -> Result<(), String> {
        if self.hwnd == 0
            || self.title.is_empty()
            || !(1..=65).contains(&self.seconds)
            || !(1..=1200).contains(&self.limit)
            || !(12..=320).contains(&self.rect.width)
            || !(12..=320).contains(&self.rect.height)
        {
            return Err("invalid control rule".into());
        }
        // Never repeat an arbitrary command button, link, menu or text input.
        let e = &self.element;
        if e.name.trim().is_empty()
            || e.name.chars().count() >= 120
            || !matches!(
                e.role.as_str(),
                "listitem" | "treeitem" | "tab" | "checkbox" | "radio"
            )
        {
            return Err("unsupported repeated control".into());
        }
        Ok(())
    }
}

fn contains(outer: Rect, inner: Rect) -> bool {
    inner.width > 0
        && inner.height > 0
        && inner.x >= outer.x
        && inner.y >= outer.y
        && inner.x as i64 + inner.width as i64 <= outer.x as i64 + outer.width as i64
        && inner.y as i64 + inner.height as i64 <= outer.y as i64 + outer.height as i64
}

fn center(r: Rect) -> (i32, i32) {
    (r.x + r.width / 2, r.y + r.height / 2)
}

fn intersection(a: Rect, b: Rect) -> Result<Rect, String> {
    let x = a.x.max(b.x);
    let y = a.y.max(b.y);
    let width = (a.x + a.width).min(b.x + b.width) - x;
    let height = (a.y + a.height).min(b.y + b.height) - y;
    if width <= 0 || height <= 0 || width as i64 * height as i64 > 16_777_216 {
        return Err("invalid observation area".into());
    }
    Ok(Rect {
        x,
        y,
        width,
        height,
    })
}

fn window_bounds(hwnd: u64) -> Result<Rect, String> {
    let mut r = RECT::default();
    let window = HWND(hwnd as usize as _);
    if !privacy::shareable(window) {
        return Err(privacy::BLOCKED.into());
    }
    unsafe { GetWindowRect(window, &mut r) }.map_err(|_| "window unavailable")?;
    Ok(Rect {
        x: r.left,
        y: r.top,
        width: r.right - r.left,
        height: r.bottom - r.top,
    })
}

fn check_foreground(rule: &Rule, guard: &InputGuard, gen: u64) -> Result<(), String> {
    guard.check_action_allowed(Some(gen))?;
    if !privacy::unlocked_cached() {
        return Err(privacy::BLOCKED.into());
    }
    let (hwnd, title, process) = active_window_info();
    if !privacy::permitted(&title, &process) {
        return Err(privacy::BLOCKED.into());
    }
    if hwnd != rule.hwnd || title != rule.title {
        return Err("foreground_changed".into());
    }
    Ok(())
}

fn hit_window(hwnd: u64, point: (i32, i32)) -> Result<(), String> {
    let (x, y) = point;
    let root = unsafe { GetAncestor(WindowFromPoint(POINT { x, y }), GA_ROOT) };
    if root.0 as usize as u64 != hwnd {
        return Err("target covered".into());
    }
    Ok(())
}

fn hit_test(uia: &UiaService, rule: &Rule, point: (i32, i32)) -> Result<UiElementDto, String> {
    hit_window(rule.hwnd, point)?;
    let result = uia.validate_element(
        Some(rule.hwnd as i64),
        Some(point.0),
        Some(point.1),
        Some(rule.element.name.clone()),
        Some(rule.element.role.clone()),
        Some(50),
    )?;
    verified_hit(rule.hwnd, result)
}

fn verified_hit(hwnd: u64, result: ValidateUiElementResult) -> Result<UiElementDto, String> {
    if result.hwnd as u64 != hwnd
        || result
            .element
            .as_ref()
            .is_some_and(|el| el.hwnd as u64 != hwnd)
    {
        return Err("target covered".into());
    }
    result
        .element
        .filter(|_| result.valid)
        .ok_or_else(|| "unverified pointer target".into())
}

#[derive(Debug, PartialEq, Eq)]
enum Seen {
    Missing,
    Ambiguous,
    One(Rect),
}

fn select_control(identity: &Identity, controls: &[UiElementDto], incomplete: bool) -> Seen {
    if incomplete {
        return Seen::Ambiguous;
    }
    let mut matches = controls.iter().filter(|e| identity.named(e));
    match (matches.next(), matches.next()) {
        (Some(el), None) if identity.matches(el) => Seen::One(el.rect),
        (None, None) => Seen::Missing,
        _ => Seen::Ambiguous,
    }
}

#[derive(Default)]
struct Watch {
    latched: Option<Rect>,
}

impl Watch {
    fn observe(&mut self, seen: Seen) -> Option<Rect> {
        match seen {
            Seen::Ambiguous => None,
            Seen::Missing => {
                self.latched = None;
                None
            }
            Seen::One(rect) if self.latched.is_some_and(|last| nearby(last, rect)) => {
                // Animation and unrelated paints never retrigger a held target.
                self.latched = Some(rect);
                None
            }
            Seen::One(rect) => Some(rect),
        }
    }

    fn issue(
        &mut self,
        proposed: Rect,
        fresh: Option<Rect>,
        send: impl FnOnce((i32, i32)) -> Result<(), String>,
    ) -> Result<bool, String> {
        let Some(rect) = fresh.filter(|r| nearby(proposed, *r)) else {
            return Ok(false);
        };
        send(center(rect))?;
        self.latched = Some(rect);
        Ok(true)
    }
}

fn nearby(a: Rect, b: Rect) -> bool {
    let (x, y) = center(a);
    let (u, v) = center(b);
    (x - u).abs() <= a.width / 3 && (y - v).abs() <= a.height / 3
}

// Only a failed observation can be skipped. Never retry an input error or a
// failed ownership, foreground, privacy or window-coverage check.
fn record_candidate(clicks: &mut u32, result: Result<bool, String>) -> Result<(), String> {
    match result {
        Ok(true) => *clicks += 1,
        Ok(false) => (),
        Err(e) => match e.as_str() {
            "unverified pointer target"
            | "uia worker unavailable"
            | "ui automation unavailable" => (),
            _ => return Err(e),
        },
    }
    Ok(())
}

fn report(clicks: u32, outcome: Result<&str, String>) -> serde_json::Value {
    let reason = outcome.as_deref().unwrap_or_else(String::as_str);
    serde_json::json!({"clicks": clicks, "reason": reason})
}

pub fn run(rule: Rule, action: &Action, capture: &CaptureService) -> serde_json::Value {
    let mut clicks = 0;
    let outcome = run_rule(rule, action, capture, &mut clicks);
    report(clicks, outcome)
}

fn run_rule(
    rule: Rule,
    action: &Action,
    capture: &CaptureService,
    clicks: &mut u32,
) -> Result<&'static str, String> {
    rule.validate()?;
    action.check_start()?;
    let gen = action.ticket.gen;
    let guard = action.guard;
    let deadline = Instant::now() + Duration::from_secs(rule.seconds);
    check_foreground(&rule, guard, gen)?;
    let monitors = enumerate_monitors();
    let monitor = monitors
        .get(rule.monitor)
        .cloned()
        .ok_or("monitor unavailable")?;
    let window = window_bounds(rule.hwnd)?;
    let area = intersection(
        window,
        Rect {
            x: monitor.x,
            y: monitor.y,
            width: monitor.width,
            height: monitor.height,
        },
    )?;
    let area = privacy::frame::Mask::observe(area, rule.hwnd, false)?.crop();
    if !contains(area, rule.rect) {
        return Err("target outside window".into());
    }
    let uia = UiaService::new();
    let original = hit_test(&uia, &rule, center(rule.rect))?;
    if !rule.element.matches(&original) || original.rect != rule.rect {
        return Err("control changed".into());
    }
    let check = || -> Result<(), String> {
        check_foreground(&rule, guard, gen)?;
        if window_bounds(rule.hwnd)? != window {
            return Err("window moved".into());
        }
        Ok(())
    };
    let mut watch = Watch::default();
    let controls = || -> Result<Seen, String> {
        // Require an exact, unique match in a complete tree before and after hover.
        let list = uia.list_elements(Some(rule.hwnd as i64), Some(200), Some(60), false)?;
        let seen = select_control(
            &rule.element,
            &list.elements,
            list.truncated || list.timed_out || list.hwnd as u64 != rule.hwnd,
        );
        if let Seen::One(rect) = seen {
            if !contains(area, rect)
                || privacy::frame::Mask::observe(area, rule.hwnd, false)?.crop() != area
            {
                return Err("control outside window".into());
            }
        }
        Ok(seen)
    };
    let ticket = |started: Instant| {
        // One short-lived ticket per fresh observation. The parent planning
        // ticket has been consumed and cannot authorize unrelated input.
        let mut t = Ticket::single_use(capture.next_frame_id(), gen);
        t.started = started;
        t.ttl = deadline
            .saturating_duration_since(started)
            .min(Duration::from_millis(100));
        t.bound_hwnd = Some(rule.hwnd);
        t.allow_hwnd_change = false;
        t
    };
    let mut candidate = || {
        check()?;
        let started = Instant::now();
        if let Some(proposed) = watch.observe(controls()?) {
            check()?;
            let point = center(proposed);
            hit_window(rule.hwnd, point)?;
            let movement = ticket(started);
            if !movement.fresh() {
                return Ok(false);
            }
            move_cursor(
                point.0,
                point.1,
                CursorSpeed::Instant,
                &Action {
                    guard,
                    ticket: &movement,
                    target_token: None,
                },
            )?;
            // Hover can open a menu or replace the control. Require a second
            // complete observation and a point hit before the one left click.
            check()?;
            crate::uia::invalidate();
            // Bind the live hit to the same point and window the input worker
            // will revalidate immediately before button-down.
            let inspect = |point| -> Result<_, String> {
                let target = crate::target::inspect(gen, Some(point), None)?;
                if target["foreground"].as_u64() != Some(rule.hwnd)
                    || target["hwnd"].as_u64() != Some(rule.hwnd)
                {
                    return Err("target covered".into());
                }
                let token = target["token"].as_u64().ok_or("missing target token")?;
                Ok((hit_test(&uia, &rule, point)?, token))
            };
            let verified = Instant::now();
            let hit = inspect(point)?;
            check()?;
            let fresh = watch.observe(controls()?);
            return watch.issue(proposed, fresh, |current| {
                let (hit, token) = if point == current {
                    hit
                } else {
                    inspect(current)?
                };
                if !rule.element.matches(&hit) || Some(hit.rect) != fresh {
                    return Err("control changed".into());
                }
                check()?;
                hit_window(rule.hwnd, current)?;
                let click_ticket = ticket(verified);
                click(
                    current.0,
                    current.1,
                    None,
                    1,
                    CursorSpeed::Instant,
                    &Action {
                        guard,
                        ticket: &click_ticket,
                        target_token: Some(token),
                    },
                )?;
                crate::uia::invalidate();
                Ok(())
            });
        }
        Ok(false)
    };
    while *clicks < rule.limit && Instant::now() < deadline {
        record_candidate(clicks, candidate())?;
        std::thread::sleep(Duration::from_millis(8));
    }
    uia.shutdown();
    Ok(if *clicks == rule.limit {
        "limit"
    } else {
        "timeout"
    })
}

#[cfg(test)]
mod tests;
