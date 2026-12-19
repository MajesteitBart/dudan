package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * Tracks strictly FIFO Mistral Realtime (`voxtral-mini-transcribe-realtime-3`) turns over a single
 * persistent WebSocket. Each `input_audio.flush` emits its remaining `transcription.text.delta`
 * frames followed by one `transcription.done` in order.
 */
internal class MistralRealtimeTranscripts {
    private companion object {
        const val RESULT_DEADLINE_MS = 3_000L
        const val MAX_PENDING_FLUSHES = 8
        const val MAX_TRANSCRIPT_CHARS = 32_768
    }

    private class ActiveTurn(
        val itemId: String,
        val turnSeq: Long,
        val partial: StringBuilder = StringBuilder(),
        var revision: Int = 0,
        var lastEmittedSettling: Boolean = false,
    )

    private class PendingFlush(
        val itemId: String,
        val turnSeq: Long,
        val committedAtMs: Long,
        val timing: TurnAudioTiming,
        val partial: StringBuilder = StringBuilder(),
        var revision: Int = 0,
        var emittedPartial: Boolean = false,
        var discarded: Boolean = false,
    )

    private val pending = ArrayDeque<PendingFlush>()
    private var activeTurn: ActiveTurn? = null
    private var nextTurnSeq: Long = 0L

    fun hasActivePartial(): Boolean = activeTurn?.partial?.isNotEmpty() == true

    fun activeEndpointHint(): EndpointHint {
        val turn = activeTurn ?: return EndpointHint.None
        if (turn.partial.isEmpty()) return EndpointHint.None
        return BilingualClauseAnalyzer.analyze(turn.partial.toString(), isSettling = false).endpointHint
    }

    fun onSettling(now: Long, timing: TurnAudioTiming): SpeechEvent.Partial? {
        val turn = activeTurn ?: return null
        if (turn.partial.isEmpty() || turn.lastEmittedSettling) return null
        val raw = turn.partial.toString()
        val analysis = BilingualClauseAnalyzer.analyze(raw, isSettling = true)
        turn.lastEmittedSettling = true
        turn.revision++
        return SpeechEvent.Partial(
            text = raw,
            itemId = turn.itemId,
            stableText = analysis.stableText,
            stableClause = analysis.stableClause,
            revision = turn.revision,
            turnSeq = turn.turnSeq,
            isSettling = true,
            timing = SpeechTiming(
                speechStartMs = timing.speechStartMs,
                speechEndMs = timing.speechEndMs,
                committedMs = 0L,
                emittedMs = now,
            ),
            earlyActionableClause = analysis.earlyActionableClause,
            isLikelySensitive = analysis.isLikelySensitive,
        )
    }

    fun committedLocally(now: Long, timing: TurnAudioTiming = TurnAudioTiming()) {
        if (pending.size >= MAX_PENDING_FLUSHES) throw SpeechFault(SpeechFailure.Backpressure)
        val current = activeTurn
        activeTurn = null
        val turnSeq = current?.turnSeq ?: ++nextTurnSeq
        val itemId = current?.itemId ?: "mistral-$turnSeq"
        pending.addLast(
            PendingFlush(
                itemId = itemId,
                turnSeq = turnSeq,
                committedAtMs = now,
                timing = timing,
                partial = current?.partial ?: StringBuilder(),
                revision = current?.revision ?: 0,
                emittedPartial = (current?.revision ?: 0) > 0,
                discarded = false,
            ),
        )
    }

    /**
     * Mistral Realtime has no `input_audio.clear`, so clearing uncommitted audio flushes it on the
     * wire and marks the corresponding FIFO slot discarded so its `transcription.done` is ignored.
     */
    fun discardActiveAndEnqueueFlush(now: Long, notifyReset: Boolean): SpeechEvent.Partial? {
        if (pending.size >= MAX_PENDING_FLUSHES) throw SpeechFault(SpeechFailure.Backpressure)
        val current = activeTurn
        activeTurn = null
        val turnSeq = current?.turnSeq ?: ++nextTurnSeq
        val itemId = current?.itemId ?: "mistral-$turnSeq"
        pending.addLast(
            PendingFlush(
                itemId = itemId,
                turnSeq = turnSeq,
                committedAtMs = now,
                timing = TurnAudioTiming(),
                discarded = true,
            ),
        )
        return when {
            current != null && current.revision > 0 -> SpeechEvent.Partial("", itemId = current.itemId, turnSeq = current.turnSeq)
            notifyReset -> SpeechEvent.Partial("")
            else -> null
        }
    }

    fun discardPending(enqueueFlushForActive: Boolean, now: Long) {
        for (slot in pending) {
            slot.discarded = true
        }
        val current = activeTurn
        activeTurn = null
        if (enqueueFlushForActive) {
            if (pending.size >= MAX_PENDING_FLUSHES) throw SpeechFault(SpeechFailure.Backpressure)
            val turnSeq = current?.turnSeq ?: ++nextTurnSeq
            val itemId = current?.itemId ?: "mistral-$turnSeq"
            pending.addLast(
                PendingFlush(
                    itemId = itemId,
                    turnSeq = turnSeq,
                    committedAtMs = now,
                    timing = TurnAudioTiming(),
                    discarded = true,
                ),
            )
        }
    }

    fun receiveDelta(
        delta: String,
        speaking: Boolean,
        now: Long = 0L,
        currentAudioTiming: TurnAudioTiming = TurnAudioTiming(),
    ): SpeechEvent? {
        if (delta.isEmpty()) return null
        val head = pending.firstOrNull()
        if (head != null) {
            if (head.discarded) return null
            check(head.partial.length + delta.length <= MAX_TRANSCRIPT_CHARS)
            head.partial.append(delta)
            head.revision++
            head.emittedPartial = true
            val raw = head.partial.toString()
            val analysis = BilingualClauseAnalyzer.analyze(raw, isSettling = false)
            return SpeechEvent.Partial(
                text = raw,
                itemId = head.itemId,
                stableText = analysis.stableText,
                stableClause = analysis.stableClause,
                revision = head.revision,
                turnSeq = head.turnSeq,
                isSettling = false,
                timing = SpeechTiming(
                    speechStartMs = head.timing.speechStartMs,
                    speechEndMs = head.timing.speechEndMs,
                    committedMs = head.committedAtMs,
                    emittedMs = now,
                ),
                earlyActionableClause = analysis.earlyActionableClause,
                isLikelySensitive = analysis.isLikelySensitive,
            )
        }

        if (!speaking && activeTurn == null) return null
        val turn = activeTurn ?: run {
            val seq = ++nextTurnSeq
            ActiveTurn(itemId = "mistral-$seq", turnSeq = seq).also { activeTurn = it }
        }
        check(turn.partial.length + delta.length <= MAX_TRANSCRIPT_CHARS)
        turn.partial.append(delta)
        turn.lastEmittedSettling = false
        turn.revision++
        val raw = turn.partial.toString()
        val analysis = BilingualClauseAnalyzer.analyze(raw, isSettling = false)
        return SpeechEvent.Partial(
            text = raw,
            itemId = turn.itemId,
            stableText = analysis.stableText,
            stableClause = analysis.stableClause,
            revision = turn.revision,
            turnSeq = turn.turnSeq,
            isSettling = false,
            timing = SpeechTiming(
                speechStartMs = currentAudioTiming.speechStartMs,
                speechEndMs = currentAudioTiming.speechEndMs,
                committedMs = 0L,
                emittedMs = now,
            ),
            earlyActionableClause = analysis.earlyActionableClause,
            isLikelySensitive = analysis.isLikelySensitive,
        )
    }

    fun receiveDone(finalText: String, now: Long = 0L): SpeechEvent? {
        check(finalText.length <= MAX_TRANSCRIPT_CHARS)
        val trimmed = finalText.trim()
        val head = pending.removeFirstOrNull()
        if (head != null) {
            if (head.discarded) return null
            val timing = SpeechTiming(
                speechStartMs = head.timing.speechStartMs,
                speechEndMs = head.timing.speechEndMs,
                committedMs = head.committedAtMs,
                emittedMs = now,
            )
            if (trimmed.isEmpty()) {
                return if (head.emittedPartial) {
                    SpeechEvent.Partial("", itemId = head.itemId, turnSeq = head.turnSeq, timing = timing)
                } else {
                    null
                }
            }
            return SpeechEvent.Final(trimmed, itemId = head.itemId, turnSeq = head.turnSeq, timing = timing)
        }

        val current = activeTurn
        activeTurn = null
        val timing = SpeechTiming(emittedMs = now)
        if (current == null) {
            if (trimmed.isEmpty()) return null
            val seq = ++nextTurnSeq
            return SpeechEvent.Final(trimmed, itemId = "mistral-$seq", turnSeq = seq, timing = timing)
        }
        if (trimmed.isEmpty()) {
            return if (current.revision > 0) {
                SpeechEvent.Partial("", itemId = current.itemId, turnSeq = current.turnSeq, timing = timing)
            } else {
                null
            }
        }
        return SpeechEvent.Final(trimmed, itemId = current.itemId, turnSeq = current.turnSeq, timing = timing)
    }

    fun expire(now: Long) {
        val head = pending.firstOrNull() ?: return
        if (now - head.committedAtMs >= RESULT_DEADLINE_MS) {
            throw SpeechFault(SpeechFailure.TranscriptTimeout)
        }
    }
}

/**
 * Mistral Realtime transcription socket (`voxtral-mini-transcribe-realtime-3`).
 *
 * Uses client-side VAD (`RealtimeVoiceDetector`) over 24 kHz PCM16-LE audio and commits utterances
 * via `input_audio.flush` on one persistent WebSocket. When [RealtimeSpeechConfig.languages] spans
 * multiple languages, omits `language` so Mistral auto-detects per utterance (Mistral Realtime 3
 * rejects multi-language `languages` arrays). For the default Dutch/English pair (`nl` + `en`),
 * sends a single concise `context_bias` hint so short commands stay in Latin Dutch/English without
 * clipping 240 ms utterance onset. When a single language is configured, pins `session.language`
 * directly.
 */
class MistralRealtimeSpeech internal constructor(
    private val apiKey: String,
    private val onEvent: (SpeechEvent) -> Unit,
    private val factory: WebSocket.Factory,
    private val sound: () -> RealtimeMicrophone,
    private val now: () -> Long,
    private val config: RealtimeSpeechConfig = RealtimeSpeechConfig(),
    private val language: String? = resolveSessionLanguage(config.languages),
    private val targetStreamingDelayMs: Int = DEFAULT_STREAMING_DELAY_MS,
    private val contextBiasTerms: List<String> = defaultContextBias(config.languages),
    private val releaseExecutor: Executor = Executor { it.run() },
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
        releaseExecutor = Executor { task ->
            Thread(task, "Release Mistral realtime microphone").apply { isDaemon = true }.start()
        },
    )

    private enum class OptionalSessionParam {
        Delay,
        ContextBias,
    }

    companion object {
        const val MODEL = "voxtral-mini-transcribe-realtime-3"
        const val BILINGUAL_NL_EN_BIAS = "Transcribe strictly in Dutch (Nederlands) or English only"
        const val DEFAULT_STREAMING_DELAY_MS = 240
        private const val ENDPOINT = "wss://api.mistral.ai/v1/audio/transcriptions/realtime?model=$MODEL"
        private const val FAILURE = "Transcription stopped. Check your Mistral key, connection and microphone."
        private const val MAX_SETUP_RETRIES = 3
        private const val MAX_CONTEXT_BIAS_ITEMS = 100

        private fun normalizedLanguages(languages: List<String>): List<String> =
            languages.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.distinct()

        internal fun resolveSessionLanguage(languages: List<String>): String? =
            normalizedLanguages(languages).singleOrNull()

        internal fun defaultContextBias(languages: List<String>): List<String> =
            if (normalizedLanguages(languages).toSet() == setOf("nl", "en")) listOf(BILINGUAL_NL_EN_BIAS) else emptyList()
        private val sockets by lazy {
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
        Thread(it, "Mistral realtime speech watchdog").apply { isDaemon = true }
    }
    private var socket: WebSocket? = null
    private var microphone: RealtimeMicrophone? = null
    private var openingMicrophone = false
    private var sessionUpdateSent = false
    private var firstFrame = true
    private var closed = false
    private var lastActivity = 0L
    private val transcripts = MistralRealtimeTranscripts()
    private var generation = 0L
    private var setupRetries = 0
    private val enabledOptionalParams = linkedSetOf(
        OptionalSessionParam.Delay,
        OptionalSessionParam.ContextBias,
    )
    private val contextBias: List<String> = sanitizeContextBias(contextBiasTerms)
    @Volatile private var audioLevelListener: ((Float) -> Unit)? = config.onAudioLevel

    private val detector = RealtimeVoiceDetector(
        append = { pcm ->
            val audio = Base64.getEncoder().encodeToString(pcm)
            send("""{"type":"input_audio.append","audio":"$audio"}""")
        },
        commit = { timing ->
            transcripts.committedLocally(now(), timing)
            send("""{"type":"input_audio.flush"}""")
            stage(SpeechStage.Committed)
        },
        clear = { notifyReset ->
            val reset = transcripts.discardActiveAndEnqueueFlush(now(), notifyReset)
            send("""{"type":"input_audio.flush"}""")
            if (reset != null) onEvent(reset)
        },
        onSettling = { timing ->
            transcripts.onSettling(now(), timing)?.let(onEvent)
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
        val trimmedKey = apiKey.trim()
        require(trimmedKey.isNotBlank())
        val request = Request.Builder().url(ENDPOINT).header("Authorization", "Bearer $trimmedKey").build()
        lastActivity = now()
        socket = factory.newWebSocket(request, Listener())
        watchdog.scheduleWithFixedDelay(::checkTimeout, 200, 200, TimeUnit.MILLISECONDS)
        stage(SpeechStage.Connecting)
    }

    override fun discardPending() = guarded {
        generation++
        val hadUncommitted = detector.hasUncommittedAudio
        val flushActive = hadUncommitted && socket != null && microphone != null
        transcripts.discardPending(enqueueFlushForActive = flushActive, now = now())
        if (flushActive) {
            send("""{"type":"input_audio.flush"}""")
        }
        detector.resetForDiscard()
    }

    override fun commitNow() = guarded {
        if (microphone == null) return@guarded
        detector.commitNow()
    }

    override fun setAudioLevelListener(listener: ((Float) -> Unit)?) {
        audioLevelListener = listener
    }

    // Mistral rejects `session.update` once audio streaming has started, so mid-session keyword
    // updates remain no-ops on an active socket.
    override fun updateContext(prompt: String, keywords: List<String>) {}
    override fun updateSessionKeywords(windowTitles: List<String>, extraKeywords: List<String>) {}

    private fun sanitizeContextBias(raw: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<String>(minOf(raw.size, MAX_CONTEXT_BIAS_ITEMS))
        for (item in raw) {
            val cleaned = item.trim().replace(Regex("""\s+"""), " ").take(64)
            if (cleaned.isEmpty()) continue
            if (seen.add(cleaned.lowercase())) {
                result.add(cleaned)
                if (result.size >= MAX_CONTEXT_BIAS_ITEMS) break
            }
        }
        return result
    }

    internal fun checkTimeout() = guarded(::checkDeadlines)

    private fun stage(value: SpeechStage) {
        config.onStage?.let { runCatching { it(value) } }
    }

    private fun checkDeadlines() {
        val time = now()
        if (microphone == null) {
            if (time - lastActivity >= 15_000) throw SpeechFault(SpeechFailure.SetupTimeout)
            return
        }
        if (time - lastActivity >= 3_000) throw SpeechFault(SpeechFailure.CaptureTimeout)
        transcripts.expire(time)
    }

    private fun sendSessionUpdate() {
        val update = buildSessionUpdate()
        send(update)
        config.onSessionUpdate?.invoke(update)
    }

    private fun send(payload: String) {
        val ws = checkNotNull(socket)
        if (ws.queueSize() + utf8ByteLength(payload) > 64 * 1024) throw SpeechFault(SpeechFailure.Backpressure)
        if (!ws.send(payload)) throw SpeechFault(SpeechFailure.Connection)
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
            put("audio_format", buildJsonObject {
                put("encoding", "pcm_s16le")
                put("sample_rate", REALTIME_RATE)
            })
            if (OptionalSessionParam.Delay in enabledOptionalParams && targetStreamingDelayMs > 0) {
                put("target_streaming_delay_ms", targetStreamingDelayMs)
            }
            val pinnedLang = language?.trim().orEmpty()
            if (pinnedLang.isNotEmpty()) {
                put("language", pinnedLang)
            }
            if (OptionalSessionParam.ContextBias in enabledOptionalParams && contextBias.isNotEmpty()) {
                put("context_bias", buildJsonArray {
                    for (term in contextBias) add(JsonPrimitive(term))
                })
            }
        })
    }.toString()

    private fun identifyRejectedOptionalParams(message: JsonObject): Set<OptionalSessionParam> {
        val err = message["error"] as? JsonObject ?: return emptySet()
        val msg = err["message"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val rejected = linkedSetOf<OptionalSessionParam>()
        if (msg.contains("delay")) rejected.add(OptionalSessionParam.Delay)
        if (msg.contains("context_bias") || msg.contains("bias")) rejected.add(OptionalSessionParam.ContextBias)
        return rejected
    }

    private fun isGenericSetupParameterError(message: JsonObject): Boolean {
        val err = message["error"] as? JsonObject ?: return false
        val code = err["code"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val msg = err["message"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        return code == "3051" || msg.contains("invalid") || msg.contains("unsupported") || msg.contains("unknown")
    }

    private fun isQuotaError(message: JsonObject): Boolean {
        val err = message["error"] as? JsonObject ?: return false
        val code = err["code"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val msg = err["message"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        return code == "insufficient_quota" || msg.contains("quota") || msg.contains("insufficient credit")
    }

    private fun isRateLimitError(message: JsonObject): Boolean {
        val err = message["error"] as? JsonObject ?: return false
        val code = err["code"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val msg = err["message"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        return code in setOf("429", "rate_limit_exceeded") || msg.contains("rate limit")
    }

    private fun verifySession(session: JsonObject) {
        val model = session["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
        check(model.startsWith("voxtral-mini-transcribe-realtime"))
        val format = session.getValue("audio_format").jsonObject
        check(format.requiredText("encoding") == "pcm_s16le")
        check(format["sample_rate"]?.jsonPrimitive?.intOrNull == REALTIME_RATE)
    }

    private fun startCapture() {
        val device = try {
            sound()
        } catch (_: Exception) {
            return fail(SpeechFailure.Microphone)
        }
        var installed = false
        try {
            if (synchronized(lock) { closed }) return
            device.start(
                capture = { frame ->
                    guarded {
                        if (microphone !== device) return@guarded
                        lastActivity = now()
                        if (firstFrame) {
                            firstFrame = false
                            stage(SpeechStage.FirstFrame)
                        }
                        config.onPcmFrame?.let { runCatching { it(frame) } }
                        detector.capture(frame)
                    }
                },
                failed = { fail(SpeechFailure.Microphone) },
            )
            guarded {
                checkDeadlines()
                microphone = device
                installed = true
                openingMicrophone = false
                lastActivity = now()
                stage(SpeechStage.Listening)
                if (!closed) onEvent(SpeechEvent.Ready)
            }
        } catch (_: Exception) {
            fail(SpeechFailure.Microphone)
        } finally {
            if (!installed) runCatching { device.close() }
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = guarded {
            stage(SpeechStage.Configuring)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            var openDevice = false
            guarded {
                require(text.length <= 128 * 1024)
                val message = Json.parseToJsonElement(text).jsonObject
                val type = message.requiredText("type")
                if (type == "error" || type == "transcription.done") {
                    val code = ((message["error"] as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull
                    config.onServerStatus?.invoke(type, null, code)
                }
                if (type == "error") {
                    if (isQuotaError(message)) throw SpeechFault(SpeechFailure.Quota)
                    if (isRateLimitError(message)) throw SpeechFault(SpeechFailure.Connection)
                    if (microphone == null && setupRetries < MAX_SETUP_RETRIES && enabledOptionalParams.isNotEmpty()) {
                        val specific = identifyRejectedOptionalParams(message).filter { it in enabledOptionalParams }
                        if (specific.isNotEmpty()) {
                            enabledOptionalParams.removeAll(specific.toSet())
                            setupRetries++
                            sendSessionUpdate()
                            return@guarded
                        }
                        if (isGenericSetupParameterError(message)) {
                            enabledOptionalParams.clear()
                            setupRetries++
                            sendSessionUpdate()
                            return@guarded
                        }
                    }
                    throw SpeechFault(SpeechFailure.Provider)
                }

                val emitted: SpeechEvent? = when (type) {
                    "session.created" -> {
                        check(microphone == null && !openingMicrophone && !sessionUpdateSent)
                        sessionUpdateSent = true
                        sendSessionUpdate()
                        return@guarded
                    }
                    "session.updated" -> {
                        verifySession(message.getValue("session").jsonObject)
                        if (microphone == null && !openingMicrophone) {
                            checkDeadlines()
                            openingMicrophone = true
                            openDevice = true
                            lastActivity = now()
                            stage(SpeechStage.OpeningMicrophone)
                        }
                        return@guarded
                    }
                    "transcription.text.delta" -> {
                        check(microphone != null)
                        checkDeadlines()
                        val delta = (message["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                        transcripts.receiveDelta(
                            delta = delta,
                            speaking = detector.speaking,
                            now = now(),
                            currentAudioTiming = detector.currentTiming(),
                        )
                    }
                    "transcription.done" -> {
                        check(microphone != null)
                        checkDeadlines()
                        val doneText = (message["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                        transcripts.receiveDone(doneText, now = now())
                    }
                    else -> null
                }

                val batch = generation
                if (emitted != null && !closed && batch == generation) {
                    onEvent(emitted)
                }
                if (!closed && batch == generation && microphone != null && emitted != null) {
                    detector.onTranscriptUpdated()
                }
            }
            if (openDevice) startCapture()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = fail(SpeechFailure.Protocol)
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail(closeFailure(code))
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail(closeFailure(code))
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(
            when {
                response?.code == 429 -> SpeechFailure.Connection
                response != null && response.code in 400..499 -> SpeechFailure.Provider
                else -> SpeechFailure.Connection
            },
        )

        private fun closeFailure(code: Int): SpeechFailure = when (code) {
            1002, 1003, 1007, 1009 -> SpeechFailure.Protocol
            1008, in 4000..4999 -> SpeechFailure.Provider
            else -> SpeechFailure.Connection
        }
    }

    private fun fail(reason: SpeechFailure) = guarded { throw SpeechFault(reason) }

    private fun guarded(action: () -> Unit) {
        val failure = synchronized(lock) {
            if (closed) return
            try {
                action()
                return
            } catch (error: Exception) {
                close()
                (error as? SpeechFault)?.failure ?: SpeechFailure.Protocol
            }
        }
        runCatching { onEvent(SpeechEvent.Error(FAILURE, failure)) }
    }

    override fun close() {
        val device = synchronized(lock) {
            if (closed) return
            closed = true
            watchdog.shutdownNow()
            runCatching { socket?.cancel() }
            socket = null
            microphone.also { microphone = null }
        }
        if (device != null) {
            releaseExecutor.execute { runCatching { device.close() } }
            audioLevelListener?.let { cb -> runCatching { cb(0f) } }
        }
    }
}
