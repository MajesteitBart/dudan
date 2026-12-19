package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SteeringTest {
    @Test fun encodesConversationContextAndDecodesScriptedDecisionsForEnglishDutchAndMixedSpeech() = runBlocking {
        val prompts = mutableListOf<String>()
        var answer = ""
        val model = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
            prompts += body.getValue("input").jsonPrimitive.content
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body("""{"answers":[{"name":"route","type":"choice","choice":"$answer"}]}""".toResponseBody()).build()
        }.build())
        val context = ConversationContext("Review the draft", false, false, extendedIntents = true,
            recentVisualChanges = listOf("Selected row 19"), openWindows = listOf("Map", "Draft"),
            previousGoals = listOf(72L to "Discuss issue 72"))
        suspend fun route(text: String, choice: String, ctx: ConversationContext = context): DecisionOutput {
            answer = choice
            val output = model.evaluate(DecisionInput(text, activeWindow = "Draft", acting = true, conversation = ctx),
                LivePrefs(openAiApiKey = "fixture"))
            val prompt = prompts.last()
            assertTrue(prompt.endsWith(text))
            assertTrue("Review the draft" in prompt && "Selected row 19" in prompt && "Map" in prompt)
            return output
        }
        val cases = listOf(
            "No, that's fine." to ConversationIntent.Ignore,
            "No, the other window." to ConversationIntent.Correct,
            "Nee, dat is prima." to ConversationIntent.Ignore,
            "Nee, het andere venster." to ConversationIntent.Correct,
            "Jezus Christus, dit werkt echt niet" to ConversationIntent.Ignore,
            "I was talking to my colleague" to ConversationIntent.SideTalk,
            "Mila, could you open the door voor me?" to ConversationIntent.SideTalk,
            "Dat mag wel wat korter" to ConversationIntent.Correct,
            "Actually, open Excalidraw and draw the architecture." to ConversationIntent.Replace,
            "Ik wil liever die kaart uit het archief, pull it up." to ConversationIntent.Replace,
            "Typ: Clark stuurt morgen de offerte." to ConversationIntent.Dictate,
            "Type: Clark will review the budget on Friday." to ConversationIntent.Dictate,
            "Put ‘Clark, investigate the budget’ in the caption." to ConversationIntent.Dictate,
            "Hé Clark, zoek uit waarom de build faalt." to ConversationIntent.Assign,
            "The recipient should be Noor, niet Sam." to ConversationIntent.Retarget,
        )
        for ((words, intent) in cases) {
            val decision = route(words, intent.name)
            assertEquals(words, intent, decision.intent)
            assertEquals(words, intent == ConversationIntent.Assign, decision.clarkPart != null)
            assertEquals(words, intent !in listOf(ConversationIntent.Ignore, ConversationIntent.SideTalk), decision.forMe)
        }
        assertEquals(cases.size, prompts.size)
        // Keep the old prefix and venting examples as model fixtures, including punctuation
        // variants. None of these words should decide routing in the client.
        val asides = listOf(
            "no that's fine", "no thats fine", "no that is fine", "no it's fine", "no its fine",
            "no it is fine", "no i'm fine", "no im fine", "no we're fine", "no all good",
            "no it's good", "no that's good", "no problem", "no worries", "no thanks", "no thank you",
            "no way", "no kidding", "oh no worries", "that's fine", "thats fine",
            "nee dat is prima", "nee dat is goed", "nee is goed", "nee prima", "nee hoor",
            "nee dank je", "nee dankje", "nee bedankt", "nee joh", "nee gek", "nee geeft niet",
            "nee maakt niet uit", "nee het is prima", "nee het is goed", "geen probleem",
            "dat is prima", "is goed", "prima hoor", "ja hoor", "oh okay", "oh oké", "ah okay", "ah oké",
            "Jezus Christus", "Jesus Christ", "Godverdomme!", "Godver", "Oh my god", "Wat een gedoe",
            "dit werkt echt niet", "what the hell", "oh man", "hahaha!",
        )
        for (words in asides) assertTrue(words, route(words, "Ignore").isAside)
        assertEquals(ConversationIntent.Correct, route("No problem, maar pak die eronder", "Correct").intent)
        // The OpenAI fixture omits a probability. It may pause but cannot discard work.
        assertEquals(ConversationIntent.Hold, route("Oh man, stop hiermee", "Cancel").intent)
        assertEquals(72L, route("Go back to the issue we were looking at.", "Return0").returnGoalId)
        assertNull(route("Take me back", "Return1").intent)
        assertNull(route("Send this to Alex", "SendMessage", context.copy(partial = true)).intent)
        assertNull(route("Type Clark", "Assign").intent)
        assertNull(route("Yes", "ApprovalAllow", context.copy(pending = true)).intent)
    }

    private class Fixture {
        val approvals = LiveApprovals()
        val memory = LiveMemory()
        val dispatched = mutableListOf<String>()
        val early = mutableListOf<String>()
        val inputs = mutableListOf<DecisionInput>()
        var decide: suspend (DecisionInput) -> ConversationIntent = { ConversationIntent.Ignore }
        var clarifyClark = false
        var returnGoalId: Long? = null
        var active: Job? = null
        var releases = 0

        suspend fun start(scope: TestScope, provider: DecisionProvider = DecisionProvider.OpenAiDecisions): LiveConversation {
            val helper = FakeLiveHelper().apply { start() }
            val conversation = LiveConversation(
                scope.backgroundScope, helper, memory,
                factory = { _, callback -> object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() = Unit
                } },
                gate = object : DecisionBackend {
                    override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                        inputs += input
                        return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = decide(input),
                            clarifyClark = clarifyClark, returnGoalId = returnGoalId)
                    }
                },
                approvals = approvals,
                acting = { active?.isActive == true },
                release = { releases++; active?.cancel() },
                execute = { goal, _ -> dispatched += goal },
                executeLocal = { _, text -> early += text; LocalActionOutcome.Ready },
                focus = { _, query -> early += query },
                matchesStableTrigger = { it.equals("next", ignoreCase = true) },
                answer = { _, _ -> "" }, nowMs = { scope.testScheduler.currentTime },
            )
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fixture", decisionProvider = provider),
                shareImmediately = true)
            scope.runCurrent()
            assertTrue(conversation.state.value.sharing)
            return conversation
        }
    }

    @Test fun localOnlyUsesTheLocalGrammarAndNeverTreatsAnAsideAsAnOutage() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this, DecisionProvider.LocalOnly)
        assertTrue(live.localCommandsOnly)
        assertFalse(live.state.value.localOnly)
        live.speech("Scroll down", true, "scroll")
        runCurrent()
        assertEquals(listOf("Scroll down"), fixture.dispatched)
        fixture.active = backgroundScope.launch { awaitCancellation() }
        live.stableClauses.offer("aside", 2, 1, "Dat klinkt goed", "Dat klinkt goed", false)
        live.speech("Dat klinkt goed", true, "aside")
        runCurrent()
        assertTrue(fixture.active!!.isActive)
        assertEquals(0, fixture.releases)
        assertFalse(live.state.value.reply.contains("correcti", true))
        live.speech("Wacht", true, "stop")
        runCurrent()
        assertFalse(fixture.active!!.isActive)
        assertEquals(1, fixture.releases)
        assertTrue(fixture.inputs.isEmpty())
        live.stop()
    }

    @Test fun aClarkClarificationIsVisibleDuringWorkWithoutReplacingTheDesktopGoal() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.active = backgroundScope.launch { awaitCancellation() }
        val previous = fixture.memory.recent()
        fixture.decide = { ConversationIntent.Clarify }
        fixture.clarifyClark = true
        val before = live.state.value.replyId
        live.speech("Clark, check the levels.", true, "clarify")
        runCurrent()
        assertEquals(before + 1, live.state.value.replyId)
        assertTrue(live.state.value.reply in listOf("Should I give that to Clark?", "Zal ik dat aan Clark geven?"))
        assertTrue(fixture.active!!.isActive)
        assertTrue(fixture.dispatched.isEmpty())
        assertEquals(previous, fixture.memory.recent())
        live.stop()
    }

    @Test fun clarificationThatCannotOpenAQuestionPromptsForRepetitionWithoutInterrupting() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Clarify }
        fixture.active = backgroundScope.launch { awaitCancellation() }
        live.speech("Make that a bit more", true, "working")
        runCurrent()
        assertEquals(ConversationState.Outcome.Repeat, live.state.value.feedback?.outcome)
        assertTrue(fixture.active!!.isActive)
        assertTrue(live.state.value.pendingQuestion.isBlank())
        fixture.active!!.cancel()
        live.reply("Which row?", ConversationState.ReplyKind.Question)
        live.speech("Somewhere towards the", true, "pending")
        runCurrent()
        assertEquals(2L, live.state.value.feedback?.turn)
        assertEquals(ConversationState.Outcome.Repeat, live.state.value.feedback?.outcome)
        assertEquals("Which row?", live.state.value.pendingQuestion)
        assertEquals("Which row?", fixture.memory.task.openQuestion)
        assertTrue(fixture.dispatched.isEmpty())
        live.stop()
    }

    @Test fun aNewDictationTargetTakesPrecedenceOverAppendingToThePreviousField() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Dictate }
        live.speech("In the subject type: Survey", true, "subject")
        runCurrent()
        live.taskFinished()
        live.speech("In the body type: Thank you for taking part.", true, "body")
        runCurrent()
        assertEquals(2, fixture.dispatched.size)
        val instruction = fixture.dispatched.last()
        assertTrue("different target, enter only the new text there" in instruction)
        assertTrue("only if the new sentence extends the previous text" in instruction)
        assertTrue("In the body type: Thank you for taking part." in instruction)
        live.stop()
    }

    @Test fun overlappingFinalsRecheckOnlyTheLaterSentenceAfterTheAnswerWithinTheOriginalDeadline() = runTest {
        for (stalled in listOf(false, true)) {
            val fixture = Fixture()
            val live = fixture.start(this)
            live.reply("Which sections?", ConversationState.ReplyKind.Question)
            val answer = "Use the opening paragraphs"
            val next = "Highlight the dates too"
            fixture.decide = { input ->
                when {
                    input.utterance == answer -> { delay(25); ConversationIntent.Correct }
                    input.conversation!!.pendingQuestion.isNotBlank() -> { delay(300); ConversationIntent.Ignore }
                    else -> { if (stalled) delay(900); ConversationIntent.Correct }
                }
            }
            live.speech(answer, true, "answer")
            runCurrent()
            live.speech(next, true, "more")
            runCurrent()
            assertEquals(2, fixture.inputs.size)
            assertTrue(fixture.inputs.all { it.conversation!!.pendingQuestion == "Which sections?" })
            advanceTimeBy(1_001)
            assertEquals(listOf(answer, next, next), fixture.inputs.map { it.utterance })
            val retry = fixture.inputs.last()
            val fresh = checkNotNull(retry.conversation)
            assertEquals("", fresh.pendingQuestion)
            assertFalse(fresh.pendingSendQuestion)
            assertTrue(retry.recentActions.any { answer in it })
            assertEquals(fixture.inputs[1].conversation!!.decisionDeadlineNanos, fresh.decisionDeadlineNanos)
            assertEquals(2L, live.state.value.feedback?.turn)
            if (stalled) {
                assertEquals(ConversationState.Outcome.Repeat, live.state.value.feedback?.outcome)
                assertEquals(1, fixture.dispatched.size)
                assertEquals(0, fixture.releases)
            } else {
                assertEquals(ConversationState.Outcome.Acted, live.state.value.feedback?.outcome)
                assertEquals(2, fixture.dispatched.size)
                assertTrue(next in fixture.dispatched.last())
            }
            live.stop()
        }
    }

    @Test fun restartRetiresTheOldQuestionTimerAndRecentTaskWindow() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        live.taskFinished()
        live.reply("Previous question?", ConversationState.ReplyKind.Question)
        live.stop()
        live.start(LivePrefs(enabled = true, openAiApiKey = "fixture"), shareImmediately = true)
        runCurrent()
        live.speech("New session", true, "restart")
        runCurrent()
        val ctx = fixture.inputs.single().conversation!!
        assertFalse(ctx.recentTask)
        assertTrue(ctx.pendingQuestion.isEmpty())
        // The old expiry job would revoke an unrelated request in this session.
        fixture.memory.task.sendingMessage = true
        advanceTimeBy(FOLLOW_UP_TIMEOUT_MS + 1)
        assertTrue(fixture.memory.task.sendingMessage)
        live.stop()
    }

    @Test fun replacingCompletingOrExpiringAQuestionRetiresItFromBothMemories() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fun assertCleared() {
            assertEquals("", live.state.value.pendingQuestion)
            assertEquals("", fixture.memory.task.openQuestion)
            assertFalse("awaiting_answer" in fixture.memory.context())
        }
        live.reply("First?", ConversationState.ReplyKind.Question)
        fixture.decide = { ConversationIntent.Replace }
        live.speech("Review the invoices", true, "replace")
        runCurrent()
        assertCleared()
        live.reply("Second?", ConversationState.ReplyKind.Question)
        live.reply("Reviewed", ConversationState.ReplyKind.Completed)
        assertCleared()
        live.reply("Third?", ConversationState.ReplyKind.Question)
        advanceTimeBy(FOLLOW_UP_TIMEOUT_MS / 2)
        live.reply("Fourth?", ConversationState.ReplyKind.Question)
        fixture.memory.task.sendingMessage = true
        advanceTimeBy(FOLLOW_UP_TIMEOUT_MS / 2 + 1)
        assertEquals("Fourth?", fixture.memory.task.openQuestion)
        advanceTimeBy(FOLLOW_UP_TIMEOUT_MS / 2)
        assertCleared()
        assertFalse(fixture.memory.task.sendingMessage)
        assertEquals("", live.state.value.reply)
        live.speech("Check the totals", true, "after-expiry")
        runCurrent()
        val ctx = fixture.inputs.last().conversation!!
        assertEquals("", ctx.pendingQuestion)
        assertFalse("Fourth?" in ctx.memory)
        live.stop()
    }

    @Test fun cancellingClearsTheGoalButKeepsABoundedOpportunityToHearTheNextRequest() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Dictate }
        live.speech("Enter a note about the forecast", true, "dictate")
        runCurrent()
        live.speech("Stop", true, "stop")
        runCurrent()
        fixture.decide = { ConversationIntent.Ignore }
        live.speech("The other one", true, "immediate")
        runCurrent()
        val afterStop = fixture.inputs.last().conversation!!
        assertTrue(afterStop.recentTask)
        assertEquals("", afterStop.goal)
        assertFalse(afterStop.previousWasDictation)
        advanceTimeBy(FOLLOW_UP_TIMEOUT_MS + 1)
        live.speech("A side conversation", true, "later")
        runCurrent()
        assertFalse(fixture.inputs.last().conversation!!.recentTask)
        live.stop()
    }

    @Test fun unavailableCorrectionsCannotLeaveWorkRunningBeyondOneSecond() = runTest {
        for (partial in listOf(false, true)) {
            val fixture = Fixture()
            val live = fixture.start(this)
            fixture.active = backgroundScope.launch { awaitCancellation() }
            fixture.decide = { delay(5_000); ConversationIntent.Ignore }
            if (partial) live.stableClauses.offer("aside", 1, 1, "Dat is prima", "Dat is prima", false)
            else live.speech("Dat is prima", true, "aside")
            advanceTimeBy(999)
            assertTrue(fixture.active!!.isActive)
            advanceTimeBy(1)
            runCurrent()
            assertFalse(fixture.active!!.isActive)
            assertEquals(1, fixture.releases)
            assertTrue(live.state.value.reply.contains("correcti", true))
            assertTrue(fixture.dispatched.isEmpty())
            live.stop()
        }
    }

    @Test fun aHoldKeepsProgressAndAsksOnceButAHardStopRetiresTheTask() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Start }
        live.speech("Arrange the scans by date", true, "request")
        runCurrent()
        val task = fixture.memory.task
        val goal = checkNotNull(live.goals.current)
        task.recordInput("First scan moved")
        fixture.active = backgroundScope.launch { awaitCancellation() }
        fixture.decide = { ConversationIntent.Hold }
        val tail = "Keep this order."
        live.speech(tail, false, "tail", earlyActionableClause = tail)
        runCurrent()
        assertEquals(1, fixture.releases)
        assertTrue(live.state.value.pendingQuestion.isEmpty())
        live.speech(tail, true, "tail")
        runCurrent()
        assertEquals(1, fixture.releases)
        assertTrue(live.state.value.pendingQuestion.isNotEmpty())
        assertEquals(ConversationState.Outcome.Asked, live.state.value.feedback?.outcome)
        assertSame(task, fixture.memory.task)
        assertEquals("First scan moved", task.progress())
        assertEquals(goal.id, live.goals.current?.id)
        live.speech("Stop", true, "stop")
        assertNotSame(task, fixture.memory.task)
        assertNull(live.goals.current)
        assertTrue(live.state.value.pendingQuestion.isEmpty())
        live.stop()
    }

    @Test fun idleWaitDoesNotAskWhetherToStopANonexistentTask() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        live.speech("Wait", true, "local")
        fixture.decide = { ConversationIntent.Hold }
        live.speech("That might be enough", true, "semantic")
        runCurrent()
        assertTrue(live.state.value.pendingQuestion.isEmpty())
        assertEquals(1, fixture.releases)
        live.stop()
    }

    @Test fun waitingAfterCompletionCannotReplayTheFinishedInstruction() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Dictate }
        live.speech("Type crocus", true, "type")
        runCurrent()
        live.taskFinished()
        assertNotNull(live.goals.current)
        live.speech("Wait", true, "wait")
        runCurrent()
        assertTrue(live.state.value.pendingQuestion.isBlank())
        fixture.decide = { if (it.conversation!!.awaitingResume) ConversationIntent.Correct else ConversationIntent.Ignore }
        live.speech("No", true, "no")
        runCurrent()
        assertEquals(listOf("Type crocus"), fixture.dispatched)
        live.stop()
    }

    @Test fun localAudioHoldsResumeOnlyForAsidesAndSpeechToSomeoneElse() = runTest {
        for (intent in listOf(ConversationIntent.Question, ConversationIntent.Assign, ConversationIntent.FollowUp,
                ConversationIntent.Result, ConversationIntent.MissingScreen, ConversationIntent.PauseAssignment,
                ConversationIntent.Ignore, ConversationIntent.SideTalk, ConversationIntent.Replace)) {
            val fixture = Fixture()
            val live = fixture.start(this)
            fixture.decide = { ConversationIntent.Start }
            val original = "Find the training schedule"
            live.speech(original, true, "request")
            runCurrent()
            val task = fixture.memory.task
            fixture.active = backgroundScope.launch { awaitCancellation() }
            assertTrue(live.interrupt("Wait"))
            assertFalse(fixture.active!!.isActive)
            assertTrue(live.state.value.reply.isNotBlank())
            fixture.decide = { intent }
            if (intent == ConversationIntent.Replace) fixture.returnGoalId = 29
            live.speech("Clark, check the notes", true, "next")
            runCurrent()
            assertSame(task, fixture.memory.task)
            if (intent != ConversationIntent.Ignore && intent != ConversationIntent.SideTalk) {
                assertEquals(listOf(original), fixture.dispatched)
                assertTrue(intent.name, live.state.value.pendingQuestion.isNotBlank())
            } else assertEquals(intent.name, listOf(original, original), fixture.dispatched)
            live.stop()
        }
    }

    @Test fun resumingAHoldDoesNotFeedTheAnswerBackAsAnInstruction() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        val original = "Compare the two manifests"
        fixture.decide = { ConversationIntent.Start }
        live.speech(original, true, "start")
        runCurrent()
        fixture.active = backgroundScope.launch { awaitCancellation() }
        live.speech("Wait", true, "pause")
        runCurrent()
        assertTrue(live.state.value.pendingQuestion.isNotBlank())
        fixture.decide = { ConversationIntent.Correct }
        live.speech("Ga maar verder", true, "answer")
        runCurrent()
        assertTrue(fixture.inputs.last().conversation!!.awaitingResume)
        assertEquals(listOf(original, original), fixture.dispatched)
        assertTrue(live.state.value.pendingQuestion.isBlank())
        fixture.decide = { ConversationIntent.Ignore }
        live.speech("Interesting", true, "aside")
        runCurrent()
        assertFalse(fixture.inputs.last().conversation!!.awaitingResume)
        live.stop()
    }

    @Test fun aClearAsideAfterAProvisionalHoldResumesTheSameSafeTask() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Start }
        live.speech("Find the training schedule", true, "request")
        runCurrent()
        val task = fixture.memory.task
        fixture.active = backgroundScope.launch { awaitCancellation() }
        fixture.decide = { if (it.conversation!!.partial) ConversationIntent.Hold else ConversationIntent.SideTalk }
        live.speech("Stay here", false, "aside", earlyActionableClause = "Stay here")
        runCurrent()
        assertFalse(fixture.active!!.isActive)
        live.speech("Stay here, Milo, I will get your leash.", true, "aside")
        runCurrent()
        assertSame(task, fixture.memory.task)
        assertEquals(listOf("Find the training schedule", "Find the training schedule"), fixture.dispatched)
        live.stop()
    }

    @Test fun aNewRequestAfterAPauseDoesNotInheritThePreviousClause() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Start }
        live.speech("Collect the totals", true, "first")
        runCurrent()
        fixture.active = backgroundScope.launch { awaitCancellation() }
        advanceTimeBy(6_000)
        fixture.decide = { ConversationIntent.Replace }
        live.speech("Open the catalog", true, "second")
        runCurrent()
        assertEquals("", fixture.inputs.last().conversation!!.previousRequest)
        assertEquals("Open the catalog", fixture.dispatched.last())
        live.stop()
    }

    @Test fun localWithdrawalWorksWithoutCallingTheModel() = runTest {
        for (words in listOf("Stop.", "Wait.", "Hold on", "Never mind", "Wacht", "Laat maar", "Stop sharing", "Stop met delen")) {
            val fixture = Fixture()
            val live = fixture.start(this)
            fixture.active = backgroundScope.launch { awaitCancellation() }
            live.speech(words, final = !words.endsWith('.'), id = "stop")
            runCurrent()
            assertFalse(words, fixture.active!!.isActive)
            assertTrue(words, fixture.inputs.isEmpty() && fixture.dispatched.isEmpty() && fixture.early.isEmpty())
            if (words == "Stop sharing" || words == "Stop met delen") assertFalse(live.state.value.sharing)
            live.stop()
        }
    }

    @Test fun stableRedirectCancelsQueuedWorkWhileAsidesAndVoiceActivityLeaveItRunning() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        var cancelledAt = -1L
        val commands = mutableListOf<String>()
        fixture.memory.steer("start", "Write a memo for the project")
        fixture.active = backgroundScope.launch {
            try {
                delay(1_000)
                commands += "obsolete"
            } finally { cancelledAt = currentTime }
        }
        runCurrent()
        live.speech("Hmm", false, "noise")
        assertTrue(fixture.inputs.isEmpty())
        fixture.decide = { ConversationIntent.SideTalk }
        live.stableClauses.offer("aside", 2, 1, "Nora, open the door.", "Nora, open the door.", false)
        runCurrent()
        assertTrue(fixture.active!!.isActive)
        assertEquals(0, fixture.releases)
        fixture.decide = { delay(37); ConversationIntent.Replace }
        val start = currentTime
        val words = "De atlas liever, the map by the coast."
        live.stableClauses.offer("redirect", 3, 1, words, words, false)
        advanceTimeBy(25)
        live.stableClauses.offer("redirect", 3, 2, "$words That blue one.", words, false)
        assertEquals(words, fixture.inputs.last().conversation?.stableClause)
        advanceTimeBy(13)
        assertEquals(37L, cancelledAt - start)
        advanceTimeBy(1_001)
        assertTrue(commands.isEmpty())
        assertTrue(fixture.early.isEmpty())
        fixture.decide = { ConversationIntent.Correct }
        live.speech("$words That blue one.", true, "redirect")
        runCurrent()
        assertEquals(listOf("$words That blue one."), fixture.dispatched)
        live.stop()
    }

    @Test fun finalAsideRestartsOnlyTheInterruptedGoalWithItsExistingProgress() = runTest {
        for (intent in listOf(ConversationIntent.Correct, ConversationIntent.Replace)) {
            val fixture = Fixture()
            val live = fixture.start(this)
            val words = "Find the missing row"
            fixture.decide = { ConversationIntent.Start }
            live.speech(words, true, "first")
            runCurrent()
            val task = fixture.memory.task
            task.recordInput("Scrolled to row 19")
            val previous = fixture.memory.recent()
            fixture.active = backgroundScope.launch { awaitCancellation() }
            fixture.decide = { intent }
            live.stableClauses.offer("aside", 2, 1, "No,", "No,", false)
            runCurrent()
            assertFalse(fixture.active!!.isActive)
            fixture.decide = { if (intent == ConversationIntent.Correct) ConversationIntent.Ignore else ConversationIntent.SideTalk }
            live.speech("No, that's fine", true, "aside")
            runCurrent()
            assertEquals(listOf(words, words), fixture.dispatched)
            assertSame(task, fixture.memory.task)
            assertEquals("Scrolled to row 19", fixture.memory.task.progress())
            assertEquals(previous, fixture.memory.recent())
            assertEquals(words, live.goals.current!!.instruction)
            assertTrue(live.state.value.pendingQuestion.isEmpty())
            live.stop()
        }
    }

    @Test fun amendedRecipientInvalidatesCountdownBeforeTheFinalAndNeverTransfersApproval() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.memory.steer("start", "Send the draft to Alex")
        fixture.memory.task.sendingMessage = true
        fixture.active = backgroundScope.launch { awaitCancellation() }
        val pending = async {
            fixture.approvals.ask("Send", HelperFrame(), 5_000, recipientOrContent = "Alex", sendMessage = true)
        }
        runCurrent()
        val old = fixture.approvals.pending.value!!
        fixture.decide = { ConversationIntent.Retarget }
        live.stableClauses.offer("new", 1, 1, "Actually for Noor", "Actually for Noor", true)
        runCurrent()
        assertEquals(ApprovalResult.Invalidated, pending.await())
        assertNull(fixture.approvals.pending.value)
        assertFalse(fixture.memory.task.sendingMessage)
        assertFalse(fixture.active!!.isActive)
        assertTrue(fixture.dispatched.isEmpty() && fixture.early.isEmpty())
        fixture.approvals.respond(old.id, true)
        live.speech("Actually for Noor. Just show the draft.", true, "new")
        runCurrent()
        assertTrue(fixture.inputs.last().conversation!!.pending)
        assertFalse(fixture.memory.task.sendingMessage)
        assertFalse(fixture.dispatched.single().contains("Alex"))
        live.stop()
    }

    @Test fun takeoverBetweenAnInterruptionAndAnAsidePreventsRestart() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { ConversationIntent.Start }
        live.speech("Find the next row", true, "one")
        runCurrent()
        fixture.active = backgroundScope.launch { awaitCancellation() }
        fixture.decide = { ConversationIntent.Correct }
        live.stableClauses.offer("aside", 2, 1, "No,", "No,", false)
        runCurrent()
        live.invalidatePending(keepSpeech = true)
        fixture.decide = { ConversationIntent.Ignore }
        live.speech("No, that's fine", true, "aside")
        runCurrent()
        assertEquals(listOf("Find the next row"), fixture.dispatched)
        live.stop()
    }

    @Test fun reservedRuleSkipsDecisionWhileAReversibleRedirectStartsBeforeFinal() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.active = backgroundScope.launch { awaitCancellation() }
        fixture.decide = { delay(175); ConversationIntent.Replace }
        live.stableClauses.offer("shortcut", 1, 1, "Next", "Next", false)
        runCurrent()
        assertTrue(fixture.inputs.isEmpty())
        assertTrue(fixture.active!!.isActive)
        live.stableClauses.offer("redirect", 2, 1, "Scroll down", "Scroll down", false)
        advanceTimeBy(174)
        assertTrue(fixture.early.isEmpty())
        assertTrue(fixture.active!!.isActive)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(fixture.inputs.single().conversation!!.partial)
        assertEquals(1, fixture.releases)
        assertEquals(listOf("Scroll down"), fixture.early)
        assertTrue(fixture.dispatched.isEmpty())
        live.speech("Scroll down", true, "redirect")
        advanceTimeBy(176)
        assertEquals(listOf("Scroll down"), fixture.early)
        assertTrue(fixture.dispatched.isEmpty())
        live.stop()
    }

    @Test fun matchingRuleAndRetractedClauseCannotSupersedeWork() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.active = backgroundScope.launch { awaitCancellation() }
        fixture.decide = { delay(50); ConversationIntent.Replace }
        live.stableClauses.offer("shortcut", 1, 1, "Next", "Next", false)
        assertTrue(fixture.inputs.isEmpty())
        live.stableClauses.offer("new", 2, 1, "Open Art", "Open Art", false)
        advanceTimeBy(10)
        live.speech("Open Artemis", false, "new", revision = 2)
        advanceTimeBy(60)
        assertTrue(fixture.active!!.isActive)
        assertTrue(fixture.early.isEmpty())
        assertEquals(0, fixture.releases)
        live.stop()
    }

    @Test fun onlyAnAcceptedChangeCancelsASlowFinal() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        var ended = false
        fixture.decide = { input ->
            when (input.utterance) {
                "First" -> try { awaitCancellation() } finally { ended = true }
                "Fine" -> ConversationIntent.Ignore
                else -> ConversationIntent.Start
            }
        }
        live.speech("First", true, "old")
        runCurrent()
        live.speech("Fine", true, "aside")
        runCurrent()
        assertFalse(ended)
        live.speech("Use the blue one", true, "new")
        runCurrent()
        assertTrue(ended)
        assertEquals(listOf("Use the blue one"), fixture.dispatched)
        live.stop()
    }

    @Test fun lateProvisionalAndOlderFinalCannotSupersedeTheNewGoal() = runTest {
        val fixture = Fixture()
        val live = fixture.start(this)
        fixture.decide = { input ->
            if (input.conversation!!.partial || input.utterance == "First") withContext(NonCancellable) { delay(800) }
            ConversationIntent.Start
        }
        live.speech("First", true, "old")
        runCurrent()
        live.stableClauses.offer("new", 2, 1, "Open Notepad", "Open Notepad", false)
        live.speech("A new map please", true, "new")
        runCurrent()
        assertEquals(listOf("A new map please"), fixture.dispatched)
        advanceTimeBy(900)
        assertTrue(fixture.early.isEmpty())
        assertEquals(listOf("A new map please"), fixture.dispatched)
        live.stop()
    }

    @Test fun aStableClauseNeverAuthorizesTypingClicksOrKeys() {
        for (command in listOf(LiveCommand.Click(2, 3), LiveCommand.TypeText("Clark"), LiveCommand.Press("enter"))) {
            assertFalse(StableClausePolicy.allows(LocalActionResult.Commands(listOf(command))))
        }
        assertTrue(StableClausePolicy.allows(LocalActionResult.Commands(listOf(LiveCommand.FocusWindow("Map")))))
        for (intent in listOf(ConversationIntent.SendMessage, ConversationIntent.Dictate, ConversationIntent.Assign,
            ConversationIntent.ApprovalAllow, ConversationIntent.SideTalk, ConversationIntent.Ignore)) {
            val decision = DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
            assertEquals(StableClausePolicy.Effect.Wait, StableClausePolicy.effect(decision, acting = true))
        }
    }
}
