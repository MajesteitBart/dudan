package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TakeoverSpeechTest {
    private class Session(scope: CoroutineScope, helper: FakeLiveHelper = FakeLiveHelper(), suspendFocus: Boolean = false) {
        val actions = mutableListOf<String>()
        var releases = 0
        lateinit var emit: (SpeechEvent) -> Unit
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
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs) =
                    DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
            },
            approvals = LiveApprovals(), acting = { false }, release = { releases++ },
            execute = { goal, _ -> actions.add(goal) },
            focus = { _, query -> actions.add(query); if (suspendFocus) awaitCancellation() },
            answer = { _, _ -> "" },
        ).apply { start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true) }
    }

    @Test fun aRecoveredFinalCannotRepeatAnExecutedOrUnconfirmedEarlyStep() = runTest {
        for (pending in listOf(false, true)) {
            val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(7, "Atlas", "atlas.exe")))
            val session = Session(backgroundScope, helper, suspendFocus = pending)
            runCurrent()
            val clause = SpeechClause("map", 1, 1, "Open Atlas", 0, 100, 190)
            session.emit(SpeechEvent.Partial("Open Atlas", "map", stableText = "Open Atlas",
                revision = 1, turnSeq = 1, clauseUpdate = clause))
            runCurrent()
            assertEquals(listOf("Atlas"), session.actions)
            session.emit(SpeechEvent.Partial("", "map", turnSeq = 1, expired = true,
                clauseUpdate = clause.copy(state = SpeechClause.State.Retracted)))
            runCurrent()
            assertEquals(ConversationState.Outcome.Repeat, session.live.state.value.feedback?.outcome)
            session.emit(SpeechEvent.Final("Open Atlas", "map", 1, recovered = true))
            runCurrent()
            assertEquals(listOf("Atlas"), session.actions)
            assertEquals(if (pending) ConversationState.Outcome.Repeat else ConversationState.Outcome.Acted,
                session.live.state.value.feedback?.outcome)
            session.live.stop()
        }
    }

    @Test fun aRetractionDoesNotEraseTheGenerationOfAnInterruptedStep() = runTest {
        val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(7, "Atlas", "atlas.exe")))
        val session = Session(backgroundScope, helper)
        runCurrent()
        val clause = SpeechClause("map", 1, 1, "Open Atlas", 0, 100, 190)
        val partial = SpeechEvent.Partial("Open Atlas and zoom in", "map", stableText = "Open Atlas and",
            revision = 1, turnSeq = 1, clauseUpdate = clause)
        session.emit(partial)
        runCurrent()
        assertEquals(1, session.actions.size)
        session.live.invalidatePending(keepSpeech = true)
        session.emit(SpeechEvent.Final("Open Atlas Pro and zoom in", "map", 1,
            clauseUpdate = clause.copy(state = SpeechClause.State.Retracted)))
        runCurrent()
        assertEquals(1, session.actions.size)
        assertTrue(session.live.state.value.reply.isNotBlank())
    }

    @Test fun delayedFinalOfFinishedSpeechCannotRunAfterTakeover() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        val request = "Bring the tide chart in Pelagic Atlas into view."
        val now = System.nanoTime() / 1_000_000
        session.live.invalidatePending(keepSpeech = true)
        session.emit(SpeechEvent.Final(request, "old", 1, SpeechTiming(now - 900, now - 400, now - 100, now + 800)))
        runCurrent()
        assertTrue(session.actions.toString(), session.actions.isEmpty())
        assertTrue(session.live.state.value.reply.isNotBlank())
        // Same words, different recording. The last voiced frame was after takeover.
        session.emit(SpeechEvent.Final(request, "new", 2, SpeechTiming(now - 40, now + 1000, now + 1200, now + 1300)))
        runCurrent()
        assertEquals(listOf(request), session.actions)
    }

    @Test fun aDelayedStopSharingStillRevokesAccessButLateConsentCannotRestoreIt() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        assertTrue(session.live.state.value.sharing)
        val now = System.nanoTime() / 1_000_000
        val finished = SpeechTiming(now - 900, now - 400, now - 200, now + 800)
        session.live.invalidatePending(keepSpeech = true)
        session.emit(SpeechEvent.Final("Stop sharing", "hide", 1, finished))
        runCurrent()
        assertFalse(session.live.state.value.sharing)
        session.emit(SpeechEvent.Final("Share my screen", "consent", 2, finished))
        runCurrent()
        assertFalse(session.live.state.value.sharing)
        assertTrue(session.actions.isEmpty())
    }

    @Test fun stopAndHoldStillReleaseControlWhenTheirFinalArrivesLate() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        val now = System.nanoTime() / 1_000_000
        session.live.invalidatePending(keepSpeech = true)
        for ((i, request) in listOf("Stop", "Hold on", "Wacht even").withIndex()) {
            val before = session.releases
            session.emit(SpeechEvent.Final(request, "stop-$i", i + 1L, SpeechTiming(now - 900, now - 400)))
            runCurrent()
            assertEquals(request, before + 1, session.releases)
        }
        assertTrue(session.actions.isEmpty())
    }

    @Test fun bogusHookTimingCannotMoveTakeoverWeeksIntoThePast() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        val now = System.nanoTime() / 1_000_000
        session.live.invalidatePending(keepSpeech = true, physicalEventMs = System.currentTimeMillis() - 0xffff_ffffL)
        session.emit(SpeechEvent.Final("Find the chart", "late", 1, SpeechTiming(now - 9_000, now - 6_000)))
        runCurrent()
        assertTrue(session.actions.isEmpty())
        assertTrue(session.live.state.value.reply.isNotBlank())
    }

    @Test fun finalDoesNotRepeatInterruptedNavigation() = runTest {
        // The destination is an existing window. Suspend after sending focus, before confirmation.
        val destination = "https://www.wikipedia.org/"
        val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(7, destination, "browser.exe")))
        val session = Session(backgroundScope, helper, suspendFocus = true)
        runCurrent()
        val request = "Open $destination"
        session.live.speech(request, false, "site", earlyActionableClause = request)
        runCurrent()
        assertEquals(listOf("https://www.wikipedia.org/"), session.actions)
        session.live.invalidatePending(keepSpeech = true)
        session.live.speech("$request, please", true, "site")
        runCurrent()
        assertEquals(listOf("https://www.wikipedia.org/"), session.actions)
        assertTrue(session.live.state.value.reply.isNotBlank())
    }

    @Test fun queuedFinalAndLateCommitUseLastVoicedFrame() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        val now = System.nanoTime() / 1_000_000
        session.emit(SpeechEvent.Final("Find the chart", "queued", 1))
        session.live.invalidatePending(keepSpeech = true)
        runCurrent()
        assertTrue(session.live.state.value.reply.isNotBlank())
        session.emit(SpeechEvent.Final("Open the chart", "late", 2, SpeechTiming(now - 500, now - 20, now + 800)))
        runCurrent()
        assertTrue(session.actions.isEmpty())
    }

    @Test fun committedPartialCannotBeRevivedByAnUntimedFinal() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        val now = System.nanoTime() / 1_000_000
        session.live.speech("Find", false, "item", timing = SpeechTiming(now - 800, now - 400, now - 200))
        session.live.invalidatePending(keepSpeech = true)
        session.live.speech("Find the chart", true, "item")
        runCurrent()
        assertTrue(session.actions.isEmpty())
        assertTrue(session.live.state.value.reply.isNotBlank())
    }

    @Test fun hookDeliveryDelayDoesNotDiscardWordsSpokenAfterTakingControl() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        val now = System.nanoTime() / 1_000_000
        session.live.invalidatePending(keepSpeech = true, physicalEventMs = System.currentTimeMillis() - 1500)
        val request = "Bring the tide chart in Pelagic Atlas into view."
        session.emit(SpeechEvent.Final(request, "continued", 1, SpeechTiming(now - 2300, now - 800, now - 500)))
        runCurrent()
        assertEquals(listOf(request), session.actions)
    }

    @Test fun listeningForADestinationIsNotAnInterruptedVisit() = runTest {
        val session = Session(backgroundScope)
        runCurrent()
        session.live.speech("Open Wikipedia", false, "still-speaking")
        runCurrent()
        assertTrue(session.actions.isEmpty())
        session.live.invalidatePending(keepSpeech = true)
        session.live.speech("https://www.wikipedia.org/", true, "still-speaking")
        runCurrent()
        assertEquals(listOf("https://www.wikipedia.org/"), session.actions)
    }
}
