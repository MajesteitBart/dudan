package nl.bartvandermeeren.dudan.desktop

import java.awt.desktop.QuitEvent
import java.awt.desktop.QuitResponse
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.live.DecisionGate
import nl.bartvandermeeren.dudan.desktop.live.LiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.live.LiveSessionController
import nl.bartvandermeeren.dudan.desktop.live.LunaTargetSelector
import nl.bartvandermeeren.dudan.desktop.live.SpeechTranscriber
import nl.bartvandermeeren.dudan.desktop.live.StreamingPlanner
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.platform.PlatformFeatures
import nl.bartvandermeeren.dudan.desktop.secrets.SecretProtector
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException
import nl.bartvandermeeren.dudan.desktop.secrets.TestProtector
import nl.bartvandermeeren.dudan.live.DesktopCalls
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.voice.DesktopSpeaker
import nl.bartvandermeeren.dudan.voice.Kokoro
import nl.bartvandermeeren.dudan.voice.ModelSpec
import nl.bartvandermeeren.dudan.voice.ModelStore
import nl.bartvandermeeren.dudan.voice.Supertonic
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Quits as startDesktop() does, on the UI thread, with a profile of its own. */
class QuitTest {
    @get:Rule val limit: Timeout = Timeout.seconds(20)
    private val profile = Files.createTempDirectory("dudan-quit").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val inbox = CoroutineScope(SupervisorJob())
    /** What a save waits for, as it does for a slow disk. */
    @Volatile private var beforeProtect: () -> Unit = {}
    private val settings = DesktopSettings(profile, object : SecretProtector by TestProtector {
        override fun protect(plain: ByteArray, label: String): ByteArray {
            beforeProtect()
            return TestProtector.protect(plain, label)
        }
    })
    private lateinit var vm: MainViewModel
    private val done = CopyOnWriteArrayList<String>()
    private var savedAtRelease: Pair<String, Boolean>? = null
    private val latches = mutableListOf<CountDownLatch>()

    init {
        runBlocking { settings.saveSetup("http://127.0.0.1:1", "test-key", "Alex", "Nova") }
        onUi { vm = MainViewModel(settings, scope).apply { openSession("chat-1") } }
    }

    @After
    fun cleanUp() {
        latches.forEach { it.countDown() } // A test that failed may have left the UI thread waiting.
        scope.cancel()
        inbox.cancel()
        profile.deleteRecursively()
    }

    private fun latch() = CountDownLatch(1).also { latches += it }

    private fun onUi(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    private fun until(what: String, condition: () -> Boolean) = runBlocking {
        runCatching { withTimeout(5_000) { while (!condition()) delay(5) } }.onFailure { throw AssertionError("Still waiting for: $what", it) }
    }

    /** The draft of chat-1, and whether chat-2 is marked as unread, as the next dudan reads them. */
    private fun onDisk(): Pair<String, Boolean> {
        val account = settings.current().server.placementAccount()
        val drafts = DesktopFollowUpStore(profile, TestProtector).also { it.account = account }
        val marks = ChatMarks(profile, CoroutineScope(Dispatchers.Unconfined)).apply { use(account) }
        return drafts.readDraft(drafts.draftKey("chat-1")!!) to marks.current.value.of("chat-2").unread
    }

    private fun step(name: String): () -> Unit = { done += name }

    private fun quit(
        live: LiveSessionController = vm.live,
        removeTray: () -> Unit = step("tray"),
        release: () -> Unit = { savedAtRelease = onDisk(); done += "release" },
        patience: Long = 60_000,
        force: () -> Unit = {},
        call: QuitCall = QuitCall.None,
        flushMarks: suspend () -> Unit = vm.marks::flush,
    ) = quitOnce(vm, inbox, removeTray, release, step("exit"), live, patience, force, call, flushMarks)

    /** A call that is running, and that [hangUp] ends, given [limit] milliseconds. */
    private fun callThat(limit: Long = 60_000, hangUp: suspend () -> Unit) = QuitCall({}, { true }, { done += "hang up"; hangUp() }, scope, limit)

    /** Live as it looks at the screen and listens. [onClose] is what its helper does when it has to end. */
    private inner class ActiveLive(onClose: () -> Unit = {}) {
        val helper = FakeLiveHelper()
        lateinit var speech: TranscriptReplay
        private val http = OkHttpClient.Builder().addInterceptor(Script()).build()
        private val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        val controller = LiveSessionController(
            scope,
            object : LiveHelper by helper {
                override fun close() {
                    onClose()
                    helper.close()
                }
            },
            DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, targetSelector = LunaTargetSelector(http),
            speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        val stopped get() = !controller.conversation.active && speech.closed

        init {
            onUi { controller.applyPrefs(prefs) }
            until("the helper") { controller.state.value.helperRunning }
            onUi { controller.startConversation(allowApiPlanning = true) }
            until("the screen") { controller.conversation.state.value.sharing }
            assertFalse(stopped)
        }
    }

    @Test
    fun everythingStopsOnceHoweverOftenItIsAsked() {
        var closed = 0
        val live = ActiveLive { closed++ }
        val quit = quit(live.controller)
        repeat(2) { onUi(quit) }
        assertEquals(listOf("tray", "release", "exit"), done)
        assertTrue(live.stopped)
        assertEquals(1, closed)
        assertFalse(inbox.isActive)
    }

    @Test
    fun aStepThatThrowsDoesNotKeepDudanOpen() {
        val live = ActiveLive { throw UnsatisfiedLinkError("no helper") }
        onUi(quit(live.controller, removeTray = { error("no tray") }, release = { error("no port") }))
        assertEquals(listOf("exit"), done)
    }

    @Test
    fun aStepThatHangsDoesNotKeepDudanOpen() {
        val forced = latch()
        val stuck = latch()
        SwingUtilities.invokeLater(quit(removeTray = stuck::await, patience = 50, force = forced::countDown))
        assertTrue(forced.await(5, TimeUnit.SECONDS))
        assertEquals(emptyList<String>(), done)
        stuck.countDown()
    }

    /** Typing saves a draft after a quarter of a second, and the marks wait here for a busy disk. The next dudan starts with both. */
    @Test
    fun whatWasJustTypedAndMarkedIsSaved() {
        val busy = latch()
        repeat(maxOf(64, Runtime.getRuntime().availableProcessors())) { scope.launch(Dispatchers.IO) { busy.await() } }
        onUi {
            vm.markUnread("chat-2")
            vm.composerText = "Not sent yet"
            quit(removeTray = { thread { Thread.sleep(300); busy.countDown() } })()
        }
        assertEquals("Not sent yet" to true, savedAtRelease)
        assertEquals(listOf("release", "exit"), done)
    }

    /** Live has the mouse and keyboard, so it can't wait for a save. */
    @Test
    fun aSlowSaveDoesNotHoldUpLive() {
        val live = ActiveLive()
        val saved = latch()
        val saving = latch()
        onUi {
            beforeProtect = { throw SecretStoreException(SecretStoreException.Kind.Unavailable, "not now") }
            vm.composerText = "Not sent yet"
            beforeProtect = { saving.countDown(); saved.await() }
        }
        SwingUtilities.invokeLater(quit(live.controller))
        assertTrue(saving.await(5, TimeUnit.SECONDS))
        until("Live") { live.stopped && !live.helper.isRunning && !inbox.isActive && done == listOf("tray") }
        assertEquals("", onDisk().first)
        saved.countDown()
        until("the exit") { done == listOf("tray", "release", "exit") }
        assertEquals("Not sent yet", savedAtRelease?.first)
    }

    @Test
    fun aSlowHelperDoesNotHoldUpTheSaves() {
        val ended = latch()
        val live = ActiveLive(ended::await)
        onUi {
            vm.markUnread("chat-2")
            vm.composerText = "Not sent yet"
            SwingUtilities.invokeLater(quit(live.controller))
        }
        until("the saves") { onDisk() == "Not sent yet" to true }
        assertTrue(live.stopped && live.helper.isRunning && !inbox.isActive)
        assertEquals(emptyList<String>(), done)
        ended.countDown()
        until("the exit") { done == listOf("tray", "release", "exit") }
    }

    /**
     * The next dudan can start as soon as the profile is free, before this one has ended and run its exit hooks.
     * With a call running the profile is let go later, after the hang-up, and the voice is let go just before it there too.
     */
    @Test
    fun aVoiceThatIsStillLoadingDoesNotLookCrashedToTheNextDudan() {
        fun nextFinds(os: HostOs, calling: Boolean): ModelStore.State {
            val root = File(profile, "voices-$os-$calling")
            fun voice(model: ModelSpec) = ModelStore(root, OkHttpClient(), scope, ModelSpec(model.folder, model.name, url = null, sizeBytes = 0, required = emptyList()), os)
            val installed = voice(Kokoro.MODEL).dir.apply { mkdirs() }
            File(installed, ".complete").writeText(Kokoro.MODEL.name)
            val speaker = DesktopSpeaker(voice(Kokoro.MODEL), voice(Supertonic.MODEL), { Kokoro.DEFAULT }, { Supertonic.DEFAULT }, "en")
            val started = latch()
            val loading = latch()
            val load = thread(isDaemon = true) { speaker.kokoro.guardLoad { started.countDown(); loading.await() } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val found = AtomicReference<ModelStore.State>()
            val call = QuitCall({}, { calling }, { delay(50) }, scope, limit = 60_000)
            onUi {
                val vm = MainViewModel(settings, scope, ScreenReplay, PlatformFeatures.of(os), speaker)
                quitOnce(vm, inbox, {}, { found.set(voice(Kokoro.MODEL).state.value) }, {}, patience = 60_000, force = {}, call = call)()
            }
            until("the release") { found.get() != null }
            loading.countDown()
            load.join()
            return found.get()
        }
        for (calling in listOf(false, true)) {
            assertEquals("calling: $calling", ModelStore.State.Ready, nextFinds(HostOs.MacOS, calling))
            assertEquals("as before on Windows, calling: $calling", ModelStore.State.Crashed, nextFinds(HostOs.Windows, calling))
        }
    }

    /** Cmd+Q can come while the tray's Quit is still at it. */
    @Test
    fun theSystemsQuitTakesTheSameWayOutAndThenEndsTheProcess() {
        val response = object : QuitResponse {
            override fun performQuit() { done += "performQuit" }
            override fun cancelQuit() { done += "cancelQuit" }
        }
        val handler = quitHandler(quit())
        repeat(2) { onUi { handler.handleQuitRequestWith(QuitEvent(), response) } }
        assertEquals(listOf("tray", "release", "exit", "performQuit", "performQuit"), done)
    }

    /** Part of a hang-up needs the UI thread, so quitting leaves it free until the call has ended. */
    @Test
    fun aRunningCallIsHungUpOnceBeforeDudanEnds() {
        val live = ActiveLive()
        onUi {
            vm.composerText = "Not sent yet"
            val quit = quit(live.controller, call = callThat { delay(100); withContext(Dispatchers.Main) { done += "hung up" } })
            quit()
            quit()
            assertEquals("Live and the tray don't wait for the server", listOf("hang up", "tray"), done)
        }
        until("Live") { live.stopped }
        until("the exit") { done.lastOrNull() == "exit" }
        assertEquals(listOf("hang up", "tray", "hung up", "release", "exit"), done)
        assertEquals("Not sent yet", savedAtRelease?.first)
    }

    @Test
    fun aHangUpThatGetsNoAnswerEndsAtItsLimitWithEverythingSaved() {
        val forced = latch()
        onUi {
            vm.markUnread("chat-2")
            vm.composerText = "Not sent yet"
            quit(force = forced::countDown, call = callThat(limit = 300) { awaitCancellation() })()
        }
        until("the exit") { done.lastOrNull() == "exit" }
        assertEquals(listOf("hang up", "tray", "release", "exit"), done)
        assertEquals("Not sent yet" to true, savedAtRelease)
        assertEquals("it ended by itself", 1L, forced.count)
    }

    /** A hang-up stuck on the UI thread itself still can't keep dudan open: the limit and a margin are all it gets. */
    @Test
    fun aHangUpThatHangsDoesNotKeepDudanOpen() {
        val forced = latch()
        val stuck = latch()
        SwingUtilities.invokeLater(quit(patience = 60_000, force = forced::countDown, call = callThat(limit = 50) { stuck.await() }))
        assertTrue(forced.await(QuitCall.MARGIN_MS + 3_000, TimeUnit.MILLISECONDS))
        stuck.countDown()
    }

    @Test
    fun withoutACallQuittingIsAsBefore() {
        var asked = false
        val idle = QuitCall({}, { false }, { asked = true }, scope, limit = 60_000)
        onUi {
            vm.composerText = "Not sent yet"
            quit(call = idle)()
            assertEquals("all of it before the UI thread is free again", listOf("tray", "release", "exit"), done)
        }
        assertFalse(asked)
        assertEquals("Not sent yet", savedAtRelease?.first)

        val forced = latch()
        val stuck = latch()
        SwingUtilities.invokeLater(quitOnce(vm, inbox, stuck::await, {}, {}, vm.live, patience = 50, force = forced::countDown, call = idle))
        assertTrue("the patience it always had", forced.await(5, TimeUnit.SECONDS))
        stuck.countDown()
    }

    /** As on main, where every quit ran the calls' shutdown: a dial still asking the server never starts a call then. */
    @Test
    fun withoutACallQuittingStillStopsCallsFromStarting() {
        val shown = AtomicInteger()
        // Without a Booper connection a dial only brings the main window up and says there's no call.
        onUi { vm.calls.dial(showMain = { shown.incrementAndGet() }) { "chat-1" } }
        until("a dial before quitting") { shown.get() == 1 }
        onUi {
            quit(call = QuitCall(vm.calls::stopNewCalls, { vm.calls.ongoing }, vm.calls::shutdown, scope))()
            assertEquals("no call, so as before", listOf("tray", "release", "exit"), done)
            vm.calls.dial(showMain = { shown.incrementAndGet() }) { "chat-1" }
        }
        Thread.sleep(300)
        onUi { }
        assertEquals("a dial after quitting does nothing", 1, shown.get())
    }

    /**
     * The same for a dial that began before quitting: the server's answer comes after the quit, and the call it would
     * start never gets its media. Nothing is dialed for real; the server is a fake on this machine.
     */
    @Test
    fun aDialThatIsAnsweredAfterTheQuitStartsNoCall() {
        val asked = latch()
        val answer = latch()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.requestUrl!!.encodedPath != "/v1/capabilities") return MockResponse().setBody("""{"data":[]}""")
                asked.countDown()
                answer.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"features":{"live":{"version":1,"transport":"webrtc","agent":"Nova"}}}""")
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            runBlocking {
                settings.saveSetup("http://127.0.0.1:${server.port}", "test-key", "Alex", "Nova", Harness.Booper)
                settings.setCallApproval(settings.current().server.placementAccount(), true)
            }
            until("the new connection, approved") {
                vm.settings.value.server == settings.current().server && vm.settings.value.server.placementAccount() in vm.prefs.value.callApprovals
            }
            onUi { vm.openSession("chat-1") }
            val media = AtomicInteger()
            val sessions = AtomicInteger()
            val calls = DesktopCalls(vm, scope, OkHttpClient()) { _, _ ->
                media.incrementAndGet()
                throw IllegalStateException("a call got its media after quitting")
            }
            onUi { calls.dial(showMain = {}) { sessions.incrementAndGet(); vm.currentId.value } }
            assertTrue("the dial asks the server", asked.await(5, TimeUnit.SECONDS))
            onUi {
                quit(call = QuitCall(calls::stopNewCalls, { calls.ongoing }, calls::shutdown, scope))()
                assertEquals("no call yet, so as before", listOf("tray", "release", "exit"), done)
            }
            answer.countDown()
            until("the approved dial asks for its chat, as it does just before starting") { sessions.get() == 1 }
            onUi { }
            assertEquals("chat-1", vm.currentId.value)
            assertEquals("the call never got its media", 0, media.get())
            assertEquals(null, calls.current)
            assertFalse(calls.ongoing)
        } finally {
            answer.countDown()
            server.shutdown()
        }
    }

    /** As on main, where the marks were saved after the call had ended: a chat marked while it ends is on disk at release. */
    @Test
    fun marksChangedWhileTheCallEndsAreSavedBeforeRelease() {
        val ended = latch()
        val held = latch()
        val firstSaved = latch()
        val flushes = AtomicInteger()
        val hungUp = AtomicBoolean()
        // What the second save found when it began: whether the hang-up and the first save had both finished.
        val atSecond = AtomicReference<Pair<Boolean, Boolean>>()
        // The second save of the marks is the one after the hang-up; it waits as a slow disk would.
        val flushMarks: suspend () -> Unit = {
            if (flushes.incrementAndGet() == 1) {
                vm.marks.flush()
                firstSaved.countDown()
            } else {
                atSecond.compareAndSet(null, hungUp.get() to (firstSaved.count == 0L))
                withContext(Dispatchers.IO) { held.await() }
                vm.marks.flush()
            }
        }
        val hangUp: suspend () -> Unit = {
            withContext(Dispatchers.IO) { ended.await() }
            hungUp.set(true)
        }
        onUi { quit(call = callThat(hangUp = hangUp), flushMarks = flushMarks)() }
        assertTrue("the first save", firstSaved.await(5, TimeUnit.SECONDS))
        onUi { vm.markUnread("chat-2") }
        ended.countDown()
        // The pair is stored after the count, so wait for the pair itself.
        until("the save after the hang-up") { atSecond.get() != null }
        assertEquals(2, flushes.get())
        assertEquals("the second save began after the hang-up and the first save", true to true, atSecond.get())
        Thread.sleep(300)
        assertEquals("release waits for it", listOf("hang up", "tray"), done)
        held.countDown()
        until("the exit") { done.lastOrNull() == "exit" }
        assertEquals(listOf("hang up", "tray", "release", "exit"), done)
        assertEquals(true, savedAtRelease?.second)
    }
}
