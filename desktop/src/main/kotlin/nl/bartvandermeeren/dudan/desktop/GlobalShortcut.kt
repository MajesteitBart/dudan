package nl.bartvandermeeren.dudan.desktop

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.util.concurrent.CountDownLatch
import javax.swing.SwingUtilities
import nl.bartvandermeeren.dudan.desktop.platform.HostOs

/**
 * How [GlobalShortcut.start] went: the keys are ours, another app has them, the system refused them for another
 * reason, this system has no global shortcuts, or the answer is still to come.
 */
enum class ShortcutStart { Registered, HeldByAnotherApp, Failed, Unsupported, Pending }

/**
 * A system-wide shortcut, so dudan hears it over every other app, the way the phone's side button reaches
 * the assistant.
 */
interface GlobalShortcut {
    /** Takes the keys. The UI thread waits for this, so a version that can't answer at once says [ShortcutStart.Pending]. */
    fun start(): ShortcutStart

    /** Lets the keys go, if they were taken. */
    fun stop()

    companion object {
        /**
         * The version for [os], with [combo] in that system's own codes. A press runs [onPress] on the UI thread. So does
         * [onAnswer] with the answer after a [ShortcutStart.Pending], unless [stop] came first, and [onStuck] when the
         * system kept the keys after [stop].
         */
        fun create(
            combo: KeyCombo,
            os: HostOs = HostOs.current,
            onAnswer: (ShortcutStart) -> Unit = {},
            onStuck: () -> Unit = {},
            onPress: () -> Unit,
        ): GlobalShortcut = when (os) {
            // Command comes from a Mac's profile. Windows has no such key, and "Cmd+Space" without it would take Space itself.
            HostOs.Windows -> if (combo.meta) UnsupportedGlobalShortcut else WindowsGlobalShortcut(combo.winModifiers, combo.key.win, onPress)
            HostOs.MacOS -> MacGlobalShortcut(combo.macModifiers, combo.key.mac, onPress, onAnswer, onStuck)
            HostOs.Other -> UnsupportedGlobalShortcut
        }

        /** Whether [start] could work here at all, before there are keys to try it with. */
        fun isSupported(os: HostOs = HostOs.current): Boolean = when (os) {
            HostOs.Windows -> WindowsGlobalShortcut.isSupported()
            // Every macOS has Carbon. Loading it just to be sure would hold up the UI thread, and [start] finds out anyway.
            HostOs.MacOS -> true
            HostOs.Other -> false
        }

        // RegisterHotKey's modifier flags.
        const val MOD_ALT = 0x0001
        const val MOD_CONTROL = 0x0002
        const val MOD_SHIFT = 0x0004
    }
}

/** For a system dudan has no version for: it takes no keys and loads nothing. */
object UnsupportedGlobalShortcut : GlobalShortcut {
    override fun start() = ShortcutStart.Unsupported
    override fun stop() = Unit
}

/**
 * The Windows version, through Win32 RegisterHotKey. Windows delivers the press as WM_HOTKEY to the thread
 * that registered it, so that thread runs its own message loop until [stop].
 */
open class WindowsGlobalShortcut(
    private val modifiers: Int = GlobalShortcut.MOD_CONTROL or GlobalShortcut.MOD_ALT,
    private val key: Int = VK_SPACE,
    private val onPress: () -> Unit,
) : GlobalShortcut {
    @Volatile private var threadId = 0
    private var thread: Thread? = null

    /** Win32's part of [start], on the thread that will hear the keys; false when another app already holds them. Tests replace it. */
    internal open fun register(): Boolean {
        threadId = Kernel32.INSTANCE.GetCurrentThreadId()
        // MOD_NOREPEAT: holding the keys down opens the window once.
        return User32.INSTANCE.RegisterHotKey(null, HOTKEY_ID, modifiers or MOD_NOREPEAT, key)
    }

    /** Registers the shortcut. The UI thread waits for the answer, so whatever [register] throws still has to give one. */
    override fun start(): ShortcutStart {
        stop()
        val ready = CountDownLatch(1)
        var result = ShortcutStart.Unsupported
        thread = Thread({
            try {
                result = if (register()) ShortcutStart.Registered else ShortcutStart.HeldByAnotherApp
            } catch (_: LinkageError) {
                // The Win32 libraries are missing: this system stays Unsupported. Anything else still releases the caller below.
            } finally {
                ready.countDown()
            }
            if (result != ShortcutStart.Registered) return@Thread
            val msg = WinUser.MSG()
            try {
                while (User32.INSTANCE.GetMessage(msg, null, 0, 0) > 0) {
                    if (msg.message == WinUser.WM_HOTKEY && msg.wParam.toInt() == HOTKEY_ID) SwingUtilities.invokeLater(onPress)
                }
            } finally {
                User32.INSTANCE.UnregisterHotKey(null, HOTKEY_ID)
            }
        }, "dudan-shortcut").apply {
            isDaemon = true
            start()
        }
        ready.await()
        if (result != ShortcutStart.Registered) thread = null
        return result
    }

    /** Ends the message loop, which unregisters the shortcut. */
    override fun stop() {
        val running = thread ?: return
        User32.INSTANCE.PostThreadMessage(threadId, WinUser.WM_QUIT, WinDef.WPARAM(0), WinDef.LPARAM(0))
        running.join(1_000)
        thread = null
    }

    companion object {
        private const val HOTKEY_ID = 1
        private const val MOD_NOREPEAT = 0x4000
        const val VK_SPACE = 0x20

        fun isSupported(): Boolean = try {
            User32.INSTANCE != null
        } catch (_: LinkageError) {
            false
        }
    }
}
