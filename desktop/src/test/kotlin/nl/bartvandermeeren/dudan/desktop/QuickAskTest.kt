package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickAskTest {
    private val dir: File = Files.createTempDirectory("dudan-quick").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @After
    fun cleanUp() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun theShortcutAgainTakesItsPictureWithoutTheLastQuestionOnScreen() {
        val vm = MainViewModel(DesktopSettings(dir), scope)
        // Whether a quick question was on screen at each capture.
        val shownAtGrab = mutableListOf<Boolean>()
        lateinit var quick: QuickAsk
        SwingUtilities.invokeAndWait {
            quick = QuickAsk(vm, scope, grab = { shownAtGrab += quick.visible; null })
            quick.open()
            quick.open()
        }
        val until = System.currentTimeMillis() + 5_000
        while (shownAtGrab.size < 2 && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(listOf(false, false), shownAtGrab)
        SwingUtilities.invokeAndWait { assertTrue(quick.visible) }
    }

    private val settings = DesktopSettings(dir)
    private val vm = MainViewModel(settings, scope)
    private var behind = Color.RED
    private val quick by lazy {
        QuickAsk(vm, scope, grab = { BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB).apply { createGraphics().run { color = behind; fillRect(0, 0, 40, 30); dispose() } } })
    }

    private fun onUi(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    /** Opens the card over a screen of one [color], and waits for its picture. */
    private fun openOver(color: Color) {
        onUi { behind = color; quick.open() }
        val until = System.currentTimeMillis() + 5_000
        while (quick.screen == null && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(color, colorOf(quick.screen!!.dataUrl))
        assertFalse("a picture is never attached by itself", quick.attachScreen)
    }

    private fun colorOf(dataUrl: String): Color {
        val at = Color(ImageIO.read(Base64.getDecoder().decode(dataUrl.substringAfter("base64,")).inputStream()).getRGB(20, 15))
        return listOf(Color.RED, Color.BLUE).minBy { kotlin.math.abs(it.red - at.red) + kotlin.math.abs(it.blue - at.blue) }
    }

    /** Asks about the screen, which without a connection only gets a notice. */
    private fun askAboutScreen(question: String) = onUi { quick.text = question; quick.attachScreen = true; quick.send() }

    private fun connect() = runBlocking { settings.saveSetup("http://127.0.0.1:1", "sk-test", "Bart", "Clark") }

    @Test
    fun aDismissedQuestionLeavesNothingBehind() {
        openOver(Color.RED)
        askAboutScreen("What's this?")
        // Esc, a click elsewhere and closing the window all come down to this.
        onUi { quick.close() }
        assertNull(quick.screen)
        assertNull(quick.screenPreview)
        openOver(Color.RED)
        assertEquals("", quick.text)
        assertFalse("the notice was about the other question", quick.needsSetup)
        onUi { quick.close() }
        connect()
        openOver(Color.BLUE)
        assertEquals("", quick.text)
        askAboutScreen("And this?")
        val sent = quick.conversation.value.messages.first()
        assertEquals("And this?", sent.text)
        assertEquals(listOf(Color.BLUE), sent.images.map { colorOf(it.source) })
    }

    @Test
    fun openDudanKeepsTheQuestionForOnceAndNeverItsScreen() {
        var broughtForward = 0
        vm.onLiveBringToFront = { broughtForward++; quick.close() }
        openOver(Color.RED)
        askAboutScreen("What's this?")
        onUi { quick.openSetup() }
        assertEquals(1, broughtForward)
        assertFalse(quick.visible)
        assertNull(quick.screen)
        assertNull(quick.screenPreview)

        openOver(Color.BLUE)
        assertEquals("What's this?", quick.text)
        onUi { quick.close() }
        openOver(Color.RED)
        assertEquals("put away the second time", "", quick.text)

        askAboutScreen("What's this?")
        onUi { quick.openSetup() }
        connect()
        openOver(Color.BLUE)
        onUi { quick.send() }
        val sent = quick.conversation.value.messages.first()
        assertEquals("What's this?", sent.text)
        assertEquals("only what the user attaches now", 0, sent.images.size)
    }

    @Test
    fun aCallAndOpenDudanEachKeepTheQuestionForOnce() {
        vm.onLiveBringToFront = { quick.close() }
        // Without a Booper connection the call never starts, as when it is canceled: the question waits for the next opening.
        openOver(Color.RED)
        onUi { quick.text = "Call about this"; quick.attachScreen = true; quick.call(showMain = {}) }
        assertFalse(quick.visible)
        assertNull(quick.screen)
        openOver(Color.BLUE)
        assertEquals("Call about this", quick.text)
        onUi { quick.close() }
        openOver(Color.RED)
        assertEquals("put away the second time", "", quick.text)

        askAboutScreen("What's this?")
        onUi { quick.openSetup() }
        openOver(Color.BLUE)
        assertEquals("What's this?", quick.text)
        assertFalse(quick.needsSetup)
        // A call from the question Open dudan brought back holds it once more.
        onUi { quick.call(showMain = {}) }
        openOver(Color.RED)
        assertEquals("What's this?", quick.text)
        onUi { quick.close() }
        openOver(Color.BLUE)
        assertEquals("", quick.text)

        connect()
        onUi { quick.text = "Once more"; quick.call(showMain = {}) }
        openOver(Color.RED)
        onUi { quick.send() }
        val sent = quick.conversation.value.messages.first()
        assertEquals("Once more", sent.text)
        assertEquals("only what the user attaches now", 0, sent.images.size)
    }

    /**
     * A call that starts in this chat takes the question to the main window once. The offer's own callback picks the chat
     * here, as Call does once the user approves, so no call starts: nothing but a capability answer on this machine.
     */
    @Test
    fun aCallInThisChatTakesTheQuestionOnceAndTheNextOpeningIsEmpty() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                if (request.requestUrl!!.encodedPath == "/v1/capabilities")
                    """{"features":{"live":{"version":1,"transport":"webrtc","agent":"Clark"}}}""" else """{"data":[]}""")
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            runBlocking { settings.saveSetup("http://127.0.0.1:${server.port}", "sk-test", "Bart", "Clark", Harness.Booper) }
            openOver(Color.RED)
            onUi { quick.text = "Call about this"; quick.attachScreen = true; quick.call(showMain = {}) }
            val until = System.currentTimeMillis() + 10_000
            while (vm.calls.offer == null && System.currentTimeMillis() < until) Thread.sleep(20)
            val here = quick.sessionId
            onUi {
                assertEquals("the call goes to this chat", here, vm.calls.offer!!.session())
                vm.calls.offer = null
            }
            assertEquals(here, vm.currentId.value)
            assertEquals("in the main window, once", "Call about this", vm.composerText)

            openOver(Color.BLUE)
            assertEquals("the main window has it now", "", quick.text)
            assertFalse(quick.attachScreen)
            assertEquals("Call about this", vm.composerText)
        } finally {
            server.shutdown()
        }
    }

    /** The field is only there after the first layout, and what asks for the cursor before that asks in vain. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun onAMacTheFieldHasTheCursorAsItOpens() = runDesktopComposeUiTest(width = 720, height = 560) {
        val vm = MainViewModel(DesktopSettings(dir), scope)
        val quick = runOnUiThread { QuickAsk(vm, scope, grab = { null }).apply { open() } }
        setContent { QuickAskCard(quick, vm, OverlayHost(), onOpenInApp = {}, os = HostOs.MacOS) }
        onNode(hasSetTextAction()).assertIsFocused()
    }
}
