package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import java.awt.event.KeyEvent
import java.io.File
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.platform.PlatformFeatures
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.DudanSurface
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.settings.SettingsScreen
import nl.bartvandermeeren.dudan.voice.DesktopSpeaker
import nl.bartvandermeeren.dudan.voice.DesktopSpeaker.Engine
import nl.bartvandermeeren.dudan.voice.Kokoro
import nl.bartvandermeeren.dudan.voice.ModelSpec
import nl.bartvandermeeren.dudan.voice.ModelStore
import nl.bartvandermeeren.dudan.voice.SherpaSpeech.Outcome
import nl.bartvandermeeren.dudan.voice.Supertonic
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Reading aloud with a Mac's features, on any system. The speaker only writes down what it would say and the
 * voices have nothing to download, so no test here makes a sound or fetches a voice. VoiceLiveTest does both.
 */
@OptIn(ExperimentalTestApi::class)
class ReadAloudJourneyTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val server = MockWebServer()
    private val locale = Locale.getDefault()
    private val store by lazy { DesktopSettings(folder.newFolder("profile")) }
    private val speaker by lazy { SilentSpeaker(folder.newFolder("voices"), scope) }
    private val vm by lazy { MainViewModel(store, scope, ScreenReplay, PlatformFeatures.of(HostOs.MacOS), speaker) }

    private val plan = "Here is the plan for today."
    private val calendar = "The meeting is in your calendar."
    private val agenda = "Ik heb de afspraak voor morgen in je agenda gezet."
    private val runs = AtomicInteger()
    /** Holds back the answers while it's closed. */
    @Volatile private var answering = CountDownLatch(0)

    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/api/sessions/work/messages" -> MockResponse().setBody(
                        """{"session_id":"work","data":[{"id":1,"role":"user","content":"Prepare the schedule"},{"id":2,"role":"assistant","content":"$plan"},""" +
                            """{"id":3,"role":"user","content":"En in het Nederlands?"},{"id":4,"role":"assistant","content":"$agenda"}]}""",
                    )
                    path == "/api/sessions" && request.method == "POST" -> {
                        val id = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("id").jsonPrimitive.content
                        MockResponse().setResponseCode(201).setBody("""{"session":{"id":"$id"}}""")
                    }
                    path == "/v1/runs" -> MockResponse().setBody("""{"run_id":"job${runs.incrementAndGet()}"}""")
                    path.endsWith("/events") -> {
                        answering.await(10, TimeUnit.SECONDS)
                        val answer = if ("/job1/" in path) plan else calendar
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody("event: run.completed\ndata: {\"output\":\"$answer\"}\n\n")
                    }
                    else -> MockResponse().setBody("""{"data":[]}""")
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        runBlocking { store.saveSetup(server.url("/").toString(), "demo-only", "Alex", "Nova") }
    }

    @After
    fun cleanUp() {
        scope.cancel()
        answering.countDown()
        server.shutdown()
        Locale.setDefault(locale)
    }

    private fun app(actions: ComposeUiTest.() -> Unit) = runDesktopComposeUiTest(width = 1180, height = 820) {
        val overlay = OverlayHost()
        setContent {
            Box(Modifier.fillMaxSize().onPreviewKeyEvent { mainWindowKeys(it, vm, overlay, HostOs.MacOS) }) {
                DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false)
            }
        }
        waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
        actions()
    }

    /** The quick question with one answer in. */
    private fun quickQuestion(actions: ComposeUiTest.() -> Unit) = runDesktopComposeUiTest(width = 720, height = 560) {
        speaker.install()
        val overlay = OverlayHost()
        // newQuestion, not open: open grabs the real screen.
        val quick = QuickAsk(vm, scope).apply { newQuestion() }
        setContent {
            Box(Modifier.fillMaxSize().onPreviewKeyEvent { quickWindowKeys(it, quick, vm, overlay, HostOs.MacOS) }) {
                QuickAskCard(quick, vm, overlay, onOpenInApp = {})
            }
        }
        ask("What's the plan?")
        waitForText(plan)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithContentDescription("Read aloud").fetchSemanticsNodes().isNotEmpty() }
        actions()
    }

    private fun ComposeUiTest.ask(question: String, button: String = "Send") {
        composer().performTextInput(question)
        onNodeWithContentDescription(button).performClick()
    }

    /** Goes to the window's own key handler. That macOS hands dudan these keys takes a real key press to see. */
    private fun ComposeUiTest.pressShiftU(modifier: Key) {
        composer().performClick().performKeyInput { withKeyDown(modifier) { withKeyDown(Key.ShiftLeft) { pressKey(Key.U) } } }
        waitForIdle()
    }

    /** Waits for the readings and then a moment longer, so that one too many shows. */
    private fun ComposeUiTest.waitForSaid(vararg texts: String) {
        runCatching { waitUntil(timeoutMillis = 10_000) { speaker.said.size >= texts.size } }
        runCatching { waitUntil(timeoutMillis = 500) { speaker.said.size > texts.size } }
        assertEquals(texts.toList(), speaker.said.map { it.text })
    }

    @Test
    fun theVoicesPageOffersBothVoicesAndRemembersAutomaticReading() = runDesktopComposeUiTest(width = 1180, height = 900) {
        setContent {
            val settings by vm.settings.collectAsState()
            DudanSurface(vm, OverlayHost()) { SettingsScreen(vm, settings, onBack = {}) }
        }
        waitForText("Voices")
        onNodeWithText("Voices").performClick()
        waitForText("Kokoro · 350 MB")
        waitForText("Supertonic · 401 MB")
        assertEquals(2, onAllNodesWithText("Download").fetchSemanticsNodes().size)
        shot("read-aloud-mac-voices")
        onNodeWithText("Read new replies aloud").performClick()
        waitUntil(timeoutMillis = 5_000) { vm.prefs.value.readAloud }
        assertTrue(DesktopSettings(store.dir).prefs.value.readAloud)
    }

    @Test
    fun theSpeakerUnderAReplyReadsItInItsLanguageAndStops() = app {
        speaker.install()
        runOnIdle { vm.openSession("work") }
        waitForText(plan)
        fun speakers() = onAllNodesWithContentDescription("Read aloud")
        assertEquals(2, speakers().fetchSemanticsNodes().size)

        speakers().onFirst().performClick()
        waitForIdle()
        assertEquals(Said(Engine.Kokoro, Kokoro.DEFAULT, "en", plan), speaker.said.last())
        onNodeWithContentDescription("Stop reading").performClick()
        waitForIdle()
        assertNull(vm.speaker.speakingId.value)

        // Another reply takes over from the one being read; the button comes back once it's done.
        speakers().onFirst().performClick()
        speakers().onLast().performClick()
        waitForIdle()
        assertEquals(Said(Engine.Supertonic, Supertonic.DEFAULT, "nl", agenda), speaker.said.last())
        onNodeWithContentDescription("Stop reading").assertExists()
        runOnIdle { speaker.end(Outcome.Done) }
        waitForIdle()
        assertEquals(2, speakers().fetchSemanticsNodes().size)
        assertEquals(3, speaker.said.size)

        speakers().onFirst().performClick()
        runOnIdle { speaker.end(Outcome.Failed) }
        waitForText("Reading aloud stopped with an error.")
    }

    /** macOS ignored a saved "Read new replies aloud" until now. It's silent until there's a voice, and says once which one. */
    @Test
    fun aSavedAutomaticReadingWaitsForAVoiceAndThenReadsEachReplyOnce() {
        runBlocking { store.setReadAloud(true) }
        app {
            ask("What's the plan?")
            waitForText(plan)
            waitForText("Reading English aloud takes the Kokoro voice, 350 MB, downloaded once.")
            assertEquals(emptyList<Said>(), speaker.said)

            // This voice has nothing to fetch, so Download is done at once and the reply that waited is read.
            onNodeWithText("Download").performClick()
            waitForSaid(plan)
            ask("And the meeting?")
            waitForText(calendar)
            waitForSaid(plan, calendar)
        }
    }

    /** The newer reply takes over from the one being read, as with the speaker button. */
    @Test
    fun aSecondQuestionBeforeTheFirstAnswerStartsEachReadingOnceAndInOrder() {
        runBlocking { store.setReadAloud(true) }
        speaker.install()
        answering = CountDownLatch(1)
        app {
            ask("What's the plan?")
            waitUntil(timeoutMillis = 5_000) { runs.get() == 1 }
            ask("And the meeting?", button = "Queue this message for later")
            answering.countDown()
            waitForText(calendar)
            waitForSaid(plan, calendar)
        }
    }

    @Test
    fun commandShiftUReadsTheLatestReplyAndStops() = app {
        speaker.install()
        store.useShortcuts(HostOs.MacOS)
        runOnIdle { vm.openSession("work") }
        waitForText(plan)
        pressShiftU(Key.CtrlLeft)
        waitForSaid()

        pressShiftU(Key.MetaLeft)
        waitForSaid(agenda)
        assertEquals(Engine.Supertonic, speaker.said.single().engine)
        onNodeWithContentDescription("Stop reading").assertExists()
        pressShiftU(Key.MetaLeft)
        assertNull(vm.speaker.speakingId.value)
        waitForSaid(agenda)
    }

    @Test
    fun aQuickQuestionHasTheSpeakerToo() = quickQuestion {
        onNodeWithContentDescription("Read aloud").performClick()
        waitForSaid(plan)
        onNodeWithContentDescription("Stop reading").assertExists()
    }

    @Test
    fun commandShiftUReadsAQuickAnswerAndStops() = quickQuestion {
        store.useShortcuts(HostOs.MacOS)
        pressShiftU(Key.CtrlLeft)
        waitForSaid()
        pressShiftU(Key.MetaLeft)
        waitForSaid(plan)
        onNodeWithContentDescription("Stop reading").assertExists()
        pressShiftU(Key.MetaLeft)
        assertNull(vm.speaker.speakingId.value)
        waitForSaid(plan)
    }

    /** A Mac where Shift+Cmd+U was given to Settings while dudan couldn't read aloud there, so the keys were free. */
    @Test
    fun keysSavedBeforeAMacReadAloudStayWithTheirAction() {
        val file = File(store.dir, "settings.json")
        fun saved() = Json.parseToJsonElement(file.readText()).jsonObject.getValue("shortcuts").jsonObject.mapValues { it.value.jsonPrimitive.content }
        val before = MainViewModel(store, scope, PlatformFeatures.of(HostOs.Other))
        val default = store.prefs.value.shortcut(ShortcutAction.OpenSettings)
        SwingUtilities.invokeAndWait {
            before.startRecording(ShortcutAction.OpenSettings)
            before.record(KeyEvent.VK_U, ctrl = false, alt = false, shift = true, meta = true, os = HostOs.MacOS)
        }
        assertNull(before.recordingProblem)
        val until = System.currentTimeMillis() + 5_000
        while (store.prefs.value.shortcut(ShortcutAction.OpenSettings) == default && System.currentTimeMillis() < until) Thread.sleep(10)
        val kept = saved()
        assertEquals(mapOf("settings" to "Shift+Cmd+U"), kept)

        app {
            speaker.install()
            store.useShortcuts(HostOs.MacOS, kept)
            assertNull(vm.prefs.value.shortcut(ShortcutAction.ReadAloud))
            runOnIdle { vm.openSession("work") }
            waitForText(plan)
            pressShiftU(Key.MetaLeft)
            assertEquals(Screen.Settings, vm.screen)
            assertNull(vm.speaker.speakingId.value)
            waitForSaid()
            assertEquals(kept, saved())
        }
    }

    private data class Said(val engine: Engine, val voice: String, val language: String, val text: String)

    private class SilentSpeaker(root: File, scope: CoroutineScope) : DesktopSpeaker(
        voice(root, scope, Kokoro.MODEL), voice(root, scope, Supertonic.MODEL), { Kokoro.DEFAULT }, { Supertonic.DEFAULT }, "en",
    ) {
        val said = CopyOnWriteArrayList<Said>()
        private var onDone: (Outcome) -> Unit = {}

        override fun play(engine: Engine, text: String, voice: String, language: String, onDone: (Outcome) -> Unit): Boolean {
            said += Said(engine, voice, language, text)
            this.onDone = onDone
            return true
        }

        fun end(outcome: Outcome) = onDone(outcome)

        /** Both voices in, as after their downloads. */
        fun install() = listOf(kokoro, supertonic).forEach { model ->
            model.download()
            val until = System.currentTimeMillis() + 5_000
            while (!model.isReady && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(model.isReady)
        }

        private companion object {
            /** A voice as big as the real one to read about, with no files to fetch. */
            fun voice(root: File, scope: CoroutineScope, real: ModelSpec) =
                ModelStore(root, OkHttpClient(), scope, ModelSpec(real.folder, real.name, url = null, sizeBytes = real.sizeBytes, required = emptyList()))
        }
    }
}
