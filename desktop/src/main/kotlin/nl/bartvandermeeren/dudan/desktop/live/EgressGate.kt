package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import nl.bartvandermeeren.dudan.chat.PreparedImage
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.utf8Size

internal enum class EgressKind { Text, Image, Audio }

internal enum class EgressPurpose(val retention: String) {
    Planner("Provider policy, duration unknown"),
    Decision("Provider policy, duration unknown"),
    Transcription("Provider policy, duration unknown"),
    Research("Source or model provider policy, duration unknown"),
    Clark("Server chat history, subject to server retention policy"),
    Connection("Service policy, duration unknown"),
}

internal data class EgressEntry(
    val timeMs: Long,
    val host: String,
    val purpose: EgressPurpose,
    val kind: EgressKind,
    val bytes: Long,
    val estimatedUsd: Double?,
    val width: Int? = null,
    val height: Int? = null,
    val retention: String = purpose.retention,
    val wholeScreen: Boolean = false,
)

internal data class EgressTotal(val host: String, val kind: EgressKind, val items: Long, val bytes: Long)

/**
 * The one Live dispatch boundary. Count application payloads submitted for delivery,
 * including retries, without retaining requests, paths, headers or message content.
 * Costs here estimate outbound input only. The session meter uses provider usage when available.
 */
class EgressGate internal constructor(private val clockMs: () -> Long = System::currentTimeMillis) {
    private val ledger = ArrayDeque<EgressEntry>()
    private val counts = linkedMapOf<Pair<String, EgressKind>, EgressTotal>()
    private val totals = MutableStateFlow<List<EgressTotal>>(emptyList())
    internal val summary = totals.asStateFlow()

    @Synchronized internal fun entries() = ledger.toList()

    @Synchronized internal fun reset() {
        ledger.clear()
        counts.clear()
        totals.value = emptyList()
    }

    @Synchronized private fun record(items: List<EgressEntry>) {
        for (item in items) {
            if (ledger.size >= 4096) ledger.removeFirst()
            ledger.addLast(item)
            val key = item.host to item.kind
            val prev = counts[key] ?: EgressTotal(item.host, item.kind, 0, 0)
            counts[key] = prev.copy(items = prev.items + 1, bytes = prev.bytes + item.bytes)
        }
        totals.value = counts.values.toList()
    }

    private fun text(host: String, purpose: EgressPurpose, bytes: Long, rate: Double? = null) =
        EgressEntry(clockMs(), host, purpose, EgressKind.Text, bytes, rate?.let { bytes / 4.0 * it / 1_000_000 })

    private fun image(host: String, purpose: EgressPurpose, url: String, whole: Boolean, rate: Double?): EgressEntry {
        val prefix = "data:image/jpeg;base64,"
        if (!url.startsWith(prefix)) throw HelperCaptureBlockedException()
        val jpeg = url.substring(prefix.length)
        val mask = FramePrivacy.requireMasked(jpeg, allowWholeScreen = whole)
        LiveTrace.current()?.event("privacy.image", "frame" to mask.frameId, "maskedRegions" to mask.maskedRegions,
            "width" to mask.width, "height" to mask.height, "wholeScreen" to mask.wholeScreen)
        return EgressEntry(clockMs(), host, purpose, EgressKind.Image, jpeg.length.toLong(),
            rate?.let { LiveTokenBudget.TOKENS_PER_FRAME * it / 1_000_000 }, mask.width, mask.height,
            wholeScreen = mask.wholeScreen)
    }

    // Inspect the exact JSON submitted on both transports, including a second, recalled source image.
    private fun modelItems(
        host: String, purpose: EgressPurpose, payload: JsonObject, bytes: Long, readOnly: Boolean,
    ): List<EgressEntry> {
        val model = (payload["model"] as? JsonPrimitive)?.content.orEmpty()
        val rate = when {
            purpose == EgressPurpose.Decision || model.contains("luna", true) -> LiveTokenBudget.LUNA_INPUT_USD_PER_M
            model.contains("astra", true) -> LiveTokenBudget.ASTRA_INPUT_USD_PER_M
            else -> LiveTokenBudget.TERRA_INPUT_USD_PER_M
        }
        val items = mutableListOf<EgressEntry>()
        fun inspect(node: JsonElement) {
            when (node) {
                is JsonArray -> node.forEach(::inspect)
                is JsonObject -> node.forEach { (key, value) ->
                    if (key == "image_url") {
                        if (purpose != EgressPurpose.Planner) throw HelperCaptureBlockedException()
                        val url = (if (value is JsonObject) value["url"] else value) as? JsonPrimitive
                            ?: throw HelperCaptureBlockedException()
                        items += image(host, purpose, url.content, readOnly && items.isEmpty(), rate)
                    } else inspect(value)
                }
                // New image encodings must opt into the same mask checks before use.
                is JsonPrimitive -> if (node.content.startsWith("data:image/", ignoreCase = true)) {
                    throw HelperCaptureBlockedException()
                }
            }
        }
        inspect(payload)
        items += text(host, purpose, bytes - items.sumOf { it.bytes }, rate)
        return items
    }

    // Do not let an HTTP redirect silently disclose a request to an unrecorded destination.
    private fun direct(client: OkHttpClient, planner: Boolean = false): OkHttpClient {
        val retry = planner && client.retryOnConnectionFailure
        if (!client.followRedirects && client.retryOnConnectionFailure == retry) return client
        return client.newBuilder().followRedirects(false).retryOnConnectionFailure(retry).build()
    }

    // OkHttp can recover a stale pooled connection before the SSE response starts.
    // A network interceptor sees each actual exchange, including retries within a single Call.
    private fun plannerClient(client: OkHttpClient, items: List<EgressEntry>): OkHttpClient {
        val attempted = AtomicBoolean()
        val once = items.any { it.wholeScreen }
        return direct(client, planner = !once).newBuilder().addNetworkInterceptor { chain ->
            if (attempted.getAndSet(true)) {
                if (once) throw java.net.ProtocolException("Whole screen approval already used")
                record(items.map { it.copy(timeMs = clockMs(), host = chain.request().url.host) })
            }
            chain.proceed(chain.request())
        }.build()
    }

    internal fun modelCall(
        client: OkHttpClient, request: Request, purpose: EgressPurpose, payload: JsonObject, readOnly: Boolean = false,
    ): Call {
        require(purpose == EgressPurpose.Planner || purpose == EgressPurpose.Decision || purpose == EgressPurpose.Research)
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val items = modelItems(request.url.host, purpose, payload, body.contentLength(), readOnly)
        val transport = if (purpose == EgressPurpose.Planner) plannerClient(client, items) else direct(client)
        return transport.newCall(request.newBuilder().post(body).build()).also { record(items) }
    }

    internal fun call(client: OkHttpClient, request: Request, purpose: EgressPurpose, wavBytes: Int = 0): Call {
        require(when (purpose) {
            EgressPurpose.Connection -> request.body == null || request.body is FormBody
            EgressPurpose.Research -> request.body == null
            EgressPurpose.Transcription -> (request.body as? MultipartBody)?.parts
                ?.filter { it.body.contentType() != null }?.singleOrNull()?.body?.let {
                    it.contentType().toString() == "audio/wav" && it.contentLength() == wavBytes.toLong()
                } == true
            else -> false
        })
        val host = request.url.host
        val bytes = request.body?.contentLength() ?: request.url.encodedPath.utf8Size() +
            (request.url.encodedQuery?.let { it.utf8Size() + 1 } ?: 0L)
        require(bytes >= wavBytes && wavBytes >= 0)
        val items = buildList {
            if (wavBytes > 0) {
                require(purpose == EgressPurpose.Transcription)
                add(EgressEntry(clockMs(), host, purpose, EgressKind.Audio, wavBytes.toLong(),
                    (wavBytes - 44).coerceAtLeast(0) / 32_000.0 * LiveTokenBudget.STT_CLIP_USD_PER_SEC))
            }
            add(text(host, purpose, bytes - wavBytes))
        }
        return direct(client).newCall(request).also { record(items) }
    }

    internal fun socket(
        factory: WebSocket.Factory, request: Request, listener: WebSocketListener, planner: Boolean = false,
    ): WebSocket {
        val connection = if (factory is OkHttpClient) direct(factory, planner) else factory
        return connection.newWebSocket(request, listener)
    }

    internal fun plan(socket: WebSocket, payload: JsonObject, readOnly: Boolean): Boolean {
        val body = payload.toString()
        val items = modelItems(socket.request().url.host, EgressPurpose.Planner, payload, body.utf8Size(), readOnly)
        return socket.send(body).also { if (it) record(items) }
    }

    internal fun cancelPlan(socket: WebSocket) {
        val body = """{"type":"response.cancel"}"""
        if (socket.send(body)) record(listOf(text(socket.request().url.host, EgressPurpose.Planner, body.utf8Size())))
    }

    internal fun speech(socket: WebSocket, body: String, pcmBytes: Int = 0): Boolean {
        val purpose = EgressPurpose.Transcription
        val host = socket.request().url.host
        val item = if (pcmBytes > 0) {
            EgressEntry(clockMs(), host, purpose, EgressKind.Audio, body.utf8Size(),
                pcmBytes / 48_000.0 * LiveTokenBudget.REALTIME_AUDIO_USD_PER_SEC)
        } else text(host, purpose, body.utf8Size())
        return socket.send(body).also { if (it) record(listOf(item)) }
    }

    /** Called at dispatch after the local queue, account and duplicate checks. */
    internal suspend fun <T> handoff(server: String?, message: String, screen: PreparedImage?, submit: suspend () -> T): T {
        val host = server?.toHttpUrlOrNull()?.host ?: "unknown"
        val items = buildList {
            add(text(host, EgressPurpose.Clark, message.utf8Size()))
            if (screen != null) {
                val url = screen.dataUrl
                if (Base64.getEncoder().encodeToString(screen.bytes) != url.substringAfter(',')) {
                    throw HelperCaptureBlockedException()
                }
                add(image(host, EgressPurpose.Clark, url, false, null))
            }
        }
        record(items)
        return submit()
    }
}
