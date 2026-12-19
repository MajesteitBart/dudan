package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.DesktopInfo

/** Opt-in. One writer and one queue per recording. A late reply can only target its original queue. */
internal class LiveTrace(
    private val scope: CoroutineScope,
    folder: File,
    val pulseDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val directory = folder.resolve("live-traces")
    val failed = MutableStateFlow(false)
    val markers = MutableStateFlow(0)
    val latest = MutableStateFlow<File?>(null)
    @Volatile private var session: TraceSession? = null

    @Synchronized
    fun start(prefs: LivePrefs) {
        stop("restarted")
        failed.value = false
        markers.value = 0
        val now = Instant.now()
        val local = now.atZone(ZoneId.systemDefault())
        val prefix = local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss.SSS"))
        val path = directory.resolve("$prefix-" + UUID.randomUUID().toString().take(8))
        latest.value = path
        val keys = listOf(
            prefs.openAiApiKey, prefs.sttApiKey, prefs.decisionApiKey, prefs.geminiApiKey,
            prefs.typeSafeApiKey, prefs.openRouterApiKey,
            prefs.chatGpt.accessToken, prefs.chatGpt.refreshToken,
        ).map(String::trim).filter(String::isNotBlank).distinct().sortedByDescending(String::length)
        val recording = TraceSession(scope, path, keys) {
            if (latest.value == path) failed.value = true
        }
        recording.offer(null, "session.start", arrayOf(
            "schema" to 1, "version" to DesktopInfo.version, "localStart" to local.toString(),
            "planner" to prefs.plannerModel, "effort" to prefs.plannerReasoningEffort,
            "tier" to prefs.plannerServiceTier, "fastFirst" to prefs.fastFirst,
            "decisionModel" to prefs.decisionModel, "decisionProvider" to prefs.decisionProvider.name,
            "conversationProvider" to prefs.conversationProvider.id,
            "stt" to prefs.sttProvider.name, "activation" to prefs.activationMode.name,
        ))
        session = recording
    }

    @Synchronized
    fun mark() {
        val span = span() ?: return
        markers.value++
        span.event("obs.marker", "number" to markers.value)
    }

    fun span(turn: Long? = null): TraceSpan? = session?.let { TraceSpan(it, turn) }

    @Synchronized
    fun stop(reason: String): Job? {
        val old = session ?: return null
        session = null
        return old.finish(reason)
    }

    companion object {
        private val local = ThreadLocal<TraceSpan?>()
        fun current(): TraceSpan? = local.get()
        fun context(): CoroutineContext = current()?.context() ?: EmptyCoroutineContext
        internal fun context(span: TraceSpan) = local.asContextElement(span)
        fun withSpan(span: TraceSpan?, block: () -> Unit) {
            val previous = local.get()
            local.set(span)
            try { block() } finally { local.set(previous) }
        }
    }
}

internal class TraceSpan(private val session: TraceSession, private val turn: Long?) {
    fun context(): CoroutineContext = LiveTrace.context(this)

    fun event(name: String, vararg fields: Pair<String, Any?>) = session.offer(turn, name, fields)

    fun request(kind: String, payload: JsonObject): TraceCall =
        TraceCall(this, session.nextCall.incrementAndGet(), kind).also { it.event("model.request", "payload" to payload) }
}

internal class TraceCall(private val span: TraceSpan, private val callId: Long, private val kind: String) {
    private val start = System.nanoTime()
    fun event(name: String, vararg fields: Pair<String, Any?>) =
        span.event(name, "callId" to callId, "kind" to kind, *fields)
    fun response(raw: String) = event("model.response", "body" to TraceJson(raw))
    fun finish(outcome: String) = event(
        "model.finish", "outcome" to outcome, "elapsedMs" to (System.nanoTime() - start) / 1_000_000,
    )
}

internal class TraceJson(val raw: String)

internal class TraceSession(
    scope: CoroutineScope,
    private val path: File,
    secrets: List<String>,
    private val onFailure: () -> Unit,
) {
    private class Entry(
        val index: Long, val at: Instant, val offsetMs: Long, val turn: Long?, val event: String,
        val fields: Array<out Pair<String, Any?>>,
    )

    val nextCall = AtomicLong()
    private val start = System.nanoTime()
    private val queue = Channel<Entry>(1024)
    private var sequence = 0L
    private var stopped = false
    private var dropped = 0L
    private var reason = "closed"

    // Never block the capture, model reader or UI threads on encoding, redaction or disk I/O.
    private val writer = scope.launch(Dispatchers.IO) {
        try {
            check(path.mkdirs())
            val encoder = TraceEncoder(path, secrets)
            path.resolve("events.jsonl").bufferedWriter(Charsets.UTF_8).use { output ->
                path.resolve("timeline.txt").bufferedWriter(Charsets.UTF_8).use { timeline ->
                    fun write(entry: Entry) {
                        val line = buildJsonObject {
                            for ((key, value) in entry.fields) put(key, encoder.value(value))
                            put("index", entry.index)
                            put("at", entry.at.toString())
                            put("offsetMs", entry.offsetMs)
                            entry.turn?.let { put("turn", it) }
                            put("event", entry.event)
                        }
                        output.appendLine(line.toString())
                        output.flush()
                        summary(line)?.let {
                            timeline.appendLine(it)
                            timeline.flush()
                        }
                    }
                    for (entry in queue) write(entry)
                    write(Entry(sequence + 1, stoppedAt, durationMs, null, "session.stop",
                        arrayOf("reason" to reason, "dropped" to dropped)))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            onFailure()
        } finally {
            queue.cancel()
        }
    }

    // Only use the already redacted event. Full payloads and provisional text stay in JSONL.
    private fun summary(line: JsonObject): String? {
        fun field(name: String) = (line[name] as? JsonPrimitive)?.contentOrNull
        val event = field("event") ?: return null
        val detail = when (event) {
            "stage" -> field("name")?.takeIf { it == "speech.ready" || it.contains("error") || it.contains("timeout") } ?: return null
            "speech.final" -> field("text") ?: field("error")?.let { "failed ($it)" } ?: "[redacted]"
            "route.reply" -> field("text") ?: "[redacted]"
            "route.decision" -> "${field("intent")} (${field("latencyMs")} ms)"
            "route.local", "route.desktop" -> field("instruction")
            "command.proposed", "planner.unparsed" -> field("line")
            "command.skipped", "command.replan", "execution.cancel", "route.skipped" -> field("reason")
            "session.stop" -> "${field("reason")}, dropped=${field("dropped")}"
            "watchdog.restart", "context.refresh.restart", "session.pulse.restart" -> field("cause")
            "speech.socket.restart" -> field("connection")
            "helper.reader.restart" -> ""
            "planner.end" -> field("question") ?: field("caption")
            "helper.request" -> (line["payload"] as? JsonObject)?.get("cmd")?.jsonPrimitive?.content
            "helper.response" -> field("error") ?: "ok=${field("ok")}"
            "model.finish" -> "${field("kind")} #${field("callId")} ${field("outcome")} (${field("elapsedMs")} ms)"
            "input.takeover" -> {
                val input = line["detail"] as? JsonObject
                val kind = input?.get("kind")?.jsonPrimitive?.content
                val action = if (kind == "move") "shake" else kind.orEmpty()
                "${field("reason")} $action / ${field("phase")} / #${field("execution")}"
            }
            "input.activity" -> {
                val batch = line["batch"] as? JsonObject ?: return null
                val samples = batch["samples"] as? JsonArray ?: return null
                val legs = samples.maxOfOrNull { it.jsonObject["legs"]?.jsonPrimitive?.intOrNull ?: 0 } ?: 0
                "${samples.size} mouse samples, ${batch["keyDownCount"]} key presses, shake $legs/${batch["requiredLegs"]}"
            }
            "input.control" -> field("kind")
            "input.unavailable" -> field("cause")
            "obs.marker" -> field("number")
            "session.start" -> field("localStart")
            "planner.screen" -> if (field("uiaTimeout") == "true") "UI Automation timeout" else return null
            "planner.fallback", "planner.retry" -> field("reason")
            "usage.meter" -> "${field("images")} images, estimated USD ${field("estimatedUsd")}"
            "planner.error", "planner.cancel", "helper.interrupted" -> field("cause")
            else -> return null
        }
        val text = detail.orEmpty().replace('\r', ' ').replace('\n', ' ')
        return "+${field("offsetMs")} ms\t${field("turn") ?: "-"}\t$event\t$text"
    }

    private var stoppedAt = Instant.EPOCH
    private var durationMs = 0L

    @Synchronized
    fun offer(turn: Long?, event: String, fields: Array<out Pair<String, Any?>>) {
        if (stopped) return
        val entry = Entry(++sequence, Instant.now(), (System.nanoTime() - start) / 1_000_000, turn, event, fields)
        if (!queue.trySend(entry).isSuccess) {
            dropped++
            onFailure()
        }
    }

    @Synchronized
    fun finish(cause: String): Job {
        stopped = true
        reason = cause
        stoppedAt = Instant.now()
        durationMs = (System.nanoTime() - start) / 1_000_000
        queue.close()
        return writer
    }
}

/** Structured bodies only. Credentials and transport headers are never passed to the recorder. */
private class TraceEncoder(private val folder: File, private val secrets: List<String>) {
    private val secretField = Regex("(?i)authorization|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|cookie")
    private val credential = Regex("""(?i)\b(?:bearer\s+|sk-(?:proj-|svcacct-)?)[a-z0-9._~+/-]{8,}=*""")

    fun value(input: Any?): JsonElement = when (input) {
        null, JsonNull -> JsonNull
        is TraceJson -> {
            val parsed = runCatching { Json.parseToJsonElement(input.raw) }.getOrNull()
            if (parsed is JsonObject || parsed is JsonArray) value(parsed) else text(input.raw)
        }
        is JsonObject -> buildJsonObject {
            for ((key, v) in input) put(clean(key), if (secretField.matches(key)) JsonPrimitive("[redacted]") else value(v))
        }
        is JsonPrimitive -> if (input.isString) text(input.content) else input
        is Iterable<*> -> JsonArray(input.map(::value))
        is Boolean -> JsonPrimitive(input)
        is Number -> JsonPrimitive(input)
        is String -> text(input)
        else -> JsonPrimitive("[unsupported field]")
    }

    private fun clean(raw: String): String {
        var text = raw
        for (secret in secrets) text = text.replace(secret, "[redacted]")
        return credential.replace(text, "[redacted]")
    }

    private fun text(raw: String): JsonElement {
        val prefix = raw.substring(0, minOf(40, raw.length)).substringBefore(',')
        val ext = when (prefix) {
            "data:image/jpeg;base64", "data:image/jpg;base64" -> "jpg"
            "data:image/png;base64" -> "png"
            "data:image/webp;base64" -> "webp"
            else -> return JsonPrimitive(clean(raw))
        }
        val bytes = try {
            Base64.getDecoder().decode(raw.substringAfter(','))
        } catch (_: IllegalArgumentException) {
            return JsonPrimitive(clean(raw))
        }
        val hash = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val name = "images/$hash.$ext"
        val file = folder.resolve(name)
        if (!file.exists()) {
            file.parentFile.mkdirs()
            file.writeBytes(bytes)
        }
        return buildJsonObject {
            put("file", name)
            put("prefix", "$prefix,")
        }
    }
}
