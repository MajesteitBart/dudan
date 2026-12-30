package nl.bartvandermeeren.dudan.assist

import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import android.widget.Toast
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.ui.openui.DocumentPane
import nl.bartvandermeeren.dudan.ui.openui.LocalSavedCards
import nl.bartvandermeeren.dudan.ui.openui.SavedCardsHost
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.ScreenshotMonitor
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.ui.chat.AssistantMessageItem
import nl.bartvandermeeren.dudan.ui.chat.BackgroundResultItem
import nl.bartvandermeeren.dudan.ui.chat.UserMessageItem
import nl.bartvandermeeren.dudan.ui.components.Composer
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.DudanMark
import nl.bartvandermeeren.dudan.ui.components.VoiceWaveform
import nl.bartvandermeeren.dudan.ui.components.windowGlass
import nl.bartvandermeeren.dudan.ui.openui.LocalOpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.OpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.openExternalUrl
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.LocalReduceTransparency
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.voice.SpeechInput

private val emptyConversation = MutableStateFlow(Conversation(""))

@Composable
fun AssistOverlay(state: AssistState) {
    val phase by state.speech.phase.collectAsState()
    val level by state.speech.level.collectAsState()
    val heard by state.speech.partial.collectAsState()
    val speakingId by state.speaker.speakingId.collectAsState()
    val skillState by state.skillCatalog.state.collectAsState()
    val skills = skillState.skills.orEmpty()
    val conversationFlow = remember(state.sessionId) { state.sessionId?.let { state.engine.conversation(it) } ?: emptyConversation }
    val conversation by conversationFlow.collectAsState()
    val settings = state.settings ?: AppSettings()
    val listening = phase != SpeechInput.Phase.Idle
    val hasChat = conversation.messages.isNotEmpty()
    val keyboard = LocalSoftwareKeyboardController.current

    // Android forces the session window into adjust=pan. While the keyboard animates in, the view root
    // pans to keep the focused field visible, and because Compose moves the field without a View layout
    // pass that stale pan sticks on top of imePadding. A real layout pass makes the view root recompute.
    val view = LocalView.current
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(imeBottom) { view.requestLayout() }

    // Any app can sit behind the overlay, so its panels are glass only while the system blurs that app.
    val reduced = LocalReduceTransparency.current
    LaunchedEffect(reduced) { state.setBackdropBlur(!reduced) }
    val panel = windowGlass(Palette.OverlayGlass, Palette.OverlaySolid)

    var confirming by remember(state.shown, state.screenshot) { mutableStateOf(false) }
    fun requestScreen() {
        keyboard?.hide()
        state.cancelListening()
        confirming = true
    }
    LaunchedEffect(listening) { if (listening) keyboard?.hide() }
    Box(Modifier.fillMaxSize()) {
        // The entire area outside the assistant dismisses it, including during dictation.
        Box(
            Modifier
                .fillMaxSize()
                .background(Palette.BackdropEdge.copy(alpha = if (hasChat || confirming) 0.52f else 0.32f))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { state.dismiss() },
        )

        AnimatedVisibility(
            visible = state.shown,
            enter = slideInVertically(tween(200)) { it / 4 } + fadeIn(tween(180)),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val shot = state.screenshot
                if (confirming && shot != null) {
                    ScreenConfirmation(
                        settings.assistantName,
                        onCancel = { confirming = false },
                        onAttach = {
                            state.attachScreenshot = true
                            confirming = false
                        },
                    )
                    return@Column
                }
                if (!settings.isConfigured && state.settings != null) {
                    NotConfiguredCard(panel, onOpen = state::openFullChat)
                }
                if (hasChat) {
                    // Weighted so the composer below always keeps its room when space runs out.
                    Box(Modifier.weight(1f, fill = false)) {
                        ResponsePanel(state, conversation, settings, speakingId, panel, skills)
                    }
                }
                if (shot != null && !state.attachScreenshot && !conversation.isBusy && !listening) {
                    Chip(
                        panel,
                        icon = { Icon(Icons.Outlined.ScreenshotMonitor, null, tint = Palette.Icon, modifier = Modifier.size(20.dp)) },
                        label = stringResource(R.string.ask_about_screen),
                        onClick = ::requestScreen,
                    )
                }
                if (shot != null && state.attachScreenshot) {
                    Row(
                        Modifier.pane(RoundedCornerShape(22.dp), panel).padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(Modifier.size(64.dp).pane(RoundedCornerShape(14.dp), Palette.OverlaySolid, outline = Palette.Hairline)) {
                            Image(shot.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        }
                        Text(stringResource(R.string.screen_attached), modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                        PlainIconButton(Icons.Rounded.Close, stringResource(R.string.action_remove), onClick = { state.attachScreenshot = false }, size = 48.dp, iconSize = 20.dp)
                    }
                }
                if (!listening && state.text.isBlank() && !conversation.isBusy) {
                    state.voiceNotice?.let { notice ->
                        Text(
                            stringResource(notice),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.TextPrimary,
                            modifier = Modifier
                                .pane(RoundedCornerShape(18.dp), Palette.OverlaySolid, outline = Palette.Hairline)
                                .padding(horizontal = 16.dp, vertical = 10.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                if (listening) {
                    VoicePanel(
                        state, settings.assistantName, phase, level, heard,
                        onScreen = if (shot != null && !state.attachScreenshot && !conversation.isBusy) ::requestScreen else null,
                    )
                    return@Column
                }
                Composer(
                    text = state.text,
                    onTextChange = {
                        if (it.isNotBlank()) state.cancelListening()
                        state.text = it
                    },
                    placeholder = stringResource(R.string.composer_hint, settings.assistantName),
                    attachments = emptyList(),
                    onRemoveAttachment = {},
                    listening = false,
                    voiceLevel = 0f,
                    busy = conversation.isBusy,
                    onAddClick = {
                        state.cancelListening()
                        if (state.screenshot != null && !state.attachScreenshot) requestScreen() else state.openFullChat()
                    },
                    onMicClick = state::startListening,
                    onStopListening = state::stopListening,
                    onSend = {
                        keyboard?.hide()
                        state.send()
                    },
                    onStop = state::stop,
                    onLiveClick = state::openLive,
                    containerColor = panel,
                    solidColor = Palette.OverlaySolid,
                    containerWash = Color.Transparent,
                    skills = skills,
                )
            }
        }
    }
}

@Composable
private fun ResponsePanel(
    state: AssistState,
    conversation: Conversation,
    settings: AppSettings,
    speakingId: String?,
    panel: Color,
    skills: List<SkillInfo>,
) {
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.58f).dp
    val skillSlugs = remember(skills) { skills.mapTo(HashSet()) { SkillTags.slug(it.name) } }
    val listState = rememberLazyListState()
    val last = conversation.messages.lastOrNull()
    val retryId = conversation.retryId
    val reviewId = conversation.reviewId
    LaunchedEffect(conversation.messages.size, last?.text?.length, last?.steps?.size, last?.state) {
        listState.scrollToItem(conversation.messages.size)
    }
    Box(Modifier.fillMaxWidth().pane(RoundedCornerShape(28.dp), panel)) {
        Column {
            Row(Modifier.padding(start = 20.dp, end = 6.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                DudanMark(size = 18.dp, working = conversation.isBusy)
                Spacer(Modifier.size(10.dp))
                Text(settings.assistantName, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Palette.TextSecondary)
                PlainIconButton(Icons.Outlined.OpenInFull, stringResource(R.string.open_full_chat), onClick = state::openFullChat, size = 48.dp, iconSize = 20.dp)
                PlainIconButton(Icons.Rounded.Close, stringResource(R.string.action_close), onClick = state.dismiss, size = 48.dp, iconSize = 22.dp)
            }
            val context = LocalContext.current
            val cards = remember(conversation.messages, conversation.cardChoices) { conversation.savedCards() }
            var reading by remember(conversation.sessionId) { mutableStateOf<String?>(null) }
            // What a document sends is answered in the chat.
            val openUiHost = remember(state, conversation.sessionId) {
                OpenUiHost(send = { text -> state.sendFromReply(text).also { if (it) reading = null } }, openUrl = { openExternalUrl(context, it) })
            }
            val pages = rememberSaveableStateHolder()
            val jump = rememberCoroutineScope()
            val notSaved = stringResource(R.string.openui_not_saved)
            val savedCards = remember(cards) {
                SavedCardsHost(
                    cards = cards,
                    save = { card, group, picks ->
                        if (!state.engine.saveCard(conversation.sessionId, card, group, picks)) Toast.makeText(context, notSaved, Toast.LENGTH_SHORT).show()
                    },
                    show = { card ->
                        if (card.isDocument) reading = card.id
                        else jump.launch { listState.animateScrollToItem(conversation.messages.indexOfFirst { it.id == card.messageId }.coerceAtLeast(0)) }
                    },
                )
            }
            val document = reading?.let { cards[it] }
            CompositionLocalProvider(LocalOpenUiHost provides openUiHost, LocalSavedCards provides savedCards) {
                if (document != null) pages.SaveableStateProvider("${conversation.sessionId}/${document.id}") {
                    DocumentPane(document, onClose = { reading = null }, Modifier.heightIn(max = maxHeight), conversation.replyTo(document))
                } else LazyColumn(
                    state = listState,
                    modifier = Modifier.heightIn(max = maxHeight),
                    contentPadding = PaddingValues(bottom = 16.dp, top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    itemsIndexed(conversation.messages, key = { _, m -> m.id }) { index, message ->
                        when (message.role) {
                            Role.User -> UserMessageItem(message, skillSlugs = skillSlugs)
                            Role.Background -> BackgroundResultItem(
                                message = message,
                                assistantName = settings.assistantName,
                                reviewing = conversation.reviewing,
                                reviewError = conversation.reviewError,
                                onReview = state::reviewBackground.takeIf { message.id == reviewId },
                            )
                            Role.Assistant -> AssistantMessageItem(
                                message = message,
                                formReply = conversation.messages.getOrNull(index + 1)?.takeIf { it.role == Role.User }?.text,
                                canRetry = message.id == retryId,
                                speaking = speakingId == message.id,
                                onSpeak = {
                                    if (speakingId == message.id) state.speaker.stop()
                                    else state.speaker.speak(message.id, message.text, settings.speechLanguage)
                                },
                                onRetry = { state.sessionId?.let(state.engine::retry) },
                                onApproval = { choice -> state.sessionId?.let { state.engine.resolveApproval(it, choice) } },
                            )
                        }
                    }
                    item(key = "bottom") { Spacer(Modifier.size(1.dp)) }
                }
            }
        }
    }
}

@Composable
private fun NotConfiguredCard(panel: Color, onOpen: () -> Unit) {
    Box(Modifier.fillMaxWidth().pane(RoundedCornerShape(26.dp), panel).clickable(onClick = onOpen)) {
        Text(
            stringResource(R.string.assist_not_configured, LocalHarness.current.name),
            style = MaterialTheme.typography.bodyLarge,
            color = Palette.TextPrimary,
            modifier = Modifier.padding(20.dp),
        )
    }
}

@Composable
private fun Chip(panel: Color, icon: @Composable () -> Unit, label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .pane(CircleShape, panel)
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        icon()
        Text(label, style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
    }
}

@Composable
private fun VoicePanel(
    state: AssistState,
    assistantName: String,
    phase: SpeechInput.Phase,
    level: Float,
    heard: String,
    onScreen: (() -> Unit)?,
) {
    val status = stringResource(
        when (phase) {
            SpeechInput.Phase.Starting -> R.string.assist_mic_starting
            SpeechInput.Phase.Processing -> R.string.assist_mic_processing
            else -> R.string.voice_now_listening
        },
    )
    Column(
        Modifier.fillMaxWidth().pane(RoundedCornerShape(28.dp), Palette.OverlaySolid)
            .verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            DudanMark(size = 20.dp)
            Spacer(Modifier.size(10.dp))
            Text(assistantName, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
            PlainIconButton(
                Icons.Rounded.Close,
                stringResource(R.string.voice_cancel),
                onClick = state::cancelListening,
                iconSize = 22.dp,
            )
        }
        VoiceWaveform(level, Modifier.size(112.dp, 52.dp), pulsing = phase == SpeechInput.Phase.Processing)
        Text(
            status,
            style = MaterialTheme.typography.headlineSmall,
            color = Palette.TextPrimary,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (heard.isNotBlank()) {
            val scroll = rememberScrollState()
            LaunchedEffect(heard, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Text(
                heard, Modifier.heightIn(max = 110.dp).verticalScroll(scroll).padding(horizontal = 8.dp),
                style = MaterialTheme.typography.bodyLarge, color = Palette.TextSecondary, textAlign = TextAlign.Center,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            if (onScreen != null) {
                TextButton(onClick = onScreen, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ask_about_screen), textAlign = TextAlign.Center)
                }
            }
            TextButton(
                onClick = state::stopListening,
                enabled = phase == SpeechInput.Phase.Listening,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.action_send), textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun ScreenConfirmation(assistantName: String, onCancel: () -> Unit, onAttach: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().pane(RoundedCornerShape(28.dp), Palette.OverlaySolid)
            .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(R.string.voice_add_screen),
            style = MaterialTheme.typography.titleLarge,
            color = Palette.TextPrimary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Text(
            stringResource(R.string.voice_screen_explainer, assistantName),
            style = MaterialTheme.typography.bodyLarge,
            color = Palette.TextSecondary,
        )
        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.voice_cancel), textAlign = TextAlign.Center)
            }
            TextButton(onClick = onAttach, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.voice_attach_screen), textAlign = TextAlign.Center)
            }
        }
    }
}
