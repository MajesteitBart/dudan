package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** TypeSafe System One and OpenRouter Decisions use the same named questions and answers.
 * The transport never takes a Jev destination from settings or follows a redirect with a key. */
internal class JevDecisions(http: OkHttpClient) {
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
        val active = input.acting || input.conversation?.pending == true
        val lastAttempt = if (active) activeClient else client
        val questions by lazy(LazyThreadSafetyMode.NONE) { JevQuestions(input, split) }
        suspend fun jev(url: String, key: String, model: String, provider: String, hasFallback: Boolean): DecisionOutput? {
            if (key.isEmpty()) return null
            currentCoroutineContext().ensureActive()
            val body = questions.request(model)
            var received = false
            return try {
                val http = if (!hasFallback) lastAttempt else if (active) firstAttempt else activeClient
                http.decisionResponse("decision.$provider", request(url, key, body), body, provider) { raw ->
                    received = true
                    val answers = Json.parseToJsonElement(raw).jsonObject.getValue("answers").jsonObject
                    read(questions.read(answers, choices), provider)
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

        jev("https://api.typesafe.ai/v1/systemone", direct, "jev-1.16.0", "typesafe",
            router.isNotEmpty() || openAi.isNotEmpty())?.let { return it }
        jev("https://openrouter.ai/api/v1/decisions", router, "typesafe/jev-1.16", "openrouter",
            openAi.isNotEmpty())?.let { return it }

        currentCoroutineContext().ensureActive()
        check(openAi.isNotEmpty()) { "No available conversation decision service" }
        val base = prefs.plannerBaseUrl.ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL }.trimEnd('/')
        val payload = openAiPayload()
        return lastAttempt.decisionResponse("decision.conversation", request("$base/decisions", openAi, payload), payload, "openai-decisions") { raw ->
            val answer = Json.parseToJsonElement(raw).jsonObject.getValue("answers").jsonArray.single().jsonObject
            require(answer.requiredText("name") == "route" && answer.requiredText("type") == "choice")
            read(answer, "openai-decisions")
        }
    }

    private fun request(url: String, key: String, body: JsonObject) = Request.Builder().url(url)
        .header("Authorization", "Bearer $key")
        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
}
