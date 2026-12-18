package nl.bartvandermeeren.dudan.desktop.live

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

enum class SnapSensitivity(internal val minimumPeak: Double) {
    Soft(0.10), Normal(0.20), Loud(0.38),
}

/**
 * A short, broadband attack between two quiet intervals. The input is borrowed 24 kHz
 * mono PCM16 LE. Keep only the candidate's first 12 ms for a periodicity check.
 * No recording, speech recognition or input dispatch on the microphone thread.
 */
internal class SoundTrigger(private val sensitivity: SnapSensitivity = SnapSensitivity.Normal) {
    private val attack = DoubleArray(288)
    private var count = 0
    private var quiet = 0
    private var cooldown = 0
    private var peak = 0.0
    private var tailPeak = 0.0
    private var floor = 0.002

    fun feed(pcm: ByteArray): Boolean {
        var detected = false
        for (i in 0 until pcm.size - 1 step 2) {
            val sample = ((pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)) / 32768.0
            val level = abs(sample)
            if (count == 0) {
                if (cooldown > 0) cooldown--
                if (cooldown == 0 && quiet >= 720 && level >= max(sensitivity.minimumPeak, 12 * floor)) {
                    peak = level
                    tailPeak = 0.0
                    quiet = 0
                } else {
                    // Allow a sub-millisecond rise before the peak crosses the threshold.
                    if (level < max(0.035, 5 * floor)) quiet = (quiet + 1).coerceAtMost(744)
                    else quiet = (quiet - 2).coerceAtLeast(0)
                    floor += (level - floor) / 2400
                    continue
                }
            }
            if (count < attack.size) {
                attack[count] = sample
                peak = max(peak, level)
            } else {
                tailPeak = max(tailPeak, level)
            }
            if (++count == 1152) { // 48 ms, including 36 ms for a second strike or ringing
                count = 0
                if (tailPeak < peak * 0.14 && isBroadbandPulse()) {
                    detected = true
                    cooldown = 8400
                }
            }
        }
        return detected
    }

    private fun isBroadbandPulse(): Boolean {
        var energy = 0.0
        var slope = 0.0
        var late = 0.0
        for (i in attack.indices) {
            val square = attack[i] * attack[i]
            energy += square
            if (i >= 144) late += square
            if (i > 0) {
                val difference = attack[i] - attack[i - 1]
                slope += difference * difference
            }
        }
        // Reject isolated digital spikes, sustained fricatives, vowels and tonal key clicks.
        if (energy < 5 * peak * peak || late > energy * 0.23 || slope < energy * 0.7) return false
        for (lag in 3..48) {
            var correlation = 0.0
            var left = 0.0
            var right = 0.0
            for (i in lag until attack.size) {
                correlation += attack[i] * attack[i - lag]
                left += attack[i] * attack[i]
                right += attack[i - lag] * attack[i - lag]
            }
            if (abs(correlation) > 0.55 * sqrt(left * right)) return false
        }
        return true
    }
}
