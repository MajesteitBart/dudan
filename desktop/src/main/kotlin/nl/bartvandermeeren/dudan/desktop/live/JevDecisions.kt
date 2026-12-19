package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

/** Belongs to one utterance. Keep the validated answers, never a partial routing
 * decision: the cloud wording must pass the final intent and authority checks. */
class JevTurn internal constructor() {
    internal data class Reply(val state: JsonObject, val answers: JsonObject, val provider: String)
    @Volatile internal var reply: Reply? = null
}

/** TypeSafe System One and OpenRouter Decisions use the same named questions and answers.
 * The transport never takes a Jev destination from settings or follows a redirect with a key. */
internal class JevDecisions(http: OkHttpClient, private val egress: EgressGate) {
    private val client = http.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
        .followSslRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
    private val activeClient = client.newBuilder().callTimeout(1, TimeUnit.SECONDS).build()
    // Reserve time for the next provider within the one-second active-work deadline.
    private val firstAttempt = client.newBuilder().callTimeout(300, TimeUnit.MILLISECONDS).build()

    suspend fun route(
        prefs: LivePrefs,
        input: DecisionInput,
        split: Pair<String, String>?,
        openAiPayload: () -> JsonObject,
        choices: Set<String>,
        read: (JsonObject, String) -> DecisionOutput,
    ): DecisionOutput {
        if (prefs.decisionProvider == DecisionProvider.LocalOnly) {
            // LiveConversation handles the local grammar. A standalone gate check may
            // withdraw work but must neither call a provider nor start a command.
            val stop = BilingualClauseAnalyzer.isInterruptionCue(input.utterance)
            return DecisionOutput(
                stop, if (stop) LiveRoute.ScreenAction else LiveRoute.Ignore, ActionRisk.Safe,
                intent = if (stop) ConversationIntent.Cancel else ConversationIntent.Ignore,
            )
        }
        val direct = prefs.typeSafeApiKey.trim().takeIf { prefs.conversationProvider == ConversationProvider.Automatic }.orEmpty()
        val router = prefs.openRouterApiKey.trim().takeUnless { prefs.conversationProvider == ConversationProvider.OpenAi }.orEmpty()
        val openAi = prefs.openAiApiKey.trim()
        val started = System.nanoTime()
        val ctx = requireNotNull(input.conversation)
        val active = input.acting || ctx.pending || ctx.onUncertain != null
        val lastAttempt = if (active) activeClient else client
        val questions by lazy(LazyThreadSafetyMode.NONE) { JevQuestions(input, split) }
        suspend fun jev(url: String, key: String, model: String, provider: String, hasFallback: Boolean): DecisionOutput? {
            if (key.isEmpty()) return null
            currentCoroutineContext().ensureActive()
            if (!ctx.questionCurrent()) return ctx.expiredQuestion()
            val body = questions.request(model)
            var received = false
            return try {
                val http = if (!hasFallback) lastAttempt else if (active) firstAttempt else activeClient
                http.decisionResponse(egress, "decision.$provider", request(url, key), body, provider) { raw ->
                    received = true
                    val answers = Json.parseToJsonElement(raw).jsonObject.getValue("answers").jsonObject
                    read(questions.read(answers, choices), provider).also {
                        if (ctx.provisionalFinal) ctx.jevTurn?.reply = JevTurn.Reply(questions.state, answers, provider)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                // Retry a service failure, never reinterpret a malformed judgment as consent.
                if (received) throw failure
                null
            }
        }

        val reused = ctx.jevTurn?.reply?.takeIf { !ctx.partial && ctx.questionCurrent() }?.let { reply ->
            questions.reconsider(reply, choices)?.let { answer ->
                LiveTrace.current()?.event("decision.reused", "provider" to reply.provider)
                read(answer, reply.provider)
            }
        }
        val first = reused ?: jev("https://api.typesafe.ai/v1/systemone", direct, "jev-1.16.0", "typesafe",
            router.isNotEmpty() || openAi.isNotEmpty())
            ?: jev("https://openrouter.ai/api/v1/decisions", router, "typesafe/jev-1.16", "openrouter",
                openAi.isNotEmpty())
        if (!ctx.questionCurrent()) return ctx.expiredQuestion()
        // Only Jev can select a bounded step. The authoritative turn retains normal fallback.
        if (ctx.provisionalFinal) return first ?: ctx.expiredQuestion()
        if (first != null && !first.needsRepeat) return first

        currentCoroutineContext().ensureActive()
        suspend fun askOpenAi(): DecisionOutput {
            check(openAi.isNotEmpty()) { "No available conversation decision service" }
            val base = prefs.plannerBaseUrl.ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL }.trimEnd('/')
            val payload = openAiPayload()
            return lastAttempt.decisionResponse(egress, "decision.conversation", request("$base/decisions", openAi),
                payload, "openai-decisions", ctx.onOpenAiAttempt) { raw ->
                val answer = Json.parseToJsonElement(raw).jsonObject.getValue("answers").jsonArray.single().jsonObject
                require(answer.requiredText("name") == "route" && answer.requiredText("type") == "choice")
                if (first != null) {
                    val score = (answer["probability"] ?: answer["confidence"]) as? JsonPrimitive
                    require(score != null && !score.isString && score.double in 0.0..1.0)
                }
                read(answer, "openai-decisions")
            }
        }
        if (first == null) {
            val answer = askOpenAi()
            return if (ctx.questionCurrent()) answer else ctx.expiredQuestion()
        }

        // A second Jev endpoint would just repeat the same model. Keep the uncertain
        // response as the safe outcome if the independent decision is late or unavailable.
        ctx.onUncertain?.invoke(first)
        val deadline = ctx.decisionDeadlineNanos ?: (started + lastAttempt.callTimeoutMillis * 1_000_000L)
        val remaining = (deadline - System.nanoTime()) / 1_000_000L -
            if (active) RETURN_BUDGET_MS else 0L
        if (openAi.isEmpty() || remaining < MIN_SECOND_OPINION_MS) return first
        LiveTrace.current()?.event("decision.escalated", "from" to first.provider, "to" to "openai-decisions",
            "confidence" to first.confidence, "remainingMs" to remaining)
        val second = try {
            withTimeoutOrNull(remaining) { askOpenAi() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } ?: return first
        if (!ctx.questionCurrent()) return ctx.expiredQuestion()
        // A second opinion can identify a routine instruction but cannot grant authority,
        // delegate work, install a rule, or authorize an external action.
        val confident = (second.confidence ?: 0.0) >= JevQuestions.MIN_INTENT
        val result = when {
            // A Return maps to Replace, but only Jev checked a separate place probability.
            !confident || second.returnGoalId != null -> first
            second.intent == ConversationIntent.Retarget ->
                second.copy(intent = ConversationIntent.Cancel, risk = ActionRisk.Safe)
            second.risk == ActionRisk.Safe && second.intent in routineIntents -> second
            else -> first
        }
        return result.copy(provisionalStep = first.provisionalStep, confidence = first.confidence, secondOpinionConfidence = second.confidence,
            secondOpinionIntent = second.intent, latencyMs = second.latencyMs)
    }

    private companion object {
        // The one-second limit includes cancelling the HTTP reader and returning to the UI.
        const val RETURN_BUDGET_MS = 100L
        const val MIN_SECOND_OPINION_MS = 150L
        val routineIntents = setOf(
            ConversationIntent.Start, ConversationIntent.Correct, ConversationIntent.Replace,
            ConversationIntent.Question, ConversationIntent.ReadOnly, ConversationIntent.Dictate,
            ConversationIntent.Ignore, ConversationIntent.SideTalk, ConversationIntent.Clarify,
            ConversationIntent.ApprovalDeny, ConversationIntent.Decline,
            ConversationIntent.Cancel, ConversationIntent.Hide, ConversationIntent.End,
        )
    }

    private fun request(url: String, key: String) = Request.Builder().url(url)
        .header("Authorization", "Bearer $key")
        .build()
}
