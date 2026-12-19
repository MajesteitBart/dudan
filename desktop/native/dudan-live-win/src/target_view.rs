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

// One masked pre-move crop per pointer gesture. The overview's
// downsampling may skip the exact physical pixel at the hit.
pub(crate) struct Approach {
    point: (i32, i32),
    patch: Patch,
    pixels: Vec<u8>,
    pub moved: bool,
}

#[derive(Clone, Copy)]
enum Region {
    Focus,
    Row(RectDto),
    Target(RectDto),
    Border(RectDto),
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

    pub fn check_focus(&self, control: &Node) -> Result<(), String> {
        let center = self.visible_center(control.rect).ok_or(Reason::Rect)?;
        let patch = self.patch(center).ok_or(Reason::Rect)?;
        let pixels = self.read(patch.area)?;
        if !self.matches(&patch, &pixels, Region::Focus) {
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

    pub fn before_move(&self, point: (i32, i32), original: RectDto) -> Result<Approach, String> {
        let patch = self.patch(point).ok_or(Reason::Rect)?;
        let pixels = self.read(patch.area)?;
        // A virtualized list can reuse the same checkbox for a different
        // item. Pin its row before the pointer can reveal a nearby card.
        if !self.matches(&patch, &pixels, Region::Row(original)) {
            return Err(Reason::Region.into());
        }
        Ok(Approach {
            moved: false,
            point,
            patch,
            pixels,
        })
    }

    pub fn after_move(
        &self,
        approach: Approach,
        original: RectDto,
        control: &Node,
        recheck: impl FnOnce() -> Result<(), String>,
    ) -> Result<(), String> {
        let area = approach.patch.area;
        let first = self.read(area)?;
        self.verify_approach(&approach, original, control, &first, || {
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
        original: RectDto,
        control: &Node,
        first: &[u8],
        settle: impl FnOnce() -> Result<Vec<u8>, String>,
    ) -> Result<(), String> {
        let patch = &approach.patch;
        if first == approach.pixels && original == control.rect {
            return Ok(());
        }
        let unchanged = |pixels: &[u8]| {
            self.matches(patch, pixels, Region::Target(control.rect)) && approach.same_hit(pixels)
        };
        if !unchanged(first) {
            // Preserve a named compact control's own hover repaint, but
            // never ignore a card that extends across its boundary.
            if approach.moved
                && control.allows_hover_repaint()
                && self.matches(patch, first, Region::Border(control.rect))
                && approach.same_hit_or_recolor(first, control.rect)
            {
                return Ok(());
            }
            return Err(Reason::Region.into());
        }

        // A new card beside the hit can keep animating. Give the UI one
        // frame to expose its hit target, then recheck identity and only
        // the destination pixels. Never repeat the move or the gesture.
        if approach.moved && !unchanged(&settle()?) {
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
            width: columns.last()?.second.max(x - s.x) - columns[0].first + 1,
            height: rows.last()?.second.max(y - s.y) - rows[0].first + 1,
        };
        Some(Patch {
            columns,
            rows,
            area,
        })
    }

    fn matches(&self, patch: &Patch, pixels: &[u8], region: Region) -> bool {
        let area = patch.area;
        if pixels.len() != area.width as usize * area.height as usize * 4 {
            return false;
        }
        let mut checked = false;
        let mut caret = (i32::MAX, i32::MIN, i32::MAX, i32::MIN);
        for row in &patch.rows {
            if let Region::Row(r) = region {
                if self.screen.y + row.last.max(row.second) < r.y
                    || self.screen.y + row.first >= r.y.saturating_add(r.height)
                {
                    continue;
                }
            }
            for col in &patch.columns {
                // Include every overview cell that intersects the control.
                // At fractional scales the last sample can precede the
                // physical hit, so use the cell's full extent for inclusion.
                let overlaps = |r: RectDto| {
                    self.screen.x + col.last.max(col.second) >= r.x
                        && self.screen.x + col.first < r.x.saturating_add(r.width)
                        && self.screen.y + row.last.max(row.second) >= r.y
                        && self.screen.y + row.first < r.y.saturating_add(r.height)
                };
                match region {
                    Region::Target(r) if !overlaps(r) => continue,
                    Region::Border(r) => {
                        // Only the cells bordering a repaint can show that
                        // it crossed the control edge. Ignore distant motion.
                        if overlaps(r) {
                            continue;
                        }
                        let dx = col.last - col.first + 1;
                        let dy = row.last - row.first + 1;
                        if !overlaps(RectDto {
                            x: r.x.saturating_sub(dx),
                            y: r.y.saturating_sub(dy),
                            width: r.width.saturating_add(2 * dx),
                            height: r.height.saturating_add(2 * dy),
                        }) {
                            continue;
                        }
                    }
                    _ => {}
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
                    match region {
                        Region::Focus => {}
                        // Allow a caret beside the control, never on it.
                        Region::Row(r) if !overlaps(r) => {}
                        _ => return false,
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
    fn hit_offset(&self) -> usize {
        let area = self.patch.area;
        let x = self.point.0 - area.x;
        let y = self.point.1 - area.y;
        ((y * area.width + x) * 4) as usize
    }

    fn same_hit(&self, pixels: &[u8]) -> bool {
        let i = self.hit_offset();
        (0..3).all(|c| self.pixels[i + c].abs_diff(pixels[i + c]) <= 8)
    }

    fn same_hit_or_recolor(&self, pixels: &[u8], rect: RectDto) -> bool {
        if self.same_hit(pixels) {
            return true;
        }
        // A hover may recolor a solid fill or text. An icon appearing
        // over just the hit splits that fill or obscures another color.
        // Compare physical pixels, including gaps in the overview grid.
        let area = self.patch.area;
        let hit = self.hit_offset();
        let mut corroborated = false;
        for y in rect.y.max(area.y)..rect.y.saturating_add(rect.height).min(area.y + area.height) {
            for x in rect.x.max(area.x)..rect.x.saturating_add(rect.width).min(area.x + area.width)
            {
                let i = (((y - area.y) * area.width + x - area.x) * 4) as usize;
                let was_same = self.pixels[i..i + 3] == self.pixels[hit..hit + 3];
                let now_same = pixels[i..i + 3] == pixels[hit..hit + 3];
                if was_same != now_same {
                    return false;
                }
                corroborated |= i != hit && was_same;
            }
        }
        corroborated
    }
}

struct Sample {
    image: i32,
    first: i32,
    second: i32,
    last: i32,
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
            .map(|index| Sample {
                image: index,
                first: ((index as f32 * scale) as i32).min(span - 1),
                second: (((index as f32 + 0.5) * scale) as i32).min(span - 1),
                // Floating-point multiplication can round the last cell
                // short of the physical edge. Include the entire last pixel.
                last: if index + 1 == image {
                    span - 1
                } else {
                    ((index + 1) as f32 * scale) as i32 - 1
                },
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
                assert!(view.matches(&patch, &pixels, Region::Target(view.screen)));
                let hit = RectDto {
                    x: p.0,
                    y: p.1,
                    width: 1,
                    height: 1,
                };
                assert!(view.matches(&patch, &pixels, Region::Target(hit)));
                assert!(view.matches(&patch, &pixels, Region::Row(hit)));
                assert!(!view.matches(&patch, &vec![0; pixels.len()], Region::Row(hit)));
                assert!(!view.matches(&patch, &pixels[1..], Region::Target(view.screen)));
                assert!(!view.matches(&patch, &vec![0; pixels.len()], Region::Target(view.screen)));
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
        assert!(!view.matches(&patch, &pixels, Region::Target(view.screen)));
        privacy::frame::mask_region(patch.area, &view.hidden, &mut pixels);
        assert!(view.matches(&patch, &pixels, Region::Target(view.screen)));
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
        assert!(view.matches(&patch, &pixels, Region::Border(button)));
        assert!(!view.matches(&patch, &pixels, Region::Target(view.screen)));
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
        assert!(view.matches(&patch, &before, Region::Target(view.screen)));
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
            moved: true,
            point,
            patch,
            pixels: before,
        };
        let swapped = vec![0; beside.len()];
        // The card is in the crop, but outside the link.
        assert!(!view.matches(&approach.patch, &beside, Region::Target(view.screen)));
        assert!(view
            .verify_approach(
                &approach,
                control.rect,
                &control,
                &approach.pixels,
                || panic!("unchanged")
            )
            .is_ok());
        assert!(view
            .verify_approach(&approach, control.rect, &control, &beside, || Ok(
                beside.clone()
            ))
            .is_ok());
        for changed in [&covering, &swapped] {
            assert!(view
                .verify_approach(&approach, control.rect, &control, changed, || panic!(
                    "unsafe"
                ))
                .is_err());
        }
        assert!(view
            .verify_approach(&approach, control.rect, &control, &beside, || Ok(covering))
            .is_err());
        assert!(view
            .verify_approach(&approach, control.rect, &control, &beside, || Err(
                Reason::Hover.into()
            ))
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
            moved: true,
            point,
            patch,
            pixels: before,
        };
        assert!(!view.matches(&approach.patch, &changed, Region::Border(button)));
        assert!(view
            .verify_approach(&approach, control.rect, &control, &changed, || Ok(
                changed.clone()
            ))
            .is_ok());
    }

    #[test]
    fn a_reused_checkbox_cannot_move_to_another_row_before_pointer_approach() {
        let (view, bgra) = fixture(1, 200, 200, 200);
        let point = (-100, 91);
        let checkbox = Node {
            role: "checkbox",
            runtime: Some(12),
            rect: RectDto {
                x: -110,
                y: 81,
                width: 20,
                height: 20,
            },
            ..Default::default()
        };
        let observe = |y: usize| {
            let patch = view.patch(point).unwrap();
            let mut pixels = crop(&view, &patch, &bgra);
            // Only the label at the far end of the row changed.
            let offset = (patch.area.width as usize * y + 4) * 4;
            pixels[offset..offset + 24 * 4].fill(0);
            assert!(view.matches(&patch, &pixels, Region::Target(checkbox.rect)));
            view.matches(&patch, &pixels, Region::Row(checkbox.rect))
        };
        assert!(observe(40));
        assert!(observe(104));
        assert!(!observe(65));
    }

    #[test]
    fn delete_and_activation_on_a_reused_focused_checkbox_reject_a_changed_row() {
        use crate::target::Input;
        let (view, bgra) = fixture(1, 200, 200, 200);
        let checkbox = Node {
            role: "checkbox",
            runtime: Some(12),
            focused: true,
            rect: RectDto {
                x: -110,
                y: 81,
                width: 20,
                height: 20,
            },
            ..Default::default()
        };
        let patch = view
            .patch(view.visible_center(checkbox.rect).unwrap())
            .unwrap();
        let mut pixels = crop(&view, &patch, &bgra);
        let offset = (patch.area.width as usize * 72 + 4) * 4;
        pixels[offset..offset + 24 * 4].fill(0);
        assert!(view.matches(&patch, &pixels, Region::Target(checkbox.rect)));
        let accepts = |input: Input| {
            !input.needs_region(&checkbox, &checkbox)
                || view.matches(&patch, &pixels, Region::Focus)
        };
        assert!(!accepts(Input::press(&[(0x2E, true)]))); // Delete
        assert!(!accepts(Input::press(&[(0x20, false)])));
        assert!(!accepts(Input::press(&[(0x0D, false)])));
        assert!(accepts(Input::press(&[(0x24, true)]))); // Home
        assert!(accepts(Input::press(&[(0xA2, false), (0xBB, false)])));
    }

    #[test]
    fn a_caret_that_blinks_beside_a_button_before_movement_does_not_invalidate_it() {
        let (view, bgra) = fixture(1, 200, 200, 200);
        let point = (-100, 91);
        let patch = view.patch(point).unwrap();
        let mut pixels = crop(&view, &patch, &bgra);
        let button = Node {
            role: "button",
            name: "Find".into(),
            rect: RectDto {
                x: -110,
                y: 81,
                width: 20,
                height: 20,
            },
            ..Default::default()
        };
        for y in 60..80 {
            let i = (patch.area.width as usize * y + 34) * 4;
            pixels[i..i + 3].fill(0);
        }
        assert!(view.matches(&patch, &pixels, Region::Row(button.rect)));
        let mut covered = crop(&view, &patch, &bgra);
        let hit = (patch.area.width as usize * 72 + 72) * 4;
        covered[hit] ^= 0xff;
        assert!(view.matches(&patch, &covered, Region::Focus));
        assert!(!view.matches(&patch, &covered, Region::Row(button.rect)));
        let approach = Approach {
            moved: true,
            point,
            patch,
            pixels,
        };
        assert!(view
            .verify_approach(
                &approach,
                button.rect,
                &button,
                &approach.pixels,
                || panic!("unchanged target")
            )
            .is_ok());
    }

    #[test]
    fn a_recolored_button_is_distinct_from_a_new_icon_over_the_hit() {
        let (mut view, mut bgra) = fixture(1, 200, 200, 200);
        bgra.fill(0);
        view.rgb.fill(0);
        let point = (-100, 91);
        let patch = view.patch(point).unwrap();
        let button = Node {
            role: "button",
            name: "Find".into(),
            rect: RectDto {
                x: -110,
                y: 81,
                width: 20,
                height: 20,
            },
            ..Default::default()
        };
        let pixels = crop(&view, &patch, &bgra);
        let approach = Approach {
            moved: true,
            point,
            patch,
            pixels,
        };
        let accepts = |pixels: &[u8]| {
            view.verify_approach(&approach, button.rect, &button, pixels, || {
                panic!("inside button")
            })
            .is_ok()
        };
        let mut repaint = approach.pixels.clone();
        for y in 62..82 {
            for x in 62..82 {
                let i = (y * approach.patch.area.width as usize + x) * 4;
                repaint[i..i + 3].fill(200);
            }
        }
        assert!(accepts(&repaint));
        repaint[0..128].fill(200);
        assert!(accepts(&repaint), "a spinner next to a recolored button");
        repaint.fill(200);
        assert!(!accepts(&repaint), "a solid overlay across the button");
        let mut icon = approach.pixels.clone();
        let hit = approach.hit_offset();
        icon[hit..hit + 3].fill(200);
        assert!(!accepts(&icon));
    }

    #[test]
    fn a_canvas_cannot_hide_a_changed_hit_between_overview_samples() {
        let (view, bgra) = fixture(1, 600, 600, 200);
        // The original sample grid reads offsets 0 and 1 of each three
        // physical pixels. Hit the last physical pixel on the monitor.
        let point = (-1, 592);
        let patch = view.patch(point).unwrap();
        let canvas = Node {
            role: "custom",
            rect: view.screen,
            ..Default::default()
        };
        let pixels = crop(&view, &patch, &bgra);
        let approach = Approach {
            moved: true,
            point,
            patch,
            pixels,
        };
        let mut changed = approach.pixels.clone();
        let hit = changed.len() - 4;
        changed[hit] ^= 0xff;
        assert!(view.matches(&approach.patch, &changed, Region::Target(view.screen)));
        assert!(view
            .verify_approach(&approach, canvas.rect, &canvas, &changed, || panic!(
                "covered"
            ))
            .is_err());
        changed = approach.pixels.clone();
        changed[0..12].fill(0);
        assert!(view
            .verify_approach(&approach, canvas.rect, &canvas, &changed, || panic!(
                "redrawn"
            ))
            .is_err());
    }

    #[test]
    fn unrelated_animation_can_continue_during_one_hover_recheck() {
        let (view, bgra) = fixture(1, 200, 200, 200);
        let point = (-100, 91);
        let patch = view.patch(point).unwrap();
        let button = Node {
            role: "button",
            name: "Find".into(),
            rect: RectDto {
                x: -110,
                y: 81,
                width: 20,
                height: 20,
            },
            ..Default::default()
        };
        let pixels = crop(&view, &patch, &bgra);
        let approach = Approach {
            moved: true,
            point,
            patch,
            pixels,
        };
        let mut next = approach.pixels.clone();
        next[0..128].fill(0);
        let mut settled = next.clone();
        settled[0..128].fill(240);
        let mut rechecks = 0;
        view.verify_approach(&approach, button.rect, &button, &next, || {
            rechecks += 1;
            Ok(settled)
        })
        .unwrap();
        assert_eq!(rechecks, 1);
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
        assert!(view.matches(&patch, &pixels, Region::Focus));
        assert!(!view.matches(&patch, &pixels, Region::Target(view.screen)));
        mark(&mut pixels, 67, 72);
        assert!(view.matches(&patch, &pixels, Region::Border(button)));
        assert!(!view.matches(&patch, &pixels, Region::Focus));
        mark(&mut pixels, 100, 72);
        assert!(view.matches(&patch, &pixels, Region::Border(button)));
        mark(&mut pixels, 82, 72);
        assert!(!view.matches(&patch, &pixels, Region::Border(button)));
        assert!(!view.matches(&patch, &pixels, Region::Border(patch.area)));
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
