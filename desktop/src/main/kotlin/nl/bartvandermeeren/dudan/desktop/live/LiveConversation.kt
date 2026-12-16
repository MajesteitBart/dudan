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
    private val focus: suspend (String) -> Unit,
    private val answer: suspend (String, String?) -> String,
    private val assignments: () -> List<Pair<String, String>> = { emptyList() },
    private val assign: (String, String?, Boolean) -> Unit = { _, _, _ -> },
) {
    private val mutable = MutableStateFlow(ConversationState())
    val state = mutable.asStateFlow()
    val active get() = state.value.active
    private var epoch = 0L
    @Volatile private var generation = 0L
    private var prefs: LivePrefs? = null
    private var client: RealtimeSpeech? = null
    private var watchdog: Job? = null
    private var sharing: Job? = null
    private var replies: Job? = null
    private val recall = ScreenRecall()
    private var routing = SupervisorJob(scope.coroutineContext[Job])
    private var sequence = 0L
    private var accepted = 0L
    private val unfinished = mutableMapOf<String, Utterance>()
    private val completed = mutableSetOf<String>()

    private class Utterance(val number: Long, val approval: LiveApproval?) {
        var probe: Job? = null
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
        prefs = value
        mutable.value = ConversationState(active = true)
        watchdog = scope.launch {
            if (value.openAiApiKey.isBlank()) return@launch stop(ConversationState.Notice.Funding)
            try {
                while (isActive && epoch == id) {
                    if (!helper.isRunning) return@launch stop(ConversationState.Notice.Protected)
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
            SpeechEvent.Ready -> mutable.update { it.copy(connected = true) }
            is SpeechEvent.Partial -> speech(event.text, final = false)
            is SpeechEvent.Final -> speech(event.text, final = true)
            is SpeechEvent.Error -> stop(ConversationState.Notice.Connection)
        }
    }

    fun invalidatePending() {
        client?.discardPending()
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

    internal fun speech(raw: String, final: Boolean, id: String = "", clause: String = "") {
        if (!state.value.connected || id in completed) return
        val text = raw.trim()
        mutable.update { it.copy(transcript = text.takeLast(600), notice = null) }
        if (text.isEmpty()) {
            unfinished.remove(id)?.probe?.cancel()
            return
        }
        val turn = unfinished.getOrPut(id) { Utterance(++sequence, approvals.pending.value) }
        if (!final) {
            probe(turn, text, clause)
            return
        }
        unfinished.remove(id)
        if (id.isNotBlank()) completed.add(id)
        turn.probe?.cancel()
        if (text.length > 2000) return notice(ConversationState.Notice.Routing)
        val approval = turn.approval
        if (approval != null && approvals.pending.value === approval &&
            Regex("""(?i)(?:approve|bevestig)\s+${approval.code}[.!]?""").matches(text)) {
            approvals.respond(approval.id, true)
            return
        }
        launchRoute {
            turn.focusing?.join()
            if (turn.number < accepted) return@launchRoute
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
            conversation = ConversationContext(memory.context(), partial, approvals.pending.value != null, assignments()),
        ), checkNotNull(prefs),
    )

    private fun probe(turn: Utterance, text: String, clause: String) {
        if (turn.number < accepted || turn.diverted || turn.focusing != null || !state.value.sharing) return
        val prefix = focusPrefix.find(text)
        if (!acting() && prefix != null && continuation.containsMatchIn(text.drop(prefix.value.length)) &&
            clause.isNotBlank() && clause.startsWith(prefix.value, ignoreCase = true)) {
            val app = prefix.groupValues[1]
            turn.focusing = launchRoute {
                val window = helper.listWindows().singleOrNull {
                    it.process.substringBeforeLast('.').equals(app, true) || it.title.equals(app, true)
                } ?: return@launchRoute
                ensureActive()
                if (acting() || turn.number < accepted || !state.value.sharing || window.focused) return@launchRoute
                accepted = turn.number
                turn.focused = app
                focus(window.process.ifBlank { window.title })
                ensureActive()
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
                memory.steer("cancel", "")
                release()
                reply(liveText("Task stopped. Still listening.", "Taak gestopt. Ik luister nog."))
            }
            ConversationIntent.Question -> {
                val seconds = Regex("""(?i)\b(\d{1,3})\s*(?:seconds? ago|seconden geleden)\b""")
                    .find(text)?.groupValues?.get(1)?.toInt()
                val image = if (state.value.sharing) recall.at(seconds ?: 0) else null
                if (seconds != null && image == null) mutable.update { it.copy(missed = true) }
                else explain(text, image)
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

    private fun desktop(turn: Utterance, text: String, decision: DecisionOutput) {
        if (!state.value.sharing) return notice(ConversationState.Notice.ShareFirst)
        val correction = decision.intent == ConversationIntent.Correct
        val goal = memory.steer(if (correction) "correct" else "start", text) ?: return
        accepted = turn.number
        memory.add("user", "\n$text")
        approvals.invalidate()
        execute(goal.instruction, decision)
    }

    fun reply(text: String) { mutable.update { it.copy(reply = text.take(1200)) } }
    fun notice(value: ConversationState.Notice) { mutable.update { it.copy(notice = value) } }
    fun dismissNotice() { mutable.update { it.copy(notice = null) } }

    fun share() {
        if (!state.value.connected || state.value.sharing) return
        invalidatePending()
        mutable.update { it.copy(sharing = true, preview = null, notice = null) }
        sharing = scope.launch {
            while (isActive && state.value.sharing) {
                val jpeg = runCatching {
                    Base64.getDecoder().decode(helper.snapshot(1024, 72, false).jpegB64)
                }.getOrNull()
                ensureActive()
                recall.changed(jpeg ?: byteArrayOf())
                delay(1000)
            }
        }
    }

    fun stopSharing() {
        if (!state.value.sharing) return
        sharing?.cancel()
        recall.clear()
        mutable.update { it.copy(sharing = false, preview = null, missed = false, notice = null) }
        invalidatePending()
        release()
        memory.clear()
    }

    fun preview(secondsAgo: Int) {
        val frame = recall.at(secondsAgo)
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
            val response = answer(question, frame?.let { Base64.getEncoder().encodeToString(it.jpeg) })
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
        sharing?.cancel()
        invalidatePending()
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
