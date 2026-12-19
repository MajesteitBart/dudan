package nl.bartvandermeeren.dudan.desktop.live

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import nl.bartvandermeeren.dudan.chat.BackgroundStatus
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.data.UploadClient
import nl.bartvandermeeren.dudan.desktop.ChatWork
import nl.bartvandermeeren.dudan.desktop.WorkState
import nl.bartvandermeeren.dudan.desktop.liveWork
import nl.bartvandermeeren.dudan.desktop.liveText

enum class LiveAssignmentState {
    Active,
    Completed,
    Paused,
    NeedsApproval,
    NotSent,
    Uncertain,
}

/** The id is also the normal Booper chat id. The title intentionally excludes any supplied context. */
data class LiveAssignment(
    val id: String,
    val title: String,
    val status: LiveAssignmentState = LiveAssignmentState.Active,
    val summary: String = "",
    val latestReply: String = "",
)

/** One confirmed clause and, optionally, a fact the user permitted Clark to see. Never pass session history. */
data class LiveAssignmentRequest(
    val requestId: String,
    val brief: String,
    val followUp: Boolean = false,
    val assignmentId: String? = null,
    val context: String? = null,
    val pause: Boolean = false,
    val screen: ClarkScreen? = null,
)

enum class LiveStatus { Queued, Accepted, Uncertain, Ambiguous, Unavailable, MissingScreen, StopRequested, NotSent }
data class LiveReceipt(val status: LiveStatus, val assignmentId: String? = null)

enum class LiveClarkNotificationKind {
    Accepted,
    Reply,
    ApprovalNeeded,
    Paused,
    Error,
}

data class LiveClarkNotification(
    val id: String,
    val assignmentId: String,
    val sessionId: String,
    val title: String,
    val kind: LiveClarkNotificationKind,
    val previewText: String,
    val timestampMs: Long,
)

private val EmptyClarkNotifications: StateFlow<List<LiveClarkNotification>> =
    MutableStateFlow<List<LiveClarkNotification>>(emptyList()).asStateFlow()

interface LiveHandoff {
    fun assignments(): List<LiveAssignment>

    /** A recent unsent brief can disambiguate a follow-up, but is never a chat to open. */
    fun routingAssignments(): List<LiveAssignment> = assignments()

    /**
     * Nonblocking. Reuse the same requestId for the same decision. Only the original submission
     * receives a callback, on the chat dispatcher. Accepted means Booper supplied a run id.
     */
    fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit = {}): LiveReceipt

    /** Ask Clark to suspend this assignment. A receipt acknowledges delivery, not completion. */
    fun pause(assignmentId: String): LiveReceipt = submit(
        LiveAssignmentRequest(
            requestId = UUID.randomUUID().toString(),
            brief = liveText(
                "Pause this assignment, including its delegated work and independent review. Leave other assignments running. Confirm what you paused.",
                "Pauzeer deze opdracht, ook het uitbestede werk en de onafhankelijke controle. Laat andere opdrachten doorgaan. Bevestig wat je hebt gepauzeerd.",
            ),
            followUp = true, assignmentId = assignmentId, pause = true,
        ),
    )

    /** Discreet stream of distinct Clark notifications; finishing jobs never overwrite each other. */
    val notifications: StateFlow<List<LiveClarkNotification>> get() = EmptyClarkNotifications

    fun dismissNotification(id: String) {}

    /** Bring an existing answer to the bar without starting a turn or changing the focused app. */
    fun showLatest(assignmentId: String): Boolean = false
}

internal const val LIVE_CONTEXT_HEADER = "[Context from user's screen at handoff]"
private const val MAX_BRIEF_CHARS = 4096
private const val MAX_CONTEXT_CHARS = 2048
private const val MAX_PREVIEW_CHARS = 200
private const val MAX_NOTIFICATIONS = 50
private val DATA_IMAGE_PATTERN = Regex("""data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=_-]+""")
private val EXCESS_BLANK_LINES = Regex("""\n{3,}""")

internal fun sanitizeLiveContext(context: String?): String {
    val raw = context?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    val cleaned = raw
        .replace("\r\n", "\n")
        .replace(DATA_IMAGE_PATTERN, "")
        .replace(EXCESS_BLANK_LINES, "\n\n")
        .trim()
    if (cleaned.isEmpty()) return ""
    return cleaned.take(MAX_CONTEXT_CHARS).trimEnd()
}

internal fun formatLiveAssignmentInput(brief: String, context: String?): String {
    val cleanBrief = brief.trim()
    val cleanContext = sanitizeLiveContext(context)
    if (cleanContext.isEmpty()) return cleanBrief
    return "$cleanBrief\n\n$LIVE_CONTEXT_HEADER\n$cleanContext"
}

private fun concisePreview(text: String, maxChars: Int = MAX_PREVIEW_CHARS): String {
    val singleLine = text.replace(Regex("""\s+"""), " ").trim()
    if (singleLine.length <= maxChars) return singleLine
    return singleLine.take(maxChars - 1).trimEnd() + "…"
}

/** Owns routing independently of the visible app, chat, draft and currently running desktop command. */
internal class LiveHandoffBinding(
    private val engine: ChatEngine,
    private val scope: CoroutineScope,
    private val egress: EgressGate = EgressGate(),
    private val destination: () -> String? = { null },
    private val uploaderFor: (String) -> UploadClient? = { null },
    private val currentAccount: () -> String?,
) : LiveHandoff {
    private class Target(val account: String, val title: String) {
        val thread = ChatEngine.LiveThread()
        var tail: Job? = null
        var uncertain = false
        var paused = false
        var sessionCreated = false
        var generation = 0
        var cancelWait = CompletableDeferred<Unit>()
        var submissionSeq = 0
        var completedSeq = 0
        var status: LiveAssignmentState = LiveAssignmentState.Active
        var summary: String = ""
        var latestReply: String = ""

        fun snapshot() = LiveAssignment(
            id = thread.id,
            title = title,
            status = status,
            summary = summary,
            latestReply = latestReply,
        )
    }

    private val targets = linkedMapOf<String, Target>()
    private var lastUnsent: Pair<String, LiveAssignment>? = null
    private val receipts = mutableMapOf<String, LiveReceipt>()
    private val emittedNotificationIds = mutableSetOf<String>()
    private val _notifications = MutableStateFlow<List<LiveClarkNotification>>(emptyList())
    override val notifications: StateFlow<List<LiveClarkNotification>> = _notifications.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.completedTurnEvents.collect(::onTurnCompleted)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.failedTurnEvents.collect(::onTurnFailed)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.backgroundResults.collect(::onBackgroundArrival)
        }
        scope.launch {
            engine.liveWork().collect(::onWorkUpdated)
        }
    }

    @Synchronized
    override fun assignments(): List<LiveAssignment> {
        val account = currentAccount() ?: return emptyList()
        return targets.values.filter { it.account == account }.map { it.snapshot() }
    }

    @Synchronized
    override fun routingAssignments(): List<LiveAssignment> =
        assignments() + listOfNotNull(lastUnsent?.takeIf { it.first == currentAccount() }?.second)

    @Synchronized
    override fun dismissNotification(id: String) {
        _notifications.value = _notifications.value.filterNot { it.id == id }
    }

    @Synchronized
    override fun showLatest(assignmentId: String): Boolean {
        val target = targets[assignmentId]?.takeIf { it.account == currentAccount() } ?: return false
        val id = target.thread.id
        val approval = target.status == LiveAssignmentState.NeedsApproval
        val text = when {
            target.uncertain -> LiveReceipt(LiveStatus.Uncertain).caption()
            approval -> target.summary
            target.latestReply.isNotBlank() -> concisePreview(target.latestReply)
            else -> liveText("No reply yet.", "Nog geen antwoord.")
        }
        val note = LiveClarkNotification(
            "latest:$id:" + UUID.randomUUID(), id, id, target.title,
            if (approval) LiveClarkNotificationKind.ApprovalNeeded else LiveClarkNotificationKind.Reply,
            text, System.currentTimeMillis(),
        )
        val remaining = _notifications.value.filterNot {
            it.sessionId == id && (it.id.startsWith("latest:") || it.previewText == text)
        }
        _notifications.value = listOf(note) + remaining.takeLast(MAX_NOTIFICATIONS - 1)
        return true
    }

    @Synchronized
    fun reset() {
        targets.values.forEach { it.generation++ }
        targets.clear()
        lastUnsent = null
        // A delayed duplicate decision must not turn into a new assignment on another account.
        // Keep only the opaque request IDs, without old thread IDs, titles or delivery details.
        receipts.replaceAll { _, _ -> LiveReceipt(LiveStatus.Unavailable) }
        emittedNotificationIds.clear()
        _notifications.value = emptyList()
    }

    @Synchronized
    fun forget(id: String) {
        if (lastUnsent?.second?.id == id) lastUnsent = null
        targets.remove(id)?.let { it.generation++ }
        _notifications.value = _notifications.value.filterNot { it.sessionId == id }
    }

    @Synchronized
    private fun current(target: Target, expectedGeneration: Int? = null): Boolean =
        targets[target.thread.id] === target &&
            !target.uncertain &&
            target.account == currentAccount() &&
            (expectedGeneration == null || target.generation == expectedGeneration)

    private fun emitNotificationLocked(notification: LiveClarkNotification) {
        if (!emittedNotificationIds.add(notification.id)) return
        _notifications.value = (_notifications.value + notification).takeLast(MAX_NOTIFICATIONS)
    }

    @Synchronized
    override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
        val refused = LiveReceipt(LiveStatus.Unavailable)
        val account = currentAccount() ?: return refused
        if (request.pause && (!request.followUp || request.assignmentId == null)) return refused
        if (!scope.isActive || request.requestId.isBlank() || request.brief.isBlank() ||
            request.brief.length > MAX_BRIEF_CHARS || request.context.orEmpty().length > MAX_CONTEXT_CHARS) return refused
        receipts[request.requestId]?.let { receipt ->
            return receipt.takeIf { targets[it.assignmentId]?.account == account } ?: refused
        }
        val unsent = lastUnsent?.takeIf { it.first == account }?.second
        if (request.followUp && unsent != null && (request.assignmentId == null || request.assignmentId == unsent.id)) {
            return LiveReceipt(LiveStatus.NotSent)
        }
        val screen = request.screen
        val uploader = if (screen == null) null else uploaderFor(account)?.takeIf { screen.shared() }
            ?: return LiveReceipt(LiveStatus.MissingScreen)
        val accountTargets = targets.values.filter { it.account == account }
        val target = when {
            !request.followUp -> {
                if (request.assignmentId != null) return refused
                Target(account, request.brief.trim().lineSequence().first().take(96)).also { targets[it.thread.id] = it }
            }
            request.assignmentId != null -> targets[request.assignmentId]?.takeIf { it.account == account } ?: return refused
            accountTargets.isEmpty() -> return refused
            accountTargets.size == 1 -> accountTargets.single()
            else -> return LiveReceipt(LiveStatus.Ambiguous)
        }
        if (!current(target)) return refused
        val id = target.thread.id
        // Wake a refinement waiting for the current run. An in-flight admission
        // must still settle before we decide whether it is safe to steer or stop.
        if (request.pause) {
            target.cancelWait.complete(Unit)
            target.cancelWait = CompletableDeferred()
        }
        val cancelWait = target.cancelWait
        val myGeneration = target.generation
        val mySeq = ++target.submissionSeq
        val queued = LiveReceipt(LiveStatus.Queued, id)
        receipts[request.requestId] = queued
        val previous = target.tail
        target.tail = scope.launch {
            yield() // Even an immediate dispatcher must return the local id before starting I/O.
            previous?.join()
            // A second utterance can be queued before Booper admits the first. Only the
            // preceding receipt tells us whether this thread already exists.
            fun valid() = synchronized(this@LiveHandoffBinding) {
                current(target, myGeneration) && (!request.followUp || !cancelWait.isCompleted) &&
                    screen?.shared?.invoke() != false
            }
            val createSession = synchronized(this@LiveHandoffBinding) { !target.sessionCreated }
            val text = formatLiveAssignmentInput(request.brief, request.context)
            suspend fun deliver(): ChatEngine.LiveDelivery {
                if (!valid()) return ChatEngine.LiveDelivery.Unavailable
                val source = try {
                    screen?.source(::valid)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    return ChatEngine.LiveDelivery.Unavailable
                }
                if (!valid()) return ChatEngine.LiveDelivery.Unavailable
                return egress.handoff(destination(), text, source?.image) {
                    suspend fun admit(input: String) = engine.handoffLive(
                        thread = target.thread,
                        create = createSession,
                        account = account,
                        requestId = request.requestId,
                        text = input,
                        allowResume = target.paused && !request.pause,
                        stopIfUnsteerable = request.pause,
                        cancelWait = cancelWait,
                    ) { valid() }
                    if (source == null) admit(text) else source.deliver(requireNotNull(uploader), text, ::admit)
                }
            }
            val delivery = try {
                deliver()
            } catch (_: HelperCaptureBlockedException) {
                ChatEngine.LiveDelivery.Unavailable
            }
            val status = when (delivery) {
                ChatEngine.LiveDelivery.StopRequested -> LiveStatus.StopRequested
                ChatEngine.LiveDelivery.Accepted -> LiveStatus.Accepted
                ChatEngine.LiveDelivery.Uncertain -> LiveStatus.Uncertain
                ChatEngine.LiveDelivery.Unavailable -> when {
                    request.followUp && target.status == LiveAssignmentState.NotSent && currentAccount() == account -> LiveStatus.NotSent
                    screen != null -> LiveStatus.MissingScreen
                    else -> LiveStatus.Unavailable
                }
            }
            val receipt = LiveReceipt(status, id)
            synchronized(this@LiveHandoffBinding) {
                if (receipts[request.requestId] == queued) receipts[request.requestId] = receipt
                when (status) {
                    LiveStatus.Accepted, LiveStatus.StopRequested -> {
                        target.sessionCreated = true
                        if (target.account == currentAccount() && targets[id] === target) {
                            if (!request.followUp && lastUnsent?.first == account) lastUnsent = null
                            target.paused = request.pause
                            if (request.pause) {
                                if (status == LiveStatus.StopRequested || target.status != LiveAssignmentState.NeedsApproval) {
                                    target.status = LiveAssignmentState.Paused
                                }
                            } else if (target.completedSeq < mySeq && !target.uncertain &&
                                target.status != LiveAssignmentState.NeedsApproval) {
                                target.status = LiveAssignmentState.Active
                            }
                            emitNotificationLocked(
                                LiveClarkNotification(
                                    id = "accepted:$id:${request.requestId}",
                                    assignmentId = id,
                                    sessionId = id,
                                    title = target.title,
                                    kind = if (request.pause) LiveClarkNotificationKind.Paused else LiveClarkNotificationKind.Accepted,
                                    previewText = if (status == LiveStatus.StopRequested) {
                                        receipt.caption() + " · " + target.title
                                    } else if (request.pause) {
                                        liveText("Pause requested", "Pauze aangevraagd") + " · " + target.title
                                    } else if (request.followUp) {
                                        liveText("Follow-up sent", "Vervolgvraag verstuurd") + " · " + target.title
                                    } else {
                                        liveText("Accepted", "Geaccepteerd") + " · " + target.title
                                    },
                                    timestampMs = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    LiveStatus.Uncertain -> {
                        target.uncertain = true
                        target.status = LiveAssignmentState.Uncertain
                        target.summary = "Check the chat before asking again."
                        if (target.account == currentAccount() && targets[id] === target) {
                            emitNotificationLocked(
                                LiveClarkNotification(
                                    id = "uncertain:$id:${request.requestId}",
                                    assignmentId = id,
                                    sessionId = id,
                                    title = target.title,
                                    kind = LiveClarkNotificationKind.Error,
                                    previewText = liveText("Check the chat before asking again.", "Controleer de chat voordat je het opnieuw vraagt."),
                                    timestampMs = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    LiveStatus.Unavailable, LiveStatus.MissingScreen -> {
                        if (request.pause && valid()) {
                            emitNotificationLocked(LiveClarkNotification(
                                "pause-failed:$id:${request.requestId}", id, id, target.title,
                                LiveClarkNotificationKind.Error,
                                liveText("Couldn’t ask Clark to pause.", "Kon Clark niet vragen om te pauzeren."),
                                System.currentTimeMillis(),
                            ))
                        } else if (!request.followUp && !target.paused && !target.sessionCreated) {
                            // Keep no pixels, drafts or retryable payload. The model can identify
                            // the missing thread and ask for a new, complete instruction.
                            if (current(target, myGeneration)) {
                                target.status = LiveAssignmentState.NotSent
                                lastUnsent = account to LiveAssignment(id, target.title, target.status)
                            }
                            targets.remove(id)
                        } else if (request.followUp && !target.paused && !target.uncertain && target.latestReply.isNotBlank()) {
                            target.status = LiveAssignmentState.Completed
                        }
                    }
                    else -> Unit
                }
            }
            onReceipt(receipt)
        }
        return queued
    }

    @Synchronized
    private fun onTurnCompleted(completed: ChatEngine.CompletedTurn) {
        val account = currentAccount() ?: return
        val target = targets[completed.sessionId] ?: return
        if (target.account != account) return
        val replyText = completed.text.trim().ifBlank {
            completed.files.takeIf { it.isNotEmpty() }?.let { "Shared ${it.joinToString(", ")}" }.orEmpty()
        }
        if (replyText.isBlank()) return
        target.completedSeq = target.submissionSeq
        target.latestReply = replyText
        target.summary = concisePreview(replyText)
        if (!target.paused && !target.uncertain) {
            target.status = LiveAssignmentState.Completed
        }
        val runKey = completed.runId?.takeIf { it.isNotBlank() } ?: completed.messageId
        emitNotificationLocked(
            LiveClarkNotification(
                id = "reply:${completed.sessionId}:$runKey",
                assignmentId = target.thread.id,
                sessionId = completed.sessionId,
                title = target.title,
                kind = LiveClarkNotificationKind.Reply,
                previewText = concisePreview(replyText),
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    @Synchronized
    private fun onTurnFailed(failed: ChatEngine.FailedTurn) {
        val account = currentAccount() ?: return
        val target = targets[failed.sessionId] ?: return
        if (target.account != account) return
        target.completedSeq = target.submissionSeq
        target.summary = concisePreview(failed.error)
        if (!target.uncertain) {
            target.status = LiveAssignmentState.Uncertain
        }
        val runKey = failed.runId?.takeIf { it.isNotBlank() } ?: failed.messageId
        emitNotificationLocked(
            LiveClarkNotification(
                id = "error:${failed.sessionId}:$runKey",
                assignmentId = target.thread.id,
                sessionId = failed.sessionId,
                title = target.title,
                kind = LiveClarkNotificationKind.Error,
                previewText = concisePreview(failed.error),
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    @Synchronized
    private fun onBackgroundArrival(arrival: ChatEngine.BackgroundArrival) {
        val account = currentAccount() ?: return
        val target = targets[arrival.sessionId] ?: return
        if (target.account != account) return
        val text = arrival.result.summary.trim().ifBlank { "Background result received" }
        val isFailure = arrival.result.status == BackgroundStatus.Failed
        target.latestReply = text
        target.summary = concisePreview(text)
        if (!target.paused && !target.uncertain && target.status != LiveAssignmentState.NeedsApproval &&
            !engine.activity.value.containsKey(arrival.sessionId)) {
            target.status = if (isFailure) LiveAssignmentState.Uncertain else LiveAssignmentState.Completed
        }
        emitNotificationLocked(
            LiveClarkNotification(
                id = "background:${arrival.sessionId}:${arrival.key}",
                assignmentId = target.thread.id,
                sessionId = arrival.sessionId,
                title = target.title,
                kind = if (isFailure) LiveClarkNotificationKind.Error else LiveClarkNotificationKind.Reply,
                previewText = concisePreview(text),
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun onWorkUpdated(workMap: Map<String, ChatWork>) {
        val trackedIds = synchronized(this) { targets.keys.toSet() }
        if (trackedIds.isEmpty()) return
        val snapshots = workMap
            .filterKeys { it in trackedIds }
            .mapValues { (sessionId, work) ->
                val approval = if (work.state == WorkState.Approval) {
                    engine.conversation(sessionId).value.messages.lastOrNull()?.approval
                } else null
                work to approval
            }
        synchronized(this) {
            val account = currentAccount() ?: return
            for ((sessionId, target) in targets) {
                if (target.account != account || target.uncertain) continue
                val pair = snapshots[sessionId]
                if (pair == null) {
                    if (target.status == LiveAssignmentState.NeedsApproval) {
                        target.status = when {
                            target.paused -> LiveAssignmentState.Paused
                            target.latestReply.isNotBlank() -> LiveAssignmentState.Completed
                            else -> LiveAssignmentState.Active
                        }
                    }
                    continue
                }
                val (work, approval) = pair
                when (work.state) {
                    WorkState.Approval -> {
                        val approvalKey = approval?.requestId?.takeIf { it.isNotBlank() }
                            ?: work.request?.takeIf { it.isNotBlank() }
                            ?: "${approval?.runId.orEmpty()}:${approval?.command.orEmpty()}"
                        val preview = approval?.description?.takeIf { it.isNotBlank() }
                            ?: approval?.command?.takeIf { it.isNotBlank() }
                            ?: liveText("Approval needed", "Goedkeuring nodig")
                        target.status = LiveAssignmentState.NeedsApproval
                        target.summary = concisePreview(preview)
                        emitNotificationLocked(
                            LiveClarkNotification(
                                id = "approval:$sessionId:$approvalKey",
                                assignmentId = target.thread.id,
                                sessionId = sessionId,
                                title = target.title,
                                kind = LiveClarkNotificationKind.ApprovalNeeded,
                                previewText = concisePreview(preview),
                                timestampMs = System.currentTimeMillis(),
                            ),
                        )
                    }
                    WorkState.Running, WorkState.Reconnecting, WorkState.Background -> {
                        if (target.status == LiveAssignmentState.NeedsApproval) {
                            target.status = if (target.paused) LiveAssignmentState.Paused else LiveAssignmentState.Active
                        }
                    }
                    WorkState.Stopping -> Unit
                }
            }
        }
    }
}
