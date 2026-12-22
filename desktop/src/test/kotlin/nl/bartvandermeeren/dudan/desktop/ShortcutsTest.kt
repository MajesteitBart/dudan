package nl.bartvandermeeren.dudan.desktop

import java.awt.event.KeyEvent
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutsTest {
    private val defaults = Shortcuts.resolve(emptyMap())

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
        val resolved = Shortcuts.resolve(mapOf("new_chat" to "Ctrl+Shift+N", "read_aloud" to ""))
        assertEquals(KeyCombo(ShortcutKey.N, ctrl = true, shift = true), resolved[ShortcutAction.NewChat])
        assertNull(resolved[ShortcutAction.ReadAloud])
        assertEquals(ShortcutAction.QuickAsk.default, resolved[ShortcutAction.QuickAsk])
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
        val combos = defaults.values.filterNotNull()
        assertEquals(combos.size, combos.toSet().size)
        defaults.forEach { (action, combo) -> assertNull("$action", combo?.let { Shortcuts.problem(action, it, defaults) }) }
    }

    @Test
    fun typingAndEditingKeysAreRefused() {
        assertEquals(ShortcutProblem.NeedsModifier, Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.N), defaults))
        assertEquals(ShortcutProblem.NeedsModifier, Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.N, shift = true), defaults))
        // A function key types nothing, so it may stand alone in the window, but not over every app.
        assertNull(Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.F2), defaults))
        assertEquals(ShortcutProblem.NeedsModifier, Shortcuts.problem(ShortcutAction.QuickAsk, KeyCombo(ShortcutKey.F2), defaults))
        assertEquals(ShortcutProblem.Reserved, Shortcuts.problem(ShortcutAction.NewChat, KeyCombo(ShortcutKey.C, ctrl = true), defaults))
        assertEquals(ShortcutProblem.Reserved, Shortcuts.problem(ShortcutAction.NextChat, KeyCombo(ShortcutKey.Right, ctrl = true, shift = true), defaults))
    }

    @Test
    fun aComboAnotherActionHasIsInUse() {
        val combo = KeyCombo(ShortcutKey.N, ctrl = true)
        assertEquals(ShortcutProblem.InUse, Shortcuts.problem(ShortcutAction.OpenSettings, combo, defaults))
        assertEquals(ShortcutAction.NewChat, Shortcuts.owner(combo, defaults))
        // Its own combo again is fine.
        assertNull(Shortcuts.problem(ShortcutAction.NewChat, combo, defaults))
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
}
