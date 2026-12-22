package nl.bartvandermeeren.dudan.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The quick question's keys work in every app, or on a system without such shortcuts nowhere. */
@OptIn(ExperimentalTestApi::class)
class QuickAskKeysTest {
    private val profile = Files.createTempDirectory("dudan-keys").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store = DesktopSettings(profile)
    private val locale = Locale.getDefault()

    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
        runBlocking { store.saveSetup("http://127.0.0.1:1", "test-key", "Alex", "Nova") }
    }

    @After
    fun cleanUp() {
        scope.cancel()
        profile.deleteRecursively()
        Locale.setDefault(locale)
    }

    private val mac = HostOs.current == HostOs.MacOS
    private val shown = if (mac) "⌥⇧⌘Space" else "Ctrl+Alt+Space"
    private val keys = "Ask a quick question: $shown"
    private val newChat = "New chat: " + if (mac) "⌘N" else "Ctrl+N"

    private fun shortcuts(supported: Boolean, check: ComposeUiTest.(MainViewModel) -> Unit) = runDesktopComposeUiTest(width = 1180, height = 1200) {
        val vm = MainViewModel(store, scope).apply { screen = Screen.Settings; shortcutSupported = supported }
        setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
        waitForText("Keyboard shortcuts")
        onNodeWithText("Keyboard shortcuts").performClick()
        waitForText("Ask a quick question")
        waitForIdle()
        check(vm)
    }

    @Test
    fun settingsShowsTheKeysWhereTheyWork() = shortcuts(supported = true) {
        onNode(hasContentDescription(keys)).assertExists()
        onNodeWithText("isn't available on this system yet", substring = true).assertDoesNotExist()
    }

    @Test
    fun settingsSaysSoWhereTheyDoNot() = shortcuts(supported = false) {
        onNodeWithText("This shortcut isn't available on this system yet. Right-click dudan's icon to ask something.").assertExists()
        onNode(hasContentDescription("Ask a quick question", substring = true)).assertDoesNotExist()
        onNode(hasContentDescription(newChat)).assertExists()
    }

    /** Keys that do nothing are free for another shortcut, and taken again on a system where they work. */
    @Test
    fun onlyWorkingKeysAreTaken() = shortcuts(supported = false) { vm ->
        val quickKeys = ShortcutAction.QuickAsk.defaultFor(HostOs.current)!!
        fun recordForNewChat() = runOnUiThread {
            vm.startRecording(ShortcutAction.NewChat)
            quickKeys.run { vm.record(key.awt, ctrl, alt, shift, meta) }
        }
        runOnUiThread { vm.shortcutSupported = true }
        recordForNewChat()
        assertEquals(ShortcutProblem.InUse to quickKeys, vm.recordingProblem)
        waitForText("$shown already does: Ask a quick question.")

        runOnUiThread { vm.shortcutSupported = false }
        recordForNewChat()
        assertEquals(null, vm.recordingProblem)
        waitUntil(timeoutMillis = 5_000) { vm.prefs.value.shortcut(ShortcutAction.NewChat) == quickKeys }
        assertEquals(ShortcutAction.NewChat, quickKeys.run { vm.shortcutFor(key.awt, ctrl, alt, shift, meta) })
    }

    /** The view model is there before the window tries the keys, so it can't take them on a system without global shortcuts. */
    @Test
    fun aFreshStartTakesOnlyKeysThatWork() {
        val vm = MainViewModel(store, scope)
        assertEquals(GlobalShortcut.isSupported(), vm.shortcutSupported)
        assertEquals(GlobalShortcut.isSupported(), ShortcutAction.QuickAsk in vm.shortcutsInUse)
    }

    /** The window keeps the close callback it started with, and closes for the first time after these changes. */
    @Test
    fun theNoticeAfterClosingTheWindowNamesTheKeysOfThatMoment() = runDesktopComposeUiTest {
        val vm = MainViewModel(store, scope).apply { shortcutSupported = true }
        // Windows' own, whatever system this runs on.
        runBlocking { store.setShortcut(ShortcutAction.QuickAsk, ShortcutAction.QuickAsk.defaultFor(HostOs.Windows)) }
        lateinit var close: () -> String
        setContent {
            val notice = rememberTrayNotice(vm, HostOs.Windows)
            remember { { notice.value }.also { close = it } }
        }
        fun assertSaid(text: String) = assertEquals(text, runOnIdle { close() })
        val withoutKeys = "dudan keeps running in the tray, where its icon opens a quick question."
        assertSaid("dudan keeps running in the tray. Press Ctrl+Alt+Space to ask something.")
        runBlocking { store.setShortcut(ShortcutAction.QuickAsk, KeyCombo(ShortcutKey.K, ctrl = true, alt = true)) }
        assertSaid("dudan keeps running in the tray. Press Ctrl+Alt+K to ask something.")
        runOnUiThread { vm.shortcutSupported = false }
        assertSaid(withoutKeys)
        runOnUiThread { vm.shortcutSupported = true }
        runBlocking { store.setShortcut(ShortcutAction.QuickAsk, null) }
        assertSaid(withoutKeys)
    }

    @Test
    fun theNoticeAfterClosingTheWindowNamesTheRightPlace() {
        fun said(os: HostOs, language: String): String {
            Locale.setDefault(Locale.forLanguageTag(language))
            return runBlocking { getString(stillRunning(os)) }
        }
        assertTrue(said(HostOs.MacOS, "en"), "in the menu bar" in said(HostOs.MacOS, "en"))
        assertTrue(said(HostOs.MacOS, "nl"), "in de menubalk" in said(HostOs.MacOS, "nl"))
        assertEquals("dudan keeps running in the tray, where its icon opens a quick question.", said(HostOs.Windows, "en"))
        assertEquals(said(HostOs.Windows, "nl"), said(HostOs.Other, "nl"))
    }
}
