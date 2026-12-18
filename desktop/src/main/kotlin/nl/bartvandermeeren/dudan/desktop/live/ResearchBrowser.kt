package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val browsers = setOf("chrome", "msedge", "brave", "firefox", "zen")
internal fun HelperWindow.isResearchBrowser() = process.lowercase().removeSuffix(".exe") in browsers

private val address = Regex(
    """(?i)\b(?:address (?:and search )?bar|adres(?:- en zoek)?balk|search or enter|zoeken of|search with)\b""",
)

/**
 * Keep the active browser, profile and original tab. The native lease pins the foreground
 * throughout this sequence. A page missing its address bar still has a link in the panel.
 */
internal suspend fun LiveHelper.visitPublicSource(
    url: String, target: HelperCursorInfo, gen: Long, reuseTab: Boolean = false,
    trace: (String) -> Unit = {},
): Boolean {
    val page = url.toHttpUrlOrNull() ?: return false
    val isSource = when (page.host) {
        "www.youtube.com" -> page.encodedPath == "/results" || page.encodedPath == "/"
        "www.wikipedia.org" -> page.encodedPath == "/"
        "en.wikipedia.org", "nl.wikipedia.org", "de.wikipedia.org" -> page.encodedPath.startsWith("/wiki/")
        else -> false
    }
    if (!isSource || !page.isHttps || page.port != 443 || target.foregroundHwnd == 0L) return false
    val process = target.activeProcess.lowercase().removeSuffix(".exe")
    if (cursorInfo().foregroundHwnd != target.foregroundHwnd) return false
    if (process !in browsers) return !reuseTab && launchApp(page.toString(), gen).launched
    press("ctrl+l", gen)
    // Ctrl+T can dismiss Zen's existing floating address box. Ctrl+L works from either state.
    fun isAddress(field: HelperUiElement) = field.focused && field.controlType in setOf("edit", "combobox") &&
        (address.containsMatchIn(field.name) || (process == "zen" && field.controlType == "combobox" &&
            field.name.trimEnd('…', '.', ' ').lowercase() in setOf("zoeken", "search")))

    // Read the one focused control first. Providers can lag behind Ctrl+L or expose focus
    // only through their tree, so keep the full lookup for that case and for older helpers.
    delay(24)
    val direct = focusedUiElement(target.foregroundHwnd)
    val ready = direct != null && direct.hwnd == target.foregroundHwnd && isAddress(direct)
    repeat(4) { attempt ->
        if (attempt > 0) delay(90)
        val focused = ready || listUiElements(target.foregroundHwnd, maxElements = 80, timeoutMs = 145).let { ui ->
            ui.hwnd == target.foregroundHwnd && ui.elements.any(::isAddress)
        }
        if (focused) {
            trace(if (ready) "research.address-focus" else "research.address-scan")
            currentCoroutineContext().ensureActive()
            typeBrowserAddress(page.toString(), gen)
            currentCoroutineContext().ensureActive()
            // History may append and select a previous search after the typed URL. At the end
            // of the address, Delete removes only that suggestion and leaves our text intact.
            press("delete", gen)
            currentCoroutineContext().ensureActive()
            press(if (reuseTab) "enter" else "alt+enter", gen)
            return true
        }
    }
    // Dismiss only the address selection we just requested. The source link stays available.
    val current = cursorInfo()
    if (current.foregroundHwnd == target.foregroundHwnd && current.activeWindow == target.activeWindow) {
        currentCoroutineContext().ensureActive()
        press("esc", gen)
    }
    return false
}

/** A successful SendInput alone does not mean a browser actually received the keystrokes. */
internal suspend fun LiveHelper.awaitSourceWindow(url: String, before: HelperCursorInfo): HelperCursorInfo? {
    val source = if (url.startsWith("https://www.youtube.com/")) "YouTube" else "Wikipedia"
    val sameBrowser = before.activeProcess.lowercase().removeSuffix(".exe") in browsers
    return withTimeoutOrNull(4_000L) {
        repeat(24) {
            delay(125)
            val front = cursorInfo()
            if (sameBrowser && front.foregroundHwnd != before.foregroundHwnd) return@withTimeoutOrNull null
            val title = front.activeWindow
            if (title != before.activeWindow && front.activeProcess.lowercase().removeSuffix(".exe") in browsers &&
                title.contains(source, ignoreCase = true) && !title.contains(".com/") && !title.contains(".org/")
            ) return@withTimeoutOrNull front
        }
        null
    }
}
