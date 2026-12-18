package nl.bartvandermeeren.dudan.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.desktop.live.BudgetAlertLevel
import nl.bartvandermeeren.dudan.desktop.live.CursorSpeed
import nl.bartvandermeeren.dudan.desktop.live.ConversationProvider
import nl.bartvandermeeren.dudan.desktop.live.DecisionProvider
import nl.bartvandermeeren.dudan.desktop.live.LiveAudioDevices
import nl.bartvandermeeren.dudan.desktop.live.LivePhase
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.live.LiveRule
import nl.bartvandermeeren.dudan.desktop.live.LiveRuleKind
import nl.bartvandermeeren.dudan.desktop.live.SttProvider
import nl.bartvandermeeren.dudan.desktop.live.StreamingPlanner
import nl.bartvandermeeren.dudan.desktop.liveText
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
 * Unified Dudan Live settings:
 * 1. Dudan Live (single switch, inline screen control, Start/Stop Live, status & quick command)
 * 2. OpenAI connection (DPAPI-encrypted API key + optional secondary ChatGPT sign-in)
 * 3. Active rules & shortcuts (shown when session rules exist, one-click removal)
 * 4. Controls & safety (hotkey, cursor speed, sensitive-action confirmation)
 * 5. Advanced (collapsed by default: planner model, reasoning effort, speed tier, routing, budget, logs)
 */
@Composable
fun LiveSettingsSection(vm: MainViewModel) {
    val prefs by vm.prefs.collectAsState()
    val live = prefs.live
    val liveState by vm.live.state.collectAsState()
    val session by vm.live.conversation.state.collectAsState()
    val scope = rememberCoroutineScope()

    var openAiKey by rememberSaveable(live.openAiApiKey) { mutableStateOf(live.openAiApiKey) }
    var typeSafeKey by remember(live.typeSafeApiKey) { mutableStateOf(live.typeSafeApiKey) }
    var openRouterKey by remember(live.openRouterApiKey) { mutableStateOf(live.openRouterApiKey) }
    var decisionUrl by rememberSaveable(live.decisionEndpoint) { mutableStateOf(live.decisionEndpoint) }
    var decisionKey by rememberSaveable(live.decisionApiKey) { mutableStateOf(live.decisionApiKey) }
    var sttKey by rememberSaveable(live.sttApiKey) { mutableStateOf(live.sttApiKey) }
    var plannerModel by rememberSaveable(live.plannerModel) { mutableStateOf(live.plannerModel) }
    var plannerBaseUrl by rememberSaveable(live.plannerBaseUrl) { mutableStateOf(live.plannerBaseUrl) }

    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var quickCmd by rememberSaveable { mutableStateOf("") }
    var testingKey by remember { mutableStateOf(false) }
    var keyStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val keysDirty = openAiKey != live.openAiApiKey ||
        typeSafeKey != live.typeSafeApiKey || openRouterKey != live.openRouterApiKey ||
        decisionUrl != live.decisionEndpoint ||
        decisionKey != live.decisionApiKey ||
        sttKey != live.sttApiKey ||
        plannerModel != live.plannerModel ||
        plannerBaseUrl != live.plannerBaseUrl

    fun saveAllFields() {
        vm.update {
            setLivePrefs {
                it.copy(
                    openAiApiKey = openAiKey.trim(),
                    typeSafeApiKey = typeSafeKey.trim(),
                    openRouterApiKey = openRouterKey.trim(),
                    decisionEndpoint = decisionUrl.trim(),
                    decisionApiKey = decisionKey.trim(),
                    sttApiKey = sttKey.trim(),
                    plannerModel = plannerModel.trim().ifBlank { LivePrefs.DEFAULT_PLANNER_MODEL },
                    plannerBaseUrl = plannerBaseUrl.trim().ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL },
                )
            }
        }
    }

    // Card 1: Dudan Live (unified switch + inline screen access + session controls + status + try command)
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

        val demoMode by vm.live.demoMode.collectAsState()
        Toggle(
            liveText("Demo mode for OBS", "Demomodus voor OBS"),
            liveText(
                "Show the Live bar, cursor and annotations in screen recordings. Applies to all recording apps until Dudan closes.",
                "Toon de Live-balk, cursor en markeringen in schermopnames. Geldt voor alle opname-apps tot je Dudan afsluit.",
            ),
            demoMode,
        ) { vm.live.setDemoMode(it) }

        vm.live.debugTrace?.let { trace ->
            val recording by vm.live.debugEnabled.collectAsState()
            val failed by trace.failed.collectAsState()
            val latest by trace.latest.collectAsState()
            var openFailed by remember { mutableStateOf(false) }
            Toggle(
                liveText("Debug logging", "Debuglogboek"),
                liveText(
                    "Save speech transcripts, prompts, replies, screenshots and actions locally. While sharing, also log mouse input and key counts. Logs stay after you quit.",
                    "Bewaar transcripties, prompts, antwoorden, screenshots en acties lokaal. Bij schermdelen ook muisinvoer en het aantal toetsaanslagen. De logs blijven na afsluiten staan.",
                ),
                recording,
            ) { vm.live.setDebugEnabled(it) }
            if (failed || openFailed) {
                Text(
                    if (openFailed) liveText("Could not open the log folder.", "Kon de logmap niet openen.")
                    else liveText("The log is incomplete. Check free disk space.", "Het logboek is onvolledig. Controleer de vrije schijfruimte."),
                    color = Palette.SparkAmber, style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    scope.launch {
                        openFailed = withContext(Dispatchers.IO) {
                            runCatching {
                                trace.directory.mkdirs()
                                java.awt.Desktop.getDesktop().open(trace.directory)
                            }.isFailure
                        }
                    }
                }) { Text(liveText("Open log folder", "Logmap openen"), color = LocalAccent.current.soft) }
                if (recording && latest != null && session.active) {
                    val markers by trace.markers.collectAsState()
                    TextButton(onClick = trace::mark) {
                        Text(liveText("Mark moment", "Markeer moment") + if (markers == 0) "" else " ($markers)",
                            color = LocalAccent.current.soft)
                    }
                }
            }
        }

        LiveSessionControls(
            session = session,
            prefs = live,
            liveState = liveState,
            keyChanged = keysDirty,
            shareImmediately = live.shareScreenOnStart,
            onShareImmediatelyChange = { allow ->
                vm.update { setLivePrefs { it.copy(shareScreenOnStart = allow) } }
            },
            onStop = vm.live::stopConversation,
            onTogglePause = vm.live::toggleAlwaysOnPaused,
            onShareScreen = vm.live.conversation::share,
            onStopSharing = vm.live.conversation::stopSharing,
        )

        if (live.enabled) {
            val busy = if (session.active) {
                liveState.phase in setOf(
                    LivePhase.Transcribing,
                    LivePhase.Thinking,
                    LivePhase.Acting,
                    LivePhase.Confirming,
                )
            } else {
                liveState.phase in setOf(
                    LivePhase.Listening,
                    LivePhase.Transcribing,
                    LivePhase.Thinking,
                    LivePhase.Acting,
                    LivePhase.Confirming,
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Hairline))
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
                    SecondaryActionButton(
                        label = stringResource(Res.string.desktop_live_stop),
                        icon = Icons.Outlined.Stop,
                        onClick = { vm.live.cancelActive("manual") },
                    )
                } else {
                    SecondaryActionButton(
                        label = stringResource(Res.string.desktop_live_run),
                        icon = Icons.Outlined.PlayArrow,
                        enabled = quickCmd.isNotBlank(),
                        onClick = {
                            vm.live.submitTextCommand(quickCmd.trim())
                            quickCmd = ""
                        },
                    )
                }
            }
        }
    }

    // API keys and optional ChatGPT sign-in.
    Section(title = stringResource(Res.string.desktop_live_api_keys)) {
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

        FormField(
            value = typeSafeKey,
            onChange = {
                typeSafeKey = it
                keyStatus = null
            },
            label = stringResource(Res.string.desktop_live_typesafe_key),
            password = true,
            onSubmit = { saveAllFields() },
        )
        FormField(
            value = openRouterKey,
            onChange = {
                openRouterKey = it
                keyStatus = null
            },
            label = stringResource(Res.string.desktop_live_openrouter_key),
            password = true,
            onSubmit = { saveAllFields() },
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(Res.string.desktop_live_conversation_provider), style = MaterialTheme.typography.labelMedium, color = Palette.TextSecondary)
            if (live.decisionProvider != DecisionProvider.LocalOnly) Segmented(
                options = listOf(
                    ConversationProvider.Automatic to stringResource(Res.string.desktop_live_conversation_auto),
                    ConversationProvider.OpenRouter to stringResource(Res.string.desktop_live_conversation_router),
                    ConversationProvider.OpenAi to "OpenAI",
                ),
                selected = live.conversationProvider,
                onSelect = { provider -> vm.update { setLivePrefs { it.copy(conversationProvider = provider) } } },
            )
        }
        Text(
            stringResource(when {
                live.decisionProvider == DecisionProvider.LocalOnly -> Res.string.desktop_live_routing_local_detail
                live.conversationProvider == ConversationProvider.OpenRouter -> Res.string.desktop_live_routing_router_detail
                live.conversationProvider == ConversationProvider.OpenAi -> Res.string.desktop_live_routing_openai_detail
                else -> Res.string.desktop_live_routing_keys_detail
            }),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
        )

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

    Section(title = stringResource(Res.string.desktop_live_openai_title)) {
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
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.TextPrimary,
                        )
                    }
                    Text(
                        stringResource(
                            if (live.openAiApiKey.isNotBlank()) Res.string.desktop_live_chatgpt_connected_detail
                            else Res.string.desktop_live_chatgpt_connected_primary_detail,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextSecondary,
                    )
                }
                TextButton(onClick = vm::signOutChatGpt) {
                    Text(stringResource(Res.string.desktop_live_chatgpt_sign_out), color = Palette.TextSecondary)
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(Res.string.desktop_live_chatgpt_optional_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = Palette.TextPrimary,
                )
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
                    SecondaryActionButton(
                        label = stringResource(
                            if (vm.chatGptSigningIn) Res.string.desktop_live_chatgpt_waiting
                            else Res.string.desktop_live_chatgpt_sign_in,
                        ),
                        icon = Icons.AutoMirrored.Rounded.OpenInNew,
                        enabled = !vm.chatGptSigningIn,
                        busy = vm.chatGptSigningIn,
                        onClick = vm::signInWithChatGpt,
                    )
                }
            }
        }
    }

    // Card 3: Active rules & shortcuts (shown only when session rules are active)
    if (session.activeRules.isNotEmpty()) {
        LiveActiveRulesCard(
            rules = session.activeRules,
            onRemoveRule = vm.live::removeRule,
        )
    }

    // Card 4: Controls and safety
    Section(title = stringResource(Res.string.desktop_live_controls_title)) {
        HotkeyPresetRow(
            selected = live.hotkey,
            onSelect = { hk -> vm.update { setLivePrefs { it.copy(hotkey = hk) } } },
        )

        MicrophoneDeviceRow(
            selected = live.microphoneDevice,
            onSelect = { device -> vm.update { setLivePrefs { it.copy(microphoneDevice = device) } } },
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

        Toggle(
            stringResource(Res.string.desktop_live_confirm_risky),
            stringResource(Res.string.desktop_live_confirm_risky_detail),
            live.confirmIrreversible,
        ) { on ->
            vm.update { setLivePrefs { it.copy(confirmIrreversible = on) } }
        }
    }

    // Card 5: Advanced (collapsed by default)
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
                // Planner model + quick presets (Terra default, Astra supported, custom editable)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FormField(
                        value = plannerModel,
                        onChange = { plannerModel = it },
                        label = stringResource(Res.string.desktop_live_planner_model),
                        placeholder = LivePrefs.DEFAULT_PLANNER_MODEL,
                        onSubmit = { saveAllFields() },
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (preset in listOf(LivePrefs.DEFAULT_PLANNER_MODEL, "gpt-6.3-astra")) {
                            key(preset) {
                                val selected = plannerModel.trim().equals(preset, ignoreCase = true)
                                TextButton(
                                    onClick = {
                                        plannerModel = preset
                                        vm.update { setLivePrefs { it.copy(plannerModel = preset) } }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        preset,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (selected) LocalAccent.current.soft else Palette.TextSecondary,
                                    )
                                }
                            }
                        }
                    }
                }

                if (plannerModel.trim().equals("gpt-6.3-astra", true)) {
                    Toggle(
                        liveText("Start with Terra", "Begin met Terra"),
                        liveText(
                            "Use Astra when Terra can’t find the next step.",
                            "Gebruik Astra als Terra geen volgende stap vindt.",
                        ),
                        live.fastFirst,
                    ) { on -> vm.update { setLivePrefs { it.copy(fastFirst = on) } } }
                }
                if (vm.live.hasLocalSpeechModel) {
                    Toggle(
                        liveText("Recognize speech on this PC", "Spraak herkennen op deze pc"),
                        liveText(
                            "Catch interruptions and keep local commands working if OpenAI reaches its spending limit. Applies from the next session.",
                            "Herken onderbrekingen en blijf lokale opdrachten uitvoeren als de uitgavenlimiet bij OpenAI is bereikt. Geldt vanaf de volgende sessie.",
                        ),
                        live.localSpeechCues,
                    ) { on -> vm.update { setLivePrefs { it.copy(localSpeechCues = on) } } }
                }

                // Reasoning effort
                val normalizedEffort = live.plannerReasoningEffort.trim().lowercase()
                    .takeIf { it in setOf("auto", "none", "low", "medium") }
                    ?: LivePrefs.DEFAULT_PLANNER_REASONING_EFFORT
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(Res.string.desktop_live_reasoning_effort),
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.TextSecondary,
                    )
                    Segmented(
                        options = listOf(
                            "auto" to stringResource(Res.string.desktop_live_effort_auto),
                            "none" to stringResource(Res.string.desktop_live_effort_none),
                            "low" to stringResource(Res.string.desktop_live_effort_low),
                            "medium" to stringResource(Res.string.desktop_live_effort_medium),
                        ),
                        selected = normalizedEffort,
                        onSelect = { effort ->
                            vm.update { setLivePrefs { it.copy(plannerReasoningEffort = effort) } }
                        },
                    )
                    Text(
                        stringResource(Res.string.desktop_live_reasoning_effort_detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextSecondary,
                    )
                }

                // Speed tier
                val normalizedTier = StreamingPlanner.normalizeServiceTier(live.plannerServiceTier)
                    .takeIf { it in setOf("priority", "default") }
                    ?: LivePrefs.DEFAULT_PLANNER_TIER
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(Res.string.desktop_live_planner_tier),
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.TextSecondary,
                    )
                    Segmented(
                        options = listOf(
                            "priority" to stringResource(Res.string.desktop_live_tier_priority),
                            "default" to stringResource(Res.string.desktop_live_tier_default),
                        ),
                        selected = normalizedTier,
                        onSelect = { tier ->
                            vm.update { setLivePrefs { it.copy(plannerServiceTier = tier) } }
                        },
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

                if (keysDirty) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { saveAllFields() }) {
                            Text(stringResource(Res.string.desktop_live_save_changes), color = LocalAccent.current.soft)
                        }
                    }
                }

                Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Hairline))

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
                        stringResource(Res.string.desktop_live_budget_detail, liveState.sessionUsage.turns, liveState.sessionUsage.imageFrames),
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
internal fun LiveActiveRulesCard(
    rules: List<LiveRule>,
    onRemoveRule: (String) -> Unit,
) {
    Section(title = stringResource(Res.string.desktop_live_rules_title)) {
        Text(
            stringResource(Res.string.desktop_live_rules_detail),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
        )
        rules.forEachIndexed { index, rule ->
            key(rule.id) {
                if (index > 0) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Hairline))
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            liveRuleTriggerLabel(rule),
                            style = MaterialTheme.typography.labelMedium,
                            color = Palette.TextSecondary,
                        )
                        Text(
                            rule.action,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.TextPrimary,
                        )
                        if (rule.requiresApproval) {
                            Text(
                                stringResource(Res.string.desktop_live_rule_needs_approval),
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.SparkAmber,
                            )
                        }
                    }
                    TextButton(onClick = { onRemoveRule(rule.id) }) {
                        Text(stringResource(Res.string.desktop_live_rule_remove), color = Palette.TextSecondary)
                    }
                }
            }
        }
    }
}

internal fun liveRuleTriggerLabel(rule: LiveRule): String = when (rule.kind) {
    LiveRuleKind.VoiceTrigger -> liveText("When I say “${rule.trigger}”", "Wanneer ik “${rule.trigger}” zeg")
    LiveRuleKind.SessionContext -> liveText("Session rule", "Sessieregel")
    LiveRuleKind.ClarkBehavior -> liveText("When Clark replies", "Als Clark antwoordt")
    LiveRuleKind.EventTrigger -> liveText("When I ${rule.trigger}", "Wanneer ik ${rule.trigger}")
}

@Composable
private fun SecondaryActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        border = BorderStroke(1.dp, if (enabled) Palette.Outline else Palette.Hairline),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = Palette.TextPrimary,
            disabledContentColor = Palette.TextTertiary,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        modifier = Modifier.heightIn(min = 46.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(strokeWidth = 2.dp, color = LocalAccent.current.soft, modifier = Modifier.size(15.dp))
            Spacer(Modifier.size(8.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.size(8.dp))
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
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

@Composable
internal fun MicrophoneDeviceRow(
    selected: String,
    onSelect: (String) -> Unit,
    devicesProvider: () -> List<String> = LiveAudioDevices::listInputDevices,
) {
    var open by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf<List<String>>(emptyList()) }
    val defaultLabel = stringResource(Res.string.desktop_live_microphone_default)
    val selectedTrimmed = selected.trim()
    val currentLabel = selectedTrimmed.ifEmpty { defaultLabel }

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(Res.string.desktop_live_microphone), style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
            Text(stringResource(Res.string.desktop_live_microphone_detail), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }
        Box {
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button) {
                        devices = devicesProvider()
                        open = true
                    }
                    .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    currentLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = LocalAccent.current.soft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 260.dp),
                )
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = LocalAccent.current.soft, modifier = Modifier.size(18.dp))
            }
            GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(
                    text = { Text(defaultLabel, color = Palette.TextPrimary) },
                    trailingIcon = {
                        if (selectedTrimmed.isEmpty()) {
                            Icon(Icons.Rounded.Check, null, tint = LocalAccent.current.soft, modifier = Modifier.size(18.dp))
                        } else {
                            Spacer(Modifier.size(18.dp))
                        }
                    },
                    onClick = {
                        open = false
                        onSelect("")
                    },
                )
                val menuDevices = if (selectedTrimmed.isNotEmpty() && devices.none { it.equals(selectedTrimmed, ignoreCase = true) }) {
                    devices + selectedTrimmed
                } else {
                    devices
                }
                menuDevices.forEach { device ->
                    DropdownMenuItem(
                        text = { Text(device, color = Palette.TextPrimary) },
                        trailingIcon = {
                            if (selectedTrimmed.equals(device, ignoreCase = true)) {
                                Icon(Icons.Rounded.Check, null, tint = LocalAccent.current.soft, modifier = Modifier.size(18.dp))
                            } else {
                                Spacer(Modifier.size(18.dp))
                            }
                        },
                        onClick = {
                            open = false
                            onSelect(device)
                        },
                    )
                }
            }
        }
    }
}
