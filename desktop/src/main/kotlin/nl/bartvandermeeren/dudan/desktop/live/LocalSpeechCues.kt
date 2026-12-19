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
private val countSeparators = Regex("""[,.!]?\s+""")
private val firstCount = Regex(
    """(?:(?:actually|(?:no )?(?:wait|hold on)|(?:nee )?wacht(?: even)?) )?""" +
        """(?:(?:show(?: me)?|take|keep|toon|neem|pak|houd?) )?(?:(?:just|only|alleen) )?""" +
        """(?:(?:the )?first|(?:de )?eerste) ([a-zé]+|[1-9]|1[0-2])""",
)

/** An absolute limit on the first results. Never infer one from a number embedded in dictation. */
internal fun liveCountChange(text: String): Int? {
    val phrase = text.lowercase().trim().trimEnd('.', '!').replace(countSeparators, " ")
    val number = firstCount.matchEntire(phrase)?.groupValues?.get(1) ?: return null
    return countWords[number] ?: number.toIntOrNull()
}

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

    private data class Prefix(val turn: Long, val samples: FloatArray, val at: Long = System.nanoTime())

    private val pending = Channel<Prefix>(Channel.CONFLATED)
    private val audio = FloatArray(REALTIME_RATE * 5)
    private var used = 0
    private var audioMs = 0L
    private var started = false
    @Volatile private var closed = false
    @Volatile private var turn = 0L
    @Volatile private var completed = -1L

    private val detector = RealtimeVoiceDetector(
        append = ::append,
        commit = { used = 0 },
        clear = { used = 0 },
        onSettling = { timing ->
            // Reject clicks. Keep the start of the phrase, so "type ... stop" stays dictation.
            if (timing.speechEndMs - timing.speechStartMs >= 120 && used <= audio.size && completed != turn) {
                pending.trySend(Prefix(turn, audio.copyOf(used)))
            }
        },
        // The local decoder needs the settling callback before a cloud partial exists.
        hasPartialText = { true },
        // This recognizer never sends a transcript. Do not join the next instruction to
        // five seconds of discarded dictation just because it starts within 720 ms.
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
                    var held = -1L
                    for (prefix in pending) {
                        if (stale(prefix)) continue
                        val text = decoder.decode(prefix.samples).trim()
                        if (stale(prefix)) continue
                        when {
                            liveCountChange(text) != null || BilingualClauseAnalyzer.isHardStop(text) ->
                                completed = prefix.turn
                            held != prefix.turn && BilingualClauseAnalyzer.isInterruptionCue(text) ->
                                held = prefix.turn // a later pause may contain the count
                            else -> continue
                        }
                        if (!closed && turn == prefix.turn) onCue(text)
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

    private fun stale(prefix: Prefix) = closed || turn != prefix.turn || completed == prefix.turn ||
        System.nanoTime() - prefix.at > 1_000_000_000L

    @Synchronized
    fun feed(pcm: ByteArray) {
        if (!started || closed) return
        if (pcm.size != FRAME_BYTES) return reset()
        audioMs += REALTIME_FRAME_MS
        detector.capture(pcm)
    }

    private fun append(pcm: ByteArray) {
        if (used == 0) turn++
        if (completed == turn || used > audio.size) return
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
