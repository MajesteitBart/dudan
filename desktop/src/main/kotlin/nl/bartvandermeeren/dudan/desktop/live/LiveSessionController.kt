package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.desktop.liveText
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import okhttp3.OkHttpClient

/**
 * Coordinates the unified Dudan Live engine on Windows:
 * - Single low-latency realtime conversation engine (`gpt-live-transcribe` + `gpt-6-luna` Decisions +
 *   `gpt-6.1-terra` warm persistent WebSocket planner + Windows UI Automation + native multi-step leases)
 * - One Compose status bar plus a native cursor companion and window-anchored annotations
 * - Tier 1 (~1 ms) local grammar, URL/app launch, window tiling, back-navigation & temporary rules
 * - Tier 2.5 (~180-250 ms) UIA + Luna target selector with live bounds validation
 * - Tier 3 streaming Terra / Astra planner with fluid multi-step execution & bounded token budget
 * - Local safety: Esc×2 instant kill, physical mouse/keyboard takeover, real approval gates for
 *   irreversible/sensitive actions (never blocking Enter in search bars or normal Drags)
 */
class LiveSessionController(
    private val scope: CoroutineScope,
    private val helper: LiveHelper,
    private val decisionGate: DecisionBackend,
    private val planner: StreamingPlanner,
    private val transcriber: SpeechTranscriber,
    mic: MicRecorder? = null,
    alwaysOn: AlwaysOnListener? = null,
    val budget: LiveTokenBudget = LiveTokenBudget(),
    private val prefsProvider: () -> LivePrefs,
    private val assistantNameProvider: () -> String = { "Assistant" },
    private val onUpdateSpeed: (CursorSpeed) -> Unit = {},
    private val onAskAgent: (prompt: String, screen: PreparedImage?) -> Unit = { _, _ -> },
    private val confirmCountdownMs: Long = 3_000L,
    private val handoff: LiveHandoff? = null,
    speechFactory: ((String, (SpeechEvent) -> Unit) -> RealtimeSpeech)? = null,
    targetSelector: LunaTargetSelector? = null,
    diagnosticsDir: File? = null,
    researchClient: OkHttpClient? = null,
    private val cueModelDir: File? = System.getProperty("jpackage.app-path")?.let { File(File(it).parentFile, "app/live-asr") },
) {
    private val diagnostics = diagnosticsDir?.let { LiveDiagnostics(scope, it) }
    internal val debugTrace = diagnosticsDir?.let { LiveTrace(scope, it) }
    internal val debugEnabled = MutableStateFlow(false)

    init {
        (helper as? NativeHelperClient)?.frameTrace = debugTrace
    }

    internal fun setDebugEnabled(enabled: Boolean) {
        if (debugEnabled.value == enabled) return
        debugEnabled.value = enabled
        if (!enabled) stopTrace("disabled")
        else if (conversation.active) beginTrace("in_progress")
    }

    private var inputRecording: Job? = null
    private var inputInterval = 0L

    private fun beginTrace(source: String) {
        if (!debugEnabled.value) return
        debugTrace?.start(prefsProvider())
        inputRecording?.cancel()
        val span = debugTrace?.span() ?: return
        span.event("recording", "source" to source, "demo" to demoMode.value)
        if (source == "shortcut" || "input_activity" !in helper.capabilities) return
        inputRecording = scope.launch {
            conversation.state.map { it.active && it.sharing && !it.paused }.distinctUntilChanged().collectLatest { shared ->
                if (!shared) return@collectLatest
                val interval = ++inputInterval
                while (currentCoroutineContext().isActive) {
                    try {
                        val batch = helper.inputActivity(interval)
                        currentCoroutineContext().ensureActive()
                        if (batch != null) span.event("input.activity", "batch" to batch)
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        span.event("input.unavailable", "cause" to e.javaClass.simpleName)
                    }
                    delay(200)
                }
            }
        }
    }

    private fun stopTrace(reason: String) {
        inputRecording?.cancel()
        inputRecording = null
        debugTrace?.span()?.let { span ->
            val usage = budget.snapshot()
            span.event("usage.meter", "inputTokens" to usage.inputTokens, "outputTokens" to usage.outputTokens,
                "cachedTokens" to usage.cachedInputTokens, "estimatedUsd" to usage.estimatedCostUsd,
                "audioSeconds" to usage.audioSeconds, "images" to usage.imageFrames)
            if (activeJob?.isActive == true) span.event("execution.cancel", "reason" to reason,
                "execution" to executionGeneration.get(), "active" to true)
        }
        debugTrace?.stop(reason)
    }

    private fun trace(stage: String) {
        diagnostics?.event(stage)
        if (!debugEnabled.value) return
        when {
            stage == "session.start" -> beginTrace("live")
            stage.startsWith("session.stop.") -> stopTrace(stage.substringAfter("session.stop."))
            else -> (LiveTrace.current() ?: debugTrace?.span())?.event("stage", "name" to stage)
        }
    }

    private fun standaloneTrace(turn: Long): TraceSpan? {
        if (!debugEnabled.value || conversation.active) return null
        if (debugTrace?.span() == null) beginTrace("shortcut")
        return debugTrace?.span(turn)
    }

    private val transport = ResearchTransport(prefsProvider, budget, researchClient ?: OkHttpClient(), ::trace)
    private val research = LiveResearch(
        scope, SourceResearch(transport, transport::complete),
        enabled = {
            val prefs = prefsProvider()
            prefs.enabled && prefs.openAiApiKey.isNotBlank() && prefs.decisionProvider == DecisionProvider.OpenAiDecisions &&
                StreamingPlanner.isOfficialOpenAiOrigin(prefs.plannerBaseUrl)
        },
        trace = ::trace,
        visit = ::visitResearchSource,
    )
    internal val researchPanel: StateFlow<ResearchPanel?> = research.panel
    fun dismissResearch() = research.dismiss()
    internal suspend fun researchImage(url: String): ByteArray? = transport.image(url)

    private var cues: LocalSpeechCues? = null
    val hasLocalSpeechModel get() = cueModelDir?.resolve("tokens.txt")?.isFile == true

    private fun openCues() {
        if (!prefsProvider().localSpeechCues) return
        val dir = cueModelDir?.takeIf { it.isDirectory } ?: return
        if (cues != null) return
        lateinit var listener: LocalSpeechCues
        listener = LocalSpeechCues(
            dir,
            onCue = { cue ->
                scope.launch {
                    if (listener === cues && conversation.interrupt(cue)) trace("cues.accepted")
                }
            },
            onStatus = { trace("cues.$it") },
        )
        cues = listener
    }

    internal fun speechConfig(): RealtimeSpeechConfig {
        openCues()
        val local = cues
        val snap = conversation.snapListener()
        return RealtimeSpeechConfig(
            onSessionUpdate = { payload -> debugTrace?.span()?.event("speech.config", "payload" to TraceJson(payload)) },
            onServerStatus = { type, item, code ->
                debugTrace?.span()?.event("speech.server", "type" to type, "itemId" to item, "code" to code)
            },
            microphoneDevice = prefsProvider().microphoneDevice,
            onStage = {
                // A rejected handshake must not load a second copy of the offline model.
                if (it == SpeechStage.OpeningMicrophone) local?.start()
                trace("speech." + it.name)
            },
            onPcmFrame = snap,
            onMeasuredFrame = local?.let { it::feed },
        )
    }


    private val mic: MicRecorder = mic ?: MicRecorder { openAlwaysOnPcmSource(prefsProvider().microphoneDevice) }
    private val alwaysOn: AlwaysOnListener = alwaysOn ?: AlwaysOnListener(
        pcmSourceFactory = { openAlwaysOnPcmSource(prefsProvider().microphoneDevice) },
    )
    val grammar = LocalCommandGrammar()
    private val controls = LiveControlsLookup(helper)

    private val lunaTargetSelector: LunaTargetSelector by lazy {
        targetSelector ?: LunaTargetSelector(OkHttpClient(), budget.egress)
    }

    internal data class Overlay(
        val state: String,
        val caption: String,
        val monitor: HelperMonitor?,
        val progress: Float? = null,
    )

    internal val pointerVisible = helper.pointerVisible
    internal val overlay = MutableStateFlow<Overlay?>(null)
    internal val audioLevel = MutableStateFlow(0f)
    private val _state = MutableStateFlow(LiveUiState())
    val state: StateFlow<LiveUiState> = _state.asStateFlow()

    @Volatile private var knownMonitors: List<HelperMonitor> = emptyList()
    @Volatile private var lastActiveGoal: String = ""
    @Volatile private var lastCapturedMonitor: Int? = null
    @Volatile private var lastTiledMonitor: Int? = null
    @Volatile private var lastTiledAtMs: Long = 0L
    @Volatile private var rejectedMonitors: Set<Int> = emptySet()
    @Volatile private var pendingClarificationGoal: String? = null
    @Volatile private var activeTaskTitle: String = ""
    @Volatile private var activeJob: Job? = null
    @Volatile private var transcriptionJob: Job? = null
    @Volatile private var cancelledReason: String? = null
    @Volatile private var alwaysOnPaused: Boolean = false
    @Volatile private var hotkeyDownAtMs: Long = 0L
    @Volatile private var hotkeyStartedPttMic: Boolean = false
    @Volatile private var hotkeyTemporarilyUnpaused: Boolean = false
    @Volatile private var lastConversationPrefs: LivePrefs? = null
    @Volatile private var lastConversationAllowApi: Boolean = false
    @Volatile private var lastAlwaysOnMicDevice: String? = null
    private val serviceGeneration = AtomicLong(0L)
    private val executionGeneration = AtomicLong(0L)
    private val actionGeneration = AtomicLong(0L)
    private val sttGeneration = AtomicLong(0L)
    private val hotkeyGeneration = AtomicLong(0L)
    private val annotationSeq = AtomicLong(0L)
    private val speechActive = AtomicBoolean(false)
    private val transcriptionInFlight = AtomicBoolean(false)
    private var hotkeyOverlayJob: Job? = null
    private var eventCollectorJob: Job? = null
    private var idleWatchdogJob: Job? = null
    private var plannerWarmup: Job? = null

    private val memory = LiveMemory()
    private val approvals = LiveApprovals()
    val approval = approvals.pending
    internal val demoMode = MutableStateFlow(false)

    fun setDemoMode(enabled: Boolean) {
        demoMode.value = enabled
        if (helper.isRunning) scope.launch { runCatching { helper.overlayCapture(enabled) } }
    }

    fun sendNow(id: Long) {
        if (approval.value?.let { it.id == id && it.sendMessage } == true) approvals.respond(id, true)
    }

    suspend fun armSendKey(id: Long, enabled: Boolean) {
        if (enabled && approval.value?.id != id) return
        try {
            helper.sendKey(id, enabled)
        } catch (e: Exception) {
            if (enabled) approvals.respond(id, false)
            if (e is CancellationException) throw e
        }
    }

    fun respond(id: Long, allow: Boolean) = approvals.respond(id, allow)
    fun respond(approvalId: String, allow: Boolean) {
        approvalId.toLongOrNull()?.let { approvals.respond(it, allow) }
    }

    internal val conversation = LiveConversation(
        scope = scope,
        helper = helper,
        memory = memory,
        factory = speechFactory ?: { apiKey, event ->
            OpenAiRealtimeSpeech(apiKey = apiKey, onEvent = event, config = speechConfig(), egress = budget.egress)
        },
        trace = ::trace,
        debugTrace = debugTrace,
        research = research,
        resetCues = { cues?.reset() },
        stopCues = { cues?.close(); cues = null },
        localSpeech = cueModelDir?.takeIf { hasLocalSpeechModel }?.let { dir ->
            { event ->
                LocalRealtimeSpeech(dir, prefsProvider().microphoneDevice, event) { trace("local.$it") }
            }
        },
        gate = decisionGate,
        approvals = approvals,
        acting = { activeJob?.isActive == true },
        release = ::releaseOperator,
        execute = { goal, decision -> startExecution(goal, 0, false, decision) },
        focus = ::focusEarly,
        answer = { text, image -> answerQuestion(text, image) },
        answerCurrent = { text, frame -> answerQuestion(text, frame.jpegB64, annotationFrame = frame) },
        handoff = handoff,
        grammar = grammar,
        budget = budget,
        onAudioLevel = { level -> audioLevel.value = level },
        executeLocal = ::executeEarlyLocalAction,
        returnToWindow = { clause ->
            earlyAction { tryMemoryBackNavigation(clause, clause, 0L, System.nanoTime(), nextExecutionGen()) }
        },
        controls = controls,
        onOverlaySync = ::syncUnifiedOverlayFromConversation,
        ruleEngine = LiveRuleEngine(OpenAiSessionRuleModel(researchClient ?: OkHttpClient(), budget)),
    )

    private fun releaseOperator() {
        cancelActive("changed_plan")
        // Never close StreamingPlanner's persistent warm WebSocket during mid-stream redirects!
        if (!conversation.active) {
            overlay.value = null
            plannerWarmup?.cancel()
            plannerWarmup = null
            planner.close()
        }
        if (!conversation.state.value.sharing) {
            lastActiveGoal = ""
            pendingClarificationGoal = null
            lastCapturedMonitor = null
            lastTiledMonitor = null
            lastTiledAtMs = 0L
            rejectedMonitors = emptySet()
            if (!conversation.active) {
                budget.resetAll()
                _state.update {
                    it.copy(
                        lastTranscript = "",
                        lastTelemetry = null,
                        recentLogs = emptyList(),
                        sessionUsage = budget.snapshot(),
                    )
                }
            }
        }
    }

    /** Respects user's LivePrefs (planner model, tier, reasoning effort, decision provider, confirmation). */
    private fun sessionPrefs(): LivePrefs = prefsProvider()

    fun startConversation(allowApiPlanning: Boolean = false, shareImmediately: Boolean = true) {
        val prefs = prefsProvider()
        if (!prefs.enabled || conversation.active) return
        if (!helper.isRunning) return helperUnavailable()
        if (!prefs.chatGpt.hasDirectTokenSharing && !allowApiPlanning) {
            conversation.notice(ConversationState.Notice.Funding)
            return
        }
        cancelActive("changed_plan")
        hotkeyGeneration.incrementAndGet()
        hotkeyOverlayJob?.cancel()
        hotkeyOverlayJob = null
        hotkeyStartedPttMic = false
        hotkeyTemporarilyUnpaused = false
        alwaysOnPaused = false
        alwaysOn.stop()
        lastAlwaysOnMicDevice = null
        mic.cancel()
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        val effectivePrefs = sessionPrefs()
        _state.update {
            it.copy(
                alwaysOnPaused = false,
                phase = LivePhase.Listening,
                statusText = liveText("Listening", "Luisteren"),
                distilledTask = "",
            )
        }
        // Pre-warm Terra/Astra persistent WebSocket in parallel with realtime STT connection.
        plannerWarmup?.cancel()
        plannerWarmup = scope.launch { planner.prewarm(effectivePrefs.forLiveStep(stalled = false)) }
        lastConversationPrefs = effectivePrefs
        lastConversationAllowApi = allowApiPlanning
        conversation.start(effectivePrefs, shareImmediately = shareImmediately)
        syncUnifiedOverlayFromConversation(conversation.state.value)
    }

    fun stopConversation() {
        val wasActive = conversation.active
        lastConversationPrefs = null
        lastConversationAllowApi = false
        hotkeyTemporarilyUnpaused = false
        alwaysOnPaused = false
        conversation.stop()
        val prefs = prefsProvider()
        _state.update {
            it.copy(
                alwaysOnPaused = false,
                phase = if (prefs.enabled && helper.isRunning) LivePhase.Idle else LivePhase.Off,
                statusText = if (prefs.enabled && helper.isRunning) "Ready" else "Off",
                distilledTask = "",
                sessionUsage = budget.snapshot(),
            )
        }
        if (wasActive && helper.isRunning) {
            scope.launch {
                runCatching { helper.ringClear() }
                runCatching { helper.overlayAnnotations(emptyList(), mode = "clear") }
                runCatching { clearOverlay() }
            }
        }
    }

    fun toggleLiveSession(allowApiPlanning: Boolean = true, shareImmediately: Boolean = true) {
        if (conversation.active) {
            stopConversation()
            return
        }
        val prefs = prefsProvider()
        if (!prefs.enabled) return
        if (helper.isRunning) {
            startConversation(allowApiPlanning = allowApiPlanning, shareImmediately = shareImmediately)
        } else {
            scope.launch {
                val started = runCatching { helper.start() }.getOrDefault(false)
                if (!started && isActive && !conversation.active) return@launch helperUnavailable()
                if (started && !conversation.active && prefsProvider().enabled) {
                    if (demoMode.value) runCatching { helper.overlayCapture(true) }
                    if (eventCollectorJob?.isActive != true) {
                        eventCollectorJob = scope.launch {
                            helper.events.collect { onHelperEvent(it) }
                        }
                    }
                    startConversation(allowApiPlanning = allowApiPlanning, shareImmediately = shareImmediately)
                }
            }
        }
    }

    private fun helperUnavailable() {
        trace("helper.start-failed")
        _state.update { it.copy(phase = LivePhase.Error, helperRunning = false, statusText =
            liveText("Live couldn’t start. Try again.", "Live kon niet starten. Probeer het opnieuw.")) }
        conversation.notice(ConversationState.Notice.Helper)
    }

    fun removeRule(id: String) = conversation.removeRule(id)

    fun dismissClarkNotification(id: String) = conversation.dismissClarkNotification(id)

    private fun syncUnifiedOverlayFromConversation(conv: ConversationState) {
        if (!conv.active || !helper.isRunning || activeJob?.isActive == true) return
        scope.launch {
            if (!conversation.active || activeJob?.isActive == true) return@launch
            runCatching {
                helper.overlayUpdateRich(
                    state = if (conv.paused) "waiting" else "listening",
                    caption = "",
                    monitor = lastCapturedMonitor,
                    micPaused = conv.paused,
                )
            }
        }
    }

    private suspend fun clearOverlay() {
        overlay.value = null
        audioLevel.value = 0f
        helper.overlayClear()
    }

    private suspend fun updateOverlay(
        state: String, caption: String,
        targetX: Int? = null, targetY: Int? = null,
        highlight: IntArray? = null,
        countdownMs: Long? = null, countdownTotalMs: Long? = null,
        subPill: String? = null,
        monitor: Int? = null,
    ) {
        val screen = knownMonitors.find { it.index == (monitor ?: lastCapturedMonitor) }
        val progress = countdownMs?.let { it.toFloat() / (countdownTotalMs ?: it).coerceAtLeast(1L) }
        val title = if (state == "acting" || state == "working") activeTaskTitle.ifBlank { caption } else caption
        overlay.value = Overlay(state, subPill ?: title, screen, progress)
        helper.overlayUpdate(state, caption, targetX, targetY, highlight = highlight, monitor = monitor)
    }

    private fun nextExecutionGen(): Long =
        executionGeneration.incrementAndGet().also { cancelledReason = null }

    private suspend fun <T> earlyAction(block: suspend () -> T): T {
        val job = currentCoroutineContext()[Job]
        activeJob = job
        try {
            return block()
        } finally {
            if (activeJob === job) activeJob = null
        }
    }

    /** The source page and the result cards load concurrently. A visit never retries input. */
    private suspend fun visitResearchSource(url: String, reuse: HelperCursorInfo?): HelperCursorInfo? {
        if (!helper.isRunning || activeJob?.isActive == true ||
            (conversation.active && (!conversation.state.value.sharing || conversation.state.value.paused))
        ) return null
        val exec = nextExecutionGen()
        val gen = actionGeneration.incrementAndGet()
        try {
            val window = helper.cursorInfo()
            checkExecutionCurrent(exec)
            currentCoroutineContext().ensureActive()
            if (window.foregroundHwnd == 0L) return null
            if (reuse != null && (window.foregroundHwnd != reuse.foregroundHwnd ||
                    window.activeWindow != reuse.activeWindow || window.activeProcess != reuse.activeProcess)
            ) {
                trace("research.browser-changed")
                return null
            }
            val open = try {
                helper.setActing(true, gen)
                runWithTurnLease(gen, maxSteps = 4) {
                    checkExecutionCurrent(exec)
                    currentCoroutineContext().ensureActive()
                    helper.visitPublicSource(url, window, gen, reuseTab = reuse != null, trace = ::trace)
                }
            } finally {
                if (isExecutionCurrent(exec)) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching { helper.setActing(false, gen) }
                }
            }
            trace(if (open) "research.browser-input" else "research.browser-unavailable")
            if (!open) return null
            val loaded = helper.awaitSourceWindow(url, window)
            trace(if (loaded == null) "research.browser-unconfirmed" else "research.browser-visible")
            return loaded
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            trace("research.browser-failed")
            return null
        }
    }

    private suspend fun focusEarly(target: HelperWindow, query: String) = earlyAction {
        val exec = nextExecutionGen()
        val gen = actionGeneration.incrementAndGet()
        try {
            helper.setActing(true, gen)
            checkExecutionCurrent(exec)
            val window = runWithTurnLease(gen, maxSteps = 2, allowHwndChange = true) {
                checkExecutionCurrent(exec)
                helper.focusWindow(query, gen)
            }
            checkExecutionCurrent(exec)
            check(window.hwnd == target.hwnd) { "Focus target changed" }
            lastCapturedMonitor = window.monitorIndex
            memory.recordLocation(window.title, window.process, window.hwnd)
        } finally {
            if (isExecutionCurrent(exec)) runCatching { helper.setActing(false, gen) }
        }
    }

    private suspend fun executeEarlyLocalAction(action: LocalActionResult, clause: String) = earlyAction {
        val exec = nextExecutionGen()
        val prefs = sessionPrefs()
        val started = System.nanoTime()
        try {
            executeLocalActionTurn(
                action = action,
                utterance = clause,
                sttMs = 0L,
                turnStarted = started,
                prefs = prefs,
                execGen = exec,
            )
        } finally {
            if (exec == executionGeneration.get()) {
                activeTaskTitle = ""
                overlay.value = null
                if (_state.value.phase == LivePhase.Acting) returnToRestingOverlay(exec)
            }
        }
    }

    private suspend fun answerQuestion(
        text: String, image: String?, currentViewOnly: Boolean = false, annotationFrame: HelperFrame? = null,
    ): String {
        val effectivePrefs = sessionPrefs()
        val targets = if (annotationFrame != null && conversation.state.value.sharing &&
            "uia" in helper.capabilities && annotationFrame.foregroundHwnd != 0L
        ) controls.query(annotationFrame.foregroundHwnd)?.elements.orEmpty().filter {
            it.hwnd == annotationFrame.foregroundHwnd
        } else emptyList()
        val request = PlannerRequest(
            goal = text,
            frame = annotationFrame ?: HelperFrame(jpegB64 = image.orEmpty()),
            uiElements = targets.map { it.toSummary() },
            windows = emptyList(),
            history = if (currentViewOnly) emptyList() else memory.recent(),
            iteration = 0,
            sessionSummary = if (currentViewOnly) "" else memory.context(includeLocations = false),
            readOnly = true,
            visualSummary = if (!currentViewOnly && conversation.state.value.sharing) conversation.visuals.taskSummary() else "",
            activeRules = conversation.ruleEngine.activeContextRules().map { it.action },
        )
        var answer = ""
        planner.readOnlyPlanner().streamPlan(request, effectivePrefs.forLiveStep(stalled = false)).collect { event ->
            when (event) {
                is PlannerEvent.Command -> when (val cmd = event.command) {
                    is LiveCommand.Done -> answer = cmd.summary
                    is LiveCommand.Say -> answer = cmd.text
                    is LiveCommand.AskUser -> answer = cmd.question
                    is LiveCommand.Annotate -> if (answer.isBlank() && annotationFrame != null &&
                        conversation.state.value.sharing && cmd.isAnswerNote()
                    ) {
                        answer = cmd.label
                        helper.showAnswerNote(cmd, "ann_${annotationSeq.incrementAndGet()}", annotationFrame, targets)
                            ?.let { trace("annotation.visible.${it}ms") }
                    }
                    else -> Unit
                }
                is PlannerEvent.Complete -> {
                    budget.recordPlannerTurn(
                        distilledTask = "",
                        actualInputTokens = event.inputTokens,
                        actualOutputTokens = event.outputTokens,
                        framesSent = if (image == null) 0 else 1,
                        cachedInputTokens = event.cachedInputTokens ?: 0L,
                        model = effectivePrefs.forLiveStep(stalled = false).plannerModel.ifBlank { LivePrefs.DEFAULT_PLANNER_MODEL },
                    )
                    _state.update { it.copy(sessionUsage = budget.snapshot()) }
                }
                else -> Unit
            }
        }
        return answer.also { check(it.isNotBlank()) }
    }

    fun applyPrefs(prefs: LivePrefs) {
        if (conversation.active && !conversation.matches(prefs)) {
            val prev = lastConversationPrefs
            val wasSharing = conversation.state.value.sharing
            val prevAllowApi = lastConversationAllowApi
            val restartForMicOnly = prev != null &&
                prev.microphoneDevice != prefs.microphoneDevice &&
                prev.enabled == prefs.enabled &&
                prev.activationMode == prefs.activationMode &&
                prev.chatGpt.subject == prefs.chatGpt.subject &&
                prev.chatGpt.hasDirectTokenSharing == prefs.chatGpt.hasDirectTokenSharing &&
                prev.openAiApiKey == prefs.openAiApiKey
            stopConversation()
            if (restartForMicOnly && prefs.enabled && helper.isRunning) {
                startConversation(allowApiPlanning = prevAllowApi, shareImmediately = wasSharing)
                return
            }
        }
        if (conversation.active) return
        if (!prefs.enabled) {
            stopService()
            return
        }
        if (prefs.activationMode == LiveActivationMode.AlwaysOn) {
            // Re-arm listening whenever the user explicitly switches into Always-on mode.
            if (!alwaysOn.isRunning() && _state.value.phase != LivePhase.Waiting && !alwaysOnPaused) {
                alwaysOnPaused = false
            }
        } else {
            alwaysOnPaused = false
        }

        val svcGen = serviceGeneration.incrementAndGet()
        scope.launch {
            val started = helper.start()
            if (svcGen != serviceGeneration.get() || !prefsProvider().enabled) {
                if (!prefsProvider().enabled) helper.close()
                return@launch
            }
            if (!started) {
                _state.update {
                    it.copy(
                        phase = LivePhase.Error,
                        helperRunning = false,
                        statusText = "Could not start dudan-live-helper.exe",
                    )
                }
                return@launch
            }
            if (eventCollectorJob?.isActive != true) {
                eventCollectorJob = scope.launch {
                    helper.events.collect { onHelperEvent(it) }
                }
            }
            runCatching {
                helper.configure(
                    hotkey = prefs.hotkey,
                    inkRgb = LivePrefs.parseHexColor(prefs.overlayInkHex, 0xF3F5F8),
                    bgRgb = LivePrefs.parseHexColor(prefs.overlayBgHex, 0x12151C),
                    accentRgb = LivePrefs.parseHexColor(prefs.overlayAccentHex, 0x0285FF),
                )
            }
            if (svcGen != serviceGeneration.get() || !prefsProvider().enabled) {
                if (!prefsProvider().enabled) helper.close()
                return@launch
            }
            if (demoMode.value) runCatching { helper.overlayCapture(true) }
            syncAlwaysOnState(prefsProvider())
        }
    }

    fun setAlwaysOnPaused(paused: Boolean, reasonCaption: String? = null) {
        if (conversation.active) {
            alwaysOnPaused = paused
            conversation.setPaused(paused)
            val note = if (paused) {
                reasonCaption ?: liveText("Listening paused", "Luisteren gepauzeerd")
            } else {
                liveText("Listening", "Luisteren")
            }
            _state.update {
                it.copy(
                    alwaysOnPaused = paused,
                    phase = if (paused) LivePhase.Idle else LivePhase.Listening,
                    statusText = note,
                )
            }
            syncUnifiedOverlayFromConversation(conversation.state.value)
            return
        }
        alwaysOnPaused = paused
        _state.update { it.copy(alwaysOnPaused = paused) }
        val prefs = prefsProvider()
        if (!prefs.enabled || prefs.activationMode != LiveActivationMode.AlwaysOn) return

        scope.launch {
            if (paused) {
                alwaysOn.stop()
                speechActive.set(false)
                if (transcriptionInFlight.getAndSet(false)) {
                    sttGeneration.incrementAndGet()
                    transcriptionJob?.cancel()
                    transcriptionJob = null
                }
                idleWatchdogJob?.cancel()
                idleWatchdogJob = null
                val note = reasonCaption ?: "Listening paused"
                _state.update { it.copy(phase = LivePhase.Idle, statusText = note, distilledTask = "") }
                runCatching { updateOverlay("done", note) }
                delay(900)
                if (alwaysOnPaused && activeJob?.isActive != true) {
                    runCatching { clearOverlay() }
                }
            } else {
                syncAlwaysOnState(prefs)
            }
        }
    }

    fun toggleAlwaysOnPaused() {
        if (conversation.active) {
            setAlwaysOnPaused(!conversation.state.value.paused)
        } else {
            setAlwaysOnPaused(!alwaysOnPaused)
        }
    }

    fun resetSessionContext() {
        stopConversation()
        budget.resetAll()
        planner.close()
        lastActiveGoal = ""
        lastCapturedMonitor = null
        lastTiledMonitor = null
        lastTiledAtMs = 0L
        rejectedMonitors = emptySet()
        pendingClarificationGoal = null
        _state.update { it.copy(sessionUsage = budget.snapshot()) }
        appendLog("Session context and token meter reset")
    }

    fun stopService() {
        stopTrace("service_stop")
        research.dismiss()
        stopConversation()
        clearStandaloneReply()
        serviceGeneration.incrementAndGet()
        executionGeneration.incrementAndGet()
        sttGeneration.incrementAndGet()
        hotkeyGeneration.incrementAndGet()
        val cancelGen = actionGeneration.incrementAndGet()
        cancelledReason = "disabled"
        speechActive.set(false)
        transcriptionInFlight.set(false)
        hotkeyOverlayJob?.cancel()
        hotkeyOverlayJob = null
        hotkeyStartedPttMic = false
        hotkeyTemporarilyUnpaused = false
        hotkeyDownAtMs = 0L
        transcriptionJob?.cancel()
        transcriptionJob = null
        activeJob?.cancel()
        activeJob = null
        activeTaskTitle = ""
        alwaysOn.stop()
        lastAlwaysOnMicDevice = null
        mic.cancel()
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        eventCollectorJob?.cancel()
        eventCollectorJob = null
        alwaysOnPaused = false
        lastActiveGoal = ""
        lastCapturedMonitor = null
        lastTiledMonitor = null
        lastTiledAtMs = 0L
        rejectedMonitors = emptySet()
        pendingClarificationGoal = null
        planner.close()
        runCatching {
            if (helper.isRunning) {
                scope.launch { runCatching { helper.cancel(gen = cancelGen) } }
            }
        }
        helper.close()
        overlay.value = null
        audioLevel.value = 0f
        _state.update {
            it.copy(
                phase = LivePhase.Off,
                helperRunning = false,
                alwaysOnPaused = false,
                statusText = "Off",
                distilledTask = "",
            )
        }
    }

    /** Stops any running command sequence immediately and yields control back to the user. */
    fun cancelActive(reason: String = "manual", physicalEventMs: Long = 0L) {
        debugTrace?.span()?.event("execution.cancel", "reason" to reason, "execution" to executionGeneration.get(),
            "active" to (activeJob?.isActive == true))
        clearStandaloneReply()
        if (reason != "changed_plan") {
            // Physical input stops Dudan's work. What the user is still saying is new input.
            val physical = reason == "mouse" || reason == "keyboard"
            if (conversation.active) conversation.invalidatePending(physical, physicalEventMs) else research.dismiss()
        }
        approvals.invalidate()
        val cancelExecGen = executionGeneration.incrementAndGet()
        sttGeneration.incrementAndGet()
        val cancelActionGen = actionGeneration.incrementAndGet()
        cancelledReason = reason
        speechActive.set(false)
        transcriptionInFlight.set(false)
        transcriptionJob?.cancel()
        transcriptionJob = null
        activeJob?.cancel()
        activeJob = null
        activeTaskTitle = ""
        scope.launch {
            runCatching { helper.cancel(gen = cancelActionGen) }
            runCatching { helper.setActing(false, gen = cancelActionGen) }
            if (reason == "esc_twice" || reason == "mouse" || reason == "keyboard" || reason == "stop_button" || reason == "voice_stop") {
                val msg = when (reason) {
                    "esc_twice", "stop_button", "voice_stop" -> liveText("Stopped. You have control.", "Gestopt. Jij hebt de controle.")
                    "mouse" -> liveText("Paused. You took over with the mouse.", "Gepauzeerd. Je nam de muis over.")
                    "keyboard" -> liveText("Paused. You pressed a key.", "Gepauzeerd. Je drukte op een toets.")
                    else -> "Stopped."
                }
                _state.update { it.copy(phase = LivePhase.Idle, statusText = msg, distilledTask = "") }
                runCatching { updateOverlay("error", msg, monitor = lastCapturedMonitor) }
                delay(700)
                if (cancelExecGen == executionGeneration.get() && !speechActive.get() && !transcriptionInFlight.get()) {
                    returnToRestingOverlay(expectedExecGen = cancelExecGen)
                }
            } else if (cancelExecGen == executionGeneration.get() && !speechActive.get() && !transcriptionInFlight.get()) {
                returnToRestingOverlay(expectedExecGen = cancelExecGen)
            }
        }
    }

    /** Runs a typed or already-transcribed command through the full Live pipeline. */
    fun submitTextCommand(utterance: String, sttMs: Long = 0L): Job {
        if (conversation.active) return scope.launch { conversation.speech(utterance, final = true) }
        sttGeneration.incrementAndGet()
        transcriptionJob?.cancel()
        transcriptionJob = null
        transcriptionInFlight.set(false)
        return startExecution(utterance.trim(), sttMs, fromAlwaysOn = false, precomputedDecision = null)
    }

    private fun startExecution(
        utterance: String,
        sttMs: Long,
        fromAlwaysOn: Boolean,
        precomputedDecision: DecisionOutput? = null,
    ): Job {
        approvals.invalidate()
        val execGen = nextExecutionGen()
        val cancelPrevGen = actionGeneration.incrementAndGet()
        val hadActiveWork = activeJob?.isActive == true || activeTaskTitle.isNotBlank()
        activeJob?.cancel()
        val span = LiveTrace.current() ?: if (precomputedDecision == null) standaloneTrace(sttGeneration.get()) else null
        span?.event("execution.start", "execution" to execGen, "goal" to utterance,
            "intent" to precomputedDecision?.intent?.name, "replacesActive" to hadActiveWork)
        val job = scope.launch(span?.context() ?: kotlin.coroutines.EmptyCoroutineContext) {
            // Preempt any in-flight helper motion from a superseded generation before starting this turn.
            if (hadActiveWork && helper.isRunning) {
                runCatching { helper.cancel(gen = cancelPrevGen) }
            }
            try {
                runCommandPipeline(
                    utterance = utterance,
                    sttMs = sttMs,
                    fromAlwaysOn = fromAlwaysOn,
                    execGen = execGen,
                    precomputedDecision = precomputedDecision,
                )
            } finally {
                if (execGen == executionGeneration.get()) {
                    activeTaskTitle = ""
                    if (activeJob === coroutineContext[Job]) {
                        activeJob = null
                    }
                    if (!speechActive.get() && !transcriptionInFlight.get()) {
                        returnToRestingOverlay(expectedExecGen = execGen)
                    }
                }
            }
        }
        if (span != null) job.invokeOnCompletion { error ->
            span.event("execution.end", "execution" to execGen, "exception" to error?.javaClass?.simpleName,
                "superseded" to (execGen != executionGeneration.get()))
        }
        activeJob = job
        return job
    }

    private suspend fun syncAlwaysOnState(prefs: LivePrefs) {
        if (conversation.active) return
        val wantAlwaysOn = prefs.enabled && prefs.activationMode == LiveActivationMode.AlwaysOn && !alwaysOnPaused
        if (wantAlwaysOn) {
            mic.cancel()
            if (alwaysOn.isRunning() && lastAlwaysOnMicDevice != prefs.microphoneDevice) {
                alwaysOn.stop()
                lastAlwaysOnMicDevice = null
            }
            if (!alwaysOn.isRunning()) {
                val res = alwaysOn.start(
                    onLevel = { level -> audioLevel.value = level.toFloat() },
                    onSpeechStart = { onAlwaysOnSpeechStart() },
                    onSpeechDiscarded = { onAlwaysOnSpeechDiscarded() },
                    onUtterance = { audio -> onAlwaysOnUtterance(audio) },
                )
                if (res.isFailure) {
                    val msg = microphoneAccessError()
                    _state.update {
                        it.copy(
                            phase = LivePhase.Error,
                            helperRunning = helper.isRunning,
                            statusText = msg,
                        )
                    }
                    runCatching { updateOverlay("error", msg) }
                    return
                }
                lastAlwaysOnMicDevice = prefs.microphoneDevice
            }
            startIdleWatchdog()
            if (activeJob?.isActive != true) {
                _state.update {
                    it.copy(
                        phase = LivePhase.Waiting,
                        helperRunning = true,
                        alwaysOnPaused = false,
                        statusText = "Talk or type",
                        distilledTask = "",
                        sessionUsage = budget.snapshot(),
                    )
                }
                runCatching { updateOverlay("waiting", "Talk or type") }
            }
        } else {
            alwaysOn.stop()
            lastAlwaysOnMicDevice = null
            speechActive.set(false)
            idleWatchdogJob?.cancel()
            idleWatchdogJob = null
            if (activeJob?.isActive != true) {
                _state.update {
                    it.copy(
                        phase = if (prefs.enabled && helper.isRunning) LivePhase.Idle else LivePhase.Off,
                        helperRunning = helper.isRunning,
                        alwaysOnPaused = alwaysOnPaused,
                        statusText = if (alwaysOnPaused) "Listening paused" else "Ready",
                        distilledTask = "",
                        sessionUsage = budget.snapshot(),
                    )
                }
                runCatching { clearOverlay() }
            }
        }
    }

    private fun startIdleWatchdog() {
        if (idleWatchdogJob?.isActive == true) return
        idleWatchdogJob = scope.launch {
            while (isActive) {
                delay(30_000L)
                if (activeJob?.isActive != true && budget.shouldDisconnectIdle()) {
                    planner.close()
                }
            }
        }
    }

    private suspend fun returnToRestingOverlay(expectedExecGen: Long? = null) {
        if (expectedExecGen != null && expectedExecGen != executionGeneration.get()) return
        if (speechActive.get() || transcriptionInFlight.get()) return
        if (conversation.active) {
            overlay.value = null
            conversation.clearSettledTranscript()
            val conv = conversation.state.value
            _state.update {
                it.copy(
                    phase = if (conv.paused) LivePhase.Idle else LivePhase.Listening,
                    alwaysOnPaused = conv.paused,
                    statusText = if (conv.paused) liveText("Paused", "Gepauzeerd") else liveText("Listening", "Luisteren"),
                    distilledTask = "",
                    sessionUsage = budget.snapshot(),
                )
            }
            syncUnifiedOverlayFromConversation(conv)
            return
        }
        val prefs = prefsProvider()
        val keepWaiting = prefs.enabled &&
            prefs.activationMode == LiveActivationMode.AlwaysOn &&
            !alwaysOnPaused &&
            alwaysOn.isRunning()
        if (keepWaiting) {
            _state.update {
                it.copy(
                    phase = LivePhase.Waiting,
                    statusText = "Talk or type",
                    distilledTask = "",
                    sessionUsage = budget.snapshot(),
                )
            }
            runCatching { updateOverlay("waiting", "Talk or type") }
        } else {
            _state.update {
                it.copy(
                    phase = if (prefs.enabled && helper.isRunning) LivePhase.Idle else LivePhase.Off,
                    statusText = if (alwaysOnPaused) "Listening paused" else "Ready",
                    distilledTask = "",
                    sessionUsage = budget.snapshot(),
                )
            }
            runCatching { clearOverlay() }
        }
    }

    private fun onHelperEvent(event: HelperEvent) {
        if (event !is HelperEvent.FrameChanged) debugTrace?.span()?.let { span ->
            when (event) {
                is HelperEvent.UserTakeover -> span.event("input.takeover", "reason" to event.reason,
                    "detail" to event.detail, "nativeMs" to event.tsMs, "execution" to executionGeneration.get(),
                    "phase" to state.value.phase.name)
                is HelperEvent.HotkeyDown, is HelperEvent.HotkeyUp, is HelperEvent.HotkeyCancel,
                is HelperEvent.KillEscTwice, is HelperEvent.OverlayStopClick, is HelperEvent.SendNow ->
                    span.event("input.control", "kind" to event.javaClass.simpleName)
                else -> Unit
            }
        }
        if (event is HelperEvent.FrameChanged || event is HelperEvent.UserTakeover ||
            event is HelperEvent.Disconnected
        ) controls.invalidateScreen()
        when (event) {
            is HelperEvent.FrameChanged -> {
                FramePrivacy.trace(event.frame, debugTrace?.span())
                event.frame.monitors?.takeIf { it.isNotEmpty() }?.let { knownMonitors = it }
                if (approvals.pending.value != null) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        approvals.invalidateIfTargetChanged(event.frame)
                    }
                }
                if (conversation.active && conversation.state.value.sharing && event.frame.activeWindow.isNotBlank()) {
                    memory.recordLocation(event.frame.activeWindow, event.frame.activeProcess, event.frame.foregroundHwnd)
                }
            }
            is HelperEvent.HotkeyDown -> onHotkeyDown()
            is HelperEvent.HotkeyUp -> onHotkeyUp()
            is HelperEvent.HotkeyCancel -> onHotkeyCancel()
            is HelperEvent.SendNow -> sendNow(event.request)
            is HelperEvent.KillEscTwice -> {
                if (conversation.active) {
                    if (activeJob?.isActive == true || research.working) {
                        cancelActive("esc_twice")
                    } else {
                        stopConversation()
                    }
                    return
                }
                hotkeyGeneration.incrementAndGet()
                hotkeyOverlayJob?.cancel()
                hotkeyOverlayJob = null
                hotkeyStartedPttMic = false
                alwaysOn.setPttCaptureActive(false)
                mic.cancel()
                if (activeJob?.isActive == true || transcriptionInFlight.get()) {
                    cancelActive("esc_twice")
                } else if (prefsProvider().activationMode == LiveActivationMode.AlwaysOn && !alwaysOnPaused) {
                    setAlwaysOnPaused(true)
                }
            }
            is HelperEvent.OverlayStopClick -> {
                if (conversation.active) {
                    if (activeJob?.isActive == true || research.working) {
                        cancelActive("stop_button")
                    } else {
                        stopConversation()
                    }
                    return
                }
                hotkeyGeneration.incrementAndGet()
                hotkeyOverlayJob?.cancel()
                hotkeyOverlayJob = null
                hotkeyStartedPttMic = false
                alwaysOn.setPttCaptureActive(false)
                mic.cancel()
                if (activeJob?.isActive == true || transcriptionInFlight.get()) {
                    cancelActive("stop_button")
                } else if (prefsProvider().activationMode == LiveActivationMode.AlwaysOn && !alwaysOnPaused) {
                    setAlwaysOnPaused(true)
                } else {
                    scope.launch { runCatching { clearOverlay() } }
                }
            }
            is HelperEvent.UserTakeover -> if (conversation.active && event.reason == "capture_blocked") {
                conversation.stop(ConversationState.Notice.Protected)
            } else cancelActive(event.reason, event.tsMs)
            is HelperEvent.Disconnected -> {
                conversation.stop(ConversationState.Notice.Protected)
                alwaysOn.stop()
                _state.update { it.copy(helperRunning = false, phase = LivePhase.Error, statusText = "Helper disconnected") }
            }
            is HelperEvent.Ready -> {
                if (event.monitors.isNotEmpty()) {
                    knownMonitors = event.monitors
                }
                _state.update { it.copy(helperRunning = true) }
            }
        }
    }

    private fun isExecutionCurrent(execGen: Long): Boolean =
        execGen == executionGeneration.get() && cancelledReason == null

    private fun checkExecutionCurrent(execGen: Long) {
        if (!isExecutionCurrent(execGen)) {
            throw CancellationException(cancelledReason ?: "superseded")
        }
    }

    private fun isHelperAbortError(t: Throwable): Boolean {
        val msg = t.message?.lowercase().orEmpty()
        return msg.contains("aborted") || msg.contains("stale action generation") || msg.contains("cancelled") ||
            msg.contains("no longer owns input") || msg.contains("stale frame") || msg.contains("stale planning frame") ||
            msg.contains("foreground_changed")
    }

    private fun isForegroundOrLeaseRevoked(t: Throwable): Boolean {
        val msg = t.message?.lowercase().orEmpty()
        return msg.contains("foreground_changed") ||
            msg.contains("stale frame") ||
            msg.contains("stale turn lease") ||
            msg.contains("planning frame required")
    }

    private fun microphoneAccessError() = liveText(
        "Couldn't access your microphone. Check Windows microphone permissions.",
        "Geen toegang tot de microfoon. Controleer de microfoonmachtigingen in Windows.",
    )

    private fun clearStandaloneReply() {
        val session = conversation.state.value
        if (!session.active && session.reply.isNotEmpty()) conversation.dismissReply(session.replyId)
    }

    /**
     * "Voice activity alone must never pause the task." See `GOAL.md`.
     * Raw VAD onset updates idle listening visuals ONLY and never freezes or cancels desktop work.
     */
    private fun onAlwaysOnSpeechStart() {
        if (conversation.active) return
        val prefs = prefsProvider()
        if (!prefs.enabled || prefs.activationMode != LiveActivationMode.AlwaysOn || alwaysOnPaused) return
        clearStandaloneReply()
        speechActive.set(true)
        if (activeJob?.isActive == true) {
            return
        }
        _state.update { it.copy(phase = LivePhase.Listening, statusText = "Listening") }
        scope.launch {
            if (speechActive.get() && activeJob?.isActive != true) {
                runCatching { updateOverlay("listening", "Listening", monitor = lastCapturedMonitor) }
            }
        }
    }

    private fun onAlwaysOnSpeechDiscarded() {
        if (conversation.active) return
        speechActive.set(false)
        if (transcriptionInFlight.get() || activeJob?.isActive == true) {
            return
        }
        val snapExecGen = executionGeneration.get()
        scope.launch {
            if (snapExecGen == executionGeneration.get() && !speechActive.get() && !transcriptionInFlight.get()) {
                returnToRestingOverlay(expectedExecGen = snapExecGen)
            }
        }
    }

    private fun onAlwaysOnUtterance(audio: RecordedAudio) {
        if (conversation.active) return
        speechActive.set(false)
        val prefs = prefsProvider()
        if (!prefs.enabled || prefs.activationMode != LiveActivationMode.AlwaysOn || alwaysOnPaused) return

        budget.recordSttAudio(audio.durationMs)
        _state.update { it.copy(sessionUsage = budget.snapshot()) }

        // Keep always-on mic/VAD running continuously; transcribe on a decoupled lane without freezing work.
        launchDecoupledTranscription(audio, fromAlwaysOn = true)
    }

    private fun onHotkeyDown() {
        val prefs = prefsProvider()
        if (!prefs.enabled) return
        hotkeyDownAtMs = System.currentTimeMillis()

        if (conversation.active) {
            // In unified Live: holding hotkey acts as PTT boost when paused without spawning a 2nd speech engine!
            if (conversation.state.value.paused) {
                hotkeyTemporarilyUnpaused = true
                setAlwaysOnPaused(false)
            }
            return
        }

        clearStandaloneReply()
        hotkeyStartedPttMic = false

        // Starting explicit push-to-talk immediately interrupts any running action or in-flight transcription.
        if (activeJob?.isActive == true || transcriptionInFlight.get()) {
            executionGeneration.incrementAndGet()
            sttGeneration.incrementAndGet()
            val cancelGen = actionGeneration.incrementAndGet()
            cancelledReason = "hotkey_interrupt"
            speechActive.set(false)
            transcriptionInFlight.set(false)
            transcriptionJob?.cancel()
            transcriptionJob = null
            activeJob?.cancel()
            activeJob = null
            activeTaskTitle = ""
            scope.launch {
                runCatching { helper.cancel(gen = cancelGen) }
                runCatching { helper.setActing(false, gen = cancelGen) }
            }
        }

        // In Always-on mode while unmuted, tapping the hotkey pauses listening on release.
        if (prefs.activationMode == LiveActivationMode.AlwaysOn && !alwaysOnPaused) {
            return
        }

        alwaysOn.setPttCaptureActive(true)
        val started = mic.start { level ->
            audioLevel.value = level.toFloat()
        }
        if (started.isSuccess) {
            hotkeyStartedPttMic = true
            val hkGen = hotkeyGeneration.incrementAndGet()
            _state.update { it.copy(phase = LivePhase.Listening, statusText = "Listening") }
            hotkeyOverlayJob?.cancel()
            hotkeyOverlayJob = scope.launch {
                if (hkGen != hotkeyGeneration.get() || !hotkeyStartedPttMic) return@launch
                runCatching { updateOverlay("listening", "Listening", monitor = lastCapturedMonitor) }
            }
        } else {
            alwaysOn.setPttCaptureActive(false)
            val msg = microphoneAccessError()
            _state.update { it.copy(phase = LivePhase.Error, statusText = msg) }
            val snapExecGen = executionGeneration.get()
            scope.launch {
                runCatching { updateOverlay("error", msg, monitor = lastCapturedMonitor) }
                delay(1800)
                returnToRestingOverlay(expectedExecGen = snapExecGen)
            }
        }
    }

    private fun onHotkeyCancel() {
        if (conversation.active) {
            if (hotkeyTemporarilyUnpaused) {
                hotkeyTemporarilyUnpaused = false
                setAlwaysOnPaused(true)
            }
            hotkeyDownAtMs = 0L
            return
        }
        val wasPttMic = hotkeyStartedPttMic
        val cancelHkGen = hotkeyGeneration.incrementAndGet()
        val prevOverlayJob = hotkeyOverlayJob
        hotkeyOverlayJob = null
        hotkeyStartedPttMic = false
        hotkeyDownAtMs = 0L
        if (!wasPttMic) return

        audioLevel.value = 0f
        mic.cancel()
        alwaysOn.setPttCaptureActive(false)
        val snapExecGen = executionGeneration.get()
        scope.launch {
            prevOverlayJob?.cancelAndJoin()
            if (cancelHkGen == hotkeyGeneration.get() &&
                activeJob?.isActive != true &&
                !speechActive.get() &&
                !transcriptionInFlight.get()
            ) {
                returnToRestingOverlay(expectedExecGen = snapExecGen)
            }
        }
    }

    private fun onHotkeyUp() {
        val heldMs = (System.currentTimeMillis() - hotkeyDownAtMs).coerceAtLeast(0L)
        if (conversation.active) {
            if (hotkeyTemporarilyUnpaused) {
                hotkeyTemporarilyUnpaused = false
                if (heldMs >= 380L) {
                    conversation.commitSpeechNow()
                    setAlwaysOnPaused(true)
                }
                // Short tap while paused stays resumed!
            } else {
                if (heldMs < 380L) {
                    setAlwaysOnPaused(true)
                } else {
                    conversation.commitSpeechNow()
                }
            }
            return
        }

        val prefs = prefsProvider()
        val upHkGen = hotkeyGeneration.incrementAndGet()
        val prevOverlayJob = hotkeyOverlayJob
        hotkeyOverlayJob = null

        // In Always-on mode: quick tap toggles Pause / Resume cleanly.
        if (prefs.activationMode == LiveActivationMode.AlwaysOn) {
            if (!alwaysOnPaused && !hotkeyStartedPttMic) {
                alwaysOn.setPttCaptureActive(false)
                setAlwaysOnPaused(true)
                return
            }
            if (alwaysOnPaused && heldMs < 380L) {
                audioLevel.value = 0f
                mic.cancel()
                alwaysOn.setPttCaptureActive(false)
                hotkeyStartedPttMic = false
                setAlwaysOnPaused(false)
                return
            }
        }

        audioLevel.value = 0f
        alwaysOn.setPttCaptureActive(false)
        hotkeyStartedPttMic = false
        val audio = mic.stop()
        if (audio == null || audio.peakRms < 0.004) {
            val snapExecGen = executionGeneration.get()
            scope.launch {
                prevOverlayJob?.cancelAndJoin()
                if (upHkGen == hotkeyGeneration.get()) {
                    returnToRestingOverlay(expectedExecGen = snapExecGen)
                }
            }
            return
        }
        budget.recordSttAudio(audio.durationMs)
        _state.update { it.copy(sessionUsage = budget.snapshot()) }
        launchDecoupledTranscription(audio, fromAlwaysOn = false)
    }

    internal fun launchDecoupledTranscription(audio: RecordedAudio, fromAlwaysOn: Boolean) {
        val mySttGen = sttGeneration.incrementAndGet()
        transcriptionJob?.cancel()
        transcriptionInFlight.set(true)
        val span = standaloneTrace(mySttGen)
        transcriptionJob = scope.launch(span?.context() ?: kotlin.coroutines.EmptyCoroutineContext) {
            span?.event("speech.begin", "durationMs" to audio.durationMs, "alwaysOn" to fromAlwaysOn)
            runDecoupledTranscription(audio, fromAlwaysOn, mySttGen)
        }
    }

    private suspend fun runDecoupledTranscription(
        audio: RecordedAudio,
        fromAlwaysOn: Boolean,
        mySttGen: Long,
    ) {
        val hadRunningExecution = activeJob?.isActive == true
        if (!hadRunningExecution) {
            _state.update { it.copy(phase = LivePhase.Transcribing, statusText = "Working") }
            if (fromAlwaysOn) {
                safeOverlay("waiting", "Talk or type", subPill = "Listening…", monitor = lastCapturedMonitor)
            } else {
                safeOverlay("working", "Working", monitor = lastCapturedMonitor)
            }
        }

        val transcript = runCatching {
            transcriber.transcribe(audio.wavBytes, prefsProvider(), assistantName = assistantNameProvider())
        }
        LiveTrace.current()?.event("speech.final", "text" to transcript.getOrNull()?.text,
            "latencyMs" to transcript.getOrNull()?.latencyMs, "error" to transcript.exceptionOrNull()?.javaClass?.simpleName,
            "stale" to (mySttGen != sttGeneration.get()))
        // Discard stale STT results if a newer utterance or cancel already took over.
        if (mySttGen != sttGeneration.get()) return
        transcriptionInFlight.set(false)

        if (transcript.isFailure) {
            val err = transcript.exceptionOrNull()?.message ?: "Transcription failed"
            appendLog("STT error: $err")
            if (activeJob?.isActive == true) {
                return
            }
            val snapExecGen = executionGeneration.get()
            _state.update { it.copy(phase = LivePhase.Error, statusText = err) }
            safeOverlay("error", err.take(80), monitor = lastCapturedMonitor)
            delay(1800)
            if (mySttGen == sttGeneration.get()) {
                returnToRestingOverlay(expectedExecGen = snapExecGen)
            }
            return
        }

        val result = transcript.getOrThrow()
        val text = result.text.trim()
        if (text.isEmpty()) {
            if (activeJob?.isActive != true && !speechActive.get()) {
                returnToRestingOverlay(expectedExecGen = executionGeneration.get())
            }
            return
        }

        dispatchTranscribedUtterance(text, result.latencyMs, fromAlwaysOn, mySttGen)
    }

    private suspend fun dispatchTranscribedUtterance(
        text: String,
        sttMs: Long,
        fromAlwaysOn: Boolean,
        mySttGen: Long,
    ) {
        if (mySttGen != sttGeneration.get()) return
        val prefs = prefsProvider()

        val earlyLocal = grammar.match(text)
        if (earlyLocal != null && earlyLocal.all { it is LiveCommand.Stop || it is LiveCommand.PauseAlwaysOn }) {
            for (cmd in earlyLocal) {
                when (cmd) {
                    LiveCommand.Stop -> {
                        cancelActive("voice_stop")
                        return
                    }
                    LiveCommand.PauseAlwaysOn -> {
                        cancelActive("voice_pause")
                        setAlwaysOnPaused(true)
                        return
                    }
                    else -> Unit
                }
            }
        }

        val executionRunning = activeJob?.isActive == true
        if (fromAlwaysOn && executionRunning) {
            if (isLikelyAside(text)) {
                recordTelemetry(SixClockSample(utterance = text, route = "ignored", sttMs = sttMs))
                return
            }
            val isMonitorPhrase = pendingClarificationGoal != null || MonitorNavigator.looksLikeMonitorUtterance(text)
            if (earlyLocal == null && !isMonitorPhrase) {
                val cursor = runCatching { helper.cursorInfo() }.getOrElse { HelperCursorInfo() }
                if (cursor.monitors.isNotEmpty()) knownMonitors = cursor.monitors
                val decision = decisionGate.evaluate(
                    DecisionInput(
                        utterance = text,
                        activeWindow = cursor.activeWindow,
                        activeProcess = cursor.activeProcess,
                        acting = true,
                        alwaysOn = true,
                        assistantName = assistantNameProvider(),
                    ),
                    prefs,
                )
                if (decision.provider == "openai-decisions") {
                    budget.recordDecisionCall(inputTokens = ((text.length + 120) / 4L).coerceAtLeast(48L), latencyMs = decision.latencyMs)
                }
                if (mySttGen != sttGeneration.get()) return
                if (!decision.forMe || decision.route == LiveRoute.Ignore) {
                    recordTelemetry(
                        SixClockSample(
                            utterance = text,
                            route = "ignored",
                            sttMs = sttMs,
                            decisionMs = decision.latencyMs,
                        ),
                    )
                    return
                }
                startExecution(text, sttMs, fromAlwaysOn = true, precomputedDecision = decision)
                return
            }
        }

        startExecution(text, sttMs, fromAlwaysOn = fromAlwaysOn, precomputedDecision = null)
    }

    private data class CorrectionStepResult(
        val handled: Boolean = false,
        val effectiveGoal: String = "",
        val forcedStartMonitor: Int? = null,
        val correctionNote: String = "",
        val bypassLocalAndDecision: Boolean = false,
        val prefetchedCursor: HelperCursorInfo? = null,
    )

    private class PlannerRunState(
        val execGen: Long,
        var actionGen: Long,
        var taskTitle: String,
        var targetMonitor: Int?,
        val effectiveGoal: String,
        val correctionNote: String,
        val decisionRisk: ActionRisk,
        val turnStarted: Long,
        prefetchedUia: UiElementListResult? = null,
        val task: LiveMemory.Task,
    ) {
        val controlReads = TurnControlReads(prefetchedUia)
        val history = mutableListOf<String>()
        val checkedMonitors = mutableSetOf<Int>()
        val inspection = RegionInspection()
        var lastPlanningFrameId = 0L
        var lastInputCompletedMs: Long? = null
        var currentUiElements: List<HelperUiElement> = emptyList()
        var inputObservation: InputObservation? = null
        var currentWindowRect: HelperRect? = null
        var totalCaptureMs = 0L
        var firstTokenMs = 0L
        var firstActionMs = 0L
        var commandsRun = 0
        var lastTransport = ""
        var lastReturnedTier: String? = null
        var finished = false
        var escalatedToAgent = false
        var finalCaption = "Done"
        var lastMessageText: String? = null
        var askedQuestion: String? = null
        var consecutiveFocusErrors = 0
        var sawAnyActionInTurn = false
        var retryEmpty = false
        val sendingMessage = task.sendingMessage
        var messageSent = false
        var drewAnnotation = false
        var missedAnnotation = false
        var consecutiveNoteUpdates = 0
        var actedOnFrame = false
        var discardRemainingInTurn = false
        var needsNavigationSettle = false
        var pendingLaunchFromHwnd: Long? = null
        val launchedApps = mutableSetOf<String>()
        var afterApproval: LiveRule? = null
        var lastInput: Pair<LiveCommand, HelperFrame>? = null
        var unusedPlanningFrame: HelperFrame? = null
        var unusedPlanningGen = 0L
        var unusedPlanningAtMs = 0L
        var planningLeaseStepsLeft = 0
        var activeTurnLease: TurnLease? = null
    }

    private suspend fun safeOverlay(
        state: String,
        caption: String,
        subPill: String? = null,
        monitor: Int? = null,
    ) {
        runCatching {
            updateOverlay(
                state = state,
                caption = caption,
                subPill = subPill,
                monitor = monitor,
            )
        }
    }

    private suspend fun safeOverlayIfCurrent(
        execGen: Long,
        state: String,
        caption: String,
        subPill: String? = null,
        monitor: Int? = null,
    ) {
        if (!isExecutionCurrent(execGen)) return
        safeOverlay(state, caption, subPill, monitor)
    }

    private suspend fun safeStopActing() {
        val gen = actionGeneration.incrementAndGet()
        runCatching { helper.cancel(gen = gen) }
        runCatching { helper.setActing(false, gen = gen) }
    }

    private suspend fun <T> runWithTurnLease(
        gen: Long,
        maxSteps: Int = 8,
        ttlMs: Long = 8_000L,
        allowHwndChange: Boolean = false,
        block: suspend () -> T,
    ): T {
        if (helper.supportsLease) {
            val lease = helper.authorizeTurn(
                gen = gen,
                maxSteps = maxSteps,
                ttlMs = ttlMs,
                allowHwndChange = allowHwndChange,
            )
            return helper.guardedLeaseInput(lease, gen, block)
        }
        return helper.guardedInput(null, gen, block)
    }

    private suspend fun showClarificationPrompt(
        utterance: String,
        taskTitle: String,
        question: String,
        monitor: Int?,
        sttMs: Long,
        decisionMs: Long,
        turnStarted: Long,
    ) {
        conversation.reply(question, ConversationState.ReplyKind.Question)
        _state.update { it.copy(phase = LivePhase.Idle, statusText = question) }
        safeOverlay(
            state = "done",
            caption = taskTitle,
            monitor = monitor,
        )
        recordTelemetry(
            SixClockSample(
                utterance = utterance,
                route = "monitor_clarify",
                sttMs = sttMs,
                decisionMs = decisionMs,
                totalMs = elapsedMs(turnStarted),
                commandsRun = 0,
            ),
        )
    }

    internal suspend fun runCommandPipeline(
        utterance: String,
        sttMs: Long,
        fromAlwaysOn: Boolean = false,
        execGen: Long = nextExecutionGen(),
        precomputedDecision: DecisionOutput? = null,
    ) {
        val handsFree = precomputedDecision?.intent != null
        if (handsFree && !conversation.state.value.sharing) return
        val prefs = if (handsFree) sessionPrefs() else prefsProvider()
        val turnStarted = System.nanoTime()
        if (utterance.isBlank()) return
        checkExecutionCurrent(execGen)

        clearStandaloneReply()
        if (!handsFree) {
            if (research.accept(utterance)) return
            research.leaveForDesktop()
        }
        var taskTitle = if (precomputedDecision?.intent == ConversationIntent.SendMessage) {
            liveText("Send message", "Bericht versturen")
        } else TaskDistiller.distill(utterance)
        activeTaskTitle = taskTitle
        _state.update { it.copy(lastTranscript = utterance, distilledTask = taskTitle) }

        if (!helper.isRunning && !helper.start()) {
            _state.update { it.copy(phase = LivePhase.Error, statusText = "Couldn't start Dudan Live. Restart dudan and try again.") }
            return
        }

        // ==================== TIER 0: Immediate Stop & Multi-Monitor Corrections ====================
        val earlyLocal = if (handsFree) null else grammar.match(utterance)
        if (earlyLocal != null && earlyLocal.all { it is LiveCommand.Stop || it is LiveCommand.PauseAlwaysOn }) {
            for (cmd in earlyLocal) {
                when (cmd) {
                    LiveCommand.Stop -> {
                        cancelActive("voice_stop")
                        return
                    }
                    LiveCommand.PauseAlwaysOn -> {
                        setAlwaysOnPaused(true)
                        return
                    }
                    else -> Unit
                }
            }
        }

        val fromRule = precomputedDecision?.provider == "rule_engine"
        val needsPlanner = fromRule || handsFree && conversation.ruleEngine.activeContextRules().isNotEmpty()
        val step = if (fromRule) CorrectionStepResult(effectiveGoal = utterance)
            else resolveCorrectionStep(utterance, taskTitle, sttMs, turnStarted)
        if (step.handled) return
        checkExecutionCurrent(execGen)

        val effectiveGoal = step.effectiveGoal
        if (step.bypassLocalAndDecision) {
            taskTitle = TaskDistiller.distill(effectiveGoal)
            activeTaskTitle = taskTitle
            _state.update { it.copy(distilledTask = taskTitle, statusText = taskTitle) }
        }

        // ==================== TIER 1: ~1 ms Local Actions, Back-Navigation, URL/App Launch & Tiling ====================
        val riskIsSafe = (precomputedDecision?.risk ?: ActionRisk.Safe) != ActionRisk.Irreversible &&
            !isConsequentialUtterance(effectiveGoal)
        // A slow launch can leave the old window in front. Inspect a fresh view before
        // interpreting a continuation like "type hello" or "click Downloads".
        val inventory = TurnWindows(helper)
        val waitingForWindow = precomputedDecision?.pendingLaunch != null
        if (!needsPlanner && !waitingForWindow && !step.bypassLocalAndDecision && riskIsSafe) {
            if ((conversation.active || memory.visitedLocations().isNotEmpty()) &&
                tryMemoryBackNavigation(effectiveGoal, utterance, sttMs, turnStarted, execGen, inventory)
            ) {
                return
            }
            val matchedAction = resolveSafeTier1Action(effectiveGoal, handsFree, inventory)
            if (matchedAction != null) {
                executeLocalActionTurn(matchedAction, utterance, sttMs, turnStarted, prefs, execGen)
                return
            }
        }

        if (handsFree && conversation.state.value.localOnly) {
            conversation.reply(liveText(
                "That needs OpenAI. Try a local command.",
                "Hiervoor heb ik OpenAI nodig. Probeer een lokale opdracht.",
            ))
            return
        }

        // ==================== TIER 2: Fast Decision Gate ====================
        _state.update { it.copy(phase = LivePhase.Thinking, statusText = taskTitle) }
        if (conversation.active) {
            safeOverlayIfCurrent(execGen, "acting", taskTitle, monitor = step.forcedStartMonitor)
        } else if (fromAlwaysOn || (prefs.activationMode == LiveActivationMode.AlwaysOn && !alwaysOnPaused)) {
            safeOverlayIfCurrent(execGen, "waiting", "Talk or type", subPill = taskTitle, monitor = step.forcedStartMonitor)
        } else {
            safeOverlayIfCurrent(execGen, "working", taskTitle, monitor = step.forcedStartMonitor)
        }

        val cursor = step.prefetchedCursor ?: conversation.visuals.freshCursorIfRecent()
            ?: runCatching { helper.cursorInfo() }.getOrElse { HelperCursorInfo() }
        if (cursor.monitors.isNotEmpty()) {
            knownMonitors = cursor.monitors
        }
        checkExecutionCurrent(execGen)

        val decision = when {
            precomputedDecision != null -> precomputedDecision
            step.bypassLocalAndDecision ->
                DecisionOutput(forMe = true, route = LiveRoute.ScreenAction, risk = ActionRisk.Safe, provider = "monitor_correction")
            else -> decisionGate.evaluate(
                DecisionInput(
                    utterance = effectiveGoal,
                    activeWindow = cursor.activeWindow,
                    activeProcess = cursor.activeProcess,
                    alwaysOn = fromAlwaysOn,
                    assistantName = assistantNameProvider(),
                    activeRules = conversation.ruleEngine.activeContextRules().map { it.action },
                ),
                prefs,
            ).also { out ->
                if (out.provider == "openai-decisions") {
                    budget.recordDecisionCall(inputTokens = ((effectiveGoal.length + 120) / 4L).coerceAtLeast(48L), latencyMs = out.latencyMs)
                }
            }
        }
        checkExecutionCurrent(execGen)

        if (!decision.forMe || decision.route == LiveRoute.Ignore) {
            recordTelemetry(
                SixClockSample(
                    utterance = utterance,
                    route = "ignored",
                    sttMs = sttMs,
                    decisionMs = decision.latencyMs,
                    totalMs = elapsedMs(turnStarted),
                ),
            )
            return
        }

        if (decision.route == LiveRoute.ChatAgent) {
            runAgentHandoff(effectiveGoal, utterance, cursor, decision, sttMs, turnStarted)
            return
        }

        // ==================== Initial Multi-Monitor Target Resolution ====================
        var targetMonitor: Int? = step.forcedStartMonitor
        if (targetMonitor == null && knownMonitors.size >= 2) {
            val initialWindows = inventory.read(cursor.foregroundHwnd)
            when (
                val resolved = MonitorNavigator.resolveInitialMonitor(
                    utterance = effectiveGoal,
                    monitors = knownMonitors,
                    windows = initialWindows,
                    cursorMonitor = cursor.monitorIndex,
                    activeWindowMonitor = cursor.activeWindowMonitor,
                    rejectedMonitors = rejectedMonitors,
                )
            ) {
                is MonitorNavigator.InitialMonitorResolution.Ambiguous -> {
                    pendingClarificationGoal = effectiveGoal
                    lastActiveGoal = effectiveGoal
                    appendLog("Asked user to disambiguate screen: ${resolved.question}")
                    showClarificationPrompt(
                        utterance = utterance,
                        taskTitle = taskTitle,
                        question = resolved.question,
                        monitor = cursor.activeWindowMonitor,
                        sttMs = sttMs,
                        decisionMs = decision.latencyMs,
                        turnStarted = turnStarted,
                    )
                    return
                }
                is MonitorNavigator.InitialMonitorResolution.Selected -> {
                    targetMonitor = resolved.monitorIndex
                }
            }
        }
        if (targetMonitor != null) {
            lastCapturedMonitor = targetMonitor
        }
        lastActiveGoal = effectiveGoal

        // ==================== TIER 2.5: Fast UIA + Luna Target Selector (~180-250 ms) ====================
        val targetName = if (needsPlanner || waitingForWindow) null else directControlName(effectiveGoal)
        val prefetchedUia = if (targetName != null && decision.risk != ActionRisk.Irreversible &&
            !isConsequentialUtterance(effectiveGoal) &&
            (targetMonitor == null || targetMonitor == cursor.activeWindowMonitor)
        ) {
            controls.take(cursor.foregroundHwnd)
        } else {
            controls.clear()
            null
        }
        checkExecutionCurrent(execGen)

        if (targetName != null && prefetchedUia != null && prefetchedUia.elements.isNotEmpty()) {
            if (tryFastUiaTargetClick(
                    uiList = prefetchedUia,
                    targetPhrase = targetName,
                    effectiveGoal = effectiveGoal,
                    taskTitle = taskTitle,
                    prefs = prefs,
                    decision = decision,
                    sttMs = sttMs,
                    turnStarted = turnStarted,
                    execGen = execGen,
                )
            ) {
                return
            }
        }

        // ==================== TIER 3: Terra / Astra Warm WebSocket Streaming Planner ====================
        if (!prefs.hasPlannerCredentials) {
            val msg = "Sign in with ChatGPT in Settings > Dudan Live."
            _state.update { it.copy(phase = LivePhase.Error, statusText = msg) }
            safeOverlayIfCurrent(execGen, "error", msg, monitor = targetMonitor)
            delay(1500)
            return
        }

        runTier3Planner(
            execGen = execGen,
            effectiveGoal = effectiveGoal,
            initialTaskTitle = taskTitle,
            initialTargetMonitor = targetMonitor,
            correctionNote = step.correctionNote,
            decision = decision,
            prefs = prefs,
            sttMs = sttMs,
            turnStarted = turnStarted,
            prefetchedUia = prefetchedUia,
        )
    }

    private suspend fun resolveSafeTier1Action(goal: String, handsFree: Boolean, inventory: TurnWindows): LocalActionResult? {
        val action = grammar.matchAction(goal) ?: return null
        if (action is LocalActionResult.Commands) {
            // Avoid hijacking "Type <text> into the draft" / "Typ <text> in het zoekveld" as literal typing.
            if (action.commands.size == 1 && action.commands.first() is LiveCommand.TypeText &&
                !isDirectDictation(goal)
            ) {
                return null
            }
            // In hands-free mode, only focus a window locally when it actually exists; otherwise let planner handle.
            if (handsFree && action.commands.size == 1 && action.commands.first() is LiveCommand.FocusWindow) {
                val query = (action.commands.first() as LiveCommand.FocusWindow).query
                if (inventory.read().windowTargets(query).size != 1) return null
            }
            // Only accept targeted window tiling at Tier 1 when the target is a known app or open window,
            // so canvas/in-app targets like "Move that box left" fall through to the visual planner.
            if (action.commands.size == 1 && action.commands.first() is LiveCommand.ArrangeWindow) {
                val target = (action.commands.first() as LiveCommand.ArrangeWindow).target.trim()
                if (target.isNotEmpty() && LocalCommandGrammar.lookupKnownApp(target) == null) {
                    val windows = inventory.read()
                    if (windows.windowTargets(target).size > 1) return null
                    val hints = listOf(target)
                    if (findBestMatchingWindow(windows, hints) == null) return null
                }
            }
            // Guard destructive chords out of Tier 1.
            if (action.commands.any { it.requiresLiveApproval(false) }) return null
        }
        return action
    }

    private suspend fun tryMemoryBackNavigation(
        goal: String,
        utterance: String,
        sttMs: Long,
        turnStarted: Long,
        execGen: Long,
        inventory: TurnWindows = TurnWindows(helper),
    ): Boolean {
        val hint = extractBackToLocationHint(goal)
            ?: goal.takeIf { it.contains("\nCorrection:") }
                ?.lineSequence()
                ?.filter { it.startsWith("Correction:") }
                ?.lastOrNull()
                ?.removePrefix("Correction:")
                ?.trim()
                ?.let(::extractBackToLocationHint)
            ?: return false
        val hintNorm = LocalCommandGrammar.normalize(hint)

        val windows = inventory.read()
        if (windows.isEmpty()) return false
        val windowsByHwnd = windows.filter { it.hwnd != 0L }.associateBy { it.hwnd }
        val currentFocused = windows.firstOrNull { it.focused }
        val currentFocusedHwnd = currentFocused?.hwnd ?: 0L
        val currentWinTitle = currentFocused?.title
            ?: conversation.visuals.latestObservation()?.activeWindow
            ?: runCatching { helper.cursorInfo().activeWindow }.getOrDefault("")

        fun isCurrentWindow(w: HelperWindow): Boolean = when {
            currentFocusedHwnd != 0L && w.hwnd != 0L -> w.hwnd == currentFocusedHwnd
            currentWinTitle.isNotBlank() -> w.title.equals(currentWinTitle, ignoreCase = true)
            else -> false
        }

        fun resolveStillOpenOther(loc: VisitedLocation): HelperWindow? {
            val open = when {
                loc.hwnd != 0L -> windowsByHwnd[loc.hwnd]
                loc.windowTitle.isNotBlank() -> windows.firstOrNull { it.title.equals(loc.windowTitle, ignoreCase = true) }
                else -> null
            } ?: return null
            return open.takeUnless(::isCurrentWindow)
        }

        val visited = memory.visitedLocations()
        val openTarget: HelperWindow = if (hintNorm.isEmpty() || hintNorm in PREVIOUS_WINDOW_HINTS) {
            visited.asReversed().firstNotNullOfOrNull(::resolveStillOpenOther) ?: return false
        } else {
            val knownApp = LocalCommandGrammar.lookupKnownApp(hint)
            val targetHints = buildList {
                if (knownApp != null) addAll(knownApp.windowHints)
                if (hint.isNotBlank()) add(hint)
            }.distinct()

            // 1. Prefer the most recently visited STILL-OPEN window matching any expanded alias (skipping stale/closed HWNDs).
            val fromMemory = visited.asReversed().firstNotNullOfOrNull { loc ->
                val openWin = resolveStillOpenOther(loc) ?: return@firstNotNullOfOrNull null
                if (targetHints.any { locationMatchesHint(loc, openWin, it) }) openWin else null
            } ?: targetHints.firstNotNullOfOrNull { alias ->
                memory.findLocation(alias, excludingTitle = currentWinTitle)?.let(::resolveStillOpenOther)
            }

            // 2. Fallback to any currently open non-focused window matching the expanded aliases.
            fromMemory ?: findBestMatchingWindow(windows.filterNot(::isCurrentWindow), targetHints)
                ?: return false
        }

        val taskTitle = liveText("Back to ${openTarget.title.take(24)}", "Terug naar ${openTarget.title.take(24)}")
        var firstActionAt = 0L
        val myActionGen = actionGeneration.incrementAndGet()
        try {
            checkExecutionCurrent(execGen)
            helper.setActing(true, gen = myActionGen)
            safeOverlayIfCurrent(execGen, "acting", taskTitle)
            val focused = runWithTurnLease(myActionGen, maxSteps = 2, allowHwndChange = true) {
                checkExecutionCurrent(execGen)
                firstActionAt = elapsedMs(turnStarted)
                if (openTarget.hwnd != 0L) helper.focusWindowByHwnd(openTarget.hwnd, gen = myActionGen)
                else helper.focusWindow(openTarget.title, gen = myActionGen)
            }
            lastCapturedMonitor = focused.monitorIndex
            memory.recordLocation(focused.title, focused.process, focused.hwnd)
            val replyText = liveText("Back to ${focused.title.take(48)}", "Terug naar ${focused.title.take(48)}")
            memory.operator(replyText)
            if (conversation.active) {
                conversation.reply(replyText, ConversationState.ReplyKind.Completed)
            }
            _state.update { it.copy(phase = LivePhase.Idle, statusText = replyText) }
        } finally {
            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = myActionGen) }
            }
        }
        if (execGen == executionGeneration.get()) {
            recordTelemetry(
                SixClockSample(
                    utterance = utterance,
                    route = "local_1ms",
                    sttMs = sttMs,
                    firstActionMs = firstActionAt,
                    totalMs = elapsedMs(turnStarted),
                    commandsRun = 1,
                    cancelledReason = cancelledReason,
                ),
            )
        }
        return true
    }

    private suspend fun tryFastUiaTargetClick(
        uiList: UiElementListResult,
        targetPhrase: String,
        effectiveGoal: String,
        taskTitle: String,
        prefs: LivePrefs,
        decision: DecisionOutput,
        sttMs: Long,
        turnStarted: Long,
        execGen: Long,
    ): Boolean {
        // An exact, unique name can go straight to Windows for validation.
        if (uiList.timedOut || uiList.truncated) return false
        val front = uiList.elements.frontControls()
        if (front.isEmpty()) return false
        val exactMatches = front.filter { it.name.equals(targetPhrase, ignoreCase = true) }
        if (exactMatches.size > 1) return false
        if (exactMatches.size == 1) {
            val el = exactMatches.single()
            if (!CommandDslParser.isRiskyLabel(el.name)) {
                val check = runCatching {
                    helper.validateUiElement(
                        hwnd = uiList.hwnd.takeIf { it != 0L },
                        x = el.centerX,
                        y = el.centerY,
                        name = el.name,
                        controlType = el.controlType,
                        timeoutMs = 45L,
                    )
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                if (check != null && check.matchesTarget(el)) {
                    val tx = check.element?.centerX ?: el.centerX
                    val ty = check.element?.centerY ?: el.centerY
                    return executeValidatedUiaClick(
                        x = tx,
                        y = ty,
                        label = el.name,
                        route = "uia_exact",
                        effectiveGoal = effectiveGoal,
                        taskTitle = taskTitle,
                        prefs = prefs,
                        sttMs = sttMs,
                        captureMs = uiList.uiaMs + check.uiaMs,
                        decisionMs = decision.latencyMs,
                        turnStarted = turnStarted,
                        execGen = execGen,
                        before = uiList,
                    )
                }
            }
        }

        // Give Luna the most relevant controls if there was no exact match.
        if (prefs.openAiApiKey.isBlank()) return false
        if (exactMatches.isNotEmpty()) return false
        val candidates = uiList.elements.forSelection(targetPhrase)
        val sel = lunaTargetSelector.select(
            goal = effectiveGoal,
            subStep = if ("reflex" in helper.capabilities) REFLEX_SELECTION else "",
            controls = candidates,
            prefs = prefs,
            activeWindow = uiList.activeWindow,
            recentActions = memory.recent(),
        )
        checkExecutionCurrent(execGen)
        if (sel.provider == "openai-decisions") {
            val estTokens = ((effectiveGoal.length + candidates.size * 36 + 140) / 4L).coerceAtLeast(64L)
            budget.recordDecisionCall(inputTokens = estTokens, latencyMs = sel.latencyMs)
        }
        when (sel.outcome) {
            TargetSelectionOutcome.Control -> {
                if (sel.confidence < 0.72) return false
                val el = front.firstOrNull { it.id.toString() == sel.controlId } ?: return false
                if (CommandDslParser.isRiskyLabel(el.name)) return false
                if (front.any { it.id != el.id && it.name.equals(el.name, ignoreCase = true) }) return false
                val check = runCatching {
                    helper.validateUiElement(
                        hwnd = uiList.hwnd.takeIf { it != 0L },
                        x = el.centerX,
                        y = el.centerY,
                        name = el.name,
                        controlType = el.controlType,
                        timeoutMs = 50L,
                    )
                }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return false
                if (!check.matchesTarget(el)) return false
                val tx = check.element?.centerX ?: el.centerX
                val ty = check.element?.centerY ?: el.centerY
                return executeValidatedUiaClick(
                    x = tx,
                    y = ty,
                    label = el.name,
                    route = "uia_luna",
                    effectiveGoal = effectiveGoal,
                    taskTitle = taskTitle,
                    prefs = prefs,
                    sttMs = sttMs,
                    captureMs = uiList.uiaMs + check.uiaMs,
                    decisionMs = decision.latencyMs + sel.latencyMs,
                    turnStarted = turnStarted,
                    execGen = execGen,
                    before = uiList,
                )
            }
            // A control list describes affordances. It cannot prove a requested action happened.
            else -> return false
        }
    }

    private suspend fun executeValidatedUiaClick(
        x: Int,
        y: Int,
        label: String,
        route: String,
        effectiveGoal: String,
        taskTitle: String,
        prefs: LivePrefs,
        sttMs: Long,
        captureMs: Long,
        decisionMs: Long,
        turnStarted: Long,
        execGen: Long,
        before: UiElementListResult,
    ): Boolean {
        val expectedHwnd = before.hwnd
        val myActionGen = actionGeneration.incrementAndGet()
        var firstActionAt = 0L
        try {
            checkExecutionCurrent(execGen)
            helper.setActing(true, gen = myActionGen)
            safeOverlayIfCurrent(execGen, "acting", taskTitle, monitor = lastCapturedMonitor)
            val target = helper.validatedClickTarget(myActionGen, x, y, label, before)
            suspend fun clickIfCurrent() {
                if (target != null && !controls.isCurrent(before)) error("stale frame: controls changed")
                withInputTarget(target) { helper.click(x, y, "left", 1, prefs.cursorSpeed, gen = myActionGen) }
            }
            if (helper.supportsLease) {
                val lease = helper.authorizeTurn(myActionGen, maxSteps = 2, ttlMs = 8_000L, allowHwndChange = false)
                if (expectedHwnd != 0L && lease.foregroundHwnd != 0L && lease.foregroundHwnd != expectedHwnd) {
                    return false
                }
                helper.guardedLeaseStep(lease, myActionGen) {
                    checkExecutionCurrent(execGen)
                    updateOverlay("acting", taskTitle, targetX = x, targetY = y, monitor = lastCapturedMonitor)
                    firstActionAt = elapsedMs(turnStarted)
                    clickIfCurrent()
                }
            } else {
                runWithTurnLease(myActionGen, maxSteps = 2, allowHwndChange = false) {
                    checkExecutionCurrent(execGen)
                    updateOverlay("acting", taskTitle, targetX = x, targetY = y, monitor = lastCapturedMonitor)
                    firstActionAt = elapsedMs(turnStarted)
                    clickIfCurrent()
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (isForegroundOrLeaseRevoked(t)) return false
            throw t
        } finally {
            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = myActionGen) }
            }
        }
        val clicked = liveText("Clicked $label", "Geklikt op $label")
        var caption = clicked
        if (conversation.active) {
            checkExecutionCurrent(execGen)
            memory.operator(clicked)
            val result = observeControlResult(before, label, effectiveGoal, execGen)
            checkExecutionCurrent(execGen)
            caption = result?.first ?: liveText(
                "I clicked $label but couldn't confirm the result.",
                "Ik klikte op $label en kon de uitkomst niet controleren.",
            )
            memory.add("Dudan", caption)
            conversation.reply(caption, result?.second ?: ConversationState.ReplyKind.Message)
        }
        _state.update { it.copy(phase = LivePhase.Idle, statusText = caption, sessionUsage = budget.snapshot()) }
        recordTelemetry(
            SixClockSample(
                utterance = effectiveGoal,
                route = route,
                sttMs = sttMs,
                captureMs = captureMs,
                decisionMs = decisionMs,
                firstActionMs = firstActionAt,
                totalMs = elapsedMs(turnStarted),
                commandsRun = 1,
                transport = "uia",
                cancelledReason = cancelledReason,
            ),
        )
        return true
    }

    /** Observe the effect of an input once. An inconclusive read must never replay the click. */
    private suspend fun observeControlResult(
        before: UiElementListResult,
        label: String,
        goal: String,
        execGen: Long,
    ): Pair<String, ConversationState.ReplyKind>? {
        val opening = LocalCommandGrammar.stripLeadingFillers(goal).startsWith("open ", ignoreCase = true)
        for (attempt in 0..1) {
            if (attempt > 0) delay(75)
            checkExecutionCurrent(execGen)
            val after = controls.query(0L) ?: continue
            if (after.activeWindow != before.activeWindow && after.activeWindow.contains(label, ignoreCase = true)) {
                return liveText("Opened $label", "$label geopend") to ConversationState.ReplyKind.Completed
            }
            if (!opening && before.hwnd != 0L && after.hwnd == before.hwnd &&
                after.elements.any { it.focused && it.name.equals(label, ignoreCase = true) } &&
                before.elements.none { it.focused && it.name.equals(label, ignoreCase = true) }
            ) return liveText("Selected $label", "$label geselecteerd") to ConversationState.ReplyKind.Completed
            if (after.timedOut) break
        }
        checkExecutionCurrent(execGen)
        if (!conversation.state.value.sharing || !sessionPrefs().hasPlannerCredentials) return null
        // A web page can navigate without changing its window title or UIA focus.
        // Use the read-only path so an uncertain result cannot trigger another input.
        return try {
            val view = helper.snapshot(LIVE_FRAME_WIDTH, LIVE_FRAME_QUALITY, includeWindows = false)
            checkExecutionCurrent(execGen)
            if (view.jpegB64.isBlank()) return null
            answerQuestion(
                "User request: $goal\nAfter one click on '$label', what result is visible now? " +
                    "Describe only the observed outcome in the user's language. If unclear, say so.",
                view.jpegB64,
                currentViewOnly = true,
            ) to ConversationState.ReplyKind.Message
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolveCorrectionStep(
        utterance: String,
        taskTitle: String,
        sttMs: Long,
        turnStarted: Long,
    ): CorrectionStepResult {
        val awaitingClarification = pendingClarificationGoal != null
        // Earlier goals and completed actions can refer to a different display.
        val latest = utterance.substringBefore("\nAlready done:").substringAfterLast("\nCorrection: ")
        if (!awaitingClarification && !MonitorNavigator.looksLikeMonitorUtterance(latest)) {
            rejectedMonitors = emptySet()
            return CorrectionStepResult(effectiveGoal = utterance)
        }

        val cur = runCatching { helper.cursorInfo() }.getOrElse { HelperCursorInfo() }
        if (cur.monitors.isNotEmpty()) {
            knownMonitors = cur.monitors
        }
        val referenceMon = lastCapturedMonitor ?: cur.activeWindowMonitor
        val correction = MonitorNavigator.analyzeCorrection(
            utterance = latest,
            monitors = knownMonitors,
            lastMonitor = referenceMon,
            rejectedMonitors = rejectedMonitors,
            awaitingScreenClarification = awaitingClarification,
        )

        return when (correction) {
            is MonitorNavigator.MonitorCorrection.NoOtherMonitor -> {
                safeStopActing()
                showClarificationPrompt(
                    utterance = utterance,
                    taskTitle = taskTitle,
                    question = correction.message,
                    monitor = lastCapturedMonitor,
                    sttMs = sttMs,
                    decisionMs = 0L,
                    turnStarted = turnStarted,
                )
                CorrectionStepResult(handled = true, prefetchedCursor = cur)
            }
            is MonitorNavigator.MonitorCorrection.AskWhichMonitor -> {
                safeStopActing()
                if (correction.rejectPrevious) {
                    rejectedMonitors = rejectedMonitors + referenceMon
                }
                pendingClarificationGoal = pendingClarificationGoal
                    ?: if (correction.carryOverGoal && lastActiveGoal.isNotBlank()) lastActiveGoal else utterance
                appendLog("Asked user to clarify monitor: ${correction.question}")
                showClarificationPrompt(
                    utterance = utterance,
                    taskTitle = taskTitle,
                    question = correction.question,
                    monitor = lastCapturedMonitor ?: cur.activeWindowMonitor,
                    sttMs = sttMs,
                    decisionMs = 0L,
                    turnStarted = turnStarted,
                )
                CorrectionStepResult(handled = true, prefetchedCursor = cur)
            }
            is MonitorNavigator.MonitorCorrection.SwitchMonitor -> {
                safeStopActing()
                if (correction.rejectPrevious) {
                    rejectedMonitors = rejectedMonitors + referenceMon
                }
                val resumedGoal = pendingClarificationGoal
                pendingClarificationGoal = null
                val goal = when {
                    latest != utterance -> utterance
                    resumedGoal != null && correction.carryOverGoal -> resumedGoal
                    correction.carryOverGoal && lastActiveGoal.isNotBlank() -> lastActiveGoal
                    else -> utterance
                }
                appendLog("Switched capture target to Monitor ${correction.monitorIndex} (excluded=$rejectedMonitors)")
                CorrectionStepResult(
                    handled = false,
                    effectiveGoal = goal,
                    forcedStartMonitor = correction.monitorIndex,
                    correctionNote = correction.note,
                    bypassLocalAndDecision = true,
                    prefetchedCursor = cur,
                )
            }
            MonitorNavigator.MonitorCorrection.None -> {
                pendingClarificationGoal = null
                rejectedMonitors = emptySet()
                CorrectionStepResult(effectiveGoal = utterance, prefetchedCursor = cur)
            }
        }
    }

    private fun resolveLaunchTarget(action: LocalActionResult.LaunchApp): String {
        val raw = action.executableOrUri.trim()
        val lower = raw.lowercase()
        return when {
            (lower.startsWith("https://") && raw.length > 8) ||
                (lower.startsWith("http://") && raw.length > 7) ||
                lower.startsWith("ms-settings:") -> raw
            else -> action.appId
        }
    }

    private fun normalizeLaunchTarget(raw: String): String {
        val trimmed = raw.trim()
        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("ms-settings:") -> trimmed
            lower.endsWith(".exe") -> lower.removeSuffix(".exe")
            else -> trimmed
        }
    }

    private fun mapArrangeLayout(layout: String): String = when (layout.trim().lowercase()) {
        "max", "maximize", "maximized" -> "maximize"
        "min", "minimize", "minimized" -> "minimize"
        "top", "top_half" -> "top_half"
        "bottom", "bottom_half" -> "bottom_half"
        else -> layout.trim().lowercase()
    }

    private fun resolveTargetWindowHints(rawTarget: String): Pair<LocalActionResult.LaunchApp?, List<String>> {
        val known = LocalCommandGrammar.lookupKnownApp(rawTarget)
        if (known != null) return known to known.windowHints
        val cleaned = rawTarget.trim()
            .replace(Regex("""(?i)^(?:de|het|the|my|mijn|een|a|an)\s+"""), "")
            .trim()
        return null to listOfNotNull(cleaned.takeIf { it.isNotEmpty() })
    }

    private fun textMatchesHint(text: String, hint: String): Boolean {
        val trimmedHint = hint.trim()
        if (trimmedHint.isEmpty() || text.isBlank()) return false
        if (trimmedHint.length <= 4) {
            return Regex("""(?i)(?:^|[^a-z0-9])${Regex.escape(trimmedHint)}(?:$|[^a-z0-9])""").containsMatchIn(text)
        }
        return text.contains(trimmedHint, ignoreCase = true)
    }

    private fun locationMatchesHint(loc: VisitedLocation, openWin: HelperWindow, hint: String): Boolean =
        windowMatchesHint(openWin, hint) ||
            textMatchesHint(loc.windowTitle, hint) ||
            textMatchesHint(loc.processName.substringBeforeLast('.'), hint) ||
            textMatchesHint(loc.urlHint, hint)

    private fun primaryOrLandscapeMonitorIndex(): Int =
        knownMonitors.firstOrNull { it.primary }?.index
            ?: knownMonitors.firstOrNull { it.width >= it.height }?.index
            ?: 0

    private fun preferredSideBySideMonitor(
        explicitMonitor: Int?,
        mappedLayout: String,
        foundTargetWindow: Boolean = false,
        targetWindowMonitor: Int? = null,
        fallbackMonitor: Int? = null,
    ): Int? {
        if (explicitMonitor != null) return explicitMonitor
        if (mappedLayout == "left" || mappedLayout == "right") {
            val recentTiled = lastTiledMonitor
            if (recentTiled != null && (System.currentTimeMillis() - lastTiledAtMs) <= SIDE_BY_SIDE_PAIR_WINDOW_MS) {
                return recentTiled
            }
            if (foundTargetWindow) {
                val validTargetMon = targetWindowMonitor?.takeIf { idx ->
                    idx >= 0 && (knownMonitors.isEmpty() || knownMonitors.any { it.index == idx })
                }
                return validTargetMon ?: primaryOrLandscapeMonitorIndex()
            }
            return lastCapturedMonitor ?: fallbackMonitor ?: primaryOrLandscapeMonitorIndex()
        }
        return null
    }

    private fun recordTiledMonitorIfSideBySide(mappedLayout: String, arranged: ArrangeWindowResult) {
        if (arranged.arranged && (mappedLayout == "left" || mappedLayout == "right")) {
            lastTiledMonitor = arranged.monitorIndex
            lastTiledAtMs = System.currentTimeMillis()
        }
    }

    private suspend fun launchWindows() = runCatching { helper.listWindows() }
        .onFailure { if (it is CancellationException) throw it }
        .getOrDefault(emptyList())

    private suspend fun awaitFocusedLaunch(hints: List<String>, execGen: Long): HelperWindow? {
        val start = System.nanoTime()
        while (helper.isRunning && isExecutionCurrent(execGen) && elapsedMs(start) < 1_500L) {
            delay(50)
            checkExecutionCurrent(execGen)
            val matches = launchWindows().filter { it.focused }
            checkExecutionCurrent(execGen)
            findBestMatchingWindow(matches, hints)?.let { return it }
        }
        return null
    }

    private fun recordLaunch(window: HelperWindow, url: String) {
        lastCapturedMonitor = window.monitorIndex
        memory.recordLocation(window.title, window.process, window.hwnd, urlHint = url)
    }

    private fun windowMatchesHint(w: HelperWindow, hint: String): Boolean {
        val trimmedHint = hint.trim()
        if (trimmedHint.isEmpty()) return false
        if (trimmedHint.length <= 4) {
            val procBase = w.process.substringBeforeLast('.')
            if (procBase.equals(trimmedHint, ignoreCase = true)) return true
            return Regex("""(?i)(?:^|[^a-z0-9])${Regex.escape(trimmedHint)}(?:$|[^a-z0-9])""").containsMatchIn(w.title)
        }
        return w.process.contains(trimmedHint, ignoreCase = true) || w.title.contains(trimmedHint, ignoreCase = true)
    }

    private fun bestHintIndex(w: HelperWindow, hints: List<String>): Int {
        val idx = hints.indexOfFirst { windowMatchesHint(w, it) }
        return if (idx >= 0) idx else Int.MAX_VALUE
    }

    private fun findBestMatchingWindow(windows: List<HelperWindow>, hints: List<String>): HelperWindow? {
        if (hints.isEmpty() || windows.isEmpty()) return null
        return windows.withIndex()
            .filter { (_, w) -> w.hwnd != 0L && hints.any { windowMatchesHint(w, it) } }
            .minWithOrNull(
                compareBy<IndexedValue<HelperWindow>>(
                    { it.value.minimized },
                    { !it.value.focused },
                    { bestHintIndex(it.value, hints) },
                    { it.index },
                ),
            )?.value
    }

    private suspend fun resolveOrLaunchWindowForArrange(
        rawTarget: String,
        execGen: Long,
        actionGen: Long,
    ): HelperWindow? {
        val (knownApp, hints) = resolveTargetWindowHints(rawTarget)
        if (hints.isEmpty()) return null

        val openWindows = runCatching { helper.listWindows() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        val existing = findBestMatchingWindow(openWindows, hints)
        if (existing != null) {
            checkExecutionCurrent(execGen)
            val focused = helper.focusWindowByHwnd(existing.hwnd, gen = actionGen)
            lastCapturedMonitor = focused.monitorIndex
            memory.recordLocation(focused.title, focused.process, focused.hwnd)
            return focused
        }

        // No matching window is open yet: launch it and poll listWindows() up to 1200ms until it appears.
        val launchTarget = knownApp?.let(::resolveLaunchTarget)
            ?: normalizeLaunchTarget(hints.first())
        checkExecutionCurrent(execGen)
        val launched = runCatching { helper.launchApp(launchTarget, gen = actionGen) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
        if (launched == null || !launched.launched) return null

        val deadlineMs = System.nanoTime() / 1_000_000L + ARRANGE_LAUNCH_POLL_TIMEOUT_MS
        while (true) {
            checkExecutionCurrent(execGen)
            val currentWindows = runCatching { helper.listWindows() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(emptyList())
            val appeared = findBestMatchingWindow(currentWindows, hints)
            if (appeared != null) {
                checkExecutionCurrent(execGen)
                val focused = helper.focusWindowByHwnd(appeared.hwnd, gen = actionGen)
                lastCapturedMonitor = focused.monitorIndex
                memory.recordLocation(focused.title, focused.process, focused.hwnd)
                return focused
            }
            val nowMs = System.nanoTime() / 1_000_000L
            if (nowMs >= deadlineMs) return null
            delay(minOf(ARRANGE_LAUNCH_POLL_INTERVAL_MS, deadlineMs - nowMs))
        }
    }

    /** Return true when the intended window is ready for the rest of a spoken command. */
    private suspend fun executeLocalActionTurn(
        action: LocalActionResult,
        utterance: String,
        sttMs: Long,
        turnStarted: Long,
        prefs: LivePrefs,
        execGen: Long,
    ): LocalActionOutcome {
        if (action is LocalActionResult.Commands) {
            return try {
                runLocalGrammarTurn(action.commands, utterance, sttMs, turnStarted, prefs, execGen)
                LocalActionOutcome.Ready
            } catch (e: ExcelActionFailed) {
                reportInputFailure(execGen, e.feedback)
                LocalActionOutcome.Failed
            } catch (_: TypingInterrupted) {
                reportTypingInterrupted(execGen)
                LocalActionOutcome.Failed
            }
        }

        val url = action as? LocalActionResult.OpenUrl
        val app = action as? LocalActionResult.LaunchApp
        val label = url?.displayLabel ?: requireNotNull(app).displayLabel
        val hints = app?.windowHints ?: LocalCommandGrammar.lookupKnownApp("browser")?.windowHints.orEmpty()
        val taskTitle = liveText("Open $label", "$label openen")
        activeTaskTitle = taskTitle
        _state.update { it.copy(distilledTask = taskTitle, phase = LivePhase.Acting, statusText = taskTitle) }
        val gen = actionGeneration.incrementAndGet()
        var firstActionAt = 0L
        var accepted = false
        var window: HelperWindow? = null
        try {
            checkExecutionCurrent(execGen)
            helper.setActing(true, gen = gen)
            safeOverlayIfCurrent(execGen, "acting", taskTitle)
            val existing = app?.let { findBestMatchingWindow(launchWindows(), hints) }
            runWithTurnLease(gen, maxSteps = 2, allowHwndChange = true) {
                checkExecutionCurrent(execGen)
                firstActionAt = elapsedMs(turnStarted)
                if (existing != null) {
                    window = helper.focusWindowByHwnd(existing.hwnd, gen = gen)
                    accepted = window?.hwnd == existing.hwnd
                } else {
                    val target = url?.url ?: resolveLaunchTarget(requireNotNull(app))
                    accepted = helper.launchApp(target, gen = gen).launched
                }
            }
        } finally {
            if (isExecutionCurrent(execGen)) runCatching { helper.setActing(false, gen = gen) }
        }
        checkExecutionCurrent(execGen)
        if (accepted && window == null) {
            // ShellExecute can return while the old app still owns keyboard focus.
            // Overlap this wait with speech and never type a continuation into that old app.
            window = findBestMatchingWindow(launchWindows().filter { it.focused }, hints)
            if (window == null && app != null && conversation.active) {
                window = awaitFocusedLaunch(hints, execGen)
            } else if (window == null && url != null) {
                scope.launch { awaitFocusedLaunch(hints, execGen)?.let { recordLaunch(it, url.url) } }
            }
        }
        checkExecutionCurrent(execGen)
        val ready = accepted && window != null
        LiveTrace.current()?.event("launch.result", "target" to label, "accepted" to accepted, "focused" to ready)
        if (ready) recordLaunch(requireNotNull(window), url?.url.orEmpty())
        val caption = when {
            !accepted -> liveText("Couldn't open $label.", "Kon $label niet openen.")
            url != null -> liveText("Opening $label", "$label wordt geopend")
            ready -> liveText("Opened $label", "$label geopend")
            else -> liveText("I couldn't find the $label window.", "Ik zie het venster van $label nog niet.")
        }
        if (conversation.active) {
            memory.operator(caption)
            conversation.reply(caption, if (ready && url == null) ConversationState.ReplyKind.Completed else ConversationState.ReplyKind.Message)
        }
        _state.update { it.copy(phase = LivePhase.Idle, statusText = caption) }
        recordTelemetry(
            SixClockSample(
                utterance = utterance,
                route = "local_1ms",
                sttMs = sttMs,
                firstActionMs = firstActionAt,
                totalMs = elapsedMs(turnStarted),
                commandsRun = if (accepted) 1 else 0,
                cancelledReason = cancelledReason,
            ),
        )
        return when {
            !accepted -> LocalActionOutcome.Failed
            ready -> LocalActionOutcome.Ready
            else -> LocalActionOutcome.WaitingForWindow
        }
    }

    private fun HelperFrame.isExcelWindow() = activeProcess.substringBeforeLast('.').equals("excel", true)

    private class ExcelActionFailed(val feedback: String, cause: Exception) : Exception(feedback, cause)

    private suspend fun reportTypingInterrupted(execGen: Long) = reportInputFailure(
        execGen,
        liveText(
            "Typing stopped. Check the last line before continuing.",
            "Typen gestopt. Controleer de laatste regel voordat je doorgaat.",
        ),
    )

    private suspend fun reportInputFailure(execGen: Long, msg: String) {
        if (!isExecutionCurrent(execGen)) return
        appendLog(msg)
        if (conversation.active) conversation.reply(msg)
        _state.update { it.copy(phase = LivePhase.Error, statusText = msg) }
        safeOverlayIfCurrent(execGen, "error", msg, monitor = lastCapturedMonitor)
    }

    private suspend fun runLocalGrammarTurn(
        localCmds: List<LiveCommand>,
        utterance: String,
        sttMs: Long,
        turnStarted: Long,
        prefs: LivePrefs,
        execGen: Long,
    ) {
        val taskTitle = TaskDistiller.distillLocalCommands(localCmds, utterance)
        activeTaskTitle = taskTitle
        _state.update { it.copy(distilledTask = taskTitle) }
        var firstActionAt = 0L
        var count = 0
        val myActionGen = actionGeneration.incrementAndGet()
        val hasNative = localCmds.any { isNativeInput(it) }
        val canArrange = "arrange_window" in helper.capabilities

        suspend fun runOne(cmd: LiveCommand) {
            checkExecutionCurrent(execGen)
            LiveTrace.current()?.event("command.local", "command" to cmd.toString())
            if (count == 0) firstActionAt = elapsedMs(turnStarted)
            when (cmd) {
                LiveCommand.Stop -> {
                    cancelActive("voice_stop")
                    return
                }
                LiveCommand.PauseAlwaysOn -> {
                    setAlwaysOnPaused(true)
                    return
                }
                is LiveCommand.SetSpeed -> {
                    onUpdateSpeed(cmd.speed)
                    val caption = liveText("Cursor speed", "Cursorsnelheid") + " · " + cmd.speed.id
                    _state.update { it.copy(phase = LivePhase.Idle, statusText = caption) }
                    safeOverlayIfCurrent(execGen, "done", caption)
                    count++
                }
                is LiveCommand.LearnMacro -> {
                    grammar.learnMacro(cmd.trigger, cmd.commandLine)
                    val caption = liveText("Saved shortcut", "Snelkoppeling opgeslagen") + " · " + cmd.trigger
                    _state.update { it.copy(phase = LivePhase.Idle, statusText = caption) }
                    safeOverlayIfCurrent(execGen, "done", caption)
                    appendLog(caption)
                    count++
                }
                is LiveCommand.FocusWindow -> {
                    safeOverlayIfCurrent(execGen, "acting", taskTitle)
                    val focused = helper.focusWindow(cmd.query, gen = myActionGen)
                    lastCapturedMonitor = focused.monitorIndex
                    memory.recordLocation(focused.title, focused.process, focused.hwnd)
                    count++
                }
                is LiveCommand.Press -> {
                    val arrangeLayout = if (canArrange) when (cmd.chord.lowercase()) {
                        "win+left" -> "left"
                        "win+right" -> "right"
                        "win+up" -> "maximize"
                        "win+down" -> "minimize"
                        else -> null
                    } else null
                    if (arrangeLayout != null) {
                        safeOverlayIfCurrent(execGen, "acting", taskTitle)
                        val preferredMonitor = preferredSideBySideMonitor(explicitMonitor = null, mappedLayout = arrangeLayout)
                        val arranged = helper.arrangeWindow(arrangeLayout, monitorIndex = preferredMonitor, gen = myActionGen)
                        if (arranged.arranged) {
                            lastCapturedMonitor = arranged.monitorIndex
                            recordTiledMonitorIfSideBySide(arrangeLayout, arranged)
                            if (arranged.title.isNotBlank() || arranged.process.isNotBlank()) {
                                memory.recordLocation(arranged.title, arranged.process, arranged.hwnd)
                            }
                        }
                    } else {
                        updateOverlay("acting", taskTitle)
                        helper.press(cmd.chord, gen = myActionGen)
                    }
                    count++
                }
                is LiveCommand.ArrangeWindow -> {
                    safeOverlayIfCurrent(execGen, "acting", taskTitle)
                    val mappedLayout = mapArrangeLayout(cmd.layout)
                    val prevCapturedMonitor = lastCapturedMonitor
                    val targetWindow = if (cmd.target.isNotBlank()) {
                        resolveOrLaunchWindowForArrange(cmd.target, execGen, myActionGen)
                    } else {
                        null
                    }
                    val preferredMonitor = preferredSideBySideMonitor(
                        explicitMonitor = cmd.monitorIndex,
                        mappedLayout = mappedLayout,
                        foundTargetWindow = targetWindow != null,
                        targetWindowMonitor = targetWindow?.monitorIndex,
                        fallbackMonitor = prevCapturedMonitor,
                    )
                    if (cmd.target.isBlank() || targetWindow != null) {
                        val arranged = helper.arrangeWindow(
                            layout = mappedLayout,
                            hwnd = targetWindow?.hwnd,
                            monitorIndex = preferredMonitor,
                            gen = myActionGen,
                        )
                        if (arranged.arranged) {
                            lastCapturedMonitor = arranged.monitorIndex
                            recordTiledMonitorIfSideBySide(mappedLayout, arranged)
                            if (arranged.title.isNotBlank() || arranged.process.isNotBlank()) {
                                memory.recordLocation(arranged.title, arranged.process, arranged.hwnd)
                            }
                        }
                        count++
                    }
                }
                is LiveCommand.LaunchApp -> {
                    safeOverlayIfCurrent(execGen, "acting", taskTitle)
                    helper.launchApp(normalizeLaunchTarget(cmd.target), gen = myActionGen)
                    count++
                }
                else -> {
                    dispatchCommand(cmd, frame = null, speed = prefs.cursorSpeed, taskTitle = taskTitle, effectiveGen = myActionGen, run = null)
                    count++
                }
            }
        }

        try {
            checkExecutionCurrent(execGen)
            helper.setActing(true, gen = myActionGen)
            if (hasNative && helper.supportsLease) {
                runWithTurnLease(
                    myActionGen,
                    maxSteps = (localCmds.size * 3 + 4).coerceAtMost(32),
                    allowHwndChange = localCmds.none { it is LiveCommand.ExcelEdit },
                ) {
                    for (cmd in localCmds) runOne(cmd)
                }
            } else {
                for (cmd in localCmds) {
                    if (isNativeInput(cmd)) {
                        helper.guardedInput(null, myActionGen) { runOne(cmd) }
                    } else {
                        runOne(cmd)
                    }
                }
            }
            if (conversation.active && count > 0) {
                memory.operator(taskTitle)
                if (localCmds.any { it is LiveCommand.SetSpeed || it is LiveCommand.LearnMacro }) {
                    conversation.reply(_state.value.statusText)
                } else conversation.reply(taskTitle, ConversationState.ReplyKind.Completed)
            }
        } finally {
            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = myActionGen) }
            }
        }
        if (execGen == executionGeneration.get()) {
            recordTelemetry(
                SixClockSample(
                    utterance = utterance,
                    route = "local_1ms",
                    sttMs = sttMs,
                    firstActionMs = firstActionAt,
                    totalMs = elapsedMs(turnStarted),
                    commandsRun = count,
                    cancelledReason = cancelledReason,
                ),
            )
        }
    }

    private fun handoffCaption(): String = "Sent to ${assistantNameProvider().trim().ifBlank { "Assistant" }}"

    private suspend fun runAgentHandoff(
        effectiveGoal: String,
        utterance: String,
        cursor: HelperCursorInfo,
        decision: DecisionOutput,
        sttMs: Long,
        turnStarted: Long,
    ) {
        if (handoff != null) {
            val result = handoff.submit(LiveAssignmentRequest(java.util.UUID.randomUUID().toString(), effectiveGoal))
            safeOverlay("done", result.caption())
            return
        }
        val screen = if (decision.attachScreenForAgent) {
            runCatching {
                val mon = cursor.activeWindowMonitor.takeIf { knownMonitors.any { m -> m.index == it } }
                val shot = helper.snapshot(maxWidth = 1280, quality = 80, includeWindows = false, monitor = mon)
                val bytes = Base64.getDecoder().decode(shot.jpegB64)
                ImageCodec.prepareFast(bytes, shot.jpegB64)
            }.getOrNull()
        } else {
            null
        }
        safeOverlay("done", handoffCaption())
        budget.egress.handoff(null, effectiveGoal, screen) { onAskAgent(effectiveGoal, screen) }
        recordTelemetry(
            SixClockSample(
                utterance = utterance,
                route = "agent_handoff",
                sttMs = sttMs,
                decisionMs = decision.latencyMs,
                totalMs = elapsedMs(turnStarted),
            ),
        )
    }

    private class ApprovalStopped(val result: ApprovalResult) : CancellationException(result.name)

    private suspend fun runTier3Planner(
        execGen: Long,
        effectiveGoal: String,
        initialTaskTitle: String,
        initialTargetMonitor: Int?,
        correctionNote: String,
        decision: DecisionOutput,
        prefs: LivePrefs,
        sttMs: Long,
        turnStarted: Long,
        prefetchedUia: UiElementListResult? = null,
    ) {
        lastActiveGoal = effectiveGoal
        val run = PlannerRunState(
            execGen = execGen,
            actionGen = actionGeneration.incrementAndGet(),
            taskTitle = initialTaskTitle,
            targetMonitor = initialTargetMonitor,
            effectiveGoal = effectiveGoal,
            correctionNote = correctionNote,
            decisionRisk = decision.risk,
            turnStarted = turnStarted,
            prefetchedUia = prefetchedUia,
            task = if (conversation.active && decision.provider != "rule_engine") memory.task else LiveMemory.Task(),
        )
        decision.pendingLaunch?.let { launch ->
            run.history.add("Windows already accepted \"$launch\". Wait for or focus that window before continuing. Do not launch it again.")
        }
        var telemetryRecorded = false

        fun emitTelemetryOnce() {
            if (telemetryRecorded || execGen != executionGeneration.get()) return
            telemetryRecorded = true
            recordTelemetry(
                SixClockSample(
                    utterance = effectiveGoal,
                    route = if (run.askedQuestion != null) "monitor_clarify" else "live_stream",
                    sttMs = sttMs,
                    captureMs = run.totalCaptureMs,
                    decisionMs = decision.latencyMs,
                    firstTokenMs = run.firstTokenMs,
                    firstActionMs = run.firstActionMs,
                    totalMs = elapsedMs(turnStarted),
                    commandsRun = run.commandsRun,
                    transport = run.lastTransport,
                    returnedTier = run.lastReturnedTier,
                    cancelledReason = cancelledReason,
                ),
            )
        }

        try {
            checkExecutionCurrent(execGen)
            helper.setActing(true, gen = run.actionGen)
            safeOverlayIfCurrent(execGen, "acting", run.taskTitle, monitor = run.targetMonitor)

            var iteration = 0
            while (scope.isActive && isExecutionCurrent(execGen)) {
                iteration++
                val previousNotes = run.task.notes
                val plannerPrefs = prefs.forLiveStep(run.retryEmpty || run.consecutiveNoteUpdates > 1)
                trace("planner.step.$iteration." + when (plannerPrefs.plannerModel) {
                    LivePrefs.DEFAULT_PLANNER_MODEL -> "terra"
                    "gpt-6.3-astra" -> "astra"
                    else -> "custom"
                })
                runSinglePlannerIteration(run, iteration, plannerPrefs)
                if (run.finished || run.escalatedToAgent) break
                // Close-ups and notes share a limited number of read-only turns.
                if (run.sawAnyActionInTurn) run.consecutiveNoteUpdates = 0
                else if ((run.inspection.hasPending || run.task.notes != previousNotes) && ++run.consecutiveNoteUpdates <= 2) {
                    run.sawAnyActionInTurn = true
                }
                if (!run.sawAnyActionInTurn && (!conversation.active || run.retryEmpty)) {
                    if (run.inspection.hasInspected) {
                        run.askedQuestion = liveText(
                            "I couldn't read that. Can you show me the detail you mean?",
                            "Ik kon dat niet lezen. Kun je laten zien welk detail je bedoelt?",
                        )
                    } else if (conversation.active) {
                        run.askedQuestion = liveText(
                            "I couldn't find the next step. What should I do next?",
                            "Ik kon de volgende stap niet bepalen. Wat moet ik nu doen?",
                        )
                    }
                    break
                }
                run.retryEmpty = !run.sawAnyActionInTurn
                val launchFromHwnd = run.pendingLaunchFromHwnd
                if (launchFromHwnd != null) {
                    run.pendingLaunchFromHwnd = null
                    run.needsNavigationSettle = false
                    awaitLaunchedWindow(run, launchFromHwnd)
                } else if (run.needsNavigationSettle) {
                    run.needsNavigationSettle = false
                    delay(50)
                }
            }

            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = run.actionGen) }
                // Record true execution totalMs BEFORE any overlay display/fade work!
                emitTelemetryOnce()
                if (cancelledReason == null) {
                    if (conversation.active && !run.finished) {
                        run.finalCaption = liveText("I couldn't verify completion.", "Ik kon de uitkomst niet controleren.")
                    }
                    finishTier3Overlay(run)
                    if (conversation.active && execGen == executionGeneration.get()) {
                        run.afterApproval?.let { conversation.fireApprovalEvent(it) }
                    }
                }
            }
        } catch (cancel: CancellationException) {
            LiveTrace.current()?.event("planner.cancel", "cause" to cancel.javaClass.simpleName,
                "approval" to (cancel as? ApprovalStopped)?.result?.name)
            if (execGen == executionGeneration.get() && cancelledReason == null) {
                val message = when (cancel) {
                    is ApprovalStopped -> when (cancel.result) {
                        ApprovalResult.TargetChanged -> liveText("The screen changed. Action cancelled.", "Het scherm is veranderd. Actie geannuleerd.")
                        ApprovalResult.TimedOut -> liveText("Approval timed out. Action cancelled.", "Bevestiging verlopen. Actie geannuleerd.")
                        else -> liveText("Action cancelled.", "Actie geannuleerd.")
                    }
                    is TimeoutCancellationException -> liveText("Live timed out. Check the screen before continuing.", "Live reageerde te laat. Controleer het scherm voordat je verdergaat.")
                    is PlannerCancelled -> liveText("The planner cancelled its response.", "De planner heeft het antwoord geannuleerd.")
                    else -> liveText("The task was interrupted. Check the screen before continuing.", "De taak is onderbroken. Controleer het scherm voordat je verdergaat.")
                }
                cancelledReason = when (cancel) {
                    is ApprovalStopped -> "approval ${cancel.result}"
                    is PlannerCancelled -> "planner response cancelled"
                    is TimeoutCancellationException -> "live timeout"
                    else -> cancel::class.simpleName ?: "interrupted"
                }
                conversation.reply(message)
            }
        } catch (e: Exception) {
            LiveTrace.current()?.event("planner.error", "cause" to e.javaClass.simpleName)
            if (execGen == executionGeneration.get()) {
                if (e is ExcelActionFailed) {
                    reportInputFailure(execGen, e.feedback)
                    return
                }
                if (e is TypingInterrupted) {
                    reportTypingInterrupted(execGen)
                    return
                }
                if (e is PlannerContextFull && conversation.active) {
                    run.askedQuestion = liveText("I ran out of context. Which step should I continue with?", "Mijn context is vol. Met welke stap zal ik verdergaan?")
                    finishTier3Overlay(run)
                    return
                }
                val panel = e is SystemPanelHidden
                if (conversation.active) conversation.notice(if (panel) ConversationState.Notice.SystemPanel else ConversationState.Notice.Routing)
                val msg = if (conversation.active && !panel) liveText("Action interrupted.", "Actie onderbroken.") else e.message?.take(100) ?: "Couldn't complete that action. Try again."
                val detail = e.message?.take(120)?.let { " (${e.javaClass.simpleName}: $it)" }.orEmpty()
                _state.update { it.copy(phase = LivePhase.Error, statusText = msg) }
                appendLog("Error: $msg$detail")
                safeOverlayIfCurrent(execGen, "error", msg, monitor = lastCapturedMonitor)
            }
        } finally {
            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = run.actionGen) }
                emitTelemetryOnce()
            }
        }
    }

    /** Waits briefly for a launched app (e.g. Excel, Notepad, browser) to create and focus its window. */
    private suspend fun awaitLaunchedWindow(run: PlannerRunState, previousHwnd: Long) {
        val deadlineMs = System.nanoTime() / 1_000_000L + 2_500L
        while (scope.isActive && isExecutionCurrent(run.execGen)) {
            delay(50)
            checkExecutionCurrent(run.execGen)
            val focused = runCatching { helper.listWindows() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(emptyList())
                .firstOrNull { it.focused && it.hwnd != 0L }
            if (focused != null && focused.hwnd != previousHwnd) {
                run.targetMonitor = focused.monitorIndex
                lastCapturedMonitor = focused.monitorIndex
                memory.recordLocation(focused.title, focused.process, focused.hwnd)
                return
            }
            if (System.nanoTime() / 1_000_000L >= deadlineMs) return
        }
    }

    private suspend fun runSinglePlannerIteration(
        run: PlannerRunState,
        iteration: Int,
        prefs: LivePrefs,
    ) {
        checkExecutionCurrent(run.execGen)
        val frameGen = run.actionGen
        run.activeTurnLease = null
        run.planningLeaseStepsLeft = 0

        val (frame, uiaResult) = coroutineScope {
            val focus = async { helper.planningFocus(frameGen) }
            run.controlReads.observe(controls) {
                val visuals = conversation.visuals
                val candidate = if (conversation.active && helper.supportsLease) {
                    visuals.planningFrame(run.targetMonitor, afterFrameId = run.lastPlanningFrameId, afterInputMs = run.lastInputCompletedMs)
                } else null
                val reused = candidate?.takeIf { frame ->
                    val lease = helper.authorizeTurn(
                        gen = frameGen,
                        maxSteps = DEFAULT_TURN_LEASE_STEPS,
                        ttlMs = 12_000L,
                        allowHwndChange = false,
                    )
                    val matches = lease.foregroundHwnd != 0L && lease.foregroundHwnd == frame.foregroundHwnd &&
                        lease.activeWindow == frame.activeWindow && lease.activeProcess.equals(frame.activeProcess, true) &&
                        visuals.freshFrameIfRecent(targetMonitor = run.targetMonitor)?.frameId == frame.frameId
                    if (matches) {
                        run.activeTurnLease = lease
                        run.planningLeaseStepsLeft = lease.maxSteps
                    }
                    matches
                }
                reused ?: run {
                    val snap = helper.guardedSnapshot(
                        gen = frameGen,
                        maxWidth = LIVE_FRAME_WIDTH,
                        quality = LIVE_FRAME_QUALITY,
                        includeWindows = true,
                        monitor = run.targetMonitor,
                        leaseSteps = DEFAULT_TURN_LEASE_STEPS,
                        allowHwndChange = false,
                    )
                    run.planningLeaseStepsLeft = if (helper.supportsLease) DEFAULT_TURN_LEASE_STEPS else 1
                    snap
                }
            }.also { (captured, _) ->
                run.inputObservation = InputObservation(captured.frameId, frameGen, focus.await())
            }
        }

        run.lastPlanningFrameId = frame.frameId
        run.unusedPlanningFrame = frame
        run.unusedPlanningGen = frameGen
        run.unusedPlanningAtMs = System.currentTimeMillis()
        checkExecutionCurrent(run.execGen)
        lastCapturedMonitor = frame.monitorIndex
        run.checkedMonitors.add(frame.monitorIndex)
        frame.monitors?.takeIf { it.isNotEmpty() }?.let { knownMonitors = it }
        run.totalCaptureMs += frame.captureMs
        if (frame.activeWindow.isNotBlank()) {
            memory.recordLocation(frame.activeWindow, frame.activeProcess, frame.foregroundHwnd)
        }
        safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = frame.monitorIndex)

        if (uiaResult?.timedOut == true) {
            appendLog(liveText("UI Automation timed out. Continuing with the screenshot.", "UI Automation reageerde te laat. Ik ga verder met de schermafbeelding."))
        }
        run.currentUiElements = uiaResult?.elements.orEmpty()
        run.currentWindowRect = uiaResult?.windowRect

        checkExecutionCurrent(run.execGen)
        if (conversation.active && run.task.source == null && frame.jpegB64.isNotBlank()) {
            run.task.source = frame
        }
        val detail = run.inspection.take(helper, frame)
        checkExecutionCurrent(run.execGen)
        if (detail != null) {
            run.totalCaptureMs += detail.frame.captureMs
            memory.recordAnchor(run.task, frame, detail.box)
        }
        val allowReflex = conversation.active && conversation.state.value.sharing && !conversation.state.value.paused &&
            "reflex" in helper.capabilities && run.decisionRisk == ActionRisk.Safe && !run.sendingMessage &&
            !run.messageSent && !isConsequentialUtterance(run.effectiveGoal) && frame.monitorIndex !in rejectedMonitors
        val req = PlannerRequest(
            goal = run.effectiveGoal,
            frame = frame,
            windows = MonitorNavigator.forPlanner(run.effectiveGoal, frame.windows.orEmpty()),
            history = run.history.takeLast(8),
            iteration = iteration,
            sessionSummary = if (conversation.active) {
                "Hands-free conversation. " + memory.plannerContext(budget.boundedContextSummary(), frame) +
                    "\nRecent conversation for reference only: " + memory.recentForGoal().takeLast(5).joinToString("\n") +
                    if (allowReflex) REFLEX_GUIDANCE else ""
            } else budget.boundedContextSummary(),
            monitors = knownMonitors,
            excludedMonitors = rejectedMonitors,
            checkedMonitors = run.checkedMonitors.toSet(),
            correctionNote = run.correctionNote,
            uiElements = run.currentUiElements.forPlanner(run.effectiveGoal),
            visualSummary = listOfNotNull(
                uiaResult.plannerHint(run.effectiveGoal).ifEmpty { null },
                if (conversation.active) conversation.visuals.taskSummary(frame).ifEmpty { null } else null,
            ).joinToString(" "),
            sourceJpeg = detail?.frame?.jpegB64 ?: run.task.sourceFor(frame),
            inspectedRegion = detail?.box,
            taskNotes = run.task.notes,
            retryEmpty = run.retryEmpty,
            sendingMessage = run.sendingMessage,
            supportsStroke = "stroke" in helper.capabilities,
            supportsExcelTable = "excel_table" in helper.capabilities && frame.isExcelWindow(),
            supportsExcelChart = "excel_bar_chart" in helper.capabilities && frame.isExcelWindow(),
            activeRules = conversation.ruleEngine.activeContextRules().map { it.action },
        )

        LiveTrace.current()?.event("planner.screen", "iteration" to iteration, "frame" to frame.frameId,
            "monitor" to frame.monitorIndex, "captureMs" to frame.captureMs, "process" to frame.activeProcess,
            "title" to frame.activeWindow, "uiaTimeout" to uiaResult?.timedOut, "uia" to Json.encodeToJsonElement(req.uiElements),
            "retryEmpty" to run.retryEmpty, "model" to prefs.plannerModel)
        // A status produced before the previous input describes the old screen.
        // The next view can confirm a different outcome or supply an updated answer.
        if (run.actedOnFrame) run.lastMessageText = null
        run.sawAnyActionInTurn = false
        run.actedOnFrame = false
        run.discardRemainingInTurn = false

        trace("planner.request")
        var reflex: ReflexCommand? = null
        planner.streamPlan(req, prefs).collect { event ->
            checkExecutionCurrent(run.execGen)
            when (event) {
                is PlannerEvent.FirstToken -> {
                    trace("planner.first-token." + event.elapsedMs)
                    if (run.firstTokenMs == 0L) run.firstTokenMs = event.elapsedMs
                }
                is PlannerEvent.Complete -> {
                    run.lastTransport = event.transport
                    run.lastReturnedTier = event.returnedTier
                    budget.recordPlannerTurn(
                        distilledTask = if (iteration == 1) run.taskTitle else "",
                        actualInputTokens = event.inputTokens,
                        actualOutputTokens = event.outputTokens,
                        framesSent = if (req.sourceJpeg == null) 1 else 2,
                        cachedInputTokens = event.cachedInputTokens ?: 0L,
                        model = prefs.plannerModel.ifBlank { LivePrefs.DEFAULT_PLANNER_MODEL },
                    )
                    _state.update { it.copy(sessionUsage = budget.snapshot()) }
                }
                is PlannerEvent.Command -> {
                    LiveTrace.current()?.event("command.proposed", "line" to event.rawLine,
                        "iteration" to iteration, "elapsedMs" to event.elapsedMs)
                    if (run.discardRemainingInTurn) {
                        LiveTrace.current()?.event("command.skipped", "reason" to "plan_ended_or_needs_new_frame")
                    } else if (event.command is ReflexCommand) {
                        reflex = event.command
                        run.discardRemainingInTurn = true
                    } else {
                        handleStreamedCommand(run, event, frame, prefs)
                        if (isNativeInput(event.command)) run.lastInputCompletedMs = System.currentTimeMillis()
                    }
                }
            }
        }
        // Consume the planner stream before review. No follow-up plan or replay after a rule.
        val command = reflex ?: return
        run.finished = true
        run.lastMessageText = null
        val target = command.takeIf { allowReflex && !run.actedOnFrame && run.lastInput == null }
            ?.ground(frame, run.currentUiElements)
        if (target == null) {
            run.finalCaption = liveText("I can’t safely repeat that click.", "Ik kan die klik niet veilig herhalen.")
            return
        }
        val reviewed = approvedFrame(run, frame, command, null, false, reflex = target)
        checkExecutionCurrent(run.execGen)
        check(conversation.active && conversation.state.value.sharing && !conversation.state.value.paused)
        activeTaskTitle = target.caption
        _state.update { it.copy(phase = LivePhase.Acting, statusText = target.caption, distilledTask = target.caption) }
        updateOverlay("acting", target.caption, subPill = target.caption, monitor = frame.monitorIndex)
        checkExecutionCurrent(run.execGen)
        val (count, reason) = helper.guardedInput(reviewed, run.actionGen) { helper.reflex(target.rule, run.actionGen) }
        checkExecutionCurrent(run.execGen)
        LiveTrace.current()?.event("reflex.stopped", "clicks" to count, "reason" to reason)
        run.commandsRun += count
        run.finalCaption = liveText("Rule stopped after $count clicks.", "Regel gestopt na $count klikken.")
    }

    // The planner can rename a button between frames. UIA can also renumber controls.
    // Compare the actual click or keystroke, independent of how it was described.
    private fun PlannerRunState.inputKey(cmd: LiveCommand, frame: HelperFrame): LiveCommand = when (cmd) {
        is LiveCommand.Click -> LiveCommand.Click(cmd.x, cmd.y, cmd.button, cmd.count)
        is LiveCommand.ClickElement -> currentUiElements.firstOrNull { it.id == cmd.elementId }?.let {
            val (x, y) = frame.toImagePoint(it.centerX, it.centerY) ?: return@let null
            LiveCommand.Click(x, y, cmd.button, cmd.count)
        } ?: cmd
        is LiveCommand.Press -> LiveCommand.Press(cmd.chord.lowercase())
        else -> cmd
    }

    private suspend fun handleStreamedCommand(
        run: PlannerRunState,
        event: PlannerEvent.Command,
        frame: HelperFrame,
        prefs: LivePrefs,
    ) {
        checkExecutionCurrent(run.execGen)
        val cmd = event.command
        if (conversation.active && isNativeInput(cmd)) {
            if (run.messageSent) {
                LiveTrace.current()?.event("command.skipped", "reason" to "already_sent")
                // A send is a single operation. Only observation is allowed afterwards.
                run.finished = true
                run.askedQuestion = liveText("Did that send the message?", "Is het bericht daarmee verstuurd?")
                run.discardRemainingInTurn = true
                return
            }
            val previous = run.lastInput
            // Caret movement is invisible at this tolerance. Enter and Space can submit a form.
            val repeatedInput = (cmd is LiveCommand.Click || cmd is LiveCommand.ClickElement ||
                cmd is LiveCommand.TypeText || cmd is LiveCommand.ExcelEdit || (cmd is LiveCommand.Press &&
                    !NAVIGATION_CHORD.matches(cmd.chord))) &&
                previous != null &&
                previous.first == run.inputKey(cmd, frame) &&
                previous.second !== frame &&
                previous.second.sameTargetOffMain(frame)
            if (repeatedInput) {
                LiveTrace.current()?.event("command.skipped", "reason" to "repeated_input")
                run.finished = true
                run.discardRemainingInTurn = true
                run.askedQuestion = if (cmd is LiveCommand.TypeText) liveText(
                    "That text may already be there. Check the last line before continuing.",
                    "Die tekst staat er mogelijk al. Controleer de laatste regel voordat je doorgaat.",
                ) else liveText(
                    "The screen hasn't changed. Should I try again?",
                    "Het scherm is niet veranderd. Zal ik het opnieuw proberen?",
                )
                return
            }
        }
        if (conversation.active && (cmd is LiveCommand.Done || cmd == LiveCommand.Stop) &&
            run.lastInput == null && run.lastMessageText.isNullOrBlank() && !run.drewAnnotation
        ) {
            LiveTrace.current()?.event("command.skipped", "reason" to "unverified_completion")
            // A bare completion cannot establish that a requested action happened.
            run.discardRemainingInTurn = true
            return
        }

        when (cmd) {
            is LiveCommand.Remember -> {
                if (run.task.notes.isEmpty() && frame.jpegB64.isNotBlank()) run.task.source = frame
                run.task.remember(cmd.notes)
            }
            is LiveCommand.TaskTitle -> {
                run.taskTitle = TaskDistiller.formatTitle(cmd.title)
                activeTaskTitle = run.taskTitle
                overlay.update { bar ->
                    if (bar?.state == "acting" || bar?.state == "working") bar.copy(caption = run.taskTitle) else bar
                }
                _state.update { it.copy(distilledTask = run.taskTitle, statusText = run.taskTitle) }
            }
            is LiveCommand.Done -> {
                if (conversation.active && run.actedOnFrame) {
                    LiveTrace.current()?.event("command.skipped", "reason" to "verify_new_frame")
                    // This plan was made before Windows received the input. Observe its result first.
                    run.discardRemainingInTurn = true
                    run.needsNavigationSettle = true
                    return
                }
                run.finished = true
                run.finalCaption = cmd.summary
                run.discardRemainingInTurn = true
            }
            is LiveCommand.AskUser -> {
                run.askedQuestion = cmd.question
                pendingClarificationGoal = run.effectiveGoal
                run.finished = true
                run.discardRemainingInTurn = true
                run.commandsRun++
                run.history.add(event.rawLine)
                runCatching { helper.setActing(false, gen = run.actionGen) }
            }
            is InspectRegion -> {
                run.discardRemainingInTurn = true
                if (run.actedOnFrame) return // Windows has already received input based on this image.
                val accepted = run.inspection.request(frame, cmd.region)
                run.history.add(if (accepted) event.rawLine else "Close-up unavailable. Use a smaller box or ask for help.")
            }
            is LiveCommand.InspectMonitor -> {
                val valid = knownMonitors.isEmpty() || knownMonitors.any { it.index == cmd.monitorIndex }
                if (valid) {
                    run.targetMonitor = cmd.monitorIndex
                    run.sawAnyActionInTurn = true
                    run.discardRemainingInTurn = true
                    run.commandsRun++
                    run.history.add("monitor ${cmd.monitorIndex} (switched view; awaiting fresh screenshot)")
                    safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = cmd.monitorIndex)
                } else {
                    run.history.add("monitor ${cmd.monitorIndex} invalid (available: ${knownMonitors.map { it.index }})")
                    run.sawAnyActionInTurn = true
                    run.discardRemainingInTurn = true
                }
            }
            is LiveCommand.FocusWindow -> handleFocusWindowCommand(run, cmd, event.rawLine, frame, prefs)
            is LiveCommand.AskAgent -> {
                run.escalatedToAgent = true
                run.finished = true
                run.discardRemainingInTurn = true
                if (conversation.active || handoff != null) {
                    if (conversation.active) conversation.notice(ConversationState.Notice.Handoff)
                    run.finalCaption = liveText("Ask Clark directly.", "Vraag het Clark rechtstreeks.")
                    return
                }
                val screen = if (cmd.attachScreen) {
                    runCatching {
                        val bytes = Base64.getDecoder().decode(frame.jpegB64)
                        ImageCodec.prepareFast(bytes, frame.jpegB64)
                    }.getOrNull()
                } else {
                    null
                }
                budget.egress.handoff(null, cmd.prompt, screen) { onAskAgent(cmd.prompt, screen) }
                run.finalCaption = handoffCaption()
            }
            LiveCommand.Stop -> {
                run.finished = true
                run.discardRemainingInTurn = true
            }
            LiveCommand.PauseAlwaysOn -> {
                run.finished = true
                run.discardRemainingInTurn = true
                setAlwaysOnPaused(true)
            }
            else -> handleDirectActionCommand(run, cmd, event.rawLine, frame, prefs)
        }
    }

    private suspend fun handleFocusWindowCommand(
        run: PlannerRunState,
        cmd: LiveCommand.FocusWindow,
        rawLine: String,
        frame: HelperFrame,
        prefs: LivePrefs,
    ) {
        checkExecutionCurrent(run.execGen)
        val targets = frame.windows.orEmpty().windowTargets(cmd.query)
        if (targets.size > 1) {
            run.askedQuestion = liveText("Which window do you mean?", "Welk venster bedoel je?")
            pendingClarificationGoal = run.effectiveGoal
            run.finished = true
            run.discardRemainingInTurn = true
            runCatching { helper.setActing(false, gen = run.actionGen) }
            return
        }
        safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = frame.monitorIndex)
        val (inputFrame, lease) = inputGrantFor(run, frame)
        if (inputFrame == null && lease == null) return replanAfterTargetChange(run, rawLine)
        val focused = try {
            executeUnderGrant(inputFrame, lease, run.actionGen) {
                try {
                    if (run.firstActionMs == 0L) run.firstActionMs = elapsedMs(run.turnStarted)
                    targets.singleOrNull()?.takeIf { it.zOrder != Int.MAX_VALUE }
                        ?.let { helper.focusWindowByHwnd(it.hwnd, gen = run.actionGen) }
                        ?: helper.focusWindow(cmd.query, gen = run.actionGen)
                } catch (e: IllegalStateException) {
                    // A lookup miss sends no input. Consume the frame/lease but keep the generation
                    // for a fresh observation. Any other failure still disarms guardedInput.
                    if (e.message != "no window matching \"${cmd.query}\"") throw e
                    null
                }
            }
        } catch (e: Exception) {
            if (isForegroundOrLeaseRevoked(e)) {
                replanAfterTargetChange(run, rawLine)
                return
            }
            throw e
        }
        if (focused != null) {
            run.consecutiveFocusErrors = 0
            run.actedOnFrame = true
            run.inspection.afterInput()
            val movedMonitor = focused.monitorIndex != frame.monitorIndex
            val changedActive = !focused.title.equals(frame.activeWindow, ignoreCase = true)
            run.targetMonitor = focused.monitorIndex
            lastCapturedMonitor = focused.monitorIndex
            run.sawAnyActionInTurn = true
            run.commandsRun++
            memory.recordLocation(focused.title, focused.process, focused.hwnd)
            safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = focused.monitorIndex)
            if (conversation.active) {
                run.lastInput = cmd to frame
                run.task.recordInput(rawLine)
                memory.operator("Focused " + focused.title.take(120))
            }
            if (movedMonitor || changedActive) {
                run.discardRemainingInTurn = true
                run.needsNavigationSettle = true
                run.history.add(
                    "$rawLine -> focused '${focused.title}' on Monitor ${focused.monitorIndex} " +
                        "(re-capturing Monitor ${focused.monitorIndex} before clicking)",
                )
            } else {
                run.history.add(rawLine)
            }
            return
        }

        run.consecutiveFocusErrors++
        LiveTrace.current()?.event("command.skipped", "reason" to "window_not_found", "line" to rawLine)
        run.history.add("$rawLine failed (window not found)")
        // A named drawing or notes app can be installed but closed.
        val app = LocalCommandGrammar.lookupKnownApp(normalizeLaunchTarget(cmd.query))?.appId
        if (conversation.active && run.consecutiveFocusErrors == 1 &&
            (app == "obsidian" || app == "tldraw") &&
            run.effectiveGoal.contains(app, ignoreCase = true) && app !in run.launchedApps
        ) {
            handleDirectActionCommand(run, LiveCommand.LaunchApp(app), "launch \"$app\"", frame, prefs)
            return
        }
        run.discardRemainingInTurn = true
        if (run.consecutiveFocusErrors <= 2) {
            run.sawAnyActionInTurn = true
        } else {
            run.askedQuestion = if (knownMonitors.size >= 2) {
                MonitorNavigator.formatWhichScreenQuestion(
                    candidates = knownMonitors,
                    all = knownMonitors,
                    dutch = MonitorNavigator.detectDutch(run.effectiveGoal),
                )
            } else if (MonitorNavigator.detectDutch(run.effectiveGoal)) {
                "Ik kan '${cmd.query}' niet vinden. Staat het venster open?"
            } else {
                "I could not find '${cmd.query}'. Is that window open?"
            }
            pendingClarificationGoal = run.effectiveGoal
            run.finished = true
            runCatching { helper.setActing(false, gen = run.actionGen) }
        }
    }

    private suspend fun handleDirectActionCommand(
        run: PlannerRunState,
        cmd: LiveCommand,
        rawLine: String,
        frame: HelperFrame,
        prefs: LivePrefs,
    ) {
        checkExecutionCurrent(run.execGen)
        if (frame.monitorIndex in rejectedMonitors && isDirectScreenMutation(cmd)) {
            run.discardRemainingInTurn = true
            LiveTrace.current()?.event("command.skipped", "reason" to "excluded_monitor")
            val nextMon = knownMonitors.firstOrNull {
                it.index !in rejectedMonitors && it.index !in run.checkedMonitors
            } ?: knownMonitors.firstOrNull { it.index !in rejectedMonitors }
            if (nextMon != null) {
                run.targetMonitor = nextMon.index
                run.sawAnyActionInTurn = true
                run.history.add(
                    "blocked '$rawLine' on excluded Monitor ${frame.monitorIndex}; switching to Monitor ${nextMon.index}",
                )
            } else {
                run.askedQuestion = MonitorNavigator.formatWhichScreenQuestion(
                    candidates = knownMonitors,
                    all = knownMonitors,
                    dutch = MonitorNavigator.detectDutch(run.effectiveGoal),
                )
                pendingClarificationGoal = run.effectiveGoal
                run.finished = true
                runCatching { helper.setActing(false, gen = run.actionGen) }
            }
            return
        }

        // Resolve and re-validate UIA target before executing ClickElement.
        var resolvedElementPoint: Pair<Int, Int>? = null
        var resolvedElementLabel: String? = null
        if (cmd is LiveCommand.ClickElement) {
            val el = run.currentUiElements.plannerTarget(cmd.elementId)
            if (el == null) {
                replanAfterTargetChange(run, rawLine)
                return
            }
            val check = runCatching {
                helper.validateUiElement(
                    hwnd = el.hwnd.takeIf { it != 0L } ?: frame.foregroundHwnd.takeIf { it != 0L },
                    x = el.centerX,
                    y = el.centerY,
                    name = el.name,
                    controlType = el.controlType,
                    timeoutMs = 50L,
                )
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            if (check == null || !check.matchesTarget(el)) {
                replanAfterTargetChange(run, rawLine)
                return
            }
            resolvedElementPoint = check.element?.let { it.centerX to it.centerY } ?: (el.centerX to el.centerY)
            resolvedElementLabel = el.name
        }

        run.sawAnyActionInTurn = true
        if (cmd is LiveCommand.Say) run.lastMessageText = cmd.text
        try {
            val target = helper.plannedInputTarget(
                cmd, frame, run.currentUiElements, resolvedElementPoint, run.actionGen, run.inputObservation,
            )
            val timedSend = run.sendingMessage && cmd.isMessageSend(resolvedElementLabel) &&
                (target == null || cmd !is LiveCommand.Press || target.role in setOf("edit", "document") && !target.riskyFor(cmd))
            if (timedSend && run.actedOnFrame) {
                run.discardRemainingInTurn = true
                run.needsNavigationSettle = true
                return
            }
            // Only known preparation steps may bypass the irreversible-task gate. A planner
            // label cannot establish what a coordinate click or an app shortcut will do.
            val preparing = run.sendingMessage && when (cmd) {
                is LiveCommand.ClickElement -> !resolvedElementLabel.isNullOrBlank()
                is LiveCommand.Press -> NAVIGATION_CHORD.matches(cmd.chord)
                is LiveCommand.TypeText -> cmd.text.none { it == '\n' || it == '\r' }
                else -> false
            }
            val risky = timedSend || target?.riskyFor(cmd) == true ||
                (!preparing && (run.sendingMessage || run.decisionRisk == ActionRisk.Irreversible)) ||
                (resolvedElementLabel != null && CommandDslParser.isRiskyLabel(resolvedElementLabel))
            var usedApproval = false
            val (inputFrame, lease) = when {
                !isNativeInput(cmd) -> null to null
                conversation.active && cmd.requiresLiveApproval(risky, frame.activeWindow) -> {
                    usedApproval = true
                    approvedFrame(run, frame, cmd, resolvedElementPoint, timedSend, target) to null
                }
                else -> {
                    val grant = inputGrantFor(run, frame)
                    if (grant.first == null && grant.second == null) return replanAfterTargetChange(run, rawLine)
                    grant
                }
            }
            if (run.sendingMessage && usedApproval) {
                run.messageSent = true
                if (timedSend) run.task.sendingMessage = false
            }
            if (isNativeInput(cmd) && run.firstActionMs == 0L) run.firstActionMs = elapsedMs(run.turnStarted)
            if (conversation.active && isNativeInput(cmd)) run.task.beginInput(rawLine)
            executeSingleCommand(
                cmd = cmd,
                frame = frame,
                prefs = prefs,
                forceRisky = risky && isActionCommand(cmd),
                taskTitle = run.taskTitle,
                execGen = run.execGen,
                actionGen = run.actionGen,
                inputFrame = inputFrame,
                turnLease = lease,
                target = target,
                approved = usedApproval,
                run = run,
                resolvedElementPoint = resolvedElementPoint,
            )
            checkExecutionCurrent(run.execGen)
            if (cmd is LiveCommand.Annotate || cmd is LiveCommand.Highlight) {
                run.missedAnnotation = false
                run.drewAnnotation = true
            } else if (cmd is LiveCommand.ClearMarks || cmd == LiveCommand.ClearAnnotations) {
                run.drewAnnotation = true
            }
            if (isNativeInput(cmd)) run.inspection.afterInput()
            if (conversation.active) {
                memory.operator(rawLine.take(220))
                memory.recordVisualTarget(run.task, frame, cmd, run.currentUiElements)
                if (isNativeInput(cmd)) {
                    run.task.finishInput(rawLine)
                    run.actedOnFrame = true
                    run.lastInput = run.inputKey(cmd, frame) to frame
                }
            }
            // A send countdown can expire without a human response. An approval follow-up cannot trigger itself.
            if (usedApproval && !timedSend && conversation.ruleEngine.invocation?.kind != LiveRuleKind.EventTrigger) {
                run.afterApproval = conversation.ruleEngine.event(LiveRuleKind.EventTrigger)
            }
            // Fluid multi-step execution: NO 1-command cap! Replan only on approval, app launch, or unexpected window shift.
            if (usedApproval || cmd is LiveCommand.LaunchApp || cmd is LiveCommand.ExcelEdit) {
                run.discardRemainingInTurn = true
                if (cmd is LiveCommand.LaunchApp) {
                    run.launchedApps.add(normalizeLaunchTarget(cmd.target).lowercase())
                    run.needsNavigationSettle = true
                    run.pendingLaunchFromHwnd = frame.foregroundHwnd
                }
            }
            run.commandsRun++
            run.history.add(rawLine)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (t is MissingAnnotationTarget && run.missedAnnotation) {
                run.askedQuestion = liveText("I lost the target. Which item should I mark?", "Ik zie het doel niet meer. Welk onderdeel zal ik markeren?")
                run.finished = true
                run.discardRemainingInTurn = true
                return
            }
            if (t is MissingAnnotationTarget || isForegroundOrLeaseRevoked(t)) {
                if (t is MissingAnnotationTarget) run.missedAnnotation = true
                replanAfterTargetChange(run, rawLine)
                return
            }
            throw t
        }
    }

    /**
     * Grants input for a streamed command. Under a multi-step lease (`leaseSteps = 12` or `TurnLease`),
     * consecutive safe deterministic commands (`click_el` -> `type` -> `press enter`) reuse the active
     * lease without re-capturing JPEGs between every step, while Rust enforces `foreground_hwnd`
     * and `gen` on every command. Falls back to a fresh guarded snapshot only when the lease is exhausted.
     */
    private suspend fun inputGrantFor(run: PlannerRunState, planned: HelperFrame): Pair<HelperFrame?, TurnLease?> {
        val freshAgeOk = System.currentTimeMillis() - run.unusedPlanningAtMs < PLANNING_FRAME_REUSE_MS
        if (run.unusedPlanningGen == run.actionGen && freshAgeOk && run.planningLeaseStepsLeft > 0) {
            val activeLease = run.activeTurnLease
            if (activeLease != null) {
                run.planningLeaseStepsLeft -= 1
                if (run.planningLeaseStepsLeft <= 0) run.activeTurnLease = null
                return null to activeLease
            }
            val unused = run.unusedPlanningFrame
            if (unused === planned) {
                run.planningLeaseStepsLeft -= 1
                if (run.planningLeaseStepsLeft <= 0) run.unusedPlanningFrame = null
                return planned to null
            }
        }
        val fresh = helper.guardedSnapshot(
            gen = run.actionGen,
            maxWidth = LIVE_FRAME_WIDTH,
            quality = LIVE_FRAME_QUALITY,
            monitor = planned.monitorIndex,
            leaseSteps = DEFAULT_TURN_LEASE_STEPS,
            allowHwndChange = false,
        )
        checkExecutionCurrent(run.execGen)
        if (!fresh.sameTargetAs(planned)) return null to null
        run.unusedPlanningFrame = fresh
        run.unusedPlanningGen = run.actionGen
        run.unusedPlanningAtMs = System.currentTimeMillis()
        run.planningLeaseStepsLeft = (if (helper.supportsLease) DEFAULT_TURN_LEASE_STEPS else 1) - 1
        return fresh to null
    }

    private suspend fun <T> executeUnderGrant(
        frame: HelperFrame?,
        lease: TurnLease?,
        gen: Long,
        block: suspend () -> T,
    ): T = when {
        lease != null -> helper.guardedLeaseStep(lease, gen, block)
        else -> helper.guardedInput(frame, gen, block)
    }

    private suspend fun replanAfterTargetChange(run: PlannerRunState, rawLine: String) {
        LiveTrace.current()?.event("command.replan", "reason" to "target_changed", "line" to rawLine)
        checkExecutionCurrent(run.execGen)
        run.sawAnyActionInTurn = true
        run.discardRemainingInTurn = true
        run.activeTurnLease = null
        run.unusedPlanningFrame = null
        run.planningLeaseStepsLeft = 0
        run.history.add("skipped '$rawLine': the window or target changed after planning; re-checking the screen")
        // NativeHelperClient cancels `run.actionGen` whenever a guarded step fails (e.g. foreground_changed
        // or stale lease). Allocate and re-arm a fresh native generation so the next planner iteration succeeds.
        run.actionGen = actionGeneration.incrementAndGet()
        helper.setActing(true, gen = run.actionGen)
    }

    private fun isNativeInput(cmd: LiveCommand): Boolean = when (cmd) {
        is LiveCommand.Click,
        is LiveCommand.ClickElement,
        is LiveCommand.Move,
        is LiveCommand.Drag,
        is LiveCommand.Stroke,
        is LiveCommand.Scroll,
        is LiveCommand.TypeText,
        is LiveCommand.ExcelEdit,
        is LiveCommand.Press,
        is LiveCommand.FocusWindow,
        is LiveCommand.ArrangeWindow,
        is LiveCommand.LaunchApp,
        -> true
        else -> false
    }

    private fun finishTier3Overlay(run: PlannerRunState) {
        LiveTrace.current()?.event("planner.end", "finished" to run.finished, "caption" to run.finalCaption,
            "question" to run.askedQuestion, "commands" to run.commandsRun, "handoff" to run.escalatedToAgent)
        if (!isExecutionCurrent(run.execGen)) return
        val result = run.askedQuestion ?: run.lastMessageText ?: run.finalCaption
        if (conversation.active) {
            if (run.askedQuestion == null) memory.operator(result)
            memory.add("Dudan", result)
        }
        val kind = when {
            run.askedQuestion != null -> ConversationState.ReplyKind.Question
            run.lastMessageText != null || run.escalatedToAgent || !run.finished || run.lastInput == null ->
                ConversationState.ReplyKind.Message
            else -> ConversationState.ReplyKind.Completed
        }
        // The bar owns reading time, including push-to-talk replies, independently of the input job.
        conversation.reply(result, kind)
        _state.update { it.copy(phase = LivePhase.Idle, statusText = result) }
    }

    private fun buildApprovalFingerprint(frame: HelperFrame, uiElements: List<HelperUiElement>): String {
        val relevant = uiElements
            .filter {
                it.focused || it.controlType.equals("edit", ignoreCase = true) ||
                    it.controlType.equals("combobox", ignoreCase = true) ||
                    it.name.contains("to", ignoreCase = true) ||
                    it.name.contains("aan", ignoreCase = true) ||
                    it.name.contains("subject", ignoreCase = true) ||
                    it.name.contains("onderwerp", ignoreCase = true) ||
                    it.name.contains("total", ignoreCase = true) ||
                    it.name.contains("amount", ignoreCase = true)
            }
            .take(4)
            .mapNotNull { el ->
                el.name.trim().takeIf { it.isNotEmpty() }?.take(64)
            }
        return buildList {
            if (frame.activeWindow.isNotBlank()) add(frame.activeWindow.trim().take(80))
            addAll(relevant)
        }.joinToString(" · ")
    }

    /** Yield the mouse while the person reviews the target. An ended native generation
     * cannot be rearmed. A one-use grant therefore gets a new generation and frame. */
    private suspend fun approvedFrame(
        run: PlannerRunState,
        frame: HelperFrame,
        cmd: LiveCommand,
        resolvedElementPoint: Pair<Int, Int>?,
        sendMessage: Boolean,
        observed: LiveInputTarget? = null,
        reflex: ReflexTarget? = null,
    ): HelperFrame {
        val target = reflex?.point ?: when (cmd) {
            is LiveCommand.Click -> cmd.x to cmd.y
            is LiveCommand.ClickElement -> resolvedElementPoint?.let { (sx, sy) -> frame.toImagePoint(sx, sy) }
            else -> null
        }
        val fingerprint = buildApprovalFingerprint(frame, run.currentUiElements)
        val detail = listOf(
            reflex?.review ?: if (sendMessage) run.taskTitle else observed?.approvalLabel(cmd) ?: cmd.approvalLabel(),
            fingerprint.take(110),
        ).filter { it.isNotBlank() }.distinct().joinToString("\n")
        helper.setActing(false, gen = run.actionGen)
        checkExecutionCurrent(run.execGen)
        _state.update { it.copy(phase = LivePhase.Confirming) }
        LiveTrace.current()?.event("approval.requested", "send" to sendMessage)
        val approval = approvals.ask(detail, frame, 60_000, target, recipientOrContent = fingerprint, sendMessage = sendMessage)
        LiveTrace.current()?.event("approval.result", "result" to approval.name)
        checkExecutionCurrent(run.execGen)
        if (approval != ApprovalResult.Allowed) throw ApprovalStopped(approval)
        run.actionGen = actionGeneration.incrementAndGet()
        helper.setActing(true, gen = run.actionGen)
        checkExecutionCurrent(run.execGen)
        val current = helper.guardedSnapshot(run.actionGen, LIVE_FRAME_WIDTH, LIVE_FRAME_QUALITY, true, frame.monitorIndex)
        checkExecutionCurrent(run.execGen)
        val currentUi = if ("uia" in helper.capabilities && run.currentUiElements.isNotEmpty()) {
            controls.query(current.foregroundHwnd)?.elements.orEmpty()
        } else {
            emptyList()
        }
        val currentFingerprint = if (currentUi.isNotEmpty()) buildApprovalFingerprint(current, currentUi) else fingerprint
        val fingerprintChanged = fingerprint.isNotEmpty() && currentFingerprint.isNotEmpty() &&
            !fingerprint.equals(currentFingerprint, ignoreCase = true)
        val missingRecipientCheck = sendMessage && run.currentUiElements.isNotEmpty() && currentUi.isEmpty()
        val sendButtonChanged = sendMessage && cmd is LiveCommand.ClickElement && currentUi.none {
            (it.centerX to it.centerY) == resolvedElementPoint && cmd.isMessageSend(it.name)
        }
        if (!frame.sameTargetOffMain(current) || fingerprintChanged || missingRecipientCheck || sendButtonChanged) {
            throw ApprovalStopped(ApprovalResult.TargetChanged)
        }
        return current
    }

    private suspend fun executeSingleCommand(
        cmd: LiveCommand,
        frame: HelperFrame?,
        prefs: LivePrefs,
        forceRisky: Boolean,
        taskTitle: String,
        execGen: Long,
        actionGen: Long,
        inputFrame: HelperFrame? = frame,
        turnLease: TurnLease? = null,
        target: LiveInputTarget? = null,
        approved: Boolean = false,
        run: PlannerRunState? = null,
        resolvedElementPoint: Pair<Int, Int>? = null,
    ) {
        val effectiveGen = actionGen
        checkExecutionCurrent(execGen)

        val speed = prefs.cursorSpeed
        fun mapPoint(x: Int, y: Int): Pair<Int, Int> = frame?.toScreenPoint(x, y) ?: (x to y)

        val needsConfirm = !conversation.active && prefs.confirmIrreversible && when (cmd) {
            is LiveCommand.Click -> cmd.risky || forceRisky
            is LiveCommand.ClickElement -> cmd.risky || forceRisky
            is LiveCommand.Press -> cmd.risky || (forceRisky && cmd.chord.equals("enter", ignoreCase = true)) ||
                isDestructiveKeyChord(cmd.chord, frame?.activeWindow.orEmpty())
            else -> false
        }

        if (needsConfirm) {
            val observedLabel = target?.approvalLabel(cmd) ?: when (cmd) {
                is LiveCommand.Click -> cmd.label.ifBlank { cmd.approvalLabel() }
                is LiveCommand.ClickElement -> cmd.label.ifBlank { cmd.approvalLabel() }
                is LiveCommand.Press -> cmd.label.ifBlank { cmd.approvalLabel() }
                else -> liveText("Action", "Actie")
            }
            val target = when (cmd) {
                is LiveCommand.Click -> mapPoint(cmd.x, cmd.y)
                is LiveCommand.ClickElement -> resolvedElementPoint
                else -> null
            }
            runConfirmationCountdown(observedLabel, target, frame?.monitorIndex, execGen)
        }

        // After a countdown, take a fresh frame and act only while the planned window is still there.
        var guardFrame = inputFrame
        var guardLease = turnLease
        val planned = if (target != null) frame else inputFrame
        if (isNativeInput(cmd) && planned != null && needsConfirm) {
            val fresh = helper.guardedSnapshot(effectiveGen, LIVE_FRAME_WIDTH, LIVE_FRAME_QUALITY, monitor = planned.monitorIndex)
            checkExecutionCurrent(execGen)
            check(fresh.sameTargetAs(planned) && (target == null || fresh.sameTargetOffMain(planned))) {
                "The window or page changed. Action skipped."
            }
            guardFrame = fresh
            guardLease = null
        }

        checkExecutionCurrent(execGen)
        _state.update { it.copy(phase = LivePhase.Acting, statusText = taskTitle) }

        if (isNativeInput(cmd)) {
            executeUnderGrant(guardFrame, guardLease, effectiveGen) {
                checkExecutionCurrent(execGen)
                withInputTarget(target, approved || needsConfirm) {
                    dispatchCommand(cmd, frame, speed, taskTitle, effectiveGen, run, resolvedElementPoint)
                }
            }
        } else {
            dispatchCommand(cmd, frame, speed, taskTitle, effectiveGen, run, resolvedElementPoint)
        }
    }

    private suspend fun dispatchCommand(
        cmd: LiveCommand,
        frame: HelperFrame?,
        speed: CursorSpeed,
        taskTitle: String,
        effectiveGen: Long,
        run: PlannerRunState? = null,
        resolvedElementPoint: Pair<Int, Int>? = null,
    ) {
        fun mapPoint(x: Int, y: Int): Pair<Int, Int> = frame?.toScreenPoint(x, y) ?: (x to y)
        when (cmd) {
            is LiveCommand.Click -> {
                val (sx, sy) = mapPoint(cmd.x, cmd.y)
                updateOverlay("acting", taskTitle, targetX = sx, targetY = sy, monitor = frame?.monitorIndex)
                helper.click(sx, sy, cmd.button, cmd.count, speed, gen = effectiveGen)
            }
            is LiveCommand.ClickElement -> {
                val (sx, sy) = resolvedElementPoint ?: return
                updateOverlay("acting", taskTitle, targetX = sx, targetY = sy, monitor = frame?.monitorIndex)
                helper.click(sx, sy, cmd.button, cmd.count, speed, gen = effectiveGen)
            }
            is LiveCommand.Move -> {
                val (sx, sy) = mapPoint(cmd.x, cmd.y)
                updateOverlay("acting", taskTitle, targetX = sx, targetY = sy, monitor = frame?.monitorIndex)
                helper.move(sx, sy, speed, gen = effectiveGen)
            }
            is LiveCommand.Drag -> {
                val (x1, y1) = mapPoint(cmd.x1, cmd.y1)
                val (x2, y2) = mapPoint(cmd.x2, cmd.y2)
                updateOverlay("acting", taskTitle, targetX = x2, targetY = y2, monitor = frame?.monitorIndex)
                helper.drag(x1, y1, x2, y2, cmd.button, speed, gen = effectiveGen)
            }
            is LiveCommand.Stroke -> {
                val points = cmd.points.map { (x, y) -> mapPoint(x, y) }
                val (x, y) = points.last()
                updateOverlay("acting", taskTitle, targetX = x, targetY = y, monitor = frame?.monitorIndex)
                helper.stroke(points, speed, gen = effectiveGen)
            }
            is LiveCommand.Scroll -> {
                val pt = if (cmd.x != null && cmd.y != null) mapPoint(cmd.x, cmd.y) else null
                updateOverlay("acting", taskTitle, targetX = pt?.first, targetY = pt?.second, monitor = frame?.monitorIndex)
                helper.scroll(cmd.dx, cmd.dy, pt?.first, pt?.second, gen = effectiveGen)
            }
            is LiveCommand.ExcelEdit -> {
                updateOverlay("acting", taskTitle, monitor = frame?.monitorIndex)
                trace("excel.begin")
                try {
                    check(frame == null || frame.isExcelWindow()) { "excel_grid_required" }
                    helper.editExcel(cmd, effectiveGen)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    trace("excel.failed")
                    // Excel may already have written cells. Never replay a failed insertion.
                    val feedback = when (e.message) {
                        "excel_select_table" -> liveText(
                            "Select a cell in a two-column Excel table with labels and numbers.",
                            "Selecteer een cel in een Excel-tabel met twee kolommen voor namen en getallen.",
                        )
                        "excel_grid_required", "excel_editable_sheet_required" -> liveText(
                            "Select a cell on an editable Excel sheet.",
                            "Selecteer een cel op een bewerkbaar Excel-werkblad.",
                        )
                        "excel_clear_space_required", "excel_empty_range_required", "excel_visible_cells_required",
                        "excel_chart_space_required" -> liveText(
                            "Select a blank area in Excel with room for the table and chart.",
                            "Kies een leeg gebied in Excel met ruimte voor de tabel en grafiek.",
                        )
                        else -> liveText(
                            "I couldn’t finish the Excel edit. Check the sheet before continuing.",
                            "Ik kon de bewerking in Excel niet afmaken. Controleer het werkblad voordat je doorgaat.",
                        )
                    }
                    throw ExcelActionFailed(feedback, e)
                }
                trace(when (cmd) {
                    is LiveCommand.ExcelBarChart -> "excel.chart"
                    is LiveCommand.ExcelTable -> if (cmd.barTitle == null) "excel.table" else "excel.table-chart"
                })
            }
            is LiveCommand.TypeText -> {
                updateOverlay("acting", taskTitle, monitor = frame?.monitorIndex)
                helper.typeText(cmd.text, gen = effectiveGen)
            }
            is LiveCommand.Press -> {
                updateOverlay("acting", taskTitle, monitor = frame?.monitorIndex)
                helper.press(cmd.chord, gen = effectiveGen)
            }
            is LiveCommand.FocusWindow -> {
                updateOverlay("acting", taskTitle, monitor = frame?.monitorIndex)
                val focused = helper.focusWindow(cmd.query, gen = effectiveGen)
                memory.recordLocation(focused.title, focused.process, focused.hwnd)
            }
            is LiveCommand.ArrangeWindow -> {
                val mappedLayout = mapArrangeLayout(cmd.layout)
                val targetWindow = if (cmd.target.isNotBlank()) {
                    val (_, hints) = resolveTargetWindowHints(cmd.target)
                    val pool = frame?.windows ?: runCatching { helper.listWindows() }.getOrDefault(emptyList())
                    findBestMatchingWindow(pool, hints)
                } else {
                    null
                }
                val preferredMonitor = preferredSideBySideMonitor(
                    explicitMonitor = cmd.monitorIndex,
                    mappedLayout = mappedLayout,
                    foundTargetWindow = targetWindow != null,
                    targetWindowMonitor = targetWindow?.monitorIndex,
                    fallbackMonitor = frame?.monitorIndex,
                )
                updateOverlay("acting", taskTitle, monitor = preferredMonitor ?: frame?.monitorIndex)
                val arranged = helper.arrangeWindow(
                    layout = mappedLayout,
                    hwnd = targetWindow?.hwnd,
                    monitorIndex = preferredMonitor,
                    gen = effectiveGen,
                )
                if (arranged.arranged) {
                    lastCapturedMonitor = arranged.monitorIndex
                    recordTiledMonitorIfSideBySide(mappedLayout, arranged)
                    if (arranged.title.isNotBlank() || arranged.process.isNotBlank()) {
                        memory.recordLocation(arranged.title, arranged.process, arranged.hwnd)
                    }
                }
            }
            is LiveCommand.LaunchApp -> {
                updateOverlay("acting", taskTitle, monitor = frame?.monitorIndex)
                helper.launchApp(normalizeLaunchTarget(cmd.target), gen = effectiveGen)
            }
            is LiveCommand.Annotate -> helper.showAnnotation(
                cmd, "ann_${annotationSeq.incrementAndGet()}", frame, run?.currentUiElements.orEmpty(), run?.currentWindowRect,
            )?.let { trace("annotation.visible.${it}ms") }
            is LiveCommand.ClearMarks -> helper.clearMarks(cmd)
            LiveCommand.ClearAnnotations -> {
                helper.overlayAnnotations(emptyList(), mode = "clear")
            }
            is LiveCommand.Wait -> {
                val remaining = conversation.visuals.remainingDelayMs(cmd.ms, frame?.tsMs ?: 0L)
                if (remaining > 0L) delay(remaining)
            }
            is LiveCommand.Highlight -> helper.showAnnotation(
                cmd.asTemporaryMark(), "ann_${annotationSeq.incrementAndGet()}", frame, emptyList(), run?.currentWindowRect,
            )?.let { trace("annotation.visible.${it}ms") }
            else -> Unit
        }
    }

    /**
     * Non-blocking 3-second countdown pill before risky actions (Send, Delete, Pay).
     * Esc twice or physical mouse/keyboard input stops the countdown.
     */
    private suspend fun runConfirmationCountdown(
        label: String,
        target: Pair<Int, Int>?,
        monitor: Int? = null,
        execGen: Long = executionGeneration.get(),
    ) {
        val total = confirmCountdownMs.coerceAtLeast(100L)
        var remaining = total
        val tick = 100L
        while (remaining > 0L) {
            checkExecutionCurrent(execGen)
            val secs = String.format("%.1f s", remaining / 1000.0)
            val caption = "$label in $secs"
            _state.update { it.copy(phase = LivePhase.Confirming, statusText = caption) }
            updateOverlay(
                state = "confirm",
                caption = caption,
                targetX = target?.first,
                targetY = target?.second,
                countdownMs = remaining,
                countdownTotalMs = total,
                monitor = monitor,
            )
            val step = minOf(tick, remaining)
            delay(step)
            remaining -= step
        }
        checkExecutionCurrent(execGen)
    }

    private fun isActionCommand(cmd: LiveCommand): Boolean = when (cmd) {
        is LiveCommand.Click, is LiveCommand.ClickElement, is LiveCommand.Press -> true
        else -> false
    }

    private fun isDirectScreenMutation(cmd: LiveCommand): Boolean = when (cmd) {
        is LiveCommand.Click,
        is LiveCommand.ClickElement,
        is LiveCommand.Move,
        is LiveCommand.Drag,
        is LiveCommand.Stroke,
        is LiveCommand.Scroll,
        is LiveCommand.TypeText,
        is LiveCommand.ExcelEdit,
        -> true
        else -> false
    }

    private fun recordTelemetry(sample: SixClockSample) {
        LiveTrace.current()?.event("turn.timing", "route" to sample.route, "sttMs" to sample.sttMs,
            "captureMs" to sample.captureMs, "decisionMs" to sample.decisionMs, "firstTokenMs" to sample.firstTokenMs,
            "firstActionMs" to sample.firstActionMs, "totalMs" to sample.totalMs, "commands" to sample.commandsRun,
            "tier" to sample.returnedTier, "cancelled" to sample.cancelledReason)
        diagnostics?.timing(sample)
        appendLog("[${TaskDistiller.distill(sample.utterance)}] ${sample.summaryLine()}")
        _state.update { it.copy(lastTelemetry = sample, sessionUsage = budget.snapshot()) }
    }

    private fun appendLog(line: String) {
        _state.update { current ->
            current.copy(recentLogs = (current.recentLogs + line).takeLast(20))
        }
    }

    private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L

    companion object {
        private val NAVIGATION_CHORD = Regex(
            """(?i)(?:shift\+)?(?:(?:arrow_?)?(?:left|right|up|down)|tab|home|end|page_?(?:up|down)|pgup|pgdn)""",
        )
        private const val DEFAULT_TURN_LEASE_STEPS = 12
        private const val ARRANGE_LAUNCH_POLL_TIMEOUT_MS = 1_200L
        private const val ARRANGE_LAUNCH_POLL_INTERVAL_MS = 60L
        private const val SIDE_BY_SIDE_PAIR_WINDOW_MS = 30_000L

        // Native tickets expire after 15 s. Refresh well before that instead of failing the input.
        private const val PLANNING_FRAME_REUSE_MS = 10_000L

        internal fun isDirectDictation(text: String) = LocalCommandGrammar.isDirectDictation(text)
        private val BACK_TO_LOCATION_REGEX = Regex(
            """(?i)^(?:(?:hey\s+dudan|dudan)[,\s]+)?(?:(?:go\s+)?back\s+to|return\s+to|switch\s+back\s+to|(?:ga\s+)?terug\s+naar)\s+(?:the\s+|my\s+|de\s+|het\s+|mijn\s+)?(.+)$""",
        )
        private val NON_LOCATION_BACK_HINTS = setOf(
            "top", "top of page", "bottom", "bottom of page",
            "boven", "beneden", "onder", "bovenkant", "onderkant",
        )
        private val PREVIOUS_WINDOW_HINTS = setOf(
            "previous window", "last window", "other window", "previous app", "last app",
            "previous", "before", "where we were", "what i was looking at",
            "vorige venster", "vorig venster", "laatste venster", "andere venster", "ander venster",
            "vorige app", "vorige", "waar we waren", "waar ik naar keek",
        )

        internal fun extractBackToLocationHint(raw: String): String? {
            val rawTrimmed = raw.trim().trimEnd('.', '?', '!')
            if (rawTrimmed.isEmpty()) return null
            val cleaned = LocalCommandGrammar.stripTrailingPoliteFillers(
                LocalCommandGrammar.stripLeadingFillers(rawTrimmed),
            ).trimEnd('.', '?', '!')
            val match = BACK_TO_LOCATION_REGEX.matchEntire(rawTrimmed)
                ?: BACK_TO_LOCATION_REGEX.matchEntire(cleaned)
                ?: run {
                    // A bilingual transcript can lose "ga" to one stray character.
                    // Recover only a complete return command naming a known application.
                    val first = cleaned.substringBefore(' ')
                    if (first.length != 1 || !SpeechTranscriber.containsUnsupportedScript(first)) return null
                    BACK_TO_LOCATION_REGEX.matchEntire(cleaned.substringAfter(' ').trimStart())
                        ?.takeIf { LocalCommandGrammar.lookupKnownApp(it.groupValues[1]) != null }
                        ?: return null
                }
            val hint = match.groupValues[1].trim().trimEnd('.', '?', '!')
            val hintNorm = LocalCommandGrammar.normalize(hint)
            if (hintNorm in NON_LOCATION_BACK_HINTS) return null
            return hint
        }

        internal fun matchesBackToLocation(raw: String): Boolean =
            extractBackToLocationHint(raw) != null

        internal fun isSimpleWindowReturn(text: String): Boolean {
            val hint = extractBackToLocationHint(text) ?: return false
            return LocalCommandGrammar.normalize(hint) in PREVIOUS_WINDOW_HINTS ||
                LocalCommandGrammar.lookupKnownApp(hint) != null
        }
    }
}
