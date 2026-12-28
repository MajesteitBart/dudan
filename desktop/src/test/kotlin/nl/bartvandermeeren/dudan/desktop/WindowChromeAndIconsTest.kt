package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.RECT
import com.sun.jna.platform.win32.WinDef.WPARAM
import java.awt.BorderLayout
import java.awt.Canvas
import java.awt.Dimension
import java.awt.EventQueue
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import nl.bartvandermeeren.dudan.ui.components.Composer
import nl.bartvandermeeren.dudan.ui.components.DudanMark
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.WindowChromeState
import nl.bartvandermeeren.dudan.ui.components.WindowControls
import nl.bartvandermeeren.dudan.ui.components.WindowControlsTotalWidth
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class WindowChromeAndIconsTest {
    @Test
    fun iconsLoadSynchronouslyWithVisiblePixels() {
        val images = DesktopIcons.windowImages
        assertEquals(9, images.size)
        assertEquals(listOf(16, 20, 24, 32, 40, 48, 64, 128, 256), images.map { it.width })
        images.forEach { img ->
            assertEquals(img.width, img.height)
            var opaque = 0
            for (y in 0 until img.height) {
                for (x in 0 until img.width) {
                    if ((img.getRGB(x, y) ushr 24) >= 200) opaque++
                }
            }
            val coverage = opaque.toDouble() / (img.width * img.height)
            assertTrue("Expected solid full-bleed app icon at ${img.width}px, coverage=$coverage", coverage > 0.65)
        }

        val tray = DesktopIcons.trayImage(24)
        assertEquals(24, tray.width)
        assertEquals(24, tray.height)
        var trayOpaque = 0
        for (y in 0 until tray.height) {
            for (x in 0 until tray.width) {
                if ((tray.getRGB(x, y) ushr 24) >= 200) trayOpaque++
            }
        }
        assertTrue("Expected visible tray icon pixels, opaque=$trayOpaque", trayOpaque > 400)
    }

    @Test
    fun framelessWindowRemovesTopCaptionInsetWithoutStealingFocus() {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if ("win" !in os) return

        var installed = false
        var topInsetBefore = -1
        var topInsetAfter = -1
        var clientDeltaY = -1
        var childDragHit = 0
        var parentDragHit = 0
        var childExcludedHit = 0
        var parentExcludedHit = 0
        var childBodyHit = 0
        var childTopResizeHit = 0
        var parentTopResizeHit = 0
        val latch = CountDownLatch(1)

        fun makeLParam(x: Int, y: Int): LPARAM =
            LPARAM(((y and 0xFFFF).toLong() shl 16) or (x and 0xFFFF).toLong())

        EventQueue.invokeLater {
            val frame = JFrame("dudan-test")
            val canvas = Canvas()
            try {
                frame.focusableWindowState = false
                frame.layout = BorderLayout()
                frame.add(canvas, BorderLayout.CENTER)
                frame.preferredSize = Dimension(640, 480)
                frame.setLocation(-20000, -20000)
                frame.pack()
                frame.isVisible = true
                topInsetBefore = frame.insets.top
                installed = WindowChrome.installFrameless(frame)
                frame.setSize(641, 480)
                frame.validate()
                topInsetAfter = frame.insets.top
                clientDeltaY = frame.contentPane.locationOnScreen.y - frame.locationOnScreen.y

                // Register a drag region and an overlapping exclude region (like WindowControls) and test real WM_NCHITTEST.
                WindowChrome.setDragRect(frame, "header", ChromeRectDp(100f, 0f, 400f, 52f))
                WindowChrome.setExcludeRect(frame, "controls", ChromeRectDp(350f, 0f, 400f, 52f))

                val parentHwnd = HWND(Native.getComponentPointer(frame))
                val childHwnd = HWND(Native.getComponentPointer(canvas))
                val scale = frame.graphicsConfiguration.defaultTransform.scaleX
                val clientRect = RECT()
                User32.INSTANCE.GetWindowRect(childHwnd, clientRect)

                fun hit(hwnd: HWND, xDp: Int, yDp: Int): Int {
                    val sx = clientRect.left + (xDp * scale).toInt()
                    val sy = clientRect.top + (yDp * scale).toInt()
                    return User32.INSTANCE.SendMessage(hwnd, 0x0084, WPARAM(0), makeLParam(sx, sy)).toInt()
                }

                childDragHit = hit(childHwnd, 200, 26)
                parentDragHit = hit(parentHwnd, 200, 26)
                childExcludedHit = hit(childHwnd, 370, 26)
                parentExcludedHit = hit(parentHwnd, 370, 26)
                childBodyHit = hit(childHwnd, 200, 200)
                childTopResizeHit = hit(childHwnd, 200, 1)
                parentTopResizeHit = hit(parentHwnd, 200, 1)
            } finally {
                WindowChrome.uninstall(frame)
                frame.dispose()
                latch.countDown()
            }
        }
        assertTrue("EDT timed out", latch.await(10, TimeUnit.SECONDS))
        assertTrue("Expected Win32 frameless hook to install", installed)
        assertEquals("Top caption inset must be 0 after frameless install (was $topInsetBefore -> $topInsetAfter)", 0, topInsetAfter)
        assertEquals("Content pane must start at y=0 of window", 0, clientDeltaY)
        assertEquals("Child canvas inside drag rect must pass through HTTRANSPARENT", WindowChrome.HTTRANSPARENT, childDragHit)
        assertEquals("Parent window inside drag rect must report HTCAPTION", WindowChrome.HTCAPTION, parentDragHit)
        assertEquals("Child canvas inside excluded controls rect must remain HTCLIENT", WindowChrome.HTCLIENT, childExcludedHit)
        assertEquals("Parent window inside excluded controls rect must remain HTCLIENT", WindowChrome.HTCLIENT, parentExcludedHit)
        assertEquals("Child canvas in main body must remain HTCLIENT", WindowChrome.HTCLIENT, childBodyHit)
        assertEquals("Child canvas on top edge must pass through HTTRANSPARENT", WindowChrome.HTTRANSPARENT, childTopResizeHit)
        assertEquals("Parent window on top edge must report HTTOP", WindowChrome.HTTOP, parentTopResizeHit)
    }

    @Test
    fun composerSendAndQueueButtonsAreCompactAndProportioned() = runDesktopComposeUiTest(width = 760, height = 480) {
        val original = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            var minimized = false
            var maximized = false
            var closed = false
            var steered = 0
            var queued = 0
            setContent {
                DudanTheme(false, Accent.Blue, Sky.Dusk, 1f, themeMode = "dark") {
                    CompositionLocalProvider(
                        LocalWindowChrome provides WindowChromeState(
                            active = true,
                            controlsWidth = WindowControlsTotalWidth,
                            onMinimize = { minimized = true },
                            onToggleMaximize = { maximized = true },
                            onClose = { closed = true },
                        ),
                    ) {
                        Box(Modifier.fillMaxSize().background(Palette.Background)) {
                            WindowControls(Modifier.align(Alignment.TopEnd))
                            Column(
                                Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(horizontal = 24.dp, vertical = 20.dp),
                                verticalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                Text("Composer send button (38 dp) with steer default and queue choice", color = Palette.TextSecondary)
                                Composer(
                                    text = "Check my calendar for tomorrow morning",
                                    onTextChange = {},
                                    placeholder = "Ask Nova",
                                    attachments = emptyList(),
                                    onRemoveAttachment = {},
                                    busy = false,
                                    onSend = {},
                                    onStop = {},
                                    onAddClick = {},
                                )
                                Composer(
                                    text = "Actually check Thursday instead",
                                    onTextChange = {},
                                    placeholder = "Follow-up",
                                    attachments = emptyList(),
                                    onRemoveAttachment = {},
                                    busy = true,
                                    queueEnabled = true,
                                    canSteer = true,
                                    onSend = { steered++ },
                                    onQueue = { queued++ },
                                    onStop = {},
                                    onAddClick = {},
                                )
                                Composer(
                                    text = "And send me the meeting notes right after",
                                    onTextChange = {},
                                    placeholder = "Follow-up",
                                    attachments = emptyList(),
                                    onRemoveAttachment = {},
                                    busy = true,
                                    queueEnabled = true,
                                    canSteer = false,
                                    onSend = {},
                                    onStop = {},
                                    onAddClick = {},
                                )
                            }
                        }
                    }
                }
            }
            onNodeWithContentDescription("Minimize").performClick()
            onNodeWithContentDescription("Maximize").performClick()
            onNodeWithContentDescription("Close").performClick()
            assertTrue(minimized && maximized && closed)
            onNodeWithContentDescription("Send").assertHeightIsAtLeast(36.dp)
            onNodeWithContentDescription("Steer now").assertHeightIsAtLeast(36.dp).performClick()
            assertTrue(steered == 1 && queued == 0)
            onNodeWithContentDescription("Queue this message for later").assertHeightIsAtLeast(36.dp)
            shot("polish-composer-send-and-queue")
            onNodeWithContentDescription("Steer now").performMouseInput { rightClick() }
            waitForIdle()
            onNodeWithText("Add to the current reply").assertExists()
            onNodeWithText("Send after the current reply").assertExists()
            shot("polish-composer-steer-menu")
            onNodeWithText("Queue").performClick()
            assertTrue(steered == 1 && queued == 1)
            shot("polish-composer-send-and-queue")
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun composerSteerMenuFitsNarrowDutchLayout() = runDesktopComposeUiTest(width = 360, height = 320) {
        val original = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        try {
            var steered = 0
            var queued = 0
            setContent {
                DudanTheme(false, Accent.Blue, Sky.Dusk, 1f, themeMode = "dark") {
                    Box(Modifier.fillMaxSize().background(Palette.Background)) {
                        Composer(
                            text = "Kijk ook naar het laatste punt",
                            onTextChange = {},
                            placeholder = "Vervolgbericht",
                            attachments = emptyList(),
                            onRemoveAttachment = {},
                            busy = true,
                            queueEnabled = true,
                            canSteer = true,
                            onSend = { steered++ },
                            onQueue = { queued++ },
                            onStop = {},
                            onAddClick = {},
                            modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                        )
                    }
                }
            }
            onNodeWithContentDescription("Nu bijsturen").performMouseInput { rightClick() }
            waitForIdle()
            onNodeWithText("Stuur mee met dit antwoord").assertExists()
            onNodeWithText("Verstuur na dit antwoord").assertExists()
            shot("polish-composer-steer-menu-nl-narrow")
            onNodeWithText("Wachtrij").performClick()
            assertTrue(steered == 0 && queued == 1)
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun vectorMarkRendersCrispAtAllSizesAndThemes() = runDesktopComposeUiTest(width = 600, height = 280) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1.5f)) {
                Column(Modifier.fillMaxSize()) {
                    DudanTheme(false, Accent.Blue, Sky.Dusk, 1f, themeMode = "dark") {
                        Row(
                            Modifier.weight(1f).fillMaxWidth().background(Palette.Background).padding(horizontal = 24.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            DudanMark(18.dp)
                            DudanMark(24.dp)
                            DudanMark(30.dp)
                            DudanMark(44.dp)
                            DudanMark(72.dp, halo = true)
                        }
                    }
                    DudanTheme(false, Accent.Blue, Sky.Dusk, 1f, themeMode = "light") {
                        Row(
                            Modifier.weight(1f).fillMaxWidth().background(Palette.Background).padding(horizontal = 24.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            DudanMark(18.dp)
                            DudanMark(24.dp)
                            DudanMark(30.dp)
                            DudanMark(44.dp)
                            DudanMark(72.dp, halo = true)
                        }
                    }
                }
            }
        }
        shot("polish-vector-mark")
    }
}
