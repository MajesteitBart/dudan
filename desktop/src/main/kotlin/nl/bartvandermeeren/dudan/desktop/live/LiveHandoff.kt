package nl.bartvandermeeren.dudan.desktop.live

import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import nl.bartvandermeeren.dudan.chat.BackgroundStatus
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.desktop.ChatWork
import nl.bartvandermeeren.dudan.desktop.WorkState
import nl.bartvandermeeren.dudan.desktop.liveWork
import nl.bartvandermeeren.dudan.desktop.liveText

enum class LiveAssignmentState {
    Active,
    Completed,
    Paused,
    NeedsApproval,
    Uncertain,
}

/** The id is also the normal Booper chat id. The title intentionally excludes any supplied context. */
data class LiveAssignment(
    val id: String,
    val title: String,
    val status: LiveAssignmentState = LiveAssignmentState.Active,
    val summary: String = "",
    val latestReply: String = "",
)

/** A single reference-time image. Recheck the same sharing session after any queue or network wait. */
class ClarkScreenshot(val image: PreparedImage, val stillShared: () -> Boolean)

/** One confirmed clause and its permitted context. Never pass session history. */
data class LiveAssignmentRequest(
    val requestId: String,
    val brief: String,
    val followUp: Boolean = false,
    val assignmentId: String? = null,
    val context: String? = null,
    val screenshot: ClarkScreenshot? = null,
)

enum class LiveStatus { Queued, Accepted, Uncertain, Ambiguous, Unavailable }
data class LiveReceipt(val status: LiveStatus, val assignmentId: String? = null)

enum class LiveClarkNotificationKind {
    Accepted,
    Reply,
    ApprovalNeeded,
    Paused,
    Error,
}

data class LiveClarkNotification(
    val id: String,
    val assignmentId: String,
    val sessionId: String,
    val title: String,
    val kind: LiveClarkNotificationKind,
    val previewText: String,
    val timestampMs: Long,
)

sealed interface AssignmentMatch {
    data class Single(val assignment: LiveAssignment) : AssignmentMatch
    data class Ambiguous(val candidates: List<LiveAssignment>) : AssignmentMatch
    data object None : AssignmentMatch
}

private val EmptyClarkNotifications: StateFlow<List<LiveClarkNotification>> =
    MutableStateFlow<List<LiveClarkNotification>>(emptyList()).asStateFlow()

interface LiveHandoff {
    fun assignments(): List<LiveAssignment>

    /**
     * Nonblocking. Reuse the same requestId for the same decision. Only the original submission
     * receives a callback, on the chat dispatcher. Accepted means Booper supplied a run id.
     */
    fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit = {}): LiveReceipt

    /**
     * Pauses/stops ONLY [assignmentId]'s active Booper run and cancels pending follow-ups for that
     * assignment without affecting other concurrent assignments or local desktop work.
     */
    fun pause(assignmentId: String): LiveReceipt = LiveReceipt(LiveStatus.Unavailable)

    /** Discreet stream of distinct Clark notifications; finishing jobs never overwrite each other. */
    val notifications: StateFlow<List<LiveClarkNotification>> get() = EmptyClarkNotifications

    fun dismissNotification(id: String) {}

    /** Resolves a natural-language query or explicit id against current assignments. */
    fun resolveAssignment(query: String): AssignmentMatch = matchAssignment(query, assignments())
}

internal const val LIVE_CONTEXT_HEADER = "[Context from user's screen at handoff]"
private const val MAX_BRIEF_CHARS = 4096
private const val MAX_CONTEXT_CHARS = 2048
private const val MAX_PREVIEW_CHARS = 200
private const val MAX_NOTIFICATIONS = 50
private val DATA_IMAGE_PATTERN = Regex("""data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=_-]+""")
private val EXCESS_BLANK_LINES = Regex("""\n{3,}""")

internal fun sanitizeLiveContext(context: String?): String {
    val raw = context?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    val cleaned = raw
        .replace("\r\n", "\n")
        .replace(DATA_IMAGE_PATTERN, "")
        .replace(EXCESS_BLANK_LINES, "\n\n")
        .trim()
    if (cleaned.isEmpty()) return ""
    return cleaned.take(MAX_CONTEXT_CHARS).trimEnd()
}

internal fun formatLiveAssignmentInput(brief: String, context: String?): String {
    val cleanBrief = brief.trim()
    val cleanContext = sanitizeLiveContext(context)
    if (cleanContext.isEmpty()) return cleanBrief
    return "$cleanBrief\n\n$LIVE_CONTEXT_HEADER\n$cleanContext"
}

private fun concisePreview(text: String, maxChars: Int = MAX_PREVIEW_CHARS): String {
    val singleLine = text.replace(Regex("""\s+"""), " ").trim()
    if (singleLine.length <= maxChars) return singleLine
    return singleLine.take(maxChars - 1).trimEnd() + "…"
}

/**
 * Deterministic + semantic matcher for follow-up and pause queries.
 * Supports explicit assignment IDs, pause/keep contrast clauses, ordinals/recency,
 * bilingual English/Dutch keyword/stem/synonym scoring, reply context, and status cues.
 */
fun matchAssignment(
    query: String,
    assignments: List<LiveAssignment>,
    allowSingleFallback: Boolean = true,
): AssignmentMatch {
    val raw = query.trim()
    if (raw.isEmpty() || assignments.isEmpty()) return AssignmentMatch.None

    // 1. Explicit assignment ID match (exact or embedded token).
    assignments.firstOrNull { it.id == raw }?.let { return AssignmentMatch.Single(it) }
    val idMatches = assignments.filter { raw.contains(it.id) }
    if (idMatches.size == 1) return AssignmentMatch.Single(idMatches.single())
    if (idMatches.size > 1) return AssignmentMatch.Ambiguous(idMatches)
    if (EXPLICIT_SESSION_ID.matches(raw)) return AssignmentMatch.None

    // 2. Isolate the target clause when user contrasts pausing one task while keeping another running.
    val effectiveQuery = isolatePauseContrastClause(raw) ?: raw

    // 3. Extract optional ordinal / recency target (e.g. "the first task", "the second one", "de laatste").
    val ordinalIndex = parseOrdinalIndex(effectiveQuery, assignments.size)

    // 4. Score candidates across title tokens, stems, prefixes, bilingual synonyms, reply/summary, and status cues.
    val queryTokens = tokenizeMeaningful(effectiveQuery)
    val queryStems = queryTokens.map(::lightStem)
    val queryClusters = queryStems.mapNotNullTo(mutableSetOf()) { SYNONYM_TO_CLUSTER[it] }
    val mentionsApproval = APPROVAL_CUES.containsMatchIn(effectiveQuery)
    val mentionsPaused = PAUSED_CUES.containsMatchIn(effectiveQuery)

    val scored = assignments.map { assignment ->
        val titleTokens = tokenizeMeaningful(assignment.title)
        val titleTokenSet = titleTokens.toSet()
        val titleStems = titleTokens.mapTo(mutableSetOf(), ::lightStem)
        val titleClusters = titleStems.mapNotNullTo(mutableSetOf()) { SYNONYM_TO_CLUSTER[it] }

        val contextTokens = tokenizeMeaningful("${assignment.summary} ${assignment.latestReply}")
        val contextTokenSet = contextTokens.toSet()
        val contextStems = contextTokens.mapTo(mutableSetOf(), ::lightStem)

        var score = 0.0
        for (i in queryTokens.indices) {
            val token = queryTokens[i]
            val stem = queryStems[i]
            val cluster = SYNONYM_TO_CLUSTER[stem]
            score += when {
                token in titleTokenSet -> 4.0
                stem.length >= 3 && stem in titleStems -> 3.0
                token.length >= 4 && titleTokens.any { it.startsWith(token) || (it.length >= 4 && token.startsWith(it)) } -> 2.5
                cluster != null && cluster in titleClusters -> 2.0
                token in contextTokenSet || (stem.length >= 3 && stem in contextStems) -> 1.5
                else -> 0.0
            }
        }
        if (score == 0.0 && queryClusters.isNotEmpty()) {
            val overlap = queryClusters.count { it in titleClusters }
            if (overlap > 0) score += overlap * 2.0
        }
        if (mentionsApproval && assignment.status == LiveAssignmentState.NeedsApproval) score += 3.0
        if (mentionsPaused && assignment.status == LiveAssignmentState.Paused) score += 3.0
        assignment to score
    }

    val maxScore = scored.maxOf { it.second }
    if (maxScore > 0.0) {
        val top = scored
            .filter { it.second >= maxScore * 0.85 && (maxScore - it.second) < 1.5 }
            .map { it.first }
        return if (top.size == 1) AssignmentMatch.Single(top.single()) else AssignmentMatch.Ambiguous(top)
    }

    if (ordinalIndex != null) {
        return assignments.getOrNull(ordinalIndex)?.let { AssignmentMatch.Single(it) } ?: AssignmentMatch.None
    }

    if (assignments.size > 1) return AssignmentMatch.Ambiguous(assignments)
    return if (allowSingleFallback) AssignmentMatch.Single(assignments.single()) else AssignmentMatch.None
}

private val EXPLICIT_SESSION_ID = Regex("""^dudan_[A-Za-z0-9_]+$""")
private val CONTRAST_SPLIT = Regex("""(?i)\s*(?:,\s*)?\b(?:but|maar|while|terwijl|however)\b\s+""")
private val PAUSE_VERB = Regex("""(?i)\b(?:pause|stop|cancel|abort|drop|hold\s+off|pauzeer|stoppen)\b|\bleave\b.*\b(?:for\s+now|alone|be|aside)\b|\blaat\b.*\bzitten\b""")
private val KEEP_VERB = Regex("""(?i)\b(?:keep|continue|don'?t\s+stop|blijf|ga\s+door|doorgaan)\b""")
private val APPROVAL_CUES = Regex("""(?i)\b(?:approval|approve|permission|confirm|goedkeuring|toestemming|bevestig)\b""")
private val PAUSED_CUES = Regex("""(?i)\b(?:paused|stopped|resume|unpause|gepauzeerd|gestopt|hervat)\b""")
private val ORDINAL_PATTERN = Regex(
    """(?i)\b(first|1st|eerste|oldest|oudste|second|2nd|tweede|third|3rd|derde|last|latest|newest|recent|laatste|nieuwste)\b(?:\s+(one|task|job|assignment|thread|investigation|item|taak|opdracht|klus))?""",
)
private val TOKEN_PATTERN = Regex("""[\p{L}\p{N}]+""")

private fun isolatePauseContrastClause(text: String): String? {
    val parts = CONTRAST_SPLIT.split(text)
    if (parts.size != 2) return null
    val left = parts[0].trim()
    val right = parts[1].trim()
    if (left.isEmpty() || right.isEmpty()) return null
    val leftPause = PAUSE_VERB.containsMatchIn(left)
    val rightPause = PAUSE_VERB.containsMatchIn(right)
    val leftKeep = KEEP_VERB.containsMatchIn(left)
    val rightKeep = KEEP_VERB.containsMatchIn(right)
    return when {
        leftPause && rightKeep && !rightPause -> left
        rightPause && leftKeep && !leftPause -> right
        else -> null
    }
}

private fun parseOrdinalIndex(text: String, size: Int): Int? {
    val matches = ORDINAL_PATTERN.findAll(text).toList()
    if (matches.isEmpty()) return null
    val match = matches.firstOrNull { m ->
        val hasNoun = m.groupValues[2].isNotEmpty()
        val endTrimmed = text.substring(m.range.last + 1).trim().trimEnd('?', '.', '!')
        hasNoun || endTrimmed.isEmpty()
    } ?: return null
    return when (match.groupValues[1].lowercase(Locale.ROOT)) {
        "first", "1st", "eerste", "oldest", "oudste" -> 0
        "second", "2nd", "tweede" -> 1
        "third", "3rd", "derde" -> 2
        "last", "latest", "newest", "recent", "laatste", "nieuwste" -> (size - 1).coerceAtLeast(0)
        else -> null
    }
}

private fun tokenizeMeaningful(text: String): List<String> =
    TOKEN_PATTERN.findAll(text.lowercase(Locale.ROOT))
        .map { it.value }
        .filter { it.length >= 2 && it !in STOPWORDS }
        .distinct()
        .toList()

private fun lightStem(token: String): String {
    if (token.length <= 3) return token
    for (suffix in STEM_SUFFIXES) {
        if (token.endsWith(suffix) && token.length - suffix.length >= 3) {
            return token.removeSuffix(suffix)
        }
    }
    if (token.endsWith("ies") && token.length > 4) return token.dropLast(3) + "y"
    if (token.endsWith("ied") && token.length > 4) return token.dropLast(3) + "y"
    if (token.endsWith("en") && token.length >= 6) return token.dropLast(2)
    if (token.endsWith("s") && !token.endsWith("ss") && token.length > 3) return token.dropLast(1)
    return token
}

private val STEM_SUFFIXES = listOf(
    "ations", "ation", "ating", "ments", "ment", "ingen", "ings", "ing", "ures", "ure", "ate", "ers", "er", "ed", "es",
)

private val SYNONYM_CLUSTERS: List<Set<String>> = listOf(
    setOf("deploy", "releas", "rollout", "pipelin", "build", "uitrol"),
    setOf("fix", "patch", "repair", "bug", "bugfix", "issu", "defect", "fout", "reparat", "oploss"),
    setOf("review", "pr", "pull", "diff", "audit"),
    setOf("test", "spec", "ci"),
    setOf("email", "mail", "inbox", "draft", "messag", "bericht"),
    setOf("doc", "document", "propos", "offert", "voorstel"),
    setOf("db", "databas", "migr", "schema", "sql"),
    setOf("investig", "onderzoek", "debug", "diagnos", "analyz", "analys"),
)

private val SYNONYM_TO_CLUSTER: Map<String, Int> = buildMap {
    SYNONYM_CLUSTERS.forEachIndexed { index, words ->
        words.forEach { put(it, index) }
    }
}

private val STOPWORDS: Set<String> = setOf(
    // English function words, addressing, and generic control verbs
    "an", "the", "is", "are", "was", "were", "be", "been", "being", "to", "of", "in", "on",
    "for", "with", "about", "into", "at", "by", "from", "as", "it", "its", "that", "this",
    "these", "those", "my", "your", "our", "his", "her", "their", "them", "they", "we", "us",
    "you", "me", "hey", "hi", "hello", "clark", "dudan", "please", "can", "could", "would",
    "will", "should", "do", "did", "does", "done", "have", "has", "had", "what", "which",
    "who", "where", "when", "why", "how", "whether", "if", "any", "anything", "something",
    "still", "just", "now", "pause", "stop", "leave", "hold", "cancel", "abort", "drop",
    "resume", "continue", "keep", "check", "checking", "checked", "look", "looking", "looked",
    "tell", "find", "found", "out", "update", "status", "task", "job", "assignment", "thread",
    "work", "working", "worked", "one", "meanwhile", "but", "and", "or", "not", "no", "yes",
    "ok", "okay", "fine", "all", "some", "more", "less", "up", "down", "off", "get", "got",
    "make", "take", "give", "go", "going", "went", "come", "see", "saw", "know", "knew",
    "already", "yet", "here", "there", "then", "than", "so", "very", "really", "actually",
    "wait", "pick", "back", "answer", "result", "reply", "question", "help", "yesterday",
    "today", "earlier", "also", "too", "again", "show", "ask", "send", "anything",
    // Dutch function words, addressing, and generic control verbs
    "de", "het", "een", "en", "van", "op", "voor", "met", "over", "naar", "bij", "uit",
    "aan", "dat", "dit", "die", "deze", "zijn", "waren", "kan", "kun", "kunt", "wil", "wilt",
    "zou", "heb", "hebt", "heeft", "welke", "nog", "maar", "even", "nu", "pauzeer", "stoppen",
    "laat", "zitten", "doorgaan", "door", "blijf", "kijk", "kijken", "vertel", "mij", "taak",
    "opdracht", "klus", "werk", "ondertussen", "intussen", "hallo", "hoi", "he", "hé",
    "alsjeblieft", "graag", "misschien", "al", "weer", "terug", "verder", "wel", "niet",
    "geen", "iets", "niets", "waar", "wanneer", "waarom", "hoe", "wie", "of", "om", "te",
    "terwijl", "gisteren", "vandaag",
)

/** Owns routing independently of the visible app, chat, draft and currently running desktop command. */
internal class LiveHandoffBinding(
    private val engine: ChatEngine,
    private val scope: CoroutineScope,
    private val currentAccount: () -> String?,
) : LiveHandoff {
    private class Target(val account: String, val title: String) {
        val thread = ChatEngine.LiveThread()
        var tail: Job? = null
        var uncertain = false
        var paused = false
        var sessionCreated = false
        var generation = 0
        var pauseGeneration = 0
        var submissionSeq = 0
        var completedSeq = 0
        var status: LiveAssignmentState = LiveAssignmentState.Active
        var summary: String = ""
        var latestReply: String = ""

        fun snapshot() = LiveAssignment(
            id = thread.id,
            title = title,
            status = status,
            summary = summary,
            latestReply = latestReply,
        )
    }

    private val targets = linkedMapOf<String, Target>()
    private val receipts = mutableMapOf<String, LiveReceipt>()
    private val emittedNotificationIds = mutableSetOf<String>()
    private val _notifications = MutableStateFlow<List<LiveClarkNotification>>(emptyList())
    override val notifications: StateFlow<List<LiveClarkNotification>> = _notifications.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.completedTurnEvents.collect(::onTurnCompleted)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.failedTurnEvents.collect(::onTurnFailed)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.backgroundResults.collect(::onBackgroundArrival)
        }
        scope.launch {
            engine.liveWork().collect(::onWorkUpdated)
        }
    }

    @Synchronized
    override fun assignments(): List<LiveAssignment> {
        val account = currentAccount() ?: return emptyList()
        return targets.values.filter { it.account == account }.map { it.snapshot() }
    }

    @Synchronized
    override fun dismissNotification(id: String) {
        _notifications.value = _notifications.value.filterNot { it.id == id }
    }

    @Synchronized
    fun reset() {
        targets.values.forEach { it.generation++ }
        targets.clear()
        // A delayed duplicate decision must not turn into a new assignment on another account.
        // Keep only the opaque request IDs, without old thread IDs, titles or delivery details.
        receipts.replaceAll { _, _ -> LiveReceipt(LiveStatus.Unavailable) }
        emittedNotificationIds.clear()
        _notifications.value = emptyList()
    }

    @Synchronized
    fun forget(id: String) {
        targets.remove(id)?.let { it.generation++ }
        _notifications.value = _notifications.value.filterNot { it.sessionId == id }
    }

    @Synchronized
    private fun current(target: Target, expectedGeneration: Int? = null): Boolean =
        targets[target.thread.id] === target &&
            !target.uncertain &&
            target.account == currentAccount() &&
            (expectedGeneration == null || target.generation == expectedGeneration)

    private fun emitNotificationLocked(notification: LiveClarkNotification) {
        if (!emittedNotificationIds.add(notification.id)) return
        _notifications.value = (_notifications.value + notification).takeLast(MAX_NOTIFICATIONS)
    }

    @Synchronized
    override fun pause(assignmentId: String): LiveReceipt {
        val refused = LiveReceipt(LiveStatus.Unavailable)
        val account = currentAccount() ?: return refused
        if (!scope.isActive || assignmentId.isBlank()) return refused
        val target = targets[assignmentId] ?: return refused
        if (target.account != account || target.uncertain) return refused
        target.generation++
        target.pauseGeneration++
        target.paused = true
        target.status = LiveAssignmentState.Paused
        target.summary = "Paused"
        val id = target.thread.id
        emitNotificationLocked(
            LiveClarkNotification(
                id = "paused:$id:${target.pauseGeneration}",
                assignmentId = id,
                sessionId = id,
                title = target.title,
                kind = LiveClarkNotificationKind.Paused,
                previewText = liveText("Paused", "Gepauzeerd") + " · " + target.title,
                timestampMs = System.currentTimeMillis(),
            ),
        )
        scope.launch { engine.stopLive(id) }
        return LiveReceipt(LiveStatus.Accepted, id)
    }

    @Synchronized
    override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
        val refused = LiveReceipt(LiveStatus.Unavailable)
        val account = currentAccount() ?: return refused
        if (!scope.isActive || request.requestId.isBlank() || request.brief.isBlank() ||
            request.brief.length > MAX_BRIEF_CHARS || request.context.orEmpty().length > MAX_CONTEXT_CHARS) return refused
        receipts[request.requestId]?.let { receipt ->
            return receipt.takeIf { targets[it.assignmentId]?.account == account } ?: refused
        }
        val accountTargets = targets.values.filter { it.account == account }
        val target = when {
            !request.followUp -> {
                if (request.assignmentId != null) return refused
                Target(account, request.brief.trim().lineSequence().first().take(96)).also { targets[it.thread.id] = it }
            }
            request.assignmentId != null -> targets[request.assignmentId]?.takeIf { it.account == account } ?: return refused
            accountTargets.isEmpty() -> return refused
            accountTargets.size == 1 -> accountTargets.single()
            else -> when (val matched = matchAssignment(request.brief, accountTargets.map { it.snapshot() })) {
                is AssignmentMatch.Single -> targets[matched.assignment.id] ?: return refused
                is AssignmentMatch.Ambiguous -> return LiveReceipt(LiveStatus.Ambiguous)
                AssignmentMatch.None -> return refused
            }
        }
        if (!current(target)) return refused
        val id = target.thread.id
        val resuming = request.followUp && target.paused
        target.paused = false
        target.status = LiveAssignmentState.Active
        val myGeneration = target.generation
        val mySeq = ++target.submissionSeq
        val queued = LiveReceipt(LiveStatus.Queued, id)
        receipts[request.requestId] = queued
        val previous = target.tail
        target.tail = scope.launch {
            yield() // Even an immediate dispatcher must return the local id before starting I/O.
            previous?.join()
            // A second utterance can be queued before Booper admits the first. Only the
            // preceding receipt tells us whether this thread already exists.
            val createSession = synchronized(this@LiveHandoffBinding) { !target.sessionCreated }
            val text = formatLiveAssignmentInput(request.brief, request.context)
            val delivery = if (!current(target, myGeneration)) ChatEngine.LiveDelivery.Unavailable else {
                engine.handoffLive(
                    thread = target.thread,
                    create = createSession,
                    account = account,
                    requestId = request.requestId,
                    text = text,
                    allowResume = resuming,
                    screenshot = request.screenshot?.image,
                ) { current(target, myGeneration) && request.screenshot?.stillShared?.invoke() != false }
            }
            val status = when (delivery) {
                ChatEngine.LiveDelivery.Accepted -> LiveStatus.Accepted
                ChatEngine.LiveDelivery.Uncertain -> LiveStatus.Uncertain
                ChatEngine.LiveDelivery.Unavailable -> LiveStatus.Unavailable
            }
            val receipt = LiveReceipt(status, id)
            synchronized(this@LiveHandoffBinding) {
                if (receipts[request.requestId] == queued) receipts[request.requestId] = receipt
                when (status) {
                    LiveStatus.Accepted -> {
                        target.sessionCreated = true
                        if (target.account == currentAccount() && targets[id] === target) {
                            if (target.completedSeq < mySeq && !target.paused && !target.uncertain &&
                                target.status != LiveAssignmentState.NeedsApproval) {
                                target.status = LiveAssignmentState.Active
                            }
                            emitNotificationLocked(
                                LiveClarkNotification(
                                    id = "accepted:$id:${request.requestId}",
                                    assignmentId = id,
                                    sessionId = id,
                                    title = target.title,
                                    kind = LiveClarkNotificationKind.Accepted,
                                    previewText = if (request.followUp) {
                                        liveText("Follow-up sent", "Vervolgvraag verstuurd") + " · " + request.brief
                                    } else {
                                        liveText("Accepted", "Geaccepteerd") + " · " + target.title
                                    },
                                    timestampMs = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    LiveStatus.Uncertain -> {
                        target.uncertain = true
                        target.status = LiveAssignmentState.Uncertain
                        target.summary = "Check the chat before asking again."
                        if (target.account == currentAccount() && targets[id] === target) {
                            emitNotificationLocked(
                                LiveClarkNotification(
                                    id = "uncertain:$id:${request.requestId}",
                                    assignmentId = id,
                                    sessionId = id,
                                    title = target.title,
                                    kind = LiveClarkNotificationKind.Error,
                                    previewText = liveText("Check the chat before asking again.", "Controleer de chat voordat je het opnieuw vraagt."),
                                    timestampMs = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    LiveStatus.Unavailable -> {
                        if (!request.followUp && !target.paused && !target.sessionCreated) {
                            targets.remove(id)
                        } else if (request.followUp && !target.paused && !target.uncertain && target.latestReply.isNotBlank()) {
                            target.status = LiveAssignmentState.Completed
                        }
                    }
                    else -> Unit
                }
            }
            onReceipt(receipt)
        }
        return queued
    }

    @Synchronized
    private fun onTurnCompleted(completed: ChatEngine.CompletedTurn) {
        val account = currentAccount() ?: return
        val target = targets[completed.sessionId] ?: return
        if (target.account != account) return
        val replyText = completed.text.trim().ifBlank {
            completed.files.takeIf { it.isNotEmpty() }?.let { "Shared ${it.joinToString(", ")}" }.orEmpty()
        }
        if (replyText.isBlank()) return
        target.completedSeq = target.submissionSeq
        target.latestReply = replyText
        target.summary = concisePreview(replyText)
        if (!target.paused && !target.uncertain) {
            target.status = LiveAssignmentState.Completed
        }
        val runKey = completed.runId?.takeIf { it.isNotBlank() } ?: completed.messageId
        emitNotificationLocked(
            LiveClarkNotification(
                id = "reply:${completed.sessionId}:$runKey",
                assignmentId = target.thread.id,
                sessionId = completed.sessionId,
                title = target.title,
                kind = LiveClarkNotificationKind.Reply,
                previewText = replyText,
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    @Synchronized
    private fun onTurnFailed(failed: ChatEngine.FailedTurn) {
        val account = currentAccount() ?: return
        val target = targets[failed.sessionId] ?: return
        if (target.account != account || target.paused) return
        target.completedSeq = target.submissionSeq
        target.summary = concisePreview(failed.error)
        if (!target.uncertain) {
            target.status = LiveAssignmentState.Uncertain
        }
        val runKey = failed.runId?.takeIf { it.isNotBlank() } ?: failed.messageId
        emitNotificationLocked(
            LiveClarkNotification(
                id = "error:${failed.sessionId}:$runKey",
                assignmentId = target.thread.id,
                sessionId = failed.sessionId,
                title = target.title,
                kind = LiveClarkNotificationKind.Error,
                previewText = failed.error,
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    @Synchronized
    private fun onBackgroundArrival(arrival: ChatEngine.BackgroundArrival) {
        val account = currentAccount() ?: return
        val target = targets[arrival.sessionId] ?: return
        if (target.account != account) return
        val text = arrival.result.summary.trim().ifBlank { "Background result received" }
        val isFailure = arrival.result.status == BackgroundStatus.Failed
        target.latestReply = text
        target.summary = concisePreview(text)
        if (!target.paused && !target.uncertain && target.status != LiveAssignmentState.NeedsApproval &&
            !engine.activity.value.containsKey(arrival.sessionId)) {
            target.status = if (isFailure) LiveAssignmentState.Uncertain else LiveAssignmentState.Completed
        }
        emitNotificationLocked(
            LiveClarkNotification(
                id = "background:${arrival.sessionId}:${arrival.key}",
                assignmentId = target.thread.id,
                sessionId = arrival.sessionId,
                title = target.title,
                kind = if (isFailure) LiveClarkNotificationKind.Error else LiveClarkNotificationKind.Reply,
                previewText = text,
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun onWorkUpdated(workMap: Map<String, ChatWork>) {
        val trackedIds = synchronized(this) { targets.keys.toSet() }
        if (trackedIds.isEmpty()) return
        val snapshots = workMap
            .filterKeys { it in trackedIds }
            .mapValues { (sessionId, work) ->
                val approval = if (work.state == WorkState.Approval) {
                    engine.conversation(sessionId).value.messages.lastOrNull()?.approval
                } else null
                work to approval
            }
        synchronized(this) {
            val account = currentAccount() ?: return
            for ((sessionId, target) in targets) {
                if (target.account != account || target.paused || target.uncertain) continue
                val pair = snapshots[sessionId]
                if (pair == null) {
                    if (target.status == LiveAssignmentState.NeedsApproval) {
                        target.status = if (target.latestReply.isNotBlank()) LiveAssignmentState.Completed else LiveAssignmentState.Active
                    }
                    continue
                }
                val (work, approval) = pair
                when (work.state) {
                    WorkState.Approval -> {
                        val approvalKey = approval?.requestId?.takeIf { it.isNotBlank() }
                            ?: work.request?.takeIf { it.isNotBlank() }
                            ?: "${approval?.runId.orEmpty()}:${approval?.command.orEmpty()}"
                        val preview = approval?.description?.takeIf { it.isNotBlank() }
                            ?: approval?.command?.takeIf { it.isNotBlank() }
                            ?: liveText("Approval needed", "Goedkeuring nodig")
                        target.status = LiveAssignmentState.NeedsApproval
                        target.summary = concisePreview(preview)
                        emitNotificationLocked(
                            LiveClarkNotification(
                                id = "approval:$sessionId:$approvalKey",
                                assignmentId = target.thread.id,
                                sessionId = sessionId,
                                title = target.title,
                                kind = LiveClarkNotificationKind.ApprovalNeeded,
                                previewText = preview,
                                timestampMs = System.currentTimeMillis(),
                            ),
                        )
                    }
                    WorkState.Running, WorkState.Reconnecting, WorkState.Background -> {
                        if (target.status == LiveAssignmentState.NeedsApproval) {
                            target.status = LiveAssignmentState.Active
                        }
                    }
                    WorkState.Stopping -> Unit
                }
            }
        }
    }
}
