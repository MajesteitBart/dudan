//! Keep the last two masked source overviews and the one pinned by the
//! active input ticket. No JPEG, IPC or full-screen read on the dispatch path.
use crate::capture::capture_gdi_rect;
use crate::protocol::{FramePayload, RectDto};
use crate::{privacy, target::Reason, uia::Node};
use std::sync::{Arc, Weak};
use windows::Win32::UI::WindowsAndMessaging::GetForegroundWindow;

#[derive(Default)]
pub(crate) struct Views {
    recent: [Option<Arc<View>>; 2],
    planned: Option<Arc<View>>,
}

impl Views {
    pub fn remember(&mut self, view: View) {
        // A stream emission can race a targeted snapshot. Both can seed
        // a turn, but neither can replace the ticket already in use.
        self.recent.rotate_right(1);
        self.recent[0] = Some(Arc::new(view));
    }

    pub fn pin_source(&mut self, id: u64) -> Result<Weak<View>, String> {
        let view = self
            .recent
            .iter()
            .flatten()
            .find(|v| v.id == id)
            .ok_or(privacy::frame::TRANSIENT)?;
        self.planned = Some(view.clone());
        Ok(Arc::downgrade(view))
    }

    pub fn pin_snapshot(&mut self, view: View) -> Weak<View> {
        let view = Arc::new(view);
        self.planned = Some(view.clone());
        Arc::downgrade(&view)
    }
}

pub(crate) struct View {
    id: u64,
    foreground: u64,
    title: String,
    process: String,
    screen: RectDto,
    width: i32,
    height: i32,
    rgb: Vec<u8>,
    hidden: Vec<RectDto>,
    layered: bool,
}

// Private to one click. The overview's downsampling can skip the exact
// physical pixel, so keep the masked pre-move crop until button-down.
pub(crate) struct Approach {
    point: (i32, i32),
    patch: Patch,
    pixels: Vec<u8>,
}

impl View {
    pub fn new(frame: &FramePayload, rgb: Vec<u8>, hidden: Vec<RectDto>, layered: bool) -> Self {
        Self {
            id: frame.frame_id,
            foreground: frame.foreground_hwnd,
            title: frame.active_window.clone(),
            process: frame.active_process.clone(),
            screen: RectDto {
                x: frame.origin_x,
                y: frame.origin_y,
                width: frame.screen_width,
                height: frame.screen_height,
            },
            width: frame.image_width as i32,
            height: frame.image_height as i32,
            rgb,
            hidden,
            layered,
        }
    }

    pub fn same_window(&self, hwnd: u64, title: &str, process: &str) -> bool {
        self.foreground == hwnd && self.title == title && self.process == process
    }

    pub fn check_source(&self, source: Option<u64>) -> Result<(), String> {
        if source != Some(self.id) {
            return Err(Reason::View.into());
        }
        Ok(())
    }

    pub fn check(&self, point: Option<(i32, i32)>, control: Option<&Node>) -> Result<(), String> {
        let center = match point {
            Some(p) => p,
            None => self
                .visible_center(control.ok_or(Reason::Rect)?.rect)
                .ok_or(Reason::Rect)?,
        };
        let patch = self.patch(center).ok_or(Reason::Rect)?;
        let pixels = self.read(patch.area)?;
        let hover = control
            .filter(|n| point.is_some() && n.allows_hover_repaint())
            .map(|n| n.rect);
        if !self.matches(&patch, &pixels, hover, point.is_none()) {
            return Err(Reason::Region.into());
        }
        Ok(())
    }

    fn read(&self, area: RectDto) -> Result<Vec<u8>, String> {
        let mut pixels = Vec::new();
        // These pixels stay in this local comparison. Never retain, trace or
        // transmit the unmasked GDI scratch buffer.
        capture_gdi_rect(
            area.x,
            area.y,
            area.width,
            area.height,
            &mut pixels,
            self.layered,
        )
        .map_err(|_| Reason::Capture)?;
        privacy::frame::mask_region(area, &self.hidden, &mut pixels);
        if unsafe { GetForegroundWindow() }.0 as usize as u64 != self.foreground {
            return Err(Reason::Foreground.into());
        }
        Ok(pixels)
    }

    pub fn before_click(&self, point: (i32, i32)) -> Result<Approach, String> {
        let patch = self.patch(point).ok_or(Reason::Rect)?;
        let pixels = self.read(patch.area)?;
        if !self.matches(&patch, &pixels, None, false) {
            return Err(Reason::Region.into());
        }
        Ok(Approach {
            point,
            patch,
            pixels,
        })
    }

    pub fn after_move(
        &self,
        approach: Approach,
        control: &Node,
        recheck: impl FnOnce() -> Result<(), String>,
    ) -> Result<(), String> {
        let area = approach.patch.area;
        let first = self.read(area)?;
        self.verify_approach(&approach, control, &first, || {
            std::thread::sleep(std::time::Duration::from_millis(16));
            recheck()?;
            if crate::input::checked_cursor().map_err(|_| Reason::Point)? != approach.point {
                return Err(Reason::Hover.into());
            }
            self.read(area)
        })
    }

    fn verify_approach(
        &self,
        approach: &Approach,
        control: &Node,
        first: &[u8],
        settle: impl FnOnce() -> Result<Vec<u8>, String>,
    ) -> Result<(), String> {
        let hover = control.allows_hover_repaint().then_some(control.rect);
        if self.matches(&approach.patch, first, hover, false) {
            return Ok(());
        }
        // Never rebase a lease on a new scene. A side card or thin outline
        // must be stable across a second hit test and a second physical read.
        if !approach.peripheral_change(control, first) || first != settle()? {
            return Err(Reason::Hover.into());
        }
        Ok(())
    }

    fn visible_center(&self, rect: RectDto) -> Option<(i32, i32)> {
        let axis = |a: i32, size: i32, b: i32, span: i32| {
            let start = a.max(b);
            let end = a.saturating_add(size).min(b.saturating_add(span));
            (start < end).then(|| start + (end - start) / 2)
        };
        let s = self.screen;
        Some((
            axis(rect.x, rect.width, s.x, s.width)?,
            axis(rect.y, rect.height, s.y, s.height)?,
        ))
    }

    fn patch(&self, (x, y): (i32, i32)) -> Option<Patch> {
        let s = self.screen;
        if self.hidden.iter().any(|r| {
            (r.x..r.x.saturating_add(r.width)).contains(&x)
                && (r.y..r.y.saturating_add(r.height)).contains(&y)
        }) {
            return None;
        }
        let columns = samples(x, s.x, s.width, self.width)?;
        let rows = samples(y, s.y, s.height, self.height)?;
        let area = RectDto {
            x: s.x + columns[0].first,
            y: s.y + rows[0].first,
            width: columns.last()?.second - columns[0].first + 1,
            height: rows.last()?.second - rows[0].first + 1,
        };
        Some(Patch {
            columns,
            rows,
            area,
        })
    }

    fn matches(
        &self,
        patch: &Patch,
        pixels: &[u8],
        hover: Option<RectDto>,
        keyboard: bool,
    ) -> bool {
        let area = patch.area;
        if pixels.len() != area.width as usize * area.height as usize * 4 {
            return false;
        }
        // A very large control may surround the entire patch. In that case
        // compare it normally instead of granting a vacuous hover exception.
        let hover = hover.filter(|r| {
            r.x > area.x
                || r.y > area.y
                || r.x.saturating_add(r.width) < area.x.saturating_add(area.width)
                || r.y.saturating_add(r.height) < area.y.saturating_add(area.height)
        });
        let mut checked = false;
        let mut caret = (i32::MAX, i32::MIN, i32::MAX, i32::MIN);
        for row in &patch.rows {
            for col in &patch.columns {
                // One overview pixel can straddle the button edge. Test
                // the whole sampling footprint, including its second tap.
                if hover.is_some_and(|r| {
                    self.screen.x + col.second >= r.x
                        && self.screen.x + col.first < r.x.saturating_add(r.width)
                        && self.screen.y + row.second >= r.y
                        && self.screen.y + row.first < r.y.saturating_add(r.height)
                }) {
                    continue;
                }
                checked = true;
                let x = col.first - patch.columns[0].first;
                let y = row.first - patch.rows[0].first;
                let start = ((y * area.width + x) * 4) as usize;
                let dx = ((col.second - col.first) * 4) as usize;
                let dy = ((row.second - row.first) * area.width * 4) as usize;
                let planned = ((row.image * self.width + col.image) * 3) as usize;
                let changed = (0..3).any(|c| {
                    let i = start + 2 - c;
                    let actual = (pixels[i] as u16
                        + pixels[i + dx] as u16
                        + pixels[i + dy] as u16
                        + pixels[i + dx + dy] as u16)
                        / 4;
                    self.rgb[planned + c].abs_diff(actual as u8) > 8
                });
                if changed {
                    if !keyboard {
                        return false;
                    }
                    // A blinking insertion caret can only change a narrow strip.
                    caret.0 = caret.0.min(col.image);
                    caret.1 = caret.1.max(col.image);
                    caret.2 = caret.2.min(row.image);
                    caret.3 = caret.3.max(row.image);
                    if caret.1 - caret.0 > 2 || caret.3 - caret.2 > 40 {
                        return false;
                    }
                }
            }
        }
        checked
    }
}

impl Approach {
    fn peripheral_change(&self, control: &Node, after: &[u8]) -> bool {
        let area = self.patch.area;
        let (px, py) = self.point;
        let compact = control.allows_hover_repaint();
        if control.name.is_empty()
            || !(compact || matches!(control.role, "treeitem" | "listitem" | "tab"))
            || !control.contains(self.point)
            || self.pixels.len() != after.len()
        {
            return false;
        }
        let r = control.rect;
        let mut left = true;
        let mut right = true;
        let mut above = true;
        let mut below = true;
        for (i, (a, b)) in self
            .pixels
            .chunks_exact(4)
            .zip(after.chunks_exact(4))
            .enumerate()
        {
            if (0..3).all(|c| a[c].abs_diff(b[c]) <= 8) {
                continue;
            }
            let x = area.x + i as i32 % area.width;
            let y = area.y + i as i32 / area.width;
            // Protect the physical hit even when an overlay is invisible to UIA.
            if x.abs_diff(px) <= 2 && y.abs_diff(py) <= 2 {
                return false;
            }
            if compact
                && x >= r.x.saturating_sub(3)
                && x < r.x.saturating_add(r.width).saturating_add(3)
                && y >= r.y.saturating_sub(3)
                && y < r.y.saturating_add(r.height).saturating_add(3)
            {
                continue;
            }
            // Apart from the control and its outline, the new pixels must
            // all lie to one side. Scrolling or replacing the page fails.
            left &= x < px;
            right &= x > px;
            above &= y < py;
            below &= y > py;
            if !(left || right || above || below) {
                return false;
            }
        }
        true
    }
}

struct Sample {
    image: i32,
    first: i32,
    second: i32,
}

struct Patch {
    columns: Vec<Sample>,
    rows: Vec<Sample>,
    area: RectDto,
}

// Use the original overview's sample grid, including fractional scale and
// clipped edge tiles. Resizing a separately cropped image shifts that grid.
fn samples(point: i32, origin: i32, span: i32, image: i32) -> Option<Vec<Sample>> {
    let relative = point.checked_sub(origin)?;
    if !(0..span).contains(&relative) || image <= 0 {
        return None;
    }
    let scale = span as f32 / image as f32;
    let center = (i64::from(relative) * i64::from(image) / i64::from(span)) as i32;
    let radius = 72.min((256.0 / scale) as i32).max(1);
    Some(
        ((center - radius).max(0)..(center + radius + 1).min(image))
            .map(|image| Sample {
                image,
                first: ((image as f32 * scale) as i32).min(span - 1),
                second: (((image as f32 + 0.5) * scale) as i32).min(span - 1),
            })
            .collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::capture::downscale_bgra_region_to_rgb;

    fn fixture(id: u64, w: i32, h: i32, max_dim: u32) -> (View, Vec<u8>) {
        let bgra: Vec<u8> = (0..w * h * 4).map(|i| (i * 37 + i / 7) as u8).collect();
        let (rgb, width, height) = downscale_bgra_region_to_rgb(
            &bgra, w as u32, h as u32, 0, 0, w as u32, h as u32, max_dim,
        );
        (
            View {
                id,
                foreground: 66,
                title: "Currents".into(),
                process: "atlas".into(),
                screen: RectDto {
                    x: -w,
                    y: -7,
                    width: w,
                    height: h,
                },
                width: width as i32,
                height: height as i32,
                rgb,
                hidden: vec![],
                layered: true,
            },
            bgra,
        )
    }

    fn crop(view: &View, patch: &Patch, bgra: &[u8]) -> Vec<u8> {
        let a = patch.area;
        let mut output = Vec::new();
        for row in 0..a.height {
            let from = (((a.y - view.screen.y + row) * view.screen.width + a.x - view.screen.x) * 4)
                as usize;
            output.extend_from_slice(&bgra[from..from + a.width as usize * 4]);
        }
        output
    }

    #[test]
    fn clipped_and_fractionally_scaled_patches_use_the_actual_planner_grid() {
        for (w, h, limit) in [(380, 197, 197), (235, 395, 274), (81, 57, 1280)] {
            let (view, bgra) = fixture(1, w, h, limit);
            for p in [(-w, -7), (-1, h - 8), (-w / 2, h / 2)] {
                let patch = view.patch(p).unwrap();
                let pixels = crop(&view, &patch, &bgra);
                assert!(view.matches(&patch, &pixels, None, false));
                assert!(!view.matches(&patch, &pixels[1..], None, false));
                assert!(!view.matches(&patch, &vec![0; pixels.len()], None, false));
            }
            assert!(view.patch((0, 0)).is_none());
        }
    }

    #[test]
    fn masked_corners_are_never_targets_or_false_page_changes() {
        let (mut view, bgra) = fixture(1, 200, 200, 133);
        view.hidden.push(RectDto {
            x: -200,
            y: -7,
            width: 16,
            height: 16,
        });
        let mut masked = bgra.clone();
        privacy::frame::mask_region(view.screen, &view.hidden, &mut masked);
        view.rgb = downscale_bgra_region_to_rgb(&masked, 200, 200, 0, 0, 200, 200, 133).0;
        assert!(view.patch((-195, -4)).is_none());
        let patch = view.patch((-168, 0)).unwrap();
        let mut pixels = crop(&view, &patch, &bgra);
        assert!(!view.matches(&patch, &pixels, None, false));
        privacy::frame::mask_region(patch.area, &view.hidden, &mut pixels);
        assert!(view.matches(&patch, &pixels, None, false));
    }

    #[test]
    fn hover_on_a_fractional_pixel_does_not_change_the_surrounding_page() {
        let (view, mut bgra) = fixture(1, 200, 200, 100);
        let patch = view.patch((-100, 91)).unwrap();
        let button = RectDto {
            x: -111,
            y: 80,
            width: 22,
            height: 22,
        };
        for y in 87..109 {
            for x in 89..111 {
                let i = (200 * y + x) * 4;
                bgra[i..i + 3].fill(200);
            }
        }
        let pixels = crop(&view, &patch, &bgra);
        assert!(view.matches(&patch, &pixels, Some(button), false));
        assert!(!view.matches(&patch, &pixels, None, false));
    }

    #[test]
    fn a_stable_card_next_to_the_link_can_settle_but_covering_it_cannot() {
        let (view, bgra) = fixture(1, 200, 200, 128);
        let point = (-100, 91);
        let patch = view.patch(point).unwrap();
        let link = RectDto {
            x: -136,
            y: 81,
            width: 72,
            height: 20,
        };
        let before = crop(&view, &patch, &bgra);
        assert!(view.matches(&patch, &before, None, false));
        let card = |top: usize| {
            let mut shown = bgra.clone();
            for y in top..180 {
                for x in 35..182 {
                    let i = (200 * y + x) * 4;
                    shown[i..i + 3].fill(210);
                }
            }
            crop(&view, &patch, &shown)
        };
        let control = Node {
            name: "Tides".into(),
            role: "link",
            rect: link,
            ..Default::default()
        };
        let beside = card(114);
        let covering = card(94);
        let approach = Approach {
            point,
            patch,
            pixels: before,
        };
        let swapped = vec![0; beside.len()];
        // A pre-existing card must still fail preflight. Only changes
        // observed during this click's pointer movement can settle.
        assert!(!view.matches(&approach.patch, &beside, None, false));
        assert!(view
            .verify_approach(&approach, &control, &approach.pixels, || panic!(
                "unchanged"
            ))
            .is_ok());
        assert!(view
            .verify_approach(&approach, &control, &beside, || Ok(beside.clone()))
            .is_ok());
        for changed in [&covering, &swapped] {
            assert!(view
                .verify_approach(&approach, &control, changed, || panic!("unsafe"))
                .is_err());
        }
        assert!(view
            .verify_approach(&approach, &control, &beside, || Ok(covering))
            .is_err());
        assert!(view
            .verify_approach(&approach, &control, &beside, || Err(Reason::Hover.into()))
            .is_err());
    }

    #[test]
    fn a_stable_focus_ring_just_outside_a_button_can_settle() {
        let (view, mut bgra) = fixture(1, 200, 200, 200);
        let point = (-100, 91);
        let patch = view.patch(point).unwrap();
        let before = crop(&view, &patch, &bgra);
        let button = RectDto {
            x: -110,
            y: 81,
            width: 20,
            height: 20,
        };
        for y in 86..110 {
            for x in 88..112 {
                if !(90..110).contains(&x) || !(88..108).contains(&y) {
                    let i = (200 * y + x) * 4;
                    bgra[i..i + 3].fill(210);
                }
            }
        }
        let control = Node {
            name: "Tides".into(),
            role: "button",
            rect: button,
            ..Default::default()
        };
        let changed = crop(&view, &patch, &bgra);
        let approach = Approach {
            point,
            patch,
            pixels: before,
        };
        assert!(!view.matches(&approach.patch, &changed, Some(button), false));
        assert!(view
            .verify_approach(&approach, &control, &changed, || Ok(changed.clone()))
            .is_ok());
    }

    #[test]
    fn only_a_proven_hover_or_a_blinking_caret_can_change() {
        let (view, bgra) = fixture(1, 200, 200, 256);
        let patch = view.patch((-100, 90)).unwrap();
        let mut pixels = crop(&view, &patch, &bgra);
        let mark = |pixels: &mut Vec<u8>, x: usize, y: usize| {
            let i = (patch.area.width as usize * y + x) * 4;
            pixels[i..i + 3].fill(0);
        };
        let button = RectDto {
            x: -110,
            y: 80,
            width: 20,
            height: 20,
        };
        for y in 65..78 {
            mark(&mut pixels, 72, y);
        }
        assert!(view.matches(&patch, &pixels, None, true));
        assert!(!view.matches(&patch, &pixels, None, false));
        mark(&mut pixels, 67, 72);
        assert!(view.matches(&patch, &pixels, Some(button), false));
        assert!(!view.matches(&patch, &pixels, None, true));
        mark(&mut pixels, 100, 72);
        assert!(!view.matches(&patch, &pixels, Some(button), false));
        assert!(!view.matches(&patch, &pixels, Some(patch.area), false));
        assert!(!view.same_window(66, "New page", "atlas"));
        assert!(!view.same_window(67, "Currents", "atlas"));
    }

    #[test]
    fn the_ticket_pins_its_exact_stream_view_until_replaced_or_cleared() {
        let mut views = Views::default();
        views.remember(fixture(1, 8, 8, 10).0);
        assert!(views.pin_source(2).is_err());
        let pinned = views.pin_source(1).unwrap();
        views.remember(fixture(2, 8, 8, 10).0);
        views.remember(fixture(4, 8, 8, 10).0);
        assert!(views.pin_source(1).is_err());
        assert_eq!(pinned.upgrade().unwrap().id, 1);
        let snapshot = views.pin_snapshot(fixture(3, 8, 8, 10).0);
        assert!(pinned.upgrade().is_none());
        drop(views);
        assert!(snapshot.upgrade().is_none());
    }
}
