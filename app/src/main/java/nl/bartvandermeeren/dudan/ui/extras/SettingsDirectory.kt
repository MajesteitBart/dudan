package nl.bartvandermeeren.dudan.ui.extras

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.Sky
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

internal enum class PreferencePage(
    @StringRes val title: Int, @StringRes val summary: Int, @StringRes val group: Int,
    val icon: ImageVector, val color: Color,
) {
    Connection(R.string.section_connection, R.string.refresh_connection, R.string.refresh_preferences, Icons.Outlined.Shield, BrowseGreen),
    Models(R.string.section_models, R.string.refresh_models, R.string.refresh_preferences, Icons.Outlined.AutoAwesome, BrowseBlue),
    Appearance(R.string.section_appearance, R.string.refresh_appearance, R.string.refresh_preferences, Icons.Outlined.Palette, BrowseViolet),
    Assistant(R.string.section_assistant, R.string.refresh_assistant, R.string.refresh_voice, Icons.Outlined.Mic, BrowseBlue),
    Voices(R.string.section_voices, R.string.refresh_voices, R.string.refresh_voice, Icons.Outlined.RecordVoiceOver, BrowseOrange),
    Speech(R.string.section_speech_input, R.string.refresh_speech, R.string.refresh_voice, Icons.Outlined.GraphicEq, BrowseGreen),
    Replies(R.string.section_replies_files, R.string.refresh_files, R.string.refresh_services, Icons.Outlined.Notifications, BrowseViolet),
    Phone(R.string.section_phone_control, R.string.refresh_phone, R.string.refresh_services, Icons.Outlined.PhoneAndroid, BrowseBlue),
    History(R.string.section_history, R.string.refresh_history, R.string.refresh_services, Icons.Outlined.History, BrowseGreen);

    @Composable
    fun matches(query: String): Boolean {
        val theme = if (this == Appearance)
            listOf(stringResource(R.string.refresh_light), stringResource(R.string.refresh_dark), stringResource(R.string.refresh_system),
                stringResource(R.string.clark_avatar), stringResource(R.string.clark_classic),
                stringResource(R.string.clark_green), stringResource(R.string.clark_purple))
                .joinToString(" ") else ""
        val live = if (this == Assistant) stringResource(R.string.assistant_live) else ""
        return browseMatches(query, stringResource(title), stringResource(summary), stringResource(group), theme, live)
    }
}

@Composable
private fun PreferencePage.status(settings: AppSettings): String {
    fun state(enabled: Boolean) = if (enabled) R.string.pref_on else R.string.pref_off
    return when (this) {
        PreferencePage.Appearance -> listOf(
            stringResource(when (settings.themeMode) {
                "dark" -> R.string.refresh_dark
                "light" -> R.string.refresh_light
                else -> R.string.refresh_system
            }), stringResource(Sky.from(settings.sky).label), stringResource(Accent.from(settings.accent).label)
        ).joinToString(" · ")
        PreferencePage.Connection -> settings.assistantName + " · " + settings.harness.name
        PreferencePage.Phone -> stringResource(state(settings.phoneControl))
        PreferencePage.Assistant -> if (settings.useLiveAssistant) stringResource(R.string.call_channel)
            else stringResource(R.string.listen_on_invoke) + " · " + stringResource(state(settings.listenOnInvoke))
        PreferencePage.History -> stringResource(R.string.show_all_channels) + " · " + stringResource(state(settings.showAllChannels))
        else -> stringResource(summary)
    }
}

@Composable
internal fun SettingsDirectory(query: String, settings: AppSettings, selected: PreferencePage?, onPick: (PreferencePage) -> Unit) {
    val matches = PreferencePage.entries.filter { it.matches(query) }
    if (matches.isEmpty()) Text(stringResource(R.string.browse_empty), modifier = Modifier.padding(24.dp), color = Palette.TextSecondary)
    matches.groupBy { it.group }.forEach { (group, pages) ->
        Text(stringResource(group), color = LocalAccent.current.soft, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 32.dp, top = 14.dp, end = 16.dp, bottom = 8.dp).semantics { heading() })
        Column(Modifier.padding(horizontal = 12.dp)) {
            pages.forEach { page ->
                val tint = if (page == selected) LocalAccent.current.soft.copy(alpha = .14f) else Color.Transparent
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tint)
                    .semantics { if (selected != null) this.selected = page == selected }
                    .clickable(role = Role.Button) { onPick(page) }
                    .heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BrowseBadge(page.icon, page.color)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(stringResource(page.title), style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
                        Text(page.status(settings), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                    }
                    if (selected == null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextSecondary)
                }
            }
        }
    }
}
