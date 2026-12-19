package nl.bartvandermeeren.dudan.desktop.live

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlannerTraceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun JsonObject.number(field: String) = getValue(field).jsonPrimitive.long

    @Test fun timingSeparatesNewAndWarmConnectionsAndCountsTailCommandsOnBothTransports() = runBlocking {
        val delta = """{"type":"response.output_text.delta","delta":"press right"}"""
        val done = """{"type":"response.completed","response":{"usage":{"input_tokens":2100,"input_tokens_details":{"cached_tokens":1536},"output_tokens":3}}}"""
        val trace = LiveTrace(this, folder.root)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send(delta)
                    webSocket.send(done)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }))
            repeat(2) { server.enqueue(MockResponse().setBody("data: $delta\n\ndata: $done\n\n")) }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val prefs = LivePrefs(openAiApiKey = "fixture-secret", plannerBaseUrl = server.url("/v1").toString())
            val request = PlannerRequest("Look", HelperFrame(jpegB64 = ""), emptyList(), emptyList(), 1)
            trace.start(prefs)
            try {
                withContext(trace.span(9)!!.context()) {
                    for (ws in listOf(true, false)) {
                        val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = ws)
                        try {
                            repeat(2) { withTimeout(5_000) { planner.streamPlan(request, prefs).toList() } }
                        } finally {
                            planner.close()
                        }
                    }
                }
            } finally {
                trace.stop("test")?.join()
            }
        }
        val events = trace.latest.value!!.resolve("events.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
        val rows = events.filter { it.getValue("event").jsonPrimitive.content == "planner.timing" }
        assertEquals(listOf(0L, 1L, 0L, 1L), rows.map { it.number("socketReused") })
        for (row in rows) {
            assertTrue(row.filterKeys { it != "event" && it != "at" }.values.all {
                !it.jsonPrimitive.isString && it.jsonPrimitive.longOrNull != null
            })
            assertTrue(row.number("connectMs") >= 0)
            val times = listOf("queueMs", "attemptStartMs", "sentMs", "ttftMs", "firstCommandMs", "totalMs").map { row.number(it) }
            assertTrue(times.first() >= 0)
            assertEquals(times.sorted(), times)
            assertEquals(2100L, row.number("inputTokens"))
            assertEquals(1536L, row.number("cachedTokens"))
            assertEquals(3L, row.number("outputTokens"))
        }
    }

    @Test fun discardingUnsavedChangesRequiresAnExplicitChoiceOfTheVisibleOption() {
        val instructions = StreamingPlanner.SYSTEM_INSTRUCTIONS
        assertTrue("Discard unsaved changes only when the user explicitly chooses that visible option. " +
            "Then select it once and continue the task." in instructions)
        assertFalse(instructions.lineSequence().any {
            it.contains("discard", ignoreCase = true) && "reversible local work" in it
        })
    }

    @Test fun failedSocketFallbackAndCompactedRetryTraceTheActualWireBodies() = runBlocking {
        val creates = CopyOnWriteArrayList<String>()
        fun socket(vararg frames: String) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                creates.add(text)
                frames.forEach { webSocket.send(it) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        })
        val error = """{"type":"error","error":{"message":"try HTTP"}}"""
        val delta = """{"type":"response.output_text.delta","delta":"click unknown\ndone \"Ready\"\n"}"""
        val complete = """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":43,"output_tokens":5}}}"""
        val trace = LiveTrace(this, folder.root)
        MockWebServer().use { server ->
            server.enqueue(socket(error))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"context_length_exceeded"}}"""))
            server.enqueue(socket("not-json", delta, complete))
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture-secret", plannerBaseUrl = server.url("/v1").toString())
            val planner = StreamingPlanner(OkHttpClient())
            val request = PlannerRequest("Look", HelperFrame(jpegB64 = ""), emptyList(), emptyList(), 1, sessionSummary = "prior-state")
            trace.start(prefs)
            try {
                withContext(trace.span(7)!!.context()) {
                    val events = withTimeout(5_000) { planner.streamPlan(request, prefs).toList() }
                    assertEquals(1, events.filterIsInstance<PlannerEvent.Command>().size)
                }
            } finally {
                planner.close()
                trace.stop("test")?.join()
            }
            val log = folder.root.walkTopDown().single { it.name == "events.jsonl" }.readLines()
            assertFalse(log.any { "fixture-secret" in it || "Bearer " in it })
            val events = log.map { Json.parseToJsonElement(it).jsonObject }
            fun named(name: String) = events.filter { it.getValue("event").jsonPrimitive.content == name }
            fun JsonObject.id() = getValue("callId")
            val calls = named("model.request")
            assertEquals(3, calls.map { it.id() }.distinct().size)
            assertTrue(calls.all { it.getValue("turn").jsonPrimitive.content == "7" })
            assertEquals(calls.map { it.id() }, named("model.finish").map { it.id() })
            val timings = named("planner.timing")
            assertEquals(calls.map { it.id() }, timings.map { it.id() })
            for (row in timings.take(2)) {
                assertEquals(-1L, row.number("ttftMs"))
                assertEquals(-1L, row.number("firstCommandMs"))
                assertEquals(-1L, row.number("cachedTokens"))
            }
            assertTrue(timings.last().number("firstCommandMs") >= timings.last().number("ttftMs"))
            assertTrue(timings.zipWithNext().all { (a, b) -> a.number("totalMs") <= b.number("attemptStartMs") })
            assertEquals(1, named("planner.fallback").size)
            assertEquals(1, named("planner.retry").size)
            assertEquals(1, named("planner.invalid_frame").size)
            assertEquals("click unknown", named("planner.unparsed").single().getValue("line").jsonPrimitive.content)
            checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) // first WS upgrade
            val posted = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8()
            val sent = listOf(creates.first(), posted, creates.last())
            assertTrue(sent.none { "prompt_cache_key" in it })
            assertEquals(sent.map { Json.parseToJsonElement(it) }, calls.map { it["payload"] })
            assertTrue("prior-state" in posted)
            assertFalse("prior-state" in creates.last())
            val frames = named("model.response").filter { it.id() == calls.last().id() }
            assertEquals("not-json", frames.first().getValue("body").jsonPrimitive.content)
            assertEquals(listOf(delta, complete).map { Json.parseToJsonElement(it) }, frames.drop(1).map { it["body"] })
        }
    }
}
