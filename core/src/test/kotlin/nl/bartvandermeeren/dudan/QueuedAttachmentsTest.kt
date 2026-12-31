package nl.bartvandermeeren.dudan

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.FollowUpImages
import nl.bartvandermeeren.dudan.chat.FollowUpNotice
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.chat.QueuedFile
import nl.bartvandermeeren.dudan.chat.QueuedImage
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.FileRef
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.MessageQuote
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Photos and files that wait behind a running turn, against a scripted Booper. */
class QueuedAttachmentsTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var server: MockWebServer
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var settings: AppSettings
    private val turns = CopyOnWriteArrayList<Triple<String, String?, String>>()
    private val steers = CopyOnWriteArrayList<Triple<String, String?, String>>()
    private val creations = CopyOnWriteArrayList<String>()
    private val finish = CountDownLatch(1)

    private val photo = PreparedImage.of(byteArrayOf(-1, -40, -1, 1, 2, 3))
    private val other = PreparedImage.of(byteArrayOf(-1, -40, -1, 9, 9, 9))
    private val pdf = QueuedFile(FileRef("plan.pdf", "application/pdf", 9, "/files/plan.pdf"), "upload-1")

    /** What survives a restart: JSON, and sealed files. */
    private inner class Disk : FollowUpStore {
        val queues = mutableMapOf<String, String>()
        val dir: File = folder.newFolder()
        var broken = false
        var queueBroken = false
        private fun flip(bytes: ByteArray) = ByteArray(bytes.size) { (bytes[it].toInt() xor 85).toByte() }
        override fun read(sessionId: String) = queues[sessionId]?.let { Json.decodeFromString<FollowUpQueue>(it) }
        override fun write(sessionId: String, queue: FollowUpQueue): Boolean {
            if (queueBroken) return false
            queues[sessionId] = Json.encodeToString(queue)
            return true
        }
        override fun images(sessionId: String) =
            FollowUpImages(File(dir, sessionId), { if (broken) throw java.io.IOException("full") else flip(it) }, ::flip)
        fun files(sessionId: String) = File(dir, sessionId).list().orEmpty().toList()
    }

    private val disk by lazy { Disk() }

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        settings = AppSettings(serverUrl = server.url("/").toString(), apiKey = "secret-key-1234567", harness = Harness.Booper)
    }

    @After fun tearDown() {
        finish.countDown()
        scopes.forEach { it.cancel() }
        dispatcher.close()
        server.shutdown()
    }

    private fun engine(store: FollowUpStore = disk): ChatEngine {
        val scope = CoroutineScope(SupervisorJob() + dispatcher).also(scopes::add)
        return ChatEngine(HermesApi(OkHttpClient()) { settings.server }, scope, store = store) { settings }
    }

    private fun sse(vararg events: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(events.joinToString("") { "data: $it\n\n" })

    /** The first turn runs until [finish]. [refuse] can answer a later turn instead of admitting it. */
    private fun serve(
        refuse: (Int) -> MockResponse? = { null },
        steerTaken: (Int) -> Boolean = { true },
        holdFirstSteer: CountDownLatch? = null,
        firstSteerArrived: CountDownLatch? = null,
    ) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                val session = path.split("/").getOrNull(3)
                return when {
                    path == "/v1/capabilities" -> MockResponse().setBody("""{"features":{"message_references":{"version":1}}}""")
                    path == "/v1/runs" || path.endsWith("/chat/stream") -> {
                        turns += Triple(path, request.getHeader("Idempotency-Key"), request.body.readUtf8())
                        val n = turns.size
                        refuse(n)?.let { return it }
                        if (path == "/v1/runs") MockResponse().setBody("""{"run_id":"r$n"}""")
                        else sse("""{"event":"run.started","run_id":"r$n","session_id":"$session"}""", """{"event":"run.completed","output":"answer $n"}""")
                    }
                    path == "/v1/runs/r1/steer" -> {
                        val raw = request.body.readUtf8()
                        steers += Triple(path, request.getHeader("Idempotency-Key"), raw)
                        val idx = steers.size
                        if (idx == 1) {
                            firstSteerArrived?.countDown()
                            holdFirstSteer?.await(8, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody("""{"accepted":true,"run_id":"r1","input_id":"in-$idx"}""")
                    }
                    path == "/v1/runs/r1/events" -> {
                        finish.await(8, TimeUnit.SECONDS)
                        sse("""{"event":"run.completed","output":"answer 1"}""")
                    }
                    path.endsWith("/events") -> sse("""{"event":"run.completed","output":"answer ${path.split("/")[3].drop(1)}"}""")
                    path == "/v1/runs/r1" -> {
                        val list = steers.indices.joinToString(",") { i -> """{"input_id":"in-${i + 1}","taken":${steerTaken(i + 1)}}""" }
                        MockResponse().setBody("""{"run_id":"r1","status":"completed","steers":[$list]}""")
                    }
                    path.startsWith("/v1/runs/") -> MockResponse().setBody("""{"run_id":"${path.split("/")[3]}","status":"completed"}""")
                    path.endsWith("/messages") -> MockResponse().setBody("""{"session_id":"$session","data":[]}""")
                    path == "/api/sessions" && request.method == "POST" -> {
                        creations += request.body.readUtf8()
                        MockResponse().setBody("{}")
                    }
                    path == "/api/sessions" && request.method == "GET" -> MockResponse().setBody("""{"data":[]}""")
                    else -> MockResponse().setBody("{}")
                }
            }
        }
    }

    /** A killed process saves nothing on its way out, unlike a cancelled scope. */
    private suspend fun kill() {
        val left = disk.queues.toMap()
        scopes.last().cancel()
        withContext(dispatcher) { delay(50) }
        disk.queues.putAll(left)
    }

    private suspend fun ChatEngine.busyChat(): String {
        val id = withContext(dispatcher) { startNew().also { send(it, "question") } }
        withTimeout(8000) { conversation(id).first { it.activeRunId == "r1" } }
        return id
    }

    private suspend fun ChatEngine.queue(id: String, text: String, images: List<PreparedImage> = emptyList(), files: List<QueuedFile> = emptyList()) =
        withContext(dispatcher) { queueFollowUp(id, text, images, files) }

    private suspend fun ChatEngine.waitFor(id: String, answer: String) =
        withTimeout(8000) { conversation(id).first { !it.isBusy && it.messages.lastOrNull()?.text == answer } }

    @Test fun eachMessageKeepsItsOwnFilesAndPhotosNeverSteer() {
        val queue = FollowUpQueue().enqueue("a", "one").enqueue("b", "two").enqueue("c", "", images = listOf(QueuedImage("p")))
            .enqueue("d", "read this", files = listOf(pdf)).enqueue("e", "three").enqueue("f", " ")
        assertEquals(5, queue.items.size)
        assertNull(queue.beginSteer("c", "run"))
        val steeredFile = queue.beginSteer("d", "run")!!
        assertTrue("/files/plan.pdf" in steeredFile.items.first { it.id == "d" }.steerInput)
        val returned = steeredFile.steerAccepted("d", "in-d").runEnded("run", null, mapOf("in-d" to false))
        assertEquals(listOf(pdf), returned.items.first { it.id == "d" }.files)
        val batches = generateSequence(queue.drain()) { it.first.drain() }.map { it.second }.toList()
        assertEquals(listOf("one\ntwo", "", "read this", "three"), batches.map { it.text })
        assertEquals(listOf(0, 1, 0, 0), batches.map { it.images.size })
        assertEquals(listOf(pdf.ref), batches[2].files)
        assertEquals(4, batches.map { it.idempotencyKey }.toSet().size)
        val old = Json.decodeFromString<FollowUpQueue>("""{"items":[{"id":"x","text":"kept"}],"runId":"r"}""")
        assertEquals("kept", old.waiting.single().text)
    }

    @Test fun jumpBeyondLatestPageUsesTheAuthorizedSourceAndKeepsTheStreamedBubble() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                requests += request.method + " " + url.encodedPath
                return when (url.encodedPath) {
                    "/v1/capabilities" -> MockResponse().setBody("""{"features":{"message_references":{"version":1}}}""")
                    "/api/sessions" -> MockResponse().setBody("""{"data":[{"id":"main","title":"Agent","main_chat":true}]}""")
                    "/v1/runs" -> MockResponse().setBody("""{"run_id":"run"}""")
                    "/v1/runs/run/events" -> sse("""{"event":"run.completed","output":"Answer"}""")
                    "/api/sessions/main/messages" -> when (url.queryParameter("around")) {
                        "early:1" -> MockResponse().setBody("""{"session_id":"main","data":[{"id":"early:1","role":"assistant","content":"Early"}]}""")
                        "other" -> MockResponse().setBody("""{"session_id":"other","data":[{"id":"other","role":"assistant","content":"Wrong"}]}""")
                        else -> MockResponse().setBody("""{"session_id":"main","data":[
                            {"id":"q","role":"user","content":"Question"},{"id":"a","role":"assistant","content":"Answer"}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val engine = engine()
        withContext(dispatcher) {
            engine.discoverFeatures()
            engine.refreshSessions()
        }
        withTimeout(8000) { engine.sessions.first { it.loadedOnce && it.messageReferences } }
        withContext(dispatcher) {
            engine.deleteSession("main")
            engine.renameSession("main", "Rename")
            engine.setPinned("main", false)
            engine.send("main", "Question")
        }
        val streamed = engine.waitFor("main", "Answer").messages.last().id
        val loaded = withTimeout(8000) { engine.conversation("main").first { it.messages.lastOrNull()?.serverId == "a" } }
        assertEquals(streamed, loaded.messages.last().id)
        suspend fun jump(row: String): String? {
            val result = CompletableDeferred<String?>()
            withContext(dispatcher) { engine.loadAround("main", row) { result.complete(it) } }
            return withTimeout(8000) { result.await() }
        }
        assertEquals("h_early:1", jump("early:1"))
        assertEquals(listOf("Early", "Question", "Answer"), engine.conversation("main").value.messages.map { it.text })
        withContext(dispatcher) { engine.load("main") }
        assertNull(jump("other"))
        assertEquals("h_early:1", engine.conversation("main").value.messages.first().id)
        assertFalse(engine.conversation("main").value.messages.any { it.text == "Wrong" })
        assertFalse(requests.any { it.startsWith("PATCH") || it.startsWith("DELETE") })
        withContext(dispatcher) { engine.reset() }
        assertFalse(engine.sessions.value.messageReferences)
        assertTrue(engine.listings.replayCache.isEmpty())
    }

    @Test fun savedQuoteNeverTurnsIntoAnUnquotedSendOnAnOlderServer() = runBlocking {
        val quote = MessageQuote("main", "job:1", "Decision")
        disk.write("main", FollowUpQueue().enqueue("q", "Why?", quote = quote))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST") turns += Triple(request.path!!, null, request.body.readUtf8())
                return MockResponse().setBody("""{"data":[]}""")
            }
        }
        val engine = engine()
        withContext(dispatcher) { engine.load("main") }
        withTimeout(8000) { engine.conversation("main").first { !it.followUps.isEmpty } }
        withContext(dispatcher) { assertTrue(engine.sendFollowUps("main")) }
        val held = withTimeout(8000) { engine.conversation("main").first { it.followUpError == FollowUpNotice.AdmissionFailed } }
        assertTrue(turns.isEmpty())
        assertEquals(quote, held.followUps.admitting?.quote)
    }

    @Test fun quotedPhotoValidatesTheReceiptAndReplaysOnlyTheOriginalBody() = runBlocking {
        serve(refuse = {
            if (it == 1) sse("""{"event":"run.started","run_id":"wrong","session_id":"other"}""") else null
        })
        val engine = engine()
        val quote = MessageQuote("main", "a", "Decision", whole = true)
        val id = withContext(dispatcher) {
            engine.startNew().also { assertTrue(engine.send(it, "Compare", listOf(photo), quote = quote)) }
        }
        withTimeout(8000) { engine.conversation(id).first { it.retryId != null } }
        withContext(dispatcher) { engine.retry(id) }
        engine.waitFor(id, "answer 2")
        assertEquals(turns.first(), turns.last())
        assertTrue(!turns.first().second.isNullOrBlank())
        val body = Json.parseToJsonElement(turns.first().third).jsonObject
        assertEquals(quote, MessageQuote.from(body.getValue("quote").jsonObject))
        assertFalse("Decision" in body.getValue("message").toString())
        assertTrue(photo.dataUrl in body.getValue("message").toString())
    }

    @Test fun aHiddenSourceIsRemovedFromTheSavedQueueAndNeverRetriedWithoutTheQuote() = runBlocking {
        serve(refuse = {
            if (it == 2) MockResponse().setResponseCode(404).setBody("""{"error":{"code":"quote_unavailable","message":"Unavailable"}}""") else null
        })
        val engine = engine()
        val id = engine.busyChat()
        val quote = MessageQuote(id, "job:1", "Private wording")
        withContext(dispatcher) { assertTrue(engine.queueFollowUp(id, "Check this", quote)) }
        finish.countDown()
        val chat = withTimeout(8000) {
            engine.conversation(id).first { it.followUps.isEmpty && it.messages.lastOrNull()?.error == "Unavailable" }
        }
        assertNull(chat.retryId)
        assertTrue(chat.messages.any { it.text == "Check this" && it.quoteHidden && it.quote == null })
        assertFalse("Private wording" in disk.queues.getValue(id))
        withContext(dispatcher) { engine.retry(id) }
        assertEquals(2, turns.size)
    }

    @Test fun queuedRepliesSurviveRestartAndNeverSteerOrJoinOtherQuestions() = runBlocking {
        serve()
        val first = engine()
        val id = first.busyChat()
        val quote = MessageQuote(id, "job:1", "Check \$invoice")
        val whole = quote.copy(messageId = "job:2", whole = true)
        withContext(dispatcher) {
            assertTrue(first.submitFollowUp(id, "Why?", steer = true, quote = quote))
            val item = first.conversation(id).value.followUps.waiting.single()
            assertFalse(item.steerable)
            first.steerFollowUp(id, item.id)
            assertFalse(first.submitFollowUp(id, "Other", steer = true, quote = quote.copy(sessionId = "other")))
            assertTrue(first.queueFollowUp(id, "Separate turn"))
            assertTrue(first.submitFollowUp(id, "Look", listOf(photo), emptyList(), steer = true, quote = whole))
            assertTrue(first.queueFollowUp(id, "Last turn"))
        }
        assertTrue(steers.isEmpty())
        kill()
        val second = engine()
        withContext(dispatcher) { second.load(id) }
        second.waitFor(id, "answer 5")
        val bodies = turns.drop(1).map { Json.parseToJsonElement(it.third).jsonObject }
        assertEquals(listOf(quote, null, whole, null), bodies.map { it["quote"]?.jsonObject?.let(MessageQuote::from) })
        assertEquals("Why?", bodies[0].getValue("input").jsonPrimitive.content)
        assertFalse("invoice" in bodies[0].getValue("instructions").jsonPrimitive.content)
        assertFalse("reply_to" in bodies[0])
        assertEquals("Separate turn", bodies[1].getValue("input").jsonPrimitive.content)
        assertTrue(photo.dataUrl in bodies[2].getValue("message").toString())
        assertFalse("invoice" in bodies[2].getValue("message").toString())
        assertEquals("Last turn", bodies[3].getValue("input").jsonPrimitive.content)
        assertTrue(steers.isEmpty())
    }

    @Test fun aLostFirstQuoteReceiptRetriesTheOriginalRequestInOneFreshChat() = runBlocking {
        serve(refuse = { if (it == 1) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else null })
        val engine = engine()
        val quote = MessageQuote("main", "answer:4", "Private wording")
        val id = withContext(dispatcher) {
            engine.startNew().also { assertTrue(engine.send(it, "Explain the decision", quote = quote)) }
        }
        withTimeout(8000) { engine.conversation(id).first { it.retryId != null } }
        assertEquals(quote, engine.conversation(id).value.messages.first().quote)
        settings = settings.copy(richReplies = !settings.richReplies)
        withContext(dispatcher) { engine.retry(id) }
        engine.waitFor(id, "answer 2")
        // A stored name would keep the server from finding a better one.
        assertFalse("title" in Json.parseToJsonElement(creations.single()).jsonObject)
        assertFalse("Private wording" in creations.single())
        assertEquals(2, turns.size)
        assertTrue(!turns.first().second.isNullOrBlank())
        assertEquals(turns.first(), turns.last())
        val body = Json.parseToJsonElement(turns.first().third).jsonObject
        assertEquals(quote, MessageQuote.from(body.getValue("quote").jsonObject))
        assertEquals("Explain the decision", body.getValue("input").jsonPrimitive.content)
        assertEquals(id, body.getValue("session_id").jsonPrimitive.content)
    }

    @Test fun directSteerSendsTextAndFilesImmediatelyAndFallsBackForPhotosAndQueuedOrder() = runBlocking {
        serve(steerTaken = { it == 1 })
        val engine = engine()
        val id = engine.busyChat()
        // Plain text steers immediately while queue is empty.
        assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "make it shorter", steer = true) })
        withTimeout(8000) { engine.conversation(id).first { it.messages.last().steeringInputs.values.any { s -> s.text == "make it shorter" } } }
        assertTrue(engine.conversation(id).value.followUps.waiting.isEmpty())
        // An uploaded document can also steer immediately; when the model misses it, it returns to the queue with its file.
        assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "use this", emptyList(), listOf(pdf), steer = true) })
        withTimeout(8000) { engine.conversation(id).first { it.messages.last().steeringInputs.values.any { s -> s.files == listOf(pdf.ref) } } }
        assertEquals(2, steers.size)
        assertTrue("make it shorter" in steers[0].third)
        assertTrue("use this" in steers[1].third && "/files/plan.pdf" in steers[1].third)
        // An inline photo falls back to queue, and text after it queues behind it instead of jumping ahead.
        assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "look", listOf(photo), emptyList(), steer = true) })
        assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "about that photo", steer = true) })
        assertEquals(2, steers.size)
        assertEquals(listOf("look", "about that photo"), engine.conversation(id).value.followUps.waiting.map { it.text })

        finish.countDown()
        engine.waitFor(id, "answer 4")
        val stream = "/api/sessions/$id/chat/stream"
        // Turn 1: initial question. Turn 2: returned PDF steer. Turn 3: queued photo. Turn 4: queued text behind photo.
        assertEquals(listOf("/v1/runs", "/v1/runs", stream, "/v1/runs"), turns.map { it.first })
        assertTrue("use this" in turns[1].third && "/files/plan.pdf" in turns[1].third)
        assertTrue(photo.dataUrl in turns[2].third && "look" in turns[2].third)
        assertTrue("about that photo" in turns[3].third)
    }

    @Test fun directPhotoTurnOnBooperCanBeSteered() = runBlocking {
        // Stream run.started immediately, then hold the photo stream open until finish is counted down.
        val started = CountDownLatch(1)
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = Executors.newCachedThreadPool()
        http.createContext("/") { ex ->
            val path = ex.requestURI.path
            val session = path.split("/").getOrNull(3)
            when {
                path.endsWith("/chat/stream") -> {
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, 0)
                    ex.responseBody.use { out ->
                        out.write(("""data: {"event":"run.started","run_id":"r1","session_id":"$session"}""" + "\n\n").toByteArray())
                        out.flush()
                        started.countDown()
                        finish.await(8, TimeUnit.SECONDS)
                        out.write(("""data: {"event":"run.completed","output":"photo answer"}""" + "\n\n").toByteArray())
                        out.flush()
                    }
                }
                path == "/v1/runs/r1/steer" -> {
                    val raw = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                    steers += Triple(path, ex.requestHeaders.getFirst("Idempotency-Key"), raw)
                    val body = """{"accepted":true,"run_id":"r1","input_id":"in-1"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                path == "/v1/runs/r1" -> {
                    val body = """{"run_id":"r1","status":"completed","steers":[{"input_id":"in-1","taken":true}]}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> {
                    val body = "{}".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
        }
        http.start()
        try {
            settings = settings.copy(serverUrl = "http://127.0.0.1:${http.address.port}")
            val engine = engine()
            val id = withContext(dispatcher) { engine.startNew().also { engine.send(it, "check this", images = listOf(photo)) } }
            assertTrue(started.await(4, TimeUnit.SECONDS))
            withTimeout(8000) { engine.conversation(id).first { it.activeRunId == "r1" } }
            assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "check the corner", steer = true) })
            withTimeout(8000) { engine.conversation(id).first { it.messages.last().steeringInputs.values.any { s -> s.text == "check the corner" } } }
            assertEquals(1, steers.size)
            assertTrue("check the corner" in steers.single().third)
            finish.countDown()
            engine.waitFor(id, "photo answer")
            withTimeout(8000) { engine.conversation(id).first { it.followUps.isEmpty && !it.checkingQueue } }
            Unit
        } finally {
            http.stop(0)
        }
    }

    @Test fun photosAndFilesGoOutInOrderOnceAfterTheAnswer() = runBlocking {
        serve()
        val engine = engine()
        val id = engine.busyChat()
        assertTrue(engine.queue(id, "", images = listOf(photo)))
        assertTrue(withContext(dispatcher) { engine.queueFollowUp(id, "then this") })
        assertTrue(engine.queue(id, "read this", files = listOf(pdf)))
        assertTrue(engine.queue(id, "", images = listOf(other), files = listOf(pdf)))
        assertEquals(1, turns.size)
        assertEquals(2, disk.files(id).size)
        assertFalse(disk.queues.getValue(id).contains("base64"))
        finish.countDown()
        engine.waitFor(id, "answer 5")

        val stream = "/api/sessions/$id/chat/stream"
        assertEquals(listOf("/v1/runs", stream, "/v1/runs", "/v1/runs", stream), turns.map { it.first })
        assertTrue(photo.dataUrl in turns[1].third && other.dataUrl !in turns[1].third)
        assertTrue("then this" in turns[2].third && "plan.pdf" !in turns[2].third)
        assertTrue("read this" in turns[3].third && "/files/plan.pdf" in turns[3].third)
        assertTrue(other.dataUrl in turns[4].third && "/files/plan.pdf" in turns[4].third && photo.dataUrl !in turns[4].third)
        assertEquals(4, turns.drop(1).map { it.second }.toSet().size)
        val chat = engine.conversation(id).value
        assertTrue(chat.followUps.isEmpty && chat.queuedImages.isEmpty())
        assertEquals(listOf(0, 1, 0, 0, 1), chat.messages.filter { it.role.name == "User" }.map { it.images.size })
        withTimeout(4000) { while (disk.files(id).isNotEmpty()) delay(10) }
    }

    @Test fun aRestartDeliversTheSavedPhotoAfterTheTurnEnded() = runBlocking {
        serve()
        val first = engine()
        val id = first.busyChat()
        assertTrue(first.queue(id, "what is this?", images = listOf(photo), files = listOf(pdf)))
        kill()
        val second = engine()
        withContext(dispatcher) { second.load(id) }
        second.waitFor(id, "answer 2")
        assertEquals(2, turns.size)
        assertTrue(photo.dataUrl in turns[1].third && "what is this?" in turns[1].third && "/files/plan.pdf" in turns[1].third)
        // Opening the chat again has nothing left to send.
        val third = engine()
        withContext(dispatcher) { third.load(id) }
        withTimeout(8000) { third.conversation(id).first { it.loaded && !it.checkingQueue } }
        delay(150)
        assertEquals(2, turns.size)
    }

    @Test fun aRefusedOrLostDeliveryRepeatsTheSameRequestEvenAfterARestart() = runBlocking {
        serve(refuse = {
            when (it) {
                2 -> MockResponse().setResponseCode(401).setBody("""{"error":{"message":"no"}}""")
                3 -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                else -> null
            }
        })
        val first = engine()
        val id = first.busyChat()
        assertTrue(first.queue(id, "look", images = listOf(photo)))
        assertTrue(withContext(dispatcher) { first.queueFollowUp(id, "later") })
        finish.countDown()
        withTimeout(8000) { first.conversation(id).first { it.followUpError == FollowUpNotice.AdmissionFailed } }
        withContext(dispatcher) { assertTrue(first.sendFollowUps(id)) }
        withTimeout(8000) { while (turns.size < 3) delay(10) }
        withTimeout(8000) { first.conversation(id).first { !it.isBusy && it.followUpError == FollowUpNotice.AdmissionFailed } }
        assertEquals(1, disk.files(id).size)
        kill()

        settings = settings.copy(richReplies = !settings.richReplies)
        val second = engine()
        withContext(dispatcher) { second.load(id) }
        withTimeout(8000) { second.conversation(id).first { it.loaded && !it.checkingQueue && it.queuedImages.size == 1 } }
        assertEquals(3, turns.size)
        withContext(dispatcher) { assertTrue(second.sendFollowUps(id)) }
        second.waitFor(id, "answer 5")
        assertEquals(turns[1], turns[2])
        assertEquals(turns[1], turns[3])
        assertTrue("later" in turns[4].third)
        assertNotEquals(turns[3].second, turns[4].second)
    }

    @Test fun aMessageNeverGoesOutWithoutItsPhoto() = runBlocking {
        serve()
        val first = engine()
        val id = first.busyChat()
        assertTrue(first.queue(id, "is this one ok?", images = listOf(photo)))
        kill()
        File(disk.dir, id).listFiles()!!.forEach { it.delete() }
        val second = engine()
        withContext(dispatcher) { second.load(id) }
        val chat = withTimeout(8000) { second.conversation(id).first { it.followUpError == FollowUpNotice.PhotoMissing } }
        assertEquals("is this one ok?", chat.followUps.waiting.single().text)
        assertEquals(1, turns.size)
        withContext(dispatcher) { second.cancelFollowUp(id, chat.followUps.waiting.single().id) }
        assertNull(second.conversation(id).value.followUpError)
        withContext(dispatcher) { assertTrue(second.send(id, "again")) }
        second.waitFor(id, "answer 2")
        Unit
    }

    @Test fun cancellingReturnsTheFilesAndRemovesOnlyThatPhoto() = runBlocking {
        serve()
        val engine = engine()
        val id = engine.busyChat()
        assertTrue(engine.queue(id, "a", images = listOf(photo), files = listOf(pdf)))
        assertTrue(engine.queue(id, "b", images = listOf(other)))
        val items = engine.conversation(id).value.followUps.waiting
        val removed = withContext(dispatcher) { engine.cancelFollowUp(id, items[0].id) }
        assertEquals(listOf("upload-1"), removed?.files?.map { it.uploadId })
        withTimeout(4000) { while (disk.files(id).size != 1) delay(10) }
        assertArrayEquals(other.bytes, disk.images(id).read(items[1].images.single().id))
        assertNull(withContext(dispatcher) { engine.cancelFollowUp(id, items[0].id) })
        finish.countDown()
        engine.waitFor(id, "answer 2")
        assertEquals(2, turns.size)
        assertTrue(other.dataUrl in turns[1].third)
    }

    @Test fun aPhotoThatCannotBeSavedLeavesTheDraftWithTheUser() = runBlocking {
        serve()
        val engine = engine()
        val id = engine.busyChat()
        disk.broken = true
        assertFalse(engine.queue(id, "keep me", images = listOf(photo)))
        assertTrue(engine.conversation(id).value.followUps.isEmpty)
        assertFalse(engine.queue("missing", "x", images = listOf(photo)))
        finish.countDown()
        engine.waitFor(id, "answer 1")
        assertEquals(1, turns.size)
    }

    @Test fun oldLeftoversGoButAPhotoOnItsWayStays() {
        val photos = disk.images("chat")
        for (name in listOf("kept", "old", "new")) photos.write(name, byteArrayOf(1))
        for (name in listOf("kept", "old")) File(File(disk.dir, "chat"), name).setLastModified(System.currentTimeMillis() - 2 * 60 * 60_000L)
        photos.sweep(keep = setOf("kept"))
        assertEquals(setOf("kept", "new"), disk.files("chat").toSet())
        assertTrue(runCatching { photos.write("../out", byteArrayOf(1)) }.isFailure)
    }

    @Test fun inFlightSteerBlocksSecondSteerAndMismatchedTargetRunQueues() = runBlocking {
        val arrived = CountDownLatch(1)
        val releaseSteer = CountDownLatch(1)
        serve(holdFirstSteer = releaseSteer, firstSteerArrived = arrived)
        val engine = engine()
        val id = engine.busyChat()
        assertEquals("r1", withContext(dispatcher) { engine.steerableRunId(id) })
        // Start first steer and hold its HTTP receipt open.
        assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "first", steer = true, targetRunId = "r1") })
        assertTrue(arrived.await(4, TimeUnit.SECONDS))
        assertNull(withContext(dispatcher) { engine.steerableRunId(id) })
        // Second default steer must queue while first is unconfirmed, rather than racing ahead.
        assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "second", steer = true) })
        assertEquals(1, steers.size)
        assertEquals(listOf("second"), engine.conversation(id).value.followUps.waiting.map { it.text })
        releaseSteer.countDown()
        withTimeout(8000) { engine.conversation(id).first { it.messages.last().steeringInputs.values.any { s -> s.text == "first" } } }
        // Even with an empty queue, a stale targetRunId from before an upload finished must queue instead of steering r1.
        withContext(dispatcher) { engine.cancelFollowUp(id, engine.conversation(id).value.followUps.waiting.single().id) }
        assertEquals("r1", withContext(dispatcher) { engine.steerableRunId(id) })
        assertTrue(withContext(dispatcher) { engine.submitFollowUp(id, "late upload", emptyList(), listOf(pdf), steer = true, targetRunId = "r0") })
        assertEquals(1, steers.size)
        assertEquals(listOf("late upload"), engine.conversation(id).value.followUps.waiting.map { it.text })
        finish.countDown()
        engine.waitFor(id, "answer 2")
        assertTrue("late upload" in turns[1].third && "/files/plan.pdf" in turns[1].third)
    }

    @Test fun queueWriteFailureKeepsDraftAndExistingPhotosIntact() = runBlocking {
        serve()
        val engine = engine()
        val id = engine.busyChat()
        assertTrue(engine.queue(id, "first", images = listOf(photo)))
        val firstItem = engine.conversation(id).value.followUps.waiting.single()
        assertEquals(1, disk.files(id).size)
        disk.queueBroken = true
        assertFalse(engine.queue(id, "second", images = listOf(other)))
        assertFalse(withContext(dispatcher) { engine.submitFollowUp(id, "text", steer = false) })
        withTimeout(4000) { while (disk.files(id).size != 1) delay(10) }
        assertNull(withContext(dispatcher) { engine.cancelFollowUp(id, firstItem.id) })
        assertEquals(listOf("first"), engine.conversation(id).value.followUps.waiting.map { it.text })
        assertEquals(1, disk.files(id).size)
        disk.queueBroken = false
        finish.countDown()
        engine.waitFor(id, "answer 2")
        assertTrue(photo.dataUrl in turns[1].third && other.dataUrl !in turns[1].third)
    }

    @Test fun invalidBooperPhotoReceiptsKeepBatchAndPhotosForRetry() = runBlocking {
        serve(refuse = {
            when (it) {
                2 -> sse("""{"event":"run.started","run_id":"rx","session_id":"other"}""", """{"event":"run.completed","output":"wrong"}""")
                3 -> sse("""{"event":"run.started","run_id":"rx"}""", """{"event":"run.completed","output":"missing session"}""")
                4 -> sse("""{"event":"run.completed","output":"no start"}""")
                else -> null
            }
        })
        val engine = engine()
        val id = engine.busyChat()
        assertTrue(engine.queue(id, "look", images = listOf(photo)))
        finish.countDown()
        for (attempt in 2..4) {
            withTimeout(8000) { while (turns.size < attempt) delay(10) }
            withTimeout(8000) { engine.conversation(id).first { !it.isBusy && it.followUpError == FollowUpNotice.AdmissionFailed } }
            assertNotEquals(null, engine.conversation(id).value.followUps.admitting)
            assertEquals(1, disk.files(id).size)
            withContext(dispatcher) { assertTrue(engine.sendFollowUps(id)) }
        }
        engine.waitFor(id, "answer 5")
        withTimeout(4000) { while (disk.files(id).isNotEmpty()) delay(10) }
    }
}
