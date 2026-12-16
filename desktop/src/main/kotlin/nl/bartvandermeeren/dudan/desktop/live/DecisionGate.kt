package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

enum class LiveRoute {
    ScreenAction,
    ChatAgent,
    Ignore,
}

enum class ActionRisk {
    Safe,
    Irreversible,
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
)

interface DecisionBackend {
    suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput
}

/**
 * Pluggable fast decision gate supporting:
 * 1. OpenAI Decisions API (`POST /v1/decisions` with `gpt-6-luna`)
 * 2. Custom Jev / Clef-Omni HTTP endpoint
 * 3. Instant local heuristic fallback (used offline or if remote returns an error)
 */
class DecisionGate(
    private val http: OkHttpClient,
    private val local: LocalHeuristicDecisionBackend = LocalHeuristicDecisionBackend(),
) : DecisionBackend {
    private val session = ConversationDecisions(http)
    private val openAi = OpenAiDecisionsBackend(http, local)
    private val jevClef = JevClefDecisionBackend(http, local)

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
        if (text.isEmpty() || (input.alwaysOn && lower in ALWAYS_ON_NOISE_WORDS)) {
            return DecisionOutput(
                forMe = false,
                route = LiveRoute.Ignore,
                risk = ActionRisk.Safe,
                latencyMs = elapsedMs(started),
                provider = "local",
            )
        }

        val risky = CommandDslParser.isRiskyLabel(lower)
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
        val looksLikeScreenAction = SCREEN_ACTION_HINTS.any { lower.contains(it) }
        val looksLikeAgentKnowledge = !looksLikeScreenAction && AGENT_KNOWLEDGE_HINTS.any { lower.contains(it) }

        // In always-on mode, ambient side conversations that do not match an action or assistant hint must be ignored.
        if (input.alwaysOn && !looksLikeScreenAction && !looksLikeAgentKnowledge) {
            return DecisionOutput(
                forMe = false,
                route = LiveRoute.Ignore,
                risk = ActionRisk.Safe,
                latencyMs = elapsedMs(started),
                provider = "local",
            )
        }

        val route = if (looksLikeAgentKnowledge) LiveRoute.ChatAgent else LiveRoute.ScreenAction
        return DecisionOutput(
            forMe = true,
            route = route,
            risk = if (risky) ActionRisk.Irreversible else ActionRisk.Safe,
            attachScreenForAgent = route == LiveRoute.ChatAgent && mentionsScreen,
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
            "click", "tap", "press", "type", "scroll", "drag", "open ", "close ", "switch to",
            "select ", "check ", "uncheck ", "highlight", "search for", "search ", "go to ",
            "navigate", "submit", "reply", "focus", "minimize", "maximize", "zoom", "copy", "paste",
            "klik", "druk", "typ ", "open ", "sluit ", "selecteer", "zoek ", "ga naar", "vul ",
            "verstuur", "beantwoord", "scroll", "verkeerde scherm", "verkeerd scherm", "ander scherm",
            "andere scherm", "andere monitor", "nog een scherm", "linker scherm", "rechter scherm",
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
    }
}

/**
 * Calls OpenAI's Decisions API (`POST /v1/decisions` with `gpt-6-luna`) to evaluate
 * `route` (screen_action vs chat_agent) and `risk` (safe vs irreversible) in a single batched call.
 * Automatically falls back to [LocalHeuristicDecisionBackend] if the endpoint is unreachable or unavailable.
 */
class OpenAiDecisionsBackend(
    private val http: OkHttpClient,
    private val fallback: LocalHeuristicDecisionBackend,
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
            put("store", false)
            put("input", buildString {
                append("Utterance: ").append(input.utterance)
                if (input.activeWindow.isNotBlank()) {
                    append("\nActive window: ").append(input.activeWindow)
                    if (input.activeProcess.isNotBlank()) append(" (").append(input.activeProcess).append(")")
                }
                if (input.recentActions.isNotEmpty()) {
                    append("\nRecent actions: ").append(input.recentActions.takeLast(4).joinToString("; "))
                }
                if (input.assistantName.isNotBlank()) {
                    append("\nAssistant name: ").append(input.assistantName.trim().take(32))
                }
                if (input.alwaysOn) {
                    append("\nMode: always_on (hands-free ambient mic; return ignore for casual speech, side conversations, or non-commands)")
                }
            })
            put("decisions", buildJsonArray {
                add(buildJsonObject {
                    put("name", "route")
                    put("type", "choice")
                    put("options", buildJsonArray {
                        add(JsonPrimitive("screen_action"))
                        add(JsonPrimitive("chat_agent"))
                        add(JsonPrimitive("ignore"))
                    })
                    put(
                        "description",
                        if (input.alwaysOn) {
                            "screen_action if the user is giving a desktop command; chat_agent if asking the chat assistant a direct question/research/tool request; ignore if casual ambient speech, side conversation, incomplete chatter, or background noise."
                        } else {
                            "screen_action if the user wants to click, type, navigate, or manipulate the current Windows desktop; chat_agent if asking a general question, research, calendar/email/tool query, or long writing task; ignore if accidental noise."
                        },
                    )
                })
                add(buildJsonObject {
                    put("name", "irreversible")
                    put("type", "boolean")
                    put("description", "True only if the request sends a message/email, deletes data, pays/purchases, publishes, or merges.")
                })
                add(buildJsonObject {
                    put("name", "needs_screen_context")
                    put("type", "boolean")
                    put("description", "True if chat_agent needs a screenshot of the current window to answer.")
                })
            })
        }

        val req = Request.Builder()
            .url("$base/decisions")
            .header("Authorization", "Bearer ${prefs.openAiApiKey.trim()}")
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        runCatching {
            shortClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty()
                parseDecisionResponse(json.parseToJsonElement(raw), elapsedMs(started), "openai-decisions")
            }
        }.getOrElse {
            fallback.evaluate(input, prefs)
        }
    }
}

/**
 * Pluggable backend for TypeSafe Jev or Cloudflare Workers AI Clef-Omni HTTP endpoints.
 * Expects JSON response with `route` ("screen_action"|"chat_agent"|"ignore"), `irreversible` (bool),
 * and optional `needs_screen_context` (bool), or a `decisions` / `results` map/array.
 */
class JevClefDecisionBackend(
    private val http: OkHttpClient,
    private val fallback: LocalHeuristicDecisionBackend,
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
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (prefs.decisionApiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${prefs.decisionApiKey.trim()}")
        }
        runCatching {
            shortClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty()
                parseDecisionResponse(json.parseToJsonElement(raw), elapsedMs(started), "jev-clef")
            }
        }.getOrElse {
            fallback.evaluate(input, prefs)
        }
    }
}

internal fun parseDecisionResponse(root: JsonElement, latencyMs: Long, provider: String): DecisionOutput {
    val obj = root.jsonObject
    val map = mutableMapOf<String, JsonElement>()

    // Support flat JSON, `decisions` object/array, or `results` object/array.
    obj.forEach { (k, v) -> map[k] = v }
    for (containerKey in listOf("decisions", "results", "output")) {
        when (val node = obj[containerKey]) {
            is JsonObject -> node.forEach { (k, v) -> map[k] = v }
            is JsonArray -> node.forEach { item ->
                val itemObj = item as? JsonObject ?: return@forEach
                val name = itemObj["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val value = itemObj["value"] ?: itemObj["result"] ?: itemObj["choice"] ?: return@forEach
                map[name] = value
            }
            else -> Unit
        }
    }

    val routeRaw = extractString(map["route"])?.lowercase() ?: "screen_action"
    val route = when (routeRaw) {
        "chat_agent", "assistant", "assistant_agent", "agent", "not_for_me" -> LiveRoute.ChatAgent
        "ignore", "noise", "none" -> LiveRoute.Ignore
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
    )
}

private fun extractString(el: JsonElement?): String? = when (el) {
    is JsonPrimitive -> el.contentOrNull
    is JsonObject -> el["value"]?.jsonPrimitive?.contentOrNull ?: el["choice"]?.jsonPrimitive?.contentOrNull
    else -> null
}

private fun extractBool(el: JsonElement?): Boolean? = when (el) {
    is JsonPrimitive -> el.booleanOrNull ?: el.contentOrNull?.equals("true", ignoreCase = true)
    is JsonObject -> el["value"]?.jsonPrimitive?.booleanOrNull
    else -> null
}

private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L
