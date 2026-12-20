package nl.bartvandermeeren.dudan.desktop

import androidx.compose.animation.core.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.input.key.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Toolkit
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import nl.bartvandermeeren.dudan.desktop.live.*

internal enum class BarMode { Listening, Hearing, Thinking, Working, Paused, Done, Message, Question, Confirm, Error, Clark }

internal data class AgentBarState(
    val mode: BarMode,
    val text: String = "",
    val approval: LiveApproval? = null,
    val notification: String? = null,
    val progress: Float? = null,
    val replyId: Long = 0,
    val pointing: Boolean = false,
)

internal fun agentBarState(
    session: ConversationState,
    approval: LiveApproval?,
    signal: LiveSessionController.Overlay?,
    pointing: Boolean = false,
): AgentBarState? {
    if (approval != null) return AgentBarState(BarMode.Confirm, approval.detail, approval)
    val working = signal?.state == "acting" || signal?.state == "working"
    if (!working && !session.paused) {
        if (session.transcript.isNotBlank()) return AgentBarState(BarMode.Hearing)
        if (session.thinking > 0) return AgentBarState(BarMode.Thinking, liveText("Thinking…", "Even denken…"))
    }
    session.notice?.let { return AgentBarState(BarMode.Error, it.message()) }
    if (session.reply.isNotBlank()) {
        val mode = when (session.replyKind) {
            ConversationState.ReplyKind.Completed -> BarMode.Done
            ConversationState.ReplyKind.Question -> BarMode.Question
            ConversationState.ReplyKind.Message -> BarMode.Message
        }
        return AgentBarState(mode, session.reply, replyId = session.replyId)
    }
    if (signal?.state == "confirm") return AgentBarState(BarMode.Confirm, signal.caption, progress = signal.progress)
    if (signal?.state == "error") return AgentBarState(BarMode.Error, signal.caption)
    session.clarkNotifications.firstOrNull()?.let { note ->
        val text = if (note.kind == LiveClarkNotificationKind.ApprovalNeeded) {
            liveText("Review in chat", "Controleer in de chat") + "\n" + note.previewText
        } else note.previewText.ifBlank { note.title }
        return AgentBarState(BarMode.Clark, text, notification = note.id)
    }
    if (working) return AgentBarState(BarMode.Working, signal.caption, pointing = pointing)
    if (!session.active) {
        when (signal?.state) {
            null -> return null
            "done" -> return AgentBarState(BarMode.Message, signal.caption)
        }
    }
    if (session.paused) return AgentBarState(BarMode.Paused, liveText("Paused", "Gepauzeerd"))
    if (session.active && !session.connected) return AgentBarState(BarMode.Paused, liveText("Connecting…", "Verbinden…"))
    return AgentBarState(BarMode.Listening)
}

private fun barPosition(monitor: HelperMonitor?, size: DpSize): WindowPosition {
    val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val device = if (monitor == null) MouseInfo.getPointerInfo()?.device else env.screenDevices.firstOrNull {
        val origin = it.defaultConfiguration.bounds
        origin.x == monitor.x && origin.y == monitor.y
    }
    val config = (device ?: env.defaultScreenDevice).defaultConfiguration
    val area = config.bounds
    val top = Toolkit.getDefaultToolkit().getScreenInsets(config).top
    return WindowPosition((area.x + (area.width - size.width.value) / 2).dp, (area.y + top).dp)
}

@Composable
internal fun ApplicationScope.AgentBarWindow(
    bar: AgentBarState,
    monitor: HelperMonitor?,
    scale: Float,
    audioLevel: StateFlow<Float>,
    demoMode: Boolean,
    sendNow: (Long) -> Unit,
    armSendKey: suspend (Long, Boolean) -> Unit,
    submitApproval: (Long, String) -> Unit,
    setEditor: (LiveApprovals.Editor?) -> Unit,
    onRead: () -> Unit,
) {
    // Animate within one transparent peer. Resizing the HWND per frame causes Windows to flicker.
    val size = DpSize(464.dp * scale, 260.dp * scale)
    val position = remember(monitor, size) { barPosition(monitor, size) }
    val state = rememberWindowState(position = position, size = size)
    LaunchedEffect(position, size) {
        state.size = size
        state.position = position
    }
    var unavailable by remember { mutableStateOf(false) }
    if (unavailable) return
    val manual = bar.approval?.takeUnless { it.sendMessage }
    Window(
        onCloseRequest = {}, title = "Dudan Live", state = state, undecorated = true,
        transparent = true, resizable = false, focusable = manual != null, alwaysOnTop = true,
    ) {
        val timed = bar.approval?.sendMessage == true
        val recordable = demoMode && (bar.approval == null || timed)
        LaunchedEffect(window, timed, recordable, manual?.id) {
            runCatching {
                val api = Native.load("user32", CaptureAffinity::class.java)
                val hwnd = Native.getWindowPointer(window)
                // GWL_EXSTYLE is a DWORD even on Win64. Preserve AWT's other style bits.
                val style = api.GetWindowLongW(hwnd, -20)
                // Only an explicit approval field may take focus. All other states
                // stay non-activating, including the clickable timed Send button.
                val base = style or 0x80000 or 0x80
                val flags = when {
                    manual != null -> base and (0x08000000 or 0x20).inv()
                    timed -> (base or 0x08000000) and 0x20.inv()
                    else -> base or 0x08000000 or 0x20
                }
                api.SetWindowDisplayAffinity(hwnd, if (recordable) 0 else 0x11)
                if (manual != null) {
                    setEditor(LiveApprovals.Editor(manual.id, Pointer.nativeValue(hwnd)) { target ->
                        val foreground = api.GetForegroundWindow()
                        target != 0L && (Pointer.nativeValue(foreground) == target ||
                            (foreground == hwnd && api.SetForegroundWindow(Pointer(target))))
                    })
                }
                api.SetWindowLongW(hwnd, -20, flags)
            }.onFailure {
                // Never leave an unconfigured always-on-top peer intercepting desktop clicks.
                unavailable = true
                System.err.println("Live bar unavailable: ${it.javaClass.simpleName}")
            }
        }
        DisposableEffect(window, manual?.id) {
            onDispose { if (manual != null) setEditor(null) }
        }
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density * scale, 1f)) {
            Box(Modifier.fillMaxSize().padding(top = 16.dp), contentAlignment = Alignment.TopCenter) {
                AgentBar(bar, audioLevel, sendNow, armSendKey, submitApproval, onRead)
            }
        }
    }
}

private val surface = Color(0xff0a0a0a)
private val label = TextStyle(color = Color.White, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
private val message = TextStyle(color = Color.White, fontSize = 15.sp, lineHeight = 20.625.sp)

@Composable
internal fun AgentBar(
    bar: AgentBarState,
    audioLevel: StateFlow<Float>,
    sendNow: (Long) -> Unit = {},
    armSendKey: suspend (Long, Boolean) -> Unit = { _, _ -> },
    submitApproval: (Long, String) -> Unit = { _, _ -> },
    onRead: () -> Unit,
) {
    val mode = bar.mode
    val meter = mode == BarMode.Listening || mode == BarMode.Hearing
    val expanded = mode in listOf(BarMode.Message, BarMode.Question, BarMode.Clark, BarMode.Error, BarMode.Confirm)
    val density = LocalDensity.current
    val measure = rememberTextMeasurer()
    val style = if (expanded) message else label
    val maxWidth = if (expanded) 274.dp else 332.dp
    val layout = remember(bar.text, style, maxWidth, density) {
        measure.measure(bar.text, style, constraints = Constraints(maxWidth = with(density) { maxWidth.roundToPx() }),
            softWrap = expanded, maxLines = if (expanded) Int.MAX_VALUE else 1)
    }
    val visible = minOf(5, layout.lineCount)
    val textHeight = if (expanded && visible > 0) with(density) { layout.getLineBottom(visible - 1).toDp() } else 0.dp
    val away = bar.pointing
    val targetWidth = when {
        expanded -> 352.dp
        mode == BarMode.Done -> 54.dp
        meter -> 96.dp
        away -> with(density) { layout.size.width.toDp() } + 42.dp
        else -> with(density) { layout.size.width.toDp() } + 78.dp
    }
    val timed = bar.approval?.sendMessage == true
    val replyHeight = if (timed) 52.dp else if (bar.approval != null) 68.dp else 0.dp
    val targetHeight = if (expanded) maxOf(66.dp, 38.dp + textHeight) + replyHeight else 54.dp
    val width by animateDpAsState(targetWidth, tween(400))
    val height by animateDpAsState(targetHeight, tween(400))
    val inset by animateDpAsState(if (expanded) 15.dp else 9.dp, tween(400))
    val radius by animateDpAsState(if (expanded) 22.dp else 26.dp, tween(400))
    val shape = RoundedCornerShape(radius)
    val read by rememberUpdatedState(onRead)
    LaunchedEffect(bar) {
        if (mode == BarMode.Done) {
            delay(800)
            read()
        }
    }
    Box(Modifier.size(width, height).shadow(10.dp, shape).clip(shape).background(surface)
        .border(1.dp, Color(0xff212121), shape)) {
        if (!away) AgentFace(mode, Modifier.offset(inset, if (expanded) inset else (height - 36.dp) / 2).requiredSize(36.dp))
        if (expanded) {
            key(bar.copy(progress = null)) {
                AgentMessage(bar, layout, textHeight, maxWidth) { read() }
            }
            if (timed) {
                SendButton(bar.approval.id, sendNow, armSendKey, Modifier.offset(16.dp, targetHeight - 60.dp))
            } else bar.approval?.let { request ->
                key(request.id) {
                    ApprovalField(Modifier.offset(16.dp, targetHeight - 76.dp).width(320.dp)) {
                        submitApproval(request.id, it)
                    }
                }
            }
            if (mode == BarMode.Confirm && !timed) ApprovalClock(bar, Modifier.align(Alignment.BottomCenter))
        } else if (meter) {
            LevelMeter(audioLevel, Modifier.align(Alignment.CenterStart).offset(x = 57.dp).size(21.dp, 16.dp)
                .semantics { contentDescription = liveText("Listening", "Luisteren") })
        } else if (mode != BarMode.Done) {
            val available = (width - if (away) 42.dp else 78.dp).coerceAtLeast(0.dp)
            val rowWidth = minOf(available, with(density) { layout.size.width.toDp() })
            val row = Modifier.align(if (away) Alignment.Center else Alignment.CenterStart)
                .offset(x = if (away) 0.dp else 57.dp).width(rowWidth).clipToBounds()
            if (rowWidth > 0.dp) {
                BasicText(bar.text, row, style = label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun AgentMessage(bar: AgentBarState, layout: TextLayoutResult, height: Dp, width: Dp, onRead: () -> Unit) {
    val scroll = remember { Animatable(0f) }
    val reveal = bar.mode == BarMode.Message || bar.mode == BarMode.Clark || bar.mode == BarMode.Question
    val ink = remember { Animatable(1f) }
    var wordStart by remember { mutableIntStateOf(0) }
    var end by remember { mutableIntStateOf(if (reveal) 0 else bar.text.length) }
    val read by rememberUpdatedState(onRead)
    LaunchedEffect(layout) {
        delay(260)
        var words = 0
        for (line in 0 until layout.lineCount) {
            if (line >= 5) {
                val y = layout.getLineBottom(line) - layout.getLineBottom(4)
                scroll.animateTo(y, tween(260))
            }
            val start = layout.getLineStart(line)
            val row = bar.text.substring(start, layout.getLineEnd(line))
            for (match in Regex("\\S+").findAll(row)) {
                words++
                if (reveal) {
                    wordStart = start + match.range.first
                    end = start + match.range.last + 1
                    ink.snapTo(0f)
                    launch { ink.animateTo(1f, tween(145)) }
                }
                delay(maxOf(170L, match.value.length * 22L) + when (match.value.last()) {
                    '.', '?', '!', ':' -> 240L
                    ',' -> 90L
                    else -> 0L
                })
            }
        }
        end = bar.text.length
        // Keep the exact action and recipient visible for the rest of the approval window.
        if (bar.approval != null && scroll.value > 0f) {
            delay(1500)
            scroll.animateTo(0f, tween(400))
        }
        if (bar.mode != BarMode.Question && bar.mode != BarMode.Confirm) {
            delay(maxOf(3000L, 1500L + 60L * words))
            read()
        }
    }
    Box(Modifier.offset(63.dp, 22.dp).wrapContentSize(Alignment.TopStart, unbounded = true)
        .size(width, height).clipToBounds()
        .drawWithContent {
            drawContent()
            if (scroll.isRunning) drawRect(Brush.verticalGradient(listOf(surface, Color.Transparent), endY = 14.dp.toPx()))
        }) {
        BasicText(buildAnnotatedString {
            append(bar.text)
            if (ink.value < 1f && wordStart < end) {
                val haze = 1f - ink.value
                addStyle(SpanStyle(color = Color.White.copy(alpha = ink.value),
                    shadow = Shadow(Color.White.copy(alpha = haze * .65f), blurRadius = 4f * haze)), wordStart, end)
            }
            if (end < length) addStyle(SpanStyle(color = Color.Transparent), end, length)
        }, Modifier.offset { IntOffset(0, -scroll.value.toInt()) }.wrapContentHeight(Alignment.Top, unbounded = true)
            .fillMaxWidth(), style = message)
    }
}

@Composable
private fun ApprovalField(modifier: Modifier, submit: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf(false) }
    var enterDown by remember { mutableStateOf(false) }
    val prompt = liveText("Say or type “bevestig”", "Zeg of typ “bevestig”")
    val hint = if (invalid) liveText("Type only “bevestig”", "Typ alleen “bevestig”") else prompt
    val border = when {
        invalid -> Color(0xffffad82)
        focused -> Color(0xff90baff)
        else -> Color(0xff606060)
    }
    Column(modifier) {
        BasicText(hint, style = label.copy(color = if (invalid) border else Color.White))
        BasicTextField(
            value = text,
            onValueChange = { text = it; invalid = false },
            singleLine = true,
            textStyle = label,
            cursorBrush = SolidColor(Color.White),
            modifier = Modifier.padding(top = 4.dp).fillMaxWidth().height(36.dp)
                .border(1.dp, border, RoundedCornerShape(10.dp))
                .semantics { contentDescription = prompt }
                .onFocusChanged {
                    focused = it.isFocused
                    if (!focused) enterDown = false
                }
                .onPreviewKeyEvent {
                    if (it.key != Key.Enter && it.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                    // Return focus only after release so a held Enter cannot repeat in the target.
                    if (it.type == KeyEventType.KeyDown) enterDown = true
                    if (it.type == KeyEventType.KeyUp && enterDown) {
                        enterDown = false
                        invalid = !isApprovalReply(text)
                        if (!invalid) submit(text)
                    }
                    true
                },
            decorationBox = { field ->
                Row(Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { field() }
                    BasicText("Enter ↵", style = label.copy(color = Color(0xffb3b3b3), fontSize = 12.sp))
                }
            },
        )
    }
}

@Composable
private fun ApprovalClock(bar: AgentBarState, modifier: Modifier) {
    val remaining = remember(bar.approval) { Animatable(1f) }
    LaunchedEffect(bar.approval) {
        val request = bar.approval ?: return@LaunchedEffect
        val elapsed = (System.nanoTime() - request.startedNanos) / 1_000_000L
        val left = (request.timeoutMs - elapsed).coerceIn(0L, request.timeoutMs)
        remaining.snapTo(left.toFloat() / request.timeoutMs)
        remaining.animateTo(0f, tween(left.toInt(), easing = LinearEasing))
    }
    Box(modifier.fillMaxWidth().padding(horizontal = 26.dp).height(2.dp)) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            transformOrigin = TransformOrigin(0f, .5f)
            scaleX = bar.progress ?: remaining.value
        }.background(Color(0x99ff9650)))
    }
}

@Composable
private fun SendButton(
    id: Long,
    sendNow: (Long) -> Unit,
    armSendKey: suspend (Long, Boolean) -> Unit,
    modifier: Modifier,
) {
    var progress by remember(id) { mutableFloatStateOf(0f) }
    var ready by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id) {
        try {
            armSendKey(id, true)
            ready = true
            delay(400) // Let the bar finish expanding before starting the five visible seconds.
            val start = withFrameNanos { it }
            while (progress < 1f) {
                progress = withFrameNanos { ((it - start) / 5_000_000_000f).coerceIn(0f, 1f) }
            }
            sendNow(id)
        } finally {
            withContext(NonCancellable) { armSendKey(id, false) }
        }
    }
    Row(modifier.requiredSize(320.dp, 44.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        val seconds = kotlin.math.ceil((1f - progress) * 5).toInt().coerceAtLeast(1)
        BasicText(liveText("Auto-send in $seconds s\n2× Esc to stop", "Automatisch over $seconds s\n2× Esc om te stoppen"),
            style = label.copy(color = Color(0xffc7c7c7), fontSize = 12.sp, lineHeight = 17.sp))
        Box(Modifier.size(172.dp, 44.dp).clip(RoundedCornerShape(22.dp)).background(Color(0xff154832))
            .drawBehind { drawRect(Color(0xff187647), size = size.copy(width = size.width * progress)) }
            .clickable(enabled = ready, role = androidx.compose.ui.semantics.Role.Button) { sendNow(id) },
            contentAlignment = Alignment.Center) {
            BasicText(liveText("Send now   ↵ Enter", "Nu versturen   ↵ Enter"), style = label)
        }
    }
}
