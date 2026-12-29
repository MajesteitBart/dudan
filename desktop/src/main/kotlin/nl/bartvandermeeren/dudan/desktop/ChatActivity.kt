package nl.bartvandermeeren.dudan.desktop

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.data.SessionSummary

enum class WorkState { Approval, Reconnecting, Stopping, Running, Background }

data class ChatWork(
    val state: WorkState,
    val since: Long,
    val request: String? = null,
    val question: String = "",
)

fun Conversation.work(activity: ChatEngine.Activity): ChatWork {
    val last = messages.lastOrNull()
    val approval = last?.approval
    val current = when {
        !activity.turn -> ChatWork(WorkState.Background, activity.since)
        last?.stopping == true -> ChatWork(WorkState.Stopping, activity.since)
        last?.reconnecting == true && approval == null -> ChatWork(WorkState.Reconnecting, activity.since)
        approval != null && approval.pendingChoice == null ->
            ChatWork(WorkState.Approval, activity.since, approval.requestId ?: approval.runId + approval.command)
        else -> ChatWork(WorkState.Running, activity.since)
    }
    val question = messages.lastOrNull { it.role == Role.User }?.text.orEmpty().trim().take(100)
    return current.copy(question = question)
}

/** Subscribe only to live work. Token deltas do not redraw the sidebar or Activity list. */
@OptIn(ExperimentalCoroutinesApi::class)
fun ChatEngine.liveWork(): Flow<Map<String, ChatWork>> = activity.flatMapLatest { active ->
    if (active.isEmpty()) flowOf(emptyMap())
    else combine(active.map { (id, task) ->
        conversation(id).map { id to it.work(task) }.distinctUntilChanged()
    }) { it.toMap() }
}.distinctUntilChanged()

enum class ActivityGroup { NeedsYou, InProgress, New, Saved }

data class ActivityRow(
    val id: String,
    val title: String,
    val mark: ChatMark,
    val work: ChatWork?,
    val unread: Boolean,
) {
    val group: ActivityGroup = when {
        work?.state == WorkState.Approval -> ActivityGroup.NeedsYou
        work != null -> ActivityGroup.InProgress
        unread -> ActivityGroup.New
        else -> ActivityGroup.Saved
    }
}

/** Each chat appears once. A saved chat with an approval always surfaces ahead of other work. */
fun activityRows(
    sessions: List<SessionSummary>,
    marks: ServerMarks,
    work: Map<String, ChatWork>,
): List<ActivityRow> {
    val byId = sessions.associateBy { it.id }
    val unreadIds = sessions.filter { ChatGroups.isUnread(it, marks.of(it.id), marks.baseline) }.map { it.id }
    val allIds = (work.keys + marks.chats.keys + unreadIds).distinct()
    return allIds.mapNotNull { id ->
        val mark = marks.of(id)
        val session = byId[id]
        if (session?.widgetOnly == true && id !in work) return@mapNotNull null
        val isUnread = session?.let { ChatGroups.isUnread(it, mark, marks.baseline) } ?: mark.unread
        if (id !in work && !isUnread && !mark.saved) return@mapNotNull null
        val title = session?.chatTitle.orEmpty().ifBlank { work[id]?.question.orEmpty() }.ifBlank { mark.title }
        val sortTime = work[id]?.since ?: maxOf(mark.changed, ((session?.lastActive ?: 0.0) * 1000).toLong())
        ActivityRow(id, title, mark, work[id], isUnread) to sortTime
    }.sortedWith(compareBy<Pair<ActivityRow, Long>> { it.first.group }.thenByDescending { it.second })
        .map { it.first }
}
