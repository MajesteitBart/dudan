package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.agentBarState
import nl.bartvandermeeren.dudan.desktop.liveText
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LiveLivenessTest {
    @get:Rule val folder = TemporaryFolder()
    private val callbacks = mutableListOf<(SpeechEvent) -> Unit>()
    private val approvals = LiveApprovals()
    private val stages = mutableListOf<String>()
    private var closes = 0
    private lateinit var trace: LiveTrace
    private lateinit var owner: CoroutineScope

    private suspend fun TestScope.begin(
        sharing: Boolean = false,
        unlocked: suspend () -> Boolean? = { true },
        windows: suspend () -> List<HelperWindow> = { emptyList() },
        speech: (((SpeechEvent) -> Unit) -> RealtimeSpeech)? = null,
        rules: LiveRuleEngine = LiveRuleEngine(),
        execute: (String, DecisionOutput) -> Unit = { _, _ -> error("Unexpected action") },
        decide: suspend (DecisionInput) -> DecisionOutput = { error("No speech should be routed") },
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
                speech?.invoke(callback) ?: object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() { closes++ }
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs) = decide(input)
            },
            approvals = approvals, acting = { false }, release = {}, ruleEngine = rules,
            execute = execute, answer = { _, _ -> "" },
            trace = { stages += it }, debugTrace = trace, nowMs = { testScheduler.currentTime },
        )
        session.start(prefs, shareImmediately = sharing)
        runCurrent()
        assertTrue(session.state.value.connected)
        return session
    }

    private suspend fun recordedEvents(): List<JsonObject> {
        trace.stop("test")!!.join()
        return trace.latest.value!!.resolve("events.jsonl").readLines().map {
            Json.parseToJsonElement(it).jsonObject
        }
    }

    private suspend fun events() = recordedEvents().map { it.requiredText("event") }

    @Test fun repeatedFailuresBackOffToFiveSecondsAndResetAfterASustainedRun() = runTest {
        val starts = mutableListOf<Long>()
        val job = backgroundScope.launch {
            superviseLiveLoop(null, "watchdog", testScheduler.timeSource) {
                starts += testScheduler.currentTime
                if (starts.size == 8) delay(6_000)
                if (starts.size == 10) awaitCancellation()
                error("failed attempt")
            }
        }
        advanceTimeBy(30_000)
        job.cancelAndJoin()
        assertEquals(
            listOf(300L, 600L, 1_200L, 2_400L, 4_800L, 5_000L, 5_000L, 6_300L, 600L),
            starts.zipWithNext { a, b -> b - a },
        )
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

    @Test fun failedReplacementSetupCannotBypassTheRetryLimit() = runTest {
        val session = begin(speech = { callback ->
            object : RealtimeSpeech {
                override fun start() {
                    if (callbacks.size > 1) error("setup failed")
                    callback(SpeechEvent.Ready)
                }
                override fun close() { closes++ }
            }
        })
        callbacks.single()(SpeechEvent.Error("lost", SpeechFailure.Connection))
        advanceTimeBy(5_000)
        assertEquals(2, callbacks.size)
        assertEquals(2, closes)
        assertFalse(session.active)
        assertEquals(ConversationState.Notice.Connection, session.state.value.notice)
        assertFalse("watchdog.restart" in events())
    }

    private fun assertRepeatPrompt(session: LiveConversation) {
        assertEquals(liveText(
            "I’m listening again. Please repeat what I missed.",
            "Ik luister weer. Herhaal wat ik heb gemist.",
        ), agentBarState(session.state.value, null, null)?.text)
    }

    @Test fun connectionDropMidSentenceAsksForARepeatOnceListeningAgain() = runTest {
        val session = begin()
        val send = callbacks.single()
        send(SpeechEvent.Partial("While we", "unfinished", turnSeq = 1))
        runCurrent()
        assertEquals("While we", session.state.value.transcript)
        send(SpeechEvent.Error("lost", SpeechFailure.Connection))
        runCurrent()
        assertFalse(session.state.value.connected)
        assertTrue(session.state.value.transcript.isEmpty())
        assertTrue(session.state.value.reply.isEmpty())
        advanceTimeBy(1_100)
        assertTrue(session.state.value.connected)
        assertRepeatPrompt(session)
        session.stop()
        trace.stop("test")!!.join()
    }

    @Test fun singleExpiryWithoutDeltasShowsRepeatThenRoutesOnlyTheMatchingLateFinalOnce() = runTest {
        val socket = RealtimeSpeechTest.Session()
        val decisions = mutableListOf<String>()
        val finish = CompletableDeferred<Unit>()
        val session = begin(
            speech = { callback -> socket.onReceive = callback; socket.ready(); socket.client },
            decide = {
                decisions += it.utterance
                finish.await()
                DecisionOutput(true, LiveRoute.Ignore, ActionRisk.Safe, intent = ConversationIntent.Ignore)
            },
        )
        socket.sound.phrase()
        socket.receive("""{"type":"input_audio_buffer.committed","item_id":"a"}""")
        socket.feed(ByteArray(FRAME_BYTES), 160)
        socket.client.checkTimeout()
        runCurrent()
        assertEquals(ConversationState.Feedback(1, ConversationState.Outcome.Repeat, ConversationState.RepeatReason.TranscriptExpired),
            session.state.value.feedback)
        assertTrue(decisions.isEmpty())
        assertTrue(session.state.value.connected)
        val sent = socket.sent.size
        socket.feed(ByteArray(FRAME_BYTES), 75)
        val final = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"a","content_index":0,"transcript":"I was thinking about it."}"""
        socket.receive(final)
        socket.receive(final)
        runCurrent()
        assertNull(session.state.value.feedback)
        assertEquals(listOf("I was thinking about it."), decisions)
        assertEquals(sent, socket.sent.size)
        finish.complete(Unit)
        runCurrent()
        assertEquals(ConversationState.Outcome.Aside, session.state.value.feedback?.outcome)
        session.stop()
        val events = recordedEvents()
        val acks = events.filter { it.requiredText("event") == "decision.ack" }
        assertEquals(listOf("Repeat", "Aside"), acks.map { it.requiredText("outcome") })
        assertTrue(acks.all { it.getValue("turn").jsonPrimitive.long == 1L })
        assertTrue(acks.first().getValue("transcriptExpired").jsonPrimitive.boolean)
        assertEquals(1, events.count { it.requiredText("event") == "speech.recovered" })
    }

    private fun TestScope.recover(text: String, order: Long = 1) {
        val send = callbacks.single()
        val id = "turn$order"
        send(SpeechEvent.Partial("", id, turnSeq = order, expired = true))
        send(SpeechEvent.Final(text, id, order, recovered = true))
        runCurrent()
    }

    private fun assertFreshSpeechRequired(session: LiveConversation, order: Long = 1) {
        assertEquals(ConversationState.Feedback(order, ConversationState.Outcome.Repeat,
            ConversationState.RepeatReason.FreshSpeechRequired), session.state.value.feedback)
    }

    @Test fun recoveredCodeLeavesTheOriginalApprovalPendingUntilSpokenAgain() = runTest {
        val session = begin(sharing = true)
        val result = async { approvals.ask("Change access", null, 60_000) }
        runCurrent()
        val pending = checkNotNull(approvals.pending.value)
        val response = "Approve ${pending.code}"
        val send = callbacks.single()
        // The partial captures the exact approval that would otherwise accept the late code.
        send(SpeechEvent.Partial("Approve", "turn1", turnSeq = 1))
        recover(response)
        assertSame(pending, approvals.pending.value)
        assertFalse(result.isCompleted)
        assertFreshSpeechRequired(session)
        send(SpeechEvent.Final(response, "fresh", 2))
        runCurrent()
        assertEquals(ApprovalResult.Allowed, result.await())
        session.stop()
        val events = recordedEvents()
        val ack = events.last { it.requiredText("event") == "decision.ack" && it.getValue("turn").jsonPrimitive.long == 1L }
        assertEquals("Repeat", ack.requiredText("outcome"))
        assertEquals("FreshSpeechRequired", ack.requiredText("repeatReason"))
        assertTrue(events.filter { it.requiredText("event") == "speech.final" }.all { it.getValue("redacted").jsonPrimitive.boolean })
    }

    @Test fun recoveredSendCannotStartWorkOrArmTheCountdown() = runTest {
        val actions = mutableListOf<ConversationIntent?>()
        val session = begin(sharing = true, execute = { _, decision -> actions += decision.intent }) {
            DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Irreversible, intent = ConversationIntent.SendMessage)
        }
        recover("Send it.")
        advanceTimeBy(6_000)
        assertTrue(actions.isEmpty())
        assertNull(approvals.pending.value)
        assertFreshSpeechRequired(session)
        callbacks.single()(SpeechEvent.Final("Send it.", "fresh", 2))
        runCurrent()
        assertEquals(listOf(ConversationIntent.SendMessage), actions)
        session.stop()
        trace.stop("test")!!.join()
    }

    @Test fun recoveredSafeInstructionStillExecutesOnce() = runTest {
        val actions = mutableListOf<String>()
        val session = begin(sharing = true, execute = { text, _ -> actions += text }) {
            assertTrue(it.conversation!!.recovered)
            DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
        }
        recover("Show the next page.")
        callbacks.single()(SpeechEvent.Final("Show the next page.", "turn1", 1, recovered = true))
        runCurrent()
        assertEquals(listOf("Show the next page."), actions)
        assertEquals(ConversationState.Outcome.Acted, session.state.value.feedback?.outcome)
        session.stop()
        trace.stop("test")!!.join()
    }

    @Test fun recoveredDecisionsCannotResolveAnApprovalOrActOnAnAuthorizationScore() = runTest {
        val decisions = listOf(ConversationIntent.ApprovalAllow, ConversationIntent.ApprovalDeny,
            ConversationIntent.Decline, ConversationIntent.Cancel, ConversationIntent.Hold, ConversationIntent.Consequential, ConversationIntent.SendMessage,
            ConversationIntent.Start)
        var index = 0
        val session = begin(sharing = true) {
            val intent = decisions[index++]
            DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent,
                authorizationDetected = intent == ConversationIntent.Start)
        }
        val result = async { approvals.ask("Change access", null, 60_000) }
        runCurrent()
        val pending = checkNotNull(approvals.pending.value)
        decisions.indices.forEach {
            val order = it + 1L
            callbacks.single()(SpeechEvent.Partial("My", "turn$order", turnSeq = order))
            recover("My decision.", order)
            assertFreshSpeechRequired(session, order)
            assertSame(pending, approvals.pending.value)
        }
        assertEquals(decisions.size, index)
        session.stop()
        assertEquals(ApprovalResult.Invalidated, result.await())
        trace.stop("test")!!.join()
    }

    @Test fun recoveredConsentCannotGrantScreenAccess() = runTest {
        val session = begin()
        recover("Share screen.")
        assertFalse(session.state.value.sharing)
        assertFreshSpeechRequired(session)
        session.stop()
        trace.stop("test")!!.join()
    }

    @Test fun recoveredTriggerCannotStartASensitiveRule() = runTest {
        val definition = "When I say ready, finalize the change."
        val rules = fakeRuleEngine(mapOf(definition to ruleJson("voice", "finalize the change", "ready", sensitive = true)))
        val session = begin(sharing = true, rules = rules)
        rules.edit(definition, LivePrefs())
        assertTrue(checkNotNull(rules.matchTrigger("Ready.")).requiresApproval)
        recover("Ready.")
        assertFreshSpeechRequired(session)
        assertNull(rules.invocation)
        session.stop()
        trace.stop("test")!!.join()
    }

    @Test fun ordinaryResetsStayQuietAndTakeoverInvalidatesAnExpiredTurn() = runTest {
        val session = begin()
        val send = callbacks.single()
        send(SpeechEvent.Partial("Maybe", "first", turnSeq = 1))
        send(SpeechEvent.Partial("", "first", turnSeq = 1))
        runCurrent()
        assertNull(session.state.value.feedback)
        send(SpeechEvent.Partial("The", "second", turnSeq = 2))
        send(SpeechEvent.Partial("", "second", turnSeq = 2, expired = true))
        runCurrent()
        assertEquals("", session.state.value.transcript)
        assertEquals(ConversationState.Outcome.Repeat, session.state.value.feedback?.outcome)
        session.invalidatePending(keepSpeech = true)
        send(SpeechEvent.Final("The next one.", "second", 2, recovered = true))
        runCurrent()
        send(SpeechEvent.Partial("", "third", turnSeq = 3, expired = true))
        advanceTimeBy(2_100)
        send(SpeechEvent.Final("Late.", "third", 3, recovered = true))
        runCurrent()
        session.stop()
        val recorded = events()
        assertEquals(2, recorded.count { it == "decision.ack" })
        assertFalse("speech.final" in recorded)
    }

    @Test fun threeAcknowledgedTurnsWithoutFinalsReplaceTheSocketOnceWithoutAudioReplay() = runTest {
        val sockets = mutableListOf<RealtimeSpeechTest.Session>()
        val session = begin(speech = { callback ->
            RealtimeSpeechTest.Session().apply {
                sockets += this
                onReceive = callback
                ready()
            }.client
        })
        val first = sockets.single()
        repeat(3) { index ->
            first.sound.phrase()
            first.receive("""{"type":"input_audio_buffer.committed","item_id":"turn$index"}""")
            repeat(3) {
                first.time += 1_000
                first.sound.capture(ByteArray(FRAME_BYTES))
                first.client.checkTimeout()
            }
            runCurrent()
            assertEquals(index == 2, first.cancelled)
        }
        assertTrue(first.sound.closed)
        assertFalse(session.state.value.connected)
        first.client.checkTimeout()
        first.listener.onClosed(first, 1000, "late")
        advanceTimeBy(5_000)
        assertEquals(2, sockets.size)
        assertEquals(1, stages.count { it == "speech.error.TranscriptTimeout" })
        assertEquals(1, stages.count { it == "speech.reconnect" })
        assertTrue(session.state.value.connected)
        assertRepeatPrompt(session)
        assertNull(session.state.value.feedback)
        assertTrue(sockets.last().sent.none { it.requiredText("type").startsWith("input_audio_buffer.") })
        session.stop()
        val recorded = recordedEvents()
        assertEquals(1, recorded.count { it.requiredText("event") == "speech.socket.restart" })
        assertEquals(listOf(1L, 2L, 3L), recorded.filter {
            it.requiredText("event") == "decision.ack" && it.requiredText("outcome") == "Repeat"
        }.map { it.getValue("turn").jsonPrimitive.long })
    }

    @Test fun deliveredFinalsBreakTheStreakEvenWhenAnEmptyFinalArrivesOutOfOrder() {
        val turns = RealtimeTranscripts()
        var now = 0L
        fun receive(json: String) = turns.receive(Json.parseToJsonElement(json).jsonObject, false, now)
        fun commit(id: String) {
            turns.committedLocally(now)
            receive("""{"type":"input_audio_buffer.committed","item_id":"$id"}""")
        }
        fun complete(id: String, text: String) {
            receive("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"$id","content_index":0,"transcript":"$text"}""")
        }
        fun expire() {
            now += 3_000
            turns.expire(now)
            assertFalse(turns.finalsStalled)
        }
        commit("a")
        commit("b")
        expire()
        commit("c")
        complete("c", "received")
        commit("d")
        expire()
        commit("e")
        commit("f")
        complete("f", "")
        expire()
        commit("g")
        commit("h")
        expire()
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
