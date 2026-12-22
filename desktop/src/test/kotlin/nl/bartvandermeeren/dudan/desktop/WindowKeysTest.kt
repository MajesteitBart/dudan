package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.components.Composer
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.components.clipboardMarkdown
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The keys of the main window and the quick question, on Windows and on a Mac, whichever this runs on. */
@OptIn(InternalComposeUiApi::class)
class WindowKeysTest {
    private val dir: File = Files.createTempDirectory("dudan-keys").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val store = DesktopSettings(dir)
    private val vm = MainViewModel(store, scope)
    private val overlay = OverlayHost()
    // Never the system's: reading that could ask the user for permission on a Mac.
    private val clipboard = Clipboard("test")
    private var closed = 0

    @After
    fun cleanUp() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun press(
        key: Key,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        meta: Boolean = false,
        type: KeyEventType = KeyEventType.KeyDown,
    ) = KeyEvent(key, type, isCtrlPressed = ctrl, isMetaPressed = meta, isAltPressed = alt, isShiftPressed = shift)

    private fun main(event: KeyEvent, os: HostOs = HostOs.current) = mainWindowKeys(event, vm, overlay, os, { clipboard }) { closed++ }

    /** The press of [combo], as Compose reports it. */
    private fun press(combo: KeyCombo) = press(Key(combo.key.awt), combo.ctrl, combo.alt, combo.shift, combo.meta)

    private fun saved() = File(dir, "settings.json").takeIf { it.exists() }?.readText().orEmpty()

    private fun save(action: ShortcutAction, combo: KeyCombo) {
        vm.update { setShortcut(action, combo) }
        waitFor("saved") { "\"${action.id}\": \"$combo\"" in saved() }
        waitFor("in use") { vm.prefs.value.shortcut(action) == Shortcuts.resolve(mapOf(action.id to combo.toString()))[action] }
    }

    private fun waitFor(what: String, met: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!met() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(what, met())
    }

    private fun copy(vararg data: Pair<DataFlavor, Any>) = clipboard.setContents(object : Transferable {
        override fun getTransferDataFlavors() = data.map { it.first }.toTypedArray()
        override fun isDataFlavorSupported(flavor: DataFlavor) = data.any { it.first == flavor }
        override fun getTransferData(flavor: DataFlavor) = data.first { it.first == flavor }.second
    }, null)

    @Test
    fun eachSystemsDefaultsWorkInTheWindow() {
        for (os in listOf(HostOs.Windows, HostOs.MacOS)) {
            fun default(action: ShortcutAction) = press(action.defaultFor(os)!!).also { store.useShortcuts(os) }
            assertTrue(main(default(ShortcutAction.OpenSettings), os))
            assertEquals(Screen.Settings, vm.screen)
            assertTrue(main(default(ShortcutAction.SearchChats), os))
            assertEquals(Screen.Search, vm.screen)
            assertTrue(main(default(ShortcutAction.NewChat), os))
            assertEquals(Screen.Chat, vm.screen)
            // Waits for each to be saved, since that puts the shortcuts of the system it runs on back.
            assertTrue(main(default(ShortcutAction.TextBigger), os))
            waitFor("bigger text") { vm.prefs.value.textScale > 1f }
            assertTrue(main(default(ShortcutAction.TextReset), os))
            waitFor("the default text size") { vm.prefs.value.textScale == 1f }
            assertTrue(main(default(ShortcutAction.TextSmaller), os))
            waitFor("smaller text") { vm.prefs.value.textScale < 1f }
            assertTrue(main(default(ShortcutAction.TextReset), os))
            waitFor("the default text size again") { vm.prefs.value.textScale == 1f }
            for (action in listOf(ShortcutAction.PreviousChat, ShortcutAction.NextChat, ShortcutAction.SettleChat)) {
                assertTrue("$os $action", main(default(action), os))
            }
            // The global one belongs to every app; the window leaves its keys alone.
            assertFalse(main(default(ShortcutAction.QuickAsk), os))
        }
    }

    @Test
    fun aMacsShortcutsAreFoundWithCommandAndNotWithoutIt() {
        store.useShortcuts(HostOs.MacOS)
        fun found(combo: KeyCombo, meta: Boolean) = vm.shortcutFor(combo.key.awt, combo.ctrl, combo.alt, combo.shift, meta)
        for (action in vm.shortcutActions.filterNot { it.global }) {
            val combo = action.defaultFor(HostOs.MacOS)!!
            assertEquals(action, found(combo, meta = true))
            assertNull("$action", found(combo, meta = false))
        }
    }

    @Test
    fun theCommandKeyWithASelectionFormatsAndWithoutOneTogglesTheChatList() {
        for (os in listOf(HostOs.Windows, HostOs.MacOS)) {
            store.useShortcuts(os)
            val event = press(ShortcutAction.ToggleSidebar.defaultFor(os)!!)
            val open = vm.sidebarOpen
            vm.composerSelection = true
            assertFalse("on to the prompt bar", main(event, os))
            assertEquals(open, vm.sidebarOpen)
            vm.composerSelection = false
            assertTrue(main(event, os))
            assertEquals(!open, vm.sidebarOpen)
        }
    }

    @Test
    fun theWindowsKeyChangesNothing() {
        save(ShortcutAction.NewChat, KeyCombo(ShortcutKey.T, ctrl = true))
        for (key in listOf(Key.T, Key.V, Key.W, Key.Q, Key.H, Key.M, Key.LeftBracket, Key.Comma)) {
            assertFalse("$key", main(press(key, meta = true), HostOs.Windows))
        }
        // Held along with a shortcut, it's ignored as it always was.
        vm.screen = Screen.Settings
        assertTrue(main(press(Key.T, ctrl = true, meta = true), HostOs.Windows))
        assertEquals(Screen.Chat, vm.screen)
        vm.startRecording(ShortcutAction.SearchChats)
        assertTrue(main(press(Key.J, ctrl = true, meta = true), HostOs.Windows))
        waitFor("saved without it") { "\"search_chats\": \"Ctrl+J\"" in saved() }
        assertEquals(0, closed)
    }

    @Test
    fun backIsAltLeftOnWindowsAndCommandBracketOnAMac() {
        fun goesBack(event: KeyEvent, os: HostOs): Boolean {
            vm.screen = Screen.Settings
            val taken = main(event, os)
            assertEquals(taken, vm.screen == Screen.Chat)
            return taken
        }
        assertTrue(goesBack(press(Key.DirectionLeft, alt = true), HostOs.Windows))
        assertFalse(goesBack(press(Key.LeftBracket, meta = true), HostOs.Windows))
        assertFalse(goesBack(press(Key.LeftBracket, ctrl = true), HostOs.Windows))
        assertTrue(goesBack(press(Key.LeftBracket, meta = true), HostOs.MacOS))
        assertFalse("moves by word", goesBack(press(Key.DirectionLeft, alt = true), HostOs.MacOS))
        assertFalse(goesBack(press(Key.LeftBracket, meta = true, shift = true), HostOs.MacOS))
        // In the chat, with nothing to go back to, the key goes on.
        vm.screen = Screen.Chat
        assertFalse(main(press(Key.LeftBracket, meta = true), HostOs.MacOS))
        assertFalse(main(press(Key.DirectionLeft, alt = true), HostOs.Windows))
    }

    @Test
    fun pastingTakesPicturesAndFilesAndLeavesTextToThePromptBar() {
        val png = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
        val picture = File(dir, "picture.png").apply { writeBytes(png) }
        for ((os, paste) in listOf(HostOs.Windows to press(Key.V, ctrl = true), HostOs.MacOS to press(Key.V, meta = true))) {
            copy(DataFlavor.imageFlavor to BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB))
            assertTrue("$os", main(paste, os))
            waitFor("$os: the picture") { vm.attachments.size == 1 && !vm.preparingSend }
            copy(DataFlavor.javaFileListFlavor to listOf(picture))
            assertTrue("$os", main(paste, os))
            waitFor("$os: the file") { vm.attachments.size == 2 && !vm.preparingSend }

            clipboard.setContents(StringSelection("text"), null)
            assertFalse("$os", main(paste, os))
            copy(DataFlavor.imageFlavor to BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB))
            vm.screen = Screen.Settings
            assertFalse("$os: only in the chat", main(paste, os))
            vm.screen = Screen.Chat
            // The other system's key pastes nothing.
            assertFalse("$os", main(press(Key.V, ctrl = os == HostOs.MacOS, meta = os != HostOs.MacOS), os))
            assertEquals(2, vm.attachments.size)
            vm.newChat()
            assertEquals(0, vm.attachments.size)
        }
    }

    @Test
    fun shiftOrOptionWithCommandVNeverAttachesOnAMac() {
        val report = File(dir, "report.pdf").apply { writeText("not a picture, so it would upload at once") }
        copy(
            DataFlavor.javaFileListFlavor to listOf(report),
            DataFlavor.imageFlavor to BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB),
            DataFlavor.stringFlavor to "report.pdf",
        )
        for ((shift, alt, ctrl) in listOf(Triple(true, false, false), Triple(true, true, false), Triple(false, true, false), Triple(false, false, true))) {
            assertFalse(main(press(Key.V, ctrl = ctrl, alt = alt, shift = shift, meta = true), HostOs.MacOS))
            assertEquals(0, vm.attachments.size)
            assertFalse(vm.preparingSend)
        }
        // Windows takes the files with Shift too, as it always did.
        assertTrue(main(press(Key.V, ctrl = true, shift = true), HostOs.Windows))
        assertEquals(listOf("report.pdf"), vm.attachments.map { it.file?.name })
    }

    @Test
    fun aMacKeepsQuitHideAndMinimize() {
        val quick = QuickAsk(vm, scope, grab = { null })
        val keys = listOf(Key.Q to ShortcutKey.Q, Key.H to ShortcutKey.H, Key.M to ShortcutKey.M)
        for ((key, code) in keys) {
            // Even when the settings file gives them to an action,
            val combo = KeyCombo(code, meta = true)
            store.useShortcuts(HostOs.MacOS, mapOf(ShortcutAction.NewChat.id to combo.toString()))
            assertEquals("in use", ShortcutAction.NewChat, vm.shortcutFor(code.awt, ctrl = false, alt = false, shift = false, meta = true))
            vm.screen = Screen.Settings
            assertFalse("$combo", main(press(key, meta = true), HostOs.MacOS))
            assertEquals(Screen.Settings, vm.screen)
            quick.text = "half a question"
            assertFalse("$combo", quickWindowKeys(press(key, meta = true), quick, vm, overlay, HostOs.MacOS))
            assertEquals("half a question", quick.text)
            // and while Settings waits for a shortcut.
            vm.startRecording(ShortcutAction.SearchChats)
            assertFalse("$combo", main(press(key, meta = true), HostOs.MacOS))
            assertEquals(ShortcutProblem.Reserved to combo, vm.recordingProblem)
            vm.stopRecording()
        }
        assertEquals(0, closed)
    }

    @Test
    fun aMacsOwnEditingKeysPassTheWindow() {
        store.useShortcuts(HostOs.MacOS)
        val arrows = listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)
        for (screen in listOf(Screen.Chat, Screen.Settings)) for (shift in listOf(false, true)) {
            vm.screen = screen
            arrows.forEach { assertFalse("Command", main(press(it, meta = true, shift = shift), HostOs.MacOS)) }
            arrows.forEach { assertFalse("Option", main(press(it, alt = true, shift = shift), HostOs.MacOS)) }
            assertEquals(screen, vm.screen)
        }
        // With both, up and down are the previous and next chat.
        arrows.take(2).forEach { assertTrue(main(press(it, alt = true, meta = true), HostOs.MacOS)) }
        arrows.drop(2).forEach { assertFalse(main(press(it, alt = true, meta = true), HostOs.MacOS)) }
    }

    @Test
    fun commandWClosesTheWindowOnAMacOnly() {
        assertTrue(main(press(Key.W, meta = true), HostOs.MacOS))
        assertEquals(1, closed)
        assertFalse(main(press(Key.W, meta = true, shift = true), HostOs.MacOS))
        assertFalse(main(press(Key.W, ctrl = true), HostOs.MacOS))
        assertFalse(main(press(Key.W, ctrl = true), HostOs.Windows))
        assertFalse(main(press(Key.W, meta = true), HostOs.Windows))
        assertEquals(1, closed)
    }

    @Test
    fun recordingOnAMacTakesCommandAndRefusesOptionAlone() {
        vm.startRecording(ShortcutAction.NewChat)
        assertTrue(main(press(Key.N, alt = true), HostOs.MacOS))
        assertEquals(ShortcutProblem.NeedsModifier to KeyCombo(ShortcutKey.N, alt = true), vm.recordingProblem)
        // With Command these edit text. Only Delete by itself removes the shortcut.
        assertTrue(main(press(Key.Backspace, meta = true), HostOs.MacOS))
        assertEquals(ShortcutProblem.Reserved to KeyCombo(ShortcutKey.Backspace, meta = true), vm.recordingProblem)
        assertEquals(ShortcutAction.NewChat, vm.recording)
        assertTrue(main(press(Key.K, shift = true, meta = true), HostOs.MacOS))
        assertNull(vm.recording)
        waitFor("saved") { "\"new_chat\": \"Shift+Cmd+K\"" in saved() }
        vm.startRecording(ShortcutAction.NewChat)
        assertTrue(main(press(Key.Backspace), HostOs.MacOS))
        assertNull(vm.recording)
        waitFor("removed") { "\"new_chat\": \"\"" in saved() }
    }

    @Test
    fun aCharacterTypedWithCtrlIsDroppedOnAMacOnly() {
        assertTrue(main(press(Key.Unknown, ctrl = true, type = KeyEventType.Unknown), HostOs.MacOS))
        assertFalse(main(press(Key.Unknown, type = KeyEventType.Unknown), HostOs.MacOS))
        assertFalse("Option types", main(press(Key.Unknown, alt = true, type = KeyEventType.Unknown), HostOs.MacOS))
        // AltGr is Ctrl+Alt on Windows, and types too.
        assertFalse(main(press(Key.Unknown, ctrl = true, alt = true, type = KeyEventType.Unknown), HostOs.Windows))
        assertFalse(main(press(Key.One, ctrl = true, type = KeyEventType.KeyUp), HostOs.MacOS))
    }

    /** Compose edits the way the system it runs on does, so this only says something on a Mac. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aMacsOwnEditingKeysStillReachTheText() {
        assumeTrue("The text field's keys are those of the system it runs on", HostOs.current == HostOs.MacOS)
        runDesktopComposeUiTest(width = 480, height = 300) {
            var text by mutableStateOf("one two three")
            setContent {
                DudanTheme {
                    Box(Modifier.fillMaxSize().onPreviewKeyEvent { main(it) }, contentAlignment = Alignment.BottomCenter) {
                        Composer(
                            text = text, onTextChange = { text = it }, placeholder = "Draft",
                            attachments = emptyList(), onRemoveAttachment = {},
                            busy = false, onAddClick = {}, onSend = {}, onStop = {}, clipboard = { clipboard },
                        )
                    }
                }
            }
            fun press(modifier: Key, key: Key) = composer().performKeyInput { withKeyDown(modifier) { pressKey(key) } }
            fun selection() = composer().fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
            composer().performClick()
            composer().performTextInputSelection(TextRange(text.length))
            press(Key.AltLeft, Key.DirectionLeft)
            assertEquals("by word", TextRange(8), selection())
            press(Key.MetaLeft, Key.DirectionLeft)
            assertEquals("to the start", TextRange(0), selection())
            composer().performKeyInput { withKeyDown(Key.ShiftLeft) { withKeyDown(Key.MetaLeft) { pressKey(Key.DirectionRight) } } }
            assertEquals("selects to the end", TextRange(0, 13), selection())
            // With Shift or Option too, Command+V asks for plain text and never pastes the formatting.
            copy(DataFlavor.selectionHtmlFlavor to "<p><strong>One</strong> and <em>two</em></p>", DataFlavor.stringFlavor to "One and two")
            assertEquals("**One** and _two_", clipboardMarkdown { clipboard })
            composer().performTextInputSelection(TextRange(4, 7))
            for (extra in listOf(listOf(Key.ShiftLeft), listOf(Key.AltLeft, Key.ShiftLeft))) {
                composer().performKeyInput {
                    extra.forEach { keyDown(it) }
                    withKeyDown(Key.MetaLeft) { pressKey(Key.V) }
                    extra.forEach { keyUp(it) }
                }
                assertEquals("one two three", text)
                assertEquals(TextRange(4, 7), selection())
            }
            press(Key.MetaLeft, Key.DirectionUp)
            assertEquals("to the top", TextRange(0), selection())
            press(Key.MetaLeft, Key.DirectionDown)
            assertEquals("to the bottom", TextRange(13), selection())
            press(Key.AltLeft, Key.Backspace)
            assertEquals("one two ", text)
            press(Key.MetaLeft, Key.Z)
            assertEquals("one two three", text)
            press(Key.MetaLeft, Key.A)
            assertEquals(TextRange(0, 13), selection())
            press(Key.MetaLeft, Key.DirectionRight)
            press(Key.MetaLeft, Key.Backspace)
            assertEquals("", text)
        }
    }

    @Test
    fun theQuickQuestionClosesWithCommandWOnAMacAndKeepsItsShortcuts() {
        val quick = QuickAsk(vm, scope, grab = { null })
        fun quick(event: KeyEvent, os: HostOs) = quickWindowKeys(event, quick, vm, overlay, os)
        quick.open()
        assertFalse(quick(press(Key.W, meta = true), HostOs.Windows))
        assertFalse(quick(press(Key.W, ctrl = true), HostOs.Windows))
        listOf(Key.Q, Key.H, Key.M).forEach { assertFalse("$it", quick(press(it, meta = true), HostOs.MacOS)) }
        assertTrue(quick.visible)
        for (os in listOf(HostOs.Windows, HostOs.MacOS)) {
            fun default(action: ShortcutAction) = press(action.defaultFor(os)!!).also { store.useShortcuts(os) }
            quick.text = "half a question"
            assertTrue(quick(default(ShortcutAction.NewChat), os))
            assertEquals("", quick.text)
            val size = vm.prefs.value.textScale
            assertTrue(quick(default(ShortcutAction.TextBigger), os))
            waitFor("bigger text") { vm.prefs.value.textScale > size }
            assertFalse("not one of its own", quick(default(ShortcutAction.OpenSettings), os))
        }
        assertTrue(quick(press(Key.W, meta = true), HostOs.MacOS))
        assertFalse(quick.visible)
        quick.open()
        assertTrue(quick(press(Key.Escape), HostOs.Windows))
        assertFalse(quick.visible)
    }
}
