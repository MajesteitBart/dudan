package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread

internal interface GeminiAudio : AutoCloseable {
    fun start(capture: (ByteArray) -> Unit, failed: () -> Unit)
    fun play(pcm: ByteArray)
    fun interruptPlayback()
}

/** Suppress quiet 20 ms PCM16-LE frames locally. Gemini's automatic VAD still decides turns. */
internal class GeminiSilenceGate(
    private val emit: (ByteArray) -> Unit,
    private val endStream: () -> Unit,
) {
    private companion object {
        const val PREROLL = 10 // 200 ms
        const val TAIL = 20 // 400 ms
        const val MIN_RMS = 160 // about -46 dBFS
    }

    private val pending = ArrayDeque<ByteArray>(PREROLL)
    private var remaining = 0

    fun capture(pcm: ByteArray) {
        require(pcm.size == 640)
        var energy = 0L
        for (i in pcm.indices step 2) {
            val sample = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)
            energy += sample * sample
        }
        if (energy >= MIN_RMS * MIN_RMS * (pcm.size / 2)) {
            while (pending.isNotEmpty()) emit(pending.removeFirst())
            remaining = TAIL
            emit(pcm)
        } else if (remaining > 0) {
            emit(pcm)
            if (--remaining == 0) endStream()
        } else {
            // Java Sound reuses its capture buffer on the very next read.
            if (pending.size == PREROLL) pending.removeFirst()
            pending.addLast(pcm.copyOf())
        }
    }
}

/** One pair of lines per connection. Never hold the playback lock while waiting for device space. */
internal class GeminiJavaSound(
    private val input: TargetDataLine = AudioSystem.getTargetDataLine(inputFormat),
    private val output: SourceDataLine = AudioSystem.getSourceDataLine(outputFormat),
) : GeminiAudio {
    companion object {
        val inputFormat = AudioFormat(16_000f, 16, 1, true, false)
        val outputFormat = AudioFormat(24_000f, 16, 1, true, false)
        private const val INPUT_BYTES = 640 // 20 ms
        private const val OUTPUT_BYTES = 960
    }

    private data class Chunk(val generation: Long, val data: ByteArray)
    private val stopped = AtomicBoolean()
    private val pending = ArrayBlockingQueue<Chunk>(300)
    private var generation = 0L
    private var reader: Thread? = null
    private var writer: Thread? = null

    override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
        check(!stopped.get())
        output.open(outputFormat, OUTPUT_BYTES * 4)
        input.open(inputFormat, INPUT_BYTES * 8)
        output.start()
        input.start()
        reader = worker("capture", failed) {
            val bytes = ByteArray(INPUT_BYTES)
            while (!stopped.get()) {
                check(input.read(bytes, 0, bytes.size) == bytes.size)
                if (!stopped.get()) capture(bytes)
            }
        }
        writer = worker("playback", failed) {
            while (!stopped.get()) {
                val chunk = pending.take()
                while (!writeIfReady(chunk)) Thread.sleep(4)
            }
        }
    }

    private fun worker(role: String, failed: () -> Unit, run: () -> Unit) =
        thread(name = "Gemini Live $role", isDaemon = true) {
            try {
                run()
            } catch (_: Exception) {
                if (!stopped.get()) failed()
            }
        }

    @Synchronized
    private fun writeIfReady(chunk: Chunk): Boolean {
        if (stopped.get() || generation != chunk.generation) return true
        val bytes = chunk.data
        if (output.available() < bytes.size) return false
        check(output.write(bytes, 0, bytes.size) == bytes.size)
        return true
    }

    @Synchronized
    override fun play(pcm: ByteArray) {
        check(!stopped.get())
        for (start in pcm.indices step OUTPUT_BYTES) {
            val chunk = pcm.copyOfRange(start, minOf(pcm.size, start + OUTPUT_BYTES))
            check(pending.offer(Chunk(generation, chunk)))
        }
    }

    @Synchronized
    override fun interruptPlayback() {
        generation++
        pending.clear()
        output.flush()
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        reader?.interrupt()
        writer?.interrupt()
        pending.clear()
        runCatching { input.close() }
        runCatching { output.flush() }
        runCatching { output.close() }
    }
}
