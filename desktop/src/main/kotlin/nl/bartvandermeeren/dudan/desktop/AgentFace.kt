package nl.bartvandermeeren.dudan.desktop

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import nl.bartvandermeeren.dudan.ui.theme.LocalSystemAppearance
import kotlin.math.*

// Small-canvas poses from Dudan Soft. Six cubic segments, two eye centres, radii and tilt.
// Working is the rotated (46 degrees) pointer pose. Eye mechanics: licenses/bencho-eye-tracker.txt.
private enum class Pose(val points: FloatArray) {
    Idle(floatArrayOf(
        4f, 78f, 13f, 61f, 31f, 31f, 41f, 23f, 48f, 17f,
        58.56f, 16.7f, 78f, 14f, 94.56f, 11.7f, 101f, 24f, 94f, 42f,
        87f, 60f, 76f, 82f, 66f, 87f, 60f, 90f, 30f, 92f,
        14f, 91f, 4f, 91f, 0f, 87f, 4f, 78f, 52f, 55f,
        76.4f, 49f, 14f, 10.8f, 0.34f,
    )),
    Listening(floatArrayOf(
        10f, 75f, 18f, 56f, 38f, 19f, 60f, 10f, 78f, 2f,
        99.4f, 15.42f, 94f, 30f, 89.4f, 42.42f, 89f, 41f, 90f, 49f,
        94f, 70f, 100f, 88f, 81f, 91f, 65f, 93f, 38f, 92f,
        23f, 91f, 11f, 90f, 6f, 85f, 10f, 75f, 51f, 54f,
        77.6f, 51f, 14.4f, 12.6f, 0.12f,
    )),
    Working(floatArrayOf(
        9.98f, 21.83f, 21.87f, 17.68f, 70.49f, 13.55f, 87.17f, 20.69f, 103.24f, 27.19f,
        98.65f, 42.76f, 85.49f, 45.55f, 74.28f, 47.93f, 74.25f, 47.85f, 72.85f, 56.53f,
        70.69f, 73.3f, 61.02f, 92.42f, 45.09f, 78.45f, 35.28f, 69.57f, 15.11f, 48.68f,
        6.57f, 38.57f, 0.48f, 31f, 1.2f, 25.41f, 9.98f, 21.83f, 39f, 43f,
        60f, 43f, 10.9f, 9.6f, 0f,
    )),
    Confused(floatArrayOf(
        11f, 70f, 18f, 52f, 24f, 53f, 15f, 32f, 6f, 9f,
        24.26f, 3.44f, 41f, 11f, 55.26f, 17.44f, 67f, 37f, 77f, 52f,
        94f, 77f, 100f, 89f, 79f, 91f, 62f, 93f, 34f, 92f,
        21f, 91f, 8f, 90f, 5f, 84f, 11f, 70f, 36f, 47f,
        61f, 54f, 13.1f, 11.7f, -0.26f,
    ))
}

private val clarkBadge = PathParser().parsePathString(
        "M59.53 8.5 L81.18 21 Q90.7 26.5 90.7 37.5 L90.7 62.5 Q90.7 73.5 81.18 79 " +
            "L59.53 91.5 Q50 97 40.47 91.5 L18.82 79 Q9.3 73.5 9.3 62.5 L9.3 37.5 " +
            "Q9.3 26.5 18.82 21 L40.47 8.5 Q50 3 59.53 8.5Z"
    ).toPath()

private fun BarMode.pose() = when (this) {
    BarMode.Listening, BarMode.Hearing -> Pose.Listening
    BarMode.Working, BarMode.Thinking -> Pose.Working
    BarMode.Error, BarMode.Question -> Pose.Confused
    else -> Pose.Idle
}

private fun BarMode.gaze() = when (pose()) {
    Pose.Idle -> Offset(.55f, -.12f)
    Pose.Listening -> Offset(.03f, -.11f)
    Pose.Working -> Offset(.86f, -.27f)
    Pose.Confused -> Offset(-.39f, -.9f)
}

@Composable
internal fun AgentFace(mode: BarMode, modifier: Modifier) {
    val system = LocalSystemAppearance.current
    val still = remember { runCatching { system.reduceMotion() }.getOrDefault(false) }
    val shape = remember { mode.pose().points.copyOf() }
    val path = remember { Path() }
    val transition = remember { Animatable(1f) }
    val lid = remember { Animatable(1f) }
    val jump = remember { Animatable(0f) }
    var aim by remember { mutableStateOf(mode.gaze()) }
    val gaze by animateOffsetAsState(aim, if (still) snap() else tween(130))
    var from by remember { mutableStateOf(shape.copyOf()) }
    val to = mode.pose().points
    LaunchedEffect(mode) {
        aim = mode.gaze()
        if (still) return@LaunchedEffect
        from = shape.copyOf()
        transition.snapTo(0f)
        transition.animateTo(1f, tween(if (mode == BarMode.Done) 280 else 365))
        if (mode == BarMode.Done) return@LaunchedEffect
        while (true) {
            delay(if (mode == BarMode.Thinking) 430 else 2100)
            aim = when (mode.pose()) {
                Pose.Idle -> Offset(0f, .15f)
                Pose.Working -> Offset(.4f, .39f)
                Pose.Listening -> Offset(-.12f, -.1f)
                Pose.Confused -> Offset(.35f, -.9f)
            }
            delay(430)
            aim = mode.gaze()
        }
    }
    LaunchedEffect(mode) {
        lid.snapTo(1f)
        jump.snapTo(0f)
        if (still) return@LaunchedEffect
        if (mode == BarMode.Done) {
            jump.animateTo(1f, tween(800, easing = LinearEasing))
        } else {
            delay(1450)
            while (true) {
                lid.animateTo(.04f, tween(65))
                lid.animateTo(1f, tween(85))
                delay(3750)
            }
        }
    }
    Canvas(modifier) {
        val fraction = transition.value
        for (i in shape.indices) shape[i] = from[i] + (to[i] - from[i]) * fraction
        val clark = mode == BarMode.Clark
        val happy = mode == BarMode.Done
        val u = ((jump.value * 800 - 155) / 410).coerceIn(0f, 1f)
        val lift = 4 * u * (1 - u) * 9.4f
        scale(size.width / 100f, pivot = Offset.Zero) {
            translate(top = -lift) {
                if (clark) {
                    drawPath(clarkBadge, Color(0xff179b88))
                } else {
                    path.reset()
                    path.moveTo(shape[0], shape[1])
                    for (i in 2 until 38 step 6) path.cubicTo(shape[i], shape[i+1], shape[i+2], shape[i+3], shape[i+4], shape[i+5])
                    path.close()
                    drawPath(path, coat)
                    clipPath(path) {
                        for (w in rimWidths) drawPath(path, rim, alpha = .14f, style = Stroke(w))
                    }
                }
                val look = if (happy) Offset(.19f, -.32f) else gaze
                for (i in 1 downTo 0) {
                    val x = if (clark) 37f + 26 * i else shape[38 + 2*i] + (if (i == 0) -.95f else .75f) - (if (happy) 4f else 0f)
                    val y = if (clark) 50f else shape[39 + 2*i] + look.y * 1.4f
                    val radius = shape[42+i] * 1.075f
                    translate(x, y) {
                        rotate(shape[44] * (if (i == 0) 57.3f else 36.7f), Offset.Zero) {
                            drawEye(radius, look, lid.value, happy)
                        }
                    }
                }
                if (happy) drawArc(Color(0xff090626), -10f, 180f, true, Offset(52f, 62f), Size(12f, 9f))
            }
        }
    }
}

private val coat = Brush.linearGradient(
    0f to Color(0xff6a5fff), .23f to Color(0xff372ade), .56f to Color(0xff201397), 1f to Color(0xff18126a),
    start = Offset(36f, 12f), end = Offset(65f, 87f),
)
private val rim = Brush.linearGradient(listOf(Color(0xffffeaff), Color(0xffc8afff), Color(0xff9762df)), Offset(15f, 9f), Offset(68f, 99f))
private val rimWidths = floatArrayOf(12f, 5f, 2f)
private val sclera = Brush.radialGradient(
    0f to Color(0xfffffcf4), .56f to Color(0xfff9eee2), .79f to Color(0xffe4d1cb), 1f to Color(0xff9a8097),
    center = Offset(-.14f, -.27f), radius = 1.3f,
)

private fun DrawScope.drawEye(radius: Float, gaze: Offset, lid: Float, happy: Boolean) {
    scale(radius, radius * 1.14f, Offset.Zero) {
        if (lid < .2f) {
            drawArc(Color.White, 190f, 160f, false, Offset(-.8f, -.24f), Size(1.6f, .7f), style = Stroke(.24f))
        } else {
            scale(1f, lid, Offset.Zero) {
                drawCircle(Color(0x700b0336), 1.1f, Offset(0f, .1f))
                val eye = Path().apply {
                    addOval(Rect(Offset.Zero, 1f))
                }
                clipPath(eye) {
                    val cheek = if (happy) .51f else 1f
                    clipRect(-1f, -1f, 1f, cheek) {
                        drawCircle(sclera, 1f, Offset.Zero)
                        val pupil = Offset(gaze.x * .49f, gaze.y * .43f)
                        drawCircle(Color(0xff211b25), .59f, pupil)
                        drawCircle(Color.White, .135f, pupil + Offset(.17f, -.25f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun LevelMeter(audioLevel: StateFlow<Float>, modifier: Modifier) {
    val level by audioLevel.collectAsState()
    val amplitude by animateFloatAsState(level.coerceIn(0f, 1f), tween(100))
    val phase by rememberInfiniteTransition().animateFloat(
        0f, 6.283185f, infiniteRepeatable(tween(1100, easing = LinearEasing))
    )
    Canvas(modifier) {
        repeat(4) { i ->
            val wave = .5f + .5f * sin(phase + 1.4f * i)
            val h = (5f + wave * (5f + 6f * amplitude)).dp.toPx()
            drawRoundRect(Color(0xffaa91fa), Offset((6 * i).dp.toPx(), (size.height - h) / 2),
                Size(3.dp.toPx(), h), CornerRadius(1.5.dp.toPx()))
        }
    }
}
