package nl.bartvandermeeren.dudan.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.awt.Cursor
import kotlin.math.roundToInt
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/**
 * The edge of a pane, as the room the pane takes in dp. It sits at its [goal], apart from the distance it
 * still has to travel. A tap gives it a new goal and lets it glide there; a window that changes size moves
 * it at once. Layout and drawing read where it is [at], so a moving edge recomposes nothing.
 */
@Stable
internal class PaneEdge {
    var goal by mutableFloatStateOf(Float.NaN)
        private set
    private var rest by mutableFloatStateOf(0f)
    private var speed = 0f
    var held by mutableStateOf(false)
        private set
    /** Goes up with everything that can set the edge in motion. */
    var moves by mutableIntStateOf(0)
        private set

    val at: Float get() = if (goal.isNaN()) 0f else (goal + rest).coerceAtLeast(0f)

    fun aim(to: Float, glide: Boolean) {
        if (to == goal) return
        val from = goal + rest
        if (glide && !from.isNaN()) rest = from - to else {
            rest = 0f
            speed = 0f
        }
        goal = to
        moves++
    }

    fun hold() {
        held = true
        speed = 0f
    }

    fun drag(by: Float, range: ClosedFloatingPointRange<Float>) {
        rest = (goal + rest + by).coerceIn(range) - goal
    }

    fun release(speed: Float) {
        held = false
        this.speed = speed
        moves++
    }

    /** Travels the rest of the way. Interrupted, the next move goes on from here at the same speed. */
    suspend fun settle(spec: AnimationSpec<Float>) {
        if (held || rest == 0f) return
        animate(rest, 0f, speed, spec) { value, velocity ->
            rest = value
            speed = velocity
        }
        speed = 0f
    }
}

/** A pane's width in dp for what is in it: the one it ends up with, and the one it has in this frame. */
@Stable
internal class PaneWidth(
    private val panes: PaneState, private val goals: () -> Float, private val lives: () -> Float, private val beyond: () -> Float = { 0f },
) {
    val goal get() = goals()
    val live get() = lives()
    /** The room between this pane and the right side of the window. */
    val after get() = beyond()
    /** The most it can become in this window. */
    val most get() = panes.room
}

internal val LocalPaneWidth = compositionLocalOf<PaneWidth?> { null }

/**
 * Where the chat list, the chat and an open document meet. Text gets the width its pane ends up with on the
 * first frame of a move, so it wraps once and then only slides. Bars and the composer follow the edge.
 */
@Stable
internal class PaneState(listWidth: Float? = null, chatShare: Float? = null, private val save: (Float?, Float) -> Unit = { _, _ -> }) {
    private var listWidth by mutableStateOf(listWidth)
    private var chatShare by mutableFloatStateOf(chatShare ?: PaneSizes.CHAT_SHARE)
    /** The document has the whole window. */
    var full by mutableStateOf(false)

    val list = PaneEdge()
    val document = PaneEdge()
    var room by mutableFloatStateOf(0f)
        private set
    /** The list leaves together with the chat, where otherwise the chat moves over it. */
    var slides by mutableStateOf(false)
        private set
    var motion: AnimationSpec<Float> = Settle
        private set
    private var place: Any? = null
    private var open = false
    private var filled = false

    private var listRest by mutableFloatStateOf(0f)
    private var chatRest by mutableFloatStateOf(0f)
    private var chatFloor by mutableFloatStateOf(0f)
    private var documentRest by mutableFloatStateOf(0f)
    private var documentFloor by mutableFloatStateOf(0f)

    private val held get() = list.held || document.held
    private val chatLive get() = room - list.at - document.at
    /** The least width a pane is drawn at. Under it, its neighbour slides over it. */
    val listSize get() = if (list.held) maxOf(list.at, PaneSizes.LIST_MIN) else listRest
    val chatLeast get() = if (held) PaneSizes.CHAT_MIN else chatFloor
    val documentLeast get() = if (document.held) PaneSizes.DOCUMENT_MIN else documentFloor

    val chatWidth = PaneWidth(this, { if (held) maxOf(chatLive, PaneSizes.CHAT_MIN) else chatRest }, { maxOf(chatLive, chatLeast) }, { document.at })
    val documentWidth = PaneWidth(
        this, { if (document.held) maxOf(document.at, PaneSizes.DOCUMENT_MIN) else documentRest }, { maxOf(document.at, documentLeast) },
    )

    /**
     * Gives the edges their goals, while composing. They glide when the user changed what is open, and are
     * there at once in a window of another size or in another [place].
     */
    fun arrange(room: Float, usualList: Float, wide: Boolean, listShown: Boolean, documentOpen: Boolean, place: Any?) {
        val chose = listWidth
        val share = chatShare
        if (!documentOpen && full) full = false
        val fills = documentOpen && (full || !wide)
        Snapshot.withoutReadObservation {
            val glide = room == this.room && place == this.place
            val list = PaneSizes.list(room, chose, usualList)
            val shared = if (wide && listShown) room - list else room
            val beside = if (wide) PaneSizes.document(shared, share) else room
            val listGoal = if (wide && listShown && !fills) list else 0f
            val together = documentOpen != open || fills != filled
            if (listGoal != this.list.goal) slides = glide && together
            if (together) motion = if (fills || filled) Cover else Train
            else if (listGoal != this.list.goal) motion = Settle

            this.room = room
            this.place = place
            open = documentOpen
            filled = fills
            if (listGoal > 0f) listRest = listGoal
            if (documentOpen) {
                chatRest = if (wide) shared - beside else room
                chatFloor = chatRest
                documentRest = if (fills) room else beside
                documentFloor = beside
            } else {
                chatRest = room - listGoal
                chatFloor = if (chatFloor == 0f) chatRest else minOf(chatFloor, chatRest)
            }
            this.list.aim(listGoal, glide)
            document.aim(if (fills) room else if (documentOpen) beside else 0f, glide)
        }
    }

    fun holdList() {
        slides = false
        list.hold()
    }

    fun dragList(by: Float) = list.drag(by, 0f..PaneSizes.listMax(room - document.at))

    fun releaseList(speed: Float, onHide: () -> Unit) {
        val width = PaneSizes.releaseList(room - document.at, list.at, speed)
        listRest = listSize
        motion = Settle
        list.release(speed)
        if (width == null) onHide() else {
            listWidth = width
            save(width, chatShare)
        }
    }

    fun dragDocument(by: Float) = document.drag(by, 0f..room - list.at)

    fun releaseDocument(speed: Float, onClose: () -> Unit) {
        val shared = room - list.at
        val end = PaneSizes.releaseDocument(shared, document.at, speed)
        documentRest = documentWidth.goal
        documentFloor = documentLeast
        motion = Settle
        document.release(speed)
        when (end) {
            DocumentRest.Closed -> onClose()
            DocumentRest.Full -> full = true
            is DocumentRest.Beside -> {
                chatShare = end.chatShare
                save(listWidth, end.chatShare)
            }
        }
    }

    private companion object {
        /** A document comes or goes and the panes move up together, with a touch of give at the end. */
        val Train = spring(dampingRatio = .8f, stiffness = 380f, visibilityThreshold = .25f)
        /** A document covers the window or uncovers it. */
        val Cover = spring(dampingRatio = 1f, stiffness = 500f, visibilityThreshold = .25f)
        /** The list, and an edge that is let go. */
        val Settle = spring(dampingRatio = 1f, stiffness = 800f, visibilityThreshold = .25f)
    }
}

/** Keeps the edges moving. Once for all the panes in a window. */
@Composable
internal fun PaneMotion(panes: PaneState) {
    LaunchedEffect(panes, panes.list.moves, panes.list.held) { panes.list.settle(panes.motion) }
    LaunchedEffect(panes, panes.document.moves, panes.document.held) { panes.document.settle(panes.motion) }
}

/**
 * The chat list or a section's directory, with [detail] beside it. A [live] detail has the width that is there
 * in each frame and holds its own text still. Any other gets its final width at once and slides.
 */
@Composable
internal fun ListPanes(
    panes: PaneState,
    list: (@Composable () -> Unit)?,
    live: Boolean,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
    detail: @Composable () -> Unit,
) {
    val there by remember(panes) { derivedStateOf { panes.list.goal > 0f || panes.list.at > 0f || panes.list.held } }
    val shown = list != null && there
    Layout(
        modifier = modifier.clipToBounds(),
        content = {
            if (shown) Box(Modifier.layoutId(Pane.List).drawWithContent {
                val edge = if (panes.slides) size.width else minOf(size.width, panes.list.at.dp.toPx())
                clipRect(right = edge) { this@drawWithContent.drawContent() }
            }) { list?.invoke() }
            Box(Modifier.layoutId(Pane.Detail)) { detail() }
            if (shown) PaneHandle(
                edge = panes.list, most = { PaneSizes.listMax(panes.room) }, label = stringResource(Res.string.list_width), enabled = true,
                onHold = panes::holdList, onDrag = panes::dragList, onRelease = { panes.releaseList(it, onHide) },
                modifier = Modifier.layoutId(Pane.Handle),
            )
        },
    ) { measurables, constraints ->
        val edge = if (shown) panes.list.at.dp.roundToPx() else 0
        val rest = if (!shown) 0 else if (live || panes.list.held) edge else panes.list.goal.dp.roundToPx()
        val listWidth = if (shown) panes.listSize.dp.roundToPx() else 0
        val placed = measurables.map {
            when (it.layoutId) {
                Pane.List -> it.measure(constraints.pane(listWidth)) to if (panes.slides) edge - listWidth else 0
                Pane.Handle -> it.measure(constraints.copy(minWidth = 0)).let { handle -> handle to edge - handle.width / 2 }
                else -> it.measure(constraints.pane(constraints.maxWidth - rest)) to edge
            }
        }
        layout(constraints.maxWidth, constraints.maxHeight) { placed.forEach { (pane, x) -> pane.place(x, 0) } }
    }
}

/** The chat, with a document [beside] it or over it. [document] stays until a closed one is out of sight. */
@Composable
internal fun DocumentPanes(
    panes: PaneState,
    beside: Boolean,
    open: Boolean,
    onClose: () -> Unit,
    document: (@Composable () -> Unit)?,
    chat: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box(Modifier.layoutId(Pane.Detail).clipToBounds()) { chat() }
            if (document != null) Box(Modifier.layoutId(Pane.Document)) { document() }
            if (document != null && beside && !panes.full) PaneHandle(
                edge = panes.document, most = { panes.room - panes.list.at }, label = stringResource(Res.string.openui_document_width), enabled = open,
                onHold = panes.document::hold, onDrag = panes::dragDocument, onRelease = { panes.releaseDocument(it, onClose) },
                toTheLeft = true, modifier = Modifier.layoutId(Pane.Handle),
            )
        },
    ) { measurables, constraints ->
        val taken = if (document == null) 0 else panes.document.at.dp.roundToPx()
        val edge = constraints.maxWidth - taken
        val placed = measurables.map {
            when (it.layoutId) {
                Pane.Document -> it.measure(constraints.pane(maxOf(taken, panes.documentLeast.dp.roundToPx()))) to edge
                Pane.Handle -> it.measure(constraints.copy(minWidth = 0)).let { handle -> handle to edge - handle.width / 2 }
                else -> it.measure(constraints.pane(if (document == null) edge else maxOf(edge, panes.chatLeast.dp.roundToPx()))) to 0
            }
        }
        layout(constraints.maxWidth, constraints.maxHeight) { placed.forEach { (pane, x) -> pane.place(x, 0) } }
    }
}

private enum class Pane { List, Detail, Document, Handle }

private fun Constraints.exactly(width: Int) = width.coerceAtLeast(0).let { copy(minWidth = it, maxWidth = it) }

private fun Constraints.pane(width: Int) = Constraints.fixed(width.coerceAtLeast(0), maxHeight)

/**
 * The line between two panes. Its grip shows under the mouse and follows it. The part that reacts lies right of
 * the line, clear of the scrollbar left of it.
 */
@Composable
private fun PaneHandle(
    edge: PaneEdge,
    most: () -> Float,
    label: String,
    enabled: Boolean,
    onHold: () -> Unit,
    onDrag: (Float) -> Unit,
    onRelease: (Float) -> Unit,
    modifier: Modifier,
    toTheLeft: Boolean = false,
) {
    val density = LocalDensity.current.density
    val sign = if (toTheLeft) -1f else 1f
    val drag by rememberUpdatedState(onDrag)
    val state = rememberDraggableState { drag(sign * it / density) }
    var pressed by remember { mutableStateOf(false) }
    val lit = pressed || edge.held
    val pointer = remember { MutableInteractionSource() }
    val hovered by pointer.collectIsHoveredAsState()
    val color by animateColorAsState(if (lit) Palette.TextPrimary else if (hovered) Palette.Outline else Palette.Outline.copy(alpha = 0f), label = "handle")
    val line by animateColorAsState(if (lit) Palette.Outline else Palette.Hairline, label = "line")
    val wide by animateDpAsState(if (lit) 7.dp else 4.dp, label = "width")
    val tall by animateDpAsState(if (lit) 56.dp else 36.dp, label = "height")
    Box(modifier.width(48.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
        Box(Modifier.width(1.dp).fillMaxHeight().background(line))
        if (enabled) {
            val grip = Modifier
                .pointerHoverIcon(PointerIcon(Cursor(Cursor.E_RESIZE_CURSOR)))
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        pressed = true
                        waitForUpOrCancellation()
                        pressed = false
                    }
                }
                .draggable(state, Orientation.Horizontal, onDragStarted = { onHold() }, onDragStopped = { onRelease(sign * it / density) })
            Box(
                Modifier.offset(x = 4.dp).width(10.dp).fillMaxHeight().hoverable(pointer).then(grip).semantics {
                    contentDescription = label
                    progressBarRangeInfo = ProgressBarRangeInfo(edge.goal, 0f..most())
                    setProgress { target ->
                        onHold()
                        onDrag(target - edge.at)
                        onRelease(0f)
                        true
                    }
                },
                contentAlignment = Alignment.Center,
            ) { Box(Modifier.offset(x = (-2).dp).size(wide, tall).background(color, CircleShape)) }
        }
    }
}

/**
 * Centers a column of at most [max] in its pane and gives it all the room it can get in this window, so a
 * moving edge never measures it again. Its [paneText] has the width it ends up with. [onText] hears when
 * that changes, in pixels, before the text is laid out.
 */
@Composable
internal fun Modifier.paneColumn(max: Dp, onText: (was: Int, now: Int) -> Unit = { _, _ -> }): Modifier {
    val pane = LocalPaneWidth.current
    val last = remember(pane) { intArrayOf(0) }
    // Not rememberUpdatedState: two references to one local function are equal, and it would keep the first.
    val changed = remember { arrayOf(onText) }
    changed[0] = onText
    return layout { measurable, constraints ->
        val limit = max.roundToPx()
        val room = constraints.maxWidth
        val text = minOf(limit, pane?.goal?.dp?.roundToPx() ?: room)
        if (text != last[0]) {
            if (last[0] > 0 && text > 0) Snapshot.withoutReadObservation { changed[0](last[0], text) }
            last[0] = text
        }
        val column = measurable.measure(constraints.exactly(minOf(limit, pane?.most?.dp?.roundToPx() ?: room)))
        layout(room, column.height) { column.place(((room - limit) / 2).coerceAtLeast(0), 0) }
    }
}

/** Text in a [paneColumn]: as wide as it is once the pane is at rest. */
@Composable
internal fun Modifier.paneText(max: Dp): Modifier {
    val pane = LocalPaneWidth.current
    return layout { measurable, constraints ->
        val text = measurable.measure(constraints.exactly(minOf(max.roundToPx(), pane?.goal?.dp?.roundToPx() ?: constraints.maxWidth)))
        // The column around it can ask for more width. Reporting less would center the text in that.
        layout(text.width.coerceIn(constraints.minWidth, constraints.maxWidth), text.height) { text.place(0, 0) }
    }
}

/**
 * Holds something at the end of a [paneText] to the edge of its pane while that moves. What takes so much of the
 * width that it would leave the pane on the other side, keeping [clear] free there, stays put as other text does.
 */
@Composable
internal fun Modifier.paneEnd(max: Dp, clear: Dp = 80.dp): Modifier {
    val pane = LocalPaneWidth.current ?: return this
    return layout { measurable, constraints ->
        val content = measurable.measure(constraints)
        layout(content.width, content.height) {
            val column = minOf(max.value, pane.goal).dp.roundToPx()
            val shift = minOf(max.value, pane.live).dp.roundToPx() - column
            content.place(maxOf(shift, minOf(0, content.width + clear.roundToPx() - column)), 0)
        }
    }
}

/** Animates its height, as animateContentSize does, except when another width wraps its text anew. */
@Composable
internal fun Modifier.animateHeight(): Modifier {
    val edge = remember { PaneEdge() }
    val width = remember { intArrayOf(-1) }
    LaunchedEffect(edge.moves) { edge.settle(spring(stiffness = Spring.StiffnessMediumLow)) }
    return clipToBounds().layout { measurable, constraints ->
        val content = measurable.measure(constraints)
        Snapshot.withoutReadObservation { edge.aim(content.height.toFloat(), glide = width[0] == constraints.maxWidth) }
        width[0] = constraints.maxWidth
        layout(content.width, edge.at.roundToInt()) { content.place(0, 0) }
    }
}

/** Leaves room for the window's own buttons, as far as they are over this pane. */
@Composable
internal fun Modifier.windowControlsPadding(): Modifier {
    val pane = LocalPaneWidth.current
    val controls = LocalWindowChrome.current.controlsWidth
    return layout { measurable, constraints ->
        val end = (controls - (pane?.after ?: 0f).dp).coerceAtLeast(0.dp).roundToPx()
        val bar = measurable.measure(constraints.exactly(constraints.maxWidth - end))
        layout(constraints.maxWidth, bar.height) { bar.place(0, 0) }
    }
}

/** Keeps the same passage at the top of a scrolled text when its pane gets another width. */
@Composable
internal fun Modifier.keepPlace(scroll: ScrollState): Modifier {
    val pane = LocalPaneWidth.current ?: return this
    val last = remember(pane) { floatArrayOf(0f) }
    return layout { measurable, constraints ->
        val goal = pane.goal
        val was = Snapshot.withoutReadObservation { scroll.value to scroll.maxValue }
        val text = measurable.measure(constraints)
        if (goal != last[0]) {
            if (last[0] != 0f && was.first > 0) Snapshot.withoutReadObservation {
                val before = was.second + text.height
                val now = scroll.maxValue + text.height
                scroll.dispatchRawDelta((was.first.toFloat() * now / before).roundToInt() - scroll.value.toFloat())
            }
            last[0] = goal
        }
        layout(text.width, text.height) { text.place(0, 0) }
    }
}
