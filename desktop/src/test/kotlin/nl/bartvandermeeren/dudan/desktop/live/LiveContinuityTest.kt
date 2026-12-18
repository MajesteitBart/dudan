package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    private var acting = false
    private var releases = 0

    private suspend fun TestScope.begin(): LiveConversation {
        val native = FakeLiveHelper().apply { start() }
        val conversation = LiveConversation(
            scope = backgroundScope,
            helper = object : LiveHelper by native {
                override suspend fun isDesktopUnlocked() = unlocked
            },
            memory = LiveMemory(),
            factory = { _, callback ->
                callbacks.add(callback)
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    heard += input.utterance
                    return DecisionOutput(true, LiveRoute.Ignore, ActionRisk.Safe, intent = ConversationIntent.Ignore)
                }
            },
            approvals = LiveApprovals(), acting = { acting }, release = { releases++; acting = false },
            focus = { _, _ -> error("unexpected focus") }, execute = { _, _ -> error("unexpected input") },
            answer = { _, _ -> "" }, trace = { traces += it }, nowMs = { testScheduler.currentTime },
        )
        conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"))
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

    @Test fun explicitLockStopsImmediatelyButOneMissingReplyDoesNot() = runTest {
        val session = begin()
        unlocked = null
        advanceTimeBy(1100)
        assertTrue(session.active)
        unlocked = true
        advanceTimeBy(500)
        assertTrue(session.active)
        unlocked = false
        advanceTimeBy(900)
        assertFalse(session.active)
        assertEquals(ConversationState.Notice.Protected, session.state.value.notice)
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
