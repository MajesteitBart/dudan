package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.MessageQuote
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

/** Run against tools/mock-hermes with MOCK_MORNING=1 and -Pdudan.mock=http://127.0.0.1:8656. */
@OptIn(ExperimentalTestApi::class)
class MainChatJourneyTest {
    private val profile = Files.createTempDirectory("dudan-main-chat").toFile()
    private val originalLocale = Locale.getDefault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store = DesktopSettings(profile)
    private val reader = HermesApi(OkHttpClient()) { store.current().server }
    private val main = "task-heartbeat"
    private var dutch = false

    @Before
    fun setup() {
        val url = System.getProperty("dudan.mock").orEmpty()
        assumeTrue(url.matches(Regex("http://127[.]0[.]0[.]1:[0-9]+")))
        val sessions = runBlocking {
            store.saveSetup(url, "dev-key-dudan-0000000000", "Alex", "Nova")
            reader.listSessions(null)
        }
        assumeTrue("Requires MOCK_MORNING=1", sessions.any { it.id == main && it.title == "Nova" })
        dutch = sessions.single { it.id == "task-morning-brief" }.title == "Ochtendbriefing"
        Locale.setDefault(if (dutch) Locale.forLanguageTag("nl-NL") else Locale.US)
    }

    @After
    fun close() {
        scope.cancel()
        profile.deleteRecursively()
        Locale.setDefault(originalLocale)
    }

    private fun label(en: String, nl: String) = if (dutch) nl else en
    private fun saved(id: String) = runBlocking { HistoryMapper.map(reader.sessionMessages(id).messages) }

    /** Each completed answer has the same buttons. Use the row immediately below this passage. */
    private fun ComposeUiTest.action(passage: String, description: String) {
        scrollListTo(hasText(passage))
        val line = onNode(hasText(passage) and !hasText(label("Replying to", "Antwoord op")))
        line.performMouseInput { moveTo(center) }
        val bottom = line.fetchSemanticsNode().boundsInRoot.bottom
        val actions = onAllNodesWithContentDescription(description)
        val bounds = actions.fetchSemanticsNodes().map { it.boundsInRoot }
        actions[bounds.indices.filter { bounds[it].top >= bottom }.minBy { bounds[it].top }].performClick()
    }

    private fun ComposeUiTest.selectTopic(passage: String) {
        scrollListTo(hasText(passage))
        val line = onNodeWithText(passage)
        line.performMouseInput {
            click(center)
            advanceEventTime(600)
            moveTo(Offset(1f, centerY))
            press()
            moveTo(Offset(width - 1f, centerY), delayMillis = 200)
            release()
        }
        line.performMouseInput { rightClick(center) }
        val menu = hasAnyAncestor(isPopup())
        onNode(menu and hasText(label("Copy", "Kopiëren"))).assertExists()
        onNode(menu and hasText(label("Reply", "Beantwoorden"))).assertExists()
        onNode(menu and hasText(label("New chat", "Nieuw gesprek"))).performMouseInput { click() }
    }

    @Test
    fun inspectRetainedResultsAndOpenThePreviousChat() = runDesktopComposeUiTest(width = 1240, height = 980) {
        val vm = MainViewModel(store, scope)
        val overlay = OverlayHost()
        setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { vm.allChats.value.main != null }
        onAllNodes(hasText("Nova") and hasClickAction()).onFirst().performClick()
        val pulse = label("Scheduled task · Test results", "Geplande taak · Testresultaten")
        waitForText(pulse)
        onNodeWithText(pulse, substring = true).performClick()
        val retained = label("Saved here", "Hier bewaard")
        waitForText(label("Mute task", "Taak dempen"))
        waitForText(retained)
        waitForText(label("Vandaag de update uitbrengen?", "Ship the update today?"))
        shot("main-" + label("en", "nl") + "-history")
        val jump = label("View message in chat", "Bekijk bericht in chat")
        waitForText(jump)
        onNodeWithText(jump).performClick()
        val brief = label("Scheduled task · Morning brief", "Geplande taak · Ochtendbriefing")
        scrollListTo(hasText(brief, substring = true))
        onNodeWithText(brief, substring = true).performClick()
        val previous = label("Open previous chat", "Eerder gesprek openen")
        waitForText(previous)
        onNodeWithText(previous).performClick()
        waitForText(label("Yesterday's meeting notes are ready.", "Het verslag van gisteren is klaar."))
        assertEquals("task-morning-brief", vm.currentId.value)
    }

    @Test
    fun emptyFoldersLeaveMainAndInboxInPlace() = runDesktopComposeUiTest(width = 1100, height = 640) {
        val vm = MainViewModel(store, scope)
        val overlay = OverlayHost()
        setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { vm.allChats.value.main != null }
        waitForText("Inbox", substring = false)
        val snoozed = label("Snoozed", "Gesnoozed")
        val settled = label("Settled", "Afgerond")
        fun positions() = listOf(
            onAllNodes(hasText("Nova") and hasClickAction()).onFirst(),
            onAllNodes(hasText(snoozed) and hasClickAction()).onLast(),
            onAllNodes(hasText(settled) and hasClickAction()).onLast(),
        ).map { it.fetchSemanticsNode().boundsInRoot.top }
        val initial = positions()
        assertTrue(initial[0] < onNodeWithText("Inbox").fetchSemanticsNode().boundsInRoot.top)
        assertTrue(initial[1] > 320f && initial[2] > initial[1])
        for (name in listOf(settled, snoozed)) {
            folder(name)
            onNodeWithText("Inbox").assertIsDisplayed()
            onNodeWithText(label("No chats here", "Geen gesprekken")).assertDoesNotExist()
            assertEquals(null, vm.chatFilter)
            assertEquals(initial, positions())
        }
        folder(snoozed)
        waitForText("Inbox", substring = false)
        assertEquals(initial, positions())
    }

    @Test
    fun selectOneDecisionAndReplyToEarlierDiscovery() = runDesktopComposeUiTest(width = 1240, height = 980) {
        val language = label("en", "nl")
        val decision = label("Ship the update today?", "Vandaag de update uitbrengen?")
        val question = label("Which checks are still missing?", "Welke controles ontbreken nog?")
        val rendered = label("The rehearsal slot moved to Friday. Check the time", "De repetitie is verplaatst naar vrijdag. Bekijk de tijd")
        val reply = label("What time is available?", "Hoe laat is er nog plek?")
        val back = label("Back to chat", "Terug naar chat")
        val vm = MainViewModel(store, scope)
        val overlay = OverlayHost()
        setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { vm.allChats.value.main != null && vm.engine.sessions.value.messageReferences }
        val groups = vm.allChats.value
        assertEquals(main, groups.main?.session?.id)
        assertTrue(groups.history.any { it.session.id == "task-morning-brief" })
        assertFalse(groups.active.any { it.session.mainChat || it.session.jobHistory || it.session.widgetOnly })
        val nova = onAllNodes(hasText("Nova") and hasClickAction()).onFirst()
        assertTrue(nova.fetchSemanticsNode().boundsInRoot.top < onNodeWithText("Inbox").fetchSemanticsNode().boundsInRoot.top)
        nova.performClick()
        waitUntil(timeoutMillis = 10_000) { vm.conversation.value.messages.any { it.scheduled?.jobId == "pulse" } }
        val results = vm.conversation.value.messages.filter { it.scheduled != null }
        assertEquals(listOf("morning-brief", "heartbeat", "pulse"), results.map { it.scheduled?.jobId })
        val (brief, discovery, evidence) = results
        assertTrue(brief.text.endsWith(decision))
        waitForText(evidence.text)
        shot("main-$language-morning")

        // Back from an unsent whole-message reply restores the original draft and creates no chat.
        val before = runBlocking { reader.listSessions(null).map { it.id } }
        composer().performTextInput(reply)
        action(rendered, label("Reply in new chat", "Antwoorden in nieuwe chat"))
        waitForText(back)
        assertEquals("", vm.composerText)
        assertEquals(discovery.text, vm.quoteFor(vm.currentId.value)?.excerpt)
        waitForText(rendered, substring = false)
        onNodeWithText(discovery.text).assertDoesNotExist()
        onNodeWithText(back).performClick()
        waitUntil(timeoutMillis = 5_000) { vm.currentId.value == main && vm.composerText == reply }
        assertEquals(before, runBlocking { reader.listSessions(null).map { it.id } })

        // Select just the decision from the brief and send in an independent conversation.
        selectTopic(decision)
        waitForText(back)
        val child = vm.currentId.value
        assertNotEquals(main, child)
        val selected = MessageQuote(main, requireNotNull(brief.serverId), decision)
        assertEquals(selected, vm.quoteFor(child)?.reference)
        assertEquals("", vm.composerText)
        composer().performTextInput(question)
        shot("main-$language-draft")
        composer().performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 20_000) { vm.engine.completedTurns.value?.sessionId == child }
        val sent = saved(child)
        assertEquals(listOf(Role.User, Role.Assistant), sent.map { it.role })
        assertEquals(question, sent.first().text)
        assertEquals(selected, sent.first().quote)
        val source = saved(main).single { it.serverId == brief.serverId }
        val link = source.linkedChats.single { it.sessionId == child }
        val quote = hasText(label("Replying to", "Antwoord op")) and hasText(decision)
        waitUntil(timeoutMillis = 10_000) { onAllNodes(quote).fetchSemanticsNodes().isNotEmpty() }
        shot("main-$language-child")

        // Jump to the original row, then follow its backlink in the transcript, outside the sidebar.
        onNode(quote).performClick()
        waitUntil(timeoutMillis = 10_000) {
            vm.currentId.value == main && vm.conversation.value.messages.any { link in it.linkedChats }
        }
        val transcript = hasAnyAncestor(hasScrollToNodeAction() and hasAnyDescendant(hasText(decision)))
        val listed = vm.sessions.value.items.single { it.id == child }
        assertNull(listed.title)
        val backlink = hasText(listed.chatTitle) and hasClickAction() and transcript
        waitUntil(timeoutMillis = 5_000) { onAllNodes(backlink).fetchSemanticsNodes().isNotEmpty() }
        shot("main-$language-source")
        onAllNodes(backlink).onLast().performClick()
        waitUntil(timeoutMillis = 5_000) { vm.currentId.value == child }
        waitForText(question)

        // The later evidence is already visible. The earlier discovery must remain the reply target.
        nova.performClick()
        waitUntil(timeoutMillis = 5_000) { vm.currentId.value == main && vm.composerText == reply }
        action(rendered, label("Reply", "Beantwoorden"))
        val whole = MessageQuote(main, requireNotNull(discovery.serverId), discovery.text, whole = true)
        assertEquals(whole, vm.quoteFor(main)?.reference)
        shot("main-$language-reply")
        composer().performClick().performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 20_000) { vm.engine.completedTurns.value?.sessionId == main }
        val answer = saved(main).last { it.role == Role.User }
        assertEquals(reply, answer.text)
        assertEquals(whole, answer.quote)
        val card = hasText(label("Replying to", "Antwoord op")) and hasText(rendered)
        waitUntil(timeoutMillis = 10_000) { onAllNodes(card).fetchSemanticsNodes().isNotEmpty() }
        val text = onNode(card).fetchSemanticsNode().config[SemanticsProperties.Text].single { it.text == rendered }
        assertTrue(text.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        assertTrue(text.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
        assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
        shot("main-$language-citation")
    }
}
