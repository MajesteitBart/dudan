package nl.bartvandermeeren.dudan.ui.chat

import nl.bartvandermeeren.dudan.openui.SavedCard
import androidx.compose.runtime.rememberUpdatedState
import android.widget.Toast
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import nl.bartvandermeeren.dudan.ui.components.LocalThreadTitles
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.data.TodayActivity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role as SemanticRole
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.extras.TaskDetails
import nl.bartvandermeeren.dudan.chat.BusySendMode
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.data.DesktopState
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.LiveCallButton
import nl.bartvandermeeren.dudan.ui.components.Composer
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.chat.canFile
import nl.bartvandermeeren.dudan.ui.extras.ChatMarkMenu
import nl.bartvandermeeren.dudan.ui.paneColumn
import nl.bartvandermeeren.dudan.ui.paneEnd
import nl.bartvandermeeren.dudan.ui.paneText
import nl.bartvandermeeren.dudan.ui.openui.LocalOpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.LocalSavedCards
import nl.bartvandermeeren.dudan.ui.openui.OpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.SavedCardsHost
import nl.bartvandermeeren.dudan.ui.openui.openExternalUrl
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** The messages take no more than this, centered in a wider pane. */
internal val ChatColumnWidth = 680.dp

/** Callbacks the activity provides because they need permissions or activity result launchers. */
class ChatHostActions(
    val onMic: () -> Unit,
    val onStopListening: () -> Unit,
    val onSendWhileListening: () -> Unit,
    val onLive: () -> Unit,
    val onPickPhotos: () -> Unit,
    val onTakePhoto: () -> Unit,
    val onPickFiles: () -> Unit,
)

/** Today and active conversations share a single draft field, attachments and voice state. */
@Composable
fun ChatPane(
    vm: MainViewModel,
    settings: AppSettings,
    dockedPanel: Boolean?,
    onMenu: () -> Unit,
    listening: Boolean,
    voiceLevel: Float,
    voiceText: String,
    actions: ChatHostActions,
    modifier: Modifier = Modifier,
    today: @Composable (Modifier, () -> Unit) -> Unit,
) {
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    var preview by remember(settings.server, conversation.sessionId) { mutableStateOf<Media?>(null) }
    preview?.let { MediaViewer(it, onClose = { preview = null }, onUse = vm::usePhoto) }
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val speakingId by vm.speaker.speakingId.collectAsStateWithLifecycle()
    val catalog by vm.modelCatalog.collectAsStateWithLifecycle()
    val skillState by vm.skillCatalog.state.collectAsStateWithLifecycle()
    val skills = skillState.skills.orEmpty()
    // The list loads at start; if Hermes was out of reach then, a typed `$` tries again.
    val typingTag = '$' in vm.composerText
    LaunchedEffect(typingTag) { if (typingTag) vm.skillCatalog.ensureLoaded() }
    val composerFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val chatId = conversation.sessionId
    val secretDraft = vm.secretDraft
    val secretNames = secretDraft?.names.orEmpty()
    val canAddSecret = settings.harness == Harness.Booper && sessions.secretAttachments && SecretDraft.canAttach(conversation) &&
        vm.attachments.isEmpty() && !vm.preparingSend && !listening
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
            if (it.checking) R.string.message_reply_checking else R.string.message_reply_missing,
        )) else it
    }
    var showQuote by rememberSaveable(chatId) { mutableStateOf(false) }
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
    LaunchedEffect(vm.focusComposer, listening, chatId) {
        // While listening the prompt bar shows the waveform instead of the field.
        if (vm.focusComposer && !listening && chatId == vm.currentId.value) {
            composerFocus.requestFocus()
            keyboard?.show()
            vm.focusComposer = false
        }
    }
    val messages = conversation.messages
    var confirmStop by remember(conversation.sessionId, messages.lastOrNull()?.id, conversation.isBusy) { mutableStateOf(false) }
    var showModelPicker by rememberSaveable(conversation.sessionId) { mutableStateOf(false) }
    var showAddMenu by rememberSaveable(conversation.sessionId) { mutableStateOf(false) }
    val profile = ChatEngine.profileOf(conversation.sessionId)
    val session = sessions.items.firstOrNull { it.id == conversation.sessionId }
    val empty = conversation.showGreeting && session?.mainChat != true
    LaunchedEffect(session) { session?.let(vm.engine::findSubject) }

    // Assistant chats (side key, overlay) run on the fast model; everything else on the normal one.
    val activeModel = settings.modelFor(profile)
    val modelTitle = activeModel.label?.takeIf { it != activeModel.model }
        ?: (activeModel.model ?: catalog?.currentModel)?.let(::prettyModelName)
        ?: stringResource(R.string.model_default, LocalHarness.current.name)
    val modelSubtitle = modelModeLabel(activeModel)
    val chooseModel = {
        vm.loadModels()
        showModelPicker = true
    }

    ChatColumn(modifier.fillMaxSize().imePadding(), newChat = empty) {
        if (empty) {
            if (vm.canReturnToThread && conversation.isNew) {
                TopBar(
                    dockedPanel = dockedPanel,
                    hasUpdates = false,
                    onMenu = vm::returnToThread,
                    returning = true,
                    onModel = chooseModel,
                    identity = {
                        Text(stringResource(R.string.new_chat), style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
                    },
                ) {}
                Spacer(Modifier.weight(1f))
            } else {
                today(Modifier.weight(1f).fillMaxWidth(), chooseModel)
            }
        } else {
            TopBar(
                dockedPanel = dockedPanel,
                hasUpdates = dockedPanel != true && vm.marks.any { (id, mark) ->
                    id != conversation.sessionId && mark.unread != null && sessions.items.firstOrNull { it.id == id }.let {
                        it?.mainChat == true || (it?.canFile != false && mark.inInbox())
                    }
                },
                onMenu = if (vm.canReturnToThread) vm::returnToThread else onMenu,
                returning = vm.canReturnToThread,
                onModel = chooseModel,
                identity = {
                    ChatIdentity(session?.displayTitle, settings.assistantName, activeModel, catalog)
                },
            ) {
                if (!conversation.isBusy && !vm.preparingSend) LiveCallButton(actions.onLive)
                if (dockedPanel == false) PlainIconButton(DudanIcons.NewChat, stringResource(R.string.new_chat), onClick = vm::newChat, iconSize = 23.dp)
                androidx.compose.runtime.key(conversation.sessionId) {
                    ConversationMenu(vm, session)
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
                    else -> androidx.compose.runtime.key(settings.serverUrl, settings.apiKey, conversation.sessionId) {
                        CompositionLocalProvider(LocalCite provides { selection ->
                            vm.updateQuote(chatId, selection)
                            if (chatId == vm.currentId.value) vm.focusComposer = true
                        }) {
                            MessageList(vm, settings, speakingId, skills, session?.displayTitle, session?.jobId,
                                sessions.messageReferences) { preview = it }
                        }
                    }
                }
            }
        }

        androidx.compose.runtime.key(conversation.sessionId) {
            val canSteerRun = conversation.activeRunId != null && messages.lastOrNull()?.let { it.approval == null && !it.stopping } == true
            val canSteerDraft = secretDraft == null && quote?.unavailable != true && quote?.reference == null && conversation.isBusy && canSteerRun &&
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
                    .widthIn(max = 680.dp)
                    .padding(horizontal = 24.dp),
            )
            // Keep the draft editable and send the original URI, even when two chats share a title.
            val titles = LocalThreadTitles.current
            val draft = vm.composerText
            val threadPreview = remember(draft, titles) {
                ThreadLinks.matches(draft).mapNotNull { titles[it.groupValues[1]]?.takeIf(String::isNotBlank) }
                    .joinToString("  ·  ", limit = 3)
            }
            if (threadPreview.isNotEmpty()) Text(
                threadPreview, color = LocalAccent.current.soft, style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
            val noteLabel = stringResource(R.string.quote_note)
            val replyLabel = stringResource(R.string.quote_reply)
            Composer(
                secrets = secretDraft?.let { { SecretChips(it.names, vm::removeSecret) } },
                text = vm.composerText,
                quote = quote?.let { selected -> { QuoteChip(selected) { showQuote = true } } },
                iris = LocalDark.current && LocalAccent.current == Accent.Blue,
                onTextChange = { vm.composerText = it },
                placeholder = if (conversation.isBusy) stringResource(R.string.chat_followup_hint)
                    else stringResource(R.string.chat_draft_hint, settings.assistantName),
                attachments = vm.attachments,
                onRemoveAttachment = vm::removeAttachment,
                listening = listening,
                voiceLevel = voiceLevel,
                voiceText = voiceText,
                busy = conversation.isBusy || vm.preparingSend,
                queueEnabled = secretDraft == null && (conversation.isBusy || !conversation.followUps.isEmpty),
                canSteer = canSteerDraft,
                onAddClick = { showAddMenu = true },
                onMicClick = actions.onMic.takeIf { secretDraft == null },
                onStopListening = actions.onStopListening,
                onSend = {
                    when {
                        listening -> actions.onSendWhileListening()
                        secretDraft != null -> vm.sendWithSecrets(chatId, settings, secretDraft, noteLabel, replyLabel)
                        else -> vm.send()
                    }
                },
                onQueue = { vm.send(mode = BusySendMode.Queue) },
                onStop = { if (conversation.isBusy) confirmStop = true else vm.stop() },
                onLiveClick = null,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 680.dp)
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 10.dp),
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
            title = { Text(stringResource(R.string.chat_stop_title)) },
            text = { if (!conversation.followUps.isEmpty) Text(stringResource(R.string.chat_stop_detail)) },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text(stringResource(R.string.chat_continue)) } },
            confirmButton = {
                TextButton(onClick = { confirmStop = false; vm.stop() }) { Text(stringResource(R.string.action_stop)) }
            },
        )
    }

    if (showAddMenu) {
        ChatAddSheet(
            hasSecrets = secretDraft != null,
            onSecret = if (canAddSecret && secretNames.size < SecretDraft.LIMIT) ({ vm.secretEditorOpen = true }) else null,
            onDismiss = { showAddMenu = false },
            actions = actions,
            onLibrary = { vm.screen = nl.bartvandermeeren.dudan.ui.Screen.Library },
            onSkill = {
                if (skills.isEmpty()) {
                    vm.screen = nl.bartvandermeeren.dudan.ui.Screen.Skills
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
    onMenu: () -> Unit,
    returning: Boolean,
    onModel: () -> Unit,
    identity: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            val label = if (returning) R.string.message_reply_back else when (dockedPanel) {
                true -> R.string.today_hide
                false -> R.string.today_show
                null -> if (hasUpdates) R.string.activity_menu else R.string.inbox_title
            }
            PlainIconButton(if (dockedPanel == null || returning) Icons.AutoMirrored.Rounded.ArrowBack else DudanIcons.SidePanel,
                stringResource(label), onClick = onMenu, iconSize = 22.dp, tint = Palette.TextTertiary.copy(alpha = .8f))
            if (hasUpdates && !returning) Box(Modifier.align(Alignment.TopEnd).padding(top = 5.dp, end = 5.dp)
                .size(8.dp).background(LocalAccent.current.color, CircleShape))
        }
        Box(
            Modifier.weight(1f)
                .clickable(role = SemanticRole.Button, onClickLabel = stringResource(R.string.chat_choose_model), onClick = onModel)
                .heightIn(min = 48.dp).padding(start = 4.dp),
            contentAlignment = Alignment.CenterStart,
        ) { identity() }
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
            Text(stringResource(R.string.action_retry))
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
    val context = LocalContext.current
    val notSaved = stringResource(R.string.openui_not_saved)
    val sent by rememberUpdatedState(onSent)
    val openUiHost = remember(vm) {
        OpenUiHost(send = { text -> vm.sendFromReply(text).also { if (it) sent() } }, openUrl = { openExternalUrl(context, it) })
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
                if (!vm.engine.saveCard(chatId, card, group, picks)) Toast.makeText(context, notSaved, Toast.LENGTH_SHORT).show()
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
    references: Boolean,
    preview: (Media) -> Unit,
) {
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val desktops = rememberConversationDesktops(vm.api, conversation.sessionId)
    // A desktop shows while it works; a stopped one leaves the conversation.
    val working = remember(desktops.sessions) { desktops.sessions.filter { it.state != DesktopState.Stopped } }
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
    // Saving a file the agent returned keeps going when its row scrolls away, until the chat closes.
    val saves = rememberAttachmentSaves()
    var reading by remember { mutableStateOf<OutboundAttachment?>(null) }
    reading?.let { file ->
        val source = messages.firstOrNull { file in it.attachments }
        if (source != null) MarkdownReader(vm.api, file, source.id) { reading = null }
    }
    var selectedResult by rememberSaveable(conversation.sessionId) { mutableStateOf<String?>(null) }
    selectedResult?.let { id ->
        val result = messages.firstOrNull { it.id == id }
        result?.scheduled?.let { label ->
            TaskDetails(vm, settings, label.jobId ?: chatJobId, label.title ?: chatTitle,
                conversation.sessionId, chatJobId, messages, id, onDismiss = { selectedResult = null })
        }
    }
    var follow by rememberSaveable(conversation.sessionId) { mutableStateOf(vm.fileTarget == null && vm.taskResultTarget == null && target == null) }
    var previousCount by rememberSaveable(conversation.sessionId) { mutableIntStateOf(0) }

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
        if (taskIndex != null) {
            if (taskIndex >= 0) {
                previousCount = messages.size
                follow = false
                listState.scrollToItem(taskIndex)
                vm.taskResultTarget = null
                return@LaunchedEffect
            }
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
        // A recreated Fold activity already restored its list. Do not jump past the passage being read.
        if (previousCount == messages.size && !follow) return@LaunchedEffect
        if (previousCount == 0) listState.scrollToItem(messages.size) else listState.animateScrollToItem(messages.size)
        previousCount = messages.size
        follow = true
    }
    val last = messages.lastOrNull()
    LaunchedEffect(last?.text?.length, last?.steps?.size, last?.state, last?.approval) {
        if (follow && messages.isNotEmpty()) listState.scrollToItem(messages.size)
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

    val context = LocalContext.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.paneColumn(ChatColumnWidth, ::rewrapped).fillMaxSize(),
        ) {
            itemsIndexed(messages, key = { _, m -> m.id }) { index, message ->
                Column(Modifier.paneText(ChatColumnWidth)) { ReplyLinks(vm, references, conversation.sessionId, message, ::position) {
                    when (message.role) {
                        Role.User -> UserMessageItem(message, skillSlugs = skillSlugs,
                            onPhoto = { preview(historyPhoto(it.source)) },
                            onVideo = { file ->
                                preview(Media.Video(file.name) {
                                    val account = nl.bartvandermeeren.dudan.data.PushWakes.accountOf(settings.server)
                                    vm.videos.find(account, conversation.sessionId, file.path)?.let(android.net.Uri::fromFile)
                                })
                            })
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
                                    stringResource(R.string.followup_sent),
                                    color = Palette.TextSecondary,
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.fillMaxWidth().paneEnd(ChatColumnWidth, clear = -ChatColumnWidth).padding(end = 24.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                                )
                                UserMessageItem(nl.bartvandermeeren.dudan.chat.UiMessage(id, Role.User, steered.text, files = steered.files),
                                    skillSlugs = skillSlugs, sourceId = message.id,
                                    onVideo = { file ->
                                        preview(Media.Video(file.name) {
                                            val account = nl.bartvandermeeren.dudan.data.PushWakes.accountOf(settings.server)
                                            vm.videos.find(account, conversation.sessionId, file.path)?.let(android.net.Uri::fromFile)
                                        })
                                    })
                            }
                            AssistantMessageItem(
                                message = message,
                                formReply = messages.getOrNull(index + 1)?.takeIf { it.role == Role.User }?.text,
                                canRetry = message.id == retryId,
                                speaking = speakingId == message.id,
                                replyTime = message.replyTime(),
                                onSpeak = { vm.toggleSpeak(message.id, message.text) },
                                onRetry = vm::retry,
                                onApproval = vm::resolveApproval,
                                chatTitle = chatTitle,
                                onTask = { selectedResult = message.id },
                                onPersonalTask = { text ->
                                    context.startActivity(TodayActivity.intent(context,
                                        PushWakes.accountOf(settings.server), draft = text))
                                },
                                attachments = {
                                    OutboundAttachments(vm.api, conversation.sessionId, message.attachments, saves,
                                        onUse = vm::usePhoto, onRead = { reading = it })
                                },
                            )
                        }
                    }
                } }
            }
            working.forEach { desktop ->
                item(key = "desktop:${desktop.id}") {
                    val visible = listState.layoutInfo.visibleItemsInfo.any { it.key == "desktop:${desktop.id}" }
                    desktops.capability?.let { capability -> desktops.client?.let { client ->
                        Column(Modifier.paneText(ChatColumnWidth)) { AgentScreenCard(client, desktop, capability, visible, settings.assistantName) }
                    } }
                }
            }
            item(key = "bottom") { Spacer(Modifier.height(1.dp)) }
        }
        AnimatedVisibility(
            visible = listState.canScrollForward && !follow,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
        ) {
            Box(
                Modifier
                    .size(48.dp)
                    .pane(CircleShape, Palette.MenuSolid)
                    .border(1.dp, Palette.Outline, CircleShape)
                    .clickable { follow = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.ArrowDownward, stringResource(R.string.action_scroll_down), tint = Palette.Icon, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ConversationMenu(vm: MainViewModel, session: nl.bartvandermeeren.dudan.data.SessionSummary?) {
    var open by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    Box {
        PlainIconButton(Icons.Rounded.MoreVert, stringResource(R.string.action_more), onClick = { open = true },
            iconSize = 24.dp, tint = Palette.TextTertiary.copy(alpha = .8f))
        GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_title)) },
                leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) },
                onClick = { open = false; vm.screen = nl.bartvandermeeren.dudan.ui.Screen.ChatFiles },
            )
            if (session?.canFile == true) GroupMenuItem(vm, session.id, session.displayTitle) { open = false }
            ChatMarkMenu(vm, vm.currentId.value, session?.displayTitle.orEmpty()) { open = false }
            if (session?.canFile == true) {
                DropdownMenuItem(
                    text = { Text(stringResource(if (session.pinned) R.string.unpin else R.string.pin)) },
                    leadingIcon = { Icon(Icons.Outlined.PushPin, null) },
                    onClick = { open = false; vm.setPinned(session.id, !session.pinned) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.rename)) },
                    leadingIcon = { Icon(Icons.Outlined.DriveFileRenameOutline, null) },
                    onClick = { open = false; renaming = true },
                )
            }
            if (session?.mainChat != true) DropdownMenuItem(
                text = { Text(stringResource(R.string.delete)) },
                leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                onClick = { open = false; confirmDelete = true },
            )
        }
    }
    if (renaming && session?.canFile == true) {
        RenameDialog(session.displayTitle, onDismiss = { renaming = false }, onConfirm = {
            renaming = false
            vm.renameSession(session.id, it)
        })
    }
    if (confirmDelete && session?.mainChat != true) {
        GlassDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_chat_title)) },
            text = { Text(stringResource(R.string.delete_chat_body, session?.displayTitle.orEmpty(), LocalHarness.current.name)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    vm.deleteSession(vm.currentId.value)
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
