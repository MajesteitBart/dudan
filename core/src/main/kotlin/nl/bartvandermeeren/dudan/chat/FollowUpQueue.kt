package nl.bartvandermeeren.dudan.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * A message typed while the agent is still working on a turn. It waits in [FollowUpQueue] until the
 * user steers it into the running turn or the turn ends, when the queue goes out as the next turn.
 */
@Serializable
data class QueuedFollowUp(
    /** Local id; also the steer's `Idempotency-Key`, so a retried steer joins the one already admitted. */
    val id: String,
    val text: String,
    val state: State = State.Queued,
    /** The run a steer went to, once it was sent. */
    val steeredRun: String? = null,
    val inputId: String? = null,
) {
    enum class State {
        /** Waiting; can be steered or cancelled. */
        Queued,
        /** The steer request is out. */
        Steering,
        /** The run accepted it. Nothing is left to do unless the run ends without its model taking it. */
        Steered,
    }

    val cancellable: Boolean get() = state == State.Queued
}

/** The run and the exact batch awaiting admission survive a process restart, separately per account. */
interface FollowUpStore {
    fun read(sessionId: String): FollowUpQueue?
    fun write(sessionId: String, queue: FollowUpQueue)
}

enum class FollowUpNotice { Refused, Unconfirmed, AdmissionFailed }

@Serializable
data class FollowUpQueue(
    val items: List<QueuedFollowUp> = emptyList(),
    val runId: String? = null,
    val stopped: Boolean = false,
    val admitting: Batch? = null,
) {
    val isEmpty: Boolean get() = items.isEmpty() && admitting == null
    val unresolved: Boolean get() = items.any { it.steeredRun != null }
    val waiting: List<QueuedFollowUp> get() = items.filter { it.state == QueuedFollowUp.State.Queued }

    fun enqueue(id: String, text: String): FollowUpQueue {
        if (text.isBlank() || items.any { it.id == id }) return this
        return copy(items = items + QueuedFollowUp(id, text.trim()))
    }

    /** Removes [id] while it is still only queued; a steer already sent can't be taken back. */
    fun cancel(id: String): FollowUpQueue = copy(items = items.filterNot { it.id == id && it.cancellable })

    /** Marks [id] as being steered into [runId]; null when it can't be steered (gone or already sent). */
    fun beginSteer(id: String, runId: String): FollowUpQueue? {
        val item = items.firstOrNull { it.id == id } ?: return null
        if (item.state != QueuedFollowUp.State.Queued) return null
        return replace(item.copy(state = QueuedFollowUp.State.Steering, steeredRun = runId))
    }

    fun steerAccepted(id: String, inputId: String? = null): FollowUpQueue =
        items.firstOrNull { it.id == id && it.state == QueuedFollowUp.State.Steering }
            ?.let { replace(it.copy(state = QueuedFollowUp.State.Steered, inputId = inputId)) } ?: this

    /** The run explicitly refused the steer: back in line for the next turn. */
    fun steerRefused(id: String): FollowUpQueue =
        items.firstOrNull { it.id == id && it.state == QueuedFollowUp.State.Steering }
            ?.let { replace(it.copy(state = QueuedFollowUp.State.Queued, steeredRun = null)) } ?: this

    /** Prefer input IDs. Older servers return only the newline-joined text, including embedded newlines. */
    fun runEnded(runId: String, pendingSteer: String?, taken: Map<String, Boolean>? = null): FollowUpQueue {
        var pending = "\n" + pendingSteer.orEmpty() + "\n"
        val next = items.mapNotNull { item ->
            if (item.steeredRun != runId || item.state != QueuedFollowUp.State.Steered) return@mapNotNull item
            val needle = "\n" + item.text + "\n"
            val unused = if (taken != null && item.inputId != null) {
                !(taken[item.inputId] ?: return@mapNotNull item)
            } else pending.contains(needle)
            if (!unused) return@mapNotNull null
            pending = pending.replaceFirst(needle, "\n")
            QueuedFollowUp(item.id, item.text)
        }
        return copy(items = next)
    }

    /** An in-flight steer must settle before later items can leave. */
    fun drain(): Pair<FollowUpQueue, Batch>? {
        if (unresolved || admitting != null || items.isEmpty()) return null
        return copy(items = emptyList()) to Batch(items)
    }

    private fun replace(item: QueuedFollowUp) = copy(items = items.map { if (it.id == item.id) item else it })

    @Serializable
    data class Batch(
        val items: List<QueuedFollowUp>,
        val body: JsonObject? = null,
        /** Recheck even on a manual retry while desktop settings are changing. Never store credentials. */
        val liveAccount: String? = null,
    ) {
        val text: String get() = items.joinToString("\n") { it.text }
        val idempotencyKey: String get() = "followup-" + java.util.UUID.nameUUIDFromBytes(items.joinToString("+") { it.id }.toByteArray())
    }
}
