package nl.bartvandermeeren.dudan.desktop

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.ui.MainViewModel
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
}
