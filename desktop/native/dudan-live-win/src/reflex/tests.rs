use super::*;
use crate::protocol::Envelope;

#[test]
fn transient_observations_skip_only_the_candidate() {
    let mut clicks = 0;
    record_candidate(&mut clicks, Ok(true)).unwrap();
    let timeout = ValidateUiElementResult {
        hwnd: 42,
        valid: false,
        element: None,
        reason: Some("timed_out".into()),
        uia_ms: 80,
        capture_ms: 80,
    };
    assert_eq!(
        verified_hit(43, timeout.clone()).unwrap_err(),
        "target covered"
    );
    let candidate = verified_hit(42, timeout).map(|_| panic!("unverified click"));
    record_candidate(&mut clicks, candidate).unwrap();
    for reason in [
        "uia worker unavailable",
        "ui automation unavailable",
        "BitBlt failed",
    ] {
        record_candidate(&mut clicks, Err(reason.into())).unwrap();
    }
    record_candidate(&mut clicks, Ok(false)).unwrap();
    record_candidate(&mut clicks, Ok(true)).unwrap();
    assert_eq!(
        report(clicks, Ok("limit")),
        serde_json::json!({"clicks":2, "reason":"limit"})
    );
}

#[test]
fn safety_stops_and_uncertain_input_keep_the_count_and_reason() {
    for reason in [
        "foreground_changed",
        "target covered",
        "surface changed",
        "takeover",
        "instruction no longer owns input",
        privacy::BLOCKED,
        "partial input delivery",
    ] {
        let mut clicks = 17;
        let outcome = record_candidate(&mut clicks, Err(reason.into())).map(|_| "timeout");
        assert_eq!(
            report(clicks, outcome),
            serde_json::json!({"clicks":17, "reason":reason})
        );
    }
}

const AREA: Rect = Rect {
    x: -1280,
    y: -80,
    width: 1280,
    height: 720,
};
const INK: [u8; 3] = [48, 138, 209];
fn square(x: i32, y: i32, size: i32) -> Rect {
    Rect {
        x: AREA.x + x,
        y: AREA.y + y,
        width: size,
        height: size,
    }
}

struct Scene(Vec<u8>);
impl Scene {
    fn new() -> Self {
        Self(vec![244; (AREA.width * AREA.height) as usize * 4])
    }

    fn paint(&mut self, r: Rect, ink: [u8; 3], round: bool, ring: bool) {
        for y in 0..r.height {
            for x in 0..r.width {
                let d = ((2 * x + 1 - r.width).pow(2) + (2 * y + 1 - r.height).pow(2)) as f32;
                if round && d > (r.width * r.width) as f32 {
                    continue;
                }
                let radius = d.sqrt() / r.width as f32;
                let [red, green, blue] = if ring && (0.4..0.6).contains(&radius) {
                    [255; 3]
                } else {
                    ink
                };
                let i = ((y + r.y - AREA.y) * AREA.width + (x + r.x - AREA.x)) as usize * 4;
                self.0[i..i + 4].copy_from_slice(&[blue, green, red, 255]);
            }
        }
    }

    fn target(&mut self, r: Rect) {
        self.paint(r, INK, true, true);
    }
    fn frame(&self) -> Frame<'_> {
        Frame {
            bounds: AREA,
            bgra: &self.0,
        }
    }
}

fn fixture() -> (Rule, Watch) {
    let crop = square(40, 38, 48);
    let mut scene = Scene::new();
    scene.target(crop);
    let rule = Rule {
        hwnd: 1,
        title: "Fixture".into(),
        monitor: 0,
        crop,
        proof: vec![[0; 3]; 100],
        element: None,
        seconds: 60,
        limit: 800,
        threshold: 95,
    };
    let detector = Detector::ground(&scene.frame(), rule.crop, rule.threshold).unwrap();
    (
        rule,
        Watch {
            matcher: Matcher::Visual(detector),
            changes: Changes::default(),
            latched: None,
        },
    )
}

fn observe(watch: &mut Watch, rule: &Rule, scene: &Scene, verify: bool) -> Option<Rect> {
    watch
        .observe(
            &scene.frame(),
            rule,
            |_| panic!("unexpected tree scan"),
            verify,
        )
        .unwrap()
}

#[test]
fn unchanged_twin_outside_dirty_region_blocks_and_disappearance_cancels() {
    let (rule, mut watch) = fixture();
    let mut scene = Scene::new();
    scene.target(rule.crop);
    let one = observe(&mut watch, &rule, &scene, false).unwrap();
    let other = square(935, 63, 48);
    scene.target(other);
    let two = observe(&mut watch, &rule, &scene, true);
    assert!(!watch.issue(one, two, |_| panic!("ambiguous")).unwrap());
    scene.paint(square(1110, 400, 24), INK, false, false);
    assert_eq!(observe(&mut watch, &rule, &scene, false), None);
    scene.paint(rule.crop, [244; 3], false, false);
    assert_eq!(observe(&mut watch, &rule, &scene, false), Some(other));
    let gone = observe(&mut watch, &rule, &Scene::new(), true);
    assert!(!watch.issue(other, gone, |_| panic!("gone")).unwrap());
}

#[test]
fn tracking_never_repeats_a_held_target_or_chases_a_jump_during_validation() {
    let (rule, mut watch) = fixture();
    for x in 0..6 {
        let mut scene = Scene::new();
        let r = square(250 + x * 6, 110, 48);
        scene.target(r);
        if x == 0 {
            let one = observe(&mut watch, &rule, &scene, false).unwrap();
            let fresh = observe(&mut watch, &rule, &scene, true);
            assert!(watch.issue(one, fresh, |_| Ok(())).unwrap());
        } else {
            assert_eq!(observe(&mut watch, &rule, &scene, false), None);
        }
    }
    assert!(!watch
        .issue(rule.crop, Some(square(201, 404, 48)), |_| panic!("jump"))
        .unwrap());
}

#[test]
fn jpeg_edge_noise_is_distinct_from_a_new_color_or_marker() {
    let (rule, _) = fixture();
    let mut scene = Scene::new();
    scene.target(rule.crop);
    let frame = scene.frame();
    let mut proof: Vec<_> = frame.sample(rule.crop, 10).collect();
    for (i, p) in proof.iter_mut().enumerate() {
        if *p == INK {
            p[1] = if i % 2 == 0 { INK[1] + 88 } else { INK[1] - 88 };
        }
    }
    assert!(frame.agrees(rule.crop, &proof));
    let mut changed = Scene::new();
    changed.paint(rule.crop, [INK[0] + 60, INK[1], INK[2]], true, true);
    assert!(!changed.frame().agrees(rule.crop, &proof));
    changed.paint(rule.crop, INK, true, false);
    assert!(!changed.frame().agrees(rule.crop, &proof));
}

#[test]
fn approval_proof_and_limits_fail_closed() {
    let (mut rule, _) = fixture();
    let mut scene = Scene::new();
    scene.target(rule.crop);
    let frame = scene.frame();
    assert!(!frame.agrees(rule.crop, &rule.proof));
    rule.proof = frame.sample(rule.crop, 10).collect();
    assert!(frame.agrees(rule.crop, &rule.proof));
    assert!(!Scene::new().frame().agrees(rule.crop, &rule.proof));
    assert!(rule.validate().is_ok());
    rule.seconds = 66;
    assert!(rule.validate().is_err());
    rule.seconds = 60;
    rule.limit = 0;
    assert!(rule.validate().is_err());
    rule.limit = 2;
    rule.threshold = 45;
    assert!(rule.validate().is_err());
    rule.threshold = 95;
    rule.element = Some(Identity {
        name: "Send".into(),
        role: "button".into(),
    });
    assert!(rule.validate().is_err());
    assert!(serde_json::from_str::<Envelope>(r#"{"cmd":"reflex","rule":{"hwnd":1,"title":"fixture","monitor":0,"crop":{"x":2,"y":3,"width":20,"height":20},"proof":[],"seconds":1,"limit":1,"threshold":95,"text":"no"}} "#).is_err());
}

#[test]
fn accessibility_requires_one_exact_control_and_a_complete_tree() {
    let identity = Identity {
        name: "Option".into(),
        role: "listitem".into(),
    };
    let rect = square(0, 0, 40);
    let item = UiElementDto {
        layer: 0,
        ancestor: String::new(),
        dialog: String::new(),
        runtime_id: None,
        id: 1,
        hwnd: 10,
        name: identity.name.clone(),
        control_type: identity.role.clone(),
        rect,
        center_x: 0,
        center_y: 0,
        focused: false,
    };
    assert_eq!(
        select_control(&identity, std::slice::from_ref(&item), false),
        Seen::One(rect)
    );
    assert_eq!(
        select_control(&identity, std::slice::from_ref(&item), true),
        Seen::Ambiguous
    );
    assert_eq!(
        select_control(&identity, &[item.clone(), item.clone()], false),
        Seen::Ambiguous
    );
    assert_eq!(
        select_control(
            &identity,
            &[UiElementDto {
                name: "Option B".into(),
                ..item
            }],
            false
        ),
        Seen::Missing
    );
}

#[test]
fn a_more_permissive_color_threshold_is_explicit() {
    let mut scene = Scene::new();
    let crop = square(0, 0, 36);
    scene.target(crop);
    let signature = Signature::new(&scene.frame(), crop);
    scene.paint(crop, [51, 138, 209], true, true);
    assert!(!signature.matches(&scene.frame(), crop, 100));
    assert!(signature.matches(&scene.frame(), crop, 95));
}

#[test]
fn synthetic_reaction() {
    let (rule, mut watch) = fixture();
    let mut detection = Vec::new();
    let mut reaction = Vec::new();
    let mut false_clicks = 0;
    let mut misses = 0;
    let mut expected = 0;
    let mut skipped = 0;
    let count = if cfg!(debug_assertions) { 20 } else { 500 };
    let mut scene = Scene::new();
    for i in 0..count {
        scene.0.fill(244);
        let r = square(10 + (i * 419) % 970, 12 + (i * 251) % 635, 48);
        let next = Rect { x: r.x + 3, ..r };
        let twin = square(1140, 607, 48);
        let mode = i % 10;
        scene.paint(square(1100, 10, 48), INK, true, false);
        scene.paint(square(1100, 120, 48), INK, false, true);
        scene.paint(square(1100, 230, 60), INK, true, true);
        scene.paint(square(1100, 340, 48), [89, 140, 183], true, true);
        if mode != 0 {
            scene.target(r);
        }
        if mode == 1 {
            scene.target(twin);
        }
        let mut fresh = Scene(scene.0.clone());
        fresh.paint(r, [244; 3], false, false);
        if mode > 2 {
            fresh.target(next);
        }
        if mode == 3 {
            fresh.target(twin);
        }
        let eligible = mode >= 4;
        if eligible {
            expected += 1;
        }
        let started = Instant::now();
        let proposal = observe(&mut watch, &rule, &scene, false);
        detection.push(started.elapsed().as_secs_f64() * 1000.);
        let mut sent = false;
        if let Some(proposal) = proposal {
            let verified = Instant::now();
            let current = observe(&mut watch, &rule, &fresh, true);
            detection.push(verified.elapsed().as_secs_f64() * 1000.);
            watch
                .issue(proposal, current, |point| {
                    reaction.push(started.elapsed().as_secs_f64() * 1000.);
                    sent = true;
                    if !eligible || point != center(next) {
                        false_clicks += 1;
                    }
                    Ok(())
                })
                .unwrap();
        }
        if !sent && eligible {
            misses += 1;
        }
        if !sent && !eligible {
            skipped += 1;
        }
    }
    println!("scenes={count} eligible={expected} correct_refusals={skipped} false_clicks={false_clicks} misses={misses}");
    for (name, mut samples) in [("detection", detection), ("frame_to_command", reaction)] {
        samples.sort_by(f64::total_cmp);
        let n = samples.len();
        assert!(n > 0);
        println!(
            "{name} n={n} mean={:.3} median={:.3} p95={:.3} ms",
            samples.iter().sum::<f64>() / n as f64,
            (samples[(n - 1) / 2] + samples[n / 2]) / 2.,
            samples[(n * 95).div_ceil(100) - 1]
        );
    }
    assert_eq!((misses, false_clicks), (0, 0));
}
