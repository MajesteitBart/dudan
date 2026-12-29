package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import java.io.File
import javax.imageio.ImageIO

/** Where the UI tests save their pictures; build.gradle.kts points it at build/ui-shots. */
private val shots = File(System.getProperty("dudan.shots") ?: "build/ui-shots")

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

/** Opens a section, or the chats, from the menu beside New chat. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.section(name: String) {
    onNodeWithContentDescription("Menu").performClick()
    onNode(hasText(name) and hasAnyAncestor(isPopup())).performClick()
}

/** Opens Working, Snoozed or Settled from its row below the list, which stays in place whatever the list shows. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.folder(name: String) = onAllNodes(hasText(name, substring = false) and hasClickAction()).onLast().performClick()

/** Scrolls whichever lazy list holds a node matching [target] until that node is composed. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.scrollListTo(target: SemanticsMatcher) {
    val lists = onAllNodes(hasScrollToNodeAction())
    val scrolled = lists.fetchSemanticsNodes().indices.any { i -> runCatching { lists[i].performScrollToNode(target) }.isSuccess }
    check(scrolled) { "No list holds $target" }
}

/** Waits for a heading or chat in the list, which earlier runs against the same mock may have pushed out of view. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.waitForListed(text: String) =
    waitUntil(timeoutMillis = 10_000) { runCatching { scrollListTo(hasText(text)) }.isSuccess }

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.waitForText(text: String, substring: Boolean = true, timeout: Long = 10_000) =
    waitUntil(timeoutMillis = timeout) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.shot(file: String) {
    waitForIdle()
    shots.mkdirs()
    ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "$file.png"))
}
