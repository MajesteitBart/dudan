package nl.bartvandermeeren.dudan.desktop.live

/**
 * A provisional transcript span, never a command or authorization. The decision layer sees the
 * entire utterance on the containing Partial/Final. A resolution refers to the original span
 * (UTF-16, exclusive end) and revision, even if the final transcript replaced it entirely.
 */
data class SpeechClause(
    val itemId: String,
    val turnSeq: Long,
    val revision: Int,
    val text: String,
    val start: Int,
    val firstSeenMs: Long,
    val stableAtMs: Long,
    val state: State = State.Provisional,
) {
    val endExclusive: Int get() = start + text.length
    enum class State { Provisional, Confirmed, Retracted }
}

/**
 * One outstanding first step per utterance. Later words can support a prefix without having
 * to stop speaking. A provider sending a single large chunk needs an actual acoustic pause.
 * The socket and capture callbacks already serialize access to each tracker.
 */
internal class SpeechClauseTracker {
    private var previous = ""
    private var lastDeltaMs = 0L
    private var cadenceMs = 120L
    private var candidate = ""
    private var firstSeenMs = 0L
    private var supported = false
    private var active: SpeechClause? = null
    private var deltas = 0

    fun observe(raw: String, prefix: String, now: Long): SpeechClause? {
        val text = raw.trimStart()
        deltas++
        val interval = now - lastDeltaMs
        if (previous.isNotEmpty() && interval > 0) {
            cadenceMs = (cadenceMs * 2 + interval.coerceIn(20L, 300L)) / 3
        }
        val prior = active
        val retracted = if (prior != null && !retainsClause(text, prior.text)) {
            active = null
            prior.copy(state = SpeechClause.State.Retracted)
        } else null
        if (active == null) {
            if (candidate.isEmpty() || !retainsClause(text, candidate)) {
                candidate = prefix
                supported = prefix.isNotEmpty() && previous.startsWith(prefix)
                firstSeenMs = if (supported) lastDeltaMs else now
            } else if (text != previous) {
                supported = true
            }
        }
        previous = text
        lastDeltaMs = now
        return retracted
    }

    /** A boundary must survive a second delta and a short interval, even in a burst of tokens. */
    fun due(now: Long): Boolean =
        active == null && supported && now - firstSeenMs >= (cadenceMs / 2).coerceIn(40L, 100L)

    fun settled(now: Long): Boolean =
        deltas >= 2 && now - lastDeltaMs >= cadenceMs.coerceIn(60L, 120L)

    fun tailQuiet(now: Long): Boolean =
        previous.isNotBlank() && now - lastDeltaMs >= (cadenceMs / 2).coerceIn(40L, 80L)

    fun propose(
        itemId: String, turnSeq: Long, revision: Int, raw: String, now: Long,
        pausedPrefix: String = "",
    ): SpeechClause? {
        if (active != null) return null
        val prefix = candidate.ifEmpty { pausedPrefix }
        if (prefix.isEmpty() || (!due(now) && pausedPrefix.isEmpty())) return null
        val start = raw.indexOfFirst { !it.isWhitespace() }
        if (start < 0 || !raw.startsWith(prefix, start)) return null
        val seen = if (candidate.isEmpty()) lastDeltaMs else firstSeenMs
        return SpeechClause(itemId, turnSeq, revision, prefix, start, seen, now).also { active = it }
    }

    fun resolve(final: String): SpeechClause? {
        val proposal = active ?: return null
        active = null
        // A word boundary alone is insufficient. "Open Mail Pro" changes the destination of
        // "Open Mail", whereas "Open Mail and read this" keeps the first clause intact.
        val text = final.trim()
        val stem = proposal.text.trimEnd('.', '!', '?', ';', ',')
        val confirmed = retainsClause(text, proposal.text) && (
            text.trimEnd('.', '!', '?', ';', ',').equals(stem, true) ||
                BilingualClauseAnalyzer.analyze("$text ", isSettling = false).stableClause
                    .trimEnd('.', '!', '?', ';', ',').equals(stem, true)
            )
        return proposal.copy(
            state = if (confirmed) SpeechClause.State.Confirmed else SpeechClause.State.Retracted,
        )
    }

    private fun retainsClause(text: String, clause: String): Boolean {
        val stem = clause.trimEnd('.', '!', '?', ';', ',')
        if (!text.startsWith(stem, ignoreCase = true)) return false
        val next = text.getOrNull(stem.length) ?: return true
        // A word or domain can still grow, e.g. "Mail" -> "Mailbox" or "example" -> "example.org".
        return next.isWhitespace() || next in ",;.!?" &&
            (text.getOrNull(stem.length + 1)?.isWhitespace() != false)
    }
}
