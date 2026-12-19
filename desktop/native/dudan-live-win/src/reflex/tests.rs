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
    for reason in ["uia worker unavailable", "ui automation unavailable"] {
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
        "control changed",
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

const CONTROL: Rect = Rect {
    x: -180,
    y: 120,
    width: 80,
    height: 24,
};

#[test]
fn only_bounded_named_selection_rules_are_accepted() {
    let mut rule = Rule {
        hwnd: 1,
        title: "Fixture".into(),
        monitor: 0,
        rect: CONTROL,
        element: Identity {
            name: "Option".into(),
            role: "listitem".into(),
            runtime_id: Some(17),
        },
        seconds: 60,
        limit: 800,
    };
    assert!(rule.validate().is_ok());
    rule.seconds = 66;
    assert!(rule.validate().is_err());
    rule.seconds = 60;
    for limit in [0, 1201] {
        rule.limit = limit;
        assert!(rule.validate().is_err());
    }
    rule.limit = 2;
    rule.element.role = "button".into();
    assert!(rule.validate().is_err());
    rule.element.role = "tab".into();
    rule.element.name.clear();
    assert!(rule.validate().is_err());
    let missing_identity = serde_json::json!({"cmd":"reflex_el", "rule":{
        "hwnd":1, "title":"Fixture", "monitor":0, "rect":CONTROL, "seconds":2, "limit":2
    }});
    assert!(serde_json::from_value::<Envelope>(missing_identity).is_err());
}

#[test]
fn a_control_must_be_verified_again_and_cannot_retrigger_while_held() {
    let mut watch = Watch::default();
    let first = watch.observe(Seen::One(CONTROL)).unwrap();
    let moved = Rect { x: 200, ..CONTROL };
    for fresh in [None, Some(moved)] {
        assert!(!watch.issue(first, fresh, |_| panic!("unverified")).unwrap());
    }
    assert!(watch.issue(first, Some(CONTROL), |_| Ok(())).unwrap());
    assert_eq!(watch.observe(Seen::Ambiguous), None);
    assert_eq!(watch.observe(Seen::One(CONTROL)), None);
    assert_eq!(watch.observe(Seen::Missing), None);
    assert_eq!(watch.observe(Seen::One(CONTROL)), Some(CONTROL));
}

#[test]
fn accessibility_requires_one_exact_control_and_a_complete_tree() {
    let identity = Identity {
        name: "Option".into(),
        role: "listitem".into(),
        runtime_id: Some(17),
    };
    let rect = CONTROL;
    let item = UiElementDto {
        layer: 0,
        ancestor: String::new(),
        dialog: String::new(),
        runtime_id: Some(17),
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
    let replacement = UiElementDto {
        runtime_id: Some(18),
        ..item.clone()
    };
    assert_eq!(
        select_control(&identity, std::slice::from_ref(&replacement), false),
        Seen::Ambiguous
    );
    assert_eq!(
        select_control(&identity, &[item.clone(), replacement], false),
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
