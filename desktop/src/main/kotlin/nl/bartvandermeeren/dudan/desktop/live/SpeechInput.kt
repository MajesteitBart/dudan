package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.TargetDataLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.math.sqrt

data class RecordedAudio(
    val wavBytes: ByteArray,
    val durationMs: Long,
    val peakRms: Double,
)

/**
 * Lightweight 16 kHz mono 16-bit PCM microphone recorder using Java Sound (`TargetDataLine`)
 * so Dudan Live records push-to-talk audio directly with zero external audio daemon dependency.
 */
class MicRecorder(
    private val pcmSourceFactory: () -> AlwaysOnPcmSource = ::openDefaultAlwaysOnPcmSource,
) {
    private val recording = AtomicBoolean(false)
    private var thread: Thread? = null
    private var source: AlwaysOnPcmSource? = null
    private var pcmOut = ByteArrayOutputStream()
    @Volatile private var startedAt = 0L
    @Volatile private var peakRms = 0.0

    fun isRecording(): Boolean = recording.get()

    fun start(onLevel: ((Double) -> Unit)? = null): Result<Unit> = runCatching {
        if (!recording.compareAndSet(false, true)) return@runCatching
        val pcmSource = pcmSourceFactory()
        pcmOut = ByteArrayOutputStream(32_000)
        peakRms = 0.0
        startedAt = System.currentTimeMillis()
        source = pcmSource

        thread = Thread({
            val buf = ByteArray(1600) // 50 ms chunks
            while (recording.get()) {
                val read = runCatching { pcmSource.read(buf) }.getOrDefault(-1)
                if (read <= 0) break
                pcmOut.write(buf, 0, read)
                val rms = computeRms(buf, read)
                if (rms > peakRms) peakRms = rms
                if (onLevel != null) {
                    val normalized = sqrt((rms * 8.5).coerceIn(0.0, 1.0))
                    runCatching { onLevel(normalized) }
                }
            }
        }, "dudan-live-mic").apply {
            isDaemon = true
            start()
        }
    }.onFailure {
        recording.set(false)
        runCatching { source?.close() }
        source = null
    }

    fun stop(): RecordedAudio? {
        if (!recording.compareAndSet(true, false)) return null
        runCatching { source?.close() }
        runCatching { thread?.join(600) }
        source = null
        thread = null
        val pcm = pcmOut.toByteArray()
        val duration = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        if (pcm.size < 3200) return null // <100 ms accidental tap
        return RecordedAudio(encodeWav16kMono(pcm), duration, peakRms)
    }

    fun cancel() {
        if (!recording.compareAndSet(true, false)) return
        runCatching { source?.close() }
        runCatching { thread?.join(400) }
        source = null
        thread = null
    }

    companion object {
        internal fun computeRms(buf: ByteArray, len: Int): Double {
            val samples = len / 2
            if (samples <= 0) return 0.0
            var sumSq = 0.0
            var i = 0
            while (i + 1 < len) {
                val lo = buf[i].toInt() and 0xFF
                val hi = buf[i + 1].toInt()
                val sample = (hi shl 8) or lo
                sumSq += sample.toDouble() * sample.toDouble()
                i += 2
            }
            return sqrt(sumSq / samples) / 32768.0
        }

        fun encodeWav16kMono(pcm: ByteArray): ByteArray {
            val sampleRate = 16_000
            val byteRate = sampleRate * 2
            val out = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray(Charsets.US_ASCII))
            out.putInt(36 + pcm.size)
            out.put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("fmt ".toByteArray(Charsets.US_ASCII))
            out.putInt(16)
            out.putShort(1) // PCM
            out.putShort(1) // Mono
            out.putInt(sampleRate)
            out.putInt(byteRate)
            out.putShort(2) // Block align
            out.putShort(16) // Bits per sample
            out.put("data".toByteArray(Charsets.US_ASCII))
            out.putInt(pcm.size)
            out.put(pcm)
            return out.array()
        }
    }
}

sealed interface VadEvent {
    data object None : VadEvent
    data object SpeechStarted : VadEvent
    data class SpeechEnded(val audio: RecordedAudio) : VadEvent
    data object DiscardedNoise : VadEvent
}

/**
 * Pure local energy-based Voice Activity Detector with adaptive noise floor and 400 ms pre-roll.
 * Spends zero API tokens while idle and only emits a WAV clip after confirmed speech ends.
 */
class VoiceActivityDetector(
    private val frameMs: Long = 40L,
    private val preRollFrames: Int = 10,
    private val onsetFramesNeeded: Int = 2,
    private val silenceEndMs: Long = 850L,
    private val minSpeechMs: Long = 260L,
    private val maxUtteranceMs: Long = 15_000L,
) {
    private val preRoll = ArrayDeque<ByteArray>(preRollFrames + 1)
    private var capture = ByteArrayOutputStream(32_000)
    private var noiseFloor = 0.008
    private var onsetStreak = 0
    private var speaking = false
    private var speechMs = 0L
    private var silenceMs = 0L
    private var totalMs = 0L
    private var peakRms = 0.0

    val isSpeaking: Boolean get() = speaking

    fun reset() {
        preRoll.clear()
        capture = ByteArrayOutputStream(32_000)
        onsetStreak = 0
        speaking = false
        speechMs = 0L
        silenceMs = 0L
        totalMs = 0L
        peakRms = 0.0
    }

    fun processFrame(pcmChunk: ByteArray, len: Int = pcmChunk.size): VadEvent {
        val slice = if (len == pcmChunk.size) pcmChunk.copyOf() else pcmChunk.copyOf(len)
        val rms = MicRecorder.computeRms(slice, slice.size)
        val startThreshold = maxOf(0.018, noiseFloor * 2.8)
        val stopThreshold = maxOf(0.011, noiseFloor * 1.7)

        if (!speaking) {
            if (rms >= startThreshold) {
                onsetStreak++
                preRoll.addLast(slice)
                while (preRoll.size > preRollFrames) preRoll.removeFirst()
                if (onsetStreak >= onsetFramesNeeded) {
                    speaking = true
                    capture = ByteArrayOutputStream(32_000)
                    for (frame in preRoll) capture.write(frame)
                    preRoll.clear()
                    speechMs = onsetStreak * frameMs
                    totalMs = capture.size().toLong() * 1000L / 32_000L
                    silenceMs = 0L
                    peakRms = rms
                    onsetStreak = 0
                    return VadEvent.SpeechStarted
                }
            } else {
                onsetStreak = 0
                noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(0.004, 0.024)
                preRoll.addLast(slice)
                while (preRoll.size > preRollFrames) preRoll.removeFirst()
            }
            return VadEvent.None
        }

        capture.write(slice)
        totalMs += frameMs
        if (rms > peakRms) peakRms = rms

        if (rms >= stopThreshold) {
            speechMs += frameMs
            silenceMs = 0L
        } else {
            silenceMs += frameMs
        }

        if (silenceMs >= silenceEndMs || totalMs >= maxUtteranceMs) {
            val pcm = capture.toByteArray()
            val capturedSpeechMs = speechMs
            val capturedPeak = peakRms
            val duration = totalMs
            reset()
            return if (capturedSpeechMs >= minSpeechMs && capturedPeak >= 0.014 && pcm.size >= 3200) {
                VadEvent.SpeechEnded(RecordedAudio(MicRecorder.encodeWav16kMono(pcm), duration, capturedPeak))
            } else {
                VadEvent.DiscardedNoise
            }
        }
        return VadEvent.None
    }
}

/** Abstraction over the 16 kHz mono 16-bit PCM stream so tests can feed deterministic 40 ms chunks. */
interface AlwaysOnPcmSource {
    /** Reads up to [buffer].size bytes; returns <= 0 when the stream ends. */
    fun read(buffer: ByteArray): Int
    fun close()
}

private val ALWAYS_ON_CAPTURE_SPECS = listOf(
    CaptureSpec(AudioFormat(16_000f, 16, 1, true, false), decimation = 1, channels = 1),
    CaptureSpec(AudioFormat(48_000f, 16, 1, true, false), decimation = 3, channels = 1),
    CaptureSpec(AudioFormat(48_000f, 16, 2, true, false), decimation = 3, channels = 2),
    CaptureSpec(AudioFormat(16_000f, 16, 2, true, false), decimation = 1, channels = 2),
)

private class TargetDataLinePcmSource(
    private val line: TargetDataLine,
    private val decimation: Int = 1,
    private val channels: Int = 1,
) : AlwaysOnPcmSource {
    private var rawBuffer = ByteArray(0)

    override fun read(buffer: ByteArray): Int = runCatching {
        if (decimation == 1 && channels == 1) {
            return@runCatching line.read(buffer, 0, buffer.size)
        }
        val alignedOutBytes = buffer.size - (buffer.size % 2)
        if (alignedOutBytes <= 0) return@runCatching 0
        val neededRaw = alignedOutBytes * decimation * channels
        if (rawBuffer.size < neededRaw) rawBuffer = ByteArray(neededRaw)
        var offset = 0
        while (offset < neededRaw) {
            val r = line.read(rawBuffer, offset, neededRaw - offset)
            if (r <= 0) break
            offset += r
        }
        if (offset <= 0) return@runCatching -1
        downsampleToMonoPcm16(rawBuffer, offset, decimation, channels, buffer)
    }.getOrDefault(-1)

    override fun close() {
        runCatching { line.stop() }
        runCatching { line.close() }
    }
}

internal fun openAlwaysOnPcmSource(preferredDevice: String = ""): AlwaysOnPcmSource {
    var lastFailure: Exception? = null
    for (spec in ALWAYS_ON_CAPTURE_SPECS) {
        try {
            val target = LiveAudioDevices.resolveTargetDataLine(preferredDevice, spec.format)
            try {
                target.open(spec.format, spec.rawFrameBytes(6400))
                target.start()
                return TargetDataLinePcmSource(target, spec.decimation, spec.channels)
            } catch (err: Throwable) {
                runCatching { target.close() }
                throw err
            }
        } catch (err: Exception) {
            lastFailure = err
            if (err is IllegalArgumentException && err.message?.startsWith(LiveAudioDevices.NOT_FOUND_PREFIX) == true) {
                throw err
            }
        }
    }
    throw lastFailure ?: IllegalStateException("No supported capture format available for 16 kHz mono")
}

private fun openDefaultAlwaysOnPcmSource(): AlwaysOnPcmSource = openAlwaysOnPcmSource("")

/**
 * Full-duplex hands-free always-on microphone listener using [VoiceActivityDetector] locally on Windows.
 * Stays continuously active across transcription, planning, and action execution so the user can
 * interrupt ("stop", "nee, verkeerde scherm") mid-flight with zero cooldown blind windows.
 * Keeps zero API connections open during silence and immediately releases the microphone on stop.
 */
class AlwaysOnListener(
    private val vad: VoiceActivityDetector = VoiceActivityDetector(),
    private val pcmSourceFactory: () -> AlwaysOnPcmSource = ::openDefaultAlwaysOnPcmSource,
) {
    private val running = AtomicBoolean(false)
    private val pttCaptureActive = AtomicBoolean(false)
    private val vadLock = Any()
    private var thread: Thread? = null
    @Volatile private var source: AlwaysOnPcmSource? = null

    fun isRunning(): Boolean = running.get()

    /** Suppresses VAD only while push-to-talk actively records on the same microphone. */
    fun setPttCaptureActive(active: Boolean) {
        val prev = pttCaptureActive.getAndSet(active)
        if (active && !prev) {
            synchronized(vadLock) { vad.reset() }
        }
    }

    fun start(
        onLevel: (Double) -> Unit,
        onSpeechStart: () -> Unit,
        onSpeechDiscarded: () -> Unit,
        onUtterance: (RecordedAudio) -> Unit,
    ): Result<Unit> = runCatching {
        if (!running.compareAndSet(false, true)) return@runCatching
        val pcmSource = pcmSourceFactory()
        synchronized(vadLock) { vad.reset() }
        pttCaptureActive.set(false)
        source = pcmSource

        thread = Thread({
            val buf = ByteArray(1280) // 40 ms chunks at 16 kHz mono 16-bit
            try {
                while (running.get()) {
                    val read = runCatching { pcmSource.read(buf) }.getOrDefault(-1)
                    if (read <= 0) break
                    if (pttCaptureActive.get()) {
                        continue
                    }
                    val rms = MicRecorder.computeRms(buf, read)
                    val normalized = sqrt((rms * 8.5).coerceIn(0.0, 1.0))
                    runCatching { onLevel(normalized) }
                    val ev = synchronized(vadLock) { vad.processFrame(buf, read) }
                    when (ev) {
                        VadEvent.None -> Unit
                        VadEvent.SpeechStarted -> runCatching { onSpeechStart() }
                        VadEvent.DiscardedNoise -> runCatching { onSpeechDiscarded() }
                        is VadEvent.SpeechEnded -> runCatching { onUtterance(ev.audio) }
                    }
                }
            } finally {
                if (source === pcmSource) {
                    running.set(false)
                    runCatching { pcmSource.close() }
                    source = null
                }
            }
        }, "dudan-live-always-on").apply {
            isDaemon = true
            start()
        }
    }.onFailure {
        running.set(false)
        runCatching { source?.close() }
        source = null
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { source?.close() }
        runCatching { thread?.join(600) }
        source = null
        thread = null
        synchronized(vadLock) { vad.reset() }
    }
}

data class TranscriptResult(
    val text: String,
    val latencyMs: Long,
)

/**
 * Direct speech-to-text client supporting OpenAI (`gpt-4o-mini-transcribe` with `whisper-1` fallback)
 * and Mistral (`voxtral-mini-latest`) over HTTPS directly from Windows.
 *
 * Restricted to bilingual Dutch (nl) and English (en):
 * - `gpt-4o-mini-transcribe` receives an explicit Dutch/English-only instruction prompt + temperature 0.
 * - `whisper-1` uses `verbose_json` to verify detected language is Dutch or English and retries pinned to `nl` if not.
 * - `voxtral-mini-latest` uses temperature 0 and repeated `context_bias` keyphrases.
 * - Any non-Latin script output (e.g. CJK, Korean, Cyrillic, Arabic) triggers a pinned retry and is dropped if it persists.
 */
class SpeechTranscriber(http: OkHttpClient, private val egress: EgressGate = EgressGate()) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = http.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun transcribe(
        wavBytes: ByteArray,
        prefs: LivePrefs,
        assistantName: String = "",
    ): TranscriptResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val key = prefs.effectiveSttKey.trim()
        require(key.isNotBlank()) {
            when (prefs.sttProvider) {
                SttProvider.Mistral -> "Add your Mistral API key in Dudan Live settings for voice commands."
                SttProvider.OpenAi -> "Add your OpenAI API key in Dudan Live settings for voice commands."
            }
        }

        val (url, models) = when (prefs.sttProvider) {
            SttProvider.Mistral -> "https://api.mistral.ai/v1/audio/transcriptions" to listOf("voxtral-mini-latest")
            SttProvider.OpenAi -> {
                val base = prefs.plannerBaseUrl.trimEnd('/')
                "$base/audio/transcriptions" to listOf("gpt-4o-mini-transcribe", "whisper-1")
            }
        }

        var lastError: Throwable? = null
        for (model in models) {
            val result = runCatching {
                val first = executeRequest(
                    url = url,
                    key = key,
                    provider = prefs.sttProvider,
                    model = model,
                    wavBytes = wavBytes,
                    forcedLanguage = null,
                    includeBias = true,
                    assistantName = assistantName,
                )
                val needsRetry = containsUnsupportedScript(first.text) ||
                    looksLikeFrisianOrAfrikaans(first.text) ||
                    (first.detectedLanguage != null && !isAllowedLanguage(first.detectedLanguage))
                val finalText = if (needsRetry) {
                    val retried = runCatching {
                        executeRequest(
                            url = url,
                            key = key,
                            provider = prefs.sttProvider,
                            model = model,
                            wavBytes = wavBytes,
                            forcedLanguage = "nl",
                            includeBias = true,
                            assistantName = assistantName,
                        ).text
                    }.getOrDefault("")
                    if (containsUnsupportedScript(retried)) "" else retried
                } else {
                    first.text
                }
                TranscriptResult(finalText, (System.nanoTime() - started) / 1_000_000L)
            }
            if (result.isSuccess) return@withContext result.getOrThrow()
            lastError = result.exceptionOrNull()
        }
        throw lastError ?: IllegalStateException("STT failed")
    }

    private data class RawTranscript(
        val text: String,
        val detectedLanguage: String?,
    )

    private fun executeRequest(
        url: String,
        key: String,
        provider: SttProvider,
        model: String,
        wavBytes: ByteArray,
        forcedLanguage: String?,
        includeBias: Boolean,
        assistantName: String,
    ): RawTranscript {
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("temperature", "0")
            .addFormDataPart(
                "file",
                "command.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType()),
            )

        if (!forcedLanguage.isNullOrBlank()) {
            builder.addFormDataPart("language", forcedLanguage)
        }

        when {
            provider == SttProvider.Mistral -> {
                if (includeBias) {
                    for (term in mistralBias(assistantName)) {
                        builder.addFormDataPart("context_bias", term)
                    }
                }
            }
            model == "whisper-1" -> {
                builder.addFormDataPart("response_format", "verbose_json")
                builder.addFormDataPart("prompt", whisperVocab(assistantName))
            }
            else -> {
                builder.addFormDataPart("response_format", "json")
                builder.addFormDataPart("prompt", bilingualPrompt(assistantName))
            }
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .post(builder.build())
            .build()

        val call = LiveTrace.current()?.request("speech.clip", buildJsonObject {
            put("model", model)
            put("temperature", "0")
            if (!forcedLanguage.isNullOrBlank()) put("language", forcedLanguage)
            when {
                provider == SttProvider.Mistral -> if (includeBias) put("context_bias", Json.encodeToJsonElement(mistralBias(assistantName)))
                model == "whisper-1" -> put("prompt", whisperVocab(assistantName))
                else -> put("prompt", bilingualPrompt(assistantName))
            }
        })
        val result = try {
            egress.call(client, req, EgressPurpose.Transcription, wavBytes.size).execute().use { resp ->
                call?.event("http.response", "status" to resp.code)
                if (resp.code == 422 && provider == SttProvider.Mistral && includeBias) {
                    call?.response(resp.peekBody(256L * 1024).string())
                    return@use null
                }
                val raw = resp.body?.string().orEmpty()
                call?.response(raw)
                if (!resp.isSuccessful) error("STT HTTP ${resp.code}: ${raw.take(200)}")
                val obj = json.parseToJsonElement(raw).jsonObject
                val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val lang = obj["language"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                RawTranscript(text, lang)
            }
        } catch (e: Exception) {
            call?.finish("error." + e.javaClass.simpleName)
            throw e
        }
        call?.finish(if (result == null) "retry_without_bias" else "ok")
        return result ?: executeRequest(url, key, provider, model, wavBytes, forcedLanguage, false, assistantName)
    }

    companion object {
        private val BIAS_SANITIZE = Regex("""[^\p{L}\p{N} ._-]""")
        private val MULTI_SPACE = Regex("""\s+""")

        private fun sanitizeAssistantName(raw: String): String =
            raw.trim().replace(BIAS_SANITIZE, "").replace(MULTI_SPACE, " ").take(32).trim()

        internal fun bilingualPrompt(assistantName: String = ""): String {
            val name = sanitizeAssistantName(assistantName)
            val extra = if (name.isNotEmpty() && !name.equals("Dudan", ignoreCase = true)) ", $name" else ""
            return "The speaker only speaks Dutch (Nederlands) or English, often mixing both in short Windows desktop commands " +
                "(for example Dudan$extra, Clark, Chrome, GitHub, Excalidraw, Marktplaats, Slack, Outlook, Calendar, Notes). " +
                "Transcribe strictly in Dutch (Netherlands) or English only, keeping whichever language is spoken without translating. " +
                "Never output Afrikaans, West Frisian (Frysk), German, French, Spanish, Welsh, or any other language or non-Latin script."
        }

        internal fun whisperVocab(assistantName: String = ""): String {
            val name = sanitizeAssistantName(assistantName)
            val extra = if (name.isNotEmpty() && !name.equals("Dudan", ignoreCase = true)) ", $name" else ""
            val askTarget = name.ifEmpty { "assistent" }
            return "Dudan$extra, Chrome, Slack, Calendar, Notes. Scroll naar beneden, klik op verstuur, open settings, vraag $askTarget."
        }

        internal fun mistralBias(assistantName: String = ""): List<String> {
            val name = sanitizeAssistantName(assistantName)
            return buildList {
                add("Dudan")
                if (name.isNotEmpty() && !name.equals("Dudan", ignoreCase = true) && !name.contains(' ')) {
                    add(name)
                }
                addAll(MISTRAL_NL_EN_BIAS)
            }
        }

        internal val MISTRAL_NL_EN_BIAS = listOf(
            "Nederlands",
            "English",
            "Chrome",
            "Slack",
            "klik",
            "scroll",
            "open",
            "sluit",
            "verstuur",
        )

        private val ALLOWED_LANGUAGES = setOf("en", "eng", "english", "nl", "nld", "dut", "dutch")

        internal fun isAllowedLanguage(raw: String): Boolean {
            val norm = raw.trim().lowercase()
            return norm in ALLOWED_LANGUAGES || norm.startsWith("en-") || norm.startsWith("nl-")
        }

        private val FRISIAN_OR_AFRIKAANS_MARKERS = listOf(
            // West Frisian orthography markers (never valid Dutch or English)
            Regex("""(?i)\byn\s+"""),
            Regex("""(?i)\bmyn\s+"""),
            Regex("""(?i)\b(?:op|yn|fan|mei)\s+'e\b"""),
            Regex("""(?i)\b(?:sjoch|frysk|finster|hjir|dêr|wêr|hâld|geane|nei\s+de|fan\s+de|mei\s+de)\b"""),
            // Afrikaans & shared Frisian/Afrikaans markers
            Regex("""(?i)\bkyk\b"""),
            Regex("""(?i)\b(?:skerm|skryf|skakel|asseblief|baie|hierdie|daardie)\b"""),
            Regex("""(?i)\b(?:maak\s+oop|vir\s+(?:my|die|jou|ons)|ek\s+(?:wil|het|kan|sal|sien|kyk)|gaan\s+na\s+die)\b"""),
            Regex("""(?i)\b(?:kan|werk|het|is|doen|wil)\s+nie\b"""),
        )

        /**
         * Lightweight detector for West Frisian or Afrikaans drift from bilingual Dutch/English STT,
         * allowing [transcribe] to retry pinned to `language="nl"`.
         */
        internal fun looksLikeFrisianOrAfrikaans(text: String): Boolean {
            if (text.isBlank()) return false
            return FRISIAN_OR_AFRIKAANS_MARKERS.any { it.containsMatchIn(text) }
        }

        internal fun containsUnsupportedScript(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                if (Character.isLetter(cp)) {
                    val script = Character.UnicodeScript.of(cp)
                    if (script != Character.UnicodeScript.LATIN &&
                        script != Character.UnicodeScript.COMMON &&
                        script != Character.UnicodeScript.INHERITED
                    ) {
                        return true
                    }
                }
            }
            return false
        }
    }
}
