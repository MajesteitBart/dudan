package nl.bartvandermeeren.dudan.desktop.live

import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class StreamingPlannerTest {
    private val request = PlannerRequest("Inspect the page", HelperFrame(jpegB64 = ""), emptyList(), emptyList(), 1)
    private val prefs = LivePrefs(openAiApiKey = "fixture")
    private lateinit var payload: JsonObject
    private val planner = StreamingPlanner(OkHttpClient.Builder().addInterceptor { chain ->
        val wire = chain.request()
        payload = Json.parseToJsonElement(Buffer().apply { wire.body!!.writeTo(this) }.readUtf8()).jsonObject
        Response.Builder().request(wire).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("data: [DONE]\n\n".toResponseBody()).build()
    }.build(), preferWebSocket = false)

    private fun body(req: PlannerRequest = request, settings: LivePrefs = prefs): JsonObject = runBlocking {
        planner.streamPlan(req, settings).toList()
        payload
    }

    @Test fun autoEffortUsesOnlyStructuredPlanningFailuresAndStalls() {
        fun error(reason: String) = request.copy(actionError = buildJsonObject {
            put("reason", reason)
            put("detail", "verification_failed")
        })
        fun effort(req: PlannerRequest, settings: LivePrefs = prefs) =
            body(req, settings).getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content
        for (code in listOf("stale_target", "missing_target", "timeout", "helper_error", "launch_uncertain",
            "typing_interrupted", "typing_unverified", "uia_partial", "worker_restart", "focus_lost",
            "capture_transient", "input_uncertain")) {
            assertEquals(code, "none", effort(error(code)))
        }
        for (code in listOf("verification_failed", "incomplete", "invalid_plan", "unknown_key")) {
            assertEquals(code, "low", effort(error(code)))
        }
        assertEquals("low", effort(error("timeout").copy(stalled = true)))
        assertEquals("low", effort(request.copy(retryEmpty = true)))
        assertEquals("none", effort(error("incomplete"), prefs.copy(plannerReasoningEffort = "none")))
    }

    @Test fun firstOutputLimitRequiresTheMeasuredModelTierAuthenticationAndEffectiveEffort() {
        fun capped(req: PlannerRequest = request, settings: LivePrefs = prefs, bearer: String = settings.openAiApiKey) =
            StepDeadline.PARALLEL_PLAN.appliesTo(body(req, settings), settings, bearer)
        assertTrue(capped())
        assertTrue(capped(settings = prefs.copy(plannerServiceTier = "fast")))
        assertFalse(capped(settings = prefs.copy(plannerServiceTier = "default")))
        assertFalse(capped(bearer = "oauth-fixture"))
        assertFalse(capped(settings = prefs.copy(plannerBaseUrl = "https://other.example/v1")))
        assertFalse(capped(settings = prefs.copy(plannerBaseUrl = "https://openrouter.ai/api/v1")))
        assertFalse(capped(settings = prefs.copy(plannerModel = "gpt-6.3-astra", plannerReasoningEffort = "none")))
        assertFalse(capped(request.copy(stalled = true)))
        assertFalse(capped(request.copy(retryEmpty = true)))
        assertFalse(capped(settings = prefs.copy(plannerReasoningEffort = "low")))
    }

    @Test fun cacheKeyIsRandomPerSessionAndStageAndOnlyGoesToOfficialResponses() {
        fun key(req: PlannerRequest = request) = body(req).getValue("prompt_cache_key").jsonPrimitive.content
        val first = key()
        UUID.fromString(first.removeSuffix("-Direct"))
        assertEquals(first, key(request.copy(goal = "A different task", iteration = 5)))
        val verify = request.copy(stage = PlannerStage.Verify)
        assertEquals(6, setOf(first, key(verify), key(verify.copy(stepCheck = true)),
            key(request.copy(stage = PlannerStage.Plan)), key(request.copy(stage = PlannerStage.Select)),
            key(request.copy(readOnly = true))).size)
        planner.disconnect()
        assertEquals(first, key())
        planner.resetCacheSession()
        assertNotEquals(first, key())
        for (url in listOf("https://api.openai.com/v1/chat/completions", "https://api.openai.com.example/v1",
            "https://other.example/v1/responses", "http://api.openai.com/v1", "https://openrouter.ai/api/v1")) {
            assertFalse(url, "prompt_cache_key" in body(settings = prefs.copy(plannerBaseUrl = url)))
        }
    }

    @Test fun stableTaskPrefixSurvivesAChangeOfScreenAndPreviousInput() {
        val frame = HelperFrame(jpegB64 = "synthetic").asMaskedFixture()
        val req = request.copy(frame = frame, plan = "inspect", supportsStroke = true,
            checkpoint = """{"requestedParts":[{"part":"inspect"}],"confirmedCount":0}""")
        val initial = body(req)
        val next = body(req.copy(frame = frame.copy(jpegB64 = "changed").asMaskedFixture(),
            history = listOf("prior state"), previousInput = "scroll 1", iteration = 2))
        fun JsonObject.content() = getValue("input").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals(initial["instructions"], next["instructions"])
        assertEquals(initial.content().first(), next.content().first())
        val prefix = next.content().first().jsonObject.getValue("text").jsonPrimitive.content
        assertTrue(prefix.indexOf("Goal:") in 0 until prefix.indexOf("Plan ("))
        assertTrue(prefix.indexOf("Plan (") < prefix.indexOf("requestedParts"))
        assertTrue("prior state" in next.content()[1].toString())
        assertEquals("input_image", next.content().last().jsonObject.getValue("type").jsonPrimitive.content)
    }
}
