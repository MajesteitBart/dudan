# Windows Live handoff

Open an existing Booper chat before starting Live. A shortcut from a new chat or another screen has no destination. Switching accounts or chats invalidates the binding, even if you return. Finish any pending turn or queued follow-up before handing off.

The controller captures `bindHandoff()` at the start of the task. It keeps that binding through corrections, releases local input and gets approval for the summary before calling `submit(summary)` once. The request contains text only. It leaves the composer, attachments and window focus alone.

Windows posts the summary to `POST /v1/runs` with the original `session_id` and an `Idempotency-Key`. A successful handoff means the server returned a run ID. Windows saves the request body and key in the account's encrypted follow-up store before sending, then replaces them with the run ID on acknowledgement. If the receipt is missing, use the existing retry in that chat. Starting another handoff creates a different key.

Windows can reopen an active run through `GET /v1/runs/{id}` and its event stream. The Fold reads the same account's chat transcript when it reconnects. Delivery depends on server persistence, support for idempotent admission and access to that conversation on the phone. The run ID cannot confirm a phone notification, a separate background job or exactly-once display. Local recovery also depends on the follow-up store writing successfully.
