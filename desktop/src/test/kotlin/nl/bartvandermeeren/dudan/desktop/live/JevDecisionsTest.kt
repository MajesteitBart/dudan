package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class JevDecisionsTest {
    private val direct = "https://api.typesafe.ai/v1/systemone"
    private val router = "https://openrouter.ai/api/v1/decisions"
    private val openAi = "https://planner.invalid/v1/decisions"
    private val prefs = LivePrefs(typeSafeApiKey = "fixture-direct", openRouterApiKey = "fixture-proxy",
        openAiApiKey = "fixture-openai", plannerBaseUrl = "https://planner.invalid/v1")
    private val input = DecisionInput("Nee, het andere venster.", acting = true, activeWindow = "Archive",
        conversation = ConversationContext("Compare drafts", partial = false, pending = false,
            previousGoals = listOf(18L to "Original draft")))
    private val sent = mutableListOf<String>()
    private val jev = """{"answers":{"route":{"type":"choice","choice":"Correct","confidence":0.97}}}"""
    private val luna = """{"answers":[{"name":"route","type":"choice","choice":"Correct"}]}"""

    private fun gate(reply: (String) -> Pair<Int, String>) = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val url = request.url.toString()
        sent += url
        val expected = when (url) {
            direct -> prefs.typeSafeApiKey
            router -> prefs.openRouterApiKey
            openAi -> prefs.openAiApiKey
            else -> error("Unexpected destination")
        }
        assertEquals("Bearer $expected", request.header("Authorization"))
        assertEquals("POST", request.method)
        val raw = Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
        assertFalse("fixture-" in raw)
        val body = Json.parseToJsonElement(raw).jsonObject
        if (url == openAi) {
            assertTrue(body["questions"] is JsonArray)
        } else {
            assertEquals(if (url == direct) "jev-latest" else "typesafe/jev-1.16", body.requiredText("model"))
            val state = body.requiredText("state")
            assertTrue("Archive" in state && "Compare drafts" in state && state.endsWith(input.utterance))
            val route = body.getValue("questions").jsonObject.getValue("route").jsonObject
            assertEquals("choice", route.requiredText("type"))
            assertTrue(route.requiredText("instructions").isNotBlank())
            val criteria = route.getValue("criteria").jsonObject
            assertTrue("Correct" in criteria && "Ignore" in criteria && "ApprovalAllow" !in criteria)
        }
        val (status, data) = reply(url)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
            .body(data.toResponseBody()).build()
    }.build())

    @Test fun directUsesTheNamedChoiceAndStopsAtTheFirstValidDecision() = runBlocking {
        val result = gate { 200 to jev }.evaluate(input, prefs)
        assertEquals(listOf(direct), sent)
        assertEquals("typesafe", result.provider)
        assertEquals(ConversationIntent.Correct, result.intent)
        assertEquals(0.97, result.confidence!!, 0.0001)
    }

    @Test fun routerWorksAloneAndAfterRateLimiting() = runBlocking {
        val backend = gate { if (it == direct) 429 to "{}" else 200 to jev }
        assertEquals("openrouter", backend.evaluate(input, prefs.copy(typeSafeApiKey = "")).provider)
        assertEquals("openrouter", backend.evaluate(input, prefs).provider)
        assertEquals(listOf(router, direct, router), sent)
    }

    @Test fun invalidOrUnavailableAnswersFallBackWithoutCreatingAuthority() = runBlocking {
        val backend = gate { url ->
            when (url) {
                direct -> 200 to jev.replace("Correct", "ApprovalAllow")
                router -> 503 to "{}"
                else -> 200 to luna
            }
        }
        assertEquals("openai-decisions", backend.evaluate(input, prefs).provider)
        assertEquals(listOf(direct, router, openAi), sent)
        val result = backend.evaluate(input, prefs.copy(openAiApiKey = ""))
        assertEquals("unavailable", result.provider)
        assertFalse(result.forMe)
        assertNull(result.intent)
        assertEquals(listOf(direct, router, openAi, direct, router), sent)
    }

    @Test fun missingKeysAndInventedChoicesNeverDispatchAnything() = runBlocking {
        val backend = gate { 200 to jev.replace("Correct", "Return92") }
        assertNull(backend.evaluate(input, LivePrefs()).intent)
        assertTrue(sent.isEmpty())
        assertNull(backend.evaluate(input, LivePrefs(typeSafeApiKey = "fixture-direct")).intent)
        assertEquals(listOf(direct), sent)
    }

    @Test fun aPartialCannotAuthorizeASendAndASafeReturnUsesAnOfferedId() = runBlocking {
        val backend = gate { url ->
            200 to jev.replace("Correct", if (url == direct) "SendMessage" else "Ignore")
        }
        val partial = input.copy(conversation = input.conversation!!.copy(partial = true))
        val result = backend.evaluate(partial, prefs)
        assertEquals(ConversationIntent.Ignore, result.intent)
        assertFalse(result.forMe)
        assertEquals(listOf(direct, router), sent)
        val back = gate { 200 to jev.replace("Correct", "Return0") }.evaluate(input, prefs)
        assertEquals(18L, back.returnGoalId)
    }
}
