package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProvisionalFinalTest {
    private class Session(
        scope: CoroutineScope,
        val step: ProvisionalStep? = ProvisionalStep.ScrollUp,
        val intent: ConversationIntent = ConversationIntent.Start,
        val finalStep: ProvisionalStep? = null,
        val backend: DecisionBackend? = null,
        val beforeDecision: suspend (DecisionInput) -> Unit = {},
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
                    beforeDecision(input)
                    if (backend != null) return backend.evaluate(input, prefs)
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent,
                        provisionalStep = when {
                            input.conversation!!.provisionalFinal -> step
                            input.conversation.checkExecutedStep -> finalStep
                            else -> null
                        })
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

    @Test fun realDecisionGateReusesAConfirmedIdleAnswerAndComparesAChangedScrollOnce() = runBlocking {
        for (same in listOf(true, false)) {
            val calls = mutableListOf<JsonObject>()
            val gate = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "api.typesafe.ai")
                val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
                calls.add(body)
                val reply = body.jevReply("instruction", step = if (same) "wait" else "ScrollDown")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(reply.toResponseBody()).build()
            }.build())
            val sessionScope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val s = Session(sessionScope, backend = gate)
                suspend fun until(condition: () -> Boolean) = withTimeout(5_000) {
                    while (!condition()) delay(5)
                }
                until { s.live.state.value.connected && s.live.state.value.sharing }
                s.local(if (same) "Find my notebook." else "Down a bit.")
                until { s.inputs.firstOrNull()?.conversation?.jevTurn?.reply != null }
                if (!same) until { s.actions.isNotEmpty() }
                s.cloud(if (same) "FIND my notebook!" else "Down a little.")
                until { s.live.state.value.feedback != null && s.live.state.value.thinking == 0 }
                assertEquals(if (same) 1 else 2, calls.size)
                assertTrue(calls.all { "step" in it.getValue("questions").jsonObject })
                assertEquals(if (same) listOf("FIND my notebook!") else listOf("dy=-5"), s.actions)
            } finally {
                sessionScope.cancel()
            }
        }
    }

    @Test fun supersededReadingCannotStopTheNextTaskEvenWhenItNeverBeganAnAction() = runTest {
        val s = Session(backgroundScope, step = null)
        runCurrent()
        s.local("A little higher.")
        runCurrent()
        s.cloud("Find the next train.", order = 2)
        runCurrent()
        val releases = s.releases
        s.cloud("Stop.")
        runCurrent()
        assertEquals(releases, s.releases)
        assertEquals(listOf("Find the next train."), s.actions)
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

    @Test fun dashAndConnectorPunctuationKeepTheWordBoundaryWithoutCallingAgain() = runTest {
        for (punctuation in listOf("-", "_", "‐", "–")) {
            val s = Session(backgroundScope)
            runCurrent()
            s.local("Scroll${punctuation}up.")
            runCurrent()
            s.cloud("Scroll up!")
            runCurrent()
            assertEquals(1, s.inputs.size)
            assertEquals(listOf("dy=5"), s.actions)
        }
    }

    @Test fun changedWordingChecksTheStepInTheFinalDecisionWithoutRepeatingTheScroll() = runTest {
        for (answer in listOf(ProvisionalStep.ScrollDown, ProvisionalStep.ScrollUp, null)) {
            val s = Session(backgroundScope, ProvisionalStep.ScrollDown, finalStep = answer)
            runCurrent()
            s.local("Down a bit.")
            runCurrent()
            val final = if (answer == ProvisionalStep.ScrollUp) "Up a little." else "Down a little."
            s.cloud(final)
            runCurrent()
            assertEquals(listOf(false, true), s.inputs.map { it.conversation!!.checkExecutedStep })
            assertEquals(if (answer == ProvisionalStep.ScrollDown) listOf("dy=-5") else listOf("dy=-5", final), s.actions)
            assertEquals(ConversationState.Outcome.Acted, s.live.state.value.feedback?.outcome)
        }
    }

    @Test fun sameFocusOperationOnlyConfirmsTheSameTarget() = runTest {
        for (target in listOf("Tide Atlas", "Tide Atlas North")) {
            val s = Session(backgroundScope, ProvisionalStep.Focus, finalStep = ProvisionalStep.Focus)
            runCurrent()
            s.local("Bring forward Tide Atlas.")
            runCurrent()
            s.cloud("Switch to $target.")
            runCurrent()
            assertEquals(if (target == "Tide Atlas") listOf(target) else listOf("Tide Atlas", "Switch to $target."), s.actions)
        }
    }

    @Test fun aChangingUnsettledWordDoesNotCancelTheProvisionalInput() = runTest {
        val stalled = CompletableDeferred<Unit>()
        val s = Session(backgroundScope) { stalled.await() }
        runCurrent()
        s.local("A little higher.")
        runCurrent()
        s.emit(SpeechEvent.Partial("A little hey", "id1", stableText = "A little", revision = 1, turnSeq = 1))
        runCurrent()
        stalled.complete(Unit)
        runCurrent()
        s.cloud("A little higher.")
        runCurrent()
        assertEquals(listOf("dy=5"), s.actions)
    }

    @Test fun retractedLocalReadingWithoutInputAllowsTheNextStableClause() = runTest {
        val s = Session(backgroundScope, step = null)
        runCurrent()
        s.local("A little higher.")
        runCurrent()
        s.emit(SpeechEvent.ProvisionalRetraction(1))
        s.emit(SpeechEvent.Partial("Scroll up", "id1", stableText = "Scroll up", earlyActionableClause = "Scroll up",
            revision = 1, turnSeq = 1))
        runCurrent()
        assertEquals(listOf(true, false), s.inputs.map { it.conversation!!.provisionalFinal })
        assertEquals(1, s.actions.size)
    }

    @Test fun localReadingDoesNotCancelAStableClauseDecisionInFlight() = runTest {
        val stalled = CompletableDeferred<Unit>()
        val s = Session(backgroundScope, beforeDecision = { stalled.await() })
        runCurrent()
        s.emit(SpeechEvent.Partial("Scroll up", "id1", stableText = "Scroll up", earlyActionableClause = "Scroll up",
            revision = 1, turnSeq = 1))
        runCurrent()
        s.local("Scroll up.")
        runCurrent()
        stalled.complete(Unit)
        runCurrent()
        assertFalse(s.inputs.single().conversation!!.provisionalFinal)
        assertEquals(1, s.actions.size)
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
        assertNull(s.live.state.value.feedback)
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
