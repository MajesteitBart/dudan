package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.chat.ChatFiling
import nl.bartvandermeeren.dudan.chat.jobMarkId
import nl.bartvandermeeren.dudan.data.Placement
import nl.bartvandermeeren.dudan.data.PlacementJournal
import nl.bartvandermeeren.dudan.data.PlacementRequest
import nl.bartvandermeeren.dudan.data.PlacementSnapshot
import nl.bartvandermeeren.dudan.data.PlacementSync
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.SeenMarks
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the chat list remembers about one chat beside what Hermes keeps (its title and pin). */
@Serializable
data class ChatMark(
    /** The chat's last activity (Hermes' clock, in seconds) when it was last on screen. */
    val seen: Double? = null,
    /** Marked unread by hand, or by a snooze that ran out. */
    val unread: Boolean = false,
    /** The chat's last activity when it was settled; anything newer brings it back. */
    val settled: Double? = null,
    val settledCount: Int? = null,
    /** Android settles against a message count, never against a desktop timestamp. */
    val remoteSettled: Boolean = false,
    /** When the snooze ends, in epoch milliseconds. */
    val snoozedUntil: Long? = null,
    val saved: Boolean = false,
    val muted: Boolean = false,
    val changed: Long = 0L,
    val title: String = "",
    /** The group the user put the chat in, empty for none. Null leaves it to the server. */
    val group: String? = null,
) {
    val isEmpty: Boolean
        get() = seen == null && !unread && settled == null && settledCount == null &&
            !remoteSettled && snoozedUntil == null && !saved && !muted && group == null
}

/** One server's marks. Chats active after [baseline] that were never on screen count as unread. */
@Serializable
data class ServerMarks(
    val baseline: Double? = null,
    val chats: Map<String, ChatMark> = emptyMap(),
    val journal: PlacementJournal = PlacementJournal(),
    val promoted: String? = null,
    val scheduled: String? = null,
    val announced: List<String> = emptyList(),
) {
    fun of(id: String): ChatMark = chats[id] ?: ChatMark()

    fun grouped(): Set<String> = chats.filterValues { !it.group.isNullOrEmpty() }.keys

    fun filing(sessions: List<SessionSummary>) =
        ChatFiling(chats.mapNotNull { (id, mark) -> mark.group?.let { id to it } }.toMap(), sessions)
}

/**
 * Read state stays local. Placement edits and their durable outbox are one atomic snapshot
 * per credential. A late reply cannot touch another account.
 */
class ChatMarks(private val dir: File, private val scope: CoroutineScope) {
    @Serializable
    private data class Stored(val servers: Map<String, ServerMarks> = emptyMap())

    private val file = File(dir, "chats.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val lock = Mutex()
    private var pendingWrite: Job? = null

    /** Wait for the last snapshot before closing this profile. */
    suspend fun flush() {
        pendingWrite?.join()
    }

    // Changed on the Swing thread, written on an IO thread.
    @Volatile private var stored: Stored = runCatching { json.decodeFromString<Stored>(file.readText()) }.getOrElse { Stored() }
    private var server = ""
    private var paired = false
    val sync = PlacementSync()

    private val _current = MutableStateFlow(ServerMarks())
    /** The marks of the server set with [use]. */
    val current: StateFlow<ServerMarks> = _current.asStateFlow()

    /** Switches to [serverUrl]'s marks. */
    fun use(serverUrl: String, pairedRelay: Boolean = false) {
        paired = pairedRelay
        server = serverUrl
        _current.value = stored.servers[serverUrl] ?: ServerMarks()
    }

    /** Starts counting unread chats from [lastActive]: what came before the first list stays read. */
    fun startUnreadFrom(lastActive: Double) {
        if (_current.value.baseline == null) change { it.copy(baseline = lastActive) }
    }

    fun checked(seen: SeenMarks, receipts: List<String> = emptyList()) {
        if (server != seen.server) return
        change { it.copy(scheduled = seen.encode(), announced = (it.announced + receipts).distinct().takeLast(200)) }
    }

    /** The chat was on screen up to [lastActive], Hermes' time. Without one it's only no longer unread. */
    fun seen(id: String, lastActive: Double?) {
        val mark = _current.value.of(id)
        val upTo = listOfNotNull(mark.seen, lastActive).maxOrNull()
        if (!mark.unread && mark.seen == upTo) return
        update(id) { it.copy(seen = upTo, unread = false) }
    }

    fun markUnread(id: String, title: String = "") = update(id, title) {
        it.copy(unread = true, changed = System.currentTimeMillis())
    }

    fun toggleSaved(id: String, title: String = "") = update(id, title) {
        it.copy(saved = !it.saved, changed = System.currentTimeMillis())
    }

    fun toggleMuted(id: String, title: String = "") = update(id, title) {
        it.copy(muted = !it.muted, changed = System.currentTimeMillis())
    }

    /** Puts chats in groups, by ID; see [ChatFiling]. */
    fun file(groups: Map<String, String?>) =
        change { marks -> groups.entries.fold(marks) { all, (id, group) -> all.updated(id, "") { it.copy(group = group) } } }

    fun settle(id: String, lastActive: Double?, messageCount: Int? = null) =
        move(id, Placement(messageCount = messageCount), lastActive)

    fun unsettle(id: String) = move(id, null)
    fun snooze(id: String, untilMs: Long) = move(id, Placement(wakeAt = untilMs))
    fun unsnooze(id: String) = move(id, null)

    private fun ChatMark.placed(value: Placement?, lastActive: Double? = null) = copy(
        settled = if (value != null && value.wakeAt == null && !paired) lastActive ?: 0.0 else null,
        remoteSettled = paired && value != null && value.wakeAt == null,
        settledCount = value?.messageCount,
        snoozedUntil = value?.wakeAt,
    )

    private fun move(id: String, value: Placement?, lastActive: Double? = null) {
        change { marks ->
            val next = marks.of(id).placed(value, lastActive)
            marks.copy(
                chats = if (next.isEmpty) marks.chats - id else marks.chats + (id to next),
                journal = if (paired && !id.startsWith("task:")) marks.journal.edit(id, value) else marks.journal,
            )
        }
        if (paired && !id.startsWith("task:")) sync.refresh()
    }

    suspend fun exchange(account: String, send: suspend (PlacementRequest) -> PlacementSnapshot) {
        if (!paired || server != account) return
        val journal = current.value.journal.prepare()
        if (journal != current.value.journal) {
            change { it.copy(journal = journal) }
            flush()
            if (server != account) return
        }
        val sent = journal.request()
        val snapshot = send(sent)
        if (!snapshot.ready || server != account || !paired) return
        val now = System.currentTimeMillis()
        change { marks ->
            val chats = marks.chats.toMutableMap()
            val merged = marks.journal.merge(sent, snapshot) { id, value ->
                val old = marks.of(id)
                val next = old.placed(value?.live(now))
                if (next.isEmpty) chats.remove(id) else chats[id] = next
            }
            if (merged.pending.isNotEmpty() && merged != marks.journal) sync.refresh()
            marks.copy(chats = chats, journal = merged)
        }
    }

    /** Keep read state with the promoted conversation and move its original mute and snooze once. */
    fun promote(id: String) {
        if (!id.startsWith("task-") || current.value.promoted == id) return
        val job = jobMarkId(id.removePrefix("task-"), id)
        change { marks ->
            val old = marks.of(id)
            marks.copy(promoted = id).updated(job, old.title) {
                it.copy(muted = old.muted || it.muted, snoozedUntil = old.snoozedUntil ?: it.snoozedUntil)
            }.updated(id, "") {
                it.placed(null).copy(muted = false, group = null)
            }
        }
    }

    fun newActivity(sessions: List<SessionSummary>) {
        if (!paired) return
        sessions.filterNot { it.local }.forEach { chat ->
            val mark = current.value.of(chat.id)
            if (mark.remoteSettled && mark.settledCount != null && chat.messageCount > mark.settledCount) {
                unsettle(chat.id)
            }
        }
    }

    /** Brings back chats whose snooze ran out by [nowMs], as unread, so they stand out in the list. */
    fun wake(nowMs: Long) {
        val due = _current.value.chats.filterValues { it.snoozedUntil != null && it.snoozedUntil <= nowMs }.keys
        if (due.isEmpty()) return
        change { marks ->
            due.fold(marks) { all, id ->
                all.updated(id, "") { it.copy(snoozedUntil = null, unread = it.unread || !id.startsWith("task:")) }
            }
        }
    }

    fun forget(id: String) = change { it.copy(chats = it.chats - id) }

    private fun update(id: String, title: String = "", transform: (ChatMark) -> ChatMark) = change { it.updated(id, title, transform) }

    private fun ServerMarks.updated(id: String, title: String, transform: (ChatMark) -> ChatMark): ServerMarks {
        val old = of(id)
        val raw = transform(old)
        val next = if (raw.isEmpty) ChatMark() else raw.copy(title = title.ifBlank { old.title }.take(100))
        return copy(chats = if (next.isEmpty) chats - id else chats + (id to next))
    }

    private fun change(transform: (ServerMarks) -> ServerMarks) {
        if (server.isEmpty()) return
        val next = transform(_current.value)
        if (next == _current.value) return
        _current.value = next
        stored = stored.copy(servers = stored.servers + (server to next))
        val snapshot = stored
        pendingWrite = scope.launch(Dispatchers.IO) {
            lock.withLock {
                // The newest state wins: a write queued behind this one carries a later snapshot.
                if (snapshot !== stored) return@withLock
                runCatching {
                    dir.mkdirs()
                    val temp = File(dir, "chats.json.tmp")
                    temp.writeText(json.encodeToString(Stored.serializer(), snapshot))
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
}
