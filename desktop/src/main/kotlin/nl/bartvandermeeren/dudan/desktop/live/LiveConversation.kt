package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import nl.bartvandermeeren.dudan.desktop.liveText

data class ConversationState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val localOnly: Boolean = false,
    val sharing: Boolean = false,
    val shareCode: Int? = null,
    val preview: RecalledFrame? = null,
    val missed: Boolean = false,
    val notice: Notice? = null,
    val reply: String = "",
    val replyKind: ReplyKind = ReplyKind.Message,
    val replyId: Long = 0,
    val transcript: String = "",
    val pendingQuestion: String = "",
    val thinking: Int = 0,
    val receipt: String = "",
    val paused: Boolean = false,
    val clarkNotifications: List<LiveClarkNotification> = emptyList(),
    val activeRules: List<LiveRule> = emptyList(),
) {
    enum class ReplyKind { Message, Question, Completed }
    enum class Notice { Funding, Quota, Connection, Protected, SystemPanel, ShareFirst, Routing, Handoff, Helper }
}

private val focusPrefix = Regex(
    """(?i)^dudan[,\s]+(?:open|focus|switch to|ga naar|schakel over naar)\s+([\p{L}\d]{3,30})(?=[,.\s]|$)""",
)
private val bareFocusClause = Regex(
    """(?i)^(?:(?:dudan|hey\s+dudan)[,\s]+)?(?:open|focus|switch to|ga naar|wissel naar|schakel over naar)\s+([\p{L}\d][\p{L}\d ._-]{1,36})$""",
)
private val continuation = Regex("""(?i)^[,.;:\s]*(?:(?:and|en)\s+(?:then|dan|also|ook)\s+|(?:and|en|daarna|then)\s+)""")
private val redirectPrefix = Regex("""(?i)^(?:actually|instead|no(?:[,.:!\s]+wait)?|nee(?:[,.:!\s]+(?:toch|wacht(?: even)?))?|toch|laat maar)[,.:!\s]+""")
private val spokenBoundary = Regex("""[.,;!?]\s+""")
private val holdTask = Regex("""(?i)^(?:(?:hey )?dudan[,.:!\s]+)?(?:(?:no[,.:!\s]+)?(?:hold on|wait)|never mind|nevermind|(?:nee[,.:!\s]+)?wacht(?: even)?|laat maar)[.!]?$""")
internal fun isConversationHold(text: String): Boolean = holdTask.matches(text.trim())
private val approvalResponse = Regex("""(?i)(?:(?:yes|ja)[,\s]+)?(?:approve|bevestig)[,\s]+(.+?)[.!]?""")
private val spokenSeparators = Regex("""[,\s]+""")

/** Speech can render the same four digits as "4821", "4, 8, 2, 1" or "vier acht twee één". */
internal fun spokenApprovalCode(text: String): Int? {
    val spoken = approvalResponse.matchEntire(text)?.groupValues?.get(1) ?: return null
    val digits = buildString {
        for (part in spoken.lowercase().split(spokenSeparators)) {
            when {
                part == "zero" || part == "nul" -> append('0')
                part.isNotEmpty() && part.all { it in '0'..'9' } -> append(part)
                else -> append(countWords[part]?.takeIf { it <= 9 } ?: return null)
            }
        }
    }
    return digits.takeIf { it.length == 4 }?.toInt()
}

private val shareResponseWithCode = Regex("""(?i)(?:share screen|deel scherm|scherm delen)[,\s]+(\d(?:\s*\d){3})[.!]?""")
private val codeResponsePrefix = Regex(
    """(?i)^(?:(?:yes|ja)[,\s]+)?(?:approve|bevestig|share screen|deel scherm|scherm delen)[,\s]+[\p{L}\d]""",
)
private val shareResponseBare = Regex("""(?i)^(?:(?:dudan|hey\s+dudan)[,\s]+)?(?:share screen|start sharing|share my screen|deel scherm|deel mijn scherm|scherm delen)[.!]?$""")
private val stopSharingPhrase = Regex("""(?i)^(?:(?:dudan|hey\s+dudan)[,\s]+)?(?:stop sharing|stop screen sharing|hide screen|delen stoppen|stop scherm delen|stop met delen)[.!]?$""")
private val whatChangedPhrase = Regex(
    """(?i)\b(?:what(?:'s| has)? changed|anything changed|wat is er veranderd|is er iets veranderd|wat veranderde)\b""",
)
private val windowSecondsPhrase = Regex("""(?i)\b(\d{1,3})\s*(?:seconds?|sec|seconden?)\b""")
private val secondsAgoPhrase = Regex("""(?i)\b(\d{1,3})\s*(?:seconds? ago|seconden geleden)\b""")
private val leadingSpokenTldTail = Regex(
    """(?i)^(?:\s*\.\s*|[,;:\s]+(?:punt|dot)\s+)(?:nl|com|org|net|io|dev|ai|eu|co|app|gg|tv|be|de|uk|gov|edu)(?=$|[\s.,!?;:])""",
)
private val leadingBareTldAfterDot = Regex(
    """(?i)^(?:nl|com|org|net|io|dev|ai|eu|co|app|gg|tv|be|de|uk|gov|edu)(?=$|[\s.,!?;:])""",
)
private val explicitDesktopAddress = Regex(
    """(?i)^(?:(?:hey|hé|hi|hoi|ok|oké|okay|actually|eigenlijk|please)[,.\s]+)*(?:dudan|type|typ|dictate|dicteer)\b""",
)
private const val PENDING_LEAD_ONSET_GAP_MS = 4_500L
private const val PENDING_RULE_LEAD_MAX_MS = 15_000L
private const val PENDING_CLARK_LEAD_MAX_MS = 20_000L

private val SAFE_EARLY_PRESS_CHORDS = setOf(
    "win+left", "win+right", "win+up", "win+down",
    "ctrl+tab", "ctrl+shift+tab", "ctrl+t",
    "ctrl+plus", "ctrl+minus", "ctrl+0",
    "pgdn", "pgup",
    "ctrl+home", "ctrl+end",
)

internal enum class LocalActionOutcome { Ready, WaitingForWindow, Failed }

/** Serialized on the desktop UI scope. The socket callback only posts events.
 * Decisions may overlap desktop work and one another. Only accepted steering supersedes work. */
internal class LiveConversation(
    private val scope: CoroutineScope,
    private val helper: LiveHelper,
    private val memory: LiveMemory,
    private val factory: (String, (SpeechEvent) -> Unit) -> RealtimeSpeech,
    private val gate: DecisionBackend,
    private val approvals: LiveApprovals,
    private val acting: () -> Boolean,
    private val release: () -> Unit,
    private val execute: (String, DecisionOutput) -> Unit,
    private val focus: suspend (HelperWindow, String) -> Unit,
    private val answer: suspend (String, String?) -> String,
    private val handoff: LiveHandoff? = null,
    internal val ruleEngine: LiveRuleEngine = LiveRuleEngine(),
    private val grammar: LocalCommandGrammar = LocalCommandGrammar(),
    private val budget: LiveTokenBudget? = null,
    private val onAudioLevel: (Float) -> Unit = { helper.overlayAudio(it) },
    private val executeLocal: (suspend (LocalActionResult, String) -> LocalActionOutcome)? = null,
    private val returnToWindow: (suspend (String) -> Boolean)? = null,
    private val onOverlaySync: (ConversationState) -> Unit = {},
    private val onPrewarm: () -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val controls: LiveControlsLookup? = null,
    private val research: LiveResearch? = null,
    private val trace: (String) -> Unit = {},
    private val resetCues: () -> Unit = {},
    private val stopCues: () -> Unit = {},
    private val localSpeech: (((SpeechEvent) -> Unit) -> RealtimeSpeech)? = null,
    private val debugTrace: LiveTrace? = null,
    private val answerCurrent: (suspend (String, HelperFrame) -> String)? = null,
) {
    private val codes = java.security.SecureRandom()
    private val mutable = MutableStateFlow(ConversationState())
    val state = mutable.asStateFlow()
    val active get() = state.value.active
    private var epoch = 0L
    @Volatile private var generation = 0L
    private var prefs: LivePrefs? = null
    private var client: RealtimeSpeech? = null
    private var watchdog: Job? = null
    private var notifJob: Job? = null
    private var replies: Job? = null
    private var autoShareOnReady = false
    private val recall = ScreenRecall()
    internal val visuals = LiveVisualObserver(
        helper, scope, recall,
        VisualObserverConfig(
            captureInitialSnapshot = true,
            streamMaxWidth = LIVE_FRAME_WIDTH,
            streamQuality = LIVE_FRAME_QUALITY,
        ),
    )
    private lateinit var routing: CompletableJob
    @Volatile private var connection = 0L
    private var orderOffset = 0L
    private var retriedAt: Long? = null
    private var sequence = 0L
    private var accepted = 0L
    private var currentRisk = ActionRisk.Safe
    private val unfinished = mutableMapOf<String, Utterance>()
    private val completed = mutableSetOf<String>()
    @Volatile private var cachedOpenWindows: List<String> = emptyList()
    private var lastObservedWindowKey: String = ""
    private var preparedBrowser = 0L
    private var pendingRuleLead: Pair<String, Long>? = null
    private var parsingRule: Job? = null
    private var pendingClarkLead: Pair<String, Long>? = null
    // Monotonic time of the last physical takeover, on the clock speech timing uses.
    private var takeoverAtMonoMs = 0L
    private var discardedThrough = -1L

    init {
        memory.bindScreenRecall(recall)
    }

    private class Utterance(
        val number: Long,
        val approval: LiveApproval?,
        val startedAtMs: Long,
        val span: TraceSpan?,
    ) {
        var omitSpeech = approval?.sendMessage == false
        var revision = 0
        var latest = ""
        var focusUncertain = false
        var waitingForWindow = false
        var localFocusHwnd: Long? = null
        var focused: String? = null
        var executedPrefix: String? = null
        var executedAction: LocalActionResult? = null
        var focusing: Job? = null
        // Spoken across a physical takeover. Only its complete final may act.
        var takenOver = false
        var committedEndMs = 0L
        // The item id owns this record. A probe that only looked up a window has
        // not sent input and should not suppress a sentence spoken across takeover.
        var earlyGeneration: Long? = null

        fun beginStep(generation: Long) {
            earlyGeneration = generation
            focusUncertain = true
        }
    }

    fun matches(value: LivePrefs) = prefs?.let {
        it.enabled == value.enabled && it.activationMode == value.activationMode &&
            it.chatGpt.subject == value.chatGpt.subject && it.chatGpt.hasDirectTokenSharing == value.chatGpt.hasDirectTokenSharing &&
            it.openAiApiKey == value.openAiApiKey &&
            it.microphoneDevice == value.microphoneDevice
    } == true

    fun start(value: LivePrefs, shareImmediately: Boolean = false) {
        if (active || !value.enabled || !helper.isRunning) return
        val id = ++epoch
        memory.clear()
        ruleEngine.clear()
        accepted = 0L
        sequence = 0L
        orderOffset = 0L
        takeoverAtMonoMs = 0L
        retriedAt = null
        trace("session.start")
        currentRisk = ActionRisk.Safe
        autoShareOnReady = shareImmediately
        lastObservedWindowKey = ""
        pendingRuleLead = null
        pendingClarkLead = null
        routing = SupervisorJob(scope.coroutineContext[Job])
        prefs = value
        mutable.value = ConversationState(
            active = true,
            paused = false,
            clarkNotifications = handoff?.notifications?.value.orEmpty(),
            activeRules = emptyList(),
        )
        startClarkNotificationObserver(id)
        onOverlaySync(state.value)
        watchdog = scope.launch {
            if (value.openAiApiKey.isBlank()) return@launch stop(ConversationState.Notice.Funding)
            var tick = 0
            var missedChecks = 0
            try {
                while (isActive && epoch == id) {
                    if (!helper.isRunning) return@launch stop(ConversationState.Notice.Protected)
                    val pulse = System.nanoTime()
                    val unlocked = helper.isDesktopUnlocked()
                    ensureActive()
                    debugTrace?.span()?.event("session.pulse", "helperMs" to (System.nanoTime() - pulse) / 1_000_000,
                        "connected" to state.value.connected, "paused" to state.value.paused, "acting" to acting(),
                        "unfinished" to unfinished.size, "unlocked" to unlocked)
                    when (unlocked) {
                        true -> missedChecks = 0
                        false -> return@launch stop(ConversationState.Notice.Protected)
                        null -> {
                            trace("helper.check-timeout")
                            if (++missedChecks >= 3) return@launch stop(ConversationState.Notice.Protected)
                            delay(300)
                            continue
                        }
                    }
                    state.value.preview?.let { if (!recall.contains(it)) dismissPreview() }
                    if (client == null) {
                        val socket = ++connection
                        val local = state.value.localOnly
                        trace(if (local) "speech.local" else "speech.connect")
                        val forward: (SpeechEvent) -> Unit = { event ->
                            val current = generation
                            val queued = System.nanoTime()
                            scope.launch {
                                if (id == epoch && socket == connection) {
                                    val stale = current != generation && event !is SpeechEvent.Error && event != SpeechEvent.Ready
                                    val waitMs = (System.nanoTime() - queued) / 1_000_000
                                    if (stale || waitMs >= 100) debugTrace?.span()?.event(
                                        "speech.dispatch", "waitMs" to waitMs, "stale" to stale,
                                    )
                                    if (!stale) receive(event)
                                    else if (event is SpeechEvent.Final && current > discardedThrough && !state.value.paused) {
                                        // Already queued on the controller when control changed.
                                        // Reconcile it like any other late final, including the notice.
                                        receive(event.copy(timing = event.timing.copy(
                                            emittedMs = event.timing.emittedMs.takeIf { it > 0 } ?: queued / 1_000_000,
                                        )))
                                    }
                                }
                            }
                        }
                        val speech = if (local) requireNotNull(localSpeech)(forward)
                            else factory(value.openAiApiKey.trim(), forward)
                        speech.setAudioLevelListener { level ->
                            if (socket != connection) return@setAudioLevelListener
                            if (epoch == id && active && !state.value.paused) {
                                onAudioLevel(level)
                            } else {
                                onAudioLevel(0f)
                            }
                        }
                        client = speech
                        speech.start()
                    } else if (state.value.connected) {
                        if (!state.value.paused && !state.value.localOnly) {
                            budget?.recordRealtimeAudioSeconds(1.0)
                        }
                        if (tick % 2 == 0) {
                            refreshContextAndKeywords()
                        }
                        tick++
                    }
                    delay(1000)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (epoch == id) stop(ConversationState.Notice.Connection)
            }
        }
    }

    private fun startClarkNotificationObserver(sessionEpoch: Long) {
        notifJob?.cancel()
        val delivery = handoff ?: return
        val events = SessionReplyEvents(state.value.clarkNotifications)
        notifJob = scope.launch {
            delivery.notifications.collect { list ->
                if (epoch != sessionEpoch || !active) return@collect
                for (item in list) {
                    memory.recordActiveThread(item.assignmentId, item.title)
                }
                val notifications = events.update(list, ruleEngine.event(LiveRuleKind.ClarkBehavior)) { fireRuleEvent(it) }
                mutable.update { it.copy(clarkNotifications = notifications) }
                onOverlaySync(state.value)
            }
        }
    }

    private suspend fun refreshContextAndKeywords() {
        if (!helper.isRunning || !state.value.connected) return
        val windows = if (!state.value.sharing) emptyList() else runCatching { helper.listWindows() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        val titles = windows.filter { it.focused && state.value.sharing }.map { it.process.removeSuffix(".exe") }.filter { it.isNotBlank() }
        cachedOpenWindows = titles
        val ruleTriggers = ruleEngine.voiceTriggerRules().map { it.trigger }
        client?.updateSessionKeywords(titles, ruleTriggers)
        if (state.value.sharing) {
            val focused = windows.firstOrNull { it.focused }
            if (focused != null) {
                val key = "${focused.hwnd}|${focused.title}"
                if (key != lastObservedWindowKey) {
                    lastObservedWindowKey = key
                    memory.recordLocation(focused.title, focused.process, focused.hwnd)
                }
                // The first UI Automation request can start the browser's accessibility
                // provider. Pay that cost while listening. Never reuse the observed field.
                if (focused.hwnd > 0 && focused.hwnd != preparedBrowser && focused.isResearchBrowser() &&
                    !state.value.paused && !state.value.localOnly && !acting() && "uia_focus" in helper.capabilities
                ) {
                    preparedBrowser = focused.hwnd
                    runCatching { helper.focusedUiElement(focused.hwnd) }
                        .onFailure { if (it is CancellationException) throw it }
                }
            } else {
                val obs = visuals.latestObservation()
                if (obs != null && obs.activeWindow.isNotBlank()) {
                    val key = "obs|${obs.activeWindow}|${obs.activeProcess}"
                    if (key != lastObservedWindowKey) {
                        lastObservedWindowKey = key
                        memory.recordLocation(obs.activeWindow, obs.activeProcess)
                    }
                }
            }
        }
    }

    fun setPaused(paused: Boolean) {
        if (!active || state.value.paused == paused) return
        debugTrace?.span()?.event("speech.pause", "paused" to paused)
        if (!paused && state.value.localOnly) {
            // Drop both queued decoder work and any audio captured during the pause.
            discardedThrough = generation++
            client?.discardPending()
        }
        if (paused) {
            resetCues()
            research?.discardPreview(null)
            client?.discardPending()
            onAudioLevel(0f)
            unfinished.values.forEach { it.focusing?.cancel() }
            unfinished.clear()
            pendingRuleLead = null
            pendingClarkLead = null
        }
        mutable.update { it.copy(paused = paused, transcript = if (paused) "" else it.transcript) }
        onOverlaySync(state.value)
    }

    fun commitSpeechNow() {
        if (!active || !state.value.connected || state.value.paused) return
        client?.commitNow()
    }

    /** Clears stale completed transcript text from the idle pill once no partial turn is in flight. */
    fun clearSettledTranscript() {
        if (unfinished.isEmpty() && state.value.transcript.isNotEmpty()) {
            mutable.update { it.copy(transcript = "") }
        }
    }

    fun removeRule(id: String) {
        if (ruleEngine.removeRule(id)) publishRules()
    }

    private fun publishRules() {
        val rules = ruleEngine.allRules()
        val running = ruleEngine.invocation
        if (running != null && rules.none { it === running }) {
            ruleEngine.invoked(null)
            if (acting() || state.value.pendingQuestion.isNotBlank()) {
                approvals.invalidate()
                memory.steer("cancel", "")
                mutable.update { it.copy(pendingQuestion = "", reply = "") }
                release()
            }
        }
        mutable.update { it.copy(activeRules = rules) }
        onOverlaySync(state.value)
        scope.launch { refreshContextAndKeywords() }
    }

    fun dismissClarkNotification(id: String) {
        handoff?.dismissNotification(id)
        mutable.update { it.copy(clarkNotifications = it.clarkNotifications.filterNot { n -> n.id == id }) }
        onOverlaySync(state.value)
    }

    private fun receive(event: SpeechEvent) {
        when (event) {
            SpeechEvent.Ready -> {
                trace("speech.ready")
                mutable.update { it.copy(connected = true, shareCode = codes.nextInt(9000) + 1000) }
                if (!state.value.localOnly) onPrewarm()
                if (autoShareOnReady && !state.value.sharing) {
                    share()
                } else {
                    onOverlaySync(state.value)
                }
                if (state.value.localOnly) reply(liveText(
                    "OpenAI limit reached. Listening for local commands.",
                    "OpenAI-limiet bereikt. Ik luister naar lokale opdrachten.",
                ))
                scope.launch { refreshContextAndKeywords() }
            }
            is SpeechEvent.Partial -> {
                if (state.value.paused) return
                reconcileClause(event.clauseUpdate)
                val provisional = event.clauseUpdate?.takeIf { it.state == SpeechClause.State.Provisional }?.text
                    ?: event.earlyActionableClause.takeIf { event.clauseUpdate == null }
                if (event.revision == 1 && event.timing.speechStartMs > 0) {
                    trace("speech.partial.${speechOrder(event.turnSeq)}.${event.timing.fromSpeechStartMs}")
                }
                speech(
                    raw = event.text,
                    final = false,
                    id = event.itemId,
                    clause = event.stableClause,
                    order = speechOrder(event.turnSeq),
                    revision = event.revision,
                    stable = event.stableText,
                    earlyActionableClause = provisional,
                    previewReady = provisional != null,
                    isLikelySensitive = event.isLikelySensitive,
                    timing = event.timing,
                    settling = event.isSettling,
                )
            }
            is SpeechEvent.Final -> {
                if (state.value.paused) return
                reconcileClause(event.clauseUpdate)
                with(event.timing) {
                    if (committedMs > 0) {
                        trace("speech.final.${speechOrder(event.turnSeq)}.${endpointWaitMs ?: 0}.${commitToEmitMs ?: 0}")
                    }
                }
                speech(event.text, true, event.itemId, order = speechOrder(event.turnSeq), timing = event.timing)
            }
            is SpeechEvent.Error -> {
                trace("speech.error." + event.failure.name)
                val now = nowMs()
                val quota = event.failure == SpeechFailure.Quota
                if (quota) {
                    if (localSpeech == null || prefs?.localSpeechCues != true || state.value.localOnly) {
                        return stop(ConversationState.Notice.Quota)
                    }
                    stopCues()
                    mutable.update { it.copy(localOnly = true) }
                } else if (state.value.localOnly || !event.failure.retryable ||
                    retriedAt?.let { now - it < 30_000 } == true
                ) {
                    return stop(ConversationState.Notice.Connection)
                }
                // Connection IDs and sequence numbers restart. Never replay pending audio
                // or cancel an accepted task when only the recognizer went away.
                retriedAt = now
                connection++
                orderOffset = sequence
                resetCues()
                research?.discardPreview(null)
                unfinished.values.forEach { it.focusing?.cancel() }
                unfinished.clear()
                completed.clear()
                pendingRuleLead = null
                pendingClarkLead = null
                mutable.update { it.copy(connected = false, transcript = "") }
                onAudioLevel(0f)
                val old = client
                client = null
                runCatching { old?.close() }
                trace("speech.reconnect")
                onOverlaySync(state.value)
            }
        }
    }

    private fun speechOrder(order: Long) = if (order > 0) order + orderOffset else 0L

    /**
     * Drops Dudan's pending work. A physical takeover keeps the sentence the user is still
     * saying: it is new input, and clearing the audio would turn its tail into a cut-off request.
     */
    fun invalidatePending(keepSpeech: Boolean = false, physicalEventMs: Long = 0L) {
        research?.dismiss()
        ruleEngine.invoked(null)
        // Mark kept speech before cancelling, so an early step cut off mid-dispatch stays uncertain.
        if (keepSpeech) {
            // Native timestamps use UTC. Compare audio on its monotonic clock,
            // excluding the delay in delivering the hook notification.
            val lag = if (physicalEventMs > 0) (System.currentTimeMillis() - physicalEventMs).coerceIn(0L, 5_000L) else 0L
            takeoverAtMonoMs = maxOf(takeoverAtMonoMs, System.nanoTime() / 1_000_000 - lag)
            unfinished.values.forEach { it.takenOver = true }
        }
        if (!keepSpeech) resetCues()
        controls?.clear()
        if (!keepSpeech) client?.discardPending()
        visuals.invalidateActions()
        generation++
        if (::routing.isInitialized) routing.cancelChildren()
        parsingRule = null
        unfinished.values.forEach { it.focusing?.cancel() }
        if (!keepSpeech) {
            discardedThrough = generation - 1
            unfinished.clear()
        }
        pendingRuleLead = null
        pendingClarkLead = null
        approvals.invalidate()
        memory.pause()
        mutable.update {
            it.copy(
                transcript = if (keepSpeech) it.transcript else "", thinking = 0, pendingQuestion = "",
                reply = if (it.replyKind == ConversationState.ReplyKind.Question) "" else it.reply,
            )
        }
    }

    private fun reconcileClause(update: SpeechClause?) {
        if (update?.state != SpeechClause.State.Retracted) return
        val turn = unfinished[update.itemId] ?: return
        turn.focusing?.cancel()
        turn.executedPrefix = null
        turn.focused = null
        research?.discardPreview(turn.number)
    }

    private fun launchRoute(thinking: Boolean = false, block: suspend CoroutineScope.() -> Unit) = scope.launch(routing + LiveTrace.context()) {
        val started = generation
        if (thinking) mutable.update { it.copy(thinking = it.thinking + 1) }
        try {
            block()
        } catch (cancel: CancellationException) {
            LiveTrace.current()?.event("route.cancelled", "kind" to cancel.javaClass.simpleName)
            throw cancel
        } catch (err: Exception) {
            LiveTrace.current()?.event("route.failed", "kind" to err.javaClass.simpleName)
            System.err.println("[LiveConversation.launchRoute] ${err::class.simpleName}: ${err.message}")
            ensureActive()
            notice(if (err is SystemPanelHidden) ConversationState.Notice.SystemPanel else ConversationState.Notice.Routing)
        } finally {
            if (thinking && generation == started) mutable.update { it.copy(thinking = it.thinking - 1) }
        }
    }

    internal fun speech(
        raw: String, final: Boolean, id: String = "", clause: String = "",
        order: Long = 0L, revision: Int = 0, stable: String = raw,
        earlyActionableClause: String? = null, isLikelySensitive: Boolean = false,
        timing: SpeechTiming = SpeechTiming.EMPTY, settling: Boolean = false,
        // A non-streaming source can supply a complete stable phrase. Realtime
        // revisions above must wait for the clause tracker's proposal.
        previewReady: Boolean = earlyActionableClause != null || stable.trim() == raw.trim(),
    ) {
        if (!state.value.connected) return
        if (id in completed) {
            debugTrace?.span(order.takeIf { it > 0 })?.event("speech.duplicate", "itemId" to id)
            return
        }
        val text = raw.trim()
        if (text.isEmpty()) {
            debugTrace?.span(unfinished[id]?.number ?: order.takeIf { it > 0 })?.event(
                "speech.cleared", "itemId" to id, "final" to final,
            )
            if (order == 0L || order >= sequence) mutable.update { it.copy(transcript = "") }
            if (id.isEmpty()) research?.discardPreview(null)
            else unfinished[id]?.let { research?.discardPreview(it.number) }
            // A capture reset has no item id. Its probes must never affect later work.
            if (id.isEmpty()) {
                unfinished.values.forEach { it.focusing?.cancel() }
                unfinished.clear()
            } else unfinished.remove(id)?.let { it.focusing?.cancel() }
            onOverlaySync(state.value)
            return
        }
        val turn = unfinished.getOrPut(id) {
            val number = if (order > 0) order else sequence + 1
            sequence = maxOf(sequence, number)
            trace("turn.$number.begin")
            Utterance(number, approvals.pending.value, nowMs(), debugTrace?.span(number))
        }
        turn.span?.let { span ->
            // A code can arrive in fragments. Keep the whole reply private even if
            // the approval expires before its final transcript or a later revision.
            if (approvals.pending.value?.sendMessage == false || codeResponsePrefix.containsMatchIn(text)) {
                turn.omitSpeech = true
            }
            span.event(
                if (final) "speech.final" else "speech.partial",
                "itemId" to id, "revision" to if (final) turn.revision else revision,
                "local" to state.value.localOnly, "settling" to settling,
                "redacted" to turn.omitSpeech, "text" to raw.takeUnless { turn.omitSpeech },
                "stable" to stable.takeUnless { final || turn.omitSpeech },
                "clause" to clause.takeUnless { final || turn.omitSpeech },
                "earlyClause" to earlyActionableClause.takeUnless { turn.omitSpeech },
                "speechStartMs" to timing.speechStartMs, "speechEndMs" to timing.speechEndMs,
                "committedMs" to timing.committedMs, "emittedMs" to timing.emittedMs,
                "fromSpeechStartMs" to timing.fromSpeechStartMs, "fromSpeechEndMs" to timing.fromSpeechEndMs,
                "endpointWaitMs" to timing.endpointWaitMs, "commitToEmitMs" to timing.commitToEmitMs,
            )
        }
        if (revision > 0 && revision <= turn.revision) {
            turn.span?.event("route.skipped", "reason" to "stale_revision")
            return
        }
        turn.revision = revision
        turn.latest = text
        // A commit can reach us on a partial before the final, and timing can
        // be absent on a later revision. An uncommitted pause is not the end.
        if (timing.speechStartMs in 1..takeoverAtMonoMs) turn.takenOver = true
        if (timing.committedMs > 0 && turn.committedEndMs == 0L) {
            turn.committedEndMs = timing.speechEndMs.takeIf { it > 0 } ?: timing.committedMs
        }
        // Probes and browser previews can start synchronously. Capture the same
        // immutable turn context when their jobs outlive this callback.
        LiveTrace.withSpan(turn.span.takeUnless { turn.omitSpeech }) {
            routeSpeech(turn, id, text, final, stable, clause, earlyActionableClause, isLikelySensitive, timing, previewReady)
        }
    }

    private fun skipped(reason: String) {
        LiveTrace.current()?.event("route.skipped", "reason" to reason)
    }

    private fun routeSpeech(
        turn: Utterance, id: String, text: String, final: Boolean, stable: String, clause: String,
        earlyActionableClause: String?, isLikelySensitive: Boolean, timing: SpeechTiming, previewReady: Boolean,
    ) {
        if (turn.number >= sequence) {
            val current = state.value
            if (current.transcript.isBlank() && current.reply.isBlank() && current.notice == null && turn.approval == null) {
                current.clarkNotifications.firstOrNull()?.let { dismissClarkNotification(it.id) }
            }
            mutable.update {
                it.copy(
                    transcript = if (final) "" else text.takeLast(600),
                    reply = it.pendingQuestion,
                    replyKind = if (it.pendingQuestion.isEmpty()) it.replyKind else ConversationState.ReplyKind.Question,
                    notice = null, missed = false,
                )
            }
            // Compose observes the meter directly. The native target overlay has no transcript.
            if (final) onOverlaySync(state.value)
        }
        if (!final) {
            if (turn.number < accepted) return skipped("superseded")
            if (turn.takenOver || timing.speechEndMs in 1..takeoverAtMonoMs ||
                turn.committedEndMs in 1..takeoverAtMonoMs) return
            if (!state.value.localOnly && (earlyActionableClause != null || text.endsWith('.')) &&
                BilingualClauseAnalyzer.isInterruptionCue(text) && interrupt(text, turn.number)
            ) return
            if (isLikelySensitive || BilingualClauseAnalyzer.requiresFinal(text) ||
                ruleEngine.matchesStableTrigger(clause) || ruleEngine.matchesStableTrigger(earlyActionableClause)
            ) return
            if (state.value.localOnly) {
                if (earlyActionableClause != null && text.startsWith(earlyActionableClause, true)) {
                    val tail = afterPrefix(text.drop(earlyActionableClause.length))
                    if (!redirectPrefix.containsMatchIn(tail) && !BilingualClauseAnalyzer.isInterruptionCue(tail)) {
                        localSwitch(turn, earlyActionableClause, partial = true)
                    }
                }
                return
            }
            if (earlyActionableClause != null && turn.approval == null && text.endsWith('.') && liveCountChange(text) != null &&
                research?.cue(text) == true
            ) {
                turn.earlyGeneration = generation
                return
            }
            val beforePreview = research?.previewRevision
            if (previewReady && !hasActiveClarkLead(turn) && !hasActiveRuleLead(turn) &&
                turn.approval == null && !acting() && state.value.pendingQuestion.isBlank() &&
                parsingRule == null && ruleEngine.allRules().isEmpty() &&
                research?.preview(turn.number, text, stable, allowNavigation = state.value.sharing) == true
            ) {
                if (beforePreview != research.previewRevision) turn.earlyGeneration = generation
                return
            }
            probe(turn, stable.trim(), clause, earlyActionableClause)
            return
        }
        trace("turn.${turn.number}.final")
        unfinished.remove(id)
        if (id.isNotBlank()) completed.add(id)
        // Taking over must never suppress a request to withdraw screen access.
        // Consent, approvals and any new work still require a current utterance.
        if (stopSharingPhrase.matches(text)) return stopSharing()
        // Reconcile before any branch can consume the final, including navigation,
        // approvals and rules. A late commit cannot move the last voiced frame.
        val ended = timing.speechEndMs.takeIf { it > 0 } ?: turn.committedEndMs.takeIf { it > 0 } ?: timing.emittedMs
        val interrupted = turn.earlyGeneration?.let { it != generation } == true
        if (interrupted || ended in 1..takeoverAtMonoMs) {
            if (text.length <= 2000 && stopOrHold(turn, text)) return
            skipped(if (interrupted) "step_interrupted" else "speech_before_takeover")
            if (turn.number >= accepted) reply(
                if (interrupted) liveText("You took over during that step. Say it again to continue.",
                    "Je nam het over tijdens die stap. Zeg het nog eens om verder te gaan.")
                else liveText("You took over. I skipped that request.", "Je nam het over. Ik heb die opdracht overgeslagen."),
            )
            return
        }
        if (text.length > 2000) {
            skipped("too_long")
            return notice(ConversationState.Notice.Routing)
        }
        if (turn.number < accepted) return skipped("superseded")

        // Voice screen-sharing consent (with OR without 4-digit code).
        shareResponseWithCode.matchEntire(text)?.let {
            val matched = state.value.shareCode == it.groupValues[1].filter(Char::isDigit).toInt()
            turn.span?.event("route.share_code", "matched" to matched)
            if (matched) share()
            return
        }
        if (!state.value.sharing && shareResponseBare.matches(text)) {
            share()
            return
        }

        spokenApprovalCode(text)?.let { code ->
            pendingClarkLead = null
            val matched = turn.approval?.takeIf { !it.sendMessage && approvals.pending.value === it && it.code == code }
            turn.span?.event("route.approval", "matched" to (matched != null))
            if (matched != null) approvals.respond(matched.id, true)
            return
        }

        val nowAtFinal = nowMs()
        if (isClarkLead(text)) {
            LiveTrace.current()?.event("route.wait", "reason" to "clark_lead")
            pendingRuleLead = null
            pendingClarkLead = text to nowAtFinal
            return
        }
        val effectiveFinalText = pendingClarkLead?.let { (leadText, leadAtMs) ->
            pendingClarkLead = null
            if ((turn.startedAtMs - leadAtMs) <= PENDING_LEAD_ONSET_GAP_MS &&
                (nowAtFinal - leadAtMs) <= PENDING_CLARK_LEAD_MAX_MS &&
                !addressed.containsMatchIn(text) && !explicitDesktopAddress.containsMatchIn(text)
            ) {
                "${leadText.trimEnd(',', '.', '!', '?', ';', ':').trim()}, $text"
            } else {
                text
            }
        } ?: text

        if (!state.value.localOnly && turn.approval == null && !addressed.containsMatchIn(effectiveFinalText) &&
            pendingRuleLead == null && parsingRule == null && ruleEngine.allRules().isEmpty() && state.value.pendingQuestion.isBlank() &&
            research?.accept(effectiveFinalText, turn.number, allowNavigation = state.value.sharing) == true
        ) {
            LiveTrace.current()?.event("route.research", "instruction" to effectiveFinalText)
            accepted = turn.number
            turn.focusing?.cancel()
            if (acting()) release()
            clearSettledTranscript()
            return
        }

        // A final stop must preempt even a pending decision or a slow early gesture.
        if ((acting() || state.value.thinking > 0 || state.value.pendingQuestion.isNotBlank() ||
                approvals.pending.value != null || unfinished.values.any { it.focusing?.isActive == true } ||
                turn.focusing?.isActive == true) &&
            stopOrHold(turn, effectiveFinalText)
        ) return

        // The first pause may have passed while the local recognizer was loading.
        if (state.value.localOnly && effectiveFinalText == text) localSwitch(turn, text, partial = false)
        launchRoute(thinking = true) {
            turn.focusing?.join()
            if (turn.number < accepted) return@launchRoute skipped("superseded")
            if (turn.focusUncertain) return@launchRoute skipped("focus_uncertain")
            val remaining = stripExecutedPrefix(effectiveFinalText, turn)
            if (remaining.isBlank()) return@launchRoute skipped("already_executed")
            if (remaining == effectiveFinalText) turn.waitingForWindow = false
            val focused = turn.localFocusHwnd?.takeIf { remaining != effectiveFinalText }?.let { expected ->
                val window = helper.listWindows().singleOrNull { it.focused }
                if (turn.number < accepted) return@launchRoute skipped("superseded")
                if (window?.hwnd != expected) {
                    skipped("focus_changed")
                    reply(liveText("The active window changed.", "Het actieve venster is veranderd."))
                    return@launchRoute
                }
                window
            }

            // A second final can arrive while the rule model is still extracting the first clause.
            if (!acting() && turn.approval == null && !addressed.containsMatchIn(remaining) &&
                !redirectPrefix.containsMatchIn(remaining)
            ) {
                parsingRule?.join()
                if (turn.number < accepted) return@launchRoute skipped("superseded")
            }
            val lead = pendingRuleLead?.takeIf { hasActiveRuleLead(turn) }
            pendingRuleLead = null
            if (!addressed.containsMatchIn(remaining) && turn.approval == null) {
                if (lead != null) {
                    editRules(turn, "${lead.first} $remaining", stitched = true)
                    return@launchRoute
                }
                ruleEngine.matchTrigger(remaining)?.let { rule ->
                    desktop(turn, rule.instruction(), rule.decision(), rule)
                    return@launchRoute
                }
            }

            // Resolve an explicit self-repair only after the whole turn has arrived.
            // Neither quoted dictation nor a mention of another app is a first command.
            val revision = localRevision(remaining)
            if (revision != null) LiveTrace.current()?.event("route.revision", "replacement" to revision)
            if ((revision != null || remaining != effectiveFinalText) &&
                BilingualClauseAnalyzer.isHardStop(revision ?: remaining.replaceFirst(redirectPrefix, ""))
            ) {
                trace("turn.withdrawn")
                LiveTrace.current()?.event("route.withdrawn")
                accepted = turn.number
                reply(liveText("Cancelled. Still listening.", "Geannuleerd. Ik luister nog."))
                return@launchRoute
            }
            val instruction = revision ?: remaining
            // A second clause can arrive as its own utterance. Resolve "add a bar chart"
            // against the user's current selection, never an old workbook from memory.
            val contextual = "In Excel, $instruction"
            val inExcel = state.value.sharing && !acting() && turn.approval == null &&
                (focused != null && spokenExcelTable(contextual) != null || spokenExcelChart(contextual) != null) &&
                (focused ?: helper.listWindows().singleOrNull { it.focused })?.process.equals("excel.exe", true)
            if (turn.number < accepted) return@launchRoute skipped("superseded")
            val direct = directLocalCommand(
                if (inExcel) contextual else instruction,
                afterEarlyStep = turn.executedPrefix != null || turn.focused != null,
            )
            if (direct != null) {
                LiveTrace.current()?.event("route.local", "instruction" to direct)
                desktop(turn, direct, localDecision(if (acting()) ConversationIntent.Replace else ConversationIntent.Start))
                return@launchRoute
            }
            if (state.value.localOnly) {
                skipped(if (state.value.sharing) "local_unavailable" else "not_sharing")
                if (!state.value.sharing) notice(ConversationState.Notice.ShareFirst)
                else reply(liveText(
                    "That needs OpenAI. Only local commands are available.",
                    "Hiervoor heb ik OpenAI nodig. Alleen lokale opdrachten zijn beschikbaar.",
                ))
                return@launchRoute
            }
            if (state.value.sharing && !acting() && !addressed.containsMatchIn(remaining)) {
                controls?.prepare(this, remaining)
            }
            val decision = decide(remaining)
            ensureActive()
            if (turn.number < accepted) return@launchRoute skipped("superseded")
            if (decision.intent == ConversationIntent.Rule) editRules(turn, remaining)
            else apply(turn, remaining, decision)
        }
    }

    private fun stopOrHold(turn: Utterance, text: String): Boolean {
        if (grammar.match(text) != listOf(LiveCommand.Stop) && !holdTask.matches(text)) return false
        turn.focusing?.cancel()
        unfinished.values.forEach { it.focusing?.cancel() }
        apply(turn, text, localDecision(ConversationIntent.Cancel))
        return true
    }

    /** Local PCM cues may withdraw work. Only a final instruction can start a replacement. */
    fun interrupt(text: String, order: Long = sequence): Boolean {
        if (!active || state.value.paused || !state.value.connected || order < accepted) return false
        if (research?.cue(text) == true) return true
        if (!BilingualClauseAnalyzer.isInterruptionCue(text) ||
            (!acting() && state.value.thinking == 0 && approvals.pending.value == null &&
                unfinished.values.none { it.focusing?.isActive == true })
        ) return false
        accepted = order
        (LiveTrace.current() ?: debugTrace?.span(order))?.event(
            "route.interrupt", "hardStop" to BilingualClauseAnalyzer.isHardStop(text),
        )
        routing.cancelChildren()
        unfinished.values.forEach { it.focusing?.cancel() }
        approvals.invalidate()
        release()
        trace("turn.interrupt")
        if (BilingualClauseAnalyzer.isHardStop(text)) {
            memory.steer("cancel", "")
            currentRisk = ActionRisk.Safe
        }
        reply(liveText("Task stopped. Still listening.", "Taak gestopt. Ik luister nog."))
        return true
    }

    private fun localDecision(intent: ConversationIntent) =
        DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent)

    private fun localSwitch(turn: Utterance, text: String, partial: Boolean) {
        if (turn.focusing != null || !state.value.sharing || acting() || turn.approval != null ||
            state.value.pendingQuestion.isNotBlank() || ruleEngine.allRules().isNotEmpty() ||
            hasActiveRuleLead(turn) || hasActiveClarkLead(turn)
        ) return
        val prefix = if (partial) text else LocalCommandGrammar.leadingClause(text) ?: return
        val app = LocalCommandGrammar.localFocusTarget(prefix) ?: return
        if (!partial) {
            val rest = afterPrefix(text.drop(prefix.length))
            if (redirectPrefix.containsMatchIn(rest) || BilingualClauseAnalyzer.isInterruptionCue(rest)) return
            val contextual = app.appId == "excel" && (spokenExcelTable("In Excel, $rest") != null ||
                spokenExcelChart("In Excel, $rest") != null)
            if (!contextual && directLocalCommand(rest, afterEarlyStep = true) == null) return
        }
        focusExisting(turn, prefix, app.displayLabel, app.executableOrUri)
    }

    private fun localRevision(text: String): String? {
        if (!state.value.sharing || approvals.pending.value != null || state.value.pendingQuestion.isNotBlank() ||
            ruleEngine.allRules().isNotEmpty() || addressed.containsMatchIn(text) || isConsequentialUtterance(text)
        ) return null
        for (boundary in spokenBoundary.findAll(text)) {
            val suffix = text.substring(boundary.range.last + 1)
            val marker = redirectPrefix.find(suffix) ?: continue
            val before = text.substring(0, boundary.range.first)
            val replacement = suffix.drop(marker.value.length)
            // A withdrawn window request needs no installed-app match, even before first focus.
            if (bareFocusClause.matches(before) && BilingualClauseAnalyzer.isHardStop(replacement)) return replacement
            val earlier = grammar.matchAction(before) ?: return null
            if (isLikelyAside(before) || !(isSafeEarlyLocalAction(earlier) ||
                    earlier is LocalActionResult.Commands && earlier.commands.singleOrNull() is LiveCommand.ExcelTable)
            ) return null
            // The replacement still has to stand on its own in directLocalCommand.
            return replacement
        }
        return null
    }

    private fun directLocalCommand(text: String, afterEarlyStep: Boolean): String? {
        if (!state.value.sharing || state.value.pendingQuestion.isNotBlank() ||
            addressed.containsMatchIn(text) || isLikelyAside(text) || isConsequentialUtterance(text) ||
            ruleEngine.activeContextRules().isNotEmpty()
        ) return null
        val command = text.replaceFirst(redirectPrefix, "")
        val redirect = command != text
        if (!redirect && (acting() || approvals.pending.value != null)) return null
        if (LiveSessionController.isSimpleWindowReturn(command)) return command
        if (!state.value.localOnly && isDirectClick(command) && directControlName(command) != null) return command
        val action = grammar.matchAction(command) ?: return null
        // Workbook changes require a complete utterance and stay out of the partial path.
        if (action is LocalActionResult.Commands && action.commands.singleOrNull() is LiveCommand.ExcelEdit) {
            return command
        }
        if ((afterEarlyStep || state.value.localOnly) && action is LocalActionResult.Commands &&
            action.commands.singleOrNull() is LiveCommand.TypeText && LiveSessionController.isDirectDictation(command)
        ) return command
        if (!isSafeEarlyLocalAction(action)) return null
        if (action is LocalActionResult.Commands) {
            val target = when (val cmd = action.commands.singleOrNull()) {
                is LiveCommand.FocusWindow -> cmd.query
                is LiveCommand.ArrangeWindow -> cmd.target
                else -> ""
            }
            if (target.isNotBlank() && LocalCommandGrammar.lookupKnownApp(target) == null) return null
        }
        return command
    }

    private fun afterPrefix(tail: String) = tail.replaceFirst(continuation, "").trim(' ', '.', ',', ';', ':', '!', '?')

    private fun stripExecutedPrefix(text: String, turn: Utterance): String {
        turn.executedPrefix?.let { executed ->
            if (turn.executedAction != null && grammar.matchAction(text) == turn.executedAction) return ""
            if (turn.executedAction == null) {
                val destination = LiveSessionController.extractBackToLocationHint(executed)
                if (destination != null && destination.equals(LiveSessionController.extractBackToLocationHint(text), true)) return ""
            }
            if (redirectPrefix.containsMatchIn(executed) && redirectPrefix.containsMatchIn(text) &&
                LocalCommandGrammar.normalize(executed) == LocalCommandGrammar.normalize(text)
            ) return ""
            val executedUrl = (turn.executedAction as? LocalActionResult.OpenUrl)?.url
                ?: (grammar.matchAction(executed) as? LocalActionResult.OpenUrl)?.url
            if (executedUrl != null) {
                val finalAction = grammar.matchAction(text)
                if (finalAction is LocalActionResult.OpenUrl && finalAction.url.equals(executedUrl, ignoreCase = true)) {
                    return ""
                }
            }
            // Realtime can revise the punctuation at the clause boundary in its final text.
            val prefix = executed.trimEnd(' ', '.', ',', '!', '?', ';', ':')
            if (text.startsWith(prefix, ignoreCase = true) && text.getOrNull(prefix.length)?.isLetterOrDigit() != true) {
                var after = text.drop(prefix.length)
                if (executedUrl != null) {
                    if (executed.endsWith('.') && after.startsWith('.')) after = after.drop(1)
                    after = leadingSpokenTldTail.replaceFirst(after, "")
                    if (executed.endsWith('.')) {
                        after = leadingBareTldAfterDot.replaceFirst(after, "")
                    }
                }
                return afterPrefix(after)
            }
        }
        turn.focused?.let { app ->
            val match = focusPrefix.find(text)
            if (match?.groupValues?.get(1).equals(app, true)) {
                return text.drop(match!!.value.length).replaceFirst(continuation, "").trim(' ', '.', ',')
            }
        }
        return text
    }

    private suspend fun editRules(turn: Utterance, text: String, stitched: Boolean = false) {
        if (state.value.localOnly || state.value.paused || text.length > 2000) return
        val at = nowMs()
        val before = ruleEngine.allRules()
        val job = currentCoroutineContext().job
        parsingRule = job
        val result = try {
            ruleEngine.edit(text, checkNotNull(prefs)) {
                active && !state.value.paused && turn.number >= accepted
            }
        } finally {
            if (parsingRule === job) parsingRule = null
        }
        when (result) {
            RuleResult.Stale -> return
            RuleResult.Lead -> pendingRuleLead = text to at
            is RuleResult.Feedback -> {
                // Only an explicit rejection of a standalone turn can be a misrouted one-off request.
                if (result.rejectedByModel && !stitched) {
                    val decision = decide(text, allowRule = false)
                    currentCoroutineContext().ensureActive()
                    if (!active || state.value.paused || turn.number < accepted) return
                    return apply(turn, text, decision)
                }
                if (before !== ruleEngine.allRules()) publishRules()
                reply(result.text)
            }
        }
        accepted = turn.number
    }

    internal fun snapListener(): (ByteArray) -> Unit {
        val socket = connection
        return SnapListener(
            current = {
                if (socket == connection && state.value.acceptsRuleEvent()) ruleEngine.event(LiveRuleKind.Snap) else null
            },
            detected = { rule ->
                val token = generation
                scope.launch {
                    if (socket == connection && token == generation) fireRuleEvent(rule)
                }
            },
        )
    }

    internal fun fireApprovalEvent(rule: LiveRule) = fireRuleEvent(rule, afterApproval = true)

    private fun fireRuleEvent(rule: LiveRule, afterApproval: Boolean = false) {
        // Ambient sounds and incoming results must never take over, answer a question or confirm input.
        if (!state.value.acceptsRuleEvent() || ruleEngine.event(rule.kind) !== rule ||
            approvals.pending.value != null || unfinished.isNotEmpty() || research?.working == true || (!afterApproval && acting())
        ) return
        ruleEngine.invoked(rule)
        execute(rule.instruction(), rule.decision())
    }

    private suspend fun decide(text: String, allowRule: Boolean = true): DecisionOutput {
        val obs = visuals.latestObservation()
        val recentVisuals = visuals.taskChanges(obs, 5).map { it.detail }.filter { it.isNotBlank() }
        val activeRules = ruleEngine.allRules().map { it.summary() }
        val ctx = ConversationContext(
            memory = memory.context(includeLocations = false),
            partial = false,
            pending = approvals.pending.value != null,
            assignments = if (!addressed.containsMatchIn(text)) emptyList()
            else handoff?.assignments().orEmpty().takeLast(8).map { it.id to it.title },
            recentVisualChanges = recentVisuals,
            openWindows = cachedOpenWindows.take(10),
            activeRules = activeRules,
            extendedIntents = true,
            allowRule = allowRule,
            sharingScreen = state.value.sharing,
            pendingQuestion = state.value.pendingQuestion,
            pendingSendQuestion = memory.task.sendingMessage && state.value.pendingQuestion.isNotBlank(),
        )
        val input = DecisionInput(
            utterance = text,
            activeWindow = obs?.activeWindow.orEmpty(),
            activeProcess = obs?.activeProcess.orEmpty(),
            recentActions = memory.recent(),
            acting = acting(),
            alwaysOn = true,
            conversation = ctx,
            recentVisualChanges = recentVisuals,
            openWindows = cachedOpenWindows.take(10),
            activeRules = activeRules,
        )
        trace("decision.begin")
        val output = gate.evaluate(input, checkNotNull(prefs))
        LiveTrace.current()?.event(
            "route.decision", "intent" to output.intent?.name, "route" to output.route.name,
            "risk" to output.risk.name, "provider" to output.provider, "latencyMs" to output.latencyMs,
            "confidence" to output.confidence, "aside" to output.isAside, "acting" to input.acting,
        )
        trace("decision." + (output.intent?.name ?: "unknown") + "." + output.latencyMs)
        if (output.provider == "openai-decisions") {
            val estTokens = ((text.length + ctx.memory.length + 220) / 4L).coerceAtLeast(64L)
            budget?.recordDecisionCall(inputTokens = estTokens, latencyMs = output.latencyMs)
        }
        return output
    }

    private fun hasActiveClarkLead(turn: Utterance): Boolean {
        val leadAtMs = pendingClarkLead?.second ?: return false
        return (turn.startedAtMs - leadAtMs) <= PENDING_LEAD_ONSET_GAP_MS &&
            (nowMs() - leadAtMs) <= PENDING_CLARK_LEAD_MAX_MS
    }

    private fun hasActiveRuleLead(turn: Utterance): Boolean {
        val lead = pendingRuleLead ?: return false
        val leadAtMs = lead.second
        return (turn.startedAtMs - leadAtMs) <= PENDING_LEAD_ONSET_GAP_MS &&
            (nowMs() - leadAtMs) <= PENDING_RULE_LEAD_MAX_MS
    }

    private fun probe(
        turn: Utterance,
        text: String,
        clause: String,
        earlyActionableClause: String?,
    ) {
        if (state.value.pendingQuestion.isNotBlank() || turn.number < accepted ||
            turn.focusing?.isActive == true || turn.focusUncertain || turn.focused != null ||
            turn.executedPrefix != null || turn.executedAction != null || !state.value.sharing
        ) return

        if (addressed.containsMatchIn(turn.latest) || addressed.containsMatchIn(text) ||
            hasActiveClarkLead(turn) || isLikelyAside(text) || hasActiveRuleLead(turn)
        ) return

        if (acting()) {
            // An explicit redirect to a known app can be complete before the provider's final
            // event. Bare prefixes ("No", "Actually", "Switch to") and asides leave work alone.
            if (earlyActionableClause != turn.latest || turn.latest.lastOrNull() !in listOf('.', '!') ||
                !redirectPrefix.containsMatchIn(turn.latest)
            ) return
            val command = directLocalCommand(turn.latest, afterEarlyStep = false) ?: return
            val action = grammar.matchAction(command)
            if (action !is LocalActionResult.LaunchApp && !(action is LocalActionResult.Commands &&
                    action.commands.singleOrNull() is LiveCommand.FocusWindow)
            ) return
            turn.earlyGeneration = generation
            turn.executedPrefix = turn.latest
            turn.executedAction = action
            desktop(turn, command, localDecision(ConversationIntent.Replace))
            return
        }

        if (parsingRule != null || ruleEngine.activeContextRules().isNotEmpty()) return
        controls?.prepare(CoroutineScope(scope.coroutineContext + routing + LiveTrace.context()), text)

        // 2a. Explicit "Dudan, open <App> and ..." single-window early focus.
        val prefix = focusPrefix.find(text)
        if (prefix != null && continuation.containsMatchIn(text.drop(prefix.value.length)) &&
            clause.isNotBlank() && clause.startsWith(prefix.value, ignoreCase = true)
        ) {
            val app = prefix.groupValues[1]
            turn.focusing = launchRoute {
                val windows = helper.listWindows()
                val window = windows.singleOrNull {
                    it.process.substringBeforeLast('.').equals(app, true) || it.title.equals(app, true)
                } ?: return@launchRoute
                ensureActive()
                val query = if (window.title.equals(app, true)) window.title else window.process
                // The native helper also matches substrings. Never let it pick between windows.
                if (windows.count { it.title.contains(query, true) || it.process.contains(query, true) } != 1) return@launchRoute
                if (acting() || turn.number < accepted || !state.value.sharing || window.focused ||
                    window.hwnd == 0L || !focusPrefix.find(turn.latest)?.groupValues?.get(1).equals(app, true)
                ) return@launchRoute
                accepted = turn.number
                turn.beginStep(generation)
                LiveTrace.current()?.event("route.early", "kind" to "focus", "query" to query)
                focus(window, query)
                ensureActive()
                turn.focusUncertain = false
                turn.focused = app
                memory.recordLocation(window.title, window.process, window.hwnd)
                memory.operator("Focused $app. Do not repeat.")
                reply(liveText("Switched to $app", "Naar $app geschakeld"), ConversationState.ReplyKind.Completed)
            }
            return
        }

        // 2b. General safe reversible early clause execution (OpenUrl, LaunchApp, FocusWindow, ArrangeWindow, Scroll, safe Press).
        val earlyClause = earlyActionableClause?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (isConsequentialUtterance(earlyClause) ||
            addressed.containsMatchIn(earlyClause) ||
            isLikelyAside(earlyClause)
        ) return

        val matchedAction = grammar.matchAction(earlyClause)
        val safeEarlyAction = matchedAction?.takeIf(::isSafeEarlyLocalAction)
        if (returnToWindow != null && LiveSessionController.isSimpleWindowReturn(earlyClause)) {
            turn.focusing = launchRoute {
                if (acting() || turn.number < accepted || !state.value.sharing ||
                    !turn.latest.startsWith(earlyClause, ignoreCase = true)
                ) return@launchRoute
                // A takeover can cancel this after Windows switched windows. Never repeat it.
                turn.beginStep(generation)
                val returned = try {
                    returnToWindow(earlyClause)
                } catch (err: Throwable) {
                    if (!turn.takenOver) turn.focusUncertain = false
                    throw err
                }
                LiveTrace.current()?.event("route.early", "kind" to "return", "clause" to earlyClause, "accepted" to returned)
                if (returned) {
                    accepted = maxOf(accepted, turn.number)
                    turn.executedPrefix = earlyClause
                } else if (!turn.takenOver) {
                    turn.earlyGeneration = null
                }
                turn.focusUncertain = false
                ensureActive()
            }
            return
        }
        if (safeEarlyAction != null && executeLocal != null) {
            turn.focusing = launchRoute {
                if (acting() || turn.number < accepted || !state.value.sharing ||
                    !turn.latest.startsWith(earlyClause, ignoreCase = true)
                ) return@launchRoute
                // Avoid firing FocusWindow or targeted ArrangeWindow early if no matching window/app exists.
                if (safeEarlyAction is LocalActionResult.Commands && safeEarlyAction.commands.size == 1) {
                    when (val only = safeEarlyAction.commands.first()) {
                        is LiveCommand.FocusWindow -> {
                            val windows = helper.listWindows()
                            val matched = windows.filter {
                                it.title.contains(only.query, true) || it.process.contains(only.query, true)
                            }
                            if (matched.size != 1 || matched.single().focused) return@launchRoute
                        }
                        is LiveCommand.ArrangeWindow -> {
                            val target = only.target.trim()
                            if (target.isNotEmpty() && LocalCommandGrammar.lookupKnownApp(target) == null) {
                                val windows = helper.listWindows()
                                val matched = windows.any {
                                    it.title.contains(target, true) || it.process.contains(target, true)
                                }
                                if (!matched) return@launchRoute
                            }
                        }
                        else -> Unit
                    }
                }
                ensureActive()
                if (acting() || turn.number < accepted || !state.value.sharing ||
                    !turn.latest.startsWith(earlyClause, ignoreCase = true)
                ) return@launchRoute
                accepted = turn.number
                turn.beginStep(generation)
                // A timeout may happen after the helper acted. A later partial must not retry it.
                turn.executedAction = safeEarlyAction
                try {
                    LiveTrace.current()?.event("route.early", "kind" to "local", "clause" to earlyClause)
                    val outcome = executeLocal(safeEarlyAction, earlyClause)
                    LiveTrace.current()?.event("route.early_result", "outcome" to outcome.name)
                    when (outcome) {
                        LocalActionOutcome.Failed -> return@launchRoute
                        LocalActionOutcome.WaitingForWindow -> turn.waitingForWindow = true
                        LocalActionOutcome.Ready -> Unit
                    }
                    ensureActive()
                    turn.executedPrefix = earlyClause
                    memory.operator("Started early step: $earlyClause. Do not repeat.")
                } catch (err: Throwable) {
                    // A takeover can cancel this after Windows received the input. Never retry it.
                    if (turn.executedPrefix == null && !turn.takenOver) {
                        turn.focusUncertain = false
                    }
                    throw err
                }
                turn.focusUncertain = false
            }
            return
        }

        // 2c. Unique open-window focus on bare clause ("Open Mail and ...", "Switch to Obsidian and ...").
        val bareFocus = bareFocusClause.matchEntire(earlyClause)?.groupValues?.get(1)?.trim()
        if (!bareFocus.isNullOrBlank()) focusExisting(turn, earlyClause, bareFocus)
    }

    private fun focusExisting(turn: Utterance, earlyClause: String, bareFocus: String, process: String? = null) {
        turn.focusing = launchRoute {
            val windows = helper.listWindows()
            val window = windows.singleOrNull {
                if (process != null) it.process.equals(process, ignoreCase = true)
                else it.process.substringBeforeLast('.').equals(bareFocus, true) || it.title.contains(bareFocus, true)
            } ?: return@launchRoute
            ensureActive()
            val query = process ?: if (window.title.equals(bareFocus, true)) window.title else window.process
            if (windows.count { it.title.contains(query, true) || it.process.contains(query, true) } != 1) return@launchRoute
            if (acting() || turn.number < accepted || !state.value.sharing || (window.focused && process == null) ||
                window.hwnd == 0L || !turn.latest.startsWith(earlyClause, ignoreCase = true)
            ) return@launchRoute
            accepted = turn.number
            LiveTrace.current()?.event("route.early", "kind" to "focus", "query" to query, "alreadyFocused" to window.focused)
            if (!window.focused) {
                turn.beginStep(generation)
                focus(window, query)
            }
            ensureActive()
            turn.focusUncertain = false
            turn.executedPrefix = earlyClause
            if (process != null) turn.localFocusHwnd = window.hwnd
            if (window.focused) return@launchRoute
            trace("turn.${turn.number}.focus")
            memory.recordLocation(window.title, window.process, window.hwnd)
            memory.operator("Focused $bareFocus. Do not repeat.")
            reply(liveText("Switched to $bareFocus", "Naar $bareFocus geschakeld"), ConversationState.ReplyKind.Completed)
        }
    }

    private fun isSafeEarlyLocalAction(action: LocalActionResult): Boolean = when (action) {
        is LocalActionResult.OpenUrl -> true
        is LocalActionResult.LaunchApp -> true
        is LocalActionResult.Commands -> action.commands.isNotEmpty() && action.commands.all { cmd ->
            when (cmd) {
                is LiveCommand.FocusWindow,
                is LiveCommand.ArrangeWindow,
                is LiveCommand.Scroll,
                is LiveCommand.LaunchApp,
                -> true
                is LiveCommand.Press -> !cmd.risky && cmd.chord.lowercase() in SAFE_EARLY_PRESS_CHORDS
                else -> false
            }
        }
    }

    private fun apply(turn: Utterance, text: String, decision: DecisionOutput) {
        LiveTrace.current()?.event("route.apply", "intent" to decision.intent?.name, "provider" to decision.provider)
        when (val intent = decision.intent) {
            null -> notice(ConversationState.Notice.Routing)
            ConversationIntent.Clarify -> {
                // A vague aside must never cancel or redirect an action in progress.
                if (acting() || state.value.pendingQuestion.isNotEmpty()) return
                accepted = turn.number
                memory.steer("start", text)
                currentRisk = if (isConsequentialUtterance(text)) ActionRisk.Irreversible else decision.risk
                memory.add("user", text)
                reply(liveText("What should I do with that?", "Wat wil je dat ik daarmee doe?"), ConversationState.ReplyKind.Question)
            }
            ConversationIntent.Ignore -> {
                clearSettledTranscript()
                onOverlaySync(state.value)
            }
            ConversationIntent.End -> stop()
            ConversationIntent.Hide -> stopSharing()
            ConversationIntent.Decline, ConversationIntent.ApprovalDeny ->
                turn.approval?.let { approvals.respond(it.id, false) }
            ConversationIntent.ApprovalAllow -> {
                // Voice approval of sensitive actions strictly requires the spoken 4-digit code
                // (handled above via `approvalResponse`).
                notice(ConversationState.Notice.Routing)
            }
            ConversationIntent.Rule -> return // Handled during final routing, before apply.
            ConversationIntent.Cancel -> {
                research?.dismiss()
                accepted = maxOf(accepted, turn.number)
                currentRisk = ActionRisk.Safe
                approvals.invalidate()
                replies?.cancel()
                mutable.update { it.copy(pendingQuestion = "") }
                memory.steer("cancel", "")
                release()
                reply(liveText("Task stopped. Still listening.", "Taak gestopt. Ik luister nog."))
            }
            ConversationIntent.WholeScreenQuestion -> {
                if (!state.value.sharing) return notice(ConversationState.Notice.ShareFirst)
                val consent = visuals.consentEpoch
                replies?.cancel()
                replies = launchRoute(thinking = true) {
                    val image = helper.approvedMonitorImage(approvals) {
                        state.value.sharing && !acting() && visuals.consentEpoch == consent
                    } ?: return@launchRoute
                    ensureActive()
                    reply(answer(text, image))
                }
            }
            ConversationIntent.Question -> {
                val timed = text.split(' ').joinToString(" ") { countWords[it.lowercase()]?.toString() ?: it }
                if (whatChangedPhrase.containsMatchIn(text)) {
                    val secs = windowSecondsPhrase.find(timed)?.groupValues?.get(1)?.toIntOrNull()
                    val summary = if (secs == null) visuals.compareSinceLastLook().describe()
                    else visuals.describeWhatChanged(secs).also { visuals.markLook() }
                    memory.add("question", text)
                    memory.add("answer", summary)
                    reply(summary)
                    return
                }
                val seconds = secondsAgoPhrase.find(timed)?.groupValues?.get(1)?.toInt()
                val earlier = seconds?.let { recalled(it, (nowMs() - turn.startedAtMs).coerceAtLeast(0L)) }
                if (seconds != null && earlier == null) missingView()
                else explain(text, earlier)
            }
            ConversationIntent.PauseAssignment -> {
                if (!addressed.containsMatchIn(text)) return notice(ConversationState.Notice.Handoff)
                pauseAssignment(text, decision.assignmentId)
            }
            ConversationIntent.Assign, ConversationIntent.FollowUp, ConversationIntent.Both -> {
                if (!addressed.containsMatchIn(text)) return notice(ConversationState.Notice.Handoff)
                if (intent == ConversationIntent.FollowUp && decision.pauseAssignment) {
                    pauseAssignment(text, decision.assignmentId)
                    return
                }
                val split = splitAssignment(text)
                if (intent == ConversationIntent.Both) {
                    val clarkClause = decision.clarkPart?.takeIf { it.isNotBlank() } ?: split?.first
                    val desktopClause = decision.desktopPart?.takeIf { it.isNotBlank() } ?: split?.second
                    if (clarkClause.isNullOrBlank() || desktopClause.isNullOrBlank()) {
                        return notice(ConversationState.Notice.Handoff)
                    }
                    // Capture the original window first. Starting local work clears old bar messages.
                    val receipt = assign(clarkClause, decision.assignmentId, followUp = decision.assignmentId != null)
                    desktop(turn, desktopClause, decision.copy(intent = ConversationIntent.Start))
                    showClarkReceipt(receipt)
                } else {
                    if (split != null) return notice(ConversationState.Notice.Handoff)
                    showClarkReceipt(assign(text, decision.assignmentId, followUp = intent == ConversationIntent.FollowUp))
                }
            }
            else -> desktop(turn, text, decision)
        }
    }

    /** Captures concise permitted screen context (active window/process + brief visual summary, <=400 chars, zero raw screenshots/drafts). */
    internal fun capturePermittedClarkContext(): String? {
        if (!state.value.sharing) return null
        val obs = visuals.latestObservation() ?: return null
        val win = obs.activeWindow.trim().take(120)
        val proc = obs.activeProcess.trim().take(48)
        if (win.isEmpty() && proc.isEmpty()) return null
        val recent = visuals.taskChanges(obs, 2)
            .filter { it.kind != VisualChangeKind.Initial }
            .joinToString("; ") { it.detail.take(90) }
        return buildString {
            append("Active window: ")
            append(win.ifBlank { proc })
            if (proc.isNotBlank() && !win.equals(proc, ignoreCase = true)) {
                append(" (").append(proc).append(")")
            }
            if (recent.isNotBlank()) {
                append(". Recent: ").append(recent)
            }
        }.take(400).trim().takeIf { it.isNotEmpty() }
    }

    private fun pauseAssignment(text: String, assignmentId: String?) {
        val delivery = handoff ?: return notice(ConversationState.Notice.Handoff)
        val resolvedId = assignmentId ?: when (val match = delivery.resolveAssignment(text)) {
            is AssignmentMatch.Single -> match.assignment.id
            is AssignmentMatch.Ambiguous -> {
                showClarkReceipt(LiveReceipt(LiveStatus.Ambiguous))
                return
            }
            AssignmentMatch.None -> return notice(ConversationState.Notice.Handoff)
        }
        val receipt = delivery.pause(resolvedId)
        val caption = if (receipt.status == LiveStatus.Accepted) {
            liveText("Paused Clark task.", "Taak van Clark gepauzeerd.")
        } else {
            receipt.caption()
        }
        mutable.update { it.copy(receipt = caption) }
        reply(caption)
    }

    private fun assign(brief: String, assignmentId: String?, followUp: Boolean): LiveReceipt {
        val delivery = handoff ?: return LiveReceipt(LiveStatus.Unavailable)
        val session = epoch
        val request = LiveAssignmentRequest(
            requestId = java.util.UUID.randomUUID().toString(),
            brief = brief,
            followUp = followUp,
            assignmentId = assignmentId,
            context = capturePermittedClarkContext(),
        )
        val context = LiveTrace.context()
        LiveTrace.current()?.event("route.clark", "brief" to brief, "context" to request.context, "followUp" to followUp)
        val initial = delivery.submit(request) { receipt ->
            scope.launch(context) {
                if (session != epoch) return@launch
                if (!followUp && receipt.status == LiveStatus.Unavailable && receipt.assignmentId != null) {
                    memory.removeActiveThread(receipt.assignmentId)
                }
                showClarkReceipt(receipt)
            }
        }
        if (!followUp && initial.assignmentId != null) memory.recordActiveThread(initial.assignmentId, brief.take(80))
        return initial
    }

    private fun showClarkReceipt(receipt: LiveReceipt) {
        LiveTrace.current()?.event("route.clark_receipt", "status" to receipt.status.name)
        val caption = receipt.caption()
        mutable.update { it.copy(receipt = caption) }
        // Accepted and uncertain runs already produce Clark notifications. A refused
        // submission has no run and needs its own visible feedback in the bar.
        if (receipt.status == LiveStatus.Ambiguous || receipt.status == LiveStatus.Unavailable) reply(caption)
        else onOverlaySync(state.value)
    }

    private fun desktop(turn: Utterance, text: String, decision: DecisionOutput, rule: LiveRule? = null) {
        if (!state.value.sharing) return notice(ConversationState.Notice.ShareFirst)
        research?.leaveForDesktop()
        val currentlyActing = acting()
        val standaloneLocal = LiveSessionController.matchesBackToLocation(text) ||
            grammar.matchAction(text) != null
        val correction = when {
            decision.intent == ConversationIntent.Replace -> false
            decision.intent == ConversationIntent.SendMessage -> currentlyActing || state.value.pendingQuestion.isNotBlank()
            // After a stop there is nothing left to correct. Start fresh so the stopped work stays context only.
            decision.intent == ConversationIntent.Correct ->
                state.value.pendingQuestion.isNotBlank() || currentlyActing || (!standaloneLocal && memory.hasGoal())
            currentlyActing && decision.intent == ConversationIntent.Start && !standaloneLocal -> true
            else -> false
        }
        visuals.invalidateActions("steering")
        val goal = memory.steer(if (correction) "correct" else "start", text) ?: return
        // An ordinary correction can withdraw the request. Only the semantic send decision
        // can keep the countdown on a clarification, never the previous risk level alone.
        memory.task.sendingMessage = decision.intent == ConversationIntent.SendMessage
        accepted = turn.number
        mutable.update { it.copy(pendingQuestion = "", reply = "", notice = null) }
        replies?.cancel()
        memory.add("user", "\n$text")
        approvals.invalidate()
        currentRisk = when {
            correction && currentRisk == ActionRisk.Irreversible -> currentRisk
            isConsequentialUtterance(text) -> ActionRisk.Irreversible
            else -> decision.risk
        }
        val pendingLaunch = turn.executedPrefix.takeIf { turn.waitingForWindow }
        LiveTrace.current()?.event(
            "route.desktop", "intent" to decision.intent?.name, "correction" to correction,
            "instruction" to goal.instruction, "prefix" to turn.executedPrefix, "risk" to currentRisk.name,
        )
        ruleEngine.invoked(rule)
        execute(goal.instruction, decision.copy(risk = currentRisk, pendingLaunch = pendingLaunch))
    }

    fun reply(text: String, kind: ConversationState.ReplyKind = ConversationState.ReplyKind.Message) {
        LiveTrace.current()?.event("route.reply", "kind" to kind.name, "text" to text)
        if (active && kind == ConversationState.ReplyKind.Question) memory.rememberQuestion(text)
        mutable.update {
            val question = if (it.active && kind == ConversationState.ReplyKind.Question) text else it.pendingQuestion
            it.copy(reply = text, replyKind = kind, replyId = it.replyId + 1, pendingQuestion = question)
        }
        onOverlaySync(state.value)
    }

    // Only the bar knows when the last line has actually been visible long enough.
    fun dismissReply(id: Long) {
        mutable.update {
            when {
                it.replyId != id -> it
                it.pendingQuestion.isEmpty() -> it.copy(reply = "")
                else -> it.copy(reply = it.pendingQuestion, replyKind = ConversationState.ReplyKind.Question)
            }
        }
    }

    fun notice(value: ConversationState.Notice) {
        LiveTrace.current()?.event("route.notice", "notice" to value.name)
        mutable.update { it.copy(notice = value) }
        onOverlaySync(state.value)
    }

    fun dismissNotice() {
        mutable.update { it.copy(notice = null) }
    }

    fun share() {
        if (!state.value.connected || state.value.sharing) return
        debugTrace?.span()?.event("screen.sharing", "enabled" to true)
        invalidatePending()
        mutable.update { it.copy(sharing = true, preview = null, notice = null, shareCode = null) }
        onOverlaySync(state.value)
        val consent = visuals.consentEpoch
        // Let an in-flight start drain under the observer's stream mutex. Cancelling the
        // coroutine mid-RPC could leave the helper capturing after a rapid revoke.
        scope.launch {
            val started = visuals.start(consent = true, consentEpoch = consent) { state.value.sharing }
            if (!started && state.value.sharing && consent == visuals.consentEpoch) {
                stopSharing()
                notice(ConversationState.Notice.Protected)
            }
        }
    }

    private fun recalled(seconds: Int, elapsedMs: Long = 0L) =
        (visuals.recallSecondsAgo(seconds, elapsedMs) as? VisualRecallResult.Found)?.let {
            visuals.markLook(it.observation, it.requestedAtMs)
            it.frame
        }

    private fun missingView() {
        mutable.update { it.copy(missed = true) }
        reply(liveText(
            "I don’t have that earlier view. Can you show it again?",
            "Ik heb dat eerdere beeld niet. Kun je het opnieuw laten zien?",
        ))
    }

    fun stopSharing() {
        if (!state.value.sharing) return
        debugTrace?.span()?.event("screen.sharing", "enabled" to false)
        cachedOpenWindows = emptyList()
        client?.updateSessionKeywords(emptyList())
        FramePrivacy.clear()
        visuals.stopNow()
        recall.clear()
        scope.launch {
            runCatching { helper.ringClear() }
            runCatching { helper.overlayAnnotations(emptyList(), mode = "clear") }
        }
        mutable.update {
            it.copy(
                sharing = false,
                preview = null,
                missed = false,
                notice = null,
                shareCode = codes.nextInt(9000) + 1000,
                reply = "",
            )
        }
        pendingClarkLead = null
        invalidatePending()
        release()
        currentRisk = ActionRisk.Safe
        // Wipe screen memory and recall while keeping conversation memory (turns, decisions, Clark threads).
        memory.clearScreenMemory(recall)
        onOverlaySync(state.value)
    }

    fun preview(secondsAgo: Int) {
        val frame = recalled(secondsAgo)
        mutable.update { it.copy(preview = frame, missed = frame == null) }
    }

    fun dismissPreview() {
        mutable.update { it.copy(preview = null, missed = false) }
    }

    fun sendPreview(frame: RecalledFrame) {
        if (!state.value.sharing || state.value.preview !== frame || !recall.contains(frame)) return
        LiveTrace.withSpan(debugTrace?.span()) {
            explain(liveText("What was shown here?", "Wat was hier te zien?"), frame)
        }
        dismissPreview()
    }

    private fun explain(question: String, frame: RecalledFrame?) {
        replies?.cancel()
        replies = launchRoute(thinking = true) {
            val context = if (frame == null && state.value.sharing) visuals.decisionContext(includeImage = true) else null
            ensureActive()
            if (frame != null && (!state.value.sharing || !recall.contains(frame))) {
                missingView()
                return@launchRoute
            }
            context?.observation?.let { visuals.markLook(it) }
            val current = context?.helperFrame?.takeIf { context.recalledFrame != null && it.jpegB64.isNotBlank() }
            val response = if (answerCurrent != null && current != null) {
                answerCurrent.invoke(question, current)
            } else {
                val image = frame?.let { Base64.getEncoder().encodeToString(it.jpeg) } ?: current?.jpegB64
                answer(question, image)
            }
            ensureActive()
            memory.add("question", question)
            memory.add("answer", response)
            reply(response)
        }
    }

    fun stop(notice: ConversationState.Notice? = null) {
        if (!active) return
        trace("session.stop." + (notice?.name ?: "user"))
        epoch++
        connection++
        stopCues()
        autoShareOnReady = false
        watchdog?.cancel()
        watchdog = null
        notifJob?.cancel()
        notifJob = null
        visuals.stopNow()
        pendingClarkLead = null
        invalidatePending()
        if (::routing.isInitialized) routing.cancel()
        completed.clear()
        ruleEngine.clear()
        mutable.value = ConversationState(notice = notice)
        release()
        onAudioLevel(0f)
        scope.launch {
            runCatching { helper.ringClear() }
            runCatching { helper.overlayAnnotations(emptyList(), mode = "clear") }
        }
        runCatching { client?.close() }
        client = null
        prefs = null
        FramePrivacy.clear()
        recall.clear()
        memory.clear()
        cachedOpenWindows = emptyList()
        preparedBrowser = 0L
        lastObservedWindowKey = ""
    }
}

internal fun LiveReceipt.caption() = when (status) {
    LiveStatus.Queued -> liveText("Queued for Clark", "In de wachtrij voor Clark")
    LiveStatus.Accepted -> liveText("Clark accepted the task", "Clark heeft de taak aangenomen")
    LiveStatus.Ambiguous -> liveText("Which Clark task do you mean?", "Welke taak van Clark bedoel je?")
    LiveStatus.Uncertain -> liveText("Check the chat before asking again.", "Controleer eerst de chat voor je het opnieuw vraagt.")
    LiveStatus.Unavailable -> liveText("Clark is unavailable.", "Clark is niet beschikbaar.")
}
