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
    enum class Notice { Funding, Quota, Connection, Protected, ShareFirst, Routing, Handoff, Helper }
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
private val incompleteRuleOpenerPattern = Regex(
    """(?i)^(?:(?:hey|hi|ok|okay|oké|ja|nou|dudan|please|alsjeblieft)[,:\s]+)*(?:(?:whenever|when|every time)\s+(?:i (?:say|ask|tell you)|clark (?:asks|needs|finishes))\b[^?!]{1,50}|(?:wanneer|elke keer als|als)\s+(?:ik [^?!]{1,40} (?:zeg|vraag)|clark [^?!]{1,40}))[,.:;]?$""",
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
    private val onRuleEvent: ((LiveRule) -> Unit)? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val controls: LiveControlsLookup? = null,
    private val research: LiveResearch? = null,
    private val trace: (String) -> Unit = {},
    private val resetCues: () -> Unit = {},
    private val stopCues: () -> Unit = {},
    private val localSpeech: (((SpeechEvent) -> Unit) -> RealtimeSpeech)? = null,
    private val debugTrace: LiveTrace? = null,
    // Integration seam for LiveRuleEngine::matchesStableTrigger. Only reserve the matching trigger.
    private val matchesStableTrigger: (String) -> Boolean = { ruleEngine.matchTrigger(it) != null },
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
    private val deciding = mutableMapOf<Long, Job>()
    private data class HeldGoal(val order: Long, val instruction: String, val goal: GoalStack.Goal, val replaced: Boolean)
    private var heldGoal: HeldGoal? = null
    private var lastInstruction = ""
    private var accepted = 0L
        set(value) {
            field = value
            if ((heldGoal?.order ?: value) < value) heldGoal = null
            // Acknowledgements never advance this boundary. A real correction can retire a
            // slow decision even if the provider has yet to send its first response byte.
            deciding.filterKeys { it < value }.values.toList().forEach { it.cancel() }
        }
    private var currentRisk = ActionRisk.Safe
    internal val goals = GoalStack()
    private val provisional = ProvisionalRoute()
    internal val stableClauses = StableClauseSink { id, order, revision, transcript, clause, sensitive ->
        speech(transcript, false, id, clause, order, revision, stable = transcript,
            earlyActionableClause = clause, isLikelySensitive = sensitive)
    }
    private val unfinished = mutableMapOf<String, Utterance>()
    private val completed = mutableSetOf<String>()
    @Volatile private var cachedOpenWindows: List<String> = emptyList()
    private var lastObservedWindowKey: String = ""
    private var preparedBrowser = 0L
    private var pendingRuleLead: Pair<String, Long>? = null
    private var pendingClarkLead: Pair<String, Long>? = null
    // Monotonic time of the last physical takeover, on the clock speech timing uses.
    private var takeoverAtMonoMs = 0L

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
    }

    // Choosing local decisions does not change the transcription service. The separate
    // state flag also covers a session that switched to the on-device recognizer.
    internal val localCommandsOnly: Boolean
        get() = state.value.localOnly || prefs?.decisionProvider == DecisionProvider.LocalOnly

    fun matches(value: LivePrefs) = prefs?.let {
        it.enabled == value.enabled && it.activationMode == value.activationMode &&
            it.chatGpt.subject == value.chatGpt.subject && it.chatGpt.hasDirectTokenSharing == value.chatGpt.hasDirectTokenSharing &&
            it.openAiApiKey == value.openAiApiKey &&
            it.typeSafeApiKey == value.typeSafeApiKey && it.openRouterApiKey == value.openRouterApiKey &&
            it.conversationProvider == value.conversationProvider && it.decisionProvider == value.decisionProvider &&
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
        notifJob = scope.launch {
            delivery.notifications.collect { list ->
                if (epoch != sessionEpoch || !active) return@collect
                for (item in list) {
                    memory.recordActiveThread(item.assignmentId, item.title)
                }
                mutable.update { it.copy(clarkNotifications = list) }
                onOverlaySync(state.value)
            }
        }
    }

    private suspend fun refreshContextAndKeywords() {
        if (!helper.isRunning || !state.value.connected) return
        val goal = goals.current
        val observedAt = System.nanoTime() / 1_000_000L
        val windows = if (!state.value.sharing) emptyList() else runCatching { helper.listWindows() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        val titles = windows.map { it.title }.filter { it.isNotBlank() }.take(16)
        cachedOpenWindows = titles
        val ruleTriggers = ruleEngine.voiceTriggerRules().map { it.trigger }
        client?.updateSessionKeywords(titles, ruleTriggers)
        if (state.value.sharing) {
            val focused = windows.firstOrNull { it.focused }
            if (focused != null) {
                if (goal != null && goal === goals.current) {
                    goals.observe(GoalAnchor(focused.hwnd, focused.process, focused.title, observedAt))
                }
                val key = "${focused.hwnd}|${focused.title}"
                if (key != lastObservedWindowKey) {
                    lastObservedWindowKey = key
                    memory.recordLocation(focused.title, focused.process, focused.hwnd)
                }
                // The first UI Automation request can start the browser's accessibility
                // provider. Pay that cost while listening. Never reuse the observed field.
                if (focused.hwnd > 0 && focused.hwnd != preparedBrowser && focused.isResearchBrowser() &&
                    !state.value.paused && !localCommandsOnly && !acting() && "uia_focus" in helper.capabilities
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
            generation++
            client?.discardPending()
        }
        if (paused) {
            heldGoal = null
            provisional.discard()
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
        if (ruleEngine.removeRule(id)) {
            mutable.update { it.copy(activeRules = ruleEngine.allRules()) }
            onOverlaySync(state.value)
            scope.launch { refreshContextAndKeywords() }
        }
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
                if (!localCommandsOnly) onPrewarm()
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
                    earlyActionableClause = event.earlyActionableClause,
                    isLikelySensitive = event.isLikelySensitive,
                    timing = event.timing,
                    settling = event.isSettling,
                )
            }
            is SpeechEvent.Final -> {
                if (state.value.paused) return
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
    fun invalidatePending(keepSpeech: Boolean = false) {
        heldGoal = null
        lastInstruction = ""
        research?.dismiss()
        // Mark kept speech before cancelling, so an early step cut off mid-dispatch stays uncertain.
        if (keepSpeech) {
            takeoverAtMonoMs = System.nanoTime() / 1_000_000
            unfinished.values.forEach { it.takenOver = true }
        }
        if (!keepSpeech) resetCues()
        controls?.clear()
        if (!keepSpeech) client?.discardPending()
        visuals.invalidateActions()
        provisional.discard()
        generation++
        if (::routing.isInitialized) routing.cancelChildren()
        unfinished.values.forEach { it.focusing?.cancel() }
        if (!keepSpeech) {
            unfinished.clear()
            pendingRuleLead = null
            pendingClarkLead = null
        }
        approvals.invalidate()
        goals.suspendCurrent()
        memory.pause()
        mutable.update {
            it.copy(
                transcript = if (keepSpeech) it.transcript else "", thinking = 0, pendingQuestion = "",
                reply = if (it.replyKind == ConversationState.ReplyKind.Question) "" else it.reply,
            )
        }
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
            notice(ConversationState.Notice.Routing)
        } finally {
            if (thinking && generation == started) mutable.update { it.copy(thinking = it.thinking - 1) }
        }
    }

    internal fun speech(
        raw: String, final: Boolean, id: String = "", clause: String = "",
        order: Long = 0L, revision: Int = 0, stable: String = raw,
        earlyActionableClause: String? = null, isLikelySensitive: Boolean = false,
        timing: SpeechTiming = SpeechTiming.EMPTY, settling: Boolean = false,
    ) {
        if (!state.value.connected) return
        if (id in completed) {
            debugTrace?.span(order.takeIf { it > 0 })?.event("speech.duplicate", "itemId" to id)
            return
        }
        val text = raw.trim()
        if (text.isEmpty()) {
            if (id.isEmpty()) provisional.discard() else unfinished[id]?.let { provisional.discard(it.number) }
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
            Utterance(number, approvals.pending.value, nowMs(), debugTrace?.span(number)).apply {
                // Speech that began before a takeover can surface its first words after it.
                takenOver = timing.speechStartMs in 1..takeoverAtMonoMs
            }
        }
        // A code can arrive in fragments. Keep the whole reply private even if
        // the approval expires before its final transcript or a later revision.
        if (approvals.pending.value?.sendMessage == false || codeResponsePrefix.containsMatchIn(text)) {
            turn.omitSpeech = true
        }
        turn.span?.let { span ->
            span.event(
                if (final) "speech.final" else "speech.partial",
                "itemId" to id, "revision" to if (final) turn.revision else revision,
                "local" to localCommandsOnly, "settling" to settling,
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
        // Probes and browser previews can start synchronously. Capture the same
        // immutable turn context when their jobs outlive this callback.
        LiveTrace.withSpan(turn.span.takeUnless { turn.omitSpeech }) {
            routeSpeech(turn, id, text, final, stable, clause, earlyActionableClause, isLikelySensitive)
        }
    }

    private fun skipped(reason: String) {
        LiveTrace.current()?.event("route.skipped", "reason" to reason)
    }

    private fun routeSpeech(
        turn: Utterance, id: String, text: String, final: Boolean, stable: String, clause: String,
        earlyActionableClause: String?, isLikelySensitive: Boolean,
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
            if (turn.takenOver) return
            provisional.reconcile(turn.number, text)
            // Only complete withdrawal phrases may bypass the model. Reuse the speech
            // controls for stop/wait/hold on/never mind and their Dutch equivalents.
            // They can remove authority or stop sharing, never start an action.
            if ((earlyActionableClause != null || text.endsWith('.')) &&
                BilingualClauseAnalyzer.isInterruptionCue(text) && interrupt(text, turn.number)
            ) return
            if (localCommandsOnly) {
                if (earlyActionableClause != null && text.startsWith(earlyActionableClause, true)) {
                    val tail = afterPrefix(text.drop(earlyActionableClause.length))
                    if (!redirectPrefix.containsMatchIn(tail) && !BilingualClauseAnalyzer.isInterruptionCue(tail)) {
                        localSwitch(turn, earlyActionableClause, partial = true)
                    }
                }
                return
            }
            val prefix = earlyActionableClause?.takeIf { it.isNotBlank() } ?: clause.trim()
            if (prefix.isNotBlank()) {
                routeStable(turn, text, stable, clause, prefix, isLikelySensitive, earlyActionableClause != null)
                return
            }
            if (turn.approval == null && text.endsWith('.') && liveCountChange(text) != null &&
                research?.cue(text) == true
            ) return
            if (!isLikelySensitive && !hasActiveClarkLead(turn) && !hasActiveRuleLead(turn) &&
                turn.approval == null && !acting() && state.value.pendingQuestion.isBlank() &&
                ruleEngine.allRules().isEmpty() &&
                research?.preview(turn.number, text, stable, allowNavigation = state.value.sharing) == true
            ) return
            if (state.value.sharing && !acting() && !isLikelySensitive && !turn.omitSpeech) {
                controls?.prepare(CoroutineScope(scope.coroutineContext + routing + LiveTrace.context()), stable.trim())
            }
            return
        }
        trace("turn.${turn.number}.final")
        provisional.discard(turn.number)
        unfinished.remove(id)
        if (id.isNotBlank()) completed.add(id)
        if (text.length > 2000) {
            skipped("too_long")
            return notice(ConversationState.Notice.Routing)
        }
        if (turn.number < accepted) return skipped("superseded")

        // Voice screen-sharing consent (with OR without 4-digit code) and stop-sharing.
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
        if (state.value.sharing && stopSharingPhrase.matches(text)) {
            stopSharing()
            return
        }
        // A complete local stop must preempt even a pending decision or a slow early gesture.
        // Check the original words before joining an earlier lead or expanding a voice rule.
        if (BilingualClauseAnalyzer.isInterruptionCue(text) || holdTask.matches(text)) {
            turn.focusing?.cancel()
            unfinished.values.forEach { it.focusing?.cancel() }
            apply(turn, text, localDecision(ConversationIntent.Cancel))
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

        if (!localCommandsOnly && turn.approval == null && !addressed.containsMatchIn(effectiveFinalText) &&
            pendingRuleLead == null && ruleEngine.allRules().isEmpty() && state.value.pendingQuestion.isBlank() &&
            research?.accept(effectiveFinalText, turn.number, allowNavigation = state.value.sharing) == true
        ) {
            LiveTrace.current()?.event("route.research", "instruction" to effectiveFinalText)
            accepted = turn.number
            turn.focusing?.cancel()
            if (acting()) release()
            clearSettledTranscript()
            return
        }

        // The first pause may have passed while the local recognizer was loading.
        if (localCommandsOnly && effectiveFinalText == text) localSwitch(turn, text, partial = false)
        // Count other work before launchRoute adds this classification to the thinking count.
        val protectWork = workInProgress(turn)
        launchRoute(thinking = true) {
            turn.focusing?.join()
            if (turn.number < accepted) return@launchRoute skipped("superseded")
            if (turn.focusUncertain) {
                if (turn.takenOver) {
                    reply(liveText("You took over during that step. Say it again to continue.",
                        "Je nam het over tijdens die stap. Zeg het nog eens om verder te gaan."))
                }
                return@launchRoute skipped("focus_uncertain")
            }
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

            // Temporary session rules: stitch split rule leads, register new rules, or expand matching voice triggers.
            val now = nowMs()
            val pendingLead = pendingRuleLead
            if (pendingLead != null) {
                pendingRuleLead = null
                val (leadText, leadAtMs) = pendingLead
                if ((turn.startedAtMs - leadAtMs) <= PENDING_LEAD_ONSET_GAP_MS &&
                    (now - leadAtMs) <= PENDING_RULE_LEAD_MAX_MS &&
                    !addressed.containsMatchIn(remaining)
                ) {
                    val normalizedLead = leadText.trimEnd('.', ',', ';', ':', ' ')
                    val stitched = ruleEngine.tryRegisterRule("$leadText $remaining")
                        ?: ruleEngine.tryRegisterRule("$normalizedLead, $remaining")
                    if (stitched != null) {
                        onRuleRegistered(stitched)
                        return@launchRoute
                    }
                }
            }

            if (!addressed.containsMatchIn(remaining)) {
                ruleEngine.tryRegisterRule(remaining)?.let { registered ->
                    onRuleRegistered(registered)
                    return@launchRoute
                }
                if (incompleteRuleOpenerPattern.matches(remaining)) {
                    LiveTrace.current()?.event("route.wait", "reason" to "rule_lead")
                    pendingRuleLead = remaining to now
                    return@launchRoute
                }
                ruleEngine.matchTrigger(remaining)?.let { ruleMatch ->
                    handleMatchedRule(turn, remaining, ruleMatch)
                    return@launchRoute
                }
            }

            // Resolve an explicit self-repair only after the whole turn has arrived.
            // Neither quoted dictation nor a mention of another app is a first command.
            val semantic = if (localCommandsOnly) null else {
                if (state.value.sharing && !addressed.containsMatchIn(remaining) && !turn.omitSpeech) {
                    controls?.prepare(CoroutineScope(scope.coroutineContext + routing + LiveTrace.context()), remaining)
                }
                val job = coroutineContext.job
                deciding[turn.number] = job
                val protected = protectWork || acting() || approvals.pending.value != null
                val decision = try {
                    decide(remaining, hadApproval = turn.approval != null, protectWork = protected)
                } finally {
                    deciding.remove(turn.number, job)
                }
                ensureActive()
                if (turn.number < accepted) return@launchRoute skipped("superseded")
                if (protected && decision.intent == null) return@launchRoute withdraw(turn, unavailable = true)
                if (decision.intent !in listOf(ConversationIntent.Start, ConversationIntent.Replace) ||
                    decision.returnGoalId != null || decision.risk != ActionRisk.Safe
                ) return@launchRoute apply(turn, remaining, decision)
                decision
            }
            val revision = localRevision(remaining)
            if (revision != null) LiveTrace.current()?.event("route.revision", "replacement" to revision)
            if ((revision != null || focused != null) &&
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
                desktop(turn, direct, semantic ?: localDecision(if (acting()) ConversationIntent.Replace else ConversationIntent.Start))
                return@launchRoute
            }
            if (localCommandsOnly) {
                skipped(if (state.value.sharing) "local_unavailable" else "not_sharing")
                if (acting() || approvals.pending.value != null) return@launchRoute
                if (!state.value.sharing) notice(ConversationState.Notice.ShareFirst)
                else if (state.value.localOnly) reply(liveText(
                    "That needs OpenAI. Only local commands are available.",
                    "Hiervoor heb ik OpenAI nodig. Alleen lokale opdrachten zijn beschikbaar.",
                ))
                else reply(liveText(
                    "Only local commands are available.",
                    "Alleen lokale opdrachten zijn beschikbaar.",
                ))
                return@launchRoute
            }
            apply(turn, remaining, checkNotNull(semantic))
        }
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
        heldGoal = null
        (LiveTrace.current() ?: debugTrace?.span(order))?.event(
            "route.interrupt", "hardStop" to BilingualClauseAnalyzer.isHardStop(text),
        )
        routing.cancelChildren()
        unfinished.values.forEach { it.focusing?.cancel() }
        approvals.invalidate()
        release()
        trace("turn.interrupt")
        if (BilingualClauseAnalyzer.isHardStop(text)) {
            goals.suspendCurrent()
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
            val earlier = grammar.matchAction(before) ?: return null
            if (isLikelyAside(before) || !(isSafeEarlyLocalAction(earlier) ||
                    earlier is LocalActionResult.Commands && earlier.commands.singleOrNull() is LiveCommand.ExcelTable)
            ) return null
            // The replacement still has to stand on its own in directLocalCommand.
            return suffix.drop(marker.value.length)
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
        if (!localCommandsOnly && isDirectClick(command) && directControlName(command) != null) return command
        val action = grammar.matchAction(command) ?: return null
        // Workbook changes require a complete utterance and stay out of the partial path.
        if (action is LocalActionResult.Commands && action.commands.singleOrNull() is LiveCommand.ExcelEdit) {
            return command
        }
        if ((afterEarlyStep || localCommandsOnly) && action is LocalActionResult.Commands &&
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

    private fun onRuleRegistered(rule: LiveRule) {
        LiveTrace.current()?.event("route.rule_registered", "kind" to rule.kind.name)
        mutable.update { it.copy(activeRules = ruleEngine.allRules()) }
        memory.add("rule", rule.rawUtterance)
        val label = when (rule.kind) {
            LiveRuleKind.VoiceTrigger -> "\"${rule.trigger}\" → ${rule.action}"
            else -> rule.action
        }
        val suffix = if (rule.requiresApproval) {
            liveText(" (still asks approval)", " (vraagt nog bevestiging)")
        } else {
            ""
        }
        reply(liveText("Rule active: $label$suffix", "Regel actief: $label$suffix"))
        onOverlaySync(state.value)
        scope.launch { refreshContextAndKeywords() }
    }

    private suspend fun handleMatchedRule(turn: Utterance, spoken: String, match: RuleMatch) {
        LiveTrace.current()?.event("route.rule", "instruction" to match.expandedInstruction)
        if (!state.value.sharing) {
            notice(ConversationState.Notice.ShareFirst)
            return
        }
        accepted = turn.number
        memory.add("user", "\n$spoken")
        if (match.localCommands != null && !match.requiresApproval && executeLocal != null) {
            executeLocal(LocalActionResult.Commands(match.localCommands), match.expandedInstruction)
            memory.operator("Ran rule \"${match.rule.trigger}\": ${match.expandedInstruction}")
            return
        }
        val risk = if (match.requiresApproval) ActionRisk.Irreversible else ActionRisk.Safe
        desktop(
            turn,
            match.expandedInstruction,
            DecisionOutput(
                forMe = true,
                route = LiveRoute.ScreenAction,
                risk = risk,
                provider = "rule_engine",
                intent = if (match.requiresApproval) ConversationIntent.Consequential else ConversationIntent.Start,
            ),
        )
    }

    internal fun fireApprovalEventRules() {
        val approveRules = ruleEngine.eventTriggerRules().filter { rule ->
            val t = rule.normalizedTrigger
            t.contains("approve") || t.contains("goedkeur")
        }
        for (rule in approveRules) {
            onRuleEvent?.invoke(rule)
        }
    }

    private fun workInProgress(turn: Utterance) =
        acting() || state.value.thinking > 0 || approvals.pending.value != null ||
            heldGoal?.order == turn.number || turn.focusing?.isActive == true ||
            unfinished.values.any { it.focusing?.isActive == true }

    private suspend fun decide(
        text: String, stableClause: String? = null, hadApproval: Boolean = false, working: Boolean = acting(),
        protectWork: Boolean = working,
    ): DecisionOutput {
        val obs = visuals.latestObservation()
        val recentVisuals = visuals.recentChanges(limit = 5).map { it.detail }.filter { it.isNotBlank() }
        val activeRules = ruleEngine.activeContextRules().map { it.action }
        val ctx = ConversationContext(
            memory = memory.context(),
            partial = stableClause != null,
            stableClause = stableClause,
            previousGoals = if (state.value.sharing) goals.choices() else emptyList(),
            pending = hadApproval || approvals.pending.value != null,
            assignments = if (!addressed.containsMatchIn(text)) emptyList()
            else handoff?.assignments().orEmpty().takeLast(8).map { it.id to it.title },
            recentVisualChanges = recentVisuals,
            openWindows = cachedOpenWindows.take(10),
            activeRules = activeRules,
            extendedIntents = true,
            pendingQuestion = state.value.pendingQuestion,
            pendingSendQuestion = memory.task.sendingMessage && state.value.pendingQuestion.isNotBlank(),
            pendingAuthority = working && (memory.task.sendingMessage || currentRisk == ActionRisk.Irreversible),
        )
        val input = DecisionInput(
            utterance = text,
            activeWindow = obs?.activeWindow.orEmpty(),
            activeProcess = obs?.activeProcess.orEmpty(),
            recentActions = memory.recent(),
            acting = working,
            alwaysOn = true,
            conversation = ctx,
            recentVisualChanges = recentVisuals,
            openWindows = cachedOpenWindows.take(10),
            activeRules = activeRules,
        )
        trace("decision.begin")
        val output = try {
            if (protectWork) withTimeoutOrNull(1_000L) { gate.evaluate(input, checkNotNull(prefs)) }
            else gate.evaluate(input, checkNotNull(prefs))
        } catch (_: Exception) {
            // A cancellation from takeover or a newer turn belongs to that turn.
            currentCoroutineContext().ensureActive()
            null
        } ?: DecisionOutput(false, LiveRoute.Ignore, ActionRisk.Safe, provider = "unavailable")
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

    private fun routeStable(
        turn: Utterance, text: String, stable: String, clause: String, prefix: String, sensitive: Boolean,
        actionable: Boolean,
    ) {
        if (!state.value.sharing || !StableClausePolicy.stillPresent(text, prefix) || text.length > 2000 ||
            hasActiveClarkLead(turn) || hasActiveRuleLead(turn) || turn.omitSpeech ||
            turn.focusUncertain || turn.executedPrefix != null || turn.focused != null ||
            matchesStableTrigger(prefix)
        ) return
        if (!sensitive && !addressed.containsMatchIn(text)) {
            controls?.prepare(CoroutineScope(scope.coroutineContext + routing + LiveTrace.context()), prefix)
        }
        provisional.offer(turn.number, prefix) {
            scope.launch(routing + LiveTrace.context(), start = CoroutineStart.UNDISPATCHED) {
                val working = workInProgress(turn)
                val result = decide(text, prefix, hadApproval = turn.approval != null, working = working)
                ensureActive()
                if (!StableClausePolicy.stillPresent(turn.latest, prefix) || turn.number < accepted || turn.takenOver ||
                    !state.value.sharing || state.value.paused || turn.number < sequence
                ) return@launch
                if (working && result.intent == null) return@launch withdraw(turn, unavailable = true)
                when (StableClausePolicy.effect(result, working)) {
                    StableClausePolicy.Effect.Wait -> return@launch
                    StableClausePolicy.Effect.Withdraw -> {
                        apply(turn, text, result.copy(intent = ConversationIntent.Cancel))
                        return@launch
                    }
                    StableClausePolicy.Effect.Redirect -> {
                        accepted = turn.number
                        // Keep the exact existing instruction, progress and task object. Only the
                        // same turn can undo this interruption, and it cannot restore send authority.
                        val canContinue = acting() && !memory.task.sendingMessage &&
                            turn.approval == null && approvals.pending.value == null &&
                            currentRisk == ActionRisk.Safe && lastInstruction.isNotBlank()
                        release()
                        replies?.cancel()
                        approvals.invalidate()
                        GoalAnchor.from(visuals.latestObservation())?.let(goals::observe)
                        if (canContinue) goals.current?.let {
                            heldGoal = HeldGoal(turn.number, lastInstruction, it, result.intent == ConversationIntent.Replace)
                        }
                        if (result.intent == ConversationIntent.Replace) {
                            goals.suspendCurrent()
                            // The final may contain only a refinement of this new request.
                            // Never feed unfinished input for the old goal back into that plan.
                            if (heldGoal == null) memory.pause()
                            mutable.update { it.copy(pendingQuestion = "") }
                            currentRisk = ActionRisk.Safe
                        }
                        memory.task.sendingMessage = false
                        controls?.clear()
                        visuals.invalidateActions("steering")
                    }
                    StableClausePolicy.Effect.Start -> if (result.intent == ConversationIntent.Start) {
                        // A reversible switch may change the foreground before the final.
                        // Remember the previous task's place while it is still visible.
                        GoalAnchor.from(visuals.latestObservation())?.let(goals::observe)
                        goals.suspendCurrent()
                    }
                }
                if (sensitive || turn.omitSpeech || turn.approval != null || result.risk != ActionRisk.Safe ||
                    isConsequentialUtterance(turn.latest) || matchesStableTrigger(prefix)
                ) return@launch
                probe(turn, stable.trim(), clause, prefix.takeIf { actionable })
            }
        }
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
            hasActiveClarkLead(turn) || isLikelyAside(text)
        ) return
        if (hasActiveRuleLead(turn)) return

        if (acting()) return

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
                turn.focusUncertain = true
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

        // 2b. A provisional decision may only start one reversible action.
        val earlyClause = earlyActionableClause?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (isConsequentialUtterance(earlyClause) ||
            addressed.containsMatchIn(earlyClause) ||
            LiveRuleEngine.looksLikeRuleStatement(earlyClause) ||
            incompleteRuleOpenerPattern.matches(earlyClause) ||
            isLikelyAside(earlyClause)
        ) return

        val matchedAction = grammar.matchAction(earlyClause.replaceFirst(redirectPrefix, ""))
        val safeEarlyAction = matchedAction?.takeIf { action ->
            when (action) {
                is LocalActionResult.Commands -> StableClausePolicy.allows(action)
                is LocalActionResult.OpenUrl -> StableClausePolicy.allowsOrigin(action.url)
                is LocalActionResult.LaunchApp -> action.executableOrUri.endsWith(".exe", true) &&
                    action.executableOrUri.none { it in ":/\\\"" }
            }
        }
        if (safeEarlyAction == null && matchedAction is LocalActionResult.LaunchApp) {
            // A custom protocol can carry an action. Only focus a unique existing window.
            focusExisting(turn, earlyClause, matchedAction.displayLabel, exactWindow = true)
            return
        }
        if (returnToWindow != null && LiveSessionController.isSimpleWindowReturn(earlyClause)) {
            turn.focusing = launchRoute {
                if (acting() || turn.number < accepted || !state.value.sharing ||
                    !turn.latest.startsWith(earlyClause, ignoreCase = true)
                ) return@launchRoute
                // A takeover can cancel this after Windows switched windows. Never repeat it.
                turn.focusUncertain = true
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
                turn.focusUncertain = true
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

    private fun focusExisting(
        turn: Utterance, earlyClause: String, bareFocus: String, process: String? = null, exactWindow: Boolean = false,
    ) {
        turn.focusing = launchRoute {
            val windows = helper.listWindows()
            val window = windows.singleOrNull {
                if (process != null) it.process.equals(process, ignoreCase = true)
                else it.process.substringBeforeLast('.').equals(bareFocus, true) || it.title.contains(bareFocus, true)
            } ?: return@launchRoute
            ensureActive()
            val query = process ?: if (exactWindow || window.title.equals(bareFocus, true)) window.title else window.process
            if (windows.count { it.title.contains(query, true) || it.process.contains(query, true) } != 1) return@launchRoute
            if (acting() || turn.number < accepted || !state.value.sharing || (window.focused && process == null) ||
                window.hwnd == 0L || !turn.latest.startsWith(earlyClause, ignoreCase = true)
            ) return@launchRoute
            accepted = turn.number
            turn.focusUncertain = true
            LiveTrace.current()?.event("route.early", "kind" to "focus", "query" to query, "alreadyFocused" to window.focused)
            if (!window.focused) focus(window, query)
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

    private fun withdraw(turn: Utterance, unavailable: Boolean = false) {
        accepted = turn.number
        heldGoal = null
        lastInstruction = ""
        approvals.invalidate()
        release()
        replies?.cancel()
        unfinished.values.filter { it.number <= turn.number }.forEach { it.focusing?.cancel() }
        research?.dismiss()
        goals.suspendCurrent()
        currentRisk = ActionRisk.Safe
        mutable.update { it.copy(pendingQuestion = "") }
        memory.steer("cancel", "")
        reply(if (unavailable) liveText(
            "Task stopped. I can’t understand corrections right now.",
            "Taak gestopt. Ik kan correcties nu niet begrijpen.",
        ) else liveText("Task stopped. Still listening.", "Taak gestopt. Ik luister nog."))
    }

    private fun apply(turn: Utterance, text: String, decision: DecisionOutput) {
        LiveTrace.current()?.event("route.apply", "intent" to decision.intent?.name, "provider" to decision.provider)
        when (val intent = decision.intent) {
            null -> notice(ConversationState.Notice.Routing)
            ConversationIntent.Clarify -> {
                if (decision.clarifyClark) {
                    // This is a question, never a handoff or a change to the desktop goal.
                    reply(liveText("Should I give that to Clark?", "Zal ik dat aan Clark geven?"),
                        if (state.value.pendingQuestion.isBlank()) ConversationState.ReplyKind.Question
                        else ConversationState.ReplyKind.Message)
                    return
                }
                // A vague aside must never cancel or redirect an action in progress.
                if (acting() || state.value.pendingQuestion.isNotEmpty()) return
                accepted = turn.number
                memory.steer("start", text)
                currentRisk = if (isConsequentialUtterance(text)) ActionRisk.Irreversible else decision.risk
                memory.add("user", text)
                reply(liveText("What should I do with that?", "Wat wil je dat ik daarmee doe?"), ConversationState.ReplyKind.Question)
            }
            ConversationIntent.Ignore, ConversationIntent.SideTalk -> {
                heldGoal?.takeIf { it.order == turn.number }?.let { held ->
                    heldGoal = null
                    if (!turn.takenOver && !acting() && !state.value.paused && state.value.sharing &&
                        approvals.pending.value == null && !memory.task.sendingMessage && memory.hasGoal()
                    ) {
                        if (goals.current == null) goals.begin(held.instruction, false, held.goal)
                        goals.propose(null)
                        execute(held.instruction, localDecision(ConversationIntent.Correct).copy(resumeFromObservation = true))
                    }
                }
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
            ConversationIntent.Rule -> {
                val ruleText = decision.ruleUtterance ?: text
                val registered = ruleEngine.tryRegisterRule(ruleText)
                if (registered != null) {
                    onRuleRegistered(registered)
                } else {
                    notice(ConversationState.Notice.Routing)
                }
            }
            ConversationIntent.Cancel -> withdraw(turn)
            ConversationIntent.Question -> {
                if (whatChangedPhrase.containsMatchIn(text)) {
                    val secs = windowSecondsPhrase.find(text)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 300) ?: 15
                    val summary = visuals.describeWhatChanged(sinceSeconds = secs)
                    memory.add("question", text)
                    memory.add("answer", summary)
                    reply(summary)
                    return
                }
                val seconds = secondsAgoPhrase.find(text)?.groupValues?.get(1)?.toInt()
                val earlier = seconds?.let { recalled(it) }
                if (seconds != null && earlier == null) mutable.update { it.copy(missed = true) }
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
        val recent = visuals.recentChanges(limit = 2)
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

    private fun desktop(turn: Utterance, text: String, decision: DecisionOutput) {
        if (!state.value.sharing) return notice(ConversationState.Notice.ShareFirst)
        val returning = decision.returnGoalId?.let { goals.find(it) ?: return notice(ConversationState.Notice.Routing) }
        research?.leaveForDesktop()
        val currentlyActing = acting()
        val replaced = heldGoal?.takeIf { it.order == turn.number }?.replaced == true
        heldGoal = null
        val standaloneLocal = LiveSessionController.matchesBackToLocation(text) ||
            grammar.matchAction(text) != null
        val correction = when {
            returning != null || replaced -> false
            decision.intent == ConversationIntent.Replace || decision.intent == ConversationIntent.Retarget -> false
            decision.intent == ConversationIntent.SendMessage -> currentlyActing || state.value.pendingQuestion.isNotBlank()
            // After a stop there is nothing left to correct. Start fresh so the stopped work stays context only.
            decision.intent == ConversationIntent.Correct ->
                state.value.pendingQuestion.isNotBlank() || currentlyActing || (!standaloneLocal && memory.hasGoal())
            currentlyActing && decision.intent == ConversationIntent.Start && !standaloneLocal -> true
            else -> false
        }
        GoalAnchor.from(visuals.latestObservation())?.let(goals::observe)
        visuals.invalidateActions("steering")
        val goal = memory.steer(if (correction) "correct" else "start", text) ?: return
        goals.begin(text, correction, returning)
        if (currentlyActing || turn.approval != null || returning != null) controls?.clear()
        // An ordinary correction can withdraw the request. Only the semantic send decision
        // can keep the countdown on a clarification, never the previous risk level alone.
        memory.task.sendingMessage = decision.intent == ConversationIntent.SendMessage && turn.approval == null
        accepted = turn.number
        mutable.update { it.copy(pendingQuestion = "", reply = "", notice = null) }
        replies?.cancel()
        memory.add("user", "\n$text")
        approvals.invalidate()
        currentRisk = when {
            decision.intent == ConversationIntent.Retarget -> ActionRisk.Irreversible
            correction && currentRisk == ActionRisk.Irreversible -> currentRisk
            decision.intent != ConversationIntent.ReadOnly && isConsequentialUtterance(text) -> ActionRisk.Irreversible
            else -> decision.risk
        }
        val pendingLaunch = turn.executedPrefix.takeIf { turn.waitingForWindow }
        LiveTrace.current()?.event(
            "route.desktop", "intent" to decision.intent?.name, "correction" to correction,
            "instruction" to goal.instruction, "prefix" to turn.executedPrefix, "risk" to currentRisk.name,
        )
        lastInstruction = goal.instruction
        execute(goal.instruction, decision.copy(risk = currentRisk, pendingLaunch = pendingLaunch))
    }

    fun reply(text: String, kind: ConversationState.ReplyKind = ConversationState.ReplyKind.Message) {
        LiveTrace.current()?.event("route.reply", "kind" to kind.name, "text" to text)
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

    private fun recalled(seconds: Int) =
        (visuals.recallSecondsAgo(seconds) as? VisualRecallResult.Found)?.frame

    fun stopSharing() {
        if (!state.value.sharing) return
        debugTrace?.span()?.event("screen.sharing", "enabled" to false)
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
        goals.clear()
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
                mutable.update { it.copy(missed = true) }
                return@launchRoute
            }
            val image = frame?.jpeg ?: context?.imageJpeg
            val response = answer(question, image?.let { Base64.getEncoder().encodeToString(it) })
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
        recall.clear()
        memory.clear()
        goals.clear()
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
