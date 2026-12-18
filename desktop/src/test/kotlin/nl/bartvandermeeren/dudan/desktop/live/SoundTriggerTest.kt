package nl.bartvandermeeren.dudan.desktop.live

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class SoundTriggerTest {
    @Test fun isolatedTransientsVersusSpeechAndKeystrokes() {
        var missed = 0
        var speech = 0
        var keys = 0
        repeat(100) { seed ->
            val rng = Random(seed)
            val peak = rng.nextDouble(0.35, 0.88)
            val decay = rng.nextDouble(0.0016, 0.0040)
            val pitch = rng.nextDouble(90.0, 330.0)
            val resonance = rng.nextDouble(850.0, 6000.0)
            val gap = rng.nextDouble(0.015, 0.039)
            val offset = rng.nextInt(480)
            val snap = waveform(seed, offset) { t, noise -> peak * exp(-t / decay) * noise }
            if (count(snap) != 1) missed++
            val voice = waveform(seed, offset) { t, noise ->
                val voiced = sin(2 * PI * pitch * t) + 0.3 * sin(6 * PI * pitch * t)
                peak * (if (seed % 2 == 0) 0.68 * voiced else noise) * exp(-t / 0.052)
            }
            speech += count(voice)
            val keyboard = waveform(seed, offset) { t, noise ->
                fun key(s: Double) = if (s < 0) 0.0 else exp(-s / decay) *
                    (if (seed % 2 == 0) sin(2 * PI * resonance * s) else noise)
                peak * (key(t) + (if (seed % 2 == 0) 0.0 else 0.7 * key(t - gap)))
            }
            keys += count(keyboard)
        }
        println("Synthetic: missed=$missed/100 speech=$speech/100 keyboard=$keys/100")
        assertEquals(0, missed)
        assertEquals(0, speech)
        assertEquals(0, keys)
    }

    @Test fun sensitivityAndRefractoryPeriod() {
        val soft = snapWaveform(0.18)
        assertEquals(0, count(soft))
        assertEquals(1, count(soft, SnapSensitivity.Soft))
        val normal = snapWaveform(0.35)
        assertEquals(0, count(normal, SnapSensitivity.Loud))
        assertEquals(1, count(normal + normal))
        assertEquals(2, count(normal + ByteArray(24000) + normal))
        assertEquals(0, count(waveform(0, 0) { t, _ -> if (t == 0.0) 1.0 else 0.0 }))
    }

    private fun count(bytes: ByteArray, sensitivity: SnapSensitivity = SnapSensitivity.Normal): Int {
        val detector = SoundTrigger(sensitivity)
        return (bytes.indices step FRAME_BYTES).count {
            detector.feed(bytes.copyOfRange(it, minOf(it + FRAME_BYTES, bytes.size)))
        }
    }
}

internal fun snapWaveform(level: Double = 0.7) =
    waveform(42, 470) { t, noise -> level * noise * exp(-t / 0.003) }

private fun waveform(seed: Int, offset: Int, sample: (Double, Double) -> Double): ByteArray {
    val rng = Random(seed)
    val bytes = ByteArray(10 * FRAME_BYTES)
    for (i in 0 until bytes.size / 2) {
        val t = (i - 1440 - offset) / 24000.0
        val signal = if (t < 0) 0.0 else sample(t, rng.nextDouble(-1.0, 1.0))
        val pcm = ((signal + rng.nextDouble(-0.006, 0.006)) * 32767).toInt().coerceIn(-32768, 32767)
        bytes[i * 2] = pcm.toByte()
        bytes[i * 2 + 1] = (pcm shr 8).toByte()
    }
    return bytes
}
