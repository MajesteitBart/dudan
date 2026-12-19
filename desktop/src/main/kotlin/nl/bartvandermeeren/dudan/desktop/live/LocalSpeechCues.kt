package nl.bartvandermeeren.dudan.desktop.live

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal val countWords = listOf(
    "one two three four five six seven eight nine ten eleven twelve",
    "een twee drie vier vijf zes zeven acht negen tien elf twaalf",
).flatMap { words -> words.split(" ").mapIndexed { i, word -> word to i + 1 } }.toMap() + ("één" to 1)

internal interface LocalCueDecoder : AutoCloseable {
    fun decode(samples: FloatArray): String
}

/**
 * Optional parallel listener. The capture thread only accumulates a bounded prefix and copies
 * it on a brief pause. The worker owns all native resources, including during cancellation.
 */
internal class LocalSpeechCues(
    private val open: () -> LocalCueDecoder,
    private val onCue: (String) -> Unit,
    private val onStatus: (String) -> Unit = {},
) : AutoCloseable {
    constructor(modelDir: File, onCue: (String) -> Unit, onStatus: (String) -> Unit = {}) :
        this({ ParakeetDecoder(modelDir) }, onCue, onStatus)

    private data class Prefix(
        val turn: Long, val revision: Long, val timing: TurnAudioTiming,
        val samples: FloatArray, val at: Long = System.nanoTime(),
    )
    private data class Decoded(val timing: TurnAudioTiming, val text: String)
    @Volatile private var decoded: Decoded? = null
    @Volatile private var settled: TurnAudioTiming? = null

    private val pending = Channel<Prefix>(Channel.CONFLATED)
    private val audio = FloatArray(REALTIME_RATE * 5)
    private var used = 0
    private var audioMs = 0L
    private var started = false
    @Volatile private var closed = false
    @Volatile private var turn = 0L
    @Volatile private var revision = 0L

    private val detector = RealtimeVoiceDetector(
        append = ::append,
        commit = { timing -> settled = timing; used = 0 },
        clear = { used = 0 },
        onSettling = { timing ->
            // Reject clicks. Keep the start of the phrase, so "type ... stop" stays dictation.
            if (timing.speechEndMs - timing.speechStartMs >= 120 && used <= audio.size) {
                pending.trySend(Prefix(turn, revision, timing, audio.copyOf(used)))
            }
        },
        // The local decoder needs the settling callback before a cloud partial exists.
        hasPartialText = { true },
        // Do not join a new instruction to five seconds of discarded dictation.
        config = EndpointingConfig(preRollFrames = 5, settlingSilenceFrames = 4),
        endpointHint = { EndpointHint.CompletePhrase },
        now = { audioMs },
    )

    @Synchronized
    fun start() {
        if (started || closed) return
        started = true
        CoroutineScope(worker).launch {
            try {
                if (closed) return@launch
                open().use { decoder ->
                    if (closed) return@launch
                    decoder.decode(FloatArray(REALTIME_RATE)) // warm up without publishing
                    if (closed) return@launch
                    onStatus("ready")
                    var last: Pair<Long, String>? = null
                    for (prefix in pending) {
                        if (stale(prefix)) continue
                        val text = decoder.decode(prefix.samples).trim()
                        if (text.isEmpty() || stale(prefix)) continue
                        synchronized(this@LocalSpeechCues) {
                            if (!stale(prefix)) decoded = Decoded(prefix.timing, text)
                        }
                        if (stale(prefix) || last == (prefix.turn to text)) continue
                        // Forward the whole prefix, including any quotation, negation or aside.
                        // Only the conversation can decide whether it changes the current task.
                        last = prefix.turn to text
                        onCue(text)
                    }
                }
            } catch (_: Exception) {
                if (!closed) onStatus("unavailable")
            } catch (_: LinkageError) {
                if (!closed) onStatus("unavailable")
            } finally {
                close()
            }
        }
    }

    private fun stale(prefix: Prefix) = closed || turn != prefix.turn || revision != prefix.revision ||
        System.nanoTime() - prefix.at > 1_000_000_000L

    @Synchronized
    fun feed(pcm: ByteArray, rms: Double? = null, capturedMs: Long = audioMs + REALTIME_FRAME_MS) {
        if (!started || closed) return
        if (pcm.size != FRAME_BYTES) return reset()
        audioMs = capturedMs
        detector.capture(pcm, rms ?: frameRms(pcm))
        if (detector.speaking && detector.currentTiming().speechEndMs == 0L) {
            revision++
            settled = null
            decoded = null
        }
    }

    // Both detectors timestamp the same borrowed frames. A pause can split a local
    // cue while the cloud turn continues. Never promote just that prefix or suffix.
    fun transcript(timing: TurnAudioTiming, committed: Boolean): String? =
        decoded?.takeIf { !closed && it.timing == timing && (committed || settled == timing) }?.text

    private fun append(pcm: ByteArray) {
        if (used == 0) turn++
        if (used > audio.size) return
        if (used + pcm.size / 2 > audio.size) {
            // Let the regular transcription finish long turns. Never decode a detached suffix.
            used = audio.size + 1
            return
        }
        for (i in pcm.indices step 2) {
            val sample = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 255)
            audio[used++] = sample / 32768f
        }
    }

    @Synchronized
    fun reset() {
        turn++
        settled = null
        decoded = null
        detector.resetForDiscard()
        used = 0
        pending.tryReceive()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        reset()
        pending.close()
    }

    internal companion object {
        // A rapid Live restart must not load a second model while the old one is still opening.
        val worker = Dispatchers.IO.limitedParallelism(1)
    }
}

internal class ParakeetDecoder(dir: File) : LocalCueDecoder {
    private val recognizer: OfflineRecognizer

    init {
        fun path(name: String): String {
            val file = dir.resolve(name)
            require(file.isFile && file.length() > 0)
            return file.absolutePath
        }
        val model = OfflineModelConfig.builder()
            .setTransducer(
                OfflineTransducerModelConfig.builder()
                    .setEncoder(path("encoder.int8.onnx"))
                    .setDecoder(path("decoder.int8.onnx"))
                    .setJoiner(path("joiner.int8.onnx"))
                    .build(),
            )
            .setTokens(path("tokens.txt"))
            .setProvider("cpu")
            .setNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            .setDebug(false)
            .build()
        recognizer = OfflineRecognizer(
            OfflineRecognizerConfig.builder()
                .setOfflineModelConfig(model)
                .setFeatureConfig(FeatureConfig.builder().setSampleRate(16_000).setFeatureDim(80).build())
                .setDecodingMethod("greedy_search")
                .build(),
        )
    }

    override fun decode(samples: FloatArray): String {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, REALTIME_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}
