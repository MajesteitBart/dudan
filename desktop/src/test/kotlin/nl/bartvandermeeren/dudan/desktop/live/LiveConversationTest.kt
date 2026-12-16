package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

class LiveConversationTest {
    @Test fun directAddressCannotLeakToDesktopWhenPunctuationChanges() {
        val ctx = ConversationContext("", false, false, listOf("job" to "Investigate the deployment"))
        val two = "Clark, investigate that deployment; meanwhile, open the second pull request."
        assertEquals(setOf("Ignore", "Both"), conversationChoices(two, ctx).keys)
        assertEquals("open the second pull request.", splitAssignment(two)?.second)
        val follow = "Clark kwam het door de migratie van gisteren?"
        assertEquals(setOf("Ignore", "Assign", "FollowUp", "FollowUp0"), conversationChoices(follow, ctx).keys)
        assertEquals(setOf("Ignore"), conversationChoices(follow, ctx.copy(partial = true)).keys)
        val draft = conversationChoices("Type Clark reviewed the proposal", ctx)
        assertTrue("Start" in draft)
        assertFalse("Assign" in draft || "FollowUp0" in draft)
    }

    @Test fun noCaptureWithoutConsentAndTakeoverFencesDelayedDecisions() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        var closed = false
        lateinit var emit: (SpeechEvent) -> Unit
        val delayed = CompletableDeferred<Unit>()
        val actions = mutableListOf<String>()
        val conversation = LiveConversation(
            scope, helper, LiveMemory(),
            factory = { _, callback ->
                emit = callback
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() { closed = true }
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance == "slow") withContext(NonCancellable) { delayed.await() }
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
                }
            },
            approvals = LiveApprovals(), acting = { false }, release = {},
            focus = { _, _ -> fail("Unexpected focus") }, execute = { goal, _ -> actions.add(goal) }, answer = { _, _ -> "" },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"))
            withTimeout(2000) { while (!conversation.state.value.connected) yield() }
            emit(SpeechEvent.Final("Open my inbox"))
            yield()
            yield()
            assertFalse(conversation.state.value.sharing)
            assertEquals(ConversationState.Notice.ShareFirst, conversation.state.value.notice)
            assertTrue(helper.snapshotMonitors.isEmpty())
            conversation.share()
            conversation.speech("slow", final = true, id = "a")
            yield()
            conversation.invalidatePending()
            delayed.complete(Unit)
            conversation.speech("zoek mijn voorstel", final = true, id = "b")
            conversation.speech("zoek mijn voorstel", final = true, id = "b")
            yield()
            conversation.stopSharing()
            conversation.preview(0)
            assertNull(conversation.state.value.preview)
            conversation.stop()
            emit(SpeechEvent.Final("stale"))
            yield()
            assertEquals(listOf("zoek mijn voorstel"), actions)
            assertTrue(closed)
            assertEquals(ConversationState(), conversation.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun oneWindowFocusIsConsumedAndAsidesDoNotBlockSteering() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(7, "Inbox", "Mail.exe"))).apply { start() }
        val goals = mutableListOf<String>()
        val releases = mutableListOf<String>()
        var working = false
        val memory = LiveMemory()
        val conversation = LiveConversation(
            scope, helper, memory,
            factory = { _, callback -> object : RealtimeSpeech {
                override fun start() = callback(SpeechEvent.Ready)
                override fun close() {}
            } },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    val intent = when {
                        input.utterance.startsWith("No, that's") -> ConversationIntent.Ignore
                        input.utterance.startsWith("Nee,") -> ConversationIntent.Correct
                        else -> ConversationIntent.Start
                    }
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
                }
            },
            approvals = LiveApprovals(), acting = { working }, release = { working = false; releases.add("release") },
            focus = { _, query -> goals.add(query) }, execute = { goal, _ -> working = true; goals.add(goal) }, answer = { _, _ -> "" },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"))
            withTimeout(2000) { while (!conversation.state.value.connected) yield() }
            conversation.share()
            val text = "Dudan, open Mail and find the proposal"
            conversation.speech(text, false, "item1", "Dudan, open Mail")
            yield()
            assertEquals(listOf("Mail.exe"), goals)
            conversation.speech(text, true, "item1")
            yield()
            assertEquals(listOf("Mail.exe", "find the proposal"), goals)
            conversation.speech("No, that's fine", false, "item2", "No, that's fine")
            yield()
            conversation.speech("No, that's fine", true, "item2")
            yield()
            assertTrue(working)
            assertTrue(releases.isEmpty())
            conversation.speech("Nee, het andere voorstel", false, "item3")
            yield()
            assertFalse(working)
            conversation.speech("Nee, het andere voorstel", true, "item3")
            yield()
            assertTrue(working)
            assertEquals(3, goals.size)
            assertTrue(goals.last().contains("find the proposal"))
            assertTrue(goals.last().contains("het andere voorstel"))
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun approvalIsOneShotAndBoundToTheScreen() = runBlocking {
        val approvals = LiveApprovals()
        val frame = HelperFrame(jpegB64 = "a", activeWindow = "Draft", foregroundHwnd = 1L)
        assertTrue(frame.sameApprovalTarget(frame.copy()))
        val first = async { approvals.ask("send", frame, 1000) }
        yield()
        val id = approvals.pending.value!!.id
        val second = async { approvals.ask("new recipient", frame, 1000) }
        yield()
        approvals.respond(id, true)
        assertFalse(first.await())
        assertFalse(second.isCompleted)
        approvals.respond(approvals.pending.value!!.id, true)
        assertTrue(second.await())
        assertFalse(frame.sameApprovalTarget(frame.copy(jpegB64 = "b")))
        assertFalse(frame.sameApprovalTarget(frame.copy(activeWindow = "Other")))
        assertTrue(LiveCommand.Press("ctrl+enter").requiresLiveApproval(false))
        assertTrue(LiveCommand.Click(3, 5, label = "Send").requiresLiveApproval(false))
    }
}
