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
) {
    private val lead = ArrayDeque<ByteArray>()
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
        val speech = energy >= 160L * 160 * (frame.size / 2) // about -46 dBFS
        if (!speaking) {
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
        // Never split continuous noise or an unfinished instruction into executable fragments.
        check(++frames <= 3_000)
        append(frame)
        quiet = if (speech) 0 else quiet + 1
        if (quiet == 30) { // 600 ms of silence
            commit()
            frames = 0
            quiet = 0
        }
    }
}
