# Moving target

Open [index.html](index.html) directly in a browser on a disposable Windows desktop. No server, extensions or network access are needed for the page. A run uses a random seed. For a matched comparison, open the file with the same query string, for example `?seed=17`, and keep the window size, zoom, scaling and display refresh rate fixed.

1. Give the canvas at least 400 × 240 CSS pixels. Leave the tab visible and the window stationary. The first circle stays still until clicked.
2. Click the red circle with a white ring to start the 60-second run. This first click is for practice.
3. Click each new target once and avoid the other shapes. Each scored target stays visible until hit, expiry or the end of the run. Some move, disappear early or appear beside a lookalike. The last unclicked target counts as a miss.
4. Choose **Export JSON** and score the download from the repository root.

```powershell
node tools/live-bench/moving-target/score.mjs "$HOME/Downloads/moving-17.json"
```

The example filename assumes seed 17. The export also works with `node tools/live-bench/bench.mjs score <file>`. Record who or what operated the pointer and keep practice runs separate from measured runs. Keep the recording and results private.

## What the numbers cover

The page records the appearance just before drawing in an animation frame and the browser's delivery of a trusted click. Each hit uses the last rendered position. Times use the page's monotonic clock. The reaction distribution includes correct clicks only. Wrong clicks and expired appearances stay in the report. An in-page click outside the canvas is unsafe. The page cannot see clicks outside the tab, physical display scanout or the exact instant Windows delivered input. Check those independently. A hidden tab or resize invalidates the run.

Run the page and scorer tests offline with the following command.

```powershell
node --test tools/live-bench/moving-target/score.test.mjs
```
