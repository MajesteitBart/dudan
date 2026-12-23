package nl.bartvandermeeren.dudan.chat

import nl.bartvandermeeren.dudan.data.SessionSummary

/** Part of the chat list under one heading. Without [headed] its rows stand on their own, directly under the list's title. */
data class ChatSection<T>(val kind: Kind, val project: String?, val headed: Boolean, val rows: List<T>) {
    enum class Kind { Project, Other, Scheduled }

    val key: String get() = "$kind:${project.orEmpty().lowercase()}"
}

/**
 * Projects by name, then chats without one, then scheduled tasks. Rows keep their order inside a section, and
 * sections keep their place when a reply comes in. The server files chats under projects; see [SessionSummary.project].
 */
fun <T> chatSections(rows: List<T>, session: (T) -> SessionSummary?): List<ChatSection<T>> {
    val (scheduled, chats) = rows.partition { session(it)?.jobId != null }
    val (filed, other) = chats.partition { session(it)?.project != null }
    return buildList {
        filed.groupBy { session(it)?.project.orEmpty().lowercase() }.toSortedMap().values.forEach {
            add(ChatSection(ChatSection.Kind.Project, session(it.first())?.project, true, it))
        }
        if (other.isNotEmpty()) add(ChatSection(ChatSection.Kind.Other, null, filed.isNotEmpty(), other))
        if (scheduled.isNotEmpty()) add(ChatSection(ChatSection.Kind.Scheduled, null, true, scheduled))
    }
}
