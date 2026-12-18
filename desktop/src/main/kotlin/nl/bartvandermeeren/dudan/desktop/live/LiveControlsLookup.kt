package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Reading controls can overlap speech and classification. Only final instructions can use them. */
internal class LiveControlsLookup(
    private val helper: LiveHelper,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Probe(
        val result: Deferred<UiElementListResult?>,
        val started: Long,
        val screen: Long,
    )

    private var prepared: Probe? = null
    private var screen = 0L
    private var taken: UiElementListResult? = null
    private var takenAt = 0L

    @Synchronized
    fun prepare(scope: CoroutineScope, text: String) {
        if ("uia" !in helper.capabilities || directControlName(text) == null) return
        val now = clock()
        val previous = prepared
        // Coalesce partial transcripts. A new frame invalidates reuse, but never starts
        // another accessibility scan until the next request.
        if (previous != null && !previous.result.isCancelled && now - previous.started <= MAX_AGE_MS &&
            (previous.screen == screen || previous.result.isActive)
        ) return
        previous?.result?.cancel()
        prepared = Probe(scope.async { query(0L) }, now, screen)
    }

    @Synchronized
    fun invalidateScreen() {
        screen++
        taken = null
    }

    @Synchronized
    fun clear() {
        invalidateScreen()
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

    suspend fun take(hwnd: Long): UiElementListResult? {
        val probe = synchronized(this) {
            prepared.also { prepared = null }?.takeIf {
                it.screen == screen && !it.result.isCancelled && clock() - it.started in 0L..MAX_AGE_MS
            }
        }
        if (probe != null && hwnd != 0L) {
            val result = try {
                probe.result.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
            accept(result, hwnd, probe.started, probe.screen)?.let { return it }
        }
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
            "timeout" to result?.timedOut, "count" to result?.elements?.size)
        return result
    }

    private suspend fun readControls(hwnd: Long): UiElementListResult? = try {
        withTimeoutOrNull(95L) {
            helper.listUiElements(hwnd.takeIf { it != 0L }, maxElements = 60, timeoutMs = 65L)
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

private val controlRequest = Regex(
    """(?i)^(?:click(?:\s+on)?|tap|press|select|open|klik(?:\s+op)?|selecteer|druk\s+op)\s+(?:(?:the|de|het)\s+)?(.+)$""",
)
private val clickVerb = Regex("""(?i)^(?:click|tap|klik)\s+""")
internal fun isDirectClick(text: String): Boolean =
    clickVerb.containsMatchIn(LocalCommandGrammar.stripLeadingFillers(text))

private val compoundRequest = Regex(
    """(?i)[\n;!?]|[.,]\s|\b(?:and|en|then|dan|daarna|vervolgens|also|ook|meanwhile|ondertussen|instead|toch|type|typ|write|schrijf|drag|draw|teken|sleep|highlight|circle|cirkel|markeer|annotate|tile|naast elkaar|monitor|screen|scherm|left|right|links|rechts)\b""",
)

internal fun directControlName(goal: String): String? {
    if (goal.length !in 3..120) return null
    val command = LocalCommandGrammar.stripTrailingPoliteFillers(LocalCommandGrammar.stripLeadingFillers(goal.trim()))
        .trimEnd('.', '?', '!')
    if (compoundRequest.containsMatchIn(command)) return null
    return controlRequest.matchEntire(command)?.groupValues?.get(1)?.trim()?.takeIf { it.length >= 2 }
}

internal fun List<HelperUiElement>.forSelection(target: String): List<UiControlCandidate> {
    val limit = LunaTargetSelector.MAX_CONTROLS
    if (size <= limit) return map { it.toControlCandidate() }
    val words = LocalCommandGrammar.normalize(target).split(' ').filter { it.length >= 3 }.distinct()
    return sortedByDescending { element -> words.count { element.name.contains(it, ignoreCase = true) } }
        .take(limit).map { it.toControlCandidate() }
}
