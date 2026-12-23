package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.platform.PlatformFeatures
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.settings.ShortcutsSection
import nl.bartvandermeeren.dudan.ui.settings.label
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
            listOf("⌥⇧⌘Space", "⌘N", "⌘K", "⌘B", "⌥⌘↑", "⌥⌘↓", "⌘E", "⇧⌘U", "⌘=", "⌘-", "⌘0", "⌘,"),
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

    /** While Quick Ask had no keys on a Mac, the recorder could give another shortcut the ones it has now. That choice stays. */
    @Test
    fun quickAskHasNoKeysWhenAnotherShortcutHasItsDefault() {
        Locale.setDefault(Locale.US)
        val keys = ShortcutAction.QuickAsk.defaultFor(HostOs.MacOS)!!
        store.useShortcuts(HostOs.MacOS, mapOf("new_chat" to keys.toString()))
        vm.shortcutSupported = true
        assertNull(vm.prefs.value.shortcut(ShortcutAction.QuickAsk))
        assertEquals(ShortcutAction.NewChat, vm.shortcutFor(keys.key.awt, keys.ctrl, keys.alt, keys.shift, keys.meta))
        runDesktopComposeUiTest(width = 720, height = 900) {
            setContent { DudanTheme { Column { ShortcutsSection(vm, vm.settings.value, shortcutTaken = false, os = HostOs.MacOS) } } }
            onNodeWithContentDescription("New chat: ⌥⇧⌘Space").assertExists()
            onNodeWithContentDescription("Ask a quick question: None").assertExists()
        }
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

    @Composable
    private fun Page(vm: MainViewModel, os: HostOs) = DudanTheme {
        val settings by vm.settings.collectAsState()
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            ShortcutsSection(vm, settings, shortcutTaken = false, os = os)
        }
    }

    /**
     * A profile from Windows with Ctrl+Alt+J for [late]. On a Mac that doesn't have [late] yet the user gives those
     * keys to Settings, and then a version comes that does have it.
     */
    private fun upgradeOnAMac(late: ShortcutAction, row: String, shot: String) {
        Locale.setDefault(Locale.US)
        val file = File(dir, "settings.json").apply { writeText("""{"shortcuts": {"${late.id}": "Ctrl+Alt+J"}}""") }
        fun saved() = Json.parseToJsonElement(file.readText()).jsonObject.getValue("shortcuts").jsonObject.mapValues { it.value.jsonPrimitive.content }
        val store = DesktopSettings(dir)
        val before = MainViewModel(store, scope, PlatformFeatures.of(HostOs.Other)).apply { shortcutSupported = false }
        before.startRecording(ShortcutAction.OpenSettings)
        before.record(KeyEvent.VK_J, ctrl = true, alt = true, shift = false, os = HostOs.MacOS)
        assertNull(before.recordingProblem)
        val both = mapOf(late.id to "Ctrl+Alt+J", "settings" to "Ctrl+Alt+J")
        val until = System.currentTimeMillis() + 5_000
        while (saved() != both && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals(both, saved())

        val vm = MainViewModel(store, scope, PlatformFeatures.of(HostOs.Windows)).apply { shortcutSupported = true }
        store.useShortcuts(HostOs.MacOS, saved())
        assertNull(vm.prefs.value.shortcut(late))
        assertEquals(ShortcutAction.OpenSettings, vm.shortcutFor(KeyEvent.VK_J, ctrl = true, alt = true, shift = false))
        var os by mutableStateOf(HostOs.MacOS)
        lateinit var notice: State<String>
        runDesktopComposeUiTest(width = 720, height = 900) {
            setContent {
                Page(vm, os)
                notice = rememberTrayNotice(vm, os)
            }
            onNodeWithContentDescription("Settings: ⌃⌥J").assertExists()
            onNodeWithContentDescription("$row: None").assertExists()
            onNodeWithText("⌃⌥J already does: Settings.").assertExists()
            runOnIdle { assertFalse(notice.value, "⌃⌥J" in notice.value) }
            shot(shot)
            // On Windows both have the keys, as before, and nothing is said about it.
            runOnIdle {
                os = HostOs.Windows
                store.useShortcuts(HostOs.Windows, saved())
            }
            onNodeWithContentDescription("Settings: Ctrl+Alt+J").assertExists()
            onNodeWithContentDescription("$row: Ctrl+Alt+J").assertExists()
            onNodeWithText("Ctrl+Alt+J already does", substring = true).assertDoesNotExist()
        }
        assertEquals(both, saved())
    }

    @Test
    fun aMacLeavesTheQuickQuestionWithoutKeysThatWereGivenAway() = upgradeOnAMac(ShortcutAction.QuickAsk, "Ask a quick question", "shortcuts-mac-quick-ask-lost")

    @Test
    fun aMacLeavesReadAloudWithoutKeysThatWereGivenAway() = upgradeOnAMac(ShortcutAction.ReadAloud, "Read the latest reply aloud, or stop", "shortcuts-mac-read-aloud-lost")

    /** A Mac where Shift+Cmd+U opened Settings before read aloud, which has it by default, came to it. */
    @Test
    fun aDefaultThatAnotherShortcutTookShowsAsNone() {
        Locale.setDefault(Locale.US)
        val vm = MainViewModel(store, scope, PlatformFeatures.of(HostOs.Windows))
        store.useShortcuts(HostOs.MacOS, mapOf("settings" to "Shift+Cmd+U"))
        assertEquals(ShortcutAction.OpenSettings, vm.shortcutFor(KeyEvent.VK_U, ctrl = false, alt = false, shift = true, meta = true))
        assertNull(vm.shortcutFor(KeyEvent.VK_COMMA, ctrl = false, alt = false, shift = false, meta = true))
        runDesktopComposeUiTest(width = 720, height = 900) {
            setContent {
                Page(vm, HostOs.MacOS)
            }
            onNodeWithContentDescription("Settings: ⇧⌘U").assertExists()
            onNodeWithContentDescription("Read the latest reply aloud, or stop: None").assertExists()
            onNodeWithText("⇧⌘U already does: Settings.").assertExists()
            onNodeWithContentDescription("New chat: ⌘N").assertExists()
        }
    }

    /** The row's notice when the keys are taken, and what dudan says when its window closes. */
    private fun quickKeysNotices(locale: Locale, os: HostOs, taken: String, running: String) {
        Locale.setDefault(locale)
        store.useShortcuts(os, mapOf("quick_ask" to "Ctrl+Alt+K"))
        vm.shortcutSupported = true
        runDesktopComposeUiTest(width = 720, height = 900) {
            var closing = ""
            setContent {
                closing = rememberTrayNotice(vm, os).value
                DudanTheme {
                    val settings by vm.settings.collectAsState()
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        ShortcutsSection(vm, settings, shortcutTaken = true, os = os)
                    }
                }
            }
            waitForText(taken, substring = false)
            assertEquals(running, closing)
        }
    }

    @Test
    fun theQuickQuestionsNoticesNameTheTrayOrTheMenuBar() {
        val dutch = Locale.forLanguageTag("nl-NL")
        quickKeysNotices(
            Locale.US, HostOs.Windows,
            taken = "Another app already uses Ctrl+Alt+K, so dudan can't. Pick other keys, or ask from the tray icon.",
            running = "dudan keeps running in the tray. Press Ctrl+Alt+K to ask something.",
        )
        quickKeysNotices(
            dutch, HostOs.Windows,
            taken = "Een andere app gebruikt Ctrl+Alt+K al, dus dudan kan dat niet. Kies andere toetsen, of vraag het via het pictogram in het systeemvak.",
            running = "dudan blijft actief in het systeemvak. Druk op Ctrl+Alt+K om iets te vragen.",
        )
        quickKeysNotices(
            Locale.US, HostOs.MacOS,
            taken = "Another app already uses ⌃⌥K, so dudan can't. Pick other keys, or ask from the menu bar icon.",
            running = "dudan keeps running in the menu bar. Press ⌃⌥K to ask something.",
        )
        quickKeysNotices(
            dutch, HostOs.MacOS,
            taken = "Een andere app gebruikt ⌃⌥K al, dus dudan kan dat niet. Kies andere toetsen, of vraag het via het pictogram in de menubalk.",
            running = "dudan blijft actief in de menubalk. Druk op ⌃⌥K om iets te vragen.",
        )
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
