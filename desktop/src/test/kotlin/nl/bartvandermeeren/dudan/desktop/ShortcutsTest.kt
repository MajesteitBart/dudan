package nl.bartvandermeeren.dudan.desktop

import java.awt.event.KeyEvent
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutsTest {
    private val defaults = Shortcuts.resolve(emptyMap(), HostOs.Windows)
    private val macDefaults = Shortcuts.resolve(emptyMap(), HostOs.MacOS)

    /** Every way to hold the [names] down, as the saved form writes them: "", "Ctrl+", "Ctrl+Alt+" and so on. */
    private fun prefixes(vararg names: String): List<String> =
        names.fold(listOf("")) { made, name -> made + made.map { "$it$name+" } }

    @Test
    fun combosRoundTripThroughTheirSavedForm() {
        listOf(
            KeyCombo(ShortcutKey.Space, ctrl = true, alt = true),
            KeyCombo(ShortcutKey.Equals, ctrl = true),
            KeyCombo(ShortcutKey.NumPlus, ctrl = true, shift = true),
            KeyCombo(ShortcutKey.F5),
            KeyCombo(ShortcutKey.Up, alt = true),
        ).forEach { assertEquals(it, KeyCombo.parse(it.toString())) }
        assertEquals("Ctrl+Alt+Space", KeyCombo(ShortcutKey.Space, ctrl = true, alt = true).toString())
        assertNull(KeyCombo.parse(""))
        assertNull(KeyCombo.parse("Ctrl+Hyper"))
    }

    @Test
    fun whatAWindowsProfileCanHoldReadsAndWritesTheSame() {
        val seen = mutableSetOf<String>()
        for (key in ShortcutKey.entries) for (prefix in prefixes("Ctrl", "Alt", "Shift")) {
            val saved = prefix + key.label
            val combo = KeyCombo.parse(saved)!!
            assertEquals(saved, combo.toString())
            assertEquals(KeyCombo(key, "Ctrl" in prefix, "Alt" in prefix, "Shift" in prefix), combo)
            seen += saved
        }
        assertEquals(ShortcutKey.entries.size * 8, seen.size)
        assertTrue("Num +" in seen && "Ctrl+Alt+Shift+Num -" in seen)
    }

    @Test
    fun commandIsSavedLastAsCmd() {
        for (key in ShortcutKey.entries) for (prefix in prefixes("Ctrl", "Alt", "Shift", "Cmd")) {
            assertEquals(prefix + key.label, KeyCombo.parse(prefix + key.label).toString())
        }
        assertEquals("Shift+Cmd+U", KeyCombo(ShortcutKey.U, shift = true, meta = true).toString())
        assertEquals("Alt+Cmd+Up", KeyCombo(ShortcutKey.Up, alt = true, meta = true).toString())
        assertEquals("Shift+Cmd+U", KeyCombo.parse("cmd+shift+u").toString())
        listOf("Cmd+", "Cmd+Hyper", "Cmd", "Meta+N", "Win+N", "⌘N").forEach { assertNull(it, KeyCombo.parse(it)) }
    }

    @Test
    fun eachSystemHasItsOwnDefaults() {
        val windows = mapOf(
            "quick_ask" to "Ctrl+Alt+Space", "new_chat" to "Ctrl+N", "search_chats" to "Ctrl+K", "toggle_sidebar" to "Ctrl+B",
            "previous_chat" to "Alt+Up", "next_chat" to "Alt+Down", "settle_chat" to "Ctrl+E", "read_aloud" to "Ctrl+Shift+U",
            "text_bigger" to "Ctrl+=", "text_smaller" to "Ctrl+-", "text_reset" to "Ctrl+0", "settings" to "Ctrl+,",
        )
        val mac = mapOf(
            "quick_ask" to "Ctrl+Alt+Space", "new_chat" to "Cmd+N", "search_chats" to "Cmd+K", "toggle_sidebar" to "Cmd+B",
            "previous_chat" to "Alt+Cmd+Up", "next_chat" to "Alt+Cmd+Down", "settle_chat" to "Cmd+E", "read_aloud" to "Shift+Cmd+U",
            "text_bigger" to "Cmd+=", "text_smaller" to "Cmd+-", "text_reset" to "Cmd+0", "settings" to "Cmd+,",
        )
        fun defaults(os: HostOs) = ShortcutAction.entries.mapNotNull { action -> action.defaultFor(os)?.let { action.id to it.toString() } }.toMap()
        assertEquals(windows, defaults(HostOs.Windows))
        assertEquals(windows, defaults(HostOs.Other))
        assertEquals(mac, defaults(HostOs.MacOS))
        // A call costs money: no system gives it keys by itself.
        HostOs.entries.forEach { assertNull(ShortcutAction.Call.defaultFor(it)) }
    }

    @Test
    fun theGlobalShortcutUsesWindowsOwnKeyCodes() {
        // AWT and Win32 agree on letters and Space, not on punctuation.
        assertEquals(0x20, ShortcutKey.Space.win)
        assertEquals(KeyEvent.VK_EQUALS, ShortcutKey.Equals.awt)
        assertEquals(0xBB, ShortcutKey.Equals.win)
        val quick = KeyCombo(ShortcutKey.Space, ctrl = true, alt = true)
        assertEquals(GlobalShortcut.MOD_CONTROL or GlobalShortcut.MOD_ALT, quick.winModifiers)
    }

    @Test
    fun aSavedChoiceReplacesTheDefaultAndAnEmptyOneRemovesIt() {
        val resolved = Shortcuts.resolve(mapOf("new_chat" to "Ctrl+Shift+N", "read_aloud" to ""), HostOs.Windows)
        assertEquals(KeyCombo(ShortcutKey.N, ctrl = true, shift = true), resolved[ShortcutAction.NewChat])
        assertNull(resolved[ShortcutAction.ReadAloud])
        assertEquals(ShortcutAction.QuickAsk.defaultFor(HostOs.Windows), resolved[ShortcutAction.QuickAsk])
    }

    @Test
    fun aMacKeepsAChoiceMadeWithCtrl() {
        val resolved = Shortcuts.resolve(mapOf("new_chat" to "Ctrl+T", "next_chat" to "Alt+J", "read_aloud" to ""), HostOs.MacOS)
        assertEquals("Ctrl+T", resolved[ShortcutAction.NewChat].toString())
        assertEquals("Alt+J", resolved[ShortcutAction.NextChat].toString())
        assertNull(resolved[ShortcutAction.ReadAloud])
        assertEquals("Cmd+K", resolved[ShortcutAction.SearchChats].toString())
    }

    @Test
    fun aProfileFromAMacHasNoCommandShortcutsOnWindows() {
        // As before Command could be saved, when this was unknown text. Its Ctrl+Alt alone must not reach RegisterHotKey.
        val resolved = Shortcuts.resolve(mapOf("quick_ask" to "Ctrl+Alt+Cmd+Space", "new_chat" to "Cmd+T", "settle_chat" to "Ctrl+S"), HostOs.Windows)
        assertNull(resolved[ShortcutAction.QuickAsk])
        assertNull(resolved[ShortcutAction.NewChat])
        assertEquals("Ctrl+S", resolved[ShortcutAction.SettleChat].toString())
    }

    @Test
    fun theDefaultsDontClash() {
        for ((os, defaults) in listOf(HostOs.Windows to defaults, HostOs.MacOS to macDefaults)) {
            val combos = defaults.values.filterNotNull()
            assertEquals(combos.size, combos.toSet().size)
            defaults.forEach { (action, combo) -> assertNull("$action", combo?.let { Shortcuts.problem(action, it, defaults, os) }) }
        }
    }

    @Test
    fun typingAndEditingKeysAreRefused() {
        assertEquals(ShortcutProblem.NeedsModifier, Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.N), defaults, HostOs.Windows))
        assertEquals(ShortcutProblem.NeedsModifier, Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.N, shift = true), defaults, HostOs.Windows))
        // A function key types nothing, so it may stand alone in the window, but not over every app.
        assertNull(Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.F2), defaults, HostOs.Windows))
        assertEquals(ShortcutProblem.NeedsModifier, Shortcuts.problem(ShortcutAction.QuickAsk, KeyCombo(ShortcutKey.F2), defaults, HostOs.Windows))
        assertEquals(ShortcutProblem.Reserved, Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.C, ctrl = true), defaults, HostOs.Windows))
        assertEquals(ShortcutProblem.Reserved, Shortcuts.problem(ShortcutAction.NextChat, KeyCombo(ShortcutKey.Right, ctrl = true, shift = true), defaults, HostOs.Windows))
    }

    @Test
    fun aComboAnotherActionHasIsInUse() {
        val combo = KeyCombo(ShortcutKey.N, ctrl = true)
        assertEquals(ShortcutProblem.InUse, Shortcuts.problem(ShortcutAction.OpenSettings, combo, defaults, HostOs.Windows))
        assertEquals(ShortcutAction.NewChat, Shortcuts.owner(combo, defaults))
        // Its own combo again is fine.
        assertNull(Shortcuts.problem(ShortcutAction.NewChat, combo, defaults, HostOs.Windows))
    }

    @Test
    fun matchingNeedsTheExactModifiers() {
        val combo = KeyCombo(ShortcutKey.U, ctrl = true, shift = true)
        assertTrue(combo.matches(KeyEvent.VK_U, ctrl = true, alt = false, shift = true))
        assertTrue(!combo.matches(KeyEvent.VK_U, ctrl = true, alt = false, shift = false))
        assertTrue(!combo.matches(KeyEvent.VK_U, ctrl = true, alt = true, shift = true))
        assertTrue(!combo.matches(KeyEvent.VK_U, ctrl = true, alt = false, shift = true, meta = true))
        assertTrue(!combo.copy(meta = true).matches(KeyEvent.VK_U, ctrl = true, alt = false, shift = true))
    }

    @Test
    fun windowsRefusesExactlyWhatItAlwaysDid() {
        val reserved = setOf(
            "Ctrl+A", "Ctrl+C", "Ctrl+V", "Ctrl+X", "Ctrl+Z", "Ctrl+Y", "Ctrl+Shift+Z", "Ctrl+Insert",
            "Ctrl+Backspace", "Ctrl+Delete", "Ctrl+Left", "Ctrl+Right", "Ctrl+Home", "Ctrl+End",
            "Ctrl+Shift+Backspace", "Ctrl+Shift+Delete", "Ctrl+Shift+Left", "Ctrl+Shift+Right", "Ctrl+Shift+Home", "Ctrl+Shift+End",
            "Alt+F4", "Alt+Tab", "Alt+Space",
        )
        for (key in ShortcutKey.entries) for (prefix in prefixes("Ctrl", "Alt", "Shift")) for (action in listOf(ShortcutAction.NewChat, ShortcutAction.QuickAsk)) {
            val text = prefix + key.label
            val typed = "Ctrl" !in prefix && "Alt" !in prefix && (action == ShortcutAction.QuickAsk || !Regex("F[0-9]+").matches(key.label))
            val expected = when {
                typed -> ShortcutProblem.NeedsModifier
                text in reserved -> ShortcutProblem.Reserved
                else -> null
            }
            assertEquals("$action $text", expected, Shortcuts.problem(action, KeyCombo.parse(text)!!, emptyMap(), HostOs.Windows))
        }
    }

    @Test
    fun aMacRefusesItsOwnEditingAndSystemKeys() {
        val byWordAndLine = listOf("Backspace", "Delete", "Left", "Right", "Up", "Down").flatMap { listOf("Alt+$it", "Alt+Shift+$it", "Cmd+$it", "Shift+Cmd+$it") }
        val reserved = byWordAndLine + listOf(
            "Cmd+A", "Cmd+C", "Cmd+V", "Cmd+X", "Cmd+Z", "Cmd+Y", "Shift+Cmd+Z",
            "Cmd+Q", "Cmd+W", "Cmd+H", "Cmd+M", "Cmd+Tab", "Cmd+Space",
            "Shift+Cmd+Q", "Ctrl+Cmd+Q", "Alt+Cmd+H", "Shift+Cmd+Tab", "Cmd+[",
            "Ctrl+Cmd+Space", "Alt+Cmd+Space", "Shift+Cmd+Space",
        )
        for (key in ShortcutKey.entries) for (prefix in prefixes("Ctrl", "Alt", "Shift", "Cmd")) for (action in listOf(ShortcutAction.NewChat, ShortcutAction.QuickAsk)) {
            val text = prefix + key.label
            // Option types characters on a Mac, so on its own it isn't enough, and neither is Shift.
            val typed = "Ctrl" !in prefix && "Cmd" !in prefix && (action == ShortcutAction.QuickAsk || !Regex("F[0-9]+").matches(key.label))
            val expected = when {
                text in reserved -> ShortcutProblem.Reserved
                typed -> ShortcutProblem.NeedsModifier
                else -> null
            }
            assertEquals("$action $text", expected, Shortcuts.problem(action, KeyCombo.parse(text)!!, emptyMap(), HostOs.MacOS))
        }
        // What the rules above come down to.
        fun problem(text: String, action: ShortcutAction = ShortcutAction.NewChat) = Shortcuts.problem(action, KeyCombo.parse(text)!!, macDefaults, HostOs.MacOS)
        assertEquals(ShortcutProblem.NeedsModifier, problem("Alt+T"))
        assertEquals(ShortcutProblem.NeedsModifier, problem("Alt+Shift+T", ShortcutAction.QuickAsk))
        assertNull(problem("Cmd+T"))
        assertNull(problem("Ctrl+T"))
        assertNull(problem("Alt+Cmd+Left"))
        assertEquals(ShortcutProblem.InUse, problem("Cmd+K"))
    }
}
