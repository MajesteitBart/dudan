# Chat over mobile data: steering, push and the edge relay

[Back to dudan](../README.md) | [Documentation](README.md)

This page covers three pieces that together let dudan chat with Clark from a phone without Tailscale: follow-ups and steering while a turn runs, push wakes for finished replies, and an HTTPS relay on a public edge. The first works against Booper today. The other two are ready on the phone and in this repo but need a server side and setup that have not happened yet.

## Follow-ups while a turn runs

While the agent works on a turn, the composer's send button becomes **Queue** and anything typed waits in a strip above the composer, numbered in the order it goes out. Each row has two actions:

- **Send now** steers the message into the running turn with `POST /v1/runs/{id}/steer`. The row says "Sending…" until the server answers and "Sent to current turn" once it accepted. A refused steer (`409 run_not_accepting_steer`, the run just ended) or a failed request puts the row back in line with its text intact.
- **×** removes a row that hasn't gone anywhere. A steer already sent can't be taken back, so those rows have no cancel.

When the turn completes, everything still waiting goes out as the next turn, one message per line. When the turn was stopped or failed, the strip stays as "Not sent yet" with a **Send** button, so stopping the agent never fires the queue by surprise. Photos and files can't be steered: queuing them shows a notice and keeps the draft.

Races the client settles (`FollowUpQueue` in `:core`, covered by `FollowUpQueueTest`):

- Steering always targets the run this chat's turn is in (`Conversation.activeRunId`), and only once the server named it.
- Each steer uses its queue item id as `Idempotency-Key`, so a retry joins the steer already admitted.
- A steer the run accepted but its model never read comes back in the ended run's `pending_steer` and returns to the queue in its original order. Two identical follow-ups stay two.
- The next turn's batch derives one `Idempotency-Key` from its item ids, so a reconnect or retry admits the same run instead of a second one.
- Queues live per chat, and switching servers clears them with the rest of the engine's state, so they never cross chats or servers. A steer or settle still in flight after a switch finds its chat gone and does nothing. Changing only the API key on the same server doesn't reset the engine; that predates this change.

### Missing server contract: run discovery

Booper keeps a session's latest run (`lastRunId` in `src/channels/dudan/sessions.ts`) but doesn't return it. After the app process dies mid-turn, the phone can't find the run to steer or settle. Needed on `GET /api/sessions/{id}`:

```json
{ "active_run_id": "run_… or null", "last_run_id": "run_… or null" }
```

`active_run_id` is set while a run of this session is `queued`, `selecting` or `running`. Until it exists, a queue survives only as long as the app process.

## Push wakes for finished replies

A push carries no chat content, no session id and no names: only an opaque wake id. The phone looks the wake up on its own server with its own key and builds the notification from that answer, so the push provider learns that something happened and nothing else. Heartbeats stay on WhatsApp; the phone ignores heartbeat wakes.

What runs on the phone (`PushWake.kt` in `:core`, `PushWakes.kt` in `:app`, covered by `PushWakeTest`):

- `PushWake.parse` accepts exactly `{"v":"1","w":"<16-128 chars of [A-Za-z0-9_-]>"}` and drops any other field a provider or a forged push adds.
- `WakeDeduper` notifies each wake once, also across restarts and duplicate deliveries.
- `PushRegistrar` keeps one registration per server and account: it registers on the first token, replaces the device row when the token refreshes, unregisters when notifications are turned off or the token goes away, removes the old registration first on a server or key switch, and stops asking a server that answered 404.
- `PushWakes.handle` fetches the wake, skips it when that chat is on screen, and posts the reply notification on the existing Replies channel. Tapping it opens that chat. Without the notification permission nothing is posted.
- Builds without a provider use `PushTransport.None` and behave as before.

### Missing pieces

1. **A provider.** The build has no Firebase dependency or `google-services.json`. Adding FCM means a Firebase project, the `firebase-messaging` dependency, a `FirebaseMessagingService` that passes `message.data` to `PushWakes.handle` and new tokens to `PushRegistrar.sync`, and the Firebase app id, project id and API key as build config with no secrets in git. Those need Bart's approval.
2. **The server side in Booper:**

```
POST   /v1/push/devices        {"token","platform":"android","instance"} -> {"device_id"}
DELETE /v1/push/devices/{id}   -> 204, idempotent
GET    /v1/push/wakes/{wake}   -> {"kind":"reply","session_id","run_id"}; 404 when expired or unknown
```

Booper then creates a wake when a dudan run completes, stores it for about 24 hours and sends `{"v":"1","w":"<wake>"}` through FCM HTTP v1 with a service account that lives on ClarkBox only. All three routes sit behind the dudan bearer token.

## HTTPS relay on the edge

`tools/edge-relay/Caddyfile` is a prepared config for a public HTTPS edge such as the existing UpCloud server. Caddy takes the certificate, refuses browser requests and passes only the chat API on to Booper's dudan channel over the tailnet. ClarkBox keeps no public port. Booper still checks its bearer token on every request.

What passes: health, capabilities, models, skills, runs and their events, steer, stop, resume and approval, sessions with messages, chat streams, feedback, evidence and attachments, uploads, and the future push routes. Everything else answers 404, including desktops, scheduled tasks and any owner or admin route. The phone's MCP server isn't on ClarkBox and isn't reachable through it. Request bodies are capped at 1 MB except uploads. The log keeps paths and a masked IP, never query strings, headers or bodies. `python -I tools/edge-relay/test_allowlist.py` checks the allowlist against 45 paths.

To use it, Bart would point a DNS name at the edge, set `DUDAN_RELAY_HOST` and `DUDAN_UPSTREAM` in the edge's environment, run Caddy there and enter `https://<name>` as the server in dudan. None of that has been done. The existing direct Tailscale address keeps working unchanged.

Before it goes live, two hardening steps are worth deciding on: a second credential at the edge (mutual TLS with a client certificate on the phone is the strongest), and rate limiting, which stock Caddy doesn't include.
