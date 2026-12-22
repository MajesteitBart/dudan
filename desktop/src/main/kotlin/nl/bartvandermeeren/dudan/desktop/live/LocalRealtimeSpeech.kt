package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The offline speech model of an installed app. Live Test ships it inside the app. dudan's installer empties
 * its own folder on every update, so there the model sits with the other voices.
 */
internal fun speechModelDir(executable: File, voices: File): File? =
    listOf(File(executable.parentFile, "app/live-asr"), File(voices, "live-asr")).firstOrNull { it.isDirectory }

/** Single-use, offline transcription. Only an explicit app switch may be previewed. */
internal class LocalRealtimeSpeech(
    private val open: () -> LocalCueDecoder,
    private val microphone: RealtimeMicrophone,
    private val onEvent: (SpeechEvent) -> Unit,
    private val onStage: (String) -> Unit = {},
) : RealtimeSpeech {
    constructor(
        modelDir: File,
        microphoneDevice: String,
        onEvent: (SpeechEvent) -> Unit,
        onStage: (String) -> Unit = {},
    ) : this({ ParakeetDecoder(modelDir) }, RealtimeJavaSound(microphoneDevice), onEvent, onStage)

    private data class Request(
        val generation: Long,
        val revision: Long,
        val pcm: ByteArray,
        val turn: Long,
        val timing: SpeechTiming? = null, // No timing until commit.
        val prefixOnly: Boolean = false,
    )

    private val pending = Channel<Request>(4)
    private val audio = ByteArrayOutputStream()
    private var generation = 0L
    private var revision = 0L
    private var captureTurn = 0L
    private var sequence = 0L
    private var previewed = false
    private var quiet = 0
    private var probeQueued = false
    private var started = false
    private var firstFrame = true
    @Volatile private var closed = false
    @Volatile private var level: ((Float) -> Unit)? = null

    private val detector = RealtimeVoiceDetector(
        append = { audio.write(it) }, // Java Sound reuses the frame on the next read.
        commit = { turn ->
            val timing = SpeechTiming(turn.speechStartMs, turn.speechEndMs, now())
            val request = Request(generation, revision, audio.toByteArray(), captureTurn++, timing)
            audio.reset()
            if (pending.trySend(request).isSuccess) stage("Committed") else fail(SpeechFailure.Backpressure)
        },
        clear = { overflow ->
            audio.reset()
            // Never interpret a detached suffix as a new command after a buffer overflow.
            if (overflow) fail(SpeechFailure.Backpressure)
        },
        onSettling = null,
        onLevel = { level?.invoke(it) },
        config = EndpointingConfig(
            // Lists of numbers need room for comma pauses. Offline recognition has no deltas
            // during speech, so the usual six-second noise cutoff would lose long instructions.
            acousticOnlyCommitSilenceFrames = 45,
            noDeltaNoiseClearFrames = 1_500,
            maxUtteranceFrames = 1_500,
        ),
    )

    @Synchronized
    override fun start() {
        if (started || closed) return
        started = true
        CoroutineScope(LocalSpeechCues.worker).launch {
            try {
                if (closed) return@launch
                // Keep the first request while loading the model. The microphone owns its
                // capture thread and the bounded queue stores only complete turns and probes.
                stage("OpeningMicrophone")
                try {
                    microphone.start(::capture) { fail(SpeechFailure.Microphone) }
                } catch (_: Exception) {
                    return@launch fail(SpeechFailure.Microphone)
                }
                synchronized(this@LocalRealtimeSpeech) {
                    if (closed) return@launch
                    stage("Listening")
                    onEvent(SpeechEvent.Ready)
                }
                if (closed) return@launch
                stage("OpeningModel")
                open().use { decoder ->
                    if (closed) return@launch
                    stage("ModelReady")
                    transcribe(decoder)
                }
            } catch (_: Exception) {
                fail(SpeechFailure.Provider)
            } catch (_: LinkageError) {
                fail(SpeechFailure.Provider)
            } finally {
                close()
            }
        }
    }

    @Synchronized
    private fun capture(frame: ByteArray) {
        if (closed) return
        if (firstFrame) {
            firstFrame = false
            stage("FirstFrame")
        }
        detector.capture(frame)
        if (!detector.speaking) return
        if (detector.currentTiming().speechEndMs == 0L) {
            revision++
            quiet = 0
        } else {
            // Decode during the endpoint wait. Long requests often have short comma pauses.
            // More speech invalidates the cached text before it can become a final instruction.
            val probeAt = if (audio.size() <= 2 * REALTIME_RATE * 3) 10 else 20
            if (++quiet == probeAt && !probeQueued) {
                probeQueued = pending.trySend(Request(generation, revision, audio.toByteArray(), captureTurn)).isSuccess
            }
        }
    }

    @Synchronized
    private fun prepare(request: Request): Request? {
        if (closed || generation != request.generation) return null
        if (request.timing != null) return request
        probeQueued = false
        if (request.revision == revision) return request
        // Model startup can outlast the first pause. Re-read the current utterance
        // instead of acting on stale audio. This snapshot can never become a final.
        if (request.turn != captureTurn || previewed || !detector.speaking) return null
        return request.copy(revision = revision, pcm = audio.toByteArray(), prefixOnly = true)
    }

    private suspend fun transcribe(decoder: LocalCueDecoder) {
        var cachedRevision = -1L
        var cachedText = ""
        for (queued in pending) {
            val request = prepare(queued) ?: continue
            // Silence alone does not require decoding the same short instruction twice.
            if (cachedRevision != request.revision) {
                val pcm = request.pcm
                val samples = FloatArray(pcm.size / 2) { i ->
                    val sample = (pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 255)
                    sample / 32768f
                }
                cachedText = decoder.decode(samples).trim()
                cachedRevision = if (request.prefixOnly) -1L else request.revision
            }
            val focus = if (request.prefixOnly) {
                // The analyzer returns the longest complete prefix. Later commas in a
                // list must not obscure the first, independent window switch.
                BilingualClauseAnalyzer.analyze(cachedText, isSettling = false).earlyActionableClause
                    ?.let { LocalCommandGrammar.leadingClause(it) ?: it }
            } else cachedText
            synchronized(this) {
                if (closed || generation != request.generation) return@synchronized
                if (request.timing == null) {
                    if (captureTurn != request.turn || !detector.speaking) return@synchronized
                    if (!request.prefixOnly && revision != request.revision) return@synchronized
                    if (!request.prefixOnly && BilingualClauseAnalyzer.isHardStop(cachedText)) {
                        detector.commitNow()
                    } else if (!previewed && focus != null && LocalCommandGrammar.localFocusTarget(focus) != null) {
                        previewed = true
                        val turn = sequence + 1
                        val audio = detector.currentTiming()
                        onEvent(SpeechEvent.Partial(
                            cachedText, "local-$turn", stableText = focus, stableClause = focus,
                            turnSeq = turn, revision = 1, isSettling = !request.prefixOnly, earlyActionableClause = focus,
                            timing = SpeechTiming(audio.speechStartMs, audio.speechEndMs, emittedMs = now()),
                        ))
                    }
                } else if (cachedText.isNotEmpty() || previewed) {
                    previewed = false
                    sequence++
                    val timing = request.timing.copy(emittedMs = now())
                    onEvent(SpeechEvent.Final(cachedText, "local-$sequence", sequence, timing))
                }
            }
        }
    }

    @Synchronized
    override fun discardPending() {
        generation++
        if (previewed) sequence++
        previewed = false
        probeQueued = false
        detector.resetForDiscard()
        audio.reset()
        while (pending.tryReceive().isSuccess) Unit
    }

    @Synchronized
    override fun commitNow() {
        if (!closed) detector.commitNow()
    }

    override fun setAudioLevelListener(listener: ((Float) -> Unit)?) {
        level = listener
    }

    @Synchronized
    private fun fail(reason: SpeechFailure) {
        if (closed) return
        close()
        onEvent(SpeechEvent.Error("Local transcription stopped.", reason))
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        level = null
        discardPending()
        pending.close()
        // Stop capture without blocking the caller on the driver or an in-flight native decode.
        CoroutineScope(Dispatchers.IO).launch { runCatching { microphone.close() } }
    }

    private fun stage(name: String) {
        runCatching { onStage(name) }
    }

    private fun now() = System.nanoTime() / 1_000_000L
}
