package nl.bartvandermeeren.dudan.desktop

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.live.*
import okhttp3.*
import okio.ByteString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LiveConversationJourneyTest {
    @get:Rule val folder = TemporaryFolder()

    private class Audio : GeminiAudio {
        lateinit var capture: (ByteArray) -> Unit
        var closed = false
        val playback = mutableListOf<ByteArray>()
        override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) { this.capture = capture }
        override fun play(pcm: ByteArray) { playback.add(pcm) }
        override fun interruptPlayback() = Unit
        override fun close() { closed = true }
    }

    private class Wire(private val request: Request, private val listener: WebSocketListener) : WebSocket {
        val sent = mutableListOf<JsonObject>()
        var cancelled = false
        override fun request() = request
        var backlog = 0L
        override fun queueSize() = backlog
        override fun send(text: String): Boolean {
            sent.add(Json.parseToJsonElement(text).jsonObject)
            return true
        }
        override fun send(bytes: ByteString) = error("Expected JSON")
        override fun close(code: Int, reason: String?) = error("Expected immediate cancellation")
        override fun cancel() { cancelled = true }
        fun receive(text: String) = listener.onMessage(this, text)
        fun connect() {
            listener.onOpen(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
            assertTrue("setup" in sent.single())
            receive("""{"setupComplete":{}}""")
        }

        fun inputs() = sent.mapNotNull { it["realtimeInput"]?.jsonObject }

        fun revision(): Long {
            val content = sent.last { "clientContent" in it }.getValue("clientContent").jsonObject
            val turn = content.getValue("turns").jsonArray.single().jsonObject
            val text = turn.getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
            return Json.parseToJsonElement(text.substring(text.indexOf('{'))).jsonObject.getValue("revision").jsonPrimitive.long
        }

        private var nextId = 0
        fun steer(kind: String, instruction: String, revision: Long = revision()) {
            val args = buildJsonObject {
                put("kind", kind)
                put("instruction", instruction)
                put("revision", revision)
            }
            receive("""{"toolCall":{"functionCalls":[{"id":"call-${++nextId}","name":"steer","args":$args}]}}""")
        }
    }

    private class Journey(val scope: TestScope) {
        val helper = FakeLiveHelper(frame = HelperFrame(
            frameId = 1, foregroundHwnd = 42L, hash = "synthetic", jpegB64 = "/9j/2Q==",
            activeWindow = "Zen Browser",
        ))
        var unlocked = true
        val decisions = mutableListOf<String>()
        val submissions = mutableListOf<String>()
        val fallbackAsks = mutableListOf<String>()
        var bindTarget: Boolean = true
        lateinit var wire: Wire
        lateinit var audio: Audio
        private val http = OkHttpClient.Builder().addInterceptor { error("Unexpected provider call") }.build()
        private val prefs = LivePrefs(
            enabled = true,
            activationMode = LiveActivationMode.PushToTalk,
            geminiApiKey = "synthetic-gemini-key",
        )
        val controller = LiveSessionController(
            scope = scope.backgroundScope,
            helper = object : LiveHelper by helper {
                override suspend fun isDesktopUnlocked() = unlocked
            },
            decisionGate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    decisions.add(input.utterance)
                    return DecisionOutput(true, LiveRoute.ChatAgent, ActionRisk.Safe, provider = "synthetic")
                }
            },
            planner = StreamingPlanner(http, preferWebSocket = false),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
            onAskAgent = { prompt, _ -> fallbackAsks.add(prompt) },
            bindHandoff = { if (bindTarget) LiveHandoff { submissions.add(it) } else null },
            geminiFactory = { key, callback ->
                GeminiLiveClient(key, callback, object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener) =
                        Wire(request, listener).also { wire = it }
                }, { Audio().also { audio = it } }, { scope.testScheduler.currentTime })
            },
        )
        val conversation get() = controller.conversation
        val state get() = conversation.state.value
        fun drain() = scope.testScheduler.runCurrent()

        fun start() {
            controller.applyPrefs(prefs)
            drain()
            controller.startConversation()
            drain()
            assertTrue(state.toString(), state.active)
            assertFalse(state.connected)
            wire.connect()
            drain()
            assertTrue(state.connected)
        }
    }

    private fun journey(body: Journey.() -> Unit) = runTest {
        val home = LiveTestLauncher::class.java.getDeclaredField("home").apply { isAccessible = true }
        val original = LiveTestLauncher.home
        try {
            home.set(null, folder.root)
            val session = Journey(this)
            try {
                session.start()
                session.body()
            } finally {
                session.controller.stopService()
                session.drain()
            }
        } finally {
            home.set(null, original)
        }
    }

    @Test fun autoSharesActiveScreenAndHandsOffDirectlyWithoutPopup() = journey {
        // Screen sharing begins automatically on connect with no preview popup.
        assertTrue(state.sharing)
        assertNull(state.preview)
        assertEquals("/9j/2Q==", wire.inputs().single { "video" in it }.getValue("video")
            .jsonObject.getValue("data").jsonPrimitive.content)

        // Audio streams while screen sharing is active.
        audio.capture(ByteArray(640) { 2 })
        assertTrue(wire.inputs().any { "audio" in it })

        // Steering a task sends straight to the bound chat without a blocking popup.
        val summary = "Draft the report"
        wire.steer("start", summary)
        drain()
        assertEquals(listOf(summary), decisions)
        assertNull(controller.approval.value)
        assertEquals(listOf(summary), submissions)
        assertTrue(fallbackAsks.isEmpty())

        // Spoken replies play audio without interrupting or leaking the API key.
        wire.receive("""{"serverContent":{"inputTranscription":{"text":"What are you doing?"}}}""")
        wire.receive("""{"serverContent":{"outputTranscription":{"text":"Drafting it now."},
            "modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AwQ="}}]}}}""")
        drain()
        assertEquals("Drafting it now.", state.reply)
        assertArrayEquals(byteArrayOf(3, 4), audio.playback.single())
        assertFalse(wire.sent.toString().contains("synthetic-gemini-key"))
    }

    @Test fun handoffFallsBackToNewChatWhenNoChatIsOpen() = journey {
        bindTarget = false
        controller.stopConversation()
        drain()
        start()
        wire.steer("handoff", "Research competitor pricing")
        drain()
        assertTrue(submissions.isEmpty())
        assertEquals(listOf("Research competitor pricing"), fallbackAsks)
    }

    @Test fun mouseTakeoverCancelsActiveWorkAndRejectsOldRevisions() = journey {
        val revision = wire.revision()
        val cancels = helper.actions.count { it == "cancel" }
        assertTrue(helper._events.tryEmit(HelperEvent.UserTakeover("mouse", 123L)))
        drain()
        assertTrue(helper.actions.count { it == "cancel" } > cancels)
        assertFalse(helper.isHelperActing)
        // Stale revision from before takeover is rejected.
        wire.steer("handoff", "Stale retry", revision)
        drain()
        assertTrue(state.connected)
        assertTrue(submissions.isEmpty())
    }

    @Test fun onlyQueuedFramesCountAsSentAfterBackpressure() = journey {
        controller.stopConversation()
        drain()
        controller.startConversation()
        drain()
        wire.backlog = 40_000L
        wire.connect()
        drain()
        assertEquals(0, wire.inputs().count { "video" in it })
        wire.backlog = 0
        scope.testScheduler.advanceTimeBy(3001)
        drain()
        assertEquals(1, wire.inputs().count { "video" in it })
    }

    @Test fun pausingSharingKeepsAudioAndClearsRecallUntilResumed() = journey {
        assertTrue(state.sharing)
        conversation.preview(0)
        val frame = requireNotNull(state.preview)
        conversation.stopSharing()
        drain()
        assertTrue(state.connected)
        assertFalse(state.sharing)
        assertNull(state.preview)
        val captures = helper.snapshotMonitors.size
        val before = wire.inputs()
        scope.testScheduler.advanceTimeBy(2000)
        drain()
        conversation.sendPreview(frame)
        assertEquals(captures, helper.snapshotMonitors.size)
        assertEquals(before, wire.inputs())
        audio.capture(ByteArray(640) { 3 })
        assertTrue("audio" in wire.inputs().last())
    }

    @Test fun lockClosesMediaAndClearsRecall() = journey {
        conversation.preview(0)
        val frame = requireNotNull(state.preview)
        unlocked = false
        scope.testScheduler.advanceTimeBy(2001)
        drain()
        assertEquals(ConversationState(notice = ConversationState.Notice.Protected), state)
        assertTrue(wire.cancelled && audio.closed)
        val sent = wire.sent.size
        conversation.sendPreview(frame)
        audio.capture(ByteArray(640) { 2 })
        wire.receive("""{"serverContent":{"outputTranscription":{"text":"Late reply"}}}""")
        drain()
        assertEquals(sent, wire.sent.size)
        assertTrue(submissions.isEmpty())
        assertEquals(ConversationState(notice = ConversationState.Notice.Protected), state)
    }

    @Test fun stopDropsAlreadyQueuedEventsAndOldSocketCannotAffectNextSession() = journey {
        val old = wire
        val mic = audio
        old.receive("""{"serverContent":{"outputTranscription":{"text":"Private reply"}}}""")
        old.steer("handoff", "Private task")
        controller.stopConversation()
        assertTrue(old.cancelled && mic.closed)
        assertEquals(ConversationState(), state)
        controller.startConversation()
        drain()
        assertNotSame(old, wire)
        wire.connect()
        drain()
        old.receive("""{"serverContent":{"outputTranscription":{"text":"Late reply"}}}""")
        mic.capture(byteArrayOf(1, 2))
        drain()
        assertTrue(state.active && state.connected && state.sharing)
        assertTrue(submissions.isEmpty())
        assertFalse(wire.sent.toString().contains("Private"))
    }
}
