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
            assertEquals(1, named("planner.fallback").size)
            assertEquals(1, named("planner.retry").size)
            assertEquals(1, named("planner.invalid_frame").size)
            assertEquals("click unknown", named("planner.unparsed").single().getValue("line").jsonPrimitive.content)
            checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) // first WS upgrade
            val posted = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8()
            val sent = listOf(creates.first(), posted, creates.last())
            assertEquals(sent.map { Json.parseToJsonElement(it) }, calls.map { it["payload"] })
            assertTrue("prior-state" in posted)
            assertFalse("prior-state" in creates.last())
            val frames = named("model.response").filter { it.id() == calls.last().id() }
            assertEquals("not-json", frames.first().getValue("body").jsonPrimitive.content)
            assertEquals(listOf(delta, complete).map { Json.parseToJsonElement(it) }, frames.drop(1).map { it["body"] })
        }
    }
}
