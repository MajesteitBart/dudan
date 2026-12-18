package nl.bartvandermeeren.dudan.desktop.live

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.liveText

/** Inherited by the planner producer, buffered commands and helper writes. Native action generations
 * are shorter lived: one execution may need several fresh grants after a replan or an approval. */
internal class GoalExecution(
    val generation: Long,
    private val current: (Long) -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GoalExecution>

    fun checkCurrent() {
        if (!current(generation)) throw CancellationException("Superseded desktop goal")
    }
}

internal data class GoalAnchor(
    val hwnd: Long,
    val process: String,
    val title: String,
    val observedAtMs: Long,
    val selection: Selection? = null,
) {
    data class Selection(val role: String, val name: String)

    fun matchesWindow(window: HelperWindow) = hwnd != 0L && hwnd == window.hwnd &&
        process.isNotBlank() && process.equals(window.process, true)

    fun navigationTarget() = buildJsonObject {
        put("window", hwnd)
        put("process", process.take(100))
        put("title", title.take(300))
        selection?.let { put("role", it.role); put("selected", it.name) }
    }.toString()

    companion object {
        fun selectionOf(item: HelperUiElement?) = item?.takeIf {
            it.focused && it.name.isNotBlank() && it.name.length <= 160 && it.controlType.isNotBlank()
        }?.let { Selection(it.controlType, it.name) }

        fun from(obs: VisualObservation?): GoalAnchor? {
            if (obs == null || !obs.actionable) return null
            val hwnd = obs.foregroundHwnd.takeIf { it != 0L }
                ?: obs.windows?.singleOrNull { it.focused && it.title == obs.activeWindow }?.hwnd ?: return null
            return GoalAnchor(hwnd, obs.activeProcess, obs.activeWindow, obs.observedAtMs)
        }
    }
}

/** Only an observed place can be returned to. A past instruction is never re-executed. */
internal class GoalStack {
    data class Goal(
        val id: Long,
        val instruction: String,
        val correction: String = "",
        val observed: GoalAnchor? = null,
        val pending: String? = null,
        val confirmed: List<String> = emptyList(),
    )

    private var sequence = 0L
    private val history = ArrayDeque<Goal>()
    var current: Goal? = null
        private set

    fun observe(anchor: GoalAnchor) {
        val goal = current ?: return
        if (anchor.hwnd == 0L || anchor.title.isBlank() || anchor.process.isBlank()) return
        val last = goal.observed
        if (last != null && last.observedAtMs > anchor.observedAtMs) return
        val same = last?.hwnd == anchor.hwnd && last.title == anchor.title && last.process == anchor.process
        current = goal.copy(observed = if (same && anchor.selection == null) anchor.copy(selection = last.selection) else anchor)
    }

    fun observe(frame: HelperFrame, elements: List<HelperUiElement>) {
        val selected = elements.singleOrNull { it.focused && (it.hwnd == 0L || it.hwnd == frame.foregroundHwnd) }
        observe(GoalAnchor(frame.foregroundHwnd, frame.activeProcess, frame.activeWindow,
            System.nanoTime() / 1_000_000L, GoalAnchor.selectionOf(selected)))
    }

    fun propose(step: String?) {
        current = current?.copy(pending = step?.take(160))
    }

    fun confirm(result: String) {
        val goal = current ?: return
        current = goal.copy(pending = null, confirmed = (goal.confirmed + result.take(160)).takeLast(5))
    }

    fun begin(text: String, correction: Boolean, returning: Goal? = null) {
        val old = current
        if (correction && old != null) {
            current = old.copy(correction = text.take(300), pending = null)
            return
        }
        if (returning != null) history.removeAll { it.id == returning.id }
        suspendCurrent()
        current = returning?.copy(pending = null) ?: Goal(++sequence, text.take(300))
    }

    fun suspendCurrent() {
        current?.let { goal ->
            history.addFirst(goal.copy(pending = null))
            if (history.size > 8) history.removeLast()
        }
        current = null
    }

    fun clear() {
        history.clear()
        current = null
    }

    fun find(id: Long) = history.singleOrNull { it.id == id && it.observed != null }

    fun choices() = history.mapNotNull { goal ->
        val at = goal.observed ?: return@mapNotNull null
        goal.id to listOf(at.title.take(120), at.selection?.name.orEmpty().take(100),
            goal.instruction.take(140), goal.correction.take(100))
            .filter { it.isNotBlank() }.joinToString(" | ").take(480)
    }
}

internal enum class ReturnResult { Restored, Navigate, ChangedPlace, Missing }

internal fun LiveConversation.reportReturn(anchor: GoalAnchor, result: ReturnResult) {
    when (result) {
        ReturnResult.Navigate -> Unit // The planner must find and verify the place inside this window.
        ReturnResult.Restored -> {
            goals.confirm(anchor.title)
            reply(liveText("Back to ${anchor.title.take(48)}", "Terug naar ${anchor.title.take(48)}"),
                ConversationState.ReplyKind.Completed)
        }
        ReturnResult.ChangedPlace -> reply(liveText(
            "I found the window, but the selection has changed.",
            "Ik heb het venster gevonden, maar de selectie is veranderd.",
        ))
        ReturnResult.Missing -> reply(liveText(
            "I couldn't find that window in the same place.",
            "Ik kon dat venster niet op dezelfde plek terugvinden.",
        ))
    }
}

/** Focus only the same still-open window. Windows retains its scroll and selection across focus
 * changes. Check the selection when available. Never click an old coordinate or replay an edit. */
internal suspend fun LiveHelper.restoreGoal(
    anchor: GoalAnchor,
    focus: suspend (Long) -> HelperWindow,
): ReturnResult = try {
    restoreObservedWindow(anchor, focus)
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    ReturnResult.Missing
}

private suspend fun LiveHelper.restoreObservedWindow(
    anchor: GoalAnchor,
    focus: suspend (Long) -> HelperWindow,
): ReturnResult {
    val context = currentCoroutineContext()
    fun checkCurrent() {
        context.ensureActive()
        context[GoalExecution]?.checkCurrent()
    }
    val target = listWindows().singleOrNull(anchor::matchesWindow) ?: return ReturnResult.Missing
    checkCurrent()
    if (!target.focused && !anchor.matchesWindow(focus(target.hwnd))) return ReturnResult.Missing
    checkCurrent()
    val active = listWindows().singleOrNull { it.focused } ?: return ReturnResult.Missing
    if (!anchor.matchesWindow(active)) return ReturnResult.Missing
    if (active.title != anchor.title) return ReturnResult.Navigate
    val expected = anchor.selection ?: return ReturnResult.Restored
    val actual = focusedUiElement(anchor.hwnd)?.takeIf { it.hwnd == 0L || it.hwnd == anchor.hwnd }
    checkCurrent()
    return if (GoalAnchor.selectionOf(actual) == expected) ReturnResult.Restored else ReturnResult.ChangedPlace
}
