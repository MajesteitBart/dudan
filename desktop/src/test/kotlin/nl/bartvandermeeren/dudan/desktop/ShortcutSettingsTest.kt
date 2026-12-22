package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.util.Locale
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.settings.label
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** How Settings shows shortcuts, in the words and signs of each system. */
@OptIn(ExperimentalTestApi::class)
class ShortcutSettingsTest {
    private val previousLocale: Locale = Locale.getDefault()

    @After
    fun cleanUp() {
        Locale.setDefault(previousLocale)
    }

    private fun labels(locale: Locale, os: HostOs, combos: List<String>): List<String> {
        Locale.setDefault(locale)
        val shown = mutableMapOf<String, String>()
        runDesktopComposeUiTest(width = 100, height = 100) {
            setContent { combos.forEach { shown[it] = KeyCombo.parse(it)!!.label(os) } }
            waitForIdle()
        }
        return combos.map { shown.getValue(it) }
    }

    @Test
    fun windowsShowsWhatItSavesAndNamesTheSpaceBar() {
        val combos = ShortcutAction.entries.mapNotNull { it.defaultFor(HostOs.Windows)?.toString() } + listOf("Ctrl+Shift+Left", "Alt+Backspace", "F5")
        assertEquals(combos, labels(Locale.US, HostOs.Windows, combos))
        assertEquals(listOf("Ctrl+Alt+Spatie", "Ctrl+N"), labels(Locale.forLanguageTag("nl-NL"), HostOs.Windows, listOf("Ctrl+Alt+Space", "Ctrl+N")))
    }

    @Test
    fun aMacShowsTheSignsOfItsMenus() {
        assertEquals(
            listOf("⌃⌥Space", "⌘N", "⌘K", "⌘B", "⌥⌘↑", "⌥⌘↓", "⌘E", "⇧⌘U", "⌘=", "⌘-", "⌘0", "⌘,"),
            labels(Locale.US, HostOs.MacOS, ShortcutAction.entries.mapNotNull { it.defaultFor(HostOs.MacOS)?.toString() }),
        )
        assertEquals(
            listOf("⌃⌥⇧⌘K", "⌃T", "⌃⌥Spatie", "⌥⌘←", "⌥⌘→", "⌃⌫", "⌃⌦", "F5", "⌘Num +"),
            labels(
                Locale.forLanguageTag("nl-NL"), HostOs.MacOS,
                listOf("Ctrl+Alt+Shift+Cmd+K", "Ctrl+T", "Ctrl+Alt+Space", "Alt+Cmd+Left", "Alt+Cmd+Right", "Ctrl+Backspace", "Ctrl+Delete", "F5", "Cmd+Num +"),
            ),
        )
    }
}
