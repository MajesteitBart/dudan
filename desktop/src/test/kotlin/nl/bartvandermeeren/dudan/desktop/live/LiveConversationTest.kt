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
            assertTrue(working)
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

    @Test fun earlyMultiClauseExecutesOnceAndRedirectWaitsForFinalDecision() = runBlocking {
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
            focus = { _, _ -> },
            answer = { _, _ -> "" },
            executeLocal = { action, clause ->
                localExecuted.add(action to clause)
                LocalActionOutcome.Ready
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }

            // 1. Multi-clause partial starts "Open GitHub" immediately; Final strips prefix so ZERO double execution!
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
            assertEquals(1, localExecuted.size)
            assertTrue(localExecuted.single().first is LocalActionResult.OpenUrl)
            assertEquals("https://github.com", (localExecuted.single().first as LocalActionResult.OpenUrl).url)

            conversation.speech(raw = full, final = true, id = "t1")
            yield()
            assertEquals("Must NOT re-execute Open GitHub on final", 1, localExecuted.size)
            assertEquals(listOf("show me the issues we missed last week"), desktopGoals)
            assertTrue(working)

            // 2. Casual aside while acting MUST NOT pause OR hit Decisions on partial!
            decisionCalls.clear()
            conversation.speech("No, that's fine", final = false, id = "t2", clause = "No, that's fine", revision = 1)
            yield()
            assertTrue("Aside must not stop work", working)
            assertTrue("Aside partial must not trigger release", releases.isEmpty())
            assertTrue("Aside partial must skip Decisions completely", decisionCalls.isEmpty())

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
        val helper = FakeLiveHelper().apply { start() }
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
                            intent = ConversationIntent.PauseAssignment, pauseAssignment = true,
                        )
                        text.startsWith("Clark, check") -> DecisionOutput(
                            true, LiveRoute.ScreenAction, ActionRisk.Safe,
                            intent = ConversationIntent.Assign,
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
            focus = { _, _ -> },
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

            // 3. Clark assignment attaches concise permitted context (<=400 chars, zero base64).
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

    @Test fun executeEarlyLocalActionSucceedsRightAfterStartConversationAndRecoversIfLocalFails() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper(
            allWindows = listOf(
                HelperWindow(10, "GitHub - Google Chrome", "chrome.exe", focused = false, minimized = false),
                HelperWindow(20, "Zen Browser", "zen.exe", focused = false, minimized = false),
            ),
            capabilities = setOf("authorize_turn", "launch_app", "arrange_window"),
        ).apply { start() }
        lateinit var emit: (SpeechEvent) -> Unit
        val http = okhttp3.OkHttpClient()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fake")
        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = LocalHeuristicDecisionBackend(),
            planner = StreamingPlanner(http),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
            speechFactory = { _, cb ->
                emit = cb
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
        )
        try {
            // startConversation calls cancelActive("changed_plan"); first early-clause action MUST clear cancelledReason!
            controller.startConversation(allowApiPlanning = true, shareImmediately = true)
            withTimeout(2000) { while (!controller.conversation.state.value.sharing) delay(5) }

            emit(
                SpeechEvent.Partial(
                    text = "Ga naar Marktplaats.nl en kijk in mijn favorieten",
                    itemId = "early1",
                    stableClause = "Ga naar Marktplaats.nl",
                    stableText = "Ga naar Marktplaats.nl en kijk",
                    earlyActionableClause = "Ga naar Marktplaats.nl",
                    revision = 1,
                ),
            )
            withTimeout(2000) {
                while (!helper.actions.contains("launch:https://marktplaats.nl")) delay(5)
            }
            assertTrue(
                "First early-clause local action after startConversation must succeed",
                helper.actions.contains("launch:https://marktplaats.nl"),
            )

            // Verify "Open de browser" prioritizes Zen (hwnd 20) over Chrome (hwnd 10) instead of spawning a new browser!
            emit(
                SpeechEvent.Partial(
                    text = "Open de browser",
                    itemId = "early2",
                    stableClause = "Open de browser",
                    stableText = "Open de browser",
                    earlyActionableClause = "Open de browser",
                    revision = 1,
                ),
            )
            withTimeout(2000) {
                while (!helper.actions.contains("focus_hwnd:20")) delay(5)
            }
            assertTrue("Expected Zen browser (hwnd 20) focused", helper.actions.contains("focus_hwnd:20"))
            assertFalse("Must NOT spawn another browser when Zen is open", helper.actions.contains("launch:browser"))
        } finally {
            controller.stopService()
            scope.cancel()
        }

        // Also verify LiveConversation resets focusUncertain if executeLocal throws before completing so Final recovers!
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
            focus = { _, _ -> },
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
                raw = "Open GitHub and check PRs",
                final = false,
                id = "recover1",
                clause = "Open GitHub",
                revision = 1,
                stable = "Open GitHub and",
                earlyActionableClause = "Open GitHub",
            )
            yield()
            conversation.speech("Open GitHub and check PRs.", false, "recover1", revision = 2, earlyActionableClause = "Open GitHub")
            yield()
            assertEquals(1, attempts)
            conversation.speech(raw = "Open GitHub and check PRs", final = true, id = "recover1")
            yield()
            assertEquals(listOf("Open GitHub and check PRs"), desktopGoals)
        } finally {
            conversation.stop()
            scope2.cancel()
        }
    }

    @Test fun splitUtteranceRuleStitchingAndSpokenTldTailDedup() = runBlocking {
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
            focus = { _, _ -> },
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

            // 2. Spoken TLD tail dedup: early "Ga naar Marktplaats" + Final "Ga naar Marktplaats punt nl." -> zero duplicate!
            localExecuted.clear()
            desktopGoals.clear()
            decisionCalls.clear()
            conversation.speech(
                raw = "Ga naar Marktplaats",
                final = false,
                id = "tld1",
                clause = "Ga naar Marktplaats",
                revision = 1,
                stable = "Ga naar Marktplaats",
                earlyActionableClause = "Ga naar Marktplaats",
            )
            yield()
            assertEquals(1, localExecuted.size)
            assertEquals("https://marktplaats.nl", (localExecuted.single().first as LocalActionResult.OpenUrl).url)

            conversation.speech(raw = "Ga naar Marktplaats punt nl.", final = true, id = "tld1")
            yield()
            assertEquals("Must not duplicate URL launch on spoken TLD tail", 1, localExecuted.size)
            assertTrue("Spoken TLD tail 'punt nl' must NEVER trigger a second turn", desktopGoals.isEmpty())
            assertTrue("Spoken TLD tail 'punt nl' must NEVER call decide()", decisionCalls.isEmpty())

            // Same for "Open GitHub" + "Open GitHub dot com." and multi-clause "Ga naar Marktplaats punt nl en kijk in mijn favorieten"!
            conversation.speech(
                raw = "Open GitHub",
                final = false,
                id = "tld2",
                clause = "Open GitHub",
                revision = 1,
                stable = "Open GitHub",
                earlyActionableClause = "Open GitHub",
            )
            yield()
            conversation.speech(raw = "Open GitHub dot com.", final = true, id = "tld2")
            yield()
            assertEquals(2, localExecuted.size)
            assertTrue(desktopGoals.isEmpty())

            conversation.speech(
                raw = "Ga naar Marktplaats",
                final = false,
                id = "tld3",
                clause = "Ga naar Marktplaats",
                revision = 1,
                stable = "Ga naar Marktplaats",
                earlyActionableClause = "Ga naar Marktplaats",
            )
            yield()
            conversation.speech(raw = "Ga naar Marktplaats punt nl en kijk in mijn favorieten", final = true, id = "tld3")
            yield()
            assertEquals(3, localExecuted.size)
            assertEquals(listOf("kijk in mijn favorieten"), desktopGoals)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun targetedWindowTilingSpokenUrlsAndLaunchThenArrangeWorkEndToEnd() = runBlocking {
        // 1. Grammar parsing for spoken URLs, Zen browser, and targeted tiling (NL & EN).
        val grammar = LocalCommandGrammar()
        assertEquals(
            LocalActionResult.OpenUrl("https://marktplaats.nl", "marktplaats.nl"),
            grammar.matchAction("Naar Marktplaats punt nl"),
        )
        assertEquals(
            LocalActionResult.OpenUrl("https://github.com", "github.com"),
            grammar.matchAction("Naar github punt com"),
        )
        val browserApp = grammar.matchAction("Open de browser") as LocalActionResult.LaunchApp
        assertEquals("zen", browserApp.windowHints.first())
        val zenApp = grammar.matchAction("Open Zen") as LocalActionResult.LaunchApp
        assertEquals("browser", zenApp.appId)
        assertEquals(listOf("zen", "zen browser"), zenApp.windowHints)
        assertEquals(zenApp, grammar.matchAction("Open Zen browser"))

        assertEquals(listOf(LiveCommand.ArrangeWindow("left", "browser")), grammar.match("Zet de browser links"))
        assertEquals(listOf(LiveCommand.ArrangeWindow("right", "Kladblok")), grammar.match("Zet Kladblok rechts"))
        assertEquals(listOf(LiveCommand.ArrangeWindow("right", "Notepad")), grammar.match("Put Notepad on the right"))
        assertEquals(listOf(LiveCommand.ArrangeWindow("left", "")), grammar.match("Zet dit venster links"))
        assertEquals(listOf(LiveCommand.ArrangeWindow("right", "")), grammar.match("Put this window on the right"))
        assertNull(grammar.match("Zet Chrome links en Kladblok rechts"))

        // 2. End-to-end controller execution: existing browser prioritizes Zen, missing Notepad launches + polls + arranges!
        val dynamicWindows = java.util.concurrent.CopyOnWriteArrayList(
            listOf(
                HelperWindow(10, "Docs - Google Chrome", "chrome.exe", focused = false, minimized = false),
                HelperWindow(20, "Zen Browser", "zen.exe", focused = false, minimized = false),
            ),
        )
        val baseHelper = FakeLiveHelper(
            capabilities = setOf("authorize_turn", "launch_app", "arrange_window"),
        ).apply { start() }
        val helper = object : LiveHelper by baseHelper {
            override suspend fun listWindows(): List<HelperWindow> = dynamicWindows.toList()
            override suspend fun focusWindow(query: String, gen: Long?): HelperWindow {
                baseHelper.actions.add("focus:$query")
                val target = dynamicWindows.first {
                    it.title.contains(query, ignoreCase = true) || it.process.contains(query, ignoreCase = true)
                }
                for (i in dynamicWindows.indices) {
                    val w = dynamicWindows[i]
                    dynamicWindows[i] = w.copy(focused = w.hwnd == target.hwnd)
                }
                return dynamicWindows.first { it.hwnd == target.hwnd }
            }
            override suspend fun focusWindowByHwnd(hwnd: Long, gen: Long?): HelperWindow {
                baseHelper.actions.add("focus_hwnd:$hwnd")
                return dynamicWindows.first { it.hwnd == hwnd }
            }
            override suspend fun launchApp(target: String, gen: Long?): LaunchAppResult {
                val res = baseHelper.launchApp(target, gen)
                if (target.equals("notepad", ignoreCase = true) && dynamicWindows.none { it.hwnd == 55L }) {
                    dynamicWindows.add(HelperWindow(55, "Untitled - Notepad", "notepad.exe", focused = true))
                }
                return res
            }
        }

        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val http = okhttp3.OkHttpClient()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fake")
        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = LocalHeuristicDecisionBackend(),
            planner = StreamingPlanner(http),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
        )
        try {
            // "Zet de browser links" -> focuses Zen (hwnd 20) and arranges it left on primary monitor (0)!
            controller.runCommandPipeline("Zet de browser links", sttMs = 0)
            assertTrue("Expected Zen (20) focused", baseHelper.actions.contains("focus_hwnd:20"))
            assertTrue("Expected Zen (20) arranged left on monitor 0", baseHelper.actions.contains("arrange:left:20:0"))

            // "Zet Kladblok rechts" when Notepad isn't open yet -> launches notepad, polls until hwnd 55 appears, focuses & arranges right on same monitor (0)!
            controller.runCommandPipeline("Zet Kladblok rechts", sttMs = 0)
            assertTrue("Expected notepad launched", baseHelper.actions.contains("launch:notepad"))
            assertTrue("Expected Notepad (55) focused", baseHelper.actions.contains("focus_hwnd:55"))
            assertTrue("Expected Notepad (55) arranged right on monitor 0", baseHelper.actions.contains("arrange:right:55:0"))

            // "Put Notepad on the right" now that Notepad IS open -> focuses 55 & arranges right without launching again!
            val launchesBefore = baseHelper.actions.count { it == "launch:notepad" }
            controller.runCommandPipeline("Put Notepad on the right", sttMs = 0)
            assertEquals("Must not launch Notepad a second time", launchesBefore, baseHelper.actions.count { it == "launch:notepad" })
            assertEquals(2, baseHelper.actions.count { it == "arrange:right:55:0" })
        } finally {
            controller.stopService()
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
            focus = { _, _ -> },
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
            assertEquals(1, decisionCalls.size)
            assertEquals(1, submittedRequests.size)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun nextTabRuleUsesDesktopPipelineAndOnlyClearCommandsInterrupt() = runBlocking {
        // 1. Grammar matches next/previous tab phrases BEFORE FOCUS_PREFIX.
        val grammar = LocalCommandGrammar()
        for (phrase in listOf(
            "switch to the next tab", "switch to next tab", "go to the next tab", "go to next tab",
            "open the next tab", "open next tab", "wissel naar het volgende tabblad", "wissel naar volgend tabblad",
        )) {
            assertEquals("Expected ctrl+tab for '$phrase'", listOf(LiveCommand.Press("ctrl+tab")), grammar.match(phrase))
        }
        for (phrase in listOf(
            "switch to the previous tab", "switch to previous tab", "go to the previous tab", "go to previous tab",
            "open the previous tab", "open previous tab", "wissel naar het vorige tabblad", "wissel naar vorig tabblad",
        )) {
            assertEquals("Expected ctrl+shift+tab for '$phrase'", listOf(LiveCommand.Press("ctrl+shift+tab")), grammar.match(phrase))
        }

        // 2. Even a shortcut with a local grammar match goes through normal planning.
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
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
            execute = { goal, _ -> working = true; desktopGoals.add(goal) },
            focus = { _, _ -> },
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
            val redirect = "Actually, switch to Notepad."
            assertTrue(conversation.ruleEngine.matchesStableTrigger("Dudan, next!"))
            assertFalse(conversation.ruleEngine.matchesStableTrigger(redirect))
            conversation.speech(redirect, false, "early", stable = redirect, clause = redirect,
                earlyActionableClause = redirect)
            assertEquals("switch to Notepad.", desktopGoals.single())
            conversation.speech(redirect, true, "early")
            yield()
            assertEquals(1, desktopGoals.size)
            desktopGoals.clear()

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

    @Test fun setTilingTilesSameMonitorAndBackNavigationResolvesAliasesAndSkipsClosedWindows() = runBlocking {
        val grammar = LocalCommandGrammar()
        assertEquals(listOf(LiveCommand.ArrangeWindow("left", "browser")), grammar.match("Set the browser links"))
        assertEquals(listOf(LiveCommand.ArrangeWindow("right", "Kladblok")), grammar.match("Set Kladblok rechts"))
        assertEquals(listOf(LiveCommand.ArrangeWindow("right", "Notepad")), grammar.match("Set Notepad right"))
        assertEquals(listOf(LiveCommand.ArrangeWindow("left", "browser")), grammar.match("Set the browser left"))

        // Browser is on Monitor 0, Notepad starts on Monitor 1, plus a closed transient dialog (hwnd 99).
        val dynamicWindows = java.util.concurrent.CopyOnWriteArrayList(
            listOf(
                HelperWindow(20, "GitHub - Zen Browser", "zen.exe", x = 0, y = 0, width = 1280, height = 1400, monitorIndex = 0, focused = true),
                HelperWindow(55, "Untitled - Notepad", "Notepad.exe", x = 2560, y = 0, width = 1280, height = 1400, monitorIndex = 1, focused = false),
                HelperWindow(99, "Transient Dialog", "dialog.exe", x = 100, y = 100, width = 400, height = 300, monitorIndex = 0, focused = false),
            ),
        )
        val baseHelper = FakeLiveHelper(
            capabilities = setOf("authorize_turn", "launch_app", "arrange_window"),
        ).apply { start() }
        val helper = object : LiveHelper by baseHelper {
            override suspend fun listWindows(): List<HelperWindow> = dynamicWindows.toList()
            override suspend fun focusWindow(query: String, gen: Long?): HelperWindow {
                baseHelper.actions.add("focus:$query")
                val target = dynamicWindows.first {
                    it.title.contains(query, ignoreCase = true) || it.process.contains(query, ignoreCase = true)
                }
                for (i in dynamicWindows.indices) {
                    val w = dynamicWindows[i]
                    dynamicWindows[i] = w.copy(focused = w.hwnd == target.hwnd)
                }
                return dynamicWindows.first { it.hwnd == target.hwnd }
            }
            override suspend fun focusWindowByHwnd(hwnd: Long, gen: Long?): HelperWindow {
                baseHelper.actions.add("focus_hwnd:$hwnd")
                for (i in dynamicWindows.indices) {
                    val w = dynamicWindows[i]
                    dynamicWindows[i] = w.copy(focused = w.hwnd == hwnd)
                }
                return dynamicWindows.first { it.hwnd == hwnd }
            }
            override suspend fun arrangeWindow(layout: String, hwnd: Long?, monitorIndex: Int?, gen: Long?): ArrangeWindowResult {
                val res = baseHelper.arrangeWindow(layout, hwnd, monitorIndex, gen)
                val idx = dynamicWindows.indexOfFirst { it.hwnd == hwnd }
                val targetMon = monitorIndex ?: dynamicWindows.getOrNull(idx)?.monitorIndex ?: 0
                if (idx >= 0) {
                    val updated = dynamicWindows[idx].copy(monitorIndex = targetMon)
                    dynamicWindows[idx] = updated
                    return res.copy(monitorIndex = targetMon, title = updated.title, process = updated.process, hwnd = updated.hwnd)
                }
                return res.copy(monitorIndex = targetMon)
            }
        }

        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val http = okhttp3.OkHttpClient()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fake")
        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = LocalHeuristicDecisionBackend(),
            planner = StreamingPlanner(http),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
        )
        try {
            // 1. "Set the browser links" -> tiles Zen on Monitor 0 left.
            controller.runCommandPipeline("Set the browser links", sttMs = 0)
            assertTrue("Expected Zen tiled left on monitor 0", baseHelper.actions.contains("arrange:left:20:0"))

            // 2. "Set Kladblok rechts" -> even though Notepad started on Monitor 1, it tiles onto Monitor 0 right!
            controller.runCommandPipeline("Set Kladblok rechts", sttMs = 0)
            assertTrue("Expected Notepad tiled right on SAME monitor 0", baseHelper.actions.contains("arrange:right:55:0"))
            assertEquals(0, dynamicWindows.first { it.hwnd == 55L }.monitorIndex)

            // 3. "Ga terug naar de browser" while Notepad is focused -> expands "browser" alias -> focuses Zen (20)!
            baseHelper.actions.clear()
            controller.runCommandPipeline("Ga terug naar de browser", sttMs = 0)
            assertTrue("Expected 'Ga terug naar de browser' to focus Zen (20)", baseHelper.actions.contains("focus_hwnd:20"))
            assertTrue(dynamicWindows.first { it.hwnd == 20L }.focused)

            // 4. Close a visited dialog and verify "Go back to the previous window" skips closed HWNDs -> focuses Notepad (55)!
            controller.runCommandPipeline("focus Transient Dialog", sttMs = 0)
            dynamicWindows.removeAll { it.hwnd == 99L }
            controller.runCommandPipeline("Ga terug naar de browser", sttMs = 0)
            baseHelper.actions.clear()
            controller.runCommandPipeline("Go back to the previous window", sttMs = 0)
            assertTrue(
                "Expected 'Go back to the previous window' to skip closed hwnd 99 and focus Notepad (55): ${baseHelper.actions}",
                baseHelper.actions.contains("focus_hwnd:55"),
            )
            assertTrue(dynamicWindows.first { it.hwnd == 55L }.focused)
        } finally {
            controller.stopService()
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
            focus = { _, _ -> },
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
            assertEquals(2, decisionCalls.size)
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

    @Test fun earlyGaTerugDoesNotFireAltLeftAndCorrectBackNavSwitchesLocally() = runBlocking {
        assertFalse("Back to top must stay scroll-to-top, not window back-nav", LiveSessionController.matchesBackToLocation("Back to top"))
        assertTrue(LiveSessionController.matchesBackToLocation("Back to the previous window."))
        assertTrue(LiveSessionController.matchesBackToLocation("Ga terug naar de browser."))

        val dynamicWindows = java.util.concurrent.CopyOnWriteArrayList(
            listOf(
                HelperWindow(20, "GitHub - Zen Browser", "zen.exe", x = 0, y = 0, width = 1280, height = 1400, monitorIndex = 0, focused = true),
                HelperWindow(55, "Untitled - Notepad", "Notepad.exe", x = 2560, y = 0, width = 1280, height = 1400, monitorIndex = 1, focused = false),
            ),
        )
        val baseHelper = FakeLiveHelper(
            capabilities = setOf("authorize_turn", "launch_app", "arrange_window"),
        ).apply { start() }
        val helper = object : LiveHelper by baseHelper {
            override suspend fun listWindows(): List<HelperWindow> = dynamicWindows.toList()
            override suspend fun focusWindow(query: String, gen: Long?): HelperWindow {
                baseHelper.actions.add("focus:$query")
                val target = dynamicWindows.first {
                    it.title.contains(query, ignoreCase = true) || it.process.contains(query, ignoreCase = true)
                }
                for (i in dynamicWindows.indices) {
                    val w = dynamicWindows[i]
                    dynamicWindows[i] = w.copy(focused = w.hwnd == target.hwnd)
                }
                return dynamicWindows.first { it.hwnd == target.hwnd }
            }
            override suspend fun focusWindowByHwnd(hwnd: Long, gen: Long?): HelperWindow {
                baseHelper.actions.add("focus_hwnd:$hwnd")
                for (i in dynamicWindows.indices) {
                    val w = dynamicWindows[i]
                    dynamicWindows[i] = w.copy(focused = w.hwnd == hwnd)
                }
                return dynamicWindows.first { it.hwnd == hwnd }
            }
        }
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val http = okhttp3.OkHttpClient()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fake")
        lateinit var emit: (SpeechEvent) -> Unit
        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    val u = input.utterance.lowercase()
                    val intent = if (u.contains("terug") || u.contains("back to")) {
                        ConversationIntent.Correct
                    } else {
                        ConversationIntent.Start
                    }
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
                }
            },
            planner = StreamingPlanner(http),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
            speechFactory = { _, cb ->
                emit = cb
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
        )
        try {
            controller.startConversation(allowApiPlanning = true, shareImmediately = true)
            withTimeout(2000) { while (!controller.conversation.state.value.sharing) delay(5) }

            // Visit Zen then Notepad so both sit on LiveMemory's navigation stack and Notepad is focused.
            emit(SpeechEvent.Final("Open de browser", itemId = "bn0"))
            withTimeout(2000) { while (!baseHelper.actions.contains("focus_hwnd:20")) delay(5) }
            emit(SpeechEvent.Final("Open Kladblok", itemId = "bn1"))
            withTimeout(2000) { while (!baseHelper.actions.contains("focus_hwnd:55")) delay(5) }
            withTimeout(2000) { while (controller.state.value.phase in setOf(LivePhase.Thinking, LivePhase.Acting)) delay(5) }

            // 1. Settling partial "Ga terug" MUST NOT fire alt+left early!
            baseHelper.actions.clear()
            emit(
                SpeechEvent.Partial(
                    text = "Ga terug",
                    itemId = "bn2",
                    stableClause = "Ga terug",
                    stableText = "Ga terug",
                    earlyActionableClause = "Ga terug",
                    isSettling = true,
                    revision = 1,
                ),
            )
            delay(50)
            assertFalse("Partial 'Ga terug' must NOT fire alt+left early", baseHelper.actions.contains("press:alt+left"))

            // 2. Final "Ga terug naar de browser." (even when gate returns Correct!) switches to Zen via local_1ms!
            emit(SpeechEvent.Final("Ga terug naar de browser.", itemId = "bn2"))
            withTimeout(2000) { while (!baseHelper.actions.contains("focus_hwnd:20")) delay(5) }
            withTimeout(2000) { while (controller.state.value.lastTelemetry?.utterance != "Ga terug naar de browser.") delay(5) }
            assertFalse("Must NOT have sent alt+left", baseHelper.actions.contains("press:alt+left"))
            assertTrue(dynamicWindows.first { it.hwnd == 20L }.focused)
            assertEquals("local_1ms", controller.state.value.lastTelemetry?.route)

            // 3. Final "Back to the previous window." (without "go ", gate returns Correct!) switches to Notepad via local_1ms!
            baseHelper.actions.clear()
            emit(SpeechEvent.Final("Back to the previous window.", itemId = "bn3"))
            withTimeout(2000) { while (!baseHelper.actions.contains("focus_hwnd:55")) delay(5) }
            withTimeout(2000) { while (controller.state.value.lastTelemetry?.utterance != "Back to the previous window.") delay(5) }
            assertTrue(dynamicWindows.first { it.hwnd == 55L }.focused)
            assertEquals("local_1ms", controller.state.value.lastTelemetry?.route)

            // 4. Even when wrapped inside a multi-line Correction goal, tryMemoryBackNavigation STILL extracts the Correction line!
            baseHelper.actions.clear()
            controller.runCommandPipeline(
                "Keep unfinished parts of: Open Chrome\nCorrection: Back to the previous window.\nAlready done: Opened Notepad",
                sttMs = 0L,
            )
            assertTrue("Expected Correction-line back-nav to focus Zen (20): ${baseHelper.actions}", baseHelper.actions.contains("focus_hwnd:20"))
            assertEquals("local_1ms", controller.state.value.lastTelemetry?.route)

            // 5. "Back to top" still hits LocalCommandGrammar (ctrl+home), NOT window back-navigation.
            baseHelper.actions.clear()
            controller.runCommandPipeline("Back to top", sttMs = 0L)
            assertTrue("Expected ctrl+home for 'Back to top': ${baseHelper.actions}", baseHelper.actions.contains("press:ctrl+home"))
        } finally {
            controller.stopService()
            scope.cancel()
        }
    }

    @Test fun sideBySideTilingPairsOntoSameMonitorEvenAfterOpeningSecondAppOnOtherMonitor() = runBlocking {
        // Exact Pass 2 bench04 setup: Zen on Monitor 0, Notepad on Monitor 1.
        val dynamicWindows = java.util.concurrent.CopyOnWriteArrayList(
            listOf(
                HelperWindow(20, "GitHub - Zen Browser", "zen.exe", x = 0, y = 0, width = 1280, height = 1400, monitorIndex = 0, focused = false),
                HelperWindow(55, "Untitled - Notepad", "Notepad.exe", x = 2560, y = 0, width = 1280, height = 1400, monitorIndex = 1, focused = false),
            ),
        )
        val baseHelper = FakeLiveHelper(
            monitors = listOf(
                HelperMonitor(index = 0, x = 0, y = 0, width = 2560, height = 1440, primary = true),
                HelperMonitor(index = 1, x = 2560, y = 0, width = 1920, height = 1080, primary = false),
            ),
            capabilities = setOf("authorize_turn", "launch_app", "arrange_window"),
        ).apply { start() }
        val helper = object : LiveHelper by baseHelper {
            override suspend fun listWindows(): List<HelperWindow> = dynamicWindows.toList()
            override suspend fun focusWindowByHwnd(hwnd: Long, gen: Long?): HelperWindow {
                baseHelper.actions.add("focus_hwnd:$hwnd")
                for (i in dynamicWindows.indices) {
                    val w = dynamicWindows[i]
                    dynamicWindows[i] = w.copy(focused = w.hwnd == hwnd)
                }
                return dynamicWindows.first { it.hwnd == hwnd }
            }
            override suspend fun arrangeWindow(layout: String, hwnd: Long?, monitorIndex: Int?, gen: Long?): ArrangeWindowResult {
                val res = baseHelper.arrangeWindow(layout, hwnd, monitorIndex, gen)
                val idx = dynamicWindows.indexOfFirst { it.hwnd == hwnd }
                val targetMon = monitorIndex ?: dynamicWindows.getOrNull(idx)?.monitorIndex ?: 0
                if (idx >= 0) {
                    val updated = dynamicWindows[idx].copy(monitorIndex = targetMon)
                    dynamicWindows[idx] = updated
                    return res.copy(monitorIndex = targetMon, title = updated.title, process = updated.process, hwnd = updated.hwnd)
                }
                return res.copy(monitorIndex = targetMon)
            }
        }
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val http = okhttp3.OkHttpClient()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fake")
        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = LocalHeuristicDecisionBackend(),
            planner = StreamingPlanner(http),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
        )
        try {
            // 1. Open de browser (Zen on Monitor 0) -> Open Kladblok (Notepad on Monitor 1, sets lastCapturedMonitor = 1!).
            controller.runCommandPipeline("Open de browser", sttMs = 0L)
            controller.runCommandPipeline("Open Kladblok", sttMs = 0L)

            // 2. "Zet de browser links" -> uses Zen's Monitor 0 (NOT lastCapturedMonitor = 1!) and records lastTiledMonitor = 0!
            controller.runCommandPipeline("Zet de browser links", sttMs = 0L)
            assertTrue(
                "Expected Zen (20) tiled left on its own Monitor 0, not Monitor 1: ${baseHelper.actions}",
                baseHelper.actions.contains("arrange:left:20:0"),
            )

            // 3. "Zet Kladblok rechts" -> pairs Notepad onto lastTiledMonitor = 0 even though Notepad sits on Monitor 1!
            controller.runCommandPipeline("Zet Kladblok rechts", sttMs = 0L)
            assertTrue(
                "Expected Notepad (55) tiled right on SAME Monitor 0: ${baseHelper.actions}",
                baseHelper.actions.contains("arrange:right:55:0"),
            )
            assertEquals(0, dynamicWindows.first { it.hwnd == 20L }.monitorIndex)
            assertEquals(0, dynamicWindows.first { it.hwnd == 55L }.monitorIndex)
        } finally {
            controller.stopService()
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
            focus = { _, _ -> },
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
        assertTrue(grammar.matchAction("Tile it left") is LocalActionResult.Commands)
        assertTrue(grammar.matchAction("Move this window left") is LocalActionResult.Commands)
        assertTrue(grammar.matchAction("Zet de browser links") is LocalActionResult.Commands)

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
            plannerTurn++
            val dsl = if (plannerTurn == 1) "click 120 80 \"Chart\"\nclick 140 120 \"Bar\"\n" else "click 140 120 \"Bar\"\ndone \"Inserted chart\"\n"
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
            assertEquals("Expected 2 planner iterations (replan after foreground_changed)", 2, plannerTurn)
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
            focus = { _, _ -> },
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
            focus = { _, _ -> },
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
            conversation.speech("Open GitHub and check PRs", false, "early", clause = "Open GitHub", revision = 1,
                stable = "Open GitHub and", earlyActionableClause = "Open GitHub")
            yield()
            assertEquals(1, attempts)
            conversation.invalidatePending(keepSpeech = true)
            yield()
            conversation.speech("Open GitHub and check PRs.", final = true, id = "early")
            yield()
            yield()
            assertEquals("A step cut off by takeover is never retried", 1, attempts)
            assertTrue(desktopGoals.isEmpty())
            assertTrue(conversation.state.value.reply.isNotBlank())

            // Speech that began before the takeover cannot act early when its first words arrive later.
            val startedBefore = System.nanoTime() / 1_000_000 - 500
            conversation.invalidatePending(keepSpeech = true)
            conversation.speech("Open GitHub and check PRs", false, "late", clause = "Open GitHub", revision = 1,
                stable = "Open GitHub and", earlyActionableClause = "Open GitHub",
                timing = SpeechTiming(speechStartMs = startedBefore))
            yield()
            assertEquals(1, attempts)
            conversation.speech("Open GitHub and check PRs.", final = true, id = "late")
            yield()
            assertEquals(listOf("Open GitHub and check PRs."), desktopGoals)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun takeoverNeverRepeatsAnEarlyWindowReturn() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        val desktopGoals = mutableListOf<String>()
        var returns = 0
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
            focus = { _, _ -> },
            answer = { _, _ -> "" },
            // Windows has already switched when the takeover cancels the step.
            returnToWindow = { _ ->
                returns++
                awaitCancellation()
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fake"), shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            conversation.speech("Go back to the previous window and zoom in", false, "back",
                clause = "Go back to the previous window", revision = 1, stable = "Go back to the previous window and",
                earlyActionableClause = "Go back to the previous window")
            yield()
            assertEquals(1, returns)
            conversation.invalidatePending(keepSpeech = true)
            yield()
            conversation.speech("Go back to the previous window and zoom in.", final = true, id = "back")
            yield()
            yield()
            assertEquals("A window switch cut off by takeover is never repeated", 1, returns)
            assertTrue(desktopGoals.isEmpty())
            assertTrue(conversation.state.value.reply.isNotBlank())
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }
}
