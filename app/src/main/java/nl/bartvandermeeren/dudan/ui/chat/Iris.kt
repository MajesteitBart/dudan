package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.InfiniteTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.StartOffsetType
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.LocalReduceTransparency

@Composable
internal fun ChatColumn(
    modifier: Modifier,
    newChat: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier) {
        if (LocalDark.current && !LocalReduceTransparency.current) {
            Box(Modifier.matchParentSize().clipToBounds()) {
                Canvas(Modifier.matchParentSize()) {
                    drawRect(night)
                    glow(indigo, -.10f, 1.10f, .90f, .96f)
                    glow(iris, .70f, 1.11f, .96f, .58f)
                }
                // Dispose the infinite transitions once the first message has settled.
                AnimatedVisibility(newChat, enter = fadeIn(), exit = fadeOut(tween(1000))) {
                    IrisMist()
                }
            }
        }
        Column(Modifier.fillMaxSize(), content = content)
    }
}

@Composable
private fun IrisMist() {
    val motion = rememberInfiniteTransition(label = "Iris")
    val violet by motion.drift(9000, 3500)
    val blue by motion.drift(11500, 14000)
    val plum by motion.drift(13500, 9000)
    // Read the phases only at draw time, leaving the feed and composer out of each frame.
    Canvas(Modifier.fillMaxSize().graphicsLayer()) {
        glow(violetMist, .77f - .42f * violet, .96f - .16f * violet, .75f - .12f * violet, .65f - .11f * violet, .8f + .2f * violet)
        glow(blueMist, .55f - .58f * blue, 1.01f - .16f * blue, .61f, .59f, .74f + .12f * blue)
        glow(plumMist, .23f + .75f * plum, 1.01f - .23f * plum, .51f, .43f, .62f + .34f * plum)
    }
}

@Composable
private fun InfiniteTransition.drift(duration: Int, phase: Int) = animateFloat(
    initialValue = 0f, targetValue = 1f,
    animationSpec = infiniteRepeatable(
        tween(duration, easing = EaseInOut), RepeatMode.Reverse,
        StartOffset(phase, StartOffsetType.FastForward),
    ),
    label = "drift",
)

// Scale a shared unit gradient to the chat pane, including when the Fold sidebar opens.
private fun DrawScope.glow(brush: Brush, x: Float, y: Float, rx: Float, ry: Float, alpha: Float = 1f) {
    withTransform({
        translate(size.width * x, size.height * y)
        scale(size.width * rx, size.height * ry, Offset.Zero)
    }) {
        drawCircle(brush, radius = 1f, center = Offset.Zero, alpha = alpha * .88f)
    }
}

private fun radial(vararg stops: Pair<Float, Color>) =
    Brush.radialGradient(*stops, center = Offset.Zero, radius = 1f)

private val night = Brush.verticalGradient(.05f to Color.Black, .46f to Color(0xFF08060F), 1f to Color(0xFF1E0B23))
private val indigo = radial(0f to Color(0xFF162D7B), .55f to Color(0xFF0D1133), .90f to Color.Transparent)
private val iris = radial(0f to Color(0xFF61449D), .37f to Color(0xFF3B2967), .86f to Color.Transparent)
private val violetMist = radial(0f to Color(0x9C8952DA), .38f to Color(0x62723CBE), .66f to Color(0x28382379), 1f to Color.Transparent)
private val blueMist = radial(0f to Color(0xB3384FDA), .41f to Color(0x673632B9), .96f to Color.Transparent)
private val plumMist = radial(0f to Color(0x66B14B9B), .38f to Color(0x42863679), .98f to Color.Transparent)
