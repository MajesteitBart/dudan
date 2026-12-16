package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.desktop.liveText
import nl.bartvandermeeren.dudan.ui.components.ImageCodec

/**
 * Coordinates the full Dudan Live loop on Windows:
 * - Both Push-to-talk (hold hotkey) and optional Always-on zero-token local VAD listening
 * - Distilled task pills, floating Dudan presence orb, live typing bubble (dot disappears when done),
 *   and clickable Stop button on the overlay
 * - Tier 1 (~1 ms) local grammar & session macros
 * - Tier 2 fast decision gate (gpt-6-luna / Jev / Clef / local fallback)
 * - Tier 3 streaming Astra 6.3 Low Priority planner with bounded context, periodic compression/resets,
 *   and token/cost guardrails (including Gemini Live sliding-window rules)
 * - Local safety: Esc×2 instant kill, mouse/keyboard takeover, 3-second irreversible countdown
 * - Clean "Not for me" escalation to the chat assistant inside Dudan's ChatEngine
 */
class LiveSessionController(
    private val scope: CoroutineScope,
    private val helper: LiveHelper,
    private val decisionGate: DecisionBackend,
    private val planner: StreamingPlanner,
    private val transcriber: SpeechTranscriber,
    private val mic: MicRecorder = MicRecorder(),
    private val alwaysOn: AlwaysOnListener = AlwaysOnListener(),
    val budget: LiveTokenBudget = LiveTokenBudget(),
    private val prefsProvider: () -> LivePrefs,
    private val assistantNameProvider: () -> String = { "Assistant" },
    private val onUpdateSpeed: (CursorSpeed) -> Unit = {},
    private val onAskAgent: (prompt: String, screen: PreparedImage?) -> Unit = { _, _ -> },
    private val confirmCountdownMs: Long = 3_000L,
    private val handoff: LiveHandoff? = null,
    speechFactory: (String, (SpeechEvent) -> Unit) -> RealtimeSpeech = ::OpenAiRealtimeSpeech,
    private val readDelayMsProvider: (String) -> Long = ::computeReadDelayMs,
) {
    val grammar = LocalCommandGrammar()

    private val _state = MutableStateFlow(LiveUiState())
    val state: StateFlow<LiveUiState> = _state.asStateFlow()

    @Volatile private var knownMonitors: List<HelperMonitor> = emptyList()
    @Volatile private var lastActiveGoal: String = ""
    @Volatile private var lastCapturedMonitor: Int? = null
    @Volatile private var rejectedMonitors: Set<Int> = emptySet()
    @Volatile private var pendingClarificationGoal: String? = null
    @Volatile private var activeTaskTitle: String = ""
    @Volatile private var activeJob: Job? = null
    @Volatile private var transcriptionJob: Job? = null
    @Volatile private var cancelledReason: String? = null
    @Volatile private var alwaysOnPaused: Boolean = false
    @Volatile private var hotkeyDownAtMs: Long = 0L
    @Volatile private var hotkeyStartedPttMic: Boolean = false
    private val serviceGeneration = AtomicLong(0L)
    private val executionGeneration = AtomicLong(0L)
    private val actionGeneration = AtomicLong(0L)
    private val sttGeneration = AtomicLong(0L)
    private val hotkeyGeneration = AtomicLong(0L)
    private val speechActive = AtomicBoolean(false)
    private val transcriptionInFlight = AtomicBoolean(false)
    private val bargeInFrozen = MutableStateFlow(false)
    private var hotkeyOverlayJob: Job? = null
    private var eventCollectorJob: Job? = null
    private var idleWatchdogJob: Job? = null

    private val memory = LiveMemory()
    private val approvals = LiveApprovals()
    val approval = approvals.pending
    fun respond(id: Long, allow: Boolean) = approvals.respond(id, allow)

    internal val conversation = LiveConversation(
        scope, helper, memory, speechFactory, decisionGate, approvals,
        acting = { activeJob?.isActive == true },
        release = ::releaseOperator,
        execute = { goal, decision -> startExecution(goal, 0, false, decision) },
        focus = ::focusEarly,
        answer = ::answerQuestion,
        handoff = handoff,
    )

    private fun releaseOperator() {
        cancelActive("changed_plan")
        planner.close()
        if (!conversation.state.value.sharing) {
            lastActiveGoal = ""
            pendingClarificationGoal = null
            lastCapturedMonitor = null
            rejectedMonitors = emptySet()
            budget.resetAll()
            _state.update { it.copy(lastTranscript = "", lastTelemetry = null, recentLogs = emptyList(), sessionUsage = budget.snapshot()) }
        }
    }

    private fun sessionPrefs() = prefsProvider().copy(
        plannerBaseUrl = LivePrefs.DEFAULT_OPENAI_BASE_URL,
        plannerModel = LivePrefs.DEFAULT_PLANNER_MODEL,
        plannerServiceTier = LivePrefs.DEFAULT_PLANNER_TIER,
        decisionProvider = DecisionProvider.OpenAiDecisions,
        confirmIrreversible = true,
    )

    fun startConversation(allowApiPlanning: Boolean = false) {
        val prefs = prefsProvider()
        if (!prefs.enabled || conversation.active || !helper.isRunning) return
        if (!prefs.chatGpt.hasDirectTokenSharing && !allowApiPlanning) {
            conversation.notice(ConversationState.Notice.Funding)
            return
        }
        releaseOperator()
        hotkeyGeneration.incrementAndGet()
        hotkeyOverlayJob?.cancel()
        hotkeyStartedPttMic = false
        alwaysOnPaused = true
        alwaysOn.stop()
        mic.cancel()
        idleWatchdogJob?.cancel()
        _state.update { it.copy(alwaysOnPaused = true) }
        conversation.start(sessionPrefs())
    }

    fun stopConversation() = conversation.stop()

    private suspend fun focusEarly(target: HelperWindow, query: String) {
        val exec = executionGeneration.incrementAndGet()
        val gen = actionGeneration.incrementAndGet()
        cancelledReason = null
        try {
            helper.setActing(true, gen)
            checkExecutionCurrent(exec)
            val window = helper.guardedInput(null, gen) {
                checkExecutionCurrent(exec)
                helper.focusWindow(query, gen)
            }
            checkExecutionCurrent(exec)
            check(window.hwnd == target.hwnd) { "Focus target changed" }
            lastCapturedMonitor = window.monitorIndex
        } finally {
            if (isExecutionCurrent(exec)) runCatching { helper.setActing(false, gen) }
        }
    }

    private suspend fun answerQuestion(text: String, image: String?): String {
        val request = PlannerRequest(
            goal = text, frame = HelperFrame(jpegB64 = image.orEmpty()),
            windows = emptyList(), history = memory.recent(), iteration = 0,
            sessionSummary = memory.context(), readOnly = true,
        )
        var answer = ""
        planner.readOnlyPlanner().streamPlan(request, sessionPrefs()).collect { event ->
            when (event) {
                is PlannerEvent.Command -> when (val cmd = event.command) {
                    is LiveCommand.Done -> answer = cmd.summary
                    is LiveCommand.Say -> answer = cmd.text
                    is LiveCommand.AskUser -> answer = cmd.question
                    else -> Unit
                }
                is PlannerEvent.Complete -> budget.recordPlannerTurn("", event.inputTokens, event.outputTokens, if (image == null) 0 else 1)
                else -> Unit
            }
        }
        return answer.also { check(it.isNotBlank()) }
    }

    fun applyPrefs(prefs: LivePrefs) {
        if (conversation.active && !conversation.matches(prefs)) stopConversation()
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
            syncAlwaysOnState(prefsProvider())
        }
    }

    fun setAlwaysOnPaused(paused: Boolean, reasonCaption: String? = null) {
        if (conversation.active) return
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
                bargeInFrozen.value = false
                idleWatchdogJob?.cancel()
                idleWatchdogJob = null
                val note = reasonCaption ?: "Listening paused"
                _state.update { it.copy(phase = LivePhase.Idle, statusText = note, distilledTask = "") }
                runCatching { helper.overlayUpdate("done", note) }
                delay(900)
                if (alwaysOnPaused && activeJob?.isActive != true) {
                    runCatching { helper.overlayClear() }
                }
            } else {
                syncAlwaysOnState(prefs)
            }
        }
    }

    fun toggleAlwaysOnPaused() {
        setAlwaysOnPaused(!alwaysOnPaused)
    }

    fun resetSessionContext() {
        stopConversation()
        budget.resetAll()
        planner.close()
        lastActiveGoal = ""
        lastCapturedMonitor = null
        rejectedMonitors = emptySet()
        pendingClarificationGoal = null
        _state.update { it.copy(sessionUsage = budget.snapshot()) }
        appendLog("Session context and token meter reset")
    }

    fun stopService() {
        stopConversation()
        serviceGeneration.incrementAndGet()
        executionGeneration.incrementAndGet()
        sttGeneration.incrementAndGet()
        hotkeyGeneration.incrementAndGet()
        val cancelGen = actionGeneration.incrementAndGet()
        cancelledReason = "disabled"
        speechActive.set(false)
        transcriptionInFlight.set(false)
        bargeInFrozen.value = false
        hotkeyOverlayJob?.cancel()
        hotkeyOverlayJob = null
        hotkeyStartedPttMic = false
        hotkeyDownAtMs = 0L
        transcriptionJob?.cancel()
        transcriptionJob = null
        activeJob?.cancel()
        activeJob = null
        activeTaskTitle = ""
        alwaysOn.stop()
        mic.cancel()
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        eventCollectorJob?.cancel()
        eventCollectorJob = null
        alwaysOnPaused = false
        lastActiveGoal = ""
        lastCapturedMonitor = null
        rejectedMonitors = emptySet()
        pendingClarificationGoal = null
        planner.close()
        runCatching {
            if (helper.isRunning) {
                scope.launch { runCatching { helper.cancel(gen = cancelGen) } }
            }
        }
        helper.close()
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
    fun cancelActive(reason: String = "manual") {
        if (reason != "changed_plan" && conversation.active) conversation.invalidatePending()
        approvals.invalidate()
        val cancelExecGen = executionGeneration.incrementAndGet()
        sttGeneration.incrementAndGet()
        val cancelActionGen = actionGeneration.incrementAndGet()
        cancelledReason = reason
        speechActive.set(false)
        transcriptionInFlight.set(false)
        bargeInFrozen.value = false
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
                    "esc_twice", "stop_button", "voice_stop" -> "Stopped. You have control."
                    "mouse" -> "Paused. You moved the mouse."
                    "keyboard" -> "Paused. You pressed a key."
                    else -> "Stopped."
                }
                _state.update { it.copy(phase = LivePhase.Idle, statusText = msg, distilledTask = "") }
                runCatching { helper.overlayUpdate("error", msg, monitor = lastCapturedMonitor) }
                delay(900)
                if (cancelExecGen == executionGeneration.get() && !speechActive.get() && !transcriptionInFlight.get()) {
                    returnToRestingOverlay(expectedExecGen = cancelExecGen)
                }
            } else if (cancelExecGen == executionGeneration.get() && !speechActive.get() && !transcriptionInFlight.get()) {
                returnToRestingOverlay(expectedExecGen = cancelExecGen)
            }
        }
    }

    /** Runs a typed or already-transcribed command through the full 3-tier Live pipeline. */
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
        val execGen = executionGeneration.incrementAndGet()
        val cancelPrevGen = actionGeneration.incrementAndGet()
        cancelledReason = null
        bargeInFrozen.value = false
        activeJob?.cancel()
        val job = scope.launch {
            // Preempt any in-flight helper motion from a superseded generation before starting this turn.
            if (helper.isRunning) {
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
                    if (!speechActive.get() && !transcriptionInFlight.get()) {
                        returnToRestingOverlay(expectedExecGen = execGen)
                    }
                }
            }
        }
        activeJob = job
        return job
    }

    private suspend fun syncAlwaysOnState(prefs: LivePrefs) {
        if (conversation.active) return
        val wantAlwaysOn = prefs.enabled && prefs.activationMode == LiveActivationMode.AlwaysOn && !alwaysOnPaused
        if (wantAlwaysOn) {
            mic.cancel()
            if (!alwaysOn.isRunning()) {
                val res = alwaysOn.start(
                    onLevel = { level -> helper.overlayAudio(level.toFloat()) },
                    onSpeechStart = { onAlwaysOnSpeechStart() },
                    onSpeechDiscarded = { onAlwaysOnSpeechDiscarded() },
                    onUtterance = { audio -> onAlwaysOnUtterance(audio) },
                )
                if (res.isFailure) {
                    val msg = "Couldn't access your microphone. Check Windows microphone permissions."
                    _state.update {
                        it.copy(
                            phase = LivePhase.Error,
                            helperRunning = helper.isRunning,
                            statusText = msg,
                        )
                    }
                    runCatching { helper.overlayUpdate("error", msg) }
                    return
                }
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
                runCatching { helper.overlayUpdate("waiting", "Talk or type") }
            }
        } else {
            alwaysOn.stop()
            speechActive.set(false)
            bargeInFrozen.value = false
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
                runCatching { helper.overlayClear() }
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
            runCatching { helper.overlayUpdate("waiting", "Talk or type") }
        } else {
            _state.update {
                it.copy(
                    phase = if (prefs.enabled && helper.isRunning) LivePhase.Idle else LivePhase.Off,
                    statusText = if (alwaysOnPaused) "Listening paused" else "Ready",
                    distilledTask = "",
                    sessionUsage = budget.snapshot(),
                )
            }
            runCatching { helper.overlayClear() }
        }
    }

    private fun onHelperEvent(event: HelperEvent) {
        when (event) {
            is HelperEvent.FrameChanged -> {
                event.frame.monitors?.takeIf { it.isNotEmpty() }?.let { knownMonitors = it }
            }
            is HelperEvent.HotkeyDown -> onHotkeyDown()
            is HelperEvent.HotkeyUp -> onHotkeyUp()
            is HelperEvent.HotkeyCancel -> onHotkeyCancel()
            is HelperEvent.KillEscTwice -> {
                if (conversation.active) { stopConversation(); return }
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
                if (conversation.active) { stopConversation(); return }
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
                    scope.launch { runCatching { helper.overlayClear() } }
                }
            }
            is HelperEvent.UserTakeover -> if (conversation.active && event.reason == "capture_blocked") {
                conversation.stop(ConversationState.Notice.Protected)
            } else cancelActive(event.reason)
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
            msg.contains("no longer owns input") || msg.contains("stale frame") || msg.contains("stale planning frame")
    }

    private suspend fun awaitUnfrozenAndRearm(
        execGen: Long,
        taskTitle: String,
        monitor: Int?,
        needActing: Boolean,
    ): Long? {
        checkExecutionCurrent(execGen)
        if (!bargeInFrozen.value) return null
        bargeInFrozen.first { !it || !isExecutionCurrent(execGen) }
        checkExecutionCurrent(execGen)
        val freshGen = actionGeneration.incrementAndGet()
        if (needActing) {
            helper.setActing(true, gen = freshGen)
            safeOverlayIfCurrent(execGen, "acting", taskTitle, monitor = monitor)
        }
        return freshGen
    }

    private fun onAlwaysOnSpeechStart() {
        if (conversation.active) return
        val prefs = prefsProvider()
        if (!prefs.enabled || prefs.activationMode != LiveActivationMode.AlwaysOn || alwaysOnPaused) return
        speechActive.set(true)
        val runningExecution = activeJob?.isActive == true
        if (runningExecution) {
            // Freeze new actions immediately and abort any in-flight helper motion before it clicks.
            bargeInFrozen.value = true
            val freezeGen = actionGeneration.incrementAndGet()
            val subTask = activeTaskTitle.takeIf { it.isNotBlank() }
            scope.launch {
                if (freezeGen == actionGeneration.get()) {
                    runCatching { helper.cancel(gen = freezeGen) }
                    runCatching { helper.setActing(false, gen = freezeGen) }
                }
                if (bargeInFrozen.value || speechActive.get()) {
                    runCatching {
                        helper.overlayUpdate(
                            state = "listening",
                            caption = "Listening",
                            subPill = subTask,
                            monitor = lastCapturedMonitor,
                        )
                    }
                }
            }
            return
        }
        _state.update { it.copy(phase = LivePhase.Listening, statusText = "Listening") }
        scope.launch {
            if (speechActive.get() && activeJob?.isActive != true) {
                runCatching { helper.overlayUpdate("listening", "Listening", monitor = lastCapturedMonitor) }
            }
        }
    }

    private fun onAlwaysOnSpeechDiscarded() {
        if (conversation.active) return
        speechActive.set(false)
        if (transcriptionInFlight.get()) {
            // Keep execution frozen while a previously captured real utterance is still being transcribed.
            return
        }
        if (activeJob?.isActive == true) {
            bargeInFrozen.value = false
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

        if (budget.snapshot().alertLevel == BudgetAlertLevel.HardCapReached) {
            cancelActive("budget_cap")
            setAlwaysOnPaused(true, "Session budget cap reached")
            return
        }

        // Keep always-on mic/VAD running continuously; transcribe on a decoupled lane.
        launchDecoupledTranscription(audio, fromAlwaysOn = true)
    }

    private fun onHotkeyDown() {
        if (conversation.active) return
        val prefs = prefsProvider()
        if (!prefs.enabled) return
        hotkeyDownAtMs = System.currentTimeMillis()
        hotkeyStartedPttMic = false

        // Starting to talk immediately interrupts any running action or in-flight transcription.
        if (activeJob?.isActive == true || transcriptionInFlight.get() || bargeInFrozen.value) {
            executionGeneration.incrementAndGet()
            sttGeneration.incrementAndGet()
            val cancelGen = actionGeneration.incrementAndGet()
            cancelledReason = "hotkey_interrupt"
            speechActive.set(false)
            transcriptionInFlight.set(false)
            bargeInFrozen.value = false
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
            helper.overlayAudio(level.toFloat())
        }
        if (started.isSuccess) {
            hotkeyStartedPttMic = true
            val hkGen = hotkeyGeneration.incrementAndGet()
            _state.update { it.copy(phase = LivePhase.Listening, statusText = "Listening") }
            hotkeyOverlayJob?.cancel()
            hotkeyOverlayJob = scope.launch {
                if (hkGen != hotkeyGeneration.get() || !hotkeyStartedPttMic) return@launch
                runCatching { helper.overlayUpdate("listening", "Listening", monitor = lastCapturedMonitor) }
            }
        } else {
            alwaysOn.setPttCaptureActive(false)
            val msg = "Couldn't access your microphone. Check Windows microphone permissions."
            _state.update { it.copy(phase = LivePhase.Error, statusText = msg) }
            val snapExecGen = executionGeneration.get()
            scope.launch {
                runCatching { helper.overlayUpdate("error", msg, monitor = lastCapturedMonitor) }
                delay(1800)
                returnToRestingOverlay(expectedExecGen = snapExecGen)
            }
        }
    }

    private fun onHotkeyCancel() {
        if (conversation.active) return
        val wasPttMic = hotkeyStartedPttMic
        val cancelHkGen = hotkeyGeneration.incrementAndGet()
        val prevOverlayJob = hotkeyOverlayJob
        hotkeyOverlayJob = null
        hotkeyStartedPttMic = false
        hotkeyDownAtMs = 0L
        if (!wasPttMic) return

        helper.overlayAudio(0f)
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
        if (conversation.active) return
        val prefs = prefsProvider()
        val heldMs = (System.currentTimeMillis() - hotkeyDownAtMs).coerceAtLeast(0L)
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
                helper.overlayAudio(0f)
                mic.cancel()
                alwaysOn.setPttCaptureActive(false)
                hotkeyStartedPttMic = false
                setAlwaysOnPaused(false)
                return
            }
        }

        helper.overlayAudio(0f)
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
        if (fromAlwaysOn && activeJob?.isActive == true) {
            bargeInFrozen.value = true
        }
        transcriptionJob = scope.launch {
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
        // Discard stale STT results if a newer utterance or cancel already took over.
        if (mySttGen != sttGeneration.get()) return
        transcriptionInFlight.set(false)

        if (transcript.isFailure) {
            val err = transcript.exceptionOrNull()?.message ?: "Transcription failed"
            appendLog("STT error: $err")
            if (activeJob?.isActive == true) {
                if (!speechActive.get()) bargeInFrozen.value = false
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
            if (activeJob?.isActive == true) {
                if (!speechActive.get()) bargeInFrozen.value = false
            } else if (!speechActive.get()) {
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
                    if (!speechActive.get()) bargeInFrozen.value = false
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
    ) {
        val history = mutableListOf<String>()
        val checkedMonitors = mutableSetOf<Int>()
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
        var discardRemainingInTurn = false
        var lastInput: Pair<LiveCommand, HelperFrame>? = null
        var unusedPlanningFrame: HelperFrame? = null
        var unusedPlanningGen = 0L
        var unusedPlanningAtMs = 0L
    }

    private suspend fun safeOverlay(
        state: String,
        caption: String,
        subPill: String? = null,
        bubbleText: String? = null,
        bubbleTyping: Boolean? = null,
        monitor: Int? = null,
    ) {
        runCatching {
            helper.overlayUpdate(
                state = state,
                caption = caption,
                subPill = subPill,
                bubbleText = bubbleText,
                bubbleTyping = bubbleTyping,
                monitor = monitor,
            )
        }
    }

    private suspend fun safeOverlayIfCurrent(
        execGen: Long,
        state: String,
        caption: String,
        subPill: String? = null,
        bubbleText: String? = null,
        bubbleTyping: Boolean? = null,
        monitor: Int? = null,
    ) {
        if (!isExecutionCurrent(execGen) || bargeInFrozen.value) return
        safeOverlay(state, caption, subPill, bubbleText, bubbleTyping, monitor)
    }

    private suspend fun safeStopActing() {
        val gen = actionGeneration.incrementAndGet()
        runCatching { helper.cancel(gen = gen) }
        runCatching { helper.setActing(false, gen = gen) }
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
        _state.update { it.copy(phase = LivePhase.Idle, statusText = question) }
        safeOverlay(
            state = "done",
            caption = taskTitle,
            bubbleText = question,
            bubbleTyping = false,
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
        delay(readDelayMsProvider(question))
    }

    internal suspend fun runCommandPipeline(
        utterance: String,
        sttMs: Long,
        fromAlwaysOn: Boolean = false,
        execGen: Long = executionGeneration.incrementAndGet(),
        precomputedDecision: DecisionOutput? = null,
    ) {
        val handsFree = precomputedDecision?.intent != null
        if (handsFree && !conversation.state.value.sharing) return
        val prefs = if (handsFree) sessionPrefs() else prefsProvider()
        val turnStarted = System.nanoTime()
        if (utterance.isBlank()) return
        checkExecutionCurrent(execGen)

        var taskTitle = TaskDistiller.distill(utterance)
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

        val step = if (handsFree) CorrectionStepResult(effectiveGoal = utterance)
            else resolveCorrectionStep(utterance, taskTitle, sttMs, turnStarted)
        if (step.handled) return
        checkExecutionCurrent(execGen)

        val effectiveGoal = step.effectiveGoal
        if (step.bypassLocalAndDecision) {
            taskTitle = TaskDistiller.distill(effectiveGoal)
            activeTaskTitle = taskTitle
            _state.update { it.copy(distilledTask = taskTitle, statusText = taskTitle) }
        }

        // ==================== TIER 1: ~1 ms Local Command Grammar ====================
        if (!step.bypassLocalAndDecision && earlyLocal != null) {
            runLocalGrammarTurn(earlyLocal, utterance, sttMs, turnStarted, prefs, execGen)
            return
        }

        // ==================== TIER 2: Fast Decision Gate ====================
        _state.update { it.copy(phase = LivePhase.Thinking, statusText = taskTitle) }
        if (fromAlwaysOn || (prefs.activationMode == LiveActivationMode.AlwaysOn && !alwaysOnPaused)) {
            safeOverlayIfCurrent(execGen, "waiting", "Talk or type", subPill = taskTitle, monitor = step.forcedStartMonitor)
        } else {
            safeOverlayIfCurrent(execGen, "working", taskTitle, monitor = step.forcedStartMonitor)
        }

        val cursor = step.prefetchedCursor ?: runCatching { helper.cursorInfo() }.getOrElse { HelperCursorInfo() }
        if (cursor.monitors.isNotEmpty()) {
            knownMonitors = cursor.monitors
        }
        checkExecutionCurrent(execGen)

        val decision = when {
            step.bypassLocalAndDecision ->
                DecisionOutput(forMe = true, route = LiveRoute.ScreenAction, risk = ActionRisk.Safe, provider = "monitor_correction")
            precomputedDecision != null -> precomputedDecision
            else -> decisionGate.evaluate(
                DecisionInput(
                    utterance = effectiveGoal,
                    activeWindow = cursor.activeWindow,
                    activeProcess = cursor.activeProcess,
                    alwaysOn = fromAlwaysOn,
                    assistantName = assistantNameProvider(),
                ),
                prefs,
            )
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
            val initialWindows = runCatching { helper.listWindows() }.getOrElse { emptyList() }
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

        // ==================== TIER 3: Astra 6.3 Low Priority Streaming Planner ====================
        if (!prefs.hasPlannerCredentials) {
            val msg = "Sign in with ChatGPT in Settings > Dudan Live."
            _state.update { it.copy(phase = LivePhase.Error, statusText = msg) }
            safeOverlayIfCurrent(execGen, "error", msg, monitor = targetMonitor)
            delay(2000)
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
        )
    }

    private suspend fun resolveCorrectionStep(
        utterance: String,
        taskTitle: String,
        sttMs: Long,
        turnStarted: Long,
    ): CorrectionStepResult {
        val awaitingClarification = pendingClarificationGoal != null
        if (!awaitingClarification && !MonitorNavigator.looksLikeMonitorUtterance(utterance)) {
            rejectedMonitors = emptySet()
            return CorrectionStepResult(effectiveGoal = utterance)
        }

        val cur = runCatching { helper.cursorInfo() }.getOrElse { HelperCursorInfo() }
        if (cur.monitors.isNotEmpty()) {
            knownMonitors = cur.monitors
        }
        val referenceMon = lastCapturedMonitor ?: cur.activeWindowMonitor
        val correction = MonitorNavigator.analyzeCorrection(
            utterance = utterance,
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
        val firstActionStart = System.nanoTime()
        var count = 0
        var lastMessageText: String? = null
        var myActionGen = actionGeneration.incrementAndGet()
        try {
            checkExecutionCurrent(execGen)
            awaitUnfrozenAndRearm(execGen, taskTitle, lastCapturedMonitor, needActing = false)?.let { myActionGen = it }
            helper.setActing(true, gen = myActionGen)
            for (cmd in localCmds) {
                checkExecutionCurrent(execGen)
                awaitUnfrozenAndRearm(execGen, taskTitle, lastCapturedMonitor, needActing = true)?.let { myActionGen = it }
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
                        val caption = "Cursor speed ${cmd.speed.id}"
                        _state.update { it.copy(phase = LivePhase.Idle, statusText = caption) }
                        safeOverlayIfCurrent(execGen, "done", caption)
                        delay(700)
                        count++
                    }
                    is LiveCommand.LearnMacro -> {
                        grammar.learnMacro(cmd.trigger, cmd.commandLine)
                        val caption = "Saved shortcut: \"${cmd.trigger}\""
                        _state.update { it.copy(phase = LivePhase.Idle, statusText = caption) }
                        safeOverlayIfCurrent(execGen, "done", caption)
                        appendLog(caption)
                        delay(1000)
                        count++
                    }
                    is LiveCommand.FocusWindow -> {
                        safeOverlayIfCurrent(execGen, "acting", taskTitle)
                        val focused = helper.guardedInput(null, myActionGen) {
                            helper.focusWindow(cmd.query, gen = myActionGen)
                        }
                        lastCapturedMonitor = focused.monitorIndex
                        count++
                    }
                    else -> {
                        if (cmd is LiveCommand.TypeText) lastMessageText = cmd.text
                        executeSingleCommand(
                            cmd = cmd,
                            frame = null,
                            prefs = prefs,
                            forceRisky = false,
                            taskTitle = taskTitle,
                            execGen = execGen,
                            actionGen = myActionGen,
                        )
                        count++
                    }
                }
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
                    firstActionMs = elapsedMs(firstActionStart),
                    totalMs = elapsedMs(turnStarted),
                    commandsRun = count,
                    cancelledReason = cancelledReason,
                ),
            )
            delay(lastMessageText?.let(readDelayMsProvider) ?: 450L)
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
        onAskAgent(effectiveGoal, screen)
        recordTelemetry(
            SixClockSample(
                utterance = utterance,
                route = "agent_handoff",
                sttMs = sttMs,
                decisionMs = decision.latencyMs,
                totalMs = elapsedMs(turnStarted),
            ),
        )
        delay(700)
    }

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
        )

        try {
            checkExecutionCurrent(execGen)
            awaitUnfrozenAndRearm(execGen, run.taskTitle, run.targetMonitor, needActing = false)?.let { run.actionGen = it }
            helper.setActing(true, gen = run.actionGen)
            safeOverlayIfCurrent(execGen, "acting", run.taskTitle, monitor = run.targetMonitor)

            for (iteration in 1..MAX_ITERATIONS) {
                if (!scope.isActive || !isExecutionCurrent(execGen)) break
                awaitUnfrozenAndRearm(execGen, run.taskTitle, run.targetMonitor, needActing = true)?.let { run.actionGen = it }
                runSinglePlannerIteration(run, iteration, prefs)
                if (run.finished || run.escalatedToAgent || !run.sawAnyActionInTurn) {
                    break
                }
                delay(180)
            }

            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = run.actionGen) }
                if (cancelledReason == null) {
                    if (conversation.active && !run.finished) {
                        run.finalCaption = liveText("I couldn't verify completion.", "Ik kon de uitkomst niet controleren.")
                    }
                    finishTier3Overlay(run, prefs)
                }
            }
        } catch (cancel: CancellationException) {
            if (execGen == executionGeneration.get() && cancelledReason == null) {
                cancelledReason = "cancelled"
            }
        } catch (e: Exception) {
            if (execGen == executionGeneration.get()) {
                if (conversation.active) conversation.notice(ConversationState.Notice.Routing)
                val msg = if (conversation.active) liveText("Action interrupted.", "Actie onderbroken.") else e.message?.take(100) ?: "Couldn't complete that action. Try again."
                _state.update { it.copy(phase = LivePhase.Error, statusText = msg) }
                appendLog("Error: $msg")
                safeOverlayIfCurrent(execGen, "error", msg, monitor = lastCapturedMonitor)
                delay(2000)
            }
        } finally {
            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = run.actionGen) }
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
        }
    }

    private suspend fun runSinglePlannerIteration(
        run: PlannerRunState,
        iteration: Int,
        prefs: LivePrefs,
    ) {
        checkExecutionCurrent(run.execGen)
        val frameGen = run.actionGen
        val frame = helper.guardedSnapshot(
            gen = frameGen,
            maxWidth = 1280,
            quality = 78,
            includeWindows = true,
            monitor = run.targetMonitor,
        )
        run.unusedPlanningFrame = frame
        run.unusedPlanningGen = frameGen
        run.unusedPlanningAtMs = System.currentTimeMillis()
        checkExecutionCurrent(run.execGen)
        lastCapturedMonitor = frame.monitorIndex
        run.checkedMonitors.add(frame.monitorIndex)
        frame.monitors?.takeIf { it.isNotEmpty() }?.let { knownMonitors = it }
        run.totalCaptureMs += frame.captureMs
        safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = frame.monitorIndex)

        val req = PlannerRequest(
            goal = run.effectiveGoal,
            frame = frame,
            windows = frame.windows.orEmpty(),
            history = run.history.toList(),
            iteration = iteration,
            sessionSummary = if (conversation.active) {
                "Hands-free conversation. " + memory.plannerContext(budget.boundedContextSummary()) +
                    "\nRecent conversation for reference only: " + memory.recent().takeLast(5).joinToString("\n")
            } else budget.boundedContextSummary(),
            monitors = knownMonitors,
            excludedMonitors = rejectedMonitors,
            checkedMonitors = run.checkedMonitors.toSet(),
            correctionNote = run.correctionNote,
        )

        run.sawAnyActionInTurn = false
        run.discardRemainingInTurn = false

        planner.streamPlan(req, prefs).collect { event ->
            checkExecutionCurrent(run.execGen)
            when (event) {
                is PlannerEvent.FirstToken -> {
                    if (run.firstTokenMs == 0L) run.firstTokenMs = event.elapsedMs
                }
                is PlannerEvent.Complete -> {
                    run.lastTransport = event.transport
                    run.lastReturnedTier = event.returnedTier
                    val shouldReset = budget.recordPlannerTurn(
                        distilledTask = run.taskTitle,
                        actualInputTokens = event.inputTokens,
                        actualOutputTokens = event.outputTokens,
                        framesSent = 1,
                    )
                    _state.update { it.copy(sessionUsage = budget.snapshot()) }
                    if (shouldReset) {
                        planner.close()
                        appendLog("Auto-reset Live session context to keep token usage bounded")
                    }
                }
                is PlannerEvent.Command -> {
                    if (!run.discardRemainingInTurn) {
                        handleStreamedCommand(run, event, frame, prefs)
                    }
                }
            }
        }
    }

    private suspend fun handleStreamedCommand(
        run: PlannerRunState,
        event: PlannerEvent.Command,
        frame: HelperFrame,
        prefs: LivePrefs,
    ) {
        checkExecutionCurrent(run.execGen)
        awaitUnfrozenAndRearm(run.execGen, run.taskTitle, frame.monitorIndex, needActing = true)?.let {
            run.actionGen = it
        }
        val cmd = event.command
        if (conversation.active && isNativeInput(cmd)) {
            val previous = run.lastInput
            if (previous?.first == cmd && previous.second.sameApprovalTarget(frame)) {
                run.finished = true
                run.discardRemainingInTurn = true
                run.askedQuestion = liveText(
                    "The screen hasn't changed. Should I try again?",
                    "Het scherm is niet veranderd. Zal ik het opnieuw proberen?",
                )
                return
            }
        }
        if (run.firstActionMs == 0L) run.firstActionMs = elapsedMs(run.turnStarted)

        when (cmd) {
            is LiveCommand.TaskTitle -> {
                run.taskTitle = TaskDistiller.distill(cmd.title)
                activeTaskTitle = run.taskTitle
                _state.update { it.copy(distilledTask = run.taskTitle, statusText = run.taskTitle) }
                safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = frame.monitorIndex)
            }
            is LiveCommand.Done -> {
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
            is LiveCommand.FocusWindow -> handleFocusWindowCommand(run, cmd, event.rawLine, frame)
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
                onAskAgent(cmd.prompt, screen)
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

    private suspend fun recoverFromFreezeAbort(
        run: PlannerRunState,
        monitor: Int,
        rawLine: String,
        err: Throwable,
    ): Boolean {
        if (!isHelperAbortError(err)) return false
        checkExecutionCurrent(run.execGen)
        val wasFreezeAbort = bargeInFrozen.value ||
            speechActive.get() ||
            transcriptionInFlight.get() ||
            actionGeneration.get() != run.actionGen
        if (!wasFreezeAbort) return false
        val rearmed = awaitUnfrozenAndRearm(run.execGen, run.taskTitle, monitor, needActing = true)
        if (rearmed != null) {
            run.actionGen = rearmed
        } else {
            checkExecutionCurrent(run.execGen)
            val freshGen = actionGeneration.incrementAndGet()
            run.actionGen = freshGen
            helper.setActing(true, gen = freshGen)
            safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = monitor)
        }
        run.sawAnyActionInTurn = true
        run.discardRemainingInTurn = true
        run.history.add("paused '$rawLine' during speech; re-verifying screen before continuing")
        return true
    }

    private suspend fun handleFocusWindowCommand(
        run: PlannerRunState,
        cmd: LiveCommand.FocusWindow,
        rawLine: String,
        frame: HelperFrame,
    ) {
        checkExecutionCurrent(run.execGen)
        safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = frame.monitorIndex)
        val inputFrame = inputFrameFor(run, frame) ?: return replanAfterTargetChange(run, rawLine)
        val focused = try {
            helper.guardedInput(inputFrame, run.actionGen) {
                try {
                    helper.focusWindow(cmd.query, gen = run.actionGen)
                } catch (e: IllegalStateException) {
                    // A lookup miss sends no input. Consume the frame but keep the generation
                    // for a fresh observation. Any other failure still disarms guardedInput.
                    if (e.message != "no window matching \"${cmd.query}\"") throw e
                    null
                }
            }
        } catch (e: Exception) {
            if (recoverFromFreezeAbort(run, frame.monitorIndex, rawLine, e)) return
            throw e
        }
        if (focused != null) {
            run.consecutiveFocusErrors = 0
            val movedMonitor = focused.monitorIndex != frame.monitorIndex
            val changedActive = !focused.title.equals(frame.activeWindow, ignoreCase = true)
            run.targetMonitor = focused.monitorIndex
            lastCapturedMonitor = focused.monitorIndex
            run.sawAnyActionInTurn = true
            run.commandsRun++
            safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = focused.monitorIndex)
            if (conversation.active) {
                run.lastInput = cmd to frame
                memory.operator("Focused " + focused.title.take(120))
            }
            if (movedMonitor || changedActive || conversation.active) {
                run.discardRemainingInTurn = true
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
        run.history.add("$rawLine failed (window not found)")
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

        run.sawAnyActionInTurn = true
        when (cmd) {
            is LiveCommand.TypeText -> if (!conversation.active) run.lastMessageText = cmd.text
            is LiveCommand.Say -> run.lastMessageText = cmd.text
            else -> Unit
        }
        try {
            val risky = run.decisionRisk == ActionRisk.Irreversible
            val inputFrame = when {
                !isNativeInput(cmd) -> null
                conversation.active && cmd.requiresLiveApproval(risky) -> approvedFrame(run, frame, cmd)
                else -> inputFrameFor(run, frame) ?: return replanAfterTargetChange(run, rawLine)
            }
            executeSingleCommand(
                cmd = cmd,
                frame = frame,
                prefs = prefs,
                forceRisky = risky && isActionCommand(cmd),
                taskTitle = run.taskTitle,
                execGen = run.execGen,
                actionGen = run.actionGen,
                inputFrame = inputFrame,
            )
            checkExecutionCurrent(run.execGen)
            if (conversation.active) {
                memory.operator(rawLine.take(220))
                if (isNativeInput(cmd)) {
                    run.lastInput = cmd to frame
                    run.discardRemainingInTurn = true
                }
            }
            run.commandsRun++
            run.history.add(rawLine)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (recoverFromFreezeAbort(run, frame.monitorIndex, rawLine, t)) {
                return
            }
            throw t
        }
    }

    /**
     * The planning frame grants one input. A later input in the same planner turn, or one after a
     * rearm or a slow plan, takes a fresh local frame and runs only while it still shows the
     * planned window and monitor. Null means the target may have changed, so replan.
     */
    private suspend fun inputFrameFor(run: PlannerRunState, planned: HelperFrame): HelperFrame? {
        val unused = run.unusedPlanningFrame
        run.unusedPlanningFrame = null
        if (unused === planned && run.unusedPlanningGen == run.actionGen &&
            System.currentTimeMillis() - run.unusedPlanningAtMs < PLANNING_FRAME_REUSE_MS
        ) {
            return planned
        }
        val fresh = helper.guardedSnapshot(gen = run.actionGen, monitor = planned.monitorIndex)
        checkExecutionCurrent(run.execGen)
        return fresh.takeIf { it.sameTargetAs(planned) }
    }

    private fun replanAfterTargetChange(run: PlannerRunState, rawLine: String) {
        run.sawAnyActionInTurn = true
        run.discardRemainingInTurn = true
        run.history.add("skipped '$rawLine': the window changed after planning; re-checking the screen")
    }

    private fun isNativeInput(cmd: LiveCommand): Boolean = when (cmd) {
        is LiveCommand.Click,
        is LiveCommand.Move,
        is LiveCommand.Drag,
        is LiveCommand.Scroll,
        is LiveCommand.TypeText,
        is LiveCommand.Press,
        is LiveCommand.FocusWindow,
        -> true
        else -> false
    }

    private suspend fun finishTier3Overlay(run: PlannerRunState, prefs: LivePrefs) {
        if (!isExecutionCurrent(run.execGen)) return
        val question = run.askedQuestion
        val msgToRead = run.lastMessageText
        if (conversation.active) {
            val result = question ?: msgToRead ?: run.finalCaption
            memory.operator(result)
            memory.add("Dudan", result)
            conversation.reply(result)
        }
        when {
            question != null -> {
                _state.update { it.copy(phase = LivePhase.Idle, statusText = question) }
                safeOverlayIfCurrent(
                    run.execGen,
                    state = "done",
                    caption = run.taskTitle,
                    bubbleText = question,
                    bubbleTyping = false,
                    monitor = lastCapturedMonitor,
                )
                delay(readDelayMsProvider(question))
            }
            msgToRead != null -> {
                delay(readDelayMsProvider(msgToRead))
            }
            run.finalCaption.trim().length > 14 && !run.escalatedToAgent -> {
                safeOverlayIfCurrent(
                    run.execGen,
                    state = "done",
                    caption = run.taskTitle,
                    bubbleText = run.finalCaption,
                    bubbleTyping = false,
                    monitor = lastCapturedMonitor,
                )
                delay(readDelayMsProvider(run.finalCaption))
            }
            else -> {
                safeOverlayIfCurrent(run.execGen, state = "done", caption = run.finalCaption, monitor = lastCapturedMonitor)
                delay(900)
            }
        }
        val usage = budget.snapshot()
        if (usage.alertLevel == BudgetAlertLevel.HardCapReached &&
            prefs.activationMode == LiveActivationMode.AlwaysOn &&
            !alwaysOnPaused
        ) {
            setAlwaysOnPaused(true, "Session budget cap reached")
        }
    }

    /** Yield the mouse while the person reviews the target. An ended native generation
     * cannot be rearmed. A one-use grant therefore gets a new generation and frame. */
    private suspend fun approvedFrame(run: PlannerRunState, frame: HelperFrame, cmd: LiveCommand): HelperFrame {
        val target = (cmd as? LiveCommand.Click)?.let { it.x to it.y }
        val detail = listOf(cmd.approvalLabel(), frame.activeWindow, run.effectiveGoal).joinToString("\n")
        helper.setActing(false, gen = run.actionGen)
        checkExecutionCurrent(run.execGen)
        _state.update { it.copy(phase = LivePhase.Confirming) }
        val allowed = approvals.ask(detail, frame, 60_000, target)
        checkExecutionCurrent(run.execGen)
        if (!allowed) {
            conversation.reply(liveText("Action cancelled.", "Actie geannuleerd."))
            throw CancellationException("Action not approved")
        }
        run.actionGen = actionGeneration.incrementAndGet()
        helper.setActing(true, gen = run.actionGen)
        checkExecutionCurrent(run.execGen)
        val current = helper.guardedSnapshot(run.actionGen, 1280, 78, true, frame.monitorIndex)
        checkExecutionCurrent(run.execGen)
        if (!frame.sameApprovalTarget(current)) {
            conversation.reply(liveText("The screen changed. Action cancelled.", "Het scherm is veranderd. Actie geannuleerd."))
            throw CancellationException("Approval expired")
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
    ) {
        var effectiveGen = actionGen
        checkExecutionCurrent(execGen)
        awaitUnfrozenAndRearm(execGen, taskTitle, frame?.monitorIndex, needActing = true)?.let { effectiveGen = it }

        val speed = prefs.cursorSpeed
        fun mapPoint(x: Int, y: Int): Pair<Int, Int> = frame?.toScreenPoint(x, y) ?: (x to y)

        val needsConfirm = !conversation.active && prefs.confirmIrreversible && when (cmd) {
            is LiveCommand.Click -> cmd.risky || forceRisky
            is LiveCommand.Press -> cmd.risky || (forceRisky && cmd.chord.equals("enter", ignoreCase = true))
            else -> false
        }

        if (needsConfirm) {
            val label = when (cmd) {
                is LiveCommand.Click -> cmd.label.ifBlank { "Click (${cmd.x}, ${cmd.y})" }
                is LiveCommand.Press -> cmd.label.ifBlank { "Press ${cmd.chord}" }
                else -> "Action"
            }
            val target = (cmd as? LiveCommand.Click)?.let { mapPoint(it.x, it.y) }
            runConfirmationCountdown(label, target, frame?.monitorIndex, execGen)
            awaitUnfrozenAndRearm(execGen, taskTitle, frame?.monitorIndex, needActing = true)?.let { effectiveGen = it }
        }

        // The frame grants input to the generation it was captured for. After a rearm or a
        // countdown, take a fresh frame and act only while the planned window is still there.
        var guardFrame = inputFrame
        val planned = inputFrame
        if (isNativeInput(cmd) && planned != null && (effectiveGen != actionGen || needsConfirm)) {
            val fresh = helper.guardedSnapshot(gen = effectiveGen, monitor = planned.monitorIndex)
            checkExecutionCurrent(execGen)
            check(fresh.sameTargetAs(planned)) { "The window changed. Action skipped." }
            guardFrame = fresh
        }

        checkExecutionCurrent(execGen)
        _state.update { it.copy(phase = LivePhase.Acting, statusText = taskTitle) }

        if (isNativeInput(cmd)) {
            helper.guardedInput(guardFrame, effectiveGen) {
                checkExecutionCurrent(execGen)
                dispatchCommand(cmd, frame, speed, taskTitle, effectiveGen)
            }
        } else {
            dispatchCommand(cmd, frame, speed, taskTitle, effectiveGen)
        }
    }

    private suspend fun dispatchCommand(
        cmd: LiveCommand,
        frame: HelperFrame?,
        speed: CursorSpeed,
        taskTitle: String,
        effectiveGen: Long,
    ) {
        fun mapPoint(x: Int, y: Int): Pair<Int, Int> = frame?.toScreenPoint(x, y) ?: (x to y)
        when (cmd) {
            is LiveCommand.Click -> {
                val (sx, sy) = mapPoint(cmd.x, cmd.y)
                helper.overlayUpdate("acting", taskTitle, targetX = sx, targetY = sy, monitor = frame?.monitorIndex)
                helper.click(sx, sy, cmd.button, cmd.count, speed, gen = effectiveGen)
            }
            is LiveCommand.Move -> {
                val (sx, sy) = mapPoint(cmd.x, cmd.y)
                helper.overlayUpdate("acting", taskTitle, targetX = sx, targetY = sy, monitor = frame?.monitorIndex)
                helper.move(sx, sy, speed, gen = effectiveGen)
            }
            is LiveCommand.Drag -> {
                val (x1, y1) = mapPoint(cmd.x1, cmd.y1)
                val (x2, y2) = mapPoint(cmd.x2, cmd.y2)
                helper.overlayUpdate("acting", taskTitle, targetX = x2, targetY = y2, fromX = x1, fromY = y1, monitor = frame?.monitorIndex)
                helper.drag(x1, y1, x2, y2, cmd.button, speed, gen = effectiveGen)
            }
            is LiveCommand.Scroll -> {
                val pt = if (cmd.x != null && cmd.y != null) mapPoint(cmd.x, cmd.y) else null
                helper.overlayUpdate("acting", taskTitle, targetX = pt?.first, targetY = pt?.second, monitor = frame?.monitorIndex)
                helper.scroll(cmd.dx, cmd.dy, pt?.first, pt?.second, gen = effectiveGen)
            }
            is LiveCommand.TypeText -> {
                helper.overlayUpdate("acting", "Working", monitor = frame?.monitorIndex)
                helper.typeText(cmd.text, gen = effectiveGen)
            }
            is LiveCommand.Press -> {
                helper.overlayUpdate("acting", taskTitle, monitor = frame?.monitorIndex)
                helper.press(cmd.chord, gen = effectiveGen)
            }
            is LiveCommand.FocusWindow -> {
                helper.overlayUpdate("acting", taskTitle, monitor = frame?.monitorIndex)
                helper.focusWindow(cmd.query, gen = effectiveGen)
            }
            is LiveCommand.Wait -> delay(cmd.ms)
            is LiveCommand.Highlight -> {
                val (sx, sy) = mapPoint(cmd.x, cmd.y)
                val (ex, ey) = mapPoint(cmd.x + cmd.width, cmd.y + cmd.height)
                helper.overlayUpdate(
                    "acting",
                    taskTitle,
                    highlight = intArrayOf(sx, sy, (ex - sx).coerceAtLeast(12), (ey - sy).coerceAtLeast(12)),
                    monitor = frame?.monitorIndex,
                )
                delay(700)
            }
            is LiveCommand.Say -> {
                helper.overlayUpdate("acting", "Working", bubbleText = cmd.text, bubbleTyping = false, monitor = frame?.monitorIndex)
                delay(minOf(readDelayMsProvider(cmd.text), 2_400L))
            }
            else -> Unit
        }
    }

    /**
     * Non-blocking 3-second countdown pill before risky actions (Send, Delete, Pay).
     * Esc twice, clicking Stop, voice barge-in, or any physical mouse/keyboard input stops immediately.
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
            awaitUnfrozenAndRearm(execGen, label, monitor, needActing = false)
            val secs = String.format(java.util.Locale.US, "%.1fs", remaining / 1000.0)
            val caption = "$label in $secs"
            _state.update { it.copy(phase = LivePhase.Confirming, statusText = caption) }
            helper.overlayUpdate(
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
        is LiveCommand.Click, is LiveCommand.Press -> true
        else -> false
    }

    private fun isDirectScreenMutation(cmd: LiveCommand): Boolean = when (cmd) {
        is LiveCommand.Click,
        is LiveCommand.Move,
        is LiveCommand.Drag,
        is LiveCommand.Scroll,
        is LiveCommand.TypeText,
        -> true
        else -> false
    }

    private fun recordTelemetry(sample: SixClockSample) {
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
        private const val MAX_ITERATIONS = 8

        // Native tickets expire after 15 s. Refresh well before that instead of failing the input.
        private const val PLANNING_FRAME_REUSE_MS = 10_000L

        /**
         * Calculates a comfortable on-screen reading-time delay (~185 WPM plus reaction buffer,
         * clamped between 2.0 s and 6.5 s) so messages written on screen remain legible after typing finishes.
         */
        internal fun computeReadDelayMs(text: String): Long {
            val clean = text.trim()
            if (clean.isEmpty()) return 1_200L
            val words = clean.split(Regex("\\s+")).count { it.isNotBlank() }
            val byWords = 1_200L + words * 320L
            val byChars = 1_200L + clean.length * 52L
            return maxOf(byWords, byChars).coerceIn(2_000L, 6_500L)
        }
    }
}
