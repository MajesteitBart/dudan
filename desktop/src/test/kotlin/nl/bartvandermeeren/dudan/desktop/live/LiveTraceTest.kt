package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiveTraceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun File.events() = resolve("events.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    @Test fun exactImagesAndTimingWithoutCredentialsOrCrossSessionWrites() = runBlocking {
        val trace = LiveTrace(this, folder.root)
        assertNull(trace.span())
        assertFalse(trace.directory.exists())
        val prefs = LivePrefs(openAiApiKey = "synthetic-api-secret", decisionApiKey = "  synthetic-decision-secret  ",
            typeSafeApiKey = "fixture-secret-direct", openRouterApiKey = "fixture-secret-router")
        trace.start(prefs)
        val first = trace.latest.value!!
        val bytes = byteArrayOf(-1, -40, 0, 3, 10, 55, 127, -39)
        val encoded = Base64.getEncoder().encodeToString(bytes)
        val span = trace.span(4)!!
        val body = buildJsonObject {
            put("instructions", "Look here\nand there")
            put("input", buildJsonArray {
                repeat(2) { add(buildJsonObject { put("image_url", "data:image/jpeg;base64,$encoded") }) }
            })
            put("Authorization", "user-supplied-header")
        }
        val call = span.request("planner.ws", body)
        call.response("""{"text":"synthetic-api-secret","access_token":"other-secret"}""")
        call.finish("ok")
        span.event("route.reply", "text" to "synthetic-decision-secret Bearer other-secret")
        span.event("route.reply", "text" to "fixture-secret-direct fixture-secret-router")
        span.event("speech.final", "text" to null, "error" to "IOException")
        repeat(2) { trace.mark() }
        val drain = trace.stop("one")
        trace.start(prefs)
        span.event("speech.final", "text" to "late reply")
        val second = trace.latest.value!!
        assertEquals(0, trace.markers.value)
        trace.span(4)!!.event("speech.final", "text" to "new reply")
        trace.stop("two")!!.join()
        drain!!.join()
        assertFalse(trace.failed.value)
        assertTrue(first.resolve("timeline.txt").readText().contains("IOException"))
        val events = first.events()
        assertEquals(listOf("1", "2"), events.filter { it.text("event") == "obs.marker" }.map { it.text("number") })
        assertEquals((1..events.size).toList(), events.map { it.text("index").toInt() })
        events.forEach { Instant.parse(it.text("at")) }
        assertTrue(events.zipWithNext().all { (a, b) -> a.text("offsetMs").toLong() <= b.text("offsetMs").toLong() })
        val request = events.single { it.text("event") == "model.request" }.getValue("payload").jsonObject
        assertEquals("Look here\nand there", request.text("instructions"))
        val file = request.getValue("input").jsonArray.first().jsonObject.getValue("image_url").jsonObject.text("file")
        assertArrayEquals(bytes, first.resolve(file).readBytes())
        assertEquals(1, first.resolve("images").listFiles()!!.size)
        val logs = trace.directory.walk().filter { it.isFile && it.extension != "jpg" }.joinToString { it.readText() }
        assertFalse("fixture-secret-direct" in logs || "fixture-secret-router" in logs)
        for (sensitive in listOf("other-secret", "synthetic-api-secret", "synthetic-decision-secret", "user-supplied-header", encoded, "late reply")) {
            assertFalse(logs.contains(sensitive))
        }
        assertTrue(second.resolve("timeline.txt").readText().contains("new reply"))
        assertFalse(first.resolve("timeline.txt").readText().contains("new reply"))
    }

    @Test fun diskFailureOnlyAffectsRecording() = runBlocking {
        val trace = LiveTrace(this, folder.newFile("file"))
        trace.start(LivePrefs())
        trace.span(1)!!.event("test")
        trace.stop("end")!!.join()
        assertTrue(trace.failed.value)
        assertTrue(isActive)
    }

    @Test fun realControllerFromPartialThroughDecisionAndStreamToReply() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture-secret")
        lateinit var speech: TranscriptReplay
        val native = FakeLiveHelper(capabilities = setOf("input_activity"))
        val polls = mutableListOf<Long>()
        val helper = object : LiveHelper by native {
            override suspend fun inputActivity(session: Long): JsonObject {
                polls.add(session)
                return Json.parseToJsonElement(
                    """{"samples":[{"kind":"move","legs":1,"dx":41}],"keyDownCount":2,"requiredLegs":3}"""
                ).jsonObject
            }
        }
        val budget = LiveTokenBudget()
        val gate = budget.egress
        val live = LiveSessionController(
            scope, helper, DecisionGate(http, egress = gate), StreamingPlanner(http, preferWebSocket = false, egress = gate),
            SpeechTranscriber(http, gate), budget = budget,
            prefsProvider = { prefs }, targetSelector = LunaTargetSelector(http, gate), diagnosticsDir = folder.root,
            speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        suspend fun until(condition: () -> Boolean) = withTimeout(5_000) {
            while (!condition()) delay(5)
        }
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.state.value.sharing }
            assertFalse(live.debugTrace!!.directory.exists())
            assertTrue(polls.isEmpty())
            live.setDebugEnabled(true)
            until { polls.isNotEmpty() }
            live.conversation.setPaused(true)
            val pausedCount = polls.size
            delay(240)
            assertEquals(pausedCount, polls.size)
            live.conversation.setPaused(false)
            until { polls.last() != polls.first() }
            val path = live.debugTrace.latest.value!!
            val timeline = path.resolve("timeline.txt")
            script.responses.add("ask \"Which document?\"")
            speech.partial("Organize")
            // Replay simulates a pause. Wait for the partial decision so the final
            // cannot race its dispatch to the IO thread.
            until { timeline.exists() && "\troute.decision\t" in timeline.readText() }
            speech.finish("Organize my documents for the meeting")
            until { live.conversation.state.value.pendingQuestion == "Which document?" }
            native._events.emit(HelperEvent.UserTakeover("mouse", 123L,
                Json.parseToJsonElement("""{"kind":"move","legs":3,"dx":38}""").jsonObject))
            until { "mouse shake" in timeline.readText() }
            live.setDebugEnabled(false)
            assertNull(live.debugTrace.span())
            until { "session.stop" in timeline.readText() }
            val events = path.events()
            val final = events.single { it.text("event") == "speech.final" }
            assertEquals("Organize my documents for the meeting", final.text("text"))
            val turn = events.filter { it["turn"] == final["turn"] }
            val sameTurn = turn.map { it.text("event") }
            for (event in listOf("speech.partial", "route.decision", "execution.start", "planner.screen", "command.proposed",
                "model.response", "usage.planner", "planner.end")) assertTrue("$event missing: $sameTurn", event in sameTurn)
            assertEquals(
                listOf("decision.conversation", "decision.conversation", "planner.sse"),
                turn.filter { it.text("event") == "model.request" }.map { it.text("kind") },
            )
            assertEquals(
                listOf("Organize", final.text("text")),
                script.prompts.map { it.substringAfterLast("Latest utterance: ") },
            )
            assertEquals(
                listOf("route.decision", "speech.final", "route.decision"),
                sameTurn.filter { it == "route.decision" || it == "speech.final" },
            )
            assertTrue(events.any { it.text("event") == "privacy.image" && it["maskedRegions"]!!.jsonPrimitive.int == 0 })
            assertEquals(
                listOf(EgressPurpose.Decision to EgressKind.Text, EgressPurpose.Decision to EgressKind.Text,
                    EgressPurpose.Planner to EgressKind.Image, EgressPurpose.Planner to EgressKind.Text),
                live.budget.egress.entries().map { it.purpose to it.kind },
            )
            assertTrue(events.any { it.text("event") == "input.activity" })
            val takeover = events.single { it.text("event") == "input.takeover" }
            assertEquals(38, takeover["detail"]!!.jsonObject["dx"]!!.jsonPrimitive.int)
            assertEquals("disabled", events.last().text("reason"))
            assertTrue(live.conversation.active)
        } finally {
            live.stopService()
            scope.cancel()
        }
    }
}
