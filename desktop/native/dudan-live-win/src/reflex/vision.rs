//! Native BGRA only. Coordinates in this module are physical desktop pixels.
use crate::protocol::RectDto as Rect;

pub(super) struct Frame<'a> {
    pub bounds: Rect,
    pub bgra: &'a [u8],
}

pub(super) fn contains(outer: Rect, inner: Rect) -> bool {
    inner.width > 0
        && inner.height > 0
        && inner.x >= outer.x
        && inner.y >= outer.y
        && inner.x as i64 + inner.width as i64 <= outer.x as i64 + outer.width as i64
        && inner.y as i64 + inner.height as i64 <= outer.y as i64 + outer.height as i64
}

pub(super) fn center(r: Rect) -> (i32, i32) {
    (r.x + r.width / 2, r.y + r.height / 2)
}

fn color(pixel: &[u8]) -> [u8; 3] {
    [pixel[2], pixel[1], pixel[0]]
}

fn distance(a: [u8; 3], b: [u8; 3]) -> u8 {
    a[0].abs_diff(b[0])
        .max(a[1].abs_diff(b[1]))
        .max(a[2].abs_diff(b[2]))
}

impl Frame<'_> {
    fn pixel(&self, x: i32, y: i32) -> [u8; 3] {
        let i = (y - self.bounds.y) as usize * self.bounds.width as usize
            + (x - self.bounds.x) as usize;
        color(&self.bgra[i * 4..])
    }

    pub(super) fn sample(&self, rect: Rect, side: i32) -> impl Iterator<Item = [u8; 3]> + '_ {
        (0..side * side).map(move |i| {
            let at = |n, size| (2 * n + 1) * size / (2 * side);
            self.pixel(
                rect.x + at(i % side, rect.width),
                rect.y + at(i / side, rect.height),
            )
        })
    }

    // The operator approved a downscaled JPEG. Check its crop before learning anything
    // from the live display, even if the foreground title and geometry still match.
    pub fn agrees(&self, rect: Rect, proof: &[[u8; 3]]) -> bool {
        if !contains(self.bounds, rect) || proof.len() != 100 {
            return false;
        }
        // JPEG chroma bleed around edges can change one channel substantially.
        // Measure the average per pixel but reject a systematic shift in ANY channel.
        let mut drift = [0i32; 3];
        let (mut large, mut total) = (0, 0);
        for (now, approved) in self.sample(rect, 10).zip(proof) {
            let mut error = 0;
            for i in 0..3 {
                let delta = now[i] as i32 - approved[i] as i32;
                drift[i] += delta;
                error += delta.abs();
            }
            total += error / 3;
            large += i32::from(error / 3 > 85);
        }
        large <= 12 && total <= 3200 && drift.iter().all(|d| d.abs() <= 2200)
    }

    // Pick an interior color with support across the crop. A full-size background
    // component will fail the shape and area checks below.
    fn anchor(&self, crop: Rect) -> [u8; 3] {
        let mut bins = [0usize; 512];
        let mut best = (0, [0; 3]);
        for rgb in self.sample(crop, 20) {
            let k = rgb.iter().fold(0, |acc, c| acc * 8 + (*c >> 5) as usize);
            bins[k] += 1;
            if bins[k] > best.0 {
                best = (bins[k], rgb);
            }
        }
        best.1
    }
}

const SIDE: i32 = 24;
pub(super) struct Signature {
    pub rect: Rect,
    template: Vec<[u8; 3]>,
    histogram: [i32; 64],
}

impl Signature {
    pub fn new(frame: &Frame, rect: Rect) -> Self {
        let template: Vec<_> = frame.sample(rect, SIDE).collect();
        let mut histogram = [0; 64];
        for rgb in &template {
            let bin = rgb.iter().fold(0, |acc, c| acc * 4 + (*c >> 6) as usize);
            histogram[bin] += 1;
        }
        Self {
            rect,
            template,
            histogram,
        }
    }

    pub fn matches(&self, frame: &Frame, rect: Rect, threshold: u32) -> bool {
        if !contains(frame.bounds, rect)
            || rect.width.abs_diff(self.rect.width) > 2
            || rect.height.abs_diff(self.rect.height) > 2
        {
            return false;
        }
        let other = Self::new(frame, rect);
        let histogram_error: u32 = self
            .histogram
            .iter()
            .zip(other.histogram)
            .map(|(a, b)| a.abs_diff(b))
            .sum();
        let spatial_error: u32 = self
            .template
            .iter()
            .zip(other.template)
            .map(|(a, b)| distance(*a, b) as u32)
            .sum();
        let n = self.template.len() as u32;
        // Reject either a different color mix or a rearrangement of the same colors.
        let tolerance = 100 - threshold;
        histogram_error * 100 <= n * 2 * tolerance && spatial_error * 100 <= n * 255 * tolerance
    }
}

// Compare every byte, including the edges. Sparse sampling can miss a newly lit
// mark or a second target. Only changed tiles and their halo need fresh searches.
#[derive(Default)]
pub(super) struct Changes {
    previous: Vec<u8>,
}

impl Changes {
    pub fn dirty(&mut self, frame: &Frame) -> Vec<Rect> {
        let area = frame.bounds;
        if self.previous.len() != frame.bgra.len() {
            self.previous = frame.bgra.to_vec();
            return vec![area];
        }
        let mut dirty = Vec::new();
        const TILE: i32 = 64;
        for y in (0..area.height).step_by(TILE as usize) {
            for x in (0..area.width).step_by(TILE as usize) {
                let w = TILE.min(area.width - x);
                let h = TILE.min(area.height - y);
                let mut changed = false;
                for line in y..y + h {
                    let i = (line * area.width + x) as usize * 4;
                    let range = i..i + w as usize * 4;
                    if self.previous[range.clone()] != frame.bgra[range.clone()] {
                        self.previous[range.clone()].copy_from_slice(&frame.bgra[range]);
                        changed = true;
                    }
                }
                if changed {
                    dirty.push(Rect {
                        x: x + area.x,
                        y: y + area.y,
                        width: w,
                        height: h,
                    });
                }
            }
        }
        dirty
    }
}

pub(super) struct Detector {
    anchor: [u8; 3],
    signature: Signature,
    threshold: u32,
    matches: Vec<Rect>,
    visited: Vec<u8>,
    stack: Vec<usize>,
}

fn overlaps(a: Rect, b: Rect) -> bool {
    a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height
}

impl Detector {
    pub fn ground(frame: &Frame, crop: Rect, threshold: u32) -> Result<Self, String> {
        if !contains(frame.bounds, crop) || !(90..=100).contains(&threshold) {
            return Err("invalid visual target".into());
        }
        let mut detector = Self {
            anchor: frame.anchor(crop),
            signature: Signature::new(frame, crop),
            threshold,
            matches: Vec::new(),
            visited: vec![0; frame.bgra.len() / 4],
            stack: Vec::new(),
        };
        // Refine imprecise planner edges against the connected foreground.
        let mut components = Vec::new();
        detector.components(frame, crop, |r| {
            let (x, y) = center(r);
            let (cx, cy) = center(crop);
            if (x - cx).abs() <= crop.width / 4
                && (y - cy).abs() <= crop.height / 4
                && (r.width - crop.width).abs() <= crop.width / 3
                && (r.height - crop.height).abs() <= crop.height / 3
            {
                components.push(r);
            }
        });
        let [rect] = components.as_slice() else {
            return Err("unclear visual target".into());
        };
        detector.signature = Signature::new(frame, *rect);
        Ok(detector)
    }

    // Discover components from changed pixels and the surrounding target-sized
    // halo. Follow each component all the way across tile boundaries.
    fn components(&mut self, frame: &Frame, area: Rect, mut accept: impl FnMut(Rect)) {
        let w = frame.bounds.width as usize;
        let x0 = (area.x - frame.bounds.x) as usize;
        let y0 = (area.y - frame.bounds.y) as usize;
        let anchor = self.anchor;
        let near = |i: usize| distance(color(&frame.bgra[i * 4..]), anchor) <= 16;
        for y in y0..y0 + area.height as usize {
            for x in x0..x0 + area.width as usize {
                let i = y * w + x;
                if self.visited[i] != 0 || !near(i) {
                    continue;
                }
                self.stack.push(i);
                self.visited[i] = 1;
                let (mut left, mut top, mut right, mut bottom) = (x, y, x, y);
                let mut count = 0;
                while let Some(p) = self.stack.pop() {
                    count += 1;
                    let (u, v) = (p % w, p / w);
                    left = left.min(u);
                    top = top.min(v);
                    right = right.max(u);
                    bottom = bottom.max(v);
                    for q in [
                        p.wrapping_sub(w),
                        p + w,
                        if u > 0 { p - 1 } else { p },
                        if u + 1 < w { p + 1 } else { p },
                    ] {
                        if q < self.visited.len() && self.visited[q] == 0 && near(q) {
                            self.visited[q] = 1;
                            self.stack.push(q);
                        }
                    }
                }
                let width = right - left + 1;
                let height = bottom - top + 1;
                if width >= 8 && height >= 8 && count * 10 >= width * height {
                    accept(Rect {
                        x: frame.bounds.x + left as i32,
                        y: frame.bounds.y + top as i32,
                        width: width as i32,
                        height: height as i32,
                    });
                }
            }
        }
    }

    pub fn observe(&mut self, frame: &Frame, dirty: &[Rect]) -> &[Rect] {
        if dirty.is_empty() {
            return &self.matches;
        }
        self.visited.fill(0);
        let mut candidates = Vec::new();
        let area = frame.bounds;
        let pad_x = self.signature.rect.width + 3;
        let pad_y = self.signature.rect.height + 3;
        let full = dirty.len() > 32;
        if full {
            self.matches.clear();
        }
        for &tile in if full {
            std::slice::from_ref(&area)
        } else {
            dirty
        } {
            let x = area.x.max(tile.x - pad_x);
            let y = area.y.max(tile.y - pad_y);
            let region = Rect {
                x,
                y,
                width: (area.x + area.width).min(tile.x + tile.width + pad_x) - x,
                height: (area.y + area.height).min(tile.y + tile.height + pad_y) - y,
            };
            let touched = Rect {
                x: tile.x - 1,
                y: tile.y - 1,
                width: tile.width + 2,
                height: tile.height + 2,
            };
            self.matches.retain(|r| !overlaps(*r, touched));
            self.components(frame, region, |r| candidates.push(r));
        }
        for r in candidates {
            if self.signature.matches(frame, r, self.threshold) && !self.matches.contains(&r) {
                self.matches.push(r);
            }
        }
        &self.matches
    }
}
