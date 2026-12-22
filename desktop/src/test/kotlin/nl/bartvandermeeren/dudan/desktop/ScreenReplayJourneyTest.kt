package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.net.InetAddress
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalTestApi::class)
class ScreenReplayJourneyTest {
    @get:Rule val folder = TemporaryFolder()
    private val locale = Locale.getDefault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val server = MockWebServer()
    private val mock = LiveHandoffTest.Booper()
    private val pin = "f".repeat(64)
    private var gate: CompletableDeferred<Unit>? = null
    private var releases = 0
    private var shared = false
    private var frozen = false
    private val replays = object : ReplayService {
        override val enabled = true
        override suspend fun freeze(seconds: Int): ReplayPin {
            gate?.await()
            frozen = true
            return ReplayPin(pin, seconds, seconds)
        }
        override suspend fun release(id: String) {
            assertEquals(pin, id)
            releases++
            shared = false
            frozen = false
        }
        override suspend fun releaseAll() = release(pin)
        override fun hasPins() = frozen
        override fun hasSharedPins() = shared
        override fun hasPin(id: String) = frozen && id == pin
        override fun share(id: String) = hasPin(id).also { shared = it }
    }

    @After fun close() {
        scope.cancel()
        server.shutdown()
        Locale.setDefault(locale)
    }

    private fun journey(dutch: Boolean = false, actions: ComposeUiTest.(MainViewModel) -> Unit) {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        Locale.setDefault(if (dutch) Locale.forLanguageTag("nl-NL") else Locale.US)
        server.dispatcher = mock
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val store = DesktopSettings(folder.root)
        runBlocking {
            store.saveSetup(server.url("/").toString(), "fixture", "Alex", "Clark", Harness.Booper)
            if (dutch) {
                store.setThemeMode("light")
                store.setTextScale(1.25f)
            }
        }
        runDesktopComposeUiTest(width = if (dutch) 620 else 1150, height = 820) {
            val vm = MainViewModel(store, scope, replays)
            vm.sidebarOpen = !dutch
            val overlay = OverlayHost()
            setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
            actions(vm)
        }
    }

    @Test fun onlyTheExplicitTurnCanShareTheReplay() = journey { vm ->
        val paired = vm.store.current().copy(serverUrl = "https://relay.example", apiKey = "dudan1.fixture")
        assertTrue(paired.pairedRelay && vm.canAttachReplay(paired))
        val question = "Which setting did I change?"
        composer().performClick().performTextInput(question)
        onNodeWithContentDescription("Add").performClick()
        waitForText("Screen replay · Last minute")
        shot("replay-menu")
        onNodeWithText("Screen replay · Last minute").performClick()
        waitForText("Frames: 60")
        assertFalse(shared)
        shot("replay-draft")
        onNodeWithContentDescription("Remove screen replay").performClick()
        waitUntil(timeoutMillis = 5_000) { !frozen }
        assertEquals(question, vm.composerText)
        onNodeWithContentDescription("Add").performClick()
        onNodeWithText("Screen replay · Last 5 minutes").performClick()
        waitForText("Frames: 300")
        onNodeWithContentDescription("Send").performClick()
        waitForText("Answer 1")
        assertTrue(shared)
        assertNull(vm.replay)
        val body = mock.runs.single()
        assertTrue(pin in body.getValue("instructions").jsonPrimitive.content)
        assertEquals(question, body.getValue("input").jsonPrimitive.content)
        composer().performClick().performTextInput("When?")
        onNodeWithContentDescription("Send").performClick()
        waitForText("Answer 2")
        assertFalse(pin in mock.runs.last().toString())
        onNodeWithContentDescription("Add").performClick()
        waitForText("Stop sharing all replays")
        shot("replay-shared")
        onNodeWithText("Stop sharing all replays").performClick()
        waitForText("Stopped sharing all screen replays.")
        assertFalse(shared)
    }

    @Test fun stopSharingDiscardsAReplayStillBeingPrepared() = journey { vm ->
        runOnIdle { vm.attachReplay(60) }
        waitForText("Frames: 60")
        runOnIdle { vm.send() }
        waitForText("Answer 1")
        assertTrue(shared)
        gate = CompletableDeferred()
        runOnIdle { vm.attachReplay(300) }
        waitForText("Preparing screen replay")
        shot("replay-pending")
        onNodeWithContentDescription("Add").performClick()
        shot("replay-cancel")
        onNodeWithText("Stop sharing all replays").performClick()
        waitForText("Stopped sharing all screen replays.")
        assertFalse(shared)
        runOnIdle { gate!!.complete(Unit) }
        waitUntil(timeoutMillis = 5_000) { releases == 2 || vm.replay != null }
        assertNull(vm.replay)
        assertFalse(frozen)
        assertFalse(vm.freezingReplay)
        shot("replay-revoked")
    }

    @Test fun changingDraftDuringCaptureAndRefusedSendRevokeThePin() = journey { vm ->
        gate = CompletableDeferred()
        runOnIdle { vm.attachReplay(60) }
        waitForText("Preparing screen replay")
        runOnIdle {
            vm.newChat()
            gate!!.complete(Unit)
        }
        waitForIdle()
        assertFalse(frozen)
        assertNull(vm.replay)
        mock.receipt = MockResponse().setResponseCode(400)
        runOnIdle { vm.attachReplay(60) }
        waitForText("Frames: 60")
        runOnIdle { vm.send() }
        waitUntil(timeoutMillis = 5_000) { mock.runs.isNotEmpty() && !frozen }
        assertFalse(shared)
    }

    @Test fun aCallElsewhereKeepsAnUnsentReplay() = journey { vm ->
        runOnIdle { vm.attachReplay(60) }
        waitForText("Frames: 60")
        runOnIdle {
            val here = vm.currentId.value
            assertEquals(here, vm.openForCall("finished-call"))
            assertEquals(here, vm.currentId.value)
        }
        assertTrue(frozen && vm.replay != null)
        assertEquals(0, releases)
    }

    @Test fun aQuickQuestionComesBackWhenItsCallStartsInAnotherChat() = journey { vm ->
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.requestUrl!!.encodedPath != "/v1/capabilities") mock.dispatch(request)
                else MockResponse().setBody("""{"features":{"live":{"version":1,"transport":"webrtc","agent":"Clark"}}}""")
        }
        runOnIdle { vm.attachReplay(60) }
        waitForText("Frames: 60")
        val here = vm.currentId.value
        val quick = runOnIdle { QuickAsk(vm, scope) { null }.apply { newQuestion(); text = "Quick thought"; call {} } }
        waitUntil(timeoutMillis = 10_000) { vm.calls.offer != null }
        runOnIdle {
            assertNotEquals(here, quick.sessionId)
            assertEquals(here, vm.calls.offer!!.session())
            assertEquals("", vm.composerText)
            vm.calls.offer = null
            quick.open()
            assertEquals("Quick thought", quick.text)
        }
        assertTrue(frozen && vm.replay != null)
    }

    @Test fun newThreadOrAccountDropsPrivateReplays() = journey { vm ->
        runOnIdle { vm.attachReplay(60) }
        waitForText("Frames: 60")
        runOnIdle { vm.openSession("dudan_other") }
        waitUntil(timeoutMillis = 5_000) { !frozen && vm.replay == null }
        runOnIdle { vm.attachReplay(60) }
        waitForText("Frames: 60")
        runBlocking { vm.store.saveSetup(server.url("/").toString(), "other-key", "Alex", "Other", Harness.Hermes) }
        waitUntil(timeoutMillis = 5_000) { !frozen && vm.replay == null }
        assertFalse(vm.canAttachReplay(vm.store.current()))
        assertTrue(mock.runs.isEmpty())
    }

    @Test fun narrowDutchDraftAndUnavailableVoice() = journey(dutch = true) { vm ->
        onNodeWithContentDescription("Toevoegen").performClick()
        waitForText("Schermopname · Afgelopen minuut")
        shot("replay-menu-nl")
        onNodeWithText("Schermopname · Afgelopen minuut").performClick()
        waitForText("Beelden: 60")
        shot("replay-draft-nl")
        runOnIdle {
            vm.removeReplay()
            gate = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException()) }
            vm.attachReplay(60)
        }
        waitForText("Opname toevoegen mislukt")
        shot("replay-failed-nl")
    }
}
