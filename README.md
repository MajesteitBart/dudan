[Let your agent install and set up dudan](skills/README.md#let-your-agent-set-it-up).

<p align="center">
  <img src="assets/dudan-wordmark.png" alt="dudan" width="800">
</p>

Your agent, one side-button press away.

dudan connects to Booper or [Hermes Agent](https://github.com/NousResearch/hermes-agent) on Android and [Windows](docs/windows.md). It defaults to Clark on Booper. Chat, talk hands-free, ask about what's on your screen, or send a file for the agent to work on. Your conversations live on the selected server.

<p align="center">
  <img src="docs/screenshots/overlay.jpg" alt="The assistant overlay over the home screen, with a spoken question and its answer" width="260">
  <img src="docs/screenshots/rich-reply.jpg" alt="A reply comparing three energy contracts in a table and a bar chart" width="260">
  <img src="docs/screenshots/files.jpg" alt="A PDF, a spreadsheet, a recording and a video sent to the agent in one message" width="260">
</p>

## Press, speak, done

Make dudan your phone's digital assistant and hold the side button, or say "Ok Clark" (or your own wake phrase), to start talking. The overlay opens over the app you're using, listens to your question and reads the answer aloud. Tap **Ask about screen** to include a screenshot, or take the conversation into the full app.

Voice input handles English, Dutch and more, with speech recognition running on your phone. Replies are read aloud in the language they're written in, by voices on your phone for 31 languages, English, Dutch and German among them. Leave each language on Automatic or pick its voice, use your Bluetooth headset's microphone, or turn on **Live mode** for a hands-free conversation.

### Call from an Android chat

On a direct Booper connection with [Live calls](docs/live-calls.md) enabled, tap the phone in a chat. You can interrupt the answer, switch cameras, share an app and return to the same conversation after hanging up. OpenAI processes the call and charges by duration. You see the terms before your first call. Other servers keep the existing hands-free mode.

## Give your agent a hand on your phone

"Open Spotify on my phone." "Set a timer for ten minutes." "Turn the volume down."

Hermes can open apps and links, set timers and alarms, control playback and volume, and check your phone's status. You can ask from dudan or another Hermes channel, including Telegram.

## Replies you can use

A comparison can be a table. A trend can be a chart. A question can come with a form or a few choices to tap.

dudan renders rich replies inside the chat: charts, tables, steps, tabs, forms and buttons. Tap a chart to inspect its values, submit a form, or tap a suggestion to keep going. Copying and sharing preserve the tables and lists. Markdown and code blocks work too.

## Send the whole file

Attach photos, PDFs, spreadsheets, audio, video or other files, with up to eight attachments per message and files up to 250 MB. Share them straight from another Android app. Photos go to the model as images; other files go to the Hermes host, where the agent can read, transcribe or inspect them with its tools.

Uploads resume after a dropped connection. Booper handles file uploads on its app channel. Hermes uses a separate [upload service](tools/hermes-upload/README.md).

With a compatible Clark server, the agent can send files back too. Images show in the chat. Open a Markdown file in the chat and select text to cite it in your reply. Save file stores any file, an APK included, where you choose. See [Files returned by Clark](docs/outbound-attachments.md).

## Keep up with the work

On a Booper connection with a main chat, your agent stays above **Working** and **Inbox**. Open it for the morning brief and later updates. You can mute it or mute an individual task under [Scheduled tasks](docs/reference.md#results-in-dudan).

To answer one point in a long brief, select the sentence and choose **Reply** or **New chat**. A new chat appears in Inbox after you send. Follow the quote back to the brief, or open the linked conversation under the original message. [Android and Windows reply controls](docs/development.md#reply-to-a-message).

On Android, hold an empty spot on your home screen, choose **Widgets**, then add **dudan > Latest messages**. Tap a message to open that conversation. Long-press a chat in dudan and choose **Give widget priority** to star it. Tap the sliders on the widget to choose **Priority first**, **Priority only** or **Latest messages**. In **Priority only**, one starred chat gets the full preview area and several share it equally. Resize the widget or tap the page number to see more. Anyone who can see your home screen can read the titles and previews. Muted, snoozed and settled chats stay out of the widget.

For a daily overview, add **dudan Today** from the same picker. Resize from a face or shortcut bar to Clark’s briefing, up to two Todoist tasks and Inbox titles. Starred and unread chats come first, including scheduled updates. Tap **…** to show up to three upcoming phone events or manage tasks. Tap an event to open it in your calendar. Use **×** to hide an individual suggestion until the next briefing. Tap Clark’s avatar for the Inbox, the phone to start Live in a fresh thread or message-plus for a new text chat. Anyone looking at the home screen can see its contents. [How Today updates and what stays on the phone](docs/development.md#dudan-today-widget).

With a compatible Clark server, an [Agent screen](docs/agent-screen.md) card shows the task's dedicated desktop. Open it to watch, take control, and explicitly return control to the agent. Existing Hermes servers keep working with this feature hidden.

Watch the agent's steps as it works, expand the details when you need them, and answer approval requests before Hermes runs commands that require your permission. Text and file tasks keep running on the server if your connection drops; dudan catches up when you're back. You'll get a notification when a reply arrives while you're elsewhere.

Each chat has one short title, the same in the sidebar, above the chat and in search. A chat that opens with “Hello” gets its title once you say what it is about, and keeps it when the talk moves on. A name you choose always stays.

The inbox shows one list with pinned chats first. **Snoozed** and **Settled** stay at the bottom with their counts. Tap either to expand it below the inbox. Collapse it again and the chat you’re reading stays visible under its heading. While a chat is running, **Working** appears above those two rows and shows when a chat needs your approval.

To divide the inbox and Settled under headings, turn on **Group chats** in the chat list’s ⋮ menu. With a [relay that knows your projects](docs/mobile-relay.md#file-chats-under-projects), chats are filed under them automatically, and results of scheduled tasks get a section of their own. Tap a heading to close or open it. Make groups of your own with **New group** in the same menu, or long-press a chat and choose **Move to group**. Long-press a group’s heading to rename it, change its chats or remove it. A chat you move stays where you put it, also when the relay would file it elsewhere. Groups stay on the device where you make them, also while **Group chats** is off.

When the sidebar is closed, a dot tells you another chat has an unread message.

Search, pin and rename chats. Browse Hermes skills, or type `$` in a message to tell the agent which skill to use. Run, pause or resume scheduled tasks, or add and change them with a picker for once, every few minutes or hours, daily, weekly, monthly or a cron of your own. Open **Scheduled tasks** to check recent runs and find previous task chats. Conversations from other Hermes channels can appear in your chat list too.

## Pick the model and the mood

Choose from the models your Hermes server offers, adjust the thinking level, and use fast mode where supported. Set separate defaults for app chats and the assistant overlay, so a quick spoken question can use a different model from a longer task.

Six backgrounds, eight accent colors, frosted glass and a layout that adapts to a foldable's inner and cover screens. Reduce transparency switches the glass to solid panels. The interface is available in English and Dutch.

<p align="center">
  <img src="docs/screenshots/approval.jpg" alt="The agent's steps and an approval request before it deletes a folder" height="420">
  <img src="docs/screenshots/model-picker.jpg" alt="The model picker with thinking level and fast mode" height="420">
  <img src="docs/screenshots/foldable.jpg" alt="The chat list and a chart reply side by side on a foldable's inner screen" height="420">
</p>

## On your PC

[dudan for Windows](docs/windows.md) opens the same chats. Click the phone to [call Clark and share a window, display or webcam](docs/windows.md#call-clark-and-share-a-window). Press Ctrl+Alt+Space to ask a quick question over whatever you're doing. Turn on Dudan Live to control the PC with your voice.

There is no Mac app yet. [dudan on macOS](docs/macos.md) lists what a port needs.

## Get started

For the phone, you'll need Android 12 or later on a 64-bit ARM phone, a Booper app channel or Hermes API server, and a private connection to the server. Use Tailscale for direct access or the optional [HTTPS chat relay](docs/mobile-relay.md) for Booper. Download the newest `android-v` APK from the [releases page](https://github.com/MajesteitBart/dudan/releases), or build it yourself. The Windows installer is there too, under `windows-v`.

For guided installation, [copy the setup prompt and let your agent prepare Hermes and walk you through the phone setup](skills/README.md#let-your-agent-set-it-up).

- [Connect your harness and set up your phone](docs/setup.md)
- [Install dudan for Windows](docs/windows.md#install-and-connect)
- [Build the APK and develop locally](docs/development.md)
- [Contribute a change](CONTRIBUTING.md)
- [Upgrade an existing installation](docs/upgrading.md)
- [Behavior, limitations and model credits](docs/reference.md)

[Documentation](docs/README.md) | [Brand assets and animated reveal](docs/branding.md)

## License

dudan is released under the [MIT License](LICENSE). The bundled Google Sans Flex and Google Sans Code fonts are under the SIL Open Font License 1.1; their license files are in [licenses/](licenses/). The speech models the app downloads on first use have their own licenses, listed under [Model credits](docs/reference.md#model-credits).
