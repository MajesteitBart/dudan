package nl.bartvandermeeren.dudan.live

import android.app.KeyguardManager
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

private class Dial(val thread: String, val external: Boolean)

internal fun needsLiveApproval(external: Boolean, remembered: Boolean) = external || !remembered

internal fun callLanguage(tag: String) = when (tag.takeWhile { it != '-' && it != '_' }.lowercase()) {
    "en" -> "en"
    "nl" -> "nl"
    else -> "auto"
}

/** Dudan taps, system assistant gestures and the local wake detector can reuse approval. */
@Composable
internal fun liveEntry(
    vm: MainViewModel,
    settings: AppSettings,
    withMic: (() -> Unit) -> Unit,
    cancelDictation: () -> Unit,
): (Boolean) -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var request by remember(settings.server) { mutableStateOf<Dial?>(null) }
    var capability by remember { mutableStateOf<LiveCapability?>(null) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(false) }

    fun proceed(dial: Dial, live: LiveCapability?, rememberApproval: Boolean = false) {
        if (request !== dial) return
        request = null
        withMic {
            scope.launch {
                // Activity results precede onResume. Never queue a dial across a trip to the background.
                val started = withTimeoutOrNull(1_500) {
                    lifecycle.withResumed {
                        if (vm.currentId.value != dial.thread || vm.settings.value?.server != settings.server ||
                            context.getSystemService(KeyguardManager::class.java).isDeviceLocked) return@withResumed false
                        if (live == null) {
                            vm.screen = Screen.Live
                            true
                        } else vm.liveCalls.begin(settings.server, dial.thread, live,
                            callLanguage(settings.speechLanguage), settings.assistantName, rememberApproval)
                    }
                }
                if (started != true) Toast.makeText(context, R.string.call_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    val dial = request
    if (dial != null) {
        var rememberApproval by remember(dial) { mutableStateOf(false) }
        LaunchedEffect(dial) {
            val spinner = launch { delay(250); loading = true }
            try {
                val live = vm.liveCalls.discover(settings)
                if (request !== dial || lifecycle.currentState != Lifecycle.State.RESUMED) {
                    request = null
                } else if (live == null && (settings.pairedRelay || settings.liveOnInvoke) && settings.harness == Harness.Booper) {
                    problem = R.string.call_unsupported
                } else if (live == null || !needsLiveApproval(dial.external, vm.liveCalls.consented(settings.server))) {
                    proceed(dial, live)
                } else capability = live
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                problem = R.string.call_offline
            } finally {
                spinner.cancel()
                loading = false
            }
        }
        val offer = capability
        val error = problem
        if (error != null || loading || offer != null) {
            val accent = LocalAccent.current
            AlertDialog(
                onDismissRequest = { request = null },
                containerColor = Palette.SheetSolid,
                titleContentColor = Palette.TextPrimary,
                textContentColor = Palette.TextSecondary,
                title = {
                    Text(when {
                        error != null -> stringResource(R.string.call_channel)
                        offer != null -> stringResource(R.string.call_title, offer.agent.ifBlank { settings.assistantName })
                        else -> stringResource(R.string.call_check)
                    })
                },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (error != null) Text(stringResource(error))
                        else if (offer != null) Text(stringResource(R.string.call_explanation))
                        else LinearProgressIndicator(Modifier.fillMaxWidth(), color = accent.soft, trackColor = Palette.Surface)
                        if (offer != null) LiveVoicePicker(offer, PushWakes.accountOf(settings.server))
                        if (offer != null && !dial.external) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .toggleable(rememberApproval, role = Role.Checkbox) { rememberApproval = it }
                                    .padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(rememberApproval, onCheckedChange = null,
                                    colors = CheckboxDefaults.colors(checkedColor = accent.color,
                                        checkmarkColor = accent.on, uncheckedColor = Palette.TextSecondary))
                                Text(stringResource(R.string.call_remember), color = Palette.TextPrimary)
                            }
                        }
                        if (offer != null) Button(
                            onClick = { proceed(dial, offer, rememberApproval) },
                            colors = ButtonDefaults.buttonColors(containerColor = accent.color, contentColor = accent.on),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        ) { Text(stringResource(R.string.call_start)) }
                    }
                },
                confirmButton = {
                    if (error != null || offer != null) TextButton(onClick = { proceed(dial, null) }) {
                        Text(stringResource(R.string.call_legacy), color = accent.soft)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { request = null }) { Text(stringResource(R.string.call_cancel), color = Palette.TextPrimary) }
                },
            )
        }
    }
    return { external ->
        if (request?.thread != vm.currentId.value && vm.liveCalls.current.value == null) {
            cancelDictation()
            vm.speaker.stop()
            capability = null
            problem = null
            loading = false
            request = Dial(vm.currentId.value, external)
        }
    }
}
