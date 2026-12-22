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
            "quick_ask" to "Alt+Shift+Cmd+Space", "new_chat" to "Cmd+N", "search_chats" to "Cmd+K", "toggle_sidebar" to "Cmd+B",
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

    /** As when a new version turns on read aloud or adds a shortcut whose keys the user already gave to something else. */
    @Test
    fun onAMacASavedChoiceWinsOverAnotherActionsDefault() {
        val withDefaults = ShortcutAction.entries.filter { it.defaultFor(HostOs.MacOS) != null }
        for (displaced in withDefaults) for (action in ShortcutAction.entries - displaced - ShortcutAction.Call) {
            val keys = displaced.defaultFor(HostOs.MacOS)!!
            val saved = mapOf(action.id to keys.toString())
            val resolved = Shortcuts.resolve(saved, HostOs.MacOS)
            assertEquals("$action on the keys of $displaced", macDefaults + (action to keys) + (displaced to null), resolved)
            assertEquals(action, Shortcuts.owner(keys, resolved))
            assertEquals(mapOf(displaced to keys), Shortcuts.lost(saved, HostOs.MacOS))
            assertEquals(mapOf(action.id to keys.toString()), saved)
            // Other keys for the first give the second its default back.
            assertEquals(keys, Shortcuts.resolve(mapOf(action.id to "Ctrl+F9"), HostOs.MacOS)[displaced])
        }
    }

    @Test
    fun onlyAnotherActionsSavedKeysTakeADefaultOnAMac() {
        // Two choices on the same keys both stay, the default itself included.
        val both = Shortcuts.resolve(mapOf("settings" to "Cmd+K", "search_chats" to "Cmd+K", "new_chat" to "Cmd+T", "settle_chat" to "Cmd+T"), HostOs.MacOS)
        listOf(ShortcutAction.OpenSettings, ShortcutAction.SearchChats).forEach { assertEquals("Cmd+K", both[it].toString()) }
        listOf(ShortcutAction.NewChat, ShortcutAction.SettleChat).forEach { assertEquals("Cmd+T", both[it].toString()) }
        // No keys, unknown ones and an action this version doesn't have take nothing.
        val none = Shortcuts.resolve(mapOf("settings" to "", "new_chat" to "Cmd+Hyper", "later" to "Shift+Cmd+U"), HostOs.MacOS)
        assertEquals(macDefaults + (ShortcutAction.OpenSettings to null) + (ShortcutAction.NewChat to null), none)
    }

    /** Their keys, saved on Windows, were free on a Mac that didn't have them yet. */
    @Test
    fun onAMacTheQuickQuestionAndReadAloudLoseSavedKeysToWhoeverHasThemToo() {
        val keys = KeyCombo(ShortcutKey.J, ctrl = true, alt = true)
        fun saved(vararg actions: ShortcutAction) = actions.associate { it.id to keys.toString() }
        val late = listOf(ShortcutAction.QuickAsk, ShortcutAction.ReadAloud)
        for (action in ShortcutAction.entries - late - ShortcutAction.Call) {
            for (returning in late) for (saved in listOf(saved(returning, action), saved(action, returning))) {
                assertEquals("$returning and $action", macDefaults + (action to keys) + (returning to null), Shortcuts.resolve(saved, HostOs.MacOS))
                assertEquals(mapOf(returning to keys), Shortcuts.lost(saved, HostOs.MacOS))
            }
            val three = saved(ShortcutAction.QuickAsk, ShortcutAction.ReadAloud, action)
            assertEquals(macDefaults + (action to keys) + late.associateWith { null }, Shortcuts.resolve(three, HostOs.MacOS))
        }
        // Read aloud came last, so it gives way to the quick question.
        assertEquals(mapOf(ShortcutAction.ReadAloud to keys), Shortcuts.lost(saved(ShortcutAction.QuickAsk, ShortcutAction.ReadAloud), HostOs.MacOS))
        // With the keys to itself, each has what was saved.
        late.forEach { assertEquals(macDefaults + (it to keys), Shortcuts.resolve(saved(it), HostOs.MacOS)) }
    }

    /** Keys saved for a call in a profile from Windows, where calls are. A Mac has none, so they hold nothing there. */
    @Test
    fun onAMacASavedCallTakesNoKeysFromAnotherAction() {
        val keys = KeyCombo(ShortcutKey.J, ctrl = true, alt = true)
        for (saved in listOf(mapOf("call" to "Ctrl+Alt+J", "quick_ask" to "Ctrl+Alt+J"), mapOf("quick_ask" to "Ctrl+Alt+J", "call" to "Ctrl+Alt+J"))) {
            assertEquals(macDefaults + (ShortcutAction.QuickAsk to keys), Shortcuts.resolve(saved, HostOs.MacOS))
            assertEquals(emptyMap<ShortcutAction, KeyCombo>(), Shortcuts.lost(saved, HostOs.MacOS))
            // On Windows both keep them, as they always did.
            assertEquals(defaults + (ShortcutAction.QuickAsk to keys) + (ShortcutAction.Call to keys), Shortcuts.resolve(saved, HostOs.Windows))
        }
        for (action in ShortcutAction.entries.filter { it.defaultFor(HostOs.MacOS) != null }) {
            val taken = mapOf("call" to action.defaultFor(HostOs.MacOS).toString())
            assertEquals("a call on the default of $action", macDefaults, Shortcuts.resolve(taken, HostOs.MacOS))
        }
        // Alone it has no keys either, and its keys are free to record for another action.
        val alone = Shortcuts.resolve(mapOf("call" to "Ctrl+Alt+J"), HostOs.MacOS)
        assertEquals(macDefaults, alone)
        assertNull(Shortcuts.problem(ShortcutAction.QuickAsk, keys, alone, HostOs.MacOS))
        assertEquals(keys, Shortcuts.resolve(mapOf("call" to "Ctrl+Alt+J"), HostOs.Windows)[ShortcutAction.Call])
    }

    /**
     * A profile that goes from Windows to a Mac and back. The keys saved for a call are free on a Mac, so a local
     * action can get them there, and the call's entry stays saved. Back on Windows both have the keys, as on main.
     */
    @Test
    fun keysSavedForACallAndGivenToALocalActionOnAMacAreHeldByBothBackOnWindows() {
        val keys = KeyCombo(ShortcutKey.J, ctrl = true, alt = true)
        val fromWindows = mapOf(ShortcutAction.Call.id to keys.toString())
        assertEquals(defaults + (ShortcutAction.Call to keys), Shortcuts.resolve(fromWindows, HostOs.Windows))
        for (action in ShortcutAction.entries.filter { !it.global }) {
            // On a Mac the call has no keys, so recording them for a local action finds them free.
            val onMac = Shortcuts.resolve(fromWindows, HostOs.MacOS)
            assertNull(onMac[ShortcutAction.Call])
            assertNull("$action", Shortcuts.problem(action, keys, onMac, HostOs.MacOS))
            val saved = fromWindows + (action.id to keys.toString())
            assertEquals("$action on a Mac", macDefaults + (action to keys), Shortcuts.resolve(saved, HostOs.MacOS))
            assertEquals(emptyMap<ShortcutAction, KeyCombo>(), Shortcuts.lost(saved, HostOs.MacOS))
            // Back on Windows both entries are there, and both resolve to the keys, without a lost one to warn about.
            assertEquals(mapOf("call" to "Ctrl+Alt+J", action.id to "Ctrl+Alt+J"), saved)
            assertEquals("$action back on Windows", defaults + (ShortcutAction.Call to keys) + (action to keys), Shortcuts.resolve(saved, HostOs.Windows))
            assertEquals(emptyMap<ShortcutAction, KeyCombo>(), Shortcuts.lost(saved, HostOs.Windows))
        }
    }

    @Test
    fun onWindowsTwoSavedChoicesOnTheSameKeysBothStay() {
        val keys = KeyCombo(ShortcutKey.J, ctrl = true, alt = true)
        for (os in listOf(HostOs.Windows, HostOs.Other)) for (one in ShortcutAction.entries) for (other in ShortcutAction.entries - one) {
            val saved = mapOf(one.id to keys.toString(), other.id to keys.toString())
            assertEquals("$os: $one and $other", defaults + (one to keys) + (other to keys), Shortcuts.resolve(saved, os))
            assertEquals(emptyMap<ShortcutAction, KeyCombo>(), Shortcuts.lost(saved, os))
        }
    }

    /** Only a settings file changed by hand has this there, and it has always meant that both keep the keys. */
    @Test
    fun onWindowsADefaultStaysNextToTheSameKeysSavedForAnother() {
        for (os in listOf(HostOs.Windows, HostOs.Other)) for (owner in ShortcutAction.entries.filter { it.defaultFor(os) != null }) for (action in ShortcutAction.entries - owner) {
            val keys = owner.defaultFor(os)!!
            assertEquals("$os: $action on the keys of $owner", defaults + (action to keys), Shortcuts.resolve(mapOf(action.id to keys.toString()), os))
        }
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
