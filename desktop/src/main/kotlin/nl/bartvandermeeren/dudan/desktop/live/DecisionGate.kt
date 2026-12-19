package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// Trace only the JSON exchanged with a model. Never serialize a Request, URL or headers.
internal inline fun <T> tracedModelRequest(kind: String, payload: JsonObject, block: (TraceCall?) -> T): T {
    val trace = LiveTrace.current()?.request(kind, payload) ?: return block(null)
    return try {
        block(trace).also { trace.finish("ok") }
    } catch (cancel: CancellationException) {
        trace.finish("cancelled")
        throw cancel
    } catch (e: Exception) {
        trace.finish("error." + e.javaClass.simpleName)
        throw e
    }
}

internal fun Response.checkModelStatus(trace: TraceCall?) {
    trace?.event("http.response", "status" to code)
    if (!isSuccessful && trace != null) {
        // Error bodies would otherwise be discarded. Bound even non-JSON failures from custom endpoints.
        val preview = peekBody(256L * 1024 + 1)
        if (preview.contentLength() <= 256L * 1024) trace.response(preview.string())
        else trace.event("http.errorBodyTooLarge")
    }
    check(isSuccessful) { "HTTP $code" }
}

internal suspend inline fun <T> OkHttpClient.decisionResponse(
    egress: EgressGate,
    kind: String,
    request: Request,
    payload: JsonObject,
    provider: String? = null,
    noinline onAttempt: ((inputTokens: Long, latencyMs: Long) -> Unit)? = null,
    parse: (String) -> T,
): T = tracedModelRequest(kind, payload) { trace ->
    val started = System.nanoTime()
    val call = egress.modelCall(this, request, EgressPurpose.Decision, payload)
    val reader = Job(currentCoroutineContext()[Job])
    reader.invokeOnCompletion { if (it != null) call.cancel() }
    try {
        call.execute().use { response ->
            response.checkModelStatus(trace)
            val raw = response.body?.string().orEmpty()
            trace?.response(raw)
            parse(raw).also { result ->
                when (result) {
                    is DecisionOutput -> trace?.event(
                        "decision.result", "route" to result.route.name, "intent" to result.intent?.name,
                        "confidence" to result.confidence, "risk" to result.risk.name,
                    )
                    is TargetSelectionResult -> trace?.event(
                        "target.result", "outcome" to result.outcome.name, "controlId" to result.controlId,
                        "confidence" to result.confidence,
                    )
                }
            }
        }
    } finally {
        reader.complete()
        val elapsed = (System.nanoTime() - started) / 1_000_000L
        onAttempt?.invoke((payload.toString().length / 4L).coerceAtLeast(64L), elapsed)
        if (provider != null) trace?.event(
            "decision.attempt", "provider" to provider, "latencyMs" to elapsed,
        )
    }
}

enum class LiveRoute {
    ScreenAction,
    ChatAgent,
    Ignore,
}

enum class ActionRisk {
    Safe,
    Irreversible,
}

enum class DictationMode { RequestedText, Continuation, Paragraph, Line }

internal enum class RouteReason {
    Local, Unavailable, Uncertain, SecondOpinion, Clarification, Restatement, DesktopAgreement,
    RequestedText, ContinuedText, ParagraphBreak, LineBreak, Dictation, Withdrawal, SideTalk, Aside,
    Assignment, Direct, Held, ContinuedRequest,
}

data class DecisionInput(
    val utterance: String,
    val activeWindow: String = "",
    val activeProcess: String = "",
    val recentActions: List<String> = emptyList(),
    val acting: Boolean = false,
    val alwaysOn: Boolean = false,
    val assistantName: String = "",
    val conversation: ConversationContext? = null,
    val recentVisualChanges: List<String> = emptyList(),
    val openWindows: List<String> = emptyList(),
    val activeRules: List<String> = emptyList(),
)

data class DecisionOutput(
    val forMe: Boolean,
    val route: LiveRoute,
    val risk: ActionRisk,
    val attachScreenForAgent: Boolean = false,
    val latencyMs: Long = 0,
    val provider: String = "local",
    val intent: ConversationIntent? = null,
    val assignmentId: String? = null,
    val clarkPart: String? = null,
    val desktopPart: String? = null,
    val pauseAssignment: Boolean = false,
    val ruleUtterance: String? = null,
    val isAside: Boolean = false,
    val confidence: Double? = null,
    // Set by the conversation after an early launch, never inferred by the classifier.
    val pendingLaunch: String? = null,
    /** A local session reference selected from an offered list, never a model-supplied target. */
    val returnGoalId: Long? = null,
    /** Re-observe after an interruption or a dictation boundary. Never replay a local command on faith. */
    val resumeFromObservation: Boolean = false,
    /** A clarification about the addressee carries no assignment or desktop instruction. */
    val clarifyClark: Boolean = false,
    /** A repeat prompt is feedback only, never a new task, pending question or approval. */
    val needsRepeat: Boolean = false,
    /** Keep the original confidence even when an independent judgment changes the route. */
    val secondOpinionConfidence: Double? = null,
    val secondOpinionIntent: ConversationIntent? = null,
    val missingDetail: MissingDetail? = null,
    /** A high authorization score is a reason to reject late speech, never a grant of permission. */
    val authorizationDetected: Boolean = false,
    val combinedDesktop: Boolean = false,
    val dictationMode: DictationMode? = null,
    val continuesRequest: Boolean = false,
)

internal val DecisionOutput.reason: RouteReason
    get() = when {
        intent == null -> RouteReason.Unavailable
        needsRepeat -> RouteReason.Uncertain
        intent == ConversationIntent.Hold -> RouteReason.Held
        continuesRequest -> RouteReason.ContinuedRequest
        secondOpinionIntent != null && provider == "openai-decisions" -> RouteReason.SecondOpinion
        combinedDesktop -> RouteReason.DesktopAgreement
        intent == ConversationIntent.Replace && resumeFromObservation -> RouteReason.Restatement
        intent == ConversationIntent.Clarify -> RouteReason.Clarification
        intent == ConversationIntent.Dictate -> when (dictationMode) {
            DictationMode.RequestedText -> RouteReason.RequestedText
            DictationMode.Continuation -> RouteReason.ContinuedText
            DictationMode.Paragraph -> RouteReason.ParagraphBreak
            DictationMode.Line -> RouteReason.LineBreak
            null -> RouteReason.Dictation
        }
        intent == ConversationIntent.Cancel -> RouteReason.Withdrawal
        intent == ConversationIntent.SideTalk -> RouteReason.SideTalk
        intent == ConversationIntent.Ignore -> RouteReason.Aside
        clarkPart != null -> RouteReason.Assignment
        else -> RouteReason.Direct
    }

interface DecisionBackend {
    suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput
}

/**
 * Conversation turns use Jev with OpenAI fallback and never fall through to local execution.
 * Standalone commands use:
 * 1. OpenAI Decisions API (`POST /v1/decisions` with `gpt-6-luna`)
 * 2. Custom Jev / Clef-Omni HTTP endpoint
 * 3. Instant local heuristic fallback (used offline or if remote returns an error)
 */
class DecisionGate(
    private val http: OkHttpClient,
    private val local: LocalHeuristicDecisionBackend = LocalHeuristicDecisionBackend(),
    egress: EgressGate = EgressGate(),
) : DecisionBackend {
    private val session = ConversationDecisions(http, egress)
    private val openAi = OpenAiDecisionsBackend(http, local, egress)
    private val jevClef = JevClefDecisionBackend(http, local, egress)

    override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
        if (input.conversation != null) return session.evaluate(input, prefs)
        return when (prefs.decisionProvider) {
            DecisionProvider.OpenAiDecisions -> {
                if (prefs.openAiApiKey.isBlank()) local.evaluate(input, prefs)
                else openAi.evaluate(input, prefs)
            }
            DecisionProvider.JevClef -> {
                if (prefs.decisionEndpoint.isBlank()) local.evaluate(input, prefs)
                else jevClef.evaluate(input, prefs)
            }
            DecisionProvider.LocalOnly -> local.evaluate(input, prefs)
        }
    }
}

class LocalHeuristicDecisionBackend : DecisionBackend {
    override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
        val started = System.nanoTime()
        val text = input.utterance.trim()
        val lower = text.lowercase()
        if (text.isEmpty() || (input.alwaysOn && isLikelyAside(text))) {
            return DecisionOutput(
                forMe = false,
                route = LiveRoute.Ignore,
                risk = ActionRisk.Safe,
                latencyMs = elapsedMs(started),
                provider = "local",
                isAside = text.isNotEmpty() && isLikelyAside(text),
            )
        }

        val risky = isConsequentialUtterance(lower)
        val mentionsScreen = SCREEN_REF_HINTS.any { lower.contains(it) }

        // Explicit assistant handoff triggers ("ask <assistant> ...", "vraag assistent ...", "not for me").
        val assistant = input.assistantName.trim().lowercase()
        val explicitAgent = AGENT_EXPLICIT.any { startsWithWord(lower, it) } ||
            (assistant.isNotEmpty() && (
                startsWithWord(lower, "ask $assistant") ||
                    startsWithWord(lower, "hey $assistant") ||
                    startsWithWord(lower, "vraag $assistant") ||
                    startsWithWord(lower, assistant)
                ))
        if (explicitAgent) {
            return DecisionOutput(
                forMe = true,
                route = LiveRoute.ChatAgent,
                risk = if (risky) ActionRisk.Irreversible else ActionRisk.Safe,
                attachScreenForAgent = mentionsScreen,
                latencyMs = elapsedMs(started),
                provider = "local",
            )
        }

        // Direct on-screen imperative action verbs stay in the fast live loop.
        val looksLikeScreenAction = SCREEN_ACTION_HINTS.any { matchesHint(lower, it) }
        val looksLikeAgentKnowledge = !looksLikeScreenAction && AGENT_KNOWLEDGE_HINTS.any { lower.contains(it) }

        // In always-on mode, ambient side conversations that do not match an action or assistant hint must be ignored.
        if (input.alwaysOn && !looksLikeScreenAction && !looksLikeAgentKnowledge) {
            return DecisionOutput(
                forMe = false,
                route = LiveRoute.Ignore,
                risk = ActionRisk.Safe,
                latencyMs = elapsedMs(started),
                provider = "local",
                isAside = true,
            )
        }

        val route = if (looksLikeAgentKnowledge) LiveRoute.ChatAgent else LiveRoute.ScreenAction
        return DecisionOutput(
            forMe = true,
            route = route,
            risk = if (risky) ActionRisk.Irreversible else ActionRisk.Safe,
            attachScreenForAgent = route == LiveRoute.ChatAgent && mentionsScreen,
            intent = if (input.conversation != null && route == LiveRoute.ScreenAction && !input.acting)
                ConversationIntent.Start else null,
            latencyMs = elapsedMs(started),
            provider = "local",
        )
    }

    companion object {
        private val AGENT_EXPLICIT = listOf(
            "ask assistant", "ask the assistant", "ask agent", "ask the agent",
            "hey assistant", "vraag assistent", "vraag de assistent", "not for me",
        )
        private val SCREEN_ACTION_HINTS = listOf(
            // English imperatives & desktop controls
            "click", "tap", "press", "type", "scroll", "drag", "open ", "close ", "switch to",
            "select ", "check ", "uncheck ", "highlight", "search for", "search ", "go to ",
            "go back", "navigate", "submit", "reply", "focus", "minimize", "maximize", "zoom",
            "copy", "paste", "bookmarks", "look at", "show me", "find", "tile", "circle",
            "next tab", "previous tab", "new tab", "close tab", "other window", "move ",
            // Dutch imperatives & desktop controls
            "klik", "druk", "typ ", "sluit ", "selecteer", "zoek ", "ga naar", "vul ",
            "verstuur", "beantwoord", "kijk", "kijkt", "kijken", "favorieten", "bekijk",
            "toon", "laat zien", "vind", "links", "rechts", "zet naast", "terug", "cirkel",
            "markeer", "volgend tabblad", "vorig tabblad", "nieuw tabblad", "sluit tabblad",
            "maximaliseer", "minimaliseer", "ander venster", "zet links", "zet rechts",
            // Multi-monitor corrections (EN & NL)
            "verkeerde scherm", "verkeerd scherm", "ander scherm", "andere scherm",
            "andere monitor", "nog een scherm", "linker scherm", "rechter scherm",
            "hoofdscherm", "wrong screen", "wrong monitor", "other screen", "other monitor",
            "another screen", "left screen", "right screen", "left monitor", "right monitor",
        )
        private val AGENT_KNOWLEDGE_HINTS = listOf(
            "what's on my calendar", "whats on my calendar", "my calendar", "mijn agenda",
            "check my email", "my inbox", "summarize", "samenvat", "explain", "leg uit",
            "write an email", "draft a", "remind me", "herinner mij", "create a task",
            "my tasks", "mijn taken", "my invoices", "mijn facturen", "research ", "onderzoek ",
            "who is ", "what is ", "wat is ", "wie is ", "why does ", "waarom ", "how do i ", "hoe werkt ",
        )

        private fun matchesHint(lower: String, hint: String): Boolean {
            val trimmed = hint.trim()
            if (hint.endsWith(" ") || trimmed.contains(' ')) return lower.contains(hint)
            val idx = lower.indexOf(trimmed)
            if (idx < 0) return false
            val startOk = idx == 0 || !lower[idx - 1].isLetterOrDigit()
            val endIdx = idx + trimmed.length
            val endOk = endIdx == lower.length || !lower[endIdx].isLetterOrDigit()
            return startOk && endOk
        }

        private fun startsWithWord(text: String, prefix: String): Boolean {
            if (!text.startsWith(prefix)) return false
            if (text.length == prefix.length) return true
            return !text[prefix.length].isLetterOrDigit()
        }

        private val SCREEN_REF_HINTS = listOf(
            "this", "here", "screen", "chart", "page", "window", "error", "email", "message",
            "dit", "deze", "hier", "scherm", "grafiek", "pagina", "venster", "foutmelding",
        )
        private val ALWAYS_ON_NOISE_WORDS = setOf(
            "uh", "uhh", "um", "umm", "eh", "ehm", "hmm", "hm", "oh", "ah", "ja", "nee",
            "yeah", "yep", "nope", "okay", "ok", "oké", "nou", "dus", "thanks", "bedankt",
            "thank you", "you", "bye",
        )

        internal fun noise(text: String) = text.trim().trimEnd('.', ',', '!', '?').lowercase() in ALWAYS_ON_NOISE_WORDS
    }
}

/** Unaddressed noise in the offline shortcut path. Conversation steering always uses the decision. */
internal fun isLikelyAside(text: String) = LocalHeuristicDecisionBackend.noise(text)

/**
 * Calls OpenAI's Decisions API (`POST /v1/decisions` with `gpt-6-luna`) using the official
 * `questions` (`choice` / `predicate`) schema and parses `answers`, evaluating `route`,
 * `irreversible`, and `needs_screen_context` in a single batched call.
 * Automatically falls back to [LocalHeuristicDecisionBackend] if the endpoint is unreachable or unavailable.
 */
class OpenAiDecisionsBackend(
    private val http: OkHttpClient,
    private val fallback: LocalHeuristicDecisionBackend,
    private val egress: EgressGate = EgressGate(),
) : DecisionBackend {
    private val json = Json { ignoreUnknownKeys = true }
    private val shortClient = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .build()

    override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val base = prefs.plannerBaseUrl.trimEnd('/')
        val bodyJson = buildJsonObject {
            put("model", prefs.decisionModel.ifBlank { LivePrefs.DEFAULT_DECISION_MODEL })
            put("input", buildString {
                append("English and Dutch desktop voice interaction.\n")
                append("Utterance: ").append(input.utterance)
                if (input.activeWindow.isNotBlank()) {
                    append("\nActive window: ").append(input.activeWindow)
                    if (input.activeProcess.isNotBlank()) append(" (").append(input.activeProcess).append(")")
                }
                if (input.openWindows.isNotEmpty()) {
                    append("\nOpen windows: ").append(input.openWindows.take(10).joinToString(", "))
                }
                if (input.recentActions.isNotEmpty()) {
                    append("\nRecent actions: ").append(input.recentActions.takeLast(4).joinToString("; "))
                }
                if (input.recentVisualChanges.isNotEmpty()) {
                    append("\nRecent visual changes: ").append(input.recentVisualChanges.takeLast(4).joinToString("; "))
                }
                if (input.activeRules.isNotEmpty()) {
                    append("\nActive rules: ").append(input.activeRules.take(6).joinToString("; "))
                }
                if (input.assistantName.isNotBlank()) {
                    append("\nAssistant name: ").append(input.assistantName.trim().take(32))
                }
                if (input.alwaysOn) {
                    append("\nMode: always_on (hands-free ambient mic; choose ignore for casual speech, side conversations, acknowledgements like 'no, that's fine' / 'nee, dat is prima', venting, or non-commands)")
                }
            })
            put("questions", buildJsonArray {
                add(buildJsonObject {
                    put("type", "choice")
                    put("name", "route")
                    put(
                        "instructions",
                        if (input.alwaysOn) {
                            "Choose how to route this English/Dutch utterance in hands-free mode. Casual speech, side-talk, venting, and acknowledgements must be ignore."
                        } else {
                            "Choose how to route this English/Dutch utterance between direct Windows desktop control, the chat assistant, or ignore."
                        },
                    )
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("value", "screen_action")
                            put("description", "User wants to click, type, navigate, tile, inspect, highlight, or manipulate Windows apps/screens.")
                        })
                        add(buildJsonObject {
                            put("value", "chat_agent")
                            put("description", "User asks the chat assistant/Clark a direct question, research, calendar/email/tool query, or delegated task.")
                        })
                        add(buildJsonObject {
                            put("value", "ignore")
                            put("description", "Casual ambient speech, side conversation, venting, acknowledgement ('no, that's fine', 'nee, dat is prima'), or accidental noise.")
                        })
                    })
                })
                add(buildJsonObject {
                    put("type", "predicate")
                    put("name", "irreversible")
                    put("instructions", "True only if the request sends a message/email, deletes data, pays/purchases, publishes, merges, or changes permissions.")
                })
                add(buildJsonObject {
                    put("type", "predicate")
                    put("name", "needs_screen_context")
                    put("instructions", "True if chat_agent needs a screenshot of the current window to answer accurately.")
                })
            })
        }

        val req = Request.Builder()
            .url("$base/decisions")
            .header("Authorization", "Bearer ${prefs.openAiApiKey.trim()}")
            .header("Content-Type", "application/json")
            .build()

        try {
            ensureActive()
            shortClient.decisionResponse(egress, "decision.hotkey", req, bodyJson) { raw ->
                parseDecisionResponse(json.parseToJsonElement(raw), elapsedMs(started), "openai-decisions")
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            fallback.evaluate(input, prefs)
        }
    }
}

/**
 * Pluggable backend for TypeSafe Jev or Cloudflare Workers AI Clef-Omni HTTP endpoints.
 * Expects JSON response with `route` ("screen_action"|"chat_agent"|"ignore"), `irreversible` (bool),
 * and optional `needs_screen_context` (bool), or an `answers` / `decisions` / `results` map/array.
 */
class JevClefDecisionBackend(
    private val http: OkHttpClient,
    private val fallback: LocalHeuristicDecisionBackend,
    private val egress: EgressGate = EgressGate(),
) : DecisionBackend {
    private val json = Json { ignoreUnknownKeys = true }
    private val shortClient = http.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .build()

    override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val payload = buildJsonObject {
            put("utterance", input.utterance)
            put("active_window", input.activeWindow)
            put("active_process", input.activeProcess)
            put("recent_actions", buildJsonArray { input.recentActions.takeLast(4).forEach { add(JsonPrimitive(it)) } })
        }
        val builder = Request.Builder()
            .url(prefs.decisionEndpoint.trim())
            .header("Content-Type", "application/json")
        if (prefs.decisionApiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${prefs.decisionApiKey.trim()}")
        }
        try {
            ensureActive()
            shortClient.decisionResponse(egress, "decision.jev", builder.build(), payload) { raw ->
                parseDecisionResponse(json.parseToJsonElement(raw), elapsedMs(started), "jev-clef")
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            fallback.evaluate(input, prefs)
        }
    }
}

/** Compact live Windows UI Automation control candidate passed to [LunaTargetSelector]. */
data class UiControlCandidate(
    val id: String,
    val name: String,
    val role: String = "",
    val bounds: String = "",
    val state: String = "",
) {
    fun compactDescription(): String = buildString {
        if (role.isNotBlank()) append("[").append(role.trim().take(24)).append("] ")
        append(name.trim().take(80))
        if (state.isNotBlank()) append(" (").append(state.trim().take(32)).append(")")
        if (bounds.isNotBlank()) append(" @").append(bounds.trim().take(32))
    }.trim()
}

enum class TargetSelectionOutcome {
    Control,
    Wait,
    Done,
    Replan,
    Unavailable,
}

data class TargetSelectionResult(
    val outcome: TargetSelectionOutcome,
    val controlId: String? = null,
    val confidence: Double = 0.0,
    val latencyMs: Long = 0L,
    val provider: String = "openai-decisions",
)

/**
 * Target selection for the planning experiment in `GOAL.md`. Luna can choose a control,
 * wait, finish or request a new plan. The caller must validate the target in Windows.
 */
class LunaTargetSelector(http: OkHttpClient, private val egress: EgressGate = EgressGate()) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = http.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .build()

    suspend fun select(
        goal: String,
        subStep: String = "",
        controls: List<UiControlCandidate>,
        prefs: LivePrefs,
        activeWindow: String = "",
        recentActions: List<String> = emptyList(),
    ): TargetSelectionResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        if (prefs.openAiApiKey.isBlank()) {
            return@withContext TargetSelectionResult(
                outcome = TargetSelectionOutcome.Unavailable,
                latencyMs = elapsedMs(started),
                provider = "unavailable",
            )
        }

        val bounded = controls.take(MAX_CONTROLS)
        val idByChoice = LinkedHashMap<String, String>(bounded.size)
        bounded.forEachIndexed { idx, ctrl ->
            idByChoice["c${idx + 1}"] = ctrl.id
        }

        val payload = buildJsonObject {
            put("model", prefs.decisionModel.ifBlank { LivePrefs.DEFAULT_DECISION_MODEL })
            put("input", buildString {
                append("Goal: ").append(goal.trim().take(300))
                if (subStep.isNotBlank()) append("\nCurrent sub-step: ").append(subStep.trim().take(240))
                if (activeWindow.isNotBlank()) append("\nActive window: ").append(activeWindow.trim().take(120))
                if (recentActions.isNotEmpty()) {
                    append("\nRecent actions: ").append(recentActions.takeLast(4).joinToString("; "))
                }
            })
            put("questions", buildJsonArray {
                add(buildJsonObject {
                    put("type", "choice")
                    put("name", "target")
                    put(
                        "instructions",
                        "Pick the exact UI control (c1..cN) that completes the current sub-step, or wait if the UI is loading, done if already achieved, or replan if no listed control fits.",
                    )
                    put("choices", buildJsonArray {
                        bounded.forEachIndexed { idx, ctrl ->
                            add(buildJsonObject {
                                put("value", "c${idx + 1}")
                                put("description", ctrl.compactDescription().ifBlank { ctrl.id })
                            })
                        }
                        add(buildJsonObject {
                            put("value", "wait")
                            put("description", "UI is still loading or transitioning; wait briefly before acting.")
                        })
                        add(buildJsonObject {
                            put("value", "done")
                            put("description", "The goal or current sub-step is already satisfied on screen.")
                        })
                        add(buildJsonObject {
                            put("value", "replan")
                            put("description", "No listed control clearly matches; return to full vision planning.")
                        })
                    })
                })
            })
        }

        val base = prefs.plannerBaseUrl.trimEnd('/')
        val req = Request.Builder()
            .url("$base/decisions")
            .header("Authorization", "Bearer ${prefs.openAiApiKey.trim()}")
            .header("Content-Type", "application/json")
            .build()

        try {
            ensureActive()
            client.decisionResponse(egress, "decision.target", req, payload) { raw ->
                val root = json.parseToJsonElement(raw).jsonObject
                val answers = root["answers"]?.jsonArray ?: error("Missing answers")
                val answer = answers.firstOrNull {
                    (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull == "target"
                }?.jsonObject ?: answers.first().jsonObject
                val choice = answer["choice"]?.jsonPrimitive?.contentOrNull
                    ?: answer["value"]?.jsonPrimitive?.contentOrNull
                    ?: error("Missing choice")
                val confidence = answer["probability"]?.jsonPrimitive?.doubleOrNull
                    ?: answer["confidence"]?.jsonPrimitive?.doubleOrNull
                    ?: 1.0
                val latency = elapsedMs(started)
                when (choice) {
                    "wait" -> TargetSelectionResult(TargetSelectionOutcome.Wait, null, confidence, latency)
                    "done" -> TargetSelectionResult(TargetSelectionOutcome.Done, null, confidence, latency)
                    "replan" -> TargetSelectionResult(TargetSelectionOutcome.Replan, null, confidence, latency)
                    else -> {
                        val controlId = idByChoice[choice] ?: error("Unknown target choice: $choice")
                        TargetSelectionResult(TargetSelectionOutcome.Control, controlId, confidence, latency)
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            TargetSelectionResult(
                outcome = TargetSelectionOutcome.Unavailable,
                latencyMs = elapsedMs(started),
                provider = "unavailable",
            )
        }
    }

    companion object {
        const val MAX_CONTROLS = 24
    }
}

internal fun parseDecisionResponse(root: JsonElement, latencyMs: Long, provider: String): DecisionOutput {
    val obj = root.jsonObject
    val map = mutableMapOf<String, JsonElement>()
    var routeConfidence: Double? = null

    // Support flat JSON, OpenAI `answers` array (`choice` / `predicate` + `probability`),
    // and custom Jev/Clef `decisions` / `results` / `output` objects or arrays.
    obj.forEach { (k, v) -> map[k] = v }
    for (containerKey in listOf("decisions", "results", "output", "answers")) {
        when (val node = obj[containerKey]) {
            is JsonObject -> node.forEach { (k, v) -> map[k] = v }
            is JsonArray -> node.forEach { item ->
                val itemObj = item as? JsonObject ?: return@forEach
                val name = itemObj["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val type = itemObj["type"]?.jsonPrimitive?.contentOrNull?.lowercase()
                val value: JsonElement = when (type) {
                    "choice" -> {
                        if (name == "route") {
                            routeConfidence = itemObj["probability"]?.jsonPrimitive?.doubleOrNull
                                ?: itemObj["confidence"]?.jsonPrimitive?.doubleOrNull
                        }
                        itemObj["choice"] ?: itemObj["value"] ?: itemObj["result"] ?: return@forEach
                    }
                    "predicate" -> {
                        val prob = itemObj["probability"]?.jsonPrimitive?.doubleOrNull
                        if (prob != null) JsonPrimitive(prob >= 0.5)
                        else itemObj["value"] ?: itemObj["result"] ?: itemObj["answer"] ?: return@forEach
                    }
                    else -> {
                        itemObj["value"] ?: itemObj["result"] ?: itemObj["choice"]
                            ?: itemObj["probability"]?.jsonPrimitive?.doubleOrNull?.let { JsonPrimitive(it >= 0.5) }
                            ?: return@forEach
                    }
                }
                map[name] = value
            }
            else -> Unit
        }
    }

    val routeRaw = extractString(map["route"])?.lowercase() ?: "screen_action"
    val route = when (routeRaw) {
        "chat_agent", "assistant", "assistant_agent", "agent", "not_for_me" -> LiveRoute.ChatAgent
        "ignore", "noise", "none", "aside" -> LiveRoute.Ignore
        else -> LiveRoute.ScreenAction
    }
    val irreversible = extractBool(map["irreversible"]) == true
    val needsScreen = extractBool(map["needs_screen_context"]) == true
    val forMe = extractBool(map["for_me"]) ?: (route != LiveRoute.Ignore)

    return DecisionOutput(
        forMe = forMe,
        route = route,
        risk = if (irreversible) ActionRisk.Irreversible else ActionRisk.Safe,
        attachScreenForAgent = needsScreen,
        latencyMs = latencyMs,
        provider = provider,
        confidence = routeConfidence,
    )
}

private fun extractString(el: JsonElement?): String? = when (el) {
    is JsonPrimitive -> el.contentOrNull
    is JsonObject -> el["choice"]?.jsonPrimitive?.contentOrNull ?: el["value"]?.jsonPrimitive?.contentOrNull
    else -> null
}

private fun extractBool(el: JsonElement?): Boolean? = when (el) {
    is JsonPrimitive -> el.booleanOrNull
        ?: el.doubleOrNull?.let { it >= 0.5 }
        ?: el.contentOrNull?.equals("true", ignoreCase = true)
    is JsonObject -> el["probability"]?.jsonPrimitive?.doubleOrNull?.let { it >= 0.5 }
        ?: el["value"]?.jsonPrimitive?.booleanOrNull
    else -> null
}

private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L
