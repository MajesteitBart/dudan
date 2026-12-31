package nl.bartvandermeeren.dudan.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import nl.bartvandermeeren.dudan.data.AttachmentNotes
import nl.bartvandermeeren.dudan.data.FileRef
import nl.bartvandermeeren.dudan.data.MessageQuote
import nl.bartvandermeeren.dudan.openui.CardChoices

/*
 * A message typed while the agent is still working on a turn waits in [FollowUpQueue] until the user steers it into the
 * running turn or the turn ends, when the queue goes out. Its photos and files are saved before it gets in line.
 */

/** A photo of a queued message. Its bytes are in [FollowUpImages]. */
@Serializable
data class QueuedImage(val id: String)

/** A file that is on the server already. [uploadId] lets a cancelled message take it back. */
@Serializable
data class QueuedFile(val ref: FileRef, val uploadId: String? = null)

@Serializable
data class QueuedFollowUp(
    /** Local id; also the steer's `Idempotency-Key`, so a retried steer joins the one already admitted. */
    val id: String,
    val text: String,
    val state: State = State.Queued,
    /** The run a steer went to, once it was sent. */
    val steeredRun: String? = null,
    val inputId: String? = null,
    val images: List<QueuedImage> = emptyList(),
    val files: List<QueuedFile> = emptyList(),
    val quote: MessageQuote? = null,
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
    val hasAttachments: Boolean get() = images.isNotEmpty() || files.isNotEmpty()
    /** A reply targets its own source. Steering would lose that reference and redirect another turn. */
    val steerable: Boolean get() = state == State.Queued && images.isEmpty() && quote == null
    /** The text sent to the steer endpoint, including notes for uploaded files. */
    val steerInput: String get() = AttachmentNotes.compose(text, files.map { it.ref })
}

/** The run and the exact batch awaiting admission survive a process restart, separately per account. */
interface FollowUpStore {
    fun read(sessionId: String): FollowUpQueue?
    /** Persists [queue] durably and returns false if storage fails. */
    fun write(sessionId: String, queue: FollowUpQueue): Boolean
    /** Where this chat keeps the photos of its queue. Null keeps them in memory only. */
    fun images(sessionId: String): FollowUpImages? = null
    /** What the user ticked in this chat's saved cards, by card id. */
    fun readCards(sessionId: String): Map<String, CardChoices> = emptyMap()
    /** Persists [cards] durably and returns false if storage fails. */
    fun writeCards(sessionId: String, cards: Map<String, CardChoices>): Boolean = true
}

/** [PhotoMissing]: a photo can't be read back, and its message never goes out without it. */
enum class FollowUpNotice { Refused, Unconfirmed, AdmissionFailed, PhotoMissing }

@Serializable
data class FollowUpQueue(
    val items: List<QueuedFollowUp> = emptyList(),
    val runId: String? = null,
    val stopped: Boolean = false,
    val admitting: Batch? = null,
    /** A restored run that used one-time attachments must stay read-only. No values are saved. */
    val secretRun: Boolean = false,
) {
    val isEmpty: Boolean get() = items.isEmpty() && admitting == null
    val unresolved: Boolean get() = items.any { it.steeredRun != null }
    val waiting: List<QueuedFollowUp> get() = items.filter { it.state == QueuedFollowUp.State.Queued }
    /** Waiting items, an in-flight steer, an unconfirmed batch, or a paused queue all hold new steers in line. */
    val blocksSteer: Boolean get() = stopped || admitting != null || items.any { it.state != QueuedFollowUp.State.Steered }
    val imageIds: Set<String> get() = (admitting?.items.orEmpty() + items).flatMapTo(mutableSetOf()) { item -> item.images.map { it.id } }

    fun enqueue(id: String, text: String, images: List<QueuedImage> = emptyList(), files: List<QueuedFile> = emptyList(),
                quote: MessageQuote? = null): FollowUpQueue {
        val item = QueuedFollowUp(id, text.trim(), images = images, files = files, quote = quote)
        if ((item.text.isEmpty() && !item.hasAttachments) || items.any { it.id == id }) return this
        return copy(items = items + item)
    }

    /** Removes [id] while it is still only queued; a steer already sent can't be taken back. */
    fun cancel(id: String): FollowUpQueue = copy(items = items.filterNot { it.id == id && it.cancellable })

    /** Marks [id] as being steered into [runId]; null when it can't be steered (gone or already sent). */
    fun beginSteer(id: String, runId: String): FollowUpQueue? {
        val item = items.firstOrNull { it.id == id } ?: return null
        if (!item.steerable) return null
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
            val needle = "\n" + item.steerInput + "\n"
            val unused = if (taken != null && item.inputId != null) {
                !(taken[item.inputId] ?: return@mapNotNull item)
            } else pending.contains(needle)
            if (!unused) return@mapNotNull null
            pending = pending.replaceFirst(needle, "\n")
            QueuedFollowUp(item.id, item.text, files = item.files)
        }
        return copy(items = next)
    }

    /**
     * Takes the next turn out of the queue. Text that waits together goes together. A message with a quote, photos or files is a
     * turn of its own, so the agent knows which words they came with. An in-flight steer must settle first.
     */
    fun drain(): Pair<FollowUpQueue, Batch>? {
        if (unresolved || admitting != null || items.isEmpty()) return null
        val count = items.indexOfFirst { it.hasAttachments || it.quote != null }.let { if (it < 0) items.size else maxOf(it, 1) }
        return copy(items = items.drop(count)) to Batch(items.take(count))
    }

    private fun replace(item: QueuedFollowUp) = copy(items = items.map { if (it.id == item.id) item else it })

    /** [body] is the request as first sent, without the photos: those are too large to keep with the queue. */
    @Serializable
    data class Batch(val items: List<QueuedFollowUp>, val body: JsonObject? = null) {
        val text: String get() = items.joinToString("\n") { it.text }
        val images: List<QueuedImage> get() = items.flatMap { it.images }
        val quote: MessageQuote? get() = items.singleOrNull()?.quote
        val files: List<FileRef> get() = items.flatMap { item -> item.files.map { it.ref } }
        val idempotencyKey: String get() = "followup-" + java.util.UUID.nameUUIDFromBytes(items.joinToString("+") { it.id }.toByteArray())
    }
}
