package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread
import kotlin.math.sqrt

internal const val REALTIME_RATE = 24_000
internal const val REALTIME_FRAME_MS = 20
internal const val FRAME_BYTES = REALTIME_RATE * 2 / (1_000 / REALTIME_FRAME_MS) // 20 ms of mono PCM16-LE (960 bytes)

internal data class TurnAudioTiming(
    val speechStartMs: Long = 0L,
    val speechEndMs: Long = 0L,
)

internal interface RealtimeMicrophone : AutoCloseable {
    fun start(capture: (ByteArray) -> Unit, failed: () -> Unit)
}

internal class RealtimeJavaSound(
    private val input: TargetDataLine = AudioSystem.getTargetDataLine(format),
    private val bufferFrames: Int = 5,
) : RealtimeMicrophone {
    private companion object {
        val format = AudioFormat(REALTIME_RATE.toFloat(), 16, 1, true, false)
    }

    private val stopped = AtomicBoolean()

    override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
        input.open(format, FRAME_BYTES * bufferFrames.coerceAtLeast(2))
        input.start()
        thread(name = "Realtime microphone", isDaemon = true) {
            val frame = ByteArray(FRAME_BYTES)
            try {
                while (!stopped.get()) {
                    var offset = 0
                    while (offset < frame.size && !stopped.get()) {
                        val read = input.read(frame, offset, frame.size - offset)
                        check(read > 0)
                        offset += read
                    }
                    if (!stopped.get() && offset == frame.size) capture(frame)
                }
            } catch (_: Exception) {
                if (!stopped.get()) failed()
            }
        }
    }

    override fun close() {
        if (stopped.compareAndSet(false, true)) input.close()
    }
}

/**
 * Client-side VAD and adaptive endpointer for `gpt-live-transcribe`, which requires manual turn
 * boundaries (`turn_detection: null`). Never commits on close.
 *
 * Key optimizations over fixed-window endpointing:
 * - Fast 40 ms onset on strong speech (60 ms on quiet speech) with single-message coalesced pre-roll.
 * - Early settling notification (~120 ms quiet) so complete phrases surface before commit.
 * - Transcript-aware commit silence (220 ms on terminal punctuation, 280 ms on complete phrase,
 *   360 ms acoustic fallback, 560 ms when partial ends mid-thought/dangling).
 * - Transient click/cough rejection (`clear` instead of `commit` when voiced < 120 ms with zero deltas).
 * - Faster sustained background-noise recovery (6 s with zero deltas vs 60 s hard cap).
 */
internal class RealtimeVoiceDetector(
    private val append: (ByteArray) -> Unit,
    private val commit: (TurnAudioTiming) -> Unit,
    private val clear: (notifyReset: Boolean) -> Unit,
    private val onSettling: ((TurnAudioTiming) -> Unit)?,
    private val onLevel: ((Float) -> Unit)? = null,
    private val endpointHint: () -> EndpointHint = { EndpointHint.None },
    private val hasPartialText: () -> Boolean = { false },
    private val config: EndpointingConfig = EndpointingConfig(),
    private val coalescePreRoll: Boolean = true,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    constructor(
        append: (ByteArray) -> Unit,
        commit: () -> Unit,
        clear: () -> Unit,
        config: EndpointingConfig = EndpointingConfig(),
    ) : this(
        append = append,
        commit = { commit() },
        clear = { clear() },
        onSettling = null,
        config = config,
    )

    private val lead = ArrayDeque<ByteArray>()
    private var noiseRms = 70.0
    private var recentRms = 70.0
    private var voiced = 0
    private var quiet = 0
    private var frames = 0
    private var voicedFrames = 0
    private var speechStartMs = 0L
    private var speechEndMs = 0L
    private var settlingNotified = false

    val speaking: Boolean get() = frames != 0
    val hasUncommittedAudio: Boolean get() = frames != 0

    fun currentTiming(): TurnAudioTiming = TurnAudioTiming(speechStartMs, speechEndMs)

    /** Drops uncommitted state immediately on takeover/cancel while preserving room noise calibration. */
    fun resetForDiscard() {
        lead.clear()
        voiced = 0
        quiet = 0
        frames = 0
        voicedFrames = 0
        speechStartMs = 0L
        speechEndMs = 0L
        settlingNotified = false
    }

    /** Commits buffered speech immediately with zero extra silence wait (e.g. PTT key release). */
    fun commitNow(): Boolean {
        if (!speaking) return false
        val currentNow = now()
        val timing = TurnAudioTiming(
            speechStartMs = speechStartMs,
            speechEndMs = if (speechEndMs > 0L) speechEndMs else currentNow,
        )
        resetTurnCounters()
        commit(timing)
        return true
    }

    /**
     * Re-evaluates settling and adaptive commit immediately when a new transcript delta arrives
     * during trailing silence, avoiding an extra 0–20 ms wait for the next audio frame.
     */
    fun onTranscriptUpdated() {
        if (!speaking || quiet <= 0) return
        val hasPartial = hasPartialText()
        if (voicedFrames < config.minCommitVoicedFrames && !hasPartial) return
        if (!settlingNotified && quiet >= config.settlingSilenceFrames && hasPartial) {
            settlingNotified = true
            onSettling?.invoke(TurnAudioTiming(speechStartMs, speechEndMs))
        }
        if (quiet >= targetSilenceFrames()) {
            val timing = TurnAudioTiming(speechStartMs, speechEndMs)
            resetTurnCounters()
            commit(timing)
        }
    }

    fun capture(frame: ByteArray) {
        require(frame.size == FRAME_BYTES)
        var energy = 0L
        for (i in frame.indices step 2) {
            val sample = (frame[i + 1].toInt() shl 8) or (frame[i].toInt() and 255)
            energy += sample.toLong() * sample.toLong()
        }
        val rms = sqrt(energy.toDouble() / (frame.size / 2))
        recentRms += (rms - recentRms) * 0.05
        onLevel?.let { cb ->
            val normalized = sqrt(((rms / 32_768.0) * 8.5).coerceIn(0.0, 1.0)).toFloat()
            runCatching { cb(normalized) }
        }

        // Let quiet rooms lower the onset threshold. Use hysteresis so softer syllables
        // inside a phrase survive. Only learn the ambient level between utterances.
        val startThreshold = maxOf(70.0, noiseRms * 2.4)
        val strongStartThreshold = maxOf(140.0, noiseRms * 3.5)
        val keepThreshold = maxOf(44.0, noiseRms * 1.5)
        val speech = rms >= if (speaking) keepThreshold else startThreshold

        if (!speaking) {
            if (!speech) {
                noiseRms = (0.95 * noiseRms + 0.05 * rms).coerceAtLeast(16.0)
                voiced = 0
                pushLead(frame, maxSize = config.preRollFrames)
                return
            }
            voiced++
            val neededOnset = if (rms >= strongStartThreshold) config.fastOnsetFrames else config.softOnsetFrames
            if (voiced < neededOnset) {
                // Keep full pre-roll plus in-progress onset frames. Java Sound reuses its buffer.
                pushLead(frame, maxSize = config.preRollFrames + voiced)
                return
            }
            val currentNow = now()
            val onsetLeadMs = (voiced - 1).toLong() * REALTIME_FRAME_MS
            speechStartMs = if (currentNow > onsetLeadMs) currentNow - onsetLeadMs else currentNow
            speechEndMs = 0L
            voicedFrames = voiced
            frames = 1
            quiet = 0
            settlingNotified = false
            voiced = 0
            flushOnsetAudio(frame)
            return
        }

        val hasPartial = hasPartialText()
        // Sustained background noise with zero deltas clears in 6 s instead of 60 s; active
        // speech still keeps a 60 s hard cap so a long turn cannot run unbounded.
        val nextFrames = frames + 1
        if (nextFrames > config.maxUtteranceFrames ||
            (nextFrames > config.noDeltaNoiseClearFrames && !hasPartial)
        ) {
            clear(true)
            noiseRms = recentRms.coerceAtLeast(16.0)
            resetTurnCounters()
            return
        }

        frames = nextFrames
        append(frame)

        if (speech) {
            voicedFrames++
            quiet = 0
            speechEndMs = 0L
            settlingNotified = false
            return
        }

        if (quiet == 0) {
            speechEndMs = now()
        }
        quiet++

        // Short acoustic transients (clicks, knocks, coughs) with no transcript deltas are
        // cleared locally rather than wasting a provider commit or stalling the queue.
        if (voicedFrames < config.minCommitVoicedFrames && !hasPartial) {
            if (quiet >= config.transientClearSilenceFrames) {
                clear(false)
                resetTurnCounters()
            }
            return
        }

        if (!settlingNotified && quiet >= config.settlingSilenceFrames && hasPartial) {
            settlingNotified = true
            onSettling?.invoke(TurnAudioTiming(speechStartMs, speechEndMs))
        }

        if (quiet >= targetSilenceFrames()) {
            val timing = TurnAudioTiming(speechStartMs, speechEndMs)
            resetTurnCounters()
            commit(timing)
        }
    }

    private fun targetSilenceFrames(): Int = when (endpointHint()) {
        EndpointHint.TerminalPunctuation -> config.punctuationCommitSilenceFrames
        EndpointHint.CompletePhrase -> config.completePhraseCommitSilenceFrames
        EndpointHint.Hesitation -> config.hesitationCommitSilenceFrames
        EndpointHint.None -> config.acousticOnlyCommitSilenceFrames
    }

    private fun pushLead(frame: ByteArray, maxSize: Int) {
        while (lead.size >= maxSize) lead.removeFirst()
        lead.addLast(frame.copyOf())
    }

    private fun flushOnsetAudio(currentFrame: ByteArray) {
        if (!coalescePreRoll || lead.isEmpty()) {
            while (lead.isNotEmpty()) append(lead.removeFirst())
            append(currentFrame)
            return
        }
        val totalBytes = (lead.size + 1) * FRAME_BYTES
        val combined = ByteArray(totalBytes)
        var offset = 0
        while (lead.isNotEmpty()) {
            val buffered = lead.removeFirst()
            buffered.copyInto(combined, destinationOffset = offset)
            offset += buffered.size
        }
        currentFrame.copyInto(combined, destinationOffset = offset)
        append(combined)
    }

    private fun resetTurnCounters() {
        frames = 0
        voicedFrames = 0
        quiet = 0
        voiced = 0
        speechStartMs = 0L
        speechEndMs = 0L
        settlingNotified = false
    }
}
