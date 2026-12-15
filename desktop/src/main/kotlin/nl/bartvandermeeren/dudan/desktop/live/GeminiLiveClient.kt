package nl.bartvandermeeren.dudan.desktop.live

import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** In-memory only. One explicit start per client, with no replay of media or user input. */
class GeminiLiveClient internal constructor(
    private val apiKey: String,
    private val onEvent: (GeminiEvent) -> Unit,
    private val factory: WebSocket.Factory,
    private val sound: () -> GeminiAudio,
    private val now: () -> Long,
) : AutoCloseable {
    constructor(apiKey: String, onEvent: (GeminiEvent) -> Unit) : this(
        apiKey, onEvent, sockets, { GeminiJavaSound() }, { System.nanoTime() / 1_000_000 },
    )

    private companion object {
        const val ENDPOINT = "https://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val IDLE_MS = 300_000L
        const val QUEUE_WATERMARK = 32_768L
        const val MAX_MESSAGE = 2 * 1024 * 1024
        const val FAILURE = "Gemini Live stopped. Check the connection, key and audio devices."
        val sockets by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }
    }

    private val lock = Any()
    private val watchdog = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "Gemini Live watchdog").apply { isDaemon = true }
    }
    private var socket: WebSocket? = null
    private var audio: GeminiAudio? = null
    private var closed = false
    private var connectingSince = 0L
    private var lastUser = 0L
    private var congestedSince: Long? = null
    private var lastFrame: Long? = null
    private var lastDigest: ByteArray? = null
    private val resumption = GeminiResumption()
    private val calls = mutableSetOf<String>()
    private var reconnects = 0
    internal var beforeReconnect: () -> Unit = {}


    fun start() = guarded {
        if (socket != null) return@guarded
        require(apiKey.isNotBlank())
        lastUser = now()
        connect(null)
        watchdog.scheduleWithFixedDelay(::checkTimeout, 1, 1, TimeUnit.SECONDS)
    }

    private fun connect(handle: String?) {
        connectingSince = now()
        val url = ENDPOINT.toHttpUrl().newBuilder().addQueryParameter("key", apiKey).build()
        socket = factory.newWebSocket(Request.Builder().url(url).build(), Listener(handle))
    }

    internal fun checkTimeout() = guarded {
        if (socket == null) return@guarded
        val time = now()
        if (time - lastUser >= IDLE_MS) throw Idle()
        check(audio != null || time - connectingSince < 15_000)
    }

    fun sendFrame(jpeg: ByteArray): Boolean = enqueueFrame(jpeg, recalled = false)

    /** True only when this user-selected image was queued on the current socket. */
    fun sendRecalledFrame(jpeg: ByteArray): Boolean = enqueueFrame(jpeg, recalled = true)

    private fun enqueueFrame(jpeg: ByteArray, recalled: Boolean): Boolean {
        var queued = false
        guarded {
            val ws = socket ?: return@guarded
            if (audio == null || ws.queueSize() > QUEUE_WATERMARK) return@guarded
            val time = now()
            if (!recalled && lastFrame?.let { time - it < 1000 } == true) return@guarded
            require(jpeg.size in 4..1_048_576 && jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte())
            val digest = MessageDigest.getInstance("SHA-256").digest(jpeg)
            if (!recalled && digest.contentEquals(lastDigest)) return@guarded
            send(ws, GeminiProtocol.media(jpeg, video = true))
            lastFrame = time
            lastDigest = digest
            queued = true
        }
        return queued
    }

    fun sendContext(text: String) = guarded {
        if (audio == null || text.isBlank()) return@guarded
        require(text.length <= 8192)
        send(checkNotNull(socket), GeminiProtocol.context(text))
    }

    fun sendText(text: String) = guarded {
        if (text.isBlank()) return@guarded
        check(audio != null && text.length <= 16_384)
        send(checkNotNull(socket), GeminiProtocol.text(text))
        lastUser = now()
    }

    private fun send(ws: WebSocket, message: JsonObject) {
        val payload = message.toString()
        val queued = ws.queueSize()
        // A single JPEG can exceed the watermark. Avoid accumulating seconds of stale speech behind it.
        if (queued > QUEUE_WATERMARK) {
            val time = now()
            val since = congestedSince ?: time
            check(time - since < 1500)
            congestedSince = since
        } else congestedSince = null
        check(queued + payload.toByteArray().size <= MAX_MESSAGE && ws.send(payload))
    }

    private inner class Listener(private val handle: String?) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = guarded(webSocket) {
            send(webSocket, GeminiProtocol.setup(handle))
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size > MAX_MESSAGE) fail(webSocket) else onMessage(webSocket, bytes.utf8())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val events = mutableListOf<GeminiEvent>()
            var rotate = false
            guarded(webSocket) {
                require(text.length <= MAX_MESSAGE)
                val message = Json.parseToJsonElement(text).jsonObject
                require("error" !in message)
                if ("setupComplete" in message) {
                    check(audio == null)
                    val device = sound()
                    audio = device
                    val gate = GeminiSilenceGate(
                        emit = {
                            lastUser = now()
                            send(webSocket, GeminiProtocol.media(it, video = false))
                        },
                        endStream = { send(webSocket, GeminiProtocol.audioStreamEnd()) },
                    )
                    device.start(
                        capture = { pcm -> guarded(webSocket) { gate.capture(pcm) } },
                        failed = { fail(webSocket) },
                    )
                    events.add(GeminiEvent.Ready(handle != null))
                } else {
                    check(audio != null)
                    rotate = "goAway" in message
                    receive(webSocket, message, events)
                }
            }
            // Controller callbacks can close the session or send state back synchronously.
            for (event in events) {
                if (synchronized(lock) { closed || socket !== webSocket }) return
                try {
                    onEvent(event)
                } catch (_: Exception) {
                    fail(webSocket)
                    return
                }
            }
            if (rotate) guarded(webSocket) {
                check(now() - lastUser < IDLE_MS)
                val nextHandle = resumption.take(now())
                reconnects++
                disconnect()
                beforeReconnect()
                connect(nextHandle)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail(webSocket)
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail(webSocket)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(webSocket)
    }

    private fun receive(ws: WebSocket, message: JsonObject, events: MutableList<GeminiEvent>) {
        require(message.isNotEmpty())
        if ("goAway" in message) require(message["goAway"] is JsonObject)
        message["usageMetadata"]?.let { GeminiProtocol.usage(it.jsonObject)?.let(events::add) }
        message["sessionResumptionUpdate"]?.let { resumption.update(it.jsonObject, now()) }
        if (message["voiceActivity"]?.jsonObject?.string("type") == "ACTIVITY_START") lastUser = now()
        message["serverContent"]?.jsonObject?.let { content ->
            val interrupted = content["interrupted"]?.jsonPrimitive?.boolean == true
            val device = checkNotNull(audio)
            if (interrupted) device.interruptPlayback()
            content["inputTranscription"]?.jsonObject?.let {
                if ("text" in it) {
                    val text = it.string("text")
                    if (text.isNotBlank()) lastUser = now()
                    events.add(GeminiEvent.User(text))
                }
            }
            if (!interrupted) {
                content["outputTranscription"]?.jsonObject?.let {
                    if ("text" in it) {
                        lastUser = now()
                        events.add(GeminiEvent.Reply(it.string("text")))
                    }
                }
                content["modelTurn"]?.jsonObject?.get("parts")?.jsonArray?.forEach { part ->
                    part.jsonObject["inlineData"]?.let {
                        lastUser = now()
                        device.play(GeminiProtocol.playback(it.jsonObject))
                    }
                }
            }
        }
        // A provider cancellation refers only to tool IDs. It never means "cancel desktop work".
        message["toolCallCancellation"]?.jsonObject?.get("ids")?.jsonArray?.forEach {
            val id = it.jsonPrimitive
            require(id.isString && id.content.length in 1..256)
            calls.add(id.content)
            check(calls.size <= 1024)
        }
        message["toolCall"]?.let {
            val call = GeminiProtocol.call(it.jsonObject)
            check(calls.add(call.id) && calls.size <= 1024)
            send(ws, call.receipt())
            events.add(call.event)
        }
    }

    private class Idle : Exception()

    private fun guarded(expected: WebSocket? = null, block: () -> Unit) {
        val error = synchronized(lock) {
            if (closed || (expected != null && expected !== socket)) return
            try {
                block()
                return
            } catch (e: Exception) {
                close()
                GeminiEvent.Error(if (e is Idle) "Gemini Live stopped after 5 minutes of inactivity." else FAILURE, idle = e is Idle)
            }
        }
        // Never expose provider close reasons, URLs, transcripts or credentials as diagnostics.
        runCatching { onEvent(error) }
    }

    private fun fail(ws: WebSocket) = guarded(ws) { error(FAILURE) }

    private fun disconnect() {
        val old = socket
        socket = null
        old?.cancel() // discard queued media immediately, including on permission loss
        audio?.close()
        audio = null
        lastDigest = null
        lastFrame = null
        congestedSince = null
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            watchdog.shutdownNow()
            resumption.take(now())
            calls.clear()
            disconnect()
        }
    }
}

/** Google allows two hours after termination. Counting from issue is conservative. */
internal class GeminiResumption {
    private var handle: String? = null
    private var issued = 0L

    fun update(update: JsonObject, now: Long) {
        handle = if (update["resumable"] == JsonPrimitive(true)) {
            update.string("newHandle").also { require(it.isNotBlank() && it.length <= 8192) }
        } else null
        issued = now
    }

    fun take(now: Long): String? {
        val result = handle
        handle = null
        return result?.takeIf { now - issued in 0 until 7_200_000L }
    }
}
