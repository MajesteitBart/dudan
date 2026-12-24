package nl.bartvandermeeren.dudan.data

import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
internal data class PersonalTask(val text: String, val id: String = UUID.randomUUID().toString(), val done: Boolean = false)

@Serializable
internal data class TodayList(
    val tasks: List<PersonalTask> = emptyList(),
    val calendar: Boolean = false,
    val agentFirst: Boolean = true,
    val eventLimit: Int = 1,
    val hidden: HiddenSuggestions? = null,
) {
    val phoneCalendar get() = calendar && !agentFirst
    val maxEvents get() = eventLimit.coerceIn(1, 3)

    fun add(text: String): TodayList {
        val title = text.widgetText().take(240).trim()
        return if (title.isEmpty()) this else copy(tasks = listOf(PersonalTask(title)) + tasks)
    }

    // A replayed PendingIntent can complete the original task only, never toggle its replacement.
    fun check(id: String, done: Boolean) = copy(tasks = tasks.map { if (it.id == id) it.copy(done = done) else it })
}

// Only identifiers are saved. A new briefing can suggest the same task again.
@Serializable
internal data class HiddenSuggestions(val revision: String, val items: Set<String>)

internal fun TodayList.hideSuggestion(revision: String, item: String): TodayList {
    val previous = hidden?.takeIf { it.revision == revision }?.items.orEmpty()
    return copy(hidden = HiddenSuggestions(revision, previous + item))
}

internal fun TodayBrief.visibleSuggestions(hidden: HiddenSuggestions?): TodayBrief? {
    if (hidden == null || hidden.revision != revision) return this
    val remaining = tasks.filterNot { it.id in hidden.items }
    val line = if (HIDE_SIGNAL in hidden.items) "" else signal
    return if (remaining.isEmpty() && line.isEmpty()) null else copy(tasks = remaining, signal = line)
}

internal const val HIDE_SIGNAL = "@signal"

internal data class TodaySize(
    val messages: Int, val tasks: Int, val split: Boolean, val bar: Boolean, val signal: Boolean = false,
    val extraEvents: Int = 0,
) {
    val face get() = messages == 0 && !bar
}

internal const val TODAY_BAR_DP = 48
internal fun todaySpace(height: Float, bar: Boolean) = height - 4 - if (bar) TODAY_BAR_DP else 0

internal const val EVENT_DP = 48f
private const val TASK_DP = 36f
private const val REPLY_DP = 40f
private const val BRIEF_DP = 48f

internal fun todaySize(
    width: Float, height: Float, font: Float, briefTasks: Int? = null, events: Int = 0, showSignal: Boolean = briefTasks != null,
): TodaySize {
    if (width < 175) return TodaySize(0, 0, false, false)
    val scale = font.coerceIn(1f, 1.6f)
    if (height < 2 * EVENT_DP * scale + 6) return TodaySize(0, 0, false, true)
    val bar = todaySpace(height, true) >= 2 * EVENT_DP * scale
    val space = todaySpace(height, bar) / scale
    val split = width >= 500 && bar
    // Keep the date, briefing and an Inbox row. Alternate extra dates and tasks
    // so a longer agenda cannot consume the whole column on a compact launcher.
    var room = space - EVENT_DP - if (split) 0f else REPLY_DP
    val signal = showSignal && room >= BRIEF_DP
    if (signal) room -= BRIEF_DP
    var extra = 0
    var tasks = 0
    repeat(2) {
        if (extra + 1 < events && room >= EVENT_DP) {
            extra++
            room -= EVENT_DP
        }
        if (tasks < (briefTasks ?: 0) && room >= TASK_DP) {
            tasks++
            room -= TASK_DP
        }
    }
    val messages = if (split) (space / REPLY_DP).toInt() else 1 + (room / REPLY_DP).toInt()
    return TodaySize(messages, tasks, split, bar, signal, extra)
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

internal fun todayChats(chats: List<WidgetChat>): List<WidgetChat> {
    val inbox = todayStatusChats(chats).filter { it.row.group == InboxGroup.Inbox && it.row.session != null }
    return inbox.filter { it.row.mark.priority || it.row.mark.unread != null }
        .ifEmpty { inbox.filter { it.row.session?.jobId == null } }
}

internal fun InboxRow.todayTitle(): String? = session?.title?.trim()?.takeUnless {
    it.isBlank() || it.startsWith(TODAY_TAG) || it.contains("dudan://")
}?.widgetText()

internal data class Appointment(val title: String, val start: Long, val end: Long, val eventId: Long)
internal fun List<Appointment>.occurrence(eventId: Long, begin: Long) =
    find { it.eventId == eventId && it.start == begin }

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
    val task = TASK_DP * scale
    val reply = REPLY_DP * scale
    val inbox = maxOf(1, entries) * reply
    val agendaRoom = space - tasks * task - extraEvents * EVENT_DP * scale - if (split) 0f else inbox
    val date = minOf(66f * scale, agendaRoom - if (signal) BRIEF_DP * scale else 0f)
    val briefing = if (signal) minOf(68f * scale, agendaRoom - date) else 0f
    val headingRoom = if (split) space - inbox else agendaRoom - date - briefing
    val heading = (if (split) 34f else 30f) * scale
    return TodayHeights(date, briefing, task, if (headingRoom >= heading) heading else 0f, reply)
}
