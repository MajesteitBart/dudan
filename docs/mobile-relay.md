# Android chat over mobile data

[Back to dudan](../README.md) | [Direct connections](setup.md)

Use the [chat relay](../tools/edge-relay/server.mjs) to reach one private Booper profile over HTTPS. The phone needs no VPN. The private host opens an outbound SSH tunnel to a public edge running [Caddy](../tools/edge-relay/Caddyfile). Only the private host holds the Booper API key.

The relay allows text runs, events, steering, stop, approvals, session creation, history, reply attachments and model discovery. It excludes desktop control, phone control, job management, session deletion, uploads and image sends. Each enrolled phone can read the profile's chats and run its agent. Choose a Booper profile whose tool permissions suit every enrolled phone.

## Sending a follow-up

**Queue** saves text for the next turn. Tap a row to read it in full or use the cross to remove it. While the agent works, **Add now** sends the selected row to the active run. A pending approval applies to the command on screen. Decide that request before steering again.

The [chat engine](../core/src/main/kotlin/nl/bartvandermeeren/dudan/chat/ChatEngine.kt) sends waiting rows together, in order, after a completed turn. Stop or failure leaves them for manual sending. Reopen the conversation to recover an interrupted run. **Retry** reuses the saved request and key. To abandon a failed send, open its row and choose **Stop retrying**. The first request may already have reached the server.

Android encrypts the [queue](../app/src/main/java/nl/bartvandermeeren/dudan/data/AndroidFollowUpStore.kt) and text drafts for existing chats separately for each server and key. Drafts save after a short typing pause. Reopen the chat to restore one. The relay remembers runs it admitted. Discovering runs started on other connections would require the server to include `active_run_id` on the session's messages page.

## 1. Check the software locally

The local checks use synthetic data. The live tunnel, public certificate and Firebase delivery steps are a draft for the operator. Run the following in the checkout with Node 24.2 or later, Caddy 2.11.9, JDK 17 and Android SDK 36. Set `DUDAN_RELAY_HOST` to the intended DNS name for validation.

```sh
node --version
caddy version
java -version
node --test tools/edge-relay/server.test.mjs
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
| `DUDAN_FCM_FILE` | For push | Absolute path to the Firebase service account JSON |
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

Caddy terminates TLS and can see chat content. It replaces the peer header with the socket address. The private relay allows 240 requests per IP, 180 per device and 30 POSTs per device in each one-minute window. A limit returns HTTP 429.

## 4. Enroll one phone

1. Set `DUDAN_ORIGIN` to the exact public HTTPS origin without a trailing slash. Set `DUDAN_PAIR_FILE` to a new owner-only file path outside the checkout. Run this on the private host with the registry and API key from step 2.

```sh
node tools/edge-relay/devices.mjs "$DUDAN_ORIGIN" "$DUDAN_PAIR_FILE"
```

2. Restart the relay to load the new registry. Transfer the file contents privately to that phone. Treat the entire string as a credential.
3. In Android connection settings, select **Booper**. Enter the origin as **Server URL** and paste the string as **API key**. Tap **Connect** and remove the temporary copy after enrollment.

The [enrollment tool](../tools/edge-relay/devices.mjs) creates a unique random device secret and a proof derived from the upstream key and device ID. [Android](../core/src/main/kotlin/nl/bartvandermeeren/dudan/data/HermesApi.kt) checks the paired origin and refuses redirects. The relay verifies both values before forwarding a request. A copied enrollment string grants the same access until revoked.

To revoke access, remove the phone's ID from the registry and restart the relay. Rotating the upstream key requires enrolling every phone again. To roll back the route, disable the Caddy site, stop the tunnel and relay, and restore the phone's direct connection.

## 5. Enable optional Android push

1. Register the installed application ID in the [Firebase Android setup](https://firebase.google.com/docs/cloud-messaging/android/get-started). Debug uses `nl.bartvandermeeren.aight.debug`. Release uses `nl.bartvandermeeren.aight`.
2. In an external Android resources directory, create `values/firebase.xml` with a `resources` root. Add string resources `google_app_id`, `google_api_key`, `project_id` and `gcm_defaultSenderId`. Use the Android app ID, client API key, project ID and numeric project number from that app.
3. Build the matching variant. For a debug check, set `DUDAN_PUSH_RES` to the absolute resources directory and run the following.

```sh
./gradlew :app:assembleDebug "-PdudanPushRes=$DUDAN_PUSH_RES"
```

4. Enable [FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api) and grant the private sender permission to send messages in this project. The [sender](../tools/edge-relay/fcm.mjs) reads `project_id`, `client_email` and `private_key` from the service account file. Keep that file off the phone and edge.
5. Restart the relay with push enabled. Reopen the app and allow notifications. To disable push, turn off notifications and reopen the app to unregister.

The [wake store](../tools/edge-relay/wakes.mjs) checks tracked runs and the configured heartbeat chat every 15 seconds after each scan. The first successful scan marks existing results as seen. Later scans inspect the latest 40 rows. A longer outage can miss older results. Only a passive `scheduled_result` already written to that chat triggers a heartbeat wake. A WhatsApp-only heartbeat needs a corresponding passive chat result from the server. The relay leaves WhatsApp delivery alone.

Firebase receives a device token and an opaque wake ID with a version number. [Android](../app/src/main/java/nl/bartvandermeeren/dudan/data/PushWakes.kt) fetches the referenced run or scheduled result with its paired credentials. Wakes expire after 24 hours.

## 6. Verify the installation

Run the following without credentials. Expect HTTP 401. Stop the rollout if the edge returns chat data.

```sh
curl -sS -o /dev/null -w '%{http_code}\n' "$DUDAN_ORIGIN/v1/capabilities"
```

On an enrolled test phone using cellular data, send a harmless text and queue another while the first runs. Confirm the second arrives once. With notifications enabled, leave the app during a test turn and check that tapping the notification opens that chat. Check a new passive result in the configured heartbeat chat the same way.
