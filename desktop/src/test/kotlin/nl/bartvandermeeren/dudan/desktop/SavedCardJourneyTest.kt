package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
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
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Run against a fresh tools/mock-hermes with MOCK_LANG=en and -Pdudan.mock=http://127.0.0.1:8657. */
@OptIn(ExperimentalTestApi::class)
class SavedCardJourneyTest {
    private val profile = Files.createTempDirectory("dudan-saved-cards").toFile()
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

    /** A new process as far as the app can tell: new settings, store, engine and view model on the same profile. */
    private fun launch(): MainViewModel {
        scopes.lastOrNull()?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also(scopes::add)
        return MainViewModel(DesktopSettings(profile), scope)
    }

    private fun ComposeUiTest.ask(vm: MainViewModel, text: String, answer: String) {
        composer().performTextInput(text)
        composer().performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 30_000) {
            vm.conversation.value.let { !it.isBusy && it.messages.lastOrNull()?.text?.startsWith(answer) == true }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.boxes() = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
    private fun ComposeUiTest.states() = boxes().fetchSemanticsNodes().map { it.config[SemanticsProperties.ToggleableState] == ToggleableState.On }
    /** The chat list is showing: its fixed folder rows are there. */
    private fun ComposeUiTest.folders() = onAllNodes(hasText("Settled") and hasClickAction())
    private fun rows(id: String) = runBlocking { reader.sessionMessages(id).messages.size }

    @Test
    fun aTickedListIsUpdatedInPlaceAndSurvivesARestart() {
        lateinit var chat: String
        runDesktopComposeUiTest(width = 1240, height = 980) {
            val vm = launch()
            setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
            waitUntil(timeoutMillis = 10_000) { folders().fetchSemanticsNodes().isNotEmpty() }
            ask(vm, "Groceries please", "Here's your list.")
            chat = vm.currentId.value
            waitUntil { boxes().fetchSemanticsNodes().size == 3 }
            assertEquals(listOf(false, false, false), states())
            val saved = rows(chat)
            boxes()[0].performClick()
            boxes()[2].performClick()
            boxes()[2].performClick()
            waitForIdle()
            assertEquals(listOf(true, false, false), states())
            shot("saved-card-1-ticked")
            Thread.sleep(500)
            assertEquals("A tick must not reach the server", saved, rows(chat))
            assertEquals(2, vm.conversation.value.messages.size)

            ask(vm, "Add milk", "Milk is on the list.")
            onNodeWithText("Groceries updated").assertExists()
            scrollListTo(hasText("Here's your list."))
            // Milk, eggs, dog food, coffee: one card, in the agent's new order, with the tick still on dog food.
            waitUntil { boxes().fetchSemanticsNodes().size == 4 }
            assertEquals(listOf(false, false, true, false), states())
            shot("saved-card-2-updated")
            ask(vm, "What do I still need?", "Still to get: milk, eggs, coffee. Ticked: dog-food.")
        }
        runDesktopComposeUiTest(width = 1240, height = 980) {
            val vm = launch()
            setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
            waitUntil(timeoutMillis = 10_000) { folders().fetchSemanticsNodes().isNotEmpty() }
            runOnIdle { vm.openSession(chat) }
            waitUntil(timeoutMillis = 10_000) { vm.conversation.value.let { it.sessionId == chat && it.loaded } }
            scrollListTo(hasText("Here's your list."))
            waitUntil { boxes().fetchSemanticsNodes().size == 4 }
            assertEquals(listOf(false, false, true, false), states())
            shot("saved-card-3-restarted")
            boxes()[2].performClick()
            waitForIdle()
            assertEquals(listOf(false, false, false, false), states())
            ask(vm, "What do I still need?", "Still to get: milk, eggs, dog-food, coffee. Ticked: nothing.")
        }
    }

    @Test
    fun aDocumentStaysOpenBesideTheChatWhileItIsRevised() = runDesktopComposeUiTest(width = 1040, height = 900) {
        val vm = launch()
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { folders().fetchSemanticsNodes().isNotEmpty() }
        ask(vm, "Write a weekend plan", "I wrote it down for you.")
        onAllNodesWithText("Museum at 11:00", substring = true).assertCountEquals(0)
        shot("document-1-tile")
        onNode(hasText("Weekend in Haarlem") and hasText("Document") and hasClickAction()).performClick()
        waitForText("Museum at 11:00")
        folders().assertCountEquals(0)
        val close = onNodeWithContentDescription("Close document").fetchSemanticsNode().boundsInRoot
        val field = composer().fetchSemanticsNode().boundsInRoot
        assertTrue("The composer stays left of the document", field.right < close.left && field.width > 200f)
        shot("document-2-wide")

        ask(vm, "Make Sunday free", "Sunday is free now.")
        waitForText("Nothing planned. Sleep in and read.")
        onAllNodesWithText("Museum at 11:00", substring = true).assertCountEquals(0)
        onNodeWithText("Weekend in Haarlem updated").assertExists()
        onAllNodes(hasText("Document") and hasClickAction()).assertCountEquals(1)
        shot("document-3-wide-revised")
        onNodeWithContentDescription("Close document").performClick()
        waitUntil(timeoutMillis = 10_000) { folders().fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun aNarrowWindowShowsTheDocumentOverTheChatAndKeepsTheDraft() = runDesktopComposeUiTest(width = 460, height = 860) {
        val vm = launch()
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        ask(vm, "Write a weekend plan", "I wrote it down for you.")
        composer().performTextInput("half a thought")
        onNode(hasText("Weekend in Haarlem") and hasClickAction()).performClick()
        waitForText("Museum at 11:00")
        onAllNodes(hasSetTextAction()).assertCountEquals(0)
        shot("document-4-narrow")
        onNodeWithContentDescription("Close document").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onAllNodesWithText("Museum at 11:00", substring = true).assertCountEquals(0)
        assertEquals("half a thought", composer().fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertTrue(SemanticsActions.OnClick in onNode(hasText("Weekend in Haarlem") and hasClickAction()).fetchSemanticsNode().config)
        shot("document-5-narrow-closed")
    }

    @Test
    fun quickAskKeepsTicksAndReadsADocumentInItsOwnWindow() = runDesktopComposeUiTest(width = 620, height = 760) {
        val vm = launch()
        val quick = QuickAsk(vm, scopes.last(), grab = { null })
        setContent { QuickAskCard(quick, vm, OverlayHost(), onOpenInApp = {}) }
        fun ask(text: String, answer: String) {
            composer().performTextInput(text)
            composer().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 30_000) {
                quick.conversation.value.let { !it.isBusy && it.messages.lastOrNull()?.text?.startsWith(answer) == true }
            }
            waitForIdle()
        }
        ask("Groceries please", "Here's your list.")
        scrollListTo(hasText("Here's your list."))
        waitUntil { boxes().fetchSemanticsNodes().size == 3 }
        boxes()[0].performClick()
        ask("Add milk", "Milk is on the list.")
        // The note leads back to the card.
        onNodeWithText("Groceries updated").performClick()
        waitUntil { boxes().fetchSemanticsNodes().size == 4 }
        assertEquals(listOf(false, false, true, false), states())
        shot("quick-ask-1-list")
        ask("Write a weekend plan", "I wrote it down for you.")
        onNode(hasText("Weekend in Haarlem") and hasClickAction()).performClick()
        waitForText("Museum at 11:00")
        shot("quick-ask-2-document")
        ask("Make Sunday free", "Sunday is free now.")
        waitForText("Nothing planned. Sleep in and read.")
        onNodeWithContentDescription("Close document").performClick()
        waitForText("Weekend in Haarlem updated")
    }

    /** Boxes, radio buttons and switches by their label, wherever they are drawn. */
    private fun ComposeUiTest.isOn(label: String): Boolean {
        val node = onAllNodes(hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)).fetchSemanticsNodes().single()
        return node.config[SemanticsProperties.ToggleableState] == ToggleableState.On
    }

    private fun ComposeUiTest.tap(label: String) =
        onNode(hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)).performScrollTo().performClick()

    private fun ComposeUiTest.radios() = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected) and hasClickAction() and !hasText("", substring = true))
        .fetchSemanticsNodes().map { it.config[SemanticsProperties.Selected] }

    private fun ComposeUiTest.openParty() {
        onNode(hasText("Garden party") and hasText("Document") and hasClickAction()).performClick()
        waitForText("Dog food")
    }

    @Test
    fun aDocumentWorksLikeACardInTheChat() {
        lateinit var chat: String
        runDesktopComposeUiTest(width = 1040, height = 980) {
            val vm = launch()
            setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
            waitUntil(timeoutMillis = 10_000) { folders().fetchSemanticsNodes().isNotEmpty() }
            ask(vm, "Plan a garden party", "The plan is ready.")
            chat = vm.currentId.value
            openParty()
            assertEquals(listOf(false, false, true), listOf("Dog food", "Lemonade", "Charcoal").map { isOn(it) })
            onNodeWithText("- [ ] sample line", substring = true).assertExists()
            val saved = rows(chat)
            tap("Dog food")
            tap("Lemonade")
            tap("Lemonade")
            onNodeWithText("Sunday").performScrollTo().performClick()
            val note = onAllNodes(hasSetTextAction()).onLast()
            note.performScrollTo().performTextInput("private-draft-text")
            waitForIdle()
            assertTrue(isOn("Dog food"))
            assertFalse(isOn("Lemonade"))
            shot("parity-document-1-ticked")
            Thread.sleep(500)
            assertEquals("Nothing in a document reaches the server by itself", saved, rows(chat))

            ask(vm, "What do I still need?", "Ticked in the plan: sun, dog-food, charcoal. Open: sat, lemonade.")
            ask(vm, "Update the garden party, add milk", "I revised the plan.")
            // Still open: new prose, another order, one more item, and every choice where it was.
            waitForText("Six guests are coming", substring = true)
            assertEquals(listOf(false, false, true), listOf("Milk", "Lemonade", "Dog food").map { isOn(it) })
            onAllNodesWithText("Charcoal").assertCountEquals(0)
            onNodeWithText("private-draft-text").assertExists()
            shot("parity-document-2-revised")
            onNodeWithContentDescription("Close document").performClick()
            waitUntil { onAllNodesWithText("Lemonade").fetchSemanticsNodes().isEmpty() }
            openParty()
            assertTrue(isOn("Dog food"))
            onNodeWithText("private-draft-text").assertExists()

            // A button in the document sends its message to this chat, once. From full screen the chat comes back for the answer.
            onNodeWithContentDescription("Full screen").performClick()
            waitUntil { onAllNodes(hasText("Garden party") and hasText("Document")).fetchSemanticsNodes().isEmpty() }
            onNodeWithText("Ask about the weather").performScrollTo().performClick()
            onNodeWithContentDescription("Full screen").assertExists()
            onNode(hasText("Garden party") and hasText("Document") and hasClickAction()).assertExists()
            waitUntil(timeoutMillis = 30_000) { vm.conversation.value.let { it.messages.size == 8 && !it.isBusy } }
            assertEquals("What will the weather be?", vm.conversation.value.messages[6].text)

            // Another chat starts without these choices.
            runOnIdle { vm.newChat() }
            ask(vm, "Plan a garden party", "The plan is ready.")
            openParty()
            assertEquals(listOf(false, false, true), listOf("Dog food", "Lemonade", "Charcoal").map { isOn(it) })
        }
        runDesktopComposeUiTest(width = 460, height = 900) {
            val vm = launch()
            setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            runOnIdle { vm.openSession(chat) }
            waitUntil(timeoutMillis = 10_000) { vm.conversation.value.let { it.sessionId == chat && it.loaded } }
            scrollListTo(hasText("Garden party") and hasText("Document"))
            openParty()
            waitForText("Six guests are coming", substring = true)
            assertEquals(listOf(false, false, true), listOf("Milk", "Lemonade", "Dog food").map { isOn(it) })
            onAllNodesWithText("private-draft-text").assertCountEquals(0)
            tap("Dog food")
            waitForIdle()
            assertFalse(isOn("Dog food"))
            shot("parity-document-3-narrow-restarted")
            // Over the chat, a button in the document leads back to the answer.
            onNodeWithText("Ask about the weather").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithContentDescription("Close document").fetchSemanticsNodes().isEmpty() }
            waitUntil(timeoutMillis = 30_000) { !vm.conversation.value.isBusy }
            ask(vm, "What do I still need?", "Ticked in the plan: sun. Open: sat, milk, lemonade, dog-food.")
        }
    }

    @Test
    fun boxesInAPlainDocumentCanBeTicked() = runDesktopComposeUiTest(width = 1040, height = 900) {
        val vm = launch()
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { folders().fetchSemanticsNodes().isNotEmpty() }
        ask(vm, "Write a packing note", "Here is the note.")
        onNode(hasText("Packing note") and hasText("Document") and hasClickAction()).performClick()
        waitForText("Tent")
        assertEquals(listOf(false, true), listOf("Tent", "Torch").map { isOn(it) })
        tap("Tent")
        waitForIdle()
        assertTrue(isOn("Tent"))
        onNodeWithText("Tyres").assertExists()
        shot("parity-plain-document")
        val card = vm.conversation.value.savedCards().getValue("packing")
        assertEquals("Leave at nine.\n\n## Bag\n\n- ☑ Tent\n- ☑ Torch\n\n## Car\n\n1. Fuel\n2. Tyres", card.copyText())
    }
}
