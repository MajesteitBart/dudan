package nl.bartvandermeeren.dudan.desktop.live

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

private const val STALE_TARGET = "stale frame: input target changed"
private val surfaceRoles = setOf("custom", "unknown")

internal val LiveHelper.supportsTargetRegion: Boolean
    get() = "target_guard" in capabilities && "target_region" in capabilities

internal suspend fun HelperFrame.sameTargetOffMain(other: HelperFrame): Boolean =
    withContext(Dispatchers.Default) { sameApprovalTarget(other) }

/** The token refers to native UIA elements. Names alone cannot redeem it. */
@Serializable
data class LiveInputTarget(
    val token: Long,
    val gen: Long,
    val hwnd: Long,
    val foreground: Long,
    val leaf: String,
    val name: String,
    val role: String,
    val dialog: String,
    val rect: HelperRect,
    @SerialName("runtime_id") val runtimeId: Int? = null,
    @SerialName("in_dialog") val inDialog: Boolean = false,
    @SerialName("dialog_id") val dialogId: Int? = null,
    val documents: List<Int> = emptyList(),
    @SerialName("read_only") val readOnly: Boolean? = null,
) {
    internal val opaqueSurface get() = role in surfaceRoles && runtimeId == null

    internal fun matches(element: HelperUiElement, point: Pair<Int, Int>? = null): Boolean {
        if (element.hwnd != 0L && hwnd != element.hwnd) return false
        if (element.runtimeId != null && element.runtimeId != runtimeId) return false
        if (element.dialog.isNotBlank() && element.dialog != dialog || inDialog && element.layer == 0) return false
        if (!name.equals(element.name, true) || !role.equals(element.controlType, true)) return false
        if (point != null && (!rect.contains(point) || !element.rect.contains(point))) return false
        if (point != null && opaqueSurface) return rect == element.rect
        // The inventory clips to the window and document. A point probe
        // returns the full rectangle. Only a native ID can vouch for a shift.
        return rect == element.rect || rect.encloses(element.rect) ||
            (point != null || element.focused) && element.runtimeId != null
    }

    // Some painted surfaces report an action pattern only intermittently.
    // A native crop must still confirm the pixels. A hit on the entire
    // surface cannot justify clicking a smaller control inside it.
    internal fun matchesSurface(element: HelperUiElement, point: Pair<Int, Int>): Boolean =
        opaqueSurface && element.runtimeId == null &&
            (element.controlType in surfaceRoles || element.controlType == "button" && name.isNotBlank()) &&
            (name.isBlank() || name.equals(element.name, true)) &&
            hwnd != 0L && hwnd == element.hwnd && rect == element.rect && rect.contains(point) &&
            !inDialog && dialog.isBlank() && element.dialog.isBlank() && element.layer == 0 &&
            !CommandDslParser.isRiskyLabel(name) && !CommandDslParser.isRiskyLabel(element.name)

    internal fun acceptsPlainText(): Boolean = when (role) {
        "edit" -> readOnly != true
        "document", "combobox" -> readOnly == false
        else -> false
    }

    internal fun activationRisk(chord: String? = null): Boolean {
        if (chord != null && chord.substringAfterLast('+').lowercase() !in
            setOf("enter", "return", "space", "spacebar")) return false
        return CommandDslParser.isRiskyLabel(name) || CommandDslParser.isRiskyLabel(leaf) ||
            CommandDslParser.isRiskyLabel(dialog)
    }

    internal fun approvalLabel(command: LiveCommand): String {
        val label = listOf(name, leaf, dialog).filter { it.isNotBlank() }.distinct().joinToString(" · ")
        return when (command) {
            is LiveCommand.Click -> command.copy(label = label).approvalLabel()
            is LiveCommand.ClickElement -> command.copy(label = label).approvalLabel()
            is LiveCommand.Press -> listOf(command.approvalLabel(), label).filter { it.isNotBlank() }.joinToString(" · ")
            else -> command.approvalLabel()
        }
    }

    internal fun riskyFor(command: LiveCommand) = when (command) {
        is LiveCommand.Click, is LiveCommand.ClickElement -> activationRisk()
        is LiveCommand.Press -> activationRisk(command.chord)
        else -> false
    }
}

private class TargetBinding(val target: LiveInputTarget, val approved: Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TargetBinding>
}

internal suspend fun <T> withInputTarget(target: LiveInputTarget?, approved: Boolean = false, block: suspend () -> T): T =
    if (target == null) block() else withContext(TargetBinding(target, approved)) { block() }

private fun HelperRect.contains(point: Pair<Int, Int>) =
    point.first.toLong() - x in 0L until width && point.second.toLong() - y in 0L until height

private fun HelperRect.encloses(other: HelperRect) =
    other.width > 0 && other.height > 0 && x <= other.x && y <= other.y &&
        x.toLong() + width >= other.x.toLong() + other.width &&
        y.toLong() + height >= other.y.toLong() + other.height

internal data class InputObservation(val frameId: Long, val generation: Long, val focus: LiveInputTarget?)

/** Reuse the last successful input's identity, never its expired native grant. */
internal data class DictationField(val hwnd: Long, val role: String, val runtimeId: Int?, val readOnly: Boolean?) {
    constructor(target: LiveInputTarget) : this(target.hwnd, target.role, target.runtimeId, target.readOnly)

    fun matches(target: LiveInputTarget) = hwnd == target.hwnd && role == target.role &&
        (runtimeId == null || runtimeId == target.runtimeId) && target.readOnly != true

    fun describe(window: Long?) = buildString {
        append("Last text target: ").append(role.take(40))
        if (readOnly != null) append(if (readOnly) ", read-only" else ", editable")
        append(when (window) {
            null, 0L -> ", focus unknown"
            hwnd -> ", same foreground window"
            else -> ", window changed"
        })
    }
}

/** Probe alongside the planner frame. A timeout grants no input. */
internal suspend fun LiveHelper.planningFocus(generation: Long): LiveInputTarget? {
    if ("target_guard" !in capabilities) return null
    return try {
        inspectTarget(generation, null)
    } catch (e: IllegalStateException) {
        if (e.message != STALE_TARGET) throw e
        null
    }
}

// Only navigation and plain text can recover from a missed planning probe.
// Activation, shortcuts with unknown effects and control characters require
// the original focus token, even if the late probe would find an editor.
private fun LiveCommand.canRecoverFocus(): Boolean = when (this) {
    is LiveCommand.TypeText -> text.none { it.isISOControl() }
    is LiveCommand.Press -> !risky && !CommandDslParser.isRiskyLabel(label) &&
        LiveKeys.normalize(chord) in focusNavigation
    else -> false
}

private val focusTraversal = setOf("tab", "shift+tab")
private val focusNavigation = focusTraversal + setOf(
    "up", "down", "left", "right", "pageup", "pagedown", "home", "end",
    "ctrl+a",
)

/** Compare against both observations that went to the planner. A page may
 * change inside a window without changing the title or focused browser chrome. */
internal suspend fun LiveHelper.plannedInputTarget(
    command: LiveCommand, frame: HelperFrame, elements: List<HelperUiElement>,
    resolved: Pair<Int, Int>?, generation: Long, observation: InputObservation?,
): LiveInputTarget? {
    if ("target_guard" !in capabilities) return null
    val point = when (command) {
        is LiveCommand.Click -> frame.toScreenPoint(command.x, command.y)
        is LiveCommand.ClickElement -> checkNotNull(resolved) { STALE_TARGET }
        is LiveCommand.Drag -> frame.toScreenPoint(command.x1, command.y1)
        is LiveCommand.Stroke -> command.points.first().let { frame.toScreenPoint(it.first, it.second) }
        is LiveCommand.TypeText, is LiveCommand.Press -> null
        else -> return null
    }
    check(observation != null && observation.frameId == frame.frameId && observation.generation == generation) { STALE_TARGET }
    val selected = if (command is LiveCommand.ClickElement) {
        checkNotNull(elements.singleOrNull { it.id == command.elementId }) { STALE_TARGET }
    } else null
    val target = when {
        point != null -> inspectTarget(generation, point, controlType = selected?.controlType)
        observation.focus != null -> observation.focus
        else -> {
            check(command.canRecoverFocus() && frame.foregroundHwnd != 0L) { STALE_TARGET }
            val fresh = inspectTarget(generation, null)
            check(fresh.hwnd == frame.foregroundHwnd && !fresh.inDialog && fresh.dialog.isBlank()) { STALE_TARGET }
            check(command !is LiveCommand.TypeText || fresh.acceptsPlainText()) { STALE_TARGET }
            // Arrows and paging can change the value of a selector or slider.
            if (command is LiveCommand.Press && LiveKeys.normalize(command.chord) !in focusTraversal) {
                check(fresh.role == "edit" || fresh.role == "document") { STALE_TARGET }
            }
            fresh
        }
    }
    check(target.gen == generation && target.foreground == frame.foregroundHwnd && target.hwnd != 0L) { STALE_TARGET }
    if (target.hwnd != frame.foregroundHwnd) {
        check(point != null && frame.windows.orEmpty().any { window ->
            window.hwnd == target.hwnd && !window.minimized &&
                HelperRect(window.x, window.y, window.width, window.height).contains(point)
        }) { STALE_TARGET }
    }
    val expected = when {
        selected != null -> selected
        point == null -> elements.filter { it.focused }.also { check(it.size <= 1) { STALE_TARGET } }.singleOrNull()
        else -> elements.filter {
            it.controlType != "heading" && it.rect.contains(point) &&
                (it.controlType != "document" || target.role == "document")
        }
            .minByOrNull { it.rect.width.toLong() * it.rect.height }
    }
    if (expected != null) {
        check(target.matches(expected, point) ||
            point != null && supportsTargetRegion && target.matchesSurface(expected, point)) { STALE_TARGET }
    }
    if (point != null) {
        // A visually identical replacement document can reuse the same
        // window and labels. Compare its ancestry with the planner inventory.
        val documents = elements.filter {
            it.controlType == "document" && it.hwnd == target.hwnd && it.rect.contains(point)
        }.mapNotNull { it.runtimeId }
        if (target.opaqueSurface) {
            check(target.documents.containsAll(documents)) { STALE_TARGET }
        } else if (documents.isNotEmpty() && target.documents.isNotEmpty()) {
            check(documents.any { it in target.documents }) { STALE_TARGET }
        }
        // A coordinate-only hit inside a dialog needs evidence that the
        // same dialog was already open when planning began.
        if (target.inDialog && expected == null) {
            val focus = observation.focus
            check(focus != null && focus.inDialog && focus.hwnd == target.hwnd &&
                focus.dialogId != null && focus.dialogId == target.dialogId && focus.dialog == target.dialog) { STALE_TARGET }
        }
    } else if (observation.focus == null) {
        LiveTrace.current()?.event("target.focus_recovered", "frame" to frame.frameId)
    }
    // Older helpers have no ticket-bound visual evidence. Keep their full
    // comparison until both ends of the protocol have been upgraded.
    if (!supportsTargetRegion) checkFullTarget(frame)
    return target
}

internal suspend fun LiveHelper.checkFullTarget(frame: HelperFrame) {
    val fresh = snapshot(LIVE_FRAME_WIDTH, LIVE_FRAME_QUALITY, includeWindows = false, monitor = frame.monitorIndex)
    check(frame.sameTargetOffMain(fresh)) { STALE_TARGET }
}

internal suspend fun LiveHelper.validatedClickTarget(
    gen: Long, x: Int, y: Int, label: String, before: UiElementListResult,
): LiveInputTarget? {
    if ("target_guard" !in capabilities) return null
    val expected = checkNotNull(before.elements.singleOrNull { it.name.equals(label, true) }) { STALE_TARGET }
    return inspectTarget(gen, x to y, controlType = expected.controlType).also {
        check(it.gen == gen && it.hwnd == before.hwnd && it.foreground == before.hwnd &&
            it.matches(expected, x to y) && !it.activationRisk()) { STALE_TARGET }
    }
}

/** A deterministic sequence can query a field, type into it and press a key.
 * Bind those steps to the field it actually inspected for this permit. */
internal suspend fun LiveHelper.bindObservedFocus(controls: UiElementListResult) {
    val permit = currentCoroutineContext()[InputPermit] ?: return
    val focused = controls.elements.filter { it.focused }
    if (focused.isEmpty()) return
    val expected = checkNotNull(focused.singleOrNull()) { STALE_TARGET }
    val target = inspectTarget(permit.generation, null)
    check(target.gen == permit.generation && target.foreground == controls.hwnd &&
        target.hwnd == controls.hwnd && target.matches(expected)) { STALE_TARGET }
    permit.observedFocus = target
}

/** All input routes converge here, including commands issued without a visual
 * planner. The helper resolves the same point or focus again at dispatch. */
internal suspend fun LiveHelper.inputTargetToken(payload: JsonObject): Long? {
    fun number(key: String) = payload.getValue(key).jsonPrimitive.int
    val cmd = payload.getValue("cmd").jsonPrimitive.content
    val point = when (cmd) {
        "click" -> number("x") to number("y")
        "drag" -> number("x1") to number("y1")
        "stroke" -> payload.getValue("points").jsonArray.first().jsonArray.let {
            it[0].jsonPrimitive.int to it[1].jsonPrimitive.int
        }
        "press", "type_text" -> null
        else -> return null
    }
    val generation = payload.getValue("gen").jsonPrimitive.long
    val context = currentCoroutineContext()
    val binding = context[TargetBinding]
    val observedFocus = context[InputPermit]?.observedFocus.takeIf { point == null }
    val target = when {
        binding == null && observedFocus != null -> observedFocus
        binding == null -> inspectTarget(generation, point)
        binding.target.gen == generation -> binding.target
        // Approval disarms input. Only rebind if Windows still sees the same
        // native elements, dialog, document and window after the countdown.
        binding.approved -> inspectTarget(generation, point, binding.target.token)
        else -> error(STALE_TARGET)
    }
    check(target.token > 0 && target.gen == generation) { STALE_TARGET }
    if (binding?.approved != true && (cmd == "click" || cmd == "press")) {
        check(!target.activationRisk(payload["chord"]?.jsonPrimitive?.content)) { STALE_TARGET }
    }
    return target.token
}
