package nl.bartvandermeeren.dudan.desktop

import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A stand-in for Carbon, without a JNA class, so what uses it runs on every system and takes no real keys. */
internal class FakeCarbon : CarbonHotKeys {
    /** What stays in memory for Carbon: in the real one, the callback it has the address of. */
    internal class Handler(val onEvent: (Long) -> Int)

    var installs: () -> Int = { 0 }
    var registers: () -> Int = { 0 }
    var unregisters: () -> Int = { 0 }
    var removes: () -> Int = { 0 }
    var reads: () -> Int = { 0 }
    val calls = mutableListOf<String>()
    /** Weak, since Carbon only has an address and keeps nothing in memory. */
    val handlers = mutableListOf<WeakReference<Handler>>()
    val keys = mutableMapOf<Any, Pair<Int, Int>>()
    private var pressed = 0 to 0

    /** What Carbon does for a press of the keys with this id: asks the handlers until one takes it. */
    fun press(id: Pair<Int, Int>): Boolean {
        pressed = id
        return handlers.any { it.get()!!.onEvent(EVENT) == 0 }
    }

    fun pressTheKeys() = press(keys.values.single())

    override fun installHandler(eventClass: Int, eventKind: Int, onEvent: (event: Long) -> Int): CarbonHotKeys.Made {
        // 'keyb', kEventHotKeyPressed
        assertEquals(0x6B657962 to 5, eventClass to eventKind)
        val status = installs()
        if (status != 0) return CarbonHotKeys.Made(status)
        val handler = Handler(onEvent)
        handlers += WeakReference(handler)
        return CarbonHotKeys.Made(0, handler)
    }

    override fun removeHandler(ref: Any): Int {
        calls += "remove"
        val status = removes()
        if (status == 0) assertTrue(handlers.removeIf { it.get() === ref })
        return status
    }

    override fun registerKeys(key: Int, modifiers: Int, signature: Int, id: Int, options: Int): CarbonHotKeys.Made {
        calls += "register $key $modifiers exclusive=$options"
        val status = registers()
        if (status != 0) return CarbonHotKeys.Made(status)
        val ref = Any()
        keys[ref] = signature to id
        return CarbonHotKeys.Made(0, ref)
    }

    override fun unregisterKeys(ref: Any): Int {
        calls += "unregister"
        val status = unregisters()
        if (status == 0) assertNotNull(keys.remove(ref))
        return status
    }

    override fun readHotKeyId(event: Long, name: Int, type: Int, size: Int): CarbonHotKeys.HotKeyId {
        // '----', 'hkid' and two 32-bit numbers
        assertEquals(listOf(0x2D2D2D2D, 0x686B6964, 8), listOf(name, type, size))
        assertEquals(EVENT, event)
        // The numbers are the right ones even when it fails, so only the status can stop the press.
        return CarbonHotKeys.HotKeyId(reads(), pressed.first, pressed.second)
    }

    private companion object {
        const val EVENT = 42L
    }
}

class MacGlobalShortcutTest {
    private var presses = 0
    private val direct = Executor(Runnable::run)

    /** What JNA does with an exception from a callback: it reports it, and AppKit goes on. */
    private val thrown = mutableListOf<Throwable>()
    private val reporting = Executor { task -> try { task.run() } catch (e: Throwable) { thrown += e } }

    /** What Settings hears after a start, and how often keys stayed behind. */
    private val answers = mutableListOf<ShortcutStart>()
    private var stuck = 0

    private fun shortcut(carbon: CarbonHotKeys, mainThread: Executor = direct, worker: Executor = reporting) = MacGlobalShortcut(
        modifiers = 0x1900,
        key = 0x31,
        onPress = { check(SwingUtilities.isEventDispatchThread()); presses++ },
        onAnswer = { check(SwingUtilities.isEventDispatchThread()); answers += it },
        onStuck = { check(SwingUtilities.isEventDispatchThread()); stuck++ },
        carbon = carbon,
        mainThread = mainThread,
        worker = worker,
    )

    private fun drainUiThread() = SwingUtilities.invokeAndWait {}

    /** Starts it and gives the answer that comes after. */
    private fun MacGlobalShortcut.answer(): ShortcutStart {
        answers.clear()
        assertEquals(ShortcutStart.Pending, start())
        drainUiThread()
        return answers.single()
    }

    @Test
    fun aPressReachesDudanOnceOnTheUiThread() {
        val carbon = FakeCarbon()
        assertEquals(ShortcutStart.Registered, shortcut(carbon).answer())
        assertEquals(listOf("register 49 6400 exclusive=1"), carbon.calls)

        val id = carbon.keys.values.single()
        assertTrue(carbon.press(id))
        drainUiThread()
        assertEquals(1, presses)
        // Another library's keys in the same process are left to it.
        assertTrue(!carbon.press(id.copy(second = id.second + 1)))
        assertTrue(!carbon.press(id.copy(first = 0)))
        // eventParameterNotFoundErr: whose keys these are is unknown.
        carbon.reads = { -9870 }
        assertTrue(!carbon.press(id))
        drainUiThread()
        assertEquals(1, presses)
    }

    @Test
    fun stopLetsTheKeysGoAndTheyCanBeTakenAgain() {
        val carbon = FakeCarbon()
        val shortcut = shortcut(carbon)
        shortcut.stop()
        assertEquals(emptyList<String>(), carbon.calls)

        // Settings does this while it waits for new keys.
        shortcut.start()
        val first = carbon.keys.values.single()
        shortcut.stop()
        assertTrue(carbon.keys.isEmpty() && carbon.handlers.isEmpty())
        shortcut.stop()
        assertEquals(ShortcutStart.Registered, shortcut.answer())
        // A start on top of a running one doesn't leave the old keys behind either.
        assertEquals(ShortcutStart.Registered, shortcut.answer())
        assertEquals(1, carbon.keys.size)
        assertEquals(1, carbon.handlers.size)

        assertTrue("a press from before the stop is not this one's", !carbon.press(first))
        assertTrue(carbon.pressTheKeys())
        drainUiThread()
        assertEquals(1, presses)
        assertEquals("nothing stayed behind", 0, stuck)
    }

    @Test
    fun aPressDuringTheStopIsDropped() {
        val carbon = FakeCarbon()
        val shortcut = shortcut(carbon)
        shortcut.start()
        SwingUtilities.invokeAndWait {
            carbon.pressTheKeys()
            shortcut.stop()
        }
        drainUiThread()
        assertEquals(0, presses)
    }

    /** Only one status says so. macOS 15 gave eventInternalErr for Option and Shift alone, and there no other app is involved. */
    @Test
    fun onlyKeysThatExistAlreadyAreHeldByAnotherApp() {
        mapOf(
            -9878 to ShortcutStart.HeldByAnotherApp, // eventHotKeyExistsErr
            -9879 to ShortcutStart.Failed, // eventHotKeyInvalidErr
            -9868 to ShortcutStart.Failed, // eventInternalErr
            -50 to ShortcutStart.Failed, // paramErr
        ).forEach { (status, answer) ->
            val carbon = FakeCarbon().apply { registers = { status } }
            val shortcut = shortcut(carbon)
            assertEquals("$status", answer, shortcut.answer())
            assertTrue(carbon.handlers.isEmpty())
            shortcut.stop()
            assertTrue("nothing to let go", "unregister" !in carbon.calls)
            // They can come free.
            carbon.registers = { 0 }
            assertEquals(ShortcutStart.Registered, shortcut.answer())
        }
    }

    @Test
    fun withoutAHandlerItFails() {
        val carbon = FakeCarbon().apply { installs = { -9868 } }
        assertEquals(ShortcutStart.Failed, shortcut(carbon).answer())
        assertEquals("keys nobody would hear", emptyList<String>(), carbon.calls)
    }

    @Test
    fun withoutCarbonItIsUnsupported() {
        val noCarbon = shortcut(FakeCarbon().apply { installs = { throw UnsatisfiedLinkError("no Carbon here") } })
        val noMainThread = shortcut(FakeCarbon(), mainThread = { throw NoClassDefFoundError("no libdispatch here") })
        // Twice, since Reset all in Settings starts the default keys again.
        listOf(noCarbon, noCarbon, noMainThread, noMainThread).forEach {
            assertEquals(ShortcutStart.Unsupported, it.answer())
            it.stop()
        }
        // One missing function: the handler that was already in place goes again.
        val carbon = FakeCarbon().apply { registers = { throw UnsatisfiedLinkError("no RegisterEventHotKey here") } }
        assertEquals(ShortcutStart.Unsupported, shortcut(carbon).answer())
        assertTrue(carbon.handlers.isEmpty())
        // Stopped before the answer: the missing library isn't reported a second time.
        noMainThread.start()
        noMainThread.stop()
        drainUiThread()
        assertEquals(emptyList<Throwable>(), thrown)
        assertEquals("nothing was taken", 0, stuck)
    }

    @Test
    fun anythingElseThatThrowsStillAnswersAndIsNotSwallowed() {
        val carbon = FakeCarbon().apply { registers = { error("a bug") } }
        assertEquals(ShortcutStart.Failed, shortcut(carbon, reporting).answer())
        assertTrue(carbon.handlers.isEmpty())
        assertEquals(ShortcutStart.Failed, shortcut(FakeCarbon(), mainThread = { error("another") }).answer())
        assertEquals(listOf("a bug", "another"), thrown.map { it.message })
    }

    @Test
    fun keysThatStayBehindAreReported() {
        listOf<() -> Int>({ -50 }, { error("no unregister") }).forEach { fails ->
            stuck = 0
            val carbon = FakeCarbon().apply { unregisters = fails }
            val shortcut = shortcut(carbon, reporting)
            shortcut.start()
            shortcut.stop()
            drainUiThread()
            assertEquals(1, stuck)
            assertEquals(listOf("register 49 6400 exclusive=1", "unregister", "remove"), carbon.calls)
            assertTrue("no handler for keys dudan gave up", carbon.handlers.isEmpty())
            // Each once: Carbon may have freed them, whatever it answered.
            shortcut.stop()
            drainUiThread()
            assertEquals(3, carbon.calls.size)
            assertEquals(1, stuck)
        }
    }

    /** The start reached the main thread and the stop didn't, so nobody lets the keys go. */
    @Test
    fun aStopThatCannotBeHandedOverIsReported() {
        listOf<() -> Nothing>({ throw UnsatisfiedLinkError("no libdispatch any more") }, { error("another") }).forEach { fails ->
            stuck = 0
            val carbon = FakeCarbon()
            var tasks = 0
            val shortcut = shortcut(carbon, mainThread = { if (tasks++ == 0) it.run() else fails() })
            assertEquals(ShortcutStart.Registered, shortcut.answer())
            shortcut.stop()
            drainUiThread()
            assertEquals(1, stuck)
            assertEquals("not tried another way", listOf("register 49 6400 exclusive=1"), carbon.calls)
            // Carbon can still call the handler, which then has nothing to say.
            collectGarbage()
            carbon.pressTheKeys()
            shortcut.stop()
            drainUiThread()
            assertEquals(0, presses)
            assertEquals(1, stuck)
        }
        assertEquals("the library's absence is known, a bug isn't", listOf("another"), thrown.map { it.message })
    }

    @Test
    fun aHandlerCarbonStillHasStaysInMemory() {
        val failing = listOf<() -> Int>({ -9868 }, { error("no remove") })
        val afterStop = failing.map { fails ->
            FakeCarbon().apply { removes = fails }.also { carbon -> shortcut(carbon, reporting).run { start(); stop() } }
        }
        val afterRefusedKeys = failing.map { fails ->
            FakeCarbon().apply { removes = fails; registers = { -9878 } }.also { shortcut(it, reporting).start() }
        }
        (afterStop + afterRefusedKeys).forEach { carbon ->
            collectGarbage()
            assertNotNull("Carbon would call freed memory", carbon.handlers.single().get())
            // It can still be called, and then has nothing to say.
            carbon.press(0 to 0)
        }
        drainUiThread()
        assertEquals(0, presses)
    }

    @Test
    fun aRunningHandlerStaysInMemoryAndAStoppedOneDoesnt() {
        val carbon = FakeCarbon()
        val shortcut = shortcut(carbon)
        shortcut.start()
        val handler = carbon.handlers.single()
        collectGarbage()
        assertNotNull(handler.get())
        shortcut.stop()
        collectGarbage()
        assertNull("one for every time Settings records keys", handler.get())
    }

    /** Until something nobody holds is gone. */
    private fun collectGarbage() {
        val sentinel = WeakReference(Any())
        repeat(50) {
            System.gc()
            if (sentinel.get() == null) return
            Thread.sleep(10)
        }
        error("no garbage collection")
    }

    @Test
    fun aLateAnswerIsHeardOnce() {
        mapOf<() -> Int, ShortcutStart>(
            { 0 } to ShortcutStart.Registered,
            { -9878 } to ShortcutStart.HeldByAnotherApp,
            { -9868 } to ShortcutStart.Failed,
            { throw UnsatisfiedLinkError("no RegisterEventHotKey here") } to ShortcutStart.Unsupported,
        ).forEach { (registers, answer) ->
            answers.clear()
            val waiting = mutableListOf<Runnable>()
            val shortcut = shortcut(FakeCarbon().apply { this.registers = registers }, mainThread = { waiting += it })
            assertEquals(ShortcutStart.Pending, shortcut.start())
            drainUiThread()
            assertEquals("no answer yet, and none made up", emptyList<ShortcutStart>(), answers)
            waiting.removeAt(0).run()
            drainUiThread()
            assertEquals(listOf(answer), answers)
            shortcut.stop()
            waiting.forEach(Runnable::run)
            drainUiThread()
            assertEquals(listOf(answer), answers)
        }
    }

    @Test
    fun aLateAnswerForKeysLetGoOrReplacedIsNotHeard() {
        listOf<() -> Int>({ 0 }, { -9878 }, { -9868 }).forEach { first ->
            answers.clear()
            val waiting = mutableListOf<Runnable>()
            val statuses = mutableListOf(first, { 0 })
            val carbon = FakeCarbon().apply { registers = { statuses.removeAt(0)() } }
            val shortcut = shortcut(carbon, mainThread = { waiting += it })
            // Replaced before the main thread got to it: it takes the first keys, lets them go and takes the new ones, in that order.
            shortcut.start()
            shortcut.start()
            repeat(2) { waiting.removeAt(0).run() }
            drainUiThread()
            assertEquals(emptyList<ShortcutStart>(), answers)
            assertTrue(carbon.keys.isEmpty() && carbon.handlers.isEmpty())
            waiting.removeAt(0).run()
            drainUiThread()
            assertEquals(listOf(ShortcutStart.Registered), answers)
            assertEquals(1, carbon.keys.size)

            // And let go on the way: the answer was sent, but the stop was first.
            answers.clear()
            statuses += first
            shortcut.start()
            SwingUtilities.invokeAndWait {
                waiting.forEach(Runnable::run)
                shortcut.stop()
            }
            drainUiThread()
            assertEquals(emptyList<ShortcutStart>(), answers)
        }
    }

    /** The first time, JNA still has to load what reaches the main thread. */
    @Test(timeout = 10_000)
    fun neitherAStartNorAStopWaitsForTheMainThreadsQueue() {
        val loading = CountDownLatch(1)
        val loaded = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val carbon = FakeCarbon().apply { registers = { -9878 } }
            val shortcut = shortcut(carbon, mainThread = { loading.countDown(); loaded.await(); it.run() }, worker = worker)
            SwingUtilities.invokeAndWait { assertEquals(ShortcutStart.Pending, shortcut.start()) }
            loading.await()
            SwingUtilities.invokeAndWait {
                shortcut.stop()
                assertEquals(ShortcutStart.Pending, shortcut.start())
            }
            assertEquals(emptyList<String>(), carbon.calls)
            loaded.countDown()
            worker.submit {}.get()
            drainUiThread()
            assertEquals("the second start's only", listOf(ShortcutStart.HeldByAnotherApp), answers)
            assertTrue(carbon.keys.isEmpty() && carbon.handlers.isEmpty())
        } finally {
            loaded.countDown()
            worker.shutdown()
        }
    }
}
