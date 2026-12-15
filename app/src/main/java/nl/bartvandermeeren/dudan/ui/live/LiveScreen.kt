package nl.bartvandermeeren.dudan.ui.live

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role as UiRole
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.ChatPanelButton
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.ui.components.VoiceWaveform
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.voice.Speaker
import nl.bartvandermeeren.dudan.voice.SpeechInput

enum class LivePhase { Listening, Thinking, Speaking, Paused, Error }

/** Request before stopping the recognizer. Even a silent result must bypass the normal send path. */
internal class LiveDraft {
    private var target by mutableStateOf<((String) -> Unit)?>(null)
    private var partial = ""
    val pending get() = target != null

    fun request(current: String, onDraft: (String) -> Unit) {
        partial = current
        target = onDraft
    }

    fun consume(result: String): Boolean {
        val receive = target ?: return false
        val text = result.ifBlank { partial }
        cancel()
        if (text.isNotBlank()) receive(text)
        return true
    }

    fun cancel() {
        target = null
        partial = ""
    }
}

/** Hands-free loop: listen, send to Hermes, read the reply, listen again. */
class LiveController(
    private val scope: CoroutineScope,
    private val engine: ChatEngine,
    private val speech: SpeechInput,
    private val speaker: Speaker,
    private val sessionId: () -> String,
    private val language: String?,
) {
    var phase by mutableStateOf(LivePhase.Listening)
        private set
    var heard by mutableStateOf("")
        private set
    var reply by mutableStateOf("")
        private set
    var errorText by mutableStateOf<String?>(null)
        private set

    private val draft = LiveDraft()
    val preparingDraft get() = draft.pending
    private var active = true
    private var silentRounds = 0
    private var turn: Job? = null

    fun start() = listen()

    fun listen() {
        if (!active || phase == LivePhase.Paused) return
        speaker.stop()
        phase = LivePhase.Listening
        speech.start(
            language,
            onResult = { text ->
                if (draft.consume(text)) pause()
                else if (text.isBlank()) onSilence()
                else {
                    silentRounds = 0
                    heard = text
                    send(text)
                }
            },
            onError = { code ->
                if (draft.consume(speech.partial.value)) pause()
                else if (SpeechInput.isSilence(code)) onSilence()
                else {
                    errorText = if (code == SpeechInput.ERROR_UNAVAILABLE) "unavailable" else "error $code"
                    phase = LivePhase.Error
                }
            },
        )
    }

    fun saveDraft(onDraft: (String) -> Unit) {
        if (phase == LivePhase.Error && errorText == "busy") {
            onDraft(heard)
            return
        }
        if (phase != LivePhase.Listening || preparingDraft || !speech.isActive) return
        draft.request(speech.partial.value, onDraft)
        if (speech.phase.value != SpeechInput.Phase.Processing) speech.stop()
    }

    private fun onSilence() {
        silentRounds++
        if (silentRounds >= 3) pause() else listen()
    }

    private fun send(text: String) {
        phase = LivePhase.Thinking
        reply = ""
        val id = sessionId()
        val before = engine.conversation(id).value.messages.size
        if (!engine.send(id, text, origin = TurnOrigin(TurnOrigin.Surface.Live, spoken = true))) {
            phase = LivePhase.Error
            errorText = "busy"
            return
        }
        turn = scope.launch {
            val done = engine.conversation(id).first { c ->
                val last = c.messages.lastOrNull()
                c.messages.size > before && last?.role == Role.Assistant && !last.isStreaming
            }
            val last = done.messages.last()
            if (!active) return@launch
            if (phase == LivePhase.Paused) {
                // Paused while Hermes was thinking: keep the reply on screen, don't talk or listen.
                reply = last.text
                return@launch
            }
            if (last.state == MessageState.Done && last.text.isNotBlank()) {
                reply = last.text
                phase = LivePhase.Speaking
                speaker.speak(last.id, last.text, language) { if (active && phase == LivePhase.Speaking) listen() }
            } else {
                errorText = last.error
                listen()
            }
        }
    }

    /** Tap while the agent talks: cut it off and listen. */
    fun interrupt() {
        if (phase == LivePhase.Speaking) {
            phase = LivePhase.Listening
            listen()
        }
    }

    fun pause() {
        phase = LivePhase.Paused
        draft.cancel()
        speech.cancel()
        speaker.stop()
    }

    fun resume() {
        silentRounds = 0
        errorText = null
        if (turn?.isActive == true) {
            phase = LivePhase.Thinking
        } else {
            phase = LivePhase.Listening
            listen()
        }
    }

    fun close() {
        active = false
        draft.cancel()
        turn?.cancel()
        speech.cancel()
        speaker.stop()
    }
}

@Composable
fun LiveScreen(
    engine: ChatEngine,
    speech: SpeechInput,
    speaker: Speaker,
    sessionId: () -> String,
    language: String?,
    assistantName: String,
    onDraft: ((String) -> Unit)? = null,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val controller = remember { LiveController(scope, engine, speech, speaker, sessionId, language) }
    val level by speech.level.collectAsStateWithLifecycle()
    val partial by speech.partial.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        speaker.warmUp()
        controller.start()
    }
    DisposableEffect(Unit) { onDispose { controller.close() } }
    BackHandler { onClose() }

    val microphone by speech.phase.collectAsStateWithLifecycle()
    val hinge = tabletopHinge()
    val phase = controller.phase
    val paused = phase == LivePhase.Paused || phase == LivePhase.Error
    val status = when (phase) {
        LivePhase.Listening -> when (microphone) {
            SpeechInput.Phase.Starting -> stringResource(R.string.assist_mic_starting)
            SpeechInput.Phase.Processing -> stringResource(R.string.assist_mic_processing)
            else -> stringResource(R.string.voice_now_listening)
        }
        LivePhase.Thinking -> stringResource(R.string.live_thinking)
        LivePhase.Speaking -> stringResource(R.string.live_speaking, assistantName)
        LivePhase.Paused -> stringResource(R.string.live_paused)
        LivePhase.Error -> stringResource(R.string.live_error)
    }
    val shown = when (phase) {
        LivePhase.Listening -> partial
        LivePhase.Speaking -> controller.reply
        LivePhase.Paused -> controller.reply.ifBlank { controller.heard }
        LivePhase.Error -> when (controller.errorText) {
            "unavailable" -> stringResource(R.string.assist_no_recognizer)
            "busy" -> stringResource(R.string.voice_turn_busy, controller.heard)
            else -> stringResource(R.string.assist_voice_failed)
        }
        LivePhase.Thinking -> controller.heard
    }
    val text = remember(shown) { nl.bartvandermeeren.dudan.voice.SpeechText.fromMarkdown(shown) }
    val background = MaterialTheme.colorScheme.background
    val sky = Brush.verticalGradient(listOf(background, LocalAccent.current.color.copy(alpha = 0.12f), background))
    BoxWithConstraints(Modifier.fillMaxSize().background(background)) {
        // Bounds are window-relative, so apply system insets inside each pane.
        val density = LocalDensity.current
        val top = with(density) { (hinge?.bounds?.top ?: 0).toDp() }
        val bottom = with(density) { (hinge?.bounds?.bottom ?: 0).toDp() }
        val flex = top >= 144.dp && maxHeight - bottom >= 176.dp
        val transcriptLimit = maxHeight * 0.53f
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(
                Modifier.fillMaxWidth()
                    .then(if (flex) Modifier.height(top) else Modifier.weight(1f))
                    .background(sky)
                    .then(if (phase == LivePhase.Speaking) Modifier.clickable { controller.interrupt() } else Modifier)
                    .statusBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    stringResource(R.string.voice_live_title, assistantName),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    color = Palette.TextSecondary,
                )
                Spacer(Modifier.height(24.dp))
                VoiceWaveform(
                    level, Modifier.size(112.dp, 64.dp),
                    paused = paused,
                    pulsing = phase == LivePhase.Thinking || phase == LivePhase.Speaking,
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    status,
                    style = MaterialTheme.typography.headlineMedium,
                    color = Palette.TextPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 540.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (flex) Spacer(Modifier.height(bottom - top))
            Column(
                Modifier.fillMaxWidth()
                    .then(
                        if (flex) Modifier.weight(1f).background(Palette.ChromeSolid, RoundedCornerShape(26.dp))
                        else Modifier.heightIn(max = transcriptLimit),
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Column(
                    Modifier.widthIn(max = 600.dp).weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (flex) {
                        Text(
                            stringResource(R.string.voice_transcript),
                            style = MaterialTheme.typography.titleMedium,
                            color = Palette.TextSecondary,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    if (text.isNotBlank()) Text(
                        text,
                        style = MaterialTheme.typography.titleLarge,
                        color = Palette.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(24.dp))
                }
                Row(
                    Modifier.widthIn(max = 390.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    LiveAction(
                        if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        stringResource(if (paused) R.string.live_resume else R.string.live_pause),
                        Modifier.weight(1f),
                        enabled = !controller.preparingDraft,
                    ) { if (paused) controller.resume() else controller.pause() }
                    if (onDraft != null) {
                        LiveAction(
                            Icons.Rounded.Edit, stringResource(R.string.voice_to_draft), Modifier.weight(1f),
                            enabled = (phase == LivePhase.Error && controller.errorText == "busy") ||
                                (!controller.preparingDraft && phase == LivePhase.Listening &&
                                    (microphone == SpeechInput.Phase.Listening || microphone == SpeechInput.Phase.Processing)),
                        ) { controller.saveDraft(onDraft) }
                    }
                    LiveAction(
                        Icons.Rounded.CallEnd, stringResource(R.string.live_end),
                        Modifier.weight(1f), end = true, onClick = onClose,
                    )
                }
            }
        }
        Box(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 12.dp, top = 4.dp)) {
            ChatPanelButton()
        }
    }
}

@Composable
private fun LiveAction(
    icon: ImageVector,
    label: String,
    modifier: Modifier,
    enabled: Boolean = true,
    end: Boolean = false,
    onClick: () -> Unit,
) {
    val ink = if (enabled) Palette.TextPrimary else Palette.TextSecondary
    Column(
        modifier.clip(RoundedCornerShape(24.dp))
            .clickable(enabled = enabled, role = UiRole.Button, onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(56.dp).background(if (end) Color(0xFFC23242) else Palette.Surface, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = if (end) Color.White else ink, modifier = Modifier.size(24.dp))
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = ink, textAlign = TextAlign.Center)
    }
}

/** A book posture or a wide flat screen has no horizontal hinge between content and controls. */
@Composable
private fun tabletopHinge(): FoldingFeature? {
    val activity = LocalActivity.current ?: return null
    val features = remember(activity) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map { info ->
            info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
                it.orientation == FoldingFeature.Orientation.HORIZONTAL && it.state == FoldingFeature.State.HALF_OPENED
            }
        }
    }
    val hinge by features.collectAsStateWithLifecycle(initialValue = null)
    return hinge
}
