# Windows Live handoff

When Live hands off a deeper task to Clark, it sends the summary into the currently open Booper chat if one is active, so the result stays in the same conversation and syncs to Android. If no Booper chat is open when Live runs (for example, when started from Settings), Live automatically starts a new Assistant chat with Clark.

For same-chat handoffs, Windows posts the summary to `POST /v1/runs` with the original `session_id` and an `Idempotency-Key`, saving the request and run ID in the account's encrypted follow-up store for recovery. Switching accounts or chats invalidates the previous chat binding.
