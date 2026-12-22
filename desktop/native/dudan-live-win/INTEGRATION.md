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

## Labels and text

`list_ui_elements` asks the window for every visible control in one request, which takes about 80 to 200 ms for a full web page. An app that can't answer within three quarters of `timeout_ms` gets the slower walk through its containers for the rest of the time, and returns what arrived.

`read_ui_text` is available when the helper reports the `ui_text` capability, which needs a Windows recognition language. It never sends input and nothing leaves the PC.

- Without `rect` it reads the whole window. While nothing is on top of the window, it reads the screen (`from_screen`), because some browsers, such as Zen, can leave the page out of the picture they make of themselves. Otherwise it reads that picture, so windows in front stay out. Use this to find something. `enlarge` (1 to 2) makes small print readable and costs time.
- With `rect` it reads that spot as it is on screen now. Use this as the last check before a click. `covered` means another window, such as an open menu, is in front.

Positions are screen pixels, like the controls. Windows assumes a tilted page when words are scattered over a window, so the helper corrects for `TextAngle`. Leaving that out puts words up to 100 pixels off.
