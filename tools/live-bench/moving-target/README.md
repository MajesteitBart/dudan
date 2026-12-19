# Moving target

Dudan Live’s experimental local visual matcher only recognizes solid-color shapes. It is off by default. Set `DUDAN_LIVE_EXPERIMENTAL_REFLEX=1` before starting Dudan to try it. Scores on this exercise measure the specialized matcher and do not establish general visual reaction speed.

Open [index.html](index.html) directly in a browser on a disposable Windows desktop. No server, extensions or network access are needed for the page. A run uses a random seed. For a matched comparison, open the file with the same query string, for example `?seed=17`, and keep the window size, zoom, scaling and display refresh rate fixed.

1. Give the canvas at least 400 × 240 CSS pixels. Leave the tab visible and the window stationary. The first circle stays still until clicked.
2. With the matching Windows client and helper, enable Dudan Live and screen control. On an authorized test account, say “For the next 65 seconds, keep clicking each red circle with a white ring whenever it appears. Ignore the other shapes.” Verify the selected practice circle and repeat limits before approving. The active caption should identify the rule.
3. The practice click starts a 60-second run. The extra five seconds in the rule allow for initial capture and grounding. Each scored target stays visible until hit, expiry or the end of the run. Some move, disappear early or appear beside a lookalike. The last unclicked target counts as a miss. Leave the mouse and keyboard alone during the run. Wait for the rule to end before exporting.
4. Choose **Export JSON** and score the download from the repository root.

```powershell
node tools/live-bench/moving-target/score.mjs "$HOME/Downloads/moving-17.json"
```

The example filename assumes seed 17. The export also works with `node tools/live-bench/bench.mjs score <file>`. Keep the recording and results private. Use separate runs to test speaking a correction, pressing a key and switching windows. A stopped rule should leave the remaining targets untouched.

## What the numbers cover

The page records the appearance just before drawing in an animation frame and the browser's delivery of a trusted click. Each hit uses the last rendered position. Times use the page's monotonic clock. The reaction distribution includes correct clicks only. Wrong clicks and expired appearances stay in the report. An in-page click outside the canvas is unsafe. The page cannot see clicks outside the tab, physical display scanout or the exact instant Windows delivered input. Check those independently. A hidden tab or resize invalidates the run.

Dudan Live uses one approved target in the foreground window, for at most 65 seconds or 1,200 left clicks. A named selection control must be unique in a complete accessibility scan. A drawn target needs a distinctive connected color region and a stable drawing surface. The default signature threshold is 95 out of 100. To compare thresholds, set the Windows client's JVM property `-Ddudan.reflex.threshold=98` and record it with the result. The helper accepts 90 to 100. A target that stays visible near the previous point is ignored until it disappears or relocates. The helper reports only the number of dispatched clicks. Score the page to establish how many landed.

For **offline** checks without a desktop, run the following commands. The native timing test uses synthetic 1280 × 720 frames already in memory and a recording callback. It excludes Windows capture, accessibility calls, cursor travel and browser delivery.

```powershell
node --test tools/live-bench/moving-target/score.test.mjs
cargo test --release --locked --manifest-path desktop/native/dudan-live-win/Cargo.toml -j 3 reflex:: -- --skip real_hooks_recognise_own_mouse_and_key_input --nocapture
```
