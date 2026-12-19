# Dudan Live helper protocol 1

Ship the Windows client and helper together. The client rejects older helpers.

```kotlin
helper.setActing(true, gen)
try {
    val frame = helper.guardedSnapshot(gen, monitor = monitor)
    helper.guardedInput(frame, gen) {
        helper.click(x, y, speed = speed, gen = gen)
    }
} finally {
    withContext(NonCancellable) { helper.setActing(false, gen) }
}
```

Pass the planning frame once per command with a fresh generation after disarm, cancellation, or physical takeover. Call `cancel(gen)` immediately on correction.

When reusing a streamed frame, pass its ID as `source_frame` to `authorize_turn`. Keep that same `source_frame` on input and pass the new `lease_id` separately. The helper validates both. A `capture_transient` event or response invalidates earlier frames and tickets. Obtain a fresh guarded snapshot before attempting input. Never replay a command that might have reached Windows.

The `target_region` capability binds a guarded snapshot or the exact `source_frame` to the input ticket. The helper keeps two recent masked overviews and pins the one used by the current ticket. If the requested source has expired, take a fresh guarded snapshot. For a known control pass its `control_type` to `inspect_target` so that a composite can be resolved through its native editor or arrow. Match the returned `runtime_id` against the inventory when available. Send the resulting `target_token` with the input.

Before moving the pointer, the helper compares a masked crop against the pinned overview. The checked band spans the control's height and only the crop's width, up to 72 overview pixels on each side of the hit. A blinking caret beside the control and changes above or below the band are allowed. Before button-down the helper rechecks the live hit, document, dialog, window and target pixels. If a card appears nearby during pointer movement, the helper waits once for 16 ms and checks the same hit again within the original inspection deadline. It never repeats the gesture. Named buttons, links, checkboxes, radio buttons and menu items can repaint on hover. Rows must retain the original child under the pointer.

For both pointer and keyboard input the helper also verifies the nearest enclosing list item, data item, ARIA row or tree item. Its name, UIA element and runtime ID when available must still match the inspection. This catches a reused checkbox when the distinguishing text lies outside the crop. A provider that reuses the same row identity and label can still hide changes outside the crop.

For opaque surfaces without a runtime ID, a custom or untyped pointer hit can survive recreation of its UIA object only with a pinned crop, the same surface bounds and the same ancestor chain. A nonblank hit name must match the inventory label when using the surface fallback. A name that appears or changes during movement invalidates the hit, as does a new child under the pointer or a changed document. Pinned pixels provide no identity on blank regions.

The helper rechecks keyboard focus, runtime ID, UIA element identity and containing window, dialog and document. Only Tab, Shift+Tab, the unmodified arrows, Home, End, Page Up, Page Down, Esc, Ctrl+Plus, Ctrl+Minus and Ctrl+0 can follow focus through reflow without a visual neighborhood check. Both the focused element and its actionable control must have runtime IDs for this exemption. All other keys and text entry require the visual check. If focus was missing at planning time, the client can recover Tab and Shift+Tab on a non-dialog control. Other recoverable navigation keys require an edit or document control. The client also checks the full frame for approvals and irreversible actions.

The existing stale-target error can include `target_reason` and `target_anchor`. The client records their allowlisted enum values as `helper.response.targetReason` and `helper.response.targetAnchor`. For example, `anchor_runtime` with `document` indicates a changed document ID, while `region` indicates a pixel mismatch. The diagnostic fields contain no UIA text, IDs or coordinates.

The Windows client starts the helper with `--priority-control`. Ordinary requests and frames use stdin and stdout. The `ready` message includes a `control_thread` ID. Post `WM_APP + 0xd4` to that thread with the last revoked generation in `wParam` and the request ID in `lParam`. This channel can only revoke input. Read stderr concurrently for `revoked` acknowledgements, takeover events, control responses and `worker_restart` notices. Without this flag the helper keeps its single JSONL output.

Windows thread messages carry no sender identity. Another process running as the same user can post a revocation or `WM_QUIT` and interrupt service. Neither message can grant input or execute a command. Treat this as a local denial-of-service risk.

A target inspection that misses its 200 ms deadline returns stale evidence. Take another observation. The helper revokes the instruction if that inspector remains stuck for another two seconds. A focus or arrangement has 1.5 seconds. If focus times out while the input queues are attached, replace the helper immediately. A launch has ten seconds. After `launch_uncertain`, inspect the screen and never repeat the launch automatically.

After revocation, discard the affected tickets. A replacement process restores the configured hotkey and theme. It starts disarmed with no capture stream. The local debug trace records `helper.worker_restart` with a `revoked` flag, `helper.restart` for process recovery and `helper.abandoned` when the old process survived forced shutdown.

Capture uses DXGI Desktop Duplication with GDI `BitBlt` fallback across monitors. Capture is blocked when Windows is locked, on a secure desktop, or when a dedicated password manager is focused. Poll `isDesktopUnlocked()` during audio sessions. Multi-clicks are delivered in a single `SendInput` batch, and partial deliveries release held keys/buttons without replaying input.
