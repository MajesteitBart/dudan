//! Short Unicode batches for one focused, readable edit. UIA only observes the field.
//! Field contents stay on the probe thread. A late probe can never send input.

use super::{deliver, key_input, raw_send, Action, INPUT, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE};
use crate::privacy;
use std::sync::{mpsc, Mutex};
use std::thread;
use std::time::{Duration, Instant};
use windows::Win32::Foundation::HWND;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED,
};
use windows::Win32::UI::Accessibility::{
    CUIAutomation8, IUIAutomation2, IUIAutomationElement, IUIAutomationValuePattern,
    UIA_ComboBoxControlTypeId, UIA_EditControlTypeId, UIA_ValuePatternId,
};
use windows::Win32::UI::WindowsAndMessaging::{GetAncestor, GetForegroundWindow, GA_ROOT};

const INTERRUPTED: &str = "typing_interrupted";
pub(crate) const UNVERIFIED: &str = "typing_unverified";
const BATCH_UNITS: usize = 16;

fn plain(text: &str) -> bool {
    !text.is_empty() && text.len() <= 4096 && !text.chars().any(char::is_control)
}

// Each dispatch is separately revocable. Never split an astral character across batches.
fn batches(text: &str, mut send: impl FnMut(&[INPUT]) -> Result<(), String>) -> Result<(), String> {
    let mut batch = Vec::with_capacity(BATCH_UNITS * 2);
    for ch in text.chars() {
        if batch.len() + 2 * ch.len_utf16() > BATCH_UNITS * 2 {
            send(&batch)?;
            batch.clear();
        }
        for &unit in ch.encode_utf16(&mut [0; 2]).iter() {
            batch.push(key_input(0, unit, KEYEVENTF_UNICODE));
            batch.push(key_input(0, unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
        }
    }
    if !batch.is_empty() {
        send(&batch)?;
    }
    Ok(())
}

// Typing may replace a selection. All unselected text must still be in the same order.
fn read_back(before: &str, text: &str, after: &str) -> bool {
    after != before
        && after.match_indices(text).any(|(start, _)| {
            let suffix = &after[start + text.len()..];
            before.starts_with(&after[..start]) && before[start..].ends_with(suffix)
        })
}

pub(super) fn try_type(text: &str, action: &Action<'_>, foreground: u64) -> Result<bool, String> {
    let probe = if foreground != 0 && plain(text) {
        Probe::start(foreground, text.to_owned())
    } else {
        None
    };
    // The value probe can spend 120 ms in another process. Verify the
    // original focus after that wait, before either path can send a key.
    action.verify_target(crate::target::Input::Typing)?;
    let Some(probe) = probe else {
        // No verified value pattern. No input has been issued, so paced typing is still safe.
        return Ok(false);
    };
    deliver_checked(
        text,
        |batch| {
            action.commit(|| {
                if unsafe { GetForegroundWindow() }.0 as usize as u64 != foreground {
                    return Err(INTERRUPTED.into());
                }
                deliver(batch, raw_send)
            })
        },
        || probe.finish(),
        || action.check_step(),
    )?;
    Ok(true)
}

// Never expose a retryable stale-ticket error after dispatch. The RPC worker must
// still see a privacy block before reporting the interrupted typing to the client.
fn deliver_checked(
    text: &str,
    send: impl FnMut(&[INPUT]) -> Result<(), String>,
    read: impl FnOnce() -> bool,
    check: impl FnOnce() -> Result<(), String>,
) -> Result<(), String> {
    let interrupted = |e: String| {
        if e == privacy::BLOCKED {
            e
        } else {
            INTERRUPTED.into()
        }
    };
    batches(text, send).map_err(interrupted)?;
    let verified = read();
    check().map_err(interrupted)?;
    if verified {
        Ok(())
    } else {
        Err(UNVERIFIED.into())
    }
}

struct Probe {
    sent: mpsc::Sender<()>,
    verified: mpsc::Receiver<bool>,
}

impl Probe {
    fn start(foreground: u64, text: String) -> Option<Self> {
        let (ready, started) = mpsc::channel();
        let (sent, wait) = mpsc::channel();
        let (result, verified) = mpsc::channel();
        thread::Builder::new()
            .name("dudan-type-check".into())
            .spawn(move || {
                // A hung provider must not retain an unbounded queue of text or block cancellation.
                static BUSY: Mutex<()> = Mutex::new(());
                let Ok(_busy) = BUSY.try_lock() else { return };
                unsafe {
                    if CoInitializeEx(None, COINIT_MULTITHREADED).is_err() {
                        return;
                    }
                    let ok = observe(foreground, &text, ready, wait);
                    let _ = result.send(ok == Some(true));
                    CoUninitialize();
                }
            })
            .ok()?;
        started.recv_timeout(Duration::from_millis(120)).ok()?;
        Some(Self { sent, verified })
    }

    fn finish(self) -> bool {
        self.sent.send(()).is_ok()
            && self.verified.recv_timeout(Duration::from_millis(450)) == Ok(true)
    }
}

unsafe fn observe(
    foreground: u64,
    text: &str,
    ready: mpsc::Sender<()>,
    wait: mpsc::Receiver<()>,
) -> Option<bool> {
    let hwnd = HWND(foreground as usize as _);
    let allowed =
        || GetForegroundWindow() == hwnd && privacy::unlocked_cached() && privacy::shareable(hwnd);
    if !allowed() {
        return None;
    }
    let auto: IUIAutomation2 =
        CoCreateInstance(&CUIAutomation8, None, CLSCTX_INPROC_SERVER).ok()?;
    auto.SetConnectionTimeout(50).ok()?;
    auto.SetTransactionTimeout(60).ok()?;
    let field = auto.GetFocusedElement().ok()?;
    let kind = field.CurrentControlType().ok()?;
    if (kind != UIA_EditControlTypeId && kind != UIA_ComboBoxControlTypeId)
        || !field.CurrentIsEnabled().ok()?.as_bool()
        || field.CurrentIsOffscreen().ok()?.as_bool()
    {
        return None;
    }
    // Focus is global. Trace it to a native root before reading any value.
    let walker = auto.ControlViewWalker().ok()?;
    let mut node = field.clone();
    let mut bound = false;
    for _ in 0..16 {
        let native = node.CurrentNativeWindowHandle().ok()?;
        if !native.0.is_null() {
            bound = GetAncestor(native, GA_ROOT) == hwnd;
            break;
        }
        node = walker.GetParentElement(&node).ok()?;
    }
    if !bound || !allowed() {
        return None;
    }
    let pattern: IUIAutomationValuePattern = field.GetCurrentPatternAs(UIA_ValuePatternId).ok()?;
    if pattern.CurrentIsReadOnly().ok()?.as_bool() {
        return None;
    }
    let read = |element: &IUIAutomationElement| -> Option<String> {
        if !allowed()
            || !element.CurrentHasKeyboardFocus().ok()?.as_bool()
            || element.CurrentIsPassword().ok()?.as_bool()
            || !auto
                .CompareElements(element, &auto.GetFocusedElement().ok()?)
                .ok()?
                .as_bool()
        {
            return None;
        }
        let value = pattern.CurrentValue().ok()?;
        if value.len() > 16384 {
            return None;
        }
        String::from_utf16(&value).ok()
    };
    let before = read(&field)?;
    ready.send(()).ok()?;
    wait.recv_timeout(Duration::from_secs(2)).ok()?;
    let deadline = Instant::now() + Duration::from_millis(350);
    loop {
        if read_back(&before, text, &read(&field)?) {
            return Some(allowed());
        }
        if Instant::now() >= deadline {
            return Some(false);
        }
        thread::sleep(Duration::from_millis(12));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unicode_batches_preserve_scalars_and_bound_each_dispatch() {
        let text = "abcdefghijklmno🦉 een héél nieuw blad";
        assert!(plain(text));
        for invalid in ["", "tab\t", "line\n", "carriage\r", "nul\0"] {
            assert!(!plain(invalid));
        }
        let mut received = String::new();
        batches(text, |inputs| {
            assert!(inputs.len() <= BATCH_UNITS * 2);
            let units: Vec<_> = inputs
                .chunks_exact(2)
                .map(|pair| unsafe {
                    let down = pair[0].Anonymous.ki;
                    let up = pair[1].Anonymous.ki;
                    assert_eq!(down.dwFlags, KEYEVENTF_UNICODE);
                    assert_eq!(up.dwFlags, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP);
                    assert_eq!(down.wScan, up.wScan);
                    assert_eq!(down.dwExtraInfo, super::super::injection_tag());
                    down.wScan
                })
                .collect();
            received.push_str(&String::from_utf16(&units).unwrap());
            Ok(())
        })
        .unwrap();
        assert_eq!(received, text);
    }

    #[test]
    fn sixty_six_characters_take_five_dispatches_and_abort_stops_the_rest() {
        let text = "https://example.invalid/".to_owned() + &"x".repeat(42);
        assert_eq!(text.len(), 66);
        let mut calls = 0;
        batches(&text, |_| {
            calls += 1;
            Ok(())
        })
        .unwrap();
        assert_eq!(calls, 5);
        calls = 0;
        let result = batches(&text, |_| {
            calls += 1;
            if calls == 2 {
                Err("aborted".into())
            } else {
                Ok(())
            }
        });
        assert!(result.is_err());
        assert_eq!(calls, 2);
    }

    #[test]
    fn spindle_atlas_label_round_trips_through_the_batched_field() {
        let label = "Zilte maan boven de duinen 🧵";
        let mut field = String::new();
        batches(label, |events| {
            let pressed: Vec<_> = events
                .chunks_exact(2)
                .map(|pair| unsafe { pair[0].Anonymous.ki.wScan })
                .collect();
            field.push_str(&String::from_utf16(&pressed).unwrap());
            Ok(())
        })
        .unwrap();
        assert!(read_back("Klosnaam", label, &field));
        field.pop();
        assert!(!read_back("Klosnaam", label, &field));
    }

    #[test]
    fn autocomplete_after_full_delivery_is_unverified_and_never_retyped() {
        let text = "Dune glass collection";
        let mut batches_sent = 0;
        let result = deliver_checked(
            text,
            |_| {
                batches_sent += 1;
                Ok(())
            },
            || read_back("", text, "Dune glass collection 2027"),
            || Ok(()),
        );
        assert_eq!(batches_sent, 2);
        assert_eq!(result, Err("typing_unverified".into()));
    }

    #[test]
    fn a_stale_guard_after_dispatch_never_looks_retryable() {
        let mut sent = 0;
        let result = deliver_checked(
            "Cobalt weathervanes on a hillside",
            |_| {
                sent += 1;
                if sent == 2 {
                    Err("stale frame".into())
                } else {
                    Ok(())
                }
            },
            || panic!("partial delivery cannot reach read-back"),
            || Ok(()),
        );
        assert_eq!(sent, 2);
        assert_eq!(result, Err("typing_interrupted".into()));
        assert_eq!(
            deliver_checked("one", |_| Ok(()), || true, || Err("stale frame".into())),
            Err("typing_interrupted".into())
        );
    }

    #[test]
    fn readback_requires_the_whole_insertion_or_selection_replacement() {
        assert!(read_back("AB", "é🦉", "Aé🦉B"));
        assert!(read_back("old", "abc", "abc"));
        assert!(read_back("a cat!", "dog", "a dog!"));
        assert!(!read_back("abc", "abc", "abc"));
        assert!(!read_back("", "abc", "ac"));
        assert!(!read_back("AB", "abc", "AabcBB"));
        assert!(!read_back("abc", "c", "abccx"));
    }
}
