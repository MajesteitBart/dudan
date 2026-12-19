package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveContinuityTest {
    private val callbacks = mutableListOf<(SpeechEvent) -> Unit>()
    private val heard = mutableListOf<String>()
    private val traces = mutableListOf<String>()
    private var unlocked: Boolean? = true
    private var blockedWrites = 0
    private var stallHelper = false
    private var acting = false
    private var releases = 0

    private val executed = mutableListOf<String>()

    private fun listener(callback: (SpeechEvent) -> Unit): RealtimeSpeech {
        callbacks.add(callback)
        return object : RealtimeSpeech {
            override fun start() = callback(SpeechEvent.Ready)
            override fun close() {}
        }
    }

    private suspend fun TestScope.begin(packaged: Boolean = false, enabled: Boolean = true): LiveConversation {
        val native = FakeLiveHelper().apply { start() }
        val conversation = LiveConversation(
            scope = backgroundScope,
            helper = object : LiveHelper by native {
                override suspend fun isDesktopUnlocked(): Boolean? {
                    if (stallHelper) {
                        blockedWrites++
                        withContext(NonCancellable) { delay(35_000) }
                    }
                    return unlocked
                }
            },
            memory = LiveMemory(),
            factory = { _, callback -> listener(callback) },
            localSpeech = if (packaged) ::listener else null,
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    heard += input.utterance
                    return DecisionOutput(true, LiveRoute.Ignore, ActionRisk.Safe, intent = ConversationIntent.Ignore)
                }
            },
            approvals = LiveApprovals(), acting = { acting }, release = { releases++; acting = false },
            execute = { text, _ -> executed += text },
            answer = { _, _ -> "" }, trace = { traces += it }, nowMs = { testScheduler.currentTime },
        )
        conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake", localSpeechCues = enabled))
        runCurrent()
        assertTrue(conversation.state.value.connected)
        return conversation
    }

    @Test fun reconnectUsesNewSequenceAndRetiresOldCallbacks() = runTest {
        val session = begin()
        val previous = callbacks.single()
        previous(SpeechEvent.Final("When I click save nothing happens", "a", 9))
        runCurrent()
        previous(SpeechEvent.Error("connection", SpeechFailure.Connection))
        runCurrent()
        assertFalse(session.state.value.connected)
        assertTrue(session.active)
        advanceTimeBy(1100)
        assertTrue(session.state.value.connected)
        assertEquals(2, callbacks.size)
        previous(SpeechEvent.Error("stale", SpeechFailure.Provider))
        previous(SpeechEvent.Final("old", "late", 12))
        callbacks.last()(SpeechEvent.Final("Wanneer is de standup", "a", 1))
        runCurrent()
        assertEquals(listOf("When I click save nothing happens", "Wanneer is de standup"), heard)
        assertTrue("turn.10.final" in traces)
        callbacks.last()(SpeechEvent.Error("connection", SpeechFailure.Connection))
        runCurrent()
        assertFalse(session.active)
        assertEquals(ConversationState.Notice.Connection, session.state.value.notice)
    }

    @Test fun quotaSwitchesToLocalCommandsWithoutReplayingOldSpeechOrCallingTheGate() = runTest {
        val session = begin(packaged = true)
        val cloud = callbacks.single()
        cloud(SpeechEvent.Error("quota", SpeechFailure.Quota))
        advanceTimeBy(1100)
        assertTrue(session.state.value.localOnly && session.state.value.connected)
        assertEquals(2, callbacks.size)
        session.share()
        runCurrent()
        val local = callbacks.last()
        val request = "Type hello."
        cloud(SpeechEvent.Final(request, "stale", 8))
        local(SpeechEvent.Partial(
            text = request, itemId = "1", stableClause = request,
            stableText = request, earlyActionableClause = request, revision = 1,
        ))
        advanceTimeBy(300)
        assertTrue(executed.isEmpty())
        local(SpeechEvent.Final(request, "1", 1))
        runCurrent()
        assertEquals(listOf(request), executed)
        local(SpeechEvent.Final("Make an Excel table with 11 apples and 7 pears and a bar chart.", "2", 2))
        runCurrent()
        assertTrue(heard.isEmpty())
        assertEquals(1, executed.size)
        assertTrue(session.state.value.reply.contains("OpenAI"))
        session.stop()
    }

    @Test fun aQuotedCorrectionDoesNotBecomeASeparateDesktopRequest() = runTest {
        val session = begin()
        session.share()
        runCurrent()
        val request = "Type the following. Actually, open Calculator."
        callbacks.single()(SpeechEvent.Final(request, "1", 1))
        runCurrent()
        assertTrue(executed.isEmpty())
        assertEquals(listOf(request), heard)
        session.stop()
    }

    @Test fun quotaWithoutAnEnabledModelStopsAndShowsTheReason() = runTest {
        for ((packaged, enabled) in listOf(true to false, false to true)) {
            val session = begin(packaged, enabled)
            callbacks.last()(SpeechEvent.Error("quota", SpeechFailure.Quota))
            runCurrent()
            assertFalse(session.active)
            assertEquals(ConversationState.Notice.Quota, session.state.value.notice)
        }
    }

    @Test fun lockSuspendsSpeechUntilUnlockAndRequiresFreshSharingConsent() = runTest {
        val session = begin()
        session.share()
        runCurrent()
        val previous = callbacks.single()
        unlocked = null
        advanceTimeBy(1100)
        assertTrue(session.state.value.sharing)
        unlocked = true
        advanceTimeBy(500)
        assertTrue(session.active)
        unlocked = false
        advanceTimeBy(900)
        assertTrue(session.active)
        assertFalse(session.state.value.sharing)
        assertFalse(session.state.value.connected)
        assertEquals(ConversationState.Notice.DesktopUnavailable, session.state.value.notice)
        previous(SpeechEvent.Final("Share screen", "stale", 1))
        advanceTimeBy(32_100)
        assertTrue(session.active)
        assertEquals(1, callbacks.size)
        unlocked = true
        advanceTimeBy(1100)
        assertTrue(session.state.value.connected)
        assertFalse(session.state.value.sharing)
        assertEquals(ConversationState.Notice.Protected, session.state.value.notice)
        callbacks.last()(SpeechEvent.Final("Share screen", "new", 1))
        runCurrent()
        assertTrue(session.state.value.sharing)
        session.stop()
    }

    @Test fun unresponsiveHelperPausesSpeechThenEndsTheSessionWithARestartNotice() = runTest {
        val session = begin()
        session.share()
        runCurrent()
        unlocked = null
        advanceTimeBy(2_000)
        assertTrue(session.active)
        assertFalse(session.state.value.sharing)
        assertFalse(session.state.value.connected)
        session.pauseCapture() // A late stream event must not suggest a spoken command.
        assertEquals(ConversationState.Notice.DesktopUnavailable, session.state.value.notice)
        advanceTimeBy(28_000)
        assertTrue(session.active)
        advanceTimeBy(1_500)
        assertFalse(session.active)
        assertEquals(ConversationState.Notice.HelperTimeout, session.state.value.notice)
        assertEquals(1, callbacks.size)
    }

    @Test fun stalledPipeCannotHoldTheWatchdogOrReopenSpeechWithALateResponse() = runTest {
        val session = begin()
        stallHelper = true
        advanceTimeBy(7_000)
        assertTrue(session.active)
        assertFalse(session.state.value.connected)
        assertEquals(ConversationState.Notice.DesktopUnavailable, session.state.value.notice)
        advanceTimeBy(26_000)
        assertFalse(session.active)
        assertEquals(ConversationState.Notice.HelperTimeout, session.state.value.notice)
        advanceTimeBy(5_000)
        assertEquals(1, blockedWrites)
        assertEquals(1, callbacks.size)
    }

    @Test fun newSpeechSurvivesOlderEmptyCompletionAndOnlyRealStopInterrupts() = runTest {
        val session = begin()
        val send = callbacks.single()
        send(SpeechEvent.Partial("Early", "old", turnSeq = 1))
        send(SpeechEvent.Partial("Later", "new", turnSeq = 2))
        send(SpeechEvent.Partial("", "old", turnSeq = 1))
        runCurrent()
        assertEquals("Later", session.state.value.transcript)
        acting = true
        assertFalse(session.interrupt("Type stop"))
        assertFalse(session.interrupt("No that's fine"))
        assertTrue(session.interrupt("Nee, wacht even."))
        assertEquals(1, releases)
        assertFalse(acting)
        assertTrue(session.active)
        session.stop()
    }

    @Test fun spokenCodesNeedAnExplicitStandaloneApprovalAndExactlyFourDigits() {
        for (text in listOf("Approve 4821.", "Approve 4, 8, 2, 1.", "Ja, bevestig 4821", "Bevestig vier acht twee één")) {
            assertEquals(text, 4821, spokenApprovalCode(text))
        }
        assertEquals(4021, spokenApprovalCode("Yes, approve four zero two one!"))
        for (text in listOf("No, approve 4821", "4821", "Type approve 4821", "Approve 4821 and send", "Approve 482", "Bevestig 00 tien")) {
            assertNull(text, spokenApprovalCode(text))
        }
    }

    @Test fun onlyExplicitAstraConfigurationCanEscalateToAstra() {
        val defaults = LivePrefs()
        assertEquals(defaults, defaults.forLiveStep(true))
        val astra = defaults.copy(plannerModel = "gpt-6.3-astra", plannerReasoningEffort = "low")
        assertEquals("gpt-6.1-terra", astra.forLiveStep(false).plannerModel)
        assertEquals("none", astra.forLiveStep(false).plannerReasoningEffort)
        assertEquals(astra, astra.forLiveStep(true))
        val optedOut = astra.copy(fastFirst = false)
        assertEquals(optedOut, optedOut.forLiveStep(false))
        val custom = astra.copy(plannerBaseUrl = "https://example.test/v1")
        assertEquals(custom, custom.forLiveStep(false))
    }
}
