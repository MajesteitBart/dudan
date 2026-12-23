package nl.bartvandermeeren.dudan.desktop

import com.sun.jna.Callback
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.platform.mac.Carbon
import com.sun.jna.ptr.PointerByReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

/**
 * The macOS version, through Carbon's RegisterEventHotKey. Unlike watching the keyboard with an event tap, it
 * needs no Accessibility or Input Monitoring permission.
 *
 * Apple calls these functions not thread safe, so they run on [mainThread], where AppKit also delivers the press.
 * That thread can be busy, and the first time JNA still has to load what reaches it. So the UI thread waits for
 * neither: [worker] hands the tasks over, and [onAnswer] hears how it went.
 *
 * Both take tasks in order, so a [stop] always undoes the [start] before it, even one that is still waiting its turn.
 */
internal class MacGlobalShortcut(
    private val modifiers: Int,
    private val key: Int,
    private val onPress: () -> Unit,
    private val onAnswer: (ShortcutStart) -> Unit = {},
    private val onStuck: () -> Unit = {},
    private val carbon: CarbonHotKeys = RealCarbonHotKeys,
    private val mainThread: Executor = MacMainThread,
    private val worker: Executor = sharedWorker,
) : GlobalShortcut {
    /** The keys that are ours or asked for. */
    @Volatile private var current: Registration? = null

    override fun start(): ShortcutStart {
        stop()
        val registration = Registration()
        current = registration
        worker.execute {
            // Until the main thread has the task and answers for it.
            var answer: ShortcutStart? = ShortcutStart.Failed
            try {
                mainThread.execute(registration::register)
                registration.handedOver = true
                answer = null
            } catch (_: LinkageError) {
                // libdispatch is missing.
                answer = ShortcutStart.Unsupported
            } finally {
                answer?.let(registration::answer)
            }
        }
        return ShortcutStart.Pending
    }

    override fun stop() {
        val registration = current ?: return
        current = null
        worker.execute {
            // Nothing was asked for, so there is nothing to let go.
            if (!registration.handedOver) return@execute
            var queued = false
            try {
                mainThread.execute(registration::unregister)
                queued = true
            } catch (_: LinkageError) {
                // Reported below, like anything else that is thrown.
            } finally {
                if (!queued) SwingUtilities.invokeLater(onStuck)
            }
        }
    }

    /** One [start]'s keys. Used on [mainThread] only, but for [answer] and [handedOver]. */
    private inner class Registration {
        /** Whether the main thread got the start, and so may have taken the keys. For [worker] only. */
        var handedOver = false

        private val id = lastId.incrementAndGet()
        private var handler: Any? = null
        private var keys: Any? = null

        fun register() {
            // Whatever is thrown still gives an answer.
            var result = ShortcutStart.Failed
            try {
                result = take()
            } catch (_: LinkageError) {
                // Carbon is missing.
                result = ShortcutStart.Unsupported
            } finally {
                answer(result)
                if (result != ShortcutStart.Registered) unregister()
            }
        }

        private fun take(): ShortcutStart {
            // Only the press, which comes once however long the keys are held.
            val installed = carbon.installHandler(KEYBOARD, HOT_KEY_PRESSED, ::pressed)
            if (installed.status != 0) return ShortcutStart.Failed
            handler = installed.ref?.also { handlers += it }
            // Exclusive, as on Windows: one app gets the press, and a second dudan is told the keys are taken.
            val registered = carbon.registerKeys(key, modifiers, SIGNATURE, id, EXCLUSIVE)
            if (registered.status == 0) keys = registered.ref
            return when (registered.status) {
                0 -> ShortcutStart.Registered
                ALREADY_TAKEN -> ShortcutStart.HeldByAnotherApp
                else -> ShortcutStart.Failed
            }
        }

        /** Tells the UI thread, unless these keys were let go or replaced in the meantime. */
        fun answer(result: ShortcutStart) = SwingUtilities.invokeLater {
            if (current !== this) return@invokeLater
            if (result != ShortcutStart.Registered) current = null
            onAnswer(result)
        }

        private fun pressed(event: Long): Int {
            val pressed = carbon.readHotKeyId(event, DIRECT_OBJECT, HOT_KEY_ID, HOT_KEY_ID_BYTES)
            if (pressed.status != 0 || pressed.signature != SIGNATURE || pressed.id != id) return NOT_HANDLED
            // Both on the UI thread, so a press that comes in during [stop] is dropped.
            SwingUtilities.invokeLater { if (current === this) onPress() }
            return 0
        }

        /** Each is tried once, since Carbon may have freed it whatever it says, and the handler goes even when the keys don't. */
        fun unregister() {
            val taken = keys
            val installed = handler
            keys = null
            handler = null
            var letGo = taken == null
            try {
                if (taken != null) letGo = carbon.unregisterKeys(taken) == 0
            } finally {
                if (!letGo) SwingUtilities.invokeLater(onStuck)
                if (installed != null && carbon.removeHandler(installed) == 0) handlers -= installed
            }
        }
    }

    private companion object {
        val lastId = AtomicInteger()

        /** One for every shortcut, so new keys are only asked for once the old ones are on their way out. */
        val sharedWorker: Executor = Executors.newSingleThreadExecutor { Thread(it, "dudan-shortcut").apply { isDaemon = true } }

        /** Every handler Carbon hasn't said it let go of. It may still call those, so they stay in memory. */
        val handlers: MutableSet<Any> = ConcurrentHashMap.newKeySet()

        // From HIToolbox's CarbonEvents.h; Apple writes four-letter codes as numbers.
        const val SIGNATURE = 0x6475646E // 'dudn'
        const val KEYBOARD = 0x6B657962 // kEventClassKeyboard, 'keyb'
        const val HOT_KEY_PRESSED = 5
        const val DIRECT_OBJECT = 0x2D2D2D2D // kEventParamDirectObject, '----'
        const val HOT_KEY_ID = 0x686B6964 // typeEventHotKeyID, 'hkid'
        const val HOT_KEY_ID_BYTES = 8
        const val EXCLUSIVE = 1
        const val ALREADY_TAKEN = -9878 // eventHotKeyExistsErr
        const val NOT_HANDLED = -9874
    }
}

/**
 * The Carbon functions a hot key takes, in plain values, so that tests can stand in for them on every system:
 * even making one of JNA's Carbon structures loads Carbon. Each answers with Carbon's status, 0 when it went well.
 */
internal interface CarbonHotKeys {
    /** [ref] is what the call made, when [status] is 0. */
    class Made(val status: Int, val ref: Any? = null)

    class HotKeyId(val status: Int, val signature: Int = 0, val id: Int = 0)

    /** Carbon only gets the address of what's in the ref, so that has to stay in memory until [removeHandler] says 0. */
    fun installHandler(eventClass: Int, eventKind: Int, onEvent: (event: Long) -> Int): Made
    fun removeHandler(ref: Any): Int
    fun registerKeys(key: Int, modifiers: Int, signature: Int, id: Int, options: Int): Made
    fun unregisterKeys(ref: Any): Int
    fun readHotKeyId(event: Long, name: Int, type: Int, size: Int): HotKeyId
}

internal object RealCarbonHotKeys : CarbonHotKeys {
    private class Handler(val pointer: Pointer, @Suppress("unused") val callback: Carbon.EventHandlerProcPtr)

    override fun installHandler(eventClass: Int, eventKind: Int, onEvent: (event: Long) -> Int): CarbonHotKeys.Made {
        val callback = Carbon.EventHandlerProcPtr { _, event, _ -> onEvent(Pointer.nativeValue(event)) }
        val type = Carbon.EventTypeSpec().also { it.eventClass = eventClass; it.eventKind = eventKind }
        val ref = PointerByReference()
        val status = Carbon.INSTANCE.InstallEventHandler(Carbon.INSTANCE.GetEventDispatcherTarget(), callback, 1, arrayOf(type), null, ref)
        return CarbonHotKeys.Made(status, if (status == 0) Handler(ref.value, callback) else null)
    }

    override fun removeHandler(ref: Any): Int = Carbon.INSTANCE.RemoveEventHandler((ref as Handler).pointer)

    override fun registerKeys(key: Int, modifiers: Int, signature: Int, id: Int, options: Int): CarbonHotKeys.Made {
        val hotKey = Carbon.EventHotKeyID.ByValue().also { it.signature = signature; it.id = id }
        val ref = PointerByReference()
        val status = Carbon.INSTANCE.RegisterEventHotKey(key, modifiers, hotKey, Carbon.INSTANCE.GetEventDispatcherTarget(), options, ref)
        return CarbonHotKeys.Made(status, if (status == 0) ref.value else null)
    }

    override fun unregisterKeys(ref: Any): Int = Carbon.INSTANCE.UnregisterEventHotKey(ref as Pointer)

    override fun readHotKeyId(event: Long, name: Int, type: Int, size: Int): CarbonHotKeys.HotKeyId {
        val id = Carbon.EventHotKeyID()
        val status = Carbon.INSTANCE.GetEventParameter(Pointer(event), name, type, null, size, null, id)
        return if (status == 0) CarbonHotKeys.HotKeyId(0, id.signature, id.id) else CarbonHotKeys.HotKeyId(status)
    }
}

/** The process's main thread, which AWT gives to AppKit's event loop. That loop also empties libdispatch's main queue. */
internal object MacMainThread : Executor {
    /** dispatch_function_t. */
    interface Work : Callback {
        fun callback(context: Pointer?)
    }

    private val tasks = ConcurrentLinkedQueue<Runnable>()

    /** One callback for every task, kept for good: JNA frees one nobody refers to, maybe before the queue gets to it. */
    private val next = object : Work {
        override fun callback(context: Pointer?) {
            tasks.poll()?.run()
        }
    }

    /** Looked up once. Loading a library can wait for another thread that is loading one. */
    private val system by lazy { NativeLibrary.getInstance("System") }
    private val queue by lazy { system.getGlobalVariableAddress("_dispatch_main_q") }
    private val dispatch by lazy { system.getFunction("dispatch_async_f") }

    override fun execute(task: Runnable) {
        val arguments = arrayOf(queue, null, next)
        val dispatch = dispatch
        tasks += task
        try {
            dispatch.invoke(arguments)
        } catch (e: Throwable) {
            // Nothing was queued, so the next callback isn't this task's.
            tasks -= task
            throw e
        }
    }
}
