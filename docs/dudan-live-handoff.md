# Clark assignments in Dudan Live

Say “Hey Clark, investigate that deployment failure. Meanwhile, open the second pull request.” Clark gets the investigation in a new Booper chat. Dudan opens the pull request while Clark works. You can pause briefly after “Hey Clark” or switch languages mid-request.

After switching apps, ask “Clark, hoe staat het met de deployment?” A follow-up goes to the assignment's chat, even if another chat is open. If two jobs could fit, name the job in your question. Say “Typ Clark in de titel” to dictate the name. You can open the chats from the normal chat list.

“Laat Clark uitzoeken waarom de build faalt” addresses Clark. “Clark heeft een pull request gemaakt, open die” asks Dudan to open it. Live also recognizes the spoken spelling “Klark.” An instruction to type that name stays on the desktop.

Live can route a clear first request or a recognizable follow-up directly after transcription. It uses the decision model for less clear requests, including whether a second assignment belongs in a new chat.

Dudan Live sends Clark the assignment text. While you share your screen it can include the active window title, application and a short description of recent changes, captured before Dudan switches windows. Live leaves out screenshots, other Live turns and the local desktop task. Clark gets no control over your PC.

To look something up in your own browser, turn on screen control and ask Dudan to open the site and find it. Dudan uses the same on-screen controls you use. Say “Clark, investigate this and report back” to give Clark the work in a separate chat while you keep using the PC.

## Delivery

- **Queued** means the request is still on this PC. If you add a detail while Dudan creates the chat, it waits for the first receipt. Dudan sends the follow-up into the running job when Booper supports it. Otherwise it waits for that reply. Other chats can keep working. Closing Windows before admission can lose queued speech.
- **Accepted** means Booper returned a run ID. **Follow-up sent** means Booper accepted the extra instruction. The server can finish after you leave. If the reply stream breaks, Dudan checks the run by ID.
- **Uncertain** means Dudan could not confirm whether Booper received the assignment. Check the chat before asking again. Live reads the transcript and blocks further automatic delivery to that thread. It never submits a replacement request.

The Windows process keeps the assignment IDs and short titles for routing. Changing accounts or restarting clears that list. The Booper chats remain on the server.

## Desktop-only scope

Only Windows has this desktop conversation and its assignment routing. Android already lists and opens the same Booper chats through the shared chat engine. It needs no new protocol, background sync service or Live assignment screen. Use the same Booper account on both devices.

## Local verification

Run `./gradlew :desktop:test --tests '*LiveHandoffTest*'` on Windows. The Compose journey uses a temporary profile, a loopback mock and a separate phone-mode chat engine. It bypasses the microphone and native helper. It exercises delivery and transcript sync without contacting a real Booper server.
