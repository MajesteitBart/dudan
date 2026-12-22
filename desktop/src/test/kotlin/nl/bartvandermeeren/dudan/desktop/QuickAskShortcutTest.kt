package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.io.File
import java.nio.file.Files
import java.util.Locale
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.settings.ShortcutsSection
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** From the saved keys to what Settings says about them, with a stand-in for the system's part. */
@OptIn(ExperimentalTestApi::class)
class QuickAskShortcutTest {
    private val dir: File = Files.createTempDirectory("dudan-quick-keys").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val store = DesktopSettings(dir)
    private val vm = MainViewModel(store, scope).apply { shortcutSupported = true }
    private val previousLocale: Locale = Locale.getDefault()

    private val carbon = FakeCarbon()
    /** The main thread's queue: nothing runs until the test says so. */
    private val waiting = mutableListOf<Runnable>()

    @After
    fun cleanUp() {
        Locale.setDefault(previousLocale)
        scope.cancel()
        dir.deleteRecursively()
    }

    /** What dudan says once its window closes, which names the keys when they work. */
    private var closing = ""

    private fun onAMac(saved: Map<String, String>, locale: Locale = Locale.US, check: ComposeUiTest.() -> Unit) {
        Locale.setDefault(locale)
        store.useShortcuts(HostOs.MacOS, saved)
        runDesktopComposeUiTest(width = 720, height = 900) {
            setContent {
                val taken = rememberShortcutTaken(vm, onPress = {}, os = HostOs.MacOS) { keys, onAnswer, onStuck ->
                    MacGlobalShortcut(keys.macModifiers, keys.key.mac, {}, onAnswer, onStuck, carbon = carbon, mainThread = { waiting += it }, worker = Runnable::run)
                }
                closing = rememberTrayNotice(vm, HostOs.MacOS).value
                DudanTheme { Column { ShortcutsSection(vm, vm.settings.value, taken, HostOs.MacOS) } }
            }
            waitForIdle()
            check()
        }
    }

    /** The main thread gets to its next [tasks], and Settings to the answers. */
    private fun ComposeUiTest.mainThreadRuns(tasks: Int) {
        repeat(tasks) { waiting.removeAt(0).run() }
        SwingUtilities.invokeAndWait {}
        waitForIdle()
    }

    private fun ComposeUiTest.assertSays(text: String, says: Boolean) =
        onNodeWithText(text, substring = true).run { if (says) assertExists() else assertDoesNotExist() }

    @Test
    fun settingsHearsOfALateRefusal() = onAMac(mapOf("quick_ask" to "Ctrl+Alt+K")) {
        assertSays("already uses", false)
        carbon.registers = { -9878 }
        mainThreadRuns(1)
        assertSays("already uses ⌃⌥K", true)
        onNodeWithContentDescription("Ask a quick question: ⌃⌥K").assertExists()
    }

    @Test
    fun aRefusalOfTheKeysBeforeSaysNothingAboutTheNewOnes() = onAMac(mapOf("quick_ask" to "Ctrl+Alt+K")) {
        // New keys before the main thread got to the old ones: then it tries those, lets them go and takes the new ones.
        val statuses = mutableListOf(-9878, 0)
        carbon.registers = { statuses.removeAt(0) }
        runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+J")) }
        waitForIdle()
        mainThreadRuns(1)
        assertSays("already uses", false)
        mainThreadRuns(2)
        assertSays("already uses", false)
        assertEquals(1, carbon.keys.size)
        onNodeWithContentDescription("Ask a quick question: ⌃⌥J").assertExists()

        // The other way round: taken keys give way to ones that are free.
        carbon.registers = { -9878 }
        runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+L")) }
        waitForIdle()
        mainThreadRuns(waiting.size)
        assertSays("already uses ⌃⌥L", true)
        carbon.registers = { 0 }
        runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+M")) }
        waitForIdle()
        assertSays("already uses", false)
        mainThreadRuns(waiting.size)
        assertSays("already uses", false)
        assertEquals(1, carbon.keys.size)
    }

    /** Not every refusal is another app's doing, and other keys can still work. */
    @Test
    fun anotherRefusalNamesNobody() {
        mapOf(
            Locale.US to "dudan couldn't set up ⌃⌥K. Pick other keys, or ask from the menu bar icon.",
            Locale.forLanguageTag("nl-NL") to "Het lukte dudan niet om ⌃⌥K in te stellen. Kies andere toetsen, of vraag het via het pictogram in de menubalk.",
        ).forEach { (locale, text) ->
            onAMac(mapOf("quick_ask" to "Ctrl+Alt+K"), locale) {
                carbon.registers = { -9868 }
                mainThreadRuns(1)
                assertSays(text, true)
                carbon.registers = { 0 }
                runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+J")) }
                waitForIdle()
                assertSays(text, false)
                mainThreadRuns(waiting.size)
                assertSays("⌃⌥J.", false)
                assertEquals(1, carbon.keys.size)
            }
            waiting.clear()
            carbon.keys.clear()
        }
    }

    @Test
    fun keysThatStayBehindAreDudansOwnTrouble() {
        mapOf(
            Locale.US to "dudan couldn't let go of ⌃⌥K, so those keys may do nothing in any app. Quit dudan and open it again to free them.",
            Locale.forLanguageTag("nl-NL") to
                "Het lukte dudan niet om ⌃⌥K los te laten, dus die toetsen doen het misschien in geen enkele app. Sluit dudan af en open het opnieuw om ze vrij te geven.",
        ).forEach { (locale, text) ->
            vm.shortcutStuck = null
            carbon.registers = { 0 }
            carbon.unregisters = { -50 }
            onAMac(mapOf("quick_ask" to "Ctrl+Alt+K"), locale) {
                mainThreadRuns(1)
                assertSays(text, false)
                // Settings lets them go while it waits for new ones, and Esc asks for the same again.
                runOnIdle { vm.startRecording(ShortcutAction.QuickAsk) }
                waitForIdle()
                mainThreadRuns(1)
                carbon.registers = { -9878 }
                runOnIdle { vm.stopRecording() }
                waitForIdle()
                mainThreadRuns(1)
                assertSays(text, true)
                listOf("already uses", "gebruikt ⌃⌥K al").forEach { assertSays(it, false) }

                // Other keys work, and the old ones are still stuck.
                carbon.registers = { 0 }
                carbon.unregisters = { 0 }
                runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+J")) }
                waitForIdle()
                mainThreadRuns(waiting.size)
                assertSays(text, true)

                // Until they turn out to be free.
                runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+K")) }
                waitForIdle()
                assertSays(text, true)
                mainThreadRuns(waiting.size)
                assertSays(text, false)
            }
            waiting.clear()
        }
    }

    @Test
    fun withoutCarbonTheRowGoesOnceThatIsKnown() = onAMac(mapOf("quick_ask" to "Ctrl+Alt+K")) {
        carbon.registers = { throw UnsatisfiedLinkError("no Carbon here") }
        onNodeWithContentDescription("Ask a quick question: ⌃⌥K").assertExists()
        mainThreadRuns(1)
        assertSays("This shortcut isn't available on this system yet.", true)
        onNodeWithContentDescription("Ask a quick question: ⌃⌥K").assertDoesNotExist()
    }

    /** From a Windows profile, and from a file someone edited: nothing is asked of Carbon, and the row says why. */
    @Test
    fun aMacDoesntTakeSavedKeysTheRecorderRefuses() {
        val windows = "⌥E needs Command or Control: on its own it would take the key from every app."
        val edited = "⌘Q is for editing text or for macOS."
        mapOf("Alt+E" to ("⌥E" to windows), "Cmd+Q" to ("⌘Q" to edited)).forEach { (saved, shown) ->
            onAMac(mapOf("quick_ask" to saved)) {
                assertTrue(waiting.isEmpty() && carbon.calls.isEmpty())
                onNodeWithContentDescription("Ask a quick question: ${shown.first}").assertExists()
                assertSays(shown.second, true)
                assertEquals("dudan keeps running in the menu bar, where its icon opens a quick question.", closing)
                assertEquals("the choice stays the user's", KeyCombo.parse(saved), vm.prefs.value.shortcut(ShortcutAction.QuickAsk))

                // New keys are taken as usual.
                runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+K")) }
                waitForIdle()
                assertSays(shown.second, false)
                mainThreadRuns(1)
                assertEquals(1, carbon.keys.size)
            }
            waiting.clear()
            carbon.calls.clear()
            carbon.keys.clear()
            carbon.handlers.clear()
        }
    }

    /** Both were saved: on Windows, and on a Mac where Quick Ask had no use for its keys yet. The other action keeps them. */
    @Test
    fun aMacDoesntTakeSavedKeysThatAnotherShortcutHas() = onAMac(mapOf("quick_ask" to "Ctrl+Alt+J", "settings" to "Ctrl+Alt+J")) {
        assertTrue(waiting.isEmpty() && carbon.calls.isEmpty())
        onNodeWithContentDescription("Settings: ⌃⌥J").assertExists()
        onNodeWithContentDescription("Ask a quick question: None").assertExists()
        assertSays("⌃⌥J already does: Settings.", true)
        assertEquals("dudan keeps running in the menu bar, where its icon opens a quick question.", closing)

        // Its keys come back once the other action has others.
        runOnIdle { store.useShortcuts(HostOs.MacOS, mapOf("quick_ask" to "Ctrl+Alt+J", "settings" to "Ctrl+Alt+L")) }
        waitForIdle()
        mainThreadRuns(1)
        assertEquals(1, carbon.keys.size)
        onNodeWithContentDescription("Ask a quick question: ⌃⌥J").assertExists()
        assertSays("already does", false)
    }

    @Test
    fun windowsTakesWhateverIsSaved() {
        store.useShortcuts(HostOs.Windows, mapOf("quick_ask" to "Alt+E"))
        val taken = mutableListOf<KeyCombo>()
        runDesktopComposeUiTest(width = 720, height = 900) {
            setContent {
                rememberShortcutTaken(vm, onPress = {}, os = HostOs.Windows) { keys, _, _ ->
                    object : GlobalShortcut {
                        override fun start() = ShortcutStart.Registered.also { taken += keys }
                        override fun stop() = Unit
                    }
                }
            }
            waitForIdle()
        }
        assertEquals(listOf(KeyCombo(ShortcutKey.E, alt = true)), taken)
    }
}
