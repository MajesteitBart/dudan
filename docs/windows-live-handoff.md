# Clark assignments in Dudan Live

Say “Hey Clark, investigate that deployment failure. Meanwhile, open the second pull request.” Clark gets the investigation in a new Booper chat. Dudan opens the pull request while Clark works. You can pause briefly after “Hey Clark” or switch languages mid-request.

After switching apps, ask “Clark, hoe staat het met de deployment?” A follow-up goes to the assignment's chat, even if another chat is open. If two jobs could fit, name the job in your question. Say “Typ Clark in de titel” to dictate the name. You can open the chats from the normal chat list.

“Laat Clark uitzoeken waarom de build faalt” addresses Clark. “Clark heeft een pull request gemaakt, open die” asks Dudan to open it. Live also recognizes the spoken spelling “Klark.” An instruction to type that name stays on the desktop.

While screen sharing is off, Live can route clear requests directly after transcription. While sharing, Live waits for the decision model to check whether Clark needs a screenshot. If the service is unavailable, clear standalone requests can still go to Clark as text.

Dudan Live sends the assignment text. While screen sharing is on, a question like “Clark, does this diagram make sense?” can include one screenshot of the visible area of the active window. Dudan captures it before routing the request or switching windows. Anything visible there can appear in the screenshot. The image goes into the Booper chat and can remain there after you stop sharing. If Dudan cannot capture the window for a visual question, it asks you to show it again.

Other assignments can include the active window title, application and brief recent changes while sharing. Dudan leaves out other Live turns, the chat draft and any separate local instruction. Clark gets no control over your PC.

## Delivery

- **Queued** means the request is still on this PC. If you add a detail while Dudan creates the chat, it waits for the first receipt. A screenshot waits for the preceding reply. Turning off sharing cancels queued image requests. Dudan sends text follow-ups into the running job when Booper supports it. Otherwise it waits for that reply. Other chats can keep working. Closing Windows before admission can lose queued speech.
- **Accepted** means Booper returned a run ID. **Follow-up sent** means Booper accepted the extra instruction. The server can finish after you leave. If the reply stream breaks, Dudan checks the run by ID.
- **Uncertain** means Dudan could not confirm whether Booper received the assignment. Check the chat before asking again. Live reads the transcript and blocks further automatic delivery to that thread. It never submits a replacement request.

The Windows process keeps the assignment IDs and short titles for routing. Changing accounts or restarting clears that list. The Booper chats remain on the server.

## Desktop-only scope

Only Windows has this desktop conversation and its assignment routing. Android already lists and opens the same Booper chats through the shared chat engine. It needs no new protocol, background sync service or Live assignment screen. Use the same Booper account on both devices.

## Local verification

Run `./gradlew :desktop:test --tests '*LiveHandoffTest*'` on Windows. The Compose journey uses a temporary profile, a loopback mock and a separate phone-mode chat engine. It bypasses the microphone and native helper. It exercises delivery and transcript sync without contacting a real Booper server.
