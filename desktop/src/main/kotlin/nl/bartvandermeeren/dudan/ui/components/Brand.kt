package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.bartvandermeeren.dudan.ui.theme.GoogleSans
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** The dudan vector mark. It pulses while the agent works and stays still at rest. */
@Composable
fun DudanMark(size: Dp, modifier: Modifier = Modifier, working: Boolean = false, halo: Boolean = false) {
    val amount by animateFloatAsState(if (working) 1f else 0f, tween(400), label = "working")
    if (working || amount > 0f) {
        val transition = rememberInfiniteTransition(label = "mark")
        val pulse by transition.animateFloat(
            initialValue = 0.92f, targetValue = 1.04f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulse",
        )
        VectorMark(size, modifier, halo, scale = { 1f + (pulse - 1f) * amount })
    } else {
        VectorMark(size, modifier, halo, scale = { 1f })
    }
}

private val MarkInkDark = Brush.verticalGradient(
    0f to Color(0xFFFFFFFF),
    0.6f to Color(0xFFF3F3FB),
    1f to Color(0xFFD6D6F2),
    startY = 200f,
    endY = 446f,
)
private val MarkInkLight = Brush.verticalGradient(
    0f to Color(0xFF2B56B2),
    0.65f to Color(0xFF234696),
    1f to Color(0xFF1A367A),
    startY = 200f,
    endY = 446f,
)
private val MarkHoleDark = Brush.radialGradient(
    0.6f to Color(0xFF1A2A9A),
    1f to Color(0xFF0C1A66),
    center = Offset(419f, 360f),
    radius = 46.5f,
)
private val MarkHoleLight = Brush.radialGradient(
    0.6f to Color(0xFF152978),
    1f to Color(0xFF0B1854),
    center = Offset(419f, 360f),
    radius = 46.5f,
)
private val MarkOrb = Brush.linearGradient(
    0f to Color(0xFF1F86FF),
    0.45f to Color(0xFF4A55FB),
    1f to Color(0xFFA24CFF),
    start = Offset(395f, 385f),
    end = Offset(455f, 340f),
)
private val MarkOrbHighlight = Brush.radialGradient(
    0f to Color(0xD9E3C6FF),
    1f to Color(0x00E3C6FF),
    center = Offset(432f, 340f),
    radius = 30f,
)
private val MarkStemPath = Path().apply {
    moveTo(466f, 360f)
    lineTo(466f, 236f)
    quadraticTo(466f, 230f, 471f, 227f)
    lineTo(506f, 203f)
    lineTo(506f, 360f)
    close()
}

/**
 * Pure Skia vector rendering of assets/dudan-icon.svg so the mark stays anti-aliased and sharp
 * at every desktop size (18 dp to 72 dp) and Windows DPI scale without downscaling a 560 px PNG.
 */
@Composable
private fun VectorMark(size: Dp, modifier: Modifier, halo: Boolean, scale: () -> Float) {
    val dark = LocalDark.current
    Canvas(
        modifier.size(size).graphicsLayer {
            val s = scale()
            scaleX = s
            scaleY = s
        },
    ) {
        if (halo) {
            drawCircle(
                brush = Brush.radialGradient(
                    0f to Color(0xFF3D62FF).copy(alpha = if (dark) 0.42f else 0.24f),
                    0.55f to Color(0xFF3D62FF).copy(alpha = if (dark) 0.14f else 0.08f),
                    1f to Color.Transparent,
                    center = center,
                    radius = this.size.minDimension * 0.56f,
                ),
                radius = this.size.minDimension * 0.56f,
                center = center,
            )
        }
        // Mark bounds in SVG coordinates: x in [333..506] (center 419.5), y in [203..446] (center 324.5, h 243).
        val fit = this.size.minDimension / (if (halo) 310f else 284f)
        val ink = if (dark) MarkInkDark else MarkInkLight
        val hole = if (dark) MarkHoleDark else MarkHoleLight
        withTransform({
            translate(left = center.x, top = center.y)
            scale(scaleX = fit, scaleY = fit, pivot = Offset.Zero)
            translate(left = -419.5f, top = -324.5f)
        }) {
            drawCircle(brush = ink, radius = 66f, center = Offset(419f, 360f), style = Stroke(width = 40f))
            drawPath(path = MarkStemPath, brush = ink)
            drawCircle(brush = hole, radius = 46.5f, center = Offset(419f, 360f))
            drawCircle(brush = MarkOrb, radius = 31f, center = Offset(424f, 362f))
            drawCircle(brush = MarkOrbHighlight, radius = 31f, center = Offset(424f, 362f))
        }
    }
}

private val RingColors = listOf(Palette.OrbViolet, Palette.OrbIndigo, Palette.GlowBlue, Palette.SparkRose, Palette.OrbViolet)
private val AvatarGlass = Brush.linearGradient(listOf(Color(0x807A6CFF), Color(0x402A5BFF)))

/** User avatar: initial on a violet glass disc, optionally inside a ring in the orb's colors. */
@Composable
fun Avatar(name: String, size: Dp, modifier: Modifier = Modifier, ring: Boolean = true) {
    val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        if (ring) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = this.size.minDimension * 0.07f
                drawCircle(
                    brush = Brush.sweepGradient(RingColors, center),
                    radius = this.size.minDimension / 2f - stroke / 2f,
                    style = Stroke(stroke),
                )
            }
        }
        Box(
            Modifier
                .padding(if (ring) size * 0.12f else 0.dp)
                .fillMaxSize()
                .clip(CircleShape)
                .background(AvatarGlass)
                .border(GlassDefaults.Border, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                initial,
                color = Color.White,
                fontFamily = GoogleSans,
                fontWeight = FontWeight.Medium,
                fontSize = (size.value * 0.36f).sp,
            )
        }
    }
}
