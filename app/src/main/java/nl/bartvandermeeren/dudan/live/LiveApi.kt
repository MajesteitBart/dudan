package nl.bartvandermeeren.dudan.live

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.data.HermesApi
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

internal data class LiveCapability(
    val agent: String, val video: Boolean, val screen: Boolean, val still: Boolean,
    val voices: List<String> = emptyList(), val defaultVoice: String? = null,
) {
    fun supportedVoice(id: String?) = id?.takeIf { it in voices }
}

private val voiceId = Regex("[a-z]{2,30}")
internal data class Negotiated(val id: String, val answer: String, val seconds: Int)
internal data class PictureRequest(val id: String, val source: Sharing, val question: String)
internal data class Caption(val caller: Boolean, val words: String)
internal data class Pulse(
    val state: String,
    val remaining: Int,
    val work: List<String>,
    val picture: PictureRequest?,
    val captions: List<Caption>,
    val workLabels: Map<String, String> = emptyMap(),
)
internal enum class Sharing(val wire: String) {
    None("none"), Rear("rear"), Front("front"), Screen("screen");
    val camera get() = this == Front || this == Rear
}

internal class LiveFailure(val status: Int, val code: String?) : IOException("Live request failed")

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.yes(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
private fun JsonObject.integer(key: String) = (get(key) as? JsonPrimitive)?.intOrNull
private val callId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal fun JsonObject.liveCapability(): LiveCapability? {
    val live = (get("features") as? JsonObject)?.get("live") as? JsonObject ?: return null
    if (live.integer("version") != 1 || live.string("transport") != "webrtc") return null
    val voices = (live["voices"] as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content?.takeIf(voiceId::matches)
    }.distinct().take(100)
    return LiveCapability(live.string("agent").orEmpty().take(64), live.yes("video"), live.yes("screen"),
        live.yes("confirmed_still"), voices, live.string("default_voice")?.takeIf { it in voices })
}

internal fun JsonObject.pulse(expected: String, source: Sharing): Pulse {
    if (string("call_id") != expected) throw LiveFailure(409, "wrong_call")
    val state = string("state")?.takeIf { it in setOf("connecting", "connected", "reconnecting", "ended") }
        ?: throw LiveFailure(409, "unknown_state")
    val work = (get("work") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { item ->
        val id = item.string("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        id to item.string("label").orEmpty().take(160)
    }.take(8).toMap()
    val picture = (get("reference") as? JsonObject)?.let { ref ->
        val id = ref.string("id")?.takeIf(callId::matches) ?: return@let null
        val question = ref.string("question")?.takeIf { it.isNotBlank() } ?: return@let null
        if (source == Sharing.None || ref.string("source") != source.wire) return@let null
        PictureRequest(id, source, question.take(400))
    }
    val captions = (get("transcript") as? JsonArray).orEmpty().takeLast(6).mapNotNull {
        val line = it as? JsonObject ?: return@mapNotNull null
        val role = line.string("role")?.takeIf { it == "user" || it == "assistant" } ?: return@mapNotNull null
        val text = line.string("text")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        Caption(role == "user", text.take(600))
    }
    return Pulse(state, integer("remaining_seconds") ?: 0, work.keys.toList(), picture, captions, work.filterValues { it.isNotBlank() })
}

/** The one-shot body and the start key protect a potentially billable operation across HTTP failures. */
private class JsonBody(json: JsonObject) : RequestBody() {
    private val bytes = json.toString().toByteArray()
    override fun contentType() = "application/json; charset=utf-8".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    override fun isOneShot() = true
}

internal interface CallApi {
    suspend fun start(offer: String, language: String, key: String): Negotiated
    suspend fun heartbeat(id: String, source: Sharing, firstPlayout: Long? = null, audioActive: Boolean = false, revision: Int = 0): Pulse
    suspend fun reference(id: String, request: PictureRequest, jpeg: ByteArray?)
    suspend fun stop(id: String, work: String): Boolean
    suspend fun end(id: String)
    suspend fun cancelStart(key: String)
}

/** Use the same origin verification and device credential as chat, including on every call control. */
internal class LiveApi(
    client: OkHttpClient, private val server: HermesApi.ServerConfig, private val session: String,
    private val voice: String? = null,
) : CallApi {
    private val http = client.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
        .followSslRedirects(false).connectTimeout(6, TimeUnit.SECONDS).readTimeout(24, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS).build()
    // Discovery may reuse a socket the relay closed while idle. Only retry read-only requests.
    private val reads = http.newBuilder().retryOnConnectionFailure(true).build()
    private val base = HermesApi.normalizeBaseUrl(server.baseUrl).toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
    } ?: throw LiveFailure(0, "server")

    private fun request(vararg path: String): Request.Builder {
        if (server.apiKey.isBlank()) throw LiveFailure(0, "unsupported")
        val url = base.newBuilder().apply { path.forEach { addPathSegment(it) } }.build()
        return Request.Builder().url(url).header("Authorization", HermesApi.authorization(base, server.apiKey))
            .header("Accept", "application/json").header("Cache-Control", "no-store")
    }

    private fun call(vararg rest: String) = request("api", "sessions", session, "live", *rest)

    private suspend fun send(builder: Request.Builder, seconds: Long = 6): JsonObject =
        suspendCancellableCoroutine { continuation ->
            val request = builder.build()
            val call = (if (request.method == "GET") reads else http).newCall(request)
            call.timeout().timeout(seconds, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(LiveFailure(0, null))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            val source = it.body?.source() ?: throw LiveFailure(it.code, null)
                            if (source.request(262_145)) throw LiveFailure(it.code, "oversize")
                            val obj = Json.parseToJsonElement(source.readUtf8()) as? JsonObject ?: throw LiveFailure(it.code, null)
                            if (!it.isSuccessful) throw LiveFailure(it.code, (obj["error"] as? JsonObject)?.string("code"))
                            obj
                        }
                    }
                    val error = result.exceptionOrNull()
                    if (error == null) continuation.resume(result.getOrThrow())
                    else continuation.resumeWithException(error as? LiveFailure ?: LiveFailure(response.code, null))
                }
            })
        }

    suspend fun discover(): LiveCapability? {
        return try {
            send(request("v1", "capabilities")).liveCapability()
        } catch (e: LiveFailure) {
            if (e.status == 404 || e.status == 405) null else throw e
        }
    }

    override suspend fun start(offer: String, language: String, key: String): Negotiated {
        val body = buildJsonObject {
            put("start", true)
            put("language", language)
            put("sdp", offer)
            voice?.let { put("voice", it) }
        }
        val response = send(call().header("Idempotency-Key", key).post(JsonBody(body)), 28)
        val id = response.string("call_id")?.takeIf(callId::matches) ?: throw LiveFailure(502, "missing_call")
        val answer = response.string("sdp")?.takeIf { it.startsWith("v=0") && it.contains("m=audio ") }
            ?: throw LiveFailure(502, "missing_answer")
        return Negotiated(id, answer, response.integer("max_seconds") ?: 1800)
    }

    override suspend fun heartbeat(id: String, source: Sharing, firstPlayout: Long?, audioActive: Boolean, revision: Int): Pulse {
        val body = buildJsonObject {
            put("sharing", source.wire)
            put("sharing_revision", revision)
            if (audioActive) put("audio_active", true)
            firstPlayout?.let { put("first_playout_ms", it) }
        }
        return send(call(id, "heartbeat").post(JsonBody(body)), 4).pulse(id, source)
    }

    override suspend fun reference(id: String, request: PictureRequest, jpeg: ByteArray?) = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("reference_id", request.id)
            put("source", request.source.wire)
            if (jpeg == null) put("without_image", true)
            else {
                require(jpeg.isNotEmpty() && jpeg.size <= 2 * 1024 * 1024)
                put("confirmed", true)
                put("jpeg", Base64.getEncoder().encodeToString(jpeg))
            }
        }
        send(call(id, "reference").post(JsonBody(body)), 14)
        Unit
    }

    override suspend fun stop(id: String, work: String): Boolean =
        send(call(id, "stop").post(JsonBody(buildJsonObject { put("work_id", work) }))).yes("stopped")

    suspend fun pending(): Int = send(call().get()).integer("pending") ?: 0

    override suspend fun cancelStart(key: String) {
        val result = send(call("cancel").header("Idempotency-Key", key).post(JsonBody(buildJsonObject {})), 6)
        if (!result.yes("confirmed")) throw LiveFailure(0, "close_unconfirmed")
    }

    override suspend fun end(id: String) {
        val result = send(call(id, "end").post(JsonBody(buildJsonObject {})), 6)
        if (!result.yes("confirmed")) throw LiveFailure(0, "close_unconfirmed")
    }
}
