package nl.bartvandermeeren.dudan.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.desktop.live.LiveCostLedger
import nl.bartvandermeeren.dudan.desktop.live.LiveService
import nl.bartvandermeeren.dudan.desktop.liveText
import nl.bartvandermeeren.dudan.desktop.live.BudgetAlertLevel
import nl.bartvandermeeren.dudan.desktop.live.CursorSpeed
import nl.bartvandermeeren.dudan.desktop.live.DecisionProvider
import nl.bartvandermeeren.dudan.desktop.live.LiveActivationMode
import nl.bartvandermeeren.dudan.desktop.live.LivePhase
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.live.SttProvider
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.CtaButton
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.Segmented
import nl.bartvandermeeren.dudan.ui.components.Toggle
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/**
 * Dudan Live settings: on/off switch, Sign in with ChatGPT for Astra 6.3 Low Fast screen control,
 * DPAPI-encrypted API keys for the Decisions API and voice transcription, push-to-talk key,
 * and safety controls.
 */
@Composable
fun LiveSettingsSection(vm: MainViewModel) {
    val prefs by vm.prefs.collectAsState()
    val live = prefs.live
    val liveState by vm.live.state.collectAsState()
    val scope = rememberCoroutineScope()

    var openAiKey by rememberSaveable(live.openAiApiKey) { mutableStateOf(live.openAiApiKey) }
    var decisionUrl by rememberSaveable(live.decisionEndpoint) { mutableStateOf(live.decisionEndpoint) }
    var decisionKey by rememberSaveable(live.decisionApiKey) { mutableStateOf(live.decisionApiKey) }
    var sttKey by rememberSaveable(live.sttApiKey) { mutableStateOf(live.sttApiKey) }
    var plannerModel by rememberSaveable(live.plannerModel) { mutableStateOf(live.plannerModel) }
    var plannerTier by rememberSaveable(live.plannerServiceTier) { mutableStateOf(live.plannerServiceTier) }
    var plannerBaseUrl by rememberSaveable(live.plannerBaseUrl) { mutableStateOf(live.plannerBaseUrl) }

    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var quickCmd by rememberSaveable { mutableStateOf("") }
    var testingKey by remember { mutableStateOf(false) }
    var keyStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val keysDirty = openAiKey != live.openAiApiKey ||
        decisionUrl != live.decisionEndpoint ||
        decisionKey != live.decisionApiKey ||
        sttKey != live.sttApiKey ||
        plannerModel != live.plannerModel ||
        plannerTier != live.plannerServiceTier ||
        plannerBaseUrl != live.plannerBaseUrl

    fun saveAllFields() {
        vm.update {
            setLivePrefs {
                it.copy(
                    openAiApiKey = openAiKey.trim(),
                    decisionEndpoint = decisionUrl.trim(),
                    decisionApiKey = decisionKey.trim(),
                    sttApiKey = sttKey.trim(),
                    plannerModel = plannerModel.trim().ifBlank { LivePrefs.DEFAULT_PLANNER_MODEL },
                    plannerServiceTier = plannerTier.trim().ifBlank { LivePrefs.DEFAULT_PLANNER_TIER },
                    plannerBaseUrl = plannerBaseUrl.trim().ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL },
                )
            }
        }
    }

    // Card 1: On/off switch and live command runner
    Section {
        Text(
            stringResource(Res.string.desktop_live_intro),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
        )
        Toggle(
            stringResource(Res.string.desktop_live_enable),
            stringResource(Res.string.desktop_live_enable_detail),
            live.enabled,
        ) { on ->
            vm.update { setLivePrefs { it.copy(enabled = on) } }
        }

        GeminiControls(vm)

        val hotkeyLabel = LivePrefs.HOTKEY_PRESETS
            .firstOrNull { it.first.equals(live.hotkey, ignoreCase = true) }?.second
            ?: live.hotkey
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(Res.string.desktop_live_activation_mode),
                style = MaterialTheme.typography.labelMedium,
                color = Palette.TextSecondary,
            )
            Segmented(
                options = listOf(
                    LiveActivationMode.PushToTalk to stringResource(Res.string.desktop_live_mode_ptt),
                    LiveActivationMode.AlwaysOn to stringResource(Res.string.desktop_live_mode_always_on),
                ),
                selected = live.activationMode,
                onSelect = { mode ->
                    if (mode == LiveActivationMode.AlwaysOn && liveState.alwaysOnPaused) {
                        vm.live.setAlwaysOnPaused(false)
                    }
                    vm.update { setLivePrefs { it.copy(activationMode = mode) } }
                },
            )
            Text(
                stringResource(
                    if (live.activationMode == LiveActivationMode.AlwaysOn) Res.string.desktop_live_mode_always_on_detail
                    else Res.string.desktop_live_mode_ptt_detail,
                    hotkeyLabel,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
            )
        }

        if (live.enabled || liveState.phase == LivePhase.Error || liveState.lastTelemetry != null) {
            LiveStatusRow(
                phase = liveState.phase,
                helperRunning = liveState.helperRunning,
                alwaysOnMode = live.enabled && live.activationMode == LiveActivationMode.AlwaysOn,
                alwaysOnPaused = liveState.alwaysOnPaused,
                onToggleAlwaysOnPause = { vm.live.toggleAlwaysOnPaused() },
                errorDetail = liveState.statusText.takeIf { liveState.phase == LivePhase.Error },
                telemetry = liveState.lastTelemetry?.summaryLine(),
                usageSummary = liveState.sessionUsage.takeIf { it.turns > 0 || it.audioSeconds > 0.0 }?.compactSummary(),
                warnUsage = liveState.sessionUsage.alertLevel != BudgetAlertLevel.Normal,
            )
        }

        if (live.enabled) {
            val busy = liveState.phase in setOf(
                LivePhase.Listening,
                LivePhase.Transcribing,
                LivePhase.Thinking,
                LivePhase.Acting,
                LivePhase.Confirming,
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FormField(
                    value = quickCmd,
                    onChange = { quickCmd = it },
                    label = stringResource(Res.string.desktop_live_try_label),
                    placeholder = stringResource(Res.string.desktop_live_try_placeholder),
                    modifier = Modifier.weight(1f),
                    onSubmit = {
                        if (quickCmd.isNotBlank() && !busy) {
                            vm.live.submitTextCommand(quickCmd.trim())
                            quickCmd = ""
                        }
                    },
                )
                if (busy) {
                    CtaButton(
                        stringResource(Res.string.desktop_live_stop),
                        onClick = { vm.live.cancelActive("manual") },
                        icon = Icons.Outlined.Stop,
                    )
                } else {
                    CtaButton(
                        stringResource(Res.string.desktop_live_run),
                        enabled = quickCmd.isNotBlank(),
                        onClick = {
                            vm.live.submitTextCommand(quickCmd.trim())
                            quickCmd = ""
                        },
                        icon = Icons.Outlined.PlayArrow,
                    )
                }
            }
        }
    }

    // Card 2: Sign in with ChatGPT (live screen actions with Astra 6.3 Low Fast)
    Section(title = stringResource(Res.string.desktop_live_chatgpt_title)) {
        if (live.chatGpt.isConnected) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(Palette.Success))
                        Text(
                            stringResource(Res.string.desktop_live_chatgpt_connected, live.chatGpt.displayAccount),
                            style = MaterialTheme.typography.bodyLarge,
                            color = Palette.TextPrimary,
                        )
                    }
                    Text(
                        stringResource(Res.string.desktop_live_chatgpt_connected_detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextSecondary,
                    )
                }
                TextButton(onClick = vm::signOutChatGpt) {
                    Text(stringResource(Res.string.desktop_live_chatgpt_sign_out), color = Palette.TextSecondary)
                }
            }
        } else {
            Text(
                stringResource(Res.string.desktop_live_chatgpt_detail),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
            )
            vm.chatGptError?.let { err ->
                Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    Notice(err, Palette.Danger, error = true)
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (vm.chatGptSigningIn) {
                    TextButton(onClick = vm::cancelChatGptSignIn) {
                        Text(stringResource(Res.string.desktop_live_chatgpt_cancel), color = Palette.TextSecondary)
                    }
                }
                CtaButton(
                    stringResource(
                        if (vm.chatGptSigningIn) Res.string.desktop_live_chatgpt_waiting
                        else Res.string.desktop_live_chatgpt_sign_in,
                    ),
                    enabled = !vm.chatGptSigningIn,
                    icon = Icons.AutoMirrored.Rounded.OpenInNew,
                    busy = if (vm.chatGptSigningIn) {
                        { CircularProgressIndicator(strokeWidth = 2.dp, color = Color.White, modifier = Modifier.size(16.dp)) }
                    } else {
                        null
                    },
                    onClick = vm::signInWithChatGpt,
                )
            }
        }
    }

    // Card 3: API keys (Decisions API and voice transcription)
    Section(title = stringResource(Res.string.desktop_live_keys_title)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Lock, contentDescription = null, tint = Palette.TextTertiary, modifier = Modifier.size(14.dp))
            Text(stringResource(Res.string.desktop_live_keys_detail), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FormField(
                value = openAiKey,
                onChange = {
                    openAiKey = it
                    keyStatus = null
                },
                label = stringResource(Res.string.desktop_live_openai_key),
                placeholder = "sk-...",
                password = true,
                onSubmit = { saveAllFields() },
            )
            Text(
                stringResource(Res.string.desktop_live_openai_key_detail),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
                modifier = Modifier.padding(start = 2.dp),
            )
        }

        keyStatus?.let { (ok, msg) ->
            Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Notice(msg, if (ok) Palette.Success else Palette.Danger, ok = ok, error = !ok)
            }
        }

        val savedText = stringResource(Res.string.desktop_live_keys_saved)
        val okText = stringResource(Res.string.desktop_live_key_ok)
        val rejectedText = stringResource(Res.string.desktop_live_key_rejected)
        val unreachableText = stringResource(Res.string.desktop_live_key_unreachable)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (openAiKey.isNotBlank()) {
                TextButton(
                    enabled = !testingKey,
                    onClick = {
                        saveAllFields()
                        testingKey = true
                        keyStatus = null
                        scope.launch {
                            val res = vm.verifyOpenAiKey(openAiKey, plannerBaseUrl)
                            keyStatus = res.fold(
                                onSuccess = { true to okText },
                                onFailure = { err ->
                                    val msg = err.message.orEmpty()
                                    val userMsg = if ("401" in msg || "403" in msg) rejectedText else unreachableText
                                    false to userMsg
                                },
                            )
                            testingKey = false
                        }
                    },
                ) {
                    if (testingKey) {
                        CircularProgressIndicator(strokeWidth = 2.dp, color = LocalAccent.current.soft, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.size(8.dp))
                    }
                    Text(stringResource(Res.string.desktop_live_test_openai), color = LocalAccent.current.soft)
                }
            }
            CtaButton(
                stringResource(Res.string.desktop_live_save_keys),
                enabled = keysDirty,
                icon = Icons.Rounded.Check,
                onClick = {
                    saveAllFields()
                    keyStatus = true to savedText
                },
            )
        }
    }

    // Card 4: Controls and safety
    Section(title = stringResource(Res.string.desktop_live_controls_title)) {
        HotkeyPresetRow(
            selected = live.hotkey,
            onSelect = { hk -> vm.update { setLivePrefs { it.copy(hotkey = hk) } } },
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(Res.string.desktop_live_cursor_speed),
                style = MaterialTheme.typography.labelMedium,
                color = Palette.TextSecondary,
            )
            Segmented(
                options = listOf(
                    CursorSpeed.Slow to stringResource(Res.string.desktop_live_speed_slow),
                    CursorSpeed.Normal to stringResource(Res.string.desktop_live_speed_normal),
                    CursorSpeed.Fast to stringResource(Res.string.desktop_live_speed_fast),
                    CursorSpeed.Instant to stringResource(Res.string.desktop_live_speed_instant),
                ),
                selected = live.cursorSpeed,
                onSelect = { spd -> vm.update { setLivePrefs { it.copy(cursorSpeed = spd) } } },
            )
        }
    }

    LiveBillingSettings(vm, live, keysDirty, liveState.phase)

    // Card 5: Collapsible providers and models
    Section {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button) { showAdvanced = !showAdvanced }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.desktop_live_advanced), style = MaterialTheme.typography.titleSmall, color = Palette.TextPrimary)
                Text(stringResource(Res.string.desktop_live_advanced_detail), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
            Icon(
                if (showAdvanced) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = Palette.TextSecondary,
            )
        }

        if (showAdvanced) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(Res.string.desktop_live_decision_gate), style = MaterialTheme.typography.labelMedium, color = Palette.TextSecondary)
                    Segmented(
                        options = listOf(
                            DecisionProvider.OpenAiDecisions to "OpenAI",
                            DecisionProvider.JevClef to "Jev / Clef",
                            DecisionProvider.LocalOnly to stringResource(Res.string.desktop_live_local_only),
                        ),
                        selected = live.decisionProvider,
                        onSelect = { p -> vm.update { setLivePrefs { it.copy(decisionProvider = p) } } },
                    )
                }

                if (live.decisionProvider == DecisionProvider.JevClef) {
                    FormField(
                        value = decisionUrl,
                        onChange = { decisionUrl = it },
                        label = stringResource(Res.string.desktop_live_decision_url),
                        placeholder = "https://...",
                        keyboard = KeyboardType.Uri,
                        onSubmit = { saveAllFields() },
                    )
                    FormField(
                        value = decisionKey,
                        onChange = { decisionKey = it },
                        label = stringResource(Res.string.desktop_live_decision_key),
                        password = true,
                        onSubmit = { saveAllFields() },
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(Res.string.desktop_live_stt_provider), style = MaterialTheme.typography.labelMedium, color = Palette.TextSecondary)
                    Segmented(
                        options = listOf(
                            SttProvider.OpenAi to "OpenAI",
                            SttProvider.Mistral to "Mistral",
                        ),
                        selected = live.sttProvider,
                        onSelect = { p -> vm.update { setLivePrefs { it.copy(sttProvider = p) } } },
                    )
                }

                if (live.sttProvider == SttProvider.Mistral) {
                    FormField(
                        value = sttKey,
                        onChange = { sttKey = it },
                        label = stringResource(Res.string.desktop_live_mistral_key),
                        password = true,
                        onSubmit = { saveAllFields() },
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FormField(
                        value = plannerModel,
                        onChange = { plannerModel = it },
                        label = stringResource(Res.string.desktop_live_planner_model),
                        placeholder = LivePrefs.DEFAULT_PLANNER_MODEL,
                        modifier = Modifier.weight(1f),
                        onSubmit = { saveAllFields() },
                    )
                    FormField(
                        value = plannerTier,
                        onChange = { plannerTier = it },
                        label = stringResource(Res.string.desktop_live_planner_tier),
                        placeholder = LivePrefs.DEFAULT_PLANNER_TIER,
                        modifier = Modifier.weight(1f),
                        onSubmit = { saveAllFields() },
                    )
                }

                FormField(
                    value = plannerBaseUrl,
                    onChange = { plannerBaseUrl = it },
                    label = stringResource(Res.string.desktop_live_planner_url),
                    placeholder = LivePrefs.DEFAULT_OPENAI_BASE_URL,
                    keyboard = KeyboardType.Uri,
                    onSubmit = { saveAllFields() },
                )

                if (keysDirty) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { saveAllFields() }) {
                            Text(stringResource(Res.string.desktop_live_save_changes), color = LocalAccent.current.soft)
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            stringResource(Res.string.desktop_live_budget_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = Palette.TextSecondary,
                        )
                        TextButton(onClick = { vm.live.resetSessionContext() }) {
                            Text(stringResource(Res.string.desktop_live_reset_context), color = LocalAccent.current.soft)
                        }
                    }
                    Text(
                        stringResource(Res.string.desktop_live_budget_detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextTertiary,
                    )
                    Text(
                        liveState.sessionUsage.compactSummary(),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = if (liveState.sessionUsage.alertLevel != BudgetAlertLevel.Normal) Palette.SparkAmber else Palette.TextSecondary,
                    )
                }

                if (liveState.recentLogs.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(Res.string.desktop_live_telemetry_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = Palette.TextSecondary,
                        )
                        Text(
                            stringResource(Res.string.desktop_live_telemetry_detail),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextTertiary,
                        )
                        liveState.recentLogs.takeLast(5).reversed().forEach { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = Palette.TextTertiary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveStatusRow(
    phase: LivePhase,
    helperRunning: Boolean,
    alwaysOnMode: Boolean,
    alwaysOnPaused: Boolean,
    onToggleAlwaysOnPause: () -> Unit,
    errorDetail: String?,
    telemetry: String?,
    usageSummary: String?,
    warnUsage: Boolean,
) {
    val dotColor = when (phase) {
        LivePhase.Off -> Palette.TextTertiary
        LivePhase.Idle -> if (alwaysOnMode && alwaysOnPaused) Palette.SparkAmber else if (helperRunning) Palette.Success else Palette.TextTertiary
        LivePhase.Waiting -> Palette.Success
        LivePhase.Listening, LivePhase.Confirming -> Palette.SparkAmber
        LivePhase.Transcribing, LivePhase.Thinking, LivePhase.Acting -> LocalAccent.current.soft
        LivePhase.Error -> Palette.Danger
    }
    val label = when {
        phase == LivePhase.Idle && alwaysOnMode && alwaysOnPaused -> stringResource(Res.string.desktop_live_state_paused)
        phase == LivePhase.Off -> stringResource(Res.string.desktop_live_state_off)
        phase == LivePhase.Idle -> stringResource(Res.string.desktop_live_state_ready)
        phase == LivePhase.Waiting -> stringResource(Res.string.desktop_live_state_waiting)
        phase == LivePhase.Listening -> stringResource(Res.string.desktop_live_state_listening)
        phase == LivePhase.Transcribing -> stringResource(Res.string.desktop_live_state_transcribing)
        phase == LivePhase.Thinking -> stringResource(Res.string.desktop_live_state_thinking)
        phase == LivePhase.Acting -> stringResource(Res.string.desktop_live_state_acting)
        phase == LivePhase.Confirming -> stringResource(Res.string.desktop_live_state_confirming)
        else -> errorDetail?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.desktop_live_state_error)
    }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextPrimary,
                modifier = Modifier.weight(1f),
            )
            if (alwaysOnMode) {
                TextButton(onClick = onToggleAlwaysOnPause) {
                    Text(
                        stringResource(
                            if (alwaysOnPaused) Res.string.desktop_live_resume_listening
                            else Res.string.desktop_live_pause_listening,
                        ),
                        color = LocalAccent.current.soft,
                    )
                }
            }
        }
        if (!telemetry.isNullOrBlank()) {
            Text(
                telemetry,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = Palette.TextSecondary,
            )
        }
        if (!usageSummary.isNullOrBlank()) {
            Text(
                usageSummary,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = if (warnUsage) Palette.SparkAmber else Palette.TextTertiary,
            )
        }
    }
}

@Composable
private fun HotkeyPresetRow(selected: String, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val currentLabel = LivePrefs.HOTKEY_PRESETS
        .firstOrNull { it.first.equals(selected, ignoreCase = true) }?.second
        ?: selected
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(Res.string.desktop_live_hotkey), style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
            Text(stringResource(Res.string.desktop_live_hotkey_detail), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }
        Box {
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button) { open = true }
                    .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(currentLabel, style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = LocalAccent.current.soft, modifier = Modifier.size(18.dp))
            }
            GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                LivePrefs.HOTKEY_PRESETS.forEach { (id, label) ->
                    DropdownMenuItem(
                        text = { Text(label, color = Palette.TextPrimary) },
                        trailingIcon = {
                            if (id.equals(selected, ignoreCase = true)) {
                                Icon(Icons.Rounded.Check, null, tint = LocalAccent.current.soft, modifier = Modifier.size(18.dp))
                            } else {
                                Spacer(Modifier.size(18.dp))
                            }
                        },
                        onClick = {
                            open = false
                            onSelect(id)
                        },
                    )
                }
            }
        }
    }
}

private fun Long.usd() = java.math.BigDecimal.valueOf(this, 6).stripTrailingZeros().toPlainString()

internal fun String.usdMicros(): Long? {
    val value = trim().replace(',', '.')
    if (!Regex("[0-9]{1,13}([.][0-9]{1,6})?").matches(value)) return null
    return runCatching { value.toBigDecimal().movePointRight(6).longValueExact() }.getOrNull()?.takeIf { it > 0 }
}

@Composable
private fun LiveBillingSettings(vm: MainViewModel, live: LivePrefs, keysDirty: Boolean, phase: LivePhase) {
    val ledger = remember { LiveCostLedger() }
    val policy = live.billing
    val current = ledger.month == policy.month
    var selected by remember { mutableStateOf<LiveService?>(null) }
    var used by remember(policy) { mutableStateOf<Long?>(null) }
    var failed by remember(policy) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(policy, phase) {
        if (policy.ledgerId.isNotBlank()) {
            used = withContext(Dispatchers.IO) { runCatching { ledger.usedMicros(policy) }.getOrNull() }
            failed = used == null
        }
    }

    Section(title = stringResource(Res.string.desktop_live_billing)) {
        val planner = if (live.meteredPlanner && (!current || failed || !live.hasPlannerCredentials)) {
            stringResource(Res.string.desktop_live_planner_blocked)
        } else if (live.meteredPlanner) {
            stringResource(Res.string.desktop_live_api_planner, LiveService.Planner.account(live).orEmpty().take(8))
        } else {
            stringResource(Res.string.desktop_live_plan_only)
        }
        Text(planner, style = MaterialTheme.typography.titleSmall, color = Palette.TextPrimary)
        Text(stringResource(Res.string.desktop_live_billing_detail), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        if (current && used != null) {
            Text(stringResource(Res.string.desktop_live_used, used!!.usd(), policy.monthlyMicros.usd(), ledger.month),
                style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary)
        }
        if (failed) Notice(stringResource(Res.string.desktop_live_cost_error), Palette.Danger, error = true)
        if (keysDirty) Text(stringResource(Res.string.desktop_live_save_first), color = Palette.SparkAmber)
        val services = listOf(
            LiveService.Planner to "${live.plannerModel} / ${live.plannerServiceTier}",
            LiveService.Luna to live.decisionModel,
            LiveService.OpenAiSpeech to "gpt-4o-mini-transcribe / whisper-1",
            LiveService.MistralSpeech to "voxtral-mini-latest",
            LiveService.JevClef to "Jev / Clef",
            LiveService.Gemini to live.geminiModel,
        )
        services.forEach { (service, label) ->
            val purpose = when (service) {
                LiveService.Gemini -> liveText("Gemini conversations", "Gesprekken met Gemini")
                LiveService.Planner -> liveText("Screen actions", "Schermacties")
                LiveService.Luna, LiveService.JevClef -> liveText("Interpret commands", "Opdrachten begrijpen")
                LiveService.OpenAiSpeech, LiveService.MistralSpeech -> liveText("Transcribe speech", "Spraak omzetten in tekst")
            }
            val identity = remember(service, live) { service.identity(live) }
            val grant = policy.grants[service]
            if (identity == null && grant == null) return@forEach
            val approved = current && !failed && grant != null && grant.identity == identity
            val host = when (service) {
                LiveService.Planner, LiveService.OpenAiSpeech, LiveService.Luna -> live.plannerBaseUrl
                LiveService.JevClef -> live.decisionEndpoint
                else -> ""
            }.let { runCatching { java.net.URI(it).host }.getOrNull() }
            val status = stringResource(if (approved) Res.string.desktop_live_approved else Res.string.desktop_live_blocked)
            TextButton(onClick = { selected = if (selected == service) null else service }) {
                Text("$purpose ($label) · $status", color = LocalAccent.current.soft)
            }
            if (selected != service) return@forEach
            if (grant != null) {
                TextButton(onClick = {
                    vm.update { setLivePrefs { it.copy(billing = it.billing.without(service)) } }
                }) {
                    Text(stringResource(if (service == LiveService.Planner) Res.string.desktop_live_use_plan else Res.string.desktop_live_revoke))
                }
            }
            if (identity == null || keysDirty) return@forEach
            var monthly by remember(policy, service) { mutableStateOf(policy.monthlyMicros.takeIf { current }?.usd().orEmpty()) }
            var funds by remember(policy, service) { mutableStateOf(policy.providerLimits[service.provider]?.takeIf { current }?.usd().orEmpty()) }
            var price by remember(policy, identity) { mutableStateOf(grant?.takeIf { approved }?.ceilingMicros?.usd().orEmpty()) }
            val cap = monthly.usdMicros()
            val balance = funds.usdMicros()
            val maximum = price.usdMicros()
            Text(stringResource(Res.string.desktop_live_confirm_account, host ?: service.provider, service.account(live).orEmpty().take(8)),
                style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            FormField(monthly, { monthly = it }, stringResource(Res.string.desktop_live_monthly), keyboard = KeyboardType.Decimal)
            FormField(funds, { funds = it }, stringResource(Res.string.desktop_live_funds, service.provider), keyboard = KeyboardType.Decimal)
            FormField(price, { price = it }, stringResource(if (service == LiveService.Gemini) Res.string.desktop_live_connection_price else Res.string.desktop_live_price), keyboard = KeyboardType.Decimal)
            Text(stringResource(Res.string.desktop_live_verify_detail), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            TextButton(
                enabled = cap != null && balance != null && maximum != null && maximum <= minOf(cap, balance),
                onClick = {
                    scope.launch {
                        val updated = withContext(Dispatchers.IO) {
                            runCatching { ledger.approve(live, service, cap!!, balance!!, maximum!!) }.getOrNull()
                        }
                        if (updated == null) failed = true else {
                            vm.update { setLivePrefs { if (it == live) it.copy(billing = updated) else it } }
                            selected = null
                        }
                    }
                },
            ) {
                Text(stringResource(if (service == LiveService.Planner) Res.string.desktop_live_approve_planner else Res.string.desktop_live_approve))
            }
        }
    }
}
