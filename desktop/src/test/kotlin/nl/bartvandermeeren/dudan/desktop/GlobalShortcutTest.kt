package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalShortcutTest {
    private val combo = KeyCombo(ShortcutKey.Space, ctrl = true, alt = true)

    @Test
    fun eachSystemGetsItsOwnVersion() {
        assertTrue(GlobalShortcut.create(combo, HostOs.Windows) {} is WindowsGlobalShortcut)
        assertTrue(GlobalShortcut.create(combo, HostOs.MacOS) {} is MacGlobalShortcut)
        // No native code at all behind this one, so there is nothing that can fail to load.
        assertSame(UnsupportedGlobalShortcut, GlobalShortcut.create(combo, HostOs.Other) {})
        assertEquals(ShortcutStart.Unsupported, UnsupportedGlobalShortcut.start())
        UnsupportedGlobalShortcut.stop()
    }

    @Test
    fun windowsLeavesAMacsCommandKeysAlone() {
        assertSame(UnsupportedGlobalShortcut, GlobalShortcut.create(KeyCombo(ShortcutKey.Space, meta = true), HostOs.Windows) {})
        assertSame(UnsupportedGlobalShortcut, GlobalShortcut.create(combo.copy(meta = true), HostOs.Windows) {})
    }

    /** [answer] stands in for Win32, so this runs on every system and takes no real keys. */
    private fun shortcut(answer: () -> Boolean) = object : WindowsGlobalShortcut(onPress = {}) {
        override fun register() = answer()
    }

    @Test(timeout = 1_000)
    fun withoutWin32ItIsUnsupportedInsteadOfHanging() {
        var hotkeyThread: Thread? = null
        var uncaught: Throwable? = null
        val shortcut = shortcut {
            hotkeyThread = Thread.currentThread().apply { setUncaughtExceptionHandler { _, error -> uncaught = error } }
            throw UnsatisfiedLinkError("no user32 here")
        }
        // Twice, since Reset all in Settings starts the default keys again.
        repeat(2) {
            assertEquals(ShortcutStart.Unsupported, shortcut.start())
            hotkeyThread?.join()
            assertNull(uncaught)
            shortcut.stop()
        }
    }

    /** Without keys nothing is started, and Settings still has to know. */
    @Test
    fun whetherItIsSupportedIsKnownWithoutStartingIt() {
        // Windows asks for Win32 itself, which only a PC has.
        assertEquals(HostOs.current == HostOs.Windows, GlobalShortcut.isSupported(HostOs.Windows))
        assertTrue(GlobalShortcut.isSupported(HostOs.MacOS))
        assertFalse(GlobalShortcut.isSupported(HostOs.Other))
    }

    @Test(timeout = 1_000)
    fun keysAnotherAppHoldsAreNotUnsupported() {
        val shortcut = shortcut { false }
        assertEquals(ShortcutStart.HeldByAnotherApp, shortcut.start())
        shortcut.stop()
    }
}
