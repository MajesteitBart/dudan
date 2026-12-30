package nl.bartvandermeeren.dudan.ui.chat

import nl.bartvandermeeren.dudan.openui.SavedCard
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.bartvandermeeren.dudan.chat.BusySendMode
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.data.DesktopState
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.components.Composer
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.LocalThreadTitles
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.components.windowDragRegion
import nl.bartvandermeeren.dudan.ui.extras.TaskDetails
import nl.bartvandermeeren.dudan.ui.paneColumn
import nl.bartvandermeeren.dudan.ui.paneEnd
import nl.bartvandermeeren.dudan.ui.paneText
import nl.bartvandermeeren.dudan.ui.windowControlsPadding
import nl.bartvandermeeren.dudan.ui.openui.LocalOpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.LocalSavedCards
import nl.bartvandermeeren.dudan.ui.openui.OpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.SavedCardsHost
import nl.bartvandermeeren.dudan.ui.openui.openExternalUrl
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/** What the window does for the chat that needs AWT: file dialogs and screen capture. */
class ChatHostActions(
    val onPickImages: () -> Unit,
    val onScreenshot: () -> Unit,
    val onPickFiles: () -> Unit = {},
)

/** The messages take no more than this, centered in a wider pane. */
internal val ChatColumnWidth = 760.dp

/** Today and active conversations share a single draft field, attachments, quote, and follow-up queue. */
@Composable
fun ChatPane(
    vm: MainViewModel,
    settings: AppSettings,
    dockedPanel: Boolean?,
    onMenu: () -> Unit,
    actions: ChatHostActions,
    modifier: Modifier = Modifier,
    today: @Composable (Modifier, () -> Unit) -> Unit,
) {
    val conversation by vm.conversation.collectAsState()
    var preview by remember(settings.server, conversation.sessionId) { mutableStateOf<Media?>(null) }
    preview?.let { MediaViewer(it, onClose = { preview = null }, onUse = vm::usePhoto) }

    val sessions by vm.sessions.collectAsState()
    val allChats by vm.allChats.collectAsState()
    val speakingId by vm.speaker.speakingId.collectAsState()
    val catalog by vm.modelCatalog.collectAsState()
    val skillState by vm.skillCatalog.state.collectAsState()
    val skills = skillState.skills.orEmpty()
    val typingTag = '$' in vm.composerText
    LaunchedEffect(typingTag) { if (typingTag) vm.skillCatalog.ensureLoaded() }

    val composerFocus = remember { FocusRequester() }
    LaunchedEffect(vm.focusComposer, conversation.sessionId) {
        if (vm.focusComposer && conversation.sessionId == vm.currentId.value) {
            runCatching { composerFocus.requestFocus() }
            vm.focusComposer = false
        }
    }

    val chatId = conversation.sessionId
    val secretDraft = vm.secretDraft
    val secretNames = secretDraft?.names.orEmpty()
    val canAddSecret = settings.harness == Harness.Booper && sessions.secretAttachments && SecretDraft.canAttach(conversation) &&
        vm.attachments.isEmpty() && !vm.preparingSend && vm.replay == null && !vm.calls.ongoing
    if (vm.secretEditorOpen) {
        SecretDialog(
            draft = secretDraft,
            onDismiss = { vm.secretEditorOpen = false },
            onAttach = { secret ->
                vm.secretEditorOpen = false
                vm.attachSecret(chatId, settings, secret)
            },
        )
    }
    val quote = vm.quoteFor(chatId)?.let {
        if (it.unavailable) it.copy(excerpt = stringResource(
            if (it.checking) Res.string.message_reply_checking else Res.string.message_reply_missing,
        )) else it
    }
    var showQuote by remember(chatId) { mutableStateOf(false) }
    if (showQuote && quote != null) {
        QuoteSheet(
            quote = quote,
            onDismiss = { showQuote = false },
            onComment = { vm.updateQuote(chatId, quote.copy(comment = it)) },
            onRemove = { vm.updateQuote(chatId, null) },
            onGo = quote.reference?.let { source ->
                { vm.openMessage(source.sessionId, source.messageId) }
            } ?: { vm.messageTarget = MessagePosition(chatId, quote.messageId) }
                .takeIf { conversation.messages.any { it.id == quote.messageId } },
        )
    }

    val messages = conversation.messages
    var confirmStop by remember(conversation.sessionId, messages.lastOrNull()?.id, conversation.isBusy) { mutableStateOf(false) }
    var showModelPicker by remember(conversation.sessionId) { mutableStateOf(false) }
    var showAddMenu by remember(conversation.sessionId) { mutableStateOf(false) }
    val profile = ChatEngine.profileOf(conversation.sessionId)
    val session = sessions.items.firstOrNull { it.id == conversation.sessionId }
    val empty = conversation.showGreeting && session?.mainChat != true
    LaunchedEffect(session) { session?.let(vm.engine::findSubject) }

    val activeModel = settings.modelFor(profile)
    val modelTitle = activeModel.label?.takeIf { it != activeModel.model }
        ?: (activeModel.model ?: catalog?.currentModel)?.let(::prettyModelName)
        ?: stringResource(Res.string.model_default, LocalHarness.current.name)
    val modelSubtitle = modelModeLabel(activeModel)
    val chooseModel = {
        vm.loadModels()
        showModelPicker = true
    }

    ChatColumn(modifier.fillMaxSize(), newChat = empty) {
        if (empty) {
            if (vm.canReturnToThread && conversation.isNew) {
                TextButton(onClick = vm::returnToThread, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(Res.string.message_reply_back))
                }
                Text(
                    stringResource(Res.string.new_chat),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.titleLarge,
                    color = Palette.TextPrimary,
                )
                Spacer(Modifier.weight(1f))
            } else {
                today(Modifier.weight(1f).fillMaxWidth(), chooseModel)
            }
        } else {
            val hasUpdates = dockedPanel != true && (listOfNotNull(allChats.main) + allChats.active + allChats.working).any {
                it.unread && it.session.id != conversation.sessionId
            }
            TopBar(
                dockedPanel = dockedPanel,
                hasUpdates = hasUpdates,
                canReturnToThread = vm.canReturnToThread,
                onReturnToThread = vm::returnToThread,
                onMenu = onMenu,
                title = session?.chatTitle?.takeIf { it.isNotBlank() } ?: settings.assistantName,
            ) {
                nl.bartvandermeeren.dudan.live.CallAction(vm)
                if (dockedPanel != true) LiveAction(vm, compact = true)
                if (dockedPanel == false) {
                    PlainIconButton(DudanIcons.NewChat, stringResource(Res.string.new_chat), onClick = { vm.newChat() }, size = 44.dp, iconSize = 23.dp)
                }
                key(conversation.sessionId) {
                    ConversationMenu(vm, session, conversation.sessionId)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                when {
                    conversation.loading && messages.isEmpty() -> CircularProgressIndicator(
                        color = Palette.TextSecondary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.align(Alignment.Center).size(28.dp),
                    )
                    conversation.loadError != null && messages.isEmpty() -> LoadError(conversation.loadError!!, onRetry = vm::reloadCurrent)
                    else -> key(settings.serverUrl, settings.apiKey, conversation.sessionId) {
                        CompositionLocalProvider(
                            LocalCite provides { selection ->
                                vm.updateQuote(chatId, selection)
                                if (chatId == vm.currentId.value) vm.focusComposer = true
                            },
                        ) {
                            MessageList(
                                vm = vm,
                                settings = settings,
                                speakingId = speakingId,
                                skills = skills,
                                chatTitle = session?.chatTitle,
                                chatJobId = session?.jobId,
                                onModel = chooseModel,
                                references = sessions.messageReferences,
                                preview = { preview = it },
                            )
                        }
                    }
                }
            }
        }

        key(conversation.sessionId) {
            val canSteerRun = conversation.activeRunId != null && messages.lastOrNull()?.let { it.approval == null && !it.stopping } == true
            val canSteerDraft = secretDraft == null && quote?.unavailable != true && quote?.reference == null && vm.replay == null && conversation.isBusy && canSteerRun &&
                !conversation.followUps.blocksSteer && conversation.followUpError == null &&
                vm.attachments.none { it.file == null }
            FollowUpStrip(
                queue = conversation.followUps,
                images = conversation.queuedImages,
                busy = conversation.isBusy,
                canSteer = canSteerRun,
                onDismissFailed = vm::dismissFailedBatch,
                error = conversation.followUpError,
                checking = conversation.checkingQueue,
                onSteer = vm::steerFollowUp,
                onCancel = vm::cancelFollowUp,
                onSendAll = vm::sendFollowUps,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 760.dp)
                    .padding(horizontal = 24.dp),
            )
            val titles = LocalThreadTitles.current
            val draft = vm.composerText
            val threadPreview = remember(draft, titles) {
                ThreadLinks.matches(draft).mapNotNull { titles[it.groupValues[1]]?.takeIf(String::isNotBlank) }
                    .joinToString("  ·  ", limit = 3)
            }
            if (threadPreview.isNotEmpty()) Text(
                threadPreview,
                color = LocalAccent.current.soft,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 4.dp),
            )
            val replay = vm.replay
            val noteLabel = stringResource(Res.string.quote_note)
            val replyLabel = stringResource(Res.string.quote_reply)
            Composer(
                secrets = secretDraft?.let { { SecretChips(it.names, vm::removeSecret) } },
                text = vm.composerText,
                quote = quote?.let { selected -> { QuoteChip(selected) { showQuote = true } } },
                replay = when {
                    vm.freezingReplay -> { { Text(stringResource(Res.string.replay_freezing), color = Palette.TextSecondary) } }
                    replay != null -> { {
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stringResource(Res.string.replay_attached, replay.count),
                                    style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft,
                                )
                                Text(
                                    stringResource(Res.string.replay_notice, settings.assistantName),
                                    style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary,
                                )
                            }
                            PlainIconButton(Icons.Rounded.Close, stringResource(Res.string.replay_remove), vm::removeReplay)
                        }
                    } }
                    else -> null
                },
                freezingReplay = vm.freezingReplay,
                iris = LocalDark.current && LocalAccent.current == Accent.Blue,
                onTextChange = { if (!vm.secretEditorOpen) vm.composerText = it },
                onSelection = { vm.composerSelection = it },
                placeholder = when {
                    replay != null && quote == null -> stringResource(Res.string.replay_question)
                    conversation.isBusy -> stringResource(Res.string.chat_followup_hint)
                    else -> stringResource(Res.string.chat_draft_hint, settings.assistantName)
                },
                attachments = vm.attachments,
                onRemoveAttachment = vm::removeAttachment,
                busy = conversation.isBusy || (vm.preparingSend && !vm.freezingReplay),
                queueEnabled = secretDraft == null && replay == null && (conversation.isBusy || !conversation.followUps.isEmpty),
                canSteer = canSteerDraft,
                onAddClick = { showAddMenu = true },
                onSend = {
                    if (secretDraft != null) vm.sendWithSecrets(chatId, settings, secretDraft, noteLabel, replyLabel)
                    else vm.send()
                },
                onQueue = { vm.send(mode = BusySendMode.Queue) },
                onStop = { if (conversation.isBusy) confirmStop = true else vm.stop() },
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 760.dp)
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                focusRequester = composerFocus,
                onRetryAttachment = vm::retryUpload,
                onPreview = { preview = it.media() },
                skills = skills,
            )
        }
    }

    if (confirmStop) {
        GlassDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(stringResource(Res.string.chat_stop_title)) },
            text = { if (!conversation.followUps.isEmpty) Text(stringResource(Res.string.chat_stop_detail)) },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text(stringResource(Res.string.chat_continue)) } },
            confirmButton = {
                TextButton(onClick = { confirmStop = false; vm.stop() }) { Text(stringResource(Res.string.action_stop)) }
            },
        )
    }

    if (showAddMenu) {
        ChatAddSheet(
            hasSecrets = secretDraft != null,
            onSecret = if (canAddSecret && secretNames.size < SecretDraft.LIMIT) ({ vm.secretEditorOpen = true }) else null,
            onDismiss = { showAddMenu = false },
            actions = actions,
            onReplay = if (secretDraft == null && vm.canAttachReplay(settings) && vm.replay == null && !vm.preparingSend) vm::attachReplay else null,
            onReleaseReplays = if (vm.hasSharedReplays()) vm::releaseReplays else null,
            onLibrary = { vm.screen = Screen.Library },
            onSkill = {
                if (skills.isEmpty()) {
                    vm.screen = Screen.Skills
                } else {
                    val draft = vm.composerText
                    vm.composerText = if (draft.isEmpty() || draft.last().isWhitespace()) "$draft\$" else "$draft \$"
                    vm.focusComposer = true
                }
            },
            modelName = listOf(modelTitle, modelSubtitle).filter { it.isNotBlank() }.joinToString(" · "),
            onModel = chooseModel,
        )
    }

    if (showModelPicker) {
        ModelPickerSheet(vm, settings, initialProfile = profile, onDismiss = { showModelPicker = false })
    }
}

@Composable
private fun TopBar(
    dockedPanel: Boolean?,
    hasUpdates: Boolean,
    canReturnToThread: Boolean,
    onReturnToThread: () -> Unit,
    onMenu: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .windowControlsPadding()
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            val label = when (dockedPanel) {
                true -> Res.string.today_hide
                false -> Res.string.today_show
                null -> if (hasUpdates) Res.string.activity_menu else Res.string.inbox_title
            }
            PlainIconButton(
                if (dockedPanel == null) Icons.AutoMirrored.Rounded.ArrowBack else DudanIcons.SidePanel,
                stringResource(label),
                onClick = onMenu,
                size = 44.dp,
                iconSize = 22.dp,
            )
            if (hasUpdates) Box(
                Modifier.align(Alignment.TopEnd).padding(top = 5.dp, end = 5.dp)
                    .size(8.dp).background(LocalAccent.current.fill, CircleShape),
            )
        }
        if (canReturnToThread) {
            PlainIconButton(
                Icons.AutoMirrored.Rounded.ArrowBack,
                stringResource(Res.string.desktop_back_to_chat),
                onClick = onReturnToThread,
                size = 44.dp,
                iconSize = 22.dp,
            )
        }
        Box(
            Modifier.weight(1f).heightIn(min = 48.dp).windowDragRegion().padding(horizontal = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium.copy(lineHeight = 21.sp),
                color = Palette.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        actions()
    }
}

@Composable
private fun LoadError(message: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(message, style = MaterialTheme.typography.bodyLarge, color = Palette.TextSecondary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onRetry) {
            Icon(Icons.Rounded.Refresh, null)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(Res.string.action_retry))
        }
    }
}

/**
 * What cards and documents can do in this chat, for the ones in its messages and the one that is open.
 * [open] is the document that is open. [onSent] runs when a button or form in any of them sent a message.
 */
@Composable
internal fun CardHosts(
    vm: MainViewModel, chatId: String, cards: Map<String, SavedCard>, open: String?, onSent: () -> Unit, content: @Composable () -> Unit,
) {
    val sent by rememberUpdatedState(onSent)
    val openUiHost = remember(vm) {
        OpenUiHost(send = { text -> vm.sendFromReply(text).also { if (it) sent() } }, openUrl = ::openExternalUrl, onBusy = vm::replyBusy, onNotSaved = { vm.notify(Res.string.openui_not_saved) })
    }
    val savedCards = remember(vm, cards, chatId, open) {
        SavedCardsHost(
            cards = cards,
            open = open,
            change = { card, change -> vm.engine.changeCard(chatId, card, change = change) },
            ask = { card, text ->
                vm.askAbout(chatId, card, text, beside = true)
                sent()
            },
            chat = chatId,
            drafts = vm.drafts,
            save = { card, group, picks ->
                if (!vm.engine.saveCard(chatId, card, group, picks)) vm.notify(Res.string.openui_not_saved)
            },
            show = { card ->
                if (card.opens) vm.openDocument = chatId to card.id else vm.messageTarget = MessagePosition(chatId, card.messageId)
            },
        )
    }
    CompositionLocalProvider(LocalOpenUiHost provides openUiHost, LocalSavedCards provides savedCards, content = content)
}

@Composable
private fun MessageList(
    vm: MainViewModel,
    settings: AppSettings,
    speakingId: String?,
    skills: List<SkillInfo>,
    chatTitle: String?,
    chatJobId: String?,
    onModel: () -> Unit,
    references: Boolean,
    preview: (Media) -> Unit,
) {
    val conversation by vm.conversation.collectAsState()
    val desktops = rememberConversationDesktops(vm.api, conversation.sessionId)
    val working = remember(desktops.sessions) { desktops.sessions.filter { it.state != DesktopState.Stopped } }
    val screens = desktops.client?.let { client -> remember(client, conversation.sessionId) { AgentScreens(client) } }
    val skillSlugs = remember(skills) { skills.mapTo(HashSet()) { SkillTags.slug(it.name) } }
    val messages = conversation.messages
    val retryId = conversation.retryId.takeIf { conversation.followUps.isEmpty && conversation.followUps.runId == null }
    val reviewId = conversation.reviewId
    val listState = rememberLazyListState()
    fun position(): MessagePosition? {
        val first = messages.getOrNull(listState.firstVisibleItemIndex) ?: return null
        return MessagePosition(conversation.sessionId, first.id, listState.firstVisibleItemScrollOffset)
    }
    val target = vm.messageTarget?.takeIf { it.sessionId == conversation.sessionId }
    val targetIndex = target?.let { anchor -> messages.indexOfFirst { it.id == anchor.id } }
    val saves = rememberAttachmentSaves()
    var reading by remember { mutableStateOf<OutboundAttachment?>(null) }
    reading?.let { file ->
        val source = messages.firstOrNull { file in it.attachments }
        if (source != null) MarkdownReader(vm.api, file, source.id) { reading = null }
    }

    var selectedResult by remember(conversation.sessionId) { mutableStateOf<String?>(null) }
    selectedResult?.let { id ->
        val result = messages.firstOrNull { it.id == id }
        result?.scheduled?.let { label ->
            TaskDetails(
                vm = vm,
                settings = settings,
                jobId = label.jobId ?: chatJobId,
                title = label.title ?: chatTitle,
                chatId = conversation.sessionId,
                chatJobId = chatJobId,
                transcript = messages,
                selected = id,
                onDismiss = { selectedResult = null },
            )
        }
    }

    var follow by remember(conversation.sessionId) { mutableStateOf(vm.fileTarget == null && vm.taskResultTarget == null && target == null) }
    var previousCount by remember(conversation.sessionId) { mutableIntStateOf(0) }

    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress && vm.fileTarget == null && vm.taskResultTarget == null && target == null) follow = !listState.canScrollForward
    }
    val taskTarget = vm.taskResultTarget?.takeIf { it.first == conversation.sessionId }
    val taskIndex = taskTarget?.let { target -> messages.indexOfFirst { it.id == target.second && it.scheduled != null } }
    LaunchedEffect(conversation.sessionId, messages.size, taskTarget, taskIndex, target, targetIndex) {
        if (messages.isEmpty()) return@LaunchedEffect
        if (target != null && targetIndex != null && targetIndex >= 0) {
            previousCount = messages.size
            follow = false
            listState.scrollToItem(targetIndex, target.offset)
            if (vm.messageTarget == target) vm.messageTarget = null
            return@LaunchedEffect
        }
        if (taskIndex != null && taskIndex >= 0) {
            previousCount = messages.size
            follow = false
            listState.scrollToItem(taskIndex)
            vm.taskResultTarget = null
            return@LaunchedEffect
        }
        val file = vm.fileTarget
        if (file != null && file.chat == conversation.sessionId) {
            val at = messages.indexOfFirst(file::belongsTo)
            if (at >= 0) {
                vm.fileTarget = null
                previousCount = messages.size
                follow = false
                listState.scrollToItem(at)
                return@LaunchedEffect
            }
        }
        if (previousCount == messages.size && !follow) return@LaunchedEffect
        if (previousCount == 0) listState.requestScrollToItem(messages.size) else listState.animateScrollToItem(messages.size)
        previousCount = messages.size
        follow = true
    }
    val last = messages.lastOrNull()
    LaunchedEffect(last?.text?.length, last?.steps?.size, last?.state, last?.approval) {
        if (follow && messages.isNotEmpty()) listState.requestScrollToItem(messages.size)
    }
    LaunchedEffect(follow) {
        if (follow && messages.isNotEmpty() && listState.canScrollForward) listState.animateScrollToItem(messages.size)
    }
    LaunchedEffect(working.size) {
        if (follow && working.isNotEmpty()) listState.animateScrollToItem(messages.size + working.size)
    }

    // Another width wraps the text anew. The end stays in view, and elsewhere about the same line stays on top.
    fun rewrapped(was: Int, now: Int) {
        if (messages.isEmpty()) return
        if (follow) listState.requestScrollToItem(messages.size + working.size)
        else listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset * was / now)
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
            modifier = Modifier.paneColumn(ChatColumnWidth, ::rewrapped).fillMaxSize().fadeEdges(top = 14.dp, bottom = 12.dp),
        ) {
            itemsIndexed(messages, key = { _, m -> m.id }) { index, message ->
                Column(Modifier.paneText(ChatColumnWidth)) { ReplyLinks(vm, references, conversation.sessionId, message, ::position) {
                    when (message.role) {
                        Role.User -> UserMessageItem(
                            message = message,
                            skillSlugs = skillSlugs,
                            onPhoto = { preview(historyPhoto(it.source)) },
                        )
                        Role.Background -> BackgroundResultItem(
                            message = message,
                            assistantName = settings.assistantName,
                            reviewing = conversation.reviewing,
                            reviewError = conversation.reviewError,
                            onReview = vm::reviewBackground.takeIf { message.id == reviewId },
                        )
                        Role.Assistant -> {
                            message.steeringInputs.forEach { (id, steered) ->
                                Text(
                                    stringResource(Res.string.followup_sent),
                                    color = Palette.TextSecondary,
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.fillMaxWidth().paneEnd(ChatColumnWidth, clear = -ChatColumnWidth).padding(end = 24.dp),
                                    textAlign = TextAlign.End,
                                )
                                UserMessageItem(
                                    UiMessage(id, Role.User, steered.text, files = steered.files),
                                    skillSlugs = skillSlugs,
                                    sourceId = message.id,
                                )
                            }
                            AssistantMessageItem(
                                message = message,
                                formReply = messages.getOrNull(index + 1)?.takeIf { it.role == Role.User }?.text,
                                canRetry = message.id == retryId,
                                assistantName = settings.assistantName,
                                speaking = speakingId == message.id,
                                onModel = onModel,
                                onSpeak = { vm.toggleSpeak(message.id, message.text) },
                                onRetry = vm::retry,
                                onApproval = vm::resolveApproval,
                                chatTitle = chatTitle,
                                onTask = { selectedResult = message.id },
                                attachments = {
                                    OutboundAttachments(vm.api, conversation.sessionId, message.attachments, saves,
                                        onUse = vm::usePhoto, onRead = { reading = it })
                                },
                            )
                        }
                    }
                } }
            }
            if (screens != null && desktops.capability != null) {
                working.forEach { desktop ->
                    item(key = "desktop:${desktop.id}") {
                        Column(Modifier.paneText(ChatColumnWidth)) { AgentScreenCard(screens.controller(desktop), onOpen = { screens.open = desktop.id }) }
                    }
                }
            }
            item(key = "bottom") { Spacer(Modifier.height(1.dp)) }
        }
        VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd))
        val capability = desktops.capability
        if (screens != null && capability != null) {
            AgentScreenWindows(screens, working, capability, settings.assistantName) { id ->
                listState.layoutInfo.visibleItemsInfo.any { it.key == "desktop:$id" }
            }
        }
        AnimatedVisibility(
            visible = listState.canScrollForward && !follow,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
        ) {
            Box(
                Modifier
                    .size(44.dp)
                    .pane(CircleShape, Palette.MenuSolid)
                    .border(1.dp, Palette.Outline, CircleShape)
                    .clickable { follow = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.ArrowDownward, stringResource(Res.string.action_scroll_down), tint = Palette.Icon, modifier = Modifier.size(20.dp))
            }
        }
    }
}

internal fun Modifier.fadeEdges(top: Dp, bottom: Dp): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val h = size.height
        if (h <= 0f) return@drawWithContent
        val topEnd = (top.toPx() / h).coerceIn(0f, 0.5f)
        val bottomStart = (1f - bottom.toPx() / h).coerceIn(topEnd, 1f)
        drawRect(
            Brush.verticalGradient(0f to Color.Transparent, topEnd to Color.Black, bottomStart to Color.Black, 1f to Color.Transparent),
            blendMode = BlendMode.DstIn,
        )
    }

@Composable
private fun ConversationMenu(vm: MainViewModel, session: SessionSummary?, sessionId: String) {
    var open by remember { mutableStateOf(false) }
    Box {
        PlainIconButton(Icons.Rounded.MoreVert, stringResource(Res.string.action_more), onClick = { open = true }, size = 44.dp, iconSize = 24.dp)
        ChatMenu(
            vm = vm,
            session = session,
            expanded = open,
            onDismiss = { open = false },
            deleteId = sessionId,
            onChatFiles = { vm.screen = Screen.ChatFiles },
        )
    }
}
