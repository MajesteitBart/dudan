package nl.bartvandermeeren.dudan.desktop.live

import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

interface RealtimeSpeech : AutoCloseable {
    fun start()
    fun discardPending() {}

    /** Immediately commits any buffered speech without waiting for trailing silence (e.g. PTT key release). */
    fun commitNow() {}

    /** Optionally updates session prompt/keywords mid-session (no-op if unsupported by endpoint). */
    fun updateContext(prompt: String = "", keywords: List<String> = emptyList()) {}

    /** Updates session keywords from live window titles + extra terms, debounced to avoid spamming session.update. */
    fun updateSessionKeywords(windowTitles: List<String>, extraKeywords: List<String> = emptyList()) {}

    /** Attaches or clears a normalized audio-level callback (`0f..1f`) fired on every 20 ms frame. */
    fun setAudioLevelListener(listener: ((Float) -> Unit)?) {}
}

sealed interface SpeechEvent {
    data object Ready : SpeechEvent

    data class Partial(
        val text: String,
        /** Stable server `item_id` matching later [Final.itemId] (`""` only on buffer-clear reset). */
        val itemId: String = "",
        /** Word-boundary-settled prefix of [text]; never splits an in-flight word. */
        val stableText: String = "",
        /** Completed early clause prefix when a clean EN/NL boundary or settling pause is reached. */
        val stableClause: String = "",
        /** Monotonic per-item partial revision (`1, 2, ...`; `0` on reset). */
        val revision: Int = 0,
        /** Monotonic session-wide turn sequence matching earlier [Partial] and later [Final] events. */
        val turnSeq: Long = 0L,
        /** True once brief trailing silence (~120 ms) confirms the phrase paused before commit. */
        val isSettling: Boolean = false,
        /** Local timing measurements for telemetry and synthetic/loopback benchmarking. */
        val timing: SpeechTiming = SpeechTiming.EMPTY,
        /** Non-null only when [stableClause] is safe and ready for provisional early execution. */
        val earlyActionableClause: String? = null,
        /** True when the utterance touches sensitive/irreversible boundaries (send, delete, buy, publish, merge). */
        val isLikelySensitive: Boolean = false,
    ) : SpeechEvent

    data class Final(
        val text: String,
        /** Stable server `item_id` matching earlier [Partial.itemId] for exact dedup. */
        val itemId: String = "",
        /** Monotonic session-wide turn sequence matching earlier [Partial.turnSeq]. */
        val turnSeq: Long = 0L,
        /** Local timing measurements for telemetry and synthetic/loopback benchmarking. */
        val timing: SpeechTiming = SpeechTiming.EMPTY,
    ) : SpeechEvent

    data class Error(val message: String) : SpeechEvent
}

/** Ensures TCP_NODELAY so small WebSocket frames (`commit`, 20 ms `append`) never hit Nagle / Delayed-ACK stalls. */
internal object NoDelaySocketFactory : SocketFactory() {
    private val delegate = getDefault()

    private fun Socket.configure(): Socket = apply { tcpNoDelay = true }

    override fun createSocket(): Socket = delegate.createSocket().configure()
    override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port).configure()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, localHost, localPort).configure()
    override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port).configure()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        delegate.createSocket(address, port, localAddress, localPort).configure()
}

/** Single-use transcription socket. Closing discards even unsent audio and unfinished turns. */
class OpenAiRealtimeSpeech internal constructor(
    private val apiKey: String,
    private val onEvent: (SpeechEvent) -> Unit,
    private val factory: WebSocket.Factory,
    private val sound: () -> RealtimeMicrophone,
    private val now: () -> Long,
    private val config: RealtimeSpeechConfig = RealtimeSpeechConfig(),
) : RealtimeSpeech {
    constructor(apiKey: String, onEvent: (SpeechEvent) -> Unit) : this(
        apiKey, onEvent, RealtimeSpeechConfig(),
    )

    constructor(
        apiKey: String,
        onEvent: (SpeechEvent) -> Unit,
        config: RealtimeSpeechConfig,
    ) : this(
        apiKey = apiKey,
        onEvent = onEvent,
        factory = sockets,
        sound = {
            RealtimeJavaSound(
                preferredDevice = config.microphoneDevice,
                bufferFrames = config.audioBufferFrames,
            )
        },
        now = { System.nanoTime() / 1_000_000 },
        config = config,
    )

    private enum class OptionalSessionParam {
        Delay,
        Prompt,
        Keywords,
        NoiseReduction,
    }

    private companion object {
        const val ENDPOINT = "wss://api.openai.com/v1/realtime?intent=transcription"
        const val MODEL = "gpt-live-transcribe"
        const val FAILURE = "Transcription stopped. Check your OpenAI key, connection and microphone."
        const val KEYWORD_UPDATE_DEBOUNCE_MS = 10_000L
        const val MAX_SETUP_RETRIES = 4
        val TITLE_SEPARATORS = Regex("""\s*(?:—|–|\||·|\s-\s)\s*""")
        val WINDOW_TITLE_NOISE = setOf(
            "new tab", "nieuw tabblad", "untitled", "naamloos", "loading", "laden",
            "google chrome", "microsoft edge", "mozilla firefox", "windows", "program manager",
        )
        val sockets by lazy {
            OkHttpClient.Builder()
                .socketFactory(NoDelaySocketFactory)
                .connectTimeout(5, TimeUnit.SECONDS)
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
    private var setupRetries = 0
    private val enabledOptionalParams = linkedSetOf(
        OptionalSessionParam.Delay,
        OptionalSessionParam.Prompt,
        OptionalSessionParam.Keywords,
        OptionalSessionParam.NoiseReduction,
    )
    private var currentPrompt: String = config.prompt.trim().take(2_000)
    private val baseKeywords: List<String> = sanitizeKeywords(config.keywords)
    private var currentKeywords: List<String> = baseKeywords
    private var pendingKeywords: List<String>? = null
    private var lastKeywordUpdateMs: Long = Long.MIN_VALUE
    @Volatile private var audioLevelListener: ((Float) -> Unit)? = config.onAudioLevel

    private val detector = RealtimeVoiceDetector(
        append = { pcm ->
            val audio = Base64.getEncoder().encodeToString(pcm)
            send("""{"type":"input_audio_buffer.append","audio":"$audio"}""")
        },
        commit = { timing ->
            transcripts.committedLocally(now(), timing)
            send("""{"type":"input_audio_buffer.commit"}""")
        },
        clear = { notifyReset ->
            send("""{"type":"input_audio_buffer.clear"}""")
            val hadPartial = transcripts.hasActivePartial()
            transcripts.clearUncommitted()
            if (notifyReset || hadPartial) {
                onEvent(SpeechEvent.Partial(""))
            }
        },
        onSettling = { timing ->
            val event = transcripts.onSettling(now(), timing)
            if (event != null) {
                val batch = generation
                if (!closed && batch == generation) onEvent(event)
            }
        },
        onLevel = { level ->
            audioLevelListener?.let { cb -> runCatching { cb(level) } }
        },
        endpointHint = transcripts::activeEndpointHint,
        hasPartialText = transcripts::hasActivePartial,
        config = config.endpointing,
        coalescePreRoll = config.coalescePreRoll,
        now = now,
    )

    override fun start() = guarded {
        if (socket != null) return@guarded
        require(apiKey.isNotBlank())
        val request = Request.Builder().url(ENDPOINT).header("Authorization", "Bearer $apiKey").build()
        lastActivity = now()
        socket = factory.newWebSocket(request, Listener())
        watchdog.scheduleWithFixedDelay(::checkTimeout, 1, 1, TimeUnit.SECONDS)
    }

    override fun discardPending() {
        synchronized(lock) {
            if (closed) return
            generation++
            val hadUncommitted = detector.hasUncommittedAudio
            if (hadUncommitted && socket != null && microphone != null) {
                runCatching { send("""{"type":"input_audio_buffer.clear"}""") }
            }
            detector.resetForDiscard()
            transcripts.discardPending(clearedUncommitted = hadUncommitted)
        }
    }

    override fun commitNow() = guarded {
        if (microphone == null) return@guarded
        detector.commitNow()
    }

    override fun setAudioLevelListener(listener: ((Float) -> Unit)?) {
        audioLevelListener = listener
    }

    override fun updateContext(prompt: String, keywords: List<String>) = guarded {
        val canPrompt = OptionalSessionParam.Prompt in enabledOptionalParams
        val canKeywords = OptionalSessionParam.Keywords in enabledOptionalParams
        if (socket == null || microphone == null || (!canPrompt && !canKeywords)) return@guarded
        val cleanPrompt = if (canPrompt) prompt.trim().take(2_000) else currentPrompt
        val cleanKeywords = if (canKeywords) sanitizeKeywords(keywords) else currentKeywords
        if (cleanPrompt == currentPrompt && cleanKeywords == currentKeywords) return@guarded
        currentPrompt = cleanPrompt
        currentKeywords = cleanKeywords
        pendingKeywords = null
        if (!isBusyTranscribing()) {
            send(buildSessionUpdate())
        } else {
            pendingKeywords = cleanKeywords
        }
    }

    override fun updateSessionKeywords(windowTitles: List<String>, extraKeywords: List<String>) = guarded {
        if (socket == null || microphone == null || OptionalSessionParam.Keywords !in enabledOptionalParams) {
            return@guarded
        }
        val merged = mergeSessionKeywords(windowTitles, extraKeywords)
        if (merged == currentKeywords) {
            pendingKeywords = null
            return@guarded
        }
        if (isBusyTranscribing()) {
            // Never send session.update mid-utterance or while commits are in flight — it resets gpt-live-transcribe's buffer!
            pendingKeywords = merged
            return@guarded
        }
        val currentTime = now()
        if (lastKeywordUpdateMs != Long.MIN_VALUE && currentTime - lastKeywordUpdateMs < KEYWORD_UPDATE_DEBOUNCE_MS) {
            pendingKeywords = merged
            return@guarded
        }
        lastKeywordUpdateMs = currentTime
        currentKeywords = merged
        pendingKeywords = null
        send(buildSessionUpdate())
    }

    private fun isBusyTranscribing(): Boolean =
        detector.speaking || detector.hasUncommittedAudio || transcripts.hasActivePartial() || transcripts.hasPendingCommits()

    private fun mergeSessionKeywords(windowTitles: List<String>, extraKeywords: List<String>): List<String> {
        val dynamic = buildList {
            for (extra in extraKeywords) add(extra)
            // Keep core app & command keywords first so open browser tabs never evict Notepad/Excel/Word/Clark!
            addAll(baseKeywords)
            for (title in windowTitles) {
                for (segment in title.split(TITLE_SEPARATORS)) {
                    val cleaned = segment.trim()
                    if (cleaned.length in 2..48 &&
                        cleaned.lowercase() !in WINDOW_TITLE_NOISE &&
                        cleaned.any { it.isLetter() }
                    ) {
                        add(cleaned)
                    }
                }
            }
        }
        return sanitizeKeywords(dynamic)
    }

    private fun sanitizeKeywords(raw: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<String>(32)
        for (item in raw) {
            val cleaned = item.trim().replace(Regex("""\s+"""), " ").take(64)
            if (cleaned.isEmpty()) continue
            if (seen.add(cleaned.lowercase())) {
                result.add(cleaned)
                if (result.size >= 32) break
            }
        }
        return result
    }

    internal fun checkTimeout() = guarded(::checkDeadlines)

    private fun checkDeadlines() {
        val time = now()
        check(time - lastActivity < if (microphone == null) 15_000 else 3_000)
        transcripts.checkTimeout(time)
    }

    private fun send(payload: String) {
        val ws = checkNotNull(socket)
        // Abort instead of delivering a backlog of old commands.
        check(ws.queueSize() + utf8ByteLength(payload) <= 64 * 1024 && ws.send(payload))
    }

    private fun utf8ByteLength(text: String): Long {
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch.code < 0x80 -> bytes += 1
                ch.code < 0x800 -> bytes += 2
                Character.isHighSurrogate(ch) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                    bytes += 4
                    i++
                }
                else -> bytes += 3
            }
            i++
        }
        return bytes
    }

    private fun buildSessionUpdate(): String = buildJsonObject {
        put("type", "session.update")
        put("session", buildJsonObject {
            put("type", "transcription")
            put("audio", buildJsonObject {
                put("input", buildJsonObject {
                    put("format", buildJsonObject {
                        put("type", "audio/pcm")
                        put("rate", REALTIME_RATE)
                    })
                    put("transcription", buildJsonObject {
                        put("model", MODEL)
                        put("languages", buildJsonArray {
                            for (lang in config.languages) add(JsonPrimitive(lang))
                        })
                        if (OptionalSessionParam.Delay in enabledOptionalParams) {
                            put("delay", config.delay.wireValue)
                        }
                        if (OptionalSessionParam.Prompt in enabledOptionalParams && currentPrompt.isNotEmpty()) {
                            put("prompt", currentPrompt)
                        }
                        if (OptionalSessionParam.Keywords in enabledOptionalParams && currentKeywords.isNotEmpty()) {
                            put("keywords", buildJsonArray {
                                for (kw in currentKeywords) add(JsonPrimitive(kw))
                            })
                        }
                    })
                    if (OptionalSessionParam.NoiseReduction in enabledOptionalParams && config.noiseReduction != null) {
                        put("noise_reduction", buildJsonObject {
                            put("type", config.noiseReduction.wireValue)
                        })
                    }
                    put("turn_detection", JsonNull)
                })
            })
        })
    }.toString()

    private fun identifyRejectedOptionalParams(message: JsonObject): Set<OptionalSessionParam> {
        val err = message["error"] as? JsonObject ?: return emptySet()
        val code = err["code"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val param = err["param"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val msg = err["message"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val looksLikeParamError = code in setOf("unknown_parameter", "invalid_value", "unsupported_parameter") ||
            msg.contains("unknown parameter") || msg.contains("unsupported") || msg.contains("invalid") || param.isNotEmpty()
        if (!looksLikeParamError) return emptySet()

        val haystack = "$param $msg"
        val rejected = linkedSetOf<OptionalSessionParam>()
        if (haystack.contains("noise_reduction") || haystack.contains("noise reduction")) {
            rejected.add(OptionalSessionParam.NoiseReduction)
        }
        if (haystack.contains("delay")) {
            rejected.add(OptionalSessionParam.Delay)
        }
        if (haystack.contains("keywords")) {
            rejected.add(OptionalSessionParam.Keywords)
        }
        if (haystack.contains("prompt")) {
            rejected.add(OptionalSessionParam.Prompt)
        }
        return rejected
    }

    private fun isGenericSetupParameterError(message: JsonObject): Boolean {
        val err = message["error"] as? JsonObject ?: return false
        val code = err["code"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val msg = err["message"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        return code in setOf("unknown_parameter", "invalid_value", "unsupported_parameter") ||
            msg.contains("unknown parameter")
    }

    private fun verifySession(session: JsonObject) {
        check(session.requiredText("type") == "transcription")
        val input = session.getValue("audio").jsonObject.getValue("input").jsonObject
        val format = input.getValue("format").jsonObject
        check(format.requiredText("type") == "audio/pcm" && format["rate"] == JsonPrimitive(REALTIME_RATE))
        check(input.getValue("transcription").jsonObject.requiredText("model") == MODEL)
        check((input["turn_detection"] ?: JsonNull) == JsonNull)
    }

    private fun startCapture(session: JsonObject) {
        check(microphone == null)
        verifySession(session)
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
        override fun onOpen(webSocket: WebSocket, response: Response) = guarded {
            send(buildSessionUpdate())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            guarded {
                val events: List<SpeechEvent>
                require(text.length <= 128 * 1024)
                val message = Json.parseToJsonElement(text).jsonObject
                if ("error" in message) {
                    if (microphone == null && setupRetries < MAX_SETUP_RETRIES && enabledOptionalParams.isNotEmpty()) {
                        val specific = identifyRejectedOptionalParams(message).filter { it in enabledOptionalParams }
                        if (specific.isNotEmpty()) {
                            enabledOptionalParams.removeAll(specific.toSet())
                            setupRetries++
                            send(buildSessionUpdate())
                            return@guarded
                        }
                        if (isGenericSetupParameterError(message)) {
                            enabledOptionalParams.clear()
                            setupRetries++
                            send(buildSessionUpdate())
                            return@guarded
                        }
                    }
                    error("Realtime error")
                }
                when (message.requiredText("type")) {
                    "session.created" -> { check(microphone == null); return@guarded }
                    "session.updated" -> {
                        if (microphone == null) {
                            startCapture(message.getValue("session").jsonObject)
                            events = listOf(SpeechEvent.Ready)
                        } else {
                            verifySession(message.getValue("session").jsonObject)
                            events = emptyList()
                        }
                    }
                    else -> {
                        check(microphone != null)
                        checkDeadlines()
                        events = transcripts.receive(
                            event = message,
                            speaking = detector.speaking,
                            now = now(),
                            currentAudioTiming = detector.currentTiming(),
                        )
                    }
                }
                // Serialize delivery with discardPending. The UI callback only posts an
                // event, and a synchronous close or takeover must stop the rest of the batch.
                val batch = generation
                for (event in events) {
                    if (closed || batch != generation) break
                    onEvent(event)
                }
                if (!closed && batch == generation && microphone != null && events.isNotEmpty()) {
                    detector.onTranscriptUpdated()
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
        val hadMic: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            hadMic = microphone != null
            watchdog.shutdownNow()
            runCatching { socket?.cancel() }
            runCatching { microphone?.close() }
            socket = null
            microphone = null
        }
        if (hadMic) {
            audioLevelListener?.let { cb -> runCatching { cb(0f) } }
        }
    }
}
