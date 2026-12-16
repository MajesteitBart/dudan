package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal fun JsonObject.requiredText(key: String): String =
    getValue(key).jsonPrimitive.also { require(it.isString) }.content

/**
 * Tracks ordered Realtime transcription commits, streaming partials, stable item IDs,
 * and non-blocking cancellation/discard state over one WebSocket.
 *
 * Key properties:
 * - Commits travel in order over one socket; deltas and completions can precede their ack.
 * - Discarded acknowledged turns retire immediately into tombstones so they never head-of-line
 *   block a subsequent correction's partials or finals and never trigger bogus 30 s timeouts.
 * - Unacknowledged discarded turns remain in the ack queue only long enough to validate
 *   `previous_item_id`, while live correction deltas are buffered safely if ambiguous and
 *   released immediately once the discarded ack arrives.
 */
internal class RealtimeTranscripts {
    private class PendingCommit(
        val committedAtMs: Long,
        val timing: TurnAudioTiming,
        val turnSeq: Long,
        var knownId: String?,
        var discarded: Boolean = false,
        var acknowledgedId: String? = null,
    )

    private class Turn(
        val id: String,
        var turnSeq: Long,
        val partial: StringBuilder = StringBuilder(),
        val deltaEvents: MutableSet<String> = mutableSetOf(),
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
    private var nextTurnSeq: Long = 0L

    fun hasActivePartial(): Boolean =
        activeUncommittedId?.let { turns[it]?.partial?.isNotEmpty() == true } == true

    fun hasPendingCommits(): Boolean = pending.isNotEmpty()

    fun activeEndpointHint(): EndpointHint {
        val id = activeUncommittedId ?: return EndpointHint.None
        val turn = turns[id] ?: return EndpointHint.None
        if (turn.partial.isEmpty() || turn.heldPartial) return EndpointHint.None
        return BilingualClauseAnalyzer.analyze(turn.partial.toString(), isSettling = false).endpointHint
    }

    /**
     * Marks all currently pending and uncommitted turns discarded without blocking future turns.
     * Already-acknowledged commits retire immediately into tombstones while keeping [previous]
     * intact for `previous_item_id` chain verification on the next live turn.
     */
    fun discardPending(clearedUncommitted: Boolean = false) {
        activeUncommittedId?.let { id ->
            turns.remove(id)
            addTombstone(id)
        }
        activeUncommittedId = null
        activeTurnSeq = 0L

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
        if (clearedUncommitted || !hasUnacked) {
            val staleIds = turns.keys.filter { id -> pending.none { it.acknowledgedId == id } }
            for (id in staleIds) {
                turns.remove(id)
                if (hasUnacked) discardedKnownIds.add(id) else addTombstone(id)
            }
        }
    }

    fun clearUncommitted() {
        activeUncommittedId?.let { id ->
            turns.remove(id)
            addTombstone(id)
        }
        activeUncommittedId = null
        activeTurnSeq = 0L
        if (pending.isEmpty()) {
            val stale = turns.keys.toList()
            for (id in stale) {
                turns.remove(id)
                addTombstone(id)
            }
        }
    }

    fun committedLocally(now: Long, timing: TurnAudioTiming = TurnAudioTiming()) {
        check(pending.size < 8)
        val seq = if (activeTurnSeq != 0L) activeTurnSeq else ++nextTurnSeq
        pending.addLast(
            PendingCommit(
                committedAtMs = now,
                timing = timing,
                turnSeq = seq,
                knownId = activeUncommittedId,
            ),
        )
        activeUncommittedId = null
        activeTurnSeq = 0L
    }

    fun checkTimeout(now: Long) {
        pending.firstOrNull()?.let { check(now - it.committedAtMs < 30_000) }
    }

    /**
     * Emits a settling [SpeechEvent.Partial] once trailing silence confirms the current phrase has
     * paused, allowing complete commands to become actionable before the commit round-trip.
     */
    fun onSettling(now: Long, timing: TurnAudioTiming): SpeechEvent.Partial? {
        val id = activeUncommittedId ?: return null
        val turn = turns[id] ?: return null
        if (turn.final != null || turn.partial.isEmpty() || turn.heldPartial || turn.lastEmittedSettling) {
            return null
        }
        val raw = turn.partial.toString()
        val analysis = BilingualClauseAnalyzer.analyze(raw, isSettling = true)
        turn.lastEmittedSettling = true
        turn.revision++
        return SpeechEvent.Partial(
            text = raw,
            itemId = id,
            stableText = analysis.stableText,
            stableClause = analysis.stableClause,
            revision = turn.revision,
            turnSeq = turn.turnSeq,
            isSettling = true,
            timing = SpeechTiming(
                speechStartMs = timing.speechStartMs,
                speechEndMs = timing.speechEndMs,
                committedMs = 0L,
                emittedMs = now,
            ),
            earlyActionableClause = analysis.earlyActionableClause,
            isLikelySensitive = analysis.isLikelySensitive,
        )
    }

    fun receive(
        event: JsonObject,
        speaking: Boolean,
        now: Long = 0L,
        currentAudioTiming: TurnAudioTiming = TurnAudioTiming(),
    ): List<SpeechEvent> {
        val type = event.requiredText("type")
        when (type) {
            "error" -> error("Transcription failed")
            "conversation.item.input_audio_transcription.failed" -> {
                val failedId = (event["item_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (failedId != null && (failedId in finished || failedId in discardedKnownIds)) {
                    return emptyList()
                }
                error("Transcription failed")
            }
            "input_audio_buffer.committed",
            "conversation.item.input_audio_transcription.delta",
            "conversation.item.input_audio_transcription.completed" -> Unit
            else -> return emptyList()
        }

        val id = event.requiredText("item_id").also { require(it.isNotBlank() && it.length <= 256) }
        if (id in finished) return emptyList()

        if (type == "input_audio_buffer.committed") {
            return handleCommitted(event, id, speaking, now, currentAudioTiming)
        }

        if (id in discardedKnownIds) return emptyList()

        val isDelta = type.endsWith(".delta")
        if (isDelta && "delta" !in event) return emptyList()
        check(event["content_index"] == JsonPrimitive(0) || (isDelta && "content_index" !in event))

        val matchedSlot = pending.firstOrNull { it.acknowledgedId == id || it.knownId == id }
        if (matchedSlot != null && matchedSlot.discarded) return emptyList()

        val awaitingAck = pending.any { it.acknowledgedId == null }
        if (matchedSlot == null && !awaitingAck && !(isDelta && speaking)) return emptyList()

        val hasAmbiguousDiscarded = hasAmbiguousUnackedDiscarded()
        val hasLiveUnacked = pending.any { !it.discarded && it.acknowledgedId == null }
        if (isDelta && matchedSlot == null && hasAmbiguousDiscarded && !speaking && !hasLiveUnacked) {
            return emptyList()
        }

        val turn = turns.getOrPut(id) {
            check(turns.size < 9)
            val seq = when {
                matchedSlot != null -> matchedSlot.turnSeq
                isDelta && speaking && !hasAmbiguousDiscarded -> {
                    if (activeTurnSeq == 0L) activeTurnSeq = ++nextTurnSeq
                    if (activeUncommittedId == null) activeUncommittedId = id
                    activeTurnSeq
                }
                else -> ++nextTurnSeq
            }
            Turn(id = id, turnSeq = seq)
        }
        if (isDelta && matchedSlot == null && speaking && !hasAmbiguousDiscarded && activeUncommittedId == null) {
            activeUncommittedId = id
            if (activeTurnSeq == 0L) activeTurnSeq = turn.turnSeq else turn.turnSeq = activeTurnSeq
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

            if (matchedSlot == null && hasAmbiguousDiscarded) {
                turn.heldPartial = true
                return emptyList()
            }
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
            if (!hasAmbiguousUnackedDiscarded()) {
                flushHeldPartials(out, speaking, now, currentAudioTiming)
            }
        } else {
            slot.acknowledgedId = id
            slot.knownId = id
            if (activeUncommittedId == id) activeUncommittedId = null
            turns[id]?.let { turn ->
                turn.turnSeq = slot.turnSeq
                if (turn.heldPartial && !hasAmbiguousUnackedDiscarded() && turn.final == null && turn.partial.isNotEmpty()) {
                    turn.heldPartial = false
                    out.add(emitPartial(turn, slot, now, currentAudioTiming))
                }
            }
        }
        out.addAll(drainReadyFinals(now))
        return out
    }

    private fun flushHeldPartials(
        out: MutableList<SpeechEvent>,
        speaking: Boolean,
        now: Long,
        currentAudioTiming: TurnAudioTiming,
    ) {
        for (turn in turns.values) {
            if (!turn.heldPartial || turn.final != null || turn.partial.isEmpty()) continue
            val matchedSlot = pending.firstOrNull { it.acknowledgedId == turn.id || it.knownId == turn.id }
            if (matchedSlot != null && matchedSlot.discarded) continue
            turn.heldPartial = false
            if (matchedSlot == null && speaking && activeUncommittedId == null) {
                activeUncommittedId = turn.id
                if (activeTurnSeq == 0L) activeTurnSeq = turn.turnSeq else turn.turnSeq = activeTurnSeq
            }
            out.add(emitPartial(turn, matchedSlot, now, currentAudioTiming))
        }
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
            stableClause = analysis.stableClause,
            revision = turn.revision,
            turnSeq = turn.turnSeq,
            isSettling = false,
            timing = timing,
            earlyActionableClause = analysis.earlyActionableClause,
            isLikelySensitive = analysis.isLikelySensitive,
        )
    }

    private fun drainReadyFinals(now: Long): List<SpeechEvent> = buildList {
        while (pending.isNotEmpty()) {
            val head = pending.first()
            val headId = head.acknowledgedId ?: break
            if (head.discarded) {
                pending.removeFirst()
                turns.remove(headId)
                addTombstone(headId)
                continue
            }
            val text = turns[headId]?.final ?: break
            pending.removeFirst()
            turns.remove(headId)
            addTombstone(headId)
            if (text.isNotEmpty()) {
                add(
                    SpeechEvent.Final(
                        text = text,
                        itemId = headId,
                        turnSeq = head.turnSeq,
                        timing = SpeechTiming(
                            speechStartMs = head.timing.speechStartMs,
                            speechEndMs = head.timing.speechEndMs,
                            committedMs = head.committedAtMs,
                            emittedMs = now,
                        ),
                    ),
                )
            }
        }
    }

    private fun hasAmbiguousUnackedDiscarded(): Boolean =
        pending.any { it.discarded && it.acknowledgedId == null && it.knownId == null }

    private fun addTombstone(id: String) {
        if (id in finished) return
        check(finished.size < 8192)
        finished.add(id)
    }
}
