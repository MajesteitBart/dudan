package nl.bartvandermeeren.dudan.data

import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.voice.SpeechText

internal data class WidgetMessage(val text: String, val at: Long, val sent: Boolean = false)

internal fun String.widgetText() = take(1200).replace(Regex("\\s+"), " ").trim()

/** Keep tools, reasoning, partial streams and hidden transport rows out of the launcher. */
internal fun latestMessage(id: String, messages: List<UiMessage>, fallback: Long, photo: String): WidgetMessage? {
    for (message in messages.asReversed()) {
        if (message.state != MessageState.Done) continue
        val body = SpeechText.fromMarkdown(message.text.take(2000)).ifBlank {
            message.attachments.firstOrNull { it.sessionId == id }?.name
                ?: message.files.firstOrNull()?.name
                ?: if (message.images.isNotEmpty()) photo else message.text.take(200).trim('`', ' ', '\n')
        }.widgetText()
        if (body.isNotEmpty()) return WidgetMessage(body, message.finishedAtMs ?: fallback, message.role == Role.User)
    }
    return null
}

internal data class WidgetChat(val row: InboxRow, val at: Long) {
    val revision = Triple(row.session?.lastActive, row.session?.let { it.messageCount to it.runCount }, row.mark.changed)
}

/** The drawer may put pinned chats first. Placement and mute still apply to this public surface. */
internal fun widgetChats(
    sessions: List<SessionSummary>, marks: Marks, work: Map<String, ChatWork>, limit: Int = Int.MAX_VALUE,
    allChannels: Boolean = false,
): List<WidgetChat> = inboxRows(sessions, marks, work).values.flatten().mapNotNull { row ->
    if (row.mark.muted || !row.mark.inInbox()) return@mapNotNull null
    val session = row.session
    // Clark answers source=api_server with source=dudan and omits message_count.
    // Filter after merging marks and active work so neither can bring hidden channels back.
    if (!allChannels) {
        // The server can already have filtered the list. An orphaned mark/work item
        // has no evidence of channel visibility and must never trigger a tail request.
        if (session == null) return@mapNotNull null
        if (session.source != null && session.source != "api_server" && session.source != "dudan") return@mapNotNull null
    }
    val clarkContent = session?.source == "dudan" &&
        ((session.runCount ?: 0) > 0 || !session.preview.isNullOrBlank() || session.jobId != null)
    if (row.work == null && row.mark.unread == null && (session?.messageCount ?: 0) <= 0 && !clarkContent)
        return@mapNotNull null
    val at = maxOf(
        ((row.session?.lastActive ?: 0.0) * 1000).toLong(),
        row.work?.since ?: 0L,
        row.mark.changed.takeIf { row.mark.unread != null } ?: 0L,
    )
    WidgetChat(row, at)
}.sortedByDescending { it.at }.take(limit)

internal enum class WidgetMode { PriorityFirst, PriorityOnly, Latest }

/** Choose the rows before fetching message tails. Each launcher size can have a different page. */
internal data class WidgetPage(
    val rows: List<WidgetChat>,
    val page: Int = 0,
    val pages: Int = 1,
)

// Header, bottom padding and the launcher insets included in some reported sizes.
// These estimates budget text lines. LinearLayout weights divide the actual host height.
private const val RESERVED_DP = 48 + 6 + 16

internal fun widgetPage(
    newest: List<WidgetChat>, mode: WidgetMode, height: Float, fontScale: Float, requestedPage: Int,
): WidgetPage {
    val space = (height - RESERVED_DP) / fontScale
    val capacity = (space / 56).toInt().coerceIn(1, 6)
    if (mode == WidgetMode.Latest) return WidgetPage(newest.take(capacity))
    val priority = newest.filter { it.row.mark.priority }
    if (mode == WidgetMode.PriorityOnly || priority.size > capacity) {
        val pages = ((priority.size + capacity - 1) / capacity).coerceAtLeast(1)
        val page = requestedPage.coerceIn(0, pages - 1)
        return WidgetPage(priority.drop(page * capacity).take(capacity), page, pages)
    }
    // Reserve room for a third preview line when there is space after the latest ordinary chat.
    val ordinary = newest.filterNot { it.row.mark.priority }
    val remaining = ((space - 92 * priority.size) / 56).toInt().coerceAtLeast(1)
    return WidgetPage((priority.take(capacity) + ordinary.take(remaining)).take(capacity))
}

internal fun widgetRowHeight(
    mode: WidgetMode, height: Float, fontScale: Float, rows: Int, priorities: Int, priority: Boolean,
): Float {
    val space = (height - RESERVED_DP).coerceAtLeast(0f)
    val even = space / rows.coerceAtLeast(1)
    if (mode == WidgetMode.PriorityOnly) return even
    if (mode == WidgetMode.Latest || priorities == 0) return even.coerceAtMost(90 * fontScale)
    if (priorities == rows) return even
    val normal = (space - priorities * 92 * fontScale) / (rows - priorities)
    val ordinary = normal.coerceIn(minOf(56 * fontScale, even), minOf(even, 74 * fontScale))
    return if (priority) (space - ordinary * (rows - priorities)) / priorities else ordinary
}
