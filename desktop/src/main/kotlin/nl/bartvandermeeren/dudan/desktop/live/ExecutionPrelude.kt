package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Start read-only work only for an already routed desktop task. Never speculate about input. */
internal fun CoroutineScope.prepareExecution(
    helper: LiveHelper,
    controls: LiveControlsLookup,
    goal: String,
    needWindows: Boolean,
    needControls: Boolean,
    inventory: TurnWindows = TurnWindows(helper),
): Deferred<List<HelperWindow>>? {
    if (needControls) controls.prepare(this, goal)
    if (!needWindows) return null
    return async {
        try {
            inventory.read()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }
}

internal data class CheckedControl(
    val x: Int, val y: Int, val lease: TurnLease?, val uiaMs: Long, val inspected: LiveInputTarget?,
)

/** UIA and foreground checks are independent. Neither one alone permits a click. */
internal suspend fun LiveHelper.checkControl(
    before: UiElementListResult,
    target: HelperUiElement,
    generation: Long,
): CheckedControl = coroutineScope {
    val result = if (supportsTargetRegion) null else async {
        try {
            validateUiElement(
                hwnd = before.hwnd.takeIf { it != 0L },
                x = target.centerX,
                y = target.centerY,
                name = target.name,
                controlType = target.controlType,
                timeoutMs = 50L,
            )
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            error("validation_timeout")
        }
    }
    val lease = if (supportsLease) authorizeTurn(generation, maxSteps = 1, ttlMs = 8_000L, allowHwndChange = false) else null
    if (before.hwnd != 0L && lease != null && lease.foregroundHwnd != before.hwnd) error("stale_target")
    val check = result?.await()
    if (check != null && !check.matchesTarget(target)) {
        error(if (check.reason?.contains("timeout", true) == true) "validation_timeout" else "stale_target")
    }
    val x = check?.element?.centerX ?: target.centerX
    val y = check?.element?.centerY ?: target.centerY
    val started = System.nanoTime()
    val inspected = validatedClickTarget(generation, x, y, target.name, before)
    if (check == null && inspected == null) error("stale_target")
    CheckedControl(x, y, lease, (check?.uiaMs ?: 0L) + (System.nanoTime() - started) / 1_000_000, inspected)
}
