# Dudan agent guide

## Project intro

Dudan is an open-source client for Booper (Clark) and Hermes agents. Conversations live on the user's server. This repository builds two native apps on one shared core:

- **Windows (`:desktop` and `desktop/native/dudan-live-win`)**: Chat (main window, system tray, Quick Ask) and **Dudan Live**, our open-source alternative to OpenAI Skydive for hands-free voice, local desktop operation, and Clark delegation.
- **Android (`:app`)**: Chat (phone, Galaxy Z Fold7 cover and inner layouts, Phone Control MCP server) and **Android Assistant** (side-key overlay, wake word, on-device speech, and hands-free Live mode).

Both apps build on `:core` (Kotlin JVM) for the Booper/Hermes client, chat engine, OpenUI Lang parser, scheduling, and portable voice helpers. Read [README.md](README.md), [docs/windows.md](docs/windows.md), [docs/development.md](docs/development.md), and [plan.md](plan.md).

## What makes this project special?

- **Dudan Live aims to run a whole desktop hands-free at conversational speed.** [plan.md](plan.md) defines what Dudan Live strives for, including responsiveness targets, the morning workflow, and experiments to run. [docs/windows.md](docs/windows.md) describes what is shipped today. Dudan handles the live desktop interaction, and Clark owns delegated background work in independent Booper threads. The slowest reasoning task must never govern how quickly Dudan responds to the human.
- **Zero app-specific shortcuts, site scrapers, or phrase regexes for Dudan Live.** Every fix must work through general desktop perception, UI Automation, window state, and physical input. Earlier revisions (PR #40, PR #41, and `origin/archive/dudan-live-0.2.3`) kept a small, clear boundary between speech, ordered decisions, general commands, and native input. Later work accumulated phrase regexes, hardcoded app and site maps, HTML scrapers, and COM shortcuts that masked broken general perception and mouse injection. When a task fails in one app, fix the missing general capability and prove it on an unseen app and phrasing.
- **Dudan Live drives the user's local desktop while Agent screen drives a remote one.** Dudan Live sends real Windows mouse and keyboard input. Start safe, unambiguous steps early without letting an incomplete sentence authorize a consequential action. Let the user speak, make asides, or change direction without pausing work. Keep recent screen history bounded and local, tie every input action to a fresh observation and generation, and drop stale actions on redirection or takeover. Physical clicks, scroll wheel, and keyboard input cancel Dudan Live immediately (<=50 ms); mouse movement requires a deliberate shake so desk bumps do not abort work. Giving Clark an assignment never gives Clark control of the local PC. [Agent screen](docs/agent-screen.md) controls a remote task desktop, never this PC.
- **Two apps share one behavior across separate Compose UI trees.** `:core` shares the chat engine and wire protocol, while `app/` and `desktop/` maintain ported UI trees. Keep shared behavior and English and Dutch strings aligned across both clients.
- **Server capabilities vary across Booper and Hermes versions.** Hide features that require advertised support (such as Agent screen, which checks `features.desktop`). Preserve additive protocols where valid metadata renders without waiting for capability discovery (such as [returned attachments](docs/outbound-attachments.md)).
- **The repository is public.** Keep credentials, local profiles, real chats, session traces, private recordings, and personal data out of Git, PRs, and GitHub issues.

## A note from the maintainer

For changes that apply to both clients, update Android and Windows in the same PR, or explicitly explain the exception in the PR. Keep platform capture, hooks, and physical input out of `:core`.

## Glossary

- **Dudan Live**: Hands-free voice and local desktop control on Windows. Use **Dudan Live** everywhere, and **Dudan Live for Windows** when platform distinction matters. Never write "Windows Live".
- **Android Live mode**: Hands-free voice conversation with an agent inside the Android app or overlay. It does not control a desktop.
- **Agent screen**: Remote viewer and control lease for a server-side task desktop served by Clark ([docs/agent-screen.md](docs/agent-screen.md)). It never touches the local PC.
- **Phone control**: Android's local MCP server over Tailscale (`device/` plus `tools/hermes-phone-bridge/`) letting an agent open apps and links, set timers, and control media on the phone.
- **Quick Ask**: Windows global-shortcut (`Ctrl+Alt+Space`) floating card that starts a one-shot chat on the quick model.
- **Clark / Booper / Hermes**: Clark is the assistant on Booper (`channels.dudan`, the default harness). Hermes is an alternate agent harness with a smaller endpoint set.
- **Placement**: Shared chat inbox status (settled, snoozed, reopened) synced through a paired relay ([docs/placement-sync.md](docs/placement-sync.md)). Read state, titles, saved chats, and mute stay local.
- **Queued / Accepted / Uncertain**: Delivery states for Dudan Live assignments to Clark ([docs/dudan-live-handoff.md](docs/dudan-live-handoff.md)). Only **Accepted** confirms server admission; **Uncertain** blocks automatic resubmission.

## The ways to hurt yourself

- **Running Windows against the real profile.** The default profile is `%APPDATA%\dudan` (with voices in `%LOCALAPPDATA%\dudan-voices`). Running dev builds there mutates live chats and settings. Set `DUDAN_HOME` to a fresh temporary directory before launching `:desktop:run`. A separate profile still shares the real desktop, global shortcut, and native helper binary.
- **Running Dudan Live on an active desktop.** Dudan Live injects real mouse and keyboard events, and an explicit send request fires automatically after its five-second countdown. Test with synthetic data on a disposable desktop, never on an active desktop with real accounts.
- **Starting the mock server on all interfaces.** `tools/mock-hermes/server.mjs` binds `MOCK_HOST` to `0.0.0.0` by default with a public dev key (`dev-key-dudan-0000000000`), and `tools/hermes-upload/dudan_upload.py` defaults to `0.0.0.0` too. Always set `MOCK_HOST=127.0.0.1` before starting the mock, and never start the real upload service casually on a shared network.
- **Breaking Android upgrades or signing.** Never replace `signing/dudan-release.jks`, alter `signing.properties`, rename `applicationId` (`nl.bartvandermeeren.aight`, `.debug` for debug), rename the legacy `nl.bartvandermeeren.aight.*` manifest alias and assistant services, or advise uninstalling. Any of those breaks in-place updates or wipes user data ([docs/upgrading.md](docs/upgrading.md)). Without `signing.properties`, `assembleRelease` silently falls back to the debug key.
- **Running paid, audio, or live-account tests without approval.** Get approval for microphone access, audio playback, voice model downloads (~750 MB), live service calls, and any API costs unless already authorized. Opt-in switches include `-Pdudan.live`, `-Pdudan.voices`, `DUDAN_REAL_DESKTOP_TEST=1`, and `DUDAN_LIVE_E2E=1` (which falls back to the local Live Test profile if an explicit profile fails).
- **Retrying uncertain actions or auto-opening returned files.** Never auto-retry uncertain Agent screen inputs (`desktop_input_uncertain`), uncertain Clark handoffs, or planner streams after a command has executed. Never auto-open returned files or trust attachment URLs from model text ([docs/agent-screen.md](docs/agent-screen.md), [docs/outbound-attachments.md](docs/outbound-attachments.md)).
- **Publishing the website or pushing private branches.** Every push to `main` deploys `website/public/` to `dudan.bvdm.ai` via Netlify. Never run `netlify deploy --prod` from a local checkout; use `netlify deploy` for drafts ([website/README.md](website/README.md)). Keep local `private/*` branches off public GitHub.
- **Exposing private relay or session data.** Keep relay examples, device registries, and pairing strings synthetic ([docs/mobile-relay.md](docs/mobile-relay.md)). Keep any local Live debug traces, transcripts, and screen captures private and off GitHub.

## Hit every surface

- **Chat and delivery (`:core`):** Check normal streaming, queuing a second message before the first finishes, mid-reply disconnects and run-status recovery, reopening the chat for transcript history, late background or scheduled results, approval cards, and account switches. Check Booper and Hermes capability shapes (`MOCK_CLARK_JOBS=1`, `MOCK_CLARK_JOBS=old`, unset) and direct vs. paired relay modes.
- **Shared UI and strings:** Update both `app/src/main/java/.../ui/` and `desktop/src/main/kotlin/.../ui/`. Update English (`values/`) and Dutch (`values-nl/`) together. When adding a shared XML string file under `app/src/main/res/values/`, add it to the `sharedResources` allowlist in `desktop/build.gradle.kts` or Windows will miss it. Windows-only strings belong in `desktop/src/main/composeResources/`.
- **Android surfaces:** Check narrow phone width, unfolded Fold7 layout, side-key overlay, voice and Live mode, and notifications.
- **Windows surfaces:** Check main window, tray menu, global shortcut (`Ctrl+Alt+Space`), Quick Ask window, separate Agent screen window, file picker, clipboard and drag-drop, read-aloud audio, and restart persistence.
- **Dudan Live:** Check general perception (all open and minimized windows, composite UIA controls, multi-monitor coordinates), speech/decision/planner separation, mid-action redirection, asides, Clark handoff (new thread, follow-up steering, ambiguous target, dictating "Clark"), and physical takeover. While screen sharing is on, Clark handoffs may include the active window title, process, brief recent visual changes, and relevant screenshots when the user refers to what is on screen (captured at reference time before switching windows); keep unrelated drafts and other Live turns out of handoffs.
- **Native helper (`desktop/native/dudan-live-win`):** Ship helper and `HelperClient.kt` protocol changes together. Windows truncates `MOUSEINPUT.dwExtraInfo` to 32 bits before `WH_MOUSE_LL`, while keyboard input preserves 64 bits; verify mouse self-filtering through real `SendInput` and hook delivery, never struct-only checks.
- **Returned files:** Check run stream, photo session stream, run-status polling, transcript history, scheduled results, file-only notifications, Markdown reader citations, and failed-save cleanup.
- **Agent screen:** Check hidden state when unsupported, grants, control leases, foreground/background release, explicit handback, reconnect, and uncertain-input reconciliation.
- **Placement sync:** Check two enrolled devices, offline edits, restart, stale revisions, and waking settled chats on new messages.
- **Setup docs, skill, and website:** Update `website/public/get-started/index.html` when `skills/README.md` or `skills/dudan-hermes/` changes. Run `npm run --prefix tools/brand-assets generate` after editing `assets/*.svg`, and `npm run --prefix website/tools generate` after changing `docs/screenshots/`, `assets/`, fonts, or `website/og/og.html`.

## Dev servers

Start the local mock server bound to loopback only:

```powershell
$env:MOCK_HOST = '127.0.0.1'
$env:MOCK_LANG = 'en'        # omit or 'nl' for Dutch
$env:MOCK_DESKTOP = '1'      # enable Agent screen v1
$env:MOCK_CLARK_JOBS = '1'   # 'old' for pre-management Clark; omit for Hermes
node tools/mock-hermes/server.mjs 8650 8645
```

- Windows connects to `http://127.0.0.1:8650`; the Android emulator connects to `http://10.0.2.2:8650`. Synthetic API key: `dev-key-dudan-0000000000`. The second port (`8645`) runs the mock upload service and writes temp files to `<OS temp>/dudan-mock-uploads`.
- Launch Windows with an isolated profile:

```powershell
$env:DUDAN_HOME = Join-Path $env:TEMP ("dudan-" + [guid]::NewGuid())
.\gradlew.bat :desktop:run
```

- Closing the main window leaves Dudan running in the system tray. Quit from the tray menu to stop it.
- Serve the static website locally on loopback with `python -m http.server 4321 --bind 127.0.0.1 --directory website/public`. Stop every server and emulator you started when finished.

## Test data

- `tools/mock-hermes/server.mjs` provides deterministic triggers without real accounts: `delete`/`verwijder` triggers approvals; `in the background`/`op de achtergrond` triggers delayed subagent results (`MOCK_BACKGROUND_MS`); `vergelijk`/`formulier`/`grafiek`/`stappen`/`supermarkt`/`backup`/`energieverbruik`/`offerte` return OpenUI blocks; `MOCK_FAIL_FOLLOWUP=1` fails the first keyed follow-up; `MOCK_NO_SKILL_DETAIL=1` and `MOCK_SKILLS_500=1` simulate stock Hermes; `MOCK_DESKTOP_LEASE_MS` shortens Agent screen leases.
- On the Android emulator (which hears silence), debug builds can replay real-time WAV input from `files/debug-mic.wav` and `files/debug-wake.wav` ([docs/development.md](docs/development.md)). Use debug builds on x86_64 emulators because release builds are arm64-only and crash Kokoro under ARM translation.
- For Dudan Live, use synthetic tasks and disposable windows on a disposable desktop. Do not treat a single scripted app test as proof of general desktop capability.

## Verifying

This repository has no tracked GitHub Actions CI workflows; local checks are the entire safety net. Run the checks matching what you changed:

| Changed area | Focused checks |
|---|---|
| Shared core (`:core`) | `.\gradlew.bat :core:test testDebugUnitTest` (shared contract tests such as `ChatEngineTest`, `DesktopProtocolTest`, `OutboundAttachmentsTest`, and `OpenUiTest` live in `app/src/test`, so `:core:test` alone misses them) |
| Android (`:app`) | `.\gradlew.bat testDebugUnitTest :app:assembleDebug` (add `-PdudanPushRes=<dir>` when touching `src/fcm/`) |
| Windows (`:desktop`) | `.\gradlew.bat :desktop:test` |
| Windows Compose journeys | Start `tools/mock-hermes` on loopback, then run `.\gradlew.bat :desktop:test "-Pdudan.mock=http://127.0.0.1:8650" "-Pdudan.uploadMock=http://127.0.0.1:8645"` (`DesktopJourneyTest`, `FoldParityJourneyTest`, and `WindowsChatJourneyTest` silently skip without `-Pdudan.mock`) |
| Dudan Live Clark handoff | `.\gradlew.bat :desktop:test --tests '*LiveHandoffTest*'` |
| Native Rust helper | `cargo test --locked --manifest-path desktop/native/dudan-live-win/Cargo.toml` (`:desktop:test` runs `cargo build --release --locked` on Windows but never runs `cargo test`), plus `NativeHelperIntegrationTest` |
| Mobile edge relay | `node --test tools/edge-relay/server.test.mjs tools/edge-relay/placements.test.mjs` and `caddy validate --config tools/edge-relay/Caddyfile --adapter caddyfile` |
| Hermes upload service | `python -m unittest discover -s tools/hermes-upload -p 'test_*.py'` |

- Check chat delivery directly: send a second message before the first finishes, reopen the chat to confirm each arrived once in order, test a mid-reply drop, and test a late background or scheduled result.
- A local mock server never proves a real Booper or Hermes server works. Report simulated checks, skipped JUnit assumptions, and untested live journeys separately from passing results.

## Test it like a user

Test changes to the whole user experience, even when the UI looks identical. Run the affected task from start to finish in the app using the devices, tools, and services a user would use. Check the result they see or hear and how long it takes.

- **Dudan Live speech and control:** Speak into a real microphone using the configured transcription service and watch the target app respond. Test an unseen app and natural phrasing alongside the regression case. Correct the request mid-action and confirm Dudan stops the old action and performs the right one. Exercise an aside, a Clark handoff with a follow-up after switching apps, dictating "Clark" without creating a job, and physical takeover. Measure from independently marked actionable speech to the first correct action, and from end of speech to completion ([plan.md](plan.md)).
- **Android:** Use the debug APK on a narrow phone, unfolded Fold7 layout, and side-key overlay. There are no `androidTest` instrumentation suites; assistant roles, wake word, permissions, and fold transitions require running the app.
- **Windows:** Use a temporary `DUDAN_HOME` profile and cover affected native surfaces (`DesktopJourneyTest` runs off screen and cannot check the tray, global shortcut, Quick Ask window, separate Agent screen window, drag-and-drop, file dialogs, or audio). Restart to check saved state when relevant.
- **Agent screen:** Real acceptance uses an actual Clark Cua desktop with changing frames, input, agent fencing, handback, and reconnect ([docs/agent-screen.md](docs/agent-screen.md)).

Use mocks and replays to isolate bugs. If a device, service, or permission is missing, test what you can, name the gap, and ask for what you need. Report simulated results separately and leave the affected experience unverified until the real journey passes.

## Pull requests

- Work on feature branches off `main`. Never commit directly to `main` (pushing `main` deploys `dudan.bvdm.ai`), and never push local `private/*` branches to public GitHub.
- Keep keys, profiles, real chats, session traces, scratch notes, verification captures, and AI attribution off GitHub.
- Never overwrite tracked `docs/screenshots/` unless intentionally updating documentation screenshots.
- Update the matching guides in `docs/` (and `skills/dudan-hermes/` plus `website/public/get-started/index.html` for setup changes) when behavior changes.
- Build or publish releases only when asked (`node tools/release-apk.mjs` for Android; raise `packageVersion` in `desktop/build.gradle.kts` and run `.\gradlew.bat :desktop:packageMsi` for Windows). Keep installer `upgradeUuid` values unchanged.

## Plans and work artifacts

- [plan.md](plan.md) is the tracked product direction, benchmark specification, and experiment record for Dudan Live. Keep shipped user behavior in `docs/` so targets stay separate from current features.
- Keep temporary plans, research, captures, and build outputs in gitignored paths (`captures/`, `.research/`, `artifacts/`, `desktop/build/ui-shots/`) or a task directory under `$env:TEMP`. Never commit scratch plans or verification screenshots; attach sanitized captures to GitHub issues when evidence is needed.

## How it works

`:core` owns `HermesApi`, SSE streaming, `ChatEngine`, `TurnReducer`, `HistoryMapper`, OpenUI Lang parsing, scheduling, and placement journaling. Both Android and Windows drive conversations through `ChatEngine` with platform-specific `TurnOrigin.Device`, local encrypted settings (Android Keystore on Android, Windows DPAPI on Windows), and separate Compose UI layers.

On Windows, Dudan Live (`desktop/.../desktop/live/`) coordinates microphone capture, realtime transcription, decision routing, visual observation with bounded local recall, multimodal action planning, and Clark handoffs over `ChatEngine`. It talks over JSON-RPC to the bundled Rust helper (`desktop/native/dudan-live-win`), which owns DXGI/GDI capture, UI Automation queries, low-level mouse and keyboard hooks, `SendInput`, and the click-through overlay. Read [desktop/native/dudan-live-win/INTEGRATION.md](desktop/native/dudan-live-win/INTEGRATION.md) and [docs/dudan-live-handoff.md](docs/dudan-live-handoff.md) before changing Live boundaries.

## Where code lives

- `core/`: Shared Booper/Hermes client, chat engine, OpenUI parser, schedules, placement sync, and portable voice helpers. Shared contract tests live in both `core/src/test/` and `app/src/test/`.
- `app/`: Android app and Assistant. Owns `AndroidManifest.xml` (preserve `nl.bartvandermeeren.aight` and `Aight*` services), `src/plain/` vs. `src/fcm/` (selected by `-PdudanPushRes`), and the source English/Dutch XML strings and fonts copied into `:desktop`.
- `desktop/`: Windows Compose app and Dudan Live (`desktop/live/`). `desktop/build.gradle.kts` copies a fixed XML allowlist from `app/src/main/res/` into `build/sharedResources` and builds the Rust helper via `cargo build --release --locked`.
- `desktop/native/dudan-live-win/`: Native Rust Windows helper. Ship protocol changes with `HelperClient.kt` and run `cargo test` explicitly.
- `tools/`: Independently deployed host services (`edge-relay/`, `hermes-upload/`, `hermes-phone-bridge/`, `hermes-patches/`) alongside local dev and release helpers (`mock-hermes/`, `brand-assets/`, `release-apk.mjs`, `serve-apk.mjs`).
- `skills/dudan-hermes/`: Distributed setup skill copied by users' agents via `scripts/install.py` (refuses overwrite). Note: `references/develop.md` still cites old `app/` paths for classes now in `core/`.
- `website/`: Static Netlify site (`public/` deploys directly from `main`). `tools/generate.mjs` overwrites generated WebP screens, subsetted fonts, favicons, `og-image.png`, and inline icon sprite blocks in `index.html` and `get-started/index.html`.

## Taste

- **General mechanisms over special cases in Dudan Live.** Never add an app-specific shortcut, site scraper, COM bypass, or spoken phrase regex to make a demo or test pass. Fix desktop perception, UIA resolution, window-state awareness, focus timing, or physical input instead. Keep the original phrasing and app as a regression test, then prove the same capability on an unfamiliar app.
- **Keep slow reasoning off the fast interaction path.** Follow the three-layer split in [plan.md](plan.md): responsiveness in live interaction, speed and precision in computer operation, and deep intelligence in Clark's background threads.
- **Prefer real observations over cached guesses.** Check a fresh view before sending input and after acting; fail honestly or ask the user when the target is missing or a screen interval was unshared.
- **Keep product naming consistent.** Write **Dudan Live** (or **Dudan Live for Windows** when platform matters), never "Windows Live". Update English and Dutch copy together.
