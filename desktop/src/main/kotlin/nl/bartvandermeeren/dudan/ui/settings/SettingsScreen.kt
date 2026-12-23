package nl.bartvandermeeren.dudan.ui.settings

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.data.UploadClient
import nl.bartvandermeeren.dudan.desktop.DesktopInfo
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.Horizon
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ModelPickerSheet
import nl.bartvandermeeren.dudan.ui.chat.modelModeLabel
import nl.bartvandermeeren.dudan.ui.chat.prettyModelName
import nl.bartvandermeeren.dudan.ui.components.Toggle
import nl.bartvandermeeren.dudan.ui.components.glass
import nl.bartvandermeeren.dudan.ui.extras.BrowseSearch
import nl.bartvandermeeren.dudan.ui.extras.PreferencePage
import nl.bartvandermeeren.dudan.ui.extras.ScreenFrame
import nl.bartvandermeeren.dudan.ui.extras.SettingsDirectory
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.LocalSystemAppearance
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.jetbrains.compose.resources.stringResource

/**
 * Categorized Settings matching Android Fold's master-detail layout, with desktop-specific
 * Read aloud and Keyboard shortcuts pages in place of Android's phone/assistant/speech pages.
 */
@Composable
fun SettingsScreen(vm: MainViewModel, settings: AppSettings, onBack: () -> Unit, shortcutTaken: Boolean = false) {
    val scope = rememberCoroutineScope()
    val form = rememberConnectionForm(vm, settings)
    val prefs by vm.prefs.collectAsState()
    val focus = LocalFocusManager.current

    var page by rememberSaveable { mutableStateOf(vm.browseTargets.preference) }
    LaunchedEffect(Unit) {
        vm.browseTargets.preference?.let { page = it }
        vm.browseTargets.preference = null
    }
    var query by rememberSaveable { mutableStateOf("") }
    val directoryScroll = rememberScrollState()

    val wide = LocalChatPanel.current != null
    val selected = page ?: PreferencePage.Appearance.takeIf { wide }
    fun pick(target: PreferencePage) {
        focus.clearFocus()
        page = target
    }
    val title = if (selected == null) stringResource(Res.string.settings) else stringResource(selected.title)

    val directory: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            BrowseSearch(query, stringResource(Res.string.refresh_settings_search)) { query = it }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxSize().verticalScroll(directoryScroll).padding(bottom = 24.dp)) {
                    SettingsDirectory(vm.features, query, settings, prefs, selected, ::pick)
                    Text(
                        "${DesktopInfo.appName()} ${DesktopInfo.version}",
                        modifier = Modifier.padding(24.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextTertiary,
                    )
                }
                VerticalScrollbar(
                    rememberScrollbarAdapter(directoryScroll),
                    Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 8.dp, horizontal = 2.dp),
                )
            }
        }
    }

    ScreenFrame(
        title,
        sidebar = directory,
        onBack = if (selected == null || wide) onBack else ({
            focus.clearFocus()
            if (vm.browseTargets.returnToResults) onBack() else page = null
        }),
    ) {
        Box(Modifier.fillMaxSize()) {
            if (selected == null) directory()
            if (selected != null) key(selected) {
                val detailScroll = rememberScrollState()
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Column(
                        Modifier
                            .widthIn(max = 720.dp)
                            .fillMaxSize()
                            .verticalScroll(detailScroll)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        when (selected) {
                            PreferencePage.Connection -> Section {
                                ConnectionFields(form)
                                ConnectionActions(form, stringResource(Res.string.save_and_test))
                            }
                            PreferencePage.Models -> Section {
                                ModelProfile.entries.forEach { profile -> ModelDefaultRow(vm, settings, profile) }
                            }
                            PreferencePage.Appearance -> {
                                Section {
                                    Text(stringResource(Res.string.refresh_theme), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
                                    val modes = listOf("system", "light", "dark")
                                    ModePicker(modes.indexOf(settings.themeMode).coerceAtLeast(0)) { index ->
                                        vm.update { setThemeMode(modes[index]) }
                                    }
                                }
                                Section {
                                    SkyPicker(Sky.from(settings.sky)) { sky -> vm.update { setSky(sky.name) } }
                                    AccentPicker(Accent.from(settings.accent)) { accent -> vm.update { setAccent(accent.name) } }
                                    TextSizeRow(vm, prefs.textScale)
                                    Toggle(
                                        stringResource(Res.string.reduce_transparency),
                                        stringResource(LocalSystemAppearance.current.reduceTransparencyDetail),
                                        settings.reduceTransparency,
                                    ) { on ->
                                        vm.update { setReduceTransparency(on) }
                                    }
                                }
                            }
                            PreferencePage.Live -> LiveSettingsSection(vm)
                            PreferencePage.Voices -> {
                                nl.bartvandermeeren.dudan.live.CallSettings(vm, settings)
                                ReadAloudSection(vm, settings)
                            }
                            PreferencePage.Shortcuts -> ShortcutsSection(vm, settings, shortcutTaken)
                            PreferencePage.Replies -> Section {
                                key(settings.harness, settings.server) { RepliesAndFilesSettings(vm, settings) }
                            }
                            PreferencePage.History -> Section {
                                Toggle(
                                    stringResource(Res.string.show_all_channels),
                                    stringResource(Res.string.show_all_channels_detail, LocalHarness.current.name),
                                    settings.showAllChannels,
                                ) { on ->
                                    scope.launch {
                                        vm.store.setShowAllChannels(on)
                                        vm.refreshSessions()
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                    VerticalScrollbar(
                        rememberScrollbarAdapter(detailScroll),
                        Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 8.dp, horizontal = 2.dp),
                    )
                }
            }
        }
    }
}

/** One default model: what it's used for, what's picked, and a click to change it. */
@Composable
private fun ModelDefaultRow(vm: MainViewModel, settings: AppSettings, profile: ModelProfile) {
    var picking by remember { mutableStateOf(false) }
    val catalog by vm.modelCatalog.collectAsState()
    val choice = settings.modelFor(profile)
    val name = choice.label?.takeIf { it != choice.model }
        ?: choice.model?.let(::prettyModelName)
        ?: catalog?.currentModel?.let { stringResource(Res.string.model_server_default_named, prettyModelName(it)) }
        ?: stringResource(Res.string.model_default, LocalHarness.current.name)
    val mode = modelModeLabel(choice)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable {
                vm.loadModels()
                picking = true
            }
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stringResource(if (profile == ModelProfile.Chats) Res.string.profile_chats else Res.string.profile_assistant),
            style = MaterialTheme.typography.bodyLarge,
            color = Palette.TextPrimary,
        )
        Text(
            stringResource(if (profile == ModelProfile.Chats) Res.string.profile_chats_detail else Res.string.desktop_profile_assistant_detail),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
        )
        Text(if (mode.isEmpty()) name else "$name · $mode", style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
    }
    if (picking) ModelPickerSheet(vm, settings, initialProfile = profile, onDismiss = { picking = false })
}

/** OpenUI replies on or off, and where attachments are uploaded, with a check that the service answers. */
@Composable
private fun RepliesAndFilesSettings(vm: MainViewModel, settings: AppSettings) {
    val scope = rememberCoroutineScope()
    Toggle(stringResource(Res.string.rich_replies), stringResource(Res.string.rich_replies_detail), settings.richReplies) { on ->
        vm.update { setRichReplies(on) }
    }
    var result by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    if (settings.pairedRelay) {
        Text(stringResource(Res.string.upload_relay_detail), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
    } else {
        var address by rememberSaveable { mutableStateOf(settings.uploadUrl) }
        FormField(
            value = address,
            onChange = {
                address = it
                result = null
                vm.update { setUploadUrl(it) }
            },
            label = stringResource(Res.string.upload_server),
            placeholder = UploadClient.baseUrlFor(settings.serverUrl, "", settings.harness).ifBlank { null },
            keyboard = KeyboardType.Uri,
        )
        if (address.isNotBlank() && isInsecureRemote(address)) {
            Notice(stringResource(Res.string.insecure_url_warning), Palette.SparkAmber)
        }
        val detail = if (settings.harness == Harness.Booper) Res.string.upload_builtin_detail else Res.string.upload_server_detail
        Text(stringResource(detail, settings.harness.name), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
    }
    result?.let {
        Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            Notice(it, if (failed) Palette.Danger else Palette.Success, ok = !failed, error = failed)
        }
    }
    val ok = stringResource(Res.string.upload_ok)
    TextButton(
        enabled = !checking,
        onClick = {
            scope.launch {
                checking = true
                result = null
                val problem = vm.checkUploads()
                failed = problem != null
                result = problem ?: ok
                checking = false
            }
        },
    ) {
        Text(stringResource(if (checking) Res.string.upload_checking else Res.string.upload_check), color = LocalAccent.current.soft)
    }
}

/** A setting's label with the chosen value's name beside it. */
@Composable
private fun PickerLabel(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
    }
}

@Composable
private fun ModePicker(selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(Res.string.refresh_system, Res.string.refresh_light, Res.string.refresh_dark).forEachIndexed { index, label ->
            val chosen = index == selected
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                    .selectable(selected = chosen, role = Role.RadioButton) { onSelect(index) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().height(78.dp)
                        .border(if (chosen) 2.dp else 1.dp, if (chosen) LocalAccent.current.soft else Palette.Outline, RoundedCornerShape(16.dp))
                        .padding(4.dp).clip(RoundedCornerShape(12.dp)),
                ) {
                    val variants = if (index == 0) listOf(false, true) else listOf(index == 2)
                    variants.forEach { dark ->
                        CompositionLocalProvider(LocalDark provides dark) {
                            val accent = LocalAccent.current
                            Column(
                                Modifier.weight(1f).fillMaxSize().background(Palette.Background).padding(8.dp),
                                verticalArrangement = Arrangement.SpaceEvenly,
                            ) {
                                Box(
                                    Modifier.align(Alignment.End).fillMaxWidth(0.65f).height(14.dp)
                                        .background(
                                            if (dark) accent.color.copy(alpha = 0.37f) else accent.soft.copy(alpha = 0.12f),
                                            RoundedCornerShape(8.dp, 8.dp, 2.dp, 8.dp),
                                        ),
                                )
                                Box(Modifier.fillMaxWidth(0.83f).height(3.dp).background(Palette.TextPrimary, CircleShape))
                                Box(Modifier.fillMaxWidth(0.54f).height(3.dp).background(Palette.TextSecondary, CircleShape))
                                Box(Modifier.fillMaxWidth().height(14.dp).background(Palette.Composer, CircleShape).padding(2.dp)) {
                                    Box(Modifier.align(Alignment.CenterEnd).size(10.dp).background(accent.color, CircleShape))
                                }
                            }
                        }
                    }
                }
                Text(
                    stringResource(label),
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                    color = if (chosen) LocalAccent.current.soft else Palette.TextSecondary,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkyPicker(selected: Sky, onSelect: (Sky) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PickerLabel(stringResource(Res.string.background), stringResource(selected.label))
        FlowRow(
            Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            maxItemsInEachRow = 3,
        ) {
            Sky.entries.forEach { sky ->
                val chosen = sky == selected
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                        .selectable(selected = chosen, role = Role.RadioButton) { onSelect(sky) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        Modifier.fillMaxWidth().height(62.dp)
                            .then(if (chosen) Modifier.border(2.dp, LocalAccent.current.soft, RoundedCornerShape(16.dp)) else Modifier)
                            .padding(4.dp).clip(RoundedCornerShape(12.dp)),
                    ) {
                        Horizon(Modifier.matchParentSize(), sky, preview = true)
                        if (chosen) Icon(
                            Icons.Rounded.Check,
                            null,
                            tint = Color.White,
                            modifier = Modifier.padding(6.dp).size(20.dp).background(Color.Black.copy(alpha = 0.65f), CircleShape).padding(2.dp),
                        )
                    }
                    Text(
                        stringResource(sky.label),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        color = if (chosen) LocalAccent.current.soft else Palette.TextSecondary,
                    )
                }
            }
        }
    }
}

/** A swatch per accent, as a radio group: the chosen one wears a ring and a check, and its name shows beside the label. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccentPicker(selected: Accent, onSelect: (Accent) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PickerLabel(stringResource(Res.string.accent_color), stringResource(selected.label))
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = 4) {
            Accent.entries.forEach { accent ->
                val chosen = accent == selected
                val name = stringResource(accent.label)
                Box(
                    Modifier.weight(1f).height(54.dp).clip(CircleShape)
                        .selectable(selected = chosen, role = Role.RadioButton) { onSelect(accent) }
                        .semantics { contentDescription = name },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(46.dp)
                            .then(if (chosen) Modifier.border(2.dp, accent.soft, CircleShape) else Modifier)
                            .padding(5.dp).background(accent.color, CircleShape).border(1.dp, Palette.Hairline, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (chosen) Icon(Icons.Rounded.Check, null, tint = accent.on, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

/** A neutral card holding one group of settings. */
@Composable
internal fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .padding(top = 4.dp)
            .fillMaxWidth()
            .glass(RoundedCornerShape(24.dp))
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, color = Palette.TextPrimary)
        content()
    }
}

@Composable
internal fun Notice(text: String, tint: Color, ok: Boolean = false, error: Boolean = false) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(
            when {
                ok -> Icons.Outlined.CheckCircle
                error -> Icons.Outlined.ErrorOutline
                else -> Icons.Outlined.Info
            },
            null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Text(text, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
    }
}

/** http:// is fine inside the tailnet (WireGuard encrypts it); anywhere else the key travels in clear text. */
fun isInsecureRemote(raw: String): Boolean {
    val url = HermesApi.normalizeBaseUrl(raw)
    if (!url.startsWith("http://")) return false
    val host = url.removePrefix("http://").substringBefore('/').substringBefore(':').lowercase()
    if (host.isEmpty()) return false
    if (host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2") return false
    if (host.endsWith(".ts.net") || !host.contains('.')) return false // MagicDNS names
    val parts = host.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size == 4 && parts[0] == 100 && parts[1] in 64..127) return false // Tailscale CGNAT range
    return true
}
