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
    // Reserve time for the next provider within the one-second active-work deadline.
    private val firstAttempt = client.newBuilder().callTimeout(300, TimeUnit.MILLISECONDS).build()

    suspend fun route(
        prefs: LivePrefs,
        payload: JsonObject,
        choices: Map<String, String>,
        read: (JsonObject, String) -> DecisionOutput,
    ): DecisionOutput {
        val direct = prefs.typeSafeApiKey.trim()
        val router = prefs.openRouterApiKey.trim()
        val openAi = prefs.openAiApiKey.trim()
        suspend fun jev(url: String, key: String, model: String, provider: String, hasFallback: Boolean): DecisionOutput? {
            if (key.isEmpty()) return null
            currentCoroutineContext().ensureActive()
            val body = buildJsonObject {
                put("model", model)
                put("state", payload.getValue("input"))
                putJsonObject("questions") {
                    putJsonObject("route") {
                        put("type", "choice")
                        put("instructions", payload.getValue("questions").jsonArray.single().jsonObject.getValue("instructions"))
                        putJsonObject("criteria") { choices.forEach { (name, description) -> put(name, description) } }
                    }
                }
            }
            return try {
                val http = if (hasFallback) firstAttempt else client
                http.decisionResponse("decision.$provider", request(url, key, body), body) { raw ->
                    val answers = Json.parseToJsonElement(raw).jsonObject.getValue("answers").jsonObject
                    require(answers.keys == setOf("route"))
                    val answer = answers.getValue("route").jsonObject
                    require(answer.requiredText("type") == "choice" && answer.requiredText("choice") in choices)
                    answer["confidence"]?.jsonPrimitive?.let { require(!it.isString && it.double in 0.0..1.0) }
                    read(answer, provider)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
        }

        jev("https://api.typesafe.ai/v1/systemone", direct, "jev-latest", "typesafe",
            router.isNotEmpty() || openAi.isNotEmpty())?.let { return it }
        jev("https://openrouter.ai/api/v1/decisions", router, "typesafe/jev-1.16", "openrouter",
            openAi.isNotEmpty())?.let { return it }

        currentCoroutineContext().ensureActive()
        check(openAi.isNotEmpty()) { "No available conversation decision service" }
        val base = prefs.plannerBaseUrl.ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL }.trimEnd('/')
        return client.decisionResponse("decision.conversation", request("$base/decisions", openAi, payload), payload) { raw ->
            val answer = Json.parseToJsonElement(raw).jsonObject.getValue("answers").jsonArray.single().jsonObject
            require(answer.requiredText("name") == "route" && answer.requiredText("type") == "choice")
            read(answer, "openai-decisions")
        }
    }

    private fun request(url: String, key: String, body: JsonObject) = Request.Builder().url(url)
        .header("Authorization", "Bearer $key")
        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
}
