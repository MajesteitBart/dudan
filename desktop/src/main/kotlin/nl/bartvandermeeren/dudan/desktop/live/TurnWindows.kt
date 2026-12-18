package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CancellationException

/** One turn's read-only routing decisions can share a recent inventory up to the first input. */
internal class TurnWindows(
    private val helper: LiveHelper,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var inventory: List<HelperWindow>? = null
    private var observed = 0L

    suspend fun read(foreground: Long = 0L): List<HelperWindow> {
        val now = clock()
        inventory?.let { previous ->
            if (now - observed in 0L..120L && (foreground == 0L || previous.any { it.focused && it.hwnd == foreground })) {
                return previous
            }
        }
        return try {
            helper.listWindows().also {
                inventory = it
                observed = now
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/** Z order identifies the front popup. It cannot resolve equally named documents. */
internal fun List<HelperWindow>.windowTargets(query: String): List<HelperWindow> {
    val name = query.trim()
    if (name.isBlank()) return emptyList()
    val matches = filter { it.hwnd != 0L && (it.title.contains(name, true) || it.process.contains(name, true)) }
    val exact = matches.filter { it.title.equals(name, true) }.ifEmpty { matches }
    val candidates = exact.filter { it.title.isNotBlank() || it.focused || it.layer != "window" }.ifEmpty { exact }
    val foreground = firstOrNull { it.focused }?.hwnd
    val popup = candidates.filter {
        !it.minimized && it.layer != "window" && (it.focused || (it.owner != 0L && it.owner == foreground))
    }.minByOrNull { it.zOrder }
    return popup?.let { listOf(it) } ?: candidates
}
