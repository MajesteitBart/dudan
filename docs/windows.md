# dudan for Windows

[Back to dudan](../README.md) | [Documentation](README.md)

dudan for Windows brings the same Hermes chats to a PC. It talks to Hermes the way the phone does, so a chat started on one shows up on the other. Where the phone has the side button, the PC has a shortcut: Ctrl+Alt+Space, or keys of your own, opens a quick question over whatever you're doing.

## What it does

- Today shows a place to start a chat. Open the sidebar to read the first sentence of each chat’s latest agent reply. Running chats appear under Working, above Snoozed. When the sidebar is closed, a dot signals an unread message in another chat. A new message brings a settled chat back. Snoozed chats return when their time is up.
- Choose Chats at the bottom of the sidebar to return to your conversation. New chat sits beside the five tabs.
- Right-click a chat to settle, reopen or snooze it. [Sync chat status](placement-sync.md) with Android through a paired relay. Read state stays on this PC.
- The chat list refreshes when you return to the window and when replies arrive. Open **Chat list options** (three dots) to change the filter, sort or refresh manually.
- The chat editor grows with your draft. Choose **Expand editor** for more room. Use **Formatting** for headings, lists, quotes, code and emphasis. Ctrl+B makes selected text bold and Ctrl+I adds italics. Ctrl+V keeps supported formatting from copied HTML. **Preview message** shows the result before you send the Markdown. Shift+Enter continues a list or starts a new line. Enter sends or queues the draft.
- Select text in a message to cite it in a reply. Copy a thread link to refer to another chat, then use Back to return to the draft. Queue a follow-up while a reply is still streaming.
- Search across chats, skills and settings. Open Activity for ongoing work, Library for attachments and Scheduled tasks for the schedules your server shares.
- Attach files from the picker, clipboard or a drop. Edit a draft image before sending and open photos or videos in the viewer.
- Replies stream in with the agent's steps, and approval requests show Hermes' choices, the same cards as on the phone.
- Rich replies: tables, charts, steps, tabs, forms and follow-ups are drawn as on the phone, from the same [OpenUI](reference.md#rich-replies) blocks. Buttons, follow-ups and form submits send the next message, and links open in Windows' own apps. Settings > Replies turns them off.
- With a Clark server that has an [Agent screen](agent-screen.md), the chat shows the task's desktop as a card, live. Open shows it in a window of its own, beside the chat. Take control pauses the agent: click on the screen and your keyboard, mouse and wheel work on the agent's desktop, and a field takes longer text to paste. Return control hands it back. The card stops polling while dudan sits in the tray. An open Agent screen window keeps watching, also with the main window in the tray, until it's minimized: then it lets go of control, as a phone does when the viewer leaves the screen.
- The model picker in the prompt bar has the same two defaults: one for chats started in the window, and a quick one for quick questions.
- `$` lists Hermes' skills, as on the phone.
- Files the agent returns show under its answer, as on the phone. Click a [Markdown card](outbound-attachments.md#read-and-cite-markdown) to read it, then select text and right-click **Cite** to quote it in your reply. **Save file** asks where to save it, checks the size and SHA-256, and **Show in folder** selects it in Explorer.
- Pictures go to the model as images. Attach them with +, drag them onto the window, or paste one with Ctrl+V, a screenshot from Win+Shift+S included. + > Screenshot hides dudan for a moment and attaches the screen behind it.
- Ctrl+Alt+Space opens a quick question at the top of the screen: a small card that starts a new chat on the quick model each time. Ask about screen attaches the screen as it was when the card opened. The capture stays in memory and is dropped when the card closes. Esc or a click elsewhere puts the card away; the answer goes on, and Open in dudan continues the chat in the main window.
- The first start asks for the server and key on one card, with a link to the Hermes side of the setup.
- Closing the window keeps dudan in the tray, where the shortcut still works. When a reply arrives while you're elsewhere, a notification says so, and clicking it opens that chat. Quit is in the tray icon's menu.
- Read aloud uses the phone's voices, running on the PC: Kokoro for English and Supertonic 3 for Dutch and 30 more languages, each a one-time download (350 and 401 MB) from Settings > Read aloud. dudan guesses each reply's language and picks the voice; Windows' language settles a reply that doesn't tell. The speaker under a reply reads it, Read new replies aloud reads every answer as it comes in, and Esc stops reading once nothing else is open. Clicking the speaker before the voice is in offers the download and reads the reply when it's done.
- Keyboard shortcuts are listed in Settings, and a click on one records new keys. The defaults: Ctrl+Alt+Space a quick question (everywhere in Windows), Ctrl+N a new chat, Ctrl+K search, Ctrl+B the chat list when no draft text is selected, Alt+Up and Alt+Down the previous and next chat, Ctrl+E settle or reopen, Ctrl+Shift+U read the latest reply or stop, Ctrl+= and Ctrl+- the text size and Ctrl+0 back to 100%, Ctrl+, Settings. Keys a text field needs (Ctrl+C, Ctrl+V, Ctrl+Z and the like) are refused, and so are letters without Ctrl or Alt.
- Text size runs from 85% to 150%, for every dudan window. Six skies, eight accent colors and Reduce transparency, which also switches on with a Windows contrast theme. The title bar takes the sky's color on Windows 11.
- English and Dutch, following Windows' language.

## Install and connect

The installer is `dudan-<version>.msi` (see [Build](#build)). It installs for the current user only, so it needs no administrator rights, and adds dudan to the Start menu. The build isn't code-signed yet, so Windows SmartScreen asks before the first start.

The PC needs to reach Hermes the way the phone does: on the tailnet, with the server's MagicDNS name or Tailscale IP. Enter the server URL, the API key, your name and the assistant's name, then Connect. [Connect dudan to Hermes](setup.md#hermes-side) has the Hermes side.

Settings live in `%APPDATA%\dudan\settings.json`. The API key in it is encrypted with Windows' DPAPI, so only your Windows account can read it back. Set `DUDAN_HOME` to another folder to keep a second profile, for instance for testing.

When another app already holds the quick question's keys, Settings > Keyboard shortcuts says so; pick other keys there, or ask from the tray icon's menu. Backspace while recording removes a shortcut. The voices go to `%LOCALAPPDATA%\dudan-voices`, outside the installed app and the roaming profile.

## Voice and screen controls

Dudan Live uses the local keyboard, mouse and screen. Enable it in Settings when you want to control this PC. Agent screen controls a remote desktop. Phone control stays on Android.

### Hands-free conversation

In **Settings > Dudan Live**, enable Dudan Live, save your OpenAI API key, and choose **Allow screen control** if you want Dudan to see and operate Windows immediately. You can also sign in with ChatGPT as an optional fallback; an OpenAI API key is used first for `gpt-live-transcribe`, `gpt-6-luna` routing via the Decisions API, and fast priority-tier `gpt-6.1-terra` visual planning (`gpt-6.3-astra` remains selectable under **Advanced**). Under **Controls and safety**, pick a specific Windows microphone (or set `DUDAN_LIVE_MIC`) without changing the Windows default input device.

Click the Dudan avatar at the top of the chat list to start or stop Live. When the list is hidden, the avatar is in the chat header. **Set up Live** opens the connection settings until you save your key. After that, the avatar appears on its own. You can also use the Live hotkey or the tray. You can speak English and Dutch in the same conversation. A meter shows when Live hears you. The bar keeps your words off screen and shows a short task title while Dudan works. The blue avatar moves beside the Windows pointer while Dudan controls the screen and smiles when a visible task finishes. Answers and Clark’s messages scroll as you read. Speak to clear a message. An aside leaves an open question in place. Answer it to continue the task with its source and notes.

With **Allow screen control** on, try “What was on screen ten seconds ago?” Live keeps recent changes in memory on this PC for up to five minutes. A busy screen can fill that space sooner. If the view is missing or you weren’t sharing then, Live tells you. Asking about a specific earlier view can send that image to the model. Turning screen control off clears the screen history and leaves the microphone on.

“What changed since I last looked?” compares the current view with the last one you asked about or previewed. Live can tell you which part of the screen changed or which window came into focus. It doesn’t track your gaze. If there’s no earlier view to compare, the question marks the current view for next time.

While working on a desktop task, Live sends a smaller overview to the planner. For small text or closely spaced controls, the planner can ask for a full-resolution close-up of one area. The close-up leaves your zoom settings and pointer alone. Live keeps short reminders of recent choices, unanswered questions, places on screen and Clark threads as the conversation grows.

Live can pick out a first step while you keep talking. It waits for the opening words to stay the same as more words arrive, or for a short pause. If the transcript changes, Live drops the pending step. A window that already opened can stay open. Typing, sending, deleting, buying, publishing and changing permissions still need a complete instruction. Leave a little more time for Live to respond after a list or an unfinished sentence.

For a shorter transcription delay, try setting `DUDAN_LIVE_TRANSCRIPTION_DELAY=minimal` before starting Dudan. Check how often the last words change, especially when switching languages. Remove the setting and restart to return to the default `low` delay.

Ask “Circle the items that need attention” or “Onderstreep de regels die nog wachten op goedkeuring.” Dudan can point, draw an arrow, highlight a box or leave a short answer beside an item. You can still click through the marks and keep typing. Say “Remove the circles” to keep the other marks, or “Clear that” to remove the last mark or group.

Marks normally fade after 15 seconds. You can ask Dudan to leave them up until you clear them. Marks follow controls that Windows can identify, even as you scroll. If Dudan can only see a spot in a window, the mark stays with that part of the window as you move or resize it. Turning off screen control clears all marks.

Live normally shares a cropped view of the active window and its dialogs. It blacks out overlaps from other windows, including notification banners and floating tools. It does this before saving a view for recall or sending it to the planner or Clark. Text inside the active window can still be visible. Turn off screen control before opening sensitive material.

Live keeps the Start menu, Search, Quick Settings, clipboard history (Win+V), task switcher (Alt+Tab), taskbar and system tray hidden, even when you share the whole monitor. These panels can show recent files or copied text. To open an app, say its name directly. If a system panel is in front, Live tells you it can’t see the panel and keeps listening.

For a question about the entire current monitor, Live asks for approval with a four-digit code. Approval covers one picture. Other visible windows can appear in that picture, but Live still hides notification banners and the notification center. The wider view stays out of screen history.

Try “Open Notepad and type hello world.” Live can switch windows while you finish speaking. If it has to launch Notepad first, it waits for the window before typing. “Actually, switch to Chrome” can interrupt the current task as soon as the complete command comes through. You can also say “Nee, het andere scherm” to continue on another display. To interrupt with motion, shake the mouse back and forth. Live looks for three alternating strokes of at least 36 screen pixels each on the same axis within 650 ms. A nudge or a single sweep lets the task continue. Clicking, scrolling or pressing an ordinary key still interrupts immediately while Dudan controls input.

If you finished speaking before taking over, Live skips the request and tells you, even if the transcript arrives later. Requests to stop, hold on or stop sharing still take effect. If you’re still speaking, finish your sentence. Live can act on it unless you interrupted a step it had already started. In that case, say the request again to continue.

Dudan Live can find minimized windows on other displays. It looks first in the open menu or dialog. On pages that share accessibility information with Windows, it can find visible links, buttons and form fields. If two controls have the same name, tell Dudan which section or window you mean.

For “Click Downloads,” Live can look up controls while you speak. Before clicking, Live checks what’s under the pointer, including the button around an icon and any dialog it belongs to. Before typing, it checks which control has focus. If a target or page changes during planning, Live takes another look before acting. If it can’t tell what opened, it inspects the result and reports what it sees. For “Draw a banana,” Live can use the pen tool to draw a series of strokes on a canvas. It can also open an installed copy of tldraw office.

For tasks like summarizing a page in a new note, Live can send a source screenshot alongside the current screen to the planner. Live keeps working notes as it scrolls. It retains the source and notes across corrections and clears them on a new goal, voice cancellation, or ending screen sharing. If you ask for an Obsidian note and the window is missing, Live can open Obsidian and continue. If typing is interrupted, check the last line before asking it to continue.

With the standard OpenAI connection, try “Go to YouTube and find three videos about a glass floor. Include an installation and a test.” Or ask “Ga naar Wikipedia en zoek de eerste drie generaties van de Golf Variant. Geef per model de bouwjaren, een motor en een foto.” Say “Wait” or “Wacht even” to pause the search and “Only the first two” to narrow the results. Click a result to open its source. Use the photo credit to find the image license.

When you say “Go to YouTube” or “Ga naar Wikipedia”, Live can open the site in the foreground browser as soon as it hears the destination. It keeps listening for the search terms. If you mean a different destination like YouTube Music, the main site may already be open by the time you say “Music”. Live prepares the browser’s accessibility controls while you share your screen. It checks the address bar again before typing and checks the browser title after navigation and keeps a source link in the results if the page cannot be confirmed. With screen control off you can still ask for public results. Dudan uses Luna to extract a search topic and Terra to select and summarize public records. It makes separate anonymous requests for search results, articles and thumbnails. The browser uses its own profile. Video descriptions rely on titles and snippets. Wikipedia may have a more detailed article in another language, and some records have no picture or technical specifications.

Under **Advanced**, **Start with Terra** lets Live try the first desktop steps with Terra when you selected Astra. It uses Astra on a retry after an empty plan or repeated note updates. Turn the option off to use Astra from the start. Builds with the optional Parakeet speech model also offer **Recognize speech on this PC**. It listens for short interruptions and changes to the number of results in parallel with online transcription. If OpenAI reports a spending limit, Live switches to **Listening locally**. You can still open apps, dictate text and create Excel tables. While listening locally, Live can switch to a single open app during a short pause after “Switch to Excel” or “Wissel naar Kladblok”. It waits for the full instruction before typing or changing cells. To correct yourself within one utterance, say “Actually” or “Nee” and give the complete replacement command. Tasks that need the online planner or public research are unavailable. Restart Live after restoring your OpenAI quota to reconnect.

**Tables in Excel for Windows.** Open a workbook, select an empty starting cell and enable screen control. Say “In Excel, create a table of sales by store with Berlin 25, Paris 41 and London 33. Add a bar chart called Sales by store.” In Dutch, try “Maak in Excel een tabel van bezoekers per dag met maandag 36, dinsdag 18 en woensdag 42. Voeg een staafdiagram toe.” Live creates an editable Excel table. The horizontal bar chart uses the table data and sits beside it. Leave enough blank space to the right. Live stops if the proposed area is occupied. Excel clears its Undo history when Live inserts a table or chart, including earlier edits in the workbook. Use a new workbook if you need to keep that history. If you interrupt an insertion, check the worksheet before trying again.

For a local command, name Excel and give the categories and whole numbers in a consistent order. You can put the number first in every pair or after each label. Give at least two pairs and at most 100. Omit the chart request for just a table. To add a chart later, select a cell in a two-column Excel table and say “Add a bar chart” or “Voeg een staafdiagram toe”. Use text labels in the first column and numbers in the second, with visible headers, no totals row and up to 100 data rows. Live uses the second column’s heading as the chart title unless you name one. More complex requests, including asking Dudan to make up sample data, need the online planner.

If speech stalls, Live drops a missing transcript after three seconds and can reconnect once in 30 seconds after a temporary connection failure. Repeat a lost instruction. Local troubleshooting files `live-timing.log` and `live-timing.previous.log` in the profile record session events, stage timings and counts. Each rolls over at about 256 KiB. They omit speech, screen contents and window titles.

**Live has no automatic spending limit.** One request can take several planner calls, including a final check of the result. Live settings show the session's planner calls, screenshots sent and estimated cost. The estimate uses local rates and can differ from your provider's bill. Live keeps the planner connection open across long tasks. The usage meter never interrupts work. Stop Live when you're finished.

In **Settings > Dudan Live > Advanced**, **Outgoing data this session** groups text, audio and images by destination. The number in parentheses counts items. Audio goes out in small chunks. The byte counts cover the data Live submits, including encoded images and repeated attempts. They exclude network headers. Clark counts cover the assignment passed to chat. A count does not confirm delivery.

Live keeps these totals and the last 4,096 entries in memory until you stop the session or reset context. Each entry records the time, destination host, purpose, data type, size, image dimensions where applicable, a retention note and an input cost estimate when a local rate is available. The list excludes message contents, images, audio and keys. Each service sets its own retention period. Clark assignments remain in your server’s chat history.

Start a [Clark assignment](dudan-live-handoff.md) with “Hey Clark, investigate failed build 42. Meanwhile open the second pull request.” You can pause after “Hey Clark.” Dudan gives Clark the investigation and opens the pull request while Clark works. If screen sharing is on, the handoff can include a short description of the current window and recent changes.

When you explicitly ask Live to send one message or email now, the green **Send** button fills over five seconds for a recognized Send control or a send action using Enter or Ctrl+Enter. Unverified clicks and other shortcuts still require explicit approval. Press **Enter** or click it to send immediately. If you wait, Live sends automatically. Press **Esc twice** to stop. Live checks the target again before sending.

Turn on **Demo mode for OBS** in Live settings and record the display to include the bar, cursor and annotations. This allows other recording apps to see them too, until you turn it off or exit Dudan. Approval codes and the earlier-screen preview stay excluded.

The token count is cumulative across calls. If the planner runs out of context before issuing a command, Live tries once more with less history, keeping the goal and working notes. An empty plan or an immediate completion without any action gets a fresh look, then Live asks for direction.

For other sensitive steps (such as deleting, paying, publishing, merging, or changing permissions), check the exact action and screen. Say **Approve** or **Bevestig** and the four digits in the bar, or tell Dudan to cancel. You can say each digit separately. Live checks the window, screen content and recipient again. A different target cancels the action. Silence cancels the request after a minute. Press Esc twice to stop the current action. When idle, press Esc twice to end Live. You can also ask Dudan to end the session or use the tray menu.

A local voice app can send a one-shot question and image through the [Windows voice inbox](../desktop/src/main/kotlin/nl/bartvandermeeren/dudan/desktop/VoiceInbox.kt). The sender encrypts the packet for the current Windows user with DPAPI. The default protocol label is `dudan-voice/ask-dudan/v1`. To match an existing sender, put its label in a UTF-8 `protocol.txt` file in `%LOCALAPPDATA%\dudan-voice` or the test profile's `voice-inbox` directory. Only use senders you trust with your agent. Accepted questions start a separate chat.

### Rules for this session

Tell Dudan what to repeat. Try “Whenever I say next, open the next unread conversation” and then say “Next” on its own. Add a condition such as “only if I’m looking at the inbox.” A filter like “While we’re doing this, ignore anything older than last month” applies to later desktop requests.

The listening bar shows how many rules you have. Ask “What rules are active?” to see the numbered list, or open **Settings > Dudan Live**. Say “Change next to switch to the next tab,” “Forget the next rule” or “Vergeet regel één.” You can also choose **Remove** beside a rule. Stopping Live clears the list.

Try “Every time I approve something, move it to Completed” for a follow-up after an approved Live action. “When Clark has an answer, briefly show me the result” shortens new replies in the bar. Each event and each spoken phrase has one shortcut. A new one for the same trigger replaces it.

In a quiet room, try “When I snap my fingers, scroll down.” You can ask for a soft or loud snap. Dudan checks the microphone sound locally while the rule exists. A similar sharp sound can trigger it too.

Dudan skips desktop actions triggered by snaps or replies if screen control is off, the microphone is paused or Dudan is busy. A shortcut can’t confirm an action. Sensitive steps still require approval each time.

### Record a Live session for debugging

In Windows Live settings, turn on **Debug logging** before starting Live. It is separate from Demo mode for OBS. Recording is off by default and switches off when the app exits. Turn it off at any time to end recording without stopping Live. If you start recording partway through a conversation, subsequent prompts may include earlier context.

Use **Open log folder** to find `live-traces` in the current profile. Each session has a folder named with its local start time. A shortcut command outside a conversation starts a separate recording that stays open until you disable logging, stop the service or start Live. With OBS running, click **Mark moment** during a session to put a numbered marker in the timeline and on the settings screen.

- `timeline.txt` lists key events, milliseconds from the start and the utterance number. A dash means a session event. A helper acknowledgement means Windows accepted the command. It does not establish that the task succeeded.
- `events.jsonl` contains one event per line. Match `turn` across speech revisions, decisions and actions. Match `callId` for model requests and streamed replies, and `requestId` for native commands. `at` is UTC and `offsetMs` uses a monotonic clock. The final row reports dropped events. An interrupted recording can lack that row. Token counts and costs may be estimates.
- `input.activity` summarizes external input during unpaused screen sharing. The helper groups mouse moves into 40 ms intervals and counts ordinary key presses without recording key codes. Batches include native timestamps in Unix milliseconds, screen coordinates, net movement, buttons, wheel deltas, gesture progress and thresholds. `unmarked` means Windows did not flag the event as injected. `other_injected` means another source generated it. Dudan's own movement does not count towards a shake. A pause, interruption in polling or session end may discard the last batch.
- `input.takeover` records the event that actually interrupted control, even between batches. The qualifying event time is `nativeMs`. For a shake, timing starts when Live recognizes it. `detail.haltedMs` records when the helper blocked further input and `detail.haltLatencyMs` gives the elapsed milliseconds. Check the target app separately for button release and input already delivered. `input.control` covers Live shortcuts and stop controls. The model context and screenshots may still contain text you typed.
- `images/` holds the exact images from model requests, once per distinct image. To reconstruct an image input, concatenate its `prefix` with the base64 encoding of its referenced `file`.
- `privacy.frame` and `privacy.image` show the frame number, size, whether it covers the whole monitor and the number of blacked-out rectangles in `maskedRegions`. Areas outside the crop do not count. On an isolated test PC, set `DUDAN_LIVE_STRICT_MASK=1` before starting Dudan. Live always rejects frames without a mask result. This switch also drops frames if the mask changes during capture. Check the actual images with synthetic notifications on screen, since a count alone cannot show what was covered.

Treat the folder as private. It contains plaintext transcripts, prompts, model output, UI Automation labels, window titles, typed text and screenshots. Request headers, microphone audio and configured API keys are excluded from text logs. Anything visible on screen can still appear in an image. Dudan keeps these files locally until you delete them. Resetting context clears working memory, not these recordings.

## Build

dudan for Windows is the `:desktop` Gradle module, a Compose Multiplatform app on the JVM. It shares `:core` with the Android app: the Hermes client, the chat engine, OpenUI parsing and the schedule logic. Its screens are the Android app's, ported, and its strings and fonts are the Android app's files, copied in at build time.

```
./gradlew :desktop:run                       # run from source
./gradlew :desktop:packageMsi                # desktop/build/compose/binaries/main/msi/dudan-<version>.msi
./gradlew :desktop:test                      # unit tests
```

`packageMsi` bundles a Java runtime and downloads the WiX toolset the first time. The build fetches sherpa-onnx's JVM and Windows jars into `desktop/libs` once, checked against their SHA-256. The version is `packageVersion` in `desktop/build.gradle.kts`.

### Publish a release

Windows releases live on GitHub beside the phone's, with the tag `windows-v<version>`, the title `dudan for Windows v<version>`, and two files: `dudan-<version>.msi` and `SHA256SUMS`. Raise `packageVersion` and merge that to `main`; Windows Installer only replaces an installed dudan with a higher version. Then, on `main`, run the tests, `./gradlew :desktop:packageMsi`, and publish the MSI with its checksum as a pre-release.

To develop without a live agent, run the mock server in English, with its Agent screen, and point a separate profile at it. A `DUDAN_HOME` profile runs beside an installed dudan instead of handing over to it, but another dudan holding Ctrl+Alt+Space keeps that shortcut, so Settings says it's taken:

```
MOCK_LANG=en MOCK_DESKTOP=1 node tools/mock-hermes/server.mjs 8650
DUDAN_HOME=/tmp/dudan-dev ./gradlew :desktop:run       # connect to http://127.0.0.1:8650, key dev-key-dudan-0000000000
```

`DesktopJourneyTest` walks through a first session against that mock: setup, a question, an approval, the model picker, an older chat, the accent, a rich reply and its follow-up, the Agent screen card, taking and returning control in the Agent screen, and a quick question. It draws the real screens off screen and saves a picture of each step in `desktop/build/ui-shots`. It runs only when given the mock's address:

```
./gradlew :desktop:test -Pdudan.mock=http://127.0.0.1:8650
```

`chatListShortcutsAndTextSize` walks through the chat list (settle and snooze from a chat's menu, the groups, search), records a shortcut and has one refused, and changes the text size from Settings and from the keyboard, through the main window's own key handler.

It can't reach what Windows itself does: the tray, the global shortcut, the quick question's and the Agent screen's own windows, keys and the wheel on the agent's desktop, drag and drop, the file dialog and the sound output. Check those by hand after changing them.

`VoiceLiveTest` downloads both voices into a folder (about 750 MB the first time; a folder that has them is reused) and reads an English and a Dutch sentence through the PC's sound output:

```
./gradlew :desktop:test --tests '*VoiceLiveTest*' -Pdudan.voices=/tmp/dudan-dev/voices
```

`LiveServerTest` checks a real Hermes or Clark the same way, through a profile folder that is already set up: it loads the chat list, asks one short question on the quick model, and deletes that chat again. The key stays encrypted in the profile. It runs a real agent turn, so it only runs when given the folder:

```
./gradlew :desktop:test --tests '*LiveServerTest*' -Pdudan.live=%APPDATA%\dudan
```

## Code map

- `core/`: the Android-free code both apps use. `chat/`, `openui/`, most of `data/` and the voice helpers that don't touch audio (`SpeechLanguage`, `SpeechText`, `WakePhrase`, `Endpointer`, `LanguageGuess`, `DutchText`, `SupertonicFiles`, `AudioQueue`, `VoiceSamples`). `VoiceModels` has the Kokoro and Supertonic downloads, voices and settings, so both apps fetch the same files and sound the same. `ChatEngine` takes the app's `TurnOrigin.Device`, so each turn tells Hermes whether the user is on their phone or their PC, and its `activity` says which chats it's working in.
- `desktop/.../desktop/`: what's Windows-specific. `Main` sets up the windows, the global shortcut and the window's keys. `DesktopTray` puts dudan in the notification area and draws its menu itself, since Windows draws an AWT tray menu in the style of Windows 95. `GlobalShortcut` registers the quick question's keys with Win32 `RegisterHotKey`, and `QuickAsk` is the quick question. `Shortcuts` has the actions, their default keys and what may not be a shortcut. `DesktopSettings` keeps the settings file, `ChatMarks` the chat list's read, snoozed and settled state, and `ChatGroups` sorts the list into its groups. `DesktopIo` has the screen capture, the image file dialog, clipboard pictures and the single-instance guard, and `WindowChrome` colors the title bar.
- `desktop/.../voice/`: reading aloud. `ModelStore` downloads and checks a voice, `SherpaSpeech` runs Kokoro or Supertonic through sherpa-onnx and plays it with Java Sound while it's being made, and `DesktopSpeaker` picks the voice per reply.
- `desktop/.../ui/`: the Android screens, ported, apart from the first start (`SetupScreen` in `settings/Connection`), which is made for a window. `MainViewModel` mirrors the phone's, so the ported screens read the same. `components/Overlay` shows sheets and dialogs as layers inside the window, where the phone uses windows of their own. `openui/` draws rich replies, `chat/AgentScreen` and `DesktopController` the Agent screen, and `data/DesktopKeys` turns the PC's keys into Agent screen input. `LocalWindowShown` stands in for the phone's lifecycle: what only matters while someone looks waits for it.
