package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Single-use offline transcription. The conversation decides what may be previewed. */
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
    private var clauses = SpeechClauseTracker()
    private var partialRevision = 0
    private var localHint = EndpointHint.None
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
            localHint = EndpointHint.None
            if (pending.trySend(request).isSuccess) stage("Committed") else fail(SpeechFailure.Backpressure)
        },
        clear = { overflow ->
            audio.reset()
            // Never interpret a detached suffix as a new command after a buffer overflow.
            if (overflow) fail(SpeechFailure.Backpressure)
        },
        onSettling = null,
        endpointHint = { localHint },
        onLevel = { level?.invoke(it) },
        config = EndpointingConfig(
            // Lists of numbers need room for comma pauses. Offline recognition has no deltas
            // during speech, so the usual six-second noise cutoff would lose long instructions.
            acousticOnlyCommitSilenceFrames = 36,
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
            localHint = EndpointHint.None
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
        if (request.turn != captureTurn || partialRevision != 0 || !detector.speaking) return null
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
            val analysis = BilingualClauseAnalyzer.analyze(cachedText, isSettling = !request.prefixOnly)
            synchronized(this) {
                if (closed || generation != request.generation) return@synchronized
                if (request.timing == null) {
                    if (captureTurn != request.turn || !detector.speaking) return@synchronized
                    if (revision != request.revision) return@synchronized
                    if (!request.prefixOnly && request.pcm.size <= REALTIME_RATE * 2 * 3 &&
                        cachedText.none { it in ",;:" }
                    ) {
                        localHint = analysis.endpointHint
                        detector.onTranscriptUpdated()
                        // If decoding outlasted the pause, let the queued final reconcile the
                        // previous proposal. Do not consume a retraction without delivering it.
                        if (!detector.speaking) return@synchronized
                    }
                    val turn = sequence + 1
                    val time = now()
                    val prefix = analysis.stableClause
                    val change = clauses.observe(cachedText, prefix, time) ?: clauses.propose(
                        "local-$turn", turn, partialRevision + 1, cachedText, time, prefix,
                    )
                    if (change != null) {
                        val timing = detector.currentTiming()
                        onEvent(SpeechEvent.Partial(
                            cachedText, "local-$turn", stableText = analysis.stableText,
                            stableClause = change.takeIf { it.state == SpeechClause.State.Provisional }?.text.orEmpty(),
                            turnSeq = turn, revision = ++partialRevision, isSettling = !request.prefixOnly,
                            timing = SpeechTiming(timing.speechStartMs, timing.speechEndMs, emittedMs = time),
                            clauseUpdate = change,
                        ))
                    }
                } else {
                    if (cachedText.isNotEmpty() || partialRevision > 0) {
                        sequence++
                        val timing = request.timing.copy(emittedMs = now())
                        val update = if (partialRevision > 0) clauses.resolve(cachedText) else null
                        onEvent(SpeechEvent.Final(cachedText, "local-$sequence", sequence, timing, update))
                    }
                    partialRevision = 0
                    clauses = SpeechClauseTracker()
                }
            }
        }
    }

    @Synchronized
    override fun discardPending() {
        generation++
        if (partialRevision > 0) sequence++
        partialRevision = 0
        clauses = SpeechClauseTracker()
        localHint = EndpointHint.None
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
