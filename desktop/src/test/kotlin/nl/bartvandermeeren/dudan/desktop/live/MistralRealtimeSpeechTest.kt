package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

class MistralRealtimeSpeechTest {
    private companion object {
        val speech = ByteArray(960) { if (it % 2 == 0) 0 else -8 }
        val silence = ByteArray(960)
        const val CREATED = """{"type":"session.created","session":{"request_id":"ws-1","model":"voxtral-mini-transcribe-realtime-3-0-4","audio_format":{"encoding":"pcm_s16le","sample_rate":16000}}}"""
        const val UPDATED = """{"type":"session.updated","session":{"request_id":"ws-1","model":"voxtral-mini-transcribe-realtime-3-0-4","audio_format":{"encoding":"pcm_s16le","sample_rate":24000},"target_streaming_delay_ms":240,"language":null,"context_bias":["Transcribe strictly in Dutch (Nederlands) or English only"]}}"""
        fun delta(text: String) = """{"type":"transcription.text.delta","text":"$text"}"""
        fun done(text: String) = """{"type":"transcription.done","text":"$text"}"""
    }

    private class Sound : RealtimeMicrophone {
        lateinit var capture: (ByteArray) -> Unit
        lateinit var failure: () -> Unit
        var opened = false
        var closed = false
        override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
            opened = true
            this.capture = capture
            failure = failed
        }
        override fun close() { closed = true }
    }

    private class Session(
        config: RealtimeSpeechConfig = RealtimeSpeechConfig(),
        language: String? = MistralRealtimeSpeech.resolveSessionLanguage(config.languages),
        delayMs: Int = MistralRealtimeSpeech.DEFAULT_STREAMING_DELAY_MS,
        contextBiasTerms: List<String> = MistralRealtimeSpeech.defaultContextBias(config.languages),
        initialTime: Long = 1_000L,
    ) : WebSocket, WebSocket.Factory, AutoCloseable {
        val sound = Sound()
        val events = mutableListOf<SpeechEvent>()
        val sent = mutableListOf<JsonObject>()
        var time = initialTime
        var queued = 0L
        var cancelled = false
        lateinit var req: Request
        lateinit var listener: WebSocketListener
        val client = MistralRealtimeSpeech(
            apiKey = "mistral-fixture",
            onEvent = { events.add(it) },
            factory = this,
            sound = { sound },
            now = { time },
            config = config,
            language = language,
            targetStreamingDelayMs = delayMs,
            contextBiasTerms = contextBiasTerms,
        )
        init {
            client.start()
            listener.onOpen(
                this,
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                    .code(101).message("Switching Protocols").build(),
            )
        }
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            req = request
            this.listener = listener
            return this
        }
        override fun request() = req
        override fun queueSize() = queued
        override fun send(text: String): Boolean {
            sent.add(Json.parseToJsonElement(text).jsonObject)
            return true
        }
        override fun send(bytes: ByteString) = error("Unexpected binary frame")
        override fun close(code: Int, reason: String?) = error("Expected cancellation")
        override fun cancel() { cancelled = true }
        override fun close() = client.close()
        fun receive(text: String) = listener.onMessage(this, text)
        fun ready() {
            receive(CREATED)
            receive(UPDATED)
        }
        fun feed(frame: ByteArray, count: Int = 1) {
            repeat(count) {
                time += REALTIME_FRAME_MS
                sound.capture(frame)
            }
        }
    }

    @Test fun handshakeConfiguresBilingualNlEn24kPcmByDefault() = Session().use { s ->
        assertEquals(
            "https://api.mistral.ai/v1/audio/transcriptions/realtime?model=voxtral-mini-transcribe-realtime-3",
            s.req.url.toString(),
        )
        assertEquals("Bearer mistral-fixture", s.req.header("Authorization"))
        assertTrue("session.update waits for session.created", s.sent.isEmpty())

        s.receive(CREATED)
        assertFalse(s.sound.opened)
        val update = s.sent.single()
        assertEquals("session.update", update.requiredText("type"))
        val session = update.getValue("session").jsonObject
        val format = session.getValue("audio_format").jsonObject
        assertEquals("pcm_s16le", format.requiredText("encoding"))
        assertEquals(24_000, format.getValue("sample_rate").jsonPrimitive.int)
        assertEquals(240, session.getValue("target_streaming_delay_ms").jsonPrimitive.int)
        assertFalse("Bilingual nl+en omits pinned language so Mistral auto-detects per utterance", "language" in session)
        assertFalse("Must never send unsupported multi-language array", "languages" in session)
        assertEquals(
            listOf(MistralRealtimeSpeech.BILINGUAL_NL_EN_BIAS),
            session.getValue("context_bias").jsonArray.map { it.jsonPrimitive.content },
        )

        s.receive(UPDATED)
        assertTrue(s.sound.opened)
        assertEquals(listOf(SpeechEvent.Ready), s.events)

        // Mid-session keyword updates must not emit session.update after setup.
        s.client.updateSessionKeywords(listOf("Chrome - GitHub"), listOf("Extra"))
        s.client.updateContext("prompt", listOf("Other"))
        assertEquals(1, s.sent.size)
    }

    @Test fun languageResolutionSupportsBilingualNlEnAndSingleLanguagePinning() {
        Session(config = RealtimeSpeechConfig(languages = listOf("nl", "en"))).use { s ->
            s.receive(CREATED)
            val session = s.sent.single().getValue("session").jsonObject
            assertFalse("language" in session)
            assertEquals(
                listOf(MistralRealtimeSpeech.BILINGUAL_NL_EN_BIAS),
                session.getValue("context_bias").jsonArray.map { it.jsonPrimitive.content },
            )
        }
        Session(config = RealtimeSpeechConfig(languages = listOf("nl"))).use { s ->
            s.receive(CREATED)
            val session = s.sent.single().getValue("session").jsonObject
            assertEquals("nl", session.requiredText("language"))
            assertFalse("context_bias" in session)
        }
        Session(config = RealtimeSpeechConfig(languages = listOf("en"))).use { s ->
            s.receive(CREATED)
            val session = s.sent.single().getValue("session").jsonObject
            assertEquals("en", session.requiredText("language"))
            assertFalse("context_bias" in session)
        }
    }

    @Test fun streamsPartialsFlushesAndHandlesMultipleUtterancesOnOneSocket() = Session().use { s ->
        s.ready()
        s.events.clear()

        // First utterance
        s.feed(speech, 6)
        s.receive(delta("Open"))
        s.receive(delta(" GitHub."))
        val partial = s.events.filterIsInstance<SpeechEvent.Partial>().last()
        assertEquals("Open GitHub.", partial.text)
        assertTrue(partial.itemId.startsWith("mistral-"))
        assertEquals(1L, partial.turnSeq)

        // Trailing silence commits via input_audio.flush (never input_audio.clear)
        s.feed(silence, 12)
        assertEquals("input_audio.flush", s.sent.last().requiredText("type"))
        val firstId = partial.itemId

        s.receive(done("Open GitHub."))
        val final1 = s.events.filterIsInstance<SpeechEvent.Final>().single()
        assertEquals("Open GitHub.", final1.text)
        assertEquals(firstId, final1.itemId)
        assertEquals(1L, final1.turnSeq)
        assertTrue(final1.timing.committedMs > 0L)

        // Second utterance on the same persistent socket
        s.events.clear()
        s.feed(speech, 6)
        s.receive(delta("Scroll down."))
        s.feed(silence, 12)
        s.receive(done("Scroll down."))
        val final2 = s.events.filterIsInstance<SpeechEvent.Final>().single()
        assertEquals("Scroll down.", final2.text)
        assertNotEquals(firstId, final2.itemId)
        assertEquals(2L, final2.turnSeq)
    }

    @Test fun discardPendingAndTransientClearUseFlushAndSuppressStaleDone() = Session().use { s ->
        s.ready()
        s.events.clear()

        // Brief transient click (< minCommitVoicedFrames, no deltas) clears via input_audio.flush.
        s.feed(speech, 2)
        s.feed(silence, 10)
        assertTrue("Never sends unsupported input_audio.clear", s.sent.none { it.requiredText("type") == "input_audio.clear" })
        assertEquals("input_audio.flush", s.sent.last().requiredText("type"))
        s.receive(done(""))
        assertTrue(s.events.isEmpty())

        // Active speech interrupted by discardPending flushes server buffer and swallows late delta + done.
        s.feed(speech, 6)
        s.receive(delta("Delete"))
        s.events.clear()
        val sentBeforeDiscard = s.sent.size
        s.client.discardPending()
        assertEquals(sentBeforeDiscard + 1, s.sent.size)
        assertEquals("input_audio.flush", s.sent.last().requiredText("type"))

        s.receive(delta(" everything"))
        s.receive(done("Delete everything"))
        assertTrue("Discarded turn must emit no partials or finals", s.events.isEmpty())

        // Next utterance works cleanly on the same socket.
        s.feed(speech, 6)
        s.receive(delta("Open Notepad."))
        s.feed(silence, 12)
        s.receive(done("Open Notepad."))
        assertEquals("Open Notepad.", s.events.filterIsInstance<SpeechEvent.Final>().single().text)
    }

    @Test fun emptyDoneAfterPartialRevokesProvisionalText() = Session().use { s ->
        s.ready()
        s.events.clear()

        s.feed(speech, 6)
        s.receive(delta("Uh"))
        val itemId = s.events.filterIsInstance<SpeechEvent.Partial>().single().itemId
        s.client.commitNow()
        s.events.clear()

        s.receive(done(""))
        val reset = s.events.filterIsInstance<SpeechEvent.Partial>().single()
        assertEquals("", reset.text)
        assertEquals(itemId, reset.itemId)
    }

    @Test fun setupRetriesWithoutRejectedOptionalParamAndReportsTimeout() = Session().use { s ->
        s.receive(CREATED)
        assertEquals(1, s.sent.size)
        s.receive("""{"type":"error","error":{"code":3051,"message":"Invalid context_bias length"}}""")
        assertEquals(2, s.sent.size)
        val retrySession = s.sent[1].getValue("session").jsonObject
        assertFalse("context_bias" in retrySession)
        assertFalse("language" in retrySession)

        s.receive(UPDATED)
        assertTrue(s.sound.opened)

        // Commit an utterance and keep mic frames flowing past the 3 s deadline without transcription.done.
        s.feed(speech, 6)
        s.client.commitNow()
        s.feed(silence, 151)
        s.client.checkTimeout()
        val err = s.events.filterIsInstance<SpeechEvent.Error>().single()
        assertEquals(SpeechFailure.TranscriptTimeout, err.failure)
        assertTrue(s.cancelled)
    }

    @Test fun reportsRateLimitAsRetryableConnectionAndQuotaAsQuota() {
        Session().use { s ->
            s.receive(CREATED)
            s.receive("""{"type":"error","error":{"code":429,"message":"Rate limit exceeded"}}""")
            val err = s.events.filterIsInstance<SpeechEvent.Error>().single()
            assertEquals(SpeechFailure.Connection, err.failure)
            assertTrue(s.cancelled)
        }
        Session().use { s ->
            s.receive(CREATED)
            s.receive("""{"type":"error","error":{"code":"insufficient_quota","message":"Quota exhausted"}}""")
            val err = s.events.filterIsInstance<SpeechEvent.Error>().single()
            assertEquals(SpeechFailure.Quota, err.failure)
            assertTrue(s.cancelled)
        }
    }

    @Test fun liveConversationPassesMistralKeyAndChecksProviderChanges() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var capturedProvider: SttProvider? = null
        var capturedKey: String? = null
        val helper = FakeLiveHelper().apply { start() }
        val conversation = LiveConversation(
            scope = scope,
            helper = helper,
            memory = LiveMemory(),
            factory = { _, _ -> error("should use speechByProvider") },
            speechByProvider = { provider, apiKey, emit ->
                capturedProvider = provider
                capturedKey = apiKey
                object : RealtimeSpeech {
                    override fun start() { emit(SpeechEvent.Ready) }
                    override fun close() = Unit
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput = error("unused")
            },
            approvals = LiveApprovals(),
            acting = { false },
            release = {},
            execute = { _, _ -> },
            focus = { _, _ -> },
            answer = { _, _ -> "" },
        )

        try {
            // Missing Mistral key must fail closed with Notice.SttKey even when OpenAI key is set.
            val missingMistral = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-openai-key",
                sttProvider = SttProvider.Mistral,
                sttApiKey = "",
            )
            conversation.start(missingMistral)
            withTimeout(2_000) { while (conversation.state.value.active) yield() }
            assertEquals(ConversationState.Notice.SttKey, conversation.state.value.notice)
            assertNull("Must never fall back to OpenAI key for Mistral", capturedKey)

            // With Mistral key set, LiveConversation connects with SttProvider.Mistral + sttApiKey.
            val validMistral = missingMistral.copy(sttApiKey = "mistral-key-123")
            conversation.start(validMistral)
            withTimeout(2_000) { while (!conversation.state.value.connected) yield() }
            assertEquals(SttProvider.Mistral, capturedProvider)
            assertEquals("mistral-key-123", capturedKey)
            assertTrue(conversation.matches(validMistral))
            assertFalse(conversation.matches(validMistral.copy(sttProvider = SttProvider.OpenAi)))
            assertFalse(conversation.matches(validMistral.copy(sttApiKey = "mistral-key-456")))
            conversation.stop()
        } finally {
            scope.cancel()
        }
    }
}
