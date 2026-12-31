package nl.bartvandermeeren.dudan.chat

import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.data.*
import nl.bartvandermeeren.dudan.openui.CardChoices
import nl.bartvandermeeren.dudan.openui.CardReply
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.openui.SavedCards

/** Only display metadata survives a page. Never retain upload paths, tool output or base64 in the list. */
data class LibraryFile(
    val chat: String,
    val title: String,
    val row: String?,
    val seconds: Double?,
    val name: String?,
    val mime: String,
    val caption: String,
    val position: Int,
    val offset: Int,
    val attachment: OutboundAttachment? = null,
    val fromStart: Boolean = false,
    val videoDigest: String? = null,
) {
    fun belongsTo(message: UiMessage) = if (attachment != null) attachment in message.attachments
        else row != null && message.id == "h_$row"

    val photo get() = mime.startsWith("image/")
    val key = listOf(chat, attachment?.inputId ?: row ?: "offset=$offset",
        if (attachment != null) "reply" else if (name == null) "photo" else "note", position)
    fun matches(query: String) = matchesWords(query, name, title, caption, mime.substringAfter('/'))
}

/** An answer with cards, documents or designs in it, as the library found it. The text stays in memory only. */
data class LibraryReply(val chat: String, val title: String, val row: String, val seconds: Double?, val text: String, val offset: Int = 0)

/** One card, document or design in its latest version, from whichever chat it is in. */
class LibraryArtifact(val chat: String, val title: String, val seconds: Double?, val card: SavedCard, val replies: List<CardReply>) {
    val key: List<Any> = listOf(chat, card.id)
    val words by lazy { card.words() }
}

/** The cards of a chat in memory, each with when it last changed. It can be ahead of what the library read. */
class LoadedCards(val title: String, val cards: Map<String, Pair<SavedCard, Double?>>)

/** Booper labels app chats "dudan", Hermes uses "api_server", and older servers can omit the source. */
fun SessionSummary.inLibrary(showAllChannels: Boolean) =
    showAllChannels || source == null || source == "api_server" || source == "dudan"

/**
 * The latest version of everything in [replies] with what the user did to it, newest first. [choices] gives what is
 * kept for a chat, and [live] the cards of a chat that is loaded, which can be ahead of what was read.
 */
fun libraryArtifacts(
    replies: Collection<LibraryReply>, choices: (String) -> Map<String, CardChoices>, live: Map<String, LoadedCards> = emptyMap(),
): List<LibraryArtifact> = (replies.groupBy { it.chat }.let { found -> live.keys.associateWith { emptyList<LibraryReply>() } + found }).flatMap { (chat, found) ->
    fun recent(card: SavedCard, sent: Double?) = listOfNotNull(sent, card.choices.edit?.at?.let { it / 1000.0 }).maxOrNull()
    val rows = found.distinctBy { it.row }.sortedWith(
        compareBy<LibraryReply> { it.seconds ?: 0.0 }.thenByDescending { it.offset }.thenBy { it.row.toLongOrNull() ?: 0 }
    )
    val answers = rows.map { CardReply("h_" + it.row, it.text) }
    val loaded = live[chat]
    loaded?.cards.orEmpty().map { (_, kept) -> LibraryArtifact(chat, loaded?.title.orEmpty(), recent(kept.first, kept.second), kept.first, answers) } +
        SavedCards.resolve(answers, choices(chat)).filterKeys { it !in loaded?.cards.orEmpty() }.map { (id, card) ->
            LibraryArtifact(chat, rows.last().title, recent(card, rows.lastOrNull { id in SavedCards.idsIn(it.text) }?.seconds), card, answers)
        }
}.sortedByDescending { it.seconds ?: 0.0 }

private val split = Regex("""[\s\x24_-]+""")
fun matchesWords(query: String, vararg fields: String?): Boolean {
    if (query.isBlank()) return true
    val text = fields.filterNotNull().joinToString(" ")
    return query.split(split).all { text.contains(it, ignoreCase = true) }
}

/**
 * Full discovery is explicit. Normal chat refresh and notification polling keep their existing limits.
 * With [wanted] it stops as soon as it has those chats.
 */
suspend fun HermesApi.libraryChats(source: String?, wanted: Set<String>? = null): List<SessionSummary> {
    val sessions = linkedMapOf<String, SessionSummary>()
    var offset = 0
    do {
        val page = sessionListing(source, 100, offset)
        val before = sessions.size
        for (chat in page.sessions) sessions[chat.id] = chat
        if (!page.hasMore || (wanted != null && sessions.keys.containsAll(wanted))) break
        if (before == sessions.size) throw IOException("Repeated chat page")
        offset += page.sessions.size
    } while (true)
    return sessions.values.sortedByDescending { it.lastActive }
}

/** Read a small window around a library hit outside the active transcript, without changing the live turn.
 * The row identity must still match if a new message shifted the offsets. */
suspend fun HermesApi.fileContext(file: LibraryFile): List<UiMessage> {
    val rows = libraryPage(file.chat, (file.offset - 2).coerceAtLeast(0), 12, file.fromStart).first
    val messages = HistoryMapper.map(rows)
    val hit = messages.indexOfFirst(file::belongsTo)
    if (hit == -1) throw IOException("Message no longer at this location")
    return messages.subList((hit - 1).coerceAtLeast(0), (hit + 2).coerceAtMost(messages.size))
}

private val omitted = Regex("""\[Image not included in this page of the transcript \(image/[^)]+\)]""")
private val unsafe = Regex("""[\p{Cntrl}\u202a-\u202e\u2066-\u2069]""")

fun libraryFiles(chat: String, title: String, row: HermesMessage, offset: Int, fromStart: Boolean = false,
                 photo: (LibraryFile, String) -> Unit): List<LibraryFile> {
    if (row.displayKind == "hidden" || row.role !in setOf("assistant", "user") ||
        BackgroundWork.isDelivery(row) || WorkerReports.isReport(row)) return emptyList()
    val content = row.content.contentText()
    val (text, files) = if (row.role == "user") AttachmentNotes.parse(content) else content to emptyList()
    val caption = text.replace(omitted, "").trim().take(240)
    fun item(name: String?, mime: String, index: Int, reply: OutboundAttachment? = null) =
        LibraryFile(chat, title, row.id, row.timestamp, name, mime, caption, index, offset, reply, fromStart)
    return buildList {
        for (file in row.attachments) {
            if (file.sessionId == chat) add(item(file.name, file.mime, file.index, file))
        }
        files.forEachIndexed { index, file ->
            val name = file.name.substringAfterLast('/').substringAfterLast('\\').replace(unsafe, "").take(240)
            val digest = if (file.mime.startsWith("video/")) {
                java.security.MessageDigest.getInstance("SHA-256").digest(file.path.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            } else null
            add(item(name, file.mime, index).copy(videoDigest = digest))
        }
        row.content.contentImages().forEachIndexed { index, source ->
            val entry = item(null, "image/*", index)
            add(entry)
            // Transcript URLs are untrusted. Never contact an external image host or read local URIs.
            if (source.startsWith("data:image/")) photo(entry, source)
        }
    }
}

/** In-memory cursor, scoped to one server and library. Read recent messages in other chats
 * before paging deeper into any one thread. Only advance after a successful, uncancelled read. */
class LibraryPager(
    private val api: HermesApi,
    private val source: String?,
    private val unnamed: String,
    chat: Pair<String, String>? = null,
    private val reply: (LibraryReply) -> Unit = {},
) {
    private data class Page(val id: String, val title: String, val offset: Int = 0, val previous: String? = null,
                            val omittedRow: String? = null, val opening: Boolean = false)

    private val pending = ArrayDeque<Page>()
    private val older = ArrayDeque<Page>()
    private val seen = mutableSetOf<String>()
    private var listingOffset = 0
    private var moreChats = chat == null
    var incomplete = false
        private set
    val hasMore get() = moreChats || pending.isNotEmpty() || older.isNotEmpty()

    init {
        if (chat != null) pending.add(Page(chat.first, chat.second))
    }

    /** Opening the screen must never start an unbounded walk through history. */
    suspend fun load(initial: Boolean, photo: (LibraryFile, String) -> Unit, accept: (List<LibraryFile>) -> Unit) {
        // Use spare reads in the six-request budget for nearby chats. A single file in the
        // first three shouldn't hide a document in the fourth just because the grid is short.
        var pages = 0
        var hits = 0
        repeat(if (initial) 6 else 8) { index ->
            val opening = pending.firstOrNull()?.opening == true
            if (!hasMore || hits >= 12) return
            if (!opening) {
                if (initial && pages >= 3 && pending.isEmpty()) return
                if (index > 0) delay(400)
                pages++
            }
            val replies = mutableListOf<LibraryReply>()
            val files = next(photo, replies)
            // Both callbacks publish to Compose state on the caller's dispatcher.
            replies.forEach(reply)
            accept(files)
            hits += files.size + replies.size
        }
    }

    private suspend fun next(photo: (LibraryFile, String) -> Unit, replies: MutableList<LibraryReply>): List<LibraryFile> {
        if (pending.isEmpty() && moreChats) {
            val listing = api.sessionListing(source, 20, listingOffset)
            val added = listing.sessions.distinctBy { it.id }.filterNot { it.id in seen }
            if (listing.hasMore && added.isEmpty()) throw IOException("Repeated chat page")
            for (s in added.sortedByDescending { it.lastActive }) {
                seen.add(s.id)
                pending.add(Page(s.id, s.displayTitle.ifBlank { unnamed }))
            }
            listingOffset += listing.sessions.size
            moreChats = listing.hasMore
        }
        // A deep thread in the first listing must not hide newer files in the next listing.
        if (pending.isEmpty() && older.isNotEmpty()) pending.add(older.removeFirst())
        val cursor = pending.firstOrNull() ?: return emptyList()
        val (id, title, offset, previous, single, opening) = cursor
        val pageSize = 40
        val (rows, more) = try {
            withContext(Dispatchers.IO) {
                api.libraryPage(id, offset, if (opening || single != null) 1 else pageSize, fromStart = opening)
            }
        } catch (e: HermesApi.HermesException) {
            if (opening && e.status == 400) {
                // Older servers can reject order=oldest. Normal back-paging is still available.
                pending.removeFirst()
                return emptyList()
            }
            if (e.status != 404) throw e
            incomplete = true
            pending.removeFirst()
            return emptyList()
        }
        // Offsets count back from the newest message, including on servers with opaque row ids.
        fun index(row: HermesMessage, at: Int) {
            val key = row.id ?: return
            if (row.role != "assistant" || row.displayKind == "hidden" || BackgroundWork.isDelivery(row) || WorkerReports.isReport(row)) return
            val text = row.content.contentText()
            if (text.length <= 200_000 && SavedCards.mayHold(text)) replies += LibraryReply(id, title, key, row.timestamp, text, at)
        }
        val first = rows.firstOrNull()?.id
        if (opening) {
            // The chat might have exactly one full page. Only index a distinct, identifiable row.
            val row = rows.singleOrNull()?.takeIf { it.id != null && it.id != previous }
            val files = if (row == null) emptyList() else withContext(Dispatchers.Default) {
                index(row, Int.MAX_VALUE)
                libraryFiles(id, title, row, 0, fromStart = true, photo = photo)
            }
            pending.removeFirst()
            return files
        }
        if (single != null && (rows.size != 1 || first != single) ||
            single == null && more && first != null && first == previous) {
            incomplete = true
            pending.removeFirst()
            return emptyList()
        }
        val follow = mutableListOf<Page>()
        var missing = false
        val files = withContext(Dispatchers.Default) {
            rows.asReversed().flatMapIndexed { i, row ->
                val at = offset + i
                // Recover a page-budget omission on a later read, within the same request budget.
                if (row.role == "user" && row.displayKind != "hidden" && omitted.containsMatchIn(row.content.contentText())) {
                    if (single == null && row.id != null) follow.add(Page(id, title, at, omittedRow = row.id))
                    else missing = true
                }
                index(row, at)
                libraryFiles(id, title, row, at, photo = photo)
            }
        }
        incomplete = incomplete || missing
        pending.removeFirst()
        // Uploads often start a long chat. Fetch just that row without walking every tool result.
        if (single == null && offset == 0 && more && rows.size >= pageSize) {
            pending.addFirst(Page(id, title, previous = first, opening = true))
        }
        for (page in follow.asReversed()) pending.addFirst(page)
        if (single == null && more) older.addLast(Page(id, title, offset + rows.size, first))
        return files
    }
}
