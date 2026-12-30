package nl.bartvandermeeren.dudan.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import java.nio.file.Files
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.components.WindowChromeState
import nl.bartvandermeeren.dudan.ui.components.WindowControlsTotalWidth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Looks at every frame while the list, the chat and a document move. Run against a fresh tools/mock-hermes
 * with MOCK_LANG=en and -Pdudan.mock=http://127.0.0.1:8657.
 */
@OptIn(ExperimentalTestApi::class)
class PaneMotionTest {
    private val profile = Files.createTempDirectory("dudan-panes").toFile()
    private val originalLocale = Locale.getDefault()
    private val scopes = mutableListOf<CoroutineScope>()

    @Before
    fun setup() {
        val url = System.getProperty("dudan.mock").orEmpty()
        assumeTrue(url.matches(Regex("http://127[.]0[.]0[.]1:[0-9]+")))
        Locale.setDefault(Locale.US)
        runBlocking { DesktopSettings(profile).saveSetup(url, "dev-key-dudan-0000000000", "Alex", "Nova") }
    }

    @After
    fun close() {
        scopes.forEach { it.cancel() }
        profile.deleteRecursively()
        Locale.setDefault(originalLocale)
    }

    private fun launch(): MainViewModel {
        scopes.lastOrNull()?.cancel()
        return MainViewModel(DesktopSettings(profile), CoroutineScope(SupervisorJob() + Dispatchers.Main).also(scopes::add))
    }

    /** What one frame shows. Null is out of the picture. */
    private data class Frame(val chatLeft: Float, val wraps: Int, val textLeft: Float, val composerRight: Float, val documentLeft: Float?)

    private fun ComposeUiTest.left(description: String): Float? =
        onAllNodesWithContentDescription(description).fetchSemanticsNodes().firstOrNull()?.positionInRoot?.x

    private fun ComposeUiTest.frame(): Frame {
        val text = onNode(hasText(LONG))
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return Frame(
            chatLeft = left("Hide chats") ?: left("Show chats")!!,
            wraps = layouts.single().size.width,
            textLeft = onNodeWithText("I wrote it down for you.").fetchSemanticsNode().positionInRoot.x,
            composerRight = composer().fetchSemanticsNode().boundsInRoot.right,
            documentLeft = left("Copy document"),
        )
    }

    /** Steps through a move until nothing changes for a while, and returns its frames, the one before it first. */
    private fun ComposeUiTest.frames(start: () -> Unit): List<Frame> {
        val seen = mutableListOf(frame())
        start()
        var still = 0
        while (still < 8 && seen.size < 120) {
            mainClock.advanceTimeByFrame()
            seen += frame()
            still = if (seen[seen.size - 1] == seen[seen.size - 2]) still + 1 else 0
        }
        return seen
    }

    private fun List<Frame>.settledAfter() = indexOfLast { it != last() } + 1

    /** Text takes its new width in one go, and nothing leaps: [edge] moves a bit further in each frame. */
    private fun List<Frame>.smooth(name: String, edge: (Frame) -> Float) {
        val widths = map { it.wraps }.fold(listOf<Int>()) { all, width -> if (all.lastOrNull() == width) all else all + width }
        assertTrue("$name wrapped the text at $widths", widths.size <= 2)
        val way = edge(last()) - edge(first())
        val leaps = zipWithNext { a, b -> edge(b) - edge(a) }
        assertTrue("$name leaps ${leaps.maxOf(::abs)} of $way", leaps.all { abs(it) <= abs(way) * .3f + 1 })
        // The touch of give at the end is the only way back.
        assertTrue("$name turns back", leaps.filter { it * way < 0 }.sumOf { abs(it).toDouble() } <= abs(way) * .03 + 1)
        assertTrue("$name jolts the composer", zipWithNext { a, b -> abs(b.composerRight - a.composerRight) }.all { it <= abs(way) * .3f + 1 })
        assertTrue("$name takes ${settledAfter()} frames", settledAfter() in 6..45)
    }

    @Test
    fun panesMoveAsOneAndTextWrapsOnce() = runDesktopComposeUiTest(width = 1040, height = 900) {
        val vm = launch()
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("Settled") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        for ((text, answer) in listOf("Write a weekend plan" to "I wrote it down for you.", LONG to "")) {
            composer().performTextInput(text)
            composer().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 30_000) {
                vm.conversation.value.let { !it.isBusy && it.messages.size % 2 == 0 && it.messages.lastOrNull()?.text?.startsWith(answer) == true && it.messages.any { m -> m.text == text } }
            }
        }
        waitForIdle()
        val tile = onNode(hasText("Weekend in Haarlem") and hasText("Document") and hasClickAction())
        mainClock.autoAdvance = false

        val hide = frames { onNodeWithContentDescription("Hide chats").performClick() }
        hide.smooth("Hiding the list") { it.chatLeft }
        frames { onNodeWithContentDescription("Show chats").performClick() }.smooth("Showing the list") { it.chatLeft }

        val open = frames { tile.performClick() }
        open.smooth("Opening a document") { it.chatLeft }
        // The document comes in at the pace the chat moves up, from outside the window to its place.
        val arriving = open.mapNotNull { it.documentLeft }
        assertTrue("$arriving", arriving.first() > 1000 && arriving.last() < 960)
        tile.assertIsSelected()
        val close = frames { onNodeWithContentDescription("Close document").performClick() }
        close.smooth("Closing it") { it.chatLeft }
        assertEquals(null, close.last().documentLeft)
        tile.assertIsNotSelected()
        assertEquals("Everything is back in its place", hide.first(), close.last())

        // Changing your mind halfway carries on from there.
        tile.performClick()
        repeat(8) { mainClock.advanceTimeByFrame() }
        val halfway = frame()
        assertTrue("$halfway", halfway.chatLeft > 20 && halfway.chatLeft < close.last().chatLeft - 20)
        val back = frames { runOnUiThread { vm.openDocument = null } }
        assertTrue("${back[0]} ${back[1]}", abs(back[1].chatLeft - back[0].chatLeft) < 60)
        assertEquals(close.last(), back.last())
    }

    @Test
    fun theReaderKeepsTheirPlace() = runDesktopComposeUiTest(width = 1040, height = 460) {
        val vm = launch()
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithContentDescription("Hide chats").fetchSemanticsNodes().isNotEmpty() }
        for (text in listOf("Write a weekend plan", LONG, "$LONG, please. $LONG")) {
            composer().performTextInput(text)
            composer().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 30_000) { vm.conversation.value.let { !it.isBusy && it.messages.size % 2 == 0 && it.messages.any { m -> m.text == text } } }
        }
        waitForIdle()
        fun last() = onAllNodesWithText("three priorities", substring = true).fetchSemanticsNodes().last().boundsInRoot
        mainClock.autoAdvance = false
        fun move(start: () -> Unit) = buildList {
            start()
            repeat(40) { mainClock.advanceTimeByFrame(); add(last().bottom) }
        }
        // At the end of the chat, the last line stays where it is in every frame, however the text above it wraps.
        val end = last().bottom
        for (label in listOf("Hide chats", "Show chats")) {
            val bottoms = move { onNodeWithContentDescription(label).performClick() }
            assertTrue("$label: $end $bottoms", bottoms.all { abs(it - end) <= 1 })
        }

        // Halfway a long message, about the same words stay on top.
        mainClock.autoAdvance = true
        scrollListTo(hasText("$LONG, please. $LONG"))
        waitForIdle()
        fun passed() = onNodeWithText("$LONG, please. $LONG").fetchSemanticsNode().let { node ->
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
            val top = onNodeWithContentDescription("Hide chats").fetchSemanticsNodeOrNull() ?: onNodeWithContentDescription("Show chats").fetchSemanticsNode()
            val hidden = top.boundsInRoot.bottom - node.positionInRoot.y
            hidden / layouts.single().size.height
        }
        onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText(LONG, substring = true))).performTouchInput { swipeUp(centerY, centerY - 70, 400) }
        waitForIdle()
        val before = passed()
        assertTrue("Part of the message is above the window: $before", before in 0.1f..0.9f)
        onNodeWithContentDescription("Hide chats").performClick()
        waitForIdle()
        assertEquals("The part of the message above the window", before, passed(), .15f)
    }

    private fun SemanticsNodeInteraction.fetchSemanticsNodeOrNull() = runCatching { fetchSemanticsNode() }.getOrNull()

    @Test
    fun theEdgesFollowTheMouseAndStayWhereTheyAreLeft() {
        lateinit var chat: String
        runDesktopComposeUiTest(width = 1040, height = 900) {
            val vm = launch()
            // With the window's own buttons in the corner, as in the real window.
            setContent {
                CompositionLocalProvider(LocalWindowChrome provides WindowChromeState(active = true, controlsWidth = WindowControlsTotalWidth)) {
                    DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false)
                }
            }
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("Settled") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            composer().performTextInput("Write a weekend plan")
            composer().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 30_000) { vm.conversation.value.let { !it.isBusy && it.messages.lastOrNull()?.text?.startsWith("I wrote") == true } }
            chat = vm.currentId.value
            waitForIdle()

            // The list: wider, then past half of its least width, which closes it.
            drag("Width of the list", 60f)
            val list = onNodeWithContentDescription("Hide chats").fetchSemanticsNode().positionInRoot.x
            assertTrue("$list", list in 345f..400f)
            drag("Width of the list", -300f)
            assertFalse(vm.sidebarOpen)
            onNodeWithContentDescription("Show chats").performClick()
            waitForIdle()
            assertEquals("It opens at the width it had", list, left("Hide chats")!!, 1f)

            val tile = onNode(hasText("Weekend in Haarlem") and hasText("Document") and hasClickAction())
            tile.performClick()
            waitForIdle()
            val before = close().left
            assertTrue("Close stays clear of the window's buttons: ${close()}", close().right <= left("Minimize")!!)
            drag("Width of the document", 100f)
            assertEquals("The far side of the document stays at the window", before, close().left, 1f)
            val title = onAllNodesWithText("Weekend in Haarlem").fetchSemanticsNodes().maxOf { it.positionInRoot.x }
            assertTrue("$title", title in 580f..620f)
            shot("panes-1-dragged")

            // All the way over the chat gives it the window, and Escape goes back one step at a time.
            drag("Width of the document", -560f)
            onNodeWithContentDescription("Beside the chat").assertExists()
            assertTrue("${close()}", close().right <= left("Minimize")!!)
            composer().assertDoesNotExist()
            shot("panes-2-full")
            onNodeWithContentDescription("Copy document").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithContentDescription("Full screen").performClick()
            waitForIdle()
            onNodeWithContentDescription("Beside the chat").performClick()
            waitForIdle()
            assertEquals(title, onAllNodesWithText("Weekend in Haarlem").fetchSemanticsNodes().maxOf { it.positionInRoot.x }, 1f)

            // Off the right side closes it and brings the list back.
            drag("Width of the document", 420f)
            onNodeWithContentDescription("Close document").assertDoesNotExist()
            onNodeWithContentDescription("Hide chats").assertExists()
            waitUntil { DesktopSettings(profile).prefs.value.chatShare != null }
        }
        runBlocking { DesktopSettings(profile).setThemeMode("light") }
        runDesktopComposeUiTest(width = 1040, height = 900) {
            val vm = launch()
            setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("Settled") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            runOnIdle { vm.openSession(chat) }
            waitUntil(timeoutMillis = 10_000) { vm.conversation.value.let { it.sessionId == chat && it.loaded } }
            onNode(hasText("Weekend in Haarlem") and hasText("Document") and hasClickAction()).performClick()
            waitForIdle()
            val title = onAllNodesWithText("Weekend in Haarlem").fetchSemanticsNodes().maxOf { it.positionInRoot.x }
            assertTrue("Dragged widths are there after a restart: $title", title in 580f..620f)
            shot("panes-3-light-restarted")
        }
    }

    private fun ComposeUiTest.close() = onNodeWithContentDescription("Close document").fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.drag(label: String, by: Float) {
        onNodeWithContentDescription(label).performMouseInput {
            moveTo(center)
            press()
            repeat(20) { moveBy(androidx.compose.ui.geometry.Offset(by / 20, 0f), delayMillis = 25) }
            // Held still before it is let go, so this is no flick.
            advanceEventTime(200)
            release()
        }
        waitForIdle()
    }

    private companion object {
        const val LONG = "We will be travelling with two children and a dog, so keep the walks short, plan a lunch stop on both days " +
            "and tell me which places are fine with a dog on a lead"
    }
}
