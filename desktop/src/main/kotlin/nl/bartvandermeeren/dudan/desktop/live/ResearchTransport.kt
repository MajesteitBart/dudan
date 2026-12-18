package nl.bartvandermeeren.dudan.desktop.live

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Anonymous page fetches and model requests share a connection pool, never headers or cookies. */
internal class ResearchTransport(
    private val prefs: () -> LivePrefs,
    private val budget: LiveTokenBudget,
    client: OkHttpClient = OkHttpClient(),
    private val trace: (String) -> Unit = {},
) : ResearchHttp {
    private val http = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    override suspend fun get(url: String): String {
        val page = publicRequest(url, setOf("www.youtube.com", "en.wikipedia.org", "nl.wikipedia.org", "de.wikipedia.org"))
        return read(page, 4 * 1024 * 1024).decodeToString()
    }

    suspend fun image(url: String): ByteArray? = try {
        val request = publicRequest(url, setOf("i.ytimg.com", "upload.wikimedia.org"))
        read(request, 5 * 1024 * 1024, image = true)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private fun publicRequest(url: String, hosts: Set<String>): Request {
        val destination = url.toHttpUrl()
        require(destination.isHttps && destination.host in hosts && destination.port == 443)
        return Request.Builder().url(destination)
            .header("User-Agent", "Dudan/1.0 (https://github.com/MajesteitBart/dudan)")
            .build()
    }

    suspend fun complete(instructions: String, data: String, simple: Boolean): JsonObject {
        val config = prefs()
        val key = config.openAiApiKey.trim()
        require(key.isNotBlank())
        val model = if (simple) LivePrefs.DEFAULT_DECISION_MODEL else LivePrefs.DEFAULT_PLANNER_MODEL
        val body = buildJsonObject {
            put("model", model)
            put("store", false)
            if (config.plannerServiceTier == "priority") put("service_tier", "priority")
            put("reasoning", buildJsonObject { put("effort", "none") })
            put("instructions", instructions)
            put("input", "Return JSON.\n$data")
            put("max_output_tokens", if (simple) 140 else 960)
            put("text", buildJsonObject { put("format", buildJsonObject { put("type", "json_object") }) })
        }
        val request = Request.Builder().url("https://api.openai.com/v1/responses")
            .header("Authorization", "Bearer $key")
            .build()
        val start = System.nanoTime()
        return tracedModelRequest(if (simple) "research.query" else "research.summary", body) { call ->
            val raw = read(request, 256 * 1024, modelCall = call, payload = body).decodeToString()
            call?.response(raw)
            val response = Json.parseToJsonElement(raw).jsonObject
            response["usage"]?.jsonObject?.let { usage ->
                val input = usage["input_tokens"]?.jsonPrimitive?.longOrNull ?: 0
                val output = usage["output_tokens"]?.jsonPrimitive?.longOrNull ?: 0
                val ms = (System.nanoTime() - start) / 1_000_000
                trace("research.${if (simple) "query-model" else "summary-model"}.$ms.$input.$output")
                if (simple) budget.recordDecisionCall(input, ms, output)
                else budget.recordPlannerTurn("", input, output, framesSent = 0, model = model)
            }
            val message = response.getValue("output").jsonArray.first {
                it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "message"
            }.jsonObject
            val text = message.getValue("content").jsonArray.first().jsonObject.getValue("text").jsonPrimitive.content
            Json.parseToJsonElement(text).jsonObject
        }
    }

    // Consume on OkHttp's dispatcher. A correction cancels the socket even during the body read.
    private suspend fun read(
        request: Request, limit: Int, image: Boolean = false, modelCall: TraceCall? = null, payload: JsonObject? = null,
    ): ByteArray =
        suspendCancellableCoroutine { continuation ->
            val call = if (payload == null) budget.egress.call(http, request, EgressPurpose.Research)
            else budget.egress.modelCall(http, request, EgressPurpose.Research, payload)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            if (modelCall == null) check(it.isSuccessful) else it.checkModelStatus(modelCall)
                            val body = checkNotNull(it.body)
                            if (image) check(body.contentType()?.type == "image")
                            check(body.contentLength() <= limit)
                            val source = body.source()
                            check(!source.request(limit.toLong() + 1))
                            source.readByteArray()
                        }
                    })
                }
            })
        }
}
