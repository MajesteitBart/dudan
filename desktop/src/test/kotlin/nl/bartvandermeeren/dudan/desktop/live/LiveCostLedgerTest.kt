package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.net.InetAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.ui.settings.usdMicros
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiveCostLedgerTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root
    private val ledger by lazy { LiveCostLedger(dir) }
    private val prefs = LivePrefs(openAiApiKey = "synthetic-key", sttApiKey = "fake-speech", geminiApiKey = "fake-google")
    private val plan = PlannerRequest("test", HelperFrame(jpegB64 = "AA=="), emptyList(), emptyList(), 1)

    private fun funded(service: LiveService, base: LivePrefs = prefs, cap: Long = 100, funds: Long = cap) =
        base.copy(billing = ledger.approve(base, service, cap, funds, 10))

    private fun fake(reply: (Request) -> Pair<Int, String>) = OkHttpClient.Builder().addInterceptor { chain ->
        val (status, body) = reply(chain.request())
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(status).message("synthetic").body(body.toResponseBody()).build()
    }.build()

    @Test fun concurrentClientsAndAbandonedHoldsCannotOverspend() = runBlocking {
        val paid = funded(LiveService.Luna)
        val results = List(40) {
            async(Dispatchers.IO) {
                runCatching { LiveCostLedger(dir).reserve(paid, LiveService.Luna) }.getOrNull()
            }
        }.awaitAll().filterNotNull()
        assertEquals(10, results.size)
        assertEquals(100L, LiveCostLedger(dir).usedMicros(paid.billing))
        results[0].cancelBeforeDispatch()
        results[1].settle(2, 20, 3)
        results[1].settle(9)
        results[2].close()
        assertEquals(82L, LiveCostLedger(dir).usedMicros(paid.billing))
        assertEquals(20L, ledger.charges(paid.billing).values.single().inputTokens)
        val other = funded(LiveService.Gemini, paid)
        LiveCostLedger(dir).reserveGemini(other, "gemini-4-live").use { it.settle(10, 90, 50, 2000) }
        assertThrows(LiveCostException::class.java) { ledger.reserve(paid, LiveService.Luna) }
        assertFalse(File(dir, "live-costs.json").readText().contains("synthetic-key"))
        Unit
    }

    @Test fun settingsKeepGrantsAcrossRestartAndRemoveThemWhenKeyChanges() = runBlocking {
        val paid = funded(LiveService.Planner)
        DesktopSettings(dir).setLivePrefs { paid }
        val reopened = DesktopSettings(dir)
        assertEquals(paid.billing, reopened.prefs.value.live.billing)
        assertTrue(reopened.prefs.value.live.meteredPlanner)
        val sent = ledger.reserve(paid, LiveService.Planner)
        reopened.setLivePrefs { it.copy(openAiApiKey = "new-synthetic") }
        assertThrows(LiveCostException::class.java) { ledger.reserve(paid, LiveService.Planner) }
        sent.settle(4)
        assertEquals(4L, ledger.usedMicros(paid.billing))
        assertFalse(DesktopSettings(dir).prefs.value.live.meteredPlanner)
    }

    @Test fun changedAccountModelOrPriceCannotUseOldApproval() {
        val paid = funded(LiveService.Planner, funds = 10)
        ledger.reserve(paid, LiveService.Planner).close()
        listOf(paid.copy(openAiApiKey = "another"), paid.copy(plannerBaseUrl = "https://example.invalid"),
            paid.copy(plannerServiceTier = "default"), paid.copy(plannerModel = "other"),
            paid.copy(billing = paid.billing.copy(month = "")), paid.copy(billing = paid.billing.copy(providerLimits = emptyMap())),
        ).forEach { changed ->
            assertThrows(LiveCostException::class.java) { ledger.reserve(changed, LiveService.Planner) }
        }
        val changed = funded(LiveService.Luna, paid.copy(openAiApiKey = "another"), funds = 10)
        assertThrows(LiveCostException::class.java) { ledger.reserve(changed, LiveService.Luna) }
        assertThrows(LiveCostException::class.java) { ledger.approve(prefs, LiveService.Luna, 100, 100, 0) }
        assertThrows(LiveCostException::class.java) { ledger.reserveGemini(funded(LiveService.Gemini), "different") }
    }

    @Test fun expiredFundingCorruptHistoryAndMissingLedgerFailClosed() {
        val paid = funded(LiveService.Luna)
        val later = LiveCostLedger(dir, Clock.fixed(Instant.parse("2099-02-01T00:00:00Z"), ZoneOffset.UTC))
        assertThrows(LiveCostException::class.java) { later.reserve(paid, LiveService.Luna) }
        val file = File(dir, "live-costs.json")
        file.writeText("{}")
        assertThrows(LiveCostException::class.java) { ledger.reserve(paid, LiveService.Luna) }
        assertTrue(file.delete())
        assertThrows(LiveCostException::class.java) { ledger.reserve(paid, LiveService.Luna) }
        assertThrows(LiveCostException::class.java) { funded(LiveService.Luna, paid) }
    }

    @Test fun overrunIsRecordedAndPausesFurtherDispatch() {
        val paid = funded(LiveService.Luna)
        val pending = ledger.reserve(paid, LiveService.Luna)
        assertThrows(LiveCostException::class.java) { pending.settle(12) }
        assertEquals(12L, ledger.usedMicros(paid.billing))
        assertThrows(LiveCostException::class.java) { LiveCostLedger(dir).reserve(paid, LiveService.Luna) }
    }

    @Test fun plannerNeedsItsOwnApprovalAndUsesLowPriorityAstra() = runBlocking {
        val calls = AtomicInteger()
        val http = fake { req ->
            calls.incrementAndGet()
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            assertTrue(body.contains("\"model\":\"gpt-6.3-astra\""))
            assertTrue(body.contains("\"effort\":\"low\""))
            assertTrue(body.contains("\"service_tier\":\"priority\""))
            assertTrue(body.contains("\"store\":false"))
            200 to """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":45,"output_tokens":5}}}

"""
        }
        val planner = StreamingPlanner(http, preferWebSocket = false, ledger = ledger)
        val speechOnly = funded(LiveService.OpenAiSpeech)
        assertTrue(runCatching { planner.streamPlan(plan, speechOnly).toList() }.isFailure)
        assertEquals(0, calls.get())
        val paid = funded(LiveService.Planner, speechOnly)
        planner.streamPlan(plan, paid).toList()
        assertEquals(1, calls.get())
        assertEquals(45L, ledger.charges(paid.billing).values.single().inputTokens)
    }

    @Test fun lunaSeesContextAndFailurePreservesGoal() = runBlocking {
        val calls = AtomicInteger()
        val gate = DecisionGate(fake { req ->
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            assertTrue(body.contains("gpt-6-luna") && body.contains("first window") && body.contains("nee"))
            assertTrue(body.contains("\"questions\"") && body.contains("\"choices\""))
            if (calls.incrementAndGet() == 1) 200 to """{"answers":[{"type":"choice","name":"route","choice":"cancel"}],"usage":{"input_tokens":12}}"""
            else 500 to ""
        }, ledger = ledger)
        val paid = funded(LiveService.Luna)
        val input = DecisionInput("nee", acting = true, alwaysOn = true, currentGoal = "first window")
        assertTrue(gate.evaluate(input, paid).cancelTask)
        assertEquals(LiveRoute.Ignore, gate.evaluate(input, paid).route)
        assertEquals(LiveRoute.Ignore, gate.evaluate(input.copy(utterance = "click"), prefs).route)
        assertEquals(2, calls.get())
        assertEquals(20L, ledger.usedMicros(paid.billing))
        assertEquals(12L, ledger.charges(paid.billing).values.single().inputTokens)
        val cancel = parseDecisionResponse(Json.parseToJsonElement("""{"route":"ignore","cancel_task":true}"""), 1, "fake")
        assertTrue(cancel.forMe && cancel.cancelTask)
        assertEquals(LiveRoute.Ignore, parseDecisionResponse(Json.parseToJsonElement("{}"), 0, "fake").route)
    }

    @Test fun eachSpeechAttemptReservesEvenForFallbackAndBiasRetry() = runBlocking {
        for (provider in SttProvider.entries) {
            val service = if (provider == SttProvider.OpenAi) LiveService.OpenAiSpeech else LiveService.MistralSpeech
            val paid = funded(service, prefs.copy(sttProvider = provider), funds = 20)
            val calls = AtomicInteger()
            val client = SpeechTranscriber(fake {
                if (calls.incrementAndGet() == 1) 422 to "" else 200 to """{"text":"nee, prima zo"}"""
            }, ledger)
            assertEquals("nee, prima zo", client.transcribe(ByteArray(32044), paid).text)
            assertTrue(runCatching { client.transcribe(ByteArray(32044), paid) }.exceptionOrNull() is LiveCostException)
            assertEquals(2, calls.get())
        }
        assertEquals(40L, ledger.usedMicros(funded(LiveService.Luna).billing))
        assertTrue(ledger.charges(funded(LiveService.Luna).billing).values.all { it.audioMillis >= 1000 })
    }

    @Test fun transportDoesNotReplay503UnderOneReservation() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setBody("""{"route":"screen_action"}"""))
            val base = prefs.copy(plannerBaseUrl = server.url("/v1").toString())
            val paid = funded(LiveService.Luna, base)
            val gate = DecisionGate(OkHttpClient(), ledger = ledger)
            assertEquals(LiveRoute.Ignore, gate.evaluate(DecisionInput("open"), paid).route)
            assertEquals(1, server.requestCount)
            assertEquals(10L, ledger.usedMicros(paid.billing))
        }
    }

    @Test fun websocketHandshakeFailureReleasesOnlyUnsentReservationForSse() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setResponseCode(400))
            server.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
            val base = prefs.copy(plannerBaseUrl = server.url("/v1").toString())
            val paid = funded(LiveService.Planner, base, cap = 10)
            val planner = StreamingPlanner(OkHttpClient(), ledger = ledger)
            planner.streamPlan(plan, paid).toList()
            assertEquals(2, server.requestCount)
            assertEquals(10L, ledger.usedMicros(paid.billing))
            assertTrue(runCatching { planner.streamPlan(plan, paid).toList() }.exceptionOrNull() is LiveCostException)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun subscriptionResolverCannotSilentlySwitchToSpeechKey() = runBlocking {
        val calls = AtomicInteger()
        val http = fake { request ->
            calls.incrementAndGet()
            assertEquals("Bearer refreshed", request.header("Authorization"))
            200 to "data: [DONE]\n\n"
        }
        val signedIn = prefs.copy(chatGpt = ChatGptAuth(clientId = "fake", accessToken = "synthetic-token"))
        val badResolver = StreamingPlanner(http, { it.openAiApiKey }, preferWebSocket = false, ledger = ledger)
        assertTrue(runCatching { badResolver.streamPlan(plan, signedIn).toList() }.isFailure)
        assertEquals(0, calls.get())
        val subscription = StreamingPlanner(http, { "refreshed" }, preferWebSocket = false, ledger = ledger)
        subscription.streamPlan(plan, signedIn).toList()
        assertEquals(1, calls.get())
        assertFalse(File(dir, "live-costs.json").exists())
    }

    @Test fun customRouterAndLanguageRetryCannotBypassLimit() = runBlocking {
        val custom = prefs.copy(decisionProvider = DecisionProvider.JevClef, decisionApiKey = "fake",
            decisionEndpoint = "https://example.invalid/decide")
        val calls = AtomicInteger()
        val http = fake { request ->
            calls.incrementAndGet()
            if (request.url.host == "example.invalid") 200 to """{"route":"ignore","usage":{"output_tokens":3}}"""
            else 200 to """{"language":"fr","text":"bonjour"}"""
        }
        val gate = DecisionGate(http, ledger = ledger)
        assertEquals("unavailable", gate.evaluate(DecisionInput("open"), custom).provider)
        assertEquals("unavailable", gate.evaluate(DecisionInput("open"), custom.copy(decisionEndpoint = "invalid")).provider)
        val paid = funded(LiveService.JevClef, custom)
        assertEquals("jev-clef", gate.evaluate(DecisionInput("open"), paid).provider)
        val voice = funded(LiveService.OpenAiSpeech, paid, cap = 20)
        val result = runCatching { SpeechTranscriber(http, ledger).transcribe(ByteArray(32044), voice) }
        assertTrue(result.exceptionOrNull() is LiveCostException)
        assertEquals(2, calls.get())
        assertEquals(20L, ledger.usedMicros(voice.billing))
    }

    @Test fun damagedHistoryStillAllowsRemovingTheSavedKey() = runBlocking {
        val paid = funded(LiveService.Planner)
        val store = DesktopSettings(dir)
        store.setLivePrefs { paid }
        File(dir, "live-costs.json").writeText("damaged")
        store.setLivePrefs { it.copy(openAiApiKey = "") }
        val restored = DesktopSettings(dir).prefs.value.live
        assertTrue(restored.openAiApiKey.isEmpty())
        assertFalse(restored.meteredPlanner)
    }

    @Test fun exactDecimalLimitsSupportBothLocales() {
        assertEquals(1L, "0,000001".usdMicros())
        assertEquals(12340000L, "12.34".usdMicros())
        listOf("", "0", "-1", "1.0000001", "1E9", "NaN", "9999999999999").forEach { assertNull(it.usdMicros()) }
    }
}
