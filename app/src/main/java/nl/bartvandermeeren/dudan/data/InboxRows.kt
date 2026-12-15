package nl.bartvandermeeren.dudan.data

import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

internal enum class InboxGroup { Active, Inbox, Snoozed, Settled }

internal enum class SnoozeFor {
    Hour, Tomorrow, Monday;

    fun deadline(from: ZonedDateTime): Long {
        val date = when (this) {
            Hour -> return from.plusHours(1).toInstant().toEpochMilli()
            Tomorrow -> from.toLocalDate().plusDays(1)
            Monday -> from.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        }
        return date.atTime(9, 0).atZone(from.zone).toInstant().toEpochMilli()
    }
}

internal data class InboxRow(
    val id: String,
    val session: SessionSummary?,
    val mark: ChatMark,
    val work: ChatWork?,
) {
    val title = session?.displayTitle.orEmpty().ifBlank { work?.question.orEmpty() }.ifBlank { mark.title }
    val group = when {
        work != null -> InboxGroup.Active
        mark.placement == null -> InboxGroup.Inbox
        mark.placement.settled -> InboxGroup.Settled
        else -> InboxGroup.Snoozed
    }
    val preview = session?.displayPreview
    // A reply may have arrived on another device while the local process wasn't running.
    val hasNewMessages = mark.placement?.messageCount?.let { baseline ->
        session != null && !session.local && session.messageCount > baseline
    } == true
}

internal fun inboxRows(
    sessions: List<SessionSummary>,
    marks: Marks,
    work: Map<String, ChatWork>,
): Map<InboxGroup, List<InboxRow>> {
    val known = sessions.associateBy { it.id }
    val pending = marks.filterValues { it.placement != null || it.unread != null }
    return (known.keys + work.keys + pending.keys).map { id ->
        InboxRow(id, known[id], marks[id] ?: ChatMark(), work[id])
    }.groupBy { it.group }.mapValues { (group, rows) ->
        when (group) {
            InboxGroup.Active -> rows.sortedBy { it.work?.state }
            InboxGroup.Snoozed -> rows.sortedBy { it.mark.placement?.wakeAt }
            else -> rows
        }
    }
}
