package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Finds, writes in and looks around what the agent made. Run against a fresh tools/mock-hermes with MOCK_LANG=en and -Pdudan.mock=<url>. */
@OptIn(ExperimentalTestApi::class)
class LibraryJourneyTest {
    private val profile = Files.createTempDirectory("dudan-library").toFile()
    private val originalLocale = Locale.getDefault()
    private val scopes = mutableListOf<CoroutineScope>()
    private val reader by lazy { DesktopSettings(profile).let { store -> HermesApi(OkHttpClient()) { store.current().server } } }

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

    private fun ComposeUiTest.start(): MainViewModel {
        scopes.lastOrNull()?.cancel()
        val vm = MainViewModel(DesktopSettings(profile), CoroutineScope(SupervisorJob() + Dispatchers.Main).also(scopes::add))
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("Settled") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        return vm
    }

    private fun ComposeUiTest.ask(vm: MainViewModel, text: String, answer: String) {
        composer().performTextInput(text)
        composer().performKeyInput { pressKey(Key.Enter) }
        runCatching { waitUntil(timeoutMillis = 30_000) { vm.conversation.value.let { !it.isBusy && it.messages.lastOrNull()?.text?.startsWith(answer) == true } } }.onFailure {
            throw AssertionError("$text: " + vm.conversation.value.messages.map { "${it.role} ${it.state} ${it.text.take(80)} ${it.error}" }, it)
        }
        waitForIdle()
    }

    private fun card(title: String) = SemanticsMatcher("a card for $title") { node ->
        node.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }?.any { it.startsWith("$title, ") } == true
    }

    private fun ComposeUiTest.cards() = onAllNodes(SemanticsMatcher("library cards") { node ->
        node.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }?.any { " · " in it && ", " in it } == true
    }).fetchSemanticsNodes().map { it.config[SemanticsProperties.ContentDescription].single().substringBefore(",") }

    private fun ComposeUiTest.library(vm: MainViewModel) {
        runOnIdle { vm.screen = Screen.Library }
        waitUntil(timeoutMillis = 15_000) { onAllNodes(card("Weekend in Haarlem")).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
    }

    /** The first text of the document. After a table or a component another one starts. */
    private fun ComposeUiTest.writing() = onAllNodes(hasContentDescription("Document") and hasSetTextAction())[0]
    private fun ComposeUiTest.written() = writing().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test fun tappingTheListPreviewOpensItWithoutTickingAnItem() = runDesktopComposeUiTest(width = 1180, height = 900) {
        val vm = start()
        ask(vm, "Groceries please", "Here's your list.")
        runBlocking { vm.store.setShowAllChannels(true) }
        waitUntil { vm.settings.value.showAllChannels }
        runOnIdle { vm.screen = Screen.Library }
        waitUntil(timeoutMillis = 15_000) { onAllNodes(card("Groceries")).fetchSemanticsNodes().isNotEmpty() }
        val tile = onAllNodes(card("Groceries"))[0]
        // Tap the first checkbox in the thumbnail, not the label below the preview.
        tile.performTouchInput { click(Offset(28f, 50f)) }
        waitForIdle()
        tile.assertIsSelected()
        onAllNodes(isToggleable())[0].assertIsOff()
        shot("library-list-open")

        // Narrowing the list of visible chats must discard the previous selection.
        runBlocking { vm.store.setShowAllChannels(false) }
        waitForText("Choose something to open it here.")
        waitUntil { onAllNodes(card("Groceries")).fetchSemanticsNodes().isNotEmpty() }
        tile.assertIsNotSelected()
        runBlocking { vm.store.saveSetup("", "", "Alex", "Nova") }
        waitUntil { !vm.settings.value.isConfigured && vm.libraryViews.isEmpty() && vm.library == null }
    }

    @Test
    fun whatTheUserWritesStaysAndTheAgentWorksFromIt() {
        lateinit var chat: String
        runDesktopComposeUiTest(width = 1180, height = 900) {
            val vm = start()
            ask(vm, "Write a weekend plan", "I wrote it down for you.")
            chat = vm.currentId.value
            runOnIdle { vm.newChat() }
            waitUntil { vm.conversation.value.sessionId != chat }
            waitForIdle()
            ask(vm, "Draw a trip planner app", "Here are the first screens.")
            val sent = runBlocking { reader.sessionMessages(chat).messages.size }

            library(vm)
            onNodeWithText("Choose something to open it here.").assertExists()
            shot("library-1-empty")
            onNodeWithText("Search your library").performTextInput("doc")
            waitUntil { "Trip planner app" !in cards() }
            assertTrue("${cards()}", "Weekend in Haarlem" in cards())
            onAllNodes(card("Weekend in Haarlem"))[0].performClick()
            waitForText("Museum at 11:00")
            onAllNodes(card("Weekend in Haarlem"))[0].assertIsSelected()

            onNodeWithContentDescription("Edit").performClick()
            waitForIdle()
            // The table is not text to type in, and stays between the words.
            assertFalse("Rain jackets" in written())
            onNodeWithText("Rain jackets").assertExists()
            val museum = written().indexOf("Museum")
            writing().performSemanticsAction(SemanticsActions.SetSelection) { it(museum, museum + 6, false) }
            onNodeWithContentDescription("Bold").performClick()
            val end = written().indexOf("16:12") + 5
            writing().performSemanticsAction(SemanticsActions.SetSelection) { it(end, end, false) }
            writing().performKeyInput { pressKey(Key.Enter) }
            writing().performTextInput("Ice cream on the way")
            waitForIdle()
            assertTrue(written(), "3.  Ice cream on the way" in written())
            onNodeWithContentDescription("Undo").performClick()
            waitForIdle()
            assertFalse("Ice cream" in written())
            onNodeWithContentDescription("Redo").performClick()
            waitForIdle()
            shot("library-2-writing")
            // Clearing the search changes the list and nothing about the document.
            onNodeWithContentDescription("Clear search").performClick()
            waitUntil { "Trip planner app" in cards() }
            assertTrue("Ice cream" in written())
            onNodeWithContentDescription("Done").performClick()
            waitForText("Ice cream on the way")
            waitUntil { cards().first() == "Weekend in Haarlem" }
            Thread.sleep(400)
            assertEquals("Writing sends nothing", sent, runBlocking { reader.sessionMessages(chat).messages.size })
        }
        // Another start, in the light theme, and now in the chat itself.
        runBlocking { DesktopSettings(profile).setThemeMode("light") }
        runDesktopComposeUiTest(width = 1180, height = 900) {
            val vm = start()
            library(vm)
            onAllNodes(card("Weekend in Haarlem"))[0].performClick()
            waitForText("Ice cream on the way")
            shot("library-5-light")
            onNodeWithContentDescription("More").performClick()
            onNodeWithText("Open chat").performClick()
            waitUntil(timeoutMillis = 10_000) { vm.currentId.value == chat && vm.conversation.value.loaded }
            waitForText("Ice cream on the way")
            ask(vm, "Add a closing line", "I added a closing line to your text.")
            val now = vm.conversation.value.savedCards().getValue("weekend-plan")
            assertEquals(1, Regex("\\*\\*Museum\\*\\* at 11:00").findAll(now.copyText()).count())
            assertTrue(now.copyText(), "3. Ice cream on the way" in now.copyText() && "Have a lovely weekend!" in now.copyText() && "| Tickets | Robin |" in now.copyText())
            assertFalse(now.newer)
            waitForText("Have a lovely weekend!")
            shot("library-3-revised-in-chat")

            // Written while the answer is on its way: it can't know this, so the user chooses.
            onNodeWithContentDescription("Edit").performClick()
            waitForIdle()
            composer().performTextInput("Make Sunday free")
            composer().performKeyInput { pressKey(Key.Enter) }
            writing().performSemanticsAction(SemanticsActions.SetSelection) { it(0, 0, false) }
            writing().performTextInput("My own ")
            waitUntil(timeoutMillis = 30_000) { vm.conversation.value.let { !it.isBusy && it.messages.last().text.startsWith("Sunday is free") } }
            waitForText("There is a newer version", substring = true)
            assertTrue(written().startsWith("My own Saturday"))
            shot("library-4-choice")
            // Choose before the last keystrokes have reached the 400 ms autosave.
            writing().performSemanticsAction(SemanticsActions.SetSelection) { it(0, 0, false) }
            waitForIdle()
            mainClock.autoAdvance = false
            try {
                writing().performTextInput("Last edit: ")
                mainClock.advanceTimeByFrame()
                assertTrue(written(), written().startsWith("Last edit: My own Saturday"))
                assertTrue(vm.drafts.values.single().let { it.version != it.saved })
                shot("library-5-pending")
                onNodeWithText("Use the newer one").performClick()
            } finally {
                mainClock.autoAdvance = true
            }
            waitForText("Nothing planned. Sleep in and read.")
            shot("library-6-newer")
            val saved = vm.conversation.value.savedCards().getValue("weekend-plan").choices.mine
            assertTrue(saved.toString(), saved?.parts?.get(0)?.contains("Last edit: My own Saturday") == true)
            onNodeWithContentDescription("More", useUnmergedTree = false).let { onAllNodesWithContentDescription("More") }.onLast().performClick()
            onNodeWithText("Bring back my text").performClick()
            waitForIdle()
            shot("library-7-restored")
            waitForText("Last edit: My own Saturday")
            onNodeWithText("There is a newer version", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun theOpenEditorGoesOnWithAVersionThatKnewTheText() = runDesktopComposeUiTest(width = 1180, height = 900) {
        val vm = start()
        ask(vm, "Write a weekend plan", "I wrote it down for you.")
        onNode(hasText("Weekend in Haarlem") and hasText("Document") and hasClickAction()).performClick()
        waitForIdle()
        onNodeWithContentDescription("Edit").performClick()
        waitForIdle()
        writing().performSemanticsAction(SemanticsActions.SetSelection) { it(0, 0, false) }
        writing().performTextInput("Our ")
        waitUntil(timeoutMillis = 5_000) { vm.conversation.value.savedCards().getValue("weekend-plan").edit != null }
        ask(vm, "Add a closing line", "I added a closing line to your text.")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasSetTextAction() and hasText("Have a lovely weekend!", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(written(), written().startsWith("Our Saturday"))
        onNodeWithText("There is a newer version", substring = true).assertDoesNotExist()
        // And from there it is written in again.
        writing().performSemanticsAction(SemanticsActions.SetSelection) { it(0, 0, false) }
        writing().performTextInput("Well: ")
        waitUntil(timeoutMillis = 5_000) { vm.conversation.value.savedCards().getValue("weekend-plan").copyText().startsWith("## Well: Our Saturday") }

        // A nonempty directory in the temporary profile blocks the store's atomic write.
        val blocked = profile.resolve("followups.json.tmp")
        assertTrue(blocked.mkdir())
        val marker = blocked.resolve("busy").apply { writeText("busy") }
        writing().performSemanticsAction(SemanticsActions.SetSelection) { it(0, 0, false) }
        waitForIdle()
        writing().performTextInput("Retry ")
        onNodeWithContentDescription("Done").performClick()
        waitForIdle()
        assertTrue(written(), written().startsWith("Retry Well: Our Saturday"))
        assertFalse(vm.conversation.value.savedCards().getValue("weekend-plan").copyText().contains("Retry Well"))
        onNodeWithText("Unsaved changes").assertIsDisplayed()
        shot("library-8-retry")
        assertTrue(marker.delete() && blocked.delete())
        onNodeWithContentDescription("Done").performClick()
        waitForText("Retry Well: Our Saturday")
        onNodeWithContentDescription("Edit").assertExists()
    }

    @Test
    fun aDesignZoomsMovesAndTakesNotesWithoutSending() = runDesktopComposeUiTest(width = 1180, height = 900) {
        val vm = start()
        ask(vm, "Draw a trip planner app", "Here are the first screens.")
        val chat = vm.currentId.value
        val sent = runBlocking { reader.sessionMessages(chat).messages.size }
        onNode(hasText("Trip planner app") and hasText("Design") and hasClickAction()).performClick()
        waitForIdle()
        val board = onNode(hasContentDescription("Trip planner app, 2 frames", substring = true))
        fun size() = onNode(hasText("%", substring = true) and hasClickAction()).fetchSemanticsNode().config[SemanticsProperties.Text].single().text.dropLast(1).toInt()
        val fit = size()
        shot("design-1-fit")
        repeat(3) { onNodeWithContentDescription("Zoom in").performClick() }
        waitForIdle()
        assertTrue("$fit ${size()}", size() in (fit * 2)..(fit * 3))
        board.performMouseInput { moveTo(center); press(); moveBy(Offset(60f, 40f)); moveBy(Offset(60f, 40f)); release() }
        waitForIdle()
        shot("design-2-close")
        onNode(hasText("%", substring = true) and hasClickAction()).performClick()
        waitForIdle()
        assertEquals(fit, size())
        // A tap points at what is there. A note stays with it on this device.
        board.performMouseInput { click(center - Offset(width / 6f, 0f)) }
        // It could still become a double click, which zooms.
        mainClock.advanceTimeBy(500)
        waitForIdle()
        onNodeWithContentDescription("Note").performClick()
        onNode(hasSetTextAction() and hasText("What should change here?")).performTextInput("Make this warmer")
        onNodeWithText("Save note").performClick()
        waitForIdle()
        assertEquals("Make this warmer", vm.conversation.value.savedCards().getValue("trip-app").choices.notes.single().text)
        shot("design-3-note")
        onNodeWithText("Ask").performClick()
        waitForIdle()
        val draft = composer().fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertTrue(draft, draft.startsWith("About “Trip planner app”:"))
        assertEquals("Nothing is sent", sent, runBlocking { reader.sessionMessages(chat).messages.size })
    }
}
