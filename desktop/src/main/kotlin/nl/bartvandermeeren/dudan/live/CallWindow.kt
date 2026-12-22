package nl.bartvandermeeren.dudan.live

import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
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
import nl.bartvandermeeren.dudan.desktop.CallAudio
import nl.bartvandermeeren.dudan.desktop.DesktopIcons
import nl.bartvandermeeren.dudan.desktop.ScreenCapture
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.DudanSurface
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.*
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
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
    val shown = LocalWindowShown.current
    val server = settings.server
    LaunchedEffect(server, shown) {
        if (!shown) return@LaunchedEffect
        while (true) {
            try {
                calls.discover(server)
                break
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { delay(30_000) }
        }
    }
    val live = calls.known(server) ?: return
    val name = live.agent.ifBlank { settings.assistantName }
    PlainIconButton(Icons.Rounded.Call, stringResource(Res.string.desktop_call_dial, name),
        onClick = { calls.dial(showMain = {}) { vm.currentId.value } }, size = 44.dp, iconSize = 22.dp)
}

/** The first call on a connection explains the cost. Calls from the overlay, tray and shortcut land here too. */
@Composable
internal fun CallPrompt(vm: MainViewModel) {
    val calls = vm.calls
    val offer = calls.offer ?: return
    val settings by vm.settings.collectAsState()
    val name = offer.capability.agent.ifBlank { settings.assistantName }
    var save by remember(offer) { mutableStateOf(false) }
    GlassDialog(
        onDismissRequest = { calls.offer = null },
        title = { Text(stringResource(Res.string.call_title, name)) },
        text = {
            CallDialogContent(spacing = 12.dp) {
                Text(stringResource(Res.string.call_explanation))
                Text(stringResource(Res.string.desktop_call_privacy, name))
                CallVoiceRow(vm, offer.server, offer.capability)
                Row(Modifier.fillMaxWidth().toggleable(save, role = Role.Checkbox) { save = it }.heightIn(min = 40.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(save, onCheckedChange = null)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(Res.string.call_remember), color = Palette.TextPrimary)
                }
            }
        },
        dismissButton = { TextButton({ calls.offer = null }) { Text(stringResource(Res.string.call_cancel)) } },
        confirmButton = {
            Button({
                calls.offer = null
                calls.begin(offer.server, offer.session(), offer.capability, save)
            }) { Text(stringResource(Res.string.desktop_call_start)) }
        },
    )
}

/** What the server offers, asked here when the main window hasn't yet, as after starting offline. */
@Composable
internal fun knownCall(vm: MainViewModel): LiveCapability? {
    val settings by vm.settings.collectAsState()
    val server = settings.server
    LaunchedEffect(server) {
        if (!settings.isConfigured || settings.harness != Harness.Booper || vm.calls.known(server) != null) return@LaunchedEffect
        try {
            vm.calls.discover(server)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Everything besides calling still works offline.
        }
    }
    return vm.calls.known(server)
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
        val prefs by vm.prefs.collectAsState()
        val server = remember(call) { vm.settings.value.server }
        DudanSurface(vm, remember { OverlayHost() }) {
            CallPanel(
                call,
                audio = CallAudioPicker(prefs.callAudio, ::callDevices, { calls.useMicrophone(call, it) }, { calls.useSpeaker(call, it) }),
                voice = { CallVoiceRow(vm, server, call.capability, duringCall = true) },
            ) { asked ->
                // Only take the screen when the user was looking at the call.
                val front = asked || window.isFocused
                calls.dismiss(call)
                if (front) {
                    vm.openForCall(call.session)
                    showMain()
                }
            }
        }
    }
}

internal class CallAudioPicker(val current: CallAudio, val devices: suspend () -> CallDevices,
                               val microphone: (String) -> Unit, val speaker: (String) -> Unit)

@Composable
internal fun CallPanel(
    call: LiveCall,
    sources: suspend (Boolean) -> List<CallGrant> = ::callSources,
    audio: CallAudioPicker? = null,
    voice: @Composable () -> Unit = {},
    back: (asked: Boolean) -> Unit,
) {
    val state by call.state.collectAsState()
    var picker by remember { mutableStateOf<Sharing?>(null) }
    var devices by remember { mutableStateOf(false) }
    var transcript by remember { mutableStateOf(false) }
    val ended = state.phase == CallPhase.Ended
    val done by rememberUpdatedState(back)
    LaunchedEffect(ended) {
        if (ended && state.problem == null) {
            delay(if (state.work.isEmpty()) 850 else 2_300)
            done(false)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 520.dp
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = if (compact) 12.dp else 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp)) {
            Text(call.name, style = MaterialTheme.typography.headlineSmall, color = Palette.TextPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            CallStatus(state)
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                state.notice?.let { Text(stringResource(it.message()), color = Palette.TextSecondary) }
                val feed = state.frames
                if (feed != null && !state.finished) {
                    val frame by feed.preview.collectAsState()
                    val image = remember(frame) { frame?.let { ScreenCapture.preview(it, 720) } }
                    Text(stringResource(Res.string.desktop_call_sharing, feed.grant.title()), color = Palette.Success,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (image != null) Image(image, null, Modifier.fillMaxWidth().height(162.dp).clip(RoundedCornerShape(14.dp)))
                    else Text(stringResource(Res.string.desktop_call_waiting), color = Palette.TextSecondary)
                } else {
                    val level by call.level.collectAsState()
                    CallOrb(level, state, if (compact || transcript || state.picture != null) 104.dp else 172.dp)
                }
                if (state.finished) {
                    if (state.work.isNotEmpty()) Text(stringResource(Res.string.call_work_end), color = Palette.TextSecondary)
                } else {
                    voice()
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
            if (ended) {
                Button({ done(true) }) { Text(stringResource(Res.string.call_close)) }
            } else {
                if (!state.finished && state.connectedAt != null) {
                    if (state.sharing != Sharing.None || state.switching) {
                        FilledTonalButton({ call.share(Sharing.None) }, Modifier.fillMaxWidth()) {
                            Icon(Icons.AutoMirrored.Rounded.StopScreenShare, null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(Res.string.call_stop_share))
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        CallControl(if (state.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                            stringResource(if (state.muted) Res.string.call_unmute else Res.string.call_mute),
                            active = state.muted) { call.toggleMute() }
                        if (audio != null) CallControl(Icons.Rounded.Headphones, stringResource(Res.string.call_audio)) { devices = true }
                        val sharing = state.connected && !state.switching
                        if (state.video && call.capability.video) CallControl(Icons.Rounded.Videocam, stringResource(Res.string.call_camera),
                            enabled = sharing, active = state.sharing.camera) { picker = Sharing.Front }
                        if (state.video && call.capability.screen) CallControl(Icons.AutoMirrored.Rounded.ScreenShare,
                            stringResource(Res.string.desktop_call_screen), enabled = sharing, active = state.sharing == Sharing.Screen) { picker = Sharing.Screen }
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
    }
    if (devices && audio != null && !state.finished) AudioDevices(audio) { devices = false }
    if (state.connected) picker?.let { kind ->
        SourcePicker(kind, sources, { picker = null }) { grant ->
            picker = null
            call.share(kind, grant)
        }
    }
}

@Composable
private fun RowScope.CallControl(icon: ImageVector, label: String, enabled: Boolean = true, active: Boolean = false, action: () -> Unit) {
    val accent = LocalAccent.current
    Column(
        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(enabled = enabled, role = Role.Button, onClick = action)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(Modifier.size(46.dp).background(if (active) accent.color else Palette.Surface, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = when {
                active -> accent.on
                enabled -> Palette.TextPrimary
                else -> Palette.TextTertiary
            })
        }
        Text(label, maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis,
            color = if (enabled) Palette.TextPrimary else Palette.TextTertiary, style = MaterialTheme.typography.labelMedium)
    }
}

/** A choice moves the running call at once. It only sticks when Windows accepted the device. */
@Composable
private fun AudioDevices(audio: CallAudioPicker, close: () -> Unit) {
    var found by remember { mutableStateOf<CallDevices?>(null) }
    LaunchedEffect(Unit) { found = runCatching { audio.devices() }.getOrDefault(CallDevices(emptyList(), emptyList())) }
    GlassDialog(
        onDismissRequest = close,
        title = { Text(stringResource(Res.string.desktop_call_devices)) },
        text = {
            CallDialogContent {
                val devices = found
                if (devices == null) LinearProgressIndicator()
                else {
                    DeviceGroup(stringResource(Res.string.desktop_live_microphone), devices.microphones, audio.current.microphone, audio.microphone)
                    Spacer(Modifier.height(10.dp))
                    DeviceGroup(stringResource(Res.string.desktop_call_speaker), devices.speakers, audio.current.speaker, audio.speaker)
                }
            }
        },
        dismissButton = {},
        confirmButton = { TextButton(close) { Text(stringResource(Res.string.desktop_call_devices_done)) } },
    )
}

@Composable
private fun DeviceGroup(title: String, names: List<String>, chosen: String, choose: (String) -> Unit) {
    val selected = chosen.takeIf { it in names }.orEmpty()
    Text(title, style = MaterialTheme.typography.labelLarge, color = Palette.TextSecondary)
    Column(Modifier.selectableGroup()) {
        (listOf("") + names).forEach { name ->
            Row(Modifier.fillMaxWidth().selectable(selected == name, role = Role.RadioButton) { choose(name) }
                .heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected == name, null)
                Spacer(Modifier.width(10.dp))
                Text(name.ifEmpty { stringResource(Res.string.desktop_call_device_default) }, color = Palette.TextPrimary)
            }
        }
    }
}

@Composable
private fun CallStatus(state: CallState) {
    val label = when (state.phase) {
        CallPhase.Connecting -> Res.string.call_connecting
        CallPhase.Connected -> when {
            state.muted -> Res.string.call_muted
            state.remaining in 1..59 -> Res.string.call_limit
            else -> Res.string.call_connected
        }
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
    val quiet = state.connected && state.muted
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.phase == CallPhase.Connecting || state.phase == CallPhase.Reconnecting) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        else if (state.connected) Box(Modifier.size(8.dp).background(if (quiet) Palette.Danger else Palette.Success, CircleShape))
        Text(stringResource(label) + clock, color = if (state.problem != null || quiet) Palette.Danger else Palette.TextSecondary)
    }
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
    CallNotice.AudioRoute -> Res.string.desktop_call_device_failed
    CallNotice.Refused -> Res.string.call_denied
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
        val scroll = rememberScrollState()
        Column(Modifier.fillMaxWidth().heightIn(max = (maxHeight - 64.dp).coerceAtLeast(44.dp))
            .verticalScroll(scroll).padding(end = if (scroll.maxValue in 1 until Int.MAX_VALUE) 12.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(spacing), content = content)
        if (scroll.maxValue in 1 until Int.MAX_VALUE) VerticalScrollbar(rememberScrollbarAdapter(scroll),
            Modifier.matchParentSize().wrapContentWidth(Alignment.End), style = LocalScrollbarStyle.current.copy(
                unhoverColor = Palette.TextTertiary.copy(alpha = 0.6f), hoverColor = Palette.TextSecondary))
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
    if (state.selected == null) Text(stringResource(Res.string.call_sending_none), color = Palette.TextSecondary,
        style = MaterialTheme.typography.bodySmall)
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
