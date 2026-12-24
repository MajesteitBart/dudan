# Live calls on Android

Open a chat or choose **New chat**, then tap the phone. Review the price and privacy details. Check **Don’t ask again for this connection** and tap **Start Live call** to skip this step next time. Leave the box unchecked to approve just this call. Cancelling or choosing hands-free saves nothing.

The choice applies to the chat, the Today widget and the assistant overlay on this connection. The Today widget’s phone button, the side button, the assistant gesture and the overlay’s Live button start each new call in a fresh thread. The phone inside a chat continues that chat. Dudan asks before discarding an unsaved draft or attachment. To clear it, open **Settings > Voices > Ask again before each Live call**. An update from a version that had no checkbox asks once for your choice. Requests from other apps still require confirmation.

Live requires Booper to advertise `features.live.version: 1` and `transport: webrtc`. Connect directly or use a [paired phone enabled for Live](mobile-relay.md#live-calls). If a paired Booper relay cannot offer Live, you can choose hands-free or cancel. Older direct servers and Hermes open hands-free directly. The phone never needs an OpenAI key.

[Windows calls](windows.md#call-clark-and-share-a-window) use the same Booper connection and offer the same voices. Dudan Live for PC control has its own setup.

## Open Live with Android Assistant

Choose dudan as your default digital assistant in Android. In dudan, open **Settings > Assistant** and turn on **Open Live by default** for this connection. The side button, assistant gesture, wake word and optional Clark shortcut all open Live. Wait for the connection before speaking. Invoking the assistant during a call brings you back to it.

The switch appears when the server offers Live. You can turn it off even offline to restore your previous overlay settings. It does not grant call approval. With remembered approval, a system gesture, physical assistant button or dudan’s own wake word can start a paid call immediately. External launches, including the Clark shortcut and Bixby, and launches Android does not identify still ask before calling.

## Choose the Live voice

Open **Settings > Voices > Live voice**, or choose a voice in the first-call confirmation. During a call, tap **Next call voice** to change the voice for future calls. [Live chooses its voice at startup](https://developers.openai.com/api/reference/resources/live/methods/create). Your current call continues with its original voice.

Dudan remembers your choice for this connection. **Server default** clears it. If the server stops offering your choice, Dudan uses its default. This setting appears when the server and any paired relay advertise voice choices. Read-aloud voices are separate.

## During the call

- Speak while the assistant is talking to interrupt. Correct a lookup out loud or use the stop button beside the work indicator. When several lookups are running, choose the one to stop.
- Use **Mute** to silence your microphone. The call stays open and time still counts. Tap **Speaker** to switch between the earpiece and loudspeaker. With a headset connected, tap the audio output to choose a device.
- Tap **Camera** for the rear camera. Switch lenses with the flip button. Tap **Screen** to choose an app or your whole screen in the Android system dialog. The two sources replace each other. **Stop sharing** keeps voice connected. Locking stops visual sharing.
- Ask about the view. For a lookup that needs a picture, review the question and choose one image. Screen selection gives you three seconds to return to the app you want to show. The notification can start the countdown too. Review the picture in dudan before sending it. You can discard it or proceed without an image.
- **Transcript** shows recent words. Speech recognition can make mistakes. Check the written answer in your chat. Research and drafts can continue after hangup. Use a typed message for changes, messages to others or purchases.

Use **Hang up** to stop billing. You can also end a call from its notification. With notifications off, leaving the app may end the call. A lost connection can recover briefly. If the call ends, starting another requires a fresh tap.

## Privacy and price

OpenAI receives recent conversation text, audio and any video you enable. Stopping visual sharing prevents new frames. Earlier images may still influence the conversation. Booper keeps grouped text and answers in the chat. A picture you explicitly send is stored as a chat attachment. The shared screen never grants device control.

[Live pricing](https://developers.openai.com/api/docs/guides/voice-latency-cost?api=live) is US$0.05 per voice minute and an additional US$0.02 per minute of video. WebRTC has a 15-second minimum. The server can set shorter daily, call and inactivity limits. If the app cannot confirm closure, check the service before redialing.

## Development checks

Run `./gradlew :app:testDebugUnitTest --tests "*dudan.live.*"` for the offline call, transport, permission boundary and frame conversion tests. The release includes the arm64 WebRTC library. Keep the WebRTC native bindings and JNI Zero callbacks when minifying. Check the signed APK with the [upgrade tool](development.md#publish-a-release). Test the release build through connection setup against a local test endpoint. The consent screen appears before WebRTC loads.

A real acceptance pass needs explicit permission for media and a paid session. Check an existing chat and a new one, a headset disconnect, an incoming call, screen lock, background notification actions, camera switching and projection consent. Review a single still, interrupt a reply, correct a lookup, hang up and type in the same chat. Reopen it and verify that the answer and each queued message appear once. Confirm session closure on the server. An offline test cannot establish device routing, acoustic echo, actual playback or provider acceptance.
