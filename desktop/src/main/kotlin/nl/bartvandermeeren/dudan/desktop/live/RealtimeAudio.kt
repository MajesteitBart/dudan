package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread

internal const val REALTIME_RATE = 24_000
private const val FRAME_BYTES = REALTIME_RATE * 2 / 50 // 20 ms of mono PCM16-LE

internal interface RealtimeMicrophone : AutoCloseable {
    fun start(capture: (ByteArray) -> Unit, failed: () -> Unit)
}

internal class RealtimeJavaSound(
    private val input: TargetDataLine = AudioSystem.getTargetDataLine(format),
) : RealtimeMicrophone {
    private companion object {
        val format = AudioFormat(REALTIME_RATE.toFloat(), 16, 1, true, false)
    }

    private val stopped = AtomicBoolean()

    override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
        input.open(format, FRAME_BYTES * 10)
        input.start()
        thread(name = "Realtime microphone", isDaemon = true) {
            val frame = ByteArray(FRAME_BYTES)
            try {
                while (!stopped.get()) {
                    check(input.read(frame, 0, frame.size) == frame.size)
                    if (!stopped.get()) capture(frame)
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

/** gpt-live-transcribe requires client-side turn boundaries. Never commit on stop. */
internal class RealtimeVoiceDetector(
    private val append: (ByteArray) -> Unit,
    private val commit: () -> Unit,
    private val clear: () -> Unit,
) {
    private val lead = ArrayDeque<ByteArray>()
    private var noiseRms = 70.0
    private var recentRms = 70.0
    private var voiced = 0
    private var quiet = 0
    private var frames = 0
    val speaking get() = frames != 0

    fun capture(frame: ByteArray) {
        require(frame.size == FRAME_BYTES)
        var energy = 0L
        for (i in frame.indices step 2) {
            val sample = (frame[i + 1].toInt() shl 8) or (frame[i].toInt() and 255)
            energy += sample * sample
        }
        // Let quiet rooms lower the onset threshold. Use hysteresis so softer syllables
        // inside a phrase survive. Only learn the ambient level between utterances.
        val rms = kotlin.math.sqrt(energy.toDouble() / (frame.size / 2))
        recentRms += (rms - recentRms) * 0.05
        val threshold = if (speaking) maxOf(44.0, noiseRms * 1.5) else maxOf(70.0, noiseRms * 2.4)
        val speech = rms >= threshold
        if (!speaking) {
            if (!speech) noiseRms = (0.95 * noiseRms + 0.05 * rms).coerceAtLeast(16.0)
            voiced = if (speech) voiced + 1 else 0
            if (voiced < 3) {
                // Keep 200 ms of onset, including quiet consonants. Java Sound reuses its buffer.
                if (lead.size == 10) lead.removeFirst()
                lead.addLast(frame.copyOf())
                return
            }
            while (lead.isNotEmpty()) append(lead.removeFirst())
            voiced = 0
        }
        // A minute with no boundary is often a new background source. Drop the
        // unfinished audio, learn its level and keep the same transcription session.
        if (++frames > 3_000) {
            clear()
            noiseRms = recentRms.coerceAtLeast(16.0)
            frames = 0
            quiet = 0
            return
        }
        append(frame)
        quiet = if (speech) 0 else quiet + 1
        if (quiet == 30) { // 600 ms of silence
            commit()
            frames = 0
            quiet = 0
        }
    }
}
