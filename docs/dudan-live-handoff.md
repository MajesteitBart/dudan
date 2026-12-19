# Clark assignments in Dudan Live

Say “Hey Clark, can you investigate that deployment failure? Meanwhile, open the second pull request.” Dudan opens the pull request while it sends the investigation to a new Booper chat. You can pause after “Hey Clark” or switch languages mid-request.

## Keep working in the same chat

“Clark, check whether yesterday’s migration had anything to do with it” goes to the investigation, even after you switch apps. A different job gets its own chat. The decision model uses the titles, status and short summaries of your eight most recent assignments. If two jobs fit, Dudan asks which one you mean. Repeat the request with the job’s name.

“Laat Clark uitzoeken waarom de build faalt” gives Clark a job. “Clark heeft een pull request gemaakt, open die” asks Dudan to open it. “Typ Clark in de titel” types the name.

“Clark, leave the fix for now, but keep looking into the deployment” asks Clark to pause the fix and its review. Only the fix chat gets that instruction. **Pause requested** means Booper received it. Check Clark’s reply to see what stopped. If the run can’t take instructions, Dudan requests a stop for that run and tells you. Check the chat for any work already running separately. Approvals and failures can still appear after you ask to pause.

To look something up in your own browser, turn on screen control and ask Dudan to open the site and find it. Dudan uses the same on-screen controls you use. Say “Clark, investigate this and report back” to give Clark the work in a separate chat while you keep using the PC.

## What Clark sees

Dudan sends Clark just the assignment. If you refer to something visible while sharing your screen, Dudan can attach a screenshot of the focused window and its title and app. It uses the view from when you spoke, before switching windows. Dudan masks other windows and notifications before encoding the picture. It skips the attachment if the captured area extends beyond the focused window or its privacy checks fail. If the item is in another window or on another monitor, bring it into focus and repeat the request.

Dudan sends the picture through your configured file upload service. If that moment was private, missing or couldn’t be shared, Dudan asks you to repeat the request and describe what you saw. It leaves out the desktop instruction, other Live turns and drafts in other windows. Clark has no control over your PC.

## Receipts and results

- **Queued** means the request is waiting on this PC. Closing Windows now can lose it. A follow-up waits for the first receipt. If Booper can take instructions during a run, Dudan sends it straight away. Otherwise it waits for the reply.
- **Accepted** means Booper returned a run ID. **Follow-up sent** means Booper accepted the extra instruction. The work can finish after you close Windows. If the connection drops, Dudan checks the run by ID.
- **Uncertain** means Dudan can’t tell whether Booper received the request. Check that chat before asking again. Dudan blocks further automatic delivery to the thread.

If a new request didn’t reach Clark, repeat the full assignment. If you ask a follow-up first, Dudan can ask for the original details. It keeps only the short title of the last unsent assignment for this purpose.

The Live bar shows a short reply or question. Choose **Open chat** to read the rest. To keep your document in front, say “Clark, what did you find out about the deployment?” Dudan shows the latest answer it has for that investigation.

Restarting Dudan or switching accounts clears the list used for voice routing. Open the chat on Windows or Android with the same Booper account to see later results.

## Local verification

Start [mock-hermes](development.md#developing-without-a-live-agent) with `MOCK_HOST=127.0.0.1`, `MOCK_CLARK_JOBS=1` and `MOCK_BACKGROUND_MS=1200`. Use two free loopback ports for chat and uploads. For example, with ports 18657 and 18658, run

```powershell
.\gradlew.bat :desktop:test --tests '*LiveHandoffTest*' --tests '*LiveClarkRoutingTest*' "-Pdudan.mock=http://127.0.0.1:18657" "-Pdudan.uploadMock=http://127.0.0.1:18658" --max-workers=3 "-Dorg.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8"
```

The tests use scripted decisions, synthetic screen images and a fresh phone-mode chat engine. They exercise delivery and transcript sync without a microphone, native desktop input or a real Booper account.
