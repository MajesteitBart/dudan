package nl.bartvandermeeren.dudan.live

import androidx.compose.foundation.Image
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.automirrored.rounded.StopScreenShare
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import java.awt.Dimension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.DesktopIcons
import nl.bartvandermeeren.dudan.desktop.ScreenCapture
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.DudanSurface
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.*
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image as SkiaImage

@Composable
internal fun CallAction(vm: MainViewModel) {
    if (!System.getProperty("os.name").startsWith("Windows")) return
    val settings by vm.settings.collectAsState()
    if (!settings.isConfigured || settings.harness != Harness.Booper) return
    val calls = vm.calls
    if (calls.current != null) {
        PlainIconButton(Icons.Rounded.Call, stringResource(Res.string.desktop_call_return),
            onClick = { calls.showWindow?.invoke() }, size = 44.dp, iconSize = 22.dp, tint = Palette.Success)
        return
    }
    val session by vm.currentId.collectAsState()
    val shown = LocalWindowShown.current
    val server = settings.server
    var capability by remember(server) { mutableStateOf<LiveCapability?>(null) }
    LaunchedEffect(server, shown) {
        if (!shown) return@LaunchedEffect
        while (true) {
            try {
                capability = calls.discover(server)
                break
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { delay(30_000) }
        }
    }
    val live = capability ?: return
    val name = live.agent.ifBlank { settings.assistantName }
    val account = remember(server) { server.placementAccount() }
    var prompt by remember(session, server) { mutableStateOf(false) }
    PlainIconButton(Icons.Rounded.Call, stringResource(Res.string.desktop_call_dial, name), onClick = {
        if (account in vm.prefs.value.callApprovals) calls.begin(server, session, live, false)
        else prompt = true
    }, size = 44.dp, iconSize = 22.dp)
    if (prompt) {
        var save by remember { mutableStateOf(false) }
        GlassDialog(
            onDismissRequest = { prompt = false },
            title = { Text(stringResource(Res.string.call_title, name)) },
            text = {
                CallDialogContent(spacing = 12.dp) {
                    Text(stringResource(Res.string.call_explanation))
                    Text(stringResource(Res.string.desktop_call_privacy, name))
                    Row(Modifier.fillMaxWidth().toggleable(save, role = Role.Checkbox) { save = it }.heightIn(min = 40.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(save, onCheckedChange = null)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(Res.string.call_remember), color = Palette.TextPrimary)
                    }
                }
            },
            dismissButton = { TextButton({ prompt = false }) { Text(stringResource(Res.string.call_cancel)) } },
            confirmButton = {
                Button({
                    prompt = false
                    calls.begin(server, session, live, save)
                }) { Text(stringResource(Res.string.desktop_call_start)) }
            },
        )
    }
}

@Composable
internal fun CallWindow(vm: MainViewModel, showMain: () -> Unit) {
    val calls = vm.calls
    val call = calls.current ?: return
    val windowState = rememberWindowState(size = DpSize(472.dp, 575.dp), position = WindowPosition(Alignment.Center))
    Window(
        title = "dudan · ${call.name}",
        state = windowState,
        onCloseRequest = {
            if (call.state.value.phase == CallPhase.Ended) calls.dismiss(call) else call.end()
        },
    ) {
        DisposableEffect(window) {
            window.minimumSize = Dimension(410, 440)
            window.iconImages = DesktopIcons.windowImages
            calls.showWindow = { windowState.isMinimized = false; window.toFront(); window.requestFocus() }
            onDispose { calls.showWindow = null }
        }
        DudanSurface(vm, remember { OverlayHost() }) {
            CallPanel(call) {
                calls.dismiss(call)
                vm.openSession(call.session)
                showMain()
            }
        }
    }
}

@Composable
internal fun CallPanel(
    call: LiveCall,
    sources: suspend (Boolean) -> List<CallGrant> = ::callSources,
    back: () -> Unit,
) {
    val state by call.state.collectAsState()
    var picker by remember { mutableStateOf<Sharing?>(null) }
    var transcript by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(call.name, style = MaterialTheme.typography.headlineSmall, color = Palette.TextPrimary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        CallStatus(state)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            state.notice?.let { Text(stringResource(it.message()), color = Palette.TextSecondary) }
            if (!state.finished) {
                val feed = state.frames
                if (feed != null) {
                    val frame by feed.preview.collectAsState()
                    val image = remember(frame) { frame?.let { ScreenCapture.preview(it, 720) } }
                    Text(stringResource(Res.string.desktop_call_sharing, feed.grant.title()), color = Palette.Success,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (image != null) Image(image, null, Modifier.fillMaxWidth().height(162.dp).clip(RoundedCornerShape(14.dp)))
                    else Text(stringResource(Res.string.desktop_call_waiting), color = Palette.TextSecondary)
                } else if (state.connected) {
                    val level by call.level.collectAsState()
                    Icon(if (state.muted) Icons.Rounded.MicOff else Icons.Rounded.GraphicEq,
                        stringResource(if (state.muted) Res.string.call_muted else Res.string.call_mic_on),
                        Modifier.padding(vertical = 22.dp).size(72.dp), tint = Palette.TextSecondary)
                    LinearProgressIndicator(progress = { level }, modifier = Modifier.width(146.dp))
                }
                if (state.picture != null) PictureActions(call, state)
                for ((index, id) in state.work.withIndex()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(state.workLabels[id] ?: stringResource(Res.string.call_work_number, index + 1), Modifier.weight(1f), color = Palette.TextPrimary)
                        TextButton({ call.stopWork(id) }) { Text(stringResource(Res.string.call_work_stop)) }
                    }
                }
                if (state.connectedAt != null) {
                    TextButton({ transcript = !transcript }) {
                        Text(stringResource(if (transcript) Res.string.call_hide_transcript else Res.string.call_transcript))
                    }
                    if (transcript) {
                        if (state.captions.isEmpty()) Text(stringResource(Res.string.call_words), color = Palette.TextSecondary)
                        state.captions.forEach {
                            Text((if (it.caller) stringResource(Res.string.call_you) else call.name) + " · " + it.words,
                                Modifier.fillMaxWidth(), color = Palette.TextPrimary)
                        }
                    }
                }
            }
        }
        if (state.phase == CallPhase.Ended) {
            Button(back) { Text(stringResource(Res.string.call_close)) }
        } else {
            if (!state.finished && state.connectedAt != null) {
                if (state.sharing != Sharing.None || state.switching) {
                    FilledTonalButton({ call.share(Sharing.None) }, Modifier.fillMaxWidth()) {
                        Icon(Icons.AutoMirrored.Rounded.StopScreenShare, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(Res.string.call_stop_share))
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    val padding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                    TextButton({ call.toggleMute() }, contentPadding = padding) {
                        Icon(if (state.muted) Icons.Rounded.Mic else Icons.Rounded.MicOff, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(if (state.muted) Res.string.call_unmute else Res.string.call_mute))
                    }
                    if (state.video && call.capability.video) TextButton({ picker = Sharing.Front }, enabled = state.connected && !state.switching,
                        contentPadding = padding) {
                        Icon(Icons.Rounded.Videocam, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(Res.string.call_camera))
                    }
                    if (state.video && call.capability.screen) TextButton({ picker = Sharing.Screen }, enabled = state.connected && !state.switching,
                        contentPadding = padding) {
                        Icon(Icons.AutoMirrored.Rounded.ScreenShare, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(Res.string.desktop_call_screen))
                    }
                }
            }
            Button({ call.end() }, enabled = !state.finished, colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xffbb2837), contentColor = Color.White)) {
                Icon(Icons.Rounded.CallEnd, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(Res.string.call_hang_up))
            }
        }
    }
    if (state.connected) picker?.let { kind ->
        SourcePicker(kind, sources, { picker = null }) { grant ->
            picker = null
            call.share(kind, grant)
        }
    }
}

@Composable
private fun CallStatus(state: CallState) {
    val label = when (state.phase) {
        CallPhase.Connecting -> Res.string.call_connecting
        CallPhase.Connected -> if (state.remaining in 1..59) Res.string.call_limit else Res.string.call_connected
        CallPhase.Reconnecting -> Res.string.call_reconnecting
        CallPhase.Ending -> Res.string.call_ending
        CallPhase.Ended -> when (state.problem) {
            CallProblem.Audio -> Res.string.call_audio_error
            CallProblem.Budget -> Res.string.call_budget
            CallProblem.Busy -> Res.string.call_busy
            CallProblem.Lost -> Res.string.call_lost
            CallProblem.Offline -> Res.string.call_offline
            CallProblem.Unconfirmed -> Res.string.call_unconfirmed
            CallProblem.Ended -> Res.string.call_ended_by_service
            null -> Res.string.call_ended
            else -> Res.string.call_unavailable
        }
    }
    var seconds by remember { mutableLongStateOf(0L) }
    LaunchedEffect(state.connectedAt, state.finished) {
        val start = state.connectedAt ?: return@LaunchedEffect
        while (!state.finished) {
            seconds = (System.nanoTime() / 1_000_000 - start).coerceAtLeast(0) / 1000
            delay(1000)
        }
    }
    val clock = if (state.connectedAt != null && !state.finished) " · %02d:%02d".format(seconds / 60, seconds % 60) else ""
    Text(stringResource(label) + clock, color = if (state.problem != null) Palette.Danger else Palette.TextSecondary)
}

private fun CallNotice.message() = when (this) {
    CallNotice.Camera -> Res.string.call_camera_error
    CallNotice.Screen -> Res.string.call_screen_error
    CallNotice.NoVideo -> Res.string.call_no_video
    CallNotice.Picture -> Res.string.call_frame_error
    CallNotice.PicturePending -> Res.string.call_capture_soon
    CallNotice.PictureSent -> Res.string.call_frame_sent
    CallNotice.NoPicture -> Res.string.call_without_image
    CallNotice.Stopped -> Res.string.call_stopped
    CallNotice.StopFailed -> Res.string.call_stop_error
    else -> Res.string.call_denied
}

@Composable
private fun CallGrant.title() = when {
    this is CallGrant.Desktop && !window -> stringResource(Res.string.desktop_call_display, id.toInt() + 1) +
        if (label.isBlank()) "" else " · $label"
    else -> label
}

@Composable
private fun CallDialogContent(spacing: androidx.compose.ui.unit.Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Reserve the action row and its spacing even when large text wraps the title.
        Column(Modifier.fillMaxWidth().heightIn(max = (maxHeight - 64.dp).coerceAtLeast(44.dp))
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

@Composable
private fun SourcePicker(
    kind: Sharing,
    sources: suspend (Boolean) -> List<CallGrant>,
    dismiss: () -> Unit,
    share: (CallGrant) -> Unit,
) {
    val camera = kind.camera
    var choices by remember { mutableStateOf<List<CallGrant>?>(null) }
    var chosen by remember { mutableStateOf<CallGrant?>(null) }
    LaunchedEffect(kind) { choices = runCatching { sources(camera) }.getOrDefault(emptyList()) }
    GlassDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (camera) Res.string.desktop_call_pick_camera else Res.string.desktop_call_pick_screen)) },
        text = {
            CallDialogContent {
                if (choices == null) LinearProgressIndicator()
                if (choices?.isEmpty() == true) Text(stringResource(Res.string.desktop_call_empty))
                choices.orEmpty().forEach { source ->
                    Row(Modifier.fillMaxWidth().selectable(chosen == source, role = Role.RadioButton) { chosen = source }
                        .heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(chosen == source, null)
                        Spacer(Modifier.width(10.dp))
                        Text(source.title(), color = Palette.TextPrimary)
                    }
                }
            }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.call_cancel)) } },
        confirmButton = { Button({ chosen?.let(share) }, enabled = chosen != null) { Text(stringResource(Res.string.desktop_call_share)) } },
    )
}

@Composable
private fun PictureActions(call: LiveCall, state: CallState) {
    val request = state.picture ?: return
    Text(request.question, color = Palette.TextPrimary)
    val selection = state.selected
    val enabled = state.connected && !state.sending && !state.selecting
    if (selection == null) {
        TextButton(call::selectPicture, enabled = enabled) {
            Text(stringResource(if (request.source.camera) Res.string.call_select else Res.string.call_choose_frame))
        }
    } else {
        val image = remember(selection) { SkiaImage.makeFromEncoded(selection.bytes).toComposeImageBitmap() }
        Image(image, stringResource(Res.string.call_review), Modifier.fillMaxWidth().height(210.dp))
        Text(stringResource(Res.string.call_still_detail), color = Palette.TextSecondary)
        Row {
            TextButton(call::clearSelection) { Text(stringResource(Res.string.call_discard)) }
            Button({ call.submitPicture(true) }, enabled = enabled) { Text(stringResource(Res.string.call_send_frame)) }
        }
    }
    TextButton({ call.submitPicture(false) }, enabled = enabled) { Text(stringResource(Res.string.call_without)) }
}
