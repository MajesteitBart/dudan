package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Only a final instruction can start a speculative control read during classification. */
internal class LiveControlsLookup(
    private val helper: LiveHelper,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Probe(
        val result: Deferred<UiElementListResult?>,
        val started: Long,
        val screen: Long,
        val turn: Long?,
    )

    private var pending: Probe? = null
    private var prepared: Probe? = null
    private var screen = 0L
    private var taken: UiElementListResult? = null
    private var takenAt = 0L

    @Synchronized
    fun prepare(scope: CoroutineScope, text: String, turn: Long? = null) {
        if ("uia" !in helper.capabilities || text.isBlank()) return
        val now = clock()
        val previous = if (turn == null) prepared else pending
        if (turn != null && previous?.turn != null && previous.turn > turn) return
        // Keep decision reads separate from the controls already handed to a
        // desktop task. Never restart a scan just because a frame arrived.
        if (previous != null && previous.turn == turn && !previous.result.isCancelled &&
            now - previous.started in 0L..MAX_AGE_MS && (previous.screen == screen || previous.result.isActive)
        ) return
        previous?.result?.cancel()
        val probe = Probe(scope.async { query(0L) }, now, screen, turn)
        if (turn == null) prepared = probe else pending = probe
        LiveTrace.current()?.event("uia.prepare", "duringDecision" to (turn != null))
    }

    @Synchronized
    fun discard(turn: Long) {
        if (pending?.turn != turn) return
        pending?.result?.cancel()
        pending = null
        LiveTrace.current()?.event("uia.discard")
    }

    @Synchronized
    fun handoff(turn: Long) {
        prepared?.result?.cancel()
        prepared = pending?.takeIf { it.turn == turn }?.let {
            pending = null
            it.copy(turn = null)
        }
    }

    @Synchronized
    fun invalidateScreen() {
        screen++
        taken = null
    }

    @Synchronized
    fun clear() {
        invalidateScreen()
        pending?.result?.cancel()
        pending = null
        prepared?.result?.cancel()
        prepared = null
    }

    /** A direct lookup handed to the planner may have expired while selecting a target. */
    @Synchronized
    fun isCurrent(result: UiElementListResult?): Boolean =
        result != null && taken === result && clock() - takenAt in 0L..MAX_AGE_MS

    @Synchronized
    private fun accept(
        result: UiElementListResult?,
        hwnd: Long,
        started: Long,
        version: Long,
    ): UiElementListResult? {
        if (result == null || version != screen || clock() - started !in 0L..MAX_AGE_MS ||
            (hwnd != 0L && result.hwnd != hwnd)
        ) return null
        taken = result
        takenAt = started
        return result
    }

    /** Claim once, before capture. The actual frame decides whether these rows still apply. */
    @Synchronized
    fun claim(): (suspend (Long) -> UiElementListResult?)? {
        val probe = prepared ?: return null
        prepared = null
        if (probe.screen != screen || probe.result.isCancelled || clock() - probe.started !in 0L..MAX_AGE_MS) {
            probe.result.cancel()
            return null
        }
        return { hwnd ->
            val result = try {
                probe.result.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
            // A transport timeout on a foreground probe has no HWND or rows.
            // Avoid spending another full budget on the same screen.
            val observed = if (result?.timedOut == true && result.hwnd == 0L && result.elements.isEmpty()) {
                result.copy(hwnd = hwnd)
            } else result
            accept(observed, hwnd, probe.started, probe.screen)?.also {
                LiveTrace.current()?.event("uia.reuse", "ageMs" to clock() - probe.started)
            }
        }
    }

    suspend fun take(hwnd: Long): UiElementListResult? {
        val probe = claim()
        if (hwnd != 0L) probe?.invoke(hwnd)?.let { return it }
        val version = synchronized(this) { screen }
        val started = clock()
        return accept(query(hwnd), hwnd, started, version)
    }

    /** A slow app must not hold screenshot planning behind the helper's transport timeout. */
    suspend fun query(hwnd: Long): UiElementListResult? {
        val trace = LiveTrace.current() ?: return readControls(hwnd)
        val start = System.nanoTime()
        val result = readControls(hwnd)
        trace.event("uia.lookup", "elapsedMs" to (System.nanoTime() - start) / 1_000_000,
            "timeout" to result?.timedOut, "count" to result?.elements?.size, "truncated" to result?.truncated)
        return result
    }

    private suspend fun readControls(hwnd: Long): UiElementListResult? = try {
        // Preserve the helper's partial rows while the pipe drains a dense result.
        withTimeoutOrNull(175L) {
            helper.listUiElements(hwnd.takeIf { it != 0L }, maxElements = 512, timeoutMs = 145L)
        } ?: UiElementListResult(hwnd = hwnd, timedOut = true)
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        UiElementListResult(hwnd = hwnd, timedOut = true)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val MAX_AGE_MS = 450L
    }
}

/** Scope slow-window fallback to a single planner run. Never suppress pre-input validation. */
internal class TurnControlReads(private var initial: UiElementListResult? = null) {
    private var firstObservation = true
    private val timedOutWindows = mutableSetOf<Long>()
    private val UiElementListResult.emptyTimeout get() = timedOut && elements.isEmpty()

    suspend fun observe(
        controls: LiveControlsLookup,
        capture: suspend () -> HelperFrame,
    ): Pair<HelperFrame, UiElementListResult?> = coroutineScope {
        val first = initial
        initial = null
        if (first?.emptyTimeout == true && first.hwnd != 0L) timedOutWindows.add(first.hwnd)
        val prefetched = first?.takeIf(controls::isCurrent)
        // Normally capture and accessibility run in parallel. After an empty timeout,
        // identify the foreground window before spending another lookup budget.
        val probe = if (firstObservation && first == null) controls.claim() else null
        firstObservation = false
        // A probe may become stale while the frame is captured. Start the
        // fallback in parallel so rejecting it costs no serial lookup budget.
        val lookup = if (prefetched == null && timedOutWindows.isEmpty()) async { controls.query(0L) } else null
        val frame = capture()
        val hwnd = frame.foregroundHwnd
        val result = when {
            prefetched != null && controls.isCurrent(prefetched) && (hwnd == 0L || prefetched.hwnd == hwnd) -> prefetched
            probe != null -> probe(hwnd)?.also { lookup?.cancel() } ?: lookup?.await()
            lookup != null -> lookup.await()
            hwnd in timedOutWindows -> null
            else -> controls.query(hwnd)
        }
        if (result?.emptyTimeout == true) {
            val slow = result.hwnd.takeUnless { it == 0L } ?: hwnd
            if (slow != 0L) timedOutWindows.add(slow)
        }
        frame to result?.takeIf {
            it.emptyTimeout || hwnd == 0L || it.hwnd == hwnd
        }
    }
}

private val clickPrefixes = listOf("click on ", "click ", "tap ", "klik op ", "klik ")

internal fun directControlName(goal: String): String? {
    if (goal.length !in 3..120) return null
    val command = LocalCommandGrammar.stripTrailingPoliteFillers(LocalCommandGrammar.stripLeadingFillers(goal))
    if (LocalCommandGrammar.compound(command)) return null
    val verb = clickPrefixes.firstOrNull { command.startsWith(it, true) } ?: return null
    val target = command.drop(verb.length).trim()
    val article = listOf("the ", "de ", "het ").firstOrNull { target.startsWith(it, true) }
    return target.drop(article?.length ?: 0).trim().takeIf { it.length >= 2 }
}

internal fun HelperUiElement.contextLabel(): String? =
    listOf(dialog, ancestor).filter { it.isNotBlank() && it != name }.distinct().joinToString(" / ").ifEmpty { null }

internal fun List<HelperUiElement>.frontControls(): List<HelperUiElement> {
    val front = maxOfOrNull { it.layer } ?: return emptyList()
    return filter { it.layer == front && it.controlType != "heading" }
}

// A non-modal overlay can leave controls on the page visible and clickable.
// The live point and runtime identity checks decide whether a click can land.
internal fun List<HelperUiElement>.plannerTarget(id: Int): HelperUiElement? =
    firstOrNull { it.id == id && it.controlType != "heading" }

internal fun List<HelperUiElement>.forSelection(target: String): List<UiControlCandidate> =
    frontControls().byRelevance(target).take(LunaTargetSelector.MAX_CONTROLS).map { it.toControlCandidate() }

private fun List<HelperUiElement>.byRelevance(target: String): List<HelperUiElement> {
    val words = LocalCommandGrammar.normalize(target).split(' ').filter { it.length >= 3 }.distinct()
    data class Score(val item: HelperUiElement, val label: Int, val context: Int)
    return map { element ->
        val context = element.contextLabel()
        Score(element, words.count { element.name.contains(it, ignoreCase = true) },
            words.count { context?.contains(it, ignoreCase = true) == true })
    }.sortedWith(compareByDescending<Score> { it.item.layer }
        .thenByDescending { it.label }.thenByDescending { it.context })
        .map { it.item }
}

internal fun List<HelperUiElement>.forPlanner(goal: String): List<UiElementSummary> =
    byRelevance(goal).take(60).map { element ->
        val summary = element.toSummary()
        val context = element.contextLabel()
        if (context == null) summary else summary.copy(name = "${element.name} [${context.take(48)}]")
    }

internal fun UiElementListResult?.plannerHint(goal: String): String {
    val controls = this?.elements?.frontControls().orEmpty()
    val name = directControlName(goal)
    return when {
        name != null && controls.count { it.name.equals(name, ignoreCase = true) } > 1 ->
            "Multiple controls match equally. Ask which one before clicking."
        this?.truncated == true -> "Control list incomplete. Check the screenshot and ask if the target is ambiguous."
        else -> ""
    }
}

internal fun ValidateUiElementResult.matchesTarget(target: HelperUiElement): Boolean =
    valid && element != null && (target.runtimeId == null || target.runtimeId == element.runtimeId)
