use super::*;

fn window(id: u64, pid: u32, bounds: Bounds) -> Window {
    Window {
        id,
        root: id,
        pid,
        bounds,
        visible_frame: bounds,
        private: false,
        desktop: false,
        ex_style: 0,
        cloaked: false,
    }
}

fn pixels(before: &Mask, after: &Mask) -> impl Fn(i32, i32) -> u8 {
    let area = before.crop();
    let mut image = vec![231; (area.width * area.height * 4) as usize];
    before.apply(after, &mut image, false).unwrap();
    move |x, y| image[(((y - area.y) * area.width + x - area.x) * 4) as usize]
}

#[test]
fn packaged_app_frame_host_can_uncloak_without_exposing_the_desktop() {
    let display = Bounds(0, 0, 900, 600);
    let mut rows = [window(7, 21, Bounds(30, 30, 600, 500)), window(8, 24, display)];
    rows[0].cloaked = true;
    let mut stream = crate::capture::CaptureFailures::default();
    let mut planner = crate::capture::CaptureFailures::default();
    let start = std::time::Instant::now();
    for ms in [0, 80, 160, 240, 320, 400] {
        let now = start + std::time::Duration::from_millis(ms);
        let reason = Mask::plan(display, 7, &rows, false).unwrap_err();
        assert_eq!(reason, UNAVAILABLE);
        assert_eq!(stream.classify(reason, now), TRANSIENT);
        assert_eq!(planner.classify(reason, now), TRANSIENT);
    }
    rows[0].cloaked = false;
    let visible = Mask::plan(display, 7, &rows, false).unwrap();
    assert_eq!(visible.crop, rows[0].visible_frame);
}

#[test]
fn task_dialog_and_parent_survive_but_gaps_unowned_documents_and_overlays_do_not() {
    let area = Bounds(-1920, -180, 0, 900);
    let parent = window(1, 21, Bounds(-1200, -80, -400, 800));
    let mut dialog = window(2, 21, Bounds(-600, 0, -100, 440));
    dialog.root = 1;
    let sibling = window(3, 21, Bounds(-1120, 125, -770, 350));
    let mut toast = window(4, 91, Bounds(-500, 300, -20, 485));
    toast.private = notification_surface("Windows.UI.Core.CoreWindow");
    let mut tool = window(5, 65, Bounds(-890, 650, -760, 720));
    tool.ex_style = WS_EX_TOOLWINDOW.0;
    tool.root = 1; // a foreign owner link must not convey permission
    let behind = window(6, 90, area);
    let mask = Mask::plan(
        area,
        2,
        &[toast, tool, dialog, sibling, parent, behind],
        false,
    )
    .unwrap();
    assert_eq!(mask.crop, Bounds(-1200, -80, -100, 800));
    let sample = pixels(&mask, &mask);
    assert_eq!(sample(-200, 125), 231);
    assert_eq!(sample(-1100, 640), 231);
    for (x, y) in [
        (-200, 647),
        (-1000, 150),
        (-200, 320),
        (-820, 660),
        (-1200, -80),
    ] {
        assert_eq!(sample(x, y), 0);
    }
}

#[test]
fn shell_panels_are_distinct_from_tooltips_and_toasts_and_never_grant_a_frame() {
    let display = Bounds(0, 0, 600, 400);
    for class in [
        "Windows.UI.Core.CoreWindow",
        "Shell_TrayWnd",
        "TaskSwitcherWnd",
        "MultitaskingViewFrame",
        "ControlCenterWindow",
        "NotificationCenterWindow",
    ] {
        assert!(system_panel(class));
        let mut panel = window(1, 21, display);
        panel.private = notification_surface(class);
        for whole in [false, true] {
            assert!(Mask::plan(display, 1, std::slice::from_ref(&panel), whole).is_err());
        }
    }
    for class in ["ToastWnd", "tooltips_class32"] {
        assert!(!system_panel(class));
        assert!(notification_surface(class));
    }
}

#[test]
fn full_monitor_still_hides_shell_and_other_process_tools() {
    let area = Bounds(0, 0, 600, 400);
    let task = window(1, 11, Bounds(0, 0, 200, 400));
    let unrelated = window(2, 22, Bounds(200, 0, 600, 400));
    let mut center = window(3, 11, Bounds(480, 0, 600, 400));
    center.private = notification_surface("ActionCenterWindow");
    center.root = task.id;
    let mut tool = window(4, 42, Bounds(120, 110, 180, 180));
    tool.ex_style = WS_EX_TOOLWINDOW.0;
    let rows = [center, tool, task, unrelated];
    let mask = Mask::plan(area, 1, &rows, true).unwrap();
    let sample = pixels(&mask, &mask);
    assert_eq!(mask.crop, area);
    assert_eq!(sample(330, 100), 231);
    assert_eq!(sample(500, 100), 0);
    assert_eq!(sample(160, 160), 0);
    assert!(Mask::plan(area, 3, &rows, true).is_err());
    assert!(notification_surface("ToastWnd"));
    assert!(notification_surface("NotificationCenterWindow"));
}

#[test]
fn nonactivating_completion_popup_over_fullscreen_backdrop_is_never_shared() {
    let display = Bounds(-1920, 0, 0, 1080);
    let backdrop = window(1, 21, display);
    // A custom surface on every virtual desktop has no Windows toast class
    // and no focus. Only a portion of the popup overlaps this monitor.
    let mut popup = window(2, 45, Bounds(-400, 900, 20, 1070));
    popup.ex_style = WS_EX_TOPMOST.0 | WS_EX_NOACTIVATE.0;
    let rows = [popup, backdrop];
    for whole in [false, true] {
        let mask = Mask::plan(display, 1, &rows, whole).unwrap();
        let sample = pixels(&mask, &mask);
        assert_eq!(sample(-960, 540), 231);
        assert_eq!(sample(-300, 920), 0);
        assert_eq!(sample(-1, 920), 0);
    }
}

#[test]
fn translucent_task_cannot_reveal_a_private_window_below_it() {
    let display = Bounds(0, 0, 600, 400);
    let mut task = window(1, 21, Bounds(20, 20, 500, 380));
    let mut private = window(2, 73, Bounds(100, 100, 300, 240));
    private.private = true;
    let mut backing = window(3, 21, task.bounds);
    backing.root = task.id;
    for (style, expected) in [
        (0, 231),
        (WS_EX_TOPMOST.0, 231),
        (WS_EX_TOOLWINDOW.0, 231),
        (WS_EX_LAYERED.0, 0),
        (WS_EX_TRANSPARENT.0, 0),
        (WS_EX_LAYERED.0 | WS_EX_TOPMOST.0, 0),
    ] {
        task.ex_style = style;
        let rows = [task.clone(), private.clone(), backing.clone()];
        let mask = Mask::plan(display, task.id, &rows, false).unwrap();
        let sample = pixels(&mask, &mask);
        assert_eq!(sample(410, 160), 231); // opaque task backing
        assert_eq!(sample(180, 160), expected, "style {style:#x}");
    }
}

#[test]
fn layered_task_over_only_the_desktop_keeps_its_interior_visible() {
    let display = Bounds(0, 0, 600, 400);
    let mut task = window(1, 21, Bounds(20, 20, 500, 380));
    task.ex_style = WS_EX_LAYERED.0;
    let mut desktop = window(2, 73, display);
    desktop.desktop = true;
    let rows = [task, desktop];
    let mask = Mask::plan(display, 1, &rows, false).unwrap();
    assert_eq!(mask.crop, rows[0].visible_frame);
    let sample = pixels(&mask, &mask);
    assert_eq!(sample(180, 160), 231);
    assert_eq!(sample(20, 20), 0); // rounded corner
}

#[test]
fn translucent_task_masks_unrelated_and_private_owned_windows_below_it() {
    let display = Bounds(0, 0, 600, 400);
    let mut task = window(1, 21, display);
    task.ex_style = WS_EX_TRANSPARENT.0;
    let unrelated = window(2, 21, Bounds(100, 100, 200, 200));
    let mut private = window(3, 21, Bounds(400, 100, 500, 200));
    private.root = task.id;
    private.private = true;
    let mask = Mask::plan(display, 1, &[task, unrelated, private], false).unwrap();
    let sample = pixels(&mask, &mask);
    assert_eq!(sample(91, 150), 231);
    assert_eq!(sample(92, 150), 0); // same eight-pixel margin as an overlay
    assert_eq!(sample(150, 150), 0);
    assert_eq!(sample(300, 150), 231);
    assert_eq!(sample(450, 150), 0);
}

#[test]
fn layered_task_and_owned_dialog_remain_visible_but_foreign_overlays_do_not() {
    let display = Bounds(0, 0, 600, 400);
    for style in [WS_EX_LAYERED.0, WS_EX_TRANSPARENT.0] {
        let mut task = window(1, 21, Bounds(20, 20, 380, 380));
        task.ex_style = style;
        let mut dialog = window(2, 21, Bounds(280, 80, 510, 230));
        dialog.root = task.id;
        dialog.ex_style = style;
        let mut foreign = window(3, 73, Bounds(100, 160, 340, 310));
        foreign.ex_style = style;
        let rows = [foreign, dialog, task];
        for focus in [1, 2] {
            for whole in [false, true] {
                let mask = Mask::plan(display, focus, &rows, whole).unwrap();
                let sample = pixels(&mask, &mask);
                assert_eq!(sample(70, 90), 231);
                assert_eq!(sample(420, 160), 231);
                assert_eq!(sample(200, 190), 0);
                assert_eq!(sample(310, 190), 0);
            }
        }
    }
}

#[test]
fn desktop_focus_does_not_authorize_a_monitor_view() {
    let display = Bounds(0, 0, 500, 300);
    let mut desktop = window(1, 21, display);
    desktop.desktop = true;
    let rows = [window(2, 31, Bounds(200, 0, 500, 300)), desktop];
    let task = Mask::plan(display, 1, &rows, false).unwrap();
    assert_eq!(pixels(&task, &task)(100, 160), 0);
    assert_eq!(pixels(&task, &task)(300, 160), 0);
    let whole = Mask::plan(display, 1, &rows, true).unwrap();
    assert_eq!(pixels(&whole, &whole)(300, 160), 231);
}

#[test]
fn changing_masks_cover_both_moments_or_refuse_in_strict_mode() {
    let area = Bounds(0, 0, 500, 500);
    let task = window(1, 11, area);
    let popup = window(2, 33, Bounds(200, 220, 420, 400));
    let before = Mask::plan(area, 1, &[popup, task.clone()], false).unwrap();
    let after = Mask::plan(area, 1, &[task], false).unwrap();
    assert_eq!(pixels(&before, &after)(288, 280), 0);
    assert_eq!(pixels(&after, &before)(288, 280), 0);
    assert!(before
        .apply(&after, &mut vec![1; 500 * 500 * 4], true)
        .is_err());
    assert!(after.apply(&after, &mut [1; 4], false).is_err());
    let moved = Mask::plan(area, 1, &[window(1, 11, Bounds(5, 5, 500, 500))], false).unwrap();
    assert!(after
        .apply(&moved, &mut vec![1; 500 * 500 * 4], false)
        .is_err());
}

#[test]
fn negative_origins_and_cloaking_do_not_grant_another_display() {
    let task = window(1, 11, Bounds(-900, -20, 200, 700));
    let left = Bounds(-1000, -200, 0, 800);
    let right = Bounds(0, 0, 1400, 800);
    let mut hidden = window(2, 11, left);
    hidden.root = 1;
    hidden.cloaked = true;
    let rows = [hidden, task];
    assert!(Mask::plan(left, 2, &rows, false).is_err());
    assert!(Mask::plan(left, 99, &rows, false).is_err());
    assert_eq!(
        Mask::plan(left, 1, &rows, false).unwrap().crop,
        Bounds(-900, -20, 0, 700)
    );
    assert_eq!(
        Mask::plan(right, 1, &rows, false).unwrap().crop,
        Bounds(0, 0, 200, 700)
    );
    let other = Mask::plan(Bounds(1400, 0, 2000, 700), 1, &rows, false).unwrap();
    assert_eq!(pixels(&other, &other)(1900, 450), 0);
}
