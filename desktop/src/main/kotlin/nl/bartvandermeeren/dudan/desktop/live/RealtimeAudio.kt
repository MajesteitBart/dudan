package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread
import kotlin.math.sqrt

internal const val REALTIME_RATE = 24_000
internal const val REALTIME_FRAME_MS = 20
internal const val DEFAULT_CAPTURE_FRAMES = 5
internal const val FRAME_BYTES = REALTIME_RATE * 2 / (1_000 / REALTIME_FRAME_MS) // 20 ms of mono PCM16-LE (960 bytes)

/** Unnormalized PCM16 RMS, shared by the independent cloud and local voice detectors. */
internal fun frameRms(frame: ByteArray): Double {
    require(frame.size == FRAME_BYTES)
    var energy = 0L
    for (i in frame.indices step 2) {
        val sample = (frame[i + 1].toInt() shl 8) or (frame[i].toInt() and 255)
        energy += sample.toLong() * sample
    }
    return sqrt(energy.toDouble() / (FRAME_BYTES / 2))
}

internal data class CaptureSpec(
    val format: AudioFormat,
    val decimation: Int,
    val channels: Int,
) {
    fun rawFrameBytes(outputFrameBytes: Int): Int = outputFrameBytes * decimation * channels
}

internal fun downsampleToMonoPcm16(
    raw: ByteArray,
    rawBytes: Int,
    decimation: Int,
    channels: Int,
    out: ByteArray,
): Int {
    val bytesPerOutputSample = decimation * channels * 2
    val outSamples = minOf(rawBytes / bytesPerOutputSample, out.size / 2)
    val sampleCount = decimation * channels
    var inOffset = 0
    var outOffset = 0
    for (i in 0 until outSamples) {
        var sum = 0
        for (k in 0 until sampleCount) {
            val sample = (raw[inOffset + 1].toInt() shl 8) or (raw[inOffset].toInt() and 0xFF)
            sum += sample
            inOffset += 2
        }
        val avg = sum / sampleCount
        out[outOffset] = (avg and 0xFF).toByte()
        out[outOffset + 1] = ((avg shr 8) and 0xFF).toByte()
        outOffset += 2
    }
    return outOffset
}

/**
 * Discovers Windows audio capture devices and resolves a [TargetDataLine] for Dudan Live without
 * changing the OS default microphone. Honors the `DUDAN_LIVE_MIC` environment override when set.
 */
object LiveAudioDevices {
    const val MIC_ENV_VAR = "DUDAN_LIVE_MIC"
    internal const val NOT_FOUND_PREFIX = "Audio input device not found: "

    private val PRIMARY_CAPTURE_NAMES = setOf(
        "primary sound capture driver",
        "primair stuurprogramma voor opnemen van geluid",
    )

    internal data class MixerCandidate<T>(
        val name: String,
        val supportsFormat: Boolean,
        val value: T,
    )

    internal fun effectiveDeviceName(
        preferredDevice: String,
        envOverride: String? = System.getenv(MIC_ENV_VAR),
    ): String = envOverride?.trim()?.takeIf { it.isNotEmpty() } ?: preferredDevice.trim()

    internal fun isPortMixer(name: String, description: String): Boolean =
        name.startsWith("Port ", ignoreCase = true) ||
            description.contains("Port Mixer", ignoreCase = true)

    internal fun filterDisplayDeviceNames(names: Iterable<String>): List<String> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        for (raw in names) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            val key = clean.lowercase()
            if (key in PRIMARY_CAPTURE_NAMES) continue
            if (seen.add(key)) result.add(clean)
        }
        return result
    }

    internal fun <T> selectMixer(
        candidates: List<MixerCandidate<T>>,
        effectiveDevice: String,
    ): T? {
        val query = effectiveDevice.trim()
        if (query.isEmpty()) return null
        val exact = candidates.filter { it.name.equals(query, ignoreCase = true) }
        if (exact.isNotEmpty()) {
            return (exact.firstOrNull { it.supportsFormat } ?: exact.first()).value
        }
        val partial = candidates.filter { it.name.contains(query, ignoreCase = true) }
        if (partial.isNotEmpty()) {
            return (partial.firstOrNull { it.supportsFormat } ?: partial.first()).value
        }
        return null
    }

    private fun isCaptureMixer(info: Mixer.Info, mixer: Mixer): Boolean {
        if (isPortMixer(info.name, info.description)) return false
        return mixer.targetLineInfo.any { lineInfo ->
            lineInfo is DataLine.Info && TargetDataLine::class.java.isAssignableFrom(lineInfo.lineClass)
        }
    }

    /** Returns deduplicated non-Port audio input device names currently available in Java Sound. */
    fun listInputDevices(): List<String> = runCatching {
        val names = AudioSystem.getMixerInfo().mapNotNull { info ->
            val mixer = runCatching { AudioSystem.getMixer(info) }.getOrNull() ?: return@mapNotNull null
            if (!isCaptureMixer(info, mixer)) return@mapNotNull null
            info.name
        }
        filterDisplayDeviceNames(names)
    }.getOrDefault(emptyList())

    /**
     * Resolves a [TargetDataLine] for [format] using `DUDAN_LIVE_MIC` (if set) or [preferredDevice].
     * When both are blank, falls back to [AudioSystem.getTargetDataLine].
     */
    fun resolveTargetDataLine(preferredDevice: String, format: AudioFormat): TargetDataLine {
        val effective = effectiveDeviceName(preferredDevice)
        if (effective.isEmpty()) {
            return AudioSystem.getTargetDataLine(format)
        }
        val lineInfo = DataLine.Info(TargetDataLine::class.java, format)
        val candidates = AudioSystem.getMixerInfo().mapNotNull { info ->
            val mixer = runCatching { AudioSystem.getMixer(info) }.getOrNull() ?: return@mapNotNull null
            if (!isCaptureMixer(info, mixer)) return@mapNotNull null
            MixerCandidate(
                name = info.name.trim(),
                supportsFormat = runCatching { mixer.isLineSupported(lineInfo) }.getOrDefault(false),
                value = mixer,
            )
        }
        val matched = selectMixer(candidates, effective)
            ?: throw IllegalArgumentException("$NOT_FOUND_PREFIX$effective")
        return matched.getLine(lineInfo) as TargetDataLine
    }
}

internal data class TurnAudioTiming(
    val speechStartMs: Long = 0L,
    val speechEndMs: Long = 0L,
)

internal interface RealtimeMicrophone : AutoCloseable {
    fun start(capture: (ByteArray) -> Unit, failed: () -> Unit)
}

internal class RealtimeJavaSound private constructor(
    private val lineOpener: (AudioFormat, Int) -> TargetDataLine,
    private val bufferFrames: Int,
    private val preSuppliedLine: TargetDataLine?,
) : RealtimeMicrophone {
    constructor(
        preferredDevice: String = "",
        bufferFrames: Int = DEFAULT_CAPTURE_FRAMES,
    ) : this(
        lineOpener = { format, bufferBytes ->
            val line = LiveAudioDevices.resolveTargetDataLine(preferredDevice, format)
            try {
                line.open(format, bufferBytes)
                line
            } catch (err: Throwable) {
                try {
                    line.close()
                } catch (_: Throwable) {
                }
                throw err
            }
        },
        bufferFrames = bufferFrames,
        preSuppliedLine = null,
    )

    constructor(
        input: TargetDataLine,
        bufferFrames: Int = DEFAULT_CAPTURE_FRAMES,
    ) : this(
        lineOpener = { format, bufferBytes ->
            input.open(format, bufferBytes)
            input
        },
        bufferFrames = bufferFrames,
        preSuppliedLine = input,
    )

    private companion object {
        val CAPTURE_SPECS = listOf(
            CaptureSpec(AudioFormat(REALTIME_RATE.toFloat(), 16, 1, true, false), decimation = 1, channels = 1),
            CaptureSpec(AudioFormat((REALTIME_RATE * 2).toFloat(), 16, 1, true, false), decimation = 2, channels = 1),
            CaptureSpec(AudioFormat((REALTIME_RATE * 2).toFloat(), 16, 2, true, false), decimation = 2, channels = 2),
            CaptureSpec(AudioFormat(REALTIME_RATE.toFloat(), 16, 2, true, false), decimation = 1, channels = 2),
        )
    }

    private val stopped = AtomicBoolean()
    private val lineLock = Any()
    private var activeLine: TargetDataLine? = null

    private fun openCaptureLine(): Pair<TargetDataLine, CaptureSpec> {
        var lastFailure: Exception? = null
        val frameCount = bufferFrames.coerceAtLeast(2)
        for (spec in CAPTURE_SPECS) {
            val bufferBytes = spec.rawFrameBytes(FRAME_BYTES) * frameCount
            try {
                return lineOpener(spec.format, bufferBytes) to spec
            } catch (err: Exception) {
                lastFailure = err
                if (err is IllegalArgumentException && err.message?.startsWith(LiveAudioDevices.NOT_FOUND_PREFIX) == true) {
                    throw err
                }
            }
        }
        throw lastFailure ?: LineUnavailableException("No supported capture format available for 24 kHz mono")
    }

    override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
        val (line, spec) = openCaptureLine()
        synchronized(lineLock) {
            if (stopped.get()) {
                runCatching { line.close() }
                return
            }
            activeLine = line
        }
        line.start()
        thread(name = "Realtime microphone", isDaemon = true) {
            val needsConversion = spec.decimation != 1 || spec.channels != 1
            val raw = if (needsConversion) ByteArray(spec.rawFrameBytes(FRAME_BYTES)) else ByteArray(FRAME_BYTES)
            val frame = if (needsConversion) ByteArray(FRAME_BYTES) else raw
            try {
                while (!stopped.get()) {
                    var offset = 0
                    while (offset < raw.size && !stopped.get()) {
                        val read = line.read(raw, offset, raw.size - offset)
                        check(read > 0)
                        offset += read
                    }
                    if (!stopped.get() && offset == raw.size) {
                        if (needsConversion) {
                            downsampleToMonoPcm16(
                                raw = raw,
                                rawBytes = raw.size,
                                decimation = spec.decimation,
                                channels = spec.channels,
                                out = frame,
                            )
                        }
                        capture(frame)
                    }
                }
            } catch (_: Exception) {
                if (!stopped.get()) failed()
            }
        }
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        val toClose = synchronized(lineLock) {
            val current = activeLine ?: preSuppliedLine
            activeLine = null
            current
        }
        toClose?.close()
    }
}

/**
 * Client-side VAD and adaptive endpointer for `gpt-live-transcribe`, which requires manual turn
 * boundaries (`turn_detection: null`). Never commits on close.
 *
 * Key optimizations over fixed-window endpointing:
 * - Fast 40 ms onset on strong speech (60 ms on quiet speech) with single-message coalesced pre-roll.
 * - Early settling notification (~120 ms quiet) so complete phrases surface before commit.
 * - Stable transcript tails can shorten the 220/280 ms punctuation/phrase waits by up to 60 ms.
 *   Keep the longer acoustic and hesitation windows for missing or incomplete words.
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
    private val stableEndpoint: () -> Boolean = { false },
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
    private var longestPause = 0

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
        longestPause = 0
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

    fun capture(frame: ByteArray, rms: Double = frameRms(frame), capturedMs: Long = now()) {
        require(frame.size == FRAME_BYTES)
        recentRms += (rms - recentRms) * 0.05
        onLevel?.let { cb ->
            val normalized = sqrt(((rms / 32_768.0) * 8.5).coerceIn(0.0, 1.0)).toFloat()
            runCatching { cb(normalized) }
        }

        // Let quiet rooms lower the onset threshold. Use hysteresis so softer syllables
        // inside a phrase survive. Only learn the ambient level between utterances.
        val startThreshold = maxOf(42.0, noiseRms * 2.0)
        val strongStartThreshold = maxOf(110.0, noiseRms * 3.0)
        val keepThreshold = maxOf(30.0, noiseRms * 1.4)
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
            val onsetLeadMs = (voiced - 1).toLong() * REALTIME_FRAME_MS
            speechStartMs = if (capturedMs > onsetLeadMs) capturedMs - onsetLeadMs else capturedMs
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
            longestPause = maxOf(longestPause, quiet)
            quiet = 0
            speechEndMs = 0L
            settlingNotified = false
            return
        }

        if (quiet == 0) {
            speechEndMs = capturedMs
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

    private fun targetSilenceFrames(): Int {
        val target = when (endpointHint()) {
            EndpointHint.TerminalPunctuation -> config.punctuationCommitSilenceFrames
            EndpointHint.CompletePhrase -> config.completePhraseCommitSilenceFrames
            EndpointHint.Hesitation -> return config.hesitationCommitSilenceFrames
            EndpointHint.None -> return config.acousticOnlyCommitSilenceFrames
        }
        if (!stableEndpoint()) return target
        // Avoid learning a short endpoint from speech that already contains longer pauses.
        val minimum = maxOf(config.settlingSilenceFrames + 2, longestPause + 2)
        return (target - config.stableReductionFrames).coerceIn(minOf(minimum, target), target)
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
        longestPause = 0
        frames = 0
        voicedFrames = 0
        quiet = 0
        voiced = 0
        speechStartMs = 0L
        speechEndMs = 0L
        settlingNotified = false
    }
}
