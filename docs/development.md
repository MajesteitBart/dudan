# Build and develop dudan

[Back to dudan](../README.md) | [Documentation](README.md)

## Build

Requires JDK 17 and the Android SDK (compileSdk 36). The first build downloads the sherpa-onnx AAR (Kokoro's runtime, 39 MB) from GitHub into `app/libs` and checks its SHA-256.

```
./gradlew testDebugUnitTest      # protocol, reducer and parser tests in :app and :core
./gradlew assembleDebug          # app/build/outputs/apk/debug, package nl.bartvandermeeren.aight.debug, arm64 + x86_64
./gradlew assembleRelease        # app/build/outputs/apk/release, minified and signed, arm64 only
```

The Android app (`:app`) builds on `:core`, the code it shares with the Windows app: the Hermes client, the chat engine, OpenUI and the schedule logic. [dudan for Windows](windows.md) covers `:desktop`.

Release signing reads `signing.properties` and `signing/dudan-release.jks`. Both are git-ignored and only exist on the build machine. Keep a copy of the keystore: Android only accepts updates signed with the same key, so losing it means uninstalling and setting the app up again. Without `signing.properties`, release builds fall back to the debug key.

## Publish a release

Releases live on GitHub with the tag `android-v<version>`, the title `dudan v<version>`, and two files: `dudan-release-arm64-v8a-v<version>-<commit>.apk` and `SHA256SUMS`. Raise `versionName` and `versionCode` in `app/build.gradle.kts`, merge that to `main`, then on the build machine with the keystore:

```
git switch main && git pull
node tools/release-apk.mjs
```

The script refuses to run with uncommitted changes or without `signing.properties`. It runs the unit tests, builds the release APK, checks that it isn't signed with the debug key, and writes the APK, `SHA256SUMS` and `notes.md` to `artifacts/android-v<version>/`. The notes list the package, version code, commit and signing certificate. Fill in what's new, then publish with the `gh release create` command the script prints.

## Live calls on Android

[Live calls](live-calls.md) covers the capability check, device permissions, call controls, cost and acceptance checks. The Android app uses an ordered data channel and an optional H.264 sender on the same connection as audio. The server owns the media credentials and session lease. The mobile relay and desktop app stay on their existing protocols.

## Developing without a live agent

`tools/mock-hermes/server.mjs` imitates the Hermes API server (sessions, runs with SSE, approvals, model options, skills with their SKILL.md, and jobs) with scripted replies:

```
node tools/mock-hermes/server.mjs 8650
```

In the emulator, connect to `http://10.0.2.2:8650` with key `dev-key-dudan-0000000000`. Messages containing "verwijder" or "delete" trigger an approval request. The mock answers in Dutch; start it with `MOCK_LANG=en` for English chats and replies, as in the README screenshots.

The mock also runs the upload service's protocol on port 8645 (a second argument changes it), so attachments work in the emulator and the reply names the files it got. With Rich replies on, messages containing "vergelijk", "formulier", "grafiek" or "stappen" get scripted OpenUI replies, and "supermarkt", "backup" or "energieverbruik" get replies a model wrote from dudan's OpenUI instructions (`tools/mock-hermes/samples/`). "offerte" gets a real Hermes reply to an uploaded PDF quote: a table, a name/value list and a note. A unit test parses those samples too. Messages containing "op de achtergrond" or "in the background" send a subagent off the way Hermes' `delegate_task` does: the turn ends at once, and 20 seconds later the result lands in the chat without a new turn. `MOCK_BACKGROUND_MS` changes the delay.

A message with a `$skill` tag gets a `skill_view` step for each tagged skill, and the mock's log shows the `instructions` or `system_message` each turn received. Like a Hermes with the [skills patch](../tools/hermes-patches/README.md), the mock serves `GET /v1/skills/{name}` and lists it in `/v1/capabilities`. Start it with `MOCK_NO_SKILL_DETAIL=1` to leave that endpoint out, as stock Hermes does, or with `MOCK_SKILLS_500=1` to make `GET /v1/skills` fail with stock Hermes' 500.

Scheduled tasks live in the mock's memory and can be listed, created, changed, deleted, paused, resumed and run. It starts with a heartbeat every half hour from 07:00 to 22:59 and a paused one-off tomorrow at 09:00, in stock Hermes' shape: 12-hex ids, `schedule` with `kind` and `expr`, `run_at` or `minutes`, a PATCH that keeps only Hermes' own keys, and no job endpoints in `/v1/capabilities`. Start it with `MOCK_CLARK_JOBS=1` to get Clark's dudan channel instead: ids made from names, one-offs as `at YYYY-MM-DDTHH:MM`, a hand-written heartbeat the app can't change, the delivery targets This app (`@dudan`) and two destinations, and `job_create` and the other job endpoints in the capabilities. `MOCK_CLARK_JOBS=old` is a Clark from before job management, which only lists, pauses, resumes and runs, so the app shows no New task or Edit. Times are on `MOCK_TZ`'s clock, Europe/Amsterdam by default.

With `MOCK_CLARK_JOBS=1`, results of tasks that deliver to This app come to dudan the way Clark sends them. A new task without `deliver` goes there too, and changing a task to This app gives it a chat named `task-<id>`. Run now on such a task writes a `scheduled_result` row into that chat after `MOCK_RESULT_MS` (3000 by default), with a small text file served under the input id `result-<row>`; the session list marks the chat with `job_id`, and a deleted chat comes back with the next result. The mock also starts with a weekday morning brief whose chat already holds one result, so the drawer shows a task chat right away. `MOCK_SHADOW=1` holds results back, as Clark's shadow mode does, and the task then reports `last_shadow`. To try the notifications, run a task, put dudan in the background and wait for the next check; on an emulator, `adb shell cmd jobscheduler run -f nl.bartvandermeeren.aight.debug <job id>` runs it at once (`adb shell dumpsys jobscheduler nl.bartvandermeeren.aight.debug` lists the id).

`MOCK_DESKTOP=1` turns on [Agent screen](agent-screen.md) protocol version 1. The mock then advertises `features.desktop` and adds a conversation with two desktops, one stopped and one live, the way a task that stopped and attached again leaves them. Its frames are drawn from rectangles, so no real page or person is ever on screen, and the live one changes every second. Take control, input, Return control and stop work; `POST .../stop` on the live desktop, for example with curl, shows what a card does when the agent stops while you watch. Grants and control leases are checked as on Clark; `MOCK_DESKTOP_LEASE_MS` shortens a lease from 30 seconds to try what expiry does.

Use the debug build on an x86_64 emulator. Release builds only contain arm64 libraries; the emulator runs those through ARM translation, and Kokoro's native library crashes there while loading.

Questions containing "english" get an English reply from the mock, for testing Kokoro.

The emulator's microphone only hears silence. In debug builds, a WAV file at `files/debug-mic.wav` replaces the microphone and plays in real time, followed by silence:

```
adb push question.wav /data/local/tmp/
adb shell run-as nl.bartvandermeeren.aight.debug cp /data/local/tmp/question.wav files/debug-mic.wav
```

`files/debug-wake.wav` does the same for the wake word listener, once: it's renamed to `debug-wake.wav.played` after it plays. A recording of "Ok Clark, what time is it?" opens the overlay, and the question reaches Orukeet through the hand-off. Leave `debug-mic.wav` out for this, since it would replace the hand-off. The listener only picks the file up when it opens the microphone, so lock and unlock the emulator after pushing it. The listener also only runs while dudan is the assistant (below), the speech models are installed and the screen is unlocked.

To make an emulator treat dudan as its assistant without clicking through settings:

```
adb shell cmd role add-role-holder android.app.role.ASSISTANT nl.bartvandermeeren.aight.debug 0
adb shell input keyevent 219   # KEYCODE_ASSIST
```

Clark in the app list opens the overlay the way Bixby would, once Settings > Assistant > Clark in the app list is on:

```
adb shell am start -n nl.bartvandermeeren.aight.debug/nl.bartvandermeeren.dudan.assist.ListenActivity
```

## Code map

- Agent desktop: `data/DesktopProtocol.kt` defines versioned capability/session parsing and aspect-fit coordinates; the fixed authenticated routes are in `HermesApi`. `ui/chat/AgentScreen.kt` renders cards in the real conversation and the expanded viewer. `DesktopController` owns frame polling and the control lease for the visible viewer. See [the protocol and acceptance guide](agent-screen.md).
- Files from the agent: `data/OutboundAttachment.kt` parses and checks the version-1 metadata, `HermesApi.downloadAttachment` fetches the bytes from the fixed route and verifies them, `ui/chat/OutboundAttachments.kt` draws the previews and Save file, and `ui/components/ImageLimits.kt` sets the pixel limit for decoding a preview. See [Files returned by Clark](outbound-attachments.md).

- `data/`: Hermes HTTP client, SSE reader, payload parsing, settings with the API key encrypted by an Android Keystore key. `UploadClient` talks to the upload service; `AttachmentNotes` writes and reads Hermes' file notes; `SkillCatalog` loads Hermes' skill list once per server for the `$` list, the Skills screen and the engine. `JobSchedule` is what the task editor's When picker makes and the cron or date-time it sends, `Cron` reads five-field crons and finds their next runs, and `ScheduleText` turns both into short English and Dutch sentences. `ScheduledResultsWorker` is the background check for scheduled results: `ScheduledResultsCheck` keeps how far each task chat was seen and posts the notifications, and `ScheduledCatchUp` in `ScheduledResults.kt` makes its decisions
- `openui/`: OpenUI Lang parser and evaluator (`OpenUiParser`, `OpenUiRuntime`), the instructions the agent gets (`OpenUiPrompt`) and the markdown export for copy and speech (`OpenUiText`). `ui/openui/` renders the components
- `chat/`: `ChatEngine` owns every conversation and run for the whole process, shared by the app, the overlay and Live mode; `TurnReducer` folds stream events into a message; `HistoryMapper` turns a Hermes transcript into bubbles, a scheduled task's result into an answer of its own; `BackgroundWork` reads which subagents the agent sent off and what they delivered; `TurnInstructions` writes each turn's instructions from a `TurnOrigin` (app, overlay or Live, spoken or not, with or without a screenshot); `SkillTags` finds `$skill` tags and writes the instructions that go with them
- `assist/`: voice interaction service, the overlay session (Compose inside a `VoiceInteractionSession`) and the proxy recognition service. `ListenActivity` is Clark in the app list: it opens the overlay, listening, and finishes without showing anything
- `device/`: phone control. `PhoneTools` implements the tools, `McpHandler` speaks MCP's JSON-RPC, `McpHttpServer` serves it on the Tailscale address (`Tailnet`), `PhoneControlService` keeps it running, and `PhoneControl` starts activities or falls back to a notification. `tools/hermes-phone-bridge/` is the Hermes side
- `voice/`: `WakeWordListener` runs the keyword spotter for the wake word, `WakePhrase` turns the phrase into the spotter's tokens (`SentencePieces` reads its `bpe.model`), and `WakeMic` shares the microphone between the listener and voice input and hands over the audio after the wake word to Orukeet. The phone's recognizer can't take that audio, so `ListeningTone` beeps once it listens. `assist/WakeWordService` keeps the listener running, and `DudanVoiceInteractionService` opens the overlay when it fires. `SpeechLanguage` turns the speech language setting into a language tag; `ModelPackage` downloads and verifies the on-device models; `SpeechInput` records with Orukeet (`LocalSpeechSession`, `Endpointer`, `OrukeetEngine`, with `LanguagePrimer` keeping it to the speech language) or falls back to the phone's recognizer; `SherpaVoice` plays speech from sherpa-onnx while it's synthesized, with `KokoroVoice` for English and `SupertonicVoice` for its 31 languages (`DutchText` writes out Dutch numbers first, `SupertonicFiles` converts the downloaded voice files); `LanguageGuess` works out a reply's language, `VoiceLanguages` decides which engine and voice read it and which models to download, `VoiceSamples` holds the Preview sentences, and `Speaker` reads the reply with the chosen engine or the Android voice
- `ui/`: Compose screens and components. `ui/components/Glass.kt` has the sky, the glass card (`glass`), the outlined and flat surfaces used inside cards (`outlined`, `pane`), window glass with system blur for dialogs, sheets and the overlay, and the shared pieces: segmented control, menu rows and the primary button. The in-app blur comes from the [Haze](https://github.com/chrisbanes/haze) library. `Theme.kt` decides when Reduce transparency applies, `Sky.kt` holds the backgrounds and `Accent.kt` the accent colors. `ui/components/SkillTagStyle.kt` colors `$skill` tags in the prompt bar and in sent messages, and `ui/extras/` has the search, Skills and scheduled task screens. `JobScreens.kt` holds the task list and editor, `ScheduleDraft` the editor's When state.
- `assets/`: the supplied icon, wordmark, app icon and animated reveal as SVG, plus PNG exports of the three static designs. Android uses transparent renders of the mark for the in-app logo and adaptive launcher foreground. Notification and themed launcher icons use a monochrome silhouette. See [Brand assets](branding.md) for regeneration instructions.
