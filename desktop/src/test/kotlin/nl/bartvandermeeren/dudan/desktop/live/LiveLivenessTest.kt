package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LiveLivenessTest {
    @get:Rule val folder = TemporaryFolder()
    private val callbacks = mutableListOf<(SpeechEvent) -> Unit>()
    private val stages = mutableListOf<String>()
    private var closes = 0
    private lateinit var trace: LiveTrace
    private lateinit var owner: CoroutineScope

    private suspend fun TestScope.begin(
        sharing: Boolean = false,
        unlocked: suspend () -> Boolean? = { true },
        windows: suspend () -> List<HelperWindow> = { emptyList() },
    ): LiveConversation {
        val native = FakeLiveHelper().apply { start() }
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture-secret")
        trace = LiveTrace(backgroundScope, folder.root, StandardTestDispatcher(testScheduler))
        trace.start(prefs)
        owner = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val session = LiveConversation(
            owner, object : LiveHelper by native {
                override suspend fun isDesktopUnlocked() = unlocked()
                override suspend fun listWindows() = windows()
            }, LiveMemory(),
            factory = { _, callback ->
                callbacks.add(callback)
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() { closes++ }
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput =
                    error("No speech should be routed")
            },
            approvals = LiveApprovals(), acting = { false }, release = {},
            execute = { _, _ -> error("Unexpected action") }, answer = { _, _ -> "" },
            trace = { stages += it }, debugTrace = trace, nowMs = { testScheduler.currentTime },
        )
        session.start(prefs, shareImmediately = sharing)
        runCurrent()
        assertTrue(session.state.value.connected)
        return session
    }

    private suspend fun events(): List<String> {
        trace.stop("test")!!.join()
        return trace.latest.value!!.resolve("events.jsonl").readLines().map {
            Json.parseToJsonElement(it).jsonObject.getValue("event").jsonPrimitive.content
        }
    }

    @Test fun windowTimeoutAndAnotherStalledLookupCannotDelayReconnection() = runTest {
        var checks = 0
        var lookups = 0
        val session = begin(sharing = true, unlocked = { checks++; true }, windows = {
            when (++lookups) {
                2 -> withTimeout(10_000) { awaitCancellation() }
                3 -> awaitCancellation()
                else -> emptyList()
            }
        })
        advanceTimeBy(14_100)
        assertEquals(3, lookups)
        assertEquals(1, stages.count { it == "context.refresh.timeout" })
        assertTrue(checks >= 14)
        callbacks.single()(SpeechEvent.Error("lost", SpeechFailure.Connection))
        advanceTimeBy(1_100)
        assertTrue(session.state.value.connected)
        assertEquals(2, callbacks.size)
        assertEquals(1, closes)
        assertTrue(lookups >= 4)
        session.stop()
        val recorded = events()
        assertEquals(1, recorded.count { it == "speech.socket.restart" })
        assertFalse("watchdog.restart" in recorded)
    }

    @Test fun pulseContinuesDuringStalledCheckAndWatchdogRestartsAfterChildCancellation() = runTest {
        var checks = 0
        val session = begin(unlocked = {
            if (++checks == 2) {
                delay(4_000)
                currentCoroutineContext().cancel()
            }
            true
        })
        advanceTimeBy(5_500)
        assertEquals(3, checks)
        assertTrue(session.state.value.connected)
        session.stop()
        advanceTimeBy(5_000)
        val recorded = events()
        assertEquals(6, recorded.count { it == "session.pulse" })
        assertEquals(1, recorded.count { it == "watchdog.restart" })
        assertEquals(3, checks)
    }

    @Test fun replacementSocketRespectsRevokedSharing() = runTest {
        val session = begin(sharing = true)
        assertTrue(session.state.value.sharing)
        session.stopSharing()
        callbacks.single()(SpeechEvent.Error("lost", SpeechFailure.Connection))
        advanceTimeBy(1_100)
        assertTrue(session.state.value.connected)
        assertFalse(session.state.value.sharing)
        session.stop()
        trace.stop("test")!!.join()
    }

    @Test fun parentCancellationStopsCaptureAndAllLoopsWithoutRestart() = runTest {
        var cancelled = false
        var checks = 0
        val session = begin(sharing = true, unlocked = { checks++; true }, windows = {
            try { awaitCancellation() } finally { cancelled = true }
        })
        owner.cancel()
        advanceTimeBy(10_000)
        assertTrue(cancelled)
        assertFalse(session.active)
        assertEquals(1, checks)
        assertEquals(1, closes)
        assertEquals(1, callbacks.size)
        val recorded = events()
        assertEquals(1, recorded.count { it == "session.pulse" })
        assertFalse(recorded.any { it.endsWith(".restart") })
    }
}
