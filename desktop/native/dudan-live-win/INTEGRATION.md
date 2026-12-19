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

The Windows client starts the helper with `--priority-control`. Ordinary requests and frames use stdin and stdout. The `ready` message includes a `control_thread` ID. Post `WM_APP + 0xd4` to that thread with the last revoked generation in `wParam` and the request ID in `lParam`. This channel can only revoke input. Read stderr concurrently for `revoked` acknowledgements, takeover events, control responses and `worker_restart` notices. Without this flag the helper keeps its single JSONL output.

After a worker timeout or disconnect, discard the affected tickets and check the result before issuing a new command. A replacement process restores the configured hotkey and theme. It starts disarmed with no capture stream. The local debug trace records `helper.worker_restart` and `helper.restart`.

Capture uses DXGI Desktop Duplication with GDI `BitBlt` fallback across monitors. Capture is blocked when Windows is locked, on a secure desktop, or when a dedicated password manager is focused. Poll `isDesktopUnlocked()` during audio sessions. Multi-clicks are delivered in a single `SendInput` batch, and partial deliveries release held keys/buttons without replaying input.
