# Sync chat status between Android and Windows

A paired [relay](mobile-relay.md) can share settled, snoozed and reopened chats. Read state, saved chats, titles, groups and mute settings stay out of this exchange. Direct connections and older relays keep using local status.

Windows keeps each connection's status under a key derived from the server URL and credential. Older entries keyed only by URL stay on disk. A new credential at the same address can belong to a different account, so Windows leaves those entries unassigned.

## Set up the relay

Use a separate relay and database for each account. [Enroll each device](mobile-relay.md#4-enroll-one-phone) on the same HTTPS origin with its own pairing. Keep the existing Android pairing if you want to import its inbox.

Set these variables on the private host. Use registry IDs, never pairing secrets.

| Variable | Value |
| --- | --- |
| `DUDAN_PLACEMENT_DB` | Absolute path to a private, persistent SQLite file |
| `DUDAN_PLACEMENT_SEED_DEVICE` | ID of the Android device with the initial inbox |
| `DUDAN_PLACEMENT_DEVICES` | Comma-separated list of allowed device IDs, including the seed device |

Protect the directory with owner-only permissions. Back up the registry and database before updating the relay. Allow authenticated GET and POST requests to `/v1/placements` without caching. Restart the relay. Check that unauthenticated and excluded devices cannot read the inbox.

## Start syncing

Open Android and refresh. Only the designated phone can initialize the database. If the phone has never recorded a status, settle a chat to start. An unreadable inbox cannot replace the shared state. Windows waits for initialization and queues local moves in the meantime.

On Windows, connect with the second pairing. Refresh both devices. Settle a chat on one and reopen it on the other. Try snoozing offline, restarting and reconnecting. The apps check for changes on focus, manual refresh and every 30 seconds in the foreground.

The relay stores a revision for each chat ID and either a settled message count, a wake time or a reopen marker. The first edit against a revision wins. A device with a stale edit receives the winning state. New messages wake settled chats, snoozed chats return when due and running chats stay visible.

To pause sync, disable the placement configuration and keep the database. Restore that database before resuming. Initialized devices will not automatically repopulate a lost database.
