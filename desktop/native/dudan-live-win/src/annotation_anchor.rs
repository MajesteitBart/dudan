//! Only the worker owns UIA references. The overlay never waits for a provider, and
//! dropping a mark invalidates even a late reply from its previous provider.
use std::collections::HashMap;
use std::sync::{mpsc, Arc, Mutex, Weak};
use std::thread;
use std::time::{Duration, Instant};

use windows::Win32::Foundation::POINT;
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};
use windows::Win32::UI::Accessibility::{
    IUIAutomation, IUIAutomationCacheRequest, IUIAutomationElement, UIA_E_ELEMENTNOTAVAILABLE,
};
use windows::Win32::UI::WindowsAndMessaging::{GetAncestor, WindowFromPoint, GA_ROOT};

use super::{query_window_anchor_state, WindowAnchorState};
use crate::protocol::{AnnotationDto, AnnotationElement, RectDto};
use crate::uia;

const POLL: Duration = Duration::from_millis(25);
const STABLE_POLL: Duration = Duration::from_millis(150);
// Allow the same provider delay beyond either scheduled refresh. A stable mark
// must not blink out between the old 100 ms stale limit and the next sample.
const GRACE: Duration = Duration::from_millis(75);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum Position {
    Visible(RectDto),
    Hidden,
    Gone,
}

#[derive(Clone, Copy)]
struct Sample {
    window: WindowAnchorState,
    position: Position,
    next: Instant,
}

impl Sample {
    fn updated(
        previous: Option<Self>,
        at: Instant,
        window: WindowAnchorState,
        position: Position,
    ) -> Self {
        let stable = previous.is_some_and(|p| p.window == window && p.position == position);
        Self {
            window,
            position,
            next: at + if stable { STABLE_POLL } else { POLL },
        }
    }

    fn due(self, now: Instant, window: WindowAnchorState) -> bool {
        now >= self.next || self.window != window
    }

    fn verified(self, rect: RectDto) -> bool {
        self.position == Position::Visible(rect)
    }
}

#[derive(Clone, Debug)]
pub(super) struct Observation(Arc<Mutex<(Instant, Position)>>);

impl Observation {
    pub(super) fn read(&self, now: Instant) -> Position {
        let Ok(value) = self.0.try_lock() else {
            return Position::Hidden;
        };
        match value.1 {
            Position::Visible(_) if now > value.0 => Position::Hidden,
            state => state,
        }
    }
}

struct Target {
    previous: Option<Sample>,
    owner: u32,
    hwnd: i64,
    expected: AnnotationElement,
    initial: RectDto,
    output: Weak<Mutex<(Instant, Position)>>,
}

pub(super) struct Tracker(mpsc::SyncSender<Target>);

impl Tracker {
    pub(super) fn start() -> Self {
        let (tx, rx) = mpsc::sync_channel(super::MAX_ANNOTATIONS);
        let _ = thread::Builder::new()
            .name("dudan-annotation-bounds".into())
            .spawn(move || unsafe {
                if CoInitializeEx(None, COINIT_MULTITHREADED).is_ok() {
                    track(rx);
                    CoUninitialize();
                }
            });
        Self(tx)
    }

    pub(super) fn bind(
        &self,
        dto: &AnnotationDto,
        owner: u32,
        expected: &AnnotationElement,
    ) -> Observation {
        let result = Observation(Arc::new(Mutex::new((Instant::now(), Position::Hidden))));
        let target = Target {
            previous: None,
            owner,
            hwnd: dto.anchor_hwnd.unwrap_or_default(),
            expected: expected.clone(),
            initial: RectDto {
                x: dto.x,
                y: dto.y,
                width: dto.w,
                height: dto.h,
            },
            output: Arc::downgrade(&result.0),
        };
        if self.0.try_send(target).is_err() {
            result.0.lock().unwrap().1 = Position::Gone;
        }
        result
    }
}

unsafe fn track(rx: mpsc::Receiver<Target>) {
    let Some(auto) = uia::create_automation() else {
        return;
    };
    let Ok(request) = uia::build_cache_request(&auto) else {
        return;
    };
    let mut active: Vec<(Target, Option<IUIAutomationElement>)> = Vec::new();
    let mut windows = HashMap::new();
    let mut next = Instant::now();
    loop {
        if active.is_empty() {
            let Ok(target) = rx.recv() else { return };
            active.push((target, None));
        } else {
            match rx.recv_timeout(next.saturating_duration_since(Instant::now())) {
                Ok(target) => active.push((target, None)),
                Err(mpsc::RecvTimeoutError::Disconnected) => return,
                Err(mpsc::RecvTimeoutError::Timeout) => (),
            }
        }
        active.extend(rx.try_iter().map(|t| (t, None)));
        next = Instant::now() + POLL;
        // A cheap window check wakes only the affected controls during a move.
        // Another target moving or binding must not accelerate idle UIA providers.
        windows.clear();
        active.retain_mut(|(target, element)| {
            if target.output.strong_count() == 0 {
                return false;
            }
            let window = *windows
                .entry(target.hwnd)
                .or_insert_with(|| query_window_anchor_state(target.hwnd));
            let at = Instant::now();
            if target
                .previous
                .is_some_and(|sample| !sample.due(at, window))
            {
                return true;
            }
            let position = observe(&auto, &request, target, element, window);
            let sample = Sample::updated(target.previous, at, window, position);
            target.previous = Some(sample);
            let Some(output) = target.output.upgrade() else {
                return false;
            };
            *output.lock().unwrap() = (sample.next + GRACE, position);
            position != Position::Gone
        });
    }
}

fn center(rect: RectDto) -> POINT {
    POINT {
        x: rect.x.saturating_add(rect.width / 2),
        y: rect.y.saturating_add(rect.height / 2),
    }
}

fn exposed(rect: RectDto, mut belongs_to_window: impl FnMut(POINT) -> bool) -> bool {
    if !belongs_to_window(center(rect)) {
        return false;
    }
    if rect.width <= 1 || rect.height <= 1 {
        return true;
    }
    let right = rect.x.saturating_add(rect.width - 1);
    let bottom = rect.y.saturating_add(rect.height - 1);
    let dx = (rect.width / 4).min(4);
    let dy = (rect.height / 4).min(4);
    [rect.x.saturating_add(dx), right.saturating_sub(dx)]
        .into_iter()
        .all(|x| {
            [rect.y.saturating_add(dy), bottom.saturating_sub(dy)]
                .into_iter()
                .all(|y| belongs_to_window(POINT { x, y }))
        })
}

pub(super) unsafe fn uncovered(hwnd: i64, rect: RectDto) -> bool {
    exposed(rect, |point| {
        let hit = WindowFromPoint(point);
        !hit.0.is_null() && GetAncestor(hit, GA_ROOT).0 as i64 == hwnd
    })
}

unsafe fn bounds(element: &IUIAutomationElement) -> Option<RectDto> {
    let rect = element.CachedBoundingRectangle().ok()?;
    Some(RectDto {
        x: rect.left,
        y: rect.top,
        width: rect.right.checked_sub(rect.left)?,
        height: rect.bottom.checked_sub(rect.top)?,
    })
}

unsafe fn matches(element: &IUIAutomationElement, expected: &AnnotationElement) -> bool {
    element
        .CachedControlType()
        .ok()
        .and_then(uia::control_type_label)
        == Some(expected.control_type.as_str())
        && element
            .CachedName()
            .is_ok_and(|name| uia::clean_element_name(&name.to_string()) == expected.name)
}

// A nested text or icon can own the hit. Only accept the exact control, never a
// new same-name search after a scroll, reorder or virtualized row replacement.
unsafe fn hit_control(
    auto: &IUIAutomation,
    request: &IUIAutomationCacheRequest,
    target: &Target,
    rect: RectDto,
    bound: Option<&IUIAutomationElement>,
) -> Option<IUIAutomationElement> {
    let mut hit = auto
        .ElementFromPointBuildCache(center(rect), request)
        .ok()?;
    for _ in 0..5 {
        if let Ok(native) = hit.CachedNativeWindowHandle() {
            if !native.0.is_null() && GetAncestor(native, GA_ROOT).0 as i64 != target.hwnd {
                return None;
            }
        }
        if bounds(&hit) == Some(rect)
            && matches(&hit, &target.expected)
            && bound.is_none_or(|old| auto.CompareElements(old, &hit).is_ok_and(|b| b.as_bool()))
        {
            return Some(hit);
        }
        hit = auto
            .ControlViewWalker()
            .ok()?
            .GetParentElementBuildCache(&hit, request)
            .ok()?;
    }
    None
}

// Only the UIA identity check can be reused. A different window can cover
// the same control without changing its bounds or its UIA offscreen flag.
fn bound_position(
    previous: Option<Sample>,
    rect: RectDto,
    uncovered: impl FnOnce() -> bool,
    same_control: impl FnOnce() -> bool,
) -> Position {
    if rect.width <= 0 || rect.height <= 0 || !uncovered() {
        return Position::Hidden;
    }
    if previous.is_some_and(|sample| sample.verified(rect)) || same_control() {
        Position::Visible(rect)
    } else {
        Position::Hidden
    }
}

unsafe fn observe(
    auto: &IUIAutomation,
    request: &IUIAutomationCacheRequest,
    target: &Target,
    bound: &mut Option<IUIAutomationElement>,
    window: WindowAnchorState,
) -> Position {
    if !window.exists || window.owner != target.owner {
        return Position::Gone;
    }
    if !window.visible || window.minimized {
        return Position::Hidden;
    }
    if let Some(old) = bound.as_ref() {
        let updated = match old.BuildUpdatedCache(request) {
            Ok(element) => element,
            Err(e) if e.code().0 as u32 == UIA_E_ELEMENTNOTAVAILABLE => return Position::Gone,
            Err(_) => return Position::Hidden,
        };
        if !updated.CachedIsOffscreen().is_ok_and(|v| !v.as_bool()) {
            return Position::Hidden;
        }
        if !matches(&updated, &target.expected) {
            return Position::Gone;
        }
        let Some(rect) = bounds(&updated) else {
            return Position::Hidden;
        };
        return bound_position(
            target.previous,
            rect,
            || uncovered(target.hwnd, rect),
            || hit_control(auto, request, target, rect, Some(old)).is_some(),
        );
    }
    if !uncovered(target.hwnd, target.initial) {
        return Position::Hidden;
    }
    let Some(hit) = hit_control(auto, request, target, target.initial, None) else {
        return Position::Gone;
    };
    if !hit.CachedIsOffscreen().is_ok_and(|value| !value.as_bool()) {
        return Position::Hidden;
    }
    *bound = Some(hit);
    Position::Visible(target.initial)
}

pub(super) fn window_bounds(dto: &AnnotationDto, window: WindowAnchorState) -> Option<RectDto> {
    if !window.exists || !window.visible || window.minimized {
        return None;
    }
    let scale = |offset: i32, original: Option<i32>, size: i32| -> Option<i32> {
        match original {
            Some(original) if original > 0 && size > 0 => {
                i32::try_from(i64::from(offset) * i64::from(size) / i64::from(original)).ok()
            }
            Some(_) => None,
            None => Some(offset),
        }
    };
    let width = window.right.checked_sub(window.left)?;
    let height = window.bottom.checked_sub(window.top)?;
    Some(RectDto {
        x: window
            .left
            .checked_add(scale(dto.rel_x?, dto.anchor_width, width)?)?,
        y: window
            .top
            .checked_add(scale(dto.rel_y?, dto.anchor_height, height)?)?,
        width: scale(dto.w, dto.anchor_width, width)?,
        height: scale(dto.h, dto.anchor_height, height)?,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_covering_window_at_the_center_or_edge_hides_the_mark() {
        let rect = RectDto {
            x: -800,
            y: 120,
            width: 400,
            height: 50,
        };
        assert!(exposed(rect, |_| true));
        assert!(!exposed(rect, |p| p.x != -600));
        assert!(!exposed(rect, |p| p.x < -420));
        assert!(exposed(
            RectDto {
                width: 0,
                height: 0,
                ..rect
            },
            |p| p.x == -800 && p.y == 120
        ));
    }

    fn window() -> WindowAnchorState {
        WindowAnchorState {
            owner: 1,
            exists: true,
            visible: true,
            minimized: false,
            left: 10,
            top: 20,
            right: 900,
            bottom: 700,
        }
    }

    #[test]
    fn stationary_control_is_hidden_when_another_window_covers_it() {
        let rect = RectDto {
            x: 45,
            y: 80,
            width: 120,
            height: 32,
        };
        let visible = Position::Visible(rect);
        let previous = Sample::updated(None, Instant::now(), window(), visible);
        let stable = Sample::updated(Some(previous), previous.next, window(), visible);
        let no_hit_test = || panic!("a stable control should not require a UIA hit test");
        assert_eq!(
            bound_position(Some(stable), rect, || true, no_hit_test),
            visible
        );
        let covered = bound_position(Some(stable), rect, || false, no_hit_test);
        assert_eq!(covered, Position::Hidden);
        let hidden = Sample::updated(Some(stable), stable.next, window(), covered);
        assert_eq!(
            bound_position(Some(hidden), rect, || true, || false),
            Position::Hidden
        );
        assert_eq!(
            bound_position(Some(hidden), rect, || true, || true),
            visible
        );
    }

    #[test]
    fn stable_controls_back_off_independently_until_the_control_or_window_moves() {
        let start = Instant::now();
        let window = window();
        let rect = RectDto {
            x: 45,
            y: 80,
            width: 120,
            height: 32,
        };
        let visible = Position::Visible(rect);
        let first = Sample::updated(None, start, window, visible);
        assert_eq!(first.next - start, Duration::from_millis(25));
        let steady = Sample::updated(Some(first), first.next, window, visible);
        assert_eq!(steady.next - first.next, Duration::from_millis(150));
        assert!(steady.verified(rect));
        let observed = Observation(Arc::new(Mutex::new((steady.next + GRACE, visible))));
        for tick in 1..6 {
            let at = first.next + tick * POLL;
            assert!(!steady.due(at, window));
            assert_eq!(observed.read(at), visible);
        }
        assert!(steady.due(steady.next, window));
        assert_eq!(observed.read(steady.next + GRACE + POLL), Position::Hidden);
        let moved = WindowAnchorState {
            left: 50,
            right: 940,
            ..window
        };
        let at = first.next + POLL;
        assert!(steady.due(at, moved));
        assert_eq!(
            Sample::updated(Some(steady), at, moved, visible).next,
            at + POLL
        );
        let scrolled = RectDto { y: 48, ..rect };
        assert!(!steady.verified(scrolled));
        let changed = Sample::updated(
            Some(steady),
            steady.next,
            window,
            Position::Visible(scrolled),
        );
        assert_eq!(changed.next, steady.next + POLL);
        let hidden = Sample::updated(Some(changed), changed.next, window, Position::Hidden);
        assert!(!hidden.verified(scrolled));
    }

    #[test]
    fn stale_provider_results_hide_and_removed_observations_cannot_be_revived() {
        let start = Instant::now();
        let rect = RectDto {
            x: -1130,
            y: 430,
            width: 145,
            height: 25,
        };
        let observed = Observation(Arc::new(Mutex::new((
            start + POLL + GRACE,
            Position::Visible(rect),
        ))));
        let pending_reply = Arc::downgrade(&observed.0);
        assert_eq!(observed.read(start + POLL), Position::Visible(rect));
        assert_eq!(observed.read(start + POLL + GRACE + POLL), Position::Hidden);
        *observed.0.lock().unwrap() = (start + POLL + GRACE + POLL, Position::Gone);
        assert_eq!(observed.read(start + POLL + GRACE + POLL), Position::Gone);
        drop(observed);
        assert!(pending_reply.upgrade().is_none());
    }
}
