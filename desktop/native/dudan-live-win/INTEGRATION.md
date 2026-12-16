# Windows Live helper protocol 1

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

Capture uses DXGI Desktop Duplication with GDI `BitBlt` fallback across monitors. Capture is blocked when Windows is locked, on a secure desktop, or when a dedicated password manager is focused. Poll `isDesktopUnlocked()` during audio sessions. Multi-clicks are delivered in a single `SendInput` batch, and partial deliveries release held keys/buttons without replaying input.
