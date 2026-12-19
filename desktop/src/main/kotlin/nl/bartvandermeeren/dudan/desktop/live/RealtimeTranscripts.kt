package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal fun JsonObject.requiredText(key: String): String =
    getValue(key).jsonPrimitive.also { require(it.isString) }.content

internal const val LATE_FINAL_GRACE_MS = 2_000L

/**
 * Tracks ordered Realtime transcription commits, streaming partials, stable item IDs,
 * and non-blocking cancellation/discard state over one WebSocket.
 *
 * Key properties:
 * - Commits travel in order over one socket; deltas and completions can precede their ack.
 * - Discarded acknowledged turns retire immediately into tombstones so they never head-of-line
 *   block a subsequent correction's partials or finals.
 * - Unacknowledged discarded turns remain in the ack queue only long enough to validate
 *   `previous_item_id`, while live correction deltas are buffered safely if ambiguous and
 *   released immediately once the discarded ack arrives.
 */
internal class RealtimeTranscripts {
    private companion object {
        const val RESULT_DEADLINE_MS = 3_000L
        const val MISSING_FINAL_LIMIT = 3
    }

    private class PendingCommit(
        val committedAtMs: Long,
        val timing: TurnAudioTiming,
        val turnSeq: Long,
        var knownId: String?,
        var discarded: Boolean = false,
        var acknowledgedId: String? = null,
        var proposed: Boolean = false,
    )

    private class Turn(
        val id: String,
        var turnSeq: Long,
        val partial: StringBuilder = StringBuilder(),
        val deltaEvents: MutableSet<String> = mutableSetOf(),
        val clauses: SpeechClauseTracker = SpeechClauseTracker(),
        var analysis: PartialAnalysis? = null,
        var pauseObserved: Boolean = false,
        var revision: Int = 0,
        var lastEmittedSettling: Boolean = false,
        var final: String? = null,
        var heldPartial: Boolean = false,
    )

    private val pending = ArrayDeque<PendingCommit>()
    private val turns = mutableMapOf<String, Turn>()
    private val finished = mutableSetOf<String>()
    private val discardedKnownIds = mutableSetOf<String>()
    private var previous: String? = null
    private var activeUncommittedId: String? = null
    private var activeTurnSeq: Long = 0L
    private var activeProposal: SpeechClause.State? = null
    private var nextTurnSeq: Long = 0L
    private var consecutiveMissingFinals = 0
    private var missingAck = false
    private var latestCompletion = 0L
    // Keep only the identity and timing of the latest eligible commit, never its audio or deltas.
    private var grace: PendingCommit? = null
    private var speechSinceCommit = false

    val finalsStalled: Boolean get() = missingAck || consecutiveMissingFinals >= MISSING_FINAL_LIMIT

    fun hasActivePartial(): Boolean =
        activeUncommittedId?.let { turns[it]?.partial?.isNotEmpty() == true } == true

    fun hasPendingCommits(): Boolean = pending.isNotEmpty()

    /** Never guess the owner of overlapping commits or revive a turn after new speech. */
    fun localUpdate(now: Long, cues: LocalSpeechCues, active: TurnAudioTiming?): SpeechEvent? {
        if (active != null) {
            if (activeProposal == SpeechClause.State.Provisional && active.speechEndMs == 0L) {
                activeProposal = SpeechClause.State.Retracted
                return SpeechEvent.ProvisionalRetraction(activeTurnSeq)
            }
            if (activeProposal != null || active.speechEndMs == 0L || pending.isNotEmpty() ||
                activeEndpointHint() == EndpointHint.Hesitation
            ) return null
            val text = cues.transcript(active, committed = false) ?: return null
            // Reserve exactly the sequence activate() or committedLocally() would use.
            if (activeTurnSeq == 0L) activeTurnSeq = ++nextTurnSeq
            activeProposal = SpeechClause.State.Provisional
            return SpeechEvent.ProvisionalFinal(text, activeTurnSeq,
                SpeechTiming(active.speechStartMs, active.speechEndMs, emittedMs = now))
        }
        val slot = pending.singleOrNull() ?: return null
        if (slot.proposed || slot.discarded || speechSinceCommit || slot.turnSeq != nextTurnSeq ||
            now - slot.committedAtMs >= RESULT_DEADLINE_MS || turns[slot.knownId]?.final != null
        ) return null
        val text = cues.transcript(slot.timing, committed = true) ?: return null
        slot.proposed = true
        return SpeechEvent.ProvisionalFinal(text, slot.turnSeq, slot.timingAt(now))
    }

    fun activeEndpointHint(): EndpointHint {
        val id = activeUncommittedId ?: return EndpointHint.None
        val turn = turns[id] ?: return EndpointHint.None
        if (turn.partial.isEmpty() || turn.heldPartial) return EndpointHint.None
        return turn.analysis?.endpointHint ?: EndpointHint.None
    }

    fun stableEndpoint(now: Long): Boolean =
        activeUncommittedId?.let { turns[it]?.clauses?.settled(now) } == true

    /**
     * Marks all currently pending and uncommitted turns discarded without blocking future turns.
     * Already-acknowledged commits retire immediately into tombstones while keeping [previous]
     * intact for `previous_item_id` chain verification on the next live turn.
     */
    fun discardPending(clearedUncommitted: Boolean = false) {
        grace = null
        if (clearedUncommitted || activeUncommittedId != null || activeProposal != null) clearUncommitted()

        val remaining = ArrayList<PendingCommit>(pending.size)
        while (pending.isNotEmpty()) {
            val slot = pending.removeFirst()
            slot.discarded = true
            val acked = slot.acknowledgedId
            if (acked != null) {
                turns.remove(acked)
                discardedKnownIds.remove(acked)
                slot.knownId?.let { discardedKnownIds.remove(it) }
                addTombstone(acked)
            } else {
                slot.knownId?.let { known ->
                    discardedKnownIds.add(known)
                    turns.remove(known)
                }
                remaining.add(slot)
            }
        }
        for (slot in remaining) pending.addLast(slot)

        // Suppress any remaining unmatched turns: tombstone immediately only if no unacked commits
        // remain; otherwise hold in discardedKnownIds so an arriving ack still advances `previous`.
        val hasUnacked = pending.any { it.acknowledgedId == null }
        for (id in turns.keys) {
            if (hasUnacked) discardedKnownIds.add(id) else addTombstone(id)
        }
        turns.clear()
    }

    fun clearUncommitted(): SpeechEvent.Partial? {
        val reset = activeUncommittedId?.let { id ->
            val turn = turns.remove(id)
            addTombstone(id)
            SpeechEvent.Partial("", itemId = id, turnSeq = activeTurnSeq, clauseUpdate = turn?.clauses?.resolve(""))
        } ?: if (activeProposal != null) SpeechEvent.Partial("", turnSeq = activeTurnSeq) else null
        activeUncommittedId = null
        activeTurnSeq = 0L
        activeProposal = null
        if (pending.isEmpty()) {
            val stale = turns.keys.toList()
            for (id in stale) {
                turns.remove(id)
                addTombstone(id)
            }
        }
        return reset
    }

    fun committedLocally(now: Long, timing: TurnAudioTiming = TurnAudioTiming()) {
        if (pending.size >= 8) throw SpeechFault(SpeechFailure.Backpressure)
        grace = null
        speechSinceCommit = false
        val seq = if (activeTurnSeq != 0L) activeTurnSeq else ++nextTurnSeq
        pending.addLast(
            PendingCommit(
                committedAtMs = now,
                timing = timing,
                turnSeq = seq,
                knownId = activeUncommittedId,
                proposed = activeProposal != null,
            ),
        )
        activeUncommittedId = null
        activeTurnSeq = 0L
        activeProposal = null
    }

    /** A missing ack breaks the chain. An isolated missing final only expires that turn. */
    fun expire(now: Long): List<SpeechEvent> {
        if (grace?.withinGrace(now) == false) grace = null
        val first = pending.firstOrNull() ?: return emptyList()
        if (now - first.committedAtMs < RESULT_DEADLINE_MS) return emptyList()
        return drainReadyFinals(now)
    }

    /** The audio clock advances between provider deltas, including during uninterrupted speech. */
    fun onAudioFrame(
        now: Long, timing: TurnAudioTiming, settling: Boolean = false, idle: Boolean = false,
    ): SpeechEvent.Partial? {
        if (!idle) newSpeech()
        // Some providers only stream after commit. Never speculate about the owner of buffered
        // deltas or bring back a prior turn after a new capture has started.
        val slot = if (idle) pending.singleOrNull()?.takeIf {
            !it.discarded && it.turnSeq == nextTurnSeq && now - it.committedAtMs < RESULT_DEADLINE_MS
        } else null
        val id = activeUncommittedId ?: slot?.acknowledgedId ?: return null
        val turn = turns[id] ?: return null
        if (turn.final != null || turn.partial.isEmpty() || turn.heldPartial) return null
        if (settling) turn.pauseObserved = true
        if (!idle && timing.speechEndMs == 0L) turn.pauseObserved = false
        val paused = (slot != null || turn.pauseObserved) && !turn.lastEmittedSettling &&
            turn.clauses.tailQuiet(now)
        if (!paused && !turn.clauses.due(now)) return null
        val raw = turn.partial.toString()
        val analysis = if (paused) BilingualClauseAnalyzer.analyze(raw, isSettling = true)
            else turn.analysis ?: return null
        val update = turn.clauses.propose(
            id, turn.turnSeq, turn.revision + 1, raw, now, if (paused) analysis.stableClause else "",
        )
        if (!paused && update == null) return null
        if (paused) turn.lastEmittedSettling = true
        turn.revision++
        return SpeechEvent.Partial(
            text = raw,
            itemId = id,
            stableText = analysis.stableText,
            stableClause = update?.text.orEmpty(),
            revision = turn.revision,
            turnSeq = turn.turnSeq,
            isSettling = paused,
            timing = slot?.timingAt(now) ?: SpeechTiming(
                speechStartMs = timing.speechStartMs,
                speechEndMs = timing.speechEndMs,
                committedMs = 0L,
                emittedMs = now,
            ),
            clauseUpdate = update,
        )
    }

    fun receive(
        event: JsonObject,
        speaking: Boolean,
        now: Long = 0L,
        currentAudioTiming: TurnAudioTiming = TurnAudioTiming(),
    ): List<SpeechEvent> {
        if (speaking) newSpeech()
        val type = event.requiredText("type")
        when (type) {
            "error" -> throw SpeechFault(SpeechFailure.Provider)
            "conversation.item.input_audio_transcription.failed" -> {
                val failedId = (event["item_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (failedId != null && (failedId in finished || failedId in discardedKnownIds)) {
                    return emptyList()
                }
                throw SpeechFault(SpeechFailure.Provider)
            }
            "input_audio_buffer.committed",
            "conversation.item.input_audio_transcription.delta",
            "conversation.item.input_audio_transcription.completed" -> Unit
            else -> return emptyList()
        }

        val id = event.requiredText("item_id").also { require(it.isNotBlank() && it.length <= 256) }
        if (id in finished) return recoverFinal(event, id, type, now)

        if (type == "input_audio_buffer.committed") {
            return handleCommitted(event, id, speaking, now, currentAudioTiming)
        }

        if (id in discardedKnownIds) return emptyList()

        val isDelta = type.endsWith(".delta")
        if (isDelta && "delta" !in event) return emptyList()
        check(event["content_index"] == JsonPrimitive(0) || (isDelta && "content_index" !in event))

        var matchedSlot = pending.firstOrNull { it.knownId == id }
        if (matchedSlot != null && matchedSlot.discarded) return emptyList()
        if (matchedSlot != null && now - matchedSlot.committedAtMs >= RESULT_DEADLINE_MS) {
            // The final itself may be the first event to observe the deadline.
            return expire(now) + recoverFinal(event, id, type, now)
        }

        // A late delta can belong to an older commit even while the next phrase is audible.
        // Never attach that delta to the new microphone turn until its identity is unambiguous.
        val unknown = pending.singleOrNull { it.knownId == null }
        if (matchedSlot == null && !speaking && unknown != null) {
            matchedSlot = unknown
            if (matchedSlot.discarded) return emptyList()
            matchedSlot.knownId = id
        }
        val ambiguous = matchedSlot == null && pending.any { it.knownId == null }
        if (matchedSlot == null && !ambiguous && !(isDelta && speaking)) return emptyList()
        if (matchedSlot == null && !ambiguous && activeUncommittedId != null && activeUncommittedId != id) {
            return emptyList()
        }

        val turn = turns.getOrPut(id) {
            check(turns.size < 9)
            Turn(id = id, turnSeq = matchedSlot?.turnSeq ?: 0L)
        }
        if (turn.final != null) return emptyList()

        if (isDelta) {
            val delta = event.requiredText("delta")
            if (delta.isEmpty()) return emptyList()
            if ("event_id" in event) {
                val eventId = event.requiredText("event_id")
                check(eventId.length in 1..256)
                if (!turn.deltaEvents.add(eventId)) return emptyList()
                check(turn.deltaEvents.size <= 4096)
            }
            check(turn.partial.length + delta.length <= 32_768)
            turn.partial.append(delta)
            turn.lastEmittedSettling = false

            if (ambiguous) {
                turn.heldPartial = true
                return emptyList()
            }
            if (matchedSlot != null) turn.turnSeq = matchedSlot.turnSeq else activate(turn)
            turn.heldPartial = false
            return listOf(emitPartial(turn, matchedSlot, now, currentAudioTiming))
        }

        turn.final = event.requiredText("transcript").also { check(it.length <= 32_768) }.trim()
        turn.partial.clear()
        turn.deltaEvents.clear()
        turn.heldPartial = false
        return drainReadyFinals(now)
    }

    private fun handleCommitted(
        event: JsonObject,
        id: String,
        speaking: Boolean,
        now: Long,
        currentAudioTiming: TurnAudioTiming,
    ): List<SpeechEvent> {
        if (pending.any { it.acknowledgedId == id }) return emptyList()
        val slot = pending.firstOrNull { it.acknowledgedId == null }
        check(slot != null)
        check(slot.knownId == null || slot.knownId == id)
        event["previous_item_id"]?.let { check(it == (previous?.let(::JsonPrimitive) ?: JsonNull)) }
        previous = id

        val out = mutableListOf<SpeechEvent>()
        if (slot.discarded) {
            pending.remove(slot)
            slot.knownId?.let { discardedKnownIds.remove(it) }
            discardedKnownIds.remove(id)
            turns.remove(id)
            if (activeUncommittedId == id) activeUncommittedId = null
            addTombstone(id)
            if (pending.none { it.discarded }) {
                discardedKnownIds.forEach(::addTombstone)
                discardedKnownIds.clear()
            }
        } else {
            slot.acknowledgedId = id
            slot.knownId = id
            if (activeUncommittedId == id) activeUncommittedId = null
            turns[id]?.let { turn ->
                turn.turnSeq = slot.turnSeq
                if (turn.heldPartial && turn.final == null && turn.partial.isNotEmpty()) {
                    turn.heldPartial = false
                    out.add(emitPartial(turn, slot, now, currentAudioTiming))
                }
            }
        }
        out.addAll(drainReadyFinals(now))
        if (pending.none { it.knownId == null } && speaking && activeUncommittedId == null) {
            val active = turns.values.singleOrNull { it.heldPartial }
            if (active != null) {
                activate(active)
                active.heldPartial = false
                out.add(emitPartial(active, null, now, currentAudioTiming))
            }
        }
        return out
    }

    private fun activate(turn: Turn) {
        activeUncommittedId = turn.id
        if (activeTurnSeq == 0L) activeTurnSeq = ++nextTurnSeq
        turn.turnSeq = activeTurnSeq
    }

    private fun emitPartial(
        turn: Turn,
        matchedSlot: PendingCommit?,
        now: Long,
        currentAudioTiming: TurnAudioTiming,
    ): SpeechEvent.Partial {
        turn.revision++
        val raw = turn.partial.toString()
        val analysis = BilingualClauseAnalyzer.analyze(raw, isSettling = false)
        turn.analysis = analysis
        val revision = turn.clauses.observe(raw, analysis.stableClause, now)
        val update = revision ?: if (matchedSlot == null) {
            turn.clauses.propose(turn.id, turn.turnSeq, turn.revision, raw, now)
        } else null
        val timing = if (matchedSlot != null) {
            SpeechTiming(
                speechStartMs = matchedSlot.timing.speechStartMs,
                speechEndMs = matchedSlot.timing.speechEndMs,
                committedMs = matchedSlot.committedAtMs,
                emittedMs = now,
            )
        } else {
            SpeechTiming(
                speechStartMs = currentAudioTiming.speechStartMs,
                speechEndMs = currentAudioTiming.speechEndMs,
                committedMs = 0L,
                emittedMs = now,
            )
        }
        return SpeechEvent.Partial(
            text = raw,
            itemId = turn.id,
            stableText = analysis.stableText,
            stableClause = update?.takeIf { it.state == SpeechClause.State.Provisional }?.text.orEmpty(),
            revision = turn.revision,
            turnSeq = turn.turnSeq,
            isSettling = false,
            timing = timing,
            clauseUpdate = update,
        )
    }

    private fun drainReadyFinals(now: Long): List<SpeechEvent> = buildList {
        // Ack order is the source of truth. A stop may arrive before its ack, or after
        // newer replies. Retire the older work only once the stop's position is known.
        val stop = pending.lastOrNull { slot ->
            slot.acknowledgedId?.let { turns[it]?.final }?.let(BilingualClauseAnalyzer::isHardStop) == true
        }
        if (stop != null) {
            while (pending.first() !== stop) {
                val old = pending.removeFirst()
                val reset = reset(old, now)
                if (reset.clauseUpdate != null || old.proposed) add(reset)
                retire(old)
            }
        }

        // Empty completions revoke provisional text immediately, even behind a missing final.
        for (slot in pending.filter { it.acknowledgedId?.let { id -> turns[id]?.final } == "" }) {
            pending.remove(slot)
            completed(slot)
            add(reset(slot, now))
            retire(slot)
        }
        while (pending.isNotEmpty()) {
            val head = pending.first()
            val expired = now - head.committedAtMs >= RESULT_DEADLINE_MS
            val id = head.acknowledgedId
            if (id == null) {
                // The socket must close, but deliver the expiry receipts before disconnecting.
                if (expired && !missingAck) {
                    missingAck = true
                    if (!head.discarded) add(SpeechEvent.Partial(
                        "", itemId = head.knownId.orEmpty(), turnSeq = head.turnSeq,
                        timing = head.timingAt(now), expired = true,
                    ))
                }
                break
            }
            val text = turns[id]?.final
            if (text == null) {
                if (!expired) break
                // An empty completion can already have retired out of order. An older
                // timeout cannot start a new streak after that proof of progress.
                if (head.turnSeq > latestCompletion) consecutiveMissingFinals++
                if (!speechSinceCommit && head.turnSeq == nextTurnSeq && head.withinGrace(now)) grace = head
                add(reset(head, now).copy(expired = true))
            } else {
                completed(head)
                add(SpeechEvent.Final(text, id, head.turnSeq, head.timingAt(now), turns[id]?.clauses?.resolve(text)))
            }
            retire(pending.removeFirst())
        }
    }

    private fun newSpeech() {
        // A new phrase blocks recovery even before it produces its first delta or commit.
        speechSinceCommit = true
        grace = null
    }

    private fun PendingCommit.withinGrace(now: Long) =
        now - committedAtMs in RESULT_DEADLINE_MS..(RESULT_DEADLINE_MS + LATE_FINAL_GRACE_MS)

    private fun recoverFinal(event: JsonObject, id: String, type: String, now: Long): List<SpeechEvent> {
        val slot = grace ?: return emptyList()
        if (slot.acknowledgedId != id || type != "conversation.item.input_audio_transcription.completed") return emptyList()
        grace = null
        if (!slot.withinGrace(now) || event["content_index"] != JsonPrimitive(0)) return emptyList()
        val text = (event["transcript"] as? JsonPrimitive)
            ?.takeIf { it.isString && it.content.length <= 32_768 }?.content?.trim() ?: return emptyList()
        if (text.isEmpty()) return emptyList()
        completed(slot)
        return listOf(SpeechEvent.Final(text, id, slot.turnSeq, slot.timingAt(now), recovered = true))
    }

    private fun completed(slot: PendingCommit) {
        latestCompletion = maxOf(latestCompletion, slot.turnSeq)
        consecutiveMissingFinals = 0
    }

    private fun PendingCommit.timingAt(now: Long) =
        SpeechTiming(timing.speechStartMs, timing.speechEndMs, committedAtMs, now)

    private fun reset(slot: PendingCommit, now: Long) = SpeechEvent.Partial(
        text = "", itemId = checkNotNull(slot.acknowledgedId), turnSeq = slot.turnSeq, timing = slot.timingAt(now),
        clauseUpdate = turns[slot.acknowledgedId]?.clauses?.resolve(""),
    )

    private fun retire(slot: PendingCommit) {
        val id = checkNotNull(slot.acknowledgedId)
        turns.remove(id)
        addTombstone(id)
    }

    private fun addTombstone(id: String) {
        if (id in finished) return
        check(finished.size < 8192)
        finished.add(id)
    }
}
