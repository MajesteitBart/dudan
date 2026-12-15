# Windows Live guard protocol 1

Ship the Windows client and helper together. The client rejects older helpers.

```kotlin
helper.setActing(true, gen)
try {
    val frame = helper.guardedSnapshot(gen, monitor = monitor)
    // Resolve the target from this image and check instruction and approval.
    helper.guardedInput(frame, gen) {
        helper.click(x, y, speed = speed, gen = gen)
    }
} finally {
    withContext(NonCancellable) { helper.setActing(false, gen) }
}
```

Pass the original frame object once per command. Use a fresh positive generation after disarm, cancellation or takeover. Call `cancel(gen)` immediately on correction. For local shortcuts only, a null frame requests a fresh local capture. Recheck approval against the exact payload, foregroundHwnd, monitor geometry and hash after rearming. Never retry uncertain input automatically.

Read-only `snapshot` and stream frames grant no input. The image contains the foreground client area on black in monitor coordinates. Keep the local handle and hash out of prompts. Unknown or protected content, inaccessible UI Automation, missing English and Dutch OCR, or an unreadable render can raise `HelperCaptureBlockedException`. Detection is heuristic and can miss unlabelled secrets. Require separate sharing consent.

Poll `isDesktopUnlocked()` during audio sessions. Stop media on false, disconnect or `UserTakeover("capture_blocked", ...)`. Only explicit streaming fills the memory ring. Stopping clears it. Live frames expire after five seconds.
