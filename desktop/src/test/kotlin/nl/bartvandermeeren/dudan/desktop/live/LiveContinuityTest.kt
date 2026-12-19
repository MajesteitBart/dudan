package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.async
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
    private val approvals = LiveApprovals()
    private val callbacks = mutableListOf<(SpeechEvent) -> Unit>()
    private val heard = mutableListOf<String>()
    private val traces = mutableListOf<String>()
    private var unlocked: Boolean? = true
    private var acting = false
    private var releases = 0

    private val executed = mutableListOf<String>()
    private val focusProbes = mutableListOf<Long>()
    private val switched = mutableListOf<Long>()
    private var windows: List<HelperWindow>? = null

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
                override suspend fun isDesktopUnlocked() = unlocked
                override suspend fun listWindows() = windows ?: native.listWindows()
                override val capabilities = native.capabilities + "uia_focus"
                override suspend fun focusedUiElement(hwnd: Long): HelperUiElement? {
                    focusProbes.add(hwnd)
                    return null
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
            approvals = approvals, acting = { acting }, release = { releases++; acting = false },
            focus = { window, _ ->
                switched += window.hwnd
                windows = windows?.map { it.copy(focused = it.hwnd == window.hwnd) }
            },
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
        val request = "Make an Excel table with 11 apples and 7 pears and a bar chart."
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
        local(SpeechEvent.Final("Explain the selected workbook", "2", 2))
        runCurrent()
        assertTrue(heard.isEmpty())
        assertEquals(1, executed.size)
        assertTrue(session.state.value.reply.contains("OpenAI"))
        session.stop()
    }

    @Test fun switchWhileSpeakingThenContinueInTheSelectedApplication() = runTest {
        val session = begin(packaged = true)
        callbacks.single()(SpeechEvent.Error("quota", SpeechFailure.Quota))
        advanceTimeBy(1100)
        session.share()
        runCurrent()
        val local = callbacks.last()
        val notes = HelperWindow(1, "Excel instructions", "notepad.exe", focused = true)
        val workbook = HelperWindow(2, "Book1", "EXCEL.EXE")
        val prefix = "Switch to Excel."
        fun preview(n: Long) = local(SpeechEvent.Partial(prefix, "$n", stableText = prefix,
            earlyActionableClause = prefix, turnSeq = n, revision = 1))
        windows = listOf(notes, workbook, workbook.copy(hwnd = 3))
        preview(1)
        runCurrent()
        assertTrue(switched.isEmpty())
        local(SpeechEvent.Partial("", "1"))
        windows = listOf(notes, workbook)
        preview(2)
        runCurrent()
        assertEquals(listOf(2L), switched)
        assertTrue(executed.isEmpty())
        local(SpeechEvent.Final("Switch to Excel and make a table with apples 3 and pears 9.", "2", 2))
        runCurrent()
        assertEquals(listOf("In Excel, make a table with apples 3 and pears 9"), executed)
        local(SpeechEvent.Final("Voeg een staafdiagram toe.", "3", 3))
        runCurrent()
        assertEquals("In Excel, Voeg een staafdiagram toe.", executed.last())
        preview(4)
        runCurrent()
        windows = listOf(notes, workbook)
        local(SpeechEvent.Final("$prefix Type this into my workbook.", "4", 4))
        runCurrent()
        local(SpeechEvent.Final("Add a bar chart.", "5", 5))
        runCurrent()
        assertEquals(2, executed.size)
        assertEquals(listOf(2L), switched)
        assertTrue(heard.isEmpty())
        session.stop()
    }

    @Test fun aColdStartCanStillResolveACompoundSwitchWithoutReplayingAWithdrawnOne() = runTest {
        val session = begin(packaged = true)
        callbacks.single()(SpeechEvent.Error("quota", SpeechFailure.Quota))
        advanceTimeBy(1100)
        session.share()
        runCurrent()
        val local = callbacks.last()
        windows = listOf(HelperWindow(2, "Book1", "EXCEL.EXE"), HelperWindow(3, "Notes", "notepad.exe", focused = true))
        local(SpeechEvent.Final("Switch to Excel. No, cancel that.", "1", 1))
        runCurrent()
        assertTrue(switched.isEmpty() && executed.isEmpty())
        local(SpeechEvent.Final("Switch to Excel. Make a table with apples 3 and pears 9.", "2", 2))
        runCurrent()
        assertEquals(listOf(2L), switched)
        assertEquals(listOf("In Excel, Make a table with apples 3 and pears 9"), executed)
        local(SpeechEvent.Final("Wissel naar Kladblok en typ deze zin.", "3", 3))
        runCurrent()
        assertEquals(listOf(2L, 3L), switched)
        assertEquals("typ deze zin", executed.last())
        session.stop()
    }

    @Test fun onlyTheCompletedReplacementRunsAndWithdrawnWorkStaysCancelled() = runTest {
        val session = begin(packaged = true)
        callbacks.single()(SpeechEvent.Error("quota", SpeechFailure.Quota))
        advanceTimeBy(1100)
        session.share()
        runCurrent()
        val local = callbacks.last()
        val initial = "In Excel, create a table of sales by day with Monday 12 and Tuesday 20."
        val tickets = "make an Excel table of tickets by team, with Orange 8 and Purple 15 and add a bar chart."
        val orders = "maak in Excel een tabel van bestellingen per product met drie tafels en acht stoelen. Voeg een staafdiagram toe."
        local(SpeechEvent.Partial(initial, "1", stableClause = initial, earlyActionableClause = initial))
        runCurrent()
        assertTrue(executed.isEmpty())
        local(SpeechEvent.Final("$initial Actually, $tickets", "1", 1))
        runCurrent()
        assertEquals(listOf(tickets), executed)
        local(SpeechEvent.Final("Maak in Excel een tabel van bezoekers per dag met maandag 36, dinsdag 18 en woensdag 42. Nee, $orders", "2", 2))
        runCurrent()
        assertEquals(listOf(tickets, orders), executed)
        local(SpeechEvent.Final("$initial No, cancel that.", "3", 3))
        runCurrent()
        assertTrue("turn.withdrawn" in traces)
        local(SpeechEvent.Final("Open Notepad. Actually, open Calculator.", "4", 4))
        runCurrent()
        assertEquals(listOf(tickets, orders, "open Calculator."), executed)
        assertTrue(heard.isEmpty())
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

    @Test fun prepareTheActiveBrowserOnceOnlyWhileSharing() = runTest {
        val session = begin()
        advanceTimeBy(2500)
        assertTrue(focusProbes.isEmpty())
        session.share()
        advanceTimeBy(5500)
        assertEquals(listOf(1L), focusProbes)
        assertTrue(executed.isEmpty())
        session.stop()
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

    @Test fun onlyAStandaloneReplyIsConsent() {
        for (text in listOf("bevestig", " Bevestig. ", "BEVESTIG!")) assertTrue(text, isApprovalReply(text))
        for (text in listOf("", "ja", "approve", "confirm", "bevestig?", "“bevestig”", "bevestig niet",
            "Typ bevestig", "ja, bevestig", "bevestig 4821", "Bevestig vier acht twee één", "Approve 4821.")) {
            assertFalse(text, isApprovalReply(text))
        }
    }

    @Test fun replyMustStartAndFinishDuringTheSameRequest() = runTest {
        val session = begin()
        val emit = callbacks.single()
        emit(SpeechEvent.Final("bevestig", "idle"))
        emit(SpeechEvent.Partial("beves", "early"))
        val first = async { approvals.ask("first", null, 1000) }
        runCurrent()
        emit(SpeechEvent.Final("bevestig", "early"))
        emit(SpeechEvent.Final("bevestig", "late", timing = SpeechTiming(speechStartMs = 1)))
        emit(SpeechEvent.Final("bevestig", "unknown-onset"))
        emit(SpeechEvent.Partial("bevestig", "changed"))
        runCurrent()
        assertFalse(first.isCompleted)
        val second = async { approvals.ask("second", null, 1000) }
        runCurrent()
        assertEquals(ApprovalResult.Invalidated, first.await())
        val onset = approvals.pending.value!!.startedNanos / 1_000_000 + 1
        emit(SpeechEvent.Final("bevestig", "changed", timing = SpeechTiming(speechStartMs = onset)))
        emit(SpeechEvent.Partial("bevestig", "valid", timing = SpeechTiming(speechStartMs = onset)))
        runCurrent()
        assertFalse(second.isCompleted)
        emit(SpeechEvent.Final("Bevestig.", "valid"))
        runCurrent()
        assertEquals(ApprovalResult.Allowed, second.await())
        val timed = async { approvals.ask("send", null, 1000, sendMessage = true) }
        runCurrent()
        emit(SpeechEvent.Final("bevestig", "valid"))
        emit(SpeechEvent.Final("bevestig", "send", timing = SpeechTiming(speechStartMs = approvals.pending.value!!.startedNanos / 1_000_000 + 1)))
        runCurrent()
        assertFalse(timed.isCompleted)
        assertTrue(heard.isEmpty())
        assertEquals(ApprovalResult.TimedOut, timed.await())
        session.stop()
    }

    @Test fun leavingAnUnansweredFieldRestoresFocusBeforeResuming() = runTest {
        val frame = HelperFrame(foregroundHwnd = 7L)
        val restored = mutableListOf<Long>()
        for (outcome in listOf(ApprovalResult.Declined, ApprovalResult.Invalidated, ApprovalResult.TimedOut)) {
            val result = async { approvals.ask("close", frame, 1000) }
            runCurrent()
            val id = approvals.pending.value!!.id
            approvals.editor = LiveApprovals.Editor(id, 9L) { restored.add(it) }
            when (outcome) {
                ApprovalResult.Declined -> approvals.respond(id, false)
                ApprovalResult.Invalidated -> approvals.invalidate()
                else -> advanceTimeBy(1001)
            }
            assertEquals(outcome, result.await())
            assertEquals(listOf(7L), restored)
            assertNull(approvals.editor)
            restored.clear()
        }
    }

    @Test fun onlyTheCurrentReplyFieldCanTemporarilyTakeFocus() = runTest {
        val frame = HelperFrame(foregroundHwnd = 7L, activeWindow = "Notes", jpegB64 = "before")
        val request = async { approvals.ask("close", frame, 1000) }
        runCurrent()
        val id = approvals.pending.value!!.id
        approvals.editor = LiveApprovals.Editor(id, 9L) { target ->
            assertEquals(7L, target)
            false
        }
        assertFalse(approvals.invalidateIfTargetChanged(frame.copy(foregroundHwnd = 9L)))
        assertFalse(approvals.confirm(id, "bevestig"))
        assertEquals(ApprovalResult.TargetChanged, request.await())
        val next = async { approvals.ask("another", frame, 1000) }
        runCurrent()
        assertTrue(approvals.invalidateIfTargetChanged(frame.copy(foregroundHwnd = 9L)))
        assertEquals(ApprovalResult.TargetChanged, next.await())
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
