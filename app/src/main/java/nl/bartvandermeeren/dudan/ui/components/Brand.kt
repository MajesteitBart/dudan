package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.painterResource
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.theme.GoogleSans

/** The supplied dudan mark. It pulses while the agent works and stays still at rest. */
@Composable
fun DudanMark(size: Dp, modifier: Modifier = Modifier, working: Boolean = false, halo: Boolean = false) {
    val amount by animateFloatAsState(if (working) 1f else 0f, tween(400), label = "working")
    if (working || amount > 0f) {
        val transition = rememberInfiniteTransition(label = "mark")
        val pulse by transition.animateFloat(
            initialValue = 0.92f, targetValue = 1.04f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulse",
        )
        MarkImage(size, modifier, halo, scale = { 1f + (pulse - 1f) * amount })
    } else {
        MarkImage(size, modifier, halo, scale = { 1f })
    }
}

@Composable
private fun MarkImage(size: Dp, modifier: Modifier, halo: Boolean, scale: () -> Float) {
    Image(
        painter = painterResource(if (halo) R.drawable.dudan_mark_halo else R.drawable.dudan_mark),
        colorFilter = if (LocalDark.current) null else ColorFilter.tint(Color(0xFF274FA1)),
        contentDescription = null,
        modifier = modifier.size(size).graphicsLayer {
            val s = scale()
            scaleX = s
            scaleY = s
        },
    )
}

@Composable
fun Avatar(name: String, size: Dp, modifier: Modifier = Modifier) {
    val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Box(modifier.size(size).clip(CircleShape).background(Color(0xFF245DA6)), contentAlignment = Alignment.Center) {
        Text(initial, color = Color.White, fontFamily = GoogleSans, fontWeight = FontWeight.Medium,
            fontSize = (size.value * 0.4f).sp)
    }
}
