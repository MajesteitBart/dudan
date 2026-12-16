package nl.bartvandermeeren.dudan.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.live.BudgetAlertLevel
import nl.bartvandermeeren.dudan.desktop.live.ConversationState
import nl.bartvandermeeren.dudan.desktop.live.LivePhase
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.live.LiveUiState
import nl.bartvandermeeren.dudan.desktop.message
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.desktop.sessionStatus
import nl.bartvandermeeren.dudan.ui.components.CtaButton
import nl.bartvandermeeren.dudan.ui.components.Toggle
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/**
 * Unified Dudan Live session controls: inline screen-control toggle, live status indicator right
 * next to the single Start/Stop Live CTA, optional Pause/Resume mic while active, and live
 * telemetry / cost summary.
 */
@Composable
internal fun LiveSessionControls(
    session: ConversationState,
    prefs: LivePrefs,
    liveState: LiveUiState,
    keyChanged: Boolean,
    shareImmediately: Boolean,
    onShareImmediatelyChange: (Boolean) -> Unit,
    onStart: (allowApiPlanning: Boolean, shareImmediately: Boolean) -> Unit,
    onStop: () -> Unit,
    onTogglePause: () -> Unit,
    onShareScreen: () -> Unit,
    onStopSharing: () -> Unit,
) {
    val screenControlChecked = when {
        session.active && session.connected -> session.sharing
        session.active -> shareImmediately
        else -> shareImmediately
    }
    val paused = session.paused || liveState.alwaysOnPaused

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Toggle(
            title = stringResource(Res.string.desktop_live_allow_screen),
            detail = stringResource(Res.string.desktop_live_allow_screen_detail),
            checked = screenControlChecked,
        ) { allow ->
            onShareImmediatelyChange(allow)
            if (session.active && session.connected) {
                if (allow && !session.sharing) onShareScreen()
                else if (!allow && session.sharing) onStopSharing()
            }
        }

        val dotColor = when {
            session.active && !session.connected -> LocalAccent.current.soft
            session.active && paused -> Palette.SparkAmber
            session.active -> Palette.Success
            liveState.phase == LivePhase.Error -> Palette.Danger
            !prefs.enabled -> Palette.TextTertiary
            liveState.phase in setOf(LivePhase.Listening, LivePhase.Confirming) -> Palette.SparkAmber
            liveState.phase in setOf(LivePhase.Transcribing, LivePhase.Thinking, LivePhase.Acting) -> LocalAccent.current.soft
            liveState.helperRunning -> Palette.Success
            else -> Palette.TextTertiary
        }

        val statusLabel = when {
            session.active -> session.sessionStatus(liveState.phase)
            liveState.phase == LivePhase.Error ->
                liveState.statusText.takeIf { it.isNotBlank() } ?: stringResource(Res.string.desktop_live_state_error)
            !prefs.enabled -> stringResource(Res.string.desktop_live_state_off)
            liveState.phase == LivePhase.Listening -> stringResource(Res.string.desktop_live_state_listening)
            liveState.phase == LivePhase.Transcribing -> stringResource(Res.string.desktop_live_state_transcribing)
            liveState.phase == LivePhase.Thinking -> stringResource(Res.string.desktop_live_state_thinking)
            liveState.phase == LivePhase.Acting -> stringResource(Res.string.desktop_live_state_acting)
            liveState.phase == LivePhase.Confirming -> stringResource(Res.string.desktop_live_state_confirming)
            liveState.helperRunning -> stringResource(Res.string.desktop_live_state_ready)
            else -> stringResource(Res.string.desktop_live_session_wait)
        }

        val readinessHint = if (session.active) {
            null
        } else {
            when {
                !prefs.enabled -> Res.string.desktop_live_session_enable
                prefs.openAiApiKey.isBlank() || keyChanged -> Res.string.desktop_live_session_key
                !liveState.helperRunning -> Res.string.desktop_live_session_wait
                else -> null
            }
        }

        // State and control together in one row (single primary CTA).
        Row(
            Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                    Text(
                        statusLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.TextPrimary,
                    )
                }
                if (readinessHint != null && readinessHint != Res.string.desktop_live_session_wait) {
                    Text(
                        stringResource(readinessHint),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextSecondary,
                    )
                }
            }
            if (session.active) {
                TextButton(onClick = onTogglePause) {
                    Text(
                        stringResource(
                            if (paused) Res.string.desktop_live_resume_mic
                            else Res.string.desktop_live_pause_mic,
                        ),
                        color = LocalAccent.current.soft,
                    )
                }
                CtaButton(
                    stringResource(Res.string.desktop_live_stop_live),
                    onClick = onStop,
                    icon = Icons.Outlined.Stop,
                )
            } else {
                CtaButton(
                    stringResource(Res.string.desktop_live_start),
                    enabled = readinessHint == null,
                    icon = Icons.Outlined.Mic,
                    onClick = { onStart(true, shareImmediately) },
                )
            }
        }

        if (readinessHint == null) {
            session.notice?.let { notice ->
                Notice(notice.message(), Palette.SparkAmber)
            }
        }

        val telemetry = liveState.lastTelemetry?.summaryLine()
        val usageSummary = liveState.sessionUsage
            .takeIf { it.turns > 0 || it.audioSeconds > 0.0 }
            ?.compactSummary()
        val warnUsage = liveState.sessionUsage.alertLevel != BudgetAlertLevel.Normal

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
