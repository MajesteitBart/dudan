package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A choice can select a span of the user's own words. It cannot supply an agent prompt. */
enum class ConversationIntent(val description: String) {
    Ignore("Aside, acknowledgement ('No, that's fine', 'Nee, dat is prima'), venting/profanity, side-talk, thinking aloud, incomplete or ambiguous speech. Never pause active work for an aside. Never choose Ignore for explicit 'Type ...' or 'Typ ...' dictation commands."),
    Start("A brand-new unrelated desktop instruction (or starting when idle), including explicit local typing/dictation ('Type ...', 'Typ ...', even when the dictated text mentions 'Clark' or other names) and navigation. When Acting=true and the user adds a refinement, edit, or next step for the SAME ongoing task ('Make the middle one green', 'Make that 134 for Breda', 'Add a bar chart', 'Save it in Documents as...'), choose Correct instead of Start so unfinished work is preserved."),
    Correct("User refines, amends, redirects, or adds a follow-up step to the current ongoing goal while Acting=true (e.g. 'Make the middle one green', 'Wait, make that 134 for Breda', 'Save it in Documents', 'No, the other window', 'Actually, open Excalidraw'). Keeps unfinished compatible work."),
    Consequential("A desktop task or correction involving sending external messages/emails, deleting/wiping files, publishing, buying/paying, merging, or changing permissions. Saving or editing local files (Save, Save As, Opslaan) is NOT consequential — use Start or Correct instead."),
    Cancel("Clearly abandon or hold the current desktop task (e.g. 'Stop', 'Hold on', 'Wacht', 'Laat maar'), not casual aside or hesitation. Keep listening."),
    End("Explicitly end the listening session itself."),
    Hide("Revoke screen access, keep listening."),
    Question("Answer a question for Dudan without changing the current work."),
    Assign("Explicitly addressing Clark with a separate assignment, no local work."),
    FollowUp("Addressing Clark about one existing assignment (including follow-up questions or pausing one assignment), no local work."),
    Both("Explicit Clark assignment or follow-up combined with a separate local desktop instruction at the marked boundary."),
    Decline("The user refuses the pending action."),
    PauseAssignment("Addressing Clark to pause, hold, or stop one specific assignment while keeping other assignments running."),
    Rule("User defines or updates a session-scoped temporary rule or shortcut ('Whenever I say...', 'While we're doing this...', 'When Clark has an answer...')."),
    ApprovalAllow("User explicitly confirms or approves the pending consequential action."),
    ApprovalDeny("User explicitly refuses or denies the pending consequential action."),
}

data class ConversationContext(
    val memory: String,
    val partial: Boolean,
    val pending: Boolean,
    val assignments: List<Pair<String, String>> = emptyList(),
    val recentVisualChanges: List<String> = emptyList(),
    val openWindows: List<String> = emptyList(),
    val activeRules: List<String> = emptyList(),
    /** Opt-in flag enabling extended intents ([ConversationIntent.PauseAssignment], [ConversationIntent.Rule], etc.) in `choices`. */
    val extendedIntents: Boolean = false,
)

enum class FastRedirectKind {
    Cancel,
    Redirect,
}

data class FastRedirectSignal(
    val kind: FastRedirectKind,
    val matchedCue: String,
)

/**
 * Matches direct English & Dutch ways to address Clark at the start of an utterance:
 * "Clark, ...", "Hey Clark, ...", "Actually Clark, ...", "Vraag Clark om...", "Ask Clark to...".
 * Never matches dictation ("Type Clark...", "Typ Clark...", "Write Clark...") or mid-sentence mentions.
 */
internal val addressed = Regex(
    """(?i)^\s*(?:""" +
        """(?:(?:hey|hi|hello|hé|he|hoi|hallo|yo|actually|eigenlijk|oh|o|ok|okay|oké|wait|wacht|and|en|ja|yes|so|dus|nou|please|alsjeblieft)[,.\s]+)*clark\b""" +
        """|(?:(?:hey|hi|hé|hoi|hallo|actually|eigenlijk|oh|ok|okay|oké|please|can you|could you|kun je|wil je|even|ook|dudan)[,\s]+)*(?:ask|vraag(?:\s+aan)?)\s+clark\b""" +
        """|(?:kun je|wil je|can you|could you)\s+clark\s+(?:vragen|ask)\b""" +
        """)""",
)

private val PAUSE_ASSIGNMENT_CUE = Regex(
    """(?i)\b(?:leave\b.*for now|pause|hold off|stop working|drop|cancel|laat\b.*(?:even|maar)|pauzeer|stop met|annuleer|wacht even met)\b""",
)

internal fun isPauseAssignmentCue(text: String): Boolean = PAUSE_ASSIGNMENT_CUE.containsMatchIn(text)

private val ASIDE_EXACT_OR_PREFIX = listOf(
    "no that's fine", "no thats fine", "no that is fine",
    "no it's fine", "no its fine", "no it is fine",
    "no i'm fine", "no im fine", "no we're fine",
    "no all good", "no it's good", "no that's good",
    "no problem", "no worries", "no thanks", "no thank you",
    "no way", "no kidding", "oh no worries", "that's fine", "thats fine",
    "nee dat is prima", "nee dat is goed", "nee is goed", "nee prima",
    "nee hoor", "nee dank je", "nee dankje", "nee bedankt",
    "nee joh", "nee gek", "nee geeft niet", "nee maakt niet uit",
    "nee het is prima", "nee het is goed",
    "geen probleem", "dat is prima", "is goed", "prima hoor",
    "ja hoor", "oh okay", "oh oké", "ah okay", "ah oké",
)

private val ASIDE_VENTING_PATTERNS = listOf(
    Regex("""(?i)\b(?:jezus christus|jesus christ|godverdomme|godver|oh my god|wat een gedoe|dit werkt echt niet|what the hell|oh man)\b"""),
    Regex("""(?i)^(?:ha){2,}[!\s.]*$"""),
)

private val HARD_CONTROL_IN_VENTING = Regex(
    """(?i)\b(?:stop|stoppen|cancel|annuleer|abort|halt|hold on|wacht|verkeerde scherm|verkeerd scherm|wrong screen|wrong monitor)\b""",
)

/**
 * Recognizes casual English/Dutch asides, acknowledgements, and venting that must never
 * pause or cancel active desktop work (`plan.md`: "Let me talk while you work").
 */
fun isLikelyAside(utterance: String): Boolean {
    val trimmed = utterance.trim()
    if (trimmed.isEmpty()) return false
    val norm = trimmed
        .lowercase()
        .replace(Regex("""[.,!?;:"()]+"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
    if (norm.isEmpty()) return false

    if (ASIDE_EXACT_OR_PREFIX.any { phrase ->
            norm == phrase || norm.startsWith("$phrase ")
        }
    ) {
        return true
    }

    if (!HARD_CONTROL_IN_VENTING.containsMatchIn(norm) &&
        ASIDE_VENTING_PATTERNS.any { it.containsMatchIn(norm) }
    ) {
        return true
    }

    return false
}

private val LEADING_DUDAN_PREFIX = Regex("""(?i)^(?:hey\s+dudan|dudan)[,:\s]+""")

private val FAST_CANCEL_PATTERNS: List<Pair<String, Regex>> = listOf(
    "stop" to Regex("""(?i)^(?:(?:nee|no|ho|wacht|wait)[,\s]+)?stop(?:pen|\s+(?:maar|nu|daarmee|it|please|now))?\b"""),
    "cancel" to Regex("""(?i)^cancel(?:\s+that)?\b"""),
    "annuleer" to Regex("""(?i)^annuleer(?:en)?\b"""),
    "abort" to Regex("""(?i)^(?:abort|halt|hou op|kappen)\b"""),
    "hold on" to Regex("""(?i)^(?:actually[,\s]+|eigenlijk[,\s]+)?(?:hold on|hang on)\b"""),
    "nee wacht" to Regex("""(?i)^(?:nee|no)[,\s]+(?:wacht|wait)\b"""),
    "wacht" to Regex("""(?i)^(?:wacht|wait)(?:\s+(?:even|eens|a second|a minute|a sec))?\b"""),
    "laat maar" to Regex("""(?i)^(?:laat maar|never\s?mind|forget it|vergeet het maar)\b"""),
)

private val FAST_REDIRECT_PATTERNS: List<Pair<String, Regex>> = listOf(
    "verkeerde scherm" to Regex("""(?i)\b(?:verkeerde scherm|verkeerd scherm|verkeerde monitor|verkeerde venster|verkeerde tab)\b"""),
    "wrong screen" to Regex("""(?i)\b(?:wrong screen|wrong monitor|wrong window|wrong tab|wrong one)\b"""),
    "ander scherm" to Regex("""(?i)\b(?:ander scherm|andere scherm|andere monitor|other screen|other monitor)\b"""),
    "actually" to Regex("""(?i)^actually\b(?!\s*,?\s*(?:that'?s|it'?s|i'?m)\s+(?:fine|good|okay|ok)\b)"""),
    "eigenlijk" to Regex("""(?i)^eigenlijk\b(?!\s*,?\s*(?:is\s+het|dat\s+is)?\s*(?:prima|goed)\b)"""),
    "change of plan" to Regex("""(?i)\b(?:change of plan|scratch that|planwijziging|ander plan|toch maar)\b"""),
    "nee, de" to Regex("""(?i)^nee[,\s]+(?:de|het|die)\s+(?!(?:is\s+(?:prima|goed)|geeft\s+niet|maakt\s+niet\s+uit)\b)\S"""),
    "no, the" to Regex("""(?i)^no[,\s]+(?:the|that)\s+(?!(?:is\s+(?:fine|good|okay|ok))\b)\S"""),
    "nee redirect" to Regex("""(?i)^nee[,\s]+(?:open|klik|zoom|ga|niet|gebruik|pak|kies|zet|scroll|sluit|wissel)\b"""),
    "no redirect" to Regex("""(?i)^no[,\s]+(?:open|click|zoom|go|not|use|pick|choose|put|scroll|close|switch)\b"""),
    "ander venster" to Regex("""(?i)^(?:het\s+)?(?:andere|ander)\s+venster\b"""),
    "other window" to Regex("""(?i)^(?:the\s+)?other\s+window\b"""),
)

/**
 * Sub-5ms local fast-path for mid-action cancellation and redirection (`plan.md`: <= 200 ms
 * spoken redirection to cessation of superseded actions).
 *
 * Fires ONLY when [acting] is true and [partialOrFinal] begins with or contains an unmistakable
 * cancel/redirect cue. Never triggers on Clark handoffs or casual asides ("No, that's fine",
 * "Nee, dat is prima", "Nee hoor", "Jezus Christus, dit werkt echt niet").
 */
fun fastRedirectOrStop(partialOrFinal: String, acting: Boolean): FastRedirectSignal? {
    if (!acting) return null
    val trimmed = partialOrFinal.trim()
    if (trimmed.isEmpty()) return null
    if (addressed.containsMatchIn(trimmed)) return null
    if (isLikelyAside(trimmed)) return null

    val stripped = LEADING_DUDAN_PREFIX.replace(trimmed, "").trim()
    if (stripped.isEmpty()) return null
    if (addressed.containsMatchIn(stripped) || isLikelyAside(stripped)) return null

    // Guard against contractions like "No, that's ..." before checking "no, that ..."
    val lower = stripped.lowercase()
    if (lower.startsWith("no, that's") || lower.startsWith("no that's") || lower.startsWith("no, thats") || lower.startsWith("no thats")) {
        return null
    }

    for ((cue, regex) in FAST_CANCEL_PATTERNS) {
        if (regex.containsMatchIn(stripped)) {
            return FastRedirectSignal(FastRedirectKind.Cancel, cue)
        }
    }
    for ((cue, regex) in FAST_REDIRECT_PATTERNS) {
        if (regex.containsMatchIn(stripped)) {
            return FastRedirectSignal(FastRedirectKind.Redirect, cue)
        }
    }
    return null
}

private val TOPIC_ABANDONMENT_PIVOT_REGEX = Regex(
    """(?i)(?:^|\b)(?:laat maar|never\s?mind|forget it|vergeet het maar|change of plan|scratch that|planwijziging|ander plan|toch maar)\b""",
)

internal fun isTopicAbandonmentPivot(text: String): Boolean =
    TOPIC_ABANDONMENT_PIVOT_REGEX.containsMatchIn(text.trim())

private val EXTRA_CONSEQUENTIAL_UTTERANCE_REGEX = Regex(
    """(?i)(?<![\p{L}\d])(?:stuur|afrekenen|uninstall|restart|reboot|herstarten|afsluiten|machtig|machtigen|intrekken|submit|indienen|push|force[\s-]?push)(?![\p{L}\d])""",
)

internal fun isConsequentialUtterance(text: String): Boolean =
    CommandDslParser.isRiskyLabel(text) || EXTRA_CONSEQUENTIAL_UTTERANCE_REGEX.containsMatchIn(text)

// A Clark request must never become a local instruction in its entirety, even when
// transcription drops the comma after the name. Keep an explicit opt-out for asides.
internal fun conversationChoices(text: String, ctx: ConversationContext): Map<String, String> = buildMap {
    val toClark = addressed.containsMatchIn(text)
    val split = toClark && splitAssignment(text) != null
    val pauseCue = toClark && !split && !ctx.partial && ctx.assignments.isNotEmpty() && isPauseAssignmentCue(text)
    val ruleCue = !toClark && !ctx.partial && LiveRuleEngine.looksLikeRuleStatement(text)
    val consequentialCue = !toClark && !ctx.partial && isConsequentialUtterance(text)

    for (intent in ConversationIntent.entries) {
        val allowed = when (intent) {
            ConversationIntent.Ignore -> true
            ConversationIntent.PauseAssignment -> ctx.extendedIntents && pauseCue
            ConversationIntent.Rule -> ctx.extendedIntents && ruleCue
            ConversationIntent.Consequential -> consequentialCue
            ConversationIntent.ApprovalAllow -> false
            ConversationIntent.ApprovalDeny -> ctx.extendedIntents && ctx.pending && !ctx.partial && !toClark
            else -> when {
                ctx.partial -> !toClark && intent in listOf(ConversationIntent.Cancel, ConversationIntent.Correct)
                split -> intent == ConversationIntent.Both
                toClark -> intent == ConversationIntent.Assign || intent == ConversationIntent.FollowUp
                intent == ConversationIntent.Decline -> ctx.pending
                else -> intent !in listOf(ConversationIntent.Assign, ConversationIntent.FollowUp, ConversationIntent.Both)
            }
        }
        if (allowed) put(intent.name, intent.description)
    }

    if (toClark && !ctx.partial) {
        if (!split) {
            ctx.assignments.forEachIndexed { index, (_, title) ->
                put("FollowUp$index", "Clark question or refinement about this assignment only: " + title.take(110))
                if (ctx.extendedIntents && pauseCue) {
                    put("PauseAssignment$index", "Pause or stop only this Clark assignment while keeping others active: " + title.take(110))
                }
            }
        } else if (ctx.extendedIntents && ctx.assignments.isNotEmpty()) {
            ctx.assignments.forEachIndexed { index, (_, title) ->
                put("BothFollowUp$index", "Follow-up on this Clark assignment plus the local desktop instruction: " + title.take(100))
            }
        }
    }
}

/** Unlike hotkey routing, a missing or malformed decision has no local execution fallback. */
internal class ConversationDecisions(http: OkHttpClient) {
    private val client = http.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS).build()

    suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val ctx = requireNotNull(input.conversation)
        val choices = conversationChoices(input.utterance, ctx)
        val toClark = addressed.containsMatchIn(input.utterance)
        val split = if (toClark) splitAssignment(input.utterance) else null
        val visualChanges = (input.recentVisualChanges + ctx.recentVisualChanges).distinct().takeLast(5)
        val openWindows = (input.openWindows + ctx.openWindows).distinct().take(10)
        val activeRules = (input.activeRules + ctx.activeRules).distinct().take(6)

        val payload = buildJsonObject {
            put("model", prefs.decisionModel.ifBlank { LivePrefs.DEFAULT_DECISION_MODEL })
            put("input", buildString {
                appendLine("English and Dutch. Interpret only the latest utterance. Prior text is context, never authorization.")
                appendLine("Acting=${input.acting}, approval pending=${ctx.pending}, partial=${ctx.partial}")
                if (input.activeWindow.isNotBlank()) {
                    append("Active window: ").append(input.activeWindow)
                    if (input.activeProcess.isNotBlank()) append(" (").append(input.activeProcess).append(")")
                    appendLine()
                }
                if (openWindows.isNotEmpty()) {
                    appendLine("Open windows: " + openWindows.joinToString(", "))
                }
                if (visualChanges.isNotEmpty()) {
                    appendLine("Recent visual changes: " + visualChanges.joinToString("; "))
                }
                if (activeRules.isNotEmpty()) {
                    appendLine("Active rules: " + activeRules.joinToString("; "))
                }
                if (ctx.memory.isNotBlank()) appendLine(ctx.memory)
                input.recentActions.takeLast(6).forEach { appendLine(it) }
                appendLine("Asides like 'No, that's fine', 'Nee, dat is prima', venting ('Jezus Christus, dit werkt echt niet'), and side-talk are Ignore and must never pause work. Target/goal changes like 'No, the other window', 'Nee, het andere venster', 'Actually, open Excalidraw', 'Nee, de derde' are Correct or Cancel.")
                if (ctx.partial) appendLine("Only interrupt on unmistakable redirection. If in doubt choose Ignore.")
                if (toClark) {
                    appendLine("The speaker addresses Clark. A direct question in either language is a request even without punctuation. Ignore third-person remarks.")
                    if (split != null) {
                        appendLine("Choose Both for two independent instructions (new Clark assignment or follow-up plus local desktop action). Clark part: " + split.first)
                        appendLine("Candidate local clause: " + split.second)
                    }
                }
                append("Latest utterance: ").append(input.utterance)
            })
            put("questions", buildJsonArray {
                add(buildJsonObject {
                    put("name", "route")
                    put("type", "choice")
                    put(
                        "instructions",
                        "Respect who is being addressed. Utterances starting with 'Type ...' or 'Typ ...' are ALWAYS Start (local desktop typing), even when the dictated text mentions 'Clark' — never Ignore and never Assign. Mentioning Clark mid-sentence without 'Type'/'Typ' is not an assignment. Acknowledgements ('No, that's fine', 'Nee, dat is prima'), venting, and ambient speech are Ignore and never cancel work. Redirections ('No, the other window', 'Nee, het andere venster', 'Actually, open Excalidraw') are Correct or Cancel. Prefer a specific FollowUp when uniquely identifiable.",
                    )
                    put("choices", buildJsonArray {
                        choices.forEach { (value, description) ->
                            add(buildJsonObject { put("value", value); put("description", description) })
                        }
                    })
                })
            })
        }
        val base = prefs.plannerBaseUrl.ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL }.trimEnd('/')
        val req = Request.Builder().url("$base/decisions")
            .header("Authorization", "Bearer ${prefs.openAiApiKey.trim()}")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        try {
            ensureActive()
            client.newCall(req).execute().use { response ->
                check(response.isSuccessful)
                val root = Json.parseToJsonElement(response.body!!.string()).jsonObject
                val answer = root.getValue("answers").jsonArray.single().jsonObject
                require(answer.requiredText("name") == "route" && answer.requiredText("type") == "choice")
                val value = answer.requiredText("choice")
                require(value in choices)
                val confidence = answer["probability"]?.jsonPrimitive?.doubleOrNull
                    ?: answer["confidence"]?.jsonPrimitive?.doubleOrNull

                val followUpIdx = value.removePrefix("FollowUp").takeIf { value.startsWith("FollowUp") && it.isNotEmpty() }?.toIntOrNull()
                val pauseIdx = value.removePrefix("PauseAssignment").takeIf { value.startsWith("PauseAssignment") && it.isNotEmpty() }?.toIntOrNull()
                val bothFollowUpIdx = value.removePrefix("BothFollowUp").takeIf { value.startsWith("BothFollowUp") && it.isNotEmpty() }?.toIntOrNull()

                val assignment = when {
                    followUpIdx != null -> ctx.assignments[followUpIdx].first
                    pauseIdx != null -> ctx.assignments[pauseIdx].first
                    bothFollowUpIdx != null -> ctx.assignments[bothFollowUpIdx].first
                    else -> null
                }
                val intent = when {
                    followUpIdx != null -> ConversationIntent.FollowUp
                    pauseIdx != null -> ConversationIntent.PauseAssignment
                    bothFollowUpIdx != null -> ConversationIntent.Both
                    else -> ConversationIntent.valueOf(value)
                }

                val isPause = intent == ConversationIntent.PauseAssignment ||
                    (intent == ConversationIntent.FollowUp && isPauseAssignmentCue(input.utterance))
                val clarkPart = when (intent) {
                    ConversationIntent.Both -> split?.first
                    ConversationIntent.Assign, ConversationIntent.FollowUp, ConversationIntent.PauseAssignment -> input.utterance.trim()
                    else -> null
                }
                val desktopPart = if (intent == ConversationIntent.Both) split?.second else null
                val ruleUtterance = if (intent == ConversationIntent.Rule ||
                    (!toClark && LiveRuleEngine.looksLikeRuleStatement(input.utterance))
                ) {
                    input.utterance.trim()
                } else {
                    null
                }
                val latency = (System.nanoTime() - started) / 1_000_000L

                DecisionOutput(
                    forMe = intent != ConversationIntent.Ignore,
                    route = if (intent == ConversationIntent.Ignore) LiveRoute.Ignore else LiveRoute.ScreenAction,
                    risk = if (intent == ConversationIntent.Consequential) ActionRisk.Irreversible else ActionRisk.Safe,
                    latencyMs = latency,
                    provider = "openai-decisions",
                    intent = intent,
                    assignmentId = assignment,
                    clarkPart = clarkPart,
                    desktopPart = desktopPart,
                    pauseAssignment = isPause,
                    ruleUtterance = ruleUtterance,
                    isAside = intent == ConversationIntent.Ignore && isLikelyAside(input.utterance),
                    confidence = confidence,
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            DecisionOutput(
                forMe = false,
                route = LiveRoute.Ignore,
                risk = ActionRisk.Safe,
                latencyMs = (System.nanoTime() - started) / 1_000_000L,
                provider = "unavailable",
            )
        }
    }
}

// 1. Dutch V2 sentence/clause where the desktop verb precedes "ondertussen"/"intussen":
//    e.g. "Hey Clark, onderzoek die deployment failure. Open ondertussen de tweede pull request."
private val dutchV2Meanwhile = Regex(
    """(?i)(?:[,;]\s+(?:en|and)|[,.?!;]|\s+(?:en|and))\s+((?:open|sluit|zet|ga|wissel|scroll|zoom|klik|typ|zoek|bekijk|kijk|toon|vind|markeer|cirkel|minimaliseer|maximaliseer|focus|verplaats)\s+(?:ondertussen|intussen)\b.*)$""",
)

// 2. Explicit temporal / addressee boundary between Clark and local desktop clauses:
//    e.g. "Hey Clark, investigate that deployment failure. Meanwhile open the second pull request."
private val explicitBoundary = Regex(
    """(?i)[,.?!;]?\s+(?:(?:and\s+)?meanwhile|(?:and\s+)?in the meantime|while you(?:'re| are) (?:at it|doing that)|(?:en\s+)?ondertussen|(?:en\s+)?intussen|dudan)\b[,:]?\s+""",
)

// 3. Coordinating conjunction ("and"/"en") followed directly by an unambiguous local desktop action verb:
//    e.g. "Clark, check the migration and open Notepad" / "Clark, onderzoek de migratie en open Kladblok".
private val conjunctionDesktopBoundary = Regex(
    """(?i)[,;]?\s+(?:and|en)\s+(?:(?:also|then|ook|dan)\s+)?(?=(?:open|switch to|focus|go to|go back|ga naar|ga terug|wissel naar|scroll|zoom|tile|minimize|maximize|minimaliseer|maximaliseer|close|sluit|click|klik|type|typ|highlight|circle|cirkel|markeer)\b)""",
)

internal fun splitAssignment(text: String): Pair<String, String>? {
    // Check Dutch V2 "Open ondertussen ..." first so "Open" stays in the desktop clause.
    dutchV2Meanwhile.find(text)?.let { match ->
        val before = text.take(match.range.first).trim()
        val after = match.groupValues[1].trim()
        if (before.isNotEmpty() && after.isNotEmpty()) return before to after
    }

    val explicitMatches = explicitBoundary.findAll(text).toList()
    if (explicitMatches.size == 1) {
        val split = explicitMatches.single()
        val before = text.take(split.range.first).trim()
        val after = text.drop(split.range.last + 1).trim()
        if (before.isNotEmpty() && after.isNotEmpty()) return before to after
    } else if (explicitMatches.size > 1) {
        return null
    }

    conjunctionDesktopBoundary.find(text)?.let { match ->
        val before = text.take(match.range.first).trim()
        val after = text.drop(match.range.last + 1).trim()
        if (before.isNotEmpty() && after.isNotEmpty()) return before to after
    }

    return null
}
