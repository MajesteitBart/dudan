//! Reads the text of one window with the recognition that ships with Windows. Nothing leaves the PC.
use std::sync::{mpsc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use serde::Serialize;
use windows::Graphics::Imaging::{BitmapPixelFormat, SoftwareBitmap};
use windows::Media::Ocr::OcrEngine;
use windows::Storage::Streams::DataWriter;
use windows::Win32::Foundation::{HWND, POINT};
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};
use windows::Win32::UI::WindowsAndMessaging::{GetAncestor, WindowFromPoint, GA_ROOT};

use crate::capture::{capture_gdi_rect, capture_window};
use crate::privacy;
use crate::protocol::RectDto;
use crate::uia::resolve_and_guard_target_hwnd;

const DEFAULT_BUDGET_MS: u64 = 150;
const MAX_BUDGET_MS: u64 = 600;
const MAX_WORDS: usize = 800;
/// A whole window is read in this many strips at once, about three times faster than in one piece.
const STRIPS: usize = 4;
/// Strips overlap by a line of text, so a line on a cut is complete in one of them.
const OVERLAP: usize = 30;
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
    pub timed_out: bool,
    pub text_ms: u64,
}

struct Job {
    hwnd: usize,
    window: RectDto,
    rect: Option<RectDto>,
    enlarge: f32,
    reply: mpsc::Sender<Result<Vec<WordDto>, String>>,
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
                Ok(words) => result.words = words?,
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
    let middle = POINT {
        x: rect.x + rect.width / 2,
        y: rect.y + rect.height / 2,
    };
    unsafe {
        let hit = WindowFromPoint(middle);
        hit == hwnd || GetAncestor(hit, GA_ROOT) == hwnd
    }
}

fn read(engines: &[OcrEngine], job: &Job) -> Result<Vec<WordDto>, String> {
    if !privacy::unlocked() {
        return Err(privacy::BLOCKED.into());
    }
    let mut pixels = Vec::new();
    if let Some(r) = job.rect {
        let (w, h) = capture_gdi_rect(r.x, r.y, r.width, r.height, &mut pixels, true)?;
        let (sheet, w, h) = add_margin(&pixels, w as usize, h as usize);
        return recognize(&engines[0], &sheet, w, h, job.enlarge, (r.x - MARGIN as i32, r.y - MARGIN as i32));
    }
    let (w, h) = capture_window(HWND(job.hwnd as *mut _), &mut pixels)?;
    let (w, h) = (w as usize, h as usize);
    let parts: Vec<_> = thread::scope(|scope| {
        let readers: Vec<_> = engines
            .iter()
            .enumerate()
            .map(|(i, engine)| {
                let (from, to) = (h * i / engines.len(), h * (i + 1) / engines.len());
                let (top, bottom) = (from.saturating_sub(OVERLAP), (to + OVERLAP).min(h));
                let strip = &pixels[top * w * 4..bottom * w * 4];
                let origin = (job.window.x, job.window.y + top as i32);
                let own = job.window.y + from as i32..job.window.y + to as i32;
                scope.spawn(move || {
                    recognize(engine, strip, w, bottom - top, job.enlarge, origin).map(|mut words| {
                        words.retain(|x| own.contains(&(x.rect.y + x.rect.height / 2)));
                        words
                    })
                })
            })
            .collect();
        readers.into_iter().map(|r| r.join().unwrap_or_else(|_| Err("text recognition failed".into()))).collect()
    });
    let (mut words, mut next) = (Vec::new(), 0);
    for part in parts {
        // Line numbers start again in every strip. Keep them unique across the window.
        let part = part?;
        let last = part.iter().map(|x| x.line + 1).max().unwrap_or(0);
        words.extend(part.into_iter().map(|x| WordDto { line: x.line + next, ..x }));
        next += last;
    }
    words.truncate(MAX_WORDS);
    Ok(words)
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
