package nl.bartvandermeeren.dudan.chat

/**
 * A message typed while the agent is still working on a turn. It waits in [FollowUpQueue] until the
 * user steers it into the running turn or the turn ends, when the queue goes out as the next turn.
 */
data class QueuedFollowUp(
    /** Local id; also the steer's `Idempotency-Key`, so a retried steer joins the one already admitted. */
    val id: String,
    val text: String,
    val state: State = State.Queued,
    /** The run a steer went to, once it was sent. */
    val steeredRun: String? = null,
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

/**
 * Pure state for one chat's follow-ups, kept in the order they were typed. The engine owns one per
 * session, so queues never cross chats, servers or accounts.
 *
 * Races it settles:
 * - A steer that reaches a run that just ended gets `409 run_not_accepting_steer`: the item goes back
 *   to [QueuedFollowUp.State.Queued] and leaves with the next turn.
 * - A steer the run accepted but its model never read comes back in the run's `pending_steer`: those
 *   items return to the queue, in their original order, instead of being lost.
 * - [drain] hands out each item once and derives one idempotency key from the item ids, so a retried
 *   or reconnecting send of the same batch joins the run already admitted.
 */
data class FollowUpQueue(val items: List<QueuedFollowUp> = emptyList()) {

    val isEmpty: Boolean get() = items.isEmpty()

    /** Items that still go out with the next turn, in order. */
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

    fun steerAccepted(id: String): FollowUpQueue =
        items.firstOrNull { it.id == id && it.state == QueuedFollowUp.State.Steering }
            ?.let { replace(it.copy(state = QueuedFollowUp.State.Steered)) } ?: this

    /** The run refused the steer, or the request failed: back in line for the next turn. */
    fun steerRefused(id: String): FollowUpQueue =
        items.firstOrNull { it.id == id && it.state == QueuedFollowUp.State.Steering }
            ?.let { replace(it.copy(state = QueuedFollowUp.State.Queued, steeredRun = null)) } ?: this

    /**
     * The run [runId] ended. Steers its model took are done and leave the queue; those listed in
     * [pendingSteer] (the run's `pending_steer`, one text per line) go back in line. A steer still
     * in flight stays as it is; its answer settles it.
     */
    fun runEnded(runId: String, pendingSteer: String?): FollowUpQueue {
        val untaken = pendingSteer?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toMutableList() ?: mutableListOf()
        val next = items.mapNotNull { item ->
            if (item.steeredRun != runId || item.state != QueuedFollowUp.State.Steered) return@mapNotNull item
            // Each pending line restores at most one item with that text, so two identical follow-ups stay two.
            if (untaken.remove(item.text)) item.copy(state = QueuedFollowUp.State.Queued, steeredRun = null) else null
        }
        return copy(items = next)
    }

    /**
     * Takes every queued item for the next turn. Returns the remaining queue and the batch, or null
     * when nothing waits. Items still steering stay behind.
     */
    fun drain(): Pair<FollowUpQueue, Batch>? {
        val out = waiting
        if (out.isEmpty()) return null
        val ids = out.map { it.id }.toSet()
        return copy(items = items.filterNot { it.id in ids }) to Batch(out)
    }

    private fun replace(item: QueuedFollowUp) = copy(items = items.map { if (it.id == item.id) item else it })

    /** Follow-ups sent together as one turn. */
    data class Batch(val items: List<QueuedFollowUp>) {
        /** One message per line, as Hermes joins a run's `pending_steer`. */
        val text: String get() = items.joinToString("\n") { it.text }
        /** Same batch, same key: a retry after a dropped connection can't start a second run. */
        val idempotencyKey: String get() = "followup-" + items.joinToString("+") { it.id }.hashCode().toUInt().toString(16) + "-" + items.size
    }
}
