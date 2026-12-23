package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.desktop.DesktopPrefs
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.platform.PlatformFeatures
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal enum class PreferencePage(
    val title: StringResource,
    val summary: StringResource,
    val group: StringResource,
    val icon: ImageVector,
    val color: Color,
) {
    Connection(Res.string.section_connection, Res.string.refresh_connection, Res.string.refresh_preferences, Icons.Outlined.Shield, BrowseGreen),
    Models(Res.string.section_models, Res.string.refresh_models, Res.string.refresh_preferences, Icons.Outlined.AutoAwesome, BrowseBlue),
    Appearance(Res.string.section_appearance, Res.string.refresh_appearance, Res.string.refresh_preferences, Icons.Outlined.Palette, BrowseViolet),
    Live(Res.string.desktop_section_live, Res.string.desktop_live_summary, Res.string.desktop_settings_group_desktop, DudanIcons.Live, BrowseBlue),
    Voices(Res.string.desktop_section_read_aloud, Res.string.desktop_read_aloud_summary, Res.string.desktop_settings_group_desktop, Icons.Outlined.RecordVoiceOver, BrowseOrange),
    Shortcuts(Res.string.desktop_section_shortcuts, Res.string.desktop_shortcuts_summary, Res.string.desktop_settings_group_desktop, Icons.Outlined.Keyboard, BrowseBlue),
    Replies(Res.string.section_replies_files, Res.string.desktop_replies_files_summary, Res.string.refresh_services, Icons.Outlined.Tune, BrowseViolet),
    History(Res.string.section_history, Res.string.refresh_history, Res.string.refresh_services, Icons.Outlined.History, BrowseGreen);

    /** What the page holds with these [features]: without calls the voices are only for reading aloud. */
    fun summary(features: PlatformFeatures): StringResource =
        if (this == Voices && !features.calls) Res.string.desktop_read_aloud_summary_plain else summary

    /** Among the [offered] pages. Without the two voice pages, "Voice and shortcuts" would promise what isn't there. */
    fun group(offered: List<PreferencePage>): StringResource =
        if (this == Shortcuts && Live !in offered && Voices !in offered) Res.string.refresh_preferences else group

    @Composable
    fun matches(query: String, offered: List<PreferencePage>, features: PlatformFeatures): Boolean {
        val extra = when (this) {
            Appearance -> listOf(
                stringResource(Res.string.refresh_light),
                stringResource(Res.string.refresh_dark),
                stringResource(Res.string.refresh_system),
                stringResource(Res.string.desktop_text_size),
                stringResource(Res.string.reduce_transparency),
            ).joinToString(" ")
            Voices -> stringResource(Res.string.section_voices)
            Live -> "dudan live chatgpt astra openai gemini decisions jev clef hotkey voice screen"
            else -> ""
        }
        return browseMatches(query, stringResource(title), stringResource(summary(features)), stringResource(group(offered)), extra)
    }

    companion object {
        /** The pages Settings and its search show on a system with these [features]. */
        fun offered(features: PlatformFeatures): List<PreferencePage> =
            entries.filter { (it != Live || features.live) && (it != Voices || features.readAloud) }
    }
}

@Composable
private fun PreferencePage.status(settings: AppSettings, prefs: DesktopPrefs): String {
    fun state(enabled: Boolean) = if (enabled) Res.string.pref_on else Res.string.pref_off
    return when (this) {
        PreferencePage.Appearance -> listOf(
            stringResource(
                when (settings.themeMode) {
                    "dark" -> Res.string.refresh_dark
                    "light" -> Res.string.refresh_light
                    else -> Res.string.refresh_system
                },
            ),
            stringResource(Sky.from(settings.sky).label),
            stringResource(Accent.from(settings.accent).label),
        ).joinToString(" · ")
        PreferencePage.Connection -> settings.assistantName + " · " + settings.harness.name
        PreferencePage.Live -> if (!prefs.live.enabled) {
            stringResource(Res.string.pref_off)
        } else {
            val hkLabel = LivePrefs.HOTKEY_PRESETS
                .firstOrNull { it.first.equals(prefs.live.hotkey, ignoreCase = true) }?.second
                ?: prefs.live.hotkey
            stringResource(Res.string.pref_on) + " · " + hkLabel
        }
        PreferencePage.Voices -> stringResource(Res.string.desktop_read_aloud_auto) + " · " + stringResource(state(prefs.readAloud))
        PreferencePage.History -> stringResource(Res.string.show_all_channels) + " · " + stringResource(state(settings.showAllChannels))
        else -> stringResource(summary)
    }
}

@Composable
internal fun SettingsDirectory(
    features: PlatformFeatures,
    query: String,
    settings: AppSettings,
    prefs: DesktopPrefs,
    selected: PreferencePage?,
    onPick: (PreferencePage) -> Unit,
) {
    val offered = PreferencePage.offered(features)
    val matches = offered.filter { it.matches(query, offered, features) }
    if (matches.isEmpty()) Text(stringResource(Res.string.browse_empty), modifier = Modifier.padding(24.dp), color = Palette.TextSecondary)
    matches.groupBy { it.group(offered) }.forEach { (group, pages) ->
        Text(
            stringResource(group),
            color = LocalAccent.current.soft,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 32.dp, top = 14.dp, end = 16.dp, bottom = 8.dp).semantics { heading() },
        )
        Column(Modifier.padding(horizontal = 12.dp)) {
            pages.forEach { page ->
                val tint = if (page == selected) LocalAccent.current.soft.copy(alpha = 0.14f) else Color.Transparent
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tint)
                        .semantics { if (selected != null) this.selected = page == selected }
                        .clickable(role = Role.Button) { onPick(page) }
                        .heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BrowseBadge(page.icon, page.color)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(stringResource(page.title), style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
                        Text(page.status(settings, prefs), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                    }
                    if (selected == null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextSecondary)
                }
            }
        }
    }
}
