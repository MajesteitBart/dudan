//! A single reviewed rule runs on the input worker. Stdin cancel, hook takeover
//! and shutdown remain independent. Never hold a dispatch lock while observing.
pub(crate) mod damage;
mod vision;

use crate::capture::{enumerate_monitors, CaptureService, Ticket};
use crate::input::{active_window_info, click, move_cursor, Action, CursorSpeed, InputGuard};
use crate::privacy;
use crate::protocol::{MonitorInfo, RectDto as Rect, UiElementDto};
use crate::uia::{UiaService, ValidateUiElementResult};
use serde::Deserialize;
use std::time::{Duration, Instant};
use vision::{center, contains, Changes, Detector, Frame, Signature};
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
    crop: Rect,
    proof: Vec<[u8; 3]>,
    element: Option<Identity>,
    seconds: u64,
    limit: u32,
    threshold: u32,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct Identity {
    name: String,
    role: String,
}

impl Identity {
    fn matches(&self, el: &UiElementDto) -> bool {
        self.role == el.control_type && self.name == el.name
    }
}

impl Rule {
    fn validate(&self) -> Result<(), String> {
        if self.hwnd == 0
            || self.title.is_empty()
            || !(1..=65).contains(&self.seconds)
            || !(1..=1200).contains(&self.limit)
            || !(90..=100).contains(&self.threshold)
            || !(12..=320).contains(&self.crop.width)
            || !(12..=320).contains(&self.crop.height)
            || self.proof.len() != 100
        {
            return Err("invalid visual rule".into());
        }
        // Never repeat an arbitrary command button, link, menu or text input.
        if self.element.as_ref().is_some_and(|e| {
            e.name.trim().is_empty()
                || e.name.chars().count() >= 120
                || !matches!(
                    e.role.as_str(),
                    "listitem" | "treeitem" | "tab" | "checkbox" | "radio"
                )
        }) {
            return Err("unsupported repeated control".into());
        }
        Ok(())
    }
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
        rule.element.as_ref().map(|e| e.name.clone()),
        rule.element.as_ref().map(|e| e.role.clone()),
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

fn same_surface(a: &UiElementDto, b: &UiElementDto) -> bool {
    a.hwnd == b.hwnd && a.name == b.name && a.control_type == b.control_type && a.rect == b.rect
}

fn poll<'a>(
    capture: &CaptureService,
    monitors: &[MonitorInfo],
    idx: usize,
    hwnd: u64,
    area: Rect,
    pixels: &'a mut Vec<u8>,
) -> Result<Frame<'a>, String> {
    // Copy only our crop while holding the duplication lock. The stream may
    // consume frames between polls, so compare against the rule's own last crop.
    let mask = privacy::frame::Mask::observe(area, hwnd, false)?;
    if mask.crop() != area {
        return Err("window moved".into());
    }
    let crop = (area.x, area.y, area.width as u32, area.height as u32);
    capture.with_monitor_bgra(
        monitors,
        idx,
        2,
        Some(crop),
        true,
        |bgra, w, h, cropped, _| {
            let mon = &monitors[idx];
            let bounds = Rect {
                x: if cropped { area.x } else { mon.x },
                y: if cropped { area.y } else { mon.y },
                width: w as i32,
                height: h as i32,
            };
            if !contains(bounds, area) {
                return Err("display changed".into());
            }
            pixels.clear();
            let offset = (area.x - bounds.x) as usize * 4;
            let top = (area.y - bounds.y) as usize;
            for y in top..top + area.height as usize {
                let i = y * w as usize * 4 + offset;
                pixels.extend_from_slice(&bgra[i..i + area.width as usize * 4]);
            }
            Ok(())
        },
    )?;
    let after = privacy::frame::Mask::observe(area, hwnd, false)?;
    let strict = std::env::var("DUDAN_LIVE_STRICT_MASK").as_deref() == Ok("1");
    mask.apply(&after, pixels, strict)?;
    Ok(Frame {
        bounds: area,
        bgra: pixels,
    })
}

fn read<'a>(
    capture: &CaptureService,
    hwnd: u64,
    area: Rect,
    pixels: &'a mut Vec<u8>,
) -> Result<Frame<'a>, String> {
    let (bounds, ..) = capture.masked_bgra(area, hwnd, false, pixels)?;
    Ok(Frame {
        bounds,
        bgra: pixels,
    })
}

enum Matcher {
    Visual(Detector),
    Accessible(Signature),
}

#[derive(Debug, PartialEq, Eq)]
enum Seen {
    Missing,
    Ambiguous,
    One(Rect),
}

fn unique(rects: &[Rect]) -> Seen {
    match rects {
        [] => Seen::Missing,
        [rect] => Seen::One(*rect),
        _ => Seen::Ambiguous,
    }
}

fn select_control(identity: &Identity, controls: &[UiElementDto], incomplete: bool) -> Seen {
    if incomplete {
        return Seen::Ambiguous;
    }
    let mut matches = controls.iter().filter(|e| identity.matches(e));
    match (matches.next(), matches.next()) {
        (Some(el), None) => Seen::One(el.rect),
        (None, None) => Seen::Missing,
        _ => Seen::Ambiguous,
    }
}

struct Watch {
    matcher: Matcher,
    changes: Changes,
    latched: Option<Rect>,
}

impl Watch {
    fn observe(
        &mut self,
        frame: &Frame,
        rule: &Rule,
        controls: impl FnOnce(&Identity) -> Result<Seen, String>,
        verify: bool,
    ) -> Result<Option<Rect>, String> {
        let dirty = self.changes.dirty(frame);
        if !verify && dirty.is_empty() {
            return Ok(None);
        }
        let seen = match &mut self.matcher {
            Matcher::Visual(detector) => unique(detector.observe(frame, &dirty)),
            Matcher::Accessible(template) => {
                match controls(rule.element.as_ref().ok_or("missing control")?)? {
                    Seen::One(rect) if !template.matches(frame, rect, rule.threshold) => {
                        Seen::Missing
                    }
                    other => other,
                }
            }
        };
        match seen {
            Seen::Ambiguous => Ok(None),
            Seen::Missing => {
                self.latched = None;
                Ok(None)
            }
            Seen::One(rect) if self.latched.is_some_and(|last| nearby(last, rect)) => {
                // Animation and unrelated paints never retrigger a held target.
                self.latched = Some(rect);
                Ok(None)
            }
            Seen::One(rect) => Ok(Some(rect)),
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
            | "ui automation unavailable"
            | "BitBlt failed" => (),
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
    let mut area = intersection(
        window,
        Rect {
            x: monitor.x,
            y: monitor.y,
            width: monitor.width,
            height: monitor.height,
        },
    )?;
    if !contains(area, rule.crop) {
        return Err("target outside window".into());
    }
    let uia = UiaService::new();
    let original = hit_test(&uia, &rule, center(rule.crop))?;
    if let Some(identity) = &rule.element {
        if !identity.matches(&original) || original.rect != rule.crop {
            return Err("control changed".into());
        }
    } else {
        // A visual rule is confined to the same large drawing surface. An
        // interactive child, popup or different accessibility host ends it.
        if !matches!(original.control_type.as_str(), "document" | "unknown")
            || original.rect.width < rule.crop.width * 2
            || original.rect.height < rule.crop.height * 2
        {
            return Err("expected a drawing surface".into());
        }
        area = intersection(area, original.rect)?;
    }
    let check = || -> Result<(), String> {
        check_foreground(&rule, guard, gen)?;
        if window_bounds(rule.hwnd)? != window {
            return Err("window moved".into());
        }
        Ok(())
    };
    check()?;
    let mut pixels = Vec::new();
    let seed = read(capture, rule.hwnd, area, &mut pixels)?;
    area = seed.bounds;
    if !contains(area, rule.crop) || !seed.agrees(rule.crop, &rule.proof) {
        return Err("approved crop changed".into());
    }
    let matcher = if rule.element.is_some() {
        Matcher::Accessible(Signature::new(&seed, rule.crop))
    } else {
        Matcher::Visual(Detector::ground(&seed, rule.crop, rule.threshold)?)
    };
    let mut watch = Watch {
        matcher,
        changes: Changes::default(),
        latched: None,
    };
    let controls = |identity: &Identity| {
        // The ranked find result drops the truncation flag. Require an exact
        // match in a complete list, including during the post-hover check.
        let list = uia.list_elements(Some(rule.hwnd as i64), Some(200), Some(60), false)?;
        Ok(select_control(
            identity,
            &list.elements,
            list.truncated || list.timed_out || list.hwnd as u64 != rule.hwnd,
        ))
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
        let frame = poll(capture, &monitors, rule.monitor, rule.hwnd, area, &mut pixels)?;
        if let Some(proposed) = watch.observe(&frame, &rule, controls, false)? {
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
            let hit = inspect(point)?;
            let control = rule.element.as_ref().map(controls).transpose()?;
            check()?;
            let verified = Instant::now();
            let frame = read(capture, rule.hwnd, area, &mut pixels)?;
            if frame.bounds != area {
                return Err("window moved".into());
            }
            let fresh = watch.observe(
                &frame,
                &rule,
                |_| control.ok_or_else(|| "missing control".into()),
                true,
            )?;
            return watch.issue(proposed, fresh, |current| {
                let (hit, token) = if point == current {
                    hit
                } else {
                    inspect(current)?
                };
                if let Some(identity) = &rule.element {
                    if !identity.matches(&hit) || Some(hit.rect) != fresh {
                        return Err("control changed".into());
                    }
                } else if !same_surface(&original, &hit) {
                    return Err("surface changed".into());
                }
                check()?;
                hit_window(rule.hwnd, current)?;
                let proof = ticket(verified);
                click(
                    current.0,
                    current.1,
                    None,
                    1,
                    CursorSpeed::Instant,
                    &Action {
                        guard,
                        ticket: &proof,
                        target_token: Some(token),
                    },
                )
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
