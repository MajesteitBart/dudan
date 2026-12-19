package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DecisionTraceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun correlatesWirePayloadsAndOutcomesAcrossDispatchersWithoutHeaders() = runBlocking {
        val prefs = LivePrefs(openAiApiKey = "synthetic-credential")
        val sent = mutableListOf<String>()
        val replies = listOf(
            200 to """{"answers":[{"name":"route","type":"choice","choice":"Ignore","probability":0.97}]}""",
            200 to """{"answers":[{"name":"target","choice":"c1"}]}""",
            429 to """{"error":{"code":"slow_down"}}""",
            200 to """{"answers":[]}""",
            200 to """{"usage":{"input_tokens":11,"output_tokens":5},"output":[{"type":"message","content":[{"text":"{}"}]}]}""",
            200 to "X".repeat(256 * 1024 + 1),
        )
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = replies[sent.size]
            sent += Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()
        val trace = LiveTrace(this, folder.root)
        trace.start(prefs)
        try {
            withContext(trace.span(14)!!.context()) {
                val gate = DecisionGate(http)
                val input = DecisionInput("Nee, dat is prima", conversation = ConversationContext("Test", false, false))
                assertEquals(ConversationIntent.Ignore, gate.evaluate(input, prefs).intent)
                val target = LunaTargetSelector(http).select(
                    "Klik op details", controls = listOf(UiControlCandidate("uia-7", "Details")), prefs = prefs,
                )
                assertEquals("uia-7", target.controlId)
                repeat(2) { assertEquals("unavailable", gate.evaluate(input, prefs).provider) }
                val research = ResearchTransport({ prefs }, LiveTokenBudget(), http)
                assertTrue(research.complete("Summarize", "Golf", false).isEmpty())
                val failure = runCatching { research.complete("Query", "Example", true) }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
            }
        } finally {
            trace.stop("test")?.join()
        }
        val log = folder.root.walkTopDown().single { it.name == "events.jsonl" }.readText()
        assertFalse(log.contains(prefs.openAiApiKey))
        assertFalse(log.contains("Authorization"))
        assertFalse(log.contains("X".repeat(1024)))
        val events = log.lineSequence().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }.toList()
        fun named(name: String) = events.filter { it.getValue("event").jsonPrimitive.content == name }
        val requests = named("model.request")
        assertEquals(replies.size, requests.size)
        assertEquals(sent.map { Json.parseToJsonElement(it) }, requests.map { it["payload"] })
        assertEquals(replies.size, requests.map { it.getValue("callId") }.distinct().size)
        requests.forEachIndexed { index, request ->
            val linked = events.filter { it["callId"] == request["callId"] }
            assertTrue(linked.all { it.getValue("turn").jsonPrimitive.content == "14" })
            val finish = linked.single { it.getValue("event").jsonPrimitive.content == "model.finish" }
            assertEquals(index in setOf(0, 1, 4), finish.getValue("outcome").jsonPrimitive.content == "ok")
            if (index < replies.lastIndex) {
                val response = linked.single { it.getValue("event").jsonPrimitive.content == "model.response" }
                assertEquals(Json.parseToJsonElement(replies[index].second), response["body"])
            }
        }
        assertEquals("Ignore", named("decision.result").single().getValue("intent").jsonPrimitive.content)
        assertEquals("uia-7", named("target.result").single().getValue("controlId").jsonPrimitive.content)
        assertTrue(named("http.response").any { it.getValue("status").jsonPrimitive.content == "429" })
    }
}
