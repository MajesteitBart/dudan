package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.awt.image.BufferedImage
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.desktop.secrets.FakeStore
import nl.bartvandermeeren.dudan.desktop.secrets.Keychain
import nl.bartvandermeeren.dudan.desktop.secrets.SecretProtector
import nl.bartvandermeeren.dudan.desktop.secrets.StoreError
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What Setup and Quick Ask show while the login keychain stays closed, and that only Try again asks for it again. */
@OptIn(ExperimentalTestApi::class)
class KeychainNoticeTest {
    @get:Rule val folder = TemporaryFolder()
    private val store = FakeStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val locale: Locale = Locale.getDefault()
    private val server = mock()
    private val elsewhere = mock()
    /** The one key both servers let in. */
    @Volatile private var accepted = "sk-saved"
    private val refuse: (String) -> Unit = { throw StoreError.of(-128) }

    private fun mock() = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.getHeader("Authorization") != "Bearer $accepted") MockResponse().setResponseCode(401).setBody("""{"error": {"message": "Invalid API key"}}""")
                else MockResponse().setBody("""{"model": "test-model"}""")
        }
    }

    private val MockWebServer.address get() = HermesApi.normalizeBaseUrl(url("/").toString())

    @Before
    fun english() = Locale.setDefault(Locale.US)

    @After
    fun cleanUp() {
        Locale.setDefault(locale)
        scope.cancel()
        server.shutdown()
        elsewhere.shutdown()
    }

    private fun start() = DesktopSettings(folder.root, Keychain(folder.root, store))

    private fun saveOne() {
        runBlocking { start().saveSetup(server.address, "sk-saved", "Bart", "Clark") }
        store.calls.clear()
    }

    /** Every address and API key the rest of dudan gets to see. */
    private fun shown(settings: DesktopSettings): List<Pair<String, String>> = CopyOnWriteArrayList<Pair<String, String>>().also { all ->
        scope.launch(Dispatchers.Unconfined) { settings.flow.collect { all += it.serverUrl to it.apiKey } }
    }

    /** A form field that can't be changed, by the label above it. */
    private fun ComposeUiTest.locked(label: String) = onNode(hasContentDescription(label) and !hasSetTextAction())

    /** Makes the keychain wait as a macOS dialog does, until the returned answer is called. */
    private fun hold(wait: (() -> Unit) -> Unit): () -> Unit {
        val answered = CountDownLatch(1)
        wait { answered.await(10, TimeUnit.SECONDS) }
        return answered::countDown
    }

    private fun ComposeUiTest.show(settings: DesktopSettings) {
        val vm = MainViewModel(settings, scope)
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions(onPickImages = {}, onScreenshot = {}), shortcutTaken = false) }
    }

    @Test
    fun aRefusedStartShowsTheSavedConnectionUntilTryAgain() {
        saveOne()
        store.onGet = refuse
        val settings = start()
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            waitForText("macOS didn't let dudan use the login keychain")
            waitForText("Try again brings your saved connection back.")
            shot("keychain-refused")

            // From here on macOS would allow it, but only Try again asks.
            store.onGet = {}
            onAllNodes(hasSetTextAction()).assertCountEquals(0)
            onNodeWithText("Hermes").assertIsNotEnabled()
            onNodeWithText("Connect").assertDoesNotExist()
            locked("Server URL").performClick()
            locked("Server URL").performKeyInput { pressKey(Key.Backspace); pressKey(Key.Enter) }
            waitForIdle()
            locked("Server URL").assertTextContains(server.address)
            locked("API key").assertTextContains("")
            locked("Your name").assertTextContains("Bart")
            locked("Assistant name").assertTextContains("Clark")
            assertEquals(listOf("get"), store.calls)
            assertEquals(0, server.requestCount)

            store.onGet = refuse
            onNodeWithText("Try again").performClick()
            waitUntil { store.calls.size == 2 }
            waitForText("macOS didn't let dudan use the login keychain")

            // Another failure than a refusal says which.
            store.onGet = { throw StoreError.of(-25291) }
            onNodeWithText("Try again").performClick()
            waitForText("dudan can't use the login keychain right now, so it can't read or save your API key (error -25291). Try again brings your saved connection back.")
            locked("Server URL").assertTextContains(server.address)
            onNodeWithText("Connect").assertDoesNotExist()

            store.onGet = {}
            onNodeWithText("Try again").performClick()
            waitUntil { settings.current().isConfigured }
            waitUntil { onAllNodes(hasContentDescription("API key")).fetchSemanticsNodes().isEmpty() }
        }
        assertEquals("sk-saved", settings.current().apiKey)
        assertEquals("Bart", settings.current().userName)
        assertEquals("sk-saved", start().current().apiKey)
    }

    @Test
    fun theFormStaysLockedWhileMacOsAsks() {
        saveOne()
        store.onGet = refuse
        val settings = start()
        val shown = shown(settings)
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            val answer = hold { store.onGet = { _ -> it() } }
            onNodeWithText("Try again").performClick()
            waitUntil { store.calls.size == 2 }
            onAllNodes(hasSetTextAction()).assertCountEquals(0)
            runBlocking { settings.setTextScale(1.1f) }
            waitForIdle()
            answer()
            waitUntil { settings.current().isConfigured }
            waitUntil { onAllNodes(hasContentDescription("API key")).fetchSemanticsNodes().isEmpty() }
        }
        assertEquals("one question", 2, store.calls.size)
        assertEquals("the saved connection, once", listOf(server.address to "", server.address to "sk-saved"), shown)
        assertEquals(1.1f, start().prefs.value.textScale)
    }

    @Test
    fun aLostKeyIsToldAtStartAndMadeAnewOnlyForAKeyThatWorks() {
        saveOne()
        store.items.clear()
        val saved = File(folder.root, "settings.json").readText()
        val settings = start()
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            waitForText("dudan can't find its key in the login keychain")
            onNodeWithText("Try again brings", substring = true).assertDoesNotExist()
            onNodeWithText("Try again").assertDoesNotExist()
            field("Server URL").performTextReplacement(elsewhere.address)
            field("API key").performTextReplacement("sk-new")
            field("Your name").performTextReplacement("Someone")
            onNodeWithText("Connect").performClick()
            waitForText("Couldn't connect")
            val asked = elsewhere.takeRequest()
            assertEquals("GET /v1/capabilities", "${asked.method} ${asked.path}")
            assertEquals("Bearer sk-new", asked.getHeader("Authorization"))
            assertEquals("the server didn't accept the key, so nothing was made", listOf("get"), store.calls)
            assertEquals(saved, File(folder.root, "settings.json").readText())

            accepted = "sk-new"
            onNodeWithText("Connect").performClick()
            waitUntil { settings.current().isConfigured }
        }
        assertEquals(listOf(elsewhere.address, "sk-new", "Someone"), start().current().run { listOf(serverUrl, apiKey, userName) })
    }

    @Test
    fun tryAgainAfterARefusedNewKeyLeavesTheFormToConnect() {
        saveOne()
        val items = store.items.toMap()
        store.items.clear()
        accepted = "sk-new"
        val settings = start()
        val shown = shown(settings)
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            waitForText("dudan can't find its key in the login keychain")
            onNodeWithText("Hermes").performClick()
            field("Server URL").performTextReplacement(elsewhere.address)
            field("API key").performTextReplacement("sk-new")
            store.onSet = refuse
            onNodeWithText("Connect").performClick()

            fun stillTheNewOne(name: String) {
                onNodeWithText("Try again brings", substring = true).assertDoesNotExist()
                onNodeWithText("Connect to Hermes").assertExists()
                field("Server URL").assertTextContains(elsewhere.address)
                field("API key").assertTextContains("sk-new".replace(Regex("."), "\u2022"))
                field("Your name").assertTextContains(name)
                assertFalse(settings.current().isConfigured)
            }
            waitForText("macOS didn't let dudan use the login keychain")
            field("Your name").performTextReplacement("Someone")
            stillTheNewOne("Someone")
            shot("keychain-refused-new-key")

            // The old item is back. First macOS refuses that one too, then it doesn't.
            store.items += items
            store.onSet = {}
            store.onGet = refuse
            onNodeWithText("Try again").performClick()
            waitUntil { store.calls == listOf("get", "set", "get") }
            waitForText("macOS didn't let dudan use the login keychain")
            stillTheNewOne("Someone")
            store.onGet = {}
            onNodeWithText("Try again").performClick()
            waitUntil { onAllNodesWithText("login keychain", substring = true).fetchSemanticsNodes().isEmpty() && !onAllNodesWithText("Connect").fetchSemanticsNodes().isEmpty() }
            assertTrue(settings.secrets.isOpen(SecretProtector.PROFILE_LABEL))
            stillTheNewOne("Someone")
            field("Your name").performTextReplacement("Someone else")
            stillTheNewOne("Someone else")
            assertEquals("nothing comes up by itself", listOf(server.address to ""), shown)

            onNodeWithText("Connect").performClick()
            waitUntil { settings.current().isConfigured }
            waitForIdle()
        }
        assertEquals(listOf(server.address to "", elsewhere.address to "sk-new"), shown)
        assertEquals("the old server hears nothing", 0, server.requestCount)
        assertEquals("no key made over the one that came back", items.keys, store.items.keys)
        val again = start().current()
        assertEquals(listOf(elsewhere.address, "sk-new", "Someone else"), again.run { listOf(serverUrl, apiKey, userName) })
        assertEquals("and the old connection is kept beside it", "sk-saved", again.connectionFor(Harness.Booper).key)
    }

    @Test
    fun nobodyIsToldToDeleteTheNewKey() {
        saveOne()
        val account = store.items.keys.single()
        store.items[account] = ByteArray(3)
        accepted = "sk-new"
        val settings = start()
        val shown = shown(settings)
        val advice = "Delete this item in Keychain Access"
        fun ComposeUiTest.fillIn() {
            field("Server URL").performTextReplacement(elsewhere.address)
            field("API key").performTextReplacement("sk-new")
        }
        val blocked = File(folder.root, "settings.json.tmp").apply { mkdir() }
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            waitForText(advice)
            store.items.clear()
            // The form changes while the new key is made, so nothing is saved yet.
            fillIn()
            val answer = hold { store.onSet = { _ -> it() } }
            onNodeWithText("Connect").performClick()
            waitUntil { "set" in store.calls }
            field("Server URL").performTextReplacement("http://typo:1")
            onNodeWithText(advice, substring = true).assertExists()
            answer()
            waitUntil { onAllNodesWithText(advice, substring = true).fetchSemanticsNodes().isEmpty() }
            assertFalse(settings.current().isConfigured)

            // And then it is, but the settings can't be written.
            fillIn()
            onNodeWithText("Connect").performClick()
            waitForText("dudan connected, but couldn't save the connection: ")
            onNodeWithText("Couldn't connect", substring = true).assertDoesNotExist()
            onNodeWithText("login keychain", substring = true).assertDoesNotExist()
            shot("keychain-not-saved")
        }
        askInVain(settings)
        assertEquals("the old connection stays away", listOf(server.address to ""), shown)

        assertTrue(blocked.delete())
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            fillIn()
            onNodeWithText("Connect").performClick()
            waitUntil { settings.current().isConfigured }
        }
        assertEquals(listOf(server.address to "", elsewhere.address to "sk-new"), shown)
        assertEquals("the old server hears nothing", 0, server.requestCount)
        assertEquals("one new key", 1, store.calls.count { it == "set" })
        assertEquals(elsewhere.address to "sk-new", start().current().run { serverUrl to apiKey })
    }

    @Test
    fun theOldConnectionNeverShowsUpWhileAnotherIsSaved() {
        saveOne()
        val items = store.items.toMap()
        store.items.clear()
        val settings = start()
        val shown = shown(settings)
        accepted = "sk-new"
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            waitForText("dudan can't find its key in the login keychain")
            field("Server URL").performTextReplacement(elsewhere.address)
            field("API key").performTextReplacement("sk-new")
            // The item comes back, so the save finds the key of the old connection.
            store.items += items
            val answer = hold { store.onGet = { _ -> it() } }
            onNodeWithText("Connect").performClick()
            waitUntil { store.calls.size == 3 }
            answer()
            waitUntil { settings.current().isConfigured }
            waitForIdle()
        }
        assertEquals(listOf("get", "set", "get"), store.calls)
        assertEquals(listOf(server.address to "", elsewhere.address to "sk-new"), shown)
        assertEquals("the old server hears nothing", 0, server.requestCount)
        assertEquals(elsewhere.address to "sk-new", start().current().run { serverUrl to apiKey })
    }

    @Test
    fun aFormChangedWhileMacOsAsksIsNotSavedAsItWas() {
        val settings = start()
        val shown = shown(settings)
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            field("Server URL").performTextReplacement(server.address)
            field("API key").performTextReplacement("sk-saved")
            val answer = hold { store.onSet = { _ -> it() } }
            onNodeWithText("Connect").performClick()
            waitUntil { store.calls.size == 2 }
            accepted = "sk-second"
            field("API key").performTextReplacement("sk-second")
            answer()
            waitUntil { settings.secrets.isOpen(SecretProtector.PROFILE_LABEL) }
            waitForIdle()
            field("API key").assertTextContains("sk-second".replace(Regex("."), "\u2022"))
            onNodeWithText("Connect").performClick()
            waitUntil { settings.current().isConfigured }
        }
        assertEquals(listOf("" to "", server.address to "sk-second"), shown)
        assertEquals("one key made", listOf("get", "set"), store.calls)
    }

    /** Asks about the screen while [settings] have no connection, and goes to setup from there. */
    private fun askInVain(settings: DesktopSettings, shot: String? = null, back: ComposeUiTest.(QuickAsk, MainViewModel) -> Unit = { _, _ -> }) {
        val vm = MainViewModel(settings, scope)
        var broughtForward = 0
        vm.onLiveBringToFront = { broughtForward++ }
        val quick = QuickAsk(vm, scope, grab = { BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB) })
        val asked = server.requestCount
        runDesktopComposeUiTest(width = 460, height = 360) {
            setContent { QuickAskCard(quick, vm, OverlayHost(), onOpenInApp = {}) }
            runOnIdle { quick.open() }
            waitUntil { quick.screen != null }
            runOnIdle { quick.attachScreen = true; quick.text = "What's on my screen?"; quick.send() }
            waitForText("Connect to Booper")
            onNodeWithText("eychain", substring = true).assertDoesNotExist()
            onNodeWithText("Try again").assertDoesNotExist()
            shot?.let { shot(it) }
            repeat(2) {
                onNodeWithText("Open dudan").performClick()
                waitForIdle()
                assertFalse(quick.visible)
                runOnIdle { quick.open() }
                waitUntil { quick.visible }
                waitForIdle()
                onNodeWithText("Connect to Booper").assertDoesNotExist()
                runOnIdle { quick.send() }
                waitForText("Connect to Booper")
                assertEquals("What's on my screen?", quick.text)
                assertFalse(quick.attachScreen)
            }
            assertEquals(2, broughtForward)
            assertEquals("nothing went out with an empty key", asked, server.requestCount)
            assertTrue(quick.conversation.value.messages.isEmpty())
            back(quick, vm)
        }
    }

    @Test
    fun quickAskNeverSendsWithoutAConnection() {
        askInVain(start())
        saveOne()
        val account = store.items.keys.single()
        val key = store.items.getValue(account)
        store.items.clear()
        askInVain(start())
        store.items[account] = ByteArray(3)
        askInVain(start())
        store.items[account] = key
        store.onGet = { throw StoreError.of(-25291) }
        askInVain(start())
        store.onGet = refuse
        val settings = start()
        askInVain(settings, "keychain-quick-ask") { quick, vm ->
            // Setup got the key back meanwhile.
            store.onGet = {}
            vm.retrySecrets()
            waitUntil { settings.current().isConfigured }
            runOnIdle { quick.send() }
            assertEquals("", quick.text)
            assertEquals("What's on my screen?", quick.conversation.value.messages.first().text)
        }
    }

    @Test
    fun anOpenCardFollowsTheConnectionAndNeverSpeaksOfTheKey() {
        saveOne()
        val account = store.items.keys.single()
        store.items[account] = ByteArray(3)
        val settings = start()
        val vm = MainViewModel(settings, scope)
        val quick = QuickAsk(vm, scope, grab = { null })
        runDesktopComposeUiTest(width = 460, height = 360) {
            setContent { QuickAskCard(quick, vm, OverlayHost(), onOpenInApp = {}) }
            fun onlySaysConnect() {
                waitForIdle()
                onNodeWithText("Connect to Booper").assertExists()
                onNodeWithText("Open dudan").assertExists()
                onNodeWithText("eychain", substring = true).assertDoesNotExist()
                onNodeWithText(account, substring = true).assertDoesNotExist()
            }
            runOnIdle { quick.open(); quick.text = "Is it there yet?"; quick.send() }
            onlySaysConnect()

            // The user deleted the damaged item, and Connect in the main window made a good one.
            store.items.clear()
            runBlocking { assertTrue(settings.openForSave()) }
            onlySaysConnect()

            runBlocking { settings.saveSetup(server.address, "sk-saved", "Bart", "Clark") }
            // At once, not when the notice would have gone by itself.
            waitForIdle()
            onNodeWithText("Connect to Booper").assertDoesNotExist()
            onNodeWithText("Open dudan").assertDoesNotExist()
            assertEquals("Is it there yet?", quick.text)
            runOnIdle { quick.send() }
            assertEquals("Is it there yet?", quick.conversation.value.messages.first().text)
        }
    }

    @Test
    fun tryAgainAlsoSavesWhatWaited() {
        saveOne()
        store.onGet = refuse
        val settings = start()
        val vm = MainViewModel(settings, scope)
        val queue = FollowUpQueue().enqueue("q1", "And then this")
        lateinit var draft: String
        SwingUtilities.invokeAndWait {
            vm.followUps.account = "me"
            draft = vm.followUps.draftKey("chat")!!
            vm.followUps.writeDraft(draft, "Half a sentence")
            vm.followUps.write("chat", queue)
        }
        assertFalse(File(folder.root, "followups.json").exists())
        store.onGet = {}
        runBlocking { vm.retrySecrets().join() }
        // A later start, with nothing left of this one's memory.
        val later = DesktopFollowUpStore(folder.root, start().secrets).apply { account = "me" }
        assertEquals("Half a sentence", later.readDraft(draft))
        assertEquals(queue, later.read("chat"))
        assertEquals("sk-saved", settings.current().apiKey)
    }

    @Test
    fun aKeyThatWasNotSavedIsStillThereToConnectWith() {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        val settings = start()
        val account = Keychain(folder.root, store).account(SecretProtector.PROFILE_LABEL)
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(settings)
            field("Server-URL").performTextReplacement(server.address)
            field("API-sleutel").performTextReplacement("sk-new")
            accepted = "sk-new"
            store.onSet = refuse
            onNodeWithText("Verbinden").performClick()
            waitForText("dudan mag van macOS niet bij je sleutelhanger")
            onNodeWithText("Verbinding mislukt", substring = true).assertDoesNotExist()
            onNodeWithText("Verbinden").assertDoesNotExist()
            shot("keychain-refused-nl")

            // Nothing was saved yet, so there is no connection to bring back and nothing to miss. What was typed stays, and can change.
            onNodeWithText("bewaarde verbinding", substring = true).assertDoesNotExist()
            field("API-sleutel").performClick()
            field("API-sleutel").performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            val answer = hold { store.onGet = { _ -> it() } }
            onNodeWithText("Opnieuw proberen").performClick()
            waitUntil { store.calls.size == 3 }
            field("Je naam").performTextReplacement("Iemand")
            answer()
            waitForText("Verbinden", substring = false)
            onNodeWithText("sleutelhanger", substring = true).assertDoesNotExist()
            field("Server-URL").assertTextContains(server.address)
            assertEquals("Enter did nothing meanwhile", 1, server.requestCount)

            store.items[account] = ByteArray(0)
            store.onSet = {}
            onNodeWithText("Verbinden").performClick()
            waitForText("Verwijder dit onderdeel in Sleutelhangertoegang en maak daarna opnieuw verbinding: ${store.service}, $account")
            onNodeWithText("Opnieuw proberen").assertDoesNotExist()
            shot("keychain-damaged-nl")

            store.items.clear()
            onNodeWithText("Verbinden").performClick()
            waitUntil { settings.current().isConfigured }
        }
        assertEquals("sk-new" to "Iemand", start().current().run { apiKey to userName })
    }

    @Test
    fun aRefusedConnectionIsShownInDutchToo() {
        saveOne()
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        store.onGet = refuse
        runDesktopComposeUiTest(width = 720, height = 860) {
            show(start())
            waitForText("dudan mag van macOS niet bij je sleutelhanger")
            waitForText("Opnieuw proberen brengt je bewaarde verbinding terug.")
            shot("keychain-refused-saved-nl")
        }
    }
}
