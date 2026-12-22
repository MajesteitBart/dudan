package nl.bartvandermeeren.dudan.live

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.settings.Section
import nl.bartvandermeeren.dudan.ui.settings.VoicePicker
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

private fun String.displayName() = replaceFirstChar { it.uppercaseChar() }

/** The voices come from the server. A running call keeps the one it started with. */
@Composable
internal fun CallVoiceRow(vm: MainViewModel, server: HermesApi.ServerConfig, live: LiveCapability, duringCall: Boolean = false) {
    if (live.voices.isEmpty()) return
    val prefs by vm.prefs.collectAsState()
    val account = remember(server) { server.placementAccount() }
    val fallback = live.defaultVoice?.let { stringResource(Res.string.call_voice_named_default, it.displayName()) }
        ?: stringResource(Res.string.call_voice_default)
    ChoiceRow(
        stringResource(if (duringCall) Res.string.call_next_voice else Res.string.call_voice),
        listOf("" to fallback) + live.voices.map { it to it.displayName() },
        live.supportedVoice(prefs.callVoices[account]).orEmpty(),
        note = if (duringCall) stringResource(Res.string.call_voice_later) else null,
    ) { id -> vm.update { setCallVoice(account, id.ifEmpty { null }) } }
}

@Composable
private fun ChoiceRow(title: String, options: List<Pair<String, String>>, selected: String, note: String? = null, choose: (String) -> Unit) {
    // Large text moves the choice below its label.
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.padding(end = 12.dp), color = Palette.TextPrimary, style = MaterialTheme.typography.bodyLarge)
        VoicePicker(options, selected, note, choose)
    }
}

@Composable
internal fun CallSettings(vm: MainViewModel, settings: AppSettings) {
    if (settings.harness != Harness.Booper || !settings.isConfigured) return
    val server = settings.server
    val prefs by vm.prefs.collectAsState()
    LaunchedEffect(server) {
        if (vm.calls.known(server) == null) try {
            vm.calls.discover(server)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The other settings still work offline.
        }
    }
    val live = vm.calls.known(server)
    val account = remember(server) { server.placementAccount() }
    val approved = account in prefs.callApprovals
    if (live == null && !approved) return
    Section(title = stringResource(Res.string.call_channel)) {
        if (live != null) {
            CallVoiceRow(vm, server, live)
            ChoiceRow(stringResource(Res.string.speech_language),
                listOf("" to stringResource(Res.string.voices_automatic), "nl" to "Nederlands", "en" to "English"), prefs.callLanguage) {
                vm.update { setCallLanguage(it) }
            }
        }
        if (approved) TextButton(onClick = { vm.update { setCallApproval(account, false) } }, contentPadding = PaddingValues(0.dp)) {
            Text(stringResource(Res.string.call_ask_again))
        }
    }
}
