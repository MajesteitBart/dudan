package nl.bartvandermeeren.dudan.live

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

internal fun OutputKind.label() = when (this) {
    OutputKind.Phone -> R.string.call_phone
    OutputKind.Loudspeaker -> R.string.call_loudspeaker
    OutputKind.Bluetooth -> R.string.call_bluetooth
    OutputKind.Headset -> R.string.call_headset
    OutputKind.HearingAid -> R.string.call_hearing_aid
}

internal fun OutputKind.icon() = when (this) {
    OutputKind.Phone -> Icons.Rounded.PhoneAndroid
    OutputKind.Loudspeaker -> Icons.AutoMirrored.Rounded.VolumeUp
    OutputKind.Bluetooth -> Icons.Rounded.BluetoothAudio
    OutputKind.Headset -> Icons.Rounded.Headphones
    OutputKind.HearingAid -> Icons.Rounded.Hearing
}

internal fun CallProblem.label() = when (this) {
    CallProblem.Offline -> R.string.call_offline
    CallProblem.Audio -> R.string.call_audio_error
    CallProblem.Interrupted -> R.string.call_interrupted
    CallProblem.Unavailable -> R.string.call_unavailable
    CallProblem.Budget -> R.string.call_budget
    CallProblem.Busy -> R.string.call_busy
    CallProblem.Permission -> R.string.call_permission
    CallProblem.Lost -> R.string.call_lost
    CallProblem.Unconfirmed -> R.string.call_unconfirmed
    CallProblem.Ended -> R.string.call_ended_by_service
}

internal fun CallNotice.label() = when (this) {
    CallNotice.Camera -> R.string.call_camera_error
    CallNotice.Screen -> R.string.call_screen_error
    CallNotice.Refused -> R.string.call_denied
    CallNotice.AudioRoute -> R.string.call_route_error
    CallNotice.NoVideo -> R.string.call_no_video
    CallNotice.Picture -> R.string.call_frame_error
    CallNotice.PicturePending -> R.string.call_capture_soon
    CallNotice.PictureSent -> R.string.call_frame_sent
    CallNotice.NoPicture -> R.string.call_without_image
    CallNotice.Stopped -> R.string.call_stopped
    CallNotice.StopFailed -> R.string.call_stop_error
}

@Composable
internal fun AudioChooser(state: CallState, onSelect: (Int) -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.call_output)) },
        containerColor = Palette.SheetSolid,
        titleContentColor = Palette.TextPrimary,
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                state.outputs.forEach { output ->
                    Row(Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { onSelect(output.id) }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(output.kind.icon(), null, tint = Palette.TextPrimary)
                        Text(stringResource(output.kind.label()), Modifier.weight(1f).padding(horizontal = 12.dp),
                            color = Palette.TextPrimary)
                        RadioButton(selected = state.output?.id == output.id, onClick = null, modifier = Modifier.size(36.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.call_cancel)) } },
    )
}

@Composable
internal fun Captions(name: String, captions: List<Caption>, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(color = Palette.SheetSolid, shape = RoundedCornerShape(28.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.call_transcript), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
                    IconButton(onClick = onClose) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.call_hide_transcript), tint = Palette.TextPrimary)
                    }
                }
                if (captions.isEmpty()) Text(stringResource(R.string.call_words),
                    Modifier.padding(vertical = 24.dp), color = Palette.TextSecondary)
                else LazyColumn(Modifier.heightIn(max = 440.dp).padding(top = 12.dp),
                    reverseLayout = true, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(captions.asReversed()) { caption ->
                        Column {
                            Text(if (caption.caller) stringResource(R.string.call_you) else name,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (caption.caller) Palette.TextSecondary else LocalAccent.current.soft)
                            Text(caption.words, color = Palette.TextPrimary, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RequestImage(request: PictureRequest, state: CallState, call: LiveCall) {
    val enabled = state.connected && !state.sending && !state.switching && !state.selecting
    Column(Modifier.fillMaxWidth().background(Palette.ChromeSolid, RoundedCornerShape(20.dp)).padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(request.question, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary)
        Text(stringResource(R.string.call_sending_none), Modifier.padding(vertical = 6.dp),
            color = Palette.TextSecondary, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
        Button(onClick = call::selectPicture, enabled = enabled && state.frames != null) {
            Icon(Icons.Rounded.AddAPhoto, null, Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(when {
                state.sending -> R.string.call_sending
                state.selecting -> R.string.call_wait_image
                request.source == Sharing.Screen -> R.string.call_choose_frame
                else -> R.string.call_select
            }))
        }
        TextButton(onClick = { call.submitPicture(false) }, enabled = enabled) {
            Text(stringResource(R.string.call_without))
        }
    }
}

@Composable
internal fun ReviewPicture(selection: Selection, onSend: () -> Unit, onDiscard: () -> Unit) {
    val image = remember(selection) { BitmapFactory.decodeByteArray(selection.bytes, 0, selection.bytes.size) }
    Dialog(onDismissRequest = onDiscard, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(color = Palette.SheetSolid, shape = RoundedCornerShape(26.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(20.dp)) {
                val split = image != null && maxWidth >= 480.dp && maxHeight < 480.dp
                val review: @Composable (Modifier) -> Unit = { modifier ->
                    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.call_review), color = Palette.TextPrimary, style = MaterialTheme.typography.titleLarge)
                        Text(selection.request.question, color = Palette.TextPrimary, style = MaterialTheme.typography.bodyLarge)
                        if (!split && image != null) Image(image.asImageBitmap(), null, Modifier.fillMaxWidth().heightIn(max = 320.dp),
                            contentScale = ContentScale.Fit)
                        Text(stringResource(if (image != null) R.string.call_still_detail else R.string.call_frame_error),
                            color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = onSend, enabled = image != null, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                            Text(stringResource(R.string.call_send_frame))
                        }
                        TextButton(onClick = onDiscard, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.call_discard)) }
                    }
                }
                if (split) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Image(checkNotNull(image).asImageBitmap(), null, Modifier.weight(1f),
                            contentScale = ContentScale.Fit)
                        review(Modifier.weight(1f))
                    }
                } else review(Modifier.fillMaxWidth())
            }
        }
    }
}

/** A user must see which request will stop when several lookups are running. */
@Composable
internal fun WorkChooser(state: CallState, onStop: (String) -> Unit, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(color = Palette.SheetSolid, shape = RoundedCornerShape(28.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text(stringResource(R.string.call_work_title), style = MaterialTheme.typography.titleLarge,
                    color = Palette.TextPrimary)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp)) {
                    state.work.forEachIndexed { index, id ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(state.workLabels[id] ?: stringResource(R.string.call_work_number, index + 1),
                                Modifier.weight(1f), color = Palette.TextPrimary)
                            TextButton(onClick = { onStop(id) }) {
                                Text(stringResource(R.string.call_stop_one), color = Palette.Danger)
                            }
                        }
                    }
                }
                TextButton(onClick = onClose, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.call_cancel))
                }
            }
        }
    }
}
