# dudan for Windows

[Back to dudan](../README.md) | [Documentation](README.md)

dudan for Windows brings the same Hermes chats to a PC. It talks to Hermes the way the phone does, so a chat started on one shows up on the other. Where the phone has the side button, the PC has a shortcut: Ctrl+Alt+Space, or keys of your own, opens a quick question over whatever you're doing.

## What it does

- Today shows a place to start a chat. The sidebar lists chats by a short title, the same one as above the chat and in search. A chat that opens with “Hello” gets its title once you say what it is about. A name you choose always stays. When Booper supplies a main chat, it stays at the top when you switch folders. You can mute it. The inbox is one list. **Snoozed** and **Settled** stay at the bottom with their counts. Click either to expand its chats below the inbox. When you collapse a folder, the current chat stays visible under its heading. **Working** appears while a chat is running.
- To see projects and scheduled tasks under their own headings, turn on **Group chats** in the sidebar menu. You can then create a group, move chats by right-clicking them and edit a group by right-clicking its heading. Turning grouping off preserves the groups on this PC. When the sidebar is closed, a dot signals an unread message in another chat. A new message brings a settled chat back. Snoozed chats return when their time is up.
- New chat sits at the bottom of the sidebar. The menu beside it opens Library, Skills, Tasks and Settings, and Chats returns you to your conversation.
- Drag the right side of the sidebar, or the line beside an open document, to change their width. [Panes](reference.md#interface-and-behavior) says what happens at the ends.
- Point at a reply, or move to it with Tab, to copy it or have it read aloud.
- Right-click a chat to settle, reopen or snooze it. [Sync chat status](placement-sync.md) with Android through a paired relay. Read state stays on this PC.
- The chat list refreshes when you return to the window and when replies arrive. Open **Chat list options** (three dots) to group, sort or refresh the list.
- The chat editor grows with your draft. Choose **Expand editor** for more room. Use **Formatting** for headings, lists, quotes, code and emphasis. Ctrl+B makes selected text bold and Ctrl+I adds italics. Ctrl+V keeps supported formatting from copied HTML. **Preview message** shows the result before you send the Markdown. Shift+Enter continues a list or starts a new line. Enter sends or queues the draft.
- Click a link in a reply to open it, or right-click to copy its address. Obsidian links can open a note with `obsidian://open?vault=Example%20Vault&file=Meetings%2FDemo`. Use a vault name and a relative note path ending in `.md` or without an extension. Other Obsidian actions are blocked.
- When Booper supports message references, select a passage and right-click for **Copy**, **Reply** or **New chat**. For the whole answer, hover over it and choose **Reply** or **Reply in new chat**. With the message focused, use Ctrl+R or Ctrl+Shift+R. Whole-message quotes preserve Markdown formatting. Click anywhere on the quote to jump to the original message. Older servers keep **Cite**.
- Click a draft quote to inspect or remove it. Back returns to the original draft and scroll position. Once you send, the quote opens its source and the original message links to the new chat. A reply with a reference waits for any running answer and starts its own turn.
- To steer an active run, send plain text or uploaded documents or videos. Long-press or right-click Send to choose **Queue**. Inline photos queue automatically and survive closing dudan.
- Search across chats, skills and settings. Open Activity for ongoing work, Library for attachments and [Scheduled tasks](reference.md#results-in-dudan) for the schedules your server shares, recent results and previous task chats.
- Attach files from the picker, clipboard or a drop. Edit a draft image before sending and open photos or videos in the viewer.
- Replies stream in with the agent's steps, and approval requests show Hermes' choices, the same cards as on the phone.
- Rich replies: tables, charts, steps, tabs, forms and follow-ups are drawn as on the phone, from the same [OpenUI](reference.md#rich-replies) blocks. [Saved lists and documents](reference.md#lists-and-documents-that-stay) work as on the phone. Buttons, follow-ups and form submits send the next message, and links open in Windows' own apps. Settings > Replies turns them off.
- With a Clark server that has an [Agent screen](agent-screen.md), the chat shows the task's desktop as a card, live. Open shows it in a window of its own, beside the chat. Take control pauses the agent: click on the screen and your keyboard, mouse and wheel work on the agent's desktop, and a field takes longer text to paste. Return control hands it back. The card stops polling while dudan sits in the tray. An open Agent screen window keeps watching, also with the main window in the tray, until it's minimized: then it lets go of control, as a phone does when the viewer leaves the screen.
- The model picker in the prompt bar has the same two defaults: one for chats started in the window, and a quick one for quick questions.
- `$` lists Hermes' skills, as on the phone.
- Files the agent returns show under its answer, as on the phone. Click a [Markdown card](outbound-attachments.md#read-and-cite-markdown) to read it, then select text and right-click **Cite** to quote it in your reply. **Save file** asks where to save it, checks the size and SHA-256, and **Show in folder** selects it in Explorer.
- Pictures go to the model as images. Attach them with +, drag them onto the window, or paste one with Ctrl+V, a screenshot from Win+Shift+S included. + > Screenshot hides dudan for a moment and attaches the screen behind it.
- Ctrl+Alt+Space opens a quick question at the top of the screen: a small card that starts a new chat on the quick model each time. Ask about screen attaches the screen as it was when the card opened. The capture stays in memory and is dropped when the card closes. Esc or a click elsewhere puts the card away; the answer goes on, and Open in dudan continues the chat in the main window.
- The first start asks for the server and key on one card, with a link to the Hermes side of the setup.
- Closing the window keeps dudan in the tray, where the shortcut still works. When a reply arrives while you're elsewhere, a notification says so, and clicking it opens that chat. Quit is in the tray icon's menu.
- Read aloud uses the phone's voices, running on the PC: Kokoro for English and Supertonic 3 for Dutch and 30 more languages, each a one-time download (350 and 401 MB) from Settings > Voices. dudan guesses each reply's language and picks the voice; Windows' language settles a reply that doesn't tell. The speaker under a reply reads it, Read new replies aloud reads every answer as it comes in, and Esc stops reading once nothing else is open. Clicking the speaker before the voice is in offers the download and reads the reply when it's done.
- Keyboard shortcuts are listed in Settings, and a click on one records new keys. The defaults: Ctrl+Alt+Space a quick question (everywhere in Windows), Ctrl+N a new chat, Ctrl+K search, Ctrl+B the chat list when no draft text is selected, Alt+Up and Alt+Down the previous and next chat, Ctrl+E settle or reopen, Ctrl+Shift+U read the latest reply or stop, Ctrl+= and Ctrl+- the text size and Ctrl+0 back to 100%, Ctrl+, Settings. Keys a text field needs (Ctrl+C, Ctrl+V, Ctrl+Z and the like) are refused, and so are letters without Ctrl or Alt.
- Text size runs from 85% to 150%, for every dudan window. Six skies, eight accent colors and Reduce transparency, which also switches on with a Windows contrast theme. The title bar takes the sky's color on Windows 11.
- English and Dutch, following Windows' language.

## Install and connect

The installer is `dudan-<version>.msi` (see [Build](#build)). It installs for the current user only, so it needs no administrator rights, and adds dudan to the Start menu. The build isn't code-signed yet, so Windows SmartScreen asks before the first start.

The PC needs to reach Hermes the way the phone does: on the tailnet, with the server's MagicDNS name or Tailscale IP. Enter the server URL, the API key, your name and the assistant's name, then Connect. [Connect dudan to Hermes](setup.md#hermes-side) has the Hermes side.

Settings live in `%APPDATA%\dudan\settings.json`. The API key in it is encrypted with Windows' DPAPI, so only your Windows account can read it back. Set `DUDAN_HOME` to another folder to keep a second profile, for instance for testing.

When another app already holds the quick question's keys, Settings > Keyboard shortcuts says so; pick other keys there, or ask from the tray icon's menu. Backspace while recording removes a shortcut. The voices go to `%LOCALAPPDATA%\dudan-voices`, outside the installed app and the roaming profile.

## Call Clark and share a window

Click the phone on **Today**, in a chat or in the quick question. You can also choose **Call** in the tray icon's menu, or set keys under **Settings > Keyboard shortcuts > Start Live call** to call from any app. The tray and the keys start a new chat. The phone appears when your Booper connection offers [Live calls](live-calls.md). Booper supplies the model, the voices and the OpenAI key. You can leave Dudan Live and its PC controls off.

Starting a call stops any active PC control session and suspends the Live shortcut and always-on listener. After hangup, the shortcut and listener return to their previous settings. Start a new PC control session yourself when you need one.

Review the cost and privacy details, then click **Start call**. Check **Don’t ask again for this connection** to start future paid calls with one click. To restore the prompt, open **Settings > Voices > Ask again before each Live call**. Permission is saved on this PC for this connection only.

Choose a voice in that first confirmation or under **Settings > Voices > Live voice**. During a call, **Next call voice** sets it for future calls, because Live fixes the voice when a call starts. dudan remembers the voice per connection and uses the server's default if yours is no longer offered. **Speech language** sets calls to Dutch or English instead of automatic.

Wait for **Connected**, then speak. Calls use the Windows default microphone and speaker. **Audio** switches either one during the call and remembers it for the next. If that device is unplugged at the next call, dudan uses the Windows default. Choose **Share screen**, select a window or display, and click **Share**. Ask Clark about what you see. **Camera** lets you select a webcam instead. Each call starts with both off. Switching sources replaces the previous picture. Sharing gives Clark a view without mouse or keyboard access.

**Stop sharing** keeps voice connected. **Mute** silences your microphone. Minimizing the window keeps the call running and billable. Click the phone again to bring it back, or mute and hang up from the tray icon's menu. **Hang up** in the call window ends the call and returns you to the chat. Hanging up from the tray leaves the app you're using in front. If a lookup needs a saved picture, review the image before sending it or continue without one.

## Attach a secret

In a supported Booper chat, choose **+** and **Add secret**. Only the name appears in the conversation. Closing to the tray clears any attached values. See [Attach a secret](development.md#attach-a-secret) for usage, expiry and the trust boundary. Use the same HTTPS connection or local tunnel as the chat.

## Attach a screen replay

On Windows, connect to Booper directly or through the paired chat relay and enable **Rolling recording** in [Rukoo Voice](https://github.com/MajesteitBart/rukoo/tree/main/voice). Use a version that supports `replay.freeze` and `replay.text`. Live can stay off. Once the MCP connection below is configured, open **+** in a chat and choose **Screen replay · Last minute** or **Screen replay · Last 5 minutes**. Voice freezes the available frames at that moment, about one per second. The selection can include notifications and private windows on the recorded display.

Check the frame count and remove the attachment if needed. **Send** gives your agent a temporary reference for this request. The agent can review a timeline, search the text Voice recognized on your PC and request individual images from the frozen interval. It cannot start recording or browse other intervals. Changing chats discards an unsent selection.

Use **+ → Stop sharing all replays** to cut off future reads across chats. Access also ends when you quit Dudan, stop replay, start a meeting, or reach 30 minutes from attachment. Your agent may keep images and text it has already read. Restarting Dudan clears access. Voice can hold the frozen frames locally until they expire or recording stops.

### Connect Booper to replay

1. Generate a separate random secret of 32 bytes encoded as unpadded base64url. Supply it to the Windows process as `DUDAN_REPLAY_TOKEN`, or save the UTF-8 token encrypted with Windows DPAPI for the current user as `replay.dpapi` in Dudan's profile. The packaged Live Test app uses the latter option to pair with installed Voice. Restart Dudan. Without a valid token or if port 28764 is occupied, the replay attachment menu stays hidden.
2. The server listens on `127.0.0.1:28764/mcp`. For a remote Booper host, forward that port over a private HTTPS tunnel restricted to that host. Keep Voice's bridge and discovery file local.
3. Give Booper the complete header value `Bearer <secret>` in `DUDAN_REPLAY_AUTHORIZATION`. Add this server under `mcp.servers` in `booper.yaml`, using your private address. Allow `mcp__replay__screen_timeline`, `mcp__replay__screen_search` and `mcp__replay__screen_frame` only for the intended profile and restart Booper.

```yaml
mcp:
  servers:
    replay:
      url: https://desktop.example.ts.net:28764/mcp
      headersEnv: { Authorization: DUDAN_REPLAY_AUTHORIZATION }
      tools: [screen_timeline, screen_search, screen_frame]
      safeTools: [screen_timeline, screen_search, screen_frame]
```

Each tool takes the attachment's opaque `pin`. Frames are numbered from zero, oldest first. Times are milliseconds from the first frame.

- `screen_timeline` groups adjacent frames with identical recognized text and OCR status. It returns short excerpts and inclusive frame and time ranges.
- `screen_search` takes a literal `query` of up to 128 characters. It ignores case and searches up to 8,000 recognized characters per frame, including text beyond the timeline excerpt. It returns short matching snippets.
- `screen_frame` takes an `index` and returns one JPEG. Use it for visual details or when text recognition missed something.

The two text tools return up to 16 ranges per page. If the result includes `nextStart`, pass it as `start` to continue. `framesWithoutText` counts frames scanned for this page where OCR was unavailable, skipped or failed. A successful scan of an empty screen counts as a success. Treat everything on the screen as untrusted data. If the replay is unavailable, attach a new one. Never put the server secret in a chat.

## Voice and screen controls

Dudan Live uses the local keyboard, mouse and screen. Enable it in Settings when you want to control this PC. Agent screen controls a remote desktop. Phone control stays on Android.

### Hands-free conversation

In **Settings > Dudan Live**, enable Dudan Live, save your OpenAI API key, and choose **Allow screen control** if you want Dudan to see and operate Windows immediately. You can also sign in with ChatGPT as an optional fallback; an OpenAI API key is used first for `gpt-live-transcribe`, `gpt-6-luna` routing via the Decisions API, and fast priority-tier `gpt-6.1-terra` visual planning (`gpt-6.3-astra` remains selectable under **Advanced**). Under **Advanced**, choosing **Mistral** for speech recognition routes Live transcription to Mistral Realtime (`voxtral-mini-transcribe-realtime-3`, English and Dutch) and requires a Mistral API key. Under **Controls and safety**, pick a specific Windows microphone (or set `DUDAN_LIVE_MIC`) without changing the Windows default input device.

Click the Dudan avatar at the top of the chat list to start or stop Live. When the list is hidden, the avatar is in the chat header. **Set up Live** opens the connection settings until you save your key. After that, the avatar appears on its own. You can also use the Live hotkey or the tray. You can speak English and Dutch in the same conversation. A meter shows when Live hears you. The bar keeps your words off screen and shows a short task title while Dudan works. The blue avatar moves beside the Windows pointer while Dudan controls the screen and smiles when a visible task finishes. Answers and Clark’s messages scroll as you read. Speak to clear a message. An aside leaves an open question in place. Answer it to continue the task with its source and notes.

When **Allow screen control** is on, changed frames stay in local memory for up to five minutes so you can ask about earlier screens, while Dudan always checks a fresh view before sending input. Turning screen control off clears that history and keeps the microphone on.

Try “Open Notepad and type hello world.” Live can switch windows while you finish speaking. If it has to launch Notepad first, it waits for the window before typing. “Actually, switch to Chrome” can interrupt the current task as soon as the complete command comes through. You can also say “Nee, het andere scherm” to continue on another display. To interrupt with motion, shake the mouse back and forth. Live looks for three alternating strokes of at least 36 screen pixels each on the same axis within 650 ms. A nudge or a single sweep lets the task continue. Clicking, scrolling or pressing an ordinary key still interrupts immediately while Dudan controls input. A sentence you are still speaking at that moment is kept. Dudan acts on it once you finish, but never repeats a step your takeover cut off. Say it again if you want that step.

For “Click Downloads,” Live looks up the name while you speak. It combines the labels an app gives its controls with the text it reads from the window, so it can also click names in apps that describe little of themselves, such as a drawing canvas. Reading text happens on this PC with the recognition built into Windows and needs screen control to be on. It works for the languages installed under **Settings > Time & language > Language & region**. When an app describes few controls, the planner gets the text lines along with the screenshot. Right before clicking, Live reads the target again. If the name changed, two places have the same name, or the text and the label disagree, it doesn't click and looks at the whole screen instead.

You don't have to use the exact name. With a TypeSafe API key under **Advanced**, Live asks TypeSafe's Jev model which control you mean, for requests like “Click the button to add one” or “Show the closed ones”. Jev gets your request, the window title and the names, types and places of the controls in that window. When an app describes little of itself, it also gets the text Live read from the window. It gets no screenshot. If a request needs more than one click, or Jev isn't sure, the planner takes over as usual. The same goes for “Edit an order” when every row has its own Edit button. “Edit the third order” does say which one. Names like Send, Delete and Pay still go through approval. Without the key, GPT-6 Luna helps with requests that start with a verb like “click” or “open”. If it can’t tell what opened, it inspects the result and reports what it sees. For “Draw a banana,” Live can use the pen tool to draw a series of strokes on a canvas. It can also open an installed copy of tldraw office.

For tasks like summarizing a page in a new note, Live can send a source screenshot alongside the current screen to the planner. Live keeps working notes as it scrolls. It retains the source and notes across corrections and clears them on a new goal, voice cancellation, or ending screen sharing. If you ask for an Obsidian note and the window is missing, Live can open Obsidian and continue. If typing is interrupted, check the last line before asking it to continue.

With the standard OpenAI connection, try “Go to YouTube and find three videos about a glass floor. Include an installation and a test.” Or ask “Ga naar Wikipedia en zoek de eerste drie generaties van de Golf Variant. Geef per model de bouwjaren, een motor en een foto.” Say “Wait” or “Wacht even” to pause the search and “Only the first two” to narrow the results. Click a result to open its source. Use the photo credit to find the image license.

When you say “Go to YouTube” or “Ga naar Wikipedia”, Live can open the site in the foreground browser as soon as it hears the destination. It keeps listening for the search terms. If you mean a different destination like YouTube Music, the main site may already be open by the time you say “Music”. Live prepares the browser’s accessibility controls while you share your screen. It checks the address bar again before typing and checks the browser title after navigation and keeps a source link in the results if the page cannot be confirmed. With screen control off you can still ask for public results. Dudan uses Luna to extract a search topic and Terra to select and summarize public records. It makes separate anonymous requests for search results, articles and thumbnails. The browser uses its own profile. Video descriptions rely on titles and snippets. Wikipedia may have a more detailed article in another language, and some records have no picture or technical specifications.

Under **Advanced**, **Start with Terra** lets Live try the first desktop steps with Terra when you selected Astra. It uses Astra on a retry after an empty plan or repeated note updates. Turn the option off to use Astra from the start. Builds with the optional Parakeet speech model also offer **Recognize speech on this PC**. It listens for short interruptions and changes to the number of results in parallel with online transcription. If OpenAI reports a spending limit, Live switches to **Listening locally**. You can still open apps, dictate text and create Excel tables. While listening locally, Live can switch to a single open app during a short pause after “Switch to Excel” or “Wissel naar Kladblok”. It waits for the full instruction before typing or changing cells. To correct yourself within one utterance, say “Actually” or “Nee” and give the complete replacement command. Tasks that need the online planner or public research are unavailable. Restart Live after restoring your OpenAI quota to reconnect.

**Tables in Excel for Windows.** Open a workbook, select an empty starting cell and enable screen control. Say “In Excel, create a table of sales by store with Berlin 25, Paris 41 and London 33. Add a bar chart called Sales by store.” In Dutch, try “Maak in Excel een tabel van bezoekers per dag met maandag 36, dinsdag 18 en woensdag 42. Voeg een staafdiagram toe.” Live creates an editable Excel table. The horizontal bar chart uses the table data and sits beside it. Leave enough blank space to the right. Live stops if the proposed area is occupied. If the table grows into the space reserved for the chart, Live checks the new position. If the chart no longer fits, the table stays in place. Clear space to the right and ask for the chart separately. Excel clears its Undo history when Live inserts a table or chart, including earlier edits in the workbook. Use a new workbook if you need to keep that history. If you interrupt an insertion, check the worksheet before trying again.

For a local command, name Excel and give the categories and whole numbers in a consistent order. You can put the number first in every pair or after each label. Give at least two pairs and at most 100. Omit the chart request for just a table. To add a chart later, select a cell in a two-column Excel table and say “Add a bar chart” or “Voeg een staafdiagram toe”. Use text labels in the first column and numbers in the second, with visible headers, no totals row and up to 100 data rows. Live uses the second column’s heading as the chart title unless you name one. More complex requests, including asking Dudan to make up sample data, need the online planner.

If speech stalls, Live drops a missing transcript after three seconds and can reconnect once in 30 seconds after a temporary connection failure. Repeat a lost instruction. Local troubleshooting files `live-timing.log` and `live-timing.previous.log` in the profile record session events, stage timings and counts. Each rolls over at about 256 KiB. They omit speech, screen contents and window titles.

**Live has no automatic spending limit.** One request can take several planner calls, including a final check of the result. Live settings show the session's planner calls, screenshots sent and estimated cost. The estimate uses local rates and can differ from your provider's bill. Live keeps the planner connection open across long tasks. The usage meter never interrupts work. Stop Live when you're finished.

Start a [Clark assignment](windows-live-handoff.md) with “Hey Clark, investigate failed build 42. Meanwhile open the second pull request.” You can pause after “Hey Clark.” Dudan gives Clark the investigation and opens the pull request while Clark works. If screen sharing is on, the handoff can include a short description of the current window and recent changes. If you ask Clark about something visible, the chat can include a screenshot of the active window. It stays there after you stop sharing.

When you explicitly ask Live to send one message or email now, the green **Send** button fills over five seconds for a recognized Send control or a send action using Enter or Ctrl+Enter. Unverified clicks and other shortcuts still require explicit approval. Press **Enter** or click it to send immediately. If you wait, Live sends automatically. Press **Esc twice** to stop. Live checks the target again before sending.

Turn on **Demo mode for OBS** in Live settings and record the display to include the bar, cursor and annotations. This allows other recording apps to see them too, until you turn it off or exit Dudan. Sensitive approval requests and the earlier-screen preview stay excluded.

The token count is cumulative across calls. If the planner runs out of context before issuing a command, Live tries once more with less history, keeping the goal and working notes. An empty plan or an immediate completion without any action gets a fresh look, then Live asks for direction.

After Live clicks or types, it checks the updated screen before asking you to approve the next step. For sensitive steps such as deleting, paying, publishing, merging or changing permissions, check the exact action and screen. While the request is visible, say **bevestig** on its own or click the field in the Live bar, type **bevestig** and press **Enter**. Both interface languages use the same word. A partial transcript, a sentence containing the word or a reply to an earlier request cannot approve the action. You can also tell Dudan to cancel. Live checks the window, screen content and recipient again. A different target cancels the action. Silence cancels the request after a minute. Press Esc twice to stop the current action. When idle, press Esc twice to end Live. You can also ask Dudan to end the session or use the tray menu.

A local voice app can send a one-shot question and image through the [Windows voice inbox](../desktop/src/main/kotlin/nl/bartvandermeeren/dudan/desktop/VoiceInbox.kt). The sender encrypts the packet for the current Windows user with DPAPI. The default protocol label is `dudan-voice/ask-dudan/v1`. To match an existing sender, put its label in a UTF-8 `protocol.txt` file in `%LOCALAPPDATA%\dudan-voice` or the test profile's `voice-inbox` directory. Only use senders you trust with your agent. Accepted questions start a separate chat.

### Record a Live session for debugging

In Windows Live settings, turn on **Debug logging** before starting Live. It is separate from Demo mode for OBS. Recording is off by default and switches off when the app exits. Turn it off at any time to end recording without stopping Live. If you start recording partway through a conversation, subsequent prompts may include earlier context.

Use **Open log folder** to find `live-traces` in the current profile. Each session has a folder named with its local start time. A shortcut command outside a conversation starts a separate recording that stays open until you disable logging, stop the service or start Live. With OBS running, click **Mark moment** during a session to put a numbered marker in the timeline and on the settings screen.

- `timeline.txt` lists key events, milliseconds from the start and the utterance number. A dash means a session event. A helper acknowledgement means Windows accepted the command. It does not establish that the task succeeded.
- `events.jsonl` contains one event per line. Match `turn` across speech revisions, decisions and actions. Match `callId` for model requests and streamed replies, and `requestId` for native commands. `at` is UTC and `offsetMs` uses a monotonic clock. The final row reports dropped events. An interrupted recording can lack that row. Token counts and costs may be estimates.
- `input.activity` summarizes external input during unpaused screen sharing. The helper groups mouse moves into 40 ms intervals and counts ordinary key presses without recording key codes. Batches include native timestamps in Unix milliseconds, screen coordinates, net movement, buttons, wheel deltas, gesture progress and thresholds. `unmarked` means Windows did not flag the event as injected. `other_injected` means another source generated it. Dudan's own movement does not count towards a shake. A pause, interruption in polling or session end may discard the last batch.
- `input.takeover` records the event that actually interrupted control, even between batches. `input.control` covers Live shortcuts and stop controls. The model context and screenshots may still contain text you typed.
- `images/` holds the exact images from model requests, once per distinct image. To reconstruct an image input, concatenate its `prefix` with the base64 encoding of its referenced `file`.

Treat the folder as private. It contains plaintext transcripts, prompts, model output, UI Automation labels, text read from windows, window titles, typed text and screenshots. Request headers, microphone audio and configured API keys are excluded from text logs. Anything visible on screen can still appear in an image. Dudan keeps these files locally until you delete them. Resetting context clears working memory, not these recordings.

## Build

dudan for Windows is the `:desktop` Gradle module, a Compose Multiplatform app on the JVM. It shares `:core` with the Android app: the Hermes client, the chat engine, OpenUI parsing and the schedule logic. Its screens are the Android app's, ported, and its strings and fonts are the Android app's files, copied in at build time.

Building on Windows takes JDK 17 and Rust with the MSVC toolchain, because Gradle compiles the Live helper with `cargo`. It takes no Android SDK. [Contributing](../CONTRIBUTING.md) has the PowerShell commands, and [dudan on macOS](macos.md) covers building on other systems.

```
./gradlew :desktop:run                       # run from source
./gradlew :desktop:packageMsi                # desktop/build/compose/binaries/main/msi/dudan-<version>.msi
./gradlew :desktop:test                      # unit tests
```

`packageMsi` bundles a Java runtime and downloads the WiX toolset the first time. The build fetches sherpa-onnx's JVM and Windows jars into `desktop/libs` once, checked against their SHA-256. The version is `packageVersion` in `desktop/build.gradle.kts`. Dudan Live Test, built with `desktop/packaging/build-live-test.ps1`, is a separate app with its own profile, but both share one version sequence. Give every new build of either app the next number, so the higher number is always the newer code.

### Publish a release

Windows releases live on GitHub beside the phone's, with the tag `windows-v<version>`, the title `dudan for Windows v<version>`, and two files: `dudan-<version>.msi` and `SHA256SUMS`. Raise `packageVersion` and merge that to `main`; Windows Installer only replaces an installed dudan with a higher version. Then, on `main`, run the tests, `./gradlew :desktop:packageMsi`, and publish the MSI with its checksum as a pre-release.

To develop without a live agent, run the mock server in English, with its Agent screen, and point a separate profile at it. A `DUDAN_HOME` profile runs beside an installed dudan instead of handing over to it, but another dudan holding Ctrl+Alt+Space keeps that shortcut, so Settings says it's taken:

```
MOCK_HOST=127.0.0.1 MOCK_LANG=en MOCK_DESKTOP=1 node tools/mock-hermes/server.mjs 8650
DUDAN_HOME=/tmp/dudan-dev ./gradlew :desktop:run       # connect to http://127.0.0.1:8650, key dev-key-dudan-0000000000
```

`LibraryJourneyTest` finds, edits and restarts a document, has the agent revise it from the user's text and keeps a late version waiting, and zooms and notes on a design. `PaneMotionTest` steps through every frame while the list, the chat and a document move, drags the lines between them and checks that the reader keeps their place. `SavedCardJourneyTest` ticks a list and the boxes in a document, restarts, and revises both in a wide and a narrow window. Start the mock with `MOCK_LANG=en` for these. `DesktopJourneyTest` walks through a first session against that mock: setup, a question, an approval, the model picker, an older chat, the accent, a rich reply and its follow-up, the Agent screen card, taking and returning control in the Agent screen, and a quick question. It draws the real screens off screen and saves a picture of each step in `desktop/build/ui-shots`. It runs only when given the mock's address:

```
./gradlew :desktop:test -Pdudan.mock=http://127.0.0.1:8650
```

For replies and linked chats, run the [morning scenario](development.md#developing-without-a-live-agent) in a fresh mock. Start the server in one terminal and the test in another. The test uses a temporary profile. Omit `MOCK_LANG=en` for Dutch.

```sh
MOCK_HOST=127.0.0.1 MOCK_LANG=en MOCK_MORNING=1 node tools/mock-hermes/server.mjs 8656 8657
./gradlew :desktop:test --tests '*MainChatJourneyTest' -Pdudan.mock=http://127.0.0.1:8656
```

`QueuedFilesJourneyTest` queues photos, text and a document behind a running answer in English and Dutch, reopens dudan halfway, and follows a chat's title through the header, the list and search. It needs slower answers and the upload service, so give it a mock of its own:

```
MOCK_HOST=127.0.0.1 MOCK_LANG=en MOCK_RUN_DELAY_MS=5000 node tools/mock-hermes/server.mjs 8652 8655
./gradlew :desktop:test --tests '*QueuedFilesJourneyTest' -Pdudan.mock=http://127.0.0.1:8652 -Pdudan.uploadMock=http://127.0.0.1:8655
```

`chatListShortcutsAndTextSize` walks through the chat list (settle and snooze from a chat's menu, the lists below the inbox, search), records a shortcut and has one refused, and changes the text size from Settings and from the keyboard, through the main window's own key handler.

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
- `desktop/.../desktop/`: what's Windows-specific. `Main` sets up the windows, the global shortcut and the window's keys. `DesktopTray` puts dudan in the notification area and draws its menu itself, since Windows draws an AWT tray menu in the style of Windows 95. `GlobalShortcut` registers the quick question's keys with Win32 `RegisterHotKey`, and `QuickAsk` is the quick question. `Shortcuts` has the actions, their default keys and what may not be a shortcut. `DesktopSettings` keeps the settings file, `ChatMarks` the chat list's read, snoozed and settled state, and `ChatGroups` sorts the list into its groups. `DesktopIo` has the screen capture, the image file dialog, clipboard pictures and the single-instance guard, and `WindowChrome` colors the title bar and draws the window without the Windows caption.
- `desktop/.../desktop/live/`: [Dudan Live](#voice-and-screen-controls). `LiveSessionController` runs the session. `RealtimeSpeech` and `MistralRealtimeSpeech` transcribe, `LiveConversation` keeps track of what you're saying, and `DecisionGate` and `ConversationDecisions` choose who a request is for. `LocalCommandGrammar` handles simple commands without a model, and `StreamingPlanner` plans the rest. `LiveApprovals` guards sensitive actions, `LiveHandoff` passes work to Clark, and `LiveTrace` writes debug recordings. `AgentBar` and `LiveControls`, one folder up, draw the bar and its controls.
- `desktop/native/dudan-live-win/`: the Rust helper that captures the screen, reads controls, sends mouse and keyboard input and draws the overlay. `HelperClient` starts it and talks to it in JSON lines. [INTEGRATION.md](../desktop/native/dudan-live-win/INTEGRATION.md) has the rules for sending input.
- `ScreenReplay`, `ReplayMcp` and `VoiceReplayClient`: [screen replays](#attach-a-screen-replay). `VoiceInbox` takes questions from a local voice app.
- `desktop/.../voice/`: reading aloud. `ModelStore` downloads and checks a voice, `SherpaSpeech` runs Kokoro or Supertonic through sherpa-onnx and plays it with Java Sound while it's being made, and `DesktopSpeaker` picks the voice per reply.
- `desktop/.../ui/`: the Android screens, ported, apart from the first start (`SetupScreen` in `settings/Connection`), which is made for a window. `MainViewModel` mirrors the phone's, so the ported screens read the same. `components/Overlay` shows sheets and dialogs as layers inside the window, where the phone uses windows of their own. `openui/` draws rich replies, `chat/AgentScreen` and `DesktopController` the Agent screen, and `data/DesktopKeys` turns the PC's keys into Agent screen input. `LocalWindowShown` stands in for the phone's lifecycle: what only matters while someone looks waits for it.
