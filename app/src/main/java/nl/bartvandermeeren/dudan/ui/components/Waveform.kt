package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** The microphone drives the bars. A travelling pulse shows processing or playback. */
@Composable
fun VoiceWaveform(
    level: Float,
    modifier: Modifier = Modifier,
    bars: Int = 7,
    color: Color = if (LocalDark.current) LocalAccent.current.color else LocalAccent.current.soft,
    paused: Boolean = false,
    pulsing: Boolean = false,
) {
    val energy by animateFloatAsState(level.coerceIn(0f, 1f), tween(100), label = "voice level")
    val pulse = if (pulsing && !paused) {
        rememberInfiniteTransition(label = "reply").animateFloat(
            initialValue = 0f, targetValue = (2 * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing)),
            label = "reply pulse",
        )
    } else null
    val quiet = Palette.TextSecondary
    val highlight = Palette.TextPrimary
    val count = bars.coerceAtLeast(1)
    Canvas(modifier.fillMaxWidth().height(40.dp)) {
        val step = minOf(size.width / count, 16.dp.toPx())
        val stroke = minOf(step * 0.57f, size.height / 4f)
        repeat(count) { index ->
            val x = center.x + step * (index - (count - 1) / 2f)
            val signal = pulse?.let { 0.48f + 0.44f * sin(it.value - index * 0.88f) } ?: energy
            val height = if (paused) 0f else {
                val peak = peaks[index % peaks.size]
                (0.32f + 0.68f * signal) * peak * (size.height - stroke)
            }
            drawLine(
                color = if (paused) quiet else lerp(color, highlight, (index % 3) * 0.12f),
                start = Offset(x, center.y - height / 2f),
                end = Offset(x, center.y + height / 2f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

private val peaks = floatArrayOf(0.18f, 0.58f, 0.91f, 0.43f, 1f, 0.65f, 0.3f)
