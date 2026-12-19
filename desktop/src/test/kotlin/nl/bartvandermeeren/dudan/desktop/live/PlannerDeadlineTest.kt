package nl.bartvandermeeren.dudan.desktop.live

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlannerDeadlineTest {
    @get:Rule val folder = TemporaryFolder()
    private val request = PlannerRequest("Look", HelperFrame(jpegB64 = ""), emptyList(), emptyList(), 1)
    private val completed = """{"type":"response.completed","response":{"status":"completed","usage":{"output_tokens":8}}}"""
    private val delta = """{"type":"response.output_text.delta","delta":"press right\n"}"""

    // QueueDispatcher also throttles the upload of the entire prompt. Only delay the reply.
    private fun MockWebServer.stream(response: MockResponse) {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = response
        }
    }

    private fun streaming(prefix: String) = MockResponse()
        .setBody(prefix + ": heartbeat\n\n".repeat(1_000))
        .throttleBody(maxOf(16, prefix.length).toLong(), 50, TimeUnit.MILLISECONDS)

    private fun exercise(
        planner: StreamingPlanner,
        timeoutMs: Long = 5_000,
        block: suspend (MockWebServer, LivePrefs) -> Unit,
    ) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                withTimeout(timeoutMs) {
                    block(server, LivePrefs(openAiApiKey = "fixture", plannerBaseUrl = server.url("/v1").toString()))
                }
            } finally {
                planner.close()
            }
        }
    }

    @Test fun terminalEventFlushesTheLastCommandWithoutWaitingForEof() {
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false)
        exercise(planner) { server, prefs ->
            server.stream(streaming("data: " + delta.replace("\\n", "") + "\n\ndata: $completed\n\n"))
            val events = withTimeout(1_500) { planner.streamPlan(request, prefs).toList() }
            assertEquals("press right", events.filterIsInstance<PlannerEvent.Command>().single().rawLine)
            assertEquals(8L, events.filterIsInstance<PlannerEvent.Complete>().single().outputTokens)
        }
    }

    @Test fun heartbeatsCannotExtendTokenDeadline() {
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false, progressTimeoutMs = 300)
        exercise(planner) { server, prefs ->
            server.stream(streaming("data: $delta\n\n"))
            val failure = runCatching { planner.streamPlan(request, prefs).toList() }.exceptionOrNull()
            assertEquals("no_tokens", (failure as PlannerDeadline).reason)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun queueingBeforeTheFirstTokenUsesTheAbsoluteBudget() {
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false,
            progressTimeoutMs = 150, requestTimeoutMs = 2_500)
        exercise(planner) { server, prefs ->
            server.stream(MockResponse().setBody("data: $delta\n\ndata: $completed\n\n")
                .setBodyDelay(400, TimeUnit.MILLISECONDS))
            val events = planner.streamPlan(request, prefs).toList()
            assertEquals("press right", events.filterIsInstance<PlannerEvent.Command>().single().rawLine)
        }
    }

    @Test fun heartbeatsWithoutAnyTextStillHitTheAbsoluteDeadline() {
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false,
            progressTimeoutMs = 100, requestTimeoutMs = 450)
        exercise(planner) { server, prefs ->
            server.stream(streaming("data: {\"type\":\"response.created\"}\n\n"))
            val failure = runCatching { planner.streamPlan(request, prefs).toList() }.exceptionOrNull()
            assertEquals("absolute", (failure as PlannerDeadline).reason)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun tokensCannotExtendAbsoluteDeadline() {
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false,
            progressTimeoutMs = 400, requestTimeoutMs = 650)
        exercise(planner) { server, prefs ->
            val tokens = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"x\"}\n\n"
            server.stream(MockResponse().setBody(tokens.repeat(200))
                .throttleBody(tokens.length.toLong(), 50, TimeUnit.MILLISECONDS))
            val failure = runCatching { planner.streamPlan(request, prefs).toList() }.exceptionOrNull()
            assertEquals("absolute", (failure as PlannerDeadline).reason)
        }
    }

    private fun answer(command: String): MockResponse {
        val text = JsonPrimitive(command + "\n")
        return MockResponse().setBody("data: {\"type\":\"response.output_text.delta\",\"delta\":$text}\n\ndata: $completed\n\n")
    }

    private fun LiveExecutor.deliveredInput() {
        val input = PlannerEvent.Command(LiveCommand.Press("right"), "press right", 0)
        recordInput(input, request.frame, emptyList(), null, null)
    }

    // Keep the planner's normal configuration and route every HTTP exchange to loopback.
    private fun stepFixture(
        webSocket: Boolean = false,
        block: suspend (MockWebServer, LivePrefs, StreamingPlanner) -> Unit,
    ) {
        lateinit var local: MockWebServer
        val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        }).addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(local.url("/v1/responses")).build())
        }.build()
        val planner = StreamingPlanner(client, preferWebSocket = webSocket, reusePlan = false)
        exercise(planner, timeoutMs = 12_000) { server, _ ->
            local = server
            block(server, LivePrefs(openAiApiKey = "fixture"), planner)
        }
    }

    @Test fun silentMainPlannerCancelsTheWarmSocketAndRetriesOnceOnANewSocket() {
        stepFixture(webSocket = true) { server, prefs, planner ->
            val cancelled = CompletableDeferred<Unit>()
            server.enqueue(socket { ws, text ->
                if ("response.cancel" in text) cancelled.complete(Unit)
                else ws.send("""{"type":"response.created","response":{"id":"first"}}""")
            })
            server.enqueue(socket { ws, _ -> ws.send(delta); ws.send(completed) })
            assertTrue(planner.prewarm(prefs))
            val executor = LiveExecutor(planner)
            val sent = mutableListOf<String>()
            val retry = executor.step(request, prefs, null, { _, _, _ -> }) { sent.add(it.rawLine) }
            cancelled.await()
            assertFalse(retry || executor.needsFreshFrame)
            assertEquals(listOf("press right"), sent)
            assertEquals(2, executor.budget.calls)
            assertEquals(2, server.requestCount)
            assertTrue(planner.isWebSocketWarm)
        }
    }

    @Test fun secondSilentMainAttemptUsesNormalTimersWithoutAThirdRequest() {
        stepFixture { server, prefs, planner ->
            val delayMs = StepDeadline.PARALLEL_PLAN.limitMs + 300
            server.enqueue(answer("press enter").setBodyDelay(delayMs, TimeUnit.MILLISECONDS))
            server.enqueue(answer("press down").setBodyDelay(delayMs, TimeUnit.MILLISECONDS))
            val trace = LiveTrace(CoroutineScope(currentCoroutineContext()), folder.root)
            trace.start(prefs)
            try {
                withContext(trace.span(1)!!.context()) {
                    val events = planner.streamPlan(request, prefs).toList()
                    assertEquals(listOf("press down"), events.filterIsInstance<PlannerEvent.Command>().map { it.rawLine })
                }
            } finally { trace.stop("test")?.join() }
            assertEquals(2, server.requestCount)
            repeat(2) { assertEquals(0, server.takeRequest().sequenceNumber) }
            val timeouts = trace.latest.value!!.resolve("events.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
                .filter { it["event"] == JsonPrimitive("planner.deadline") && it["reason"] == JsonPrimitive("main_ttft") }
            assertEquals(listOf(JsonPrimitive(true), JsonPrimitive(false)), timeouts.map { it["retry"] })
        }
    }

    @Test fun nonPriorityMainPlannerWaitsOnItsOriginalConnection() {
        stepFixture { server, prefs, planner ->
            server.stream(answer("press down").setBodyDelay(StepDeadline.PARALLEL_PLAN.limitMs + 300, TimeUnit.MILLISECONDS))
            val events = planner.streamPlan(request, prefs.copy(plannerServiceTier = "default")).toList()
            assertEquals("press down", events.filterIsInstance<PlannerEvent.Command>().single().rawLine)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun firstTextDisarmsMainRetryEvenBeforeACommandIsComplete() {
        stepFixture(webSocket = true) { server, prefs, planner ->
            val first = CompletableDeferred<WebSocket>()
            server.enqueue(socket { ws, _ ->
                ws.send("""{"type":"response.output_text.delta","delta":"press "}""")
                first.complete(ws)
            })
            coroutineScope {
                val result = async { planner.streamPlan(request, prefs).toList() }
                val ws = first.await()
                delay(StepDeadline.PARALLEL_PLAN.limitMs + 300)
                ws.send(delta.replace("press right", "down"))
                ws.send(completed)
                assertEquals("press down", result.await().filterIsInstance<PlannerEvent.Command>().single().rawLine)
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun earlyTokensAllowBothParallelStreamsToFinishAfterTheirFirstOutputLimits() {
        stepFixture { server, prefs, planner ->
            val duration = StepDeadline.PARALLEL_PLAN.limitMs + 300
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val check = "Check the previous input only" in request.body.clone().readUtf8()
                    val command = if (check) "progress \"Row selected | Confirm\"" else "press down"
                    fun chunk(text: String) = "data: {\"type\":\"response.output_text.delta\",\"delta\":" + JsonPrimitive(text) + "}\n\n"
                    // The initial delta has no complete command. Deliver the rest in one later chunk.
                    val prefix = ": " + " ".repeat(256) + "\n\n" + chunk(command.take(3))
                    return MockResponse().setBody(prefix + chunk(command.drop(3) + "\n") + "data: $completed\n\n")
                        .throttleBody(prefix.length.toLong(), duration, TimeUnit.MILLISECONDS)
                }
            }
            val executor = LiveExecutor(planner)
            executor.deliveredInput()
            val sent = mutableListOf<String>()
            val start = System.nanoTime()
            val retry = executor.step(request, prefs, null, { _, _, _ -> }) { sent.add(it.rawLine) }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= StepDeadline.PARALLEL_PLAN.limitMs)
            assertFalse(retry || executor.needsFreshFrame)
            assertEquals(listOf("press down"), sent)
        }
    }

    @Test fun defaultTierCanWaitLongerForItsFirstToken() {
        stepFixture { server, prefs, planner ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if ("Check the previous input only" !in request.body.clone().readUtf8()) return answer("press down")
                    return answer("progress \"Row selected | Confirm\"")
                        .setBodyDelay(StepDeadline.FAST_VERIFY.limitMs + 300, TimeUnit.MILLISECONDS)
                }
            }
            val executor = LiveExecutor(planner)
            executor.deliveredInput()
            val sent = mutableListOf<String>()
            val retry = executor.step(request, prefs.copy(plannerServiceTier = "default"), null,
                { _, _, _ -> }) { sent.add(it.rawLine) }
            assertFalse(retry || executor.needsFreshFrame)
            assertEquals(listOf("press down"), sent)
        }
    }

    @Test fun aSilentCheckDiscardsTheBufferedProposalAndALateVerdictCannotAuthorizeIt() {
        stepFixture { server, prefs, planner ->
            val release = CountDownLatch(1)
            val requested = CompletableDeferred<Unit>()
            val late = CompletableDeferred<Unit>()
            val fresh = CompletableDeferred<Unit>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.clone().readUtf8()
                    val check = "Check the previous input only" in body
                    val nextView = "Fresh selection" in body
                    if (!check) return answer(if (nextView) "press down" else "press enter")
                    if (nextView) {
                        if ("press right" in body) fresh.complete(Unit)
                    } else {
                        requested.complete(Unit)
                        release.await(5, TimeUnit.SECONDS)
                        late.complete(Unit)
                    }
                    return answer("progress \"Next row visible | Continue\"")
                }
            }
            val progress = PlannerProgress()
            val executor = LiveExecutor(planner, progress)
            executor.deliveredInput()
            val sent = mutableListOf<String>()
            val trace = LiveTrace(CoroutineScope(currentCoroutineContext()), folder.root)
            trace.start(prefs)
            try {
                withContext(trace.span(1)!!.context()) {
                    val retry = withTimeout(3_000) {
                        executor.step(request, prefs, null, { _, _, _ -> }) { sent.add(it.rawLine) }
                    }
                    assertTrue(requested.isCompleted)
                    assertTrue(retry && executor.needsFreshFrame && executor.hasPendingCheck)
                    assertEquals(0, progress.confirmed)
                    assertTrue(sent.isEmpty())
                    assertFalse(late.isCompleted)
                    release.countDown()
                    late.await()
                    val next = request.copy(iteration = 2, frame = request.frame.copy(activeWindow = "Fresh selection"))
                    executor.step(next, prefs, null, { _, _, _ -> }) { sent.add(it.rawLine) }
                    assertTrue(fresh.isCompleted)
                    assertFalse(executor.needsFreshFrame)
                    assertEquals(listOf("press down"), sent)
                    assertEquals(1, progress.confirmed)
                }
            } finally {
                release.countDown()
                trace.stop("test")?.join()
            }
            val timeout = trace.latest.value!!.resolve("events.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
                .single { it["event"] == JsonPrimitive("planner.deadline") }
            assertEquals("fast_verify", timeout.getValue("reason").jsonPrimitive.content)
            assertEquals(StepDeadline.FAST_VERIFY.limitMs, timeout.getValue("limitMs").jsonPrimitive.long)
            assertTrue(timeout.getValue("elapsedMs").jsonPrimitive.long in 1_600L..3_000L)
        }
    }

    @Test fun aFinishedCheckCannotHideAParallelPlanStuckBeforeItsFirstToken() {
        stepFixture { server, prefs, planner ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if ("Check the previous input only" in request.body.clone().readUtf8()) {
                        return answer("progress \"Row selected | Confirm\"")
                    }
                    return streaming("data: {\"type\":\"response.created\"}\n\ndata: {\"type\":\"response.in_progress\"}\n\n")
                }
            }
            val progress = PlannerProgress()
            val executor = LiveExecutor(planner, progress)
            executor.deliveredInput()
            val retry = withTimeout(StepDeadline.PARALLEL_PLAN.limitMs + 1_000) {
                executor.step(request, prefs, null, { _, _, _ -> }) { fail("A stalled proposal cannot authorize input") }
            }
            assertTrue(retry && executor.needsFreshFrame && executor.hasPendingCheck)
            assertEquals(0, progress.confirmed)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun inputDoesNotWaitForStalledStreamOrReplayOnTheOldFrame() {
        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false, reusePlan = false)
        exercise(planner) { server, prefs ->
            server.stream(streaming("data: $delta\n\n"))
            val executor = LiveExecutor(planner)
            val sent = mutableListOf<String>()
            withTimeout(1_500) {
                executor.step(request, prefs, null, { _, _, _ -> }) {
                    sent.add(it.rawLine)
                    executor.recordInput(it, request.frame, emptyList(), null, null)
                }
            }
            assertEquals(listOf("press right"), sent)
            assertEquals(1, server.requestCount)
        }
    }

    private fun socket(reply: (WebSocket, String) -> Unit) =
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = reply(webSocket, text)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        })

    @Test fun lateSocketCommandsAreDiscardedAndTheNextFreeTurnReusesTheConnection() {
        val planner = StreamingPlanner(OkHttpClient(), reusePlan = false)
        exercise(planner) { server, prefs ->
            val old = CompletableDeferred<WebSocket>()
            val cancelled = CompletableDeferred<Unit>()
            server.enqueue(socket { ws, text ->
                when {
                    "response.cancel" in text -> cancelled.complete(Unit)
                    old.complete(ws) -> ws.send(delta)
                    else -> {
                        ws.send(delta.replace("press right", "press down"))
                        ws.send(completed)
                    }
                }
            })
            // A new observation can proceed over SSE while the original socket is busy.
            server.enqueue(MockResponse().setBody("data: $completed\n\n"))
            val sent = mutableListOf<String>()
            val observed = mutableListOf<PlannerEvent>()
            val executor = LiveExecutor(planner)
            withTimeout(1_500) {
                executor.step(request, prefs, null, { _, _, event -> observed.add(event) }) {
                    sent.add(it.rawLine)
                    executor.recordInput(it, request.frame, emptyList(), null, null)
                }
            }
            val busy = planner.streamPlan(request.copy(iteration = 2), prefs).toList()
            assertEquals("sse", busy.filterIsInstance<PlannerEvent.Complete>().single().transport)
            val ws = old.await()
            // Exceed the event buffer so ignoring the stream without consuming it would stall.
            repeat(80) { assertTrue(ws.send(delta.replace("press right", "press enter"))) }
            assertTrue(ws.send(completed))
            assertTrue(planner.prewarm(prefs)) // waits for the current socket turn to release its lock
            val next = planner.streamPlan(request.copy(iteration = 3), prefs).toList()
            assertEquals("ws", next.filterIsInstance<PlannerEvent.Complete>().single().transport)
            assertEquals("press down", next.filterIsInstance<PlannerEvent.Command>().single().rawLine)
            assertEquals(listOf("press right"), sent)
            assertTrue(observed.single() is PlannerEvent.FirstToken)
            assertFalse(cancelled.isCompleted)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun aSupersededDirectStreamCannotDispatchAndStillCancelsBeforeInput() {
        val planner = StreamingPlanner(OkHttpClient(), reusePlan = false)
        exercise(planner) { server, prefs ->
            val socketReady = CompletableDeferred<WebSocket>()
            val cancelled = CompletableDeferred<Unit>()
            server.enqueue(socket { ws, text ->
                if ("response.cancel" in text) cancelled.complete(Unit) else socketReady.complete(ws)
            })
            val current = java.util.concurrent.atomic.AtomicBoolean(true)
            val executor = LiveExecutor(planner)
            val sent = mutableListOf<String>()
            coroutineScope {
                val turn = launch(GoalExecution(1) { current.get() }) {
                    executor.step(request, prefs, null, { _, _, _ -> }) { sent.add(it.rawLine) }
                }
                val ws = socketReady.await()
                current.set(false)
                ws.send(delta)
                turn.join()
                assertTrue(turn.isCancelled)
                cancelled.await()
            }
            assertTrue(sent.isEmpty())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun anUndrainedSocketIsRetiredAndTheTurnAfterTheRedirectUsesANewSocket() {
        val planner = StreamingPlanner(OkHttpClient())
        exercise(planner) { server, prefs ->
            val started = CompletableDeferred<Unit>()
            server.enqueue(socket { _, _ -> started.complete(Unit) })
            server.enqueue(MockResponse().setBody("data: $completed\n\n"))
            server.enqueue(socket { ws, _ -> ws.send(delta); ws.send(completed) })
            coroutineScope {
                val old = launch { planner.streamPlan(request, prefs).collect {} }
                started.await()
                old.cancelAndJoin()
            }
            val redirect = planner.streamPlan(request, prefs).toList()
            assertEquals("sse", redirect.filterIsInstance<PlannerEvent.Complete>().single().transport)
            val next = planner.streamPlan(request, prefs).toList()
            assertEquals("ws", next.filterIsInstance<PlannerEvent.Complete>().single().transport)
            assertEquals("press right", next.filterIsInstance<PlannerEvent.Command>().single().rawLine)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun socketNoiseAfterACommandCannotPreventTimeoutOrTriggerReplay() {
        val planner = StreamingPlanner(OkHttpClient(), progressTimeoutMs = 500)
        exercise(planner) { server, prefs ->
            server.enqueue(socket { ws, text ->
                if ("response.create" in text) {
                    ws.send(delta)
                    repeat(40) {
                        if (ws.send("""{"type":"response.in_progress"}""")) Thread.sleep(25)
                    }
                }
            })
            val sent = mutableListOf<String>()
            val failure = runCatching {
                planner.streamPlan(request, prefs).collect {
                    if (it is PlannerEvent.Command) sent.add(it.rawLine)
                }
            }.exceptionOrNull()
            assertEquals("no_tokens", (failure as PlannerDeadline).reason)
            assertEquals(listOf("press right"), sent)
            assertEquals(1, server.requestCount)
        }
    }
}
