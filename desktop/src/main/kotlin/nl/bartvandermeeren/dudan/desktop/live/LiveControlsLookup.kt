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

/** When to read the window's text next to its labels. Someone who names a target should not wait for the second one. */
internal enum class TextUse { Never, WhenSparse, Always }

/** Reading controls and text can overlap speech and classification. Only final instructions can use them. */
internal class LiveControlsLookup(
    private val helper: LiveHelper,
    private val mayReadText: () -> Boolean = { true },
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

    /** With [always], also for requests that don't name a control, because the planner can use the list too. */
    @Synchronized
    fun prepare(scope: CoroutineScope, text: String, always: Boolean = false) {
        if ("uia" !in helper.capabilities || !always && directControlName(text) == null) return
        val now = clock()
        val previous = prepared
        // Coalesce partial transcripts. A new frame invalidates reuse, but never starts
        // another accessibility scan until the next request.
        if (previous != null && !previous.result.isCancelled && now - previous.started <= MAX_AGE_MS &&
            (previous.screen == screen || previous.result.isActive)
        ) return
        previous?.result?.cancel()
        prepared = Probe(scope.async { query(0L, if (directControlName(text) != null) TextUse.Always else TextUse.WhenSparse) }, now, screen)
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

    /** With [startNow] off, only a scan that was already running or finished. */
    suspend fun take(hwnd: Long, startNow: Boolean = true): UiElementListResult? {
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
        if (!startNow) return null
        val version = synchronized(this) { screen }
        val started = clock()
        return accept(query(hwnd, TextUse.Always), hwnd, started, version)
    }

    /** A slow app must not hold screenshot planning behind the helper's transport timeout. */
    suspend fun query(hwnd: Long, use: TextUse = TextUse.WhenSparse): UiElementListResult? = coroutineScope {
        val start = System.nanoTime()
        val reading = if (use == TextUse.Always && mayReadText()) async { readText(hwnd) } else null
        val labels = readControls(hwnd)
        val text = when {
            reading != null -> reading.await()
            use == TextUse.WhenSparse && mayReadText() && labels?.isSparse != false -> readText(hwnd)
            else -> null
        }
        val result = when {
            text == null || text.words.isEmpty() -> labels
            labels == null -> UiElementListResult(hwnd = text.hwnd, words = text.words)
            // The two were read at the same time, but only belong together when they show the same window.
            labels.hwnd != 0L && labels.hwnd != text.hwnd -> labels
            else -> labels.copy(hwnd = text.hwnd, words = text.words)
        }
        LiveTrace.current()?.event("uia.lookup", "elapsedMs" to (System.nanoTime() - start) / 1_000_000,
            "timeout" to result?.timedOut, "count" to result?.elements?.size,
            "words" to text?.words?.size, "textMs" to text?.textMs, "fromScreen" to text?.fromScreen)
        result
    }

    /** Small print is only readable enlarged. Slower, so only for a name that the first look did not find. */
    suspend fun enlarged(before: UiElementListResult): UiElementListResult? =
        if (!mayReadText()) null
        else readText(before.hwnd, enlarge = 1.5f, timeoutMs = 400L)?.takeIf { it.words.isNotEmpty() }
            ?.let { before.copy(words = it.words) }

    private suspend fun readText(hwnd: Long, enlarge: Float = 1f, timeoutMs: Long = TEXT_MS): UiTextResult? =
        if ("ui_text" !in helper.capabilities) null
        else try {
            withTimeoutOrNull(timeoutMs + 30L) {
                helper.readUiText(hwnd.takeIf { it != 0L }, enlarge = enlarge, timeoutMs = timeoutMs)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }

    private suspend fun readControls(hwnd: Long): UiElementListResult? = try {
        withTimeoutOrNull(LABELS_MS + 30L) {
            helper.listUiElements(hwnd.takeIf { it != 0L }, maxElements = 200, timeoutMs = LABELS_MS)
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
        const val MAX_AGE_MS = 600L

        // Enough for a full web page. The helper asks for everything at once, so most answer much sooner.
        const val LABELS_MS = 250L
        const val TEXT_MS = 220L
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
