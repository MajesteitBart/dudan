# Live screen list test

Can a PC find "New issue" on the screen and click it by itself, without asking a cloud model? This test joins three sources into one list of what is on screen and measures how fast and how reliably that list leads to the right click:

- **Text:** the recognition that ships with Windows.
- **Labels:** the accessibility names and types that apps give their controls.
- **Boxes:** a small detector that finds controls in a picture.

It is separate from the app. Everything runs in Chrome on a Windows desktop that is never shown, so no window takes focus and the real mouse and keyboard stay untouched.

## Results, 22 December 2026

Measured on a Core i5-13600KF with a GTX 1060 6 GB.

**Use text and labels. Leave the detector out for now.** It added no correct answers and reacted more slowly than text alone.

### Finding a named control on unseen pages

Nine websites in two window sizes, opened once after all rules were fixed. English and Dutch, light and dark.

| Sources | Named by visible words | Named icons | Wrong control | Empty spot |
|---|---:|---:|---:|---:|
| Text and labels | 277 of 300 | 49 of 54 | 0 | 0 |
| Labels only | 276 of 300 | 52 of 54 | 0 | 0 |
| Text only | 209 of 300 | 10 of 54 | 0 | 6 |
| Boxes (TargetFinder), text and labels | 276 of 300 | 49 of 54 | 0 | 0 |
| Boxes (TargetFinder) and text | 184 of 300 | 12 of 54 | 1 | 7 |

Every other request was refused, which is the intended answer when the match is unclear. With text and labels, all 90 requests for something that wasn't there and all 8 requests that fit two places were refused too.

Asking for something that is almost there, such as "Projects" when the page says "Project" or a number that is one off, was refused in 272 of 273 cases. The other one clicked plain text with exactly that name.

On the painted test page, which has no labels at all, text found all 12 items. Labels found none.

### Clicking a target that moves among lookalikes

The target appears among six similar buttons in a new place, in light or dark. In a third of the rounds it is set to swap with a lookalike 20 to 160 ms later. A hit is a round that ended on the target. A wrong click hit a lookalike first, so a round can count for both. Reaction runs from the last change in the page to the click arriving. Three runs of 14 seconds each.

| Sources | Hits | Wrong clicks | Rounds with a swap | Median | 95th percentile | Within 150 ms | Median per run |
|---|---:|---:|---:|---:|---:|---:|---:|
| Text and labels | 77 of 77 | 2 | 11 | 100 ms | 277 ms | 65 | 83 to 125 ms |
| Text only | 79 of 79 | 4 | 10 | 68 ms | 184 ms | 74 | 55 to 88 ms |
| Labels only | 82 of 82 | 7 | 7 | 77 ms | 267 ms | 77 | 64 to 85 ms |
| Boxes (TargetFinder) and text | 77 of 77 | 4 | 15 | 100 ms | 158 ms | 72 | 81 to 115 ms |

**Every wrong click came right after a swap.** Text with or without labels hit the wrong button at most 27 ms after it. A change needs about 25 ms to show up in a capture, so those could hardly have been avoided. Labels alone clicked wrong up to 140 ms after a swap, because they lag behind the screen.

Speed varies from run to run. The cause is unknown.

## What the app should copy

- **Look again as the very last step.** Compare the target's pixels right before the click, strictly. "Goedkeuren" and "Goedkeuring" differ in only a few.
- **Don't click when text and label contradict each other.** The label is probably out of date.
- **Be strict about word endings and numbers.** Accept letters that text recognition mixes up. Never accept "Projects" for "Project" or order 1043 for order 1042.
- **Undo the tilt.** Windows assumes a tilted page when words are scattered and returns turned positions, up to 105 pixels off in this test. Correcting for `TextAngle` brought that down to 2.
- **Read a single button with a margin in its own colour.** Without it, Windows finds no text. This takes about 4 ms.
- **Enlarge small print 1.5 times** for a careful look. It costs about 25 ms at 1280 pixels wide.

## Limits

- Only pages in Chrome were tested. Native Windows apps may offer fewer labels.
- The correct answers come from the page's own names, which are also the source of the labels. That favours labels.
- Labels were given all the time they needed, about 50 to 180 ms per page. The app currently allows 65 ms.
- Clicks go straight to the browser. The app's own capture and mouse input will add time.
- Requests use the control's exact name. Turning "the button to add one" into "New issue" is still the planner's job.

## Run it

Needs Windows, Chrome and Python 3.12.

```powershell
uv venv .venv --python 3.12
uv pip install --python .venv/Scripts/python.exe -r requirements.txt
.venv/Scripts/python.exe bench.py collect own
.venv/Scripts/python.exe bench.py collect final
.venv/Scripts/python.exe bench.py score own final
.venv/Scripts/python.exe bench.py motion both
python -m unittest test_match
```

Run timing tests one at a time. Pages, screenshots and results go to `artifacts/screen-list/`, which Git ignores. Don't commit screenshots of real sites. Before tuning a rule, replace the `final` sites so the last check stays fair.

Scoring compares all detectors by default and needs their models. Convert them once in a separate environment with `ultralytics==8.4.252` (the version the safety check was tested with) or `rfdetr[onnx]` installed, then place them in `artifacts/screen-list/models/`:

```powershell
python convert.py yolo26n-1280.pt tf-n1280.onnx 800 1280
```

`convert.py` first opens a checkpoint with PyTorch's restricted loader, which refuses anything but tensors and the network layers it lists. [TargetFinder](https://github.com/AHMEDBENAKOUCHE/target_finder_toolkit) and the first [OmniParser](https://huggingface.co/microsoft/OmniParser-v2.0) detector build on AGPL code, so check the licence before shipping either. [UI-DETR-1](https://huggingface.co/racineai/UI-DETR-1) is MIT.
