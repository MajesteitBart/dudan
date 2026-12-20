package nl.bartvandermeeren.dudan.live

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

@Composable
internal fun LiveCallScreen(call: LiveCall, onDone: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    fun whileVisible(action: () -> Unit) {
        scope.launch {
            withTimeoutOrNull(1_500) {
                lifecycle.withResumed {
                    if (!context.getSystemService(KeyguardManager::class.java).isDeviceLocked) action()
                }
            }
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) whileVisible { call.share(Sharing.Rear) } else call.notice(CallNotice.Refused)
    }
    val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            whileVisible { call.share(Sharing.Screen, result.data) }
        } else call.notice(CallNotice.Refused)
    }
    CallPanel(call,
        camera = {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                call.share(Sharing.Rear)
            } else camera.launch(Manifest.permission.CAMERA)
        },
        screen = {
            try {
                screen.launch(context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
            } catch (_: RuntimeException) { call.notice(CallNotice.Screen) }
        },
        onDone = onDone,
    )
}

@Composable
internal fun CallPanel(call: LiveCall, camera: () -> Unit, screen: () -> Unit, onDone: () -> Unit) {
    val state by call.state.collectAsStateWithLifecycle()
    var transcript by rememberSaveable(call.token) { mutableStateOf(false) }
    var outputs by remember(call.token) { mutableStateOf(false) }
    val ended = state.phase == CallPhase.Ended
    val sharing = !state.finished && state.sharing != Sharing.None
    val view = LocalView.current
    DisposableEffect(view, sharing) {
        val before = view.keepScreenOn
        if (sharing) view.keepScreenOn = true
        onDispose { if (sharing) view.keepScreenOn = before }
    }
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(ended) {
        if (ended && state.problem == null) {
            delay(if (state.work.isEmpty()) 850 else 2_300)
            done()
        }
    }
    BackHandler { if (ended) done() else call.end() }
    val bg = Palette.Background
    val tint = LocalAccent.current.glow.copy(alpha = if (LocalDark.current) 0.1f else 0.08f)
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(bg, tint, bg)))
        .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        val compact = maxHeight < 600.dp
        val short = maxHeight < 430.dp && maxWidth > 500.dp
        val size = when {
            short -> 86.dp
            compact || state.picture != null -> 120.dp
            maxWidth > 580.dp && maxHeight > 700.dp -> 240.dp
            else -> 194.dp
        }
        Column(Modifier.widthIn(max = if (short) 900.dp else 520.dp).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.GraphicEq, null, Modifier.size(22.dp), tint = LocalAccent.current.soft)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.call_channel), Modifier.weight(1f), color = Palette.TextPrimary,
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!state.finished) TextButton(onClick = { transcript = true }) {
                    Icon(Icons.Rounded.Subtitles, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.call_transcript))
                }
            }
            val controls: @Composable () -> Unit = {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (sharing) ShareStatus(state, call)
                    if (!state.finished) {
                        Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 4.dp else 14.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly) {
                            CircleAction(if (state.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                if (state.muted) R.string.call_unmute else R.string.call_mute, state.connectedAt != null,
                                active = state.muted, description = if (state.muted) R.string.call_muted else R.string.call_mic_on,
                                action = call::toggleMute)
                            val target = state.speakerTarget()
                            val onSpeaker = state.output?.kind == OutputKind.Loudspeaker
                            if (target != null) {
                                CircleAction(Icons.AutoMirrored.Rounded.VolumeUp, R.string.call_loudspeaker,
                                    enabled = true, active = onSpeaker, toggle = true,
                                    action = { call.chooseOutput(target.id) })
                            } else {
                                CircleAction(state.output?.kind?.icon() ?: Icons.AutoMirrored.Rounded.VolumeUp,
                                    state.output?.kind?.label() ?: R.string.call_audio, state.outputs.isNotEmpty(),
                                    active = onSpeaker, description = R.string.call_output, action = { outputs = true })
                            }
                            val enabled = state.connected && state.video && !state.switching
                            if (call.capability.video) CircleAction(Icons.Rounded.Videocam, R.string.call_camera, enabled,
                                active = state.sharing.camera, action = { if (state.sharing.camera) call.share(Sharing.None) else camera() })
                            if (call.capability.screen) CircleAction(Icons.AutoMirrored.Rounded.ScreenShare, R.string.call_screen, enabled,
                                active = state.sharing == Sharing.Screen,
                                action = { if (state.sharing == Sharing.Screen) call.share(Sharing.None) else screen() })
                        }
                    }
                    val ending = state.phase == CallPhase.Ending
                    Button(
                        onClick = { if (ended) done() else call.end() },
                        enabled = !ending,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = if (compact) 4.dp else 14.dp)
                            .heightIn(min = 56.dp),
                        colors = if (ended) ButtonDefaults.buttonColors()
                            else ButtonDefaults.buttonColors(containerColor = Color(0xFFC52D3C), contentColor = Color.White),
                    ) {
                        if (!ended) {
                            Icon(Icons.Rounded.CallEnd, null, Modifier.size(25.dp))
                            Spacer(Modifier.width(10.dp))
                        }
                        Text(stringResource(when {
                            ended -> R.string.call_close
                            ending -> R.string.call_ending
                            else -> R.string.call_hang_up
                        }), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
            val body: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier.verticalScroll(rememberScrollState()).padding(vertical = if (short) 4.dp else 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 12.dp, Alignment.CenterVertically)) {
                    val frames = state.frames?.renderer
                    if (frames != null && state.sharing.camera && !state.finished) {
                        CameraView(frames, state.sharing == Sharing.Front, size)
                    } else CallOrb(call, state, size)
                    Text(call.name, color = Palette.TextPrimary, style = if (compact) MaterialTheme.typography.titleLarge
                        else MaterialTheme.typography.displaySmall, textAlign = TextAlign.Center,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                    CallStatus(state)
                    if (!state.finished) LiveVoicePicker(call.capability, call.voiceAccount, duringCall = true)
                    if (state.work.isNotEmpty()) WorkStatus(state, call)
                    state.picture?.let { RequestImage(it, state, call) }
                    val message = state.problem?.label() ?: state.notice?.label()
                    if (message != null) Text(stringResource(message),
                        Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (state.problem == null) Palette.TextPrimary else Palette.Danger,
                        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
            }
            if (short) Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                body(Modifier.weight(1f).fillMaxHeight())
                Box(Modifier.weight(1f).verticalScroll(rememberScrollState())) { controls() }
            } else {
                body(Modifier.weight(1f).fillMaxWidth())
                controls()
            }
        }
    }

    if (!state.finished) {
        val selected = state.selected
        when {
            selected != null -> ReviewPicture(selected, onSend = { call.submitPicture(true) }, onDiscard = call::clearSelection)
            outputs -> AudioChooser(state, onSelect = { call.chooseOutput(it); outputs = false }, onClose = { outputs = false })
            transcript -> Captions(call.name, state.captions) { transcript = false }
        }
    }
}

@Composable
private fun CallStatus(state: CallState) {
    val phase = stringResource(when (state.phase) {
        CallPhase.Connecting -> R.string.call_connecting
        CallPhase.Connected -> R.string.call_connected
        CallPhase.Reconnecting -> R.string.call_reconnecting
        CallPhase.Ending -> R.string.call_ending
        CallPhase.Ended -> R.string.call_ended
    })
    val status = when {
        state.connected && state.muted -> stringResource(R.string.call_muted)
        state.connected && (state.remaining ?: 61) <= 60 -> stringResource(R.string.call_limit)
        else -> phase
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.phase == CallPhase.Connecting || state.phase == CallPhase.Reconnecting) {
            CircularProgressIndicator(Modifier.size(16.dp), color = LocalAccent.current.soft, strokeWidth = 2.dp)
        } else if (state.connected) {
            Box(Modifier.size(8.dp).background(if (state.muted) Palette.Danger else Palette.Success, CircleShape))
        }
        Text(status, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
            color = if (state.muted && state.connected) Palette.Danger else Palette.TextSecondary,
            style = MaterialTheme.typography.bodyLarge)
        state.connectedAt?.let { start ->
            var seconds by remember(start) { mutableLongStateOf(0L) }
            LaunchedEffect(start, state.finished) {
                while (!state.finished) {
                    seconds = ((SystemClock.elapsedRealtime() - start) / 1000).coerceAtLeast(0)
                    delay(1_000)
                }
            }
            Text(String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60),
                color = Palette.TextPrimary, style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
        }
    }
}

@Composable
private fun CallOrb(call: LiveCall, state: CallState, size: Dp) {
    val value by call.level.collectAsStateWithLifecycle()
    val amplitude by animateFloatAsState(if (state.connected) value else 0f, tween(170), label = "Live levels")
    val accent = LocalAccent.current.glow
    val idle = state.finished || state.phase == CallPhase.Reconnecting
    val edge = if (idle) Color(0xFF686980) else Color(0xFF463BAB)
    val mid = if (idle) Color(0xFF9393A0) else Palette.OrbIndigo
    val light = if (idle) Color(0xFFCCCCD8) else Color(0xFFB7DCFF)
    Canvas(Modifier.size(size)) {
        val r = this.size.minDimension * (0.382f + 0.026f * amplitude)
        drawCircle(Brush.radialGradient(listOf(mid.copy(alpha = 0.58f), Color.Transparent), radius = r * 1.32f), r * 1.32f)
        drawCircle(Brush.radialGradient(listOf(light, mid, edge),
            center = center - Offset(0.39f, 0.58f) * r, radius = r * 1.76f), r)
        drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = 0.82f), Color.Transparent),
            center = center + Offset(0.47f, 0.69f) * r, radius = r * 1.12f), r)
        drawCircle(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.62f), Color.Transparent)), r,
            style = Stroke(width = 1.25.dp.toPx()))
        for (i in -4..4) {
            val x = center.x + i * r * 0.125f
            val h = r * (0.06f + (4 - kotlin.math.abs(i)) * 0.035f + amplitude * if (i % 2 == 0) 0.18f else 0.28f)
            drawLine(Color.White, Offset(x, center.y - h), Offset(x, center.y + h), r * 0.055f, StrokeCap.Round)
        }
    }
}

@Composable
private fun CameraView(frames: FrameHub, front: Boolean, size: Dp) = key(frames) {
    AndroidView(
        modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth().height(size).clip(RoundedCornerShape(24.dp))
            .background(Color.Black),
        factory = { context ->
            SurfaceViewRenderer(context).also { view ->
                view.init(frames.context, null)
                view.setMirror(front)
                view.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                frames.show(view)
            }
        },
        onRelease = { view -> frames.detach(view); view.release() },
    )
}

@Composable
private fun RowScope.CircleAction(icon: ImageVector, label: Int, enabled: Boolean, active: Boolean = false,
                                  description: Int? = null, toggle: Boolean = false, action: () -> Unit) {
    val accent = LocalAccent.current
    val desc = description?.let { stringResource(it) }
    Column(
        Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
            .then(if (toggle) Modifier.toggleable(active, enabled, Role.Switch) { action() }
                else Modifier.clickable(enabled = enabled, role = Role.Button, onClick = action))
            .semantics { if (desc != null) stateDescription = desc }.padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(Modifier.size(54.dp).background(if (active) accent.soft else Palette.Surface, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(26.dp),
                tint = when { !enabled -> Palette.TextTertiary; active -> if (LocalDark.current) Color.Black else Color.White
                    else -> Palette.TextPrimary })
        }
        Text(stringResource(label), maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis,
            color = if (enabled) Palette.TextPrimary else Palette.TextTertiary, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun ShareStatus(state: CallState, call: LiveCall) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Palette.DangerPane)
        .padding(horizontal = 12.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(when (state.sharing) {
            Sharing.Front -> R.string.call_front
            Sharing.Rear -> R.string.call_rear
            else -> R.string.call_screen_on
        }), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelLarge, color = Palette.Danger)
        if (state.sharing.camera) IconButton(enabled = state.connected && !state.switching, onClick = {
            call.share(if (state.sharing == Sharing.Front) Sharing.Rear else Sharing.Front)
        }) { Icon(Icons.Rounded.Cameraswitch, stringResource(R.string.call_flip), tint = Palette.TextPrimary) }
        TextButton(onClick = { call.share(Sharing.None) }) {
            Icon(Icons.Rounded.StopCircle, null, tint = Palette.Danger)
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.call_stop_share), color = Palette.Danger)
        }
    }
}

@Composable
private fun WorkStatus(state: CallState, call: LiveCall) {
    val work = state.work
    var choose by remember { mutableStateOf(false) }
    if (choose && !state.finished) WorkChooser(state, onStop = { choose = false; call.stopWork(it) }, onClose = { choose = false })
    Row(Modifier.clip(CircleShape).background(Palette.ChromeSolid).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!state.finished) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp, color = LocalAccent.current.soft)
        Text(when {
            state.finished -> stringResource(R.string.call_work_end)
            work.size > 1 -> stringResource(R.string.call_work_many, work.size)
            else -> stringResource(R.string.call_work)
        }, Modifier.weight(1f, fill = false).padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall,
            color = Palette.TextPrimary, textAlign = TextAlign.Center)
        if (!state.finished) TextButton(onClick = { if (work.size == 1) call.stopWork(work.single()) else choose = true }) {
            Text(stringResource(if (work.size == 1) R.string.call_work_stop else R.string.call_work_view),
                color = if (work.size == 1) Palette.Danger else LocalAccent.current.soft, style = MaterialTheme.typography.labelMedium)
        }
    }
}
