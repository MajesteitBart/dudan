package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.*
import nl.bartvandermeeren.dudan.desktop.live.ConversationState
import nl.bartvandermeeren.dudan.desktop.live.LivePhase
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun LiveAction(vm: MainViewModel, compact: Boolean = false) {
    if (!vm.features.live || vm.calls.ongoing) return
    val prefs by vm.prefs.collectAsState()
    val session by vm.live.conversation.state.collectAsState()
    val state by vm.live.state.collectAsState()
    LiveAction(prefs.live, session, state.phase, compact, vm::openLiveSettings, vm.live::stopConversation) {
        vm.live.toggleLiveSession(allowApiPlanning = true, shareImmediately = it)
    }
}

@Composable
internal fun LiveAction(
    prefs: LivePrefs,
    session: ConversationState,
    phase: LivePhase,
    compact: Boolean,
    onSetup: () -> Unit,
    onStop: () -> Unit,
    onStart: (Boolean) -> Unit,
) {
    val missingKey = prefs.openAiApiKey.isBlank() || prefs.effectiveSttKey.isBlank()
    val setup = !prefs.enabled || missingKey
    val showSetup = !compact && !session.active && missingKey
    val label = stringResource(when {
        session.active -> Res.string.desktop_live_stop_live
        setup -> Res.string.desktop_setup_live
        else -> Res.string.desktop_live_start
    })
    val hint = when {
        session.active -> "$label · " + session.sessionStatus(phase)
        setup -> label
        prefs.shareScreenOnStart -> liveText("Start Live with screen control", "Start Live met schermbediening")
        else -> liveText("Start Live with microphone only", "Start Live met alleen de microfoon")
    }
    val pose = when {
        !session.active || session.paused -> BarMode.Paused
        session.pendingQuestion.isNotEmpty() || phase == LivePhase.Error -> BarMode.Question
        phase == LivePhase.Acting || phase == LivePhase.Thinking -> BarMode.Thinking
        else -> BarMode.Listening
    }
    HoverLabel(hint) {
        Row(
            Modifier.heightIn(min = 40.dp).clip(CircleShape)
                .then(if (showSetup) Modifier.background(Palette.Surface) else Modifier)
                .clickable(role = Role.Button, onClickLabel = hint) {
                    when {
                        session.active -> onStop()
                        setup -> onSetup()
                        else -> onStart(prefs.shareScreenOnStart)
                    }
                }
                .then(if (!showSetup) Modifier.semantics { contentDescription = label } else Modifier)
                .padding(start = 5.dp, end = if (showSetup) 13.dp else 5.dp, top = 5.dp, bottom = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AgentFace(pose, Modifier.size(if (showSetup) 30.dp else 34.dp))
            if (showSetup) Text(label, color = Palette.TextPrimary,
                style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}
