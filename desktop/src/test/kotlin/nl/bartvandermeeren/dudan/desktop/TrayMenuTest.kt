package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import java.util.Locale
import nl.bartvandermeeren.dudan.ui.components.GlassBackdrop
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The tray icon's menu, drawn as in its own window, with a single unified Dudan Live row. */
@OptIn(ExperimentalTestApi::class)
class TrayMenuTest {
    private var previousLocale: Locale = Locale.US

    @Before
    fun english() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(previousLocale)
    }

    @Test
    fun unifiedTrayMenuInactiveAndActiveInEnglish() = runDesktopComposeUiTest(width = 410, height = 320) {
        val chosen = mutableListOf<String>()
        setContent {
            DudanTheme {
                Box(Modifier.fillMaxSize()) {
                    GlassBackdrop(Modifier.fillMaxSize(), dim = true)
                    TrayMenu(
                        quickKeys = "Ctrl+Alt+Space",
                        onOpen = { chosen += "open" },
                        onQuickAsk = { chosen += "quick" },
                        liveActive = false,
                        liveStatus = "On",
                        onToggleLive = { chosen += "toggle_live" },
                        onLiveSettings = { chosen += "live_settings" },
                        onQuit = { chosen += "quit" },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp).width(336.dp),
                    )
                }
            }
        }
        shot("tray-menu")
        onNodeWithText("Always-on listening").assertDoesNotExist()
        onNodeWithText("End session").assertDoesNotExist()
        onNodeWithText("Open dudan").performClick()
        onNodeWithText("Ask a quick question").performClick()
        onNodeWithText("Start Dudan Live").performClick()
        onNodeWithText("On").assertIsDisplayed()
        onNodeWithText("Dudan Live settings").performClick()
        onNodeWithText("Quit dudan").performClick()
        assertEquals(listOf("open", "quick", "toggle_live", "live_settings", "quit"), chosen)
    }

    @Test
    fun controlsACallWithoutItsWindow() = runDesktopComposeUiTest(width = 410, height = 460) {
        val chosen = mutableListOf<String>()
        setContent {
            DudanTheme {
                Box(Modifier.fillMaxSize()) {
                    GlassBackdrop(Modifier.fillMaxSize(), dim = true)
                    TrayMenu(
                        quickKeys = "Ctrl+Alt+Space",
                        onOpen = {}, onQuickAsk = {}, onLiveSettings = {}, onQuit = {},
                        call = TrayCall("Robin", muted = false, onOpen = { chosen += "return" }, onMute = { chosen += "mute" }) { chosen += "end" },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp).width(336.dp),
                    )
                }
            }
        }
        shot("tray-menu-call")
        onNodeWithText("Return to call").performClick()
        onNodeWithText("Mute microphone").performClick()
        onNodeWithText("Hang up").performClick()
        assertEquals(listOf("return", "mute", "end"), chosen)
    }

    @Test
    fun unifiedTrayMenuActiveAndDutchCopy() {
        runDesktopComposeUiTest(width = 410, height = 320) {
            var toggled = 0
            setContent {
                DudanTheme {
                    Box(Modifier.fillMaxSize()) {
                        GlassBackdrop(Modifier.fillMaxSize(), dim = true)
                        TrayMenu(
                            quickKeys = "Ctrl+Alt+Space",
                            onOpen = {},
                            onQuickAsk = {},
                            liveActive = true,
                            liveStatus = "Listening",
                            onToggleLive = { toggled++ },
                            onLiveSettings = {},
                            onQuit = {},
                            modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp).width(336.dp),
                        )
                    }
                }
            }
            shot("tray-menu-active-en")
            onNodeWithText("Stop Dudan Live").assertIsDisplayed().performClick()
            onNodeWithText("Listening").assertIsDisplayed()
            onNodeWithText("Always-on listening").assertDoesNotExist()
            assertEquals(1, toggled)
        }

        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        runDesktopComposeUiTest(width = 410, height = 320) {
            setContent {
                DudanTheme {
                    Box(Modifier.fillMaxSize()) {
                        GlassBackdrop(Modifier.fillMaxSize(), dim = true)
                        TrayMenu(
                            quickKeys = "Ctrl+Alt+Spatie",
                            onOpen = {},
                            onQuickAsk = {},
                            liveActive = true,
                            liveStatus = "Gepauzeerd",
                            onToggleLive = {},
                            onLiveSettings = {},
                            onQuit = {},
                            modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp).width(336.dp),
                        )
                    }
                }
            }
            shot("tray-menu-active-nl")
            onNodeWithText("Dudan Live stoppen").assertIsDisplayed()
            onNodeWithText("Gepauzeerd").assertIsDisplayed()
            onNodeWithText("Dudan Live-instellingen").assertIsDisplayed()
            onNodeWithText("Altijd luisteren").assertDoesNotExist()
        }
    }
}
