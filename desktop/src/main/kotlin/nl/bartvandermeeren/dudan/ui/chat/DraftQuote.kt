package nl.bartvandermeeren.dudan.ui.chat

/** Surrounding text is only for the preview. The agent gets the excerpt, comment and reply. */
internal data class DraftQuote(
    val messageId: String,
    val excerpt: String,
    val before: String = "",
    val after: String = "",
    val comment: String = "",
    val fileName: String? = null,
) {
    fun withReply(reply: String, commentLabel: String, replyLabel: String): String = buildString {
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
                messageId,
                excerpt,
                before = if (left.length <= 80) left else "\u2026" + left.takeLast(80).substringAfter(' '),
                after = if (right.length <= 80) right else right.take(80).substringBeforeLast(' ') + "\u2026",
            )
        }
    }
}
