package nl.bartvandermeeren.dudan.chat

import nl.bartvandermeeren.dudan.data.SessionSummary

/** Part of the chat list under one heading. Without [headed] its rows stand on their own, directly under the list's title. */
data class ChatSection<T>(val kind: Kind, val project: String?, val headed: Boolean, val rows: List<T>) {
    enum class Kind { Project, Other, Scheduled }

    val key: String get() = "$kind:${project.orEmpty().lowercase()}"
}

/** Only ordinary sidebar chats can be filed. A server role takes precedence over old local marks. */
val SessionSummary.canFile: Boolean get() = !mainChat && !widgetOnly && !jobHistory

/** A promoted task chat keeps its ID. Its old mute and snooze belong to the job alone. */
fun jobMarkId(jobId: String, mainChatId: String?): String =
    if (mainChatId == "task-$jobId") "task:$jobId" else "task-$jobId"

/** Jobs without an old chat need a local preference, never a placeholder chat in the sidebar. */
fun List<SessionSummary>.jobPreference(jobId: String): String {
    val main = firstOrNull { it.mainChat }?.id
    val legacy = firstOrNull { it.jobHistory && it.jobId == jobId }
    return if (legacy != null) jobMarkId(jobId, main) else "task:$jobId"
}

/** Keep removed schedules and their previous conversations reachable, even without a current job entry. */
fun List<SessionSummary>.previousTaskChats(query: String): List<SessionSummary> =
    filter { it.jobHistory && !it.mainChat && !it.widgetOnly && matchesWords(query, it.displayTitle, it.jobId, it.preview) }

/**
 * The group a chat belongs to. What the user chose wins: a group's name, or an empty one for no group. Otherwise it's the
 * project the server filed the chat under, which leaves results of scheduled tasks alone.
 */
private fun groupOf(chosen: String?, session: SessionSummary?): String? =
    if (session?.canFile == false) null else (chosen ?: session?.filed)?.ifEmpty { null }

private val SessionSummary.filed get() = project.takeIf { canFile && jobId == null }

/**
 * Groups by name, then chats without one, then scheduled tasks. Rows keep their order inside a section, and
 * sections keep their place when a reply comes in. For [chosen], see [ChatFiling].
 */
fun <T> chatSections(rows: List<T>, chosen: (T) -> String?, session: (T) -> SessionSummary?): List<ChatSection<T>> {
    fun group(row: T) = groupOf(chosen(row), session(row))
    val (filed, rest) = rows.filter { session(it)?.canFile != false }.partition { group(it) != null }
    val (scheduled, other) = rest.partition { session(it)?.jobId != null }
    return buildList {
        filed.groupBy { group(it).orEmpty().lowercase() }.toSortedMap().values.forEach {
            add(ChatSection(ChatSection.Kind.Project, group(it.first()), true, it))
        }
        if (other.isNotEmpty()) add(ChatSection(ChatSection.Kind.Other, null, filed.isNotEmpty(), other))
        if (scheduled.isNotEmpty()) add(ChatSection(ChatSection.Kind.Scheduled, null, true, scheduled))
    }
}

/**
 * The groups in the chat list and what the user can change about them. A group exists as long as it holds a chat.
 * [chosen] maps chat IDs to where the user put them. The functions here return what to change in it: a group's name,
 * an empty one for a chat the user took out of every group, or null to leave the chat to the server again.
 */
class ChatFiling(private val chosen: Map<String, String>, sessions: List<SessionSummary>) {
    private val sessions = sessions.associateBy { it.id }
    private val groups: Map<String, String> = buildMap {
        for (id in this@ChatFiling.sessions.keys + chosen.keys) groupOf(chosen[id], this@ChatFiling.sessions[id])?.let { put(id, it) }
    }

    val names: List<String> = groups.values.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

    fun of(id: String): String? = groups[id]

    fun members(name: String): Set<String> = groups.filterValues { it.equals(name, ignoreCase = true) }.keys.toSet()

    /** The user made this group. The others get their name and new chats from the server. */
    fun own(name: String): Boolean = sessions.values.none { it.filed.equals(name, ignoreCase = true) }

    /** Moves a chat to the group [name], or out of every group. */
    fun move(id: String, name: String?): Map<String, String?> = if (sessions[id]?.canFile == false || of(id) == name) emptyMap() else mapOf(id to name.orEmpty())

    /** Makes [picked] the chats of [group], now called [name]. Without a [group] it's a new one. */
    fun edit(group: String?, name: String, picked: Set<String>): Map<String, String?> {
        // A name that is taken means that group, however it's spelled.
        val called = names.firstOrNull { it != group && it.equals(name, ignoreCase = true) } ?: name
        val left = group?.let(::members).orEmpty() - picked
        // A chat goes back to the project it has. One without can still get this very group from the server, so it stays out.
        fun hasOther(id: String) = sessions[id]?.filed.let { it != null && !it.equals(group, ignoreCase = true) }
        return left.associateWith { if (hasOther(it)) null else "" } +
            picked.filter { sessions[it]?.canFile != false && of(it) != called }.associateWith { called }
    }

    companion object {
        const val NAME_LENGTH = 40

        /** A group's name as the user typed it, on one line and short enough for a heading. */
        fun name(typed: String): String = typed.trim().replace(Regex("""\s+"""), " ").take(NAME_LENGTH).trim()
    }
}
