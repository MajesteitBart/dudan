# Android chat over mobile data

[Back to dudan](../README.md) | [Direct connections](setup.md)

Use the [chat relay](../tools/edge-relay/server.mjs) to reach one private Booper profile over HTTPS. The phone needs no VPN. The private host opens an outbound SSH tunnel to a public edge running [Caddy](../tools/edge-relay/Caddyfile). Only the private host holds the Booper API key.

Each enrolled phone can read the profile's chats and run its agent. Choose a Booper profile whose tool permissions suit every enrolled phone. File uploads, inline photos and Agent Screen each require a separate device allowlist. Renaming chats has an allowlist too. The relay blocks phone control, job management, pinning and session deletion.

Android sends photos to the session's `chat/stream` endpoint as inline images and reads the answer over SSE. A turn accepts up to eight images totaling 5 MiB before base64 encoding. Allow 8 MiB for that POST at the edge. Files use the separate chunked upload service.

Agent Screen requires a Booper desktop with PNG polling enabled. Reopen the chat after enabling it. Take control pauses the agent. Closing the viewer releases control and leaves the agent paused until explicit handback. The relay scopes viewer IDs to the enrollment. Booper checks the conversation, grant, lease, epoch and input sequence. The phone cannot create or stop a desktop through these routes.

## Sending a follow-up

While a reply is running, Send steers plain text and uploaded documents or videos into the active run. On connections that advertise [message references](development.md#reply-to-a-message), a reply to a specific message waits for the active run to finish and gets its own turn. Long-pressing Send (or right-clicking on Windows) offers **Steer now** or **Queue** to hold the message for after the reply instead. Messages with inline photos, and anything sent while earlier items are already waiting in line, queue automatically so they stay in order. A message with only a photo or file is fine. Files upload as soon as you pick them, and the message sends or gets in line once they are all in. Until then the draft stays in the composer. Tap a queued row to see it in full, use **Steer now** to send a waiting text or uploaded-file row into the active run, or use the cross to remove it, which also deletes its files from the upload service. A pending approval applies to the command on screen. Decide that request before steering again.

The [chat engine](../core/src/main/kotlin/nl/bartvandermeeren/dudan/chat/ChatEngine.kt) sends waiting rows in order after a completed turn. Consecutive plain text rows go together. A row with a message reference, photo or file gets a turn of its own. Stop or failure leaves them for manual sending. Reopen the conversation to recover an interrupted run. **Retry** reuses the saved request and key. To abandon a failed send, open its row and choose **Stop retrying**. The first request may already have reached the server.

Booper recognizes the key of a repeated request and returns the turn it already has, for photos too. Stock Hermes ignores the key on photo turns. When a photo's delivery is unconfirmed there, look for it in the chat before you tap **Retry**. If a saved photo can't be read back, its message waits with a warning and never goes out without the photo.

Android encrypts the [queue](../app/src/main/java/nl/bartvandermeeren/dudan/data/AndroidFollowUpStore.kt) and text drafts for existing chats separately for each server and key. Queued photos are encrypted in files of their own, outside backups, and deleted once the server has the message. Photos and files in a draft you haven't queued are lost when the app closes. Drafts save after a short typing pause. Reopen the chat to restore one. The relay remembers runs it admitted. Discovering runs started on other connections would require the server to include `active_run_id` on the session's messages page.

## 1. Check the software locally

The local checks use synthetic data. Choose one notification transport in step 5. Run the following in the checkout with Node 24.2 or later, Caddy 2.11.9, JDK 17 and Android SDK 36. Set `DUDAN_RELAY_HOST` to the intended DNS name for validation.

```sh
node --version
caddy version
java -version
node --test tools/edge-relay/server.test.mjs tools/edge-relay/placements.test.mjs
caddy validate --config tools/edge-relay/Caddyfile --adapter caddyfile
./gradlew testDebugUnitTest :app:assembleDebug
```

The [relay tests](../tools/edge-relay/server.test.mjs) use a loopback API and local delivery doubles. They check rejected credentials, blocked routes, rate limits, SSE, token changes, wake ownership and delivery. The Android build above omits Firebase.

## 2. Configure the private host

These operator steps grant access to chats. Use a private directory outside the checkout with owner-only permissions. Keep a separate directory and relay process for each Booper profile.

1. Set the following environment variables for the relay process. Supply secrets through the host's secret manager.
2. Initialize the device file with the JSON object `{}` only on the first install. Preserve existing entries on upgrades.
3. Start the relay under a service supervisor with `node tools/edge-relay/server.mjs`. Its listener binds to `127.0.0.1:18700`.

| Variable | Required | Usage |
| --- | --- | --- |
| `DUDAN_API_PORT` | Yes | Port of the local Booper dudan channel on IPv4 loopback |
| `DUDAN_API_KEY` | Yes | Bearer for that channel, never an owner or admin key |
| `DUDAN_DEVICE_FILE` | Yes | Absolute path to the device ID and secret hash registry |
| `DUDAN_RELAY_DB` | Yes | Private SQLite file for device tokens, run IDs and pending wakes |
| `DUDAN_SKILL_DEVICES` | Optional | Comma-separated device IDs allowed to read the name and Markdown instructions of individual catalog skills. Leave unset for descriptions only. The instructions themselves can contain private text. |
| `DUDAN_TITLE_DEVICES` | Optional | Device IDs, separated by commas, that may see local titles on untitled Dudan chats. Empty by default. See [Chat titles](#chat-titles). |
| `DUDAN_RENAME_DEVICES` | Optional | Comma-separated device IDs that may rename chats. Empty by default. See [Chat titles](#chat-titles). |
| `DUDAN_TITLE_HOME` | Optional | Private Linux directory with Qwen3 1.7B Q8_0 as `model.gguf` and llama.cpp b8070 under `bin/`. Requires Python 3 and memfd. |
| `DUDAN_TITLE_DB` | Optional | Private SQLite file for generated labels and hashed keys. The relay reads the start of a chat in memory and leaves original messages and manual titles alone. |
| `DUDAN_PROJECT_FILE` | Optional | Private JSON file with your projects. Requires the three title settings above. See [File chats under projects](#file-chats-under-projects). |
| `DUDAN_TASK_DEVICES` | Optional | Comma-separated device IDs allowed to read scheduled task summaries. Leave unset to show only existing result chats. |
| `DUDAN_UPLOAD_DEVICES` | Optional | Comma-separated device IDs from the registry that may upload files. Leave unset to disable uploads. |
| `DUDAN_LIVE_DEVICE` | Optional | One enrolled device ID allowed to place billable Live calls on this profile. Off by default. |
| `DUDAN_IMAGE_DEVICES` | Optional | Comma-separated device IDs allowed to send inline images. |
| `DUDAN_SECRETS_DEVICES` | Optional | Comma-separated enrollment IDs allowed to [attach secrets](#secret-attachments). Empty by default. |
| `DUDAN_DESKTOP_DEVICES` | Optional | Comma-separated device IDs allowed to view and take control of Agent Screen. |
| `DUDAN_PRIVATE_WAKE` | For self-hosted delivery | Set to `1` for direct delivery over the paired HTTPS connection |
| `DUDAN_FCM_FILE` | For Firebase only | Absolute path to the Firebase service account JSON |
| `DUDAN_HEARTBEAT_SESSION` | For heartbeat wakes | Session ID of the chat receiving passive scheduled results |

## 3. Connect the HTTPS edge

1. On the edge, reserve loopback port 18701 for the tunnel. Keep SSH gateway ports disabled and restrict a dedicated SSH user to remote forwarding on that port. Use a dedicated key and verify the host key independently.
2. On the private host, set `DUDAN_SSH_TARGET` to the enrolled SSH destination. Supervise the following outbound connection with restart on failure.

```sh
ssh -NT -o BatchMode=yes -o StrictHostKeyChecking=yes -o ExitOnForwardFailure=yes \
  -o ServerAliveInterval=30 -o ServerAliveCountMax=3 \
  -R 127.0.0.1:18701:127.0.0.1:18700 "$DUDAN_SSH_TARGET"
```

3. Point the public DNS name at the edge and set `DUDAN_RELAY_HOST` to that name in Caddy's environment. Keep Caddy and the tunnel listener in the same network namespace.
4. Validate the [Caddyfile](../tools/edge-relay/Caddyfile) before enabling the site. On an existing proxy, integrate the site block and merge the global options with the host's configuration. Keep request headers, paths and bodies out of logs.

Caddy terminates TLS and can see chat content. It replaces the peer header with the socket address. The private relay allows 240 requests per IP each minute. Within that limit each device can make 180 ordinary requests including up to 30 POSTs. Desktop polling and control share a separate allowance of 230 requests per device per minute. A limit returns HTTP 429.

## 4. Enroll one phone

1. Set `DUDAN_ORIGIN` to the exact public HTTPS origin without a trailing slash. Set `DUDAN_PAIR_FILE` to a new owner-only file path outside the checkout. Run this on the private host with the registry and API key from step 2.

```sh
node tools/edge-relay/devices.mjs "$DUDAN_ORIGIN" "$DUDAN_PAIR_FILE"
```

2. Restart the relay to load the new registry. Transfer the file contents privately to that phone. Treat the entire string as a credential.
3. In Android connection settings, select **Booper**. Enter the origin as **Server URL** and paste the string as **API key**. Tap **Connect** and remove the temporary copy after enrollment.

The [enrollment tool](../tools/edge-relay/devices.mjs) creates a unique random device secret and a proof derived from the upstream key and device ID. [Android](../core/src/main/kotlin/nl/bartvandermeeren/dudan/data/HermesApi.kt) checks the paired origin and refuses redirects. The relay verifies both values before forwarding a request. A copied enrollment string grants the same access until revoked.

To revoke access, remove the phone's ID from the registry and restart the relay. Rotating the upstream key requires enrolling every phone again. To roll back the route, disable the Caddy site, stop the tunnel and relay, and restore the phone's direct connection.

### Secret attachments

Set `channels.dudan.secretAttachments` to `true` on a private Booper profile with an owner sender, owner memory and a permitted local shell. Add each approved enrollment ID to `DUDAN_SECRETS_DEVICES` and restart the relay. Custom launchers pass an array of IDs as `secretDevices` to `relay`. The setting contains device IDs only. File upload, photo and Live permissions remain separate.

The HTTPS edge terminates TLS, so it can read the values in transit. Use this feature only with a trusted edge and private host. Keep request bodies and headers out of logs, traces and diagnostic captures on both hosts. Put each value in **Add Secret**. The question, quote and attachment names can appear in the chat.

The relay advertises `features.secret_attachments.version` as `1` only to approved devices when Booper advertises the same version. It checks upstream support again on every `POST /v1/secret-runs`. Each request needs an `Idempotency-Key` and one to four attachments with distinct names. A name starts with an uppercase ASCII letter and contains up to 48 uppercase letters, digits or underscores. Values must be nonblank, single-line text of at most 4,096 UTF-8 bytes each. Leading and trailing spaces are preserved.

To check the setup, reconnect an approved device and an unapproved device. Only the approved one should offer **Add Secret**. Test with a disposable synthetic value. The relay returns the run ID, session ID, status and replay flag on acceptance. It stores just the two IDs for reply tracking. Remove the enrollment ID and restart the relay to disable future secret sends.

### Live calls

Enable Live on the upstream Booper first. Set `DUDAN_LIVE_DEVICE` to the approved enrollment ID and restart the relay. Custom launchers pass this value as `liveDevice` to `relay`. The app uses its existing paired HTTPS connection. Only this device sees Live in capabilities and can start, control or end a call. Camera, screen sharing and confirmed still images also require `DUDAN_IMAGE_DEVICES`. Each still must fit within the edge's 2 MiB JSON limit after encoding. The relay forwards the built-in voice list and optional voice choice for each new call. The upstream server validates the chosen voice. Audio and video travel over WebRTC.

To check availability without starting a call, tap the phone in a new chat on a connection that has never accepted Live and cancel at the [first-call prompt](live-calls.md). End any active call before removing the setting and restarting the relay.

### Chat titles

The local title model names each chat nobody named, in the language of the conversation. It reads at most two questions from the first 20 messages, each with the start of its answer. Greetings don't count, so a chat that opens with “Hey Clark”, or with “Great!” as a reply, gets its title after you say what it is about. That title stays, also when the talk moves on, and every device in `DUDAN_TITLE_DEVICES` sees the same one. Titles from before this rule are replaced one by one as their chats are listed, and stay up until then. A name you gave a chat always wins, however short.

To rename chats from a paired device, add its ID to `DUDAN_RENAME_DEVICES` and restart the relay. It accepts `PATCH /api/sessions/{id}` with a `title` of up to 200 characters and nothing else, for chats in this profile that aren't deleted. A name on a scheduled task's chat doesn't change the task. Without the setting, the app says that the chat couldn't be renamed and keeps the old name.

### File chats under projects

The local title model can also file each chat under one of your projects. The apps show the projects as headings when **Group chats** is on in the chat list’s menu. Nothing leaves the private host and it uses no agent tokens. List each project with a few words on what belongs there, up to 20 projects and 3,000 characters in all:

```json
{
  "Website": "Public site: homepage, pricing, help articles, campaigns.",
  "Home": "Family, house, school holidays, groceries and trips."
}
```

Set `DUDAN_PROJECT_FILE` to its absolute path, add each phone and PC to `DUDAN_TITLE_DEVICES`, and restart the relay. An invalid file stops the relay from starting. The model reads a chat's name and the first few things you said in it, and can only answer with a name from the list or none. The relay fetches those messages from the local Booper channel and stores only the project name. The descriptions matter: name the topics, people and products you write about. A chat that fits nothing stays under **Other chats** and gets another look when it grows. Scheduled tasks are never filed.

Older chats are filed in the background, a few seconds each, after the titles of new ones. Refresh the list to see progress. A chat you rename is filed again. Changing the list files every chat again. If the upstream server sends its own `project` on a session, the relay keeps it.

### Sync the inbox with Windows

[Configure shared chat status](placement-sync.md) to sync settled, snoozed and reopened chats between paired devices. Each device needs its own enrollment.

### Show scheduled tasks on one phone

Add the approved device ID to `DUDAN_TASK_DEVICES` and restart the relay. The paired Android app reads `GET /v1/task-summaries`. The relay asks Booper for the list and returns only names, IDs, schedule, status, times and result chat IDs. It omits prompts, delivery destinations and edit notes. Job management stays off. Remove the ID and restart the relay to return to result chats only.

### Enable uploads for one phone

Add the approved device ID to `DUDAN_UPLOAD_DEVICES`, then restart the relay and its tunnel. In **Settings** under **Replies and files**, tap **Check the upload service**. Paired phones always use their HTTPS chat origin. Direct connections keep their separate upload setting.

Selecting a document starts its upload. The [relay](../tools/edge-relay/uploads.mjs) accepts files up to 250 MiB in chunks of at most 2 MiB. The upstream service can lower those limits. The relay binds each upload handle to its creating phone. Only that phone can resume the transfer or cancel it. A completed file can remain in the upstream artifact store after cancellation. Removing the device ID from the upload list and restarting the relay disables its uploads while retaining chat.

## 5. Choose how Android receives notifications

### Self-hosted delivery

Set `DUDAN_PRIVATE_WAKE=1`, leave `DUDAN_FCM_FILE` unset and restart the relay and its tunnel. Allow HTTPS requests to stay open for at least 60 seconds. Install a standard Android build without Firebase resources. Connect the phone as in step 4 and allow notifications. In **Settings** under **Replies and files**, use **Live notifications** to turn the listener off or on.

The [listener](../app/src/main/java/nl/bartvandermeeren/dudan/data/PrivateNotifications.kt) keeps a silent Android notification visible. Each authenticated request to `GET /v1/push/next` waits up to 45 seconds. The relay returns an opaque ID or HTTP 204. The phone fetches the matching result and acknowledges the ID with `DELETE /v1/push/wakes/{id}`. An interrupted connection can receive the same ID again. Android filters repeat alerts. The relay keeps pending IDs for 24 hours.

This option uses some battery. Android power saving can delay delivery. After a reboot or force stop, reopen the app. A new enrollment starts receiving alerts when the phone first listens.

### Firebase delivery

1. Register the installed application ID in the [Firebase Android setup](https://firebase.google.com/docs/cloud-messaging/android/get-started). Debug uses `nl.bartvandermeeren.aight.debug`. Release uses `nl.bartvandermeeren.aight`.
2. In an external Android resources directory, create `values/firebase.xml` with a `resources` root. Add string resources `google_app_id`, `google_api_key`, `project_id` and `gcm_defaultSenderId`. Use the Android app ID, client API key, project ID and numeric project number from that app.
3. Build the matching variant. For a debug check, set `DUDAN_PUSH_RES` to the absolute resources directory and run the following.

```sh
./gradlew :app:assembleDebug "-PdudanPushRes=$DUDAN_PUSH_RES"
```

4. Enable [FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api) and grant the private sender permission to send messages in this project. The [sender](../tools/edge-relay/fcm.mjs) reads `project_id`, `client_email` and `private_key` from the service account file. Keep that file off the phone and edge.
5. Restart the relay with push enabled. Reopen the app and allow notifications. To disable push, turn off notifications and reopen the app to unregister.

### Reply and heartbeat sources

The [wake store](../tools/edge-relay/wakes.mjs) checks tracked runs and the configured heartbeat chat every 15 seconds after each scan. The first successful scan marks existing results as seen. Later scans inspect the latest 40 rows. A longer outage can miss older results. Only a passive `scheduled_result` already written to that chat triggers a heartbeat wake. A WhatsApp-only heartbeat needs a corresponding passive chat result from the server. The relay leaves WhatsApp delivery alone.

Firebase receives a device token and an opaque wake ID with a version number. [Android](../app/src/main/java/nl/bartvandermeeren/dudan/data/PushWakes.kt) fetches the referenced run or scheduled result with its paired credentials. Wakes expire after 24 hours.

## 6. Verify the installation

Run the following without credentials. Expect HTTP 401. Stop the rollout if the edge returns chat data.

```sh
curl -sS -o /dev/null -w '%{http_code}\n' "$DUDAN_ORIGIN/v1/capabilities"
```

On an enrolled test phone using cellular data, send a harmless text and queue another while the first runs. Confirm the second arrives once. With notifications enabled, leave the app during a test turn and check that tapping the notification opens that chat. Check a new passive result in the configured heartbeat chat the same way.

### Verify replies through the relay

After updating Booper, check the relay separately. An older relay can show a pinned main chat while hiding replies. On a paired connection, Dudan needs `features.message_references.version` set to `1` in the response from `GET /v1/capabilities`. This works independently of the main chat setting.

If Android was already connected during the upgrade, force-stop Dudan and reopen it once. The app remembers a successful capability check for the current connection. Tap a completed answer in a saved chat. **Reply in new chat** should appear beside Share, with **Add to Todoist** under **More**. Send a test reply in a new chat and tap its quote to check that the original message opens. This checks both the quoted send and the relay's handling of the `around` query.

### Optional task instructions and skill resources

Both reads default to off. DUDAN_TASK_PROMPT_DEVICES also requires task summary access.
GET /v1/task-prompts/{id} returns just the matching ID and prompt. No job controls are proxied.
DUDAN_SKILL_FILE_DEVICES requires skill body access and an absolute DUDAN_SKILL_ROOT on the relay host.
The catalog document must match the local SKILL.md exactly. Only these phones receive relative resource names.
GET /v1/skill-files/{name}?path=... reads a single text document up to 512 KiB. Scripts are plain text.
Links, hidden entries, nested skills and common credential filenames are excluded. Content checks are
heuristic. Only enable these reads for a trusted, reviewed catalog and task set free of secrets.
