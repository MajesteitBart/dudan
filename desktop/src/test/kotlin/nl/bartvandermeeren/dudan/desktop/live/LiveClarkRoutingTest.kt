package nl.bartvandermeeren.dudan.desktop.live

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.UploadClient
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.LiveHandoffTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveClarkRoutingTest {
    private val context = ConversationContext("", partial = false, pending = false, extendedIntents = true)
    private val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
    private val decisions = ConcurrentLinkedQueue<String>()
    private val prompts = ConcurrentLinkedQueue<String>()
    private val gate = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        prompts += Buffer().apply { req.body!!.writeTo(this) }.readUtf8()
        val route = checkNotNull(decisions.poll())
        Response.Builder().request(req).code(200).message("OK").protocol(Protocol.HTTP_1_1)
            .body("""{"answers":[{"name":"route","type":"choice","choice":"$route"}]}""".toResponseBody()).build()
    }.build())

    @Test fun directRequestsNeedAnExplicitDecision() = runBlocking {
        for (text in listOf(
            "Hey Clark, can you investigate that deployment failure?",
            "Clark wat staat er vandaag in mijn agenda?",
            "Hé, Clark! Kun je dit uitzoeken?",
            "Kan je aan Clark vragen of de build klaar is?",
            "Dudan, vraag Clark om het verslag samen te vatten.",
            "Hey Dudan, ask Clark to investigate Dudan crashes.",
            "Laat Clark uitzoeken waarom de build faalt",
            "Klark, investigate",
        )) {
            decisions += "Assign"
            val result = gate.evaluate(DecisionInput(text, conversation = context), prefs)
            assertEquals(text, ConversationIntent.Assign, result.intent)
            assertEquals(text, result.clarkPart)
            assertNull(result.desktopPart)
        }
    }

    @Test fun thirdPersonReportsNeverOfferAnAssignment() {
        for (text in listOf(
            "Clark heeft een PR gemaakt, open die", "Klark said the build is green, open the logs",
            "Clark's PR is ready, open it", "Clark created a PR and open the diff",
        )) {
            assertFalse(text, addressed.containsMatchIn(text))
            val choices = conversationChoices(text, context)
            assertTrue(text, "Start" in choices)
            assertFalse(text, choices.keys.any { it.startsWith("Both") || it == "Assign" || it.startsWith("FollowUp") })
        }
    }

    @Test fun readOnlyTopicsDoNotForceApprovalForTheWholeTask() = runBlocking {
        for (text in listOf(
            "Open deploy logs", "Show me merge conflicts", "Zoek huizen te koop in Breda",
            "Could you please open the deploy logs?", "Toon de merge conflicten",
        )) {
            assertTrue(text, CommandDslParser.isRiskyLabel(text))
            decisions += "ReadOnly"
            val decision = gate.evaluate(DecisionInput(text, conversation = context), prefs)
            assertEquals(text, ConversationIntent.ReadOnly, decision.intent)
            assertEquals(text, ActionRisk.Safe, decision.risk)
        }
        for (text in listOf(
            "Deploy logs", "Merge conflicts", "Koop een huis in Breda", "Open deploy logs and deploy the fix",
            "Show me merge conflicts, then push", "Zoek huizen te koop in Breda en stuur een bericht",
            "Open the delete dialog", "Click Send", "Klik op betalen", "Please approve the transfer",
        )) assertTrue(text, isConsequentialUtterance(text))
    }

    @Test fun followUpChoosesTheNamedThreadBeforeChangingWindows() = runBlocking {
        val jobs = listOf("job-91" to "Investigate deployment 42", "job-22" to "Check editor bug")
        val ctx = context.copy(assignments = jobs)
        val text = "Clark, check whether yesterday's migration affected deployment 42. Meanwhile, open Mail."
        decisions += "BothFollowUp0"
        val result = gate.evaluate(DecisionInput(text, acting = true, conversation = ctx), prefs)
        assertEquals(ConversationIntent.Both, result.intent)
        assertEquals("job-91", result.assignmentId)
        assertEquals(text.substringBefore(". Meanwhile"), result.clarkPart)
        assertEquals("open Mail.", result.desktopPart)
        assertFalse(result.attachScreenForAgent)
    }

    @Test fun modelSelectsMeaningFromSummariesAndNeverDefaultsToTheNewestJob() = runBlocking {
        val deploy = LiveAssignment("d", "Investigate the warning", summary = "Blue rollout, missing token")
        val fix = LiveAssignment("f", "Investigate a different warning", summary = "Editor patch awaiting review")
        val ctx = context.copy(assignments = listOf(deploy, fix).map { it.id to it.routingSummary() })
        suspend fun route(text: String, choice: String): DecisionOutput {
            decisions += choice
            return gate.evaluate(DecisionInput(text, conversation = ctx), prefs)
        }
        val pause = route("Clark, leave the fix for now, but keep looking into the deployment.", "PauseAssignment1")
        assertTrue("Blue rollout, missing token" in prompts.first() && "Editor patch awaiting review" in prompts.first())
        assertEquals(ConversationIntent.PauseAssignment, pause.intent)
        assertEquals("f", pause.assignmentId)
        val migration = route("Clark, check whether yesterday's migration had anything to do with it.", "FollowUp0")
        assertEquals("d", migration.assignmentId)
        assertFalse(migration.attachScreenForAgent)
        val result = route("Clark, wat kwam er uit het onderzoek naar de uitrol?", "Result0")
        assertEquals(ConversationIntent.Result, result.intent)
        assertEquals("d", result.assignmentId)
        val ambiguous = route("Clark, what about the warning?", "WhichAssignment")
        assertEquals(ConversationIntent.FollowUp, ambiguous.intent)
        assertNull(ambiguous.assignmentId)
        assertNull(route("Clark, inspect the warning.", "FollowUp5").intent)
        assertEquals(ConversationIntent.Assign, route("Clark, investigate a different bug", "Assign").intent)
    }

    @Test fun partialSpeechMentionsAndWithdrawnRequestsNeverAuthorizeHandoffs() = runBlocking {
        decisions += "Assign"
        assertNull(gate.evaluate(DecisionInput("Hey Clark, check the build", conversation = context.copy(partial = true)), prefs).intent)
        for (text in listOf(
            "Type Clark reviewed the proposal", "Typ Clark in de titel", "Clark said the job finished",
            "Clark heeft het verslag al gemaakt", "Clark, check the build, actually never mind",
            "Laat Clark met rust", "Laat Clark niet verder zoeken",
            "Clark, onderzoek de", "Hey Clark", "Ask Clark to", "When Clark replies, show me",
        )) {
            decisions += "Ignore"
            assertEquals(text, ConversationIntent.Ignore, gate.evaluate(DecisionInput(text, conversation = context), prefs).intent)
        }
    }

    @Test fun splitMixedSpeechRoutesOnceAndALaterFollowUpLeavesDesktopWorkAlone() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        val requests = mutableListOf<LiveAssignmentRequest>()
        val desktop = mutableListOf<String>()
        var working = false
        var releases = 0
        val handoff = object : LiveHandoff {
            override fun assignments() = requests.take(1).map { LiveAssignment("job-42", it.brief) }
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                requests += request
                return if (request.followUp) LiveReceipt(LiveStatus.Unavailable) else LiveReceipt(LiveStatus.Accepted, "job-42")
            }
        }
        val conversation = LiveConversation(
            scope, helper, LiveMemory(),
            factory = { _, callback -> object : RealtimeSpeech {
                override fun start() = callback(SpeechEvent.Ready)
                override fun close() {}
            } },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance == "Typ Clark in de titel") {
                        return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
                    }
                    return gate.evaluate(input, prefs)
                }
            },
            approvals = LiveApprovals(), acting = { working }, release = { releases++ },
            execute = { goal, _ -> desktop += goal },
            answer = { _, _ -> "" }, handoff = handoff,
        )
        try {
            conversation.start(prefs, shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            conversation.speech("Oké, Clark!", final = true, id = "lead")
            conversation.speech("onderzoek de deployment", final = false, id = "body")
            yield()
            assertTrue(requests.isEmpty())
            decisions += "Both"
            repeat(2) {
                conversation.speech("onderzoek de deployment open ondertussen Notepad", final = true, id = "body")
            }
            withTimeout(3_000) { while (requests.isEmpty()) delay(5) }
            assertEquals("Oké, Clark, onderzoek de deployment", requests.single().brief)
            assertEquals(listOf("open ondertussen Notepad"), desktop)
            working = true
            decisions += "FollowUp0"
            conversation.speech("Clark, check whether yesterday's migration affected it.", final = true, id = "follow")
            withTimeout(3_000) { while (requests.size < 2) delay(5) }
            assertEquals(2, requests.size)
            assertTrue(requests.last().followUp)
            assertEquals("job-42", requests.last().assignmentId)
            assertEquals(1, desktop.size)
            assertEquals(0, releases)
            assertEquals(LiveReceipt(LiveStatus.Unavailable).caption(), conversation.state.value.reply)
            working = false
            conversation.speech("Hey Clark", final = true, id = "lead2")
            conversation.speech("Typ Clark in de titel", final = true, id = "dictate")
            yield()
            assertEquals("Typ Clark in de titel", desktop.last())
            assertEquals(2, requests.size)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    private fun sharedWindow(): HelperFrame {
        val image = BufferedImage(200, 80, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color.BLUE
            fillRect(0, 0, 100, 80)
            color = Color.RED
            fillRect(100, 0, 100, 80)
            dispose()
        }
        // Match the native helper: crop before encoding, excluding the adjacent red draft.
        val crop = image.getSubimage(0, 0, 100, 80)
        val bytes = ByteArrayOutputStream().apply { ImageIO.write(crop, "jpg", this) }.toByteArray()
        val window = HelperWindow(51, "Deployment 42 failed", "Builds", -400, 0, 200, 160, focused = true)
        return HelperFrame(
            frameId = 51, originX = -400, screenWidth = 200, screenHeight = 160, imageWidth = 100, imageHeight = 80,
            activeWindow = window.title, activeProcess = window.process, foregroundHwnd = window.hwnd,
            jpegB64 = Base64.getEncoder().encodeToString(bytes), hash = "deployment",
            windows = listOf(window, HelperWindow(52, "Private draft", "Editor", -200, 0, 200, 160)),
        )
    }

    private fun session(scope: CoroutineScope, helper: FakeLiveHelper, binding: LiveHandoff, local: (String) -> Unit) =
        LiveConversation(
            scope, helper, LiveMemory(),
            factory = { _, callback -> object : RealtimeSpeech {
                override fun start() = callback(SpeechEvent.Ready)
                override fun close() {}
            } },
            gate = gate, approvals = LiveApprovals(), acting = { false }, release = {},
            execute = { goal, _ -> local(goal) }, focus = { _, _ -> fail("Unexpected focus") },
            answer = { _, _ -> "" }, handoff = binding,
        )

    private fun screenChoices() = Json.parseToJsonElement(prompts.last()).jsonObject
        .getValue("questions").jsonArray.single().jsonObject.getValue("choices").jsonArray
        .map { it.jsonObject }.filter { it.getValue("value").jsonPrimitive.content.startsWith("Screen") }
        .map { it.getValue("description").jsonPrimitive.content }

    @Test fun screenChoicesNameOnlyTheFocusedWindow() = runBlocking {
        decisions += "ScreenAssign"
        val decision = gate.evaluate(DecisionInput(
            "Clark, check this error", activeWindow = "Compile failure", activeProcess = "Console",
            conversation = context.copy(assignments = listOf("job" to "Investigate build issue")),
        ), prefs)
        assertTrue(decision.attachScreenForAgent)
        val choices = screenChoices()
        assertEquals(2, choices.size)
        assertTrue(choices.all { "focused window \"Compile failure\" (Console) only" in it })
        assertTrue("another window or monitor" in prompts.last())
    }

    @Test fun terminalOnOtherMonitorDoesNotShareFocusedDraft() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val draft = HelperWindow(51, "Unsent draft", "Mail", -400, 0, 400, 160, focused = true)
        val terminal = HelperWindow(52, "Terminal error", "Console", 0, 0, 400, 160, monitorIndex = 1)
        val helper = FakeLiveHelper(
            frame = sharedWindow().copy(activeWindow = draft.title, activeProcess = draft.process, windows = listOf(draft, terminal)),
            monitors = listOf(HelperMonitor(0, true, -400, 0, 400, 160), HelperMonitor(1, false, 0, 0, 400, 160)),
        ).apply { start() }
        val requests = mutableListOf<LiveAssignmentRequest>()
        val binding = object : LiveHandoff {
            override fun assignments() = emptyList<LiveAssignment>()
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                requests += request
                return LiveReceipt(LiveStatus.Queued, "unexpected")
            }
        }
        val conversation = session(scope, helper, binding) { fail("Unexpected desktop instruction") }
        try {
            conversation.start(prefs, shareImmediately = true)
            withTimeout(3_000) { conversation.visuals.state.first { it.framesObserved > 0 } }
            decisions += "MissingScreen"
            conversation.speech("Clark, look at the error in the terminal", final = true, id = "other-monitor")
            withTimeout(3_000) { conversation.state.first { it.reply == missingClarkScreen() } }
            assertTrue("focused window \"Unsent draft\" (Mail) only" in screenChoices().single())
            assertTrue(requests.isEmpty())
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun shareOnlyTheWindowAtReferenceTimeAndAskWhenMissing() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper(frame = sharedWindow()).apply { start() }
        val sent = mutableListOf<LiveAssignmentRequest>()
        val binding = object : LiveHandoff {
            override fun assignments() = emptyList<LiveAssignment>()
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                sent += request
                return LiveReceipt(LiveStatus.Queued, "job")
            }
        }
        val local = mutableListOf<String>()
        val conversation = session(scope, helper, binding) {
            assertTrue("Desktop must be dispatched before Clark submission", sent.isEmpty())
            local += it
        }
        val brief = "Hey Clark, can you investigate that deployment failure?"
        try {
            conversation.start(prefs, shareImmediately = true)
            withTimeout(3_000) { conversation.visuals.state.first { it.framesObserved > 0 } }
            conversation.speech(brief, final = false, id = "mixed")
            assertTrue(sent.isEmpty())
            delay(10)
            helper._events.emit(HelperEvent.FrameChanged(sharedWindow().copy(
                frameId = 52, activeWindow = "Private draft", foregroundHwnd = 52, hash = "private",
            )))
            withTimeout(3_000) { conversation.visuals.state.first { it.latestObservation?.frameId == 52L } }
            conversation.speech("$brief Meanwhile,", final = false, id = "mixed")
            decisions += "ScreenBoth"
            conversation.speech("$brief Meanwhile, open the second pull request.", final = true, id = "mixed")
            withTimeout(3_000) { while (sent.isEmpty()) delay(5) }
            assertTrue("Deployment 42 failed" in screenChoices().single())
            assertFalse("Private draft" in screenChoices().single())
            val request = sent.single()
            assertEquals(brief.dropLast(1), request.brief)
            assertEquals(listOf("open the second pull request."), local)
            assertTrue("Deployment 42" in requireNotNull(request.context))
            assertFalse("Private draft" in request.context)
            val screen = requireNotNull(request.screen)
            val source = screen.source()
            assertArrayEquals(Base64.getDecoder().decode(sharedWindow().jpegB64), source.open(0).use { it.readBytes() })
            val image = source.open(0).use { ImageIO.read(it) }
            assertEquals(100, image.width)
            assertEquals(80, image.height)
            assertTrue(Color(image.getRGB(95, 10)).blue > 200)
            conversation.stopSharing()
            assertFalse(screen.shared())
            decisions += "MissingScreen"
            conversation.speech(brief, final = true, id = "missing")
            withTimeout(3_000) { conversation.state.first { it.reply == missingClarkScreen() } }
            assertEquals(1, sent.size)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }

    @Test fun clarkRejectsUnprovenBytesAndCropsThatExtendPastTheReferencedWindow() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val frame = sharedWindow()
        val helper = FakeLiveHelper(frame = frame).apply { start() }
        val observer = LiveVisualObserver(helper, scope, VisualObserverConfig(captureInitialSnapshot = true))
        try {
            observer.start(consent = true)
            val obs = requireNotNull(observer.latestObservation())
            val window = requireNotNull(frame.windows).single { it.focused }
            val bytes = Base64.getDecoder().decode(frame.jpegB64)
            val crop = RecalledFrame(obs.observedAtMs, bytes)
            val changed = RecalledFrame(obs.observedAtMs, bytes + 0.toByte())
            val outside = obs.copy(screenWidth = obs.screenWidth + 1)
            assertTrue(runCatching { ClarkScreen(crop, outside, window) { true }.source() }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { ClarkScreen(changed, obs, window) { true }.source() }.exceptionOrNull() is HelperCaptureBlockedException)
        } finally {
            observer.close()
            scope.cancel()
        }
    }

    @Test fun streamingBoundsMustBelongToTheSameRecalledImage() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val frame = sharedWindow()
        val helper = FakeLiveHelper(frame = frame).apply { start() }
        val observer = LiveVisualObserver(helper, scope, VisualObserverConfig(captureInitialSnapshot = true))
        try {
            observer.start(consent = true)
            val at = requireNotNull(observer.latestObservation()).observedAtMs
            suspend fun referenceAfter(next: HelperFrame): ClarkScreen? {
                delay(10)
                helper._events.emit(HelperEvent.FrameChanged(next.copy(windows = null)))
                withTimeout(3_000) { observer.state.first { it.latestObservation?.frameId == next.frameId } }
                val reference = ClarkReference()
                reference.mark("Clark, check this warning.", SpeechTiming(speechEndMs = at), observer, helper, scope)
                return reference.evidence(observer)
            }
            assertNotNull(referenceAfter(frame.copy(frameId = 52)))
            val other = BufferedImage(200, 80, BufferedImage.TYPE_INT_RGB)
            val bytes = ByteArrayOutputStream().apply { ImageIO.write(other, "jpg", this) }.toByteArray()
            assertNull(referenceAfter(frame.copy(
                frameId = 53, jpegB64 = Base64.getEncoder().encodeToString(bytes), hash = "different",
            )))
        } finally {
            observer.stop()
            scope.cancel()
        }
    }

    @Test fun revokedUploadsAreDiscardedButUncertainAdmissionKeepsTheOriginalFile() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper(frame = sharedWindow()).apply { start() }
        val observer = LiveVisualObserver(helper, scope, VisualObserverConfig(captureInitialSnapshot = true))
        try {
            observer.start(consent = true)
            val reference = ClarkReference()
            reference.mark("Clark, check this warning.", SpeechTiming.EMPTY, observer, helper, scope)
            val screen = requireNotNull(reference.evidence(observer))
            val calls = ConcurrentLinkedQueue<String>()
            var current = true
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                calls += request.method
                val response = when (request.method) {
                    "POST" -> """{"id":"mock"}"""
                    "PUT" -> """{"complete":true,"path":"/mock/shared-window.jpg"}"""
                    "DELETE" -> "{}"
                    else -> error("Unexpected upload operation")
                }
                Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                    .body(response.toResponseBody()).build()
            }.build()
            val uploader = UploadClient(client) { UploadClient.Config("http://127.0.0.1", "fixture") }
            val uncertain = screen.source { current }.deliver(uploader, "Check this") { text ->
                assertTrue("/mock/shared-window.jpg" in text)
                ChatEngine.LiveDelivery.Uncertain
            }
            assertEquals(ChatEngine.LiveDelivery.Uncertain, uncertain)
            assertEquals(listOf("POST", "PUT"), calls.toList())
            calls.clear()
            val refused = screen.source {
                if (calls.contains("POST")) current = false
                current
            }.deliver(uploader, "Check this") { error("Revoked evidence must not start a run") }
            assertEquals(ChatEngine.LiveDelivery.Unavailable, refused)
            assertEquals(listOf("POST", "DELETE"), calls.toList())
        } finally {
            observer.close()
            scope.cancel()
        }
    }

    @Test fun followUpToUnsentJobAsksForWholeRequestAndExplicitRepeatCanStartIt() {
        val mock = LiveHandoffTest.Booper().apply { creationReply = MockResponse().setResponseCode(503) }
        LiveHandoffTest().exercise(mock) {
            val helper = FakeLiveHelper().apply { start() }
            val conversation = session(scope, helper, binding) { fail("Unexpected desktop instruction") }
            val job = "Clark, investigate the deployment failure."
            try {
                conversation.start(prefs, shareImmediately = true)
                conversation.state.first { it.connected && it.sharing }
                decisions += "Assign"
                conversation.speech(job, final = true, id = "unavailable")
                conversation.state.first { it.reply == LiveReceipt(LiveStatus.Unavailable).caption() }
                assertTrue(binding.assignments().isEmpty())
                assertEquals(LiveAssignmentState.NotSent, binding.routingAssignments().single().status)
                mock.creationReply = null
                decisions += "FollowUp0"
                conversation.speech("Clark, check whether yesterday's migration had anything to do with it.", true, "follow")
                conversation.state.first { it.reply == LiveReceipt(LiveStatus.NotSent).caption() }
                assertTrue("$job [NotSent]" in prompts.last())
                assertEquals(1, mock.created.size)
                assertTrue(mock.runs.isEmpty())

                decisions += "Assign"
                conversation.speech(job, final = true, id = "explicit-retry")
                binding.notifications.first { notes -> notes.any { it.kind == LiveClarkNotificationKind.Accepted } }
                assertEquals(2, mock.created.size)
                assertEquals(1, mock.runs.size)
                assertEquals(job, mock.runs.single().getValue("input").jsonPrimitive.content)
                assertEquals(binding.assignments(), binding.routingAssignments())
            } finally {
                conversation.stop()
            }
        }
    }

    /** Real chat and upload HTTP endpoints, synthetic speech, scripted routing, no desktop input. */
    @Test fun mockHandoffSurvivesClosingWindowsAndDeliversOneDelayedResultToThePhone() {
        val mock = System.getProperty("dudan.mock")
        val uploads = System.getProperty("dudan.uploadMock")
        assumeTrue("Set dudan.mock and dudan.uploadMock for the loopback mock journey", mock != null && uploads != null)
        require(java.net.URI(mock).host == "127.0.0.1" && java.net.URI(uploads).host == "127.0.0.1")
        runBlocking {
            val windows = CoroutineScope(coroutineContext + SupervisorJob())
            val phoneScope = CoroutineScope(coroutineContext + SupervisorJob())
            val settings = AppSettings(mock, "dev-key-dudan-0000000000", uploadUrl = uploads)
            val client = OkHttpClient.Builder().followRedirects(false).build()
            val api = HermesApi(client) { settings.server }
            val engine = ChatEngine(api, windows, device = TurnOrigin.Device.Desktop) { settings }
            val ledger = EgressGate()
            val binding = LiveHandoffBinding(engine, windows, ledger, { mock }, uploaderFor = { UploadClient(client) { settings.uploads } }) {
                settings.server.placementAccount()
            }
            val helper = FakeLiveHelper(frame = sharedWindow()).apply { start() }
            val desktop = mutableListOf<String>()
            val conversation = session(windows, helper, binding) { desktop += it }
            try {
                withTimeout(45_000) {
                    conversation.start(prefs, shareImmediately = true)
                    conversation.visuals.state.first { it.framesObserved > 0 }
                    decisions += "ScreenBoth"
                    conversation.speech(
                        "Clark, investigate that failure in the background. Meanwhile, open the second pull request.",
                        final = true, id = "one",
                    )
                    while (desktop.isEmpty()) delay(5)
                    assertEquals(listOf("open the second pull request."), desktop)
                    val accepted = binding.notifications.first { it.any { n -> n.kind == LiveClarkNotificationKind.Accepted } }
                        .first { it.kind == LiveClarkNotificationKind.Accepted }
                    val id = accepted.sessionId
                    assertEquals(listOf(EgressKind.Text, EgressKind.Image), ledger.entries().map { it.kind })
                    assertTrue(ledger.entries().all { it.purpose == EgressPurpose.Clark && it.host == "127.0.0.1" })
                    val other = CompletableDeferred<LiveReceipt>()
                    binding.submit(LiveAssignmentRequest("other", "Make a patch and get it reviewed")) { other.complete(it) }
                    val fix = requireNotNull(other.await().assignmentId)
                    assertNotEquals(id, fix)
                    assertEquals(listOf(EgressKind.Text, EgressKind.Image, EgressKind.Text), ledger.entries().map { it.kind })

                    helper._events.emit(HelperEvent.FrameChanged(sharedWindow().copy(
                        frameId = 52, activeWindow = "Private draft", foregroundHwnd = 52, hash = "draft",
                    )))
                    conversation.visuals.state.first { it.latestObservation?.frameId == 52L }
                    decisions += "FollowUp0"
                    conversation.speech("Clark, check whether yesterday's migration had anything to do with it.", true, "migration")
                    binding.notifications.first { notes ->
                        notes.any { it.sessionId == id && it.kind == LiveClarkNotificationKind.Accepted && it.id != accepted.id }
                    }
                    assertEquals(2, binding.assignments().size)
                    decisions += "WhichAssignment"
                    conversation.speech("Clark, how is that going?", true, "ambiguous")
                    conversation.state.first { it.reply == LiveReceipt(LiveStatus.Ambiguous).caption() }
                    assertEquals(2, binding.assignments().size)
                    decisions += "PauseAssignment1"
                    conversation.speech("Clark, leave the fix for now, but keep looking into the deployment.", true, "pause")
                    binding.notifications.first { it.any { n -> n.sessionId == fix && n.kind == LiveClarkNotificationKind.Paused } }
                    assertEquals(1, desktop.size)
                    conversation.stop()
                    windows.cancel()

                    val phone = ChatEngine(api, phoneScope) { settings }
                    suspend fun reload(thread: String): List<nl.bartvandermeeren.dudan.chat.UiMessage> {
                        phone.load(thread, force = true)
                        return phone.conversation(thread).first { it.loaded && !it.loading }.messages
                    }
                    var rows = reload(id)
                    while (rows.none { it.background != null }) {
                        delay(250)
                        rows = reload(id)
                    }
                    val result = rows.single { it.background != null }.background!!
                    assertTrue(result.summary.isNotBlank())
                    repeat(2) {
                        val messages = reload(id)
                        assertEquals(listOf(result.key), messages.mapNotNull { it.background?.key })
                        val assignment = messages.single { it.files.isNotEmpty() }
                        assertEquals("shared-window.jpg", assignment.files.single().name)
                        assertTrue("Deployment 42 failed" in assignment.text)
                        assertFalse("Private draft" in assignment.text || "pull request" in assignment.text)
                        assertTrue(reload(fix).none { it.background != null || it.files.isNotEmpty() })
                    }
                }
            } finally {
                if (windows.isActive) conversation.stop()
                windows.cancel()
                phoneScope.cancel()
            }
        }
    }
}
