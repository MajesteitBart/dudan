package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

interface RealtimeSpeech : AutoCloseable {
    fun start()
    fun discardPending() {}
}

sealed interface SpeechEvent {
    data object Ready : SpeechEvent
    data class Partial(val text: String) : SpeechEvent
    data class Final(val text: String) : SpeechEvent
    data class Error(val message: String) : SpeechEvent
}

/** Single-use transcription socket. Closing discards even unsent audio and unfinished turns. */
class OpenAiRealtimeSpeech internal constructor(
    private val apiKey: String,
    private val onEvent: (SpeechEvent) -> Unit,
    private val factory: WebSocket.Factory,
    private val sound: () -> RealtimeMicrophone,
    private val now: () -> Long,
) : RealtimeSpeech {
    constructor(apiKey: String, onEvent: (SpeechEvent) -> Unit) : this(
        apiKey, onEvent, sockets, { RealtimeJavaSound() }, { System.nanoTime() / 1_000_000 },
    )

    private companion object {
        const val ENDPOINT = "wss://api.openai.com/v1/realtime?intent=transcription"
        const val MODEL = "gpt-live-transcribe"
        const val FAILURE = "Transcription stopped. Check your OpenAI key, connection and microphone."
        const val UPDATE = """{"type":"session.update","session":{"type":"transcription","audio":{"input":{
            "format":{"type":"audio/pcm","rate":$REALTIME_RATE},
            "transcription":{"model":"$MODEL","languages":["en","nl"]},"turn_detection":null
        }}}}"""
        val sockets by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .pingInterval(10, TimeUnit.SECONDS)
                .build()
        }
    }

    private val lock = Any()
    private val watchdog = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "Realtime speech watchdog").apply { isDaemon = true }
    }
    private var socket: WebSocket? = null
    private var microphone: RealtimeMicrophone? = null
    private var closed = false
    private var lastActivity = 0L
    private val transcripts = RealtimeTranscripts()
    private var generation = 0L
    private val detector = RealtimeVoiceDetector(
        append = { pcm ->
            val audio = Base64.getEncoder().encodeToString(pcm)
            send("""{"type":"input_audio_buffer.append","audio":"$audio"}""")
        },
        commit = {
            transcripts.committedLocally(now())
            send("""{"type":"input_audio_buffer.commit"}""")
        },
        clear = {
            send("""{"type":"input_audio_buffer.clear"}""")
            transcripts.clearUncommitted()
            onEvent(SpeechEvent.Partial(""))
        },
    )

    override fun start() = guarded {
        if (socket != null) return@guarded
        require(apiKey.isNotBlank())
        val request = Request.Builder().url(ENDPOINT).header("Authorization", "Bearer $apiKey").build()
        lastActivity = now()
        socket = factory.newWebSocket(request, Listener())
        watchdog.scheduleWithFixedDelay(::checkTimeout, 1, 1, TimeUnit.SECONDS)
    }

    override fun discardPending() = synchronized(lock) {
        generation++
        transcripts.discardPending(detector.speaking)
    }

    internal fun checkTimeout() = guarded(::checkDeadlines)

    private fun checkDeadlines() {
        val time = now()
        check(time - lastActivity < if (microphone == null) 15_000 else 3_000)
        transcripts.checkTimeout(time)
    }

    private fun send(payload: String) {
        val ws = checkNotNull(socket)
        // All outgoing JSON is ASCII. Abort instead of delivering a backlog of old commands.
        check(ws.queueSize() + payload.length <= 64 * 1024 && ws.send(payload))
    }

    private fun startCapture(session: JsonObject) {
        check(microphone == null && session.requiredText("type") == "transcription")
        val input = session.getValue("audio").jsonObject.getValue("input").jsonObject
        val format = input.getValue("format").jsonObject
        check(format.requiredText("type") == "audio/pcm" && format["rate"] == JsonPrimitive(REALTIME_RATE))
        check(input.getValue("transcription").jsonObject.requiredText("model") == MODEL)
        check((input["turn_detection"] ?: JsonNull) == JsonNull)
        val device = sound()
        microphone = device
        lastActivity = now()
        device.start(
            capture = { frame ->
                guarded {
                    lastActivity = now()
                    detector.capture(frame)
                }
            },
            failed = ::fail,
        )
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = guarded { send(UPDATE) }

        override fun onMessage(webSocket: WebSocket, text: String) {
            guarded {
                val events: List<SpeechEvent>
                require(text.length <= 128 * 1024)
                val message = Json.parseToJsonElement(text).jsonObject
                require("error" !in message)
                when (message.requiredText("type")) {
                    "session.created" -> { check(microphone == null); return@guarded }
                    "session.updated" -> {
                        startCapture(message.getValue("session").jsonObject)
                        events = listOf(SpeechEvent.Ready)
                    }
                    else -> {
                        check(microphone != null)
                        checkDeadlines()
                        events = transcripts.receive(message, detector.speaking)
                    }
                }
                // Serialize delivery with discardPending. The UI callback only posts an
                // event, and a synchronous close or takeover must stop the rest of the batch.
                val batch = generation
                for (event in events) {
                    if (closed || batch != generation) break
                    onEvent(event)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = fail()
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail()
    }

    private fun fail() = guarded { error(FAILURE) }

    private fun guarded(action: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            try {
                action()
                return
            } catch (_: Exception) {
                close()
            }
        }
        // Provider errors, close reasons and exceptions may contain credentials.
        runCatching { onEvent(SpeechEvent.Error(FAILURE)) }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            watchdog.shutdownNow()
            runCatching { socket?.cancel() }
            runCatching { microphone?.close() }
            socket = null
            microphone = null
        }
    }
}
