package nl.bartvandermeeren.dudan.live

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** The call's face on both clients. It moves with whoever is speaking. */
@Composable
internal fun CallOrb(level: Float, state: CallState, size: Dp, modifier: Modifier = Modifier) {
    val amplitude by animateFloatAsState(if (state.connected) level else 0f, tween(170), label = "Live levels")
    val accent = LocalAccent.current.glow
    val idle = state.finished || state.phase == CallPhase.Reconnecting
    val edge = if (idle) Color(0xFF686980) else Color(0xFF463BAB)
    val mid = if (idle) Color(0xFF9393A0) else Palette.OrbIndigo
    val light = if (idle) Color(0xFFCCCCD8) else Color(0xFFB7DCFF)
    Canvas(modifier.size(size)) {
        val r = this.size.minDimension * (0.382f + 0.026f * amplitude)
        drawCircle(Brush.radialGradient(listOf(mid.copy(alpha = 0.58f), Color.Transparent), radius = r * 1.32f), r * 1.32f)
        drawCircle(Brush.radialGradient(listOf(light, mid, edge),
            center = center - Offset(0.39f, 0.58f) * r, radius = r * 1.76f), r)
        drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = 0.82f), Color.Transparent),
            center = center + Offset(0.47f, 0.69f) * r, radius = r * 1.12f), r)
        drawCircle(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.62f), Color.Transparent)), r,
            style = Stroke(width = 1.25.dp.toPx()))
        for (i in -4..4) {
            val x = center.x + i * r * 0.125f
            val h = r * (0.06f + (4 - kotlin.math.abs(i)) * 0.035f + amplitude * if (i % 2 == 0) 0.18f else 0.28f)
            drawLine(Color.White, Offset(x, center.y - h), Offset(x, center.y + h), r * 0.055f, StrokeCap.Round)
        }
    }
}
