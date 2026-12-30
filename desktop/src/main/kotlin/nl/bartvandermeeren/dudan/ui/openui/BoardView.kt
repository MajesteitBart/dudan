package nl.bartvandermeeren.dudan.ui.openui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.openui.Board
import nl.bartvandermeeren.dudan.openui.BoardFrame
import nl.bartvandermeeren.dudan.openui.BoardNote
import nl.bartvandermeeren.dudan.openui.BoardShape
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** Where the board is and how large. [fitted] keeps it whole in view while the pane changes size. */
@Stable
internal class BoardPlace(scale: Float = 1f, x: Float = 0f, y: Float = 0f, fitted: Boolean = true) {
    var scale by mutableFloatStateOf(scale)
    var x by mutableFloatStateOf(x)
    var y by mutableFloatStateOf(y)
    var fitted by mutableStateOf(fitted)

    fun fit(board: Board, room: IntSize, margin: Float): Triple<Float, Float, Float> {
        val size = minOf((room.width - 2 * margin) / board.width.coerceAtLeast(1f), (room.height - 2 * margin) / board.height.coerceAtLeast(1f)).coerceIn(MIN, MAX)
        return Triple(size, (room.width - board.width * size) / 2, (room.height - board.height * size) / 2)
    }

    /** Zooms by [by] with the point under [at] staying where it is. */
    fun zoom(by: Float, at: Offset) {
        val next = (scale * by).coerceIn(MIN, MAX)
        x = at.x - (at.x - x) * next / scale
        y = at.y - (at.y - y) * next / scale
        scale = next
        fitted = false
    }

    fun move(by: Offset) {
        x += by.x
        y += by.y
        if (by != Offset.Zero) fitted = false
    }

    fun toBoard(at: Offset) = Offset((at.x - x) / scale, (at.y - y) / scale)

    companion object {
        const val MIN = .03f
        const val MAX = 12f
        val Saver = listSaver<BoardPlace, Any>({ listOf(it.scale, it.x, it.y, it.fitted) }, { BoardPlace(it[0] as Float, it[1] as Float, it[2] as Float, it[3] as Boolean) })
    }
}

/** A design to look around in: pinch or scroll to zoom, drag to move, tap a frame or a shape to point at it. */
@Composable
internal fun BoardView(card: SavedCard, board: Board, modifier: Modifier, onNotes: ((List<BoardNote>) -> Unit)?, onAsk: ((String) -> Unit)?) {
    val place = rememberSaveable(saver = BoardPlace.Saver) { BoardPlace() }
    var room by remember { mutableStateOf(IntSize.Zero) }
    var chosen by remember(card.source) { mutableStateOf<Pair<BoardFrame, BoardShape?>?>(null) }
    var point by remember { mutableStateOf(Offset.Zero) }
    var note by remember { mutableStateOf<BoardNote?>(null) }
    val notes by rememberUpdatedState(card.choices.notes)
    val scope = rememberCoroutineScope()
    val texts = remember(board) { HashMap<BoardShape.Words, TextLayoutResult>() }
    val measurer = rememberTextMeasurer()
    val accent = LocalAccent.current.soft
    val name = Palette.TextSecondary
    val label = MaterialTheme.typography.labelMedium
    val density = LocalDensity.current.density
    val described = stringResource(Res.string.design_board, card.title, board.frames.size)
    // Before the first drawing in a new size, so the board never shows in the wrong place.
    fun settle(size: IntSize) {
        room = size
        if (!place.fitted) return
        val (scale, x, y) = place.fit(board, size, MARGIN)
        place.scale = scale
        place.x = x
        place.y = y
    }
    LaunchedEffect(board) { if (room != IntSize.Zero) settle(room) }
    fun glide(to: Triple<Float, Float, Float>, fitted: Boolean) {
        val from = Triple(place.scale, place.x, place.y)
        scope.launch {
            animate(0f, 1f, animationSpec = spring(1f, 500f)) { at, _ ->
                place.scale = from.first + (to.first - from.first) * at
                place.x = from.second + (to.second - from.second) * at
                place.y = from.third + (to.third - from.third) * at
            }
            place.fitted = fitted
        }
    }
    Box(modifier.clipToBounds()) {
        Canvas(
            Modifier.fillMaxSize().onSizeChanged(::settle)
                .semantics { contentDescription = described }
                .pointerInput(board) { detectTransformGestures { at, pan, zoom, _ -> place.move(pan); if (zoom != 1f) place.zoom(zoom, at) } }
                .pointerInput(board) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type != PointerEventType.Scroll) continue
                            val change = event.changes.first()
                            if (event.keyboardModifiers.isCtrlPressed) place.zoom(if (change.scrollDelta.y < 0) 1.15f else 1 / 1.15f, change.position)
                            else place.move(Offset(change.scrollDelta.x, change.scrollDelta.y) * -48f)
                            change.consume()
                        }
                    }
                }
                .pointerInput(board) {
                    detectTapGestures(
                        onDoubleTap = { at ->
                            val frame = place.toBoard(at).let { board.at(it.x, it.y)?.first }
                            if (frame == null || !place.fitted) glide(place.fit(board, room, MARGIN), true) else {
                                val size = minOf((room.width - 2 * MARGIN) / frame.width, (room.height - 2 * MARGIN) / frame.height).coerceIn(BoardPlace.MIN, BoardPlace.MAX)
                                glide(Triple(size, room.width / 2f - (frame.left + frame.width / 2) * size, room.height / 2f - (frame.top + frame.height / 2) * size), false)
                            }
                        },
                        onTap = { at ->
                            val pinned = notes.lastOrNull { n ->
                                val frame = board.frames.firstOrNull { it.name == n.frame }
                                frame != null && (Offset((frame.left + n.x) * place.scale + place.x, (frame.top + n.y) * place.scale + place.y) - at).getDistance() < 24.dp.toPx()
                            }
                            if (pinned != null) note = pinned else {
                                val on = place.toBoard(at)
                                point = on
                                chosen = board.at(on.x, on.y, 6.dp.toPx() / place.scale)
                            }
                        },
                    )
                },
        ) {
            withTransform({
                translate(place.x, place.y)
                scale(place.scale, place.scale, Offset.Zero)
            }) { board.frames.forEach { frame(it, texts, measurer) } }
            for (frame in board.frames) {
                val at = Offset(frame.left * place.scale + place.x, frame.top * place.scale + place.y)
                val wide = (frame.width * place.scale).roundToInt()
                if (wide > 40.dp.toPx()) {
                    val text = measurer.measure(frame.name, label.copy(color = name), maxLines = 1, constraints = Constraints(maxWidth = wide))
                    drawText(text, topLeft = at - Offset(0f, text.size.height + 4.dp.toPx()))
                }
            }
            chosen?.let { (frame, shape) ->
                val left = frame.left + (shape?.left ?: 0f)
                val top = frame.top + (shape?.top ?: 0f)
                drawRect(accent, Offset(left * place.scale + place.x, top * place.scale + place.y),
                    Size(((shape?.right ?: frame.width) - (shape?.left ?: 0f)) * place.scale, ((shape?.bottom ?: frame.height) - (shape?.top ?: 0f)) * place.scale), style = Stroke(2.dp.toPx()))
            }
            card.choices.notes.forEachIndexed { i, pinned ->
                val frame = board.frames.firstOrNull { it.name == pinned.frame } ?: return@forEachIndexed
                val at = Offset((frame.left + pinned.x) * place.scale + place.x, (frame.top + pinned.y) * place.scale + place.y)
                drawCircle(accent, 12.dp.toPx(), at)
                val number = measurer.measure("${i + 1}", label.copy(color = Color.Black, fontWeight = FontWeight.Bold))
                drawText(number, topLeft = at - Offset(number.size.width / 2f, number.size.height / 2f))
            }
        }
        val shape = RoundedCornerShape(24.dp)
        Row(
            Modifier.align(Alignment.BottomCenter).padding(12.dp).clip(shape).pane(shape, Palette.MenuSolid, outline = Palette.Hairline)
                .horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val middle = Offset(room.width / 2f, room.height / 2f)
            chosen?.let { (frame, on) ->
                if (onNotes != null) BarButton(Icons.Outlined.AddComment, stringResource(Res.string.design_note)) {
                    note = BoardNote("", frame.name, point.x - frame.left, point.y - frame.top, "", 0)
                }
                if (onAsk != null) AskButton { onAsk((on as? BoardShape.Words)?.text ?: frame.name) }
            }
            BarButton(Icons.Rounded.Remove, stringResource(Res.string.design_smaller)) { place.zoom(1 / 1.3f, middle) }
            Box(
                Modifier.clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClickLabel = stringResource(Res.string.design_fit)) { glide(place.fit(board, room, MARGIN), true) }
                    .heightIn(min = 48.dp).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) { Text("${(place.scale / density * 100).roundToInt()}%", style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary) }
            BarButton(Icons.Rounded.Add, stringResource(Res.string.design_larger)) { place.zoom(1.3f, middle) }
        }
    }
    note?.let { open ->
        var text by remember(open) { mutableStateOf(open.text) }
        GlassDialog(
            onDismissRequest = { note = null },
            title = { Text(stringResource(Res.string.design_note)) },
            text = { OutlinedTextField(text, { text = it.take(1_000) }, Modifier.fillMaxWidth(), placeholder = { Text(stringResource(Res.string.design_note_hint)) }) },
            confirmButton = {
                TextButton(enabled = text.isNotBlank() && onNotes != null, onClick = {
                    val now = System.currentTimeMillis()
                    val kept = open.copy(id = open.id.ifEmpty { UUID.randomUUID().toString() }, text = text.trim(), at = now)
                    onNotes?.invoke(if (open.id.isEmpty()) notes + kept else notes.map { if (it.id == open.id) kept else it })
                    note = null
                }) { Text(stringResource(Res.string.design_note_save)) }
            },
            dismissButton = {
                if (open.id.isEmpty() || onNotes == null) TextButton(onClick = { note = null }) { Text(stringResource(Res.string.cancel)) }
                else TextButton(onClick = { onNotes(notes.filterNot { it.id == open.id }); note = null }) { Text(stringResource(Res.string.delete), color = Palette.Danger) }
            },
        )
    }
}

/** The whole board, small and still. */
@Composable
internal fun BoardPicture(board: Board, modifier: Modifier) {
    val texts = remember(board) { HashMap<BoardShape.Words, TextLayoutResult>() }
    val measurer = rememberTextMeasurer()
    Canvas(modifier) {
        val (size, x, y) = BoardPlace().fit(board, IntSize(this.size.width.toInt(), this.size.height.toInt()), 12.dp.toPx())
        withTransform({
            translate(x, y)
            scale(size, size, Offset.Zero)
        }) { board.frames.forEach { frame(it, texts, measurer) } }
    }
}

private const val MARGIN = 72f

private fun DrawScope.frame(frame: BoardFrame, texts: MutableMap<BoardShape.Words, TextLayoutResult>, measurer: TextMeasurer) = withTransform({ translate(frame.left, frame.top) }) {
    drawRect(Color(frame.background), size = Size(frame.width, frame.height))
    clipRect(0f, 0f, frame.width, frame.height) {
        for (shape in frame.shapes) when (shape) {
            is BoardShape.Box -> {
                val at = Offset(shape.left, shape.top)
                val size = Size(shape.right - shape.left, shape.bottom - shape.top)
                shape.fill?.let { if (shape.oval) drawOval(Color(it), at, size) else drawRoundRect(Color(it), at, size, CornerRadius(shape.radius)) }
                shape.stroke?.let { if (shape.oval) drawOval(Color(it), at, size, style = Stroke(1.5f)) else drawRoundRect(Color(it), at, size, CornerRadius(shape.radius), Stroke(1.5f)) }
            }
            is BoardShape.Line -> drawLine(Color(shape.color), Offset(shape.x1, shape.y1), Offset(shape.x2, shape.y2), shape.width)
            is BoardShape.Words -> {
                val text = texts.getOrPut(shape) {
                    // A design is in its own pixels, whatever text size the user reads at.
                    val style = TextStyle(color = Color(shape.color), fontSize = (shape.size / density / fontScale).sp,
                        fontWeight = FontWeight(shape.weight), textAlign = when (shape.align) { "center" -> TextAlign.Center; "right" -> TextAlign.End; else -> TextAlign.Start })
                    measurer.measure(shape.text, style, constraints = shape.width?.let { Constraints.fixedWidth(it.roundToInt()) } ?: Constraints())
                }
                drawText(text, topLeft = Offset(shape.left, shape.top))
            }
        }
    }
}

/** Takes what is selected to the chat's message box. Nothing is sent. */
@Composable
internal fun AskButton(onClick: () -> Unit) {
    val accent = LocalAccent.current.soft
    Row(
        Modifier.clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.AutoAwesome, null, tint = accent)
        Text(stringResource(Res.string.ask_about), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge, color = accent, maxLines = 1)
    }
}
