package nl.bartvandermeeren.dudan

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.chat.*
import nl.bartvandermeeren.dudan.data.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SecretAttachmentTest {
    private val marker = "synthetic-only-94271"
    private val secret = ChatSecret("BUILD_TOKEN", marker)
    private val public = "Check access\n\n🔒 BUILD_TOKEN"
    private val server = MockWebServer()
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val calls = CopyOnWriteArrayList<RecordedRequest>()
    private val saved = CopyOnWriteArrayList<FollowUpQueue>()
    private val inspected = CopyOnWriteArrayList<String>()
    private lateinit var settings: AppSettings
    private lateinit var engine: ChatEngine
    private var admit: (RecordedRequest) -> MockResponse = { request ->
        val id = body(request).getValue("session_id")
        MockResponse().setResponseCode(202)
            .setBody("""{"run_id":"run_1234","session_id":$id,"status":"queued","replayed":false}""")
    }
    private var event = """{"event":"run.completed","output":"Access checked"}"""
    private val wait = CountDownLatch(1)
    private var blockCreate = false
    private var version = "1"

    @Before fun setup() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls += request
                return when (request.path) {
                    "/v1/capabilities" -> MockResponse().setBody(
                        """{"features":{"secret_attachments":{"version":$version},"message_references":{"version":1}}}""")
                    "/api/sessions" -> {
                        if (blockCreate) wait.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(201).setBody("{}")
                    }
                    "/v1/secret-runs" -> admit(request)
                    "/v1/runs/run_1234/events" -> MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("data: $event\n\n")
                    "/v1/runs/run_1234" -> MockResponse().setBody("""{"status":"completed","output":"Recovered"}""")
                    else -> MockResponse().setBody("""{"data":[]}""")
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        settings = AppSettings("http://127.0.0.1:${server.port}", "fake-account")
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            inspected += chain.request().url.encodedPath
            chain.proceed(chain.request())
        }.build()
        val store = object : FollowUpStore {
            override fun read(sessionId: String): FollowUpQueue? = null
            override fun write(sessionId: String, queue: FollowUpQueue): Boolean {
                saved += queue
                return true
            }
        }
        engine = ChatEngine(HermesApi(http) { settings.server }, scope, store = store) { settings }
    }

    @After fun close() {
        wait.countDown()
        scope.cancel()
        dispatcher.close()
        server.shutdown()
    }

    private fun body(request: RecordedRequest) = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject

    private suspend fun probe() {
        withContext(dispatcher) { engine.discoverFeatures() }
        withTimeout(5_000) { engine.sessions.first { it.messageReferences } }
    }

    private suspend fun finish(id: String): Conversation = withTimeout(8_000) {
        val state = withContext(dispatcher) { engine.conversation(id) }
        state.first { it.messages.isNotEmpty() && !it.isBusy && it.activeRunId == null }
    }

    @Test fun limitsUseUtf8BytesAndDebugStringsNeverContainValues() {
        assertTrue(ChatSecret.validName("A" + "0".repeat(47)))
        for (name in listOf("", "_X", "5X", "bad", "X ", "X\n", "A".repeat(49))) {
            assertFalse(ChatSecret.validName(name))
            assertTrue(runCatching { ChatSecret(name, marker) }.isFailure)
        }
        assertTrue(ChatSecret.validValue("é".repeat(2048)))
        for (value in listOf("", "   ", "a\u0000", "b\rc", "a\nb", "é".repeat(2049), "\ud800")) {
            assertFalse(ChatSecret.validValue(value))
            assertTrue(runCatching { ChatSecret("NAME", value) }.isFailure)
        }
        assertFalse(listOf(secret).toString().contains(marker))
    }

    @Test fun capabilityIsBoundToHarnessAccountAndVersion() = runBlocking {
        assertFalse(engine.sessions.value.secretAttachments)
        settings = settings.copy(harness = Harness.Hermes)
        probe()
        assertFalse(engine.sessions.value.secretAttachments)
        withContext(dispatcher) { engine.reset() }
        settings = settings.copy(harness = Harness.Booper)
        version = "1.5"
        probe()
        assertFalse(engine.sessions.value.secretAttachments)
        withContext(dispatcher) { engine.reset() }
        version = "1"
        probe()
        assertTrue(engine.sessions.value.secretAttachments)
        withContext(dispatcher) {
            engine.reset()
            assertFalse(engine.sessions.value.secretAttachments)
            assertFalse(engine.send(engine.startNew(), public, secrets = listOf(secret)))
        }
    }

    @Test fun onlyHttpsOrExplicitLoopbackReceivesTheCapability() = runBlocking {
        val local = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"features":{"secret_attachments":{"version":1},"message_references":{"version":1}}}""".toResponseBody())
                .build()
        }.build()
        suspend fun available(url: String, debug: Boolean = false): Boolean {
            val config = settings.copy(serverUrl = url)
            val probe = ChatEngine(HermesApi(local) { config.server }, scope, allowDebugSecretLoopback = debug) { config }
            withContext(dispatcher) { probe.discoverFeatures() }
            return withTimeout(5_000) { probe.sessions.first { it.messageReferences }.secretAttachments }
        }
        assertTrue(available("https://example.invalid"))
        assertTrue(available("http://[::1]:8100"))
        assertTrue(available("http://10.0.2.2:8100", debug = true))
        assertFalse(available("http://10.0.2.2:8100"))
        assertFalse(available("http://127.0.0.1.example.invalid", debug = true))
        assertFalse(available("http://localhost", debug = true))
        assertFalse(available("http://192.168.0.12", debug = true))
        assertFalse(available("https://user:pass@example.invalid"))
    }

    @Test fun onlyAnIdleTextTurnCanUseTheDedicatedRequest() = runBlocking {
        probe()
        val quote = MessageQuote("source", "original", "The decision")
        val value = "  value-with-edges  "
        val items = mutableListOf(secret, ChatSecret("SECOND", value), ChatSecret("PIN", "1234"))
        val id = withContext(dispatcher) {
            val id = engine.startNew()
            assertFalse(engine.send(id, public, secrets = listOf(secret, secret)))
            assertFalse(engine.send(id, public, secrets = (1..5).map { ChatSecret("NAME_$it", marker) }))
            assertFalse(engine.send(id, public + marker, secrets = items))
            assertFalse(engine.send(id, public, secrets = items, quote = quote.copy(excerpt = marker)))
            assertFalse(engine.send(id, public, secrets = items, origin = TurnOrigin(TurnOrigin.Surface.Live)))
            assertFalse(engine.send(id, public, secrets = items, images = listOf(PreparedImage.of(byteArrayOf(1)))))
            assertFalse(engine.send(id, public, secrets = items, files = listOf(FileRef("x", "text/plain", 1, "/x"))))
            assertFalse(engine.send(id, public, secrets = items, replay = ChatEngine.ScreenReplay(settings.server, "x", { error("Shared") }, {})))
            assertTrue(engine.conversation(id).value.messages.isEmpty())
            assertTrue(engine.send(id, public, secrets = items, quote = quote))
            items.clear()
            assertFalse(engine.send(id, public, secrets = listOf(secret)))
            id
        }
        val result = finish(id)
        assertEquals("Access checked", result.messages.last().text)
        assertEquals(public, result.messages.first().text)
        assertFalse(result.toString().contains(marker))
        assertTrue(saved.any { it.runId == "run_1234" })
        assertTrue(saved.all { it.admitting == null && marker !in it.toString() })
        assertFalse("/v1/secret-runs" in inspected)
        val request = calls.single { it.path == "/v1/secret-runs" }
        assertEquals("POST", request.method)
        assertTrue(request.getHeader("Idempotency-Key")!!.isNotBlank())
        assertEquals("no-store", request.getHeader("Cache-Control"))
        val raw = body(request)
        assertEquals(public, raw["input"]!!.jsonPrimitive.content)
        assertEquals("original", raw["quote"]!!.jsonObject["message_id"]!!.jsonPrimitive.content)
        assertFalse((raw - "secrets").toString().contains(marker))
        val pairs = raw["secrets"]!!.jsonArray.map { it.jsonObject }
        assertTrue(pairs.all { it.keys == setOf("name", "value") })
        assertEquals(listOf(marker, value, "1234"), pairs.map { it["value"]!!.jsonPrimitive.content })
        assertFalse(calls.any { it.path != "/v1/secret-runs" && marker in it.body.clone().readUtf8() })
    }

    @Test fun noRetryRedirectFallbackOrReflectedErrorEvenWithAQuote() = runBlocking {
        probe()
        for (code in listOf(307, 503, 404, 200, 202)) {
            admit = { req ->
                MockResponse().setResponseCode(code).setHeader("Retry-After", "0").setHeader("Location", "/leak")
                    .setBody("""{"session_id":${body(req)["session_id"]},"run_id":"$marker","status":"queued","replayed":false,"error":{"message":"$marker"}}""")
            }
            val before = calls.count { it.path == "/v1/secret-runs" }
            val id = withContext(dispatcher) {
                engine.startNew().also {
                    assertTrue(engine.send(it, public, quote = MessageQuote("source", "original", "Decision"), secrets = listOf(secret)))
                }
            }
            val result = finish(id)
            assertEquals(MessageState.Failed, result.messages.last().state)
            assertNull(result.retryId)
            assertFalse(result.toString().contains(marker))
            withContext(dispatcher) {
                engine.retry(id)
                assertEquals(result.messages, engine.conversation(id).value.messages)
            }
            assertEquals(before + 1, calls.count { it.path == "/v1/secret-runs" })
        }
        assertFalse(calls.any { it.path == "/leak" || it.path!!.startsWith("/v1/runs") || it.path!!.endsWith("/chat/stream") })
        assertFalse(saved.toString().contains(marker))
    }

    @Test fun switchingAccountsBeforeThePostStopsTheTurn() = runBlocking {
        probe()
        blockCreate = true
        val id = withContext(dispatcher) {
            engine.startNew().also { assertTrue(engine.send(it, public, secrets = listOf(secret))) }
        }
        withTimeout(5_000) { while (calls.none { it.path == "/api/sessions" }) delay(10) }
        withContext(dispatcher) { settings = settings.copy(apiKey = "other-account") }
        wait.countDown()
        assertEquals(MessageState.Failed, finish(id).messages.last().state)
        assertFalse(engine.sessions.value.secretAttachments)
        assertFalse(calls.any { it.path == "/v1/secret-runs" || it.path == "/v1/runs" })
    }

    @Test fun droppedStreamOnlyReadsTheAdmittedRun() = runBlocking {
        event = """{"event":"run.started","run_id":"run_1234"}"""
        probe()
        val id = withContext(dispatcher) {
            engine.startNew().also { assertTrue(engine.send(it, public, secrets = listOf(secret))) }
        }
        val state = withContext(dispatcher) { engine.conversation(id) }
        withTimeout(5_000) { state.first { it.activeRunId == "run_1234" } }
        withContext(dispatcher) { assertNull(engine.steerableRunId(id)) }
        assertEquals("Recovered", finish(id).messages.last().text)
        assertEquals(1, calls.count { it.path == "/v1/secret-runs" })
        assertFalse(calls.any { it.path == "/v1/runs" || marker in it.path.orEmpty() })
    }

    @Test fun failedRunDetailsAreNeverCopiedIntoTheChat() = runBlocking {
        event = """{"event":"run.failed","output":"$marker","error":"$marker"}"""
        probe()
        val id = withContext(dispatcher) {
            engine.startNew().also { assertTrue(engine.send(it, public, secrets = listOf(secret))) }
        }
        val chat = finish(id)
        assertEquals(MessageState.Failed, chat.messages.last().state)
        assertNull(chat.retryId)
        assertFalse(chat.toString().contains(marker))
    }

    @Test fun restartDuringASecretRunCanOnlyReattach() = verifyReattachment(savedReceipt = true)

    @Test fun restartBeforeTheReceiptUsesTheServerFlag() = verifyReattachment(savedReceipt = false)

    private fun verifyReattachment(savedReceipt: Boolean) = runBlocking {
        event = """{"event":"run.started","run_id":"run_1234"}"""
        probe()
        val id = withContext(dispatcher) {
            engine.startNew().also { assertTrue(engine.send(it, public, secrets = listOf(secret))) }
        }
        val original = withContext(dispatcher) { engine.conversation(id) }
        withTimeout(5_000) { original.first { it.messages.lastOrNull()?.reconnecting == true } }
        withContext(dispatcher) { engine.reset() }
        val record = Json.encodeToString(FollowUpQueue.serializer(), saved.last())
        assertFalse(marker in record)
        val store = object : FollowUpStore {
            override fun read(sessionId: String) = if (savedReceipt) Json.decodeFromString(FollowUpQueue.serializer(), record) else null
            override fun write(sessionId: String, queue: FollowUpQueue): Boolean {
                saved += queue
                return true
            }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls += request
                return when (request.path) {
                    "/api/sessions/$id/messages" -> MockResponse().setBody(
                        """{"active_run_id":"run_1234","data":[{"role":"user","id":"row","content":${JsonPrimitive(public)}}]}""")
                    "/v1/runs/run_1234" -> MockResponse().setBody("""{"status":"running","has_secrets":${!savedReceipt}}""")
                    "/v1/runs/run_1234/events" -> {
                        wait.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("data: {\"event\":\"run.failed\",\"error\":\"$marker\"}\n\n")
                    }
                    else -> MockResponse().setBody("""{"data":[]}""")
                }
            }
        }
        engine = ChatEngine(HermesApi(OkHttpClient()) { settings.server }, scope, store = store) { settings }
        val restored = withContext(dispatcher) {
            engine.load(id)
            engine.conversation(id)
        }
        withTimeout(5_000) { restored.first { it.activeRunId == "run_1234" } }
        withContext(dispatcher) { assertNull(engine.steerableRunId(id)) }
        wait.countDown()
        val failed = finish(id)
        assertEquals(MessageState.Failed, failed.messages.last().state)
        assertNull(failed.retryId)
        assertFalse(marker in failed.toString())
        withContext(dispatcher) { engine.retry(id) }
        assertEquals(1, calls.count { it.path == "/v1/secret-runs" })
        assertFalse(calls.any { it.path == "/v1/runs" })
        assertFalse(saved.last().secretRun)
    }
}
