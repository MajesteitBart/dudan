package nl.bartvandermeeren.dudan.data

import nl.bartvandermeeren.dudan.chat.jobMarkId
import nl.bartvandermeeren.dudan.voice.SpeechText

/**
 * How far the catch-up check for scheduled results has looked on [server]. [since] is when it started watching and
 * [marks] says up to when each task chat counts as seen, all in the server's seconds. A chat without a mark counts as
 * seen up to [since], so a task chat Clark makes later reports its first result too.
 */
data class SeenMarks(
    val server: String,
    val since: Double,
    val marks: Map<String, Double> = emptyMap(),
    val deliveries: Map<String, String> = emptyMap(),
) {
    fun markFor(sessionId: String): Double = marks[sessionId] ?: since

    /**
     * [sessionId] seen up to [upTo]. Marks only move forward. Past [LIMIT] chats the oldest marks go, and [since]
     * moves up to the newest of them, so a chat that loses its mark doesn't report its old results again.
     */
    fun seen(sessionId: String, upTo: Double, delivery: String? = null): SeenMarks {
        if (!storable(sessionId)) return this
        val ids = if (delivery != null && storable(delivery)) deliveries + (sessionId to delivery) else deliveries
        if (upTo <= markFor(sessionId) && ids == deliveries) return this
        val all = marks + (sessionId to maxOf(markFor(sessionId), upTo))
        if (all.size <= LIMIT) return copy(marks = all, deliveries = ids)
        val dropped = all.entries.sortedBy { it.value }.take(all.size - LIMIT)
        val expired = dropped.map { it.key }.toSet()
        return copy(since = maxOf(since, dropped.last().value), marks = all - expired, deliveries = ids - expired)
    }

    /** Older clients wrote only the first two columns of each chat. */
    fun encode(): String = (listOf(server, since.toString()) + marks.map { (id, mark) ->
        "$id\t$mark" + deliveries[id]?.let { "\t$it" }.orEmpty()
    }).joinToString("\n")

    companion object {
        const val LIMIT = 500

        private fun storable(sessionId: String) = sessionId.isNotEmpty() && sessionId.none { it == '\t' || it == '\n' || it == '\r' }

        fun decode(text: String?): SeenMarks? {
            val lines = text?.lines() ?: return null
            if (lines.size < 2) return null
            val since = lines[1].toDoubleOrNull() ?: return null
            val marks = mutableMapOf<String, Double>()
            val deliveries = mutableMapOf<String, String>()
            for (line in lines.drop(2)) {
                val parts = line.split('\t')
                if (!storable(parts[0])) continue
                marks[parts[0]] = parts.getOrNull(1)?.toDoubleOrNull() ?: continue
                parts.getOrNull(2)?.takeIf(::storable)?.let { deliveries[parts[0]] = it }
            }
            return SeenMarks(lines[0], since, marks, deliveries)
        }
    }
}

/**
 * The committed delivery changes even if the chat was busy and a newer ordinary answer arrived first.
 * Older servers expose only a task chat's activity. Stock Hermes supplies neither.
 */
object ScheduledCatchUp {
    /** How long a chat's activity may run ahead of its newest row before the check stops looking for that row. */
    const val SETTLE_SECONDS = 600.0

    /** How much of a result's text a notification shows. */
    const val PREVIEW_CHARS = 200

    /**
     * The server's clock when it listed [sessions]: [dateSeconds], its Date header, or the newest activity it lists,
     * whichever is later, since the header counts whole seconds. Null when it gives neither. Marks are compared with
     * the server's times, so the phone's clock, which can run ahead or behind, never goes in.
     */
    fun serverNow(sessions: List<SessionSummary>, dateSeconds: Double?): Double? =
        (sessions.mapNotNull { it.lastActive } + listOfNotNull(dateSeconds)).maxOrNull()

    /**
     * The first check on [server], after an install, an upgrade or a change of server: what exists at [serverNow]
     * counts as seen, so old results are never reported. No chat was active later than that.
     */
    fun start(server: String, serverNow: Double, sessions: List<SessionSummary> = emptyList()): SeenMarks =
        sessions.fold(SeenMarks(server, serverNow)) { seen, chat -> seen.seen(chat.id, serverNow, chat.latestDeliveryId) }

    /** Widget deliveries need a refresh too, but are never notification candidates. */
    fun due(sessions: List<SessionSummary>, seen: SeenMarks): List<SessionSummary> =
        sessions.filter {
            !it.local && if (it.latestDeliveryId != null) {
                it.latestDeliveryId != seen.deliveries[it.id] &&
                    (it.id in seen.deliveries || (it.lastActive ?: 0.0) > seen.since)
            } else {
                (it.jobId != null || it.mainChat || it.widgetOnly) && (it.lastActive ?: 0.0) > seen.markFor(it.id)
            }
        }

    /** One claim across chats and parts. Older servers only have a row key. */
    fun identity(sessionId: String, row: HermesMessage): String =
        row.deliveryId?.let { "delivery:$it" } ?: "$sessionId:" + (row.id ?: row.timestamp)

    /** Job chat preferences survive a change of destination, even when the main chat has no job_id. */
    fun quiet(session: SessionSummary, row: HermesMessage, muted: (String) -> Boolean, snoozed: (String) -> Boolean): Boolean {
        if (session.widgetOnly || muted(session.id) || (!session.mainChat && snoozed(session.id))) return true
        val job = row.scheduled?.jobId ?: return false
        val source = jobMarkId(job, session.id.takeIf { session.mainChat })
        return muted(source) || snoozed(source) ||
            (session.mainChat && (muted("task:$job") || snoozed("task:$job")))
    }

    /** After a long gap, new deliveries can have fallen off the first page of the chat list too.
     * The server orders regular chats by activity after main, widget and pinned rows. */
    suspend fun sessions(api: HermesApi, first: SessionListing, since: Double, source: String?): List<SessionSummary> {
        val all = linkedMapOf<String, SessionSummary>()
        var page = first
        var offset = 0
        while (true) {
            val before = all.size
            page.sessions.forEach { all.putIfAbsent(it.id, it) }
            if (!page.hasMore || page.sessions.any {
                    !it.mainChat && !it.widgetOnly && !it.jobHistory && !it.pinned && (it.lastActive ?: Double.MAX_VALUE) <= since
                }) break
            check(all.size > before) { "Repeated chat page" }
            offset += page.sessions.size
            page = api.sessionListing(source, offset = offset)
        }
        return all.values.toList()
    }

    data class Batch(val rows: List<HermesMessage>, val upTo: Double)

    /**
     * Read backwards to the previous delivery. Do not retain ordinary rows, which can include large images.
     * If a page fails or the listing is ahead of the transcript, the caller keeps the old cursor.
     */
    suspend fun read(api: HermesApi, session: SessionSummary, seen: SeenMarks, now: Double): Batch {
        val mark = seen.markFor(session.id)
        val latest = session.latestDeliveryId
        val previous = seen.deliveries[session.id]
        if (session.widgetOnly) return Batch(emptyList(), maxOf(mark, session.lastActive ?: mark))
        val results = linkedMapOf<String, HermesMessage>()
        var offset = 0
        var upTo = mark
        var lastPage: String? = null
        var foundLatest = latest == null
        var foundPrevious = false
        do {
            val (page, more) = api.libraryPage(session.id, offset, 40)
            val oldest = page.firstOrNull()?.id
            check(oldest == null || oldest != lastPage) { "Repeated history page" }
            lastPage = oldest
            if (offset == 0) upTo = advance(mark, session.lastActive, page, now)
            for (row in page.asReversed()) {
                if (!row.isScheduledResult) continue
                if (previous != null && row.deliveryId == previous) {
                    foundPrevious = true
                    break
                }
                if (row.deliveryId == latest) foundLatest = true
                if (foundLatest) results[identity(session.id, row)] = row
            }
            offset += page.size
            if (foundPrevious || !more || (previous == null && foundLatest && page.any { (it.timestamp ?: Double.MAX_VALUE) <= mark })) break
        } while (true)
        check(foundLatest) { "Delivery unavailable" }
        val rows = results.values.toList().asReversed().filter {
            foundPrevious || (it.timestamp ?: 0.0) > mark ||
                (latest != null && it.deliveryId == latest && (it.timestamp ?: 0.0) > seen.since)
        }
        return Batch(rows, upTo)
    }

    /** The scheduled results among a chat's latest [rows] that came in after [mark], oldest first. */
    fun fresh(rows: List<HermesMessage>, mark: Double): List<HermesMessage> =
        rows.filter { it.isScheduledResult && (it.timestamp ?: 0.0) > mark }.sortedBy { it.timestamp }

    /**
     * How far a chat counts as seen after its latest [rows] were read: up to the newest row, and up to [lastActive]
     * once a row is as new. Clark marks a chat active a moment before it writes the result, so a check that comes in
     * between looks again next time, until [SETTLE_SECONDS] have passed on the server's clock, [nowSeconds].
     */
    fun advance(mark: Double, lastActive: Double?, rows: List<HermesMessage>, nowSeconds: Double): Double {
        val newest = rows.mapNotNull { it.timestamp }.maxOrNull() ?: mark
        val active = lastActive ?: 0.0
        val settled = newest >= active || nowSeconds - active > SETTLE_SECONDS
        return maxOf(mark, newest, if (settled) active else mark)
    }

    /** A notification's title: the task's name, else the chat's title, else the task's id. */
    fun title(row: HermesMessage, session: SessionSummary): String =
        scheduledName(row.scheduled?.title) ?: session.displayTitle.ifBlank { row.scheduled?.jobId ?: session.jobId.orEmpty() }

    /** The start of a result's text, without markdown, on one line; empty for a result with only files. */
    fun preview(row: HermesMessage): String {
        val text = SpeechText.fromMarkdown(row.content.contentText()).replace(Regex("\\s+"), " ").trim()
        return if (text.length <= PREVIEW_CHARS) text else text.take(PREVIEW_CHARS - 1).trimEnd() + "…"
    }
}
