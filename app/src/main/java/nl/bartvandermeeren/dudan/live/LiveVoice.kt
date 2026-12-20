package nl.bartvandermeeren.dudan.live

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

private fun Context.voicePrefs() = getSharedPreferences("live-voices", Context.MODE_PRIVATE)

internal fun LiveCapability.savedVoice(context: Context, account: String) =
    supportedVoice(context.voicePrefs().getString(account, null))

@Composable
internal fun LiveVoiceSettings(calls: LiveCalls, settings: AppSettings) {
    if (settings.harness != Harness.Booper || !settings.isConfigured) return
    key(settings.server) {
        val live by produceState<LiveCapability?>(null) {
            try {
                value = calls.discover(settings)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline voice settings for read-aloud replies are still available.
            }
        }
        live?.let { LiveVoicePicker(it, PushWakes.accountOf(settings.server)) }
        var remembered by remember { mutableStateOf(calls.consented(settings.server)) }
        if (remembered) {
            TextButton(onClick = {
                calls.forgetApproval(settings.server)
                remembered = false
            }) {
                Text(stringResource(R.string.call_ask_again), color = LocalAccent.current.soft)
            }
        }
    }
}

private fun String.displayName() = replaceFirstChar { it.uppercaseChar() }

@Composable
internal fun LiveVoicePicker(live: LiveCapability, account: String, duringCall: Boolean = false) {
    if (live.voices.isEmpty()) return
    val context = LocalContext.current
    var voice by remember(account, live) { mutableStateOf(live.savedVoice(context, account)) }
    var open by remember(account) { mutableStateOf(false) }
    val automatic = stringResource(R.string.call_voice_default)
    val fallback = live.defaultVoice?.let { stringResource(R.string.call_voice_named_default, it.displayName()) } ?: automatic
    val title = stringResource(if (duringCall) R.string.call_next_voice else R.string.call_voice)
    TextButton(onClick = { open = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
        Text(title, color = Palette.TextPrimary)
        Spacer(Modifier.width(10.dp))
        Text((voice ?: live.defaultVoice)?.displayName() ?: automatic, color = LocalAccent.current.soft)
        Icon(Icons.Rounded.ExpandMore, null, tint = LocalAccent.current.soft)
    }
    if (!open) return
    fun choose(id: String?) {
        context.voicePrefs().edit().putString(account, id).apply()
        voice = id
        open = false
    }
    AlertDialog(
        onDismissRequest = { open = false },
        containerColor = Palette.SheetSolid,
        titleContentColor = Palette.TextPrimary,
        title = { Text(title) },
        text = {
            Column {
                if (duringCall) Text(stringResource(R.string.call_voice_later),
                    Modifier.padding(bottom = 12.dp), color = Palette.TextSecondary)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp).selectableGroup()) {
                    item { VoiceOption(fallback, voice == null) { choose(null) } }
                    items(live.voices, key = { it }) { id ->
                        VoiceOption(id.displayName(), voice == id) { choose(id) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.call_cancel)) } },
    )
}

@Composable
private fun VoiceOption(name: String, selected: Boolean, select: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).selectable(selected, role = Role.RadioButton, onClick = select),
        verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), color = Palette.TextPrimary, style = MaterialTheme.typography.bodyLarge)
        RadioButton(selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = LocalAccent.current.soft))
    }
}
