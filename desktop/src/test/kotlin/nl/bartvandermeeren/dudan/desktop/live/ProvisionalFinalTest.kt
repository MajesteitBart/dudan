package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProvisionalFinalTest {
    private class Session(
        scope: CoroutineScope,
        val step: ProvisionalStep? = ProvisionalStep.ScrollUp,
        val intent: ConversationIntent = ConversationIntent.Start,
        val beforeInput: suspend () -> Unit = {},
    ) {
        val actions = mutableListOf<String>()
        val inputs = mutableListOf<DecisionInput>()
        val approvals = LiveApprovals()
        var releases = 0
        lateinit var emit: (SpeechEvent) -> Unit
        private val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(23, "Tide Atlas", "viewer")))
        val live = LiveConversation(
            scope, helper.apply { isRunning = true }, LiveMemory(),
            factory = { _, callback ->
                emit = callback
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    inputs.add(input)
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent,
                        provisionalStep = step.takeIf { input.conversation!!.provisionalFinal })
                }
            },
            approvals = approvals, acting = { false }, release = { releases++ },
            execute = { goal, _ -> actions.add(goal) },
            focus = { window, _ -> beforeInput(); actions.add(window.title) },
            answer = { _, _ -> "" },
            executeLocal = { action, _ ->
                beforeInput()
                val cmd = action.commands.single() as LiveCommand.Scroll
                actions.add("dy=" + cmd.dy)
                LocalActionOutcome.Ready
            },
        ).apply {
            start(LivePrefs(enabled = true, openAiApiKey = "fixture", typeSafeApiKey = "fixture"), shareImmediately = true)
        }

        fun local(text: String) = emit(SpeechEvent.ProvisionalFinal(text, 1, SpeechTiming(100, 800, 1080, 1100)))
        fun cloud(text: String, order: Long = 1) = emit(SpeechEvent.Final(text, "id$order", order))
    }

    @Test fun provisionalScrollConfirmsAcrossCasePunctuationAndWhitespaceWithoutASecondAction() = runTest {
        val s = Session(backgroundScope)
        runCurrent()
        s.local("Een stukje hoger, graag!")
        runCurrent()
        assertTrue(s.inputs.single().conversation!!.provisionalFinal)
        assertTrue(s.inputs.single().conversation!!.partial)
        assertEquals(listOf("dy=5"), s.actions)
        assertNull(s.live.state.value.feedback)
        s.emit(SpeechEvent.Partial("een stukje", "id1", revision = 1, turnSeq = 1))
        s.cloud("EEN   stukje hoger graag.")
        s.cloud("EEN   stukje hoger graag.")
        runCurrent()
        assertEquals(1, s.inputs.size)
        assertEquals(listOf("dy=5"), s.actions)
        assertEquals(ConversationState.Feedback(1, ConversationState.Outcome.Acted), s.live.state.value.feedback)
    }

    @Test fun dictationWaitsForAuthoritativeSpellingEvenWithAStepInTheResponse() = runTest {
        val s = Session(backgroundScope, intent = ConversationIntent.Dictate)
        runCurrent()
        s.local("Write down the colour amber.")
        runCurrent()
        assertTrue(s.actions.isEmpty())
        assertNull(s.live.state.value.feedback)
        s.cloud("Write down the color amber.")
        runCurrent()
        assertTrue(s.actions.single().contains("color amber"))
        assertFalse(s.inputs.last().conversation!!.partial)
    }

    @Test fun approvalCodeNeverReachesTheProvisionalProviderOrGrantsConsent() = runTest {
        val s = Session(backgroundScope)
        runCurrent()
        val request = async { s.approvals.ask("Publish", HelperFrame(foregroundHwnd = 8L), 60_000) }
        runCurrent()
        val code = s.approvals.pending.value!!.code
        s.local("Approve $code")
        runCurrent()
        assertFalse(request.isCompleted)
        assertTrue(s.inputs.isEmpty() && s.actions.isEmpty())
        s.cloud("Approve $code")
        runCurrent()
        assertEquals(ApprovalResult.Allowed, request.await())
    }

    @Test fun mismatchRevokesTheOperatorAndDropsAnInFlightFocusBeforeRerouting() = runTest {
        val stalled = CompletableDeferred<Unit>()
        val s = Session(backgroundScope, ProvisionalStep.Focus) { stalled.await() }
        runCurrent()
        s.local("Bring forward Tide Atlas.")
        runCurrent()
        val before = s.releases
        s.cloud("Bring forward the calendar.")
        runCurrent()
        stalled.complete(Unit)
        runCurrent()
        assertEquals(before + 1, s.releases)
        assertEquals(listOf("Bring forward the calendar."), s.actions)
        assertEquals(listOf(true, false), s.inputs.map { it.conversation!!.provisionalFinal })
    }

    @Test fun newerAcceptedTaskWinsOverLateCloudCorrection() = runTest {
        val s = Session(backgroundScope, ProvisionalStep.Focus)
        runCurrent()
        s.local("Bring forward Tide Atlas.")
        runCurrent()
        assertEquals(listOf("Tide Atlas"), s.actions)
        s.cloud("Find the next train.", order = 2)
        runCurrent()
        s.cloud("Bring forward a different window.")
        runCurrent()
        assertEquals(listOf("Tide Atlas", "Find the next train."), s.actions)
        assertEquals(2L, s.live.state.value.feedback?.turn)
    }

    @Test fun continuingSpeechRetractsOnlyTheLocalInputAndTheWholeCloudTurnStillRoutes() = runTest {
        val stalled = CompletableDeferred<Unit>()
        val s = Session(backgroundScope) { stalled.await() }
        runCurrent()
        s.emit(SpeechEvent.Partial("A bit", "id1", revision = 1, turnSeq = 1))
        s.local("A bit higher.")
        runCurrent()
        val before = s.releases
        s.emit(SpeechEvent.ProvisionalRetraction(1))
        runCurrent()
        assertEquals(before + 1, s.releases)
        stalled.complete(Unit)
        s.cloud("A bit higher on the next page.")
        runCurrent()
        assertEquals(listOf("A bit higher on the next page."), s.actions)
    }

    @Test fun aNewerDecisionCancelsPendingInputBeforeTheOldFinalArrives() = runTest {
        val stalled = CompletableDeferred<Unit>()
        val s = Session(backgroundScope) { stalled.await() }
        runCurrent()
        s.local("A bit higher.")
        runCurrent()
        s.cloud("Find the next train.", order = 2)
        runCurrent()
        stalled.complete(Unit)
        runCurrent()
        s.cloud("A bit lower.")
        runCurrent()
        assertEquals(listOf("Find the next train."), s.actions)
    }

    @Test fun confirmedActionIsNotRepeatedWhenTheTranscriptRecoversAfterExpiry() = runTest {
        val s = Session(backgroundScope)
        runCurrent()
        s.local("A bit higher.")
        runCurrent()
        s.emit(SpeechEvent.Partial("", "id1", turnSeq = 1, expired = true))
        runCurrent()
        s.emit(SpeechEvent.Final("A bit higher!", "id1", 1, recovered = true))
        runCurrent()
        assertEquals(listOf("dy=5"), s.actions)
        assertEquals(ConversationState.Outcome.Acted, s.live.state.value.feedback?.outcome)
    }

    @Test fun physicalTakeoverRevokesBothTheLocalStepAndTheDelayedCloudFinal() = runTest {
        val stalled = CompletableDeferred<Unit>()
        val s = Session(backgroundScope) { stalled.await() }
        runCurrent()
        s.local("A bit higher please.")
        runCurrent()
        s.live.invalidatePending(keepSpeech = true)
        s.cloud("A bit lower please.")
        stalled.complete(Unit)
        runCurrent()
        assertTrue(s.actions.isEmpty())
        assertEquals(1, s.inputs.size)
    }

    @Test fun aLongerWindowTitleIsAReplacementAndNotASuffixToExecute() = runTest {
        val s = Session(backgroundScope, ProvisionalStep.Focus)
        runCurrent()
        s.local("Bring forward Tide Atlas.")
        runCurrent()
        s.cloud("Bring forward Tide Atlas North.")
        runCurrent()
        assertEquals(listOf("Tide Atlas", "Bring forward Tide Atlas North."), s.actions)
    }

    @Test fun anAdditionalInstructionDoesNotRepeatTheCompletedScroll() = runTest {
        val s = Session(backgroundScope)
        runCurrent()
        s.local("A bit higher.")
        runCurrent()
        s.cloud("A bit higher. Show the next departure.")
        runCurrent()
        assertEquals(listOf("dy=5", "Show the next departure"), s.actions)
    }

    @Test fun ambiguousOrPartialWindowTitlesCannotUseTheLocalStep() {
        val one = HelperWindow(11, "View", "app")
        assertNull(uniqueSpokenWindow("Show Preview.", listOf(one)))
        assertNull(uniqueSpokenWindow("Show View.", listOf(one, one.copy(hwnd = 12))))
        assertNull(uniqueSpokenWindow("Show View.", listOf(one.copy(focused = true))))
    }
}
