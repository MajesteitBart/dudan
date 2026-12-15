package nl.bartvandermeeren.dudan.desktop.live

import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

class GeminiLiveClientTest {
    private val speech = ByteArray(640) { if (it % 2 == 0) 0 else -8 }

    private class Sound : GeminiAudio {
        lateinit var capture: (ByteArray) -> Unit
        lateinit var onFailure: () -> Unit
        var closed = false
        var interrupts = 0
        val played = mutableListOf<ByteArray>()
        override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
            this.capture = capture
            onFailure = failed
        }
        override fun play(pcm: ByteArray) { played.add(pcm) }
        override fun interruptPlayback() { interrupts++ }
        override fun close() { closed = true }
    }

    private class Wire(val req: Request, val listener: WebSocketListener) : WebSocket {
        var cancelled = false
        var queued = 0L
        val sent = mutableListOf<JsonObject>()
        override fun request() = req
        override fun queueSize() = queued
        override fun send(text: String): Boolean {
            sent.add(Json.parseToJsonElement(text).jsonObject)
            return true
        }
        override fun send(bytes: ByteString) = error("Expected JSON")
        override fun close(code: Int, reason: String?) = error("Expected immediate cancellation")
        override fun cancel() { cancelled = true }
        fun open() {
            listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
        }
        fun receive(text: String) = listener.onMessage(this, text)
        fun ready() = receive("""{"setupComplete":{}}""")
    }

    private class Session : AutoCloseable {
        var time = 0L
        val events = mutableListOf<GeminiEvent>()
        val devices = mutableListOf<Sound>()
        val wires = mutableListOf<Wire>()
        val wire get() = wires.last()
        val sound get() = devices.last()
        val client = GeminiLiveClient("synthetic-key", { events.add(it) }, object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                Wire(request, listener).also { wires.add(it) }
        }, { Sound().also { devices.add(it) } }, { time })
        init { client.start(); wire.open() }
        override fun close() = client.close()
    }

    @Test fun setupGatesMediaAndFramesDropStaleOrUnchangedImages() = Session().use { s ->
        val jpeg = byteArrayOf(-1, -40, -1, -39)
        val changed = jpeg + 1.toByte()
        s.client.sendFrame(jpeg)
        s.client.sendContext("unready")
        assertTrue(s.devices.isEmpty())
        val setup = s.wire.sent.single().getValue("setup").jsonObject
        assertEquals("models/gemini-4-live", setup.string("model"))
        val compression = setup.getValue("contextWindowCompression").jsonObject
        assertEquals("24000", compression.string("triggerTokens"))
        assertEquals("8000", compression.getValue("slidingWindow").jsonObject.string("targetTokens"))
        assertTrue(setup.getValue("sessionResumption").jsonObject.isEmpty())
        s.wire.ready()
        s.client.sendContext("revision 1")
        s.client.sendText("hi")
        s.sound.capture(speech)
        s.client.sendFrame(jpeg)
        s.client.sendFrame(changed)
        s.time = 1000
        s.client.sendFrame(jpeg)
        s.client.sendFrame(changed)
        val sent = s.wire.sent
        assertEquals(6, sent.size)
        val update = sent[1].getValue("clientContent").jsonObject
        assertEquals(JsonPrimitive(false), update["turnComplete"])
        assertEquals("user", update.getValue("turns").jsonArray.single().jsonObject.string("role"))
        assertEquals("hi", sent[2]["realtimeInput"]!!.jsonObject.string("text"))
        assertTrue(sent[3].toString().contains("audio/pcm;rate=16000"))
        assertTrue(sent[4].toString().contains("image/jpeg"))
        assertNotEquals(sent[4], sent[5])
    }

    @Test fun recallBypassesTimeAndDigestButReportsWhenItCannotQueue() = Session().use { s ->
        val jpeg = byteArrayOf(-1, -40, -1, -39)
        assertFalse(s.client.sendRecalledFrame(jpeg))
        s.wire.ready()
        s.client.sendFrame(jpeg)
        assertTrue(s.client.sendRecalledFrame(jpeg))
        assertEquals(s.wire.sent[1], s.wire.sent[2])
        s.client.sendFrame(jpeg + 1.toByte())
        s.wire.queued = 100_000
        assertFalse(s.client.sendRecalledFrame(jpeg))
        s.client.close()
        assertFalse(s.client.sendRecalledFrame(jpeg))
        assertEquals(3, s.wire.sent.size)
    }

    @Test fun quietInputIsBoundedAndShortPausesStayInOneStream() = Session().use { s ->
        s.wire.ready()
        val config = s.wire.sent.single().getValue("setup").jsonObject.getValue("realtimeInputConfig").jsonObject
        assertEquals(JsonPrimitive(false), config.getValue("automaticActivityDetection").jsonObject["disabled"])
        val quiet = ByteArray(640)
        repeat(100) {
            quiet[0] = it.toByte()
            s.sound.capture(quiet)
        }
        assertEquals(1, s.wire.sent.size)
        s.sound.capture(speech)
        val expected = (90..99).map { value ->
            GeminiProtocol.media(ByteArray(640).also { it[0] = value.toByte() }, video = false)
        }
        assertEquals(expected, s.wire.sent.drop(1).dropLast(1))
        assertEquals(GeminiProtocol.media(speech, video = false), s.wire.sent.last())
        repeat(19) { s.sound.capture(quiet) }
        s.sound.capture(speech)
        repeat(150) { s.sound.capture(quiet) }
        assertEquals(1 + 10 + 1 + 19 + 1 + 20 + 1, s.wire.sent.size)
        assertEquals("""{"realtimeInput":{"audioStreamEnd":true}}""", s.wire.sent.last().toString())
        s.sound.capture(speech)
        assertEquals(GeminiProtocol.media(speech, video = false), s.wire.sent.last())
    }

    @Test fun speechAndInterruptionAffectConversationOnly() = Session().use { s ->
        s.wire.ready()
        s.wire.receive("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQI="}}]},"outputTranscription":{"text":"Hello"}}}""")
        assertArrayEquals(byteArrayOf(1, 2), s.sound.played.single())
        s.wire.receive("""{"voiceActivity":{"type":"ACTIVITY_START"}}""")
        s.wire.receive("""{"serverContent":{"inputTranscription":{"text":"nee, prima zo"}}}""")
        assertEquals(0, s.sound.interrupts)
        s.wire.receive("""{"serverContent":{"interrupted":true}}""")
        s.wire.receive("""{"toolCallCancellation":{"ids":["prior"]}}""")
        assertEquals(1, s.sound.interrupts)
        assertEquals(listOf(GeminiEvent.Ready(), GeminiEvent.Reply("Hello"), GeminiEvent.User("nee, prima zo")), s.events)
    }

    @Test fun steerAndRecallAreValidatedAndAcknowledgedByIdOnlyOnce() = Session().use { s ->
        s.wire.ready()
        val args = """{"kind":"correct","instruction":"other tab","revision":4}"""
        val steer = """{"toolCall":{"functionCalls":[{"id":"a","name":"steer","args":$args}]}}"""
        s.wire.receive(steer)
        assertEquals(GeminiEvent.Directive(args), s.events.last())
        s.wire.receive("""{"toolCall":{"functionCalls":[{"id":"b","name":"recall","args":{"secondsAgo":21}}]}}""")
        assertEquals(GeminiEvent.Recall(21), s.events.last())
        val receipt = s.wire.sent.last()["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray.single().jsonObject
        assertEquals("b", receipt.string("id"))
        assertEquals("""{"status":"local_preview_requested"}""", receipt["response"].toString())
        s.wire.receive(steer)
        assertTrue(s.events.last() is GeminiEvent.Error)
        assertEquals(1, s.events.filterIsInstance<GeminiEvent.Directive>().size)
        assertTrue(s.sound.closed && s.wire.cancelled)
    }

    @Test fun invalidToolsAndAudioFailClosedWithoutEchoingProviderDetails() {
        for (bad in listOf(
            """{"toolCall":{"functionCalls":[{"name":"steer","id":"a","args":{"kind":"cancel","instruction":"x","revision":"1"}}]}}""",
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=16000","data":"AQI="}}]}}}""",
            """{"error":{"message":"synthetic-key"}}""",
        )) Session().use { s ->
            s.wire.ready()
            s.wire.receive(bad)
            assertTrue(s.sound.closed && s.wire.cancelled)
            assertTrue(s.events.last() is GeminiEvent.Error)
            assertFalse(s.events.toString().contains("synthetic-key"))
            assertEquals(2, s.events.size)
        }
    }

    @Test fun chargesRepeatedContextAndThinkingAcrossReports() = Session().use { s ->
        s.wire.ready()
        repeat(2) {
            s.wire.receive("""{"usageMetadata":{"promptTokenCount":1000,"cachedContentTokenCount":300,"toolUsePromptTokenCount":5,"responseTokenCount":7,"thoughtsTokenCount":8,"totalTokenCount":1020}}""")
        }
        assertEquals(listOf(GeminiEvent.Usage(1005, 15), GeminiEvent.Usage(1005, 15)), s.events.drop(1))
    }

    @Test fun plannedReconnectUsesOnlyTheLatestValidHandleAndRejectsLateCallbacks() = Session().use { s ->
        val old = s.wire
        old.ready()
        val firstDevice = s.sound
        firstDevice.capture(ByteArray(640))
        old.receive("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"valid"}}""")
        old.receive("""{"goAway":{"timeLeft":"5s"},"usageMetadata":{"promptTokenCount":222}}""")
        assertEquals(GeminiEvent.Usage(222, 0), s.events.last())
        assertTrue(old.cancelled && firstDevice.closed)
        s.wire.open()
        assertTrue(s.wire.sent.single().toString().contains(""""handle":"valid""""))
        s.wire.ready()
        old.receive("""{"serverContent":{"inputTranscription":{"text":"late"}}}""")
        firstDevice.capture(speech)
        firstDevice.onFailure()
        assertEquals(GeminiEvent.Ready(true), s.events.last())
        assertEquals(1, s.wire.sent.size)
        s.sound.capture(speech)
        assertEquals(2, s.wire.sent.size)
        s.wire.receive("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"stale"}}""")
        s.wire.receive("""{"sessionResumptionUpdate":{"resumable":false}}""")
        val beforeFresh = s.wire
        beforeFresh.receive("""{"goAway":{}}""")
        assertTrue(beforeFresh.cancelled)
        assertNotSame(beforeFresh, s.wire)
        s.wire.open()
        assertFalse(s.wire.sent.single().toString().contains(""""handle":"stale""""))
        s.wire.ready()
        assertEquals(GeminiEvent.Ready(false), s.events.last())
    }

    @Test fun expiredHandleCannotResume() {
        val state = GeminiResumption()
        state.update(Json.parseToJsonElement("""{"resumable":true,"newHandle":"expired"}""").jsonObject, 0)
        assertNull(state.take(7_200_000))
    }

    @Test fun silentPcmAndBackgroundContextDoNotExtendIdleDeadline() = Session().use { s ->
        s.wire.ready()
        s.time = 299_999
        s.sound.capture(ByteArray(640))
        s.client.sendContext("working")
        s.client.checkTimeout()
        assertFalse(s.sound.closed)
        s.time++
        s.client.checkTimeout()
        assertTrue(s.sound.closed && s.wire.cancelled)
        assertTrue((s.events.last() as GeminiEvent.Error).idle)
    }

    @Test fun setupTimeoutAndSocketBackpressureCloseOnce() {
        Session().use { s ->
            s.time = 15_000
            s.client.checkTimeout()
            s.wire.ready()
            assertTrue(s.devices.isEmpty() && s.wire.cancelled)
        }
        Session().use { s ->
            s.wire.ready()
            s.wire.queued = 2L * 1024 * 1024
            s.sound.capture(speech)
            assertTrue(s.sound.closed)
            s.sound.onFailure()
            s.client.close()
            assertTrue(s.sound.closed && s.wire.cancelled)
            assertEquals(1, s.events.filterIsInstance<GeminiEvent.Error>().size)
        }
        Session().use { s ->
            s.wire.ready()
            s.wire.queued = 100_000
            s.sound.capture(speech)
            assertFalse(s.sound.closed)
            s.time = 1500
            s.sound.capture(speech)
            assertTrue(s.sound.closed && s.wire.cancelled)
        }
    }

    @Test fun unknownDisconnectNeverReplaysAndManualCloseIgnoresAllLateInput() {
        Session().use { s ->
            s.wire.ready()
            s.wire.receive("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"valid"}}""")
            s.wire.listener.onFailure(s.wire, IllegalStateException("synthetic-key"), null)
            s.client.start()
            assertEquals(1, s.wires.size)
            assertTrue(s.sound.closed && s.wire.cancelled)
            assertTrue(s.events.last() is GeminiEvent.Error)
            assertFalse(s.events.toString().contains("synthetic-key"))
        }
        Session().use { s ->
            s.wire.ready()
            s.client.close()
            s.sound.capture(ByteArray(640))
            s.wire.receive("""{"toolCall":{"functionCalls":[{"id":"a","name":"recall","args":{"secondsAgo":21}}]}}""")
            s.client.sendText("ignored")
            assertEquals(1, s.wire.sent.size)
            assertEquals(listOf(GeminiEvent.Ready()), s.events)
        }
    }

    private inline fun <reified T> line(crossinline invoke: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            invoke(method.name, args ?: emptyArray())
        } as T

    @Test fun simulatedJavaSoundDuplexDropsInterruptedChunksAndReleasesBothLines() {
        val input = LinkedBlockingQueue<ByteArray>()
        val captured = LinkedBlockingQueue<ByteArray>()
        val output = LinkedBlockingQueue<ByteArray>()
        val space = AtomicInteger()
        val flushes = AtomicInteger()
        val closes = AtomicInteger()
        val failures = AtomicInteger()
        val formats = mutableListOf<AudioFormat>()
        val microphone = line<TargetDataLine> { method, args ->
            when (method) {
                "open" -> formats.add(args[0] as AudioFormat)
                "read" -> input.take().copyInto(args[0] as ByteArray).size
                "close" -> closes.incrementAndGet()
                else -> null
            }
        }
        val speakers = line<SourceDataLine> { method, args ->
            when (method) {
                "open" -> formats.add(args[0] as AudioFormat)
                "available" -> space.get()
                "write" -> (args[0] as ByteArray).also { output.add(it) }.size
                "flush" -> flushes.incrementAndGet()
                "close" -> closes.incrementAndGet()
                else -> null
            }
        }
        GeminiJavaSound(microphone, speakers).use { audio ->
            audio.start({ captured.add(it.copyOf()) }, { failures.incrementAndGet() })
            assertEquals(listOf(24_000f, 16_000f), formats.map { it.sampleRate })
            assertTrue(formats.all {
                it.sampleSizeInBits == 16 && !it.isBigEndian && it.channels == 1 &&
                    it.encoding == AudioFormat.Encoding.PCM_SIGNED
            })
            audio.play(ByteArray(1920) { 1 })
            input.add(ByteArray(640) { 2 })
            assertArrayEquals(ByteArray(640) { 2 }, captured.poll(2, TimeUnit.SECONDS))
            audio.interruptPlayback()
            assertEquals(1, flushes.get())
            space.set(960)
            audio.play(ByteArray(960) { 3 })
            assertArrayEquals(ByteArray(960) { 3 }, output.poll(2, TimeUnit.SECONDS))
            space.set(0)
            assertThrows(IllegalStateException::class.java) { audio.play(ByteArray(960 * 302)) }
        }
        assertEquals(2, closes.get())
        assertEquals(0, failures.get())
    }

    @Test fun loopbackWebSocketHandlesBinaryServerJsonAndTextClientFrames() {
        val events = LinkedBlockingQueue<GeminiEvent>()
        val frames = LinkedBlockingQueue<String>()
        val transport = OkHttpClient()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    frames.add(text)
                    if ("setup" in text) webSocket.send("""{"setupComplete":{}}""".encodeUtf8())
                    else if ("hello" in text) webSocket.send("""{"serverContent":{"outputTranscription":{"text":"Hallo"}}}""")
                }
            }))
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val loopback = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    assertEquals("generativelanguage.googleapis.com", request.url.host)
                    assertEquals("test", request.url.queryParameter("key"))
                    return transport.newWebSocket(Request.Builder().url(server.url("/live")).build(), listener)
                }
            }
            val sound = Sound()
            GeminiLiveClient("test", { events.add(it) }, loopback, { sound }, { 0L }).use { client ->
                client.start()
                assertEquals(GeminiEvent.Ready(), events.poll(5, TimeUnit.SECONDS))
                client.sendText("hello")
                assertEquals(GeminiEvent.Reply("Hallo"), events.poll(5, TimeUnit.SECONDS))
                assertEquals(2, frames.size)
                frames.clear()
                sound.capture(speech)
                repeat(100) { sound.capture(ByteArray(640)) }
                client.sendContext("revision 2")
                val jpeg = byteArrayOf(-1, -40, -1, -39)
                client.sendFrame(jpeg)
                assertTrue(client.sendRecalledFrame(jpeg))
                fun next() = frames.poll(5, TimeUnit.SECONDS)
                assertEquals(GeminiProtocol.media(speech, false).toString(), next())
                repeat(20) { assertEquals(GeminiProtocol.media(ByteArray(640), false).toString(), next()) }
                assertEquals("""{"realtimeInput":{"audioStreamEnd":true}}""", next())
                assertEquals(GeminiProtocol.context("revision 2").toString(), next())
                repeat(2) { assertEquals(GeminiProtocol.media(jpeg, true).toString(), next()) }
            }
        }
        transport.dispatcher.executorService.shutdown()
    }
}
