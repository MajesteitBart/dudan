package nl.bartvandermeeren.dudan.desktop

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.live.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveConversationJourneyTest {
    private class Speech(val emit: (SpeechEvent) -> Unit) : RealtimeSpeech {
        var closed = false
        override fun start() = emit(SpeechEvent.Ready)
        override fun close() { closed = true }
    }

    private class Journey(val scope: TestScope) {
        val helper = FakeLiveHelper().apply { isRunning = true }
        var unlocked = true
        var sample: String? = "AQ=="
        var captures = 0
        val decisions = mutableListOf<DecisionInput>()
        val submissions = mutableListOf<String>()
        lateinit var speech: Speech
        var answer: suspend () -> DecisionOutput = { DecisionOutput(true, LiveRoute.ChatAgent, ActionRisk.Safe) }
        private val http = OkHttpClient.Builder().addInterceptor { error("Unexpected provider call") }.build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture",
            decisionProvider = DecisionProvider.LocalOnly, plannerModel = "old", plannerServiceTier = "default")
        val controller = LiveSessionController(
            scope = scope.backgroundScope,
            helper = object : LiveHelper by helper {
                override suspend fun isDesktopUnlocked() = unlocked
                override suspend fun snapshot(maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?): HelperFrame {
                    assertFalse(includeWindows)
                    captures++
                    return HelperFrame(jpegB64 = checkNotNull(sample))
                }
            },
            decisionGate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    assertEquals(DecisionProvider.OpenAiDecisions, prefs.decisionProvider)
                    assertEquals("gpt-6-luna", prefs.decisionModel)
                    assertEquals("gpt-6.3-astra", prefs.plannerModel)
                    assertEquals("priority", prefs.plannerServiceTier)
                    decisions.add(input)
                    return answer()
                }
            },
            planner = StreamingPlanner(http, preferWebSocket = false),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
            bindHandoff = { LiveHandoff { submissions.add(it) } },
            speechFactory = { _, callback -> Speech(callback).also { speech = it } },
        )
        val conversation get() = controller.conversation
        val state get() = conversation.state.value
        fun drain() = scope.testScheduler.runCurrent()
        fun advance(ms: Long) { scope.testScheduler.advanceTimeBy(ms); drain() }
        fun final(text: String) { speech.emit(SpeechEvent.Final(text)); drain() }
    }

    private fun journey(body: Journey.() -> Unit) = runTest {
        with(Journey(this)) {
            try {
                controller.startConversation()
                drain()
                assertTrue(state.connected && state.sharing)
                body()
            } finally {
                controller.stopService()
                drain()
            }
        }
    }

    @Test fun onlyFinalSpeechReachesLunaWithTheLatestOneHzFrame() = journey {
        assertEquals(1, captures)
        speech.emit(SpeechEvent.Partial("Draft a"))
        drain()
        assertEquals("Draft a", state.transcript)
        assertTrue(decisions.isEmpty())
        sample = "Ag=="
        advance(1050)
        assertEquals(2, captures)
        final("Draft a report")
        assertEquals("Ag==", decisions.single().screenshotB64)
        assertEquals(listOf("Draft a report"), submissions)
        assertNull(controller.approval.value)
        assertEquals("Draft a report", state.transcript)
        val cancelled = helper.actions.count { it == "cancel" }
        answer = { DecisionOutput(false, LiveRoute.Ignore, ActionRisk.Safe) }
        final("I'm thinking")
        assertTrue(decisions.last().acting)
        assertEquals(listOf("user: Draft a report"), decisions.last().conversation)
        assertEquals(cancelled, helper.actions.count { it == "cancel" })
    }

    @Test fun captureGapsAndPauseNeverReuseFrames() = journey {
        sample = null
        advance(1050)
        answer = { DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe) }
        final("Click that")
        assertNull(decisions.last().screenshotB64)
        assertEquals(ConversationState.Notice.Protected, state.notice)
        sample = "Aw=="
        advance(1000)
        conversation.preview(0)
        assertNotNull(state.preview)
        conversation.stopSharing()
        drain()
        val before = captures
        advance(2000)
        assertEquals(before, captures)
        conversation.preview(0)
        assertNull(state.preview)
        final("Open that")
        assertNull(decisions.last().screenshotB64)
        assertEquals(ConversationState.Notice.ShareFirst, state.notice)
        conversation.share()
        drain()
        answer = { DecisionOutput(true, LiveRoute.Reply, ActionRisk.Safe, reply = "Here's the report") }
        final("What is it?")
        assertEquals("Aw==", decisions.last().screenshotB64)
        assertEquals("Here's the report", state.reply)
    }

    @Test fun spokenCancellationKeepsTheNextInstructionWhileLunaIsBusy() = journey {
        val delayed = CompletableDeferred<DecisionOutput>()
        answer = { delayed.await() }
        final("Stop.")
        final("Open Gmail instead.")
        assertEquals(1, decisions.size)
        answer = { DecisionOutput(true, LiveRoute.ChatAgent, ActionRisk.Safe) }
        delayed.complete(DecisionOutput(true, LiveRoute.Ignore, ActionRisk.Safe, cancelTask = true))
        drain()
        assertEquals(listOf("Stop.", "Open Gmail instead."), decisions.map { it.utterance })
        assertEquals(listOf("Open Gmail instead."), submissions)
        assertEquals("Open Gmail instead.", state.transcript)
        assertTrue(conversation.matches(prefs.copy(plannerBaseUrl = "https://hotkeys.invalid")))
    }

    @Test fun takeoverDropsQueuedAndLateDecisionsButKeepsListening() = journey {
        val delayed = CompletableDeferred<DecisionOutput>()
        answer = { withContext(NonCancellable) { delayed.await() } }
        final("First")
        final("Second")
        assertEquals(1, decisions.size)
        controller.cancelActive("mouse")
        delayed.complete(DecisionOutput(true, LiveRoute.ChatAgent, ActionRisk.Safe))
        drain()
        assertTrue(submissions.isEmpty())
        assertEquals("", state.transcript)
        assertEquals(1, decisions.size)
        final("Next")
        assertEquals(listOf("Next"), submissions)
    }

    @Test fun lockAndOldSocketCannotLeakIntoANewSession() = journey {
        val old = speech
        unlocked = false
        advance(1100)
        assertTrue(old.closed)
        assertEquals(ConversationState(notice = ConversationState.Notice.Protected), state)
        unlocked = true
        controller.startConversation()
        drain()
        old.emit(SpeechEvent.Final("Late"))
        old.emit(SpeechEvent.Error("Old error"))
        drain()
        assertTrue(state.connected && decisions.isEmpty())
        speech.emit(SpeechEvent.Error("Disconnected"))
        drain()
        assertTrue(speech.closed)
        assertEquals(ConversationState(notice = ConversationState.Notice.Connection), state)
    }

    @Test fun screenQuestionUsesRealDecisionAndReadOnlyPlannerRequestsOnLoopback() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture", usePaidApiForPlanner = true,
            plannerBaseUrl = "https://hotkeys.invalid/v1")
        val helper = FakeLiveHelper().apply { isRunning = true }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("api.openai.com", req.url.host)
            val loopback = server.url(req.url.encodedPath).newBuilder().host("127.0.0.1").build()
            chain.proceed(req.newBuilder().url(loopback).build())
        }.build()
        lateinit var speech: Speech
        val controller = LiveSessionController(this, helper, DecisionGate(http), StreamingPlanner(http),
            SpeechTranscriber(http), prefsProvider = { prefs },
            speechFactory = { _, callback -> Speech(callback).also { speech = it } })
        try {
            controller.startConversation()
            val state = controller.conversation.state
            withTimeout(4000) { while (helper.snapshotMonitors.isEmpty()) delay(10) }
            for (sharing in listOf(true, false)) {
                if (!sharing) controller.conversation.stopSharing()
                val label = if (sharing) "Draft" else "Paused"
                server.enqueue(MockResponse().setBody("""{"answers":[{"type":"choice","name":"route","choice":"question"}]}"""))
                server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    """data: {"type":"response.output_text.delta","delta":"click 12 20 \"ignore\"\ndone \"$label\"\n"}""" +
                        "\n\ndata: [DONE]\n\n"))
                speech.emit(SpeechEvent.Final("Which window?"))
                withTimeout(5000) { while (state.value.reply != label) delay(10) }
                for (path in listOf("/v1/decisions", "/v1/responses")) {
                    val req = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                    assertEquals(path, req.path)
                    val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
                    val input = body.getValue("input")
                    assertTrue(input.toString().contains("Which window?"))
                    assertEquals(sharing, input.toString().contains("data:image/jpeg;base64,"))
                    if (path.endsWith("decisions")) {
                        assertEquals("gpt-6-luna", body.getValue("model").jsonPrimitive.content)
                    } else {
                        assertEquals("gpt-6.3-astra", body.getValue("model").jsonPrimitive.content)
                        assertEquals("priority", body.getValue("service_tier").jsonPrimitive.content)
                        assertEquals("low", body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
                    }
                }
            }
            assertTrue(helper.actions.none { it.startsWith("click:") })
            assertEquals(4, server.requestCount)
        } finally {
            controller.stopService()
            server.shutdown()
        }
    }
}
