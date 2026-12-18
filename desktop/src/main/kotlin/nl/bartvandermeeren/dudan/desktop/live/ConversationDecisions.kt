package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

/** A choice can select a span of the user's own words. It cannot supply an agent prompt. */
enum class ConversationIntent(val description: String) {
    Ignore("Aside, acknowledgement ('No, that's fine', 'Nee, dat is prima'), venting/profanity, side-talk, thinking aloud, incomplete or ambiguous speech. Never pause active work for an aside."),
    Clarify("The speaker is clearly asking Dudan to act but the request is incomplete or the target is unclear. Never for background speech."),
    SendMessage("The speaker explicitly instructs Dudan to send one chat message or email now. Never choose for drafting, typing, quoting, talking about sending, scheduled sends, payments, posting, or any other operation."),
    Start("A new desktop instruction while idle, including explicit local dictation and navigation."),
    Replace("Stop the ongoing desktop goal and do a different task instead ('Actually, open Excalidraw', 'Nee, open toch Kladblok'). No special words are required."),
    Correct("The speaker answers a desktop question, refines the target or adds a step ('Make the middle one green', 'Wait, make that 134 for Breda', 'No, the other window', 'Niet opslaan'). Keeps unfinished compatible work."),
    Consequential("A desktop task or correction involving sending external messages/emails, deleting/wiping files, publishing, buying/paying, merging, or changing permissions. Saving or editing local files (Save, Save As, Opslaan) is NOT consequential — choose the appropriate desktop intent."),
    Cancel("Clearly abandon or hold the current desktop task (e.g. 'Stop', 'Hold on', 'Wacht', 'Laat maar'), not casual aside or hesitation. Keep listening."),
    End("Explicitly end the listening session itself."),
    Hide("Revoke screen access, keep listening."),
    Question("Answer a question for Dudan without changing the current work."),
    WholeScreenQuestion("Only for an explicit question about the entire current screen, including other visible windows. Never for a single window, a prior screen, dictation or a command. Ask permission before sharing."),
    Assign("Explicitly addressing Clark with a separate assignment, no local work."),
    FollowUp("Refine an existing Clark assignment."),
    Result("Show an existing Clark reply."),
    MissingScreen("Ask for missing evidence."),
    Both("Explicit Clark assignment or follow-up combined with a separate local desktop instruction at the marked boundary."),
    Decline("The user refuses the pending action."),
    PauseAssignment("Addressing Clark to pause, hold, or stop one specific assignment while keeping other assignments running."),
    Rule("Define, finish, list, change or remove temporary rules, filters or shortcuts, including incomplete rule introductions, approval events, Clark replies and finger snaps. Never execute the action being defined. Exclude dictation, asides and examples."),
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
    val pendingQuestion: String = "",
    val pendingSendQuestion: Boolean = false,
    val allowRule: Boolean = true,
    val sharingScreen: Boolean = false,
)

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
 * pause or cancel active desktop work (see "Let me talk while you work" in `GOAL.md`).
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

private val EXTRA_CONSEQUENTIAL_UTTERANCE_REGEX = Regex(
    """(?i)(?<![\p{L}\d])(?:stuur|afrekenen|uninstall|restart|reboot|herstarten|afsluiten|machtig|machtigen|intrekken|submit|indienen|push|force[\s-]?push)(?![\p{L}\d])""",
)

private val READ_ONLY_REQUEST = Regex(
    """(?i)^(?:open|show|view|look up|search|find|read|check|explain|toon|laat zien|bekijk|zoek|vind|lees|controleer|leg uit)\b""",
)
private val TOPIC_MENTION = Regex(
    """(?i)\b(?:(?:deploy|merge|push|payment)[ -](?:logs?|history|status|reports?|conflicts?|conflicten)|te koop)\b""",
)
private val ANOTHER_STEP = Regex("""(?i)[;,\n]|[.!?]\s|\b(?:and|then|also|en|dan|daarna|vervolgens)\b""")

/** Only narrow topic mentions in a single read-only request. Control labels always use the full risk list. */
internal fun isConsequentialUtterance(text: String): Boolean {
    fun sensitive(value: String) =
        CommandDslParser.isRiskyLabel(value) || EXTRA_CONSEQUENTIAL_UTTERANCE_REGEX.containsMatchIn(value)
    if (!sensitive(text)) return false
    val request = LocalCommandGrammar.stripLeadingFillers(text)
    if (!READ_ONLY_REQUEST.containsMatchIn(request) || ANOTHER_STEP.containsMatchIn(request)) return true
    return sensitive(TOPIC_MENTION.replace(request, " "))
}

// A Clark request must never become a local instruction in its entirety, even when
// transcription drops the comma after the name. Keep an explicit opt-out for asides.
internal fun conversationChoices(
    text: String, ctx: ConversationContext, acting: Boolean = false, focusedTitle: String = "", focusedProcess: String = "",
): Map<String, String> = buildMap {
    val toClark = addressed.containsMatchIn(text)
    val split = toClark && splitAssignment(text) != null
    val continuing = acting || ctx.pendingQuestion.isNotBlank()
    val consequentialCue = !toClark && !ctx.partial && isConsequentialUtterance(text)

    for (intent in ConversationIntent.entries) {
        val allowed = when (intent) {
            ConversationIntent.Ignore -> true
            ConversationIntent.WholeScreenQuestion ->
                ctx.sharingScreen && !continuing && !ctx.partial && !ctx.pending && !toClark
            ConversationIntent.Clarify -> !continuing && ctx.extendedIntents && !ctx.partial && !toClark && !ctx.pending
            ConversationIntent.SendMessage -> ctx.extendedIntents && !ctx.partial && !toClark && !ctx.pending
            ConversationIntent.Replace -> continuing && !ctx.partial && !toClark
            ConversationIntent.Start -> !continuing && !ctx.partial && !toClark
            ConversationIntent.PauseAssignment, ConversationIntent.Result, ConversationIntent.MissingScreen -> false
            ConversationIntent.Rule -> ctx.extendedIntents && ctx.allowRule && !toClark && !ctx.partial
            // While acting, decide whether to correct or replace the goal independently of risk.
            ConversationIntent.Consequential -> consequentialCue && !continuing
            ConversationIntent.ApprovalAllow -> false
            ConversationIntent.ApprovalDeny -> ctx.extendedIntents && ctx.pending && !ctx.partial && !toClark
            else -> when {
                ctx.partial -> !toClark && intent in listOf(ConversationIntent.Cancel, ConversationIntent.Correct)
                split -> intent == ConversationIntent.Both
                toClark -> intent == ConversationIntent.Assign || (!ctx.extendedIntents && intent == ConversationIntent.FollowUp)
                intent == ConversationIntent.Decline -> ctx.pending
                else -> intent !in listOf(ConversationIntent.Assign, ConversationIntent.FollowUp, ConversationIntent.Both)
            }
        }
        if (allowed) put(intent.name, intent.description)
    }

    if (toClark && !ctx.partial) {
        if (ctx.extendedIntents) clarkChoices(ctx, split, focusedTitle, focusedProcess)
        else if (!split) ctx.assignments.forEachIndexed { index, (_, title) ->
            put("FollowUp$index", "Refine this assignment: " + title.take(110))
        }
    }
}

/** Unlike hotkey routing, a missing or malformed decision has no local execution fallback. */
internal class ConversationDecisions(http: OkHttpClient, private val egress: EgressGate = EgressGate()) {
    private val client = http.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS).build()

    suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
        return evaluateRemote(input, prefs)
    }

    private suspend fun evaluateRemote(input: DecisionInput, prefs: LivePrefs): DecisionOutput = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val ctx = requireNotNull(input.conversation)
        val choices = conversationChoices(input.utterance, ctx, input.acting, input.activeWindow, input.activeProcess)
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
                appendLine("Asides like 'No, that's fine', 'Nee, dat is prima', venting ('Jezus Christus, dit werkt echt niet'), and side-talk are Ignore and must never pause work. Use the full utterance and current goal to distinguish a correction from a new task.")
                if ("SendMessage" in choices) {
                    appendLine("Use SendMessage only for a clear request from the speaker to send a message now. An explicit send request takes precedence over Consequential. Background speech and unclear addressees are Ignore.")
                    if (ctx.pendingSendQuestion) appendLine("The speaker already requested one immediate send. Use SendMessage also for an answer that clearly fills in missing details and keeps that send request. If the speaker withdraws or questions sending, choose Cancel, Correct or Replace instead.")
                    if ("Clarify" in choices) appendLine("For an unclear request directed to you choose Clarify.")
                }
                if (ctx.pendingQuestion.isNotBlank() && !toClark) {
                    appendLine("Pending desktop question (context only): ${JsonPrimitive(ctx.pendingQuestion.take(500))}")
                    appendLine("Choose Correct for an answer, even a short choice or location. Replace for a different task. Cancel to abandon it. Ignore background or unclear speech. An answer never grants approval.")
                }
                if (input.acting && !toClark && !ctx.partial) appendLine("Work is underway. Only change it for a clear command directed to the operator. Background voices, remarks to other people, quoted commands, noise, isolated fillers and ambiguous speech must be Ignore. Choose Cancel to stop, Correct to amend or extend this goal, Replace to switch tasks. No wake word or special wording is required. If unsure, choose Ignore.")
                if (toClark) {
                    appendLine(CLARK_ROUTING)
                    ctx.assignments.forEachIndexed { index, (_, summary) ->
                        appendLine("Assignment $index: ${JsonPrimitive(summary.take(260))}")
                    }
                    if (split != null) {
                        appendLine("For independent instructions choose the correct Both variant (new or existing assignment, with or without screen). Clark part: " + split.first)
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
                        "Respect who is being addressed. Direct dictation is a desktop instruction even if the text mentions Clark. Quoted examples or speech to someone else are not commands. Mentioning Clark mid-sentence without 'Type'/'Typ' is not an assignment. Acknowledgements ('No, that's fine', 'Nee, dat is prima'), venting, and ambient speech are Ignore and never cancel work. Prefer a specific FollowUp when uniquely identifiable.",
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
            .build()
        try {
            ensureActive()
            client.decisionResponse(egress, "decision.conversation", req, payload) { raw ->
                val root = Json.parseToJsonElement(raw).jsonObject
                val answer = root.getValue("answers").jsonArray.single().jsonObject
                require(answer.requiredText("name") == "route" && answer.requiredText("type") == "choice")
                val value = answer.requiredText("choice")
                require(value in choices)
                val confidence = answer["probability"]?.jsonPrimitive?.doubleOrNull
                    ?: answer["confidence"]?.jsonPrimitive?.doubleOrNull

                val choice = clarkChoice(value, ctx)
                val intent = choice.intent
                val clarkPart = when (intent) {
                    ConversationIntent.Both -> split?.first
                    ConversationIntent.Assign, ConversationIntent.FollowUp, ConversationIntent.PauseAssignment -> input.utterance.trim()
                    else -> null
                }
                val desktopPart = if (intent == ConversationIntent.Both) split?.second else null
                val ruleUtterance = input.utterance.trim().takeIf { intent == ConversationIntent.Rule }
                val latency = (System.nanoTime() - started) / 1_000_000L

                DecisionOutput(
                    forMe = intent != ConversationIntent.Ignore,
                    route = if (intent == ConversationIntent.Ignore) LiveRoute.Ignore else LiveRoute.ScreenAction,
                    risk = if ((desktopPart != null && isConsequentialUtterance(desktopPart)) ||
                        intent == ConversationIntent.Consequential || intent == ConversationIntent.SendMessage ||
                        (intent in listOf(ConversationIntent.Correct, ConversationIntent.Replace, ConversationIntent.Start) &&
                            isConsequentialUtterance(input.utterance))
                    ) ActionRisk.Irreversible else ActionRisk.Safe,
                    latencyMs = latency,
                    provider = "openai-decisions",
                    intent = intent,
                    assignmentId = choice.id,
                    attachScreenForAgent = choice.screen,
                    clarkPart = clarkPart,
                    desktopPart = desktopPart,
                    pauseAssignment = intent == ConversationIntent.PauseAssignment,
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
