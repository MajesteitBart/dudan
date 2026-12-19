package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class PlannerProgressTest {
    private class Surface(
        val base: FakeLiveHelper = FakeLiveHelper(),
        val describe: (Int) -> String = { "Item $it" },
    ) : LiveHelper by base {
        var index = 0
        var context = "initial"
        var frozen = false

        init {
            base.strictGenerations = true
            redraw()
        }

        fun redraw() {
            base.uiElements.clear()
            base.uiElements.add(HelperUiElement(1, describe(index) + " " + context, "text"))
        }

        override suspend fun press(chord: String, gen: Long?) {
            base.press(chord, gen)
            if (!frozen) {
                index++
                redraw()
            }
        }
    }

    private val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")

    // Use the real conversation, controller, frame guards and streaming parser. Fake only
    // the desktop and provider replies. The same semantic correction handles any language.
    private fun journey(
        surface: Surface,
        block: suspend (LiveSessionController, Script, TranscriptReplay) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                val answer = input.conversation?.pendingQuestion?.isNotEmpty() == true
                return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe,
                    intent = if (answer) ConversationIntent.Correct else ConversationIntent.Start)
            }
        }
        lateinit var speech: TranscriptReplay
        val planner = StreamingPlanner(http, preferWebSocket = false, reusePlan = false)
        val live = LiveSessionController(scope, surface, gate, planner, SpeechTranscriber(http),
            prefsProvider = { prefs }, speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } })
        try {
            withTimeout(20_000) {
                live.applyPrefs(prefs)
                while (!live.state.value.helperRunning) delay(5)
                live.startConversation(allowApiPlanning = true)
                while (!live.conversation.state.value.sharing) delay(5)
                block(live, script, speech)
            }
        } finally {
            live.stopService()
            scope.cancel()
            planner.close()
        }
    }

    @Test fun oneHundredAndTwentyProductiveStepsAndIntermittentFailuresComplete() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(3) { script.responses.add("click_el 999") }
            script.responses.add("press right")
            for (index in 1..120) {
                script.verdicts.add(if (index < 120) "progress \"Item $index checked | Check the rest\"" else "done \"complete\"")
                val next = if (index < 120) "press right" else "done \"Checked all items\""
                script.responses.add("progress \"Item $index checked | Check the rest\"\n$next")
            }
            speech.finish("Review every item and advance to the end of the sequence")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Checked all items", live.conversation.state.value.reply)
            assertEquals(120, surface.index)
            assertEquals(124, script.plans.size)
            assertEquals(120, script.checks.size)
            assertTrue("Item 120 initial" in script.plans.last())
            assertTrue("\"confirmedCount\":119" in script.plans.last())
            assertTrue("Item 48 initial" in script.plans[51])
        }
    }

    @Test fun independentVerificationAlsoKeepsAProductivePlanAlive() = runBlocking {
        var index = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { req.body!!.writeTo(this) }.readUtf8()).jsonObject
            val instructions = body.getValue("instructions").jsonPrimitive.content
            val line = when {
                instructions.startsWith("Plan the requested") -> "remember \"Check each item in order\""
                instructions.startsWith("Check the previous") -> if (index == 120) "done \"complete\"" else "done \"verified\""
                index == 120 -> "done \"Finished\""
                else -> "press right"
            }
            val delta = buildJsonObject { put("type", "response.output_text.delta"); put("delta", line) }
            Response.Builder().request(req).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .body("data: $delta\n\ndata: {\"type\":\"response.completed\"}\n\n".toResponseBody()).build()
        }.build()
        val planner = StreamingPlanner(http, preferWebSocket = false, reusePlan = true)
        val progress = PlannerProgress()
        val executor = LiveExecutor(planner, progress)
        var finished = false
        try {
            withTimeout(15_000) {
                for (round in 1..122) {
                    val frame = HelperFrame(activeWindow = "Item $index", jpegB64 = "")
                    val screen = PlannerRequest("Check the sequence", frame, emptyList(), emptyList(), round)
                    var acted = false
                    executor.step(screen, prefs, null, { _, _, _ -> }) { event ->
                        when (event.command) {
                            is LiveCommand.Press -> {
                                executor.recordInput(event, frame, emptyList(), null, null)
                                index++
                                acted = true
                            }
                            is LiveCommand.Done -> finished = true
                            else -> fail("Unexpected proposal")
                        }
                    }
                    assertFalse(executor.finishRound(acted))
                }
            }
            assertTrue(finished)
            assertEquals(120, progress.confirmed)
            assertEquals(242, progress.calls)
        } finally {
            planner.close()
        }
    }

    @Test fun doneWithOneRequestedElementMissingIsRejectedUntilBothAreVisible() {
        val surface = Surface { count -> listOf("No links", "One link visible", "Two links visible")[count] }
        journey(surface) { live, script, speech ->
            script.responses.add("press right")
            script.responses.add("progress \"Both links added | Nothing left\"\ndone \"Finished too soon\"")
            script.verdicts.add("progress \"First link visible | Second link missing\"")
            script.responses.add("press down")
            script.responses.add("done \"Both links visible\"")
            script.verdicts.add("done \"complete\"")
            speech.finish("Connect the two pairs with a link for each pair")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Both links visible", live.conversation.state.value.reply)
            assertEquals(listOf("press:right", "press:down"), surface.base.actions.filter { it.startsWith("press:") })
            assertEquals(2, script.checks.size)
            assertTrue("One link visible" in script.checks.first() && "Two links visible" in script.checks.last())
            val next = script.plans[2]
            assertTrue(next, "First link visible" in next && "Second link missing" in next && "incomplete" in next)
            assertFalse(next, "Both links added" in next || "Finished too soon" in next)
        }
    }

    @Test fun aContradictedReportOnAChangedScreenCannotEnterTheCheckpoint() {
        val surface = Surface { if (it == 0) "List" else "Unrelated panel" }
        journey(surface) { live, script, speech ->
            script.responses.add("press right")
            script.responses.add("progress \"Row checked | No work left\"\ndone \"All set\"")
            script.verdicts.add("say \"failed\"")
            repeat(12) { script.responses.add("wait 50") }
            speech.finish("Check the first row")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val pausedAt = script.plans.size
            script.responses.clear()
            script.responses.add("ask \"Where is the list?\"")
            speech.finish("Continue")
            while (live.conversation.state.value.pendingQuestion != "Where is the list?") delay(5)
            val resumed = script.plans[pausedAt]
            assertTrue(resumed, "\"confirmedCount\":0" in resumed && "\"recentResults\":\"\"" in resumed)
            assertFalse(resumed, "Row checked" in resumed || "No work left" in resumed)
            assertEquals(1, surface.index)
        }
    }

    @Test fun invisibleMoveCannotBeConfirmedOrRepeated() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("move 120 150\ndone \"Moved\"")
            script.responses.add("done \"Moved\"")
            speech.finish("Move the pointer to the first marker")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            assertEquals(1, surface.base.actions.count { it.startsWith("move:") })
            assertEquals(1, script.plans.size)
            assertTrue(script.checks.isEmpty())
            assertNotEquals("Moved", live.conversation.state.value.reply)
        }
    }

    @Test fun noProgressPausesAndAnAnswerResumesOnlyRemainingWorkFromFreshEvidence() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("press right")
            script.verdicts.add("progress \"First item checked | Check the second item\"")
            script.responses.add("progress \"First item checked | Check the second item\"\nwait 50")
            repeat(20) { script.responses.add("wait 50") }
            speech.finish("Check both items in order")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            assertTrue(question, "one action" in question || "één actie" in question)
            assertTrue(question, "continue" in question || "ga door" in question)
            assertTrue(question, "Check the second item" in question)
            assertEquals(1, surface.index)
            assertTrue(script.plans.size in 4..20)
            val pausedAt = script.plans.size
            script.responses.clear()
            surface.context = "refreshed"
            surface.redraw()
            script.responses.add("press down")
            script.responses.add("done \"Both checked\"")
            speech.finish("Continue")
            while (live.conversation.state.value.reply != "Both checked") delay(5)
            val resumed = script.plans[pausedAt]
            assertTrue(resumed, "Check both items in order" in resumed)
            assertTrue(resumed, "First item checked" in resumed && "Check the second item" in resumed)
            assertTrue(resumed, "Item 1 refreshed" in resumed)
            assertEquals(listOf("press:right", "press:down"), surface.base.actions.filter { it.startsWith("press:") })
        }
    }

    @Test fun continueCanVerifyALateResultWithoutSendingTheInputAgain() {
        val surface = Surface().apply { frozen = true }
        journey(surface) { live, script, speech ->
            script.responses.add("press right")
            repeat(15) { script.responses.add("wait 50") }
            speech.finish("Advance to the next item")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val pausedAt = script.plans.size
            script.responses.clear()
            surface.index = 1
            surface.redraw()
            script.responses.add("done \"Next item visible\"")
            script.verdicts.add("done \"complete\"")
            speech.finish("Continue")
            while (live.conversation.state.value.reply != "Next item visible") delay(5)
            val prompt = script.plans[pausedAt]
            assertTrue(prompt, "\"confirmedCount\":0" in prompt && "\"recentResults\":\"\"" in prompt)
            assertTrue(prompt, "\"deliveredButUnverified\":\"press right\"" in prompt)
            assertTrue(prompt, "Item 1 initial" in prompt)
            assertEquals(1, surface.base.actions.count { it == "press:right" })
            assertEquals(ConversationState.ReplyKind.Completed, live.conversation.state.value.replyKind)
        }
    }

    @Test fun unchangedCanvasBlocksADragEvenWhenThePlannerSaysItMoved() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("drag 120 150 280 150\ndone \"Moved\"")
            script.responses.add("done \"Moved\"")
            speech.finish("Move the selected shape to the right of the label")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            assertEquals(1, surface.base.actions.count { it.startsWith("drag:") })
            assertEquals(1, script.plans.size)
            assertTrue(script.checks.isEmpty())
            assertNotEquals("Moved", live.conversation.state.value.reply)
        }
    }

    @Test fun resumingCannotReplayAConfirmedKeystrokeOnTheSameView() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("press a")
            script.verdicts.add("progress \"First marker placed | Place the next marker\"")
            script.responses.add("progress \"First marker placed | Place the next marker\"\nwait 50")
            repeat(12) { script.responses.add("wait 50") }
            speech.finish("Mark the two positions")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            script.responses.clear()
            script.responses.add("press a")
            speech.finish("Carry on from there")
            while (live.conversation.state.value.pendingQuestion.let { it.isBlank() || it == question }) delay(5)
            assertEquals(1, surface.index)
            assertEquals(1, surface.base.actions.count { it == "press:a" })
        }
    }

    @Test fun reportingSuccessOnAnUnchangedViewCannotBuyMoreInputs() {
        val surface = Surface().apply { frozen = true }
        journey(surface) { live, script, speech ->
            repeat(20) { script.responses.add("progress \"Moved | Keep moving\"\npress right") }
            speech.finish("Advance until the marked item appears")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            assertTrue(question, "0 of" in question || "0 van" in question)
            assertEquals(script.plans.size - 1, surface.base.actions.count { it == "press:right" })
            assertTrue(script.plans.size in 4..19)
        }
    }

    @Test fun anOmittedProgressLineTriggersVerificationBeforeAnotherInput() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(8) { script.responses.add("press right") }
            script.responses.add("press enter")
            script.verdicts.add("done \"verified\"")
            script.responses.add("press down")
            script.responses.add("done \"Sequence complete\"")
            speech.finish("Follow the sequence to the last item")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Sequence complete", live.conversation.state.value.reply)
            assertEquals(List(8) { "press:right" } + "press:down", surface.base.actions.filter { it.startsWith("press:") })
            assertTrue("Previous input to verify: \"press right\"" in script.checks.first())
            assertTrue("Item 8 initial" in script.plans[9])
        }
    }

    @Test fun aProductiveInputAtTheStallBoundaryStillGetsChecked() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(7) { script.responses.add("wait 50") }
            script.responses.add("press right")
            script.verdicts.add("progress \"Moved one item | Go down\"")
            script.responses.add("progress \"Moved one item | Go down\"\npress down")
            script.responses.add("done \"Reached the destination\"")
            speech.finish("Move to the destination when it appears")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Reached the destination", live.conversation.state.value.reply)
            assertEquals(2, surface.index)
        }
    }

    @Test fun lastCallChecksThePendingEffectInsteadOfPlanningAnotherInput() = runBlocking {
        val script = Script()
        script.responses.add("press right")
        script.verdicts.add("done \"complete\"")
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val planner = StreamingPlanner(http, preferWebSocket = false, reusePlan = false)
        val progress = PlannerProgress(limit = 2)
        val executor = LiveExecutor(planner, progress)
        val commands = mutableListOf<LiveCommand>()
        try {
            for (index in 1..2) {
                val frame = HelperFrame(activeWindow = "Item $index", jpegB64 = "AA==").asMaskedFixture()
                val request = PlannerRequest("Advance one item", frame, emptyList(), emptyList(), index)
                executor.step(request, prefs, null, { _, _, _ -> }) { event ->
                    commands += event.command
                    if (event.command is LiveCommand.Press) executor.recordInput(event, frame, emptyList(), null, null)
                }
            }
            assertEquals(2, progress.calls)
            assertEquals(1, progress.confirmed)
            assertEquals(1, script.plans.size)
            assertEquals(1, script.checks.size)
            assertTrue(commands.last() is LiveCommand.Done)
        } finally {
            planner.close()
        }
    }

    @Test fun compactRetryCannotExceedTheTaskCallLimit() = runBlocking {
        val script = Script()
        script.responses.add("<full>")
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val planner = StreamingPlanner(http, preferWebSocket = false)
        val progress = PlannerProgress(limit = 1)
        val request = PlannerRequest("Look", HelperFrame(jpegB64 = "AA==").asMaskedFixture(), emptyList(), emptyList(), 1)
        try {
            val failure = runCatching { planner.streamPlan(request, prefs, progress).toList() }.exceptionOrNull()
            assertTrue(failure is PlannerCallLimit)
            assertEquals(1, script.plans.size)
            assertEquals(1, progress.calls)
            assertTrue("1" in progress.pause(request.goal, "", "call_limit", true))
            progress.resume()
            assertThrows(PlannerCallLimit::class.java) { progress.reserve() }
            assertEquals(1, progress.calls)
        } finally {
            planner.close()
        }
    }

    @Test fun newGoalAndRevokedSharingDropTheCheckpoint() {
        val memory = LiveMemory()
        memory.steer("start", "First")
        val progress = memory.task.plannerProgress
        progress.input("press right", LiveCommand.Press("right"), 1)
        progress.verify("Page two", 2, "Review page three")
        progress.pause("First", "", "no_progress", true)
        memory.steer("correct", "Go on")
        assertSame(progress, memory.task.plannerProgress)
        memory.steer("start", "Other")
        assertEquals("", memory.task.plannerProgress.checkpoint())
        memory.task.plannerProgress.pause("Other", "", "no_progress", true)
        memory.clearScreenMemory()
        assertEquals("", memory.task.plannerProgress.checkpoint())
    }
}
