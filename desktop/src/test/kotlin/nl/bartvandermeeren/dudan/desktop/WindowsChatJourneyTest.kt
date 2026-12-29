package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.data.placementAccount
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Only the local, scripted mock. Neither client uses the installed app's settings. */
@OptIn(ExperimentalTestApi::class)
class WindowsChatJourneyTest {
    private val profile = Files.createTempDirectory("dudan-windows-chat").toFile()
    private val originalLocale = Locale.getDefault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store = DesktopSettings(profile)
    private val overlay = OverlayHost()

    @Before
    fun setup() {
        val url = System.getProperty("dudan.mock").orEmpty()
        assumeTrue(url.matches(Regex("http://127[.]0[.]0[.]1:[0-9]+")))
        Locale.setDefault(Locale.US)
        runBlocking { store.saveSetup(url, "dev-key-dudan-0000000000", "Alex", "Nova") }
    }

    @After
    fun close() {
        scope.cancel()
        profile.deleteRecursively()
        Locale.setDefault(originalLocale)
    }

    private fun ComposeUiTest.menu(title: String, action: String) {
        scrollListTo(hasText(title))
        onAllNodesWithText(title).onFirst().performMouseInput { rightClick() }
        onNodeWithText(action).performClick()
    }

    @Test
    fun continueAPhoneChatOnWindows() = runDesktopComposeUiTest(width = 1240, height = 840) {
        // Independent clients, the same service. Start on the phone and discover its server ID on Windows.
        val mobile = ChatEngine(phoneApi, scope, device = TurnOrigin.Device.Phone) { store.current() }
        val id = runOnIdle { mobile.startNew() }
        val question = "What should I focus on this quarter?"
        val followUp = "Which of those priorities comes first?"
        val last = "Can you make a plan for next week?"
        val title = "Quarterly priorities"
        val renamed = "Product roadmap for spring"
        runOnIdle { assertTrue(mobile.send(id, question)) }
        waitUntil(timeoutMillis = 20_000) { mobile.completedTurns.value?.sessionId == id }
        runBlocking { phoneApi.updateSession(id, title = "Dutch title: $title") }

        val vm = MainViewModel(store, scope)
        setContent {
            Box(Modifier.fillMaxSize().onPreviewKeyEvent { mainWindowKeys(it, vm, overlay) }) {
                DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false)
            }
        }
        waitForText(title)
        assertTrue(onAllNodesWithText("Dutch title:", substring = true).fetchSemanticsNodes().isEmpty())
        onAllNodesWithText(title).onFirst().performClick()
        waitForText("three priorities", timeout = 15_000)
        assertEquals(id, vm.currentId.value)
        runOnIdle { vm.onWindowFocused() }
        composer().performTextInput(followUp)
        composer().performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5_000) { vm.allChats.value.row(id)?.activity != null }
        assertEquals(ChatGroup.Working, vm.allChats.value.row(id)?.group)
        waitForText("Working", substring = false)
        shot("windows-working")
        waitUntil(timeoutMillis = 20_000) { vm.engine.completedTurns.value?.sessionId == id && !vm.sessions.value.loading }
        runOnIdle { mobile.load(id) }
        waitUntil(timeoutMillis = 10_000) { mobile.conversation(id).value.messages.any { it.text == followUp } }

        // Rename from the real header menu. A refresh must keep the human name.
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Rename").performClick()
        onNode(hasSetTextAction() and hasText(title)).performTextReplacement(renamed)
        onNodeWithText("Save").performClick()
        waitForText(renamed)
        waitUntil(timeoutMillis = 5_000) { runBlocking { phoneApi.listSessions(null).single { it.id == id }.title == renamed } }
        onNodeWithContentDescription("Chat list options").performClick()
        onNodeWithText("Refresh chats").performClick()
        waitUntil(timeoutMillis = 10_000) { !vm.sessions.value.loading && vm.allChats.value.row(id)?.session?.chatTitle == renamed }

        // Put it away, then receive a turn from the second client and reload the open transcript.
        composer().performClick().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.E) } }
        waitUntil(timeoutMillis = 5_000) { vm.allChats.value.row(id)?.group == ChatGroup.Settled }
        runOnIdle { vm.onWindowBlurred(); assertTrue(mobile.send(id, last)) }
        waitUntil(timeoutMillis = 20_000) { mobile.conversation(id).value.messages.lastOrNull()?.let { it.role == Role.Assistant && it.state == MessageState.Done } == true }
        runOnIdle { vm.onWindowFocused() }
        waitUntil(timeoutMillis = 15_000) {
            vm.allChats.value.row(id)?.group == ChatGroup.Active && vm.conversation.value.messages.any { it.text == last }
        }
        assertEquals(listOf(question, followUp, last), vm.conversation.value.messages.filter { it.role == Role.User }.map { it.text })
        assertEquals(renamed, vm.allChats.value.row(id)?.session?.chatTitle)
        assertEquals(id, vm.currentId.value)
    }

    private val phoneApi = nl.bartvandermeeren.dudan.data.HermesApi(okhttp3.OkHttpClient()) { store.current().server }

    @Test
    fun foldersSurviveRestartAndSearchAcrossGroups() = runDesktopComposeUiTest(width = 1240, height = 840) {
        val first = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var vm by mutableStateOf(MainViewModel(store, first))
        try {
            setContent {
                key(vm) {
                    Box(Modifier.fillMaxSize().onPreviewKeyEvent { mainWindowKeys(it, vm, overlay) }) {
                        DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false)
                    }
                }
            }
            val snoozed = "Drizzle schema for the inbox"
            val settled = "Office space in Amsterdam"
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
            assumeTrue(vm.sessions.value.items.any { it.title == settled })
            menu(snoozed, "Snooze")
            onNodeWithText("Tomorrow").performClick()
            waitUntil("snooze takes effect", timeoutMillis = 5_000) { vm.allChats.value.snoozed.any { it.session.title == snoozed } }
            menu(settled, "Settle")
            waitUntil("settle takes effect", timeoutMillis = 5_000) { vm.allChats.value.settled.any { it.session.title == settled } }
            runBlocking { vm.marks.flush() }
            val restored = ChatMarks(profile, scope).apply { use(store.current().server.placementAccount()) }
            assertEquals(vm.marks.current.value, restored.current.value)
            runOnIdle {
                first.cancel()
                vm = MainViewModel(DesktopSettings(profile), scope)
            }
            waitUntil(timeoutMillis = 10_000) { vm.allChats.value.snoozed.size == 1 && vm.allChats.value.settled.size == 1 }
            waitForText("Autumn school break")
            onAllNodesWithText("Autumn school break").onFirst().performClick()
            waitForText("Shall I put it in your calendar?")
            shot("windows-chat")
            folder("Snoozed")
            waitForText(snoozed)
            shot("windows-snoozed")
            composer().performClick().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.K) } }
            chatSearch().performTextInput("Amsterdam office")
            waitForText(settled)
            onNodeWithText("Browse earlier conversations").performClick()
            waitUntil(timeoutMillis = 10_000) { vm.history.value.loadedOnce && !vm.sessions.value.loading && vm.sessions.value.error == null }
            chatSearch().performClick().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { vm.currentId.value == vm.allChats.value.settled.single().session.id }
            waitForText("Agent screen", substring = false, timeout = 15_000)
            onNodeWithContentDescription("More").performClick()
            waitForText("Reopen", substring = false)
            onNodeWithText("Reopen").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.allChats.value.settled.isEmpty() }
            if (vm.chatFilter == null) folder("Snoozed")
            waitUntil(timeoutMillis = 5_000) { vm.chatFilter == ChatGroup.Snoozed }
            menu(snoozed, "Unsnooze")
            waitUntil(timeoutMillis = 5_000) { vm.allChats.value.snoozed.isEmpty() }
            onNodeWithText("No chats here").assertDoesNotExist()
            waitUntil(timeoutMillis = 5_000) { vm.chatFilter == null }
            waitForListed(snoozed)
        } finally {
            first.cancel()
        }
    }

    @Test
    fun earlierChatUsesItsServerIdAfterRetry() = runDesktopComposeUiTest(width = 1000, height = 700) {
        // The standard mock has just one page. Force a second page and a transient failure here.
        val server = MockWebServer()
        var failOnce = true
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                return when (url.encodedPath) {
                    "/api/sessions" -> {
                        if (url.queryParameter("offset") == null) {
                            MockResponse().setBody("""{"data":[{"id":"new","title":"Budget planning"}],"has_more":true}""")
                        } else if (failOnce) {
                            failOnce = false
                            MockResponse().setResponseCode(503)
                        } else MockResponse().setBody("""{"data":[{"id":"old","title":"Dutch title: Contract review","preview":"Review the lease"}],"has_more":false}""")
                    }
                    "/api/sessions/old/messages" -> MockResponse().setBody(
                        """{"session_id":"old","data":[{"id":"1","role":"user","content":"Find the renewal date"}]}""",
                    )
                    else -> MockResponse().setBody("{}")
                }
            }
        }
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            runBlocking { store.saveSetup(server.url("/").toString(), "mock-only", "Alex", "Nova") }
            val vm = MainViewModel(store, scope)
            setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
            waitForText("Budget planning")
            onNodeWithContentDescription("Search chats").performClick()
            chatSearch().performTextInput("lease")
            waitForText("No chats match that.")
            onNodeWithText("Browse earlier conversations").performClick()
            waitForText("Chat list unavailable")
            onNodeWithText("Retry").performClick()
            waitForText("Contract review")
            onNodeWithText("Contract review").performClick()
            waitForText("Find the renewal date")
            assertEquals("old", vm.currentId.value)
            assertEquals(setOf("old", "new"), vm.sessions.value.items.map { it.id }.toSet())
            assertEquals(2, vm.sessions.value.items.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun dutchChatControls() = runDesktopComposeUiTest(width = 980, height = 700) {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        val vm = MainViewModel(store, scope)
        setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
        waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
        onNode(hasText("Bezig") and hasClickAction()).assertDoesNotExist()
        for (row in listOf("Gesnoozed", "Afgerond")) onNode(hasText(row, substring = false) and hasClickAction()).assertExists()
        folder("Gesnoozed")
        onNodeWithText("Geen gesprekken").assertDoesNotExist()
        assertEquals(null, vm.chatFilter)
        onNodeWithText("Geplande taken").assertDoesNotExist()
        onNodeWithContentDescription("Opties voor chatlijst").performClick()
        onNodeWithText("Gesprekken groeperen").performClick()
        waitForListed("Geplande taken")
        onNodeWithText("Live instellen").performClick()
        waitForText("Dudan Live aanzetten")
        onNodeWithText("Start Live").assertDoesNotExist()
    }

    @Test
    fun compactWindowAndLargeText() = runDesktopComposeUiTest(width = 720, height = 540) {
        runBlocking { store.setTextScale(1.35f); store.setReduceTransparency(true) }
        val vm = MainViewModel(store, scope)
        setContent {
            Box(Modifier.fillMaxSize().onPreviewKeyEvent { mainWindowKeys(it, vm, overlay) }) {
                DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false)
            }
        }
        waitForText("Autumn school break")
        onNodeWithText("The autumn break for region Central", substring = true).assertDoesNotExist()
        onNodeWithText("Autumn school break").performClick()
        waitForText("Shall I put it in your calendar?")
        composer().performTextInput("Which days should I take off?")
        composer().performTextInputSelection(TextRange(0, 5))
        composer().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        assertEquals("**Which** days should I take off?", vm.composerText)
        composer().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        composer().performTextInputSelection(TextRange(vm.composerText.length))
        val other = vm.sessions.value.items.first { it.id != vm.currentId.value }
        runOnIdle { vm.markUnread(other.id) }
        waitUntil(timeoutMillis = 5_000) { vm.allChats.value.row(other.id)?.unread == true }
        shot("windows-compact")
        onNodeWithContentDescription("Hide chats").performClick()
        waitUntil(timeoutMillis = 5_000) { !vm.sidebarOpen }
        shot("windows-compact-unread")
        composer().performClick().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        waitUntil(timeoutMillis = 5_000) { vm.sidebarOpen }
        assertEquals("Which days should I take off?", vm.composerText)
        onNodeWithContentDescription("Send").assertExists()
    }
}
