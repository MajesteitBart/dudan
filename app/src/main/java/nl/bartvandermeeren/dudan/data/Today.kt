package nl.bartvandermeeren.dudan.data

import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
internal data class PersonalTask(val text: String, val id: String = UUID.randomUUID().toString(), val done: Boolean = false)

@Serializable
internal data class TodayList(val tasks: List<PersonalTask> = emptyList(), val calendar: Boolean = false, val agentFirst: Boolean = true) {
    fun add(text: String): TodayList {
        val title = text.widgetText().take(240).trim()
        return if (title.isEmpty()) this else copy(tasks = listOf(PersonalTask(title)) + tasks)
    }

    // A replayed PendingIntent can complete the original task only, never toggle its replacement.
    fun check(id: String, done: Boolean) = copy(tasks = tasks.map { if (it.id == id) it.copy(done = done) else it })
}

internal data class TodaySize(
    val messages: Int, val tasks: Int, val split: Boolean, val bar: Boolean, val signal: Boolean = false,
) {
    val face get() = messages == 0 && !bar
}

internal const val TODAY_BAR_DP = 48
internal fun todaySpace(height: Float, bar: Boolean) = height - 4 - if (bar) TODAY_BAR_DP else 0

internal fun todaySize(width: Float, height: Float, font: Float, briefTasks: Int? = null): TodaySize {
    if (width < 175) return TodaySize(0, 0, false, false)
    val row = 48 * font.coerceIn(1f, 1.6f)
    if (height < 2 * row + 6) return TodaySize(0, 0, false, true)
    val bar = todaySpace(height, true) >= 2 * row
    val space = todaySpace(height, bar)
    val split = width >= 500 && bar
    // Keep the date and one Inbox row reachable before filling the rest.
    val slots = (space / row).toInt() - if (split) 1 else 2
    val signal = briefTasks != null && slots >= 1
    val tasks = if (signal) minOf(briefTasks, slots - 1) else 0
    val agenda = if (split) 0 else 1 + tasks + if (signal) 1 else 0
    val messages = ((space - agenda * row) / row).toInt().coerceIn(1, 5)
    return TodaySize(messages, tasks, split, bar, signal)
}

// Keep active work available for the status face, separate from the Inbox list.
internal fun todayStatusChats(chats: List<WidgetChat>) = chats.filter {
    // The brief gets its own surface. Keep active requests here for approvals and progress.
    it.row.work != null || it.row.session?.todaySource() != true
}.sortedBy { chat ->
    when {
        chat.row.work?.state == WorkState.Approval -> 0
        chat.row.mark.priority -> 1
        chat.row.work != null -> 2
        chat.row.mark.unread != null -> 3
        else -> 4
    }
}

internal fun todayChats(chats: List<WidgetChat>) = todayStatusChats(chats).filter {
    it.row.group == InboxGroup.Inbox && it.row.session != null && it.row.session.jobId == null
}

internal fun InboxRow.todayTitle(): String? = session?.title?.trim()?.takeUnless {
    it.isBlank() || it.startsWith(TODAY_TAG) || it.contains("dudan://")
}?.widgetText()

internal data class Appointment(val title: String, val start: Long, val end: Long)
internal enum class Pose { Idle, Question, Meeting, Working, Reply, Sleep }

internal fun todayPose(now: ZonedDateTime, chats: List<WidgetChat>, event: Appointment?): Pose {
    val time = now.toInstant().toEpochMilli()
    return when {
        chats.any { it.row.work?.state == WorkState.Approval } -> Pose.Question
        event != null && event.start - time in 0..MEETING_WINDOW -> Pose.Meeting
        chats.any { it.row.work != null } -> Pose.Working
        now.hour >= 23 || now.hour < 7 -> Pose.Sleep
        chats.any { it.row.mark.unread != null } -> Pose.Reply
        else -> Pose.Idle
    }
}

internal const val MEETING_WINDOW = 15 * 60_000L

internal data class TodayHeights(
    val date: Float, val signal: Float, val task: Float, val heading: Float, val reply: Float,
)

// Budget each column separately. Extra height belongs to the date and briefing, never to gaps
// between adjacent list items. On a short widget the timestamp can share the briefing line.
internal fun TodaySize.heights(space: Float, font: Float, entries: Int): TodayHeights {
    val scale = font.coerceIn(1f, 1.6f)
    val task = 36f * scale
    val reply = 40f * scale
    val inbox = maxOf(1, entries) * reply
    val agendaRoom = space - tasks * task - if (split) 0f else inbox
    val date = minOf(66f * scale, agendaRoom - if (signal) 48f * scale else 0f)
    val briefing = if (signal) minOf(68f * scale, agendaRoom - date) else 0f
    val headingRoom = if (split) space - inbox else agendaRoom - date - briefing
    val heading = (if (split) 34f else 30f) * scale
    return TodayHeights(date, briefing, task, if (headingRoom >= heading) heading else 0f, reply)
}
