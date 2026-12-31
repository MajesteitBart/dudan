package nl.bartvandermeeren.dudan.chat

import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.openui.SavedCards
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.openui.CardReply
import nl.bartvandermeeren.dudan.openui.CardChoices
import nl.bartvandermeeren.dudan.data.AgentEvent
import nl.bartvandermeeren.dudan.data.ApprovalRequest
import nl.bartvandermeeren.dudan.data.AttachmentNotes
import nl.bartvandermeeren.dudan.data.ChatSecret
import nl.bartvandermeeren.dudan.data.FileRef
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.HermesMessage
import nl.bartvandermeeren.dudan.data.MessageQuote
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.data.RunOutcome
import nl.bartvandermeeren.dudan.data.SessionListing
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.placementAccount

/** An image ready to send: JPEG bytes plus the data: URL Hermes expects. */
class PreparedImage(val bytes: ByteArray, val dataUrl: String) {
    companion object {
        /** A photo read back from disk; apps only prepare JPEGs. */
        fun of(bytes: ByteArray) = PreparedImage(bytes, "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(bytes))
    }
}

/**
 * Owns every conversation and running turn for the whole process, so the app, the assistant
 * overlay and Live mode all see the same state and a run survives navigating away.
 * All mutation happens on the main dispatcher of [scope].
 */
class ChatEngine(
    private val api: HermesApi,
    scope: CoroutineScope,
    /** Pauses between transcript checks while background work is out; the last one repeats. */
    private val watchPauses: List<Long> = listOf(3_000, 5_000, 10_000, 15_000, 20_000, 30_000),
    /** Hermes' skills, to tell `$skill` tags from other dollar signs. Keep it before [currentSettings], which callers pass as a trailing lambda. */
    private val skills: suspend () -> List<SkillInfo> = { emptyList() },
    /** The app this engine runs in, which every turn tells Hermes; see [TurnOrigin]. */
    private val device: TurnOrigin.Device = TurnOrigin.Device.Phone,
    private val store: FollowUpStore? = null,
    /** The chats that stay listed when newer ones push them off the server's first page: those in a group of the user's. */
    private val kept: suspend (HermesApi.ServerConfig) -> Set<String> = { emptySet() },
    /** Android's emulator can reach its host through 10.0.2.2 in debug builds only. */
    private val allowDebugSecretLoopback: Boolean = false,
    private val currentSettings: suspend () -> AppSettings,
) {
    // A settings change cancels all old account work, including pending status and steering calls.
    private val scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    /**
     * One agent turn. [text] is what the user typed; [input] is what Hermes gets, with a note per
     * attached file. Cleanup only touches shared state this turn still owns.
     */
    private class Turn(
        val sessionId: String,
        val userMessageId: String,
        val messageId: String,
        val text: String,
        val images: List<PreparedImage>,
        files: List<FileRef>,
        val origin: TurnOrigin,
        /** Set for "Review result and finish"; see [reviewBackground]. */
        var review: ReviewRequest? = null,
        /** Set when this turn carries queued follow-ups; the same batch always admits the same run. */
        val batch: FollowUpQueue.Batch? = null,
        val live: LiveAdmission? = null,
        val replay: ScreenReplay? = null,
        val quote: MessageQuote? = null,
        val retry: QuoteRetry? = null,
        val secret: SecretAdmission? = null,
        val secretRun: Boolean = secret != null,
    ) {
        val input: String = AttachmentNotes.compose(text, files)
        val startedAt = System.currentTimeMillis()
        lateinit var client: HermesApi
        var widgetTarget: Pair<String, HermesApi.ServerConfig>? = null
        var job: Job? = null
        var runId: String? = null
        var stopRequested = false
        /** Booper keeps Live image runs alive on disconnect, unlike ordinary Hermes photo streams. */
        val usesRuns: Boolean get() = images.isEmpty() || live != null || keepsPhotoRuns
        /** Queued photos went to Booper, where the turn outlives this connection and its key never admits a second one. */
        var keepsPhotoRuns = false
        /** The server has this turn, so sending its follow-ups again would ask twice. */
        var admitted = false
        var quoteUnavailable = false
    }

    /** Release the only reference to the values as soon as the one-shot admission takes them. */
    private class SecretAdmission(val account: String, values: List<ChatSecret>) {
        private var pending = values.toList()
        fun take() = pending.also { pending = emptyList() }
    }

    /**
     * Background work the agent started in a chat that hasn't reported back. Hermes has no push for
     * this, so the transcript's tail is polled while the app process lives, for at most [WATCH_MS]
     * after the last sign of the work. Results that land while the process is gone show up the next
     * time the chat opens or the app returns.
     */
    private class Watch(val sessionId: String) {
        val startedAt = System.currentTimeMillis()
        val pending = mutableSetOf<String>()
        /** Results that came in (by [BackgroundResult.key]) but the chat doesn't show yet. */
        val unshown = mutableSetOf<String>()
        var until = 0L
        var job: Job? = null
    }

    private val conversations = mutableMapOf<String, MutableStateFlow<Conversation>>()
    private val turns = mutableMapOf<String, Turn>()
    private val watches = mutableMapOf<String, Watch>()
    private val syncing = mutableMapOf<String, Job>()
    /** The one older page open above the tail, kept through Back and refreshed under the current permissions. */
    private data class SourceWindow(val target: String, val ids: Set<String>)
    private val sourceWindows = mutableMapOf<String, SourceWindow>()
    /** Only while a direct quoted send has no receipt. Screen replay grants never enter this cache. */
    private data class QuoteRetry(val userId: String, val key: String, val body: JsonObject, val widgetReference: String?)
    private val quoteRetries = mutableMapOf<String, QuoteRetry>()
    /** Background results already announced, by server and delivery, so each is reported once. */
    private val announced = mutableSetOf<String>()
    private val idCounter = AtomicLong()

    private val _sessions = MutableStateFlow(SessionsState())
    val sessions: StateFlow<SessionsState> = _sessions.asStateFlow()
    private val _listings = MutableSharedFlow<Pair<HermesApi.ServerConfig, SessionListing>>(
        replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val listings = _listings.asSharedFlow()

    private var discovery: Job? = null
    private var discoveredFor: Pair<String, Harness>? = null

    private fun invalidateStaleFeatures(settings: AppSettings) {
        val known = discoveredFor ?: return
        if (known.second == settings.harness && known.first == settings.server.placementAccount()) return
        discoveredFor = null
        _sessions.update { it.copy(messageReferences = false, secretAttachments = false) }
    }

    /** One successful probe per connection. A failed probe leaves legacy quoting available. */
    fun discoverFeatures() {
        if (discovery?.isActive == true) return
        discovery = scope.launch {
            try {
                val settings = currentSettings()
                val target = settings.server.placementAccount() to settings.harness
                if (discoveredFor == target) return@launch
                discoveredFor = null
                _sessions.update { it.copy(messageReferences = false, secretAttachments = false) }
                if (!settings.isConfigured) return@launch
                val caps = api.forServer(settings.server).capabilities()
                val current = currentSettings()
                if (current.server != settings.server || current.harness != settings.harness) return@launch
                discoveredFor = target
                _sessions.update { it.copy(
                    messageReferences = caps.messageReferences,
                    secretAttachments = caps.secretAttachments && HermesApi.allowsSecrets(settings, allowDebugSecretLoopback),
                ) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Retry when the app returns or reconnects.
            }
        }
    }

    /**
     * What this process is doing for a chat: a turn running ([turn]), or background work it's watching for.
     * [since] is when that began, in epoch milliseconds.
     */
    data class Activity(val since: Long, val turn: Boolean)

    private val _activity = MutableStateFlow<Map<String, Activity>>(emptyMap())
    /** The chats this process is working in, by session id; the Windows chat list groups them as working. */
    val activity: StateFlow<Map<String, Activity>> = _activity.asStateFlow()

    private fun syncActivity() {
        _activity.value = buildMap {
            watches.values.filter { it.pending.isNotEmpty() }.forEach { put(it.sessionId, Activity(it.startedAt, turn = false)) }
            turns.values.forEach { put(it.sessionId, Activity(it.startedAt, turn = true)) }
        }
    }

    /** Emits every successfully finished assistant turn; read-aloud and notifications key off it. */
    private val _completedTurns = MutableStateFlow<CompletedTurn?>(null)
    val completedTurns: StateFlow<CompletedTurn?> = _completedTurns.asStateFlow()

    /** Buffered stream of every completed turn so simultaneous completions never conflate. */
    private val _completedTurnEvents = MutableSharedFlow<CompletedTurn>(extraBufferCapacity = 64)
    val completedTurnEvents: SharedFlow<CompletedTurn> = _completedTurnEvents.asSharedFlow()

    /** Emits when an admitted turn ends in [MessageState.Failed]. */
    data class FailedTurn(
        val sessionId: String,
        val messageId: String,
        val error: String,
        val runId: String? = null,
    )

    private val _failedTurnEvents = MutableSharedFlow<FailedTurn>(extraBufferCapacity = 64)
    val failedTurnEvents: SharedFlow<FailedTurn> = _failedTurnEvents.asSharedFlow()

    /**
     * [tools] names the tools the turn called, as Hermes reports them (MCP tools as mcp__server__tool).
     * [files] names the files the agent returned with the answer; an answer can have only files, and
     * then [text] is blank.
     */
    data class CompletedTurn(
        val sessionId: String,
        val messageId: String,
        val text: String,
        val seq: Long,
        val tools: List<String> = emptyList(),
        val files: List<String> = emptyList(),
        val runId: String? = null,
    )

    /**
     * A background result that came in for work this process was watching. Results already in a chat
     * when it loads are never announced. [key] identifies the result on its server.
     */
    data class BackgroundArrival(val sessionId: String, val messageId: String, val result: BackgroundResult, val key: String)

    private val _backgroundResults = MutableSharedFlow<BackgroundArrival>(extraBufferCapacity = 32)
    val backgroundResults: SharedFlow<BackgroundArrival> = _backgroundResults.asSharedFlow()

    fun conversation(sessionId: String): StateFlow<Conversation> = flowFor(sessionId).asStateFlow()

    /** Starts a local chat. Assistant chats carry their origin in the id, so it survives app restarts. */
    fun startNew(profile: ModelProfile = ModelProfile.Chats): String {
        val id = newSessionId(profile)
        flowFor(id).value = Conversation(id, isNew = true, loaded = true)
        whole += id
        return id
    }

    /** A phone call created this exact local draft on its server. Keep quotes, pending turns and model choices. */
    fun phoneSessionCreated(sessionId: String) {
        conversations[sessionId]?.update { if (it.isNew) it.copy(isNew = false) else it }
    }

    /** Forgets everything tied to the previous server; call when the connection changes. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun reset() {
        turns.clear()
        scope.coroutineContext.cancelChildren()
        steering.clear()
        syncing.clear()
        sourceWindows.clear()
        quoteRetries.clear()
        discovery = null
        discoveredFor = null
        _completedTurns.value = null
        watches.values.forEach { it.job?.cancel() }
        watches.clear()
        announced.clear()
        conversations.clear()
        absent.clear()
        _subjects.value = emptyMap()
        subjectChecks.clear()
        lookingUp.clear()
        startsUnreadable = false
        whole.clear()
        renames.clear()
        _sessions.value = SessionsState()
        _listings.resetReplayCache()
        syncActivity()
    }

    /**
     * Shows a chat's history. A chat that is already loaded is brought up to date instead, without a
     * spinner, so reopening it shows what arrived meanwhile. A running turn is never overwritten.
     */
    fun load(sessionId: String, force: Boolean = false) {
        val flow = flowFor(sessionId)
        val current = flow.value
        if (current.isNew || current.isBusy || current.loading || current.checkingQueue) return
        if (current.loaded && current.followUpError == FollowUpNotice.Unconfirmed && current.followUps.runId != null) {
            scope.launch { restoreQueue(flow, current.followUps) }
            return
        }
        if (current.loaded && !force) {
            sync(sessionId)
            return
        }
        flow.update { it.copy(loading = true, loadError = null) }
        scope.launch {
            try {
                val page = api.sessionMessages(sessionId)
                val rows = page.messages
                val messages = HistoryMapper.map(rows)
                sourceWindows.remove(sessionId)
                readCards(flow)
                flow.update { if (it.isBusy) it.copy(loading = false) else it.copy(messages = messages, loading = false, loaded = true) }
                if (rows.size < PAGE_ROWS) whole += sessionId
                noteSubject(sessionId)
                if (store != null && !flow.value.isBusy && conversations[sessionId] === flow) {
                    val saved = store.read(sessionId) ?: FollowUpQueue()
                    // The relay may have admitted the turn before its receipt reached this phone.
                    // An uncertain follow-up batch must still be retried under its own key.
                    val run = saved.runId ?: page.activeRunId?.takeIf { saved.admitting == null && !saved.stopped }
                    restoreQueue(flow, saved.copy(runId = run))
                }
                track(sessionId, earlierRows(sessionId, rows) + rows)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.userMessage(currentSettings().harness)
                if (e is HermesApi.HermesException && e.code == "session_not_found") hideArchivedChat(sessionId, message)
                flow.update { it.copy(loading = false, loadError = message) }
            }
        }
    }

    /**
     * Brings a loaded chat up to date with Hermes, for instance when the app comes back to the front.
     * What the chat shows only gives way once the transcript holds it; see [HistoryMapper.reconcile].
     */
    fun sync(sessionId: String) {
        val current = conversations[sessionId]?.value ?: return
        if (current.isNew || !current.loaded || current.loading || current.isBusy || sessionId in syncing) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                show(sessionId, api.sessionMessages(sessionId).messages)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HermesApi.HermesException) {
                if (e.code == "session_not_found") hideArchivedChat(sessionId, e.message)
            } catch (_: Exception) {
                // The chat keeps what it shows; the next reopen or resume tries again.
            } finally {
                syncing.remove(sessionId, currentCoroutineContext()[Job])
            }
        }
        syncing[sessionId] = job
        job.start()
    }

    /**
     * Resolve a reference after normal navigation started loading the chat. Always recheck access on the server.
     * Older rows precede the current page so a jump never displaces a pending question or a streaming answer.
     */
    fun loadAround(sessionId: String, messageId: String, onLoaded: (String?) -> Unit) {
        val flow = flowFor(sessionId)
        if (!flow.value.loaded && !flow.value.loading) load(sessionId)
        scope.launch {
            flow.first { !it.loading }
            syncing[sessionId]?.join()
            if (conversations[sessionId] !== flow || !flow.value.loaded) return@launch onLoaded(null)
            val around = try {
                HistoryMapper.map(api.sessionAround(sessionId, messageId).messages)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch onLoaded(null)
            }
            if (conversations[sessionId] !== flow || around.none { it.serverId == messageId }) return@launch onLoaded(null)
            val saved = around.associateBy { it.serverId }
            val previous = sourceWindows[sessionId]?.ids.orEmpty()
            flow.update { current ->
                val shown = current.messages.map { message ->
                    val row = message.serverId?.let { saved[it] } ?: return@map message
                    // A page boundary can cut off tool calls belonging to an answer in the latest page.
                    message.copy(text = row.text, quote = row.quote, quoteHidden = row.quoteHidden, linkedChats = row.linkedChats)
                }
                if (shown.any { it.serverId == messageId && it.serverId !in previous }) current.copy(messages = shown)
                else current.copy(messages = prependSource(sessionId, messageId, around, shown.filterNot { it.serverId in previous }))
            }
            onLoaded(flow.value.messages.firstOrNull { it.serverId == messageId }?.id)
        }
    }

    private fun prependSource(sessionId: String, target: String, around: List<UiMessage>, tail: List<UiMessage>): List<UiMessage> {
        val known = tail.mapTo(hashSetOf()) { it.serverId }
        val older = around.filter { it.serverId != null && it.serverId !in known }
        sourceWindows[sessionId] = SourceWindow(target, older.mapNotNullTo(hashSetOf()) { it.serverId })
        return older + tail
    }

    /** What [show] did: skipped because a turn is running, kept the chat's own turn, or took the transcript. */
    private enum class Shown { Busy, Merged, Replaced }

    /**
     * Merges [rows] into the chat unless a turn is running. [afterTurn] marks the refresh right after
     * a turn of this app; see [track].
     */
    private suspend fun show(sessionId: String, rows: List<HermesMessage>, afterTurn: Boolean = false): Shown {
        val transcript = HistoryMapper.map(rows)
        val window = sourceWindows[sessionId]
        val older = if (window == null || transcript.any { it.serverId == window.target }) emptyList() else try {
            HistoryMapper.map(api.sessionAround(sessionId, window.target).messages)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        var shown = Shown.Merged
        conversations[sessionId]?.update { c ->
            if (c.isBusy) shown = Shown.Busy
            if (c.isBusy || !c.loaded || window !== sourceWindows[sessionId]) return@update c
            // The older page is for navigation only. Never match an unsaved question against an older turn.
            val tail = if (window == null) c.messages else c.messages.filterNot { it.serverId in window.ids }
            val merged = HistoryMapper.reconcile(tail, transcript)
            shown = if (merged.caughtUp) Shown.Replaced else Shown.Merged
            if (merged.caughtUp || merged.messages.lastOrNull { it.role == Role.User }?.quoteHidden == true) {
                quoteRetries.remove(sessionId)
            }
            if (window != null && older.any { it.serverId == window.target }) {
                c.copy(messages = prependSource(sessionId, window.target, older, merged.messages))
            } else {
                sourceWindows.remove(sessionId)
                c.copy(messages = merged.messages)
            }
        }
        track(sessionId, rows, afterTurn)
        return shown
    }

    /**
     * Continues after background results came in, when the user asks for it. Hermes saves such results
     * without starting a turn, because it can't know whether the user still wants the work to go on:
     * they may have stopped it, said something new, or still owe the agent a confirmation. Another
     * client may also have continued already, so this checks the transcript first and only starts the
     * normal turn, with its approvals, when the results are still the last thing in the chat.
     *
     * The run carries an idempotency key named after the result, so a second dudan on the same Hermes
     * profile, or a request the network repeats, joins the same run instead of starting another. A
     * retry passes the [previous] request and asks again exactly the same way: when Hermes had admitted
     * that run after all, the retry joins it, and only when Hermes reports it ended without finishing
     * does the retry get a fresh key (see [admitReview]). Other clients (Telegram, the CLI) can still continue between the
     * check and the run; only Hermes could close that gap.
     */
    fun reviewBackground(sessionId: String, prompt: String, previous: ReviewRequest? = null) {
        val flow = conversations[sessionId] ?: return
        val current = flow.value
        if (!current.awaitingReview || current.isBusy || current.reviewing) return
        // Scheduled task results that came in after the background results don't count as moving on.
        val results = Conversation.latestResults(current.messages)
        val result = results.last().background?.key ?: return
        val request = previous ?: ReviewRequest(reviewKey(results.last { it.background?.interim == false }))
        flow.update { it.copy(reviewing = true, reviewError = null) }
        scope.launch {
            try {
                val rows = api.sessionMessages(sessionId).messages
                val transcript = HistoryMapper.map(rows)
                if (Conversation.latestResults(transcript).none { it.background?.key == result }) {
                    // Someone continued already or the chat moved on; show that instead. The chat ended
                    // with results from Hermes, so nothing unsent is lost.
                    flow.update { if (it.isBusy) it else it.copy(messages = transcript) }
                    track(sessionId, rows)
                    return@launch
                }
                show(sessionId, rows)
                // Asked the same way from every surface of one app, so another dudan reviewing this result
                // sends the same request and joins the run instead of hitting the key's conflict check. The
                // phone and the PC name their device, so a review started on both at once fails on one.
                if (flow.value.awaitingReview) startTurn(sessionId, prompt, origin = TurnOrigin(device = device), review = request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.userMessage(currentSettings().harness)
                flow.update { it.copy(reviewError = message) }
            } finally {
                flow.update { it.copy(reviewing = false) }
            }
        }
    }

    /** A desktop-only capability for one request. Never serialize it in a message, retry or follow-up. */
    class ScreenReplay(
        val server: HermesApi.ServerConfig,
        val instructions: String,
        val share: () -> Boolean,
        val revoke: () -> Unit,
    )

    /** Starts a turn. Returns false when the conversation is still busy with the previous one. */
    fun send(
        sessionId: String,
        text: String,
        images: List<PreparedImage> = emptyList(),
        files: List<FileRef> = emptyList(),
        origin: TurnOrigin = TurnOrigin(device = device),
        replay: ScreenReplay? = null,
        quote: MessageQuote? = null,
        secrets: List<ChatSecret> = emptyList(),
    ): Boolean {
        val secret = if (secrets.isEmpty()) null else {
            val chat = conversations[sessionId]?.value ?: return false
            val account = discoveredFor?.first ?: return false
            if (!_sessions.value.secretAttachments || !ChatSecret.validBatch(secrets) ||
                !chat.loaded || chat.loading || chat.loadError != null || chat.reviewing || chat.activeRunId != null ||
                chat.followUpError != null || images.isNotEmpty() || files.isNotEmpty() || replay != null ||
                origin.surface != TurnOrigin.Surface.App || origin.spoken || origin.screenshot ||
                (quote != null && !_sessions.value.messageReferences)) return false
            for (item in secrets) {
                if (item.visibleIn(text) || item.reflectedIn(sessionId) || secrets.any { item.visibleIn(it.name) }) return false
                if (quote != null && (item.visibleIn(quote.excerpt) || item.reflectedIn(quote.sessionId) ||
                        item.reflectedIn(quote.messageId))) return false
            }
            SecretAdmission(account, secrets)
        }
        return startTurn(sessionId, text, images, files, origin, replay = replay, quote = quote, secret = secret)
    }

    /** A locally reserved thread, never the chat that happens to be open. Safe to allocate off-main. */
    class LiveThread {
        val id = newSessionId(ModelProfile.Assistant)
    }

    enum class LiveDelivery { Accepted, Uncertain, Unavailable }

    private class LiveAdmission(val key: String, val current: (AppSettings) -> Boolean) {
        val receipt = CompletableDeferred<LiveDelivery>()
        var posting = false
    }

    /**
     * Called on the engine dispatcher. For a follow-up while a run is actively running on Booper,
     * tries steering (`POST /v1/runs/{runId}/steer`) first so the caller does not wait for the
     * active run to end; otherwise waits only for this thread's previous turn before admitting the
     * next run. The engine owns streaming, recovery, approvals and background results as usual.
     */
    suspend fun handoffLive(
        thread: LiveThread,
        create: Boolean,
        account: String,
        requestId: String,
        text: String,
        allowResume: Boolean = false,
        screenshot: PreparedImage? = null,
        stillCurrent: () -> Boolean,
    ): LiveDelivery {
        val refused = LiveDelivery.Unavailable
        if (device != TurnOrigin.Device.Desktop || requestId.isBlank() || text.isBlank()) return refused
        val id = thread.id
        val live = LiveAdmission("live-" + UUID.nameUUIDFromBytes(requestId.toByteArray())) { settings ->
            settings.isConfigured && settings.harness == Harness.Booper &&
                settings.server.placementAccount() == account && stillCurrent()
        }
        if (!create) {
            // Steering accepts only text. Queue a visual follow-up intact behind the active run.
            val steered = if (screenshot == null) trySteerLive(id, text, live) else null
            if (steered != null) return steered
            while (true) {
                val activeTurn = turns[id]
                if (activeTurn != null) {
                    activeTurn.job?.join()
                    continue
                }
                val flow = conversations[id] ?: break
                val current = flow.value
                if (current.checkingQueue || (current.followUps.unresolved && !current.followUps.stopped && current.followUpError == null)) {
                    if (!live.current(currentSettings())) return refused
                    flow.first { !it.checkingQueue && (!it.followUps.unresolved || it.followUps.stopped || it.followUpError != null) }
                    continue
                }
                break
            }
        }
        if (!live.current(currentSettings())) return refused
        if (create) {
            if (id in conversations) return refused
            flowFor(id).value = Conversation(id, isNew = true, loaded = true)
            whole += id
        } else {
            val flow = conversations[id] ?: return refused
            val chat = flow.value
            val canResumePaused = allowResume && chat.followUps.isEmpty && !chat.followUps.unresolved && chat.followUpError == null
            if (chat.isNew || !chat.loaded || chat.loading || chat.loadError != null || chat.reviewing ||
                (!canResumePaused && chat.followUps.stopped) || chat.followUpError != null) return refused
            if (canResumePaused && chat.followUps.stopped) {
                save(flow, chat.followUps.copy(stopped = false))
            }
        }
        val origin = TurnOrigin(TurnOrigin.Surface.Live, screenshot = screenshot != null, device = device)
        if (!startTurn(id, text, images = listOfNotNull(screenshot), origin = origin, live = live)) return refused
        return live.receipt.await()
    }

    private suspend fun trySteerLive(sessionId: String, text: String, live: LiveAdmission): LiveDelivery? {
        val turn = turns[sessionId] ?: return null
        if (turn.secretRun) return null
        val flow = conversations[sessionId] ?: return null
        val chat = flow.value
        val runId = turn.runId?.takeIf { turn.usesRuns && !turn.stopRequested } ?: return null
        if (chat.messages.lastOrNull()?.approval != null) return null
        if (chat.followUps.blocksSteer || chat.followUpError != null) return null
        if (!live.current(currentSettings())) return LiveDelivery.Unavailable
        if (!steering.add(live.key)) return LiveDelivery.Unavailable
        return try {
            val receipt = turn.client.steerReceipt(runId, text, live.key)
            if (receipt == null) null
            else {
                if (conversations[sessionId] === flow) {
                    val item = QueuedFollowUp(
                        id = live.key,
                        text = text,
                        state = QueuedFollowUp.State.Steered,
                        steeredRun = runId,
                        inputId = receipt.inputId,
                    )
                    val currentQueue = flow.value.followUps
                    val updatedQueue = if (currentQueue.items.any { it.id == item.id }) currentQueue
                    else currentQueue.copy(
                        items = currentQueue.items + item,
                        runId = currentQueue.runId ?: runId,
                    )
                    save(flow, updatedQueue)
                    flow.value.messages.lastOrNull { it.role == Role.Assistant }?.let { reply ->
                        updateMessage(sessionId, reply.id) { it.copy(steeringInputs = it.steeringInputs + (item.id to SteeredInput(item.text))) }
                    }
                }
                LiveDelivery.Accepted
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A timeout or error may follow server acceptance; never duplicate into a second run.
            LiveDelivery.Uncertain
        } finally {
            steering.remove(live.key)
            if (conversations[sessionId] === flow && turns[sessionId] == null && flow.value.followUps.unresolved) {
                scope.launch { settle(flow, turn.client) }
            }
        }
    }

    /**
     * Stops only [sessionId]'s active Booper run and cancels its local streaming turn/watch without
     * affecting any other session. Returns true when an active turn or background watch was stopped.
     */
    fun stopLive(sessionId: String): Boolean {
        val watch = watches.remove(sessionId)
        watch?.job?.cancel()
        val turn = turns[sessionId]
        if (turn == null) {
            if (watch != null) syncActivity()
            return watch != null
        }
        val alreadyRequested = turn.stopRequested
        turn.stopRequested = true
        conversations[sessionId]?.let { flow ->
            // Clear pending local queue items and mark stopped so pausing never launches a follow-up turn.
            save(flow, FollowUpQueue(stopped = true))
        }
        updateMessage(sessionId, turn.messageId) { it.copy(stopping = true) }
        val runId = turn.runId
        when {
            !turn.usesRuns -> turn.job?.cancel()
            runId != null -> {
                if (!alreadyRequested) sendStop(turn)
                turn.job?.cancel()
            }
            turn.live?.posting != true -> turn.job?.cancel()
            // Else admitRun POST is in flight; runTurn sends stopRun and exits once runId returns.
        }
        return true
    }

    private fun save(
        flow: MutableStateFlow<Conversation>,
        queue: FollowUpQueue,
        error: FollowUpNotice? = null,
        addedImages: Map<String, PreparedImage> = emptyMap(),
        requirePersist: Boolean = false,
    ): Boolean {
        val sessionId = flow.value.sessionId
        if (conversations[sessionId] !== flow) return false
        val persisted = store?.let { runCatching { it.write(sessionId, queue) }.getOrDefault(false) } ?: true
        if (requirePersist && !persisted) return false
        // Only remove photos from disk once the queue on disk no longer names them.
        val done = flow.value.followUps.imageIds - queue.imageIds
        if (persisted && done.isNotEmpty()) {
            store?.images(sessionId)?.let { photos -> scope.launch(Dispatchers.IO) { photos.delete(done) } }
        }
        flow.update {
            it.copy(
                followUps = queue,
                followUpError = error,
                queuedImages = if (persisted) (it.queuedImages + addedImages) - done else it.queuedImages + addedImages,
            )
        }
        return persisted
    }

    private fun readCards(flow: MutableStateFlow<Conversation>) {
        if (flow.value.cardChoices != null) return
        val saved = runCatching { store?.readCards(flow.value.sessionId) }.getOrNull().orEmpty()
        flow.update { it.copy(cardChoices = it.cardChoices ?: saved) }
    }

    /**
     * Keeps what the user picked in one [group] of a saved card, on this device and without a message.
     * The agent sees it with the next turn. Returns false, and leaves the card as it was, when it can't be stored.
     */
    fun saveCard(sessionId: String, cardId: String, group: String, picks: Map<String, Boolean>, replies: List<CardReply> = emptyList()): Boolean =
        changeCard(sessionId, cardId, replies) { card ->
            card.choices.groups[group]?.let { known ->
                card.choices.copy(groups = card.choices.groups + (group to known.mapValues { (item, on) -> picks[item] ?: on }))
            }
        }

    /**
     * Keeps what the user did to one card, document or design, on this device and without a message. [replies]
     * are the answers it came in, for a chat that isn't loaded or no longer reaches back that far.
     * Returns false, and leaves everything as it was, when it can't be stored.
     */
    fun changeCard(sessionId: String, cardId: String, replies: List<CardReply> = emptyList(), change: (SavedCard) -> CardChoices?): Boolean {
        val flow = conversations[sessionId]
        val before = cardChoices(sessionId)
        val card = flow?.value?.savedCards()?.get(cardId) ?: SavedCards.resolve(replies, before)[cardId] ?: return false
        return writeCards(sessionId, before + (cardId to (change(card) ?: return false)))
    }

    /** What the user ticked, wrote and noted in the cards of any chat, loaded or not. */
    fun cardChoices(sessionId: String): Map<String, CardChoices> {
        conversations[sessionId]?.let { flow ->
            readCards(flow)
            return flow.value.cardChoices.orEmpty()
        }
        return runCatching { store?.readCards(sessionId) }.getOrNull().orEmpty()
    }

    /** The same from the store only, which any thread may ask. */
    fun storedChoices(sessionId: String): Map<String, CardChoices> = runCatching { store?.readCards(sessionId) }.getOrNull().orEmpty()

    /** The cards of the chats in memory, by chat. */
    fun loadedCards(): Map<String, LoadedCards> = conversations.filterValues { flow -> flow.value.loaded && flow.value.messages.any { SavedCards.mayHold(it.text) } }
        .mapValues { (id, flow) ->
            readCards(flow)
            val answers = flow.value.messages.filter { it.role == Role.Assistant && SavedCards.mayHold(it.text) }
            LoadedCards(_sessions.value.items.firstOrNull { it.id == id }?.displayTitle.orEmpty(), flow.value.savedCards().mapValues { (card, kept) ->
                kept to answers.lastOrNull { card in SavedCards.idsIn(it.text) }?.let { it.finishedAtMs ?: it.startedAtMs }?.let { it / 1000.0 }
            })
        }

    private fun writeCards(sessionId: String, all: Map<String, CardChoices>): Boolean {
        val stored = store?.let { runCatching { it.writeCards(sessionId, all) }.getOrDefault(false) } ?: true
        if (stored) {
            conversations[sessionId]?.update { it.copy(cardChoices = all) }
            _cardChanges.update { it + 1 }
        }
        return stored
    }

    /** Goes up with every change to a card, so a list of them from many chats knows when to look again. */
    private val _cardChanges = MutableStateFlow(0)
    val cardChanges: StateFlow<Int> = _cardChanges.asStateFlow()

    /** The active run a new draft can steer right now, or null if a new follow-up must wait in line. */
    fun steerableRunId(sessionId: String): String? {
        val turn = turns[sessionId] ?: return null
        if (turn.secretRun) return null
        val runId = turn.runId?.takeIf { turn.usesRuns && !turn.stopRequested } ?: return null
        val current = conversations[sessionId]?.value ?: return null
        if (current.messages.lastOrNull()?.approval != null) return null
        if (current.followUps.blocksSteer || current.followUpError != null) return null
        return runId
    }

    fun queueFollowUp(sessionId: String, text: String, quote: MessageQuote? = null): Boolean =
        submitFollowUp(sessionId, text, steer = false, quote = quote)

    /**
     * Submits a text follow-up while a turn is running or a queue is held. When [steer] is true and nothing is
     * already waiting or steering, it steers the active run right away (matching [targetRunId] when supplied).
     */
    fun submitFollowUp(sessionId: String, text: String, steer: Boolean, targetRunId: String? = null, quote: MessageQuote? = null): Boolean {
        val flow = conversations[sessionId] ?: return false
        if (quote != null && quote.sessionId != sessionId) return false
        if (text.isBlank() || (!flow.value.isBusy && flow.value.followUps.isEmpty)) return false
        if (steer && quote == null && tryStartSteer(flow, text, emptyList(), targetRunId)) return true
        return save(
            flow,
            flow.value.followUps.enqueue("fu-" + UUID.randomUUID(), text, quote = quote),
            flow.value.followUpError,
            requirePersist = true,
        )
    }

    /**
     * Puts a message with photos or files in line. The photos are on disk first, so a restart keeps the message whole.
     * False leaves nothing behind, and the caller keeps its draft. When the turn ended meanwhile, the message goes out.
     */
    suspend fun queueFollowUp(sessionId: String, text: String, images: List<PreparedImage>, files: List<QueuedFile>,
                              quote: MessageQuote? = null): Boolean =
        submitFollowUp(sessionId, text, images, files, steer = false, quote = quote)

    /**
     * Submits a follow-up that may carry photos or uploaded files. When [steer] is true, there are no inline photos,
     * and nothing is already waiting or steering, it steers the active run directly (matching [targetRunId] when supplied).
     */
    suspend fun submitFollowUp(
        sessionId: String,
        text: String,
        images: List<PreparedImage>,
        files: List<QueuedFile>,
        steer: Boolean,
        targetRunId: String? = null,
        quote: MessageQuote? = null,
    ): Boolean {
        val flow = conversations[sessionId] ?: return false
        if (quote != null && quote.sessionId != sessionId) return false
        if ((text.isBlank() && images.isEmpty() && files.isEmpty()) || (!flow.value.isBusy && flow.value.followUps.isEmpty)) return false
        if (steer && quote == null && images.isEmpty() && tryStartSteer(flow, text, files, targetRunId)) return true
        val photos = store?.images(sessionId)
        val named = images.associateBy { "img-" + UUID.randomUUID() }
        var queued = false
        try {
            if (photos != null) withContext(Dispatchers.IO) { named.forEach { (id, image) -> photos.write(id, image.bytes) } }
            if (conversations[sessionId] !== flow) return false
            val next = flow.value.followUps.enqueue("fu-" + UUID.randomUUID(), text, named.keys.map(::QueuedImage), files, quote)
            queued = save(flow, next, flow.value.followUpError, addedImages = named, requirePersist = true)
            if (!queued) return false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        } finally {
            if (!queued && photos != null) this.scope.launch(Dispatchers.IO) { photos.delete(named.keys) }
        }
        val now = flow.value
        if (!now.isBusy && !now.followUps.stopped && now.followUpError == null && now.followUps.admitting == null) sendFollowUps(sessionId)
        return true
    }

    private fun tryStartSteer(
        flow: MutableStateFlow<Conversation>,
        text: String,
        files: List<QueuedFile>,
        targetRunId: String? = null,
    ): Boolean {
        val sessionId = flow.value.sessionId
        val runId = steerableRunId(sessionId) ?: return false
        if (targetRunId != null && runId != targetRunId) return false
        val turn = turns[sessionId] ?: return false
        val id = "fu-" + UUID.randomUUID()
        val queued = flow.value.followUps.enqueue(id, text, emptyList(), files)
        if (queued === flow.value.followUps) return false
        val started = queued.beginSteer(id, runId) ?: return false
        if (!save(flow, started, requirePersist = true)) return false
        scope.launch {
            steer(flow, turn.client, started.items.first { it.id == id })
            if (conversations[sessionId] === flow && turns[sessionId] == null) settle(flow, turn.client)
        }
        return true
    }

    /** Takes a message out of line and returns it, so the caller can take its files off the server. */
    fun cancelFollowUp(sessionId: String, id: String): QueuedFollowUp? {
        val flow = conversations[sessionId] ?: return null
        val item = flow.value.followUps.items.firstOrNull { it.id == id && it.cancellable } ?: return null
        val queue = flow.value.followUps.cancel(id)
        val nextError = flow.value.followUpError?.takeIf {
            queue.unresolved || queue.admitting != null ||
                (it == FollowUpNotice.PhotoMissing && !flow.value.queuedImages.keys.containsAll(queue.imageIds))
        }
        if (!save(flow, queue, nextError, requirePersist = true)) return null
        return item
    }

    fun steerFollowUp(sessionId: String, id: String) {
        val flow = conversations[sessionId] ?: return
        val turn = turns[sessionId] ?: return
        if (turn.secretRun) return
        if (flow.value.messages.lastOrNull()?.approval != null) return
        if (flow.value.followUps.items.any { it.state == QueuedFollowUp.State.Steering }) return
        val runId = turn.runId?.takeIf { turn.usesRuns && !turn.stopRequested } ?: return
        val started = flow.value.followUps.beginSteer(id, runId) ?: return
        if (!save(flow, started, requirePersist = true)) return
        scope.launch {
            steer(flow, turn.client, started.items.first { it.id == id })
            // Completion can beat the POST. Only its original completion policy can release the queue.
            if (conversations[sessionId] === flow && turns[sessionId] == null) settle(flow, turn.client)
        }
    }

    private val steering = mutableSetOf<String>()

    private suspend fun steer(flow: MutableStateFlow<Conversation>, client: HermesApi, item: QueuedFollowUp) {
        if (flow.value.followUps.items.none { it.id == item.id && it.state == QueuedFollowUp.State.Steering }) return
        if (!steering.add(item.id)) return
        try {
            val receipt = client.steerReceipt(requireNotNull(item.steeredRun), item.steerInput, item.id)
            val queue = flow.value.followUps
            if (receipt == null) save(flow, queue.steerRefused(item.id), FollowUpNotice.Refused)
            else {
                save(flow, queue.steerAccepted(item.id, receipt.inputId))
                flow.value.messages.lastOrNull { it.role == Role.Assistant }?.let { reply ->
                    updateMessage(flow.value.sessionId, reply.id) {
                        it.copy(steeringInputs = it.steeringInputs + (item.id to SteeredInput(item.text, item.files.map { f -> f.ref })))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A timeout may follow acceptance. Only replay this POST with its original key.
            flow.update { it.copy(followUpError = FollowUpNotice.Unconfirmed) }
        } finally {
            steering.remove(item.id)
        }
    }

    /** Stops local retries only. The original request may already have reached the server. */
    fun dismissFailedBatch(sessionId: String) {
        val flow = conversations[sessionId] ?: return
        if (!flow.value.isBusy && !flow.value.checkingQueue && flow.value.followUps.admitting != null) {
            save(flow, flow.value.followUps.copy(admitting = null, stopped = true), requirePersist = true)
        }
    }

    fun sendFollowUps(sessionId: String): Boolean {
        val flow = conversations[sessionId] ?: return false
        val current = flow.value
        if (current.isBusy || current.checkingQueue || sessionId in turns) return false
        val queue = current.followUps
        if (queue.unresolved || queue.runId != null) {
            scope.launch { restoreQueue(flow, queue) }
            return true
        }
        val (remaining, batch) = queue.admitting?.let { queue to it } ?: queue.drain() ?: return false
        val images = batch.images.map { photo ->
            current.queuedImages[photo.id] ?: run {
                // The words alone would ask something else. The user can remove the message or try again.
                save(flow, queue.copy(stopped = true), FollowUpNotice.PhotoMissing)
                return false
            }
        }
        if (!save(flow, remaining.copy(admitting = batch, stopped = false), requirePersist = true)) return false
        return startTurn(sessionId, batch.text, images, batch.files, batch = batch, quote = batch.quote)
    }

    private suspend fun settle(flow: MutableStateFlow<Conversation>, client: HermesApi) {
        val sessionId = flow.value.sessionId
        val queue = flow.value.followUps
        if (conversations[sessionId] !== flow || sessionId in turns || flow.value.checkingQueue ||
            queue.items.any { it.id in steering }) return
        flow.update { it.copy(checkingQueue = true) }
        try {
            for (item in queue.items.filter { it.state == QueuedFollowUp.State.Steering }) {
                steer(flow, client, item)
            }
            var latest = flow.value.followUps
            if (latest.items.any { it.state == QueuedFollowUp.State.Steering }) {
                flow.update { it.copy(followUpError = FollowUpNotice.Unconfirmed) }
                return
            }
            if (latest.unresolved) {
                val run = requireNotNull(latest.runId)
                val status = client.runStatus(run)
                check(status.isTerminal && (status.sessionId == null || status.sessionId == sessionId))
                latest = flow.value.followUps.runEnded(run, status.pendingSteer, status.steers)
                check(!latest.unresolved)
                val returned = latest.waiting.map { it.id }
                flow.update { current ->
                    current.copy(messages = current.messages.map { message ->
                        if (message.steeringInputs.isEmpty()) message
                        else message.copy(steeringInputs = message.steeringInputs - returned)
                    })
                }
                if (status.outcome != RunOutcome.Completed) latest = latest.copy(stopped = true)
            }
            save(flow, latest.copy(runId = null, secretRun = false))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            flow.update { it.copy(followUpError = FollowUpNotice.Unconfirmed) }
            return
        } finally {
            flow.update { it.copy(checkingQueue = false) }
        }
        if (!flow.value.followUps.stopped && conversations[sessionId] === flow) sendFollowUps(sessionId)
    }

    private suspend fun restoreQueue(flow: MutableStateFlow<Conversation>, queue: FollowUpQueue) {
        val id = flow.value.sessionId
        flow.update { it.copy(followUps = queue, followUpError = if (queue.admitting != null) FollowUpNotice.AdmissionFailed else null) }
        val unread = queue.imageIds - flow.value.queuedImages.keys
        val photos = store?.images(id)
        if (photos != null && unread.isEmpty()) scope.launch(Dispatchers.IO) { photos.sweep(keep = queue.imageIds) }
        else if (photos != null) {
            flow.update { it.copy(checkingQueue = true) }
            try {
                val found = withContext(Dispatchers.IO) {
                    photos.sweep(keep = queue.imageIds)
                    unread.mapNotNull { photo -> photos.read(photo)?.let { photo to PreparedImage.of(it) } }
                }
                flow.update { it.copy(queuedImages = it.queuedImages + found) }
            } finally {
                flow.update { it.copy(checkingQueue = false) }
            }
            if (conversations[id] !== flow) return
        }
        val run = queue.runId ?: return
        flow.update { it.copy(checkingQueue = true) }
        val client = api.forServer(currentSettings().server)
        val status = try {
            client.runStatus(run).also { check(it.sessionId == null || it.sessionId == id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An expired run without any uncertain steers must not lock this chat forever.
            if (e is HermesApi.HermesException && e.status == 404 && !queue.unresolved) {
                save(flow, flow.value.followUps.copy(runId = null, stopped = true, secretRun = false))
                flow.update { it.copy(checkingQueue = false) }
                return
            }
            flow.update { it.copy(checkingQueue = false, followUpError = FollowUpNotice.Unconfirmed) }
            return
        }
        flow.update { it.copy(checkingQueue = false) }
        if (conversations[id] !== flow || id in turns) return
        if (status.isTerminal) {
            val latest = flow.value.followUps
            save(flow, latest.copy(stopped = latest.stopped || status.outcome != RunOutcome.Completed))
            settle(flow, client)
            return
        }
        // Reattach to the known run without admitting a second question.
        val accepted = queue.items.filter { it.state == QueuedFollowUp.State.Steered }
            .associate { it.id to SteeredInput(it.text, it.files.map { f -> f.ref }) }
        val assistant = UiMessage(nextLocalId(), Role.Assistant, state = MessageState.Streaming,
            startedAtMs = System.currentTimeMillis(), steeringInputs = accepted).withApproval(status.approval, System.currentTimeMillis())
        val question = flow.value.messages.lastOrNull { it.role == Role.User }
        val turn = Turn(id, question?.id.orEmpty(), assistant.id, question?.text.orEmpty(), emptyList(), emptyList(),
            TurnOrigin(device = device), quote = question?.quote, secretRun = queue.secretRun || status.hasSecrets)
        turn.runId = run
        turn.stopRequested = queue.stopped
        flow.update { chat ->
            val messages = if (!turn.secretRun) chat.messages else chat.messages.map {
                if (it === question) it.copy(hadSecrets = true) else it
            }
            chat.copy(messages = messages + assistant, activeRunId = run)
        }
        turns[id] = turn
        turn.client = client
        syncActivity()
        turn.job = scope.launch { runTurn(turn) }
    }

    private fun startTurn(
        sessionId: String,
        text: String,
        images: List<PreparedImage> = emptyList(),
        files: List<FileRef> = emptyList(),
        origin: TurnOrigin = TurnOrigin(device = device),
        review: ReviewRequest? = null,
        batch: FollowUpQueue.Batch? = null,
        live: LiveAdmission? = null,
        replay: ScreenReplay? = null,
        quote: MessageQuote? = null,
        retry: QuoteRetry? = null,
        secret: SecretAdmission? = null,
    ): Boolean {
        val flow = flowFor(sessionId)
        if (quote != null && quote.sessionId != sessionId && !flow.value.isNew && flow.value.messages.isNotEmpty()) return false
        if (flow.value.isBusy || flow.value.checkingQueue || (store != null && flow.value.loading) || sessionId in turns ||
            (batch == null && (!flow.value.followUps.isEmpty || flow.value.followUps.runId != null)) || (text.isBlank() && images.isEmpty() && files.isEmpty())) return false
        val user = UiMessage(
            id = nextLocalId(), role = Role.User, text = text, images = images.map { ImageRef(it.dataUrl) }, files = files,
            review = review, origin = origin, quote = quote, hadSecrets = secret != null,
        )
        val assistant = UiMessage(
            id = nextLocalId(), role = Role.Assistant, state = MessageState.Streaming, startedAtMs = System.currentTimeMillis(),
        )
        val wasNew = flow.value.isNew
        readCards(flow)
        flow.update { it.copy(messages = it.messages + user + assistant, loaded = true, loadError = null) }
        if (wasNew) addOptimisticSession(sessionId, text.ifBlank { files.joinToString(", ") { it.name } })
        noteSubject(sessionId)
        quoteRetries.remove(sessionId)
        val turn = Turn(sessionId, user.id, assistant.id, text, images, files, origin, review, batch, live, replay, quote, retry, secret)
        turns[sessionId] = turn
        syncActivity()
        turn.job = scope.launch { runTurn(turn) }
        if (live != null) turn.job?.invokeOnCompletion {
            live.receipt.complete(if (live.posting) LiveDelivery.Uncertain else LiveDelivery.Unavailable)
        }
        return true
    }

    /** Re-sends the last user message after a failed or stopped turn. */
    fun retry(sessionId: String) {
        val flow = flowFor(sessionId)
        val messages = flow.value.messages
        if (flow.value.isBusy || !flow.value.followUps.isEmpty) return
        val lastUserIndex = messages.indexOfLast { it.role == Role.User }
        if (lastUserIndex < 0) return
        val lastUser = messages[lastUserIndex]
        if (lastUser.quoteHidden || lastUser.hadSecrets) return
        // Scheduled task results that came in after the question stay; it is asked again after them.
        val results = messages.subList(lastUserIndex + 1, messages.size).filter { it.scheduled != null }
        flow.update { it.copy(messages = messages.subList(0, lastUserIndex) + results) }
        // Only continue after background results if nobody else did meanwhile.
        if (lastUser.review != null && flow.value.awaitingReview) {
            reviewBackground(sessionId, lastUser.text, previous = lastUser.review)
            return
        }
        val images = lastUser.images.mapNotNull { ref ->
            ref.source.takeIf { it.startsWith("data:") }?.let { PreparedImage(ByteArray(0), it) }
        }
        // A question loaded from the transcript lost its origin; an assistant chat still says where it was asked.
        val origin = lastUser.origin
            ?: TurnOrigin(if (profileOf(sessionId) == ModelProfile.Assistant) TurnOrigin.Surface.Assistant else TurnOrigin.Surface.App, device = device)
        val retry = quoteRetries[sessionId]?.takeIf { it.userId == lastUser.id && lastUser.quote != null }
        startTurn(sessionId, lastUser.text, images, lastUser.files, origin, quote = lastUser.quote, retry = retry)
    }

    /**
     * Stops the running turn. A Runs turn is only settled once Hermes confirms it, so a failed stop
     * request never leaves the agent working while the app shows it as stopped.
     */
    fun stop(sessionId: String) {
        val turn = turns[sessionId] ?: return
        if (turn.stopRequested) return
        turn.stopRequested = true
        conversations[sessionId]?.let { save(it, it.value.followUps.copy(stopped = true)) }
        updateMessage(sessionId, turn.messageId) { it.copy(stopping = true) }
        if (!turn.usesRuns) {
            // Hermes interrupts a session-stream turn when its client disconnects.
            turn.job?.cancel()
            return
        }
        // Without a run id yet, runTurn sends the stop as soon as Hermes returns one.
        if (turn.runId != null) sendStop(turn)
    }

    private fun sendStop(turn: Turn) {
        val runId = turn.runId ?: return
        scope.launch {
            repeat(3) { attempt ->
                try {
                    turn.client.stopRun(runId)
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: HermesApi.HermesException) {
                    // 404/409: the run already finished; its terminal event or status settles the turn.
                    if (e.status in 400..499 && e.status != 429) return@launch
                } catch (_: Exception) {
                    // Network trouble: try again.
                }
                delay(1_500L * (attempt + 1))
            }
            val harness = currentSettings().harness
            updateMessage(turn.sessionId, turn.messageId) { it.copy(stopping = false, error = "Couldn't reach $harness to stop this run.") }
        }
    }

    fun resolveApproval(sessionId: String, choice: String) {
        val message = conversations[sessionId]?.value?.messages?.lastOrNull { it.role == Role.Assistant } ?: return
        val request = message.approval ?: return
        if (request.pendingChoice != null) return
        updateMessage(sessionId, message.id) { it.copy(approval = request.copy(pendingChoice = choice)) }
        scope.launch {
            try {
                val runId = request.runId.ifBlank { turns[sessionId]?.runId.orEmpty() }
                val client = turns[sessionId]?.client ?: return@launch
                client.resolveApproval(runId, choice, request.requestId)
                // A newer approval may already have arrived over the stream; only clear this one.
                updateMessage(sessionId, message.id) { m -> if (m.approval?.sameRequest(request) == true) m.withApproval(null, System.currentTimeMillis()) else m }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e.userMessage(currentSettings().harness)
                updateMessage(sessionId, message.id) { m ->
                    if (m.approval?.sameRequest(request) == true) m.copy(approval = request, error = error) else m
                }
            }
        }
    }

    // ---- Session list ---------------------------------------------------------------------------

    private var sessionRefresh: Job? = null
    private var listedSource: String? = null
    /** Kept chats the server doesn't have, so they are looked for once. */
    private val absent = mutableSetOf<String>()

    fun refreshSessions() {
        sessionRefresh?.cancel()
        sessionRefresh = scope.launch {
            _sessions.update { it.copy(loading = true) }
            try {
                val s = currentSettings()
                invalidateStaleFeatures(s)
                if (!s.isConfigured) {
                    _sessions.value = SessionsState(loadedOnce = true)
                    return@launch
                }
                val source = if (s.showAllChannels) null else "api_server"
                val askedAt = ++clock
                val listing = api.sessionListing(source).let { page -> page.copy(sessions = page.sessions.map { renamed(it, askedAt) }) }
                val missing = if (listing.hasMore) keptChats(s.server) - listing.sessions.mapTo(hashSetOf()) { it.id } else emptySet()
                // The server lists by last activity, so what was known about a chat further down still holds.
                val known = if (source == listedSource) _sessions.value.items.filter { it.id in missing && !it.local } else emptyList()
                if (source != listedSource) absent.clear()
                listedSource = source
                _sessions.value = SessionsState(listed(listing.sessions + known), loadedOnce = true,
                    messageReferences = _sessions.value.messageReferences, secretAttachments = _sessions.value.secretAttachments)
                _listings.tryEmit(s.server to listing)
                findOlder(api.forServer(s.server), source, missing - known.mapTo(hashSetOf()) { it.id } - absent, askedAt)
                if (listing.titlesPending) refreshTitles(api.forServer(s.server), source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.userMessage(currentSettings().harness)
                _sessions.update { it.copy(loading = false, error = message, loadedOnce = true) }
            }
        }
    }

    private fun listed(chats: List<SessionSummary>) =
        chats.map { chat -> _subjects.value[chat.id].let { if (it == chat.subject) chat else chat.copy(subject = it) } }.sortedWith(compareByDescending<SessionSummary> { it.pinned }.thenByDescending { it.lastActive ?: 0.0 })

    private suspend fun keptChats(server: HermesApi.ServerConfig): Set<String> = try {
        kept(server)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptySet() // Locked storage must not take the chat list down.
    }

    private suspend fun findOlder(client: HermesApi, source: String?, wanted: Set<String>, askedAt: Long) {
        if (wanted.isEmpty()) return
        val found = try {
            client.libraryChats(source, wanted).filter { it.id in wanted }.map { renamed(it, askedAt) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return // The next refresh tries again.
        }
        absent += wanted - found.mapTo(hashSetOf()) { it.id }
        _sessions.update { state -> state.copy(items = listed((state.items + found).distinctBy { it.id })) }
    }

    /** Names and projects arrive after the initial list. Avoid a spinner, a reorder, or overwriting a manual rename. */
    private suspend fun refreshTitles(client: HermesApi, source: String?) {
        for (pause in listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L)) {
            delay(pause)
            val askedAt = ++clock
            val page = try {
                client.sessionListing(source)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return // Labels are optional. Keep the current chat list on a network failure.
            }
            val labeled = page.sessions.associate { it.id to renamed(it, askedAt) }
            _sessions.update { state ->
                state.copy(items = state.items.map { chat ->
                    val match = labeled[chat.id]
                    if (match != null && !chat.local && chat.startedAt == match.startedAt && chat.preview == match.preview) {
                        val replace = chat.title.isNullOrBlank() || chat.generated
                        chat.copy(title = if (replace) match.title else chat.title,
                            generated = if (replace) match.generated else false, project = match.project)
                    } else chat
                })
            }
            if (!page.titlesPending) return
        }
    }

    /** A cached transcript must not bring a now-inaccessible chat back through either end of a link. */
    private fun hideArchivedChat(sessionId: String, error: String? = null) {
        sourceWindows.remove(sessionId)
        quoteRetries.remove(sessionId)
        conversations.forEach { (id, flow) ->
            flow.update { current ->
                if (id == sessionId && !current.isBusy) return@update current.copy(messages = emptyList(), loaded = false, loadError = error)
                val messages = current.messages.map { message ->
                    val hidden = message.quote?.sessionId == sessionId
                    if (hidden && quoteRetries[id]?.userId == message.id) quoteRetries.remove(id)
                    if (!hidden && message.linkedChats.none { it.sessionId == sessionId }) message
                    else message.copy(
                        quote = message.quote.takeUnless { hidden },
                        quoteHidden = hidden || message.quoteHidden,
                        linkedChats = message.linkedChats.filterNot { it.sessionId == sessionId },
                    )
                }
                current.copy(messages = messages)
            }
        }
    }

    fun deleteSession(sessionId: String, onDone: () -> Unit = {}) {
        if (_sessions.value.items.any { it.id == sessionId && it.mainChat }) return
        scope.launch {
            try {
                // Don't leave the agent working in a chat that no longer exists.
                turns[sessionId]?.let { turn ->
                    stop(sessionId)
                    turn.job?.cancel()
                }
                api.deleteSession(sessionId)
                turns.remove(sessionId)
                watches.remove(sessionId)?.job?.cancel()
                syncActivity()
                conversations.remove(sessionId)
                hideArchivedChat(sessionId)
                val cleared = store?.let { runCatching { it.write(sessionId, FollowUpQueue()) }.getOrDefault(false) } ?: true
                store?.let { runCatching { it.writeCards(sessionId, emptyMap()) } }
                if (cleared) store?.images(sessionId)?.let { photos -> scope.launch(Dispatchers.IO) { photos.clear() } }
                renames.remove(sessionId)
                _subjects.update { it - sessionId }
                _sessions.update { state -> state.copy(items = state.items.filterNot { it.id == sessionId }) }
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.userMessage(currentSettings().harness)
                _sessions.update { it.copy(error = message) }
            }
        }
    }

    /** [onRefused] runs when the server kept the old name, which the list then shows again. */
    fun renameSession(sessionId: String, title: String, onRefused: () -> Unit = {}) {
        val before = _sessions.value.items.firstOrNull { it.id == sessionId }
        if (before?.mainChat == true) return onRefused()
        val rename = Rename(title)
        renames[sessionId] = rename
        _sessions.update { state ->
            state.copy(items = state.items.map { if (it.id == sessionId) it.copy(title = title, generated = false) else it })
        }
        scope.launch {
            runCatching { api.updateSession(sessionId, title = title) }.onSuccess { rename.savedAt = ++clock }.onFailure { e ->
                if (e is CancellationException) throw e
                val message = e.userMessage(currentSettings().harness)
                // Only the last of several quick renames decides what the list shows.
                if (renames[sessionId] === rename) {
                    renames.remove(sessionId)
                    restore(before) { it.copy(title = before?.title, generated = before?.generated == true) }
                }
                _sessions.update { it.copy(error = message) }
                onRefused()
                refreshSessions()
            }
        }
    }

    /** A name the user just gave. A chat list asked for before the server saved it still has the old one. */
    private class Rename(val title: String) {
        var savedAt: Long? = null
    }

    private val renames = mutableMapOf<String, Rename>()
    /** Orders chat lists and renames; the device's time can jump. */
    private var clock = 0L

    private fun renamed(chat: SessionSummary, askedAt: Long): SessionSummary {
        val rename = renames[chat.id] ?: return chat
        if (rename.savedAt?.let { it < askedAt } == true) {
            renames.remove(chat.id)
            return chat
        }
        return chat.copy(title = rename.title, generated = false)
    }

    // ---- What a chat without a name is about -------------------------------------------------------

    private val _subjects = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Subjects found for chats that open with just a greeting, by session id; see [findSubject]. */
    val subjects: StateFlow<Map<String, String>> = _subjects.asStateFlow()
    /** How far a chat was when its start still said nothing. Booper counts runs, Hermes messages. */
    private val subjectChecks = mutableMapOf<String, Any>()
    private fun SessionSummary.progress() = Triple(messageCount, runCount, lastActive)
    private val lookingUp = mutableSetOf<String>()
    private val subjectRequests = Semaphore(3)
    private var startsUnreadable = false
    /** Chats whose first message is among the ones shown here. */
    private val whole = mutableSetOf<String>()

    /**
     * Looks up what [chat] is about when it opens with just a greeting. Rows and headers on screen ask for theirs, never
     * the entire list. Once found it stays, whatever the chat moves on to.
     */
    fun findSubject(chat: SessionSummary) {
        if (!chat.needsSubject || chat.local || startsUnreadable || chat.id in _subjects.value ||
            subjectChecks[chat.id] == chat.progress() || !lookingUp.add(chat.id)) return
        scope.launch {
            try {
                val rows = subjectRequests.withPermit {
                    if (startsUnreadable) return@launch
                    withContext(Dispatchers.IO) { api.sessionStart(chat.id, START_ROWS) }
                }
                if (rows == null) {
                    // An older server can't read from the start, and its whole transcript is too much for one name.
                    startsUnreadable = true
                    return@launch
                }
                val subject = withContext(Dispatchers.Default) { ChatSubject.of(HistoryMapper.map(rows)) }
                if (subject != null) keepSubject(chat.id, subject) else subjectChecks[chat.id] = chat.progress()
            } catch (e: CancellationException) {
                throw e
            } catch (e: HermesApi.HermesException) {
                if (e.status == 400) startsUnreadable = true
            } catch (_: Exception) {
                // The next time the row shows it tries again.
            } finally {
                lookingUp.remove(chat.id)
            }
        }
    }

    /** The chat on screen may just have said what it is about. */
    private fun noteSubject(sessionId: String) {
        if (sessionId !in whole || _sessions.value.items.firstOrNull { it.id == sessionId }?.needsSubject != true) return
        conversations[sessionId]?.value?.let { ChatSubject.of(it.messages) }?.let { keepSubject(sessionId, it) }
    }

    private fun keepSubject(sessionId: String, subject: String) {
        if (sessionId in _subjects.value) return
        _subjects.update { it + (sessionId to subject) }
        _sessions.update { state -> state.copy(items = state.items.map { if (it.id == sessionId) it.copy(subject = subject) else it }) }
    }

    /** Takes back a change the server refused. A refresh alone would keep it for a chat further down the list. */
    private fun restore(before: SessionSummary?, change: (SessionSummary) -> SessionSummary) =
        _sessions.update { state -> state.copy(items = listed(state.items.map { if (it.id == before?.id) change(it) else it })) }

    fun setPinned(sessionId: String, pinned: Boolean) {
        val before = _sessions.value.items.firstOrNull { it.id == sessionId }
        if (before?.mainChat == true) return
        _sessions.update { state ->
            state.copy(
                items = listed(state.items.map { if (it.id == sessionId) it.copy(pinned = pinned) else it }),
            )
        }
        scope.launch {
            runCatching { api.updateSession(sessionId, pinned = pinned) }.onFailure { e ->
                if (e is CancellationException) throw e
                restore(before) { it.copy(pinned = before?.pinned == true) }
                refreshSessions()
            }
        }
    }

    /** The phone MCP server resolves an opaque reference only during its originating turn. */
    fun widgetSession(reference: String, server: HermesApi.ServerConfig): String? =
        turns.values.singleOrNull { !it.stopRequested && it.widgetTarget == (reference to server) }?.sessionId

    // ---- Turn execution -------------------------------------------------------------------------

    private suspend fun runTurn(turn: Turn) {
        val sessionId = turn.sessionId
        try {
            try {
                val settings = currentSettings()
                val live = turn.live
                if (live != null && !live.current(settings)) return
                val secret = turn.secret
                if (secret != null) {
                    invalidateStaleFeatures(settings)
                    check(secret.account == settings.server.placementAccount() &&
                        HermesApi.allowsSecrets(settings, allowDebugSecretLoopback) && _sessions.value.secretAttachments)
                }
                turn.client = api.forServer(settings.server)
                // A saved queue can outlive a server upgrade or rollback. An older endpoint would silently
                // ignore the quote and send a different question.
                if (turn.quote != null && turn.runId == null && !_sessions.value.messageReferences) {
                    discoverFeatures()
                    discovery?.join()
                    check(_sessions.value.messageReferences) { "This server cannot send a reply with its original message." }
                }
                turn.keepsPhotoRuns = turn.batch != null && settings.harness == Harness.Booper
                if (conversations[sessionId]?.value?.isNew == true) {
                    // A stored name counts as the user's own, and nothing would ever improve on it.
                    turn.client.createSession(sessionId, requireFresh = live != null || secret != null)
                    conversations[sessionId]?.update { it.copy(isNew = false) }
                }
                // A retried review asks the way it asked before.
                val model = turn.review?.model ?: settings.modelFor(profileOf(sessionId))
                val rich = turn.review?.richReplies ?: settings.richReplies
                val reference = if (turn.retry != null) turn.retry.widgetReference
                else if (turn.origin.device == TurnOrigin.Device.Phone && settings.phoneControl &&
                    turn.review == null && turn.runId == null && turn.batch?.body == null) UUID.randomUUID().toString() else null
                turn.widgetTarget = reference?.let { it to settings.server }
                // Rejoining a run sends nothing. Reviews and retries use their own fixed request.
                val cards = if (turn.runId == null && turn.review == null && turn.retry == null && turn.batch?.body == null)
                    conversations[sessionId]?.value?.savedCards()?.values.orEmpty() else emptyList()
                val instructions = TurnInstructions.build(turn.origin, settings.phoneControl, rich, settings.speechLanguage, reference, cards)
                suspend fun requestInstructions(): String {
                    val base = withSkills(instructions, turn.text)
                    val replay = turn.replay ?: return base
                    val current = currentSettings()
                    check(device == TurnOrigin.Device.Desktop && settings.server == replay.server &&
                        current.server == replay.server && current.harness == Harness.Booper &&
                        !turn.stopRequested && turns[sessionId] === turn && replay.share()) { "Screen replay unavailable" }
                    return base + "\n\n" + replay.instructions
                }
                // Before a receipt the POST may already have succeeded. Keep the key and exact request for Retry,
                // even if model settings or the per-turn widget reference change in the meantime.
                suspend fun quotedRequest(): QuoteRetry {
                    val request = turn.retry?.copy(userId = turn.userMessageId) ?: run {
                        val prompt = requestInstructions()
                        val body = if (turn.images.isEmpty()) api.runBody(sessionId, turn.input, model, prompt, turn.quote)
                            else api.chatBody(multimodalMessage(turn.input, turn.images), model, prompt, turn.quote)
                        QuoteRetry(turn.userMessageId, "reply-" + UUID.randomUUID(), body, reference)
                    }
                    if (turn.replay == null) quoteRetries[sessionId] = request
                    return request
                }
                val events: Flow<AgentEvent> = if (turn.images.isEmpty()) {
                    val flow = conversations.getValue(sessionId)
                    val runId = turn.runId ?: when {
                        secret != null -> {
                            val body = turn.client.runBody(sessionId, turn.input, model, requestInstructions(), turn.quote)
                            val current = currentSettings()
                            invalidateStaleFeatures(current)
                            check(!turn.stopRequested && turns[sessionId] === turn && _sessions.value.secretAttachments &&
                                current.server == settings.server && current.harness == Harness.Booper)
                            turn.client.admitSecretRun(body, secret.take(), allowDebugSecretLoopback)
                        }
                        live != null -> {
                            // Send only the approved brief. Never resolve $skill tags from quoted context.
                            if (!live.current(currentSettings()) || turn.stopRequested || turns[sessionId] !== turn) return
                            val body = api.runBody(sessionId, turn.input, model, instructions)
                            live.posting = true
                            turn.client.admitRun(body, live.key, oneShot = true).runId
                        }
                        turn.review != null -> admitReview(turn, model, rich, settings)
                        turn.batch != null -> {
                            val body = turn.batch.body ?: api.runBody(sessionId, turn.input, model, withSkills(instructions, turn.text), turn.quote)
                            save(flow, flow.value.followUps.copy(admitting = turn.batch.copy(body = body)))
                            turn.client.admitRun(body, turn.batch.idempotencyKey).runId
                        }
                        turn.quote != null -> quotedRequest().let { turn.client.admitRun(it.body, it.key, oneShot = true).runId }
                        else -> turn.client.startRun(sessionId, turn.input, model, requestInstructions())
                    }
                    if (!recordAdmission(turn, runId)) return
                    turn.client.runEvents(runId)
                } else if (live != null) {
                    val message = multimodalMessage(turn.input, turn.images)
                    if (!live.current(currentSettings()) || turn.stopRequested || turns[sessionId] !== turn) return
                    live.posting = true
                    turn.client.sessionChatStream(sessionId, message, model, instructions, liveKey = live.key)
                } else if (turn.batch != null) {
                    // A retry sends the same request under the same key. The queue keeps it without the photos.
                    val flow = conversations.getValue(sessionId)
                    val body = turn.batch.body ?: api.chatBody(JsonPrimitive(turn.input), model, withSkills(instructions, turn.text), turn.quote)
                    save(flow, flow.value.followUps.copy(admitting = turn.batch.copy(body = body)))
                    turn.client.sessionChatStream(sessionId, JsonObject(body + ("message" to multimodalMessage(turn.input, turn.images))), turn.batch.idempotencyKey)
                } else if (turn.quote != null) {
                    val request = quotedRequest()
                    turn.client.sessionChatStream(sessionId, request.body, request.key)
                } else {
                    turn.client.sessionChatStream(sessionId, multimodalMessage(turn.input, turn.images), model, requestInstructions())
                }
                var confirmEdits = rich && !turn.origin.spoken && cards.any { it.edit != null }
                var sawTerminal = false
                events.takeWhile { event ->
                    if (turn.batch != null && !turn.admitted) {
                        // The first event of a photo turn is its receipt. Booper must confirm a matching run before photos are released.
                        if (turn.keepsPhotoRuns) {
                            if (event !is AgentEvent.Failed) {
                                if (event !is AgentEvent.RunStarted || event.runId.isNullOrBlank() || event.sessionId != sessionId) {
                                    throw IOException("Unexpected queued image receipt")
                                }
                                if (!recordAdmission(turn, event.runId)) {
                                    sawTerminal = true
                                    return@takeWhile false
                                }
                            }
                        } else if (event !is AgentEvent.Failed) {
                            val run = (event as? AgentEvent.RunStarted)?.runId
                            if (!run.isNullOrBlank()) recordAdmission(turn, run)
                            else {
                                turn.admitted = true
                                conversations[sessionId]?.let { save(it, it.value.followUps.copy(admitting = null)) }
                            }
                        }
                    }
                    if ((live != null || (turn.quote != null && turn.batch == null)) && turn.runId == null) {
                        // Booper admits a photo on the opening SSE frame, never on HTTP 200 alone.
                        if (event !is AgentEvent.RunStarted || event.runId.isNullOrBlank() || event.sessionId != sessionId) {
                            throw IOException("Unexpected image receipt")
                        }
                        turn.keepsPhotoRuns = true
                        if (!recordAdmission(turn, event.runId)) {
                            sawTerminal = true
                            return@takeWhile false
                        }
                    }
                    if (turn.batch == null && live == null && settings.harness == Harness.Booper && turn.runId == null &&
                        event is AgentEvent.RunStarted && !event.runId.isNullOrBlank() &&
                        (event.sessionId == null || event.sessionId == sessionId)) {
                        turn.keepsPhotoRuns = true
                        if (!recordAdmission(turn, event.runId)) {
                            sawTerminal = true
                            return@takeWhile false
                        }
                    }
                    // A rejected request never saw the text. Keep any edits made while waiting for the first event.
                    if (confirmEdits && turns[sessionId] === turn && event !is AgentEvent.Failed &&
                        event !is AgentEvent.StreamClosed && (event !is AgentEvent.Finished || event.outcome == RunOutcome.Completed)) {
                        confirmEdits = false
                        val now = cardChoices(sessionId)
                        val seen = SavedCards.told(cards, now)
                        if (seen.isNotEmpty()) writeCards(sessionId, now + seen)
                    }
                    if (!turn.usesRuns && event is AgentEvent.RunStarted && event.runId != null) turn.runId = event.runId
                    if (event is AgentEvent.Finished || event is AgentEvent.Failed) sawTerminal = true
                    val safe = if (!turn.secretRun) event else when (event) {
                        is AgentEvent.Failed -> AgentEvent.Failed(HermesApi.SECRET_UNCONFIRMED)
                        is AgentEvent.Finished -> if (event.outcome == RunOutcome.Completed) event
                            else AgentEvent.Finished(event.outcome, null, null)
                        else -> event
                    }
                    updateMessage(sessionId, turn.messageId) { TurnReducer.apply(it, safe, System.currentTimeMillis()) }
                    !sawTerminal
                }.collect {}
                if (!sawTerminal) recoverRun(turn, IOException("The connection to ${settings.harness} closed early."))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (turn.quote != null && e is HermesApi.HermesException && e.code == "quote_unavailable") {
                    turn.quoteUnavailable = true
                    quoteRetries.remove(sessionId)
                    updateMessage(sessionId, turn.userMessageId) { it.copy(quote = null, quoteHidden = true) }
                }
                recoverRun(turn, e)
            }
        } finally {
            if (turn.runId == null) turn.replay?.revoke()
            if (turns[sessionId] !== turn) return
            // Anything still streaming here ended abnormally; never report it as a success.
            val cancelled = !currentCoroutineContext().isActive
            updateMessage(sessionId, turn.messageId) { message ->
                when {
                    !message.isStreaming -> message
                    cancelled -> TurnReducer.finish(message, RunOutcome.Cancelled, null, null, System.currentTimeMillis())
                    else -> TurnReducer.finish(message, RunOutcome.Failed, null, "The run ended without a result.", System.currentTimeMillis())
                }
            }
            if (turns[sessionId] === turn) {
                turns.remove(sessionId)
                conversations[sessionId]?.update { it.copy(activeRunId = null) }
            }
            syncActivity()
            val message = conversations[sessionId]?.value?.messages?.firstOrNull { it.id == turn.messageId }
            // Only files listed under this chat show in it, so only those count.
            val files = message?.attachments.orEmpty().filter { it.sessionId == sessionId }.map { it.name }
            if (message != null && message.state == MessageState.Done && (message.text.isNotBlank() || files.isNotEmpty())) {
                val tools = message.steps.filter { it.kind == StepKind.Tool }.map { it.title }
                val completed = CompletedTurn(sessionId, turn.messageId, message.text, idCounter.incrementAndGet(), tools, files, turn.runId)
                _completedTurns.value = completed
                _completedTurnEvents.tryEmit(completed)
            } else if (message != null && message.state == MessageState.Failed && turn.runId != null && !cancelled) {
                _failedTurnEvents.tryEmit(FailedTurn(sessionId, turn.messageId, message.error ?: "The run did not finish.", turn.runId))
            }
            refreshSessions()
            // A turn that sent work to the background, or ran while earlier work was out, may have
            // results coming; the transcript says which.
            val delegated = message?.steps.orEmpty().any { it.kind == StepKind.Subagent || (it.kind == StepKind.Tool && "delegate" in it.title) }
            val references = _sessions.value.messageReferences || turn.quote != null
            if (!cancelled && (delegated || watches.containsKey(sessionId) || (references && message?.state == MessageState.Done))) {
                scope.launch { refreshAfterTurn(sessionId) }
            }
            val flow = conversations[sessionId] ?: return
            val queue = flow.value.followUps
            if (turn.batch != null && !turn.admitted && turn.quoteUnavailable) {
                // A definitive refusal is safe to remove from the persisted queue. Keep the error and user's text.
                save(flow, queue.copy(admitting = null, stopped = true))
            } else if ((turn.live != null || turn.batch != null) && !turn.admitted) {
                flow.update { c -> c.copy(messages = c.messages.filterNot { it.id == turn.userMessageId || it.id == turn.messageId }) }
                when {
                    // A normal follow-up batch retains its original keyed retry control.
                    turn.batch != null -> save(flow, queue.copy(stopped = true), FollowUpNotice.AdmissionFailed)
                    // A creation conflict must never leave a writable new draft with the occupied id.
                    flow.value.isNew -> {
                        conversations.remove(sessionId)
                        _sessions.update { state -> state.copy(items = state.items.filterNot { it.local && it.id == sessionId }) }
                    }
                    // A Live POST can only be reconciled by reading, never by submitting it again.
                    !cancelled && turn.live?.posting == true -> sync(sessionId)
                }
            } else {
                val completed = !cancelled && message?.state == MessageState.Done && !turn.stopRequested
                save(flow, queue.copy(stopped = !completed, runId = if (queue.unresolved) turn.runId else null, secretRun = false))
                if (!cancelled && !queue.isEmpty && (completed || queue.unresolved)) scope.launch { settle(flow, turn.client) }
            }
        }
    }

    private fun recordAdmission(turn: Turn, runId: String): Boolean {
        turn.runId = runId
        turn.admitted = true
        if (turns[turn.sessionId] !== turn) return false
        quoteRetries.remove(turn.sessionId)
        turn.quote?.sessionId?.takeIf { it != turn.sessionId }?.let(::sync)
        val flow = conversations.getValue(turn.sessionId)
        save(flow, flow.value.followUps.copy(runId = runId, admitting = null, stopped = turn.stopRequested, secretRun = turn.secretRun))
        flow.update { it.copy(activeRunId = runId) }
        turn.live?.receipt?.complete(LiveDelivery.Accepted)
        if (turn.stopRequested) {
            sendStop(turn)
            if (turn.live != null) {
                updateMessage(turn.sessionId, turn.messageId) {
                    TurnReducer.finish(it, RunOutcome.Cancelled, null, null, System.currentTimeMillis())
                }
                return false
            }
        }
        return true
    }

    /**
     * [instructions] plus the hint that makes the agent load the skills [text] tags; the message itself
     * keeps its `$` tags as typed. The hint changes from message to message, so it goes last and the
     * parts before it stay the same for the provider's prompt cache.
     */
    private suspend fun withSkills(instructions: String, text: String): String {
        if ('$' !in text) return instructions
        val hint = SkillTags.instructions(SkillTags.find(text, skills())) ?: return instructions
        return instructions + "\n\n" + hint
    }

    /** Hermes may still be saving the turn when its run ends; give it a moment before comparing. */
    private suspend fun refreshAfterTurn(sessionId: String) {
        for (pause in AFTER_TURN_PAUSES) {
            delay(pause)
            val rows = try {
                api.sessionMessages(sessionId).messages
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (show(sessionId, rows, afterTurn = true) == Shown.Replaced) return
        }
    }

    // ---- Background work ------------------------------------------------------------------------

    /**
     * Announces results for watched work in [rows], and starts watching work [rows] shows is still out.
     * Right after a turn of this app ([afterTurn]), the work that turn sent off counts as watched even
     * when its result is already in, so a result that beat this refresh is announced too. Results
     * already in a chat when it loads are not.
     */
    private suspend fun track(sessionId: String, rows: List<HermesMessage>, afterTurn: Boolean = false) {
        if (conversations[sessionId] == null) return
        val server = currentSettings().serverUrl
        if (afterTurn) {
            val question = rows.indexOfLast { it.role == "user" && it.displayKind != "hidden" && !BackgroundWork.isDelivery(it) }
            val started = rows.drop(question + 1).flatMap(BackgroundWork::dispatchedIds)
            if (started.isNotEmpty()) watches.getOrPut(sessionId) { Watch(sessionId) }.pending += started
        }
        announce(sessionId, rows, server)
        val since = System.currentTimeMillis() / 1000.0 - DISCOVERY_WINDOW_S
        val outstanding = BackgroundWork.outstanding(rows, since)
        val watch = if (outstanding.isEmpty()) watches[sessionId] else watches.getOrPut(sessionId) { Watch(sessionId) }
        watch ?: return
        watch.pending += outstanding
        forgetShown(watch)
        syncActivity()
        if (watch.pending.isEmpty() && watch.unshown.isEmpty()) {
            if (watch.job?.isActive != true) watches.remove(sessionId)
            return
        }
        watch.until = System.currentTimeMillis() + WATCH_MS
        if (watch.job?.isActive != true) watch.job = scope.launch { poll(watch) }
    }

    /**
     * Rows before [latest], Hermes' latest page, while they still fall in [DISCOVERY_WINDOW_S]: work a
     * long chat started further back may still be out after a restart. Empty when the chat fits in
     * one page or the server can't page back.
     */
    private suspend fun earlierRows(sessionId: String, latest: List<HermesMessage>): List<HermesMessage> {
        val since = System.currentTimeMillis() / 1000.0 - DISCOVERY_WINDOW_S
        val earlier = mutableListOf<HermesMessage>()
        var page = latest
        repeat(MAX_EARLIER_PAGES) {
            val oldest = page.firstOrNull()?.timestamp
            if (page.size < PAGE_ROWS || oldest == null || oldest < since) return earlier
            page = try {
                api.sessionRowsBefore(sessionId, offset = latest.size + earlier.size, limit = PAGE_ROWS) ?: return earlier
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return earlier
            }
            earlier.addAll(0, page)
        }
        return earlier
    }

    /** Drops results the chat now shows from [Watch.unshown]; a chat that isn't loaded shows them when it loads. */
    private fun forgetShown(watch: Watch) {
        val conversation = conversations[watch.sessionId]?.value
        if (conversation == null || !conversation.loaded) {
            watch.unshown.clear()
            return
        }
        watch.unshown -= conversation.messages.mapNotNullTo(mutableSetOf()) { it.background?.key }
    }

    /** Returns true when [rows] held a result for watched work that nobody announced yet. */
    private fun announce(sessionId: String, rows: List<HermesMessage>, server: String): Boolean {
        val watch = watches[sessionId] ?: return false
        var arrived = false
        rows.forEachIndexed { index, row ->
            if (!BackgroundWork.isDelivery(row)) return@forEachIndexed
            val result = BackgroundWork.parse(row)
            val id = result.delegationId ?: return@forEachIndexed
            if (id !in watch.pending) return@forEachIndexed
            if (!result.interim) {
                watch.pending -= id
                syncActivity()
            }
            // Delegation ids are unique per Hermes profile, and the server URL includes the profile.
            // The session id isn't stable: compression moves a chat to a new one.
            val key = "$server|${result.key}"
            if (announced.add(key)) {
                arrived = true
                watch.unshown += result.key
                _backgroundResults.tryEmit(BackgroundArrival(sessionId, row.id?.let { "h_$it" } ?: "h_$index", result, key))
            }
        }
        return arrived
    }

    private suspend fun poll(watch: Watch) {
        var round = 0
        try {
            var retries = 0
            while ((watch.pending.isNotEmpty() || watch.unshown.isNotEmpty()) && System.currentTimeMillis() < watch.until) {
                // A result that came in is shown right away; waiting applies to work still out, and to
                // a result that didn't show on the last try.
                if (watch.unshown.isEmpty()) delay(watchPauses[minOf(round++, watchPauses.lastIndex)])
                else if (retries > 0) delay(watchPauses[minOf(retries - 1, watchPauses.lastIndex)])
                val conversation = conversations[watch.sessionId]?.value ?: return
                // A running turn ends with a refresh of its own.
                if (conversation.isBusy) {
                    retries = 1
                    continue
                }
                try {
                    if (watch.unshown.isNotEmpty()) {
                        // The whole transcript, since a tail can't replace the chat.
                        show(watch.sessionId, api.sessionMessages(watch.sessionId).messages)
                        forgetShown(watch)
                        retries = if (watch.unshown.isEmpty()) 0 else retries + 1
                    } else {
                        announce(watch.sessionId, api.sessionTail(watch.sessionId, TAIL_ROWS).messages, currentSettings().serverUrl)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: HermesApi.HermesException) {
                    if (e.status in setOf(401, 403, 404)) return
                    retries++
                } catch (_: Exception) {
                    retries++
                }
            }
        } finally {
            if (watches[watch.sessionId] === watch) watches.remove(watch.sessionId)
            syncActivity()
        }
    }

    /** The stream broke. A Runs turn keeps going on the server, so poll it until it ends. */
    private suspend fun recoverRun(turn: Turn, cause: Exception) {
        val runId = turn.runId
        val authFailure = cause is HermesApi.HermesException && cause.status in setOf(401, 403)
        if (!turn.usesRuns || runId == null || authFailure) {
            fail(turn, if (turn.secretRun) HermesApi.SECRET_UNCONFIRMED else cause.userMessage(currentSettings().harness))
            return
        }
        updateMessage(turn.sessionId, turn.messageId) { it.copy(reconnecting = true) }
        var failures = 0
        val deadline = System.currentTimeMillis() + 60 * 60 * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(if (failures == 0) 1_500 else 4_000)
            val status = try {
                turn.client.runStatus(runId).also {
                    check(it.sessionId == null || it.sessionId == turn.sessionId)
                    failures = 0
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                if (e is HermesApi.HermesException && e.status == 404) {
                    // The status record expired; the transcript is the source of truth now.
                    reloadAfterRecovery(turn)
                    return
                }
                continue
            }
            if (status.approval != null) updateMessage(turn.sessionId, turn.messageId) { it.withApproval(status.approval, System.currentTimeMillis()) }
            if (status.isTerminal) {
                updateMessage(turn.sessionId, turn.messageId) {
                    if (turn.secretRun && status.outcome != RunOutcome.Completed)
                        TurnReducer.finish(it, status.outcome, null, null, System.currentTimeMillis())
                    else TurnReducer.finish(it.copy(attachments = status.attachments.ifEmpty { it.attachments }), status.outcome, status.output, status.error, System.currentTimeMillis())
                }
                return
            }
        }
        fail(turn, if (turn.secretRun) HermesApi.SECRET_UNCONFIRMED else cause.userMessage(currentSettings().harness))
    }

    /**
     * Takes this turn's answer from the transcript: the first reply after this turn's own question. A scheduled task's
     * result that landed meanwhile answers nothing.
     */
    private suspend fun reloadAfterRecovery(turn: Turn) {
        val history = runCatching { HistoryMapper.map(turn.client.sessionMessages(turn.sessionId).messages) }.getOrNull()
        val question = history?.indexOfLast {
            it.role == Role.User && it.text.trim() == turn.text.trim() && !it.quoteHidden &&
                (it.quote?.matches(turn.quote) ?: (turn.quote == null))
        } ?: -1
        val answer = if (question >= 0) {
            history!!.drop(question + 1).takeWhile { it.role != Role.User }.firstOrNull {
                it.role == Role.Assistant && it.scheduled == null && (it.text.isNotBlank() || it.attachments.isNotEmpty())
            }
        } else null
        if (answer != null) {
            updateMessage(turn.sessionId, turn.messageId) {
                TurnReducer.finish(it.copy(steps = answer.steps.ifEmpty { it.steps }, attachments = answer.attachments,
                    serverId = answer.serverId, linkedChats = answer.linkedChats), RunOutcome.Completed, answer.text, null, System.currentTimeMillis())
            }
        } else {
            fail(turn, "Lost track of this run. Reopen the chat to see whether ${currentSettings().harness} finished it.")
        }
    }

    /** The idempotency key for reviewing [result], the same on every device. Hermes takes 1 to 255 visible ASCII characters. */
    private fun reviewKey(result: UiMessage): String =
        ("dudan-review-" + result.background?.key.orEmpty().map { if (it.code in 33..126) it else '_' }.joinToString("")).take(240)

    /**
     * Starts a review run under the turn's key, with [model] and [rich] as that key was first sent. When
     * Hermes replays a run under that key which ended without finishing, the earlier attempt really
     * failed, so this one starts afresh under the next key, with the current [settings]. A run that is
     * still going or finished is joined instead. The request is recorded before it goes out, so a
     * retry after a lost answer asks the same way.
     */
    private suspend fun admitReview(turn: Turn, model: ModelChoice, rich: Boolean, settings: AppSettings): String {
        val key = turn.review!!.key
        remember(turn, ReviewRequest(key, model, rich))
        val admission = api.admitRun(turn.sessionId, turn.input, model, reviewInstructions(turn, rich), key)
        if (!admission.replayed || admission.status !in setOf("failed", "cancelled", "interrupted")) return admission.runId
        val next = ReviewRequest(
            key = key.substringBeforeLast('#') + "#" + ((key.substringAfterLast('#', "1").toIntOrNull() ?: 1) + 1),
            model = settings.modelFor(profileOf(turn.sessionId)),
            richReplies = settings.richReplies,
        )
        remember(turn, next)
        return api.admitRun(turn.sessionId, turn.input, next.model!!, reviewInstructions(turn, next.richReplies == true), next.key).runId
    }

    /**
     * A review's instructions leave out Phone control: that setting belongs to each phone, and another
     * dudan reviewing the same result has to send the same request to join the run.
     */
    private fun reviewInstructions(turn: Turn, rich: Boolean) = TurnInstructions.build(turn.origin, phoneControl = null, richReplies = rich)

    private fun remember(turn: Turn, request: ReviewRequest) {
        turn.review = request
        updateMessage(turn.sessionId, turn.userMessageId) { it.copy(review = request) }
    }

    private fun fail(turn: Turn, message: String) {
        updateMessage(turn.sessionId, turn.messageId) { TurnReducer.apply(it, AgentEvent.Failed(message), System.currentTimeMillis()) }
    }

    private fun multimodalMessage(text: String, images: List<PreparedImage>): JsonElement {
        if (images.isEmpty()) return JsonPrimitive(text)
        return buildJsonArray {
            if (text.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", text) })
            images.forEach { image ->
                add(buildJsonObject {
                    put("type", "image_url")
                    put("image_url", buildJsonObject { put("url", image.dataUrl) })
                })
            }
        }
    }

    private fun addOptimisticSession(sessionId: String, text: String) {
        val now = System.currentTimeMillis() / 1000.0
        _sessions.update { state ->
            if (state.items.any { it.id == sessionId }) state
            else state.copy(
                items = listOf(SessionSummary(sessionId, null, text.ifBlank { "…" }, "api_server", now, now, false, 1, local = true)) + state.items,
            )
        }
    }

    /** Updates a message without recreating a conversation that was deleted or reset meanwhile. */
    private fun updateMessage(sessionId: String, messageId: String, transform: (UiMessage) -> UiMessage) {
        conversations[sessionId]?.update { conversation ->
            conversation.copy(messages = conversation.messages.map { if (it.id == messageId) transform(it) else it })
        }
    }

    private fun flowFor(sessionId: String) = conversations.getOrPut(sessionId) { MutableStateFlow(Conversation(sessionId)) }

    private fun nextLocalId() = "l_${idCounter.incrementAndGet()}"

    companion object {
        private const val CHAT_PREFIX = "dudan_"
        private const val ASSISTANT_PREFIX = "dudan_assist_"

        private fun newSessionId(profile: ModelProfile): String {
            val prefix = if (profile == ModelProfile.Assistant) ASSISTANT_PREFIX else CHAT_PREFIX
            return prefix + UUID.randomUUID().toString().replace("-", "").take(20)
        }

        /** How long after its last sign background work is polled for. */
        private const val WATCH_MS = 60 * 60 * 1000L
        /** Background work started longer ago than this isn't watched when a chat opens. */
        private const val DISCOVERY_WINDOW_S = 6 * 60 * 60.0
        /** Rows per poll; results land at the end of the transcript. */
        private const val TAIL_ROWS = 40
        /** Rows from the start of a chat that show what it is about. */
        private const val START_ROWS = 20
        /** Hermes' page size; the default read returns the latest page. */
        private const val PAGE_ROWS = 500
        private const val MAX_EARLIER_PAGES = 10
        private val AFTER_TURN_PAUSES = listOf(500L, 2_000L, 5_000L)

        /** Which default model a chat uses. Chats from other Hermes clients count as regular chats. */
        fun profileOf(sessionId: String): ModelProfile =
            // Existing Hermes sessions keep their IDs after the rename.
            if (sessionId.startsWith(ASSISTANT_PREFIX) || sessionId.startsWith("aight_assist_"))
                ModelProfile.Assistant else ModelProfile.Chats
    }
}

/** Two approval requests are the same when Hermes' request id matches, or, without ids, the run and command do. */
fun ApprovalRequest.sameRequest(other: ApprovalRequest): Boolean =
    if (requestId != null || other.requestId != null) requestId == other.requestId
    else runId == other.runId && command == other.command

fun Throwable.userMessage(harness: Harness): String = when (this) {
    is HermesApi.HermesException -> when {
        status == 401 || status == 403 -> "$harness rejected the API key ($status)."
        status == 404 -> message.ifBlank { "Not found on the $harness server." }
        code == "idempotency_key_conflict" -> "These results were already reviewed from another device."
        status == 429 -> "$harness is busy with too many runs. Try again in a moment."
        status == 0 -> message
        else -> "$harness error $status: $message"
    }
    is java.net.UnknownHostException -> "Can't find the $harness server. Is Tailscale connected?"
    is java.net.ConnectException -> "Can't reach the $harness server. Is the API server running?"
    is java.net.SocketTimeoutException -> "The $harness server stopped responding."
    else -> message ?: toString()
}
