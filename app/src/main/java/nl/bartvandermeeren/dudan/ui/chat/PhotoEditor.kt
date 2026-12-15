package nl.bartvandermeeren.dudan.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas as BitmapCanvas
import android.graphics.Paint
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import kotlin.math.min
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp

private enum class Tool(val label: Int) {
    View(R.string.library_photo), Crop(R.string.media_crop), Draw(R.string.media_draw),
    Cover(R.string.media_cover), Ask(R.string.media_ask)
}

/** All editing geometry is in original image pixels, independent of display size or Fold posture. */
internal fun cropFrame(size: Size, ratio: Float, zoom: Float, center: Offset): Rect {
    val width = min(size.width, size.height * ratio) / zoom.coerceIn(1f, 8f)
    val height = min(size.height, width / ratio)
    val x = (center.x - width / 2).coerceIn(0f, size.width - width)
    val y = (center.y - height / 2).coerceIn(0f, size.height - height)
    return Rect(x, y, x + width, y + height)
}

internal fun imagePan(view: Size, content: Size, offset: Offset): Offset {
    val dx = ((content.width - view.width) / 2).coerceAtLeast(0f)
    val dy = ((content.height - view.height) / 2).coerceAtLeast(0f)
    return Offset(offset.x.coerceIn(-dx, dx), offset.y.coerceIn(-dy, dy))
}

private data class Mark(val color: Int, val thickness: Float, val points: List<Offset>)
private data class Edit(val bounds: Rect, val marks: List<Mark> = emptyList())

private fun BitmapCanvas.paintImage(image: Bitmap, edit: Edit) {
    val brush = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    drawBitmap(image, null, android.graphics.Rect(0, 0, image.width, image.height), brush)
    brush.strokeCap = Paint.Cap.ROUND
    for (mark in edit.marks) {
        brush.color = mark.color
        brush.strokeWidth = mark.thickness
        var prev = mark.points.first()
        drawPoint(prev.x, prev.y, brush)
        for (next in mark.points) {
            drawLine(prev.x, prev.y, next.x, next.y, brush)
            prev = next
        }
    }
}

private fun render(image: Bitmap, edit: Edit): Bitmap {
    val r = edit.bounds
    val output = Bitmap.createBitmap(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    BitmapCanvas(output).apply {
        translate(-r.left, -r.top)
        paintImage(image, edit)
    }
    return output
}

@Composable
internal fun PhotoEditor(image: Bitmap, draft: Long?, onUse: AcceptPhoto?, close: () -> Unit, setBack: (() -> Unit) -> Unit) {
    val size = Size(image.width.toFloat(), image.height.toFloat())
    val original = Rect(Offset.Zero, size)
    val history = remember { mutableStateListOf(Edit(original)) }
    var cursor by remember { mutableIntStateOf(0) }
    val edit = history[cursor]
    var tool by remember { mutableStateOf(Tool.View) }
    var immersive by remember { mutableStateOf(false) }
    var frame by remember { mutableStateOf(original) }
    var width by remember { mutableFloatStateOf(6f) }
    var prompt by remember { mutableStateOf("") }
    var applying by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val accent = LocalAccent.current.soft
    val dirty = cursor > 0 || prompt.isNotBlank()
    fun commit(next: Edit) {
        if (next == edit) return
        while (history.lastIndex > cursor) history.removeAt(history.lastIndex)
        history.add(next)
        cursor++
    }
    fun leave() {
        when {
            applying -> Unit
            immersive -> immersive = false
            tool != Tool.View -> tool = Tool.View
            dirty -> discard = true
            else -> close()
        }
    }
    SideEffect { setBack { leave() } }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.media_discard)) },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.media_drop)) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(stringResource(R.string.cancel)) } },
    )
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!immersive) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::leave) { Icon(Icons.Rounded.Close, stringResource(R.string.action_close)) }
                val dimensions = if (tool == Tool.Crop) frame else edit.bounds
                Text("${dimensions.width.roundToInt()} × ${dimensions.height.roundToInt()}",
                    Modifier.weight(1f).padding(start = 4.dp), maxLines = 1, style = MaterialTheme.typography.labelLarge, color = Color.LightGray)
                if (onUse != null && tool != Tool.Crop) {
                    IconButton(onClick = { if (cursor > 0) cursor-- }, enabled = cursor > 0 && !applying) {
                        Icon(Icons.AutoMirrored.Rounded.Undo, stringResource(R.string.inbox_undo))
                    }
                    IconButton(onClick = { if (cursor < history.lastIndex) cursor++ }, enabled = cursor < history.lastIndex && !applying) {
                        Icon(Icons.AutoMirrored.Rounded.Redo, stringResource(R.string.media_redo))
                    }
                    if (dirty || draft == null || tool == Tool.Ask) {
                        Button(enabled = !applying, onClick = {
                            applying = true
                            scope.launch {
                                val result = if (cursor == 0) image else withContext(Dispatchers.Default) { render(image, edit) }
                                if (onUse(draft, result, prompt)) close()
                                applying = false
                            }
                        }, colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black)) {
                            Text(stringResource(if (draft == null) R.string.media_add else R.string.media_apply))
                        }
                    }
                }
            }
        }
        PhotoSurface(image, edit, frame, tool, width, Modifier.weight(1f).fillMaxWidth(),
            onTap = { immersive = !immersive }, crop = { frame = it }, mark = { commit(edit.copy(marks = edit.marks + it)) })
        if (!immersive && onUse != null) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                when (tool) {
                    Tool.Crop -> {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for ((w, h) in listOf(16 to 9, 4 to 3, 1 to 1, 3 to 4, 9 to 16)) {
                                val ratio = w.toFloat() / h
                                Choice("$w:$h", kotlin.math.abs(frame.width / frame.height - ratio) < .001f) {
                                    frame = cropFrame(size, ratio, 1f, frame.center)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { frame = original }) { Text(stringResource(R.string.media_reset), color = Color.White) }
                            Text(stringResource(R.string.media_move), Modifier.weight(1f), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                            IconButton(onClick = { commit(edit.copy(bounds = frame)); tool = Tool.View }) {
                                Icon(Icons.Rounded.Check, stringResource(R.string.media_apply_crop), tint = accent)
                            }
                        }
                    }
                    Tool.Draw, Tool.Cover -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.padding(12.dp).size(24.dp).background(if (tool == Tool.Draw) ink else Color.Black, CircleShape)
                            .border(1.dp, Color.Gray, CircleShape))
                        val brush = stringResource(R.string.media_brush)
                        Slider(width, { width = it }, Modifier.weight(1f).semantics { contentDescription = brush },
                            valueRange = 2f..42f, colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = accent))
                        IconButton(onClick = { tool = Tool.View }) { Icon(Icons.Rounded.Check, stringResource(R.string.media_apply)) }
                    }
                    Tool.Ask -> {
                        val focus = remember { FocusRequester() }
                        OutlinedTextField(prompt, { prompt = it }, Modifier.fillMaxWidth().padding(horizontal = 8.dp).focusRequester(focus),
                            maxLines = 3, shape = RoundedCornerShape(24.dp),
                            placeholder = { Text(stringResource(R.string.media_hint), color = Color.LightGray) },
                            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                                focusedBorderColor = accent, cursorColor = accent))
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    }
                    Tool.View -> Unit
                }
                if (tool != Tool.Crop) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (mode in listOf(Tool.Ask, Tool.Crop, Tool.Draw, Tool.Cover)) {
                        Choice(stringResource(mode.label), tool == mode) {
                            frame = edit.bounds
                            width = if (mode == Tool.Cover) 25f else 5f
                            tool = if (tool == mode) Tool.View else mode
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Choice(text: String, selected: Boolean, click: () -> Unit) {
    Box(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(onClick = click), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (selected) Color.Black else Color.White,
            modifier = Modifier.background(if (selected) LocalAccent.current.soft else Color.White.copy(alpha = .09f), CircleShape)
                .padding(horizontal = 14.dp, vertical = 10.dp))
    }
}

private val ink = Color(0xffff544b)

@Composable
private fun PhotoSurface(image: Bitmap, edit: Edit, frame: Rect, tool: Tool, width: Float, modifier: Modifier,
                         onTap: () -> Unit, crop: (Rect) -> Unit, mark: (Mark) -> Unit) {
    val full = Size(image.width.toFloat(), image.height.toFloat())
    val cropping = tool == Tool.Crop
    val visible = if (cropping) Rect(Offset.Zero, full) else edit.bounds
    var viewport by remember { mutableStateOf(IntSize(1, 1)) }
    val view = viewport.toSize()
    val fit = min(view.width / visible.width, view.height / visible.height)
    var zoom by remember(visible, tool) { mutableFloatStateOf(1f) }
    var shift by remember(visible, tool, viewport) { mutableStateOf(Offset.Zero) }
    val scale = fit * zoom
    val origin = view.center + shift - visible.center * scale
    var pending by remember(tool, origin, scale, width) { mutableStateOf<Mark?>(null) }
    val latestFrame by rememberUpdatedState(frame)
    val finish by rememberUpdatedState(mark)
    val thickness = with(androidx.compose.ui.platform.LocalDensity.current) { width.dp.toPx() } / scale
    val gesture = when (tool) {
        Tool.Draw, Tool.Cover -> Modifier.pointerInput(origin, scale, thickness, tool) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val start = (down.position - origin) / scale
                if (!visible.contains(start)) return@awaitEachGesture
                down.consume()
                val stroke = Mark(if (tool == Tool.Draw) ink.toArgb() else Color.Black.toArgb(), thickness, listOf(start))
                pending = stroke
                val complete = drag(down.id) { change ->
                    change.consume()
                    pending = pending?.let { it.copy(points = it.points + (change.position - origin) / scale) }
                }
                if (complete) pending?.let(finish)
                pending = null
            }
        }
        Tool.Crop -> Modifier.pointerInput(fit, tool) {
            detectTransformGestures { _, pan, factor, _ ->
                val r = latestFrame
                val ratio = r.width / r.height
                val current = min(full.width, full.height * ratio) / r.width
                crop(cropFrame(full, ratio, current * factor, r.center + pan / fit))
            }
        }
        else -> Modifier.pointerInput(view, visible, tool) {
            detectTapGestures(onTap = { if (tool == Tool.View) onTap() }, onDoubleTap = {
                zoom = if (zoom == 1f) 2.5f else 1f
                shift = imagePan(view, visible.size * (fit * zoom), (view.center - it) * (zoom - 1f))
            })
        }.pointerInput(view, visible, tool) {
            detectTransformGestures { centroid, pan, factor, _ ->
                val next = (zoom * factor).coerceIn(1f, 8f)
                val point = centroid - view.center
                shift = imagePan(view, visible.size * (fit * next), point + (shift - point) * (next / zoom) + pan)
                zoom = next
            }
        }
    }
    Canvas(modifier.onSizeChanged { viewport = it }.clip(androidx.compose.ui.graphics.RectangleShape).then(gesture)) {
        drawIntoCanvas { target ->
            val canvas = target.nativeCanvas
            canvas.save()
            canvas.translate(origin.x, origin.y)
            canvas.scale(scale, scale)
            canvas.clipRect(visible.left, visible.top, visible.right, visible.bottom)
            canvas.paintImage(image, pending?.let { edit.copy(marks = edit.marks + it) } ?: edit)
            canvas.restore()
        }
        if (cropping) {
            val r = Rect(origin + frame.topLeft * scale, frame.size * scale)
            val shade = Color.Black.copy(alpha = .58f)
            drawRect(shade, size = Size(size.width, r.top.coerceAtLeast(0f)))
            drawRect(shade, Offset(0f, r.bottom), Size(size.width, (size.height - r.bottom).coerceAtLeast(0f)))
            drawRect(shade, Offset(0f, r.top), Size(r.left.coerceAtLeast(0f), r.height))
            drawRect(shade, r.topRight, Size((size.width - r.right).coerceAtLeast(0f), r.height))
            drawRect(Color.White, r.topLeft, r.size, style = Stroke(2.dp.toPx()))
            for (i in 1..2) {
                val x = r.left + r.width * i / 3
                val y = r.top + r.height * i / 3
                drawLine(Color.White.copy(alpha = .6f), Offset(x, r.top), Offset(x, r.bottom))
                drawLine(Color.White.copy(alpha = .6f), Offset(r.left, y), Offset(r.right, y))
            }
        }
    }
}
