package nl.bartvandermeeren.dudan.desktop

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.live.LiveHandoffBinding
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class LiveHandoffTest {
    private val id = "dudan_fixture"
    private val summary = "Find the renewal date"

    @Test fun requiresAnExistingLoadedBooperChat() {
        val settings = AppSettings("http://localhost", "fixture")
        val account = settings.server.placementAccount()
        val chat = Conversation(id, loaded = true)
        fun target(c: Conversation = chat, config: AppSettings = settings, owner: String? = account) =
            LiveHandoffBinding.Target.from(config, owner, id, c)
        assertNotNull(target())
        assertNull(target(chat.copy(isNew = true)))
        assertNull(target(chat.copy(loaded = false)))
        assertNull(target(chat.copy(loading = true)))
        assertNull(target(chat.copy(loadError = "offline")))
        assertNull(target(chat.copy(sessionId = "other")))
        assertNull(target(config = settings.copy(harness = Harness.Hermes)))
        assertNull(target(config = settings.copy(apiKey = "other")))
        assertNull(target(owner = null))
    }

    private class MemoryStore : FollowUpStore {
        val writes = mutableListOf<FollowUpQueue>()
        override fun read(sessionId: String) = writes.lastOrNull()
        override fun write(sessionId: String, queue: FollowUpQueue) {
            writes += Json.decodeFromString<FollowUpQueue>(Json.encodeToString(FollowUpQueue.serializer(), queue))
        }
    }

    private inner class Fixture(server: MockWebServer, val scope: CoroutineScope) {
        val posts = CopyOnWriteArrayList<RecordedRequest>()
        @Volatile var receipt = """{"run_id":"job"}"""
        @Volatile var eventDelayMs = 0L
        @Volatile var transcript = """{"session_id":"$id","data":[]}"""
        val saved = MemoryStore()
        var settings = AppSettings(server.url("/").toString(), "fixture")
        val api = HermesApi(OkHttpClient()) { settings.server }
        fun desktop() = ChatEngine(api, scope, device = TurnOrigin.Device.Desktop, store = saved) { settings }
        val engine = desktop()
        var active: String? = id
        val binding = LiveHandoffBinding(engine, scope.coroutineContext.minusKey(Job)) {
            active?.let { LiveHandoffBinding.Target.from(settings, settings.server.placementAccount(), it, engine.conversation(it).value) }
        }

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") posts += request
                    return when (request.path?.substringBefore('?')) {
                        "/api/sessions/$id/messages" -> MockResponse().setBody(transcript)
                        "/api/sessions" -> MockResponse().setBody("""{"data":[]}""")
                        "/v1/runs" -> MockResponse().setBody(receipt)
                        "/v1/runs/job" -> MockResponse().setBody("""{"session_id":"$id","status":"running"}""")
                        "/v1/runs/job/events" -> MockResponse().setHeader("Content-Type", "text/event-stream")
                            .setBodyDelay(eventDelayMs, TimeUnit.MILLISECONDS)
                            .setBody("data: {\"event\":\"run.completed\",\"output\":\"Friday\"}\n\n".repeat(2))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        }

        suspend fun load(client: ChatEngine) {
            client.load(id)
            client.conversation(id).first { it.loaded && !it.loading }
        }
    }

    private fun fixture(block: suspend Fixture.() -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val scope = CoroutineScope(coroutineContext + Job())
            try {
                withTimeout(10_000) {
                    val fixture = Fixture(server, scope)
                    fixture.load(fixture.engine)
                    fixture.block()
                }
            } finally {
                scope.coroutineContext[Job]?.cancel()
            }
        }
    }

    @Test fun refusesSwitchesEvenBackToTheOriginalThreadAndNeverCreatesAChat() = fixture {
        val old = binding.bind()!!
        binding.invalidate()
        assertFalse(old.submit(summary))
        val switched = binding.bind()!!
        active = "other"
        assertFalse(switched.submit(summary))
        active = id
        val previous = binding.bind()!!
        settings = settings.copy(apiKey = "different")
        assertFalse(previous.submit(summary))
        assertFalse(binding.bind()!!.submit("  "))
        active = null
        assertNull(binding.bind())
        assertTrue(posts.isEmpty())
    }

    @Test fun rechecksTheBindingBeforePostingAndLeavesNoRetryOnRejection() = fixture {
        var checks = 0
        assertFalse(engine.handoffLive(id, summary) { ++checks == 1 })
        assertEquals(2, checks)
        assertTrue(posts.isEmpty())
        assertTrue(engine.conversation(id).value.followUps.isEmpty)
        assertTrue(engine.conversation(id).value.messages.isEmpty())
    }

    @Test fun oneApprovedTextRunAndOneAnswerAfterPhoneReconnect() = fixture {
        val handoff = binding.bind()!!
        assertTrue(handoff.submit(summary))
        assertFalse(handoff.submit(summary))
        val chat = engine.conversation(id).first { !it.isBusy }
        assertEquals(listOf(summary, "Friday"), chat.messages.map { it.text })
        assertTrue(saved.writes.any { it.runId == "job" && it.admitting == null })
        val post = posts.single()
        assertEquals("/v1/runs", post.path)
        assertNotNull(post.getHeader("Idempotency-Key"))
        val body = Json.parseToJsonElement(post.body.readUtf8()).jsonObject
        assertEquals(id, body.getValue("session_id").jsonPrimitive.content)
        assertEquals(summary, body.getValue("input").jsonPrimitive.content)
        assertTrue(body.getValue("instructions").jsonPrimitive.content.contains("Live mode"))
        assertFalse("images" in body || "files" in body)

        // Simulate the server transcript available to a fresh phone after Windows exits.
        transcript = """{"session_id":"$id","data":[{"id":"1","role":"user","content":"$summary"},
            {"id":"2","role":"assistant","content":"Friday"}]}"""
        engine.reset()
        val phone = ChatEngine(api, scope) { settings }
        load(phone)
        phone.load(id, force = true)
        assertEquals(listOf(summary, "Friday"), phone.conversation(id).first { !it.loading }.messages.map { it.text })
        assertEquals(1, posts.size)
    }

    @Test fun uncertainAdmissionReusesTheExactRequestAfterRestart() = fixture {
        receipt = """{"run_id":""}"""
        assertFalse(binding.bind()!!.submit(summary))
        assertNotNull(saved.writes.last().admitting)
        assertFalse(binding.bind()!!.submit(summary))
        engine.reset()
        val restarted = desktop()
        load(restarted)
        assertEquals(1, posts.size)
        receipt = """{"run_id":"job","replayed":true}"""
        assertTrue(restarted.sendFollowUps(id))
        restarted.conversation(id).first { !it.isBusy }
        assertEquals(2, posts.size)
        assertEquals(posts.first().getHeader("Idempotency-Key"), posts.last().getHeader("Idempotency-Key"))
        assertEquals(posts.first().body.readUtf8(), posts.last().body.readUtf8())
    }

    @Test fun restartingWhileBusyReattachesWithoutSubmittingAgain() = fixture {
        eventDelayMs = 500
        assertTrue(binding.bind()!!.submit(summary))
        assertEquals("job", saved.writes.last().runId)
        assertFalse(binding.bind()!!.submit("Another question"))
        engine.reset()
        transcript = """{"session_id":"$id","data":[{"id":"1","role":"user","content":"$summary"}]}"""
        eventDelayMs = 0
        val restarted = desktop()
        load(restarted)
        val chat = restarted.conversation(id).first { it.messages.lastOrNull()?.text == "Friday" }
        assertEquals(listOf(summary, "Friday"), chat.messages.map { it.text })
        assertEquals(1, posts.size)
    }

    @Test fun retryCannotCrossAccountsEvenIfTheQueueWasAlreadyLoaded() = fixture {
        receipt = "{}"
        assertFalse(binding.bind()!!.submit(summary))
        settings = settings.copy(apiKey = "other")
        assertTrue(engine.sendFollowUps(id))
        engine.conversation(id).first { !it.isBusy }
        assertEquals(1, posts.size)
    }
}
