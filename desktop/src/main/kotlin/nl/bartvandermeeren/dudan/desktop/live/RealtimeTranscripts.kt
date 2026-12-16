package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal fun JsonObject.requiredText(key: String): String =
    getValue(key).jsonPrimitive.also { require(it.isString) }.content

/** Commits travel in order over one socket. Deltas and completions can precede their ack. */
internal class RealtimeTranscripts {
    private class Turn {
        val partial = StringBuilder()
        val deltaEvents = mutableSetOf<String>()
        var final: String? = null
    }

    private val pending = ArrayDeque<Long>()
    private val acknowledged = ArrayDeque<String>()
    private val turns = mutableMapOf<String, Turn>()
    private val finished = mutableSetOf<String>()
    private var previous: String? = null
    private var discarded = 0

    // A final transcript can arrive well after the user takes over. Keep matching its
    // acknowledgment to maintain protocol order, but never turn it into a new command.
    fun discardPending(speaking: Boolean) {
        discarded = pending.size + if (speaking) 1 else 0
    }

    fun clearUncommitted() {
        // At the 60 s capture limit every preceding commit must already have
        // completed, since outstanding commits time out after 30 s.
        if (pending.isEmpty()) turns.clear()
        discarded = minOf(discarded, pending.size)
    }

    fun committedLocally(now: Long) {
        check(pending.size < 8)
        pending.addLast(now)
    }

    fun checkTimeout(now: Long) {
        pending.firstOrNull()?.let { check(now - it < 30_000) }
    }

    fun receive(event: JsonObject, speaking: Boolean): List<SpeechEvent> {
        val type = event.requiredText("type")
        when (type) {
            "error", "conversation.item.input_audio_transcription.failed" -> error("Transcription failed")
            "input_audio_buffer.committed", "conversation.item.input_audio_transcription.delta",
            "conversation.item.input_audio_transcription.completed" -> Unit
            else -> return emptyList()
        }
        val id = event.requiredText("item_id").also { require(it.isNotBlank() && it.length <= 256) }
        if (id in finished) return emptyList()
        if (type == "input_audio_buffer.committed") {
            if (id in acknowledged) return emptyList()
            check(acknowledged.size < pending.size)
            event["previous_item_id"]?.let { check(it == (previous?.let(::JsonPrimitive) ?: JsonNull)) }
            previous = id
            acknowledged.addLast(id)
        } else {
            val isDelta = type.endsWith(".delta")
            if (isDelta && (discarded > 0 || "delta" !in event)) return emptyList()
            check(event["content_index"] == JsonPrimitive(0) || (isDelta && "content_index" !in event))
            val awaitingAck = acknowledged.size < pending.size
            if (id !in acknowledged && !awaitingAck && !(isDelta && speaking)) return emptyList()
            val turn = turns.getOrPut(id) { Turn() }
            check(turns.size <= 9)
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
                return listOf(SpeechEvent.Partial(turn.partial.toString()))
            }
            turn.final = event.requiredText("transcript").also { check(it.length <= 32_768) }.trim()
            turn.partial.clear()
            turn.deltaEvents.clear()
        }

        return buildList {
            while (acknowledged.isNotEmpty()) {
                val head = acknowledged.first()
                val text = turns[head]?.final ?: break
                acknowledged.removeFirst()
                pending.removeFirst()
                turns.remove(head)
                // Keep tombstones for this session so even replayed acks cannot revive old items.
                check(finished.size < 8192)
                finished.add(head)
                if (discarded > 0) discarded-- else if (text.isNotEmpty()) add(SpeechEvent.Final(text))
            }
        }
    }
}
