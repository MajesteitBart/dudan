# Build and develop dudan

[Back to dudan](../README.md) | [Documentation](README.md)

## Build

Requires JDK 17 and the Android SDK (compileSdk 36). Point `ANDROID_HOME` at the SDK, or set `sdk.dir` in a git-ignored `local.properties`. For the desktop app alone you need [less](../CONTRIBUTING.md#what-you-need). The first build downloads the sherpa-onnx AAR (Kokoro's runtime, 39 MB) from GitHub into `app/libs` and checks its SHA-256.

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
node tools/release-apk.mjs --previous /path/to/latest-shipped.apk
```

Use the actual last APK delivered to the phone, including private builds. A version from GitHub or the current checkout can be older. The script verifies the signed baseline before building and requires a higher code. It refuses to run with uncommitted changes or without `signing.properties`. Install Android SDK Command-line Tools (latest) for the APK analyzer. After the unit tests and release build the script checks the package, release signer, arm64 ABI, widget providers and WebRTC startup method before writing the APK, `SHA256SUMS` and `notes.md` to `artifacts/android-v<version>/`.

For an already built private APK, run `node tools/apk-upgrade.mjs /path/to/latest-shipped.apk /path/to/candidate.apk`. Keep the delivery receipt and APK together. Raise `shippedFloor` in `tools/apk-upgrade.mjs` after each delivery. Run `node --test tools/apk-upgrade.test.mjs` to check the release rules.

For an approved public release, fill in what's new, then use the `gh release create` command the script prints.

## Live calls on Android

[Live calls](live-calls.md) covers the capability check, device permissions, call controls, cost and acceptance checks. Android and [Windows](windows.md#call-clark-and-share-a-window) compile the same call logic from `calls/`. Each app supplies its own WebRTC peer, with an ordered data channel and an optional H.264 sender on the same connection as audio. The server owns the media credentials and session lease. For paired connections, enable [Live on the mobile relay](mobile-relay.md#live-calls).

## Chat list and messages

When Booper marks a session with `main_chat`, both apps keep it above **Working** and **Inbox**, even during filtering. It keeps its own unread and mute state. The server controls its title and position. Filing, snoozing, settling, deleting and bulk actions skip it. The main chat and message references are independent features.

The inbox fills the space between the main chat and the fixed **Snoozed** and **Settled** rows. Tap a folder to expand its chats below the heading. You can scroll the inbox and the expanded folder separately. Collapse the folder to keep only the current chat in view under its heading. Empty folders stay closed. **Working** appears above those rows while chats are running. On short Android screens all three icons share one line, even when Working is empty. Snoozed chats appear in wake order.

By default both clients show flat lists. Turn on **Group chats** to group Inbox and Settled by project or scheduled task. A group you choose overrides the server’s project. The app preserves saved groups when you turn grouping off.

## Attach a secret

In an idle Booper chat, select **+** and **Add secret**. Paste a single-line value into the masked field and give it a public name, or paste a complete `NAME=value` assignment there. Check the name before attaching. You can remove a name before sending. Write a separate instruction saying where to use the secret. The chat shows the public names. Changing chats or closing the editor discards unsent values.

This option requires a trusted [connection and device](mobile-relay.md#secret-attachments). The relay, agent host and the command you authorize can read the value. Each value is available for one command and expires within 15 minutes of admission or on a server restart. If a send is interrupted, check the chat before attaching again. Dudan never queues a secret for automatic resubmission.

For an isolated test, set `MOCK_SECRETS=1` on the local mock and paste `DEMO_TOKEN=dudan-synthetic-secret-7421` into the masked field. This is the only test assignment the mock accepts. Android debug builds allow the emulator host address. Release builds require HTTPS or a loopback connection.

## Reply to a message

On a connection that advertises `message_references`, swipe a completed message to the right. When the arrow grows, release to quote the message in the composer. Slide back before releasing to cancel. Tap an answer to reveal **Reply in new chat** and **More > Add to Todoist** alongside copy, share and read aloud. TalkBack exposes the actions without a tap. On a keyboard, focus a message and press Ctrl+R to reply or Ctrl+Shift+R to start a new chat.

For one sentence, select it and choose **Copy**, **Reply** or **New chat**. If the same words appear twice, select enough of the sentence to identify it. Tap the draft quote to review it, add a comment, go to the message or remove the quote. Back from an unsent new chat returns to your draft and place in the original conversation.

The app sends your instruction and the quote separately. A quoted skill tag stays in the quote. A reply waits for a busy chat to finish and gets its own turn. An existing chat saves the quote with its encrypted draft and checks the source again before restoring it. If access or the text has changed, remove the unavailable quote to continue.

Whole-message quotes keep Markdown formatting in the composer, quote details, queue and sent reply. Tap anywhere on the reply card, including a link label, to return to the original message. Open the link there. Selected passages keep the text you selected. Both clients display older labelled **Cite** replies as a quote above your answer. The saved text stays intact.

When you choose **New chat**, the first send creates an ordinary Inbox chat with the selected passage and your question. Its quote opens the source, including older messages outside the latest page. The source lists each linked chat by title. Servers without message references keep **Cite**, which inserts the selection into your message. [Returned Markdown files](outbound-attachments.md#read-and-cite-markdown) always use **Cite**.

On older servers, the task shortcut stays under the answer. [Windows](windows.md#what-it-does) shows actions on hover or keyboard focus.

`SessionSummary.displayTitle` in `:core` is the only source of a chat's name. A name from Booper always counts, since only people and the relay's title model choose those. So the app never sends one along when it creates a chat, also when a reply starts it. Hermes fills in names itself, so a stock name or the start of the first question doesn't. For those, `ChatSubject` shortens the first message that says something. When that isn't the first message, the engine's `findSubject` reads the start of the chat once its row is on screen. The subject never changes after that. `ChatEngine` holds on to a new name until a chat list requested after the server saved it arrives.

## Developing without a live agent

`tools/mock-hermes/server.mjs` imitates the Hermes API server (sessions, runs with SSE, approvals, model options, skills with their SKILL.md, and jobs) with scripted replies:

```
MOCK_HOST=127.0.0.1 node tools/mock-hermes/server.mjs 8650
```

Without `MOCK_HOST`, the mock listens on every network interface.

In the emulator, connect to `http://10.0.2.2:8650` with key `dev-key-dudan-0000000000`. Messages containing "verwijder" or "delete" trigger an approval request. The mock answers in Dutch; start it with `MOCK_LANG=en` for English chats and replies, as in the README screenshots.

For a morning with a main chat, start a fresh mock with `MOCK_MORNING=1`. Set `MOCK_LANG=en` for English or omit it for Dutch. Keep `MOCK_HOST=127.0.0.1`. In **Nova**, reply to the rehearsal question after the test result arrives. Select one task from the brief and start a new chat. Check both links after reopening. Look for yesterday's chat under **Scheduled tasks > Previous chats** and the quiet update in the Today widget. Restart without `MOCK_MORNING` to check the older interface. The mock supplies the published results directly. It does not run Booper's scheduling decisions.

The mock also runs the upload service's protocol on port 8645 (a second argument changes it), so attachments work in the emulator and the reply names the files it got. With Rich replies on, messages containing "vergelijk", "formulier", "grafiek" or "stappen" get scripted OpenUI replies, and "supermarkt", "backup" or "energieverbruik" get replies a model wrote from dudan's OpenUI instructions (`tools/mock-hermes/samples/`). "offerte" gets a real Hermes reply to an uploaded PDF quote: a table, a name/value list and a note. A unit test parses those samples too. "groceries" or "boodschappen" gets a saved list, and "add milk" or "melk" then updates it in another order. "weekend plan" or "weekendplan" gets a document, which "Sunday" or "zondag" revises. "garden party" or "tuinfeest" gets a document with boxes, a choice, a text field and a button, and with "milk" or "melk" in the message it is revised. "packing note" or "paklijst" gets a document that is one Markdown text with boxes. "draw" or "teken" gets a design, and "third screen" or "derde scherm" adds to it. "closing line" or "slotzin" adds a line to the weekend plan as the user edited it. "still need" or "nog nodig" answers with the ticks that came with the turn. Messages containing "op de achtergrond" or "in the background" send a subagent off the way Hermes' `delegate_task` does: the turn ends at once, and 20 seconds later the result lands in the chat without a new turn. `MOCK_BACKGROUND_MS` changes the delay.

A message with a `$skill` tag gets a `skill_view` step for each tagged skill, and the mock's log shows the `instructions` or `system_message` each turn received. Like a Hermes with the [skills patch](../tools/hermes-patches/README.md), the mock serves `GET /v1/skills/{name}` and lists it in `/v1/capabilities`. Start it with `MOCK_NO_SKILL_DETAIL=1` to leave that endpoint out, as stock Hermes does, or with `MOCK_SKILLS_500=1` to make `GET /v1/skills` fail with stock Hermes' 500.

Scheduled tasks live in the mock's memory and can be listed, created, changed, deleted, paused, resumed and run. It starts with a heartbeat every half hour from 07:00 to 22:59 and a paused one-off tomorrow at 09:00, in stock Hermes' shape: 12-hex ids, `schedule` with `kind` and `expr`, `run_at` or `minutes`, a PATCH that keeps only Hermes' own keys, and no job endpoints in `/v1/capabilities`. Start it with `MOCK_CLARK_JOBS=1` to get Clark's dudan channel instead: ids made from names, one-offs as `at YYYY-MM-DDTHH:MM`, a hand-written heartbeat the app can't change, the delivery targets This app (`@dudan`) and two destinations, and `job_create` and the other job endpoints in the capabilities. `MOCK_CLARK_JOBS=old` is a Clark from before job management, which only lists, pauses, resumes and runs, so the app shows no New task or Edit. Times are on `MOCK_TZ`'s clock, Europe/Amsterdam by default.

To test separate task chats, use `MOCK_CLARK_JOBS=1` without `MOCK_MORNING`. The mock seeds a weekday morning brief. A new task defaults to **This app**. Choose **Run now** to add a `scheduled_result` and a small text attachment to `task-<id>` after `MOCK_RESULT_MS` milliseconds (default 3000). A deleted chat returns on the next result. With `MOCK_SHADOW=1` the mock holds the result back and reports `last_shadow`.

To check notifications, run a task and put dudan in the background. On an emulator, find the worker ID with `adb shell dumpsys jobscheduler nl.bartvandermeeren.aight.debug` and trigger a check with `adb shell cmd jobscheduler run -f nl.bartvandermeeren.aight.debug <job id>`.

`MOCK_PROJECTS=1` adds chats filed under three projects.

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

## dudan Today widget

Today is a separate Android provider. Existing Latest messages widgets keep their settings and paging. The launcher reports the usable space for each orientation or display. Today chooses a layout from those dimensions and font scale, so grid counts are approximate.

| Typical size | Contents and actions |
| --- | --- |
| 1×1 | Tap the face to open a pending approval, imminent appointment, working chat or unread reply. Otherwise it opens the composer. |
| 4×1 | Clark’s avatar opens the Inbox. The phone starts Live in a fresh chat. Message-plus opens a new chat. |
| 4×2 | Date and leading Inbox chat. The shortcut bar stays if it fits. |
| 4×4 | Date, briefing, up to two tasks and Inbox rows as space allows. |
| Wide | Date, briefing and tasks on the left. Inbox on the right. |

In **Settings → Appearance → Clark avatar**, choose Classic (the default teal hexagon), Green or Purple. Android saves the choice on this device and uses it in the Today shortcut bar and Clark’s peeks. Tap the chat title to change the model or thinking level for the active profile. A small gauge beside the title appears when you choose a level. The server default leaves it hidden. The blue dudan face keeps its own poses.

The face changes pose on refresh. Approval takes precedence, then an appointment starting within 15 minutes, active work, quiet hours from 23:00 to 07:00 local time, then unread replies. Clark peeks in for approvals and unread replies. Quiet hours only change the illustration. The widget uses static launcher views, with no background listening, screen overlay or exact alarm.

**Clark's briefing** can refresh quietly. When Booper marks `task-dudan-today` as `widget_only`, the widget accepts scheduled results from the `dudan-today` job there. The refresh stays out of Inbox and Latest messages and raises no unread badge or notification. Older servers still use the scheduled task chat. A new chat started with `$dudan-today` can also supply a manual update.

The newest completed assistant block headed `### Dudan Today` supplies zero to two Todoist links and one Clark line. An empty list clears earlier tasks. The time is the reply time. The briefing expires at local midnight and uses the same account, mute, snooze and settled filters as messages. The app reads eligible tails separately from the visible replies on launch, upgrade and scheduled catch-up. Only the current connection’s in-memory preview is used. Android can delay updates.

Tap **×** next to Clark’s line or an individual task to hide just that suggestion. Dudan stores the choice on this phone for the current connection and briefing. It leaves the chat and Todoist unchanged. Tap **… → Restore hidden suggestions** to undo. A new briefing starts with all its suggestions visible.

Today updates automatically. To reload existing data without sending a request, use **… → Calendar → Refresh widget**. Tap the briefing to open its source message, or its chat on older servers. To request a new briefing, tap **…**, then **Todoist → Ask Clark for an update**. Tap a task to complete it, postpone it until tomorrow, delegate it to Clark or ask about it. The draft identifies the Todoist task by ID. **… → Todoist** and **More > Add to Todoist** under an answer let you edit a title and choose today or tomorrow. Dates use the phone’s local date when you open the draft. Review and press **Send** yourself. Clark needs the server’s `dudan-today` skill and Todoist access. Check Clark’s reply for the outcome.

**… → On device** keeps your existing checklist in encrypted, connection-specific Android storage. You can add, check and reopen local tasks there. Switching sections keeps drafts separate while the sheet is open. They stay off the launcher and are never uploaded to Clark.

**… → Calendar** lets you show upcoming events from your phone. Turn on **Show events from this phone** and grant calendar read access. Choose 1, 2 or 3 under **Max. events**. The limit saves automatically for this connection and refreshes the preview and widget. Each event shows its own date and time. If space is tight, tap **…** to see the full selection or make the widget taller.

Tap an event to open that occurrence in your default calendar viewer. The separate **…** button opens widget settings even on narrow layouts. Today reads upcoming timed starts in the next seven days across visible device calendars, including recurring instances. It skips all-day, cancelled and declined entries. Titles and times stay on the device. Today requests no calendar writes. Turning off the switch hides events and keeps the saved limit. You can revoke access in Android settings. A one-shot Android JobScheduler content trigger listens for provider changes even when the app is cached. Reopening the sheet also reads again. WorkManager requests updates at the 15-minute boundary and the start time. Android may defer these and the launcher's roughly half-hourly update, especially while asleep.

**Ask Clark for a one-time briefing** opens separate controls for a draft. Choose a count and optionally name a calendar Clark can access. Review the request in chat before sending. The highlights share the short Clark line. This request leaves phone calendar settings unchanged.

**Inbox** shows starred chats first, then unread chats, including scheduled updates. Read, unstarred conversations appear only when there are no starred or unread chats to show. Today skips read, unstarred scheduled jobs, briefing sources, active work, muted, snoozed and settled chats. It shows titles and states only, using the current connection’s channel visibility. Make the widget taller for more rows. Tap Clark’s avatar to open the Inbox.

## Latest messages widget

The Android home screen widget uses the same account check as notification taps. It keeps previews in memory while the launcher displays them. It follows the chat list, live work and inbox marks, with one row per chat. The list preview can be the first question, so the widget reads a short transcript tail for visible chats when their activity changes. Placement, deliveries and the expiry of a temporary priority use a one-time worker when the app is cold. Android can delay the midnight refresh while asleep. Priority is part of the encrypted account inbox. Only the display mode and page are stored per widget. Each size chooses its visible chats before fetching any transcript tails. In Priority only, rows share the full height and the page button cycles through overflow. With Phone control enabled, the active Android turn supplies a temporary reference for `set_widget_priority`. The tool matches the reference and server on the chat engine dispatcher. Chat text and past turns cannot change priority. There is no periodic widget sync. A reply received elsewhere appears when dudan learns of it through its existing delivery or refresh paths.

## Code map

- Agent desktop: `data/DesktopProtocol.kt` defines versioned capability/session parsing and aspect-fit coordinates; the fixed authenticated routes are in `HermesApi`. `ui/chat/AgentScreen.kt` renders cards in the real conversation and the expanded viewer. `DesktopController` owns frame polling and the control lease for the visible viewer. See [the protocol and acceptance guide](agent-screen.md).
- Files from the agent: `data/OutboundAttachment.kt` parses and checks the version-1 metadata, `HermesApi.downloadAttachment` fetches the bytes from the fixed route and verifies them, `ui/chat/OutboundAttachments.kt` draws the previews and Save file, and `ui/components/ImageLimits.kt` sets the pixel limit for decoding a preview. See [Files returned by Clark](outbound-attachments.md).

- `data/` contains the Hermes HTTP client, SSE reader, payload parsing and settings. Android Keystore protects the API key. `UploadClient` handles files, `AttachmentNotes` reads and writes file notes and `SkillCatalog` supplies the skill list. `JobSchedule`, `Cron` and `ScheduleText` handle schedule editing, next runs and English and Dutch descriptions. `ScheduledResultsWorker` runs the background check. `ScheduledResultsCheck` tracks deliveries per account and posts notifications. `ScheduledCatchUp` decides which chats and results to read.
- `openui/`: OpenUI Lang parser and evaluator (`OpenUiParser`, `OpenUiRuntime`), the instructions the agent gets (`OpenUiPrompt`), the lists and documents that stay in a chat (`SavedCards`), the boxes in their Markdown (`TaskLists`), the formatted text a document is edited as (`RichText`), the shapes of a design (`Board`) and the markdown export for copy and speech (`OpenUiText`). `ui/openui/` renders the components. `ui/Panes.kt`, with its sizes in core's `PaneSizes`, lays out the list, the chat and an open document: an edge has a goal and a distance still to travel, bars get the width of the moment and text the width of the goal
- `chat/`: `ChatEngine` owns every conversation and run for the whole process, shared by the app, the overlay and Live mode; `TurnReducer` folds stream events into a message; `HistoryMapper` turns a Hermes transcript into bubbles, a scheduled task's result into an answer of its own; `BackgroundWork` reads which subagents the agent sent off and what they delivered; `TurnInstructions` writes each turn's instructions from a `TurnOrigin` (app, overlay or Live, spoken or not, with or without a screenshot); `SkillTags` finds `$skill` tags and writes the instructions that go with them
- `assist/`: voice interaction service, the overlay session (Compose inside a `VoiceInteractionSession`) and the proxy recognition service. `ListenActivity` is Clark in the app list: it opens the overlay, listening, and finishes without showing anything
- `device/`: phone control. `PhoneTools` implements the tools, `McpHandler` speaks MCP's JSON-RPC, `McpHttpServer` serves it on the Tailscale address (`Tailnet`), `PhoneControlService` keeps it running, and `PhoneControl` starts activities or falls back to a notification. `tools/hermes-phone-bridge/` is the Hermes side
- `voice/`: `WakeWordListener` runs the keyword spotter for the wake word, `WakePhrase` turns the phrase into the spotter's tokens (`SentencePieces` reads its `bpe.model`), and `WakeMic` shares the microphone between the listener and voice input and hands over the audio after the wake word to Orukeet. The phone's recognizer can't take that audio, so `ListeningTone` beeps once it listens. `assist/WakeWordService` keeps the listener running, and `DudanVoiceInteractionService` opens the overlay when it fires. `SpeechLanguage` turns the speech language setting into a language tag; `ModelPackage` downloads and verifies the on-device models; `SpeechInput` records with Orukeet (`LocalSpeechSession`, `Endpointer`, `OrukeetEngine`, with `LanguagePrimer` keeping it to the speech language) or falls back to the phone's recognizer; `SherpaVoice` plays speech from sherpa-onnx while it's synthesized, with `KokoroVoice` for English and `SupertonicVoice` for its 31 languages (`DutchText` writes out Dutch numbers first, `SupertonicFiles` converts the downloaded voice files); `LanguageGuess` works out a reply's language, `VoiceLanguages` decides which engine and voice read it and which models to download, `VoiceSamples` holds the Preview sentences, and `Speaker` reads the reply with the chosen engine or the Android voice
- `ui/`: Compose screens and components. `ui/components/Glass.kt` has the sky, the glass card (`glass`), the outlined and flat surfaces used inside cards (`outlined`, `pane`), window glass with system blur for dialogs, sheets and the overlay, and the shared pieces: segmented control, menu rows and the primary button. The in-app blur comes from the [Haze](https://github.com/chrisbanes/haze) library. `Theme.kt` decides when Reduce transparency applies, `Sky.kt` holds the backgrounds and `Accent.kt` the accent colors. `ui/components/SkillTagStyle.kt` colors `$skill` tags in the prompt bar and in sent messages, and `ui/extras/` has the search, Skills and scheduled task screens. `JobScreens.kt` holds the task list and editor, `ScheduleDraft` the editor's When state.
- `assets/`: the supplied icon, wordmark, app icon and animated reveal as SVG, plus PNG exports of the three static designs. Android uses transparent renders of the mark for the in-app logo and adaptive launcher foreground. Notification and themed launcher icons use a monochrome silhouette. See [Brand assets](branding.md) for regeneration instructions.
