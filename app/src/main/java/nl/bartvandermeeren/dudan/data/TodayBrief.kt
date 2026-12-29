package nl.bartvandermeeren.dudan.data

import java.time.Instant
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.UiMessage

internal const val TODAY_TAG = "\$dudan-today"
private const val JOB = "dudan-today"
private const val MARKER = "### Dudan Today"
private val taskLine = Regex("""- \[(.{1,300})]\(https://app\.todoist\.com/app/task/([a-zA-Z0-9_-]{1,80})\)""")

internal data class FocusTask(val id: String, val title: String)
internal data class TodayBrief(
    val source: String, val at: Long, val tasks: List<FocusTask>, val signal: String, val messageId: String? = null,
) {
    val revision get() = PushWakes.sha256("$source/$at")

    fun fresh(now: ZonedDateTime): Boolean =
        at <= now.toInstant().toEpochMilli() + 60_000 &&
            Instant.ofEpochMilli(at).atZone(now.zone).toLocalDate() == now.toLocalDate()
}

private fun String?.todayRequest() = this != null && startsWith(TODAY_TAG) &&
    (length == TODAY_TAG.length || this[TODAY_TAG.length].isWhitespace())

internal fun SessionSummary.todayJob() = jobId == JOB || (jobId == null && id == "task-$JOB")
internal fun SessionSummary.todaySource() = todayJob() || (!widgetOnly && preview.todayRequest())

/** The private snapshot stays outside Inbox, Latest messages and the widget's status and unread rows. */
internal fun todaySources(chats: List<WidgetChat>, sessions: List<SessionSummary>, marks: Marks): List<WidgetChat> {
    val snapshot = sessions.firstOrNull {
        it.widgetOnly && it.source == "dudan" && it.id == "task-$JOB" && it.todayJob()
    } ?: return chats
    val mark = marks[snapshot.id] ?: ChatMark()
    if (mark.muted || !mark.inInbox()) return chats
    return chats + WidgetChat(InboxRow(snapshot.id, snapshot, mark, null), ((snapshot.lastActive ?: 0.0) * 1000).toLong())
}

private fun parseBrief(source: String, at: Long, body: String): TodayBrief? {
    // An action can have a confirmation before the block. The entire suffix must match.
    if (MARKER !in body) return null
    val lines = body.takeLast(2048).trimEnd().lines()
    val start = lines.indexOfLast { it == MARKER }
    if (start < 0 || lines.lastIndex - start !in 1..3) return null
    val last = lines.last()
    if (!last.startsWith("Clark: ")) return null
    val signal = last.removePrefix("Clark: ").widgetText().ifEmpty { return null }
    val tasks = lines.subList(start + 1, lines.lastIndex).map { line ->
        val (title, id) = taskLine.matchEntire(line)?.destructured ?: return null
        FocusTask(id, title.widgetText().ifEmpty { return null })
    }
    if (tasks.distinctBy { it.id }.size != tasks.size) return null
    return TodayBrief(source, at, tasks, signal)
}

internal fun latestBrief(session: SessionSummary, messages: List<UiMessage>, now: ZonedDateTime): TodayBrief? {
    var requested = false
    var best: TodayBrief? = null
    for (message in messages) {
        if (message.role == Role.User) {
            requested = message.text.todayRequest()
            continue
        }
        if (message.role != Role.Assistant || message.state != MessageState.Done) continue
        val scheduled = message.scheduled
        val trusted = when {
            session.widgetOnly -> session.todayJob() && scheduled?.jobId == JOB
            scheduled != null -> session.todayJob() && (scheduled.jobId == null || scheduled.jobId == JOB)
            else -> session.todayJob() || requested
        }
        if (!trusted) continue
        val brief = parseBrief(session.id, message.finishedAtMs ?: continue, message.text) ?: continue
        if (brief.fresh(now) && brief.at >= (best?.at ?: 0)) {
            best = brief.copy(messageId = message.serverId?.takeIf { session.widgetOnly || session.latestDeliveryId != null })
        }
    }
    return best
}

internal suspend fun HermesApi.widgetTail(id: String, limit: Int): List<UiMessage> {
    val page = sessionTail(id, limit)
    check(page.sessionId == null || page.sessionId == id)
    return withContext(Dispatchers.Default) { HistoryMapper.map(page.messages) }
}

/** In memory for one account. Clark records admission in last_active, not when the
 * answer arrived. Even a run admitted yesterday may supply today's newest brief. */
internal class TodayBriefReader(private val api: HermesApi) {
    private val permits = Semaphore(3)
    private var cache = emptyMap<String, Pair<WidgetChat, TodayBrief>>()

    fun visible(chats: List<WidgetChat>, now: ZonedDateTime): TodayBrief? =
        chats.mapNotNull { chat ->
            if (chat.row.session?.todaySource() != true) null
            else cache[chat.row.id]?.second?.takeIf { it.fresh(now) }
        }.maxByOrNull { it.at }

    suspend fun read(
        chats: List<WidgetChat>, reload: Boolean = false, conversation: (String) -> List<UiMessage>,
    ): TodayBrief? = coroutineScope {
        val now = ZonedDateTime.now()
        val candidates = chats.filter { it.row.session?.todaySource() == true }
        val results = candidates.map { chat ->
            async {
                val session = checkNotNull(chat.row.session)
                val live = latestBrief(session, conversation(session.id), now)
                val previous = cache[session.id]?.takeIf { it.second.fresh(now) }
                val remote = when {
                    session.local -> null
                    !reload && previous?.first == chat -> previous.second
                    else -> try {
                        val messages = permits.withPermit { api.widgetTail(session.id, 40) }
                        latestBrief(session, messages, now)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // One unavailable source must not prevent a newer clearing answer.
                        previous?.second
                    }
                }
                listOfNotNull(remote, live).maxByOrNull { it.at }?.let { chat to it }
            }
        }.awaitAll().filterNotNull()
        cache = results.associateBy { it.first.row.id }
        results.maxByOrNull { it.second.at }?.second
    }
}
