package nl.bartvandermeeren.dudan.desktop.live

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class SteeringLatencyTest {
    @Test fun cancellingABlockedDecisionClosesTheCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start(InetAddress.getLoopbackAddress(), 0)
            val gate = DecisionGate(OkHttpClient())
            val prefs = LivePrefs(openAiApiKey = "fixture", plannerBaseUrl = server.url("/v1").toString())
            val running = launch {
                gate.evaluate(DecisionInput("Switch to the map", conversation = ConversationContext("", true, false)), prefs)
                fail("A cancelled decision must not be delivered")
            }
            assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
            val started = System.nanoTime()
            withTimeout(1_500) { running.cancelAndJoin() }
            val elapsed = (System.nanoTime() - started) / 1_000_000.0
            println("Decision cancel to coroutine exit, ms = $elapsed")
            assertTrue("Cancellation took $elapsed ms", elapsed <= 200)
        }
    }

    @Test fun aDrainingSocketCannotDelayTheNextRequestOrLeakAnOldAction() = runBlocking {
        val firstRequest = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val socket = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if ("response.create" in text) {
                    webSocket.send("""{"type":"response.created","response":{"id":"old"}}""")
                    firstRequest.complete(Unit)
                } else if ("response.cancel" in text) {
                    // Simulate a provider that sends a late command and never confirms cancellation.
                    webSocket.send("""{"type":"response.output_text.delta","response_id":"old","delta":"press enter\n"}""")
                    cancelled.complete(Unit)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(socket))
            val delta = """{"type":"response.output_text.delta","delta":"press right\n"}"""
            server.enqueue(MockResponse().setBody("data: $delta\n\ndata: {\"type\":\"response.completed\"}\n\n"))
            server.start(InetAddress.getLoopbackAddress(), 0)
            val prefs = LivePrefs(openAiApiKey = "fixture", plannerBaseUrl = server.url("/v1").toString())
            val planner = StreamingPlanner(OkHttpClient())
            val request = PlannerRequest("Old task", HelperFrame(jpegB64 = ""), emptyList(), emptyList(), 1)
            try {
                val old = launch { planner.streamPlan(request, prefs).collect { assertFalse(it is PlannerEvent.Command) } }
                withTimeout(5_000) { firstRequest.await() }
                old.cancelAndJoin()
                withTimeout(5_000) { cancelled.await() }
                val events = withTimeout(3_000) { planner.streamPlan(request.copy(goal = "Next task"), prefs).toList() }
                assertEquals("press right", events.filterIsInstance<PlannerEvent.Command>().single().rawLine)
                assertEquals("sse", events.filterIsInstance<PlannerEvent.Complete>().single().transport)
                assertEquals(2, server.requestCount)
            } finally {
                planner.close()
            }
        }
    }

    @Test fun redirectionStopsTheOldClickDropsQueuedKeysAndStartsBeforeTheCancelReply() = redirect(false)

    @Test fun stableRedirectStopsTheClickBeforeTheFinalTranscript() = redirect(true)

    private fun redirect(provisional: Boolean) = runBlocking {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val clickStarted = CompletableDeferred<Long>()
        val clickStopped = CompletableDeferred<Long>()
        val keySent = CompletableDeferred<Long>()
        val cancelSent = CompletableDeferred<Long>()
        val acknowledge = CompletableDeferred<Unit>()
        var oldGeneration = 0L
        val helper = object : LiveHelper by base {
            override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) {
                oldGeneration = requireNotNull(gen)
                clickStarted.complete(System.nanoTime())
                try {
                    awaitCancellation()
                } finally {
                    clickStopped.complete(System.nanoTime())
                }
            }
            override suspend fun cancel(gen: Long?) {
                base.cancel(gen)
                if (clickStarted.isCompleted && !acknowledge.isCompleted) {
                    assertTrue(requireNotNull(gen) > oldGeneration)
                    cancelSent.complete(System.nanoTime())
                    acknowledge.await()
                }
            }
            override suspend fun press(chord: String, gen: Long?) {
                assertTrue(requireNotNull(gen) > oldGeneration)
                base.press(chord, gen)
                keySent.complete(System.nanoTime())
            }
        }
        val script = LiveMorningJourneyTest.Script()
        script.responses.addAll(listOf("click 10 10 \"Row\"\npress enter", "press right", "done \"Moved\""))
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var understood = 0L
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                val intent = if (input.acting) ConversationIntent.Replace else ConversationIntent.Start
                if (input.conversation?.partial == true) delay(20)
                if (input.acting) understood = System.nanoTime()
                return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)
            }
        }
        val live = LiveSessionController(
            scope, helper, gate, StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, speechFactory = { _, emit -> LiveMorningJourneyTest.TranscriptReplay(emit) },
        )
        try {
            live.applyPrefs(prefs)
            withTimeout(5_000) { while (!live.state.value.helperRunning) delay(5) }
            live.startConversation(allowApiPlanning = true)
            withTimeout(5_000) { while (!live.conversation.state.value.sharing) delay(5) }
            live.conversation.speech("Find the missing row", true, "one")
            withTimeout(5_000) { clickStarted.await() }
            val words = "I would like to see the next photograph instead"
            val start = System.nanoTime()
            if (provisional) {
                live.conversation.stableClauses.offer("two", 2, 1, words, words, false)
                withTimeout(3_000) { clickStopped.await() }
                assertFalse(keySent.isCompleted)
            }
            live.conversation.speech(words, true, "two")
            withTimeout(3_000) {
                val stopMs = (clickStopped.await() - start) / 1_000_000.0
                val cancelMs = (cancelSent.await() - start) / 1_000_000.0
                val nextMs = (keySent.await() - understood) / 1_000_000.0
                println("Synthetic transcript (provisional=$provisional) to click exit, ms = $stopMs, cancel sent = $cancelMs, decision to replacement key = $nextMs")
                assertTrue("Old input took $stopMs ms to stop", stopMs <= 200)
                assertTrue("Helper cancellation took $cancelMs ms", cancelMs <= 200)
                assertTrue("Replacement took $nextMs ms", nextMs <= 500)
                assertFalse(acknowledge.isCompleted)
                assertEquals(listOf("press:right"), base.actions.filter { it.startsWith("press:") })
            }
        } finally {
            acknowledge.complete(Unit)
            live.stopService()
            scope.cancel()
        }
    }
}
