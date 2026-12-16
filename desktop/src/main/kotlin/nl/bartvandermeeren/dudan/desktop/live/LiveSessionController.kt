package nl.bartvandermeeren.dudan.desktop.live

import nl.bartvandermeeren.dudan.desktop.liveText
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.chat.PreparedImage


/** Coordinates speech and operator work on separate generations. */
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
    private val confirmCountdownMs: Long = 45_000L,
    speechFactory: (String, (SpeechEvent) -> Unit) -> RealtimeSpeech = ::OpenAiRealtimeSpeech,
    private val bindHandoff: (() -> LiveHandoff?)? = null,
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
    private var handoff: LiveHandoff? = null
    private val memory = LiveMemory()
    private val approvals = LiveApprovals()
    val approval = approvals.pending
    fun respond(id: Long, allow: Boolean) = approvals.respond(id, allow)

    private var hotkeyOverlayJob: Job? = null
    private var eventCollectorJob: Job? = null
    private var idleWatchdogJob: Job? = null

    private var answerJob: Job? = null
    internal val conversation = LiveConversation(
        scope, helper, memory, speechFactory,
        { text, image -> routeSpeech(text, 0, true, sttGeneration.get(), image) },
        ::answerQuestion, { cancelActive("privacy") },
    )

    // Older hotkey preferences remain available outside the streaming session.
    private fun routingPrefs(): LivePrefs {
        val prefs = prefsProvider()
        return if (!conversation.active) prefs else prefs.copy(
            // Streaming speech and its frames always go directly to OpenAI. A custom hotkey
            // server is not permission to send it continuous-session context or credentials.
            plannerBaseUrl = LivePrefs.DEFAULT_OPENAI_BASE_URL,
            decisionProvider = DecisionProvider.OpenAiDecisions,
            decisionModel = LivePrefs.DEFAULT_DECISION_MODEL,
            plannerModel = LivePrefs.DEFAULT_PLANNER_MODEL,
            plannerServiceTier = LivePrefs.DEFAULT_PLANNER_TIER,
        )
    }

    fun startConversation() {
        val prefs = prefsProvider()
        if (!prefs.enabled || conversation.active || !helper.isRunning) return
        cancelActive("new_session")
        handoff = bindHandoff?.invoke()
        lastActiveGoal = ""
        pendingClarificationGoal = null
        lastCapturedMonitor = null
        rejectedMonitors = emptySet()
        planner.close()
        budget.resetAll()
        alwaysOn.stop()
        mic.cancel()
        hotkeyStartedPttMic = false
        alwaysOnPaused = true
        _state.update { it.copy(alwaysOnPaused = true, lastTranscript = "", sessionUsage = budget.snapshot()) }
        conversation.start(prefs)
    }

    fun stopConversation() {
        if (conversation.active) conversation.stop() else cancelActive("manual")
        handoff = null
    }

    private fun reportOperator(text: String) {
        memory.operator(text)
    }

    private fun answerQuestion(question: String, image: String?) {
        val generation = sttGeneration.get()
        val prefs = routingPrefs()
        answerJob?.cancel()
        answerJob = scope.launch {
            val request = PlannerRequest(
                goal = question, frame = HelperFrame(jpegB64 = image.orEmpty()),
                windows = emptyList(), history = memory.recent(), iteration = 0,
                sessionSummary = memory.plannerContext(lastActiveGoal), readOnly = true,
            )
            try {
                var response = ""
                planner.streamPlan(request, prefs).collect { event ->
                    if (generation != sttGeneration.get()) return@collect
                    when (event) {
                        is PlannerEvent.Command -> when (val cmd = event.command) {
                            is LiveCommand.Done -> response = cmd.summary
                            is LiveCommand.Say -> response = cmd.text
                            is LiveCommand.AskUser -> response = cmd.question
                            else -> Unit // Never forward model output from this stream to the helper.
                        }
                        is PlannerEvent.Complete -> {
                            budget.recordPlannerTurn("", event.inputTokens, event.outputTokens, if (image == null) 0 else 1)
                            _state.update { it.copy(sessionUsage = budget.snapshot()) }
                        }
                        else -> Unit
                    }
                }
                if (generation != sttGeneration.get()) return@launch
                check(response.isNotBlank())
                showAnswer(response)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (generation != sttGeneration.get()) return@launch
                if (conversation.active) conversation.notice(ConversationState.Notice.Routing)
                else safeOverlay("error", liveText("Could not get an answer. Check Live settings.",
                    "Geen antwoord ontvangen. Controleer de Live-instellingen."))
            }
        }
    }

    private suspend fun showAnswer(text: String) {
        memory.add("reply", text)
        _state.update { it.copy(lastTranscript = text) }
        if (conversation.active) conversation.reply(text)
        if (activeJob?.isActive != true) safeOverlay("done", activeTaskTitle, bubbleText = text)
    }

    fun applyPrefs(prefs: LivePrefs) {
        if (conversation.active && !conversation.matches(prefs)) stopConversation()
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
        alwaysOnPaused = paused
        _state.update { it.copy(alwaysOnPaused = paused) }
        val prefs = prefsProvider()
        if (conversation.active || !prefs.enabled || prefs.activationMode != LiveActivationMode.AlwaysOn) return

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
        memory.clear()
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
        conversation.stop()
        answerJob?.cancel()
        answerJob = null
        approvals.invalidate()
        handoff = null
        memory.clear()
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
        approvals.invalidate()
        // A spoken change applies to the current task. Later phrases may already be queued.
        if (reason != "changed_plan") conversation.invalidatePending()
        answerJob?.cancel()
        answerJob = null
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
        reportOperator("Control released. Do not retry pending actions.")
        scope.launch {
            runCatching { helper.cancel(gen = cancelActionGen) }
            runCatching { helper.setActing(false, gen = cancelActionGen) }
            if (reason == "esc_twice" || reason == "mouse" || reason == "keyboard" || reason == "stop_button" || reason == "voice_stop") {
                val msg = when (reason) {
                    "esc_twice", "stop_button", "voice_stop" -> liveText("Stopped. You have control.", "Gestopt. Jij hebt de controle.")
                    "mouse" -> liveText("Stopped. You moved the mouse.", "Gestopt. Je bewoog de muis.")
                    "keyboard" -> liveText("Stopped. You pressed a key.", "Gestopt. Je drukte op een toets.")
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
        if (conversation.active) return scope.launch { conversation.text(utterance) }
        if (activeJob?.isActive != true) handoff = bindHandoff?.invoke()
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
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                safeOverlayIfCurrent(execGen, "error", liveText("Action skipped. Check Live settings.", "Actie overgeslagen. Controleer de Live-instellingen."))
                delay(1800)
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
        if (conversation.active) {
            _state.update { it.copy(phase = LivePhase.Waiting, distilledTask = "") }
            safeOverlay("waiting", conversation.indicator())
            return
        }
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
            is HelperEvent.UserTakeover -> {
                if (event.reason == "capture_blocked" && conversation.active) {
                    conversation.stop(ConversationState.Notice.Protected)
                } else cancelActive(event.reason)
            }
            is HelperEvent.Disconnected -> {
                stopConversation()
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

    private fun onAlwaysOnSpeechStart() {
        val prefs = prefsProvider()
        if (!prefs.enabled || prefs.activationMode != LiveActivationMode.AlwaysOn || alwaysOnPaused || conversation.active) return
        if (activeJob?.isActive != true) handoff = bindHandoff?.invoke()
        speechActive.set(true)
        if (activeJob?.isActive == true) return
        _state.update { it.copy(phase = LivePhase.Listening, statusText = "Listening") }
        scope.launch {
            if (speechActive.get() && activeJob?.isActive != true) {
                runCatching { helper.overlayUpdate("listening", "Listening", monitor = lastCapturedMonitor) }
            }
        }
    }

    private fun onAlwaysOnSpeechDiscarded() {
        speechActive.set(false)
        if (transcriptionInFlight.get()) {
            return
        }
        if (activeJob?.isActive == true) {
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
        speechActive.set(false)
        val prefs = prefsProvider()
        if (!prefs.enabled || prefs.activationMode != LiveActivationMode.AlwaysOn || alwaysOnPaused || conversation.active) return

        budget.recordSttAudio(audio.durationMs)
        _state.update { it.copy(sessionUsage = budget.snapshot()) }

        // Keep always-on mic/VAD running continuously; transcribe on a decoupled lane.
        launchDecoupledTranscription(audio, fromAlwaysOn = true)
    }

    private fun onHotkeyDown() {
        val prefs = prefsProvider()
        if (!prefs.enabled) return
        hotkeyDownAtMs = System.currentTimeMillis()
        hotkeyStartedPttMic = false

        if (conversation.active) return
        if (activeJob?.isActive != true) handoff = bindHandoff?.invoke()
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
            val err = "Transcription failed. Check your speech API key and connection."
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
        routeSpeech(text, sttMs, fromAlwaysOn, mySttGen)
    }

    private suspend fun routeSpeech(
        text: String, sttMs: Long, handsFree: Boolean, generation: Long, image: String? = null,
    ) {
        val running = activeJob?.isActive == true
        val goal = lastActiveGoal
        val decision = runCatching {
            decisionGate.evaluate(
                DecisionInput(
                    utterance = text, currentGoal = goal, conversation = memory.recent(),
                    acting = running, alwaysOn = handsFree, assistantName = assistantNameProvider(),
                    screenshotB64 = image, recentActions = listOf(memory.status()),
                ), routingPrefs(),
            )
        }.getOrElse {
            if (it is CancellationException) throw it
            DecisionOutput(false, LiveRoute.Ignore, ActionRisk.Safe, provider = "unavailable")
        }
        if (generation != sttGeneration.get()) return
        memory.add("user", text)
        when {
            decision.cancelTask -> {
                lastActiveGoal = ""
                pendingClarificationGoal = null
                cancelActive("changed_plan")
            }
            decision.forMe && decision.reply.isNotBlank() -> showAnswer(decision.reply)
            decision.forMe && decision.route == LiveRoute.Reply -> answerQuestion(text, image)
            decision.route == LiveRoute.ScreenAction && conversation.active &&
                (!conversation.state.value.sharing || image == null) -> {
                conversation.notice(if (conversation.state.value.sharing) ConversationState.Notice.Protected
                    else ConversationState.Notice.ShareFirst)
            }
            !decision.forMe || decision.route == LiveRoute.Ignore -> {
                recordTelemetry(SixClockSample(utterance = text, route = "ignored", sttMs = sttMs, decisionMs = decision.latencyMs))
                if (decision.provider == "unavailable") {
                    if (conversation.active) conversation.notice(ConversationState.Notice.Routing)
                    reportOperator("Routing unavailable. Check Decisions API key and connection.")
                    if (!running) safeOverlay("error", liveText("Check Decisions in Live settings", "Controleer Decisions in de Live-instellingen"))
                } else if (!running) returnToRestingOverlay()
            }
            else -> {
                val instruction = if (running && goal.isNotBlank() && !MonitorNavigator.looksLikeMonitorUtterance(text))
                    "Original goal: ${goal.take(600)}\nChange only affected steps: $text" else text
                startExecution(instruction, sttMs, handsFree, decision)
            }
        }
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
        var lastInput: Pair<String, LiveCommand>? = null
        val checkedMonitors = mutableSetOf<Int>()
        var totalCaptureMs = 0L
        var firstTokenMs = 0L
        var firstActionMs = 0L
        var commandsRun = 0
        var lastTransport = ""
        var lastReturnedTier: String? = null
        var finished = false
        var escalatedToAgent = false
        var finalCaption = "Check the last step."
        var lastMessageText: String? = null
        var askedQuestion: String? = null
        var consecutiveFocusErrors = 0
        var sawAnyActionInTurn = false
        var discardRemainingInTurn = false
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
        if (!isExecutionCurrent(execGen)) return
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
        val prefs = routingPrefs()
        val turnStarted = System.nanoTime()
        if (utterance.isBlank()) return
        checkExecutionCurrent(execGen)

        var taskTitle = TaskDistiller.distill(utterance)
        activeTaskTitle = taskTitle
        _state.update { it.copy(lastTranscript = utterance, distilledTask = taskTitle) }

        if (!prefs.enabled) return
        if (!helper.isRunning && !helper.start()) {
            _state.update { it.copy(phase = LivePhase.Error, statusText = "Couldn't start Dudan Live. Restart dudan and try again.") }
            return
        }

        if (precomputedDecision?.route == LiveRoute.ChatAgent && precomputedDecision.forMe) {
            requestHandoff(utterance, execGen)
            return
        }
        val earlyLocal = if (precomputedDecision == null) grammar.match(utterance)
            ?.takeUnless { cmds -> cmds.any { it == LiveCommand.Stop || it == LiveCommand.PauseAlwaysOn } } else null
        val step = resolveCorrectionStep(utterance, taskTitle, sttMs, turnStarted)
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
                    currentGoal = lastActiveGoal,
                    conversation = memory.recent(),
                    alwaysOn = fromAlwaysOn,
                    assistantName = assistantNameProvider(),
                ),
                prefs,
            )
        }
        checkExecutionCurrent(execGen)

        if (decision.route == LiveRoute.Reply || decision.cancelTask) {
            if (decision.forMe && !decision.cancelTask) {
                if (decision.reply.isBlank()) answerQuestion(utterance, null) else showAnswer(decision.reply)
            }
            return
        }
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
            requestHandoff(effectiveGoal, execGen)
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
            helper.setActing(true, gen = myActionGen)
            for (cmd in localCmds) {
                checkExecutionCurrent(execGen)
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
                        val focused = helper.guardedInput(null, myActionGen) { helper.focusWindow(cmd.query, gen = myActionGen) }
                        lastCapturedMonitor = focused.monitorIndex
                        count++
                    }
                    else -> {
                        if (cmd is LiveCommand.TypeText) lastMessageText = cmd.text
                        myActionGen = executeSingleCommand(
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

    private suspend fun requestHandoff(summary: String, execGen: Long): String {
        checkExecutionCurrent(execGen)
        safeStopActing()
        checkExecutionCurrent(execGen)
        val target = handoff ?: bindHandoff?.invoke()?.also { handoff = it }
        val caption = when {
            summary.isBlank() -> liveText("Nothing sent.", "Niets verstuurd.")
            target != null && target.submit(summary.take(4000)) ->
                liveText("Sent to the current chat.", "Verstuurd naar de huidige chat.")
            else -> {
                onAskAgent(summary.take(4000), null)
                liveText("Sent to Clark.", "Verstuurd naar Clark.")
            }
        }
        _state.update { it.copy(statusText = caption) }
        safeOverlayIfCurrent(execGen, "done", caption)
        reportOperator(caption)
        delay(1200)
        return caption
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
        reportOperator("Planning")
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
            helper.setActing(true, gen = run.actionGen)
            safeOverlayIfCurrent(execGen, "acting", run.taskTitle, monitor = run.targetMonitor)

            for (iteration in 1..MAX_ITERATIONS) {
                if (!scope.isActive || !isExecutionCurrent(execGen)) break
                runSinglePlannerIteration(run, iteration, prefs)
                if (run.finished || run.escalatedToAgent || !run.sawAnyActionInTurn) {
                    break
                }
                delay(180)
            }

            if (execGen == executionGeneration.get()) {
                runCatching { helper.setActing(false, gen = run.actionGen) }
                if (cancelledReason == null) {
                    finishTier3Overlay(run, prefs)
                }
            }
        } catch (cancel: CancellationException) {
            if (execGen == executionGeneration.get() && cancelledReason == null) {
                cancelledReason = "cancelled"
            }
        } catch (e: Exception) {
            if (execGen == executionGeneration.get()) {
                val msg = liveText("Action skipped. Check the active window and Live settings.", "Actie overgeslagen. Controleer het actieve venster en de Live-instellingen.")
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
                        requestedTier = StreamingPlanner.normalizeServiceTier(prefs.plannerServiceTier),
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
        check(!conversation.active || conversation.state.value.sharing)
        val frame = helper.guardedSnapshot(gen = run.actionGen,
            maxWidth = 1280,
            quality = 78,
            includeWindows = true,
            monitor = run.targetMonitor,
        )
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
            sessionSummary = memory.plannerContext(budget.boundedContextSummary()),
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
        val cmd = event.command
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
                run.discardRemainingInTurn = true
                run.finalCaption = cmd.summary
                reportOperator("Finished: ${cmd.summary.take(180)}")
            }
            is LiveCommand.AskUser -> {
                run.askedQuestion = cmd.question
                pendingClarificationGoal = run.effectiveGoal
                run.finished = true
                run.discardRemainingInTurn = true
                run.commandsRun++
                run.history.add("Asked for clarification")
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
            is LiveCommand.FocusWindow -> handleFocusWindowCommand(run, cmd, frame)
            is LiveCommand.AskAgent -> {
                run.escalatedToAgent = true
                run.finished = true
                run.discardRemainingInTurn = true
                run.finalCaption = requestHandoff(cmd.prompt, run.execGen)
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
            else -> handleDirectActionCommand(run, cmd, frame, prefs)
        }
    }

    private suspend fun handleFocusWindowCommand(
        run: PlannerRunState,
        cmd: LiveCommand.FocusWindow,
        frame: HelperFrame,
    ) {
        checkExecutionCurrent(run.execGen)
        safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = frame.monitorIndex)
        run.discardRemainingInTurn = true
        val focusRes = runCatching {
            helper.guardedInput(frame, run.actionGen) { helper.focusWindow(cmd.query, gen = run.actionGen) }
        }
        if (focusRes.isSuccess) {
            run.consecutiveFocusErrors = 0
            val focused = focusRes.getOrThrow()
            val movedMonitor = focused.monitorIndex != frame.monitorIndex
            val changedActive = !focused.title.equals(frame.activeWindow, ignoreCase = true)
            run.targetMonitor = focused.monitorIndex
            lastCapturedMonitor = focused.monitorIndex
            run.sawAnyActionInTurn = true
            run.commandsRun++
            safeOverlayIfCurrent(run.execGen, "acting", run.taskTitle, monitor = focused.monitorIndex)
            if (movedMonitor || changedActive) {
                run.discardRemainingInTurn = true
                run.history.add(
                    "Focused Monitor ${focused.monitorIndex} " +
                        "(re-capturing Monitor ${focused.monitorIndex} before clicking)",
                )
            } else {
                run.history.add("Focus unchanged")
            }
            return
        }

        val errObj = focusRes.exceptionOrNull()
        if (errObj is CancellationException) throw errObj
        run.consecutiveFocusErrors++
        run.history.add("Window focus failed")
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
                    "blocked input on excluded Monitor ${frame.monitorIndex}; switching to Monitor ${nextMon.index}",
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
            is LiveCommand.TypeText -> run.lastMessageText = cmd.text
            is LiveCommand.Say -> run.lastMessageText = cmd.text
            else -> Unit
        }
        if (cmd.isInput()) {
            check(run.lastInput != (frame.hash to cmd)) { "No change after the previous input. Check the window." }
            run.lastInput = frame.hash to cmd
        }
        run.actionGen = executeSingleCommand(
            cmd = cmd,
            frame = frame,
            prefs = prefs,
            forceRisky = run.decisionRisk == ActionRisk.Irreversible && isActionCommand(cmd),
            taskTitle = run.taskTitle,
            execGen = run.execGen,
            actionGen = run.actionGen,
        )
        run.commandsRun++
        if (cmd.isInput()) {
            run.discardRemainingInTurn = true
            reportOperator("Executed ${cmd.description()}. Inspecting result.")
        }
        run.history.add(cmd.description())
    }

    private suspend fun finishTier3Overlay(run: PlannerRunState, prefs: LivePrefs) {
        if (!isExecutionCurrent(run.execGen)) return
        val question = run.askedQuestion
        val msgToRead = run.lastMessageText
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
    }

    private suspend fun executeSingleCommand(
        cmd: LiveCommand,
        frame: HelperFrame?,
        prefs: LivePrefs,
        forceRisky: Boolean,
        taskTitle: String,
        execGen: Long,
        actionGen: Long,
    ): Long {
        checkExecutionCurrent(execGen)
        var effectiveGen = actionGen
        var checked = frame
        val speed = prefs.cursorSpeed
        fun mapPoint(x: Int, y: Int): Pair<Int, Int> = frame?.toScreenPoint(x, y) ?: (x to y)
        if (cmd.isInput()) reportOperator("Next: ${cmd.description()}")
        if (cmd.requiresApproval(prefs.confirmIrreversible) || (forceRisky && prefs.confirmIrreversible)) {
            val original = frame ?: helper.guardedSnapshot(actionGen)
            helper.setActing(false, gen = actionGen)
            checkExecutionCurrent(execGen)
            val detail = when (cmd) {
                is LiveCommand.TypeText -> (if (java.util.Locale.getDefault().language == "nl") "Typ" else "Type") + "\n${cmd.text}"
                is LiveCommand.Click -> "${cmd.button} x${cmd.count} @ (${cmd.x}, ${cmd.y})\n${cmd.label}"
                is LiveCommand.Press -> cmd.description() + "\n" + cmd.label
                else -> cmd.description()
            }
            _state.update { it.copy(phase = LivePhase.Confirming, statusText = cmd.description()) }
            helper.overlayUpdate("confirm", liveText("Check Dudan Live", "Controleer Dudan Live"), monitor = original.monitorIndex)
            if (!approvals.ask(LiveApproval.Kind.Input, detail, original, confirmCountdownMs,
                    (cmd as? LiveCommand.Click)?.let { it.x to it.y })) {
                throw CancellationException("Action not approved")
            }
            checkExecutionCurrent(execGen)
            effectiveGen = actionGeneration.incrementAndGet()
            helper.setActing(true, gen = effectiveGen)
            try {
                checked = original.matchAfterApproval {
                    checkExecutionCurrent(execGen)
                    helper.guardedSnapshot(effectiveGen, monitor = original.monitorIndex)
                }
                check(checked != null) { liveText("The window changed. Action skipped.", "Het venster is gewijzigd. Actie overgeslagen.") }
            } catch (failure: Throwable) {
                runCatching { helper.setActing(false, gen = effectiveGen) }
                throw failure
            }
        }
        checkExecutionCurrent(execGen)
        _state.update { it.copy(phase = LivePhase.Acting, statusText = taskTitle) }

        suspend fun dispatch() {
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
        try {
            if (cmd.isInput()) helper.guardedInput(checked, effectiveGen) {
                checkExecutionCurrent(execGen)
                dispatch()
            } else dispatch()
            return effectiveGen
        } catch (failure: Throwable) {
            runCatching { helper.setActing(false, gen = effectiveGen) }
            throw failure
        }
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
