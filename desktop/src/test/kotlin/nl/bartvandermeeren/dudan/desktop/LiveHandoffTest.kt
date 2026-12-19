package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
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
import nl.bartvandermeeren.dudan.desktop.live.LIVE_CONTEXT_HEADER
import nl.bartvandermeeren.dudan.desktop.live.LiveAssignmentRequest
import nl.bartvandermeeren.dudan.desktop.live.LiveAssignmentState
import nl.bartvandermeeren.dudan.desktop.live.LiveClarkNotificationKind
import nl.bartvandermeeren.dudan.desktop.live.LiveHandoffBinding
import nl.bartvandermeeren.dudan.desktop.live.LiveReceipt
import nl.bartvandermeeren.dudan.desktop.live.LiveSessionController
import nl.bartvandermeeren.dudan.desktop.live.LiveStatus
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveHandoffTest {
    private val deployment = LiveAssignmentRequest("speech-1", "Investigate the deployment", context = "Build 42 failed")
    private val bug = LiveAssignmentRequest("speech-2", "Check the editor bug")
    private val migration = LiveAssignmentRequest("speech-3", "Was it the migration?", followUp = true)
    private val brief = "Investigate the deployment\n\n$LIVE_CONTEXT_HEADER\nBuild 42 failed"
    private val expected = listOf(brief, "Answer 1", migration.brief, "Answer 3")

    internal class Booper : Dispatcher() {
        val created = CopyOnWriteArrayList<String>()
        val runs = CopyOnWriteArrayList<JsonObject>()
        val keys = CopyOnWriteArrayList<String>()
        val steers = CopyOnWriteArrayList<Triple<String, String, String>>()
        val steerAttempts = CopyOnWriteArrayList<String>()
        val stoppedRuns = CopyOnWriteArrayList<String>()
        val resolvedApprovals = CopyOnWriteArrayList<Pair<String, String>>()
        val release = CountDownLatch(1)
        @Volatile var firstRunDrops = false
        @Volatile var closeAfterListing = false
        @Volatile var supportsSteer = false
        @Volatile var steerReply: MockResponse? = null
        @Volatile var activeRun: String? = null
        @Volatile var receipt: MockResponse? = null
        @Volatile var lateResult: String? = null
        val allowCreation = CountDownLatch(1)
        @Volatile var holdCreation = false
        @Volatile var creationReply: MockResponse? = null
        val eventPaths = CopyOnWriteArrayList<String>()
        val runEventOverrides = ConcurrentHashMap<String, () -> MockResponse>()
        val runStatusOverrides = ConcurrentHashMap<String, () -> MockResponse>()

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
                    json("""{"data":[$chats]}""").apply {
                        if (closeAfterListing) setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                    }
                }
                path == "/v1/runs" -> {
                    keys += request.getHeader("Idempotency-Key").orEmpty()
                    runs += body()
                    val number = runs.size
                    receipt ?: json("""{"run_id":"job$number"}""")
                }
                path.startsWith("/v1/runs/") && path.endsWith("/steer") -> {
                    val runId = path.removePrefix("/v1/runs/").removeSuffix("/steer")
                    steerAttempts += runId
                    if (!supportsSteer) {
                        MockResponse().setResponseCode(404).setBody("""{"error":{"message":"Steer not supported"}}""")
                    } else {
                        val input = body()["input"]?.jsonPrimitive?.content.orEmpty()
                        val key = request.getHeader("Idempotency-Key").orEmpty()
                        steers += Triple(runId, input, key)
                        steerReply ?: json("""{"run_id":"$runId","accepted":true,"input_id":"steer-${steers.size}"}""")
                    }
                }
                path.startsWith("/v1/runs/") && path.endsWith("/stop") -> {
                    val runId = path.removePrefix("/v1/runs/").removeSuffix("/stop")
                    stoppedRuns += runId
                    json("""{"run_id":"$runId","status":"cancelled"}""")
                }
                path.startsWith("/v1/runs/") && path.endsWith("/approval") -> {
                    val runId = path.removePrefix("/v1/runs/").removeSuffix("/approval")
                    val choice = body()["choice"]?.jsonPrimitive?.content.orEmpty()
                    resolvedApprovals += runId to choice
                    json("""{"ok":true}""")
                }
                path.startsWith("/v1/runs/") && path.endsWith("/events") -> {
                    val runId = path.removePrefix("/v1/runs/").removeSuffix("/events")
                    val custom = runEventOverrides[runId]
                    if (custom != null) {
                        eventPaths += path
                        custom()
                    } else if (runId == "job1" && firstRunDrops) {
                        release.await(15, TimeUnit.SECONDS)
                        MockResponse().setHeader("Content-Type", "text/event-stream")
                            .setBody("event: assistant.delta\ndata: {\"delta\":\"Part\"}\n\n")
                    } else {
                        eventPaths += path
                        val number = path.substringAfter("/job").substringBefore('/')
                        MockResponse().setHeader("Content-Type", "text/event-stream")
                            .setBody("event: run.completed\ndata: {\"output\":\"Answer $number\"}\n\n")
                    }
                }
                path.startsWith("/v1/runs/") && path.count { it == '/' } == 3 -> {
                    val runId = path.removePrefix("/v1/runs/")
                    val custom = runStatusOverrides[runId]
                    if (custom != null) {
                        custom()
                    } else if (runId == "job1") {
                        val id = created.first()
                        if (activeRun == "job1") json("""{"session_id":"$id","status":"running"}""")
                        else json("""{"session_id":"$id","status":"completed","output":"Answer 1"}""")
                    } else {
                        val index = runId.removePrefix("job").toIntOrNull()?.minus(1)
                        val sessionId = index?.let { runs.getOrNull(it)?.get("session_id")?.jsonPrimitive?.content }
                        if (runId in stoppedRuns) json("""{"session_id":"$sessionId","status":"cancelled"}""")
                        else json("""{"session_id":"$sessionId","status":"completed","output":"Answer ${index?.plus(1) ?: 1}"}""")
                    }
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
                    runOnIdle { vm.openLiveClarkThread(id) }
                    waitForText("Answer 3")
                    assertTrue(raised)
                    assertEquals(id, vm.currentId.value)
                    runOnIdle { vm.returnToThread() }
                    assertEquals(original, vm.currentId.value)
                    assertEquals(draft, vm.composerText)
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

    @Test fun clarkLinkLeavesDesktopInputAloneWhileWorking() {
        for (state in listOf("acting", "working")) {
            assertTrue(LiveSessionController.Overlay(state, "", null).isWorking)
        }
        assertFalse(LiveSessionController.Overlay("done", "", null).isWorking)
        assertFalse(null.isWorking)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun resultLinkOnlyOpensTheThreadOnClick() {
        val original = java.util.Locale.getDefault()
        try {
            for (locale in listOf(java.util.Locale.US, java.util.Locale.forLanguageTag("nl-NL"))) {
                java.util.Locale.setDefault(locale)
                runDesktopComposeUiTest(width = 464, height = 220) {
                    mainClock.autoAdvance = false
                    var opened = 0
                    val text = liveText("Deployment 42 failed. Roll back the migration?", "Uitrol 42 is mislukt. Migratie terugdraaien?")
                    val bar = AgentBarState(BarMode.Clark, text, notification = "result")
                    val audio = kotlinx.coroutines.flow.MutableStateFlow(0f)
                    setContent { AgentBar(bar, audio, openThread = { opened++ }) {} }
                    mainClock.advanceTimeBy(3000)
                    assertEquals(0, opened)
                    shot("live-clark-" + locale.language)
                    onNodeWithText(liveText("Open chat", "Chat openen")).performClick()
                    runOnIdle { assertEquals(1, opened) }
                }
            }
        } finally {
            java.util.Locale.setDefault(original)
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

    @Test fun followUpSpokenDuringChatCreationUsesTheFirstRunExactlyOnce() {
        val mock = Booper().apply {
            holdCreation = true
            supportsSteer = true
            firstRunDrops = true
        }
        exercise(mock) {
            try {
                val first = CompletableDeferred<LiveReceipt>()
                val next = CompletableDeferred<LiveReceipt>()
                val queued = binding.submit(deployment) { first.complete(it) }
                while (mock.created.isEmpty()) delay(5)
                assertEquals(queued, binding.submit(migration) { next.complete(it) })
                assertEquals(queued, binding.submit(migration))
                mock.allowCreation.countDown()
                val accepted = LiveReceipt(LiveStatus.Accepted, queued.assignmentId)
                assertEquals(accepted, first.await())
                assertEquals(accepted, next.await())
                assertEquals(accepted, binding.submit(migration))
                assertEquals(listOf(queued.assignmentId), mock.created.toList())
                assertEquals(1, mock.runs.size)
                assertEquals(listOf("job1" to migration.brief), mock.steers.map { it.first to it.second })
            } finally {
                mock.allowCreation.countDown()
                mock.release.countDown()
            }
        }
    }

    @Test fun followUpQueuedDuringFailedCreationAsksForTheOriginalAssignment() {
        val mock = Booper().apply {
            holdCreation = true
            creationReply = MockResponse().setResponseCode(503)
        }
        exercise(mock) {
            val first = CompletableDeferred<LiveReceipt>()
            val next = CompletableDeferred<LiveReceipt>()
            val queued = binding.submit(deployment) { first.complete(it) }
            while (mock.created.isEmpty()) delay(5)
            assertEquals(queued, binding.submit(migration) { next.complete(it) })
            mock.allowCreation.countDown()
            assertEquals(LiveStatus.Unavailable, first.await().status)
            assertEquals(LiveStatus.NotSent, next.await().status)
            assertEquals(1, mock.created.size)
            assertTrue(mock.runs.isEmpty())
            binding.reset()
            assertTrue(binding.routingAssignments().isEmpty())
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

    @Test fun sessionListSocketClosingBeforeAdmissionDoesNotLoseTheAssignment() {
        val mock = Booper().apply { closeAfterListing = true }
        exercise(mock) {
            engine.refreshSessions()
            engine.sessions.first { it.loadedOnce && !it.loading }
            val receipt = deliver(deployment)
            assertEquals("Session POSTs: ${mock.created.size}, run POSTs: ${mock.runs.size}", LiveStatus.Accepted, receipt.status)
            assertEquals(listOf(receipt.assignmentId), mock.created)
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

    @Test fun pauseSteersOnlyTheSelectedAssignmentAndItsReviewWhileTheOtherRunContinues() {
        val deployLatch = CountDownLatch(1)
        val fixLatch = CountDownLatch(1)
        val mock = Booper().apply {
            runEventOverrides["job1"] = {
                deployLatch.await(10, TimeUnit.SECONDS)
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("event: run.completed\ndata: {\"output\":\"Deployment failed on missing env var\"}\n\n")
            }
            supportsSteer = true
            runStatusOverrides["job2"] = {
                val id = created[1]
                MockResponse().setBody(
                    """{"session_id":"$id","status":"completed","output":"Fix and review paused","steers":[{"input_id":"steer-1","taken":true}]}""",
                )
            }
            runEventOverrides["job2"] = {
                fixLatch.await(10, TimeUnit.SECONDS)
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("event: run.completed\ndata: {\"output\":\"Fix and review paused\"}\n\n")
            }
        }
        exercise(mock) {
            try {
                val deployId = requireNotNull(
                    deliver(LiveAssignmentRequest("req-deploy", "Investigate the deployment failure")).assignmentId,
                )
                val fixId = requireNotNull(
                    deliver(LiveAssignmentRequest("req-fix", "Fix the editor bug and get a review")).assignmentId,
                )
                assertEquals(LiveAssignmentState.Active, binding.assignments().first { it.id == deployId }.status)
                assertEquals(LiveAssignmentState.Active, binding.assignments().first { it.id == fixId }.status)
                assertTrue(deployId in engine.activity.value && fixId in engine.activity.value)

                assertEquals(LiveReceipt(LiveStatus.Queued, fixId), binding.pause(fixId))
                while (binding.assignments().first { it.id == fixId }.status != LiveAssignmentState.Paused) delay(5)
                val steer = mock.steers.single()
                assertEquals("job2", steer.first)
                assertTrue("review" in steer.second || "controle" in steer.second)
                assertFalse("deployment" in steer.second)
                assertTrue(steer.third.startsWith("live-"))
                assertTrue(mock.stoppedRuns.isEmpty())
                assertEquals(2, mock.runs.size)
                fixLatch.countDown()
                while (fixId in engine.activity.value) delay(5)
                assertTrue(deployId in engine.activity.value)
                assertTrue(
                    binding.notifications.value.any {
                        it.assignmentId == fixId && it.kind == LiveClarkNotificationKind.Paused
                    },
                )

                // Deployment keeps running and finishes cleanly while fix stays paused.
                deployLatch.countDown()
                while (binding.assignments().first { it.id == deployId }.status != LiveAssignmentState.Completed) delay(5)
                val completedDeploy = binding.assignments().first { it.id == deployId }
                assertEquals("Deployment failed on missing env var", completedDeploy.latestReply)
                assertTrue(completedDeploy.summary.contains("missing env var"))
                assertEquals(LiveAssignmentState.Paused, binding.assignments().first { it.id == fixId }.status)
                assertTrue(
                    binding.notifications.value.any {
                        it.assignmentId == deployId &&
                            it.kind == LiveClarkNotificationKind.Reply &&
                            it.previewText.contains("missing env var")
                    },
                )

                assertTrue(binding.showLatest(deployId))
                assertEquals(deployId, binding.notifications.value.first().sessionId)
                assertEquals(completedDeploy.latestReply, binding.notifications.value.first().previewText)
                assertEquals(2, mock.runs.size)

                // User can resume the paused fix later with a new follow-up.
                val resumed = deliver(LiveAssignmentRequest("req-resume-fix", "Continue fixing the editor bug", followUp = true, assignmentId = fixId))
                assertEquals(LiveReceipt(LiveStatus.Accepted, fixId), resumed)
                while (binding.assignments().first { it.id == fixId }.status != LiveAssignmentState.Completed) delay(5)
                assertEquals("Answer 3", binding.assignments().first { it.id == fixId }.latestReply)
            } finally {
                deployLatch.countDown()
                fixLatch.countDown()
            }
        }
    }

    @Test fun unsupportedSteeringStopsOnlyTheFixAndReleasesAWaitingRefinement() {
        val mock = Booper().apply {
            firstRunDrops = true
            runEventOverrides["job2"] = {
                release.await(10, TimeUnit.SECONDS)
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("event: run.completed\ndata: {\"output\":\"Investigation complete\"}\n\n")
            }
        }
        exercise(mock) {
            try {
                val fix = requireNotNull(deliver(bug).assignmentId)
                val investigation = requireNotNull(deliver(deployment).assignmentId)
                val waiting = CompletableDeferred<LiveReceipt>()
                binding.submit(migration.copy(assignmentId = fix)) { waiting.complete(it) }
                while (mock.steerAttempts.isEmpty()) delay(5)
                assertFalse(waiting.isCompleted)
                assertEquals(LiveReceipt(LiveStatus.Queued, fix), binding.pause(fix))
                val note = binding.notifications.first { notes ->
                    notes.any { it.sessionId == fix && it.kind == LiveClarkNotificationKind.Paused }
                }.first { it.kind == LiveClarkNotificationKind.Paused }
                assertTrue(note.previewText.contains("stop", ignoreCase = true))
                assertEquals(LiveStatus.Unavailable, waiting.await().status)
                while (mock.stoppedRuns.isEmpty() || fix in engine.activity.value) delay(5)
                assertEquals(listOf("job1"), mock.stoppedRuns)
                assertTrue(investigation in engine.activity.value)
                assertEquals(2, mock.runs.size)
                mock.release.countDown()
                val resume = deliver(LiveAssignmentRequest("resume", "Continue the fix", followUp = true, assignmentId = fix))
                assertEquals(LiveReceipt(LiveStatus.Accepted, fix), resume)
                assertEquals(3, mock.runs.size)
            } finally {
                mock.release.countDown()
            }
        }
    }

    @Test fun pendingApprovalStopsOnlyTheRunWithoutAnsweringForTheUser() = approvalDuringPause(alreadyPending = true)

    @Test fun approvalAfterAcceptedPauseStillAppearsInTheBar() = approvalDuringPause(alreadyPending = false)

    private fun approvalDuringPause(alreadyPending: Boolean) {
        val mock = Booper().apply {
            supportsSteer = true
            runEventOverrides["job1"] = {
                if (!alreadyPending) release.await(10, TimeUnit.SECONDS)
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "event: approval.request\ndata: {\"run_id\":\"job1\",\"request_id\":\"apr-1\",\"command\":\"Publish\",\"choices\":[\"once\",\"deny\"]}\n\n",
                )
            }
            runStatusOverrides["job1"] = {
                MockResponse().setBody(
                    """{"session_id":"${created.first()}","status":"running","approval":{"run_id":"job1","request_id":"apr-1","command":"Publish","choices":["once","deny"]}}""",
                )
            }
        }
        exercise(mock) {
            val id = requireNotNull(deliver(bug).assignmentId)
            try {
                if (!alreadyPending) {
                    binding.pause(id)
                    binding.notifications.first { notes -> notes.any { it.kind == LiveClarkNotificationKind.Paused } }
                    mock.release.countDown()
                }
                binding.notifications.first { notes -> notes.any { it.kind == LiveClarkNotificationKind.ApprovalNeeded } }
                assertEquals(LiveAssignmentState.NeedsApproval, binding.assignments().single().status)
                if (alreadyPending) {
                    binding.pause(id)
                    while (mock.stoppedRuns.isEmpty()) delay(5)
                    assertEquals(listOf("job1"), mock.stoppedRuns)
                    assertTrue(mock.steers.isEmpty())
                } else {
                    assertTrue(mock.stoppedRuns.isEmpty())
                    assertEquals("job1", mock.steers.single().first)
                }
                assertTrue(mock.resolvedApprovals.isEmpty())
                assertEquals(1, mock.runs.size)
            } finally {
                mock.release.countDown()
            }
        }
    }

    @Test fun failureAfterAcceptedPauseStillAppearsInTheBar() {
        val mock = Booper().apply {
            supportsSteer = true
            runEventOverrides["job1"] = {
                release.await(10, TimeUnit.SECONDS)
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("event: run.failed\ndata: {\"error\":\"Review failed\"}\n\n")
            }
        }
        exercise(mock) {
            try {
                val id = requireNotNull(deliver(bug).assignmentId)
                binding.pause(id)
                binding.notifications.first { notes -> notes.any { it.kind == LiveClarkNotificationKind.Paused } }
                mock.release.countDown()
                val notes = binding.notifications.first { notes -> notes.any { it.kind == LiveClarkNotificationKind.Error } }
                assertTrue(notes.any { it.sessionId == id && "Review failed" in it.previewText })
            } finally {
                mock.release.countDown()
            }
        }
    }

    @Test fun uncertainPauseBlocksFurtherSteeringAndNeverStopsOrRestartsTheRun() {
        val mock = Booper().apply {
            supportsSteer = true
            firstRunDrops = true
            steerReply = MockResponse().setBody("""{"accepted":true,"run_id":"wrong"}""")
        }
        exercise(mock) {
            val id = requireNotNull(deliver(bug).assignmentId)
            assertEquals(LiveReceipt(LiveStatus.Queued, id), binding.pause(id))
            binding.notifications.first { notes -> notes.any { it.sessionId == id && it.kind == LiveClarkNotificationKind.Error } }
            assertEquals(LiveAssignmentState.Uncertain, binding.assignments().single().status)
            assertEquals(LiveStatus.Unavailable, binding.pause(id).status)
            assertEquals(LiveStatus.Unavailable, binding.submit(migration.copy(assignmentId = id)).status)
            mock.release.countDown()
            while (id in engine.activity.value) delay(5)
            assertEquals(1, mock.steers.size)
            assertTrue(mock.stoppedRuns.isEmpty())
            assertEquals(1, mock.runs.size)
        }
    }

    @Test fun nonBlockingFollowUpsSteerActiveRunInOrderWithoutBlockingOrDuplicating() {
        val deployLatch = CountDownLatch(1)
        val mock = Booper().apply {
            supportsSteer = true
            runEventOverrides["job1"] = {
                deployLatch.await(10, TimeUnit.SECONDS)
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("event: run.completed\ndata: {\"output\":\"Deployment checked with migration and rollback\"}\n\n")
            }
            runStatusOverrides["job1"] = {
                val sessionId = created.first()
                MockResponse().setBody(
                    """{"session_id":"$sessionId","status":"completed","output":"Deployment checked with migration and rollback","steers":[{"input_id":"steer-1","taken":true},{"input_id":"steer-2","taken":true}]}""",
                )
            }
        }
        exercise(mock) {
            try {
                val deployId = requireNotNull(
                    deliver(LiveAssignmentRequest("s-deploy", "Investigate the deployment failure")).assignmentId,
                )
                val bugId = requireNotNull(
                    deliver(LiveAssignmentRequest("s-bug", "Check the editor bug")).assignmentId,
                )
                while (binding.assignments().first { it.id == bugId }.status != LiveAssignmentState.Completed) delay(5)
                assertTrue(deployId in engine.activity.value)

                // Only the explicit decision target can disambiguate concurrent threads.
                val fu1 = LiveAssignmentRequest(
                    "s-fu-1",
                    "Check whether yesterday's migration affected the deployment",
                    followUp = true, assignmentId = deployId,
                )
                assertEquals(LiveStatus.Ambiguous, binding.submit(fu1.copy(assignmentId = null)).status)
                val r1 = deliver(fu1)
                assertEquals(LiveReceipt(LiveStatus.Accepted, deployId), r1)
                // Re-submitting the exact same requestId returns cached receipt without duplicating the steer.
                assertEquals(r1, binding.submit(fu1))

                // Second follow-up also steers immediately in order without waiting for job1 to end.
                val fu2 = LiveAssignmentRequest(
                    "s-fu-2",
                    "Also inspect the rollback logs",
                    followUp = true,
                    assignmentId = deployId,
                )
                val r2 = deliver(fu2)
                assertEquals(LiveReceipt(LiveStatus.Accepted, deployId), r2)

                // job1 is STILL running — neither follow-up blocked on turns[id]?.job?.join()!
                assertTrue(deployId in engine.activity.value)
                assertEquals(2, mock.runs.size)
                assertEquals(
                    listOf(
                        "job1" to fu1.brief,
                        "job1" to fu2.brief,
                    ),
                    mock.steers.map { it.first to it.second },
                )
                assertEquals(2, mock.steers.map { it.third }.filter { it.startsWith("live-") }.distinct().size)

                deployLatch.countDown()
                while (binding.assignments().first { it.id == deployId }.status != LiveAssignmentState.Completed) delay(5)
                while (engine.activity.value.isNotEmpty()) delay(5)
                // Because Booper took both steers, no duplicate /v1/runs POST was sent.
                assertEquals(2, mock.runs.size)
            } finally {
                deployLatch.countDown()
            }
        }
    }

    @Test fun discreetNotificationQueuePreservesMultipleThreadsAndApprovalsWithoutOverwritingOrDuplicating() {
        val approvalLatch = CountDownLatch(1)
        val mock = Booper().apply {
            runEventOverrides["job1"] = {
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "event: approval.request\n" +
                        "data: {\"run_id\":\"job1\",\"request_id\":\"apr-42\",\"command\":\"kubectl rollout restart\",\"description\":\"Restart staging deployment\",\"choices\":[\"once\",\"deny\"]}\n\n" +
                        "event: assistant.delta\ndata: {\"delta\":\"Waiting\"}\n\n",
                )
            }
            runStatusOverrides["job1"] = {
                val sessionId = created.first()
                if (approvalLatch.count > 0) {
                    MockResponse().setBody(
                        """{"session_id":"$sessionId","status":"running","approval":{"run_id":"job1","request_id":"apr-42","command":"kubectl rollout restart","description":"Restart staging deployment","choices":["once","deny"]}}""",
                    )
                } else {
                    MockResponse().setBody(
                        """{"session_id":"$sessionId","status":"completed","output":"Staging deployment restarted"}""",
                    )
                }
            }
            runEventOverrides["job2"] = {
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("event: run.completed\ndata: {\"output\":\"Editor patch ready\"}\n\n")
            }
        }
        exercise(mock) {
            try {
                val deployId = requireNotNull(
                    deliver(LiveAssignmentRequest("n-deploy", "Investigate staging deployment")).assignmentId,
                )
                val bugId = requireNotNull(
                    deliver(LiveAssignmentRequest("n-bug", "Fix the editor bug")).assignmentId,
                )

                // Wait for both bug reply and deploy approval notification.
                while (
                    binding.notifications.value.none { it.assignmentId == bugId && it.kind == LiveClarkNotificationKind.Reply } ||
                    binding.notifications.value.none { it.assignmentId == deployId && it.kind == LiveClarkNotificationKind.ApprovalNeeded }
                ) delay(10)

                assertEquals(LiveAssignmentState.NeedsApproval, binding.assignments().first { it.id == deployId }.status)
                assertEquals(LiveAssignmentState.Completed, binding.assignments().first { it.id == bugId }.status)

                // Exactly one ApprovalNeeded notification for apr-42 (deduped across recovery polls).
                val approvals = binding.notifications.value.filter { it.kind == LiveClarkNotificationKind.ApprovalNeeded }
                assertEquals(1, approvals.size)
                assertEquals("Restart staging deployment", approvals.single().previewText)
                assertEquals(deployId, approvals.single().sessionId)

                // Resolve approval and let job1 complete.
                engine.resolveApproval(deployId, "once")
                approvalLatch.countDown()
                while (
                    binding.notifications.value.none { it.assignmentId == deployId && it.kind == LiveClarkNotificationKind.Reply }
                ) delay(10)

                val all = binding.notifications.value
                // Both Accepted, both Reply, and the ApprovalNeeded coexist without overwriting each other!
                assertEquals(2, all.count { it.kind == LiveClarkNotificationKind.Accepted })
                assertEquals(2, all.count { it.kind == LiveClarkNotificationKind.Reply })
                assertEquals(1, all.count { it.kind == LiveClarkNotificationKind.ApprovalNeeded })
                assertEquals(setOf(deployId, bugId), all.filter { it.kind == LiveClarkNotificationKind.Reply }.map { it.sessionId }.toSet())

                // Dismissing one notification leaves the others intact and never re-emits it.
                val dismissed = approvals.single().id
                binding.dismissNotification(dismissed)
                assertTrue(binding.notifications.value.none { it.id == dismissed })
                assertEquals(2, binding.notifications.value.count { it.kind == LiveClarkNotificationKind.Reply })
            } finally {
                approvalLatch.countDown()
            }
        }
    }

    @Test fun permittedContextIsFormattedAndBoundedWhileRawScreenshotsAndOversizeContextAreExcluded() {
        val mock = Booper()
        exercise(mock) {
            // Oversize context (>2048 chars) is refused.
            val oversize = LiveAssignmentRequest("ctx-too-big", "Check build", context = "x".repeat(2049))
            assertEquals(LiveStatus.Unavailable, binding.submit(oversize).status)
            assertTrue(mock.runs.isEmpty())

            // Raw inline data:image screenshot payload is stripped while permitted text stays cleanly bounded.
            val req = LiveAssignmentRequest(
                requestId = "ctx-1",
                brief = "Investigate the deployment failure",
                context = "Build #42 failed in staging\ndata:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB\nCommit abc1234",
            )
            val accepted = deliver(req)
            assertEquals(LiveStatus.Accepted, accepted.status)
            val id = requireNotNull(accepted.assignmentId)

            val assignment = binding.assignments().single()
            assertEquals("Investigate the deployment failure", assignment.title)
            assertFalse("Title must exclude context", assignment.title.contains("Build #42"))

            val run = mock.runs.single()
            val input = run["input"]!!.jsonPrimitive.content
            assertEquals(
                "Investigate the deployment failure\n\n$LIVE_CONTEXT_HEADER\nBuild #42 failed in staging\n\nCommit abc1234",
                input,
            )
            assertFalse("Raw screenshot data URL must never reach Booper", input.contains("data:image"))
            assertFalse("No images array in run payload", "images" in run)
            assertFalse("No files array in run payload", "files" in run)
            assertTrue("Idempotency key must be live-prefixed", mock.keys.single().startsWith("live-"))
            val instructions = run["instructions"]!!.jsonPrimitive.content
            assertTrue("TurnOrigin Desktop must be sent", instructions.contains("Windows PC"))
            assertTrue("TurnOrigin Live must be sent", instructions.contains("Live mode"))
            assertEquals(id, run["session_id"]!!.jsonPrimitive.content)
        }
    }
}
