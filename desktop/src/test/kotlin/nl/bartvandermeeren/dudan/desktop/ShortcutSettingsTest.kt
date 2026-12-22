package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import java.awt.event.KeyEvent
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.settings.ShortcutsSection
import nl.bartvandermeeren.dudan.ui.settings.label
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** How Settings shows shortcuts, in the words and signs of each system. */
@OptIn(ExperimentalTestApi::class)
class ShortcutSettingsTest {
    private val dir: File = Files.createTempDirectory("dudan-shortcuts").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val store = DesktopSettings(dir)
    private val vm = MainViewModel(store, scope)
    private val previousLocale: Locale = Locale.getDefault()

    @After
    fun cleanUp() {
        Locale.setDefault(previousLocale)
        scope.cancel()
        dir.deleteRecursively()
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

    /** Records in [os]'s way and checks each text under the row; every key press is refused, so nothing is saved. */
    private fun recorder(locale: Locale, os: HostOs, hint: String, typing: String, global: String, reserved: String, shot: String) {
        Locale.setDefault(locale)
        store.useShortcuts(os)
        vm.shortcutSupported = true
        runDesktopComposeUiTest(width = 720, height = 900) {
            setContent {
                DudanTheme {
                    val settings by vm.settings.collectAsState()
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        ShortcutsSection(vm, settings, shortcutTaken = false, os = os)
                    }
                }
            }
            val mac = os == HostOs.MacOS
            runOnIdle { vm.startRecording(ShortcutAction.NewChat) }
            waitForText(hint, substring = false)
            runOnIdle { vm.record(KeyEvent.VK_N, ctrl = false, alt = mac, shift = false, os = os) }
            waitForText(typing, substring = false)
            runOnIdle { vm.record(KeyEvent.VK_C, ctrl = !mac, alt = false, shift = false, meta = mac, os = os) }
            waitForText(reserved, substring = false)
            runOnIdle { vm.startRecording(ShortcutAction.QuickAsk) }
            waitForText(hint, substring = false)
            runOnIdle { vm.record(KeyEvent.VK_F2, ctrl = false, alt = false, shift = false, os = os) }
            waitForText(global, substring = false)
            shot(shot)
        }
    }

    @Test
    fun theRecorderSpeaksOfCtrlAndWindowsOnWindows() {
        recorder(
            Locale.US, HostOs.Windows,
            hint = "Press the new keys. Esc cancels, Backspace removes the shortcut.",
            typing = "N needs Ctrl or Alt, so typing doesn't set it off.",
            global = "F2 needs Ctrl or Alt: on its own it would take the key from every app.",
            reserved = "Ctrl+C is for editing text or for Windows.",
            shot = "shortcuts-windows",
        )
        recorder(
            Locale.forLanguageTag("nl-NL"), HostOs.Windows,
            hint = "Druk op de nieuwe toetsen. Esc annuleert, Backspace verwijdert de sneltoets.",
            typing = "N heeft Ctrl of Alt nodig, zodat typen hem niet afvuurt.",
            global = "F2 heeft Ctrl of Alt nodig: anders pakt hij de toets af van elke app.",
            reserved = "Ctrl+C is voor tekst bewerken of voor Windows.",
            shot = "shortcuts-windows-dutch",
        )
    }

    @Test
    fun theRecorderSpeaksOfCommandAndMacOSOnAMac() {
        recorder(
            Locale.US, HostOs.MacOS,
            hint = "Press the new keys. Esc cancels, Delete removes the shortcut.",
            typing = "⌥N needs Command or Control, so typing doesn't set it off.",
            global = "F2 needs Command or Control: on its own it would take the key from every app.",
            reserved = "⌘C is for editing text or for macOS.",
            shot = "shortcuts-mac",
        )
        recorder(
            Locale.forLanguageTag("nl-NL"), HostOs.MacOS,
            hint = "Druk op de nieuwe toetsen. Esc annuleert, Delete verwijdert de sneltoets.",
            typing = "⌥N heeft Command of Control nodig, zodat typen hem niet afvuurt.",
            global = "F2 heeft Command of Control nodig: anders pakt hij de toets af van elke app.",
            reserved = "⌘C is voor tekst bewerken of voor macOS.",
            shot = "shortcuts-mac-dutch",
        )
    }
}
