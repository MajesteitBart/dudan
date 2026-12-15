package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.windowDragRegion
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.PaintStrokeCap
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.Surface

private enum class Tool(val label: StringResource) {
    View(Res.string.library_photo),
    Crop(Res.string.media_crop),
    Draw(Res.string.media_draw),
    Cover(Res.string.media_cover),
    Ask(Res.string.media_ask),
}

/** All editing geometry is in original image pixels, independent of window size. */
internal fun cropFrame(size: Size, ratio: Float, zoom: Float, center: Offset): Rect {
    val width = min(size.width, size.height * ratio) / zoom.coerceIn(1f, 8f)
    val height = min(size.height, width / ratio)
    val x = (center.x - width / 2).coerceIn(0f, (size.width - width).coerceAtLeast(0f))
    val y = (center.y - height / 2).coerceIn(0f, (size.height - height).coerceAtLeast(0f))
    return Rect(x, y, x + width, y + height)
}

internal fun imagePan(view: Size, content: Size, offset: Offset): Offset {
    val dx = ((content.width - view.width) / 2).coerceAtLeast(0f)
    val dy = ((content.height - view.height) / 2).coerceAtLeast(0f)
    return Offset(offset.x.coerceIn(-dx, dx), offset.y.coerceIn(-dy, dy))
}

private data class Mark(val color: Color, val thickness: Float, val points: List<Offset>)
private data class Edit(val bounds: Rect, val marks: List<Mark> = emptyList())

private fun render(image: Image, edit: Edit): Image {
    val r = edit.bounds
    val width = r.width.roundToInt().coerceAtLeast(1)
    val height = r.height.roundToInt().coerceAtLeast(1)
    return Surface.makeRasterN32Premul(width, height).use { surface ->
        val canvas = surface.canvas
        canvas.translate(-r.left, -r.top)
        canvas.drawImageRect(
            image,
            SkiaRect.makeWH(image.width.toFloat(), image.height.toFloat()),
            SkiaRect.makeWH(image.width.toFloat(), image.height.toFloat()),
            FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
            null,
            true,
        )
        Paint().use { paint ->
            paint.isAntiAlias = true
            paint.strokeCap = PaintStrokeCap.ROUND
            for (mark in edit.marks) {
                val first = mark.points.firstOrNull() ?: continue
                paint.color = mark.color.toArgb()
                paint.mode = PaintMode.FILL
                canvas.drawCircle(first.x, first.y, mark.thickness / 2f, paint)
                paint.mode = PaintMode.STROKE
                paint.strokeWidth = mark.thickness
                var prev = first
                for (i in 1 until mark.points.size) {
                    val next = mark.points[i]
                    canvas.drawLine(prev.x, prev.y, next.x, next.y, paint)
                    prev = next
                }
            }
        }
        surface.makeImageSnapshot()
    }
}

@Composable
internal fun PhotoEditor(
    image: Image,
    draft: Long?,
    onUse: AcceptPhoto?,
    close: () -> Unit,
    setBack: (() -> Unit) -> Unit,
) {
    val size = Size(image.width.toFloat(), image.height.toFloat())
    val original = Rect(Offset.Zero, size)
    val history = remember(image) { mutableStateListOf(Edit(original)) }
    var cursor by remember(image) { mutableIntStateOf(0) }
    val edit = history[cursor]
    var tool by remember(image) { mutableStateOf(Tool.View) }
    var immersive by remember(image) { mutableStateOf(false) }
    var frame by remember(image) { mutableStateOf(original) }
    var width by remember(image) { mutableFloatStateOf(6f) }
    var prompt by remember(image) { mutableStateOf("") }
    var applying by remember(image) { mutableStateOf(false) }
    var discard by remember(image) { mutableStateOf(false) }
    var zoomRequest by remember(image) { mutableFloatStateOf(1f) }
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

    if (discard) GlassDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(Res.string.media_discard)) },
        text = {},
        confirmButton = { TextButton(onClick = close) { Text(stringResource(Res.string.media_drop)) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(stringResource(Res.string.cancel)) } },
    )

    val chromeEnd = LocalWindowChrome.current.controlsWidth
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!immersive) {
            Row(
                Modifier.fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp + chromeEnd, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = ::leave) { Icon(Icons.Rounded.Close, stringResource(Res.string.action_close)) }
                val dimensions = if (tool == Tool.Crop) frame else edit.bounds
                Text(
                    "${dimensions.width.roundToInt()} × ${dimensions.height.roundToInt()}",
                    Modifier.weight(1f).windowDragRegion().padding(start = 4.dp, top = 10.dp, bottom = 10.dp),
                    maxLines = 1,
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.LightGray,
                )
                if (tool == Tool.View) {
                    IconButton(onClick = { zoomRequest = (zoomRequest / 1.35f).coerceIn(1f, 8f) }, enabled = zoomRequest > 1f) {
                        Icon(Icons.Rounded.Remove, stringResource(Res.string.desktop_zoom_out))
                    }
                    IconButton(onClick = { zoomRequest = (zoomRequest * 1.35f).coerceIn(1f, 8f) }, enabled = zoomRequest < 8f) {
                        Icon(Icons.Rounded.Add, stringResource(Res.string.desktop_zoom_in))
                    }
                }
                if (onUse != null && tool != Tool.Crop) {
                    IconButton(onClick = { if (cursor > 0) cursor-- }, enabled = cursor > 0 && !applying) {
                        Icon(Icons.AutoMirrored.Rounded.Undo, stringResource(Res.string.inbox_undo))
                    }
                    IconButton(onClick = { if (cursor < history.lastIndex) cursor++ }, enabled = cursor < history.lastIndex && !applying) {
                        Icon(Icons.AutoMirrored.Rounded.Redo, stringResource(Res.string.media_redo))
                    }
                    if (dirty || draft == null || tool == Tool.Ask) {
                        Button(
                            enabled = !applying,
                            onClick = {
                                applying = true
                                scope.launch {
                                    val result = if (cursor == 0) image else withContext(Dispatchers.Default) { render(image, edit) }
                                    if (onUse(draft, result, prompt)) close()
                                    applying = false
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black),
                        ) {
                            Text(stringResource(if (draft == null) Res.string.media_add else Res.string.media_apply))
                        }
                    }
                }
            }
        }
        PhotoSurface(
            image = image,
            edit = edit,
            frame = frame,
            tool = tool,
            width = width,
            zoom = zoomRequest,
            onZoomChange = { zoomRequest = it },
            modifier = Modifier.weight(1f).fillMaxWidth(),
            onTap = { immersive = !immersive },
            crop = { frame = it },
            mark = { commit(edit.copy(marks = edit.marks + it)) },
        )
        if (!immersive && onUse != null) {
            Column(
                Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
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
                            TextButton(onClick = { frame = original }) { Text(stringResource(Res.string.media_reset), color = Color.White) }
                            Text(stringResource(Res.string.media_move), Modifier.weight(1f), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                            IconButton(onClick = { commit(edit.copy(bounds = frame)); tool = Tool.View }) {
                                Icon(Icons.Rounded.Check, stringResource(Res.string.media_apply_crop), tint = accent)
                            }
                        }
                    }
                    Tool.Draw, Tool.Cover -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.padding(12.dp).size(24.dp).background(if (tool == Tool.Draw) ink else Color.Black, CircleShape)
                                .border(1.dp, Color.Gray, CircleShape),
                        )
                        val brush = stringResource(Res.string.media_brush)
                        Slider(
                            width,
                            { width = it },
                            Modifier.weight(1f).semantics { contentDescription = brush },
                            valueRange = 2f..42f,
                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = accent),
                        )
                        IconButton(onClick = { tool = Tool.View }) { Icon(Icons.Rounded.Check, stringResource(Res.string.media_apply)) }
                    }
                    Tool.Ask -> {
                        val focus = remember { FocusRequester() }
                        OutlinedTextField(
                            prompt,
                            { prompt = it },
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp).focusRequester(focus),
                            maxLines = 3,
                            shape = RoundedCornerShape(24.dp),
                            placeholder = { Text(stringResource(Res.string.media_hint), color = Color.LightGray) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedBorderColor = accent,
                                cursorColor = accent,
                            ),
                        )
                        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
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
    Box(Modifier.heightIn(min = 44.dp).clip(CircleShape).clickable(onClick = click), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color.Black else Color.White,
            modifier = Modifier.background(if (selected) LocalAccent.current.soft else Color.White.copy(alpha = .09f), CircleShape)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

private val ink = Color(0xffff544b)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PhotoSurface(
    image: Image,
    edit: Edit,
    frame: Rect,
    tool: Tool,
    width: Float,
    zoom: Float,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier,
    onTap: () -> Unit,
    crop: (Rect) -> Unit,
    mark: (Mark) -> Unit,
) {
    val bitmap = remember(image) { image.toComposeImageBitmap() }
    val full = Size(image.width.toFloat(), image.height.toFloat())
    val cropping = tool == Tool.Crop
    val visible = if (cropping) Rect(Offset.Zero, full) else edit.bounds
    var viewport by remember { mutableStateOf(IntSize(1, 1)) }
    val view = viewport.toSize()
    val fit = min(view.width / visible.width.coerceAtLeast(1f), view.height / visible.height.coerceAtLeast(1f))
    var shift by remember(visible, tool, viewport) { mutableStateOf(Offset.Zero) }
    val currentZoom by rememberUpdatedState(zoom)
    val scale = fit * zoom
    val origin = view.center + shift - visible.center * scale
    var pending by remember(tool, origin, scale, width) { mutableStateOf<Mark?>(null) }
    val latestFrame by rememberUpdatedState(frame)
    val finish by rememberUpdatedState(mark)
    val thickness = with(LocalDensity.current) { width.dp.toPx() } / scale.coerceAtLeast(0.001f)

    LaunchedEffect(visible, tool) {
        onZoomChange(1f)
        shift = Offset.Zero
    }

    val scrollZoom = Modifier.onPointerEvent(PointerEventType.Scroll) { event ->
        val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: return@onPointerEvent
        val factor = if (delta < 0f) 1.15f else 1f / 1.15f
        if (tool == Tool.Crop) {
            val r = latestFrame
            val ratio = r.width / r.height
            val current = min(full.width, full.height * ratio) / r.width
            crop(cropFrame(full, ratio, current * factor, r.center))
        } else if (tool == Tool.View) {
            val next = (currentZoom * factor).coerceIn(1f, 8f)
            val pointer = event.changes.firstOrNull()?.position ?: view.center
            val point = pointer - view.center
            shift = imagePan(view, visible.size * (fit * next), point + (shift - point) * (next / currentZoom))
            onZoomChange(next)
        }
    }

    val gesture = when (tool) {
        Tool.Draw, Tool.Cover -> Modifier.pointerInput(origin, scale, thickness, tool) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val start = (down.position - origin) / scale
                if (!visible.contains(start)) return@awaitEachGesture
                down.consume()
                val stroke = Mark(if (tool == Tool.Draw) ink else Color.Black, thickness, listOf(start))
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
            detectDragGestures { change, dragAmount ->
                change.consume()
                val r = latestFrame
                val ratio = r.width / r.height
                val current = min(full.width, full.height * ratio) / r.width
                crop(cropFrame(full, ratio, current, r.center + dragAmount / fit))
            }
        }
        else -> Modifier.pointerInput(view, visible, tool) {
            detectTapGestures(
                onTap = { if (tool == Tool.View) onTap() },
                onDoubleTap = {
                    val next = if (currentZoom == 1f) 2.5f else 1f
                    shift = imagePan(view, visible.size * (fit * next), (view.center - it) * (next - 1f))
                    onZoomChange(next)
                },
            )
        }.pointerInput(view, visible, tool) {
            detectDragGestures { change, dragAmount ->
                if (currentZoom <= 1f) return@detectDragGestures
                change.consume()
                shift = imagePan(view, visible.size * (fit * currentZoom), shift + dragAmount)
            }
        }
    }

    Canvas(modifier.onSizeChanged { viewport = it }.clip(RectangleShape).then(scrollZoom).then(gesture)) {
        withTransform({
            translate(origin.x, origin.y)
            scale(scale, scale, Offset.Zero)
        }) {
            clipRect(visible.left, visible.top, visible.right, visible.bottom) {
                drawImage(
                    image = bitmap,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(image.width, image.height),
                )
                val allMarks = pending?.let { edit.marks + it } ?: edit.marks
                for (m in allMarks) {
                    val first = m.points.firstOrNull() ?: continue
                    drawCircle(m.color, radius = m.thickness / 2f, center = first)
                    var prev = first
                    for (i in 1 until m.points.size) {
                        val next = m.points[i]
                        drawLine(m.color, prev, next, strokeWidth = m.thickness, cap = StrokeCap.Round)
                        prev = next
                    }
                }
            }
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
