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
        var dropMarks = false
        var annotationFailure: String? = null
        var attempts = 0

        override suspend fun presentAnnotation(mark: LiveOverlayAnnotation): Long? {
            attempts++
            annotationFailure?.let { error(it) }
            return if (dropMarks) null else base.presentAnnotation(mark)
        }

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
        surface: LiveHelper,
        resumeFromObservation: Boolean = false,
        block: suspend (LiveSessionController, Script, TranscriptReplay) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                val answer = input.conversation?.pendingQuestion?.isNotEmpty() == true
                return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe,
                    intent = if (answer) ConversationIntent.Correct else ConversationIntent.Start,
                    resumeFromObservation = answer && resumeFromObservation)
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

    @Test fun aVerifiedExistingResultFinishesWithoutInputOrAnotherRound() {
        val surface = Surface { "Ledger is already visible" }
        journey(surface) { live, script, speech ->
            script.responses.add("done \"Ledger is already visible\"")
            script.verdicts.add("outcomes [[\"verified\",\"Ledger visible in the selected window\"]]")
            speech.finish("Show me the ledger")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Ledger is already visible", live.conversation.state.value.reply)
            assertEquals(ConversationState.ReplyKind.Completed, live.conversation.state.value.replyKind)
            assertEquals(1, script.plans.size)
            assertEquals(1, script.checks.size)
            assertEquals(0, surface.index)
        }
    }

    @Test fun twoEmptyPlansAskForDirectionWithoutEightSilentCalls() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(8) { script.responses.add("unusable") }
            speech.finish("Move to the next item")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            assertEquals(2, script.plans.size)
            assertTrue(live.conversation.state.value.pendingQuestion.endsWith("?"))
            assertTrue(script.checks.isEmpty())
        }
    }

    @Test fun oneHundredAndTwentyProductiveStepsAndIntermittentFailuresComplete() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(3) { script.responses.add("click_el 999") }
            script.responses.add("press right")
            for (index in 1..120) {
                script.stepVerdicts.add("progress \"Item $index checked | Check the rest\"")
                val next = if (index < 120) "press right" else "done \"Checked all items\""
                script.responses.add("progress \"Item $index checked | Check the rest\"\n$next")
            }
            speech.finish("Review every item and advance to the end of the sequence")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Checked all items", live.conversation.state.value.reply)
            assertEquals(120, surface.index)
            assertEquals(124, script.plans.size)
            assertEquals(120, script.stepChecks.size)
            assertEquals(1, script.checks.size)
            assertTrue("Item 120 initial" in script.plans.last())
            assertTrue("\"confirmedCount\":119" in script.plans.last())
            assertTrue("Item 48 initial" in script.plans[51])
        }
    }

    @Test fun directProposalAndFastVerificationOverlapButInputWaitsForTheVerdict() = runBlocking {
        for (allow in listOf(false, true)) {
            val started = java.util.concurrent.CountDownLatch(2)
            val released = java.util.concurrent.atomic.AtomicBoolean()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
                val check = body.getValue("instructions").jsonPrimitive.content.startsWith("Check the previous input only")
                val model = if (check) LivePrefs.DEFAULT_DECISION_MODEL else LivePrefs.DEFAULT_PLANNER_MODEL
                assertEquals(model, body.getValue("model").jsonPrimitive.content)
                started.countDown()
                assertTrue("Both requests must start before either returns",
                    started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val line = if (check) {
                    released.set(true)
                    if (allow) "progress \"Next page visible | Choose a row\"" else "say \"failed\""
                } else "press down"
                val delta = buildJsonObject { put("type", "response.output_text.delta"); put("delta", line) }
                Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                    .body("data: $delta\n\ndata: {\"type\":\"response.completed\"}\n\n".toResponseBody()).build()
            }.build()
            val planner = StreamingPlanner(http, preferWebSocket = false, reusePlan = false)
            val progress = PlannerProgress()
            val executor = LiveExecutor(planner, progress)
            val frame = HelperFrame(activeWindow = "Before", jpegB64 = "AA==").asMaskedFixture()
            val first = PlannerEvent.Command(LiveCommand.Press("right"), "press right", 0)
            executor.recordInput(first, frame, emptyList(), null, null)
            val after = frame.copy(activeWindow = "After")
            val request = PlannerRequest("Choose a row on the next page", after, emptyList(), emptyList(), 2)
            val actions = mutableListOf<LiveCommand>()
            try {
                val retry = executor.step(request, prefs, null, { _, _, _ -> }) { event ->
                    assertTrue(released.get())
                    actions.add(event.command)
                }
                assertEquals(!allow, retry)
                assertEquals(if (allow) listOf(LiveCommand.Press("down")) else emptyList<LiveCommand>(), actions)
                assertEquals(if (allow) 1 else 0, progress.confirmed)
                assertEquals(2, executor.budget.calls)
            } finally { planner.close() }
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
                instructions.startsWith("Check the previous input only") -> "progress \"Item checked | Check the rest\""
                instructions.startsWith("Check the previous") -> "outcomes [[\"verified\",\"Result visible\"]]"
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
                    assertNull(executor.finishRound(acted))
                }
            }
            assertTrue(finished)
            assertEquals(120, progress.confirmed)
            assertEquals(243, executor.budget.calls)
        } finally {
            planner.close()
        }
    }

    @Test fun plannerStoppingAfterTheLeftSideCannotDropTheRightSide() {
        val surface = Surface { count -> listOf("Empty", "Index left", "Index left and ledger right")[count] }
        journey(surface) { live, script, speech ->
            script.responses.add("parts [\"Put the index on the left\",\"and the ledger on the right\"]\npress left")
            script.responses.add("done \"Everything is arranged\"")
            script.verdicts.add("outcomes [[\"verified\",\"Index visible on left\"],[\"pending\",\"Right side empty\"]]")
            script.responses.add("press right")
            script.responses.add("done \"Both sides arranged\"")
            script.verdicts.add("outcomes [[\"verified\",\"Index visible on left\"],[\"verified\",\"Ledger visible on right\"]]")
            speech.finish("Put the index on the left and the ledger on the right")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Both sides arranged", live.conversation.state.value.reply)
            assertEquals(listOf("press:left", "press:right"), surface.base.actions.filter { it.startsWith("press:") })
            val afterFirst = script.plans[2]
            assertTrue(afterFirst, "\"part\":\"Put the index on the left\",\"status\":\"verified\"" in afterFirst)
            assertTrue(afterFirst, "\"part\":\"and the ledger on the right\",\"status\":\"pending\"" in afterFirst)
        }
    }

    @Test fun aBlockedSecondPartIsReportedWithItsReason() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("parts [\"Show the table\",\"and the attachment\"]\npress right")
            script.responses.add("stop")
            script.verdicts.add("outcomes [[\"verified\",\"Table visible\"],[\"blocked\",\"Permission denied\"]]")
            speech.finish("Show the table and the attachment")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            val reply = live.conversation.state.value.reply
            assertTrue(reply, "attachment" in reply && "Permission denied" in reply)
            assertNotEquals(ConversationState.ReplyKind.Completed, live.conversation.state.value.replyKind)
        }
    }

    @Test fun aStrictVerifierChecksTheCorrectedTargetWithoutRequiringPhysicalResultsForSteering() = runBlocking {
        val memory = LiveMemory()
        memory.steer("start", "Show the index")
        val progress = memory.task.plannerProgress
        progress.outcomes.begin("Show the index")
        memory.steer("correct", "No, the other window")
        memory.steer("correct", "Faster")
        progress.pause("Show the index", "", "no_progress", true, PlannerCallBudget())
        val goal = memory.steer("correct", "Continue")!!.instruction
        val script = Script()
        script.responses.add("done \"Index visible there\"")
        // Deliberately return exactly one row. Adding any steering utterance as
        // another requirement must fail this check, even for an already open window.
        script.verdicts.add("outcomes [[\"verified\",\"Index visible in the other window\"]]")
        val planner = StreamingPlanner(OkHttpClient.Builder().addInterceptor(script).build(),
            preferWebSocket = false, reusePlan = false)
        val executor = LiveExecutor(planner, progress)
        progress.resume()
        try {
            val request = PlannerRequest(goal, HelperFrame(jpegB64 = "shown").asMaskedFixture(), emptyList(), emptyList(), 1)
            val sent = mutableListOf<LiveCommand>()
            executor.step(request, prefs, null, { _, _, _ -> }) { sent += it.command }
            assertTrue(executor.completionVerified)
            assertTrue(sent.single() is LiveCommand.Done)
            val prompt = script.checks.single()
            assertTrue("No, the other window" in prompt && "Faster" in prompt && "Continue" in prompt)
            assertEquals(1, progress.outcomes.snapshot().size)
            assertEquals("", progress.outcomes.missing())
        } finally {
            planner.close()
        }
    }

    @Test fun omittedOrMergedClausesCannotBecomeVerified() {
        val parts = TaskOutcomes()
        parts.begin("Put A here and B there")
        assertFalse(parts.split(RequestedParts(listOf("Put A here"))))
        assertTrue(parts.split(RequestedParts(listOf("Put A here", "and B there"))))
        assertFalse(parts.split(RequestedParts(listOf("Put A here and B there"))))
        assertFalse(parts.accept(OutcomeReview(listOf(OutcomeReview.Row("verified", "A here")))))
        assertTrue("B there" in parts.missing())
        val partial = OutcomeReview(listOf(OutcomeReview.Row("verified", "A here"), OutcomeReview.Row("pending", "B missing")))
        assertTrue(parts.accept(partial))
        assertEquals("A here", parts.newEvidence)
        assertTrue(parts.accept(partial))
        assertNull(parts.newEvidence)
        assertTrue("B there" in parts.missing() && "A here" !in parts.missing())
    }

    @Test fun sayingThatItemsWereMarkedWithoutAnyRenderReceiptCannotFinishTheTask() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("say \"Everything is marked\"\ndone \"Marked\"")
            script.verdicts.add("outcomes [[\"blocked\",\"No mark was displayed on either row\"]]")
            speech.finish("Mark the two overdue rows")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            assertTrue(question, "Mark the two overdue rows" in question && "No mark was displayed" in question)
            assertFalse(question, "Everything is marked" in question)
            assertEquals(0, surface.attempts)
            assertTrue(script.checks.single().contains("\"confirmedCount\":0"))
        }
    }

    @Test fun aNewVisibleMarkResetsTheStallBudgetButTheSameReceiptDoesNot() {
        val progress = PlannerProgress()
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false)
        val executor = LiveExecutor(planner, progress)
        try {
            repeat(7) { assertNull(executor.finishRound(false)) }
            progress.markVisible("annotate circle el 4")
            assertNull(executor.finishRound(false))
            repeat(7) {
                progress.markVisible("annotate circle el 4")
                assertNull(executor.finishRound(false))
            }
            assertEquals("no_progress", executor.finishRound(false))
            assertEquals(1, progress.confirmed)
        } finally {
            planner.close()
        }
    }

    @Test fun revokedLeaseDuringAnnotationReobservesInsteadOfAskingWhichItem() {
        val surface = Surface().apply { annotationFailure = "stale turn lease" }
        journey(surface) { live, script, speech ->
            script.responses.add("annotate box 100 100 100 100")
            script.responses.add("ask \"Which window is current?\"")
            speech.finish("Mark the active row")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            assertEquals("Which window is current?", live.conversation.state.value.pendingQuestion)
            assertTrue("stale_target" in script.plans.last())
            assertEquals(1, surface.attempts)
        }
    }

    @Test fun anUnpaintedAnnotationCannotDisappearBehindDone() {
        val surface = Surface().apply { dropMarks = true }
        journey(surface) { live, script, speech ->
            script.responses.add("annotate box 100 100 100 100\ndone \"Marked\"")
            script.responses.add("done \"Everything marked\"")
            speech.finish("Mark the items that need attention")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            assertTrue(question, "mark" in question)
            assertTrue(surface.base.annotations.isEmpty())
            assertEquals(1, surface.attempts)
            assertTrue(script.checks.isEmpty())
            assertTrue("\"confirmedCount\":0" in script.plans[1])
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
            script.verdicts.add("outcomes [[\"verified\",\"Result visible\"]]")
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
            repeat(40) { script.responses.add("wait 50") }
            speech.finish("Check the first row")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val pausedAt = script.plans.size
            script.responses.clear()
            script.stepVerdicts.add("ask \"Where is the list?\"")
            speech.finish("Continue")
            while (live.conversation.state.value.pendingQuestion != "Where is the list?") delay(5)
            assertEquals(pausedAt, script.plans.size)
            val resumed = script.stepChecks.last()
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

    @Test fun boundedWaitPausesAndAnAnswerResumesOnlyRemainingWorkFromFreshEvidence() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("press right")
            script.stepVerdicts.add("progress \"First item checked | Check the second item\"")
            script.responses.add("progress \"First item checked | Check the second item\"\nwait 50")
            repeat(40) { script.responses.add("wait 50") }
            speech.finish("Check both items in order")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            assertTrue(question, "one action" in question || "één actie" in question)
            assertTrue(question, "continue" in question || "ga door" in question)
            assertTrue(question, "Check the second item" in question)
            assertEquals(1, surface.index)
            assertTrue(question, "waiting" in question || "wacht" in question)
            assertTrue(script.plans.size in 10..40)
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
        // The planner finds its target on 0, while the cursor and foreground
        // fallback stay on 1. A checkpoint must keep the resolved task view.
        val monitors = listOf(HelperMonitor(0, primary = true), HelperMonitor(1, x = 1920))
        val surface = Surface(FakeLiveHelper(
            frame = HelperFrame(frameId = 2, foregroundHwnd = 7, activeWindow = "Desk", jpegB64 = "page"),
            monitors = monitors,
            cursorState = HelperCursorInfo(monitorIndex = 1, activeWindowMonitor = 1,
                activeWindow = "Desk", foregroundHwnd = 7, monitors = monitors),
            framesByMonitor = mapOf(1 to HelperFrame(frameId = 1, monitorIndex = 1,
                foregroundHwnd = 7, activeWindow = "Desk", jpegB64 = "note")),
        )).apply { frozen = true }
        journey(surface, resumeFromObservation = true) { live, script, speech ->
            script.responses.add("monitor 0")
            script.responses.add("press right")
            repeat(40) { script.responses.add("wait 50") }
            speech.finish("Advance to the next item")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val pausedAt = script.plans.size
            script.responses.clear()
            surface.index = 1
            surface.redraw()
            script.stepVerdicts.add("progress \"Next item visible | Check completion\"")
            script.responses.add("done \"Next item visible\"")
            speech.finish("Continue")
            while (live.conversation.state.value.reply != "Next item visible") delay(5)
            assertTrue("\"confirmedCount\":1" in script.plans[pausedAt])
            val prompt = script.stepChecks.last()
            assertTrue(prompt, "\"confirmedCount\":0" in prompt && "\"recentResults\":\"\"" in prompt)
            assertTrue(prompt, "\"deliveredButUnverified\":\"press right\"" in prompt)
            assertTrue(prompt, "Item 1 initial" in prompt)
            assertTrue(prompt, "Current screenshot monitor: Monitor 0" in prompt)
            assertTrue(script.plans.drop(1).all { "Current screenshot monitor: Monitor 0" in it })
            assertEquals(1, surface.base.actions.count { it == "press:right" })
            assertEquals(ConversationState.ReplyKind.Completed, live.conversation.state.value.replyKind)
        }
    }

    @Test fun changedPixelsOnResumeCannotAuthorizeRepeatedTypingOrKeys() = runBlocking {
        for ((key, line) in listOf(
            LiveCommand.Press("right") to "press right",
            LiveCommand.TypeText("draft") to "type \"draft\"",
        )) {
            val script = Script()
            val planner = StreamingPlanner(OkHttpClient.Builder().addInterceptor(script).build(), preferWebSocket = false)
            val progress = PlannerProgress()
            progress.input(line, key, 100)
            progress.pause("Fill in the field", "", "no_progress", true, PlannerCallBudget())
            val executor = LiveExecutor(planner, progress)
            progress.resume()
            val frame = HelperFrame(activeWindow = "Unrelated change", jpegB64 = "AA==").asMaskedFixture()
            val request = PlannerRequest("Fill in the field", frame, emptyList(), emptyList(), 1)
            val actions = mutableListOf<LiveCommand>()
            try {
                script.responses.add(line)
                script.stepVerdicts.add("say \"failed\"")
                executor.step(request, prefs, null, { _, _, _ -> }) { actions.add(it.command) }
                assertTrue(actions.single() is LiveCommand.AskUser)
                assertEquals(0, progress.confirmed)
                assertTrue(script.plans.isEmpty())
                assertEquals(1, script.stepChecks.size)
                assertTrue(progress.needsResumeCheck)
                script.stepVerdicts.add("progress \"Field shows the expected result | Next field\"")
                executor.step(request.copy(iteration = 2), prefs, null, { _, _, _ -> }) { fail() }
                assertEquals(1, progress.confirmed)
                assertTrue(script.plans.isEmpty())
                val newer = frame.copy(activeWindow = "Clock changed again")
                executor.step(request.copy(iteration = 3, frame = newer), prefs, null, { _, _, _ -> }) {
                    assertEquals(key, it.command)
                    assertTrue(executor.repeatsCheckpoint(key, key is LiveCommand.Press))
                }
                assertEquals(1, script.plans.size)
            } finally { planner.close() }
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

    @Test fun aDragCorrectionReplansFromFreshEvidenceWithoutRepeatingTheFailedDrag() {
        val surface = Surface()
        val views = listOf(120, 280).map { x ->
            val canvas = java.awt.image.BufferedImage(1280, 720, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val brush = canvas.createGraphics()
            try { brush.fillRect(x, 140, 50, 20) } finally { brush.dispose() }
            val bytes = java.io.ByteArrayOutputStream()
            javax.imageio.ImageIO.write(canvas, "jpg", bytes)
            java.util.Base64.getEncoder().encodeToString(bytes.toByteArray())
        }
        val helper = object : LiveHelper by surface {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                val frame = surface.guardedSnapshot(gen, maxWidth, quality, includeWindows, monitor, crop, leaseSteps, allowHwndChange)
                val moved = surface.base.actions.count { it.startsWith("drag:") } >= 2
                return frame.copy(jpegB64 = views[if (moved) 1 else 0]).asMaskedFixture()
            }
        }
        journey(helper) { live, script, speech ->
            val failedDrag = "drag 120 150 280 150"
            script.responses.add(failedDrag)
            speech.finish("Move the selected shape to the right of the label")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            assertEquals(1, script.plans.size)
            surface.context = "handle now visible"
            surface.redraw()
            script.responses.add(failedDrag)
            script.responses.add("drag 150 150 310 150")
            script.responses.add("done \"Shape moved\"")
            script.verdicts.add("outcomes [[\"verified\",\"Shape to the right of the label\"]]")
            speech.finish("It didn't move. Drag it from the handle")
            while (live.conversation.state.value.reply != "Shape moved") delay(5)
            val fresh = script.plans[1]
            assertTrue(fresh, "handle now visible" in fresh)
            assertTrue(fresh, "$failedDrag (unverified, user replied: It didn't move. Drag it from the handle)" in fresh)
            assertTrue(fresh, "\"confirmedCount\":0" in fresh && "\"recentResults\":\"\"" in fresh)
            assertFalse("Image 1 is before the gesture" in fresh)
            assertTrue("Skipped a repeat" in script.plans[2])
            val drags = surface.base.actions.filter { it.startsWith("drag:") }
            assertEquals(2, drags.size)
            assertNotEquals(drags.first(), drags.last())
            assertEquals(1, script.stepChecks.size)
            assertTrue("Image 1 is before the gesture" in script.checks.single())
        }
    }

    @Test fun aPausedStrokeKeepsItsCheckUntilTheUserAnswersTheMissingViewQuestion() {
        val memory = LiveMemory()
        memory.steer("start", "Extend the line")
        val progress = memory.task.plannerProgress
        val stroke = LiveCommand.Stroke(listOf(10 to 20, 30 to 40))
        progress.input("stroke 10 20 30 40", stroke, 1)
        progress.pause("Extend the line", "", "deadline", true, PlannerCallBudget())
        progress.askedAboutInput()
        memory.steer("correct", "Go on")
        assertTrue(progress.needsResumeCheck && progress.needsGestureView)
        progress.resume()
        progress.askedAboutInput()
        memory.steer("correct", "The line is still short")
        assertFalse(progress.needsResumeCheck)
        assertFalse(progress.needsGestureView)
        assertTrue(progress.wouldRepeat(stroke, 2, false))
        assertTrue("unverified, user replied: The line is still short" in progress.checkpoint())
        assertEquals(0, progress.confirmed)
    }

    @Test fun anAnswerToDidItTakeEffectGetsAFreshReviewWithoutAnotherPress() {
        val surface = Surface().apply { frozen = true }
        journey(surface) { live, script, speech ->
            script.responses.add("press right")
            repeat(40) { script.responses.add("wait 50") }
            speech.finish("Advance to the next item")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val pause = live.conversation.state.value.pendingQuestion
            val pausedAt = script.plans.size
            script.responses.clear()
            script.stepVerdicts.add("say \"failed\"")
            speech.finish("Continue")
            while (live.conversation.state.value.pendingQuestion.let { it.isBlank() || it == pause }) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            assertTrue(question, "Did it take effect?" in question || "Had die het gewenste effect?" in question)
            assertEquals(pausedAt, script.plans.size)
            val checks = script.stepChecks.size
            surface.index = 1
            surface.context = "selection visible"
            surface.redraw()
            script.responses.add("done \"Next item selected\"")
            script.verdicts.add("outcomes [[\"verified\",\"Item 1 visibly selected\"]]")
            speech.finish("Yes, it worked")
            while (live.conversation.state.value.reply != "Next item selected") delay(5)
            assertEquals(checks, script.stepChecks.size)
            for (prompt in listOf(script.plans[pausedAt], script.checks.single())) {
                assertTrue(prompt, "Item 1 selection visible" in prompt)
                assertTrue(prompt, "press right (unverified, user replied: Yes, it worked)" in prompt)
                assertTrue(prompt, "\"confirmedCount\":0" in prompt && "\"recentResults\":\"\"" in prompt)
            }
            assertEquals(1, surface.base.actions.count { it == "press:right" })
            assertEquals(ConversationState.ReplyKind.Completed, live.conversation.state.value.replyKind)
        }
    }

    @Test fun resumingCannotReplayAConfirmedKeystrokeOnTheSameView() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("press a")
            script.stepVerdicts.add("progress \"First marker placed | Place the next marker\"")
            script.responses.add("progress \"First marker placed | Place the next marker\"\nwait 50")
            repeat(40) { script.responses.add("wait 50") }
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

    @Test fun malformedStepCheckCannotAuthorizeTheNextProposalOrTheFollowingRound() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            script.responses.add("press right")
            repeat(2) { script.responses.add("press enter") }
            script.stepVerdicts.add("press down")
            script.stepVerdicts.add("ask \"Which item is selected?\"")
            speech.finish("Choose the next item and confirm")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            assertEquals("Which item is selected?", live.conversation.state.value.pendingQuestion)
            assertEquals(2, script.stepChecks.size)
            assertEquals(listOf("press:right"), surface.base.actions.filter { it.startsWith("press:") })
            script.responses.add("ask \"Can you show the selected item?\"")
            speech.finish("The second item")
            while (live.conversation.state.value.pendingQuestion != "Can you show the selected item?") delay(5)
            assertEquals(2, script.stepChecks.size)
            assertEquals(4, script.plans.size)
            assertTrue("\"confirmedCount\":0" in script.plans.last())
            assertTrue("unverified, user replied: The second item" in script.plans.last())
        }
    }

    @Test fun anOmittedProgressLineTriggersVerificationBeforeAnotherInput() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(8) { script.responses.add("press right") }
            script.responses.add("press enter")
            repeat(7) { script.stepVerdicts.add("progress \"Item advanced | Check the rest\"") }
            script.stepVerdicts.add("say \"failed\"")
            script.responses.add("press down")
            script.responses.add("done \"Sequence complete\"")
            speech.finish("Follow the sequence to the last item")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Sequence complete", live.conversation.state.value.reply)
            assertEquals(List(8) { "press:right" } + "press:down", surface.base.actions.filter { it.startsWith("press:") })
            assertTrue("Previous input to verify: \"press right\"" in script.stepChecks.first())
            assertTrue("Item 8 initial" in script.plans[9])
        }
    }

    @Test fun waitingForALateViewDoesNotSpendTheActionBudget() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(12) { script.responses.add("wait 50") }
            script.responses.add("press right")
            script.responses.add("done \"Item selected\"")
            speech.finish("Select the item once it appears")
            while (live.conversation.state.value.reply.isEmpty()) delay(5)
            assertEquals("Item selected", live.conversation.state.value.reply)
            assertEquals(1, surface.index)
        }
    }

    @Test fun waitsAndStaleRefusalsHaveSeparateBoundsAndPreserveTheStallCount() {
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false)
        try {
            val executor = LiveExecutor(planner)
            repeat(7) { assertNull(executor.finishRound(false)) }
            repeat(2) { assertNull(executor.finishRound(false, staleTarget = true)) }
            repeat(8) { assertNull(executor.finishRound(false, waitMs = 5_000)) }
            assertFalse(executor.needsProof)
            assertEquals("wait_limit", executor.finishRound(false, waitMs = 5_000))
            assertNull(executor.finishRound(false, staleTarget = true))
            assertEquals("no_progress", executor.finishRound(false))
        } finally { planner.close() }
    }

    @Test fun threeNativeTargetRefusalsAskWhichControlToUseWithoutSendingInput() {
        val surface = Surface()
        var rejected = 0
        val helper = object : LiveHelper by surface {
            override suspend fun press(chord: String, gen: Long?) {
                rejected++
                error("stale_target")
            }
        }
        journey(helper) { live, script, speech ->
            repeat(5) { script.responses.add("press down") }
            speech.finish("Select the next row")
            while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            val question = live.conversation.state.value.pendingQuestion
            assertTrue(question, "Which window or control" in question || "Welk venster of onderdeel" in question)
            assertEquals(3, rejected)
            assertEquals(3, script.plans.size)
            assertTrue(script.plans.drop(1).all { "stale_target" in it && "\"confirmedCount\":0" in it })
            assertTrue(surface.base.actions.none { it.startsWith("press:") })
            assertTrue(script.stepChecks.isEmpty())
        }
    }

    @Test fun aProductiveInputAtTheStallBoundaryStillGetsChecked() {
        val surface = Surface()
        journey(surface) { live, script, speech ->
            repeat(7) { script.responses.add("click_el 999") }
            script.responses.add("press right")
            script.stepVerdicts.add("progress \"Moved one item | Go down\"")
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
        script.verdicts.add("outcomes [[\"verified\",\"Result visible\"]]")
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val planner = StreamingPlanner(http, preferWebSocket = false, reusePlan = false)
        val progress = PlannerProgress()
        val executor = LiveExecutor(planner, progress, callLimit = 2)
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
            assertEquals(2, executor.budget.calls)
            assertEquals(1, progress.confirmed)
            assertEquals(1, script.plans.size)
            assertEquals(1, script.checks.size)
            assertTrue(commands.last() is LiveCommand.Done)
        } finally {
            planner.close()
        }
    }

    @Test fun compactRetryCannotExceedTheRunCallLimit() = runBlocking {
        val script = Script()
        script.responses.add("<full>")
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val planner = StreamingPlanner(http, preferWebSocket = false)
        val progress = PlannerProgress()
        val budget = PlannerCallBudget(limit = 1)
        val request = PlannerRequest("Look", HelperFrame(jpegB64 = "AA==").asMaskedFixture(), emptyList(), emptyList(), 1)
        try {
            val failure = runCatching { planner.streamPlan(request, prefs, budget).toList() }.exceptionOrNull()
            assertTrue(failure is PlannerCallLimit)
            assertEquals(1, script.plans.size)
            assertEquals(1, budget.calls)
            assertTrue("1" in progress.pause(request.goal, "", "call_limit", true, budget))
            progress.resume()
            assertThrows(PlannerCallLimit::class.java) { budget.reserve() }
            assertEquals(1, budget.calls)
        } finally {
            planner.close()
        }
    }

    @Test fun threeHundredCallsAcrossCorrectionsKeepEvidenceAndRespectEachRunsLimit() = runBlocking {
        val memory = LiveMemory()
        memory.steer("start", "Extend the outline")
        val progress = memory.task.plannerProgress
        val script = Script()
        val planner = StreamingPlanner(OkHttpClient.Builder().addInterceptor(script).build(),
            preferWebSocket = false, reusePlan = false)
        val frame = HelperFrame(jpegB64 = "AA==").asMaskedFixture()
        var segments = 0
        try {
            repeat(3) { run ->
                val goal = memory.steer("correct", "Refine section $run")!!.instruction
                assertSame(progress, memory.task.plannerProgress)
                val executor = LiveExecutor(planner, progress, callLimit = 100)
                progress.resume()
                assertFalse(executor.atCallLimit)
                // 50 actions, 49 parallel checks, then the reserved final check.
                repeat(50) { script.responses.add("press right") }
                script.verdicts.add("progress \"Section $run visible | Extend the outline\"")
                repeat(51) { index ->
                    val view = frame.copy(activeWindow = "Segments $segments")
                    val request = PlannerRequest(goal, view, emptyList(), emptyList(), index + 1)
                    var acted = false
                    executor.step(request, prefs, null, { _, _, _ -> }) { event ->
                        assertTrue(event.command is LiveCommand.Press)
                        executor.recordInput(event, view, emptyList(), null, null)
                        segments++
                        acted = true
                    }
                    assertNull(executor.finishRound(acted))
                    if (index == 0 && run > 0) assertTrue("Section ${run - 1} visible" in script.plans.last())
                }
                assertEquals(segments, progress.confirmed)
                assertTrue(executor.atCallLimit)
                assertThrows(PlannerCallLimit::class.java) { executor.budget.reserve() }
                val message = executor.pause(goal, "call_limit", true)
                assertTrue(message, "continue" in message || "ga door" in message)
            }
            assertEquals(150, segments)
            assertEquals(300, script.plans.size + script.stepChecks.size + script.checks.size)
        } finally { planner.close() }
    }

    @Test fun newGoalAndRevokedSharingDropTheCheckpoint() {
        val memory = LiveMemory()
        memory.steer("start", "First")
        val progress = memory.task.plannerProgress
        progress.input("press right", LiveCommand.Press("right"), 1)
        progress.verify("Page two", 2, "Review page three")
        progress.pause("First", "", "no_progress", true, PlannerCallBudget())
        memory.steer("correct", "Go on")
        assertSame(progress, memory.task.plannerProgress)
        memory.steer("start", "Other")
        assertEquals("", memory.task.plannerProgress.checkpoint())
        memory.task.plannerProgress.pause("Other", "", "no_progress", true, PlannerCallBudget())
        memory.clearScreenMemory()
        assertEquals("", memory.task.plannerProgress.checkpoint())
    }
}
