package nl.bartvandermeeren.dudan.desktop

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.*
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

// Eye tracker attribution: resources/licenses/bencho-eye-tracker.txt
// The Windows helper includes the very same resource when drawing beside the pointer.
private object Face {
    private val spec = Json.parseToJsonElement(
        checkNotNull(javaClass.getResourceAsStream("/live-face.json")).bufferedReader().use { it.readText() }
    ).jsonObject
    private fun number(key: String) = spec.getValue(key).jsonPrimitive.float
    private fun color(key: String) = Color(0xff000000 or spec.getValue(key).jsonPrimitive.content.toLong(16))
    val edge = color("edge")
    val purple = color("purple")
    val gap = number("gap") * 1.2f
    val tilt = number("tilt")
    val eyeY = number("eye_y")
    val eyeWidth = number("eye_width") * 1.5f
    val eyeHeight = number("eye_height") * 1.5f
    val dudan = Path().apply {
        val r = number("radius")
        val h = number("handle")
        moveTo(50f, 50-r)
        cubicTo(50+h, 50-r, 50+r, 50-h, 50+r, 50f)
        cubicTo(50+r, 50+h, 50+h, 50+r, 50f, 50+r)
        cubicTo(50-h, 50+r, 50-r, 50+h, 50-r, 50f)
        cubicTo(50-r, 50-h, 50-h, 50-r, 50f, 50-r)
        close()
    }
    val clark = PathParser().parsePathString(
        "M59.53 8.5 L81.18 21 Q90.7 26.5 90.7 37.5 L90.7 62.5 Q90.7 73.5 81.18 79 " +
            "L59.53 91.5 Q50 97 40.47 91.5 L18.82 79 Q9.3 73.5 9.3 62.5 L9.3 37.5 " +
            "Q9.3 26.5 18.82 21 L40.47 8.5 Q50 3 59.53 8.5Z"
    ).toPath()
}

private val scan = listOf(Offset(.35f, .5f), Offset(-.4f, .45f), Offset(.05f, .6f), Offset(.45f, .35f))

@Composable
internal fun AgentFace(mode: BarMode, modifier: Modifier) {
    val clark = mode == BarMode.Clark
    val lid = remember { Animatable(1f) }
    var aim by remember { mutableStateOf(Offset.Zero) }
    val gaze by animateOffsetAsState(aim, spring(dampingRatio = .8f, stiffness = 160f))
    LaunchedEffect(mode) {
        aim = when (mode) {
            BarMode.Working -> scan.first()
            BarMode.Error -> Offset(-.15f, .55f)
            BarMode.Hearing -> Offset(0f, -.08f)
            BarMode.Done -> Offset.Zero
            else -> Offset(0f, .04f)
        }
        if (mode == BarMode.Working) {
            var step = 0
            while (true) {
                delay(1100)
                aim = scan[++step % scan.size]
            }
        }
        if (mode == BarMode.Listening) {
            while (true) {
                delay(3400)
                aim = Offset(-.2f, .12f)
                delay(520)
                aim = Offset(0f, .04f)
            }
        }
    }
    LaunchedEffect(mode) {
        lid.snapTo(1f)
        if (mode == BarMode.Done) {
            lid.animateTo(.4f, tween(300))
            lid.animateTo(1f, tween(300))
        } else {
            while (true) {
                delay(Random.nextLong(2600, 5800))
                lid.animateTo(.1f, tween(80))
                lid.animateTo(1f, tween(80))
            }
        }
    }
    Canvas(modifier) {
        scale(size.width / 100f, pivot = Offset.Zero) {
            val shape = if (clark) Face.clark else Face.dudan
            drawPath(shape, if (clark) Color(0xff0a695c) else Face.edge)
            translate(top = .4f) {
                scale(1f, .956f, pivot = Offset.Zero) {
                    drawPath(shape, if (clark) Color(0xff179b88) else Face.purple)
                }
            }
            val (gx, gy) = gaze
            val yaw = sqrt(1 - gx * gx)
            val pitch = sqrt(1 - gy * gy)
            for (dir in listOf(-1f, 1f)) {
                val x = dir * Face.gap
                val z = sqrt(1 - x * x)
                val depth = z * yaw - x * gx
                val near = depth * pitch
                val k = .45f + .55f * near
                val w = Face.eyeWidth * k * (.7f + .3f * near)
                val h = Face.eyeHeight * k * lid.value * if (mode == BarMode.Error) .8f else 1f
                val center = Offset(50 + 50 * (x * yaw + z * gx), (if (clark) 50f else Face.eyeY) + 50 * depth * gy)
                rotate(Face.tilt * gx * gy, center) {
                    drawRoundRect(Color.White, center - Offset(w/2, h/2), Size(w, h), CornerRadius(minOf(w,h)/2))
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
