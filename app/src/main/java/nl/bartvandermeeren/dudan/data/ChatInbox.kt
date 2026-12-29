package nl.bartvandermeeren.dudan.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.jobMarkId

internal enum class Arrival { Reply, Background, Scheduled }

/** A missing placement means Inbox. Settling has no deadline and ends on the next delivery. */
@Serializable
internal data class InboxPlacement(
    val wakeAt: Long? = null,
    val messageCount: Int? = null,
) {
    val settled get() = wakeAt == null
}

@Serializable
internal data class ChatMark(
    val saved: Boolean = false,
    val muted: Boolean = false,
    val unread: Arrival? = null,
    val changed: Long = 0,
    val title: String = "",
    val messageId: String? = null,
    val placement: InboxPlacement? = null,
    val priorityUntil: Long? = null,
    /** The group the user put the chat in, empty for none. Null leaves it to the server. */
    val group: String? = null,
) {
    val priority get() = priorityUntil != null
    val empty get() = !saved && !muted && unread == null && placement == null && !priority && group == null

    fun inInbox(now: Long = System.currentTimeMillis()) =
        placement == null || (placement.wakeAt != null && placement.wakeAt <= now)

    fun wakeSettled() = if (placement?.settled == true) copy(placement = null) else this

    fun received(kind: Arrival, now: Long, id: String? = null) =
        wakeSettled().copy(unread = kind, changed = maxOf(now, changed + 1), messageId = id)

    // A cached chat may still be missing a remote update, particularly after an offline resume.
    fun visibleIn(chat: Conversation): Boolean {
        if (unread == null || !chat.loaded || chat.loading || chat.loadError != null) return false
        if (messageId == null) return true
        return when (unread) {
            Arrival.Scheduled -> chat.messages.any { it.id == messageId && it.scheduled != null }
            Arrival.Background -> chat.messages.any { it.id == messageId && it.role == Role.Background }
            Arrival.Reply -> chat.messages.lastOrNull { it.role == Role.Assistant && it.scheduled == null && !it.isStreaming }
                ?.let { replyReceipt(it.text, it.attachments.map { file -> file.name }) == messageId } == true
        }
    }

    // A slow tap on an older activity must never dismiss a newer delivery.
    fun read(revision: Long) = if (revision == changed) copy(unread = null, messageId = null) else this
}

// The run status has no transcript row ID. Keep a fingerprint instead of persisting the reply.
internal fun replyReceipt(text: String?, files: List<String>) =
    PushWakes.sha256(text.orEmpty().trim() + "\u0000" + files.joinToString("\u0000"))

internal typealias Marks = Map<String, ChatMark>

internal fun Marks.nextPriorityExpiry() = values.minOfOrNull { it.priorityUntil ?: Long.MAX_VALUE }
    ?.takeUnless { it == Long.MAX_VALUE }

/** Expired reminders are dropped from the observed index even when no network update arrives. */
internal fun Marks.atTime(now: Long): Marks = mapNotNull { (id, mark) ->
    var current = if (mark.placement != null && mark.inInbox(now)) mark.copy(placement = null) else mark
    if (mark.priorityUntil != null && mark.priorityUntil <= now) current = current.copy(priorityUntil = null)
    if (current.empty) null else id to current
}.toMap()

internal fun Marks.updateMark(id: String, title: String, change: (ChatMark) -> ChatMark): Marks {
    val old = get(id) ?: ChatMark()
    val next = change(old)
    if (next.empty) return if (id in this) this - id else this
    if (next == old) return this
    return this + (id to next.copy(title = title.ifBlank { old.title }.take(100)))
}

/** Puts chats in groups, by ID; see [nl.bartvandermeeren.dudan.chat.ChatFiling]. */
internal fun Marks.file(groups: Map<String, String?>): Marks =
    groups.entries.fold(this) { marks, (id, group) -> marks.updateMark(id, "") { it.copy(group = group) } }

internal fun Marks.grouped(): Set<String> = filterValues { !it.group.isNullOrEmpty() }.keys

internal fun InboxPlacement.shared() = Placement(wakeAt, messageCount)

/** Split the old job preferences from the chat when the server promotes its existing conversation. */
internal fun Marks.promote(mainChatId: String): Marks {
    val old = this[mainChatId] ?: return this
    if (!mainChatId.startsWith("task-")) return this
    val job = jobMarkId(mainChatId.removePrefix("task-"), mainChatId)
    return updateMark(job, old.title) { mark ->
        mark.copy(muted = mark.muted || old.muted, placement = old.placement?.takeIf { it.wakeAt != null } ?: mark.placement)
    }.updateMark(mainChatId, "") { it.copy(muted = false, placement = null, group = null) }
}

internal fun Marks.seed(now: Long) = atTime(now).mapNotNull { (id, mark) ->
    if (id.startsWith("task:")) null else mark.placement?.let { id to it.shared() }
}.toMap()

internal fun Marks.receivePlacements(
    journal: PlacementJournal, sent: PlacementRequest, snapshot: PlacementSnapshot, now: Long,
): Pair<Marks, PlacementJournal> {
    val result = atTime(now).toMutableMap()
    val next = journal.merge(sent, snapshot) { id, value ->
        val old = result[id] ?: ChatMark()
        val mark = old.copy(placement = value?.live(now)?.let { InboxPlacement(it.wakeAt, it.messageCount) })
        if (mark.empty) result.remove(id) else result[id] = mark
    }
    return result to next
}

private val Context.inboxStore by preferencesDataStore("chat_inbox")

/** One encrypted index per credential. A notification worker need not start the chat engine. */
internal class ChatInbox(context: Context) {
    private val store = context.applicationContext.inboxStore
    // A locked or damaged keystore must never become an empty seed or replace the inbox.
    private fun decode(value: String?): Marks = value?.let {
        Json.decodeFromString<Marks>(checkNotNull(SecretBox.decrypt(it)))
    }.orEmpty()

    private fun journal(value: String?) = value?.let {
        Json.decodeFromString<PlacementJournal>(checkNotNull(SecretBox.decrypt(it)))
    } ?: PlacementJournal()

    companion object {
        val sync = PlacementSync()
    }

    /** The worker and foreground can race. Commit the migration and its marker in one encrypted-store edit. */
    suspend fun promote(account: String, mainChatId: String) {
        if (!mainChatId.startsWith("task-")) return
        val key = stringPreferencesKey(account)
        val marker = stringPreferencesKey("promoted-$account")
        store.edit { prefs ->
            if (prefs[marker]?.let { checkNotNull(SecretBox.decrypt(it)) } == mainChatId) return@edit
            val old = decode(prefs[key])
            prefs.replace(key, old, old.promote(mainChatId))
            prefs[marker] = SecretBox.encrypt(mainChatId)
        }
    }

    suspend fun exchange(account: String, api: HermesApi) {
        val key = stringPreferencesKey(account)
        val outbox = stringPreferencesKey("placements-" + account)
        val prefs = store.edit { current ->
            val old = journal(current[outbox])
            val prepared = old.prepare()
            if (prepared != old) current[outbox] = SecretBox.encrypt(Json.encodeToString(prepared))
        }
        val before = journal(prefs[outbox])
        // Only a real encrypted inbox can bootstrap a relay. No observed UI defaults.
        val seed = if (!before.initialized && (prefs[key] != null || before.pending.isNotEmpty())) {
            decode(prefs[key]).seed(System.currentTimeMillis())
        } else null
        val sent = before.request(seed)
        val snapshot = api.placements(sent)
        if (!snapshot.ready) return
        store.edit { current ->
            val old = decode(current[key])
            val local = journal(current[outbox])
            val (marks, merged) = old.receivePlacements(local, sent, snapshot, System.currentTimeMillis())
            if (old != marks) current[key] = SecretBox.encrypt(Json.encodeToString<Marks>(marks))
            if (local != merged) {
                current[outbox] = SecretBox.encrypt(Json.encodeToString(merged))
                if (merged.pending.isNotEmpty()) sync.refresh()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(account: String): Flow<Marks> = store.data.map { it[stringPreferencesKey(account)] }
        .distinctUntilChanged().map(::decode).transformLatest { stored ->
            var marks = stored
            while (true) {
                val now = System.currentTimeMillis()
                marks = marks.atTime(now)
                emit(marks)
                val deadline = marks.values.minOfOrNull {
                    minOf(it.placement?.wakeAt ?: Long.MAX_VALUE, it.priorityUntil ?: Long.MAX_VALUE)
                }?.takeUnless { it == Long.MAX_VALUE } ?: break
                // Recheck the wall clock after sleep or a manual clock change.
                delay((deadline - now).coerceIn(1L, 60_000L))
            }
        }.distinctUntilChanged()

    suspend fun update(account: String, id: String, title: String = "", change: (ChatMark) -> ChatMark): ChatMark {
        val key = stringPreferencesKey(account)
        var mark = ChatMark()
        var moved = false
        store.edit { prefs ->
            val old = decode(prefs[key])
            val live = old.atTime(System.currentTimeMillis())
            val next = live.updateMark(id, title, change)
            mark = next[id] ?: ChatMark()
            if (!id.startsWith("task:") && live[id]?.placement != mark.placement) {
                val outbox = stringPreferencesKey("placements-" + account)
                val updated = journal(prefs[outbox]).edit(id, mark.placement?.shared())
                prefs[outbox] = SecretBox.encrypt(Json.encodeToString(updated))
                moved = true
            }
            prefs.replace(key, old, next)
        }
        if (moved) sync.refresh()
        return mark
    }

    /** One write for all chats, so a group never shows up half filled. */
    suspend fun file(account: String, groups: Map<String, String?>) {
        val key = stringPreferencesKey(account)
        store.edit { prefs ->
            val old = decode(prefs[key])
            prefs.replace(key, old, old.file(groups))
        }
    }

    private fun MutablePreferences.replace(key: Preferences.Key<String>, old: Marks, next: Marks) {
        if (next == old) return
        if (next.isEmpty()) remove(key) else this[key] = SecretBox.encrypt(Json.encodeToString(next))
    }
}

internal enum class WorkState { Approval, Reconnecting, Stopping, Running, Background }

internal data class ChatWork(val state: WorkState, val since: Long, val request: String? = null, val question: String = "")

internal fun Conversation.work(activity: ChatEngine.Activity): ChatWork {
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
    // A just-created session may have neither a server title nor a preview yet.
    val question = messages.lastOrNull { it.role == Role.User }?.text.orEmpty().trim().take(100)
    return current.copy(question = question)
}

/** Subscribe only to live work. Token deltas do not redraw the drawer or repeat an approval alert. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun ChatEngine.liveWork(): Flow<Map<String, ChatWork>> = activity.flatMapLatest { active ->
    if (active.isEmpty()) flowOf(emptyMap())
    else combine(active.map { (id, task) ->
        conversation(id).map { id to it.work(task) }.distinctUntilChanged()
    }) { it.toMap() }
}.distinctUntilChanged()

internal enum class ActivityGroup { NeedsYou, InProgress, New, Saved }

internal data class ActivityRow(
    val id: String,
    val title: String,
    val mark: ChatMark,
    val work: ChatWork?,
) {
    val group = when {
        work?.state == WorkState.Approval -> ActivityGroup.NeedsYou
        work != null -> ActivityGroup.InProgress
        mark.unread != null -> ActivityGroup.New
        else -> ActivityGroup.Saved
    }
}

/** Each chat appears once. A saved chat with an approval always surfaces ahead of other work. */
internal fun activityRows(
    sessions: List<SessionSummary>,
    marks: Marks,
    work: Map<String, ChatWork>,
): List<ActivityRow> {
    val known = sessions.associateBy { it.id }
    return (work.keys + marks.keys).mapNotNull { id ->
        // Old widget marks may still be saved or unread. Only surface work the user started here.
        if (known[id]?.widgetOnly == true && id !in work) return@mapNotNull null
        val mark = marks[id] ?: ChatMark()
        if (id !in work && mark.unread == null && !mark.saved) return@mapNotNull null
        val title = known[id]?.displayTitle.orEmpty().ifBlank { work[id]?.question.orEmpty() }.ifBlank { mark.title }
        ActivityRow(id, title, mark, work[id])
    }.sortedWith(compareBy<ActivityRow> { it.group }.thenByDescending { it.work?.since ?: it.mark.changed })
}
