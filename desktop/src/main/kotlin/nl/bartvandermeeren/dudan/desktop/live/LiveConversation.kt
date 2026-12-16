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
    val sharing: Boolean = false,
    val shareCode: Int? = null,
    val preview: RecalledFrame? = null,
    val missed: Boolean = false,
    val notice: Notice? = null,
    val reply: String = "",
    val transcript: String = "",
    val receipt: String = "",
) {
    enum class Notice { Funding, Connection, Protected, ShareFirst, Routing, Handoff }
}

private val focusPrefix = Regex(
    """(?i)^dudan[,\s]+(?:open|focus|switch to|ga naar|schakel over naar)\s+([\p{L}\d]{3,30})(?=[,.\s]|$)""",
)
private val continuation = Regex("""(?i)^[,.\s]*(?:and(?: then)?|en(?: dan)?|daarna|then)\s+""")
private val approvalResponse = Regex("""(?i)(?:approve|bevestig)[,\s]+(\d(?:\s*\d){3})[.!]?""")
private val shareResponse = Regex("""(?i)(?:share screen|deel scherm)[,\s]+(\d(?:\s*\d){3})[.!]?""")
private val addressed = Regex("""(?i)^(?:(?:hey|hi|hé|hoi|hallo)[,\s]+)?clark\b""")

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
    private var replies: Job? = null
    private val recall = ScreenRecall()
    internal val visuals = LiveVisualObserver(helper, scope, recall, VisualObserverConfig(captureInitialSnapshot = true))
    private lateinit var routing: CompletableJob
    private var sequence = 0L
    private var accepted = 0L
    private var currentRisk = ActionRisk.Safe
    private val unfinished = mutableMapOf<String, Utterance>()
    private val completed = mutableSetOf<String>()

    private class Utterance(val number: Long, val approval: LiveApproval?) {
        var probe: Job? = null
        var revision = 0
        var latest = ""
        var focusUncertain = false
        var tested = ""
        var focused: String? = null
        var focusing: Job? = null
        var diverted = false
    }

    fun matches(value: LivePrefs) = prefs?.let {
        it.enabled == value.enabled && it.activationMode == value.activationMode &&
            it.chatGpt.subject == value.chatGpt.subject && it.chatGpt.hasDirectTokenSharing == value.chatGpt.hasDirectTokenSharing &&
            it.openAiApiKey == value.openAiApiKey
    } == true

    fun start(value: LivePrefs) {
        if (active || !value.enabled || !helper.isRunning) return
        val id = ++epoch
        memory.clear()
        accepted = 0L
        sequence = 0L
        currentRisk = ActionRisk.Safe
        routing = SupervisorJob(scope.coroutineContext[Job])
        prefs = value
        mutable.value = ConversationState(active = true)
        watchdog = scope.launch {
            if (value.openAiApiKey.isBlank()) return@launch stop(ConversationState.Notice.Funding)
            try {
                while (isActive && epoch == id) {
                    val unlocked = helper.isRunning && helper.isDesktopUnlocked()
                    ensureActive()
                    if (!unlocked) return@launch stop(ConversationState.Notice.Protected)
                    state.value.preview?.let { if (!recall.contains(it)) dismissPreview() }
                    if (client == null) {
                        val speech = factory(value.openAiApiKey.trim()) { event ->
                            val current = generation
                            scope.launch {
                                if (id == epoch && (current == generation || event is SpeechEvent.Error || event == SpeechEvent.Ready)) {
                                    receive(event)
                                }
                            }
                        }
                        client = speech
                        speech.start()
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

    private fun receive(event: SpeechEvent) {
        when (event) {
            SpeechEvent.Ready -> mutable.update { it.copy(connected = true, shareCode = codes.nextInt(9000) + 1000) }
            is SpeechEvent.Partial -> speech(
                event.text, false, event.itemId, event.stableClause, event.turnSeq, event.revision, event.stableText,
            )
            is SpeechEvent.Final -> speech(event.text, true, event.itemId, order = event.turnSeq)
            is SpeechEvent.Error -> stop(ConversationState.Notice.Connection)
        }
    }

    fun invalidatePending() {
        client?.discardPending()
        visuals.invalidateActions()
        generation++
        routing.cancelChildren()
        unfinished.clear()
        approvals.invalidate()
        memory.invalidate()
        mutable.update { it.copy(transcript = "") }
    }

    private fun launchRoute(block: suspend CoroutineScope.() -> Unit) = scope.launch(routing) {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            ensureActive()
            notice(ConversationState.Notice.Routing)
        }
    }

    internal fun speech(
        raw: String, final: Boolean, id: String = "", clause: String = "",
        order: Long = 0L, revision: Int = 0, stable: String = raw,
    ) {
        if (!state.value.connected || id in completed) return
        val text = raw.trim()
        if (text.isEmpty()) {
            mutable.update { it.copy(transcript = "") }
            // A capture reset has no item id. Its probes must never affect later work.
            if (id.isEmpty()) {
                unfinished.values.forEach { it.probe?.cancel(); it.focusing?.cancel() }
                unfinished.clear()
            } else unfinished.remove(id)?.let { it.probe?.cancel(); it.focusing?.cancel() }
            return
        }
        val turn = unfinished.getOrPut(id) {
            val number = if (order > 0) order else sequence + 1
            sequence = maxOf(sequence, number)
            Utterance(number, approvals.pending.value)
        }
        if (revision > 0 && revision <= turn.revision) return
        turn.revision = revision
        turn.latest = text
        if (turn.number >= sequence) mutable.update { it.copy(transcript = text.takeLast(600), notice = null, missed = false) }
        if (!final) {
            probe(turn, stable.trim(), clause)
            return
        }
        unfinished.remove(id)
        if (id.isNotBlank()) completed.add(id)
        turn.probe?.cancel()
        if (text.length > 2000) return notice(ConversationState.Notice.Routing)
        if (turn.number < accepted) return
        shareResponse.matchEntire(text)?.let {
            if (state.value.shareCode == it.groupValues[1].filter(Char::isDigit).toInt()) share()
            return
        }
        approvalResponse.matchEntire(text)?.let {
            val approval = turn.approval
            if (approval != null && approvals.pending.value === approval &&
                approval.code == it.groupValues[1].filter(Char::isDigit).toInt()) {
                approvals.respond(approval.id, true)
            }
            return
        }
        launchRoute {
            turn.focusing?.join()
            if (turn.number < accepted || turn.focusUncertain) return@launchRoute
            val remaining = turn.focused?.let { app ->
                val match = focusPrefix.find(text)
                if (match?.groupValues?.get(1).equals(app, true)) {
                    text.drop(match!!.value.length).replaceFirst(continuation, "").trim(' ', '.', ',')
                } else null
            } ?: text
            if (remaining.isBlank()) return@launchRoute
            val decision = decide(remaining, partial = false)
            ensureActive()
            if (turn.number < accepted) return@launchRoute
            apply(turn, remaining, decision)
        }
    }

    private suspend fun decide(text: String, partial: Boolean) = gate.evaluate(
        DecisionInput(
            text, recentActions = memory.recent(), acting = acting(), alwaysOn = true,
            conversation = ConversationContext(
                memory.context(), partial, approvals.pending.value != null,
                if (partial || !addressed.containsMatchIn(text)) emptyList()
                else handoff?.assignments().orEmpty().takeLast(8).map { it.id to it.title },
            ),
        ), checkNotNull(prefs),
    )

    private fun probe(turn: Utterance, text: String, clause: String) {
        if (turn.number < accepted || turn.diverted || turn.focusing != null || !state.value.sharing) return
        val prefix = focusPrefix.find(text)
        if (!acting() && prefix != null && continuation.containsMatchIn(text.drop(prefix.value.length)) &&
            clause.isNotBlank() && clause.startsWith(prefix.value, ignoreCase = true)) {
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
                    window.hwnd == 0L || !focusPrefix.find(turn.latest)?.groupValues?.get(1).equals(app, true)) return@launchRoute
                accepted = turn.number
                turn.focusUncertain = true
                focus(window, query)
                ensureActive()
                turn.focusUncertain = false
                turn.focused = app
                memory.operator("Focused $app. Do not repeat.")
                reply(liveText("Switched to $app", "Naar $app geschakeld"))
            }
            return
        }
        // Throttle probes, but never block the recognizer or the running operator.
        if (!acting() || turn.probe?.isActive == true || text.length < 6 ||
            (text.length - turn.tested.length < 12 && clause.isBlank()) || turn.tested == text) return
        turn.tested = text
        turn.probe = launchRoute {
            val result = decide(text.take(2000), partial = true)
            ensureActive()
            if (!turn.latest.startsWith(text, ignoreCase = true)) return@launchRoute
            if (turn.number >= accepted && acting() &&
                result.intent in listOf(ConversationIntent.Correct, ConversationIntent.Cancel)) {
                accepted = turn.number
                turn.diverted = true
                release()
            }
        }
    }

    private fun apply(turn: Utterance, text: String, decision: DecisionOutput) {
        when (val intent = decision.intent) {
            null -> notice(ConversationState.Notice.Routing)
            ConversationIntent.Ignore -> Unit
            ConversationIntent.End -> stop()
            ConversationIntent.Hide -> stopSharing()
            ConversationIntent.Decline -> turn.approval?.let { approvals.respond(it.id, false) }
            ConversationIntent.Cancel -> {
                accepted = turn.number
                currentRisk = ActionRisk.Safe
                replies?.cancel()
                memory.steer("cancel", "")
                release()
                reply(liveText("Task stopped. Still listening.", "Taak gestopt. Ik luister nog."))
            }
            ConversationIntent.Question -> {
                val seconds = Regex("""(?i)\b(\d{1,3})\s*(?:seconds? ago|seconden geleden)\b""")
                    .find(text)?.groupValues?.get(1)?.toInt()
                val earlier = seconds?.let { recalled(it) }
                if (seconds != null && earlier == null) mutable.update { it.copy(missed = true) }
                else explain(text, earlier)
            }
            ConversationIntent.Assign, ConversationIntent.FollowUp, ConversationIntent.Both -> {
                if (!addressed.containsMatchIn(text)) return notice(ConversationState.Notice.Handoff)
                val split = splitAssignment(text)
                if ((intent == ConversationIntent.Both) != (split != null)) return notice(ConversationState.Notice.Handoff)
                assign(split?.first ?: text, decision.assignmentId, intent == ConversationIntent.FollowUp)
                if (split != null) desktop(turn, split.second, decision.copy(intent = ConversationIntent.Start))
            }
            else -> desktop(turn, text, decision)
        }
    }

    private fun assign(brief: String, assignmentId: String?, followUp: Boolean) {
        val delivery = handoff ?: return notice(ConversationState.Notice.Handoff)
        val session = epoch
        val request = LiveAssignmentRequest(java.util.UUID.randomUUID().toString(), brief, followUp, assignmentId)
        fun show(receipt: LiveReceipt) {
            if (session == epoch) mutable.update { it.copy(receipt = receipt.caption()) }
        }
        show(delivery.submit(request) { receipt -> scope.launch { show(receipt) } })
    }

    private fun desktop(turn: Utterance, text: String, decision: DecisionOutput) {
        if (!state.value.sharing) return notice(ConversationState.Notice.ShareFirst)
        val correction = decision.intent == ConversationIntent.Correct
        visuals.invalidateActions("steering")
        val goal = memory.steer(if (correction) "correct" else "start", text) ?: return
        accepted = turn.number
        replies?.cancel()
        memory.add("user", "\n$text")
        approvals.invalidate()
        currentRisk = when {
            correction && currentRisk == ActionRisk.Irreversible -> currentRisk
            CommandDslParser.isRiskyLabel(text) -> ActionRisk.Irreversible
            else -> decision.risk
        }
        execute(goal.instruction, decision.copy(risk = currentRisk))
    }

    fun reply(text: String) { mutable.update { it.copy(reply = text.take(1200)) } }
    fun notice(value: ConversationState.Notice) { mutable.update { it.copy(notice = value) } }
    fun dismissNotice() { mutable.update { it.copy(notice = null) } }

    fun share() {
        if (!state.value.connected || state.value.sharing) return
        invalidatePending()
        mutable.update { it.copy(sharing = true, preview = null, notice = null, shareCode = null) }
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
        visuals.stopNow()
        recall.clear()
        mutable.update { it.copy(sharing = false, preview = null, missed = false, notice = null,
            shareCode = codes.nextInt(9000) + 1000, reply = "") }
        invalidatePending()
        release()
        currentRisk = ActionRisk.Safe
        memory.clear()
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
        explain(liveText("What was shown here?", "Wat was hier te zien?"), frame)
        dismissPreview()
    }

    private fun explain(question: String, frame: RecalledFrame?) {
        replies?.cancel()
        replies = launchRoute {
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
        epoch++
        watchdog?.cancel()
        visuals.stopNow()
        invalidatePending()
        routing.cancel()
        completed.clear()
        mutable.value = ConversationState(notice = notice)
        release()
        runCatching { client?.close() }
        client = null
        prefs = null
        recall.clear()
        memory.clear()
    }
}

internal fun LiveReceipt.caption() = when (status) {
    LiveStatus.Queued -> liveText("Queued for Clark", "In de wachtrij voor Clark")
    LiveStatus.Accepted -> liveText("Clark accepted the task", "Clark heeft de taak aangenomen")
    LiveStatus.Ambiguous -> liveText("Which Clark task do you mean?", "Welke taak van Clark bedoel je?")
    LiveStatus.Uncertain -> liveText("Check the chat before asking again.", "Controleer eerst de chat voor je het opnieuw vraagt.")
    LiveStatus.Unavailable -> liveText("Clark is unavailable.", "Clark is niet beschikbaar.")
}
