package nl.bartvandermeeren.dudan.desktop.live

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class LiveMemoryTest {
    private var time = 0L
    private val recall = ScreenRecall { time }

    @Test fun taskSourceAndNotesSurviveCorrectionsButNeverCrossTasksOrScreenConsent() {
        val memory = LiveMemory()
        memory.steer("start", "Write a summary")
        val first = memory.task
        val page = HelperFrame(activeWindow = "Browser", foregroundHwnd = 1, jpegB64 = "page").asMaskedFixture()
        first.source = page
        assertNull(first.sourceFor(page.copy(jpegB64 = "scrolled")))
        assertEquals("page", first.sourceFor(page.copy(activeWindow = "Notes", jpegB64 = "editor")))
        first.notes = "Opening in April"
        memory.steer("correct", "Include the date")
        assertSame(first, memory.task)
        assertFalse(memory.context().contains("Opening in April"))
        memory.operator("Summary saved")
        memory.steer("start", "Find my calendar")
        val answer = checkNotNull(memory.steer("correct", "The work calendar"))
        assertTrue(answer.instruction.contains("Find my calendar"))
        assertFalse(answer.instruction.contains("Summary saved"))
        first.notes = "late response"
        assertNull(memory.task.source)
        assertEquals("", memory.task.notes)
        memory.task.source = page
        memory.clearScreenMemory()
        assertNull(memory.task.source)
        memory.task.notes = "draft"
        memory.steer("cancel", "")
        assertEquals("", memory.task.notes)
    }

    @Test fun disappearedWarningIsAvailableOnlyAtItsOriginalTime() {
        val normal = byteArrayOf(1)
        val warning = byteArrayOf(2)
        assertTrue(recall.changed(normal))
        time = 1000
        assertTrue(recall.changed(warning))
        warning[0] = 3
        time = 2000
        assertTrue(recall.changed(normal))
        val preview = checkNotNull(recall.at(1))
        preview.jpeg[0] = 4
        assertArrayEquals(byteArrayOf(2), recall.at(1)?.jpeg)
        assertArrayEquals(normal, recall.at(0)?.jpeg)
        assertArrayEquals(normal, recall.at(2)?.jpeg)
        assertNull(recall.at(3))
        assertNull(recall.at(-1))
        assertNull(recall.at(301))
        assertFalse(recall.contains(RecalledFrame(preview.capturedMs, preview.jpeg)))
        recall.clear()
        assertFalse(recall.contains(preview))
        assertNull(recall.at(1))
        assertTrue(recall.changed(normal))
    }

    @Test fun captureGapsStayMissingEvenAfterTheSameScreenReturns() {
        val image = byteArrayOf(1)
        recall.changed(image)
        time = 1600
        assertNotNull(recall.at(0))
        time++
        assertNull(recall.at(0))
        time = 5000
        assertTrue(recall.changed(image))
        assertNull(recall.at(2))
        assertNotNull(recall.at(5))
        time = 6000
        assertFalse(recall.changed(byteArrayOf()))
        assertNull(recall.at(0))
        time = 7000
        assertTrue(recall.changed(image))
        assertNull(recall.at(1))
        time = 8000
        assertFalse(recall.changed(ByteArray(2_000_001)))
        assertNull(recall.at(0))
    }

    @Test fun unchangedScreenSurvivesFiveMinutesWithoutKeepingExpiredPreviews() {
        val image = ByteArray(100_000)
        assertTrue(recall.changed(image))
        val first = checkNotNull(recall.at(0))
        repeat(300) {
            time += 1000
            assertFalse(recall.changed(image))
        }
        assertSame(first, recall.at(300))
        assertEquals(time, recall.at(0)?.capturedMs)
        time++
        assertFalse(recall.contains(first))
        assertNull(recall.at(300))
        assertNotNull(recall.at(0))
        time += 300_000
        assertNull(recall.at(300))
    }

    @Test fun imageAndByteLimitsEvictOldestFirstIncludingRepeatedSamples() {
        repeat(301) {
            time += 500
            assertTrue(recall.changed(byteArrayOf(it.toByte())))
        }
        assertNull(recall.at(150))
        assertNotNull(recall.at(149))
        recall.clear()
        repeat(13) { index ->
            val image = ByteArray(2_000_000).also { it[0] = index.toByte() }
            time += 1000
            assertTrue(recall.changed(image))
            time += 1000
            assertFalse(recall.changed(image))
        }
        assertNull(recall.at(24))
        assertNotNull(recall.at(23))
        assertNotNull(recall.at(0))
    }

    private fun directive(revision: Int, kind: String, text: String = "") =
        """{"revision":$revision,"kind":"$kind","instruction":"$text"}"""

    @Test fun transcriptAndPlannerContextAreBoundedAndCleared() {
        val memory = LiveMemory()
        repeat(26) { memory.add("speaker$it", "$it") }
        memory.add("speaker25", "x".repeat(500))
        memory.add("speaker25", " end")
        assertEquals(LiveMemory.MAX_TURNS, memory.recent().size)
        assertEquals("speaker2: 2", memory.recent().first())
        assertEquals("speaker25: " + "x".repeat(416) + " end", memory.recent().last())
        memory.goal("g".repeat(1000))
        memory.operator("o".repeat(500))
        val context = Json.parseToJsonElement(memory.context()).jsonObject
        assertEquals(800, context.getValue("goal").jsonPrimitive.content.length)
        assertEquals(240, context.getValue("operator").jsonPrimitive.content.length)
        assertEquals("Prior steps (context only): " + "o".repeat(140) + " | " + "s".repeat(120),
            memory.plannerContext("s".repeat(500)))
        memory.clear()
        assertTrue(memory.recent().isEmpty())
        assertEquals(LiveMemory().apply { invalidate() }.context(), memory.context())
    }

    @Test fun correctionPreservesUnfinishedGoalAndProgressUntilCancelled() {
        val memory = LiveMemory()
        val start = directive(0, "start", "prepare report")
        assertEquals(Steering("start", "prepare report"), memory.accept(start))
        assertNull(memory.accept(start))
        memory.operator("opened draft")
        assertNull(memory.accept(directive(1, "question", "finished?")))
        val correct = directive(1, "correct", "use Dutch")
        val change = checkNotNull(memory.accept(correct))
        assertEquals("correct", change.kind)
        assertTrue(change.instruction.contains("prepare report"))
        assertTrue(change.instruction.contains("opened draft"))
        assertTrue(change.instruction.contains("use Dutch"))
        assertTrue(memory.context().contains("use Dutch"))
        assertNull(memory.accept(correct))
        assertEquals(Steering("cancel", ""), memory.accept(directive(2, "cancel")))
        assertFalse(memory.context().contains("use Dutch"))
        assertFalse(memory.context().contains("prepare report"))
    }

    // Regression for the 18 December one-shot run: after a takeover, every new task was
    // merged into the stopped Dom Tower goal as "Keep unfinished parts of".
    @Test fun stoppedGoalBecomesContextAndNewInstructionsNeverMergeIntoIt() {
        val memory = LiveMemory()
        memory.steer("start", "Open the Dom Tower article")
        memory.add("user", "\nOpen the Dom Tower article")
        memory.steer("correct", "Then highlight how tall the tower is")
        memory.add("user", "\nThen highlight how tall the tower is")
        memory.task.recordInput("press ctrl+l")
        memory.task.beginInput("click 586 345 \"Dom Tower link\"")

        memory.pause()

        assertFalse(memory.hasGoal())
        val context = Json.parseToJsonElement(memory.context()).jsonObject
        assertEquals("", context.getValue("goal").jsonPrimitive.content)
        assertEquals("", context.getValue("correction").jsonPrimitive.content)
        assertEquals("Idle", context.getValue("operator").jsonPrimitive.content)
        val paused = context.getValue("paused_goal").jsonPrimitive.content
        for (part in listOf("Dom Tower article", "highlight", "press ctrl+l", "interrupted, outcome unknown")) {
            assertTrue("$part missing from $paused", paused.contains(part))
        }
        assertTrue(memory.plannerContext("").contains("not the current goal"))
        assertEquals("", memory.task.progress())
        assertTrue(memory.recent().last().startsWith("Dudan: \nStopped by the user before finishing"))

        // The next instruction stands alone and the planner sees only what was said for it.
        val next = checkNotNull(memory.steer("start", "Open the Python tutorial"))
        memory.add("user", "\nOpen the Python tutorial")
        assertEquals("Open the Python tutorial", next.instruction)
        assertEquals(listOf("user: \nOpen the Python tutorial"), memory.recentForGoal())
        assertTrue(memory.recent().any { it.contains("Dom Tower") })
        memory.add("user", "\nand zoom in")
        assertEquals(listOf("user: \nOpen the Python tutorial\nand zoom in"), memory.recentForGoal())

        // A correction after a normal finish still refines the finished goal.
        memory.operator("Opened the tutorial")
        val refined = checkNotNull(memory.steer("correct", "No, the other window"))
        assertTrue(refined.instruction.startsWith("Keep unfinished parts of: Open the Python tutorial"))

        // Confirmed input replaces its uncertain marker.
        memory.task.beginInput("press enter")
        memory.task.finishInput("press enter")
        assertEquals("press enter", memory.task.progress())

        memory.steer("cancel", "")
        assertFalse(memory.context().contains("Dom Tower"))
        assertFalse(memory.plannerContext("").contains("not the current goal"))
    }

    @Test fun successiveRefinementsSurviveAnIndependentHandoff() {
        val memory = LiveMemory()
        memory.accept(directive(0, "start", "prepare report"))
        memory.accept(directive(1, "correct", "use Dutch"))
        memory.accept(directive(2, "handoff", "investigate the deployment"))
        val change = checkNotNull(memory.accept(directive(3, "correct", "include a summary")))
        for (requirement in listOf("prepare report", "use Dutch", "include a summary")) {
            assertTrue(change.instruction.contains(requirement))
            assertTrue(memory.context().contains(requirement))
        }
        memory.accept(directive(4, "start", "open calendar"))
        assertFalse(memory.context().contains("use Dutch"))
    }

    @Test fun invalidAndLateDirectivesCannotConsumeTheCurrentRevision() {
        val memory = LiveMemory()
        memory.invalidate()
        assertNull(memory.accept(directive(0, "start", "old task")))
        memory.clear()
        assertNull(memory.accept(directive(1, "cancel")))
        assertNull(memory.accept("bad json"))
        assertNull(memory.accept("""{"revision":"2","kind":"start","instruction":"go"}"""))
        assertNull(memory.accept("""{"revision":2,"kind":"start","instruction":true}"""))
        assertNull(memory.accept(directive(2, "start", "  ")))
        assertNull(memory.accept(directive(2, "start", "x".repeat(2001))))
        val handoff = directive(2, "handoff", "draft")
        assertEquals(Steering("handoff", "draft"), memory.accept(handoff))
        assertNull(memory.accept(handoff))
    }

    @Test fun navigationLocationStackAndSeparateScreenVsConversationClearing() {
        val screenRecall = ScreenRecall { time }
        screenRecall.changed(byteArrayOf(1, 2, 3))
        val memory = LiveMemory().apply { bindScreenRecall(screenRecall) }

        memory.recordLocation("Issue #42 - GitHub", "zen.exe", hwnd = 101L, urlHint = "https://github.com/org/repo/issues/42", timestampMs = 1000L)
        memory.recordLocation("Excalidraw - Architecture", "zen.exe", hwnd = 102L, urlHint = "https://excalidraw.com", timestampMs = 2000L)
        // Duplicate top location updates timestamp without duplicating stack entry.
        memory.recordLocation("Excalidraw - Architecture", "zen.exe", hwnd = 102L, urlHint = "https://excalidraw.com", timestampMs = 2500L)
        assertEquals(2, memory.visitedLocations().size)
        assertEquals(2500L, memory.visitedLocations().last().timestampMs)

        assertEquals("Issue #42 - GitHub", memory.previousLocation(excludingTitle = "Excalidraw - Architecture")?.windowTitle)
        assertEquals("Issue #42 - GitHub", memory.previousLocation()?.windowTitle)
        assertEquals("https://github.com/org/repo/issues/42", memory.findLocation("issue")?.urlHint)

        // Rolling summary persists decisions, open tasks, references, and active Clark threads.
        memory.add("user", "Keep the proposal as a draft")
        memory.recordDecision("Keep proposal as a draft")
        memory.recordOpenTask("Review PR #12")
        memory.recordReference("Deployment #42")
        memory.recordActiveThread("thr_1", "Investigate deployment failure")
        memory.goal("Move box left")
        memory.operator("Dragged box")

        assertTrue(memory.workingSummary().contains("Keep proposal as a draft"))
        assertTrue(memory.workingSummary().contains("thr_1:Investigate deployment failure"))

        // Stopping screen share clears screen frames & desktop state WITHOUT wiping conversational decisions!
        memory.clearScreenMemory()
        assertNull(screenRecall.at(0))
        assertTrue(memory.visitedLocations().isEmpty())
        val ctxAfterScreenClear = Json.parseToJsonElement(memory.context()).jsonObject
        assertEquals("", ctxAfterScreenClear.getValue("goal").jsonPrimitive.content)
        assertEquals("Idle", ctxAfterScreenClear.getValue("operator").jsonPrimitive.content)
        assertEquals(listOf("user: Keep the proposal as a draft"), memory.recent())
        assertTrue(memory.workingSummary().contains("Keep proposal as a draft"))
        assertTrue(memory.workingSummary().contains("Review PR #12"))
        assertTrue(memory.workingSummary().contains("thr_1:Investigate deployment failure"))

        // Completing a task removes it from open tasks; clearConversation wipes conversation state cleanly.
        memory.completeOpenTask("Review PR #12")
        assertFalse(memory.workingSummary().contains("Review PR #12"))
        memory.clearConversation()
        assertTrue(memory.recent().isEmpty())
        assertEquals("", memory.workingSummary())
    }

    @Test fun outboundAnchorsAreScopedToTheCurrentWindowAndDocument() {
        val memory = LiveMemory()
        val frame = HelperFrame(activeWindow = "Earlier draft", foregroundHwnd = 27, imageWidth = 80, imageHeight = 80)
        memory.recordAnchor(memory.task, frame, HelperRect(1, 2, 3, 4), "Review text")
        memory.recordLocation("Background draft", hwnd = 28)
        memory.recordLocation(frame.activeWindow, hwnd = frame.foregroundHwnd)
        assertFalse("Background draft" in memory.plannerContext("", frame))
        assertFalse("Earlier draft" in memory.plannerContext("", frame.copy(activeWindow = "Another draft")))
        assertTrue("Review text" in memory.plannerContext("", frame))
        assertFalse("Review text" in memory.plannerContext("", frame.copy(foregroundHwnd = 28)))
        assertFalse("Review text" in memory.plannerContext("", frame.copy(activeWindow = "Another draft")))
        assertFalse("Review text" in memory.context(includeLocations = false))
    }

    @Test fun steeringAndConfirmedControlsSurviveRollOffWithoutCarryingScreenAnchorsAcrossConsent() {
        val memory = LiveMemory()
        val view = HelperFrame(activeWindow = "Orchard", monitorIndex = 2, jpegB64 = "private-pixels")
        val button = HelperUiElement(77, "Harvest", "button", centerX = 155, centerY = 91)
        memory.steer("start", "Prepare the chart")
        memory.rememberQuestion("Which year should I include?")
        assertTrue(memory.workingSummary().contains("Which year"))
        memory.steer("correct", "Only the last complete year")
        assertFalse(memory.workingSummary().contains("Which year"))
        memory.recordVisualTarget(memory.task, view, LiveCommand.ClickElement(77), listOf(button))
        memory.recordAnchor(memory.task, view, HelperRect(4, 8, 24, 48))
        memory.recordActiveThread("topic", "Crop yields")
        memory.recordOpenTask("Choose a reviewer")
        memory.steer("start", "Check the totals")
        repeat(40) {
            memory.add("user", "Check row $it")
            memory.add("Dudan", "Looked at row $it")
        }
        val summary = memory.plannerContext("")
        for (detail in listOf("Only the last complete year", "Harvest", "Orchard", "M2 4,8 24x48", "topic:Crop yields", "Choose a reviewer")) {
            assertTrue("Missing $detail from $summary", detail in summary)
        }
        assertFalse(summary.contains("private-pixels"))
        val oldTask = memory.task
        memory.clearScreenMemory()
        memory.recordVisualTarget(oldTask, view, LiveCommand.ClickElement(77), listOf(button))
        assertFalse(memory.workingSummary().contains("Orchard"))
        assertFalse(memory.context().contains("Harvest"))
        assertTrue(memory.context().contains("Crop yields"))
        memory.clear()
        assertTrue(memory.workingSummary().isBlank())
    }

    @Test fun anHourOfChangingTasksKeepsEveryCategoryAndAFlatPlannerPrompt() {
        val memory = LiveMemory()
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false)
        val view = HelperFrame(activeWindow = "Chart", jpegB64 = "local-only")
        val sizes = mutableListOf<Int>()
        // One exchange every five seconds. Fixed width labels isolate growth from input length.
        repeat(720) { turn ->
            val id = turn.toString().padStart(3, '0')
            val goal = "Check column $id"
            memory.steer("start", goal)
            memory.add("user", goal)
            memory.steer("correct", "Keep draft $id")
            memory.add("user", "\nKeep draft $id")
            memory.recordDecision("Choice $id " + "x".repeat(145))
            memory.recordOpenTask("Review $id")
            memory.recordReference("Range $id")
            memory.recordAnchor(memory.task, view, HelperRect(15, 20, 90, 80), "Series $id")
            memory.recordLocation("Sheet $id")
            memory.recordActiveThread("work-$id", "Verify data $id")
            memory.add("Dudan", "Checked column $id")
            val summary = memory.plannerContext("Running") + "\nRecent conversation for reference only: " +
                memory.recentForGoal().takeLast(5).joinToString("\n")
            val request = PlannerRequest(goal, view, emptyList(), emptyList(), 1, sessionSummary = summary)
            val prompt = StreamingPlanner.SYSTEM_INSTRUCTIONS + planner.buildUserContext(request)
            sizes += prompt.toByteArray().size
            assertFalse("local-only" in prompt)
            for (item in listOf("Choice $id", "Review $id", "Range $id", "Series $id", "Sheet $id", "work-$id")) {
                assertTrue(item in summary)
            }
        }
        assertEquals(1, sizes.drop(12).distinct().size)
        println("Vision planner text bytes at turns 1/120/360/720: " + listOf(0, 119, 359, 719).map { sizes[it] })
        planner.close()
    }

    @Test fun terraDefaultPriorityApiKeyAuthAndAdaptiveReasoning() {
        assertEquals("gpt-6.1-terra", LivePrefs.DEFAULT_PLANNER_MODEL)
        assertEquals("gpt-6.1-terra", LivePrefs().plannerModel)

        // Only a stall raises automatic Terra effort.
        assertEquals("none", StreamingPlanner.resolveReasoningEffort("gpt-6.1-terra", "auto", stalled = false))
        assertEquals("low", StreamingPlanner.resolveReasoningEffort("gpt-6.1-terra", "auto", stalled = true))
        assertEquals("low", StreamingPlanner.resolveReasoningEffort("gpt-6.3-astra", "auto", stalled = false))
        assertEquals("medium", StreamingPlanner.resolveReasoningEffort("gpt-6.1-terra", "medium", stalled = false))

        val chatGpt = ChatGptAuth(
            clientId = "app_1",
            accessToken = "oauth_chatgpt_token",
            expiresAtMs = System.currentTimeMillis() + 3_600_000L,
            scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
        )
        // Official OpenAI + priority tier + API key configured -> prefer API key so tier=fast works (no OAuth downgrade).
        val priorityBoth = LivePrefs(
            chatGpt = chatGpt,
            openAiApiKey = "sk-priority-key",
            plannerBaseUrl = "https://api.openai.com/v1",
            plannerServiceTier = "priority",
        )
        assertTrue(StreamingPlanner.shouldPreferApiKeyForPriority(priorityBoth))
        assertEquals("sk-priority-key", StreamingPlanner.resolveDefaultBearerToken(priorityBoth))
        assertEquals("sk-priority-key", StreamingPlanner.resolveDefaultBearerToken(priorityBoth.copy(plannerServiceTier = "fast")))

        // No API key -> fall back to ChatGPT OAuth token.
        val oauthOnly = priorityBoth.copy(openAiApiKey = "")
        assertFalse(StreamingPlanner.shouldPreferApiKeyForPriority(oauthOnly))
        assertEquals("oauth_chatgpt_token", StreamingPlanner.resolveDefaultBearerToken(oauthOnly))

        // Non-priority tier -> prefer ChatGPT OAuth token when signed in.
        val defaultTier = priorityBoth.copy(plannerServiceTier = "default")
        assertFalse(StreamingPlanner.shouldPreferApiKeyForPriority(defaultTier))
        assertEquals("oauth_chatgpt_token", StreamingPlanner.resolveDefaultBearerToken(defaultTier))

        // Non-OpenAI origin -> never leak ChatGPT OAuth token.
        val customOrigin = priorityBoth.copy(plannerBaseUrl = "https://openrouter.ai/api/v1", plannerServiceTier = "default")
        assertEquals("sk-priority-key", StreamingPlanner.resolveDefaultBearerToken(customOrigin))
    }

    @Test fun firstPlanDoesNotQueueBehindTheWebSocketHandshake() = runBlocking {
        val server = MockWebServer()
        val warming = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Upgrade") != null) {
                    warming.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(503)
                }
                return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"type\":\"response.output_text.delta\",\"delta\":\"done \\\"Ready\\\"\\n\"}\n\n" +
                        "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n",
                )
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val planner = StreamingPlanner(http = OkHttpClient(), preferWebSocket = true)
        val prefs = LivePrefs(enabled = true, openAiApiKey = "test", plannerBaseUrl = server.url("/v1").toString())
        val handshake = async { planner.prewarm(prefs) }
        try {
            withTimeout(3_000) { warming.await() }
            val request = PlannerRequest("look", HelperFrame(jpegB64 = "AA==").asMaskedFixture(), emptyList(), emptyList(), 1)
            val events = withTimeout(1_500) { planner.streamPlan(request, prefs).toList() }
            assertFalse(handshake.isCompleted)
            assertEquals("sse", events.filterIsInstance<PlannerEvent.Complete>().single().transport)
            assertEquals(2, server.requestCount)
        } finally {
            release.countDown()
            handshake.join()
            planner.close()
            server.shutdown()
        }
    }

    @Test fun prewarmedWebSocketSurvivesCancellationWithResponseCancelAndSendsUiaAndVisualContext() = runBlocking {
        val server = MockWebServer()
        val upgrades = AtomicInteger(0)
        val received = CopyOnWriteArrayList<String>()
        val cancelReceived = CompletableDeferred<Unit>()
        val turn1Started = CompletableDeferred<Unit>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Upgrade")?.equals("websocket", ignoreCase = true) == true) {
                    upgrades.incrementAndGet()
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            received.add(text)
                            val obj = Json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]?.jsonPrimitive?.contentOrNull
                            if (type == "response.cancel") {
                                // Send one stale in-flight delta from resp_1 before response.cancelled to verify draining!
                                webSocket.send("""{"type":"response.output_text.delta","response_id":"resp_1","delta":"click 10 10 \"Stale\"\n"}""")
                                webSocket.send("""{"type":"response.cancelled","response":{"id":"resp_1"}}""")
                                cancelReceived.complete(Unit)
                                return
                            }
                            if (type == "response.create") {
                                val createCount = received.count { it.contains("\"response.create\"") }
                                if (createCount == 1) {
                                    webSocket.send("""{"type":"response.created","response":{"id":"resp_1"}}""")
                                    webSocket.send("""{"type":"response.output_text.delta","response_id":"resp_1","delta":"click_el 4 \"Address bar\"\n"}""")
                                    turn1Started.complete(Unit)
                                    // Leave resp_1 open until cancelled!
                                } else {
                                    webSocket.send("""{"type":"response.created","response":{"id":"resp_2"}}""")
                                    webSocket.send("""{"type":"response.output_text.delta","response_id":"resp_2","delta":"launch \"https://github.com\"\ndone \"Opened\"\n"}""")
                                    webSocket.send("""{"type":"response.completed","response":{"id":"resp_2","status":"completed","service_tier":"priority","usage":{"input_tokens":1000,"output_tokens":40,"input_tokens_details":{"cached_tokens":600}}}}""")
                                }
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                }
                return MockResponse().setResponseCode(404)
            }
        }

        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val planner = StreamingPlanner(http = http, preferWebSocket = true)
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-terra-fast",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                plannerServiceTier = "priority",
            )

            // 1. Pre-warm opens one persistent WS before any voice command.
            assertTrue(planner.prewarm(prefs))
            assertTrue(planner.isWebSocketWarm)
            assertEquals(1, upgrades.get())

            val frame = HelperFrame(imageWidth = 1280, imageHeight = 720, screenWidth = 1920, screenHeight = 1080, jpegB64 = "AA==").asMaskedFixture()
            val req1 = PlannerRequest(
                goal = "open marktplaats",
                frame = frame,
                windows = emptyList(),
                history = emptyList(),
                iteration = 1,
                uiElements = listOf(UiElementSummary(4, "Address bar", "Edit", 100, 40, 600, 28, 400, 54, focused = true)),
                visualSummary = "Screen stayed idle; 2s gap missing.",
                activeRules = listOf("Whenever I say next, open next unread"),
                imageDetail = "low",
            )

            // 2. Cancel Turn 1 mid-stream: sends response.cancel WITHOUT tearing down the warm socket!
            val firstCmd = CompletableDeferred<LiveCommand>()
            val job1 = launch {
                planner.streamPlan(req1, prefs).collect { ev ->
                    if (ev is PlannerEvent.Command) firstCmd.complete(ev.command)
                }
            }
            assertEquals(LiveCommand.ClickElement(4, label = "Address bar"), withTimeout(3_000L) { firstCmd.await() })
            turn1Started.await()
            job1.cancelAndJoin()
            withTimeout(2_000L) { cancelReceived.await() }
            assertTrue("WebSocket must stay warm across mid-stream cancellation", planner.isWebSocketWarm)

            // 3. Turn 2 (healthy progress) reuses the EXACT SAME WS and never sees stale Turn 1 commands!
            val req2 = req1.copy(goal = "open github instead", iteration = 2, imageDetail = "auto")
            val turn2Events = planner.streamPlan(req2, prefs).toList()
            planner.close()

            assertEquals("Prewarm + cancelled turn 1 + turn 2 must use ONE WebSocket", 1, upgrades.get())

            val createPayloads = received.map { Json.parseToJsonElement(it).jsonObject }
                .filter { it["type"]?.jsonPrimitive?.contentOrNull == "response.create" }
            assertEquals(2, createPayloads.size)

            val p1 = createPayloads[0]
            assertEquals("gpt-6.1-terra", p1["model"]!!.jsonPrimitive.content)
            assertEquals("none", p1["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
            assertEquals("priority", p1["service_tier"]!!.jsonPrimitive.content)
            val content1 = p1["input"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
            assertEquals(listOf("input_text", "input_text", "input_image"),
                content1.map { it.jsonObject.getValue("type").jsonPrimitive.content })
            val text1 = content1[0].jsonObject["text"]!!.jsonPrimitive.content
            val latest = content1[1].jsonObject["text"]!!.jsonPrimitive.content
            assertFalse(text1.contains("Address bar"))
            assertTrue(latest.contains("[4] Edit \"Address bar\""))
            assertTrue(latest.contains("2s gap missing"))
            assertTrue(text1.contains("Whenever I say next"))
            assertEquals("low", content1.last().jsonObject["detail"]!!.jsonPrimitive.content)

            val p2 = createPayloads[1]
            assertEquals("none", p2["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
            val content2 = p2["input"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
            assertEquals("auto", content2.last().jsonObject["detail"]!!.jsonPrimitive.content)

            val cmds2 = turn2Events.filterIsInstance<PlannerEvent.Command>().map { it.command }
            assertEquals(listOf(LiveCommand.LaunchApp("https://github.com"), LiveCommand.Done("Opened")), cmds2)
            val complete2 = turn2Events.filterIsInstance<PlannerEvent.Complete>().single()
            assertEquals("ws", complete2.transport)
            assertEquals(1000L, complete2.inputTokens)
            assertEquals(40L, complete2.outputTokens)
            assertEquals(600L, complete2.cachedInputTokens)
        } finally {
            server.shutdown()
        }
    }

    @Test fun quotedPayloadsRespectEscapesAndNeverConsumeFollowingCommandsAfterASuffix() {
        assertTrue(CommandDslParser.awaitingClosingQuote("type \"The sign said \\\"hello\\\""))
        assertFalse(CommandDslParser.awaitingClosingQuote("type \"The sign said \\\"hello\\\"\""))
        assertFalse(CommandDslParser.awaitingClosingQuote("type 's middags"))
        assertTrue(runCatching { CommandDslParser.awaitingClosingQuote("type \"Hello\" # trailing text") }.isFailure)
    }

    @Test fun dslParserParsesNewUiAnnotationTileAndLaunchCommandsAndGuardsKeywords() {
        assertEquals(
            LiveCommand.ClickElement(4, "left", 1, "Address bar", risky = false),
            CommandDslParser.parseLine("""click_el 4 "Address bar""""),
        )
        assertEquals(
            LiveCommand.ClickElement(7, "left", 2, "Report.docx", risky = false),
            CommandDslParser.parseLine("""double_click_el 7 "Report.docx""""),
        )
        assertEquals(
            LiveCommand.ClickElement(9, "right", 1, "Delete item", risky = true),
            CommandDslParser.parseLine("""right_click_el 9 "Delete item""""),
        )
        assertEquals(
            LiveCommand.ClickElement(12, "left", 1, "OK", risky = true),
            CommandDslParser.parseLine("""confirm click_el 12 "OK""""),
        )
        assertEquals(
            LiveCommand.Annotate("circle", 100, 200, 80, 40, "Blocking PR", "#FF3B30"),
            CommandDslParser.parseLine("""annotate circle 100 200 80 40 "Blocking PR" #FF3B30"""),
        )
        assertEquals(
            LiveCommand.Annotate("box", 10, 20, 300, 120, "Diff"),
            CommandDslParser.parseLine("""annotate box 10 20 300 120 "Diff""""),
        )
        assertEquals(
            LiveCommand.Annotate("arrow", 420, 180, 0, 0, "Click here"),
            CommandDslParser.parseLine("""annotate arrow 420 180 "Click here""""),
        )
        assertEquals(
            LiveCommand.Annotate("callout", 500, 90, 0, 0, "Check migration"),
            CommandDslParser.parseLine("""annotate callout 500 90 "Check migration""""),
        )
        assertEquals(LiveCommand.ClearAnnotations, CommandDslParser.parseLine("clear_annotations"))
        assertEquals(LiveCommand.ArrangeWindow("left"), CommandDslParser.parseLine("tile left"))
        assertEquals(LiveCommand.ArrangeWindow("right", "T3 Code"), CommandDslParser.parseLine("""tile right "T3 Code""""))
        assertEquals(LiveCommand.ArrangeWindow("left", "T3 Code"), CommandDslParser.parseLine("tile left T3 Code"))
        assertEquals(LiveCommand.ArrangeWindow("left", "GitHub", 1), CommandDslParser.parseLine("""tile left "GitHub" 1"""))
        assertEquals(LiveCommand.ArrangeWindow("max"), CommandDslParser.parseLine("tile maximize"))
        assertEquals(LiveCommand.ArrangeWindow("min"), CommandDslParser.parseLine("tile min"))
        assertEquals(LiveCommand.ArrangeWindow("restore"), CommandDslParser.parseLine("tile restore"))
        assertEquals(LiveCommand.LaunchApp("https://github.com"), CommandDslParser.parseLine("launch https://github.com"))
        assertEquals(LiveCommand.LaunchApp("Excalidraw"), CommandDslParser.parseLine("""launch "Excalidraw""""))

        // Keyword risk detection covers English + Dutch without false positives on benign words.
        for (risky in listOf("Send", "Delete", "Remove", "Pay", "Purchase", "Buy", "Checkout", "Publish", "Deploy", "Merge", "Transfer", "Grant", "Revoke", "Approve", "Confirm order", "Format drive C:", "Verstuur", "Verzend", "Verwijder", "Betaal", "Koop", "Publiceer")) {
            assertTrue("Expected '$risky' to be risky", CommandDslParser.isRiskyLabel(risky))
        }
        for (safe in listOf("Search box", "Information", "Emergency exit", "Save draft", "TXT format", "Format cells", "aantal bestellingen", "payload", "koophuis", "Next tab", "Open Excalidraw")) {
            assertFalse("Expected '$safe' NOT to be risky", CommandDslParser.isRiskyLabel(safe))
        }
    }

    @Test fun liveApprovalsEliminateFalseFrictionAndDetectVisualOrRecipientChanges() = runBlocking {
        // Safe actions must NEVER pop an approval dialog.
        assertFalse(requiresLiveApproval(LiveCommand.Press("enter"), ActionRisk.Safe, "Zen Browser"))
        assertFalse(requiresLiveApproval(LiveCommand.Press("space"), ActionRisk.Safe, "YouTube - Zen"))
        assertFalse(requiresLiveApproval(LiveCommand.Drag(100, 100, 240, 100), ActionRisk.Safe, "Excalidraw"))
        assertFalse(requiresLiveApproval(LiveCommand.TypeText("Line 1\nLine 2"), ActionRisk.Safe, "Proposal.docx"))
        assertFalse(requiresLiveApproval(LiveCommand.Click(320, 180, label = ""), ActionRisk.Safe, "Zen Browser"))
        assertFalse(requiresLiveApproval(LiveCommand.Click(320, 180, label = "Search box"), ActionRisk.Safe, "Zen Browser"))
        assertFalse(requiresLiveApproval(LiveCommand.ClickElement(4, label = "Open issue"), ActionRisk.Safe, "GitHub"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("ctrl+enter"), ActionRisk.Safe, "Unknown editor"))

        // Genuinely sensitive / irreversible actions ALWAYS require explicit approval.
        assertTrue(requiresLiveApproval(LiveCommand.Click(320, 180, label = "Send email"), ActionRisk.Safe, "Outlook"))
        assertTrue(requiresLiveApproval(LiveCommand.Click(320, 180, label = "Delete branch"), ActionRisk.Safe, "GitHub"))
        assertTrue(requiresLiveApproval(LiveCommand.Click(320, 180, label = "Pay €49"), ActionRisk.Safe, "Checkout"))
        assertTrue(requiresLiveApproval(LiveCommand.Click(320, 180, label = "Merge pull request"), ActionRisk.Safe, "GitHub"))
        assertTrue(requiresLiveApproval(LiveCommand.ClickElement(8, label = "Verstuur"), ActionRisk.Safe, "Outlook"))
        assertTrue(requiresLiveApproval(LiveCommand.Click(320, 180, label = "OK", risky = true), ActionRisk.Safe, "Any"))
        assertTrue(requiresLiveApproval(LiveCommand.Click(320, 180, label = "OK"), ActionRisk.Irreversible, "Any"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("alt+f4"), ActionRisk.Safe, "Proposal.docx"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("shift+delete"), ActionRisk.Safe, "Explorer"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("ctrl+enter"), ActionRisk.Safe, "Draft - Outlook"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("ctrl+enter"), ActionRisk.Safe, "Slack - #general"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("ctrl+enter"), ActionRisk.Safe, ""))

        // Visual target stability: blinking caret & taskbar clock tick pass, major scene / window / recipient shifts fail.
        fun renderJpeg(draw: (java.awt.Graphics2D) -> Unit): String {
            val img = BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.color = Color(245, 246, 248)
            g.fillRect(0, 0, 640, 360)
            g.color = Color(30, 34, 42)
            g.fillRect(40, 40, 560, 240)
            draw(g)
            g.dispose()
            val out = ByteArrayOutputStream()
            ImageIO.write(img, "jpg", out)
            return Base64.getEncoder().encodeToString(out.toByteArray())
        }

        val baseJpeg = renderJpeg {}
        val cursorBlinkJpeg = renderJpeg { g ->
            g.color = Color.WHITE
            g.fillRect(120, 110, 2, 18) // blinking text caret
        }
        val clockTickJpeg = renderJpeg { g ->
            g.color = Color.BLACK
            g.fillRect(580, 342, 48, 14) // bottom taskbar clock tick
        }
        val majorShiftJpeg = renderJpeg { g ->
            g.color = Color(220, 60, 50)
            g.fillRect(60, 60, 500, 200) // completely different modal / screen content
        }

        val baseFrame = HelperFrame(
            frameId = 1,
            monitorIndex = 0,
            screenWidth = 1920,
            screenHeight = 1080,
            imageWidth = 640,
            imageHeight = 360,
            activeWindow = "New email - Outlook",
            activeProcess = "olk.exe",
            foregroundHwnd = 42L,
            jpegB64 = baseJpeg,
        )
        assertTrue("Blinking cursor must NOT break valid approval", baseFrame.sameApprovalTarget(baseFrame.copy(frameId = 2, jpegB64 = cursorBlinkJpeg)))
        assertTrue("Taskbar clock tick must NOT break valid approval", baseFrame.sameApprovalTarget(baseFrame.copy(frameId = 3, jpegB64 = clockTickJpeg)))
        assertFalse("Major visual shift must invalidate approval", baseFrame.sameApprovalTarget(baseFrame.copy(frameId = 4, jpegB64 = majorShiftJpeg)))
        assertFalse(
            "Coarse matching dHash must never override decoded visual shift",
            baseFrame.copy(hash = "deadbeef").sameApprovalTarget(baseFrame.copy(frameId = 4, hash = "deadbeef", jpegB64 = majorShiftJpeg)),
        )
        // Cross-resolution stream (960x540) vs snapshot (1280x720) comparison on the same monitor:
        fun renderScene(w: Int, h: Int, modified: Boolean): String {
            val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.color = java.awt.Color(24, 28, 36)
            g.fillRect(0, 0, w, h)
            g.color = java.awt.Color(235, 240, 248)
            g.fillRect(w / 10, h / 5, w / 2, h / 12)
            if (modified) {
                g.color = java.awt.Color(210, 60, 60)
                g.fillRect(w / 10, h / 2, w / 2, h / 6)
            }
            g.dispose()
            val out = java.io.ByteArrayOutputStream()
            javax.imageio.ImageIO.write(img, "jpg", out)
            return java.util.Base64.getEncoder().encodeToString(out.toByteArray())
        }
        val snap1280 = baseFrame.copy(frameId = 10, imageWidth = 1280, imageHeight = 720, jpegB64 = renderScene(1280, 720, false))
        val stream960Same = baseFrame.copy(frameId = 11, imageWidth = 960, imageHeight = 540, jpegB64 = renderScene(960, 540, false))
        val stream960Changed = baseFrame.copy(frameId = 12, imageWidth = 960, imageHeight = 540, jpegB64 = renderScene(960, 540, true))
        assertTrue("Unchanged 960x540 stream frame must NOT cancel a 1280x720 approval", snap1280.sameApprovalTarget(stream960Same))
        assertFalse("Modified 960x540 stream frame MUST invalidate a 1280x720 approval", snap1280.sameApprovalTarget(stream960Changed))
        assertFalse("Window switch must invalidate approval", baseFrame.sameApprovalTarget(baseFrame.copy(frameId = 5, activeWindow = "Slack")))
        assertFalse("HWND switch must invalidate approval", baseFrame.sameApprovalTarget(baseFrame.copy(frameId = 6, foregroundHwnd = 99L)))

        // Recipient change immediately invalidates pending LiveApproval.
        val approvals = LiveApprovals()
        val pendingTask = async {
            approvals.ask("Send email", baseFrame, timeout = 2_000L, recipientOrContent = "to:alex@example.com")
        }
        yield()
        assertFalse(approvals.invalidateIfTargetChanged(baseFrame.copy(frameId = 2, jpegB64 = cursorBlinkJpeg), "to:alex@example.com"))
        assertNotNull(approvals.pending.value)
        assertTrue(approvals.invalidateIfTargetChanged(baseFrame.copy(frameId = 3, jpegB64 = cursorBlinkJpeg), "to:sam@example.com"))
        assertNull(approvals.pending.value)
        assertEquals(ApprovalResult.TargetChanged, pendingTask.await())
    }

    @Test fun tokenBudgetMetersTerraCachedTokensLunaDecisionsAndRealtimeAudio() {
        val budget = LiveTokenBudget()
        // 1M input (600k cached + 400k uncached) + 100k output on gpt-6.1-terra:
        // 0.4 * $1.00 + 0.6 * $0.05 + 0.1 * $5.00 = $0.40 + $0.03 + $0.50 = $0.93
        budget.recordPlannerTurn(
            distilledTask = "Check PRs",
            actualInputTokens = 1_000_000L,
            actualOutputTokens = 100_000L,
            cachedInputTokens = 600_000L,
            model = "gpt-6.1-terra",
        )
        val afterTerra = budget.snapshot()
        assertEquals(600_000L, afterTerra.cachedInputTokens)
        assertEquals(0.93, afterTerra.estimatedCostUsd, 1e-6)

        // Luna Decisions call + realtime audio streaming metering.
        budget.recordDecisionCall(inputTokens = 10_000L, latencyMs = 85L, outputTokens = 20L)
        budget.recordRealtimeAudioSeconds(60.0) // 60s * $0.0001/s = $0.006
        val finalSnap = budget.snapshot()
        assertEquals(1, finalSnap.decisionCalls)
        assertEquals(85L, finalSnap.decisionTotalLatencyMs)
        assertEquals(60.0, finalSnap.audioSeconds, 1e-6)
        assertTrue(finalSnap.estimatedCostUsd > 0.936)

        // Verify Astra is metered at 5x Terra rates for identical uncached turn.
        val terraCost = LiveTokenBudget.estimateTurnCostUsd(100_000L, 10_000L, 1, 0.0, isGeminiLive = false, model = "gpt-6.1-terra")
        val astraCost = LiveTokenBudget.estimateTurnCostUsd(100_000L, 10_000L, 1, 0.0, isGeminiLive = false, model = "gpt-6.3-astra")
        assertEquals(terraCost * 5.0, astraCost, 1e-6)
    }
}
