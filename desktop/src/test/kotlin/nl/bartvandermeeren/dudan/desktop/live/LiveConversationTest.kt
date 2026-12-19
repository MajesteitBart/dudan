package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.MediaType.Companion.toMediaType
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
            execute = { goal, _ -> actions.add(goal) }, answer = { _, _ -> "" },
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

    @Test fun wholeGoalReachesPlannerAndAsidesDoNotBlockSteering() = runBlocking {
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
            execute = { goal, _ -> working = true; goals.add(goal) }, answer = { _, _ -> "" },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"))
            withTimeout(2000) { while (!conversation.state.value.connected) yield() }
            conversation.share()
            val text = "Dudan, open Mail and find the proposal"
            conversation.speech(text, false, "item1", "Dudan, open Mail")
            yield()
            assertTrue(goals.isEmpty())
            conversation.speech(text, true, "item1")
            yield()
            assertEquals(listOf(text), goals)
            conversation.speech("No, that's fine", false, "item2", "No, that's fine")
            yield()
            conversation.speech("No, that's fine", true, "item2")
            yield()
            assertTrue(working)
            assertTrue(releases.isEmpty())
            conversation.speech("Nee, het andere voorstel", false, "item3")
            yield()
            assertTrue(working)
            conversation.speech("Nee, het andere voorstel", true, "item3")
            yield()
            assertTrue(working)
            assertEquals(2, goals.size)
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
        assertEquals(ApprovalResult.Invalidated, first.await())
        assertFalse(second.isCompleted)
        approvals.respond(approvals.pending.value!!.id, true)
        assertEquals(ApprovalResult.Allowed, second.await())
        assertFalse(frame.sameApprovalTarget(frame.copy(jpegB64 = "b")))
        assertFalse(frame.sameApprovalTarget(frame.copy(activeWindow = "Other")))
        assertTrue(LiveCommand.Press("ctrl+enter").requiresLiveApproval(false))
        assertTrue(LiveCommand.Click(3, 5, label = "Send").requiresLiveApproval(false))
        assertFalse(LiveCommand.Press("enter").requiresLiveApproval(false, activeWindow = "Google Chrome"))
        assertFalse(LiveCommand.Drag(0, 0, 50, 50).requiresLiveApproval(false, activeWindow = "Excalidraw"))
    }

    @Test fun multiClauseGoalWaitsForFinalDecisionWithoutOpeningASite() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper(
            capabilities = setOf("authorize_turn", "launch_app"),
        ).apply { start() }
        val localExecuted = mutableListOf<Pair<LocalActionResult, String>>()
        val desktopGoals = mutableListOf<String>()
        val decisionCalls = mutableListOf<String>()
        val releases = mutableListOf<String>()
        var working = false
        val memory = LiveMemory()
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = memory,
            factory = { _, callback ->
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    decisionCalls.add("${if (input.conversation?.partial == true) "P" else "F"}:${input.utterance}")
                    val intent = when {
                        input.utterance.startsWith("No, that's") -> ConversationIntent.Ignore
                        input.utterance.startsWith("Nee, het andere") -> ConversationIntent.Correct
                        else -> ConversationIntent.Start
                    }
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
                }
            },
            approvals = LiveApprovals(),
            acting = { working },
            release = { working = false; releases.add("release") },
            execute = { goal, _ -> working = true; desktopGoals.add(goal) },
            answer = { _, _ -> "" },
            executeLocal = { action, clause ->
                localExecuted.add(action to clause)
                LocalActionOutcome.Ready
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }

            // A destination can change before the final transcript.
            val full = "Open GitHub and show me the issues we missed last week"
            conversation.speech(
                raw = "Open GitHub and show me",
                final = false,
                id = "t1",
                clause = "Open GitHub",
                revision = 1,
                stable = "Open GitHub and show",
                earlyActionableClause = "Open GitHub",
                isLikelySensitive = false,
            )
            yield()
            assertTrue(localExecuted.isEmpty())

            conversation.speech(raw = full, final = true, id = "t1")
            yield()
            assertTrue(localExecuted.isEmpty())
            assertEquals(listOf(full), desktopGoals)
            assertTrue(working)

            // 2. A stable aside is classified while work continues. Raw speech alone does nothing.
            decisionCalls.clear()
            conversation.speech("No, that's fine", final = false, id = "t2", clause = "No, that's fine", revision = 1)
            yield()
            assertTrue("Aside must not stop work", working)
            assertTrue("Aside partial must not trigger release", releases.isEmpty())
            assertEquals(listOf("P:No, that's fine"), decisionCalls)
            decisionCalls.clear()

            conversation.speech("Nee, het andere venster", final = false, id = "t3", revision = 1)
            yield()
            assertTrue(working)
            assertTrue(releases.isEmpty())
            assertTrue(decisionCalls.isEmpty())
            conversation.speech("Nee, het andere venster", final = true, id = "t3")
            yield()
            assertEquals(listOf("F:Nee, het andere venster"), decisionCalls)
            assertTrue(desktopGoals.last().contains("Nee, het andere venster"))
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun temporaryRulesClarkPauseNotificationsAndStopSharingMemoryPreservation() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val source = FakeLiveHelper().snapshot().copy(foregroundHwnd = 1)
        val helper = FakeLiveHelper(frame = source).apply { start() }
        val localExecuted = mutableListOf<String>()
        val desktopCalls = mutableListOf<Pair<String, ActionRisk>>()
        val pausedIds = mutableListOf<String>()
        val submittedRequests = mutableListOf<LiveAssignmentRequest>()
        val notifFlow = kotlinx.coroutines.flow.MutableStateFlow<List<LiveClarkNotification>>(emptyList())
        val fakeHandoff = object : LiveHandoff {
            private val jobs = listOf(
                LiveAssignment("fix_1", "Fix the bug in this comment"),
                LiveAssignment("deploy_2", "Investigate failed deployment 42"),
            )
            override fun assignments(): List<LiveAssignment> = jobs
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                submittedRequests.add(request)
                return LiveReceipt(LiveStatus.Accepted, "job_new")
            }
            override fun pause(assignmentId: String): LiveReceipt {
                pausedIds.add(assignmentId)
                return LiveReceipt(LiveStatus.Accepted, assignmentId)
            }
            override val notifications = notifFlow
            override fun dismissNotification(id: String) {
                notifFlow.value = notifFlow.value.filterNot { it.id == id }
            }
        }
        val memory = LiveMemory()
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = memory,
            factory = { _, callback ->
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            ruleEngine = fakeRuleEngine(ruleExamples),
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance in ruleExamples) return fakeRuleDecision
                    val text = input.utterance
                    return when {
                        text.startsWith("Clark, leave the fix") -> DecisionOutput(
                            true, LiveRoute.ScreenAction, ActionRisk.Safe,
                            intent = ConversationIntent.PauseAssignment, pauseAssignment = true, assignmentId = "fix_1",
                        )
                        text.startsWith("Clark, check") -> DecisionOutput(
                            true, LiveRoute.ScreenAction, ActionRisk.Safe,
                            intent = ConversationIntent.Assign, attachScreenForAgent = true,
                        )
                        text.startsWith("What changed") -> DecisionOutput(
                            true, LiveRoute.ScreenAction, ActionRisk.Safe,
                            intent = ConversationIntent.Question,
                        )
                        else -> DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
                    }
                }
            },
            approvals = LiveApprovals(),
            acting = { false },
            release = {},
            execute = { goal, decision -> desktopCalls.add(goal to decision.risk) },
            answer = { _, _ -> "" },
            handoff = fakeHandoff,
            executeLocal = { _, clause ->
                localExecuted.add(clause)
                LocalActionOutcome.Ready
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            withTimeout(2000) { while (conversation.visuals.state.value.framesObserved == 0L) delay(5) }

            // 1. Register safe temporary rule + sensitive rule (which MUST keep requiresApproval = true).
            conversation.speech("Whenever I say next, scroll down", final = true, id = "r1")
            yield()
            conversation.speech("Whenever I say ship it, send email", final = true, id = "r2")
            yield()
            assertEquals(2, conversation.state.value.activeRules.size)
            assertTrue(conversation.state.value.activeRules.last().requiresApproval)

            // Shortcuts go through the same desktop pipeline, even for simple navigation.
            conversation.speech("next", final = true, id = "r3")
            yield()
            assertTrue(localExecuted.isEmpty())
            assertEquals("scroll down" to ActionRisk.Safe, desktopCalls.single())

            // Trigger sensitive rule -> routes with ActionRisk.Irreversible (never bypasses approval!).
            conversation.speech("ship it", final = true, id = "r4")
            yield()
            assertEquals(ActionRisk.Irreversible, desktopCalls.last().second)

            // Remove rule cleanly.
            val firstRuleId = conversation.state.value.activeRules.first().id
            conversation.removeRule(firstRuleId)
            assertEquals(1, conversation.state.value.activeRules.size)

            // 2. Clark pause targets ONLY fix_1, leaving deploy_2 untouched!
            conversation.speech("Clark, leave the fix for now, but keep looking into the deployment", final = true, id = "c1")
            yield()
            assertEquals(listOf("fix_1"), pausedIds)

            // 3. Attach only the focused window at reference time.
            conversation.speech("Clark, check the error on this page", final = true, id = "c2")
            yield()
            val req = submittedRequests.single()
            val ctx = requireNotNull(req.context) { "Expected permitted context attached" }
            assertTrue(ctx.contains("Zen Browser"))
            assertTrue(ctx.length <= 400)
            assertFalse(ctx.contains("data:image"))

            // 4. Clark notifications flow into ConversationState and dismiss cleanly.
            notifFlow.value = listOf(
                LiveClarkNotification("n1", "deploy_2", "deploy_2", "Deployment 42", LiveClarkNotificationKind.Reply, "Found root cause", 100L),
            )
            yield()
            assertEquals(1, conversation.state.value.clarkNotifications.size)
            conversation.dismissClarkNotification("n1")
            yield()
            assertTrue(conversation.state.value.clarkNotifications.isEmpty())

            // 5. "What changed since I last looked?" answers honestly via visuals.describeWhatChanged!
            conversation.speech("What changed since I last looked?", final = true, id = "q1")
            yield()
            assertTrue(conversation.state.value.reply.isNotBlank())

            // 6. stopSharing calls ringClear() & clears screen recall while preserving conversation turns!
            val turnsBefore = memory.recent()
            assertTrue(turnsBefore.isNotEmpty())
            conversation.stopSharing()
            yield()
            assertFalse(conversation.state.value.sharing)
            assertTrue("stopSharing must clear native helper ring", helper.ringClearCount.get() >= 1)
            // Stopping mid-task adds a stop line. Every earlier turn must survive unchanged.
            assertEquals("Conversation turns must survive stopSharing()", turnsBefore, memory.recent().take(turnsBefore.size))
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun earlyLocalActionRecoversAfterFailure() = runBlocking {
        val scope2 = CoroutineScope(coroutineContext + SupervisorJob())
        val helper2 = FakeLiveHelper().apply { start() }
        val desktopGoals = mutableListOf<String>()
        var attempts = 0
        val conversation = LiveConversation(
            scope = scope2,
            helper = helper2,
            memory = LiveMemory(),
            factory = { _, cb ->
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput =
                    DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
            },
            approvals = LiveApprovals(),
            acting = { false },
            release = {},
            execute = { goal, _ -> desktopGoals.add(goal) },
            answer = { _, _ -> "" },
            executeLocal = { _, _ ->
                attempts++
                throw IllegalStateException("transient early failure")
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            conversation.speech(
                raw = "Scroll down",
                final = false,
                id = "recover1",
                clause = "Scroll down",
                revision = 1,
                stable = "Scroll down",
                earlyActionableClause = "Scroll down",
            )
            yield()
            conversation.speech("Scroll down.", false, "recover1", revision = 2, earlyActionableClause = "Scroll down")
            yield()
            assertEquals(1, attempts)
            conversation.speech(raw = "Scroll down and check PRs", final = true, id = "recover1")
            yield()
            assertEquals(listOf("Scroll down and check PRs"), desktopGoals)
        } finally {
            conversation.stop()
            scope2.cancel()
        }
    }

    @Test fun splitUtteranceRuleStitchingAndCompleteSpokenAddresses() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        val leadModel = CompletableDeferred<Unit>()
        var clockMs = 1_000L
        val localExecuted = mutableListOf<Pair<LocalActionResult, String>>()
        val desktopGoals = mutableListOf<String>()
        val decisionCalls = mutableListOf<String>()
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = LiveMemory(),
            factory = { _, cb ->
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            ruleEngine = LiveRuleEngine { text, _, _, _ ->
                leadModel.await()
                ruleExamples.getValue(text)
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance in ruleExamples) return fakeRuleDecision
                    decisionCalls.add(input.utterance)
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
                }
            },
            approvals = LiveApprovals(),
            acting = { false },
            release = {},
            execute = { goal, _ -> desktopGoals.add(goal) },
            answer = { _, _ -> "" },
            executeLocal = { action, clause ->
                localExecuted.add(action to clause)
                LocalActionOutcome.Ready
            },
            nowMs = { clockMs },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }

            // 1. Split-utterance rule stitching: Final #1 "Whenever I say next," + Final #2 "Switch to the next tab."
            conversation.speech("Whenever I say next,", final = true, id = "split1")
            yield()
            assertTrue("Only the rule model should handle the incomplete lead", decisionCalls.isEmpty())
            assertTrue("No rule yet before action clause arrives", conversation.state.value.activeRules.isEmpty())

            // Partial of action clause must NOT prematurely execute while lead is pending!
            clockMs += 400L
            conversation.speech(
                raw = "Switch to the next tab",
                final = false,
                id = "split2",
                clause = "Switch to the next tab",
                revision = 1,
                stable = "Switch to the next tab",
                earlyActionableClause = "Switch to the next tab",
            )
            yield()
            assertTrue("Must not early-execute action clause while rule lead is pending", localExecuted.isEmpty())

            clockMs += 500L
            conversation.speech("Switch to the next tab.", final = true, id = "split2")
            yield()
            assertTrue(desktopGoals.isEmpty() && localExecuted.isEmpty())
            leadModel.complete(Unit)
            withTimeout(2000) { while (conversation.state.value.thinking != 0) yield() }
            assertEquals(1, conversation.state.value.activeRules.size)
            val stitched = conversation.state.value.activeRules.single()
            assertEquals("next", stitched.normalizedTrigger)
            assertEquals("Switch to the next tab", stitched.action)
            assertTrue("Stitched action must not become an independent task", decisionCalls.isEmpty())

            // Also stitch Dutch rule split with trailing period on lead!
            clockMs += 1_000L
            conversation.speech("Wanneer ik archief zeg.", final = true, id = "split3")
            yield()
            clockMs += 800L
            conversation.speech("Druk op e.", final = true, id = "split4")
            yield()
            assertEquals(2, conversation.state.value.activeRules.size)
            assertEquals("archief", conversation.state.value.activeRules.last().normalizedTrigger)
            assertTrue(decisionCalls.isEmpty())

            // Pending lead expires after 4500ms onset silence so unrelated later command runs normally.
            clockMs += 1_000L
            conversation.speech("Whenever I say stale,", final = true, id = "split5")
            yield()
            clockMs += 5_000L
            conversation.speech("Open something else", final = true, id = "split6")
            yield()
            assertEquals(2, conversation.state.value.activeRules.size)
            assertEquals(listOf("Open something else"), desktopGoals)

            for (request in listOf(
                "Ga naar Marktplaats punt nl.", "Open GitHub dot com.",
                "Ga naar Marktplaats punt nl en kijk in mijn favorieten",
            )) {
                val prefix = request.substringBefore(" punt").substringBefore(" dot")
                conversation.speech(prefix, false, request, earlyActionableClause = prefix)
                yield()
                assertTrue(localExecuted.isEmpty())
                conversation.speech(request, true, request)
                yield()
                assertEquals(request, decisionCalls.last())
                assertEquals(request, desktopGoals.last())
            }
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun vocativeClarkLeadStitchesAcrossPauseAndGuardsEarlyDesktopProbes() = runBlocking {
        // 1. Bare vocative openers return EndpointHint.Hesitation so VAD waits 720ms across the pause.
        for (lead in listOf("Hey Clark,", "Hey Clark.", "Hey Clark", "Clark.", "Clark,", "Actually Clark,", "Hey Dudan", "Hey Dudan.")) {
            val analysis = BilingualClauseAnalyzer.analyze(lead, isSettling = true)
            assertEquals("Expected Hesitation for bare vocative '$lead'", EndpointHint.Hesitation, analysis.endpointHint)
            assertNull("Bare vocative '$lead' must not expose earlyActionableClause", analysis.earlyActionableClause)
        }

        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        var clockMs = 1_000L
        val decisionCalls = mutableListOf<String>()
        val submittedRequests = mutableListOf<LiveAssignmentRequest>()
        val desktopGoals = mutableListOf<String>()
        val localExecuted = mutableListOf<Pair<LocalActionResult, String>>()
        val notifFlow = kotlinx.coroutines.flow.MutableStateFlow<List<LiveClarkNotification>>(emptyList())
        val fakeHandoff = object : LiveHandoff {
            override fun assignments(): List<LiveAssignment> = emptyList()
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                submittedRequests.add(request)
                return LiveReceipt(LiveStatus.Accepted, "job_stitched")
            }
            override val notifications = notifFlow
        }
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = LiveMemory(),
            factory = { _, cb ->
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    decisionCalls.add(input.utterance)
                    val split = splitAssignment(input.utterance)
                    return if (addressed.containsMatchIn(input.utterance) && split != null) {
                        DecisionOutput(
                            forMe = true,
                            route = LiveRoute.ScreenAction,
                            risk = ActionRisk.Safe,
                            intent = ConversationIntent.Both,
                            clarkPart = split.first,
                            desktopPart = split.second,
                        )
                    } else if (addressed.containsMatchIn(input.utterance)) {
                        DecisionOutput(
                            forMe = true,
                            route = LiveRoute.ScreenAction,
                            risk = ActionRisk.Safe,
                            intent = ConversationIntent.Assign,
                            clarkPart = input.utterance,
                        )
                    } else {
                        DecisionOutput(
                            forMe = true,
                            route = LiveRoute.ScreenAction,
                            risk = ActionRisk.Safe,
                            intent = ConversationIntent.Start,
                        )
                    }
                }
            },
            approvals = LiveApprovals(),
            acting = { false },
            release = {},
            execute = { goal, _ -> desktopGoals.add(goal) },
            answer = { _, _ -> "" },
            handoff = fakeHandoff,
            executeLocal = { action, clause ->
                localExecuted.add(action to clause)
                LocalActionOutcome.Ready
            },
            nowMs = { clockMs },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }

            // Bare "Hey Clark," is held without hitting decide().
            conversation.speech("Hey Clark,", final = true, id = "vc1")
            yield()
            assertTrue("Bare 'Hey Clark,' must NOT hit decide()", decisionCalls.isEmpty())

            // Partial of follow-up clause must NOT fire early local desktop actions while Clark lead is active!
            clockMs += 400L
            conversation.speech(
                raw = "Open Notepad and check that",
                final = false,
                id = "vc2",
                clause = "Open Notepad",
                revision = 1,
                stable = "Open Notepad and",
                earlyActionableClause = "Open Notepad",
            )
            yield()
            assertTrue("Must not misfire early desktop action while pendingClarkLead is active", localExecuted.isEmpty())

            // Final follow-up within 3500ms stitches "Hey Clark, " -> routes to Clark + opens Notepad!
            clockMs += 600L
            conversation.speech("investigate that deployment. Meanwhile open Notepad.", final = true, id = "vc2")
            yield()
            assertEquals(1, decisionCalls.size)
            assertEquals(
                "Hey Clark, investigate that deployment. Meanwhile open Notepad.",
                decisionCalls.single(),
            )
            assertEquals(1, submittedRequests.size)
            assertEquals("Hey Clark, investigate that deployment", submittedRequests.single().brief)
            assertEquals(listOf("open Notepad."), desktopGoals)

            // Expired Clark lead (> 4500ms onset silence) does NOT prepend to a later unrelated command.
            clockMs += 1_000L
            conversation.speech("Hey Clark.", final = true, id = "vc3")
            yield()
            clockMs += 5_000L
            conversation.speech("Open Kladblok", final = true, id = "vc4")
            yield()
            assertEquals("Open Kladblok", desktopGoals.last())
            assertEquals(2, decisionCalls.size)
            assertEquals(1, submittedRequests.size)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun nextTabRuleUsesDesktopPipelineAndOnlyClearCommandsInterrupt() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val target = HelperWindow(7, "Notepad", "notepad.exe")
        val helper = FakeLiveHelper(allWindows = listOf(target)).apply { start() }
        val redirect = "switch to Notepad."
        val focused = mutableListOf<Pair<Long, String>>()
        val localExecuted = mutableListOf<Pair<LocalActionResult, String>>()
        val desktopGoals = mutableListOf<String>()
        val releases = mutableListOf<String>()
        var working = false
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = LiveMemory(),
            factory = { _, cb ->
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            ruleEngine = fakeRuleEngine(ruleExamples),
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance in ruleExamples) return fakeRuleDecision
                    if (input.utterance == redirect) {
                        return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Replace)
                    }
                    check(input.conversation?.partial == false)
                    val intent = when (input.utterance) {
                        "You can leave it there" -> ConversationIntent.Cancel
                        "I would prefer a sketch in Paint instead" -> ConversationIntent.Replace
                        else -> ConversationIntent.Ignore
                    }
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
                }
            },
            approvals = LiveApprovals(),
            acting = { working },
            release = { working = false; releases.add("release") },
            focus = { window, query -> focused += window.hwnd to query },
            execute = { goal, _ -> working = true; desktopGoals.add(goal) },
            answer = { _, _ -> "" },
            executeLocal = { action, clause ->
                localExecuted.add(action to clause)
                LocalActionOutcome.Ready
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }

            conversation.speech("Whenever I say next, switch to the next tab", final = true, id = "tab1")
            yield()
            conversation.speech("next", final = true, id = "tab2")
            yield()
            assertTrue(localExecuted.isEmpty())
            assertEquals("switch to the next tab", desktopGoals.single())
            desktopGoals.clear()

            // Reserve only the matching clause. An unrelated redirection can still start before final.
            assertTrue(conversation.ruleEngine.matchesStableTrigger("Dudan, next!"))
            assertFalse(conversation.ruleEngine.matchesStableTrigger(redirect))
            conversation.speech("next", false, "reserved", stable = "next", clause = "next",
                earlyActionableClause = "next")
            yield()
            assertTrue(desktopGoals.isEmpty())
            assertTrue(releases.isEmpty())
            assertTrue(focused.isEmpty())
            conversation.speech(redirect, false, "early", stable = redirect, clause = redirect,
                earlyActionableClause = redirect)
            yield()
            assertEquals(listOf(target.hwnd to target.title), focused)
            assertEquals(1, releases.size)
            assertTrue(desktopGoals.isEmpty())
            assertTrue(localExecuted.isEmpty())
            conversation.speech(redirect, true, "early")
            yield()
            assertEquals(listOf(target.hwnd to target.title), focused)
            assertTrue(desktopGoals.isEmpty())
            assertEquals(1, releases.size)
            releases.clear()

            working = true
            conversation.speech("Actually", final = false, id = "aside", revision = 1, stable = "")
            conversation.speech("Actually, that's fine", final = true, id = "aside")
            conversation.speech("Stop", final = false, id = "street")
            conversation.speech("Stop by the store on your way home", final = true, id = "street")
            conversation.speech("Wacht", final = false, id = "talk")
            conversation.speech("", final = false, id = "talk")
            yield()
            assertTrue(working)
            assertTrue(releases.isEmpty())
            assertTrue(desktopGoals.isEmpty())

            conversation.speech("You can leave it there", final = true, id = "stop")
            yield()
            assertFalse(working)
            assertEquals(1, releases.size)

            working = true
            conversation.speech("I would prefer a sketch in Paint instead", final = true, id = "redir1")
            yield()
            assertEquals(listOf("I would prefer a sketch in Paint instead"), desktopGoals)
            assertTrue(working)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun pendingClarkLeadAndRuleLeadStitchLongUtterancesAfterShortOnsetGap() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        var clockMs = 1_000L
        val decisionCalls = mutableListOf<String>()
        val submittedRequests = mutableListOf<LiveAssignmentRequest>()
        val desktopGoals = mutableListOf<String>()
        val localExecuted = mutableListOf<Pair<LocalActionResult, String>>()
        val notifFlow = kotlinx.coroutines.flow.MutableStateFlow<List<LiveClarkNotification>>(emptyList())
        val fakeHandoff = object : LiveHandoff {
            override fun assignments(): List<LiveAssignment> = emptyList()
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                submittedRequests.add(request)
                return LiveReceipt(LiveStatus.Accepted, "job_${submittedRequests.size}")
            }
            override val notifications = notifFlow
        }
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = LiveMemory(),
            factory = { _, cb ->
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            ruleEngine = fakeRuleEngine(ruleExamples),
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance in ruleExamples) return fakeRuleDecision
                    decisionCalls.add(input.utterance)
                    val split = splitAssignment(input.utterance)
                    return when {
                        addressed.containsMatchIn(input.utterance) && split != null -> DecisionOutput(
                            forMe = true,
                            route = LiveRoute.ScreenAction,
                            risk = ActionRisk.Safe,
                            intent = ConversationIntent.Both,
                            clarkPart = split.first,
                            desktopPart = split.second,
                        )
                        addressed.containsMatchIn(input.utterance) -> DecisionOutput(
                            forMe = true,
                            route = LiveRoute.ScreenAction,
                            risk = ActionRisk.Safe,
                            intent = ConversationIntent.Assign,
                            clarkPart = input.utterance,
                        )
                        else -> DecisionOutput(
                            forMe = true,
                            route = LiveRoute.ScreenAction,
                            risk = ActionRisk.Safe,
                            intent = ConversationIntent.Start,
                        )
                    }
                }
            },
            approvals = LiveApprovals(),
            acting = { false },
            release = {},
            execute = { goal, _ -> desktopGoals.add(goal) },
            answer = { _, _ -> "" },
            handoff = fakeHandoff,
            executeLocal = { action, clause ->
                localExecuted.add(action to clause)
                LocalActionOutcome.Ready
            },
            nowMs = { clockMs },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }

            // 1. bench05 Step 1 regression: "Hey Clark," followed 1s later by a 7s spoken body MUST stitch!
            conversation.speech("Hey Clark,", final = true, id = "long1")
            yield()
            assertTrue(decisionCalls.isEmpty())

            // Body starts speaking 1s later -> turn.startedAtMs = leadAtMs + 1000.
            clockMs += 1_000L
            conversation.speech(
                raw = "reply in one short sentence confirming you received this deployment check",
                final = false,
                id = "long2",
                revision = 1,
                stable = "reply in one short sentence confirming",
            )
            yield()

            // At +5s (past old 3.5s TTL!), an early actionable clause inside the ongoing turn MUST still be guarded!
            clockMs += 4_000L
            conversation.speech(
                raw = "Open Kladblok",
                final = false,
                id = "long2",
                clause = "Open Kladblok",
                revision = 2,
                stable = "Open Kladblok",
                earlyActionableClause = "Open Kladblok",
            )
            yield()
            assertTrue("Active Clark turn must still guard early desktop execution at +5s", localExecuted.isEmpty())

            // Final arrives 7s after onset (8s total after "Hey Clark,") -> MUST stitch cleanly!
            clockMs += 3_000L
            conversation.speech(
                raw = "reply in one short sentence confirming you received this deployment check. Meanwhile open Kladblok.",
                final = true,
                id = "long2",
            )
            yield()
            assertEquals(1, decisionCalls.size)
            assertEquals(
                "Hey Clark, reply in one short sentence confirming you received this deployment check. Meanwhile open Kladblok.",
                decisionCalls.single(),
            )
            assertEquals(1, submittedRequests.size)
            assertEquals(
                "Hey Clark, reply in one short sentence confirming you received this deployment check",
                submittedRequests.single().brief,
            )
            assertEquals(listOf("open Kladblok."), desktopGoals)

            // 2. Very long 17s body (18s total <= 20s) started 1s after "Hey Clark," also stitches!
            clockMs += 1_000L
            conversation.speech("Hey Clark,", final = true, id = "long3")
            yield()
            clockMs += 1_000L
            conversation.speech("check the full rollout logs", final = false, id = "long4", revision = 1)
            yield()
            clockMs += 17_000L
            conversation.speech("check the full rollout logs and summarize any errors.", final = true, id = "long4")
            yield()
            assertEquals(2, submittedRequests.size)
            assertTrue(submittedRequests.last().brief.startsWith("Hey Clark, check the full rollout logs"))

            // 3. Unrelated utterance starting after >4.5s of silence does NOT stitch!
            clockMs += 1_000L
            conversation.speech("Hey Clark,", final = true, id = "idle1")
            yield()
            clockMs += 4_600L
            conversation.speech("Open Kladblok", final = false, id = "idle2", revision = 1)
            yield()
            clockMs += 400L
            conversation.speech("Open Kladblok", final = true, id = "idle2")
            yield()
            assertEquals("Open Kladblok", desktopGoals.last())
            assertEquals(3, decisionCalls.size)
            assertEquals(2, submittedRequests.size)

            // 4. Long rule body started 1s after rule lead and finishing 6s later (7s total <= 15s) stitches cleanly!
            clockMs += 1_000L
            val decisionsBeforeRule = decisionCalls.size
            conversation.speech("Whenever I say archive,", final = true, id = "rl1")
            yield()
            clockMs += 1_000L
            conversation.speech("press", final = false, id = "rl2", revision = 1)
            yield()
            clockMs += 6_000L
            conversation.speech("press e.", final = true, id = "rl2")
            yield()
            assertEquals(1, conversation.state.value.activeRules.size)
            assertEquals("archive", conversation.state.value.activeRules.single().normalizedTrigger)
            assertEquals("The rule body must not become a separate task", decisionsBeforeRule, decisionCalls.size)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun additiveFollowUpWhileActingSteersWithoutReplacingActiveGoal() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        var working = false
        val executedGoals = mutableListOf<String>()
        val memory = LiveMemory()
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = memory,
            factory = { _, callback ->
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    val intent = when {
                        input.utterance.startsWith("Laat maar") -> ConversationIntent.Replace
                        input.acting -> ConversationIntent.Correct
                        else -> ConversationIntent.Start
                    }
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
                }
            },
            approvals = LiveApprovals(),
            acting = { working },
            release = { working = false },
            execute = { goal, _ ->
                working = true
                executedGoals.add(goal)
            },
            answer = { _, _ -> "" },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            conversation.speech("Draw three boxes in a row and connect them with arrows", final = true, id = "t1")
            yield()
            assertEquals(1, executedGoals.size)
            assertTrue(working)

            // A refinement preserves the unfinished goal.
            conversation.speech("Make the middle one green", final = true, id = "t2")
            yield()
            assertEquals(2, executedGoals.size)
            assertTrue(
                "Expected active goal preserved in combined steering goal, got: ${executedGoals[1]}",
                executedGoals[1].contains("Draw three boxes in a row") &&
                    executedGoals[1].contains("Correction: Make the middle one green"),
            )

            // Wait for the rest of a hesitation, then preserve the goal on refinement.
            conversation.speech("Wacht", final = false, id = "t3", revision = 1)
            yield()
            assertTrue("An unfinished Wacht can still be an aside", working)
            conversation.speech("Wacht, voor Breda moet het 146 zijn", final = true, id = "t3")
            yield()
            assertEquals(3, executedGoals.size)
            assertTrue(
                "Expected 'Wacht, ...' refinement to preserve unfinished goal, got: ${executedGoals[2]}",
                executedGoals[2].contains("Draw three boxes in a row") &&
                    executedGoals[2].contains("Wacht, voor Breda moet het 146 zijn"),
            )

            conversation.speech("Laat maar, zet in een nieuw kladblokje 420", final = true, id = "t4")
            yield()
            assertEquals(4, executedGoals.size)
            assertEquals("Laat maar, zet in een nieuw kladblokje 420", executedGoals[3])
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun canvasMoveNotHijackedAsTilingAndApprovalCodeNeverBypassed() {
        val grammar = LocalCommandGrammar()
        assertNull("Move it left must reach visual planner, not tile window", grammar.matchAction("Move it left."))
        assertNull("Schuif hem naar links must reach visual planner", grammar.matchAction("Schuif hem naar links"))
        assertNull(grammar.matchAction("Tile it left"))
        assertNull(grammar.matchAction("Move this window left"))
        assertNull(grammar.matchAction("Zet de browser links"))

        val choices = conversationChoices(
            "Yes, go ahead",
            ConversationContext(memory = "", partial = false, pending = true, extendedIntents = true),
        )
        assertFalse("ApprovalAllow must never be offered without 4-digit voice code", "ApprovalAllow" in choices)
        assertTrue("ApprovalDeny remains available without code", "ApprovalDeny" in choices)
    }

    @Test fun typingOnlyReplansWhenTheHelperRejectedInputBeforeDelivery() {
        for (reason in listOf("foreground_changed", "planning frame required", "stale frame")) {
            val rejected = IllegalStateException(reason)
            assertSame(rejected, typingFailure(rejected))
        }
        assertTrue(typingFailure(IllegalStateException("typing_interrupted")) is TypingInterrupted)
        assertTrue(typingFailure(HelperCaptureBlockedException()) is TypingInterrupted)
        assertTrue(typingFailure(java.io.IOException("Typing timed out")) is TypingInterrupted)
        val cancelled = CancellationException("physical takeover")
        assertSame(cancelled, typingFailure(cancelled))
    }

    @Test fun replanAfterTargetChangeRearmsFreshGenerationUnderStrictNativeGuard() = runBlocking {
        val base = FakeLiveHelper(
            allWindows = listOf(HelperWindow(10L, "Excel", "EXCEL.EXE", focused = true)),
            capabilities = setOf("authorize_turn"),
        ).apply {
            strictGenerations = true
            start()
        }
        var clicksAttempted = 0
        val helper = object : LiveHelper by base {
            override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) {
                clicksAttempted++
                if (clicksAttempted == 1) {
                    // Simulate NativeHelperClient cancelling gen on foreground_changed (e.g. popup menu opened).
                    base.cancel(gen)
                    throw IllegalStateException("foreground_changed")
                }
                base.click(x, y, button, count, speed, gen)
            }
        }
        var plannerTurn = 0
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = okio.Buffer().apply { chain.request().body!!.writeTo(this) }.readUtf8()
            val dsl = if ("Check the previous input only" in request) {
                "progress \"Bar visible | Verify the chart\""
            } else when (++plannerTurn) {
                1 -> "click 120 80 \"Chart\"\nclick 140 120 \"Bar\"\n"
                2 -> "click 140 120 \"Bar\"\ndone \"Premature\"\n"
                3 -> "done \"Inserted chart\"\n"
                else -> "outcomes [[\"verified\",\"Result visible\"]]\n"
            }
            val sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":${kotlinx.serialization.json.JsonPrimitive(dsl)}}\n\n" +
                "data: {\"type\":\"response.completed\",\"response\":{\"service_tier\":\"priority\",\"usage\":{\"input_tokens\":100,\"output_tokens\":12}}}\n\n"
            okhttp3.Response.Builder()
                .request(chain.request())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(okhttp3.ResponseBody.create("text/event-stream".toMediaType(), sse))
                .build()
        }.build()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = LocalHeuristicDecisionBackend(),
            planner = StreamingPlanner(http, preferWebSocket = false),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { LivePrefs(enabled = true, openAiApiKey = "fake", confirmIrreversible = false) },
        )
        try {
            controller.runCommandPipeline("Add a bar chart", sttMs = 0L)
            assertEquals("Rejected click, replan and fresh verification", 4, plannerTurn)
            assertEquals("Inserted chart", controller.state.value.statusText)
            assertEquals("Expected second click to succeed under fresh generation", 2, clicksAttempted)
            assertNotEquals("Must not abort into Error phase after foreground_changed", LivePhase.Error, controller.state.value.phase)
        } finally {
            controller.stopService()
            scope.cancel()
        }
    }

    // Regression for the 18 December one-shot run. A takeover while the user was mid-sentence
    // cleared the audio, and the router then filed each new task under the stopped goal.
    @Test fun physicalTakeoverKeepsTheSentenceAndNewTasksStandAlone() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        var working = false
        var discards = 0
        val executedGoals = mutableListOf<String>()
        val memory = LiveMemory()
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = memory,
            factory = { _, callback ->
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun discardPending() { discards++ }
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                // The decision model in the run labelled every new idle task a correction.
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    val intent = if (executedGoals.isEmpty()) ConversationIntent.Start else ConversationIntent.Correct
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
                }
            },
            approvals = LiveApprovals(),
            acting = { working },
            release = { working = false },
            execute = { goal, _ ->
                working = true
                executedGoals.add(goal)
            },
            answer = { _, _ -> "" },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            conversation.speech("On English Wikipedia, open the Dom Tower article.", final = true, id = "t1")
            yield()
            assertEquals(1, executedGoals.size)

            conversation.speech("Open the tutorial", final = false, id = "t2", revision = 1)
            yield()
            val before = discards
            // What cancelActive("mouse") does when the user grabs the mouse.
            working = false
            conversation.invalidatePending(keepSpeech = true)
            assertEquals("The sentence being spoken must survive the takeover", before, discards)
            assertEquals("Open the tutorial", conversation.state.value.transcript.trim())

            conversation.speech("Open the tutorial, find the chapter on data structures", final = false, id = "t2", revision = 2)
            conversation.speech("Open the tutorial, find the chapter on data structures.", final = true, id = "t2")
            yield()
            assertEquals(2, executedGoals.size)
            assertEquals("Open the tutorial, find the chapter on data structures.", executedGoals[1])
            assertTrue(memory.context().contains("paused_goal"))
            assertTrue(memory.context().contains("Dom Tower"))

            // An explicit stop still drops pending speech.
            conversation.invalidatePending()
            assertEquals(before + 1, discards)
            assertEquals("", conversation.state.value.transcript)
        } finally {
            scope.cancel()
        }
    }

    @Test fun takeoverNeverRepeatsAnEarlyStepOrLetsEarlierSpeechActEarly() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        val desktopGoals = mutableListOf<String>()
        var attempts = 0
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = LiveMemory(),
            factory = { _, cb ->
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput =
                    DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
            },
            approvals = LiveApprovals(),
            acting = { false },
            release = {},
            execute = { goal, _ -> desktopGoals.add(goal) },
            answer = { _, _ -> "" },
            // Windows already has the input when the takeover cancels the step.
            executeLocal = { _, _ ->
                attempts++
                awaitCancellation()
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            conversation.speech("Scroll down", false, "early", clause = "Scroll down", revision = 1,
                stable = "Scroll down", earlyActionableClause = "Scroll down")
            yield()
            assertEquals(1, attempts)
            conversation.invalidatePending(keepSpeech = true)
            yield()
            conversation.speech("Scroll down and check PRs.", final = true, id = "early")
            yield()
            yield()
            assertEquals("A step cut off by takeover is never retried", 1, attempts)
            assertTrue(desktopGoals.isEmpty())
            assertTrue(conversation.state.value.reply.isNotBlank())

            // Speech that began before the takeover cannot act early when its first words arrive later.
            val startedBefore = System.nanoTime() / 1_000_000 - 500
            conversation.invalidatePending(keepSpeech = true)
            conversation.speech("Scroll down", false, "late", clause = "Scroll down", revision = 1,
                stable = "Scroll down", earlyActionableClause = "Scroll down",
                timing = SpeechTiming(speechStartMs = startedBefore))
            yield()
            assertEquals(1, attempts)
            conversation.speech("Scroll down and check PRs.", final = true, id = "late")
            yield()
            assertEquals(listOf("Scroll down and check PRs."), desktopGoals)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

}
