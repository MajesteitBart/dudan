# Clark assignments in Windows Live

Each new assignment starts its own Booper chat. You can keep typing in the current window or switch apps. A follow-up goes to the assignment's chat, even if another chat is open. If two jobs could fit, choose one before sending. You can open either chat from the normal chat list.

Windows Live sends the assignment text and any specific context approved for that assignment. It leaves out your draft, screenshots, other Live turns and the local desktop task. A handoff gives Clark no control over your PC.

## Delivery

- **Queued** means the request is still on this PC. Follow-ups wait for the preceding reply in the same chat. Other chats can keep working. Closing Windows before admission can lose queued speech.
- **Accepted** means Booper returned a run ID. The server can finish after you leave. If the reply stream breaks, Dudan checks the run by ID.
- **Uncertain** means Dudan could not confirm whether Booper received the assignment. Check the chat before asking again. Live reads the transcript and blocks further automatic delivery to that thread. It never submits a replacement request.

The Windows process keeps the assignment IDs and short titles for routing. Changing accounts or restarting clears that list. The Booper chats remain on the server.

## Desktop-only scope

Only Windows has this desktop conversation and its assignment routing. Android already lists and opens the same Booper chats through the shared chat engine. It needs no new protocol, background sync service or Live assignment screen. Use the same Booper account on both devices.

## Local verification

Run `./gradlew :desktop:test --tests '*LiveHandoffTest*'` on Windows. The Compose journey uses a temporary profile, a loopback mock and a separate phone-mode chat engine. It bypasses the microphone and native helper. It exercises delivery and transcript sync without contacting a real Booper server.
