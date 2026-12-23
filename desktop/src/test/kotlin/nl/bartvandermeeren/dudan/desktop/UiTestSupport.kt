package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.flow.MutableStateFlow
import nl.bartvandermeeren.dudan.desktop.platform.HostOs

/** Where the UI tests save their pictures; build.gradle.kts points it at build/ui-shots. */
private val shots = File(System.getProperty("dudan.shots") ?: "build/ui-shots")

/** What a user holds down for a shortcut on the system the tests run on. */
internal val CommandKey = if (HostOs.current == HostOs.MacOS) Key.MetaLeft else Key.CtrlLeft

/**
 * Puts the shortcuts of [os] in use, [saved] ones included, whatever system the tests run on. The settings go
 * by the system they are on, and do so again at the next change that is saved.
 */
@Suppress("UNCHECKED_CAST")
internal fun DesktopSettings.useShortcuts(os: HostOs, saved: Map<String, String> = emptyMap()) {
    val prefs = DesktopSettings::class.java.getDeclaredField("_prefs").apply { isAccessible = true }.get(this) as MutableStateFlow<DesktopPrefs>
    prefs.value = prefs.value.copy(shortcuts = Shortcuts.resolve(saved, os), shortcutsLost = Shortcuts.lost(saved, os))
}

/** The prompt bar: the text field on a chat besides any search field. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.composer() =
    onAllNodes(hasSetTextAction() and !hasContentDescription("Search chats") and !hasContentDescription("Search Dudan")).onFirst()

/** A form field, by the label above it. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.field(label: String) = onNode(hasSetTextAction() and hasContentDescription(label))

/** The unified Search screen's search field. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.chatSearch() = onAllNodes(hasSetTextAction()).onFirst()

/** Scrolls whichever lazy list holds a node matching [target] until that node is composed. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.scrollListTo(target: SemanticsMatcher) {
    val lists = onAllNodes(hasScrollToNodeAction())
    val scrolled = lists.fetchSemanticsNodes().indices.any { i -> runCatching { lists[i].performScrollToNode(target) }.isSuccess }
    check(scrolled) { "No list holds $target" }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.waitForText(text: String, substring: Boolean = true, timeout: Long = 10_000) =
    waitUntil(timeoutMillis = timeout) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.shot(file: String) {
    waitForIdle()
    shots.mkdirs()
    ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "$file.png"))
}
