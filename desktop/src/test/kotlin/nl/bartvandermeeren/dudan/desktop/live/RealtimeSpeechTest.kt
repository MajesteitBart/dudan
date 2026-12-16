package nl.bartvandermeeren.dudan.desktop.live

import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.Proxy as NetworkProxy
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.TargetDataLine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

class RealtimeSpeechTest {
    private companion object {
        val speech = ByteArray(960) { if (it % 2 == 0) 0 else -8 }
        val silence = ByteArray(960)
        const val READY = """{"type":"session.updated","session":{"type":"transcription","audio":{"input":{
            "format":{"type":"audio/pcm","rate":24000},"transcription":{"model":"gpt-live-transcribe"},
            "turn_detection":null
        }}}}"""
        fun ack(id: String, previous: String = "null") =
            """{"type":"input_audio_buffer.committed","item_id":"$id","previous_item_id":$previous}"""
        fun delta(id: String, text: String) =
            """{"type":"conversation.item.input_audio_transcription.delta","item_id":"$id","content_index":0,"delta":"$text"}"""
        fun final(id: String, text: String) =
            """{"type":"conversation.item.input_audio_transcription.completed","item_id":"$id","content_index":0,"transcript":"$text"}"""
    }

    private class Sound : RealtimeMicrophone {
        lateinit var capture: (ByteArray) -> Unit
        lateinit var failure: () -> Unit
        var opened = false
        var closed = false
        var unavailable = false
        override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
            check(!unavailable)
            opened = true
            this.capture = capture
            failure = failed
        }
        fun phrase() {
            repeat(8) { capture(speech) }
            repeat(30) { capture(silence) }
        }
        override fun close() { closed = true }
    }

    private class Session : WebSocket, WebSocket.Factory, AutoCloseable {
        val sound = Sound()
        val events = mutableListOf<SpeechEvent>()
        val sent = mutableListOf<JsonObject>()
        var time = 0L
        var queued = 0L
        var cancelled = false
        var connections = 0
        var onReceive: (SpeechEvent) -> Unit = {}
        lateinit var req: Request
        lateinit var listener: WebSocketListener
        val client = OpenAiRealtimeSpeech("fixture", { events.add(it); onReceive(it) }, this, { sound }, { time })
        init {
            client.start()
            listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
        }
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            connections++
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
        fun ready() = receive(READY)
    }

    @Test fun onlyConfirmedTranscriptionSessionsCanSendPcm() = Session().use { s ->
        assertEquals("https://api.openai.com/v1/realtime?intent=transcription", s.req.url.toString())
        assertEquals("Bearer fixture", s.req.header("Authorization"))
        assertNull(s.req.header("OpenAI-Beta"))
        val update = s.sent.single()
        assertEquals("session.update", update.requiredText("type"))
        val config = update.getValue("session").jsonObject
        assertEquals("transcription", config.requiredText("type"))
        val input = config.getValue("audio").jsonObject.getValue("input").jsonObject
        assertEquals(JsonNull, input["turn_detection"])
        assertEquals(Json.parseToJsonElement("""{"type":"audio/pcm","rate":24000}"""), input["format"])
        assertEquals(Json.parseToJsonElement("""{"model":"gpt-live-transcribe","languages":["en","nl"]}"""), input["transcription"])
        s.receive("""{"type":"session.created"}""")
        assertFalse(s.sound.opened)
        s.ready()
        repeat(100) { s.sound.capture(silence) }
        assertEquals(1, s.sent.size)
        s.sound.phrase()
        val frames = s.sent.drop(1).dropLast(1)
        assertEquals(46, frames.size)
        assertTrue(frames.all { it.requiredText("type") == "input_audio_buffer.append" })
        assertArrayEquals(speech, Base64.getDecoder().decode(frames[8].requiredText("audio")))
        assertEquals("input_audio_buffer.commit", s.sent.last().requiredText("type"))
        assertEquals(listOf(SpeechEvent.Ready), s.events)
    }

    @Test fun quietLaptopSpeechAndBackgroundHumUseDifferentOnsetLevels() {
        fun pcm(sample: Int) = ByteArray(960) { if (it % 2 == 0) sample.toByte() else (sample shr 8).toByte() }
        var commits = 0
        val detector = RealtimeVoiceDetector({}, { commits++ }, { fail("Unexpected clear") })
        repeat(70) { detector.capture(pcm(15)) }
        repeat(12) { detector.capture(pcm(110)) }
        repeat(30) { detector.capture(pcm(15)) }
        assertEquals(1, commits)
        val fan = RealtimeVoiceDetector({}, { commits++ }, { fail("Unexpected clear") })
        repeat(80) { fan.capture(pcm(120)) }
        repeat(10) { fan.capture(pcm(190)) }
        assertFalse(fan.speaking)
        repeat(10) { fan.capture(pcm(600)) }
        repeat(30) { fan.capture(pcm(120)) }
        assertEquals(2, commits)
    }

    @Test fun sustainedNoiseClearsUnfinishedAudioAndTheNextPhraseStillWorks() = Session().use { s ->
        s.ready()
        repeat(5) { s.sound.capture(speech) }
        s.receive(delta("noise", "Never submit"))
        s.client.discardPending()
        repeat(3500) { s.sound.capture(speech) }
        assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.clear" })
        assertEquals("input_audio_buffer.clear", s.sent.last().requiredText("type"))
        assertTrue(s.sent.none { it.requiredText("type") == "input_audio_buffer.commit" })
        assertEquals(SpeechEvent.Partial(""), s.events.last())
        s.receive("""{"type":"input_audio_buffer.cleared"}""")
        s.receive(final("noise", "Never submit"))
        repeat(80) { s.sound.capture(silence) }
        s.sound.phrase()
        s.receive(ack("b"))
        s.receive(final("b", "Fresh request"))
        assertEquals(listOf(SpeechEvent.Final("Fresh request")), s.events.filterIsInstance<SpeechEvent.Final>())
        assertFalse(s.cancelled)
    }

    @Test fun takeoverDiscardsBothCommittedAndStillSpokenTurns() = Session().use { s ->
        s.ready()
        s.sound.phrase()
        repeat(5) { s.sound.capture(speech) }
        s.client.discardPending()
        s.receive(delta("b", "stale partial"))
        repeat(30) { s.sound.capture(silence) }
        s.sound.phrase()
        s.receive(ack("a"))
        s.receive(final("a", "old"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "also old"))
        s.receive(ack("c", "\"b\""))
        s.receive(final("c", "new"))
        assertEquals(listOf(SpeechEvent.Ready, SpeechEvent.Final("new")), s.events)
    }

    @Test fun cumulativePartialsAndOnlyAuthoritativeFinalsInCommitOrder() = Session().use { s ->
        s.ready()
        repeat(5) { s.sound.capture(speech) }
        s.receive(delta("a", "Open"))
        s.receive(delta("a", " het"))
        repeat(30) { s.sound.capture(silence) }
        s.receive(ack("a"))
        s.sound.phrase()
        s.receive(final("b", "Next"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "replayed"))
        s.receive(delta("b", "too late"))
        assertEquals(listOf(SpeechEvent.Ready, SpeechEvent.Partial("Open"), SpeechEvent.Partial("Open het")), s.events)
        s.receive(final("a", "Open de map."))
        s.receive(ack("a"))
        s.receive(final("a", "replayed"))
        s.receive(delta("a", "stale"))
        s.receive(final("x", "unknown"))
        assertEquals(listOf(SpeechEvent.Final("Open de map."), SpeechEvent.Final("Next")), s.events.drop(3))
        s.sound.phrase()
        s.receive(ack("c", "\"b\""))
        s.receive(final("c", "Next"))
        assertEquals(2, s.events.count { it == SpeechEvent.Final("Next") })
    }

    @Test fun optionalDeltaFieldsAndRepeatTokensDoNotDuplicateEvents() = Session().use { s ->
        s.ready()
        s.sound.phrase()
        val metadata = """{"type":"conversation.item.input_audio_transcription.delta","item_id":"a"}"""
        s.receive(metadata)
        val token = metadata.dropLast(1) + ""","event_id":"one","delta":"ha"}"""
        s.receive(token)
        s.receive(token)
        s.receive(token.replace("one", "two"))
        s.receive(ack("a"))
        s.receive(final("a", " "))
        s.sound.phrase()
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "Hello"))
        assertEquals(
            listOf(SpeechEvent.Ready, SpeechEvent.Partial("ha"), SpeechEvent.Partial("haha"), SpeechEvent.Final("Hello")),
            s.events,
        )
    }

    @Test fun takeoverInsideCallbackInvalidatesTheRestOfTheBatch() = Session().use { s ->
        s.ready()
        s.sound.phrase()
        s.sound.phrase()
        s.receive(ack("a"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "later"))
        s.onReceive = { if (it is SpeechEvent.Final) s.client.discardPending() }
        s.receive(final("a", "first"))
        assertEquals(listOf(SpeechEvent.Ready, SpeechEvent.Final("first")), s.events)
        assertFalse(s.cancelled)
    }

    @Test fun stopDropsOutstandingAndQueuedCallbacksAndCannotRestart() = Session().use { s ->
        s.ready()
        s.sound.phrase()
        s.sound.phrase()
        s.receive(ack("a"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "later"))
        s.onReceive = { if (it is SpeechEvent.Final) s.close() }
        s.receive(final("a", "first"))
        val sent = s.sent.size
        s.sound.phrase()
        s.receive(final("a", "after stop"))
        s.listener.onFailure(s, Exception("fixture"), null)
        s.client.start()
        assertTrue(s.cancelled && s.sound.closed)
        assertEquals(1, s.connections)
        assertEquals(sent, s.sent.size)
        assertEquals(listOf(SpeechEvent.Ready, SpeechEvent.Final("first")), s.events)
    }

    @Test fun errorsCloseOnceWithoutExposingDiagnostics() {
        val failures = listOf<Session.() -> Unit>(
            { receive("""{"type":"error","error":{"message":"fixture"}}""") },
            { receive("""{"type":"conversation.item.input_audio_transcription.failed","item_id":"a"}""") },
            { listener.onClosing(this, 1000, "fixture") },
            { listener.onFailure(this, Exception("fixture"), null) },
            { receive("not JSON") },
            { sound.failure() },
            { sound.capture(ByteArray(0)) },
            { queued = 65_536; sound.phrase() },
            { time = 3_001; client.checkTimeout() },
            { sound.phrase(); time = 30_001; sound.capture(silence); client.checkTimeout() },
            { sound.phrase(); receive(ack("a")); time = 30_001; sound.capture(silence); receive(final("a", "expired")) },
            { sound.phrase(); receive(ack("a", "\"unrelated\"")) },
            { repeat(9) { sound.phrase() } },
        )
        for (fail in failures) Session().use { s ->
            s.ready()
            fail(s)
            assertTrue(s.cancelled && s.sound.closed)
            s.listener.onClosed(s, 1000, "fixture")
            s.receive(final("a", "after failure"))
            assertEquals(2, s.events.size)
            assertFalse((s.events.last() as SpeechEvent.Error).message.contains("fixture"))
        }
    }

    @Test fun startupCannotReviveAStoppedSessionOrAnnounceAMissingMicrophone() {
        Session().use { s ->
            s.close()
            s.ready()
            s.client.start()
            assertFalse(s.sound.opened)
            assertTrue(s.events.isEmpty() && s.cancelled)
            assertEquals(1, s.connections)
        }
        Session().use { s ->
            s.sound.unavailable = true
            s.ready()
            assertTrue(s.events.single() is SpeechEvent.Error)
            assertTrue(s.cancelled && s.sound.closed)
        }
    }

    @Test fun noCaptureOnWrongSettingsOrSetupTimeout() {
        for (response in listOf(READY.replace("24000", "16000"), READY.replace("gpt-live-transcribe", "other"), null)) {
            Session().use { s ->
                if (response != null) s.receive(response) else {
                    s.time = 15_001
                    s.client.checkTimeout()
                }
                s.ready()
                assertFalse(s.sound.opened)
                assertTrue(s.cancelled && s.events.single() is SpeechEvent.Error)
            }
        }
    }

    @Test fun javaSoundReadsMonoSignedLittleEndianAndFailsOnShortRead() {
        var format: AudioFormat? = null
        var closed = false
        var reads = 0
        val line = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TargetDataLine::class.java)) { _, method, args ->
            when (method.name) {
                "open" -> { format = args[0] as AudioFormat; null }
                "start" -> null
                "read" -> if (reads++ == 0) {
                    speech.copyInto(args[0] as ByteArray)
                    speech.size
                } else 0
                "close" -> { closed = true; null }
                else -> error(method.name)
            }
        } as TargetDataLine
        val frames = LinkedBlockingQueue<ByteArray>()
        RealtimeJavaSound(line).use { audio ->
            audio.start({ frames.add(it.copyOf()) }, { frames.add(ByteArray(0)) })
            assertArrayEquals(speech, frames.poll(2, TimeUnit.SECONDS))
            assertEquals(0, frames.poll(2, TimeUnit.SECONDS)?.size)
            val actual = checkNotNull(format)
            assertTrue(actual.encoding == AudioFormat.Encoding.PCM_SIGNED && !actual.isBigEndian)
            assertTrue(actual.channels == 1 && actual.sampleRate == 24_000f && actual.sampleSizeInBits == 16)
        }
        assertTrue(closed)
    }

    @Test fun loopbackStreamsPcmAndReceivesRealWebSocketEvents() {
        val events = LinkedBlockingQueue<SpeechEvent>()
        val transport = OkHttpClient.Builder().proxy(NetworkProxy.NO_PROXY).build()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (Json.parseToJsonElement(text).jsonObject.requiredText("type")) {
                        "session.update" -> webSocket.send(READY)
                        "input_audio_buffer.commit" -> {
                            webSocket.send(ack("a"))
                            webSocket.send(delta("a", "Goede"))
                            webSocket.send(final("a", "Goedemorgen"))
                        }
                    }
                }
            }))
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val loopback = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                    transport.newWebSocket(Request.Builder().url(server.url("/live")).build(), listener)
            }
            val sound = Sound()
            OpenAiRealtimeSpeech("fixture", { events.add(it) }, loopback, { sound }, { 0L }).use { client ->
                client.start()
                assertEquals(SpeechEvent.Ready, events.poll(5, TimeUnit.SECONDS))
                sound.phrase()
                assertEquals(SpeechEvent.Partial("Goede"), events.poll(5, TimeUnit.SECONDS))
                assertEquals(SpeechEvent.Final("Goedemorgen"), events.poll(5, TimeUnit.SECONDS))
            }
        }
        transport.dispatcher.executorService.shutdown()
    }
}
