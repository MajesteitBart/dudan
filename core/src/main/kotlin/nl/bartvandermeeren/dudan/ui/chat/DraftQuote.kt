package nl.bartvandermeeren.dudan.ui.chat

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.MessageQuote

/** Surrounding text is only for the preview. The agent gets the excerpt, comment and reply. */
data class DraftQuote(
    val messageId: String,
    val excerpt: String,
    val before: String = "",
    val after: String = "",
    val comment: String = "",
    val fileName: String? = null,
    val reference: MessageQuote? = null,
    val ambiguous: Boolean = false,
    val sourceDigest: String? = null,
    val unavailable: Boolean = false,
    val checking: Boolean = false,
) {
    /** Server references travel separately. Only words the author wrote belong in the instruction. */
    fun withReply(reply: String, commentLabel: String, replyLabel: String): String = buildString {
        if (reference != null) {
            if (comment.isNotBlank()) append(comment.trim())
            if (isNotEmpty() && reply.isNotBlank()) append("\n\n")
            append(reply)
            return@buildString
        }
        fileName?.let { append("> $it\n") }
        append(excerpt.lineSequence().joinToString("\n") { "> $it" })
        if (comment.isNotBlank()) append("\n\n$commentLabel: " + comment.trim())
        if (reply.isNotBlank()) append("\n\n$replyLabel: $reply")
    }

    companion object {
        fun from(messageId: String, excerpt: String, visible: String): DraftQuote {
            val start = visible.indexOf(excerpt)
            // Don't show the wrong sentence when a phrase occurs more than once.
            if (start < 0 || start != visible.lastIndexOf(excerpt)) return DraftQuote(messageId, excerpt)
            val end = start + excerpt.length
            val left = visible.substring(0, start).substringAfterLast('\n')
            val right = visible.substring(end).substringBefore('\n')
            return DraftQuote(
                messageId, excerpt,
                before = if (left.length <= 80) left else "\u2026" + left.takeLast(80).substringAfter(' '),
                after = if (right.length <= 80) right else right.take(80).substringBeforeLast(' ') + "\u2026",
            )
        }
    }
}

/** A local identifier anchors the preview only. Steers, file excerpts and unfinished rows have no source. */
class ReplySource private constructor(
    private val sessionId: String,
    private val serverId: String,
    private val message: UiMessage,
) {
    fun whole(): DraftQuote = DraftQuote(
        message.id, message.text, reference = MessageQuote(sessionId, serverId, message.text, whole = true),
        sourceDigest = digest(message.text),
    )

    fun selection(excerpt: String, visible: String): DraftQuote =
        DraftQuote.from(message.id, excerpt, visible).copy(
            reference = MessageQuote(sessionId, serverId, excerpt),
            ambiguous = visible.indexOf(excerpt) != visible.lastIndexOf(excerpt),
            sourceDigest = digest(message.text),
        )

    companion object {
        fun forMessage(enabled: Boolean, sessionId: String, message: UiMessage): ReplySource? {
            val serverId = message.serverId?.takeIf { it.isNotBlank() } ?: return null
            if (!enabled || message.state != MessageState.Done || message.text.isBlank()) return null
            return ReplySource(sessionId, serverId, message)
        }
    }
}

/** Restore an exact passage when returning from a link, even when new messages arrived meanwhile. */
data class MessagePosition(val sessionId: String, val id: String, val offset: Int = 0)

class MessageReplies(private val source: ReplySource, private val reply: (DraftQuote, Boolean) -> Unit) {
    fun whole(newChat: Boolean) = reply(source.whole(), newChat)
    fun select(excerpt: String, visible: String, newChat: Boolean) = reply(source.selection(excerpt, visible), newChat)
}

private fun digest(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    .joinToString("") { "%02x".format(it) }

/** Stored alongside the encrypted text draft, only in existing chats. Never trust a cached preview on restore. */
@Serializable
data class SavedReply(val quote: MessageQuote, val sourceDigest: String, val comment: String) {
    fun restore(sessionId: String, row: UiMessage?): DraftQuote? {
        if (row == null || quote.sessionId != sessionId || quote.messageId != row.serverId ||
            row.state != MessageState.Done || sourceDigest != digest(row.text)) return null
        return DraftQuote(row.id, quote.excerpt, comment = comment, reference = quote, sourceDigest = sourceDigest)
    }

    companion object {
        fun encode(sessionId: String, draft: DraftQuote?): String {
            val ref = draft?.reference?.takeIf { it.sessionId == sessionId } ?: return ""
            return Json.encodeToString(SavedReply(ref, draft.sourceDigest ?: return "", draft.comment))
        }

        fun decode(encoded: String): SavedReply? =
            if (encoded.isBlank()) null else runCatching { Json.decodeFromString<SavedReply>(encoded) }.getOrNull()
    }
}
