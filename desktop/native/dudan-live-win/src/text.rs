//! Reads the text of one window with the recognition that ships with Windows. Nothing leaves the PC.
use std::sync::{mpsc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use serde::Serialize;
use windows::Graphics::Imaging::{BitmapPixelFormat, SoftwareBitmap};
use windows::Media::Ocr::OcrEngine;
use windows::Storage::Streams::DataWriter;
use windows::Win32::Foundation::HWND;
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};

use crate::capture::{capture_gdi_rect, capture_window, hits, in_full_view};
use crate::privacy;
use crate::protocol::RectDto;
use crate::uia::resolve_and_guard_target_hwnd;

const DEFAULT_BUDGET_MS: u64 = 150;
const MAX_BUDGET_MS: u64 = 600;
const MAX_WORDS: usize = 800;
/// A whole window is read in this many strips at once, about three times faster than in one piece.
const STRIPS: usize = 4;
/// Strips overlap by a line of text, so a line on a cut is complete in both of them.
const OVERLAP: usize = 38;
/// Two strips can place the same line a few pixels apart. Both keep the lines this near a cut, so none falls in between.
const SLACK: i32 = 8;
/// Windows finds no text in a tightly cropped control. It needs a margin in the control's own colour.
const MARGIN: usize = 40;

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct WordDto {
    pub text: String,
    pub rect: RectDto,
    pub line: u32,
}

#[derive(Debug, Clone, Serialize)]
pub struct UiTextResult {
    pub hwnd: i64,
    pub words: Vec<WordDto>,
    /// The middle of the requested rectangle shows another window, such as an open menu.
    pub covered: bool,
    /// Read from the screen, instead of from the picture that the window makes of itself.
    pub from_screen: bool,
    pub timed_out: bool,
    pub text_ms: u64,
}

struct Job {
    hwnd: usize,
    window: RectDto,
    rect: Option<RectDto>,
    enlarge: f32,
    reply: mpsc::Sender<Result<(Vec<WordDto>, bool), String>>,
}

/// One thread owns the recognition engine, so a slow read never delays input, labels or a cancel.
pub struct TextService {
    tx: Mutex<Option<mpsc::Sender<Job>>>,
}

impl TextService {
    pub fn new() -> Self {
        Self { tx: Mutex::new(spawn_worker()) }
    }

    /// False when Windows has no recognition language installed.
    pub fn available(&self) -> bool {
        self.tx.lock().unwrap().is_some()
    }

    /// Without `rect`: the whole window, from its own picture, so windows in front of it stay out.
    /// With `rect`: that spot as it is on screen now, to check a target right before a click.
    pub fn read(
        &self,
        hwnd: Option<i64>,
        rect: Option<RectDto>,
        enlarge: Option<f32>,
        timeout_ms: Option<u64>,
    ) -> Result<UiTextResult, String> {
        let started = Instant::now();
        let (hwnd, _, _, window) = resolve_and_guard_target_hwnd(hwnd)?;
        let covered = rect.is_some_and(|r| !shows(hwnd, &r));
        let mut result = UiTextResult {
            hwnd: hwnd.0 as usize as i64,
            words: Vec::new(),
            covered,
            from_screen: false,
            timed_out: false,
            text_ms: 0,
        };
        if !covered {
            let budget = Duration::from_millis(timeout_ms.unwrap_or(DEFAULT_BUDGET_MS).clamp(20, MAX_BUDGET_MS));
            let (reply, answer) = mpsc::channel();
            let job = Job {
                hwnd: hwnd.0 as usize,
                window,
                rect,
                enlarge: enlarge.unwrap_or(1.0).clamp(1.0, 2.0),
                reply,
            };
            self.tx
                .lock()
                .unwrap()
                .as_ref()
                .ok_or("text recognition unavailable")?
                .send(job)
                .map_err(|_| "text recognition stopped")?;
            match answer.recv_timeout(budget) {
                Ok(read) => (result.words, result.from_screen) = read?,
                Err(_) => result.timed_out = true,
            }
        }
        result.text_ms = started.elapsed().as_millis() as u64;
        Ok(result)
    }
}

fn spawn_worker() -> Option<mpsc::Sender<Job>> {
    let (tx, rx) = mpsc::channel::<Job>();
    let (ready, started) = mpsc::channel();
    thread::Builder::new()
        .name("dudan-live-text".into())
        .spawn(move || {
            unsafe {
                let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
            }
            let engines: windows::core::Result<Vec<_>> =
                (0..STRIPS).map(|_| OcrEngine::TryCreateFromUserProfileLanguages()).collect();
            let _ = ready.send(engines.is_ok());
            if let Ok(engines) = engines {
                while let Ok(mut job) = rx.recv() {
                    // Only the newest request still matters. Older callers have already moved on.
                    while let Ok(newer) = rx.try_recv() {
                        job = newer;
                    }
                    let _ = job.reply.send(read(&engines, &job));
                }
            }
            unsafe { CoUninitialize() };
        })
        .ok()?;
    match started.recv_timeout(Duration::from_secs(3)) {
        Ok(true) => Some(tx),
        _ => None,
    }
}

/// Is this window, or one of its own children, what you would hit in the middle of the rectangle?
fn shows(hwnd: HWND, rect: &RectDto) -> bool {
    hits(hwnd, rect.x + rect.width / 2, rect.y + rect.height / 2)
}

fn read(engines: &[OcrEngine], job: &Job) -> Result<(Vec<WordDto>, bool), String> {
    if !privacy::unlocked() {
        return Err(privacy::BLOCKED.into());
    }
    let mut pixels = Vec::new();
    if let Some(r) = job.rect {
        let (w, h) = capture_gdi_rect(r.x, r.y, r.width, r.height, &mut pixels, true)?;
        let (sheet, w, h) = add_margin(&pixels, w as usize, h as usize);
        return recognize(&engines[0], &sheet, w, h, job.enlarge, (r.x - MARGIN as i32, r.y - MARGIN as i32))
            .map(|words| (words, true));
    }
    let hwnd = HWND(job.hwnd as *mut _);
    // Some browsers, such as Zen, often leave the page out of the window's own picture. The screen does have it,
    // as long as nothing was on top before and after the copy.
    let seen = in_full_view(hwnd).and_then(|r| {
        let size = capture_gdi_rect(r.left, r.top, r.right - r.left, r.bottom - r.top, &mut pixels, true).ok()?;
        (in_full_view(hwnd) == Some(r)).then_some((size, (r.left, r.top)))
    });
    let from_screen = seen.is_some();
    let ((w, h), corner) = match seen {
        Some(seen) => seen,
        None => (capture_window(hwnd, &mut pixels)?, (job.window.x, job.window.y)),
    };
    let (w, h) = (w as usize, h as usize);
    let parts: Vec<_> = thread::scope(|scope| {
        let readers: Vec<_> = engines
            .iter()
            .enumerate()
            .map(|(i, engine)| {
                let (from, to) = (h * i / engines.len(), h * (i + 1) / engines.len());
                let (top, bottom) = (from.saturating_sub(OVERLAP), (to + OVERLAP).min(h));
                let strip = &pixels[top * w * 4..bottom * w * 4];
                let origin = (corner.0, corner.1 + top as i32);
                let own = corner.1 + from as i32..corner.1 + to as i32;
                scope.spawn(move || {
                    recognize(engine, strip, w, bottom - top, job.enlarge, origin)
                        .map(|words| lines_between(words, own.start - SLACK, own.end + SLACK))
                })
            })
            .collect();
        readers.into_iter().map(|r| r.join().unwrap_or_else(|_| Err("text recognition failed".into()))).collect()
    });
    let mut words = join(parts.into_iter().collect::<Result<_, _>>()?);
    words.truncate(MAX_WORDS);
    Ok((words, from_screen))
}

/// Whole lines only. The words of one line have different heights, so choosing word by word tears a line on a cut apart.
fn lines_between(words: Vec<WordDto>, from: i32, to: i32) -> Vec<Vec<WordDto>> {
    let mut lines: Vec<Vec<WordDto>> = Vec::new();
    for word in words {
        match lines.last_mut() {
            Some(line) if line[0].line == word.line => line.push(word),
            _ => lines.push(vec![word]),
        }
    }
    lines.retain(|line| {
        let top = line.iter().map(|x| x.rect.y).min().unwrap_or(0);
        let bottom = line.iter().map(|x| x.rect.y + x.rect.height).max().unwrap_or(0);
        (from..to).contains(&((top + bottom) / 2))
    });
    lines
}

/// Puts the strips together. A line that two strips read stays one line, with every word once.
fn join(parts: Vec<Vec<Vec<WordDto>>>) -> Vec<WordDto> {
    let mut lines: Vec<Vec<WordDto>> = Vec::new();
    for line in parts.into_iter().flatten() {
        let known = lines.iter().position(|old| old.iter().any(|a| line.iter().any(|b| same_place(&a.rect, &b.rect))));
        match known.map(|at| &mut lines[at]) {
            Some(old) => {
                let new: Vec<_> = line.into_iter().filter(|b| !old.iter().any(|a| same_place(&a.rect, &b.rect))).collect();
                old.extend(new);
                old.sort_by_key(|x| x.rect.x);
            }
            None => lines.push(line),
        }
    }
    let numbered = lines.into_iter().enumerate();
    numbered.flat_map(|(at, line)| line.into_iter().map(move |x| WordDto { line: at as u32, ..x })).collect()
}

fn same_place(a: &RectDto, b: &RectDto) -> bool {
    let inside = |(x, y): (i32, i32), r: &RectDto| (r.x..=r.x + r.width).contains(&x) && (r.y..=r.y + r.height).contains(&y);
    inside(middle(a), b) || inside(middle(b), a)
}

fn middle(r: &RectDto) -> (i32, i32) {
    (r.x + r.width / 2, r.y + r.height / 2)
}

fn recognize(
    engine: &OcrEngine,
    bgra: &[u8],
    width: usize,
    height: usize,
    scale: f32,
    origin: (i32, i32),
) -> Result<Vec<WordDto>, String> {
    let larger = (scale > 1.0).then(|| enlarge(bgra, width, height, scale));
    let (sheet, width, height) = larger.as_ref().map_or((bgra, width, height), |(s, w, h)| (s.as_slice(), *w, *h));
    words_in(engine, sheet, width, height, scale, origin).map_err(|e| format!("text recognition failed: {e}"))
}

fn words_in(
    engine: &OcrEngine,
    bgra: &[u8],
    width: usize,
    height: usize,
    scale: f32,
    origin: (i32, i32),
) -> windows::core::Result<Vec<WordDto>> {
    let writer = DataWriter::new()?;
    writer.WriteBytes(bgra)?;
    let bitmap = SoftwareBitmap::CreateCopyFromBuffer(
        &writer.DetachBuffer()?,
        BitmapPixelFormat::Bgra8,
        width as i32,
        height as i32,
    )?;
    let page = engine.RecognizeAsync(&bitmap)?.join()?;
    let angle = page.TextAngle().and_then(|a| a.Value()).unwrap_or(0.0).to_radians();
    let middle = (width as f64 / 2.0, height as f64 / 2.0);
    let mut words = Vec::new();
    for (line, row) in page.Lines()?.into_iter().enumerate() {
        for word in row.Words()? {
            let r = word.BoundingRect()?;
            let (x, y) = straighten((r.X + r.Width / 2.0, r.Y + r.Height / 2.0), angle, middle);
            let (w, h) = (r.Width / scale, r.Height / scale);
            words.push(WordDto {
                text: word.Text()?.to_string(),
                rect: RectDto {
                    x: origin.0 + (x as f32 / scale - w / 2.0).round() as i32,
                    y: origin.1 + (y as f32 / scale - h / 2.0).round() as i32,
                    width: w.round().max(1.0) as i32,
                    height: h.round().max(1.0) as i32,
                },
                line: line as u32,
            });
        }
    }
    Ok(words)
}

/// Words scattered over a screen make Windows assume a tilted page and report turned positions,
/// sometimes 100 pixels off. Turn them back around the middle of the picture.
fn straighten(point: (f32, f32), angle: f64, middle: (f64, f64)) -> (f64, f64) {
    let (a, b) = (point.0 as f64 - middle.0, point.1 as f64 - middle.1);
    (
        middle.0 + a * angle.cos() - b * angle.sin(),
        middle.1 + a * angle.sin() + b * angle.cos(),
    )
}

fn add_margin(bgra: &[u8], width: usize, height: usize) -> (Vec<u8>, usize, usize) {
    let (w, h) = (width + 2 * MARGIN, height + 2 * MARGIN);
    let mut sheet = median_colour(bgra).repeat(w * h);
    // Leave out the outer two pixels, or the border turns into a stray letter.
    let inset = if width > 12 && height > 12 { 2 } else { 0 };
    for y in inset..height - inset {
        let from = (y * width + inset) * 4;
        let to = ((y + MARGIN) * w + MARGIN + inset) * 4;
        let length = (width - 2 * inset) * 4;
        sheet[to..to + length].copy_from_slice(&bgra[from..from + length]);
    }
    (sheet, w, h)
}

fn median_colour(bgra: &[u8]) -> [u8; 4] {
    let mut colour = [255u8; 4];
    for (channel, value) in colour.iter_mut().take(3).enumerate() {
        let mut counts = [0usize; 256];
        bgra.chunks_exact(4).for_each(|p| counts[p[channel] as usize] += 1);
        let half = bgra.len() / 8;
        let mut seen = 0;
        *value = counts
            .iter()
            .position(|n| {
                seen += n;
                seen > half
            })
            .unwrap_or(255) as u8;
    }
    colour
}

fn enlarge(bgra: &[u8], width: usize, height: usize, scale: f32) -> (Vec<u8>, usize, usize) {
    let (w, h) = ((width as f32 * scale) as usize, (height as f32 * scale) as usize);
    let mut out = vec![255u8; w * h * 4];
    // Work out the columns once. Every row uses the same ones.
    let columns: Vec<(usize, usize, u32)> = (0..w).map(|x| step(x, scale, width)).collect();
    for (y, line) in out.chunks_exact_mut(w * 4).enumerate() {
        let (top, bottom, down) = step(y, scale, height);
        let (top, bottom) = (&bgra[top * width * 4..], &bgra[bottom * width * 4..]);
        for (pixel, &(left, right, across)) in line.chunks_exact_mut(4).zip(&columns) {
            for c in 0..3 {
                let mix = |row: &[u8]| row[left * 4 + c] as u32 * (256 - across) + row[right * 4 + c] as u32 * across;
                pixel[c] = ((mix(top) * (256 - down) + mix(bottom) * down) >> 16) as u8;
            }
        }
    }
    (out, w, h)
}

fn step(at: usize, scale: f32, size: usize) -> (usize, usize, u32) {
    let place = ((at as f32 + 0.5) / scale - 0.5).max(0.0);
    let low = (place as usize).min(size - 1);
    (low, (low + 1).min(size - 1), ((place - low as f32).clamp(0.0, 1.0) * 256.0) as u32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_line_on_a_cut_stays_one_line() {
        let word = |text: &str, x, y, height, line| WordDto { text: text.into(), rect: RectDto { x, y, width: 60, height }, line };
        // "Weekly" reaches below the line and "overview" doesn't, so their middles are on either side of a cut at 213.
        let line = |n| vec![word("Weekly", 10, 206, 18, n), word("overview", 80, 206, 12, n)];
        let upper = [vec![word("Report", 10, 40, 16, 0)], line(1)].concat();
        // The strip below misses a word, sees another one and places the line a pixel higher.
        let lower = vec![word("overview", 80, 205, 12, 0), word("today", 150, 205, 12, 0), word("Notes", 10, 300, 16, 1)];
        for cut in 195..235 {
            let parts = vec![
                lines_between(upper.clone(), -SLACK, cut + SLACK),
                lines_between([line(0), lower[2..].to_vec()].concat(), cut - SLACK, 400),
            ];
            let words = join(parts);
            assert_eq!(words.iter().map(|x| x.text.as_str()).collect::<Vec<_>>(), ["Report", "Weekly", "overview", "Notes"], "{cut}");
            assert_eq!(words.iter().map(|x| x.line).collect::<Vec<_>>(), [0, 1, 1, 2], "{cut}");
        }
        let words = join(vec![lines_between(upper, 0, 221), lines_between(lower, 205, 400)]);
        assert_eq!(words.iter().map(|x| x.text.as_str()).collect::<Vec<_>>(), ["Report", "Weekly", "overview", "today", "Notes"]);
        assert_eq!(words.iter().map(|x| x.line).collect::<Vec<_>>(), [0, 1, 1, 1, 2]);
    }

    #[test]
    fn positions_are_turned_back_around_the_middle() {
        let (x, y) = straighten((100.0, 0.0), std::f64::consts::FRAC_PI_2, (50.0, 50.0));
        assert!((x - 100.0).abs() < 0.001 && (y - 100.0).abs() < 0.001, "{x} {y}");
        assert_eq!(straighten((12.0, 34.0), 0.0, (50.0, 50.0)), (12.0, 34.0));
    }

    #[test]
    fn margin_takes_the_colour_of_the_control_and_drops_its_border() {
        let mut button = [40u8, 80, 200, 255].repeat(20 * 14);
        button[..80].copy_from_slice(&[0u8, 0, 0, 255].repeat(20)); // a dark top border
        let (sheet, w, h) = add_margin(&button, 20, 14);
        assert_eq!((w, h), (20 + 2 * MARGIN, 14 + 2 * MARGIN));
        assert!(sheet.chunks_exact(4).all(|p| p == [40, 80, 200, 255]));
    }

    /// Draws words on a plain picture. None when Windows has no recognition language installed.
    fn drawn(width: i32, height: i32, words: &[(&str, i32, i32)]) -> Option<(OcrEngine, Vec<u8>)> {
        use windows::core::w;
        use windows::Win32::Foundation::COLORREF;
        use windows::Win32::Graphics::Gdi::*;
        let engine = OcrEngine::TryCreateFromUserProfileLanguages().ok()?;
        let mut pixels = Vec::new();
        crate::capture::draw_to_bgra(width, height, &mut pixels, |dc, _, _, _| unsafe {
            let font = CreateFontW(
                -18, 0, 0, 0, 400, 0, 0, 0, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                ANTIALIASED_QUALITY, 0, w!("Segoe UI"),
            );
            let old = SelectObject(dc, font.into());
            let _ = PatBlt(dc, 0, 0, width, height, WHITENESS);
            SetTextColor(dc, COLORREF(0x202020));
            for (text, x, y) in words {
                let _ = TextOutW(dc, *x, *y, &text.encode_utf16().collect::<Vec<_>>());
            }
            SelectObject(dc, old);
            let _ = DeleteObject(font.into());
            Ok(())
        })
        .ok()?;
        Some((engine, pixels))
    }

    #[test]
    fn scattered_words_are_reported_where_they_are() {
        let words = [("Goedkeuren", 60, 40), ("Afkeuren", 820, 110), ("Bekijken", 300, 330), ("Annuleren", 900, 520)];
        let Some((engine, pixels)) = drawn(1100, 600, &words) else { return };
        let read = recognize(&engine, &pixels, 1100, 600, 1.0, (-1440, 200)).unwrap();
        for (text, x, y) in words {
            let r = read.iter().find(|w| w.text == text).unwrap_or_else(|| panic!("{text} not in {read:?}")).rect;
            // The letters start a little below and beside the drawing position.
            assert!((r.x + 1440 - x).abs() <= 6 && (0..=12).contains(&(r.y - 200 - y)), "{text} at {r:?}");
        }
    }

    #[test]
    fn a_tightly_cropped_button_is_readable_with_its_margin() {
        let Some((engine, pixels)) = drawn(96, 30, &[("Opslaan", 14, 3)]) else { return };
        let (sheet, w, h) = add_margin(&pixels, 96, 30);
        let read = recognize(&engine, &sheet, w, h, 1.0, (0, 0)).unwrap();
        assert_eq!(read.iter().map(|w| w.text.as_str()).collect::<Vec<_>>(), ["Opslaan"]);
    }

    #[test]
    fn enlarging_keeps_edges_in_place() {
        let picture = [[0u8, 0, 0, 255], [240, 240, 240, 255]].concat().repeat(2);
        let (out, w, h) = enlarge(&picture, 2, 2, 2.0);
        assert_eq!((w, h), (4, 4));
        assert_eq!((out[0], out[12]), (0, 240));
        assert!(out[4] < out[8]);
    }
}
