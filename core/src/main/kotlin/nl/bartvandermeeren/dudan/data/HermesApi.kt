package nl.bartvandermeeren.dudan.data

import java.io.IOException
import java.net.Proxy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Authenticator
import okhttp3.EventListener
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Client for the Hermes Agent API server (gateway/platforms/api_server.py). */
class HermesApi(
    private val http: OkHttpClient,
    private val server: suspend () -> ServerConfig,
) : PushDevices {
    data class ServerConfig(val baseUrl: String, val apiKey: String)

    class HermesException(val status: Int, override val message: String, val code: String? = null) : IOException(message)

    // ---- Health and discovery -----------------------------------------------------------------

    /** Only used on a client pinned to one paired server for the whole exchange. */
    suspend fun placements(batch: PlacementRequest): PlacementSnapshot {
        val builder = request("v1", "placements")
        require(builder.build().header("Authorization")?.startsWith("Bearer dudan1.") == true)
        val req = if (batch.seed == null && batch.changes.isEmpty()) builder.get() else {
            val body = kotlinx.serialization.json.Json.encodeToString(PlacementRequest.serializer(), batch)
            builder.post(body.toRequestBody(JSON))
        }
        val result = sendJson(req.build())
        return kotlinx.serialization.json.Json.decodeFromJsonElement(PlacementSnapshot.serializer(), result)
    }

    /** Returns the advertised model alias (profile name) on success; throws on auth or network errors. */
    suspend fun verify(): String? = capabilities().model

    suspend fun capabilities(): ServerCapabilities = ServerCapabilities.from(getJson("v1", "capabilities").asObject())

    // Attachment downloads use one fixed route on the configured server and never follow a redirect. The
    // call limit leaves a 100 MiB file 10 minutes, about 170 KB/s.
    private val attachmentHttp by lazy { http.newBuilder().cache(null).followRedirects(false).followSslRedirects(false).callTimeout(10, java.util.concurrent.TimeUnit.MINUTES).build() }

    /**
     * Downloads [file] into [destination], a private temporary file, through
     * `GET /api/sessions/{session}/attachments/{input}/{index}` with the bearer header. It stops past the
     * announced size and checks the exact size and SHA-256 at the end. On any failure, also cancellation,
     * [destination] is deleted, so nothing unverified is ever shown or exported.
     */
    suspend fun downloadAttachment(file: OutboundAttachment, destination: java.io.File) {
        try {
            require(file.size in 0..OutboundAttachment.MAX_BYTES) { "Attachment too large" }
            val request = request("api", "sessions", file.sessionId, "attachments", file.inputId, file.index.toString())
                .header("Accept", "*/*").get().build()
            val response = attachmentHttp.newCall(request).await()
            try {
                withContext(Dispatchers.IO) {
                    if (!response.isSuccessful) throw HermesException(response.code, "Attachment unavailable")
                    val body = response.body ?: throw IOException("Missing attachment")
                    val length = body.contentLength()
                    if (length >= 0 && length != file.size) throw IOException("Attachment size mismatch")
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    body.byteStream().use { source ->
                        destination.outputStream().use { target ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                ensureActive()
                                val count = source.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > file.size) throw IOException("Attachment size mismatch")
                                digest.update(buffer, 0, count)
                                target.write(buffer, 0, count)
                            }
                        }
                    }
                    val hash = digest.digest().joinToString("") { "%02x".format(it) }
                    if (total != file.size || hash != file.sha256) throw IOException("Attachment checksum mismatch")
                }
            } finally {
                response.close()
            }
        } catch (error: Throwable) {
            destination.delete()
            throw error
        }
    }

    // Desktop requests use fixed routes on the configured server. Disable automatic POST retries and redirects.
    private val desktopHttp by lazy { http.newBuilder().cache(null).retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build() }

    /** Keep a multi-request operation on the account that started it, even across a settings change. */
    fun forServer(config: ServerConfig) = HermesApi(http.newBuilder().followRedirects(false).followSslRedirects(false).build()) { config }

    /** A viewer keeps its original authenticated server, including during release after settings change. */
    suspend fun desktopClient(): HermesApi {
        val fixed = server()
        return HermesApi(desktopHttp) { fixed }
    }

    suspend fun desktops(sessionId: String): List<DesktopSession> {
        val root = desktopJson(request("api", "sessions", sessionId, "desktops").get().build())
        return root["data"].asArray().orEmpty().mapNotNull { it.asObject()?.let { o -> DesktopSession.from(o, sessionId) } }
    }

    suspend fun desktopDetail(sessionId: String, id: String): DesktopSession =
        DesktopSession.from(desktopJson(request("api", "sessions", sessionId, "desktops", id).get().build()), sessionId)
            ?: throw HermesException(0, "Unsupported desktop response")

    suspend fun desktopAction(sessionId: String, id: String, action: String, viewer: String, body: JsonObject = JsonObject(emptyMap())): JsonObject {
        require(action in setOf("grant", "acquire", "renew", "release", "handback", "input", "stop"))
        return desktopJson(request("api", "sessions", sessionId, "desktops", id, action)
            .header("X-Desktop-Viewer", viewer).post(body.toString().toRequestBody("application/json".toMediaType())).build())
    }

    suspend fun desktopFrame(sessionId: String, id: String, viewer: String, grant: String): ByteArray {
        val req = request("api", "sessions", sessionId, "desktops", id, "frame")
            .header("Accept", "image/png").header("X-Desktop-Viewer", viewer).header("X-Desktop-Grant", grant).get().build()
        val response = desktopHttp.newCall(req).await()
        try {
            return withContext(Dispatchers.IO) {
                if (!response.isSuccessful) throw HermesException(response.code, "Desktop frame unavailable")
                if (response.body?.contentType()?.toString() != "image/png") throw HermesException(0, "Unsupported desktop frame")
                val input = response.body!!.byteStream()
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (output.size() + read > 8 * 1024 * 1024) throw HermesException(0, "Desktop frame too large")
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            }
        } finally { response.close() }
    }

    private suspend fun desktopJson(request: Request): JsonObject {
        val response = desktopHttp.newCall(request).await()
        try { return withContext(Dispatchers.IO) {
            val input = response.body?.byteStream() ?: throw HermesException(0, "Missing desktop response")
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (output.size() + read > 1024 * 1024) throw HermesException(0, "Desktop response too large")
                output.write(buffer, 0, read)
            }
            val text = output.toByteArray().toString(Charsets.UTF_8)
            if (!response.isSuccessful) throw errorFrom(response.code, text)
            HermesJson.parseToJsonElement(text).asObject() ?: throw HermesException(0, "Invalid desktop response")
        } } finally { response.close() }
    }

    suspend fun modelOptions(): ModelCatalog {
        val root = getJson("api", "model", "options").asObject() ?: JsonObject(emptyMap())
        return ModelCatalogParser.parse(root)
    }

    suspend fun skills(): List<SkillInfo> {
        val root = getJson("v1", "skills")
        val items = root.asObject()?.get("data").asArray() ?: root.asArray() ?: JsonArray(emptyList())
        return items.mapNotNull { it.asObject() }.mapNotNull { o ->
            val name = o.str("name") ?: return@mapNotNull null
            SkillInfo(name, o.str("description"), o.str("category"))
        }
    }

    /** One skill's SKILL.md. Stock Hermes doesn't have this endpoint; see [ServerCapabilities.readsSkills]. */
    suspend fun skill(name: String): SkillDetail {
        val o = getJson("v1", "skills", name).asObject() ?: throw HermesException(500, "The server returned no skill")
        return SkillDetail.from(o, name)
    }

    suspend fun skillFile(name: String, path: String): String {
        val file = getJson("v1", "skill-files", name, query = mapOf("path" to path)).asObject()
        if (file?.str("name") != name || file.str("path") != path) throw HermesException(502, "Unexpected skill file")
        return file.str("body") ?: throw HermesException(415, "No readable text")
    }

    // ---- Sessions -------------------------------------------------------------------------------

    suspend fun listSessions(source: String?, limit: Int = 100): List<SessionSummary> = sessionListing(source, limit).sessions

    /** The chats as [listSessions] gives them, and the server's clock when it listed them. */
    suspend fun sessionListing(source: String?, limit: Int = 100, offset: Int = 0): SessionListing {
        val (root, serverSeconds) = exchange(request("api", "sessions", query = mapOf("limit" to limit.toString(),
            "source" to source, "offset" to offset.takeIf { it > 0 }?.toString())).get().build())
        val page = root.asObject() ?: throw HermesException(0, "Invalid chat list")
        val rows = page.get("data").asArray() ?: throw HermesException(0, "Invalid chat list")
        return SessionListing(rows.mapNotNull { it.asObject()?.let(SessionSummary::from) }, serverSeconds,
            page.bool("has_more") == true, page.bool("titles_pending") == true)
    }

    suspend fun createSession(id: String, title: String? = null, requireFresh: Boolean = false) {
        val body = buildJsonObject {
            put("id", id)
            put("source", "api_server")
            if (!title.isNullOrBlank()) put("title", title)
        }
        try {
            val response = sendJson(request("api", "sessions").post(body.toBody(requireFresh)).build()).asObject()
            if (requireFresh) {
                val created = response?.get("session").asObject()?.str("id") ?: response?.str("session_id") ?: response?.str("id")
                if (created != null && created != id) throw IOException("Unexpected session")
            }
        } catch (e: HermesException) {
            if (requireFresh || e.status != 409) throw e
        }
    }

    suspend fun updateSession(id: String, title: String? = null, pinned: Boolean? = null) {
        val body = buildJsonObject {
            if (title != null) put("title", title)
            if (pinned != null) put("pinned", pinned)
        }
        send(request("api", "sessions", id).patch(body.toBody()).build())
    }

    // ---- Push wakes (see PushWake.kt) ----------------------------------------------------------

    override suspend fun registerPushDevice(token: String, instance: String): String? {
        val body = buildJsonObject {
            put("token", token)
            put("platform", "android")
            put("instance", instance)
        }
        return try {
            sendJson(request("v1", "push", "devices").post(body.toBody()).build()).asObject()?.str("device_id")
        } catch (e: HermesException) {
            if (e.status == 404) null else throw e
        }
    }

    override suspend fun unregisterPushDevice(deviceId: String) {
        try {
            send(request("v1", "push", "devices", deviceId).delete().build())
        } catch (e: HermesException) {
            if (e.status != 404) throw e
        }
    }

    /** Long-poll a paired relay. Never interpret an arbitrary response as a wake. */
    suspend fun nextPrivateWake(): PushWake? {
        val result = getJson("v1", "push", "next")
        if (result is JsonNull) return null
        val row = result.asObject() ?: throw HermesException(0, "Invalid notification")
        if (row.keys != setOf("v", "w")) throw HermesException(0, "Invalid notification")
        return PushWake.parse(mapOf("v" to row.str("v").orEmpty(), "w" to row.str("w").orEmpty()))
            ?: throw HermesException(0, "Invalid notification")
    }

    suspend fun acknowledgePrivateWake(wake: PushWake) {
        send(request("v1", "push", "wakes", wake.id).delete().build())
    }

    /** What [wake] points at, or null when it expired or belongs to another account. */
    suspend fun pushWake(wake: PushWake): WakeTarget? {
        val o = try {
            getJson("v1", "push", "wakes", wake.id).asObject()
        } catch (e: HermesException) {
            if (e.status == 404 || e.status == 403) return null else throw e
        } ?: return null
        val session = o.str("session_id")?.takeIf { it.isNotBlank() } ?: return null
        val kind = when (o.str("kind")) {
            "reply" -> WakeTarget.Kind.Reply
            "heartbeat" -> WakeTarget.Kind.Heartbeat
            else -> return null
        }
        return WakeTarget(kind, session, o.str("run_id"), o.str("result_id"))
    }

    suspend fun deleteSession(id: String) {
        send(request("api", "sessions", id).delete().build())
    }

    /** The session's transcript: the latest 500 rows, which is Hermes' default page. */
    suspend fun sessionMessages(id: String): MessagePage = messagePage(getJson("api", "sessions", id, "messages"))

    suspend fun sessionAround(id: String, messageId: String): MessagePage {
        val page = messagePage(getJson("api", "sessions", id, "messages", query = mapOf("around" to messageId, "limit" to "41")))
        if (page.sessionId != id || page.messages.none { it.id == messageId }) throw HermesException(404, "Message unavailable")
        return page
    }

    /**
     * The last [limit] rows, for polling. A server that ignores `order` returns the oldest rows instead
     * and doesn't echo the order back; from then on this falls back to the default page.
     */
    suspend fun sessionTail(id: String, limit: Int): MessagePage {
        val base = server().baseUrl
        if (tailUnsupportedOn != base) {
            val root = getJson("api", "sessions", id, "messages", query = mapOf("order" to "latest", "limit" to limit.toString()))
            if (root.asObject()?.get("pagination").asObject()?.str("order") == "latest") return messagePage(root)
            tailUnsupportedOn = base
        }
        return sessionMessages(id)
    }

    /**
     * [limit] rows ending [offset] rows before the newest, oldest first; Hermes pages back from the end
     * with `order=latest`. Null when the server doesn't page that way.
     */
    suspend fun sessionRowsBefore(id: String, offset: Int, limit: Int): List<HermesMessage>? {
        val query = mapOf("order" to "latest", "limit" to limit.toString(), "offset" to offset.toString())
        val root = getJson("api", "sessions", id, "messages", query = query)
        if (root.asObject()?.get("pagination").asObject()?.str("order") != "latest") return null
        val page = messagePage(root)
        if (page.sessionId != null && page.sessionId != id) throw HermesException(0, "Unexpected chat")
        return page.messages
    }

    /** The first [limit] rows of a chat, oldest first. Null when the server doesn't page that way. */
    suspend fun sessionStart(id: String, limit: Int): List<HermesMessage>? {
        val root = getJson("api", "sessions", id, "messages", query = mapOf("order" to "oldest", "limit" to limit.toString()))
        if (root.asObject()?.get("pagination").asObject()?.str("order") != "oldest") return null
        val page = messagePage(root)
        if (page.sessionId != null && page.sessionId != id) throw HermesException(0, "Unexpected chat")
        return page.messages
    }

    /** Only consume pages belonging to the requested chat. Older servers return a single default transcript. */
    suspend fun libraryPage(id: String, offset: Int, limit: Int, fromStart: Boolean = false): Pair<List<HermesMessage>, Boolean> {
        val order = if (fromStart) "oldest" else "latest"
        val query = mapOf("order" to order, "limit" to limit.toString(), "offset" to offset.toString())
        val root = getJson("api", "sessions", id, "messages", query = query).asObject()
            ?: throw HermesException(0, "Invalid history")
        val paging = root["pagination"].asObject()
        val paged = paging?.str("order") == order
        if (root["data"].asArray() == null || root.str("session_id")?.let { it != id } == true ||
            (paged && paging?.int("offset")?.let { it != offset } == true)) throw HermesException(0, "Unexpected history page")
        // An opening probe is optional. Never fetch the default 500 rows to emulate it.
        if (fromStart && !paged) return emptyList<HermesMessage>() to false
        if (!paged) {
            val page = sessionMessages(id)
            if (page.sessionId != null && page.sessionId != id) throw HermesException(0, "Unexpected chat")
            return page.messages to false
        }
        val rows = messagePage(root).messages
        return rows to (rows.isNotEmpty() && rows.size >= (paging?.int("limit") ?: limit))
    }

    @Volatile private var tailUnsupportedOn: String? = null

    private fun messagePage(root: JsonElement): MessagePage {
        val o = root.asObject()
        return MessagePage(o?.str("session_id"), o?.get("data").asArray().orEmpty().mapNotNull { it.asObject()?.let(HermesMessage::from) },
            o?.str("active_run_id")?.takeIf { it.isNotBlank() })
    }

    // ---- Agent turns ----------------------------------------------------------------------------

    /**
     * Starts a run bound to a session. Runs keep going on the server when the client disconnects,
     * which matters on a phone that switches networks or gets backgrounded mid-task.
     */
    /**
     * [instructions] is added to the system prompt of this turn only; Hermes doesn't store it, so it
     * reaches no other channel.
     */
    suspend fun startRun(sessionId: String, input: String, model: ModelChoice, instructions: String? = null,
                         quote: MessageQuote? = null): String =
        admitRun(sessionId, input, model, instructions, idempotencyKey = null, quote = quote).runId

    /**
     * Starts a run like [startRun]. Requests with the same [idempotencyKey] and body get the same run:
     * Hermes then answers with that run's current status and `replayed`.
     */
    suspend fun admitRun(
        sessionId: String,
        input: String,
        model: ModelChoice,
        instructions: String?,
        idempotencyKey: String?,
        quote: MessageQuote? = null,
    ): RunAdmission = admitRun(runBody(sessionId, input, model, instructions, quote), idempotencyKey)

    internal fun runBody(sessionId: String, input: String, model: ModelChoice, instructions: String?, quote: MessageQuote? = null) =
        buildJsonObject {
            put("input", input)
            put("session_id", sessionId)
            if (quote != null) put("quote", HermesJson.encodeToJsonElement(quote))
            putModel(model)
            if (!instructions.isNullOrBlank()) put("instructions", instructions)
        }

    internal suspend fun admitRun(body: JsonObject, idempotencyKey: String?, oneShot: Boolean = false): RunAdmission {
        val request = request("v1", "runs").post(body.toBody(oneShot))
        if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey)
        val root = sendJson(request.build()).asObject()
        val runId = root?.str("run_id") ?: throw HermesException(500, "The server did not return a run id")
        if (oneShot && (runId.isBlank() || (root["run_id"] as? JsonPrimitive)?.isString != true ||
                root.str("session_id")?.let { it != body.str("session_id") } == true)) {
            throw IOException("Unexpected run receipt")
        }
        return RunAdmission(runId, root.str("status"), root.bool("replayed") ?: false)
    }

    data class RunAdmission(val runId: String, val status: String?, val replayed: Boolean)

    /** One request, pinned by the engine to the account that advertised the capability. No cached retry body. */
    internal suspend fun admitSecretRun(
        body: JsonObject, secrets: List<ChatSecret>, allowDebugSecretLoopback: Boolean,
    ): String {
        try {
            require(ChatSecret.validBatch(secrets))
            val base = request("v1", "secret-runs").build()
            require(secretDestination(base.url, allowDebugSecretLoopback))
            val client = http.newBuilder()
                .cache(null).retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
                .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
                .eventListener(EventListener.NONE)
                .apply {
                    // This payload must never go through an app logging interceptor or a cleartext proxy.
                    interceptors().clear()
                    networkInterceptors().clear()
                    if (!base.url.isHttps) proxy(Proxy.NO_PROXY)
                }.build()
            val key = "secret-" + java.util.UUID.randomUUID()
            require(secrets.none { it.reflectedIn(body) || it.reflectedIn(key) })
            val payload = JsonObject(body + ("secrets" to JsonArray(secrets.map { it.wire() })))
            val request = base.newBuilder()
                .header("Idempotency-Key", key)
                .header("Cache-Control", "no-store")
                .post(payload.toBody(oneShot = true)).build()
            client.newCall(request).await().use { response ->
                // A server or proxy can echo the request in any error, including a malformed receipt.
                check(response.code == 202)
                return withContext(Dispatchers.IO) {
                    val receipt = kotlinx.serialization.json.Json.parseToJsonElement(response.body!!.string()).asObject() ?: error("Missing receipt")
                    check(receipt["session_id"] == body["session_id"])
                    check(receipt.str("status") in setOf("queued", "running", "waiting", "completed", "failed", "cancelled"))
                    check(receipt["replayed"] == JsonPrimitive(false) || receipt["replayed"] == JsonPrimitive(true))
                    val id = (receipt["run_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("Missing run")
                    check(id.matches(Regex("[a-zA-Z0-9_-]{1,255}")) && secrets.none { it.reflectedIn(id) })
                    id
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw HermesException(0, SECRET_UNCONFIRMED)
        }
    }

    fun runEvents(runId: String): Flow<AgentEvent> = sse {
        request("v1", "runs", runId, "events").header("Accept", "text/event-stream").get().build()
    }

    suspend fun runStatus(runId: String): RunStatus {
        val o = getJson("v1", "runs", runId).asObject() ?: JsonObject(emptyMap())
        if (o.str("run_id")?.let { it != runId } == true) throw IOException("Unexpected run")
        return RunStatus(
            hasSecrets = o.bool("has_secrets") == true,
            sessionId = o.str("session_id"),
            steers = o["steers"].asArray()?.mapNotNull { entry ->
                val row = entry.asObject() ?: return@mapNotNull null
                val id = row.str("input_id") ?: return@mapNotNull null
                id to (row.bool("taken") ?: return@mapNotNull null)
            }?.toMap(),
            status = o.str("status").orEmpty(),
            output = o.str("output"),
            error = o.str("error"),
            approval = o["approval"].asObject()?.let(AgentEventParser::parseApproval),
            attachments = OutboundAttachment.parse(o["attachments"]),
            pendingSteer = o.str("pending_steer")?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * Sends [text] into the running [runId] (`POST /v1/runs/{id}/steer`). The same [idempotencyKey]
     * joins the steer already admitted, even after the run ended. False when the run no longer takes
     * steers (`409 run_not_accepting_steer`); the caller then sends the text as the next turn.
     */
    suspend fun steerRun(runId: String, text: String, idempotencyKey: String): Boolean =
        steerReceipt(runId, text, idempotencyKey) != null

    data class SteerReceipt(val inputId: String?)

    suspend fun steerReceipt(runId: String, text: String, idempotencyKey: String): SteerReceipt? {
        val request = request("v1", "runs", runId, "steer")
            .header("Idempotency-Key", idempotencyKey)
            .post(buildJsonObject { put("input", text) }.toBody())
            .build()
        return try {
            // Only an explicit acceptance counts: a server without the steer route may answer 200 with
            // something else, and showing that as sent would lose the message.
            val result = sendJson(request).asObject() ?: throw IOException("Missing steer response")
            if (result.str("run_id")?.let { it != runId } == true) throw IOException("Unexpected steer target")
            when {
                result["accepted"] == JsonPrimitive(true) -> SteerReceipt(result.str("input_id"))
                result["accepted"] == JsonPrimitive(false) || result.str("object") == "hermes.run" -> null
                else -> throw IOException("Unconfirmed steer")
            }
        } catch (e: HermesException) {
            if (e.status in setOf(404, 405) || (e.status == 409 && e.code == "run_not_accepting_steer")) null else throw e
        }
    }

    suspend fun stopRun(runId: String) {
        send(request("v1", "runs", runId, "stop").post(JsonObject(emptyMap()).toBody()).build())
    }

    suspend fun resolveApproval(runId: String, choice: String, requestId: String?) {
        val body = buildJsonObject {
            put("choice", choice)
            if (requestId != null) put("request_id", requestId)
        }
        send(request("v1", "runs", runId, "approval").post(body.toBody()).build())
    }

    /** Session chat stream, used for turns with images (the Runs endpoint only takes text input). */
    fun sessionChatStream(
        sessionId: String, message: JsonElement, model: ModelChoice, instructions: String? = null,
        liveKey: String? = null,
        quote: MessageQuote? = null,
    ): Flow<AgentEvent> = sessionChatStream(sessionId, chatBody(message, model, instructions, quote), liveKey)

    internal fun chatBody(message: JsonElement, model: ModelChoice, instructions: String?, quote: MessageQuote? = null) = buildJsonObject {
        put("message", message)
        if (quote != null) put("quote", HermesJson.encodeToJsonElement(quote))
        putModel(model)
        if (!instructions.isNullOrBlank()) put("system_message", instructions)
    }

    /** With a [key], Booper streams the turn it already admitted under it. The request itself is never repeated silently. */
    internal fun sessionChatStream(sessionId: String, body: JsonObject, key: String?): Flow<AgentEvent> = sse {
        request("api", "sessions", sessionId, "chat", "stream")
            .header("Accept", "text/event-stream")
            .apply { if (key != null) header("Idempotency-Key", key) }
            .post(body.toBody(oneShot = key != null))
            .build()
    }

    // ---- Scheduled jobs -------------------------------------------------------------------------

    /** A separate, read-only route. A paired device never requests the management API. */
    suspend fun taskDetail(id: String): TaskDetail? {
        if ("task_prompt" !in capabilities().endpoints) return null
        val task = getJson("v1", "task-prompts", id).asObject()
        if (task?.str("id") != id) throw HermesException(502, "Unexpected task")
        return TaskDetail(task.str("prompt"), TaskSettings.from(task["settings"]))
    }

    suspend fun taskSummaries(): JobList {
        val root = getJson("v1", "task-summaries").asObject()
        if (root?.get("jobs").asArray() == null) throw HermesException(0, "Invalid task list")
        return JobList.from(root)
    }

    suspend fun jobs(): JobList = JobList.from(getJson("api", "jobs", query = mapOf("include_disabled" to "true")).asObject())

    /** One task with its whole prompt; the list may cut it short. A server without this endpoint answers 404, see [lacksJobEndpoint]. */
    suspend fun job(id: String): JobInfo = jobFrom(getJson("api", "jobs", id))

    suspend fun createJob(draft: JobDraft): JobInfo? =
        sendJson(request("api", "jobs").post(draft.toJson().toBody()).build()).asObject()?.get("job").asObject()?.let(JobInfo::from)

    suspend fun updateJob(id: String, changes: JobChanges): JobInfo? {
        require(!changes.isEmpty) { "Nothing to change" }
        return sendJson(request("api", "jobs", id).patch(changes.toJson().toBody()).build()).asObject()?.get("job").asObject()?.let(JobInfo::from)
    }

    suspend fun deleteJob(id: String) {
        send(request("api", "jobs", id).delete().build())
    }

    suspend fun jobAction(jobId: String, action: String) {
        send(request("api", "jobs", jobId, action).post(JsonObject(emptyMap()).toBody()).build())
    }

    private fun jobFrom(root: JsonElement): JobInfo =
        root.asObject()?.get("job").asObject()?.let(JobInfo::from) ?: throw HermesException(500, "The server returned no job")

    // ---- Plumbing -------------------------------------------------------------------------------

    private fun JsonObjectBuilder.putModel(model: ModelChoice) {
        if (!model.model.isNullOrBlank()) {
            put("model", model.model)
            if (!model.provider.isNullOrBlank()) put("provider", model.provider)
        }
        // Two separate Hermes options: how long the model thinks, and priority processing.
        val options = buildJsonObject {
            model.effort?.let { put("reasoning_effort", it.wire) }
            model.serviceTier?.let { tier ->
                if (tier == "priority") put("fast", true) else put("service_tier", tier)
            }
        }
        if (options.isNotEmpty()) put("model_options", options)
    }

    private suspend fun request(vararg segments: String, query: Map<String, String?> = emptyMap()): Request.Builder {
        val config = server()
        val base: HttpUrl = normalizeBaseUrl(config.baseUrl).toHttpUrlOrNull()
            ?: throw HermesException(0, "Server URL is not valid")
        val url = base.newBuilder().apply {
            segments.forEach { addPathSegment(it) }
            query.forEach { (key, value) -> if (value != null) addQueryParameter(key, value) }
        }.build()
        return Request.Builder().url(url).header("Accept", "application/json")
            .header("Authorization", authorization(base, config.apiKey))
    }

    private val relayHttp by lazy { http.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    private fun client(request: Request) = if (request.header("Authorization")?.startsWith("Bearer dudan1.") == true) relayHttp else http

    private suspend fun getJson(vararg segments: String, query: Map<String, String?> = emptyMap()): JsonElement =
        sendJson(request(*segments, query = query).get().build())

    private suspend fun send(request: Request) {
        sendJson(request)
    }

    private suspend fun sendJson(request: Request): JsonElement = exchange(request).first

    /** The answer's JSON, and the server's clock when it answered in seconds, from its Date header; null without one. */
    private suspend fun exchange(request: Request): Pair<JsonElement, Double?> {
        val response = client(request).newCall(request).await()
        // Own the response from here on, so cancellation before the IO switch still closes it.
        try {
            return withContext(Dispatchers.IO) {
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw errorFrom(response.code, text)
                val json = if (text.isBlank()) JsonNull else runCatching { HermesJson.parseToJsonElement(text) }.getOrDefault(JsonNull)
                json to response.headers.getDate("Date")?.let { it.time / 1000.0 }
            }
        } finally {
            response.close()
        }
    }

    private fun sse(makeRequest: suspend () -> Request): Flow<AgentEvent> = callbackFlow {
        val request = makeRequest()
        val call = client(request).newCall(request)
        val reader = launch(Dispatchers.IO) {
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        close(errorFrom(resp.code, resp.body?.string().orEmpty()))
                        return@use
                    }
                    val frames = SseReader(resp.body!!.source())
                    while (isActive) {
                        val frame = frames.next() ?: break
                        AgentEventParser.parse(frame.event, frame.data)?.let { send(it) }
                    }
                    close()
                }
            } catch (e: IOException) {
                close(if (call.isCanceled()) null else e)
            }
        }
        awaitClose {
            call.cancel()
            reader.cancel()
        }
    }.buffer(Channel.UNLIMITED)

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        internal const val SECRET_UNCONFIRMED = "Could not confirm the secret request. Check the chat before attaching it again."

        internal fun secretDestination(url: HttpUrl, allowDebugSecretLoopback: Boolean): Boolean {
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return false
            return url.isHttps || url.host == "127.0.0.1" || url.host == "::1" ||
                (allowDebugSecretLoopback && url.host == "10.0.2.2")
        }

        internal fun allowsSecrets(settings: AppSettings, allowDebugSecretLoopback: Boolean): Boolean =
            settings.isConfigured && settings.harness == Harness.Booper &&
                normalizeBaseUrl(settings.serverUrl).toHttpUrlOrNull()?.let { secretDestination(it, allowDebugSecretLoopback) } == true

        // A lost Live receipt is ambiguous even on servers that ignore Idempotency-Key.
        // Mark the body one-shot so OkHttp cannot replay it, including on 503 Retry-After: 0.
        private fun JsonObject.toBody(oneShot: Boolean = false): RequestBody {
            val body = toString().toRequestBody(JSON)
            if (!oneShot) return body
            return object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
                override fun isOneShot() = true
            }
        }

        /** Both clients must verify the paired origin before sending any credential or file bytes. */
        fun authorization(base: HttpUrl, apiKey: String): String {
            if (!apiKey.startsWith("dudan1.")) return "Bearer $apiKey"
            val parts = apiKey.split('.')
            val origin = base.toString().removeSuffix("/")
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(origin.toByteArray())
            val expected = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            if (!base.isHttps || parts.size != 5 || parts[1] != expected || base.encodedPath != "/" ||
                base.query != null || base.fragment != null || base.username.isNotEmpty() || base.password.isNotEmpty() ||
                !parts[2].matches(Regex("[a-f0-9]{32}")) || parts.drop(3).any { !it.matches(Regex("[A-Za-z0-9_-]{43}")) }) {
                throw HermesException(0, "Use the HTTPS address paired with this device key.")
            }
            return "Bearer dudan1." + parts.drop(2).joinToString(".")
        }

        fun normalizeBaseUrl(raw: String): String {
            var url = raw.trim()
            if (url.isEmpty()) return url
            if (!url.contains("://")) url = "http://$url"
            url = url.trimEnd('/')
            if (url.endsWith("/v1")) url = url.removeSuffix("/v1")
            return url
        }

        /**
         * Whether [e], from [job], says the server has no GET /api/jobs/{id} at all rather than no such task: a 404
         * without Clark's `job_not_found`. Then the list's prompt is all there is. Hermes says "Job not found" without a
         * code, but its list carries whole prompts.
         */
        fun lacksJobEndpoint(e: Throwable): Boolean = e is HermesException && e.status == 404 && e.code != "job_not_found"

        internal fun errorFrom(status: Int, body: String): HermesException {
            val root = runCatching { HermesJson.parseToJsonElement(body) }.getOrNull().asObject()
            val error = root?.get("error")
            val message = error.asObject()?.str("message")
                ?: (error as? JsonPrimitive)?.contentOrNull
                ?: root?.str("message")
                ?: root?.str("detail")
                ?: body.take(200).ifBlank { "HTTP $status" }
            val code = error.asObject()?.str("code") ?: root?.str("code")
            return HermesException(status, message, code)
        }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    enqueue(object : Callback {
        // If the caller was cancelled while the response arrived, nobody else will close it.
        override fun onResponse(call: Call, response: Response) = continuation.resume(response) { _, value, _ -> value.close() }
        override fun onFailure(call: Call, e: IOException) {
            if (!continuation.isCancelled) continuation.resumeWithException(e)
        }
    })
    continuation.invokeOnCancellation { runCatching { cancel() } }
}

private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())

/** Flattens /api/model/options into pickable rows without depending on its exact shape. */
object ModelCatalogParser {
    fun parse(root: JsonObject): ModelCatalog {
        val currentProvider = root.str("current_provider") ?: root["current"].asObject()?.str("provider") ?: root.str("provider")
        val currentModel = root.str("current_model") ?: root["current"].asObject()?.str("model") ?: root.str("model")
        val providers = root["providers"].asArray() ?: JsonArray(emptyList())
        val options = mutableListOf<ModelOption>()
        for (element in providers) {
            val p = element.asObject() ?: continue
            val slug = p.str("slug") ?: p.str("id") ?: continue
            val usable = listOf("authenticated", "configured", "available", "is_configured")
                .mapNotNull { p.bool(it) }
                .let { flags -> flags.isEmpty() || flags.any { it } }
            if (!usable) continue
            val name = p.str("name") ?: p.str("label") ?: slug
            val models = p["models"].asArray() ?: continue
            // {"gpt-6-luna": {"fast": true, "reasoning": true}, ...}
            val capabilities = p["capabilities"].asObject()
            for (m in models) {
                val (id, label) = when (m) {
                    is JsonPrimitive -> (m.contentOrNull ?: continue).let { it to it }
                    is JsonObject -> {
                        val id = m.str("id") ?: m.str("model") ?: m.str("name") ?: continue
                        id to (m.str("label") ?: m.str("display_name") ?: m.str("name") ?: id)
                    }
                    else -> continue
                }
                val isCurrent = slug.equals(currentProvider, ignoreCase = true) && id == currentModel
                val caps = capabilities?.get(id).asObject()
                val levels = caps?.get("reasoning_levels").asArray()?.mapNotNull {
                    ReasoningEffort.fromWire((it as? JsonPrimitive)?.contentOrNull)
                }?.distinct()
                val tiers = caps?.get("service_tiers").asArray()?.mapNotNull { entry ->
                    val tier = entry.asObject() ?: return@mapNotNull null
                    val tierId = tier.str("id")?.takeIf { it.isNotBlank() && it != "standard" } ?: return@mapNotNull null
                    ServiceTier(tierId, tier.str("name") ?: tierId, tier.str("description"))
                }?.distinctBy { it.id }
                val descriptions = caps?.get("reasoning_descriptions").asObject()?.entries.orEmpty().mapNotNull { (effort, value) ->
                    (value as? JsonPrimitive)?.contentOrNull?.let { effort to it }
                }.toMap()
                options += ModelOption(slug, name, id, label, isCurrent, caps?.bool("reasoning"), caps?.bool("fast"), levels, tiers, descriptions)
            }
        }
        return ModelCatalog(currentProvider, currentModel, options)
    }
}
