package nl.bartvandermeeren.dudan.desktop

import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.awt.event.KeyEvent
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.Locale
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.platform.PlatformFeatures
import nl.bartvandermeeren.dudan.ui.DudanSurface
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.chat.ChatPane
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.desktop.res.Res
import nl.bartvandermeeren.dudan.desktop.res.desktop_read_aloud_summary
import nl.bartvandermeeren.dudan.desktop.res.desktop_read_aloud_summary_plain
import nl.bartvandermeeren.dudan.ui.extras.PreferencePage
import nl.bartvandermeeren.dudan.ui.extras.SearchScreen
import nl.bartvandermeeren.dudan.ui.settings.SettingsScreen
import nl.bartvandermeeren.dudan.ui.settings.ShortcutsSection
import nl.bartvandermeeren.dudan.live.CallAction
import nl.bartvandermeeren.dudan.live.CallSettings
import nl.bartvandermeeren.dudan.live.knownCall
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * What a Mac and any other system leave out, each time beside Windows, where it's all there. The profile has
 * no key: nothing here depends on how this system keeps a secret.
 */
@OptIn(ExperimentalTestApi::class)
class PlatformFeaturesTest {
    private val windows = PlatformFeatures.of(HostOs.Windows)
    private val mac = PlatformFeatures.of(HostOs.MacOS)
    private val other = PlatformFeatures.of(HostOs.Other)
    private val profile = Files.createTempDirectory("dudan-features").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store = DesktopSettings(profile)
    private val locale = Locale.getDefault()

    @Before
    fun setUp() = Locale.setDefault(Locale.US)

    @After
    fun cleanUp() {
        scope.cancel()
        profile.deleteRecursively()
        Locale.setDefault(locale)
    }

    /** Draws [content] with each system's features. What only Windows has is "offered"; a Mac reads aloud too, so that goes by the features. */
    private fun onEach(content: ComposeUiTest.(vm: MainViewModel, offered: Boolean) -> Unit) = listOf(windows, mac, other).forEach { features ->
        runDesktopComposeUiTest(width = 1180, height = 900) { content(MainViewModel(store, scope, features), features == windows) }
    }

    private fun ComposeUiTest.assertOffered(text: String, offered: Boolean) =
        assertEquals(text, offered, onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty())

    @Test
    fun onlyWindowsHasLiveTheVoiceInboxScreenReplayAndCallsAndAMacReadsAloudToo() {
        assertEquals(PlatformFeatures(live = true, readAloud = true, voiceInbox = true, screenReplay = true, calls = true), windows)
        val none = PlatformFeatures(live = false, readAloud = false, voiceInbox = false, screenReplay = false, calls = false)
        assertEquals(none.copy(readAloud = true), mac)
        assertEquals(none, other)
    }

    @Test
    fun settingsAndItsShortcutsLeaveThemOut() = onEach { vm, offered ->
        setContent {
            val settings by vm.settings.collectAsState()
            DudanSurface(vm, OverlayHost()) { SettingsScreen(vm, settings, onBack = {}) }
        }
        waitForText("Keyboard shortcuts")
        assertOffered("Dudan Live", offered)
        assertOffered("Voices", vm.features.readAloud)
        assertOffered("Voice and shortcuts", vm.features.readAloud)
        onNodeWithText("Keyboard shortcuts").performClick()
        waitForText("Reset all")
        assertOffered("Settle or reopen this chat", true)
        assertOffered("Read the latest reply aloud, or stop", vm.features.readAloud)
    }

    @Test
    fun searchFindsNoPageForThem() = onEach { vm, offered ->
        vm.browseTargets.activeQuery = "voice"
        setContent { DudanSurface(vm, OverlayHost()) { SearchScreen(vm, onBack = {}) } }
        waitForIdle()
        assertOffered("Dudan Live", offered)
        assertOffered("Voices", vm.features.readAloud)
        // Beside the Voices page it's in the group "Voice and shortcuts".
        assertOffered("Keyboard shortcuts", vm.features.readAloud)
        vm.browseTargets.activeQuery = "keyboard"
        waitForText("Keyboard shortcuts")
    }

    @Test
    fun aChatHasNoLiveButtonAndNoSpeakerUnderAReply() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                if (request.requestUrl!!.encodedPath != "/api/sessions/work/messages") "{}"
                else """{"session_id":"work","data":[{"id":1,"role":"user","content":"Prepare the schedule"},{"id":2,"role":"assistant","content":"Here is the draft."}]}""",
            )
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            runBlocking { store.saveSetup(server.url("/").toString(), "", "Alex", "Nova") }
            onEach { vm, offered ->
                setContent {
                    val settings by vm.settings.collectAsState()
                    DudanSurface(vm, OverlayHost()) {
                        ChatPane(vm, settings, dockedPanel = null, onMenu = {}, actions = ChatHostActions({}, {})) { _, _ -> }
                    }
                }
                runOnIdle { vm.openSession("work") }
                waitForText("Here is the draft.")
                onNodeWithContentDescription("Copy").assertExists()
                fun shown(label: String) = onAllNodes(hasContentDescription(label)).fetchSemanticsNodes().isNotEmpty()
                assertEquals(vm.features.readAloud, shown("Read aloud"))
                assertEquals(offered, shown("Set up Live"))
            }
        } finally {
            server.shutdown()
        }
    }

    /** The reply comes in while the profile says to read replies aloud, which on Windows and a Mac would offer to download a voice. */
    @Test
    fun aQuickQuestionIsAnsweredWithoutReadingItAloud() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/api/sessions" && request.method == "POST" -> MockResponse().setResponseCode(201)
                        .setBody("""{"session":{"id":${Json.parseToJsonElement(request.body.readUtf8()).jsonObject["id"]}}}""")
                    path == "/v1/runs" -> MockResponse().setBody("""{"run_id":"run-1","status":"started"}""")
                    path == "/v1/runs/run-1/events" -> MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("event: run.completed\ndata: {\"output\":\"Tuesday at ten.\"}\n\n")
                    else -> MockResponse().setBody("""{"data":[]}""")
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            runBlocking {
                store.saveSetup(server.url("/").toString(), "demo-only", "Alex", "Nova")
                store.setReadAloud(true)
            }
            runDesktopComposeUiTest(width = 760, height = 640) {
                val vm = MainViewModel(store, scope, other)
                // newQuestion, not open: open grabs the real screen.
                val quick = QuickAsk(vm, scope).apply { newQuestion() }
                setContent { QuickAskCard(quick, vm, OverlayHost(), onOpenInApp = {}) }
                runOnIdle {
                    vm.quickOnScreen.value = quick.sessionId
                    quick.text = "When do we meet?"
                    quick.send()
                }
                waitForText("Tuesday at ten.")
                waitUntil(timeoutMillis = 5_000) { vm.engine.completedTurns.value != null }
                waitForIdle()
                onNodeWithContentDescription("Copy").assertExists()
                onNodeWithContentDescription("Read aloud").assertDoesNotExist()
                assertNull(vm.quickNotice.value)
                assertNull(vm.speaker.speakingId.value)
            }
        } finally {
            server.shutdown()
        }
    }

    /** With a profile folder of its own, as tests and DUDAN_HOME have, a Mac does get a folder for the inbox. */
    @Test
    fun theVoiceInboxIsOnlyReadWhereAVoiceAppWritesIt() {
        assertNotNull(VoiceInbox.directory(windows))
        assertNull(VoiceInbox.directory(mac))
    }

    @Test
    fun theTrayMenuWithoutLiveHasNoRowsForIt() = runDesktopComposeUiTest(width = 410, height = 320) {
        setContent { DudanTheme { TrayMenu(quickKeys = null, onOpen = {}, onQuickAsk = {}, onQuit = {}) } }
        waitForText("Quit dudan")
        onNodeWithText("Dudan Live", substring = true).assertDoesNotExist()
    }

    @Test
    fun theKeysForReadingAloudAreLeftAlone() {
        store.useShortcuts(HostOs.Windows)
        fun pressed(features: PlatformFeatures) = MainViewModel(store, scope, features).run {
            shortcutFor(KeyEvent.VK_U, ctrl = true, alt = false, shift = true) to shortcutFor(KeyEvent.VK_N, ctrl = true, alt = false, shift = false)
        }
        assertEquals(ShortcutAction.ReadAloud to ShortcutAction.NewChat, pressed(windows))
        assertEquals(null to ShortcutAction.NewChat, pressed(other))
    }

    /** Its row is the only place to free them, so without one they can't be taken either. */
    @Test
    fun theKeysForReadingAloudAreFreeForAnotherShortcut() = onEach { vm, _ ->
        store.useShortcuts(HostOs.Windows)
        val keys = KeyCombo(ShortcutKey.U, ctrl = true, shift = true)
        setContent { DudanSurface(vm, OverlayHost()) { ShortcutsSection(vm, vm.settings.value, shortcutTaken = false) } }
        waitForText("Reset all")
        runOnIdle {
            vm.startRecording(ShortcutAction.SettleChat)
            vm.record(KeyEvent.VK_U, ctrl = true, alt = false, shift = true)
        }
        if (vm.features.readAloud) {
            assertEquals(ShortcutProblem.InUse to keys, vm.recordingProblem)
            waitForText("Read the latest reply aloud, or stop", substring = true)
        } else {
            waitUntil(timeoutMillis = 5_000) { vm.prefs.value.shortcut(ShortcutAction.SettleChat) == keys }
            assertNull(vm.recording)
        }
        runOnIdle { vm.stopRecording() }
    }

    /** Switching Live off leaves its "Off" behind, so an empty status means nothing here ever listened to its settings. */
    @Test
    fun liveIsNotStartedNotEvenForAProfileThatHasItOn() {
        fun MainViewModel.status(): String {
            repeat(3) { SwingUtilities.invokeAndWait {} }
            return live.state.value.statusText
        }
        // Settings of its own: on a PC it would start the real Live helper once the shared ones have Live on.
        assertEquals("Off", MainViewModel(DesktopSettings(File(profile, "windows")), scope, windows).status())
        runBlocking { store.setLivePrefs { it.copy(enabled = true) } }
        val vm = MainViewModel(store, scope, mac)
        assertEquals("", vm.status())
        assertEquals(true, vm.prefs.value.live.enabled)
        runBlocking { store.setLivePrefs { it.copy(enabled = false) } }
        assertEquals("", vm.status())
    }

    @Test
    fun aSavedReadAloudReadsNothingAndOffersNoDownload() {
        runBlocking { store.setReadAloud(true) }
        val vm = MainViewModel(store, scope, other)
        SwingUtilities.invokeAndWait { vm.toggleSpeak("reply", "Here is the draft of your schedule.") }
        assertNull(vm.speaker.speakingId.value)
        assertNull(runBlocking { withTimeoutOrNull(300) { vm.notices.first() } })
    }

    /**
     * A Booper connection that offers calls, with this connection's approval saved as a profile from Windows has it.
     * On Windows the phone, its settings and its shortcut row are there; on a Mac nothing, and the server is never asked.
     */
    @Test
    fun callsAreNeitherShownNorAskedFor() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                // The same address tells the rest of dudan what the server can do. Only the question about calls says no-store.
                if (path == "/v1/capabilities" && request.getHeader("Cache-Control") == "no-store") asked += path
                return MockResponse().setBody(
                    if (path == "/v1/capabilities") """{"features":{"live":{"version":1,"transport":"webrtc","agent":"Clark","voices":["marin"]}}}"""
                    else """{"data":[]}""",
                )
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val booper = DesktopSettings(File(profile, "booper"))
        try {
            runBlocking {
                booper.saveSetup(server.url("/").toString(), "demo-only", "Alex", "Clark", Harness.Booper)
                booper.setCallApproval(booper.current().server.placementAccount(), true)
            }
            listOf(windows, mac).forEach { features ->
                asked.clear()
                val offered = features == windows
                runDesktopComposeUiTest(width = 1180, height = 900) {
                    val vm = MainViewModel(booper, scope, features)
                    setContent {
                        val settings by vm.settings.collectAsState()
                        DudanSurface(vm, OverlayHost()) {
                            Column {
                                Text(if (knownCall(vm) != null) "Calls offered" else "No calls")
                                CallAction(vm)
                                CallSettings(vm, settings)
                                ShortcutsSection(vm, settings, shortcutTaken = false)
                            }
                        }
                    }
                    waitForText("Reset all")
                    if (offered) {
                        waitForText("Calls offered")
                        waitForText("Ask again before each Live call")
                        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasContentDescription("Call Clark")).fetchSemanticsNodes().isNotEmpty() }
                    } else {
                        // Long enough for a request to reach the server, had one been made.
                        Thread.sleep(500)
                        waitForIdle()
                        assertOffered("No calls", true)
                        assertOffered("Ask again before each Live call", false)
                        onNodeWithContentDescription("Call Clark").assertDoesNotExist()
                    }
                    assertOffered("Start Live call", offered)
                    assertEquals(offered, ShortcutAction.Call in vm.shortcutActions)
                }
                assertEquals(features.toString(), offered, asked.isNotEmpty())
            }
            assertEquals("the approval stays saved", true, booper.prefs.value.callApprovals.isNotEmpty())
        } finally {
            server.shutdown()
        }
    }

    /**
     * The Voices page itself, for a Booper connection that offers calls and whose approval came from Windows:
     * a Mac shows reading aloud there and nothing about calls, and never asks the server about them. The page's
     * summary is only in Search, so [theVoicesPageMentionsCallsOnlyWhereThereAreCalls] checks that one.
     */
    @Test
    fun aMacsVoicesPageOnlyReadsAloud() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                if (path == "/v1/capabilities" && request.getHeader("Cache-Control") == "no-store") asked += path
                return MockResponse().setBody(
                    if (path == "/v1/capabilities") """{"features":{"live":{"version":1,"transport":"webrtc","agent":"Clark","voices":["marin"]}}}"""
                    else """{"data":[]}""",
                )
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val booper = DesktopSettings(File(profile, "booper-voices"))
        try {
            runBlocking {
                booper.saveSetup(server.url("/").toString(), "demo-only", "Alex", "Clark", Harness.Booper)
                booper.setCallApproval(booper.current().server.placementAccount(), true)
            }
            listOf(windows, mac).forEach { features ->
                asked.clear()
                val calls = features == windows
                runDesktopComposeUiTest(width = 1180, height = 900) {
                    val vm = MainViewModel(booper, scope, features)
                    setContent {
                        val settings by vm.settings.collectAsState()
                        DudanSurface(vm, OverlayHost()) { SettingsScreen(vm, settings, onBack = {}) }
                    }
                    waitForText("Voices")
                    onNodeWithText("Voices").performClick()
                    waitForText("Read new replies aloud")
                    // The approval, and the two choices the server's answer brings: call_voice and speech_language.
                    val call = listOf("Ask again before each Live call", "Live voice", "Speech language")
                    if (calls) {
                        call.forEach { waitForText(it) }
                    } else {
                        // Long enough for a request to reach the server, had one been made.
                        Thread.sleep(500)
                        waitForIdle()
                        call.forEach { assertOffered(it, false) }
                    }
                }
                assertEquals(features.toString(), calls, asked.isNotEmpty())
            }
            assertEquals("the approval stays saved", true, booper.prefs.value.callApprovals.isNotEmpty())
        } finally {
            server.shutdown()
        }
    }

    /** The voices page says it holds calls only where there are calls: a Mac reads aloud there, and that's all it says. */
    @Test
    fun theVoicesPageMentionsCallsOnlyWhereThereAreCalls() {
        assertEquals(Res.string.desktop_read_aloud_summary, PreferencePage.Voices.summary(windows))
        assertEquals(Res.string.desktop_read_aloud_summary_plain, PreferencePage.Voices.summary(mac))
        assertEquals(Res.string.desktop_read_aloud_summary_plain, PreferencePage.Voices.summary(windows.copy(calls = false)))
        onEach { vm, offered ->
            vm.browseTargets.activeQuery = "voices"
            setContent { DudanSurface(vm, OverlayHost()) { SearchScreen(vm, onBack = {}) } }
            waitForIdle()
            assertOffered("Calls and reading aloud", offered)
            assertOffered("Reading aloud", vm.features.readAloud && !vm.features.calls)
        }
    }
}
