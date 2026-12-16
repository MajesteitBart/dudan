package nl.bartvandermeeren.dudan.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import nl.bartvandermeeren.dudan.ui.components.Toggle
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.live.ConversationState
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.message
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.desktop.sessionStatus
import nl.bartvandermeeren.dudan.ui.components.CtaButton
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun LiveSessionControls(
    session: ConversationState,
    prefs: LivePrefs,
    helperRunning: Boolean,
    keyChanged: Boolean,
    onStart: (Boolean) -> Unit,
    onStop: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(Res.string.desktop_live_session_title), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
        if (session.active) {
            Text(session.sessionStatus(), style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary)
            session.notice?.let { Text(it.message(), color = Palette.TextPrimary) }
            CtaButton(stringResource(Res.string.desktop_live_session_stop), onClick = onStop, icon = Icons.Outlined.Stop)
        } else {
            Text(stringResource(Res.string.desktop_live_session_detail), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            var allowApiPlanning by remember(prefs.chatGpt.hasDirectTokenSharing, prefs.openAiApiKey) { mutableStateOf(false) }
            if (!prefs.chatGpt.hasDirectTokenSharing && prefs.openAiApiKey.isNotBlank()) {
                Toggle(stringResource(Res.string.desktop_live_session_metered),
                    stringResource(Res.string.desktop_live_session_metered_detail), allowApiPlanning) {
                    allowApiPlanning = it
                }
            }
            val hint = when {
                !prefs.enabled -> Res.string.desktop_live_session_enable
                prefs.openAiApiKey.isBlank() || keyChanged -> Res.string.desktop_live_session_key
                !helperRunning -> Res.string.desktop_live_session_wait
                else -> null
            }
            if (hint != null) {
                Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            } else {
                session.notice?.let { Text(it.message(), color = Palette.TextPrimary) }
            }
            CtaButton(
                stringResource(Res.string.desktop_live_session_start),
                enabled = hint == null && (prefs.chatGpt.hasDirectTokenSharing || allowApiPlanning),
                icon = Icons.Outlined.Mic,
                onClick = { onStart(allowApiPlanning) },
            )
        }
    }
}
