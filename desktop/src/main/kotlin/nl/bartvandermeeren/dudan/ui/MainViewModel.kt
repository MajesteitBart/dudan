package nl.bartvandermeeren.dudan.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.chat.BusySendMode
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.ChatFiling
import nl.bartvandermeeren.dudan.chat.canFile
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.LibraryFile
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.chat.QueuedFile
import nl.bartvandermeeren.dudan.chat.QueuedFollowUp
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.SessionsState
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.chat.libraryChats
import nl.bartvandermeeren.dudan.chat.userMessage
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.ChatSecret
import nl.bartvandermeeren.dudan.data.FileRef
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.MAX_ATTACHMENT_BYTES
import nl.bartvandermeeren.dudan.data.ModelCatalog
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.SkillCatalog
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.data.UploadClient
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.ChatGroup
import nl.bartvandermeeren.dudan.desktop.ChatGroups
import nl.bartvandermeeren.dudan.desktop.ChatMarks
import nl.bartvandermeeren.dudan.desktop.ChatWork
import nl.bartvandermeeren.dudan.desktop.DesktopFiles
import nl.bartvandermeeren.dudan.desktop.DesktopFollowUpStore
import nl.bartvandermeeren.dudan.desktop.DesktopPrefs
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.desktop.KeyCombo
import nl.bartvandermeeren.dudan.desktop.ReplayPin
import nl.bartvandermeeren.dudan.desktop.ReplayService
import nl.bartvandermeeren.dudan.desktop.ScreenReplay
import nl.bartvandermeeren.dudan.desktop.ShortcutAction
import nl.bartvandermeeren.dudan.desktop.ShortcutKey
import nl.bartvandermeeren.dudan.desktop.ShortcutProblem
import nl.bartvandermeeren.dudan.desktop.Shortcuts
import nl.bartvandermeeren.dudan.desktop.SnoozeOption
import nl.bartvandermeeren.dudan.desktop.live.ChatGptAuth
import nl.bartvandermeeren.dudan.desktop.live.ChatGptOAuth
import nl.bartvandermeeren.dudan.desktop.live.DecisionGate
import nl.bartvandermeeren.dudan.desktop.live.JevTargetSelector
import nl.bartvandermeeren.dudan.desktop.live.LiveHandoffBinding
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.live.LiveSessionController
import nl.bartvandermeeren.dudan.desktop.live.LunaTargetSelector
import nl.bartvandermeeren.dudan.desktop.live.NativeHelperClient
import nl.bartvandermeeren.dudan.desktop.live.SpeechTranscriber
import nl.bartvandermeeren.dudan.desktop.live.StreamingPlanner
import nl.bartvandermeeren.dudan.desktop.liveWork
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.extras.PreferencePage
import nl.bartvandermeeren.dudan.ui.chat.DraftQuote
import nl.bartvandermeeren.dudan.ui.chat.MessagePosition
import nl.bartvandermeeren.dudan.ui.chat.SavedReply
import nl.bartvandermeeren.dudan.ui.chat.SecretDraft
import nl.bartvandermeeren.dudan.ui.components.Attachment
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.PickedFile
import nl.bartvandermeeren.dudan.ui.components.UploadState
import nl.bartvandermeeren.dudan.ui.extras.BrowseTargets
import nl.bartvandermeeren.dudan.ui.extras.LibraryCache
import nl.bartvandermeeren.dudan.voice.DesktopSpeaker
import nl.bartvandermeeren.dudan.voice.Kokoro
import nl.bartvandermeeren.dudan.voice.ModelStore
import nl.bartvandermeeren.dudan.voice.Supertonic
import okhttp3.OkHttpClient
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.skia.Image as SkiaImage

/** A short message for the window's snackbar: a string resource, its format arguments and an optional button. */
data class Notice(val text: StringResource, val args: List<Any> = emptyList(), val action: NoticeAction? = null)

class NoticeAction(val label: StringResource, val run: () -> Unit)

/**
 * The Windows app's counterpart of the phone's MainViewModel. It lives as long as the app,
 * in the tray too, and owns the one chat engine the main window and Quick Ask share.
 */
/** The group [name] while the user changes it. Without a name it's a new one, that [chat] goes into. */
data class GroupEdit(val name: String?, val chat: String? = null)

class MainViewModel internal constructor(
    val store: DesktopSettings,
    private val scope: CoroutineScope,
    private val replays: ReplayService,
) {
    constructor(store: DesktopSettings, scope: CoroutineScope) : this(store, scope, ScreenReplay)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // Hermes sends an SSE keepalive every 10 s, so a long read timeout only trips on a dead link.
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val api = HermesApi(http) { store.current().server }

    val uploads = UploadClient(http) { store.current().uploads }

    /** A client bound to unsaved credentials, for the connection test in setup. */
    fun apiFor(config: HermesApi.ServerConfig) = HermesApi(http) { config }

    val skillCatalog = SkillCatalog(api, scope) { store.current().harness }

    private val followUps = DesktopFollowUpStore(store.dir)

    val engine = ChatEngine(
        api = api,
        scope = scope,
        skills = skillCatalog::skills,
        device = TurnOrigin.Device.Desktop,
        store = followUps,
        kept = { marks.current.value.grouped() },
    ) { store.current() }

    val settings: StateFlow<AppSettings> = store.flow
    internal val calls = nl.bartvandermeeren.dudan.live.DesktopCalls(this, scope, http)

    val work: StateFlow<Map<String, ChatWork>> = engine.liveWork()
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    internal val browseTargets = BrowseTargets()
    internal var library: LibraryCache? = null
    internal var fileTarget by mutableStateOf<LibraryFile?>(null)
    internal var taskResultTarget by mutableStateOf<Pair<String, String>?>(null)

    private val older = MutableStateFlow(SessionsState())
    private var libraryLoad: Job? = null
    val history = older.asStateFlow()
    val sessions = combine(engine.sessions, older, engine.subjects) { recent, history, subjects ->
        recent.copy(
            items = (recent.items + history.items.map { it.copy(subject = subjects[it.id]) }).distinctBy { it.id },
            loading = recent.loading || history.loading,
            error = recent.error ?: history.error,
        )
    }.stateIn(scope, SharingStarted.Eagerly, SessionsState())

    fun browseHistory() {
        if (older.value.loading) return
        val config = settings.value
        val client = api.forServer(config.server)
        older.value = older.value.copy(loading = true, error = null)
        libraryLoad = scope.launch {
            try {
                val rows = client.libraryChats(if (config.showAllChannels) null else "api_server")
                val recent = engine.sessions.value.items.mapTo(hashSetOf()) { it.id }
                older.value = SessionsState(items = rows.filterNot { it.id in recent }, loadedOnce = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                older.value = older.value.copy(loading = false, error = e.userMessage(config.harness))
            }
        }
    }

    private fun clearHistory() {
        libraryLoad?.cancel()
        older.value = SessionsState()
    }

    private val _currentId = MutableStateFlow(engine.startNew())
    val currentId: StateFlow<String> = _currentId

    @OptIn(ExperimentalCoroutinesApi::class)
    val conversation: StateFlow<Conversation> = _currentId
        .flatMapLatest { engine.conversation(it) }
        .stateIn(scope, SharingStarted.Eagerly, Conversation(_currentId.value, isNew = true))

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
    internal fun quoteFor(sessionId: String): DraftQuote? = quotes[sessionId]

    internal fun updateQuote(sessionId: String, quote: DraftQuote?) {
        if (sessionId != _currentId.value) return
        if (quote != null && (secretDraft?.containsValue(quote.comment) == true ||
                secretDraft?.containsValue(quote.excerpt) == true)) {
            _notices.trySend(Notice(Res.string.secret_public_error))
            return
        }
        val previous = quotes[sessionId]
        if (quote == null) quotes.remove(sessionId) else quotes[sessionId] = quote
        if (previous?.reference == null && previous?.unavailable != true && quote?.reference == null) return
        if (engine.conversation(sessionId).value.isNew) return
        val key = followUps.draftKey(sessionId) ?: return
        val encoded = SavedReply.encode(sessionId, quote)
        followUps.stageDraft("$key:reply", encoded)
        scope.launch(Dispatchers.IO) { followUps.flush() }
    }

    private fun restoreReply(sessionId: String) {
        val saved = if (engine.conversation(sessionId).value.isNew) {
            val draft = quotes[sessionId] ?: return
            SavedReply(draft.reference ?: return, draft.sourceDigest ?: return, draft.comment)
        } else {
            val key = followUps.draftKey(sessionId) ?: return
            SavedReply.decode(followUps.readDraft("$key:reply"))?.takeIf { it.quote.sessionId == sessionId } ?: return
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
                _notices.trySend(Notice(Res.string.secret_public_error))
                return
            }
            draftText = value
            draftSave?.cancel()
            val id = _currentId.value
            if (engine.conversation(id).value.isNew) return
            val key = followUps.draftKey(id) ?: return
            draftSaveKey = key
            // Stage in memory immediately so fast A->B->A switching never reads a stale draft.
            followUps.stageDraft(key, value)
            draftSave = scope.launch {
                if (value.isNotBlank()) delay(250)
                withContext(Dispatchers.IO) { followUps.flush() }
            }
        }

    fun flushDrafts() {
        draftSave?.cancel()
        followUps.flush()
    }

    // A Voice turn can arrive in the middle of an unsent draft, including a
    // brand new chat without a server ID. Back returns to that exact composer.
    private data class ParkedDraft(val text: String, val attachments: List<Attachment>)
    private val parked = mutableMapOf<String, ParkedDraft>()
    private var voicePanel by mutableStateOf<Boolean?>(null)

    internal fun askFromVoice(prompt: String, image: PreparedImage): Boolean {
        if (!settings.value.isConfigured || prompt.isBlank() || preparingSend || uploadJobs.isNotEmpty()) return false
        val id = engine.startNew(ModelProfile.Assistant)
        val origin = TurnOrigin(TurnOrigin.Surface.Assistant, screenshot = true, device = TurnOrigin.Device.Desktop)
        if (!engine.send(id, prompt, listOf(image), origin = origin)) return false
        parkDraft()
        closeSearch()
        chatFilter = null
        followThreadLink(id)
        voicePanel = false
        focusComposer = true
        return true
    }

    private fun parkDraft() {
        val previous = _currentId.value
        if (composerText.isNotEmpty() || attachments.isNotEmpty() || quotes.containsKey(previous)) {
            parked[previous] = ParkedDraft(composerText, attachments.toList())
            attachments.clear() // Keep uploaded files owned by the parked draft.
        }
    }

    /**
     * Opens the chat of a call, or a new one, and keeps what the user was still writing elsewhere. Leaving would
     * cancel an upload or a message on its way out, or release a screen replay, so then the current chat stays. Returns the open chat.
     */
    internal fun openForCall(id: String? = null): String {
        if (id != _currentId.value) {
            if (preparingSend || uploadJobs.isNotEmpty() || replay != null) return _currentId.value
            parkDraft()
        }
        if (id == null) newChat() else openSession(id)
        return _currentId.value
    }

    internal var onLiveBringToFront: (() -> Unit)? = null

    internal val liveHandoff = LiveHandoffBinding(engine, scope) {
        val config = settings.value
        if (config.isConfigured && config.harness == Harness.Booper)
            followUps.account?.takeIf { it == config.server.placementAccount() }
        else null
    }

    internal fun openLiveSettings() {
        browseTargets.preference = PreferencePage.Live
        screen = Screen.Settings
        onLiveBringToFront?.invoke()
    }

    fun openLiveClarkThread(sessionId: String) {
        if (sessionId.isBlank()) return
        closeSearch()
        chatFilter = null
        openSession(sessionId)
        onLiveBringToFront?.invoke()
    }

    val chatGptOAuth = ChatGptOAuth(http)
    var chatGptSigningIn by mutableStateOf(false)
        private set
    var chatGptError by mutableStateOf<String?>(null)
        private set
    private var chatGptSignInJob: Job? = null

    fun signInWithChatGpt() {
        if (chatGptSigningIn) return
        chatGptError = null
        chatGptSigningIn = true
        val previous = prefs.value.live.chatGpt
        chatGptSignInJob = scope.launch {
            try {
                val connected = chatGptOAuth.signIn(
                    previous = previous,
                    onRegistration = { issuedClientId ->
                        store.setLivePrefs { it.copy(chatGpt = it.chatGpt.copy(clientId = issuedClientId)) }
                    },
                )
                store.setLivePrefs { it.copy(chatGpt = connected) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                chatGptError = e.message ?: "ChatGPT sign-in failed. Try again."
            } finally {
                chatGptSigningIn = false
                chatGptSignInJob = null
            }
        }
    }

    fun cancelChatGptSignIn() {
        chatGptSignInJob?.cancel()
        chatGptSignInJob = null
        chatGptSigningIn = false
    }

    fun signOutChatGpt() {
        cancelChatGptSignIn()
        chatGptError = null
        scope.launch {
            var cleared = ChatGptAuth()
            store.setLivePrefs { live ->
                cleared = live.chatGpt
                // Keep only the registered clientId so the user can sign in with the same or a different ChatGPT account.
                live.copy(chatGpt = ChatGptAuth(clientId = live.chatGpt.clientId))
            }
            if (cleared.isConnected || cleared.refreshToken.isNotBlank()) {
                runCatching { chatGptOAuth.revoke(cleared) }
            }
        }
    }

    val live: LiveSessionController = LiveSessionController(
        scope = scope,
        helper = NativeHelperClient(),
        diagnosticsDir = store.dir,
        decisionGate = DecisionGate(http),
        targetSelector = LunaTargetSelector(http),
        jevSelector = JevTargetSelector(http),
        planner = StreamingPlanner(
            http = http,
            tokenResolver = { livePrefs ->
                val latest = prefs.value.live
                val base = livePrefs.plannerBaseUrl.ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL }
                if (StreamingPlanner.shouldPreferApiKeyForPriority(livePrefs)) {
                    check(latest.openAiApiKey == livePrefs.openAiApiKey) { "API key changed" }
                    livePrefs.openAiApiKey.trim()
                } else if (livePrefs.chatGpt.hasDirectTokenSharing && StreamingPlanner.isOfficialOpenAiOrigin(base)) {
                    check(latest.chatGpt.hasDirectTokenSharing && latest.chatGpt.subject == livePrefs.chatGpt.subject) {
                        "ChatGPT session changed"
                    }
                    val fresh = chatGptOAuth.ensureFreshToken(currentProvider = { prefs.value.live.chatGpt }) { previous, updated ->
                        var persisted = false
                        store.setLivePrefs { live ->
                            if (ChatGptOAuth.matchesSessionForRefresh(stored = live.chatGpt, expected = previous)) {
                                persisted = true
                                live.copy(chatGpt = updated)
                            } else {
                                persisted = false
                                live
                            }
                        }
                        persisted
                    }
                    fresh.accessToken
                } else {
                    check(latest.openAiApiKey == livePrefs.openAiApiKey) { "API key changed" }
                    livePrefs.openAiApiKey.trim()
                }
            },
        ),
        transcriber = SpeechTranscriber(http),
        prefsProvider = { calls.controlPrefs(prefs.value.live) },
        assistantNameProvider = { store.current().assistantName },
        onUpdateSpeed = { speed -> update { setLivePrefs { it.copy(cursorSpeed = speed) } } },
        handoff = liveHandoff,
    )

    suspend fun verifyOpenAiKey(apiKey: String, baseUrl: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            require(cleanKey.isNotBlank()) { "API key is empty" }
            val base = baseUrl.trim().trimEnd('/').ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL }
            val req = okhttp3.Request.Builder()
                .url("$base/models")
                .header("Authorization", "Bearer $cleanKey")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                "Connected"
            }
        }
    }

    private fun switchDraft(id: String) {
        if (_currentId.value == id) return
        if (draftSave?.isActive == true) {
            draftSave?.cancel()
            scope.launch(Dispatchers.IO) { followUps.flush() }
        }
        voicePanel = null
        _currentId.value = id
        val previous = parked.remove(id)
        draftText = previous?.text ?: followUps.draftKey(id)?.let(followUps::readDraft).orEmpty()
        clearAttachments()
        if (previous != null) attachments.addAll(previous.attachments)
        restoreReply(id)
    }

    val attachments = mutableStateListOf<Attachment>()
    internal var replay by mutableStateOf<ReplayPin?>(null)
        private set
    internal var freezingReplay by mutableStateOf(false)
        private set
    private var replayServer: HermesApi.ServerConfig? = null
    internal fun canAttachReplay(config: AppSettings) =
        config.isConfigured && config.harness == Harness.Booper && replays.enabled

    private var replayGeneration = 0L

    private fun invalidateFreeze() {
        replayGeneration++
        freezingReplay = false
    }

    internal fun attachReplay(seconds: Int) {
        if (rejectMixedDraft()) return
        val config = store.current()
        if (!canAttachReplay(config) || replay != null || preparingSend) return
        val generation = replayGeneration
        freezingReplay = true
        scope.launch {
            try {
                val pin = replays.freeze(seconds)
                val current = store.current()
                if (generation != replayGeneration || !canAttachReplay(current) || current.server != config.server) {
                    replays.release(pin.id)
                    return@launch
                }
                replayServer = config.server
                replay = pin
                focusComposer = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == replayGeneration) _notices.trySend(Notice(Res.string.replay_unavailable))
            } finally {
                if (generation == replayGeneration) freezingReplay = false
            }
        }
    }

    internal fun removeReplay() {
        val pin = replay ?: return
        replay = null
        replayServer = null
        scope.launch { replays.release(pin.id) }
    }

    internal fun hasSharedReplays() = replays.hasSharedPins()

    internal fun releaseReplays() {
        invalidateFreeze()
        replay = null
        replayServer = null
        scope.launch {
            replays.releaseAll()
            _notices.trySend(Notice(Res.string.replay_released))
        }
    }

    private var attachmentIds = 0L
    private var draftGeneration = 0L
    private var encoding by mutableIntStateOf(0)
    private var sendingPending by mutableStateOf(false)
    private var pendingSend: Job? = null
    private val uploadSlots = Semaphore(2)
    private val uploadJobs = mutableMapOf<Long, Job>()
    private val uploadIds = ConcurrentHashMap<Long, UploadClient.UploadHandle>()

    /** Set to move the keyboard focus to the prompt bar, for instance after New chat or Cite. */
    var focusComposer by mutableStateOf(false)
    internal var composerSelection = false

    /** True while pictures are being encoded or uploads are being finalized for send. */
    val preparingSend: Boolean get() = encoding > 0 || sendingPending || freezingReplay

    val prefs: StateFlow<DesktopPrefs> = store.prefs

    /** The chat list stays open beside the chat unless the user closes it. */
    private var normalSidebar by mutableStateOf(true)
    var sidebarOpen: Boolean
        get() = voicePanel ?: normalSidebar
        set(value) {
            if (voicePanel == null) normalSidebar = value else voicePanel = value
        }
    var focusSearch by mutableStateOf(false)
    val searchQuery = MutableStateFlow("")
    var searchOpen by mutableStateOf(false)
    /** The expanded folder at the foot of the inbox. */
    var chatFilter by mutableStateOf<ChatGroup?>(null)
    var toggledSections by mutableStateOf(emptySet<String>())

    /** The group being made or changed. */
    var groupEdit by mutableStateOf<GroupEdit?>(null)

    fun closeSearch(): Boolean {
        if (!searchOpen) return false
        searchOpen = false
        focusSearch = false
        searchQuery.value = ""
        focusComposer = true
        return true
    }

    val marks = ChatMarks(store.dir, scope)

    private val _now = MutableStateFlow(System.currentTimeMillis())
    val now: StateFlow<Long> = _now.asStateFlow()

    val allChats: StateFlow<ChatGroups> = combine(sessions, marks.current, engine.activity, prefs.map { it.threadSort }, _now) { sessions, marks, activity, sort, now ->
        ChatGroups.arrange(sessions.items, marks, activity, now, sort)
    }.stateIn(scope, SharingStarted.Eagerly, ChatGroups())

    val chatGroups: StateFlow<ChatGroups> = combine(allChats, searchQuery) { groups, query -> groups.matching(query) }
        .stateIn(scope, SharingStarted.Eagerly, ChatGroups())

    private val windowFocused = MutableStateFlow(false)
    val quickOnScreen = MutableStateFlow<String?>(null)

    val speaker = DesktopSpeaker(
        kokoro = ModelStore(DesktopSettings.voicesDir(), http, scope, Kokoro.MODEL),
        supertonic = ModelStore(DesktopSettings.voicesDir(), http, scope, Supertonic.MODEL),
        englishVoice = { prefs.value.englishVoice },
        otherVoice = { prefs.value.otherVoice },
    )

    private data class PendingSpeech(val id: String, val text: String, val engine: DesktopSpeaker.Engine, val quick: Boolean)

    private var pendingSpeech: PendingSpeech? = null
    private var speakingQuick = false
    private var toldMissingVoice = false

    val quickNotice = MutableStateFlow<Notice?>(null)

    var recording by mutableStateOf<ShortcutAction?>(null)
        private set
    var recordingProblem by mutableStateOf<Pair<ShortcutProblem, KeyCombo>?>(null)
        private set

    val modelCatalog = MutableStateFlow<ModelCatalog?>(null)
    val modelCatalogError = MutableStateFlow<String?>(null)

    private val _notices = Channel<Notice>(Channel.BUFFERED)
    val notices = _notices.receiveAsFlow()

    fun notify(text: StringResource, vararg args: Any) {
        _notices.trySend(Notice(text, args.toList()))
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
        if (screen != Screen.Chat || currentId.value != chat) openSession(chat)
        if (!card.opens) messageTarget = MessagePosition(chat, card.messageId) else if (beside) openDocument = chat to card.id
    }

    /** Puts a passage in the message box of its chat. The user finishes the question and sends it. */
    internal fun askAbout(chat: String, card: nl.bartvandermeeren.dudan.openui.SavedCard, passage: String, beside: Boolean) {
        openArtifact(chat, card, beside)
        scope.launch {
            val line = getString(Res.string.ask_draft, card.title, passage.take(1_000))
            if (currentId.value != chat) return@launch
            composerText = listOf(composerText.trimEnd(), line).filter { it.isNotEmpty() }.joinToString("\n\n") + " "
            focusComposer = true
        }
    }

    /** The list, chat and document beside each other. Widths the user dragged stay for the next launch. */
    internal val panes = PaneState(store.prefs.value.listWidth, store.prefs.value.chatShare) { list, chat ->
        scope.launch { store.setPanes(list, chat) }
    }
    private var navigation = 0L
    internal val canReturnToThread: Boolean get() = threadTrail.isNotEmpty()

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
        if (preparingSend || uploadJobs.isNotEmpty() || replay != null) {
            _notices.trySend(Notice(Res.string.message_reply_busy))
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
            _notices.trySend(Notice(Res.string.message_reply_long))
            return
        }
        if (quote.ambiguous) {
            _notices.trySend(Notice(Res.string.message_reply_ambiguous))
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
                if (!fromNotification) _notices.trySend(Notice(Res.string.message_reply_missing))
            } else if (fromNotification || visit(sessionId, position)) {
                messageTarget = MessagePosition(sessionId, id)
            }
        }
    }

    init {
        scope.launch {
            var previousServer: HermesApi.ServerConfig? = null
            var allChannels = false
            settings.collect { s ->
                if (s.harness != Harness.Booper || !s.isConfigured) discardSecrets()
                calls.connectionChanged(s.server.takeIf { s.isConfigured && s.harness == Harness.Booper })
                if (previousServer != null && (previousServer != s.server || !canAttachReplay(s)) && replays.hasPins()) {
                    releaseReplays()
                }
                val account = if (s.isConfigured) s.server.placementAccount() else null
                if (followUps.account != account || s.harness != Harness.Booper) liveHandoff.reset()
                followUps.account = account
                if (previousServer != s.server) marks.use(s.server.placementAccount(), s.pairedRelay)
                if (previousServer != null && (!s.isConfigured || previousServer != s.server)) {
                    library = null
                    libraryViews.clear()
                    drafts.clear()
                    openDocument = null
                }
                if (!s.isConfigured) {
                    if (previousServer != null) engine.reset()
                    previousServer = null
                    return@collect
                }
                if (previousServer != s.server || allChannels != s.showAllChannels) clearHistory()
                allChannels = s.showAllChannels
                if (previousServer != null && previousServer != s.server) {
                    engine.reset()
                    closeSearch()
                    toggledSections = emptySet()
                    groupEdit = null
                    chatFilter = null
                    skillCatalog.reset()
                    modelCatalog.value = null
                    threadTrail.clear()
                    navigation++
                    messageTarget = null
                    parked.values.flatMap { it.attachments }.forEach { forgetUpload(it.id) }
                    parked.clear()
                    voicePanel = null
                    quotes.clear()
                    fileTarget = null
                    taskResultTarget = null
                    browseTargets.clear()
                    flushDrafts()
                    _currentId.value = engine.startNew()
                    draftText = ""
                    clearAttachments()
                }
                if (previousServer != s.server || !engine.sessions.value.loadedOnce) {
                    engine.discoverFeatures()
                    engine.refreshSessions()
                    skillCatalog.ensureLoaded()
                    loadModels()
                }
                previousServer = s.server
            }
        }
        scope.launch {
            settings.map { it.takeIf { config -> config.pairedRelay }?.server }
                .distinctUntilChanged().collectLatest { server ->
                    if (server == null) return@collectLatest
                    val account = server.placementAccount()
                    val api = apiFor(server)
                    marks.sync.run({ windowFocused.value || quickOnScreen.value != null }) {
                        marks.exchange(account, api::placements)
                        if (settings.value.server == server) marks.newActivity(engine.sessions.value.items)
                    }
                }
        }
        scope.launch {
            while (true) {
                _now.value = System.currentTimeMillis()
                marks.wake(_now.value)
                delay(60_000 - _now.value % 60_000)
            }
        }
        scope.launch {
            engine.sessions.collect { state ->
                if (state.loadedOnce && state.error == null && !state.loading) {
                    state.items.firstOrNull { it.mainChat }?.id?.let(marks::promote)
                    marks.newActivity(state.items)
                    state.items.filterNot { it.local }.mapNotNull { it.lastActive }.maxOrNull()?.let(marks::startUnreadFrom)
                }
            }
        }
        scope.launch {
            combine(sessions, _currentId, windowFocused, quickOnScreen, snapshotFlow { screen }) { sessions, current, focused, quick, shown ->
                buildList {
                    if (focused && shown == Screen.Chat) add(current)
                    quick?.let(::add)
                }.mapNotNull { id -> sessions.items.firstOrNull { it.id == id } }
            }.collect { shown -> shown.forEach(::markSeen) }
        }
        scope.launch {
            engine.backgroundResults.collect { engine.refreshSessions() }
        }
        scope.launch {
            engine.completedTurns.filterNotNull().collect { turn ->
                if (marks.current.value.of(turn.sessionId).remoteSettled) marks.unsettle(turn.sessionId)
                if (prefs.value.readAloud && !calls.ongoing) speak(turn.messageId, turn.text, quiet = true, quick = quickOnScreen.value == turn.sessionId)
            }
        }
        scope.launch {
            speaker.failed.collect { if (it > 0) tell(Notice(Res.string.desktop_voice_failed), speakingQuick) }
        }
        scope.launch {
            prefs.map { it.live }.distinctUntilChanged().collect { livePrefs ->
                live.applyPrefs(calls.controlPrefs(livePrefs))
            }
        }
        DesktopSpeaker.Engine.entries.forEach { engine ->
            scope.launch {
                speaker.store(engine).state.collect { state ->
                    val pending = pendingSpeech?.takeIf { it.engine == engine } ?: return@collect
                    when (state) {
                        ModelStore.State.Ready -> {
                            pendingSpeech = null
                            speak(pending.id, pending.text, quick = pending.quick)
                        }
                        is ModelStore.State.Downloading -> Unit
                        else -> pendingSpeech = null
                    }
                }
            }
        }
    }

    fun newChat(profile: ModelProfile = ModelProfile.Chats) {
        navigation++
        messageTarget = null
        threadTrail.clear()
        fileTarget = null
        taskResultTarget = null
        val current = conversation.value
        val reusable = current.isNew && current.messages.isEmpty() && ChatEngine.profileOf(current.sessionId) == profile
        closeSearch()
        chatFilter = null
        // A new, unsent chat has no sidebar entry. Keep it reachable even if the
        // user navigated away from the voice thread instead of pressing Back.
        val interrupted = parked.keys.lastOrNull { ChatEngine.profileOf(it) == profile && engine.conversation(it).value.isNew }
        if (interrupted != null) switchDraft(interrupted)
        else if (!reusable) switchDraft(engine.startNew(profile))
        else {
            quotes.remove(_currentId.value)
            composerText = ""
            clearAttachments()
        }
        screen = Screen.Chat
        focusComposer = true
    }

    internal fun openTaskResult(sessionId: String, messageId: String) {
        if (screen != Screen.Chat || currentId.value != sessionId) openSession(sessionId)
        fileTarget = null
        taskResultTarget = sessionId to messageId
    }

    internal fun openFileChat(file: LibraryFile) {
        openSession(file.chat)
        fileTarget = file
    }

    fun openSession(id: String) {
        threadTrail.clear()
        showThread(id)
    }

    private fun showThread(id: String) {
        navigation++
        messageTarget = null
        fileTarget = null
        taskResultTarget = null
        switchDraft(id)
        engine.load(id)
        screen = Screen.Chat
        sessions.value.items.firstOrNull { it.id == id }?.let(::markSeen)
    }

    private fun markSeen(session: SessionSummary) = marks.seen(session.id, session.lastActive.takeUnless { session.local })

    private fun clearAttachments() {
        discardSecrets()
        draftGeneration++
        invalidateFreeze()
        removeReplay()
        pendingSend?.cancel()
        attachments.forEach { forgetUpload(it.id) }
        attachments.clear()
    }

    fun reloadCurrent() = engine.load(_currentId.value, force = true)

    fun onWindowFocused() {
        engine.discoverFeatures()
        if (quotes[_currentId.value]?.reference != null) restoreReply(_currentId.value)
        windowFocused.value = true
        marks.sync.refresh()
        engine.load(_currentId.value)
        if (engine.sessions.value.loadedOnce) engine.refreshSessions()
    }

    fun onWindowBlurred() {
        windowFocused.value = false
    }

    fun reviewBackground() {
        stopReading()
        val sessionId = _currentId.value
        scope.launch { engine.reviewBackground(sessionId, getString(Res.string.background_review_prompt)) }
    }

    internal fun removeSecret(name: String) {
        secretDraft = secretDraft?.remove(name)
    }

    private fun rejectMixedDraft(): Boolean {
        if (secretDraft == null) return false
        _notices.trySend(Notice(Res.string.secret_wait))
        return true
    }

    private fun readyForSecret(id: String, config: AppSettings): Boolean =
        id == _currentId.value && config.server == store.current().server && screen == Screen.Chat &&
            engine.sessions.value.secretAttachments && !preparingSend && attachments.isEmpty() &&
            replay == null && !calls.ongoing && store.current().harness == Harness.Booper &&
            SecretDraft.canAttach(engine.conversation(id).value)

    internal fun attachSecret(id: String, config: AppSettings, secret: ChatSecret) {
        if (!readyForSecret(id, config)) {
            _notices.trySend(Notice(Res.string.secret_wait))
            return
        }
        val next = SecretDraft.attach(secretDraft, id, config.server, secret)
        val quote = quotes[id]
        if (next == null || next.containsValue(composerText) || next.containsValue(quote?.comment.orEmpty()) ||
            next.containsValue(quote?.excerpt.orEmpty())) {
            _notices.trySend(Notice(Res.string.secret_public_error))
            return
        }
        secretDraft = next
        focusComposer = true
    }

    /** Only an explicit composer send can consume the chips visible when Send was pressed. */
    internal fun sendWithSecrets(id: String, config: AppSettings, draft: SecretDraft, noteLabel: String, replyLabel: String) {
        if (draft !== secretDraft || !readyForSecret(id, config)) {
            _notices.trySend(Notice(Res.string.secret_wait))
            return
        }
        val quote = quotes[id]
        if (quote?.unavailable == true || (quote?.reference != null && !engine.sessions.value.messageReferences)) {
            _notices.trySend(Notice(Res.string.message_reply_missing))
            return
        }
        val reply = composerText.trim()
        if (reply.isEmpty() && quote?.comment.isNullOrBlank()) {
            _notices.trySend(Notice(Res.string.secret_instruction))
            return
        }
        val text = quote?.withReply(reply, noteLabel, replyLabel) ?: reply
        stopReading()
        val accepted = draft.submit(engine.conversation(id).value, config.server, text) { instruction, secrets ->
            engine.send(id, instruction, quote = quote?.reference, secrets = secrets)
        }
        if (accepted) {
            secretDraft = null
            updateQuote(id, null)
            composerText = ""
        } else {
            _notices.trySend(Notice(Res.string.secret_not_sent))
        }
    }

    fun send(textOverride: String? = null, mode: BusySendMode = BusySendMode.Steer) {
        if (rejectMixedDraft()) return
        val sessionId = _currentId.value
        val quote = quotes[sessionId]
        val reference = quote?.reference
        if (quote?.unavailable == true || (reference != null && !engine.sessions.value.messageReferences)) {
            _notices.trySend(Notice(Res.string.message_reply_missing))
            return
        }
        val draft = composerText
        val reply = (textOverride ?: draft).trim()
        if (reference != null && reply.isEmpty() && quote.comment.isBlank() && attachments.isEmpty()) {
            _notices.trySend(Notice(Res.string.message_reply_empty))
            return
        }
        val picked = attachments.toList()
        val pin = replay
        if (reply.isEmpty() && quote == null && picked.isEmpty() && pin == null) return
        if (preparingSend) return
        if (calls.ongoing && calls.current?.session == sessionId && engine.conversation(sessionId).value.isNew) {
            calls.showWindow?.invoke()
            return
        }
        val server = replayServer
        val attachment = pin?.let {
            if (server == null || server != store.current().server || !canAttachReplay(store.current()) || !replays.hasPin(it.id)) {
                removeReplay()
                _notices.trySend(Notice(Res.string.replay_expired))
                return
            }
            ChatEngine.ScreenReplay(
                server, it.prompt(), share = { replays.share(it.id) },
                revoke = { scope.launch { replays.release(it.id) } },
            )
        }
        // Capture which run (if any) was eligible when Send was pressed so a slow upload never steers a later turn.
        val steerTarget = if (reference != null || mode == BusySendMode.Queue || pin != null || picked.any { it.file == null }) null else engine.steerableRunId(sessionId)

        scope.launch {
            val text = if (quote != null) {
                quote.withReply(reply, getString(Res.string.quote_note), getString(Res.string.quote_reply))
            } else if (reply.isEmpty() && pin != null) {
                getString(Res.string.replay_question)
            } else {
                reply
            }
            if (pin != null && replay != pin) return@launch
            fun accepted() {
                if (pin != null && replay == pin) {
                    replay = null
                    replayServer = null
                }
                if (quotes[sessionId] == quote) updateQuote(sessionId, null)
                if (_currentId.value == sessionId && composerText == draft) composerText = ""
            }
            fun waits() = engine.conversation(sessionId).value.let { it.isBusy || !it.followUps.isEmpty }
            if (waits() && (picked.isEmpty() || pin != null)) {
                if (pin != null) _notices.trySend(Notice(Res.string.replay_wait))
                else if (engine.submitFollowUp(sessionId, text, steer = steerTarget != null, targetRunId = steerTarget, quote = reference)) accepted()
                else _notices.trySend(Notice(Res.string.followup_save_failed))
                return@launch
            }
            // Photos and files get in line below, once they are ready.
            if (!waits()) stopReading()
            if (picked.isEmpty()) {
                if (engine.send(sessionId, text, replay = attachment, quote = reference)) accepted()
                return@launch
            }
            if (picked.any { it.file?.upload is UploadState.Failed }) {
                _notices.trySend(Notice(Res.string.upload_fix_first))
                return@launch
            }
            val fileAttachments = picked.filter { it.file != null }
            val imageAttachments = picked.filter { it.file == null }
            if (!waits() && fileAttachments.isEmpty() && imageAttachments.all { it.image != null }) {
                val images = imageAttachments.mapNotNull { it.image }
                if (engine.send(sessionId, text, images, replay = attachment, quote = reference)) {
                    accepted()
                    attachments.removeAll { it in picked }
                }
                return@launch
            }
            if (sendingPending) return@launch
            sendingPending = true
            pendingSend = scope.launch {
                try {
                    val files = awaitUploads(fileAttachments.map { it.id }) ?: return@launch
                    val images = mutableListOf<PreparedImage>()
                    var imageBytes = 0L
                    for (attachment in imageAttachments) {
                        val prepared = attachment.image ?: attachment.skiaImage?.let { skia ->
                            withContext(Dispatchers.Default) { runCatching { ImageCodec.prepare(skia) }.getOrNull() }
                        } ?: attachment.sourceFile?.let { file -> ImageCodec.prepare(file) }
                        if (prepared == null) {
                            _notices.trySend(Notice(Res.string.image_prepare_failed))
                            return@launch
                        }
                        imageBytes += prepared.bytes.size
                        if (imageBytes > MAX_IMAGE_BYTES_PER_TURN) {
                            _notices.trySend(Notice(Res.string.images_too_large))
                            return@launch
                        }
                        images += prepared
                    }
                    ensureActive()
                    if (pin != null && replay != pin) return@launch
                    // The turn this waited behind can have ended while the files were on their way, or a new one begun.
                    val queue = waits()
                    if (queue && pin != null) {
                        _notices.trySend(Notice(Res.string.replay_wait))
                        return@launch
                    }
                    val taken = if (queue) {
                        val ids = fileAttachments.map { uploadIds[it.id]?.id }
                        engine.submitFollowUp(
                            sessionId,
                            text,
                            images,
                            files.zip(ids) { ref, id -> QueuedFile(ref, id) },
                            steer = steerTarget != null,
                            targetRunId = steerTarget,
                            quote = reference,
                        )
                    } else engine.send(sessionId, text, images, files, replay = attachment, quote = reference)
                    if (!taken && queue) _notices.trySend(Notice(Res.string.followup_save_failed))
                    if (taken) {
                        val sent = picked.map { it.id }.toSet()
                        sent.forEach { uploadIds.remove(it) }
                        if (_currentId.value == sessionId) {
                            accepted()
                            attachments.removeAll { it.id in sent }
                        }
                    }
                } finally {
                    sendingPending = false
                    pendingSend = null
                }
            }
        }
    }

    private suspend fun awaitUploads(ids: List<Long>): List<FileRef>? {
        if (ids.isEmpty()) return emptyList()
        val states = snapshotFlow { ids.map { id -> attachments.firstOrNull { it.id == id }?.file?.upload } }
            .first { list -> list.all { it is UploadState.Done } || list.any { it == null || it is UploadState.Failed } }
        return states.takeIf { list -> list.all { it is UploadState.Done } }?.map { (it as UploadState.Done).ref }
    }

    fun steerFollowUp(id: String) = engine.steerFollowUp(_currentId.value, id)
    fun cancelFollowUp(id: String) {
        engine.cancelFollowUp(_currentId.value, id)?.let { takeBack(listOf(it)) }
    }

    /** Deletes the files of messages that were never sent from the server. */
    private fun takeBack(items: List<QueuedFollowUp>) {
        val server = settings.value.uploads
        items.flatMap { it.files }.mapNotNull { it.uploadId }.forEach { deleteFromHost(UploadClient.UploadHandle(it, server)) }
    }

    fun dismissFailedBatch() = engine.dismissFailedBatch(_currentId.value)
    fun sendFollowUps() = engine.sendFollowUps(_currentId.value)

    fun sendFromReply(text: String): Boolean {
        if (preparingSend) return false
        stopReading()
        return engine.send(_currentId.value, text)
    }

    fun replyBusy() {
        _notices.trySend(Notice(Res.string.openui_busy))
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

    /** Adds any files (picked, dropped, or pasted): images go to the model; other files upload to the server. */
    fun addFiles(files: List<File>) {
        if (rejectMixedDraft()) return
        if (files.isEmpty()) return
        val room = (MAX_DRAFT_ATTACHMENTS - attachments.size).coerceAtLeast(0)
        if (files.size > room) _notices.trySend(Notice(Res.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
        files.take(room).forEach { file ->
            if (DesktopFiles.isImage(file)) {
                attachLater(sourceFile = file) { ImageCodec.prepare(file) }
            } else {
                addUploadedFile(file)
            }
        }
    }

    /** Adds picked or dropped image files; files that aren't images Skia can read are refused with a notice. */
    fun addImageFiles(files: List<File>) {
        val room = MAX_DRAFT_ATTACHMENTS - attachments.size
        if (room <= 0 || files.size > room) _notices.trySend(Notice(Res.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
        files.take(room.coerceAtLeast(0)).forEach { file -> attachLater(sourceFile = file) { ImageCodec.prepare(file) } }
    }

    private fun addUploadedFile(file: File) {
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(Res.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        val size = file.length()
        if (size > MAX_ATTACHMENT_BYTES) {
            _notices.trySend(Notice(Res.string.file_too_large, listOf(file.name, MAX_ATTACHMENT_BYTES / (1024 * 1024))))
            return
        }
        val mime = DesktopFiles.mimeTypeOf(file)
        val attachment = Attachment(++attachmentIds, sourceFile = file, file = PickedFile(file.name, mime, size))
        attachments += attachment
        startUpload(attachment.id)
    }

    private fun updateFile(id: Long, transform: (PickedFile) -> PickedFile) {
        val index = attachments.indexOfFirst { it.id == id }
        if (index < 0) return
        val attachment = attachments[index]
        val file = attachment.file ?: return
        attachments[index] = attachment.copy(file = transform(file))
    }

    private fun startUpload(id: Long) {
        val attachment = attachments.firstOrNull { it.id == id } ?: return
        val file = attachment.sourceFile ?: return
        val picked = attachment.file ?: return
        val uploader = uploads.forServer(settings.value.uploads)
        updateFile(id) { it.copy(upload = UploadState.Uploading(0)) }
        uploadJobs.remove(id)?.cancel()
        uploadIds.remove(id)?.let(::deleteFromHost)
        uploadJobs[id] = scope.launch {
            try {
                val size = file.length()
                if (size != picked.size) updateFile(id) { it.copy(size = size) }
                if (size > MAX_ATTACHMENT_BYTES) {
                    throw UploadClient.UploadException(getString(Res.string.file_too_large, picked.name, MAX_ATTACHMENT_BYTES / (1024 * 1024)))
                }
                val source = object : UploadClient.Source {
                    override val name = picked.name
                    override val mime = picked.mime
                    override val size = size
                    override fun open(offset: Long): InputStream = FileInputStream(file).apply {
                        if (offset > 0) {
                            var skipped = 0L
                            while (skipped < offset) {
                                val n = skip(offset - skipped)
                                if (n <= 0) break
                                skipped += n
                            }
                        }
                    }
                }
                val ref = uploadSlots.withPermit {
                    uploader.upload(
                        source,
                        onCreated = { handle -> uploadIds[id] = handle },
                        onProgress = { sent ->
                            scope.launch {
                                updateFile(id) { f -> if (f.upload is UploadState.Uploading) f.copy(upload = UploadState.Uploading(sent)) else f }
                            }
                        },
                    )
                }
                updateFile(id) { it.copy(upload = UploadState.Done(ref)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = uploadFailure(e)
                updateFile(id) { it.copy(upload = UploadState.Failed(reason)) }
                _notices.trySend(Notice(Res.string.upload_failed, listOf(picked.name, reason)))
            } finally {
                if (uploadJobs[id] == coroutineContext[Job]) uploadJobs.remove(id)
                if (attachments.none { it.id == id }) uploadIds.remove(id)?.let(::deleteFromHost)
            }
        }
    }

    private suspend fun uploadFailure(e: Exception): String {
        val current = settings.value
        return when {
            e is UploadClient.UploadException && e.status in setOf(401, 403) -> getString(Res.string.upload_rejected_key)
            current.pairedRelay && e is UploadClient.UploadException -> when {
                e.status == 404 || e.code == UploadClient.NOT_UPLOAD_SERVICE -> getString(Res.string.upload_relay_disabled)
                e.status == 507 -> getString(Res.string.upload_relay_full)
                e.status == 429 -> getString(Res.string.upload_relay_busy)
                e.status == 413 -> getString(Res.string.upload_relay_large)
                e.code == "checksum_mismatch" -> getString(Res.string.upload_relay_damaged)
                e.code == "changed" -> getString(Res.string.upload_relay_changed)
                e.status == 0 -> e.message ?: getString(Res.string.file_read_failed)
                else -> getString(Res.string.upload_relay_failed)
            }
            current.pairedRelay && e is java.io.IOException -> getString(Res.string.upload_relay_failed)
            e is UploadClient.UploadException && e.code == UploadClient.NOT_UPLOAD_SERVICE -> getString(Res.string.upload_not_service)
            e is java.net.ConnectException || e is java.net.UnknownHostException || e is java.net.SocketTimeoutException ->
                getString(Res.string.upload_unreachable, current.harness.name)
            else -> e.message ?: e.toString()
        }
    }

    fun retryUpload(attachment: Attachment) = startUpload(attachment.id)

    private fun forgetUpload(id: Long) {
        uploadJobs.remove(id)?.cancel()
        uploadIds.remove(id)?.let(::deleteFromHost)
    }

    private fun deleteFromHost(handle: UploadClient.UploadHandle) {
        scope.launch { uploads.deleteEventually(handle) }
    }

    /** Checks that the upload service answers with this API key; null when it does, else what went wrong. */
    suspend fun checkUploads(): String? = try {
        uploads.health()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        uploadFailure(e)
    }

    fun attachLater(sourceFile: File? = null, encode: suspend () -> PreparedImage?) {
        if (rejectMixedDraft()) return
        val draft = draftGeneration
        encoding++
        scope.launch {
            try {
                val image = try {
                    encode()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (draft != draftGeneration) return@launch
                if (image == null) _notices.trySend(Notice(Res.string.image_prepare_failed)) else addPrepared(image, sourceFile)
            } finally {
                encoding--
            }
        }
    }

    private fun addPrepared(image: PreparedImage, sourceFile: File? = null) {
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(Res.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        if (attachments.sumOf { it.image?.bytes?.size?.toLong() ?: 0L } + image.bytes.size > MAX_IMAGE_BYTES_PER_TURN) {
            _notices.trySend(Notice(Res.string.images_too_large))
            return
        }
        attachments += Attachment(++attachmentIds, image = image, sourceFile = sourceFile)
    }

    /** Applies an edited photo from PhotoEditor to a draft thumbnail or adds a new copy from a sent/returned photo. */
    internal fun usePhoto(id: Long?, image: SkiaImage, prompt: String): Boolean {
        if (rejectMixedDraft()) return false
        if (preparingSend) {
            _notices.trySend(Notice(Res.string.openui_busy))
            return false
        }
        if (id == null && attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(Res.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return false
        }
        if (id != null && attachments.none { it.id == id && it.file == null }) return false
        if (prompt.isNotBlank()) {
            composerText = listOf(composerText.trimEnd(), prompt.trim()).filter { it.isNotBlank() }.joinToString("\n")
        }
        val draft = draftGeneration
        val preview = runCatching { image.toComposeImageBitmap() }.getOrNull()
        encoding++
        scope.launch {
            try {
                val prepared = withContext(Dispatchers.Default) {
                    runCatching { ImageCodec.prepare(image) }.getOrNull()
                }
                if (draft != draftGeneration) return@launch
                if (prepared == null) {
                    _notices.trySend(Notice(Res.string.image_prepare_failed))
                    return@launch
                }
                if (id == null) {
                    if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
                        _notices.trySend(Notice(Res.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
                    } else if (attachments.sumOf { it.image?.bytes?.size?.toLong() ?: 0L } + prepared.bytes.size > MAX_IMAGE_BYTES_PER_TURN) {
                        _notices.trySend(Notice(Res.string.images_too_large))
                    } else {
                        attachments += Attachment(++attachmentIds, image = prepared, preview = preview, skiaImage = image)
                    }
                } else {
                    val index = attachments.indexOfFirst { it.id == id && it.file == null }
                    if (index >= 0) {
                        val otherBytes = attachments.filterIndexed { i, _ -> i != index }.sumOf { it.image?.bytes?.size?.toLong() ?: 0L }
                        if (otherBytes + prepared.bytes.size > MAX_IMAGE_BYTES_PER_TURN) {
                            _notices.trySend(Notice(Res.string.images_too_large))
                        } else {
                            attachments[index] = Attachment(id, image = prepared, preview = preview, skiaImage = image)
                        }
                    }
                }
            } finally {
                encoding--
            }
        }
        return true
    }

    fun removeAttachment(attachment: Attachment) {
        pendingSend?.cancel()
        attachments.removeAll { it.id == attachment.id }
        forgetUpload(attachment.id)
    }

    fun useSkill(skill: SkillInfo) {
        composerText = SkillTags.insert(composerText, skill)
        screen = Screen.Chat
        focusComposer = true
    }

    internal fun wouldLoseDraft(): Boolean =
        secretDraft != null || replay != null || freezingReplay || attachments.isNotEmpty() || (composerText.isNotBlank() && engine.conversation(_currentId.value).value.isNew)

    internal fun startTaskEdit(draft: String): Boolean {
        if (preparingSend) {
            _notices.trySend(Notice(Res.string.task_edit_wait))
            return false
        }
        openSession(engine.startNew())
        composerText = draft
        focusComposer = true
        return true
    }

    fun loadModels() {
        scope.launch {
            modelCatalogError.value = null
            try {
                val catalog = api.modelOptions()
                modelCatalog.value = catalog
                val current = settings.value
                ModelProfile.entries.forEach { profile ->
                    val choice = current.modelFor(profile)
                    val supported = catalog.supported(choice)
                    if (supported != choice) store.setModel(profile, supported)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                modelCatalogError.value = e.userMessage(settings.value.harness)
            }
        }
    }

    fun setModel(profile: ModelProfile, choice: ModelChoice) {
        scope.launch { store.setModel(profile, choice) }
    }

    fun deleteSession(id: String) {
        val waiting = engine.conversation(id).value.followUps.items
        engine.deleteSession(id) {
            takeBack(waiting)
            liveHandoff.forget(id)
            older.value = older.value.copy(items = older.value.items.filterNot { it.id == id })
            marks.forget(id)
            threadTrail.removeAll { it.sessionId == id }
            parked.remove(id)?.attachments?.forEach { forgetUpload(it.id) }
            quotes.keys.filter { it == id || quotes[it]?.reference?.sessionId == id }.forEach { quotes.remove(it) }
            scope.launch(Dispatchers.IO) { followUps.forget(id) }
            if (_currentId.value == id) newChat()
        }
    }

    // ---- Chat list ------------------------------------------------------------------------------

    private fun summary(id: String): SessionSummary? = sessions.value.items.firstOrNull { it.id == id }

    fun filing(): ChatFiling = marks.current.value.filing(sessions.value.items)

    /** Stores what a [ChatFiling] wants changed. */
    fun fileChats(groups: Map<String, String?>) {
        val allowed = groups - sessions.value.items.filterNot { it.canFile }.map { it.id }.toSet()
        if (allowed.isNotEmpty()) marks.file(allowed)
    }

    /** Moves a chat to the group [name], or out of every group. [place] is what the list calls that. */
    fun moveToGroup(id: String, name: String?, place: String) {
        val change = filing().move(id, name)
        if (change.isEmpty()) return
        fileChats(change)
        notify(Res.string.group_moved, place)
    }

    fun settle(id: String) {
        val chat = summary(id) ?: return
        if (!chat.mainChat && id !in engine.activity.value) marks.settle(id, chat.lastActive, chat.messageCount.takeUnless { chat.local })
    }

    fun unsettle(id: String) {
        if (summary(id)?.mainChat != true) marks.unsettle(id)
    }

    fun snooze(id: String, option: SnoozeOption) {
        if (summary(id)?.mainChat != true) marks.snooze(id, option.until(System.currentTimeMillis()))
    }

    fun unsnooze(id: String) {
        if (summary(id)?.mainChat != true) marks.unsnooze(id)
    }

    fun markUnread(id: String, title: String = "") = marks.markUnread(id, title)
    fun markRead(id: String) {
        summary(id)?.let(::markSeen)
    }

    fun toggleSaved(id: String, title: String = "") = marks.toggleSaved(id, title)
    fun toggleMuted(id: String, title: String = "") = marks.toggleMuted(id, title)

    fun toggleSettledCurrent() {
        val id = _currentId.value
        when {
            allChats.value.row(id)?.group == ChatGroup.Settled -> unsettle(id)
            sessions.value.items.any { it.id == id } -> settle(id)
        }
    }

    fun openNearby(step: Int) {
        val rows = chatGroups.value.keyboardRows(chatFilter, _currentId.value, settings.value.groupChats, toggledSections)
        if (rows.isEmpty()) return
        val index = rows.indexOfFirst { it.session.id == _currentId.value }
        val next = if (index < 0) (if (step > 0) 0 else rows.lastIndex) else (index + step).coerceIn(0, rows.lastIndex)
        if (next != index) openSession(rows[next].session.id)
    }

    // ---- Reading aloud --------------------------------------------------------------------------

    fun toggleSpeak(messageId: String, text: String, quick: Boolean = false) {
        if (speaker.speakingId.value == messageId) stopReading() else speak(messageId, text, quick = quick)
    }

    fun toggleSpeakLatest(sessionId: String = _currentId.value, quick: Boolean = false) {
        if (speaker.speakingId.value != null || pendingSpeech != null) {
            stopReading()
            return
        }
        val reply = engine.conversation(sessionId).value.messages.lastOrNull { it.role == Role.Assistant && !it.isStreaming && it.text.isNotBlank() } ?: return
        speak(reply.id, reply.text, quick = quick)
    }

    fun stopReading() {
        pendingSpeech = null
        speaker.stop()
    }

    fun stopSpeaking(): Boolean = (speaker.speakingId.value != null || pendingSpeech != null).also { stopReading() }

    fun previewVoice(engine: DesktopSpeaker.Engine, voice: String) {
        pendingSpeech = null
        speaker.preview(engine, voice, settings.value.userName)
    }

    private fun speak(id: String, text: String, quiet: Boolean = false, quick: Boolean = false) {
        when (val result = speaker.speak(id, text)) {
            DesktopSpeaker.Result.Started -> {
                pendingSpeech = null
                speakingQuick = quick
            }
            DesktopSpeaker.Result.Empty -> Unit
            is DesktopSpeaker.Result.Missing -> {
                val model = speaker.store(result.engine)
                speaker.stop()
                val waiting = PendingSpeech(id, text, result.engine, quick)
                if (model.state.value is ModelStore.State.Downloading) {
                    pendingSpeech = waiting
                    return
                }
                pendingSpeech = null
                if (quiet && toldMissingVoice) return
                toldMissingVoice = true
                val message = if (result.engine == DesktopSpeaker.Engine.Kokoro) Res.string.desktop_voice_missing_english else Res.string.desktop_voice_missing_other
                tell(
                    Notice(
                        message,
                        listOf(sizeInMb(model.spec.sizeBytes)),
                        NoticeAction(Res.string.desktop_action_download) {
                            pendingSpeech = waiting
                            model.download()
                        },
                    ),
                    quick,
                )
            }
            is DesktopSpeaker.Result.Unsupported -> if (!quiet) tell(Notice(Res.string.desktop_voice_unsupported), quick)
        }
    }

    private fun tell(notice: Notice, quick: Boolean) {
        if (quick) quickNotice.value = notice else _notices.trySend(notice)
    }

    // ---- Text size and shortcuts ----------------------------------------------------------------

    fun stepTextSize(step: Int) {
        val steps = DesktopSettings.TEXT_SCALES
        val index = steps.indexOfFirst { it >= prefs.value.textScale }.coerceAtLeast(0)
        update { setTextScale(steps[(index + step).coerceIn(0, steps.lastIndex)]) }
    }

    fun resetTextSize() = update { setTextScale(1f) }

    fun perform(action: ShortcutAction) {
        when (action) {
            ShortcutAction.QuickAsk, ShortcutAction.Call -> Unit
            ShortcutAction.NewChat -> newChat()
            ShortcutAction.SearchChats -> screen = Screen.Search
            ShortcutAction.ToggleSidebar -> sidebarOpen = !sidebarOpen
            ShortcutAction.PreviousChat -> openNearby(-1)
            ShortcutAction.NextChat -> openNearby(1)
            ShortcutAction.SettleChat -> toggleSettledCurrent()
            ShortcutAction.ReadAloud -> toggleSpeakLatest()
            ShortcutAction.TextBigger -> stepTextSize(1)
            ShortcutAction.TextSmaller -> stepTextSize(-1)
            ShortcutAction.TextReset -> resetTextSize()
            ShortcutAction.OpenSettings -> screen = if (screen == Screen.Settings) Screen.Chat else Screen.Settings
        }
    }

    fun shortcutFor(awtCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean): ShortcutAction? =
        prefs.value.shortcuts.entries.firstOrNull { (action, combo) -> !action.global && combo?.matches(awtCode, ctrl, alt, shift) == true }?.key

    fun startRecording(action: ShortcutAction) {
        recording = action
        recordingProblem = null
    }

    fun stopRecording() {
        recording = null
        recordingProblem = null
    }

    fun record(awtCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean) {
        val action = recording ?: return
        if (awtCode == java.awt.event.KeyEvent.VK_ESCAPE) return stopRecording()
        val key = ShortcutKey.fromAwt(awtCode) ?: return
        if ((key == ShortcutKey.Backspace || key == ShortcutKey.Delete) && !ctrl && !alt && !shift) {
            update { setShortcut(action, null) }
            return stopRecording()
        }
        val combo = KeyCombo(key, ctrl, alt, shift)
        val problem = Shortcuts.problem(action, combo, prefs.value.shortcuts)
        if (problem != null) {
            recordingProblem = problem to combo
            return
        }
        update { setShortcut(action, combo) }
        stopRecording()
    }

    fun renameSession(id: String, title: String) {
        if (engine.sessions.value.items.any { it.id == id }) engine.renameSession(id, title) { notify(Res.string.rename_failed) }
        else updateOlder(id, title = title)
    }

    fun setPinned(id: String, pinned: Boolean) {
        if (engine.sessions.value.items.any { it.id == id }) engine.setPinned(id, pinned)
        else updateOlder(id, pinned = pinned)
    }

    private fun updateOlder(id: String, title: String? = null, pinned: Boolean? = null) {
        val config = settings.value
        val client = api.forServer(config.server)
        scope.launch {
            try {
                client.updateSession(id, title, pinned)
                if (config.server == settings.value.server) {
                    older.value = older.value.copy(items = older.value.items.map {
                        if (it.id == id) it.copy(title = title ?: it.title, pinned = pinned ?: it.pinned) else it
                    })
                    engine.refreshSessions()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (config.server == settings.value.server) older.value = older.value.copy(error = e.userMessage(config.harness))
                if (title != null) notify(Res.string.rename_failed)
            }
        }
    }

    fun refreshSessions() {
        engine.discoverFeatures()
        marks.sync.refresh()
        engine.refreshSessions()
        if (older.value.error != null) browseHistory()
    }

    fun refreshChats() {
        engine.load(_currentId.value)
        refreshSessions()
    }

    fun update(change: suspend DesktopSettings.() -> Unit) {
        scope.launch { store.change() }
    }

    private companion object {
        fun sizeInMb(bytes: Long): Long = (bytes + 500_000) / 1_000_000

        const val MAX_DRAFT_ATTACHMENTS = 8
        const val MAX_IMAGE_BYTES_PER_TURN = 5L * 1024 * 1024
    }
}
