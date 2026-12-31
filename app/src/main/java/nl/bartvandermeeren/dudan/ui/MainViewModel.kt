package nl.bartvandermeeren.dudan.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import nl.bartvandermeeren.dudan.ui.chat.DraftQuote
import nl.bartvandermeeren.dudan.ui.chat.MessagePosition
import nl.bartvandermeeren.dudan.ui.chat.SavedReply
import nl.bartvandermeeren.dudan.ui.chat.SecretDraft
import nl.bartvandermeeren.dudan.ui.chat.VideoCache
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.appContainer
import nl.bartvandermeeren.dudan.chat.BusySendMode
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.ChatFiling
import nl.bartvandermeeren.dudan.chat.canFile
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.chat.LibraryFile
import nl.bartvandermeeren.dudan.chat.QueuedFile
import nl.bartvandermeeren.dudan.chat.QueuedFollowUp
import nl.bartvandermeeren.dudan.chat.userMessage
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.ChatSecret
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.AppVisibility
import nl.bartvandermeeren.dudan.data.ChatInbox
import nl.bartvandermeeren.dudan.data.LatestMessagesWidget
import nl.bartvandermeeren.dudan.data.todayIds
import nl.bartvandermeeren.dudan.data.ChatMark
import nl.bartvandermeeren.dudan.data.Marks
import nl.bartvandermeeren.dudan.data.ClarkAvatar
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.data.FileRef
import nl.bartvandermeeren.dudan.data.MAX_ATTACHMENT_BYTES
import nl.bartvandermeeren.dudan.data.ModelCatalog
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.data.UploadClient
import nl.bartvandermeeren.dudan.ui.components.Attachment
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.PickedFile
import nl.bartvandermeeren.dudan.ui.components.UploadState

enum class Screen { Chat, Activity, Settings, Search, Live, Skills, Jobs, Library, ChatFiles }

/** A short message for a toast: a string resource and its format arguments. */
data class Notice(@param:StringRes val text: Int, val args: List<Any> = emptyList())

internal sealed interface GroupSheet {
    data class Move(val id: String, val title: String) : GroupSheet

    /** Without a [name] it's a new group, that [chat] goes into. */
    data class Edit(val name: String?, val chat: String? = null) : GroupSheet
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val container = app.appContainer
    val engine = container.engine
    val speaker = container.speaker
    val api = container.api
    internal val liveCalls = container.liveCalls
    val skillCatalog = container.skillCatalog

    val settings: StateFlow<AppSettings?> = container.chatSettings

    val sessions = engine.sessions
    internal val work = container.work
    private val inbox = ChatInbox(app)
    private var inboxAccount by mutableStateOf<String?>(null)
    internal val inboxKey get() = inboxAccount?.takeIf { it == container.followUps.account }
    internal val browseTargets = nl.bartvandermeeren.dudan.ui.extras.BrowseTargets()
    private var storedMarks by mutableStateOf<Marks>(emptyMap())
    internal val marks: Marks get() = if (container.followUps.account == inboxAccount) storedMarks else emptyMap()

    internal fun changeMark(id: String, title: String, change: (ChatMark) -> ChatMark) {
        val account = container.followUps.account ?: return
        viewModelScope.launch {
            try {
                if (sessions.value.items.any { it.id == id && it.mainChat }) inbox.promote(account, id)
                inbox.update(account, id, title) { old ->
                    val next = change(old)
                    if (sessions.value.items.any { it.id == id && it.mainChat }) {
                        next.copy(placement = old.placement, group = old.group)
                    } else next
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _notices.trySend(Notice(R.string.activity_save_failed))
            }
        }
    }

    /** Asks the chat list for the inbox, whatever list is open. */
    internal var showInbox by mutableStateOf(false)

    /** The sheet that moves a chat to a group, or makes or changes one. */
    internal var groupSheet by mutableStateOf<GroupSheet?>(null)

    internal fun filing() = ChatFiling(marks.mapNotNull { (id, mark) -> mark.group?.let { id to it } }.toMap(), sessions.value.items)

    internal fun groupChats(on: Boolean) {
        viewModelScope.launch { settingsRepository.setGroupChats(on) }
    }

    /** Stores what a [ChatFiling] wants changed, then says so with [done]. */
    internal fun fileChats(groups: Map<String, String?>, done: Notice? = null) {
        val account = inboxKey
        val allowed = groups - sessions.value.items.filterNot { it.canFile }.map { it.id }.toSet()
        if (account == null || allowed.isEmpty()) return
        viewModelScope.launch {
            try {
                inbox.file(account, allowed)
                done?.let(_notices::trySend)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _notices.trySend(Notice(R.string.activity_save_failed))
            }
        }
    }

    internal fun markRead(id: String, revision: Long) = changeMark(id, "") { it.read(revision) }

    internal fun coverChat(covered: Boolean) {
        AppVisibility.drawerCoversChat = covered
        if (!covered) markVisibleChatRead()
    }

    private fun markVisibleChatRead() {
        val c = conversation.value
        if (c.sessionId != _currentId.value || !AppVisibility.shows(c.sessionId)) return
        val mark = marks[c.sessionId] ?: return
        if (mark.visibleIn(c)) markRead(c.sessionId, mark.changed)
    }

    private val _currentId = MutableStateFlow(engine.startNew())
    val currentId: StateFlow<String> = _currentId

    @OptIn(ExperimentalCoroutinesApi::class)
    val conversation: StateFlow<Conversation> = _currentId
        .flatMapLatest { engine.conversation(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Conversation(_currentId.value, isNew = true))

    internal var secretDraft by mutableStateOf<SecretDraft?>(null)
        private set
    internal var secretEditorOpen by mutableStateOf(false)

    internal fun discardSecrets() {
        secretEditorOpen = false
        secretDraft = null
    }

    private var destination by mutableStateOf(Screen.Chat)
    var screen: Screen
        get() = destination
        set(value) {
            browseTargets.returnToResults = false
            if (value != Screen.Chat) discardSecrets()
            destination = value
        }

    private val quotes = mutableStateMapOf<String, DraftQuote>()
    internal fun quoteFor(sessionId: String) = quotes[sessionId]

    internal fun updateQuote(sessionId: String, quote: DraftQuote?) {
        if (sessionId != _currentId.value) return
        if (quote != null && (secretDraft?.containsValue(quote.comment) == true ||
                secretDraft?.containsValue(quote.excerpt) == true)) {
            _notices.trySend(Notice(R.string.secret_public_error))
            return
        }
        val previous = quotes[sessionId]
        if (quote == null) quotes.remove(sessionId) else quotes[sessionId] = quote
        if (previous?.reference == null && previous?.unavailable != true && quote?.reference == null) return
        if (engine.conversation(sessionId).value.isNew) return
        val key = container.followUps.draftKey(sessionId) ?: return
        val encoded = SavedReply.encode(sessionId, quote)
        container.followUps.writeDraft("$key:reply", encoded)
    }

    private fun restoreReply(sessionId: String) {
        val saved = if (engine.conversation(sessionId).value.isNew) {
            val draft = quotes[sessionId] ?: return
            SavedReply(draft.reference ?: return, draft.sourceDigest ?: return, draft.comment)
        } else {
            val key = container.followUps.draftKey(sessionId) ?: return
            SavedReply.decode(container.followUps.readDraft("$key:reply"))?.takeIf { it.quote.sessionId == sessionId } ?: return
        }
        // Block sending an orphaned instruction until the server confirms the exact source is still visible.
        val pending = DraftQuote("", "", reference = saved.quote, sourceDigest = saved.sourceDigest,
            comment = saved.comment, unavailable = true, checking = true)
        quotes.remove(sessionId)
        quotes[sessionId] = pending
        val source = saved.quote.sessionId
        engine.loadAround(source, saved.quote.messageId) { id ->
            if (quotes[sessionId] !== pending) return@loadAround
            val row = engine.conversation(source).value.messages.firstOrNull { it.id == id }
            quotes[sessionId] = saved.restore(source, row) ?: pending.copy(checking = false)
        }
    }

    private var draftText by mutableStateOf("")
    private var draftSave: Job? = null
    private var draftSaveKey: String? = null
    var composerText: String
        get() = draftText
        set(value) {
            if (secretDraft?.containsValue(value) == true) {
                _notices.trySend(Notice(R.string.secret_public_error))
                return
            }
            draftText = value
            draftSave?.cancel()
            val id = _currentId.value
            if (engine.conversation(id).value.isNew) return
            val key = container.followUps.draftKey(id) ?: return
            draftSaveKey = key
            // Clear on send immediately. Encrypt after a short typing pause instead of every keystroke.
            draftSave = viewModelScope.launch {
                if (value.isNotBlank()) kotlinx.coroutines.delay(250)
                container.followUps.writeDraft(key, value)
            }
        }

    private data class ParkedDraft(val text: String, val attachments: List<Attachment>)
    private val parked = mutableMapOf<String, ParkedDraft>()

    private fun parkDraft() {
        if (composerText.isNotEmpty() || attachments.isNotEmpty()) {
            parked[_currentId.value] = ParkedDraft(composerText, attachments.toList())
            attachments.clear()
        }
    }

    /** A notification can open this chat or another while a follow-up is still being typed. */
    private fun switchDraft(id: String) {
        if (_currentId.value == id) return
        if (draftSave?.isActive == true) {
            draftSave?.cancel()
            draftSaveKey?.let { container.followUps.writeDraft(it, draftText) }
        }
        _currentId.value = id
        val previous = parked.remove(id)
        draftText = previous?.text ?: container.followUps.draftKey(id)?.let(container.followUps::readDraft).orEmpty()
        clearAttachments()
        if (previous != null) attachments.addAll(previous.attachments)
        restoreReply(id)
    }
    val attachments = mutableStateListOf<Attachment>()
    private var attachmentIds = 0L
    private var draftGeneration = 0L
    private var pendingPickerCount = 0
    private var pendingPickerUris = 0
    private val uploadSlots = Semaphore(2)
    internal val videos = VideoCache(File(app.cacheDir, "sent-videos"))
    private val captures = mutableMapOf<Long, VideoCache.Capture>()

    /** An edit replaces only the selected draft image. An edit of a sent image starts a new copy. */
    internal fun usePhoto(id: Long?, bitmap: Bitmap, prompt: String): Boolean {
        if (rejectMixedDraft()) return false
        if (preparingSend) return false
        if (id == null) {
            if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
                _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
                return false
            }
            addImage(bitmap)
        } else {
            val index = attachments.indexOfFirst { it.id == id && it.file == null }
            if (index < 0) return false
            attachments[index] = Attachment(id, bitmap = bitmap)
        }
        if (prompt.isNotBlank()) composerText = listOf(composerText.trimEnd(), prompt.trim()).filter { it.isNotBlank() }.joinToString("\n")
        return true
    }

    /** One-shot requests from intents (assist gesture, "open this chat") that the UI must act on. */
    internal data class TodayRequest(val action: String, val account: String, val draft: String?)
    private val today = Channel<TodayRequest>(Channel.CONFLATED)
    internal val todayRequests = today.receiveAsFlow()
    internal fun todayRequest(action: String, account: String, draft: String? = null) {
        today.trySend(TodayRequest(action, account, draft))
    }

    internal data class VoiceRequest(val live: Boolean, val external: Boolean, val account: String?, val assistant: Boolean) {
        fun opensLive(settings: AppSettings) = live || (assistant && settings.useLiveAssistant)

        // In-chat dictation stays in place. Every shortcut allocates its own ID,
        // even if the previous call ended without leaving a visible message.
        fun newThread(start: (ModelProfile) -> String): String? = when {
            assistant -> start(ModelProfile.Assistant)
            live -> start(ModelProfile.Chats)
            else -> null
        }
    }
    private val _voiceRequests = Channel<VoiceRequest>(Channel.CONFLATED)
    internal val voiceRequests = _voiceRequests.receiveAsFlow()

    val modelCatalog = MutableStateFlow<ModelCatalog?>(null)
    val modelCatalogError = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            var lastSeq = engine.completedTurns.value?.seq ?: 0L
            engine.completedTurns.collect { turn ->
                if (turn != null && turn.seq > lastSeq) {
                    lastSeq = turn.seq
                    if (marks[turn.sessionId]?.placement?.settled == true) {
                        changeMark(turn.sessionId, "") { it.wakeSettled() }
                    }
                }
            }
        }
        viewModelScope.launch {
            settings.map { it?.server }.distinctUntilChanged().collectLatest { server ->
                storedMarks = emptyMap()
                val account = server?.let(PushWakes::accountOf) ?: return@collectLatest
                inboxAccount = account
                inbox.observe(account).flowOn(Dispatchers.IO).catch {
                    _notices.trySend(Notice(R.string.activity_load_failed))
                }.collect {
                    storedMarks = it
                    markVisibleChatRead()
                }
            }
        }
        viewModelScope.launch {
            conversation.collect { if (!it.isBusy) markVisibleChatRead() }
        }
        viewModelScope.launch {
            settings.collect { s ->
                if (s?.isConfigured != true) return@collect
                engine.discoverFeatures()
                if (!engine.sessions.value.loadedOnce) engine.refreshSessions()
                skillCatalog.ensureLoaded()
            }
        }
        viewModelScope.launch {
            _currentId.collect { AppVisibility.openSessionId = it }
        }
        viewModelScope.launch {
            // Back on the chat from another screen, what it shows now counts as seen.
            kotlinx.coroutines.flow.combine(snapshotFlow { screen }, liveCalls.current) { page, call ->
                if (call == null) page else Screen.Live
            }.collect {
                AppVisibility.chatOnScreen = it == Screen.Chat
                AppVisibility.liveOnScreen = it == Screen.Live
                markVisibleChatRead()
                markScheduledSeen()
            }
        }
        viewModelScope.launch {
            // A task chat on screen counts as seen up to its newest result, which the catch-up check then doesn't report.
            conversation.map { it.sessionId to newestScheduledMs(it) }.distinctUntilChanged().collect { markScheduledSeen() }
        }
        viewModelScope.launch {
            // Chats, runs and models belong to one server; switching servers starts clean.
            var previousServer: nl.bartvandermeeren.dudan.data.HermesApi.ServerConfig? = null
            settings.collect { s ->
                if (s?.harness != Harness.Booper || !s.isConfigured) discardSecrets()
                val server = s?.server ?: return@collect
                if (previousServer != null && previousServer != server) {
                    modelCatalog.value = null
                    draftSave?.cancel()
                    threadTrail.clear()
                    _currentId.value = engine.startNew()
                    navigation++
                    messageTarget = null
                    parked.values.flatMap { it.attachments }.forEach { forgetUpload(it.id) }
                    parked.clear()
                    quotes.clear()
                    draftText = ""
                    fileTarget = null
                    taskResultTarget = null
                    library = null
                    libraryViews.clear()
                    drafts.clear()
                    openDocument = null
                    browseTargets.clear()
                    clearAttachments()
                    engine.discoverFeatures()
                    engine.refreshSessions()
                    loadModels()
                    skillCatalog.refresh()
                }
                previousServer = server
            }
        }
    }

    /** Starts a chat; [profile] Assistant marks chats started by the assistant gesture so they use the fast model. */
    fun newChat(profile: ModelProfile = ModelProfile.Chats) {
        navigation++
        messageTarget = null
        threadTrail.clear()
        chatOpened++
        fileTarget = null
        taskResultTarget = null
        val current = conversation.value
        val reusable = current.isNew && current.messages.isEmpty() && ChatEngine.profileOf(current.sessionId) == profile
        if (!reusable) switchDraft(engine.startNew(profile))
        else {
            quotes.remove(_currentId.value)
            composerText = ""
            clearAttachments()
        }
        screen = Screen.Chat
    }

    internal var chatOpened by mutableStateOf(0L)
        private set

    fun openNotification(id: String, account: String, messageId: String? = null) {
        viewModelScope.launch {
            if (PushWakes.accountOf(container.settings.current().server) == account) {
                if (messageId == null) openSession(id) else openMessage(id, messageId, fromNotification = true)
            }
        }
    }

    internal var library: nl.bartvandermeeren.dudan.ui.extras.LibraryCache? = null
    internal var fileTarget by mutableStateOf<LibraryFile?>(null)

    internal var taskResultTarget by mutableStateOf<Pair<String, String>?>(null)

    internal fun openTaskResult(sessionId: String, messageId: String) {
        if (screen != Screen.Chat || currentId.value != sessionId) openSession(sessionId)
        fileTarget = null
        taskResultTarget = sessionId to messageId
    }

    internal fun openFileChat(file: LibraryFile) {
        openSession(file.chat)
        fileTarget = file
    }

    private data class ThreadVisit(val sessionId: String, val position: MessagePosition?)
    private val threadTrail = mutableStateListOf<ThreadVisit>()
    internal var messageTarget by mutableStateOf<MessagePosition?>(null)
    /** The document that is open beside or over its chat, as chat and document id. */
    internal var openDocument by mutableStateOf<Pair<String, String>?>(null)
    /** Documents the user is writing in, by chat and document. What is written is kept as it goes. */
    internal val drafts = mutableStateMapOf<String, nl.bartvandermeeren.dudan.ui.openui.DocumentDraft>()
    /** What the library shows, by the one chat it is about or null for all. */
    internal val libraryViews = mutableStateMapOf<String?, nl.bartvandermeeren.dudan.ui.extras.LibraryView>()

    /** Goes to where [card] is in its chat, with a document open. */
    internal fun openArtifact(chat: String, card: nl.bartvandermeeren.dudan.openui.SavedCard, beside: Boolean = true) {
        if (screen != Screen.Chat || _currentId.value != chat) openSession(chat)
        if (!card.opens) messageTarget = MessagePosition(chat, card.messageId) else if (beside) openDocument = chat to card.id
    }

    /** Puts a passage in the message box of its chat. The user finishes the question and sends it. */
    internal fun askAbout(chat: String, card: nl.bartvandermeeren.dudan.openui.SavedCard, passage: String, beside: Boolean) {
        openArtifact(chat, card, beside)
        val line = getApplication<Application>().getString(R.string.ask_draft, card.title, passage.take(1_000))
        composerText = listOf(composerText.trimEnd(), line).filter { it.isNotEmpty() }.joinToString("\n\n") + " "
        focusComposer = true
    }

    private val paneStore = app.getSharedPreferences("panes", android.content.Context.MODE_PRIVATE)
    /** The list, chat and document beside each other. Widths the user dragged stay for the next launch. */
    internal val panes = PaneState(
        paneStore.getFloat("list", 0f).takeIf { it > 0f }, paneStore.getFloat("chat", 0f).takeIf { it > 0f },
    ) { list, chat -> paneStore.edit().putFloat("list", list ?: 0f).putFloat("chat", chat).apply() }
    private var navigation = 0L
    internal val canReturnToThread get() = threadTrail.isNotEmpty()

    internal fun followThreadLink(id: String) {
        val current = _currentId.value
        if (id == current) return
        threadTrail.add(ThreadVisit(current, null))
        showThread(id)
    }

    internal fun returnToThread() {
        val previous = threadTrail.removeLastOrNull() ?: return
        val leaving = _currentId.value
        if (engine.conversation(leaving).value.isNew && leaving !in parked) quotes.remove(leaving)
        showThread(previous.sessionId)
        messageTarget = previous.position
    }

    /** Keep the originating text, quote and uploaded files out of the new composer. */
    private fun visit(id: String, position: MessagePosition?): Boolean {
        val current = _currentId.value
        if (id == current) {
            screen = Screen.Chat
            return true
        }
        if (preparingSend || uploadJobs.isNotEmpty() || pendingPickerCount > 0) {
            _notices.trySend(Notice(R.string.message_reply_busy))
            return false
        }
        parkDraft()
        threadTrail.add(ThreadVisit(current, position))
        showThread(id)
        return true
    }

    internal fun replyTo(quote: DraftQuote, newChat: Boolean, position: MessagePosition?) {
        val ref = quote.reference ?: return
        if (ref.sessionId != _currentId.value || !engine.sessions.value.messageReferences) return
        if (ref.excerpt.length > 100_000) {
            _notices.trySend(Notice(R.string.message_reply_long))
            return
        }
        if (quote.ambiguous) {
            _notices.trySend(Notice(R.string.message_reply_ambiguous))
            return
        }
        if (newChat && !visit(engine.startNew(), position)) return
        updateQuote(_currentId.value, quote)
        focusComposer = true
    }

    internal fun openLinkedChat(sessionId: String, position: MessagePosition?) {
        visit(sessionId, position)
    }

    internal fun openMessage(
        sessionId: String,
        messageId: String,
        position: MessagePosition? = null,
        fromNotification: Boolean = false,
    ) {
        // An account-checked alert opens its chat even offline. Only the scroll needs the exact row.
        // A quote still needs a fresh access check before we leave the current conversation.
        if (fromNotification) {
            if (!visit(sessionId, position)) return
            messageTarget = null
        }
        val request = ++navigation
        val origin = _currentId.value
        engine.loadAround(sessionId, messageId) { id ->
            if (request != navigation || _currentId.value != origin) return@loadAround
            if (id == null) {
                if (!fromNotification) _notices.trySend(Notice(R.string.message_reply_missing))
            } else if (fromNotification || visit(sessionId, position)) {
                messageTarget = MessagePosition(sessionId, id)
            }
        }
    }

    fun openSession(id: String) {
        threadTrail.clear()
        showThread(id)
    }

    private fun showThread(id: String) {
        navigation++
        messageTarget = null
        chatOpened++
        fileTarget = null
        taskResultTarget = null
        switchDraft(id)
        engine.load(id)
        screen = Screen.Chat
    }

    fun reloadCurrent() = engine.load(_currentId.value, force = true)

    /** The app is back in front: show what arrived while it was away, such as background results. */
    fun onAppResumed() {
        engine.discoverFeatures()
        if (quotes[_currentId.value]?.reference != null) restoreReply(_currentId.value)
        ChatInbox.sync.refresh()
        container.syncPush()
        markVisibleChatRead()
        engine.load(_currentId.value)
        if (engine.sessions.value.loadedOnce) {
            engine.refreshSessions()
            val app = getApplication<Application>()
            if (todayIds(app).isNotEmpty()) LatestMessagesWidget.refresh(app)
        }
        markScheduledSeen()
    }

    private fun newestScheduledMs(c: Conversation): Long? = c.messages.mapNotNull { if (it.scheduled != null) it.finishedAtMs else null }.maxOrNull()

    private fun markScheduledSeen() {
        if (!AppVisibility.shows(_currentId.value) || screen != Screen.Chat) return
        val c = conversation.value
        val newest = newestScheduledMs(c) ?: return
        val server = settings.value?.server?.let(nl.bartvandermeeren.dudan.data.PushWakes::accountOf) ?: return
        val deliveries = c.messages.mapNotNull { it.scheduled?.deliveryId }
        viewModelScope.launch { container.scheduledResults.markSeen(server, c.sessionId, newest / 1000.0, deliveries) }
    }

    /** The user asks the agent to act on background results that came in after its turn. */
    fun reviewBackground() {
        speaker.stop()
        engine.reviewBackground(_currentId.value, getApplication<Application>().getString(R.string.background_review_prompt))
    }

    /** True while picked images are being encoded; the composer counts as busy so nothing overtakes that turn. */
    var preparingSend by mutableStateOf(false)
        private set

    /** Short messages for the UI to show as a toast. */
    private val _notices = Channel<Notice>(Channel.BUFFERED)
    val notices = _notices.receiveAsFlow()

    /** The send that is waiting for uploads or encoding photos; Stop cancels it. */
    private var pendingSend: Job? = null

    internal fun removeSecret(name: String) {
        secretDraft = secretDraft?.remove(name)
    }

    private fun rejectMixedDraft(): Boolean {
        if (secretDraft == null) return false
        _notices.trySend(Notice(R.string.secret_wait))
        return true
    }

    private fun readyForSecret(id: String, config: AppSettings): Boolean =
        id == _currentId.value && config.server == settings.value?.server && screen == Screen.Chat &&
            engine.sessions.value.secretAttachments && !preparingSend && attachments.isEmpty() &&
            pendingPickerCount == 0 && liveCalls.current.value == null && settings.value?.harness == Harness.Booper &&
            SecretDraft.canAttach(engine.conversation(id).value)

    internal fun attachSecret(id: String, config: AppSettings, secret: ChatSecret) {
        if (!readyForSecret(id, config)) {
            _notices.trySend(Notice(R.string.secret_wait))
            return
        }
        val next = SecretDraft.attach(secretDraft, id, config.server, secret)
        val quote = quotes[id]
        if (next == null || next.containsValue(composerText) || next.containsValue(quote?.comment.orEmpty()) ||
            next.containsValue(quote?.excerpt.orEmpty())) {
            _notices.trySend(Notice(R.string.secret_public_error))
            return
        }
        secretDraft = next
        focusComposer = true
    }

    /** Only an explicit composer send can consume the chips visible when Send was pressed. */
    internal fun sendWithSecrets(id: String, config: AppSettings, draft: SecretDraft, noteLabel: String, replyLabel: String) {
        if (draft !== secretDraft || !readyForSecret(id, config)) {
            _notices.trySend(Notice(R.string.secret_wait))
            return
        }
        val quote = quotes[id]
        if (quote?.unavailable == true || (quote?.reference != null && !engine.sessions.value.messageReferences)) {
            _notices.trySend(Notice(R.string.message_reply_missing))
            return
        }
        val reply = composerText.trim()
        if (reply.isEmpty() && quote?.comment.isNullOrBlank()) {
            _notices.trySend(Notice(R.string.secret_instruction))
            return
        }
        val text = quote?.withReply(reply, noteLabel, replyLabel) ?: reply
        speaker.stop()
        val accepted = draft.submit(engine.conversation(id).value, config.server, text) { instruction, secrets ->
            engine.send(id, instruction, quote = quote?.reference, secrets = secrets)
        }
        if (accepted) {
            secretDraft = null
            updateQuote(id, null)
            composerText = ""
        } else {
            _notices.trySend(Notice(R.string.secret_not_sent))
        }
    }

    fun send(textOverride: String? = null, mode: BusySendMode = BusySendMode.Steer) {
        if (rejectMixedDraft()) return
        if (pendingPickerCount > 0) {
            _notices.trySend(Notice(R.string.file_metadata_pending))
            return
        }
        val sessionId = _currentId.value
        val quote = quotes[sessionId]
        val reference = quote?.reference
        if (quote?.unavailable == true || (reference != null && !engine.sessions.value.messageReferences)) {
            _notices.trySend(Notice(R.string.message_reply_missing))
            return
        }
        val draft = composerText
        val reply = (textOverride ?: draft).trim()
        if (reference != null && reply.isEmpty() && quote.comment.isBlank() && attachments.isEmpty()) {
            _notices.trySend(Notice(R.string.message_reply_empty))
            return
        }
        val app = getApplication<Application>()
        val text = quote?.withReply(reply, app.getString(R.string.quote_note), app.getString(R.string.quote_reply)) ?: reply
        fun accepted() {
            if (quotes[sessionId] == quote) updateQuote(sessionId, null)
            if (_currentId.value == sessionId && composerText == draft) composerText = ""
        }
        val picked = attachments.toList()
        if (text.isEmpty() && picked.isEmpty()) return
        if (preparingSend) return
        fun waits() = engine.conversation(sessionId).value.let { it.isBusy || !it.followUps.isEmpty }
        // Capture which run (if any) was eligible when Send was pressed so a slow upload never steers a later turn.
        val steerTarget = if (reference != null || mode == BusySendMode.Queue || picked.any { it.file == null }) null else engine.steerableRunId(sessionId)
        // A follow-up steers the running turn by default, or waits in line when queued; the draft clears once accepted.
        if (picked.isEmpty() && waits()) {
            if (engine.submitFollowUp(sessionId, text, steer = steerTarget != null, targetRunId = steerTarget, quote = reference)) accepted()
            else _notices.trySend(Notice(R.string.followup_save_failed))
            return
        }
        if (!waits()) speaker.stop()
        if (picked.isEmpty()) {
            if (engine.send(sessionId, text, quote = reference)) accepted()
            return
        }
        if (picked.any { it.file?.upload is UploadState.Failed }) {
            _notices.trySend(Notice(R.string.upload_fix_first))
            return
        }
        preparingSend = true
        pendingSend = viewModelScope.launch {
            try {
                // Files upload as soon as they're picked; wait for the ones still on their way.
                val files = awaitUploads(picked.filter { it.file != null }.map { it.id }) ?: return@launch
                val images = mutableListOf<PreparedImage>()
                var imageBytes = 0L
                for (attachment in picked.filter { it.file == null }) {
                    val prepared = try {
                        when {
                            attachment.bitmap != null -> withContext(Dispatchers.Default) { ImageCodec.prepare(attachment.bitmap) }
                            attachment.uri != null -> ImageCodec.prepare(getApplication(), attachment.uri)
                            else -> null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (prepared == null) {
                        // Keep the draft and attachments so the user can fix it instead of losing the photo.
                        _notices.trySend(Notice(R.string.image_prepare_failed))
                        return@launch
                    }
                    imageBytes += prepared.bytes.size
                    if (imageBytes > MAX_IMAGE_BYTES_PER_TURN) {
                        _notices.trySend(Notice(R.string.images_too_large))
                        return@launch
                    }
                    images += prepared
                }
                // Stop may have come in while a photo was being encoded.
                ensureActive()
                // The turn this waited behind can have ended while the files were on their way.
                val queue = waits()
                val taken = if (queue) {
                    val ids = picked.filter { it.file != null }.map { uploadIds[it.id]?.id }
                    engine.submitFollowUp(
                        sessionId,
                        text,
                        images,
                        files.zip(ids) { ref, id -> QueuedFile(ref, id) },
                        steer = steerTarget != null,
                        targetRunId = steerTarget,
                        quote = reference,
                    )
                } else engine.send(sessionId, text, images, files, quote = reference)
                if (!taken && queue) _notices.trySend(Notice(R.string.followup_save_failed))
                if (taken) {
                    val sent = picked.map { it.id }.toSet()
                    sent.forEach { uploadIds.remove(it) }
                    val server = settings.value?.server
                    picked.filter { it.file != null }.zip(files).forEach { (item, ref) ->
                        captures.remove(item.id)?.let { capture ->
                            container.appScope.launch(Dispatchers.IO) {
                                if (server == null) capture.discard()
                                else capture.commit(PushWakes.accountOf(server), sessionId, ref.path)
                            }
                        }
                    }
                    if (_currentId.value == sessionId) {
                        accepted()
                        attachments.removeAll { it.id in sent }
                    }
                }
            } finally {
                preparingSend = false
                pendingSend = null
            }
        }
    }

    /** The uploaded files once all of [ids] are in, or null when one failed or was removed. */
    private suspend fun awaitUploads(ids: List<Long>): List<FileRef>? {
        if (ids.isEmpty()) return emptyList()
        val states = snapshotFlow { ids.map { id -> attachments.firstOrNull { it.id == id }?.file?.upload } }
            .first { list -> list.all { it is UploadState.Done } || list.any { it == null || it is UploadState.Failed } }
        return states.takeIf { list -> list.all { it is UploadState.Done } }?.map { (it as UploadState.Done).ref }
    }

    /** Sends a queued follow-up into the running turn now. */
    fun steerFollowUp(id: String) = engine.steerFollowUp(_currentId.value, id)

    fun cancelFollowUp(id: String) {
        engine.cancelFollowUp(_currentId.value, id)?.let { takeBack(listOf(it)) }
    }

    /** Deletes the files of messages that were never sent from the server. */
    private fun takeBack(items: List<QueuedFollowUp>) {
        val server = settings.value?.uploads ?: return
        items.flatMap { it.files }.mapNotNull { it.uploadId }.forEach { deleteFromHost(UploadClient.UploadHandle(it, server)) }
    }

    /** Sends what waits as one turn, after the turn it waited on stopped or failed. */
    fun dismissFailedBatch() = engine.dismissFailedBatch(_currentId.value)

    fun sendFollowUps() {
        engine.sendFollowUps(_currentId.value)
    }

    /** Sends what an OpenUI button or follow-up in a reply asks for. The draft in the composer stays. */
    fun sendFromReply(text: String): Boolean {
        if (preparingSend) return false
        speaker.stop()
        return engine.send(_currentId.value, text)
    }

    fun stop() {
        val waiting = pendingSend
        if (waiting != null && waiting.isActive) {
            waiting.cancel()
            // A follow-up was still getting its files ready, so Stop also means the turn it waits behind.
            if (!conversation.value.isBusy) return
        }
        engine.stop(_currentId.value)
    }
    fun retry() = engine.retry(_currentId.value)
    fun resolveApproval(choice: String) = engine.resolveApproval(_currentId.value, choice)

    fun addImage(uri: Uri) {
        if (rejectMixedDraft()) return
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        attachments += Attachment(++attachmentIds, uri = uri)
    }

    fun addImage(bitmap: Bitmap) {
        if (rejectMixedDraft()) return
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        attachments += Attachment(++attachmentIds, bitmap = bitmap)
    }

    /**
     * Adds what the user picked or shared. Photos the phone can decode go to the model as pictures,
     * as before; anything else (video, PDF, documents, archives) is uploaded to the Hermes host.
     */
    fun addPicked(uris: List<Uri>, mimeHint: String? = null) {
        if (rejectMixedDraft()) return
        if (uris.isEmpty()) return
        val available = (MAX_DRAFT_ATTACHMENTS - attachments.size - pendingPickerUris).coerceAtLeast(0)
        val accepted = uris.take(available)
        if (accepted.size < uris.size) _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
        if (accepted.isEmpty()) return
        val generation = draftGeneration
        pendingPickerCount++
        pendingPickerUris += accepted.size
        viewModelScope.launch {
            try {
                // Asking a document provider about a file is IPC, and a cloud provider can take seconds.
                val picked = withContext(Dispatchers.IO) {
                    accepted.map { uri -> uri to runCatching { FileInfo.of(getApplication(), uri) } }
                }
                if (generation != draftGeneration) return@launch
                if (picked.any { it.second.isFailure }) _notices.trySend(Notice(R.string.file_read_failed))
                picked.forEach { (uri, result) ->
                    val info = result.getOrNull() ?: return@forEach
                    if (isModelPhoto(info.mime, mimeHint)) {
                        addImage(uri)
                    } else {
                        val video = info.mime == "application/octet-stream" && mimeHint?.startsWith("video/") == true
                        addFile(uri, if (video) FileInfo(info.name, "video/*", info.size) else info)
                    }
                }
            } finally {
                if (generation == draftGeneration) {
                    pendingPickerCount--
                    pendingPickerUris -= accepted.size
                }
            }
        }
    }

    private fun addFile(uri: Uri, info: FileInfo) {
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        if (info.size > MAX_ATTACHMENT_BYTES) {
            _notices.trySend(Notice(R.string.file_too_large, listOf(info.name, MAX_ATTACHMENT_BYTES / (1024 * 1024))))
            return
        }
        val attachment = Attachment(++attachmentIds, uri = uri, file = PickedFile(info.name, info.mime, info.size))
        attachments += attachment
        startUpload(attachment.id)
    }

    private val uploadJobs = mutableMapOf<Long, Job>()

    /**
     * The upload service's id per attachment, so a removed file can be deleted from the Hermes host.
     * The upload client sets it from its own thread.
     */
    private val uploadIds = ConcurrentHashMap<Long, UploadClient.UploadHandle>()

    private fun updateFile(id: Long, transform: (PickedFile) -> PickedFile) {
        val index = attachments.indexOfFirst { it.id == id }
        if (index < 0) return
        val attachment = attachments[index]
        val file = attachment.file ?: return
        attachments[index] = attachment.copy(file = transform(file))
    }

    private fun startUpload(id: Long) {
        val attachment = attachments.firstOrNull { it.id == id } ?: return
        val uri = attachment.uri ?: return
        val picked = attachment.file ?: return
        val uploader = settings.value?.uploads?.let(container.uploads::forServer) ?: container.uploads
        updateFile(id) { it.copy(upload = UploadState.Uploading(0)) }
        uploadJobs.remove(id)?.cancel()
        // A retry starts a new upload; the failed one's partial file isn't needed any more.
        uploadIds.remove(id)?.let(::deleteFromHost)
        uploadJobs[id] = viewModelScope.launch {
            var capture: VideoCache.Capture? = null
            try {
                // Some providers don't report a size; count the bytes once instead.
                val size = if (picked.size > 0) picked.size else withContext(Dispatchers.IO) { FileInfo.countBytes(getApplication(), uri) }
                if (size != picked.size) updateFile(id) { it.copy(size = size) }
                if (size > MAX_ATTACHMENT_BYTES) {
                    throw UploadClient.UploadException(
                        getApplication<Application>().getString(R.string.file_too_large, picked.name, MAX_ATTACHMENT_BYTES / (1024 * 1024)),
                    )
                }
                val source = UriSource(getApplication(), uri, picked.name, picked.mime, size)
                if (picked.mime.startsWith("video/")) capture = videos.Capture(source)
                val ref = uploadSlots.withPermit {
                    uploader.upload(
                        capture ?: source,
                        onCreated = { handle -> uploadIds[id] = handle },
                        onProgress = { sent ->
                            viewModelScope.launch {
                                updateFile(id) { file -> if (file.upload is UploadState.Uploading) file.copy(upload = UploadState.Uploading(sent)) else file }
                            }
                        },
                    )
                }
                if (attachments.any { it.id == id }) {
                    capture?.let { captures[id] = it }
                    capture = null
                }
                updateFile(id) { it.copy(upload = UploadState.Done(ref)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = uploadFailure(e)
                updateFile(id) { it.copy(upload = UploadState.Failed(reason)) }
                _notices.trySend(Notice(R.string.upload_failed, listOf(picked.name, reason)))
            } finally {
                capture?.let { container.appScope.launch(Dispatchers.IO) { it.discard() } }
                if (uploadJobs[id] == coroutineContext[Job]) uploadJobs.remove(id)
                // Removed while the upload was being created: forgetUpload had no id to delete then.
                if (attachments.none { it.id == id }) uploadIds.remove(id)?.let(::deleteFromHost)
            }
        }
    }

    private fun uploadFailure(e: Exception): String {
        val app = getApplication<Application>()
        return when {
            e is UploadClient.UploadException && e.status in setOf(401, 403) -> app.getString(R.string.upload_rejected_key)
            container.settingsSnapshot.value.pairedRelay && e is UploadClient.UploadException -> when {
                e.status == 404 || e.code == UploadClient.NOT_UPLOAD_SERVICE -> app.getString(R.string.upload_relay_disabled)
                e.status == 507 -> app.getString(R.string.upload_relay_full)
                e.status == 429 -> app.getString(R.string.upload_relay_busy)
                e.status == 413 -> app.getString(R.string.upload_relay_large)
                e.code == "checksum_mismatch" -> app.getString(R.string.upload_relay_damaged)
                e.code == "changed" -> app.getString(R.string.upload_relay_changed)
                e.status == 0 -> e.message ?: app.getString(R.string.file_read_failed)
                else -> app.getString(R.string.upload_relay_failed)
            }
            container.settingsSnapshot.value.pairedRelay && e is java.io.IOException ->
                app.getString(R.string.upload_relay_failed)
            e is UploadClient.UploadException && e.code == UploadClient.NOT_UPLOAD_SERVICE -> app.getString(R.string.upload_not_service)
            e is java.net.ConnectException || e is java.net.UnknownHostException || e is java.net.SocketTimeoutException ->
                app.getString(R.string.upload_unreachable, container.settingsSnapshot.value.harness.name)
            else -> e.message ?: e.toString()
        }
    }

    fun retryUpload(attachment: Attachment) = startUpload(attachment.id)

    fun removeAttachment(attachment: Attachment) {
        pendingSend?.cancel()
        attachments.removeAll { it.id == attachment.id }
        forgetUpload(attachment.id)
    }

    override fun onCleared() {
        discardSecrets()
        captures.values.forEach { container.appScope.launch(Dispatchers.IO) { it.discard() } }
        super.onCleared()
    }

    /** Stops an upload and deletes what already reached the Hermes host; the file was never sent. */
    private fun forgetUpload(id: Long) {
        captures.remove(id)?.let { container.appScope.launch(Dispatchers.IO) { it.discard() } }
        uploadJobs.remove(id)?.cancel()
        uploadIds.remove(id)?.let(::deleteFromHost)
    }

    private fun deleteFromHost(handle: UploadClient.UploadHandle) {
        container.appScope.launch { container.uploads.deleteEventually(handle) }
    }

    private fun clearAttachments() {
        discardSecrets()
        draftGeneration++
        pendingPickerCount = 0
        pendingPickerUris = 0
        pendingSend?.cancel()
        attachments.forEach { forgetUpload(it.id) }
        attachments.clear()
    }

    /** Set when the prompt bar should take the focus and show the keyboard; the chat screen clears it. */
    var focusComposer by mutableStateOf(false)

    fun useSkill(skill: SkillInfo) {
        chatOpened++
        composerText = SkillTags.insert(composerText, skill)
        screen = Screen.Chat
        focusComposer = true
    }

    // Existing chats save their text on switch. New drafts and picked files only live in this composer.
    internal fun wouldLoseDraft(): Boolean =
        secretDraft != null || pendingPickerCount > 0 || attachments.isNotEmpty() ||
            (composerText.isNotBlank() && engine.conversation(_currentId.value).value.isNew)

    internal fun startTaskEdit(draft: String): Boolean {
        if (preparingSend) {
            _notices.trySend(Notice(R.string.task_edit_wait))
            return false
        }
        // A reused empty chat can restore its saved cursor ahead of the new prompt.
        openSession(engine.startNew())
        composerText = draft
        focusComposer = true
        return true
    }

    fun acceptSharedText(text: String) {
        newChat()
        composerText = text
    }

    /** Something shared to dudan from another app: files, and the text that came with them. */
    fun acceptShared(uris: List<Uri>, text: String?, mimeHint: String? = null) {
        newChat()
        if (!text.isNullOrBlank()) composerText = text
        addPicked(uris, mimeHint)
    }

    /** Start dictation, or Live mode when [live] is true. */
    fun requestVoice(live: Boolean = false, external: Boolean = true, account: String? = null, assistant: Boolean = false) {
        _voiceRequests.trySend(VoiceRequest(live, external, account, assistant))
    }

    fun toggleSpeak(messageId: String, text: String) {
        if (speaker.speakingId.value == messageId) speaker.stop()
        else speaker.speak(messageId, text, settings.value?.speechLanguage)
    }

    fun loadModels() {
        viewModelScope.launch {
            modelCatalogError.value = null
            try {
                val catalog = api.modelOptions()
                modelCatalog.value = catalog
                // Drop a thinking level or fast mode the model doesn't take, for instance after Hermes'
                // default model changed, so what the app shows is what it sends.
                val current = settings.value ?: return@launch
                ModelProfile.entries.forEach { profile ->
                    val choice = current.modelFor(profile)
                    val supported = catalog.supported(choice)
                    if (supported != choice) container.settings.setModel(profile, supported)
                }
            } catch (e: Exception) {
                modelCatalogError.value = e.userMessage(container.settingsSnapshot.value.harness)
            }
        }
    }

    fun setModel(profile: ModelProfile, choice: ModelChoice) {
        viewModelScope.launch { container.settings.setModel(profile, choice) }
    }

    val kokoroModel get() = container.kokoroModel
    val orukeetModel get() = container.orukeetModel
    val supertonicModel get() = container.supertonicModel

    fun deleteSession(id: String) {
        val key = container.followUps.draftKey(id)
        val server = settings.value?.server
        val waiting = engine.conversation(id).value.followUps.items
        engine.deleteSession(id) {
            takeBack(waiting)
            if (server != null) container.appScope.launch(Dispatchers.IO) { videos.forget(PushWakes.accountOf(server), id) }
            threadTrail.removeAll { it.sessionId == id }
            parked.remove(id)?.attachments?.forEach { forgetUpload(it.id) }
            quotes.keys.filter { it == id || quotes[it]?.reference?.sessionId == id }.forEach { quotes.remove(it) }
            if (_currentId.value == id) newChat()
            if (key != null) {
                container.followUps.writeDraft(key, "")
                container.followUps.writeDraft("$key:reply", "")
            }
            changeMark(id, "") { ChatMark() }
        }
    }

    fun renameSession(id: String, title: String) = engine.renameSession(id, title) { _notices.trySend(Notice(R.string.rename_failed)) }
    fun setPinned(id: String, pinned: Boolean) = engine.setPinned(id, pinned)
    fun refreshSessions() {
        engine.discoverFeatures()
        ChatInbox.sync.refresh()
        engine.refreshSessions()
    }

    val settingsRepository get() = container.settings
    internal val clarkAvatar = container.settings.clarkAvatar
        .stateIn(viewModelScope, SharingStarted.Eagerly, ClarkAvatar.Classic)

    internal fun selectClarkAvatar(avatar: ClarkAvatar) {
        viewModelScope.launch { settingsRepository.setClarkAvatar(avatar) }
    }


    /** Checks that the upload service answers with this API key; null when it does, else what went wrong. */
    suspend fun checkUploads(): String? = try {
        container.uploads.health()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        uploadFailure(e)
    }
}

/** Photo formats Android decodes; these go to the model as pictures instead of being uploaded as files. */
private val PHOTO_TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif", "image/gif", "image/bmp", "image/avif")
private const val MAX_DRAFT_ATTACHMENTS = 8
private const val MAX_IMAGE_BYTES_PER_TURN = 5L * 1024 * 1024

internal fun isModelPhoto(mime: String, shareMimeHint: String?): Boolean =
    mime in PHOTO_TYPES || (mime == "application/octet-stream" && shareMimeHint?.startsWith("image/") == true)

/** What a content URI says about itself. [size] is -1 when the provider doesn't know. */
private class FileInfo(val name: String, val mime: String, val size: Long) {
    companion object {
        fun of(context: Context, uri: Uri): FileInfo {
            var name: String? = null
            var size = -1L
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameColumn >= 0) name = cursor.getString(nameColumn)
                        if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                    }
                }
            }
            val fileName = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
            val extension = fileName.substringAfterLast('.', "").lowercase()
            val mime = context.contentResolver.getType(uri)?.takeIf { it != "application/octet-stream" }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: "application/octet-stream"
            return FileInfo(fileName, mime, size)
        }

        fun countBytes(context: Context, uri: Uri): Long {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open the file.")
            return input.use { stream ->
                val buffer = ByteArray(256 * 1024)
                var total = 0L
                while (total <= MAX_ATTACHMENT_BYTES) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                }
                total
            }
        }
    }
}

/** Reads a picked file for the upload client, from any offset so an upload can resume. */
private class UriSource(
    private val context: Context,
    private val uri: Uri,
    override val name: String,
    override val mime: String,
    override val size: Long,
) : UploadClient.Source {
    override fun open(offset: Long): InputStream {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $name.")
        var skipped = 0L
        while (skipped < offset) {
            val n = input.skip(offset - skipped)
            if (n > 0) {
                skipped += n
            } else if (input.read() >= 0) {
                skipped++
            } else {
                input.close()
                throw IOException("$name got shorter while it was uploading.")
            }
        }
        return input
    }
}
