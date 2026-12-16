package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.live.LiveAssignmentRequest
import nl.bartvandermeeren.dudan.desktop.live.LiveHandoffBinding
import nl.bartvandermeeren.dudan.desktop.live.LiveReceipt
import nl.bartvandermeeren.dudan.desktop.live.LiveStatus
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveHandoffTest {
    private val deployment = LiveAssignmentRequest("speech-1", "Investigate the deployment", context = "Build 42 failed")
    private val bug = LiveAssignmentRequest("speech-2", "Check the editor bug")
    private val migration = LiveAssignmentRequest("speech-3", "Was it the migration?", followUp = true)
    private val brief = "Investigate the deployment\n\nBuild 42 failed"
    private val expected = listOf(brief, "Answer 1", migration.brief, "Answer 3")

    internal class Booper : Dispatcher() {
        val created = CopyOnWriteArrayList<String>()
        val runs = CopyOnWriteArrayList<JsonObject>()
        val keys = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)
        @Volatile var firstRunDrops = false
        @Volatile var activeRun: String? = null
        @Volatile var receipt: MockResponse? = null
        @Volatile var lateResult: String? = null
        val allowCreation = CountDownLatch(1)
        @Volatile var holdCreation = false
        @Volatile var creationReply: MockResponse? = null
        val eventPaths = CopyOnWriteArrayList<String>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.requestUrl!!.encodedPath
            fun body() = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            fun json(text: String) = MockResponse().setBody(text)
            return when {
                path == "/api/sessions" && request.method == "POST" -> {
                    val id = body().getValue("id").jsonPrimitive.content
                    created += id
                    if (holdCreation) allowCreation.await(5, TimeUnit.SECONDS)
                    creationReply ?: json("""{"session":{"id":"$id"}}""")
                }
                path == "/api/sessions" -> {
                    val chats = created.joinToString { id ->
                        val first = runs.firstOrNull { it["session_id"]?.jsonPrimitive?.content == id }
                        buildJsonObject {
                            put("id", id)
                            put("source", "api_server")
                            put("message_count", 2)
                            put("preview", first?.get("input")?.jsonPrimitive?.content?.substringBefore('\n'))
                        }.toString()
                    }
                    json("""{"data":[$chats]}""")
                }
                path == "/v1/runs" -> {
                    keys += request.getHeader("Idempotency-Key").orEmpty()
                    runs += body()
                    val number = runs.size
                    receipt ?: json("""{"run_id":"job$number"}""")
                }
                path == "/v1/runs/job1/events" && firstRunDrops -> {
                    release.await(15, TimeUnit.SECONDS)
                    MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("event: assistant.delta\ndata: {\"delta\":\"Part\"}\n\n")
                }
                path == "/v1/runs/job1" -> {
                    val id = created.first()
                    if (activeRun == "job1") json("""{"session_id":"$id","status":"running"}""")
                    else json("""{"session_id":"$id","status":"completed","output":"Answer 1"}""")
                }
                path.endsWith("/events") -> {
                    eventPaths += path
                    val number = path.substringAfter("/job").substringBefore('/')
                    MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("event: run.completed\ndata: {\"output\":\"Answer $number\"}\n\n")
                }
                path.endsWith("/messages") -> {
                    val id = path.split('/')[3]
                    val rows = mutableListOf<JsonObject>()
                    runs.forEachIndexed { index, run ->
                        if (run["session_id"]?.jsonPrimitive?.content == id) {
                            rows += buildJsonObject {
                                put("id", "q$index")
                                put("role", "user")
                                put("content", run.getValue("input"))
                            }
                            if (activeRun == null) rows += buildJsonObject {
                                put("id", "a$index")
                                put("role", "assistant")
                                put("content", "Answer " + (index + 1))
                            }
                        }
                    }
                    if (lateResult == id) rows += buildJsonObject {
                        put("id", "late")
                        put("role", "assistant")
                        put("display_kind", "scheduled_result")
                        put("content", "Deployment recovered")
                    }
                    if (activeRun == null) json("""{"session_id":"$id","data":$rows}""")
                    else json("""{"session_id":"$id","data":$rows,"active_run_id":"$activeRun"}""")
                }
                else -> json("""{"data":[]}""")
            }
        }
    }

    private fun localServer(mock: Booper, test: (String) -> Unit) {
        MockWebServer().use { server ->
            server.dispatcher = mock
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                test(server.url("/").toString())
            } finally {
                mock.release.countDown()
                mock.allowCreation.countDown()
            }
        }
    }

    /** Running Compose app and a fresh phone engine against the same loopback service. */
    @OptIn(ExperimentalTestApi::class)
    @Test fun backgroundAssignmentsKeepTheDraftAndSurviveSwitchingAndDroppedEvents() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val mock = Booper().apply { firstRunDrops = true }
        localServer(mock) { url ->
            val profile = Files.createTempDirectory("dudan-assignment").toFile()
            val desktop = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            try {
                val store = DesktopSettings(profile)
                runBlocking { store.saveSetup(url, "fixture", "Alex", "Clark") }
                runDesktopComposeUiTest(width = 1180, height = 820) {
                    val vm = MainViewModel(store, desktop)
                    val overlay = OverlayHost()
                    setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
                    waitUntil(timeoutMillis = 5_000) { vm.engine.sessions.value.loadedOnce }
                    val draft = "Private email draft"
                    composer().performClick().performTextInput(draft)
                    val original = vm.currentId.value
                    var raised = false
                    vm.onLiveBringToFront = { raised = true }
                    val handoff = vm.liveHandoff
                    val receipts = CopyOnWriteArrayList<LiveReceipt>()
                    val first = handoff.submit(deployment) { receipts += it }
                    assertEquals(LiveStatus.Queued, first.status)
                    val id = requireNotNull(first.assignmentId)
                    waitUntil(timeoutMillis = 5_000) { receipts.size == 1 }
                    assertEquals(LiveReceipt(LiveStatus.Accepted, id), receipts.single())
                    assertEquals(receipts.single(), handoff.submit(deployment))
                    runOnIdle { vm.onWindowBlurred() }
                    val second = handoff.submit(bug) { receipts += it }
                    val other = requireNotNull(second.assignmentId)
                    assertNotEquals(id, other)
                    assertEquals(LiveStatus.Ambiguous, handoff.submit(migration).status)
                    assertEquals(LiveStatus.Unavailable, handoff.submit(migration.copy(assignmentId = original)).status)
                    val follow = migration.copy(assignmentId = id)
                    assertEquals(LiveReceipt(LiveStatus.Queued, id), handoff.submit(follow) { receipts += it })
                    waitUntil(timeoutMillis = 5_000) { vm.engine.completedTurns.value?.sessionId == other }
                    assertEquals(2, mock.runs.size)
                    assertEquals(2, receipts.size)
                    assertEquals(listOf(id, other), handoff.assignments().map { it.id })
                    assertTrue(vm.engine.activity.value.containsKey(id))
                    mock.release.countDown()
                    waitUntil(timeoutMillis = 10_000) { receipts.size == 3 && vm.engine.activity.value.isEmpty() }
                    assertEquals(listOf(id, other, id), receipts.map { it.assignmentId })
                    assertTrue(receipts.all { it.status == LiveStatus.Accepted })
                    assertEquals(listOf(id, other), mock.created.toList())
                    assertEquals(listOf(id, other, id), mock.runs.map { it["session_id"]!!.jsonPrimitive.content })
                    assertEquals(listOf(brief, bug.brief, migration.brief), mock.runs.map { it["input"]!!.jsonPrimitive.content })
                    assertTrue(mock.runs.all { "images" !in it && "files" !in it && draft !in it.toString() })
                    assertEquals(3, mock.keys.filter { it.isNotBlank() }.distinct().size)
                    runOnIdle { vm.onWindowFocused() }
                    assertFalse(raised)
                    assertEquals(original, vm.currentId.value)
                    assertEquals(draft, vm.composerText)
                    composer().assertIsFocused()
                    shot("live-assignment-draft")
                    waitForText(deployment.brief)
                    onAllNodesWithText(deployment.brief, substring = true).onFirst().performClick()
                    waitForText("Answer 3")
                    assertEquals(id, vm.currentId.value)
                    assertEquals(expected, vm.conversation.value.messages.map { it.text })
                    shot("live-assignment-thread")
                }
                desktop.cancel()
                mock.lateResult = mock.created.first()
                checkPhone(store.current(), mock)
            } finally {
                desktop.cancel()
                profile.deleteRecursively()
            }
        }
    }

    private class PhoneStore : FollowUpStore {
        private val saved = mutableMapOf<String, FollowUpQueue>()
        override fun read(sessionId: String) = saved[sessionId]
        override fun write(sessionId: String, queue: FollowUpQueue) {
            saved[sessionId] = queue
        }
    }

    private fun checkPhone(settings: AppSettings, mock: Booper) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            withTimeout(5_000) {
                val api = HermesApi(OkHttpClient()) { settings.server }
                val phone = ChatEngine(api, scope, store = PhoneStore()) { settings }
                phone.refreshSessions()
                val sessions = phone.sessions.first { it.loadedOnce }.items
                assertEquals(mock.created.toSet(), sessions.map { it.id }.toSet())
                val id = mock.created.first()
                repeat(2) {
                    phone.load(id, force = true)
                    val chat = phone.conversation(id).first { it.loaded && !it.loading }
                    assertEquals(expected + "Deployment recovered", chat.messages.map { it.text })
                }
                assertEquals(3, mock.runs.size)
            }
        } finally {
            scope.cancel()
        }
    }

    internal class Fixture(url: String, val scope: CoroutineScope) {
        var settings = AppSettings(url, "fixture")
        val api = HermesApi(OkHttpClient()) { settings.server }
        val engine = ChatEngine(api, scope, skills = { error("Live must never expand skills") },
            device = TurnOrigin.Device.Desktop) { settings }
        val binding = LiveHandoffBinding(engine, scope) {
            settings.takeIf { it.harness == Harness.Booper && it.isConfigured }?.server?.placementAccount()
        }

        suspend fun deliver(request: LiveAssignmentRequest): LiveReceipt {
            val result = CompletableDeferred<LiveReceipt>()
            val queued = binding.submit(request) { result.complete(it) }
            assertEquals(LiveStatus.Queued, queued.status)
            return result.await().also { assertEquals(queued.assignmentId, it.assignmentId) }
        }
    }

    internal fun exercise(mock: Booper, test: suspend Fixture.() -> Unit) = localServer(mock) { url ->
        runBlocking {
            val scope = CoroutineScope(coroutineContext + Job())
            try {
                withTimeout(8_000) { Fixture(url, scope).test() }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun missingReceiptDoesNotReplayOrReleaseQueuedFollowUp() {
        val mock = Booper().apply {
            receipt = MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
        }
        exercise(mock) {
            val result = CompletableDeferred<LiveReceipt>()
            val queued = binding.submit(deployment) { result.complete(it) }
            val id = requireNotNull(queued.assignmentId)
            val later = CompletableDeferred<LiveReceipt>()
            assertEquals(queued, binding.submit(deployment))
            assertEquals(queued, binding.submit(migration) { later.complete(it) })
            assertEquals(LiveReceipt(LiveStatus.Uncertain, id), result.await())
            assertEquals(LiveStatus.Unavailable, later.await().status)
            assertEquals(result.await(), binding.submit(deployment))
            assertEquals(LiveStatus.Unavailable, binding.submit(migration.copy(requestId = "again")).status)
            // The mock has the original request despite the missing receipt. Only a GET may recover it.
            val chat = engine.conversation(id).first { it.messages.lastOrNull()?.text == "Answer 1" }
            assertEquals(listOf(brief, "Answer 1"), chat.messages.map { it.text })
            assertTrue(chat.followUps.isEmpty)
            assertFalse(engine.sendFollowUps(id))
            assertEquals(listOf(id), mock.created.toList())
            assertEquals(1, mock.runs.size)
        }
    }

    @Test fun freshPhoneAttachesToRunningAssignmentAfterWindowsExitsWithoutReposting() {
        val mock = Booper().apply { firstRunDrops = true }
        exercise(mock) {
            val id = requireNotNull(deliver(deployment).assignmentId)
            assertEquals("job1", engine.conversation(id).value.activeRunId)
            engine.reset()
            mock.firstRunDrops = false
            mock.activeRun = "job1"
            mock.release.countDown()
            val phone = ChatEngine(api, scope, store = PhoneStore()) { settings }
            phone.load(id)
            val chat = phone.conversation(id).first { it.messages.lastOrNull()?.text == "Answer 1" && !it.isBusy }
            assertEquals(listOf(brief, "Answer 1"), chat.messages.map { it.text })
            assertTrue("/v1/runs/job1/events" in mock.eventPaths)
            mock.activeRun = null
            phone.load(id, force = true)
            assertEquals(chat.messages.map { it.text }, phone.conversation(id).first { !it.loading }.messages.map { it.text })
            assertEquals(1, mock.runs.size)
        }
    }

    @Test fun blankReceiptAndSessionCollisionNeverFallBackToAnotherChat() {
        val mock = Booper().apply { creationReply = MockResponse().setResponseCode(409) }
        exercise(mock) {
            val visible = engine.startNew()
            assertEquals(LiveStatus.Unavailable, deliver(deployment).status)
            assertTrue(binding.assignments().isEmpty())
            assertTrue(mock.runs.isEmpty())
            assertFalse(engine.conversation(mock.created.single()).value.isNew)
            mock.creationReply = null
            mock.receipt = MockResponse().setBody("""{"run_id":"  "}""")
            assertEquals(LiveStatus.Uncertain, deliver(bug).status)
            assertTrue(engine.conversation(visible).value.messages.isEmpty())
            assertEquals(1, mock.runs.size)
        }
    }

    @Test fun mismatchedSessionIdsCannotSendTheBriefOrAttachToAnUnrelatedRun() {
        val mock = Booper()
        exercise(mock) {
            mock.creationReply = MockResponse().setBody("""{"session":{"id":"other"}}""")
            assertEquals(LiveStatus.Unavailable, deliver(deployment).status)
            assertTrue(mock.runs.isEmpty())
            mock.creationReply = null
            mock.receipt = MockResponse().setBody("""{"session_id":"other","run_id":"wrong"}""")
            assertEquals(LiveStatus.Uncertain, deliver(bug).status)
            assertTrue(mock.eventPaths.isEmpty())
            assertEquals(1, mock.runs.size)
        }
    }

    @Test fun switchingAccountsDuringCreationCancelsTheBriefEvenAfterSwitchingBack() {
        val mock = Booper().apply { holdCreation = true }
        exercise(mock) {
            val result = CompletableDeferred<LiveReceipt>()
            binding.submit(deployment) { result.complete(it) }
            while (mock.created.isEmpty()) delay(5)
            val original = settings
            settings = settings.copy(apiKey = "other")
            binding.reset()
            settings = original
            mock.allowCreation.countDown()
            assertEquals(LiveStatus.Unavailable, result.await().status)
            assertTrue(binding.assignments().isEmpty())
            assertTrue(mock.runs.isEmpty())
        }
    }

    @Test fun followUpsUseOnlyRegisteredIdsAndRequireTheOriginalAccount() {
        val mock = Booper()
        exercise(mock) {
            assertEquals(LiveStatus.Unavailable, binding.submit(migration).status)
            val initial = settings
            settings = initial.copy(harness = Harness.Hermes)
            assertEquals(LiveStatus.Unavailable, binding.submit(deployment).status)
            settings = initial
            val result = CompletableDeferred<LiveReceipt>()
            binding.submit(deployment) { result.complete(it) }
            settings = initial.copy(apiKey = "other")
            assertTrue(binding.assignments().isEmpty())
            assertEquals(LiveStatus.Unavailable, result.await().status)
            assertTrue(mock.created.isEmpty())
            settings = initial
            val accepted = deliver(bug.copy(context = "Look at \$untrusted"))
            assertEquals(LiveStatus.Accepted, accepted.status)
            assertEquals(accepted, deliver(migration))
            settings = initial.copy(apiKey = "other")
            assertEquals(LiveReceipt(LiveStatus.Unavailable), binding.submit(migration))
            binding.reset()
            assertEquals(LiveReceipt(LiveStatus.Unavailable), binding.submit(bug))
            assertEquals(LiveStatus.Unavailable,
                binding.submit(migration.copy(requestId = "new", assignmentId = accepted.assignmentId)).status)
            assertEquals(1, mock.created.size)
            assertEquals(2, mock.runs.size)
        }
    }
}
