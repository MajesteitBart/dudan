package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GlobalShortcutTest {
    /** [answer] stands in for Win32, so this runs on every system and takes no real keys. */
    private fun shortcut(answer: () -> Boolean) = object : GlobalShortcut(onPress = {}) {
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
    fun whetherItIsSupportedIsKnownWithoutStartingIt() =
        assertEquals(HostOs.current == HostOs.Windows, GlobalShortcut.isSupported())

    @Test(timeout = 1_000)
    fun keysAnotherAppHoldsAreNotUnsupported() {
        val shortcut = shortcut { false }
        assertEquals(ShortcutStart.HeldByAnotherApp, shortcut.start())
        shortcut.stop()
    }
}
