package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Clock
import java.time.YearMonth
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink

/** A grant covers one exact destination, credential, model and price envelope. */
enum class LiveService(val provider: String) {
    Planner("OpenAI"),
    Luna("OpenAI"),
    OpenAiSpeech("OpenAI"),
    MistralSpeech("Mistral"),
    JevClef("Jev/Clef"),
    Gemini("Google");

    fun account(prefs: LivePrefs): String? = with(prefs) {
        val key = when (this@LiveService) {
            Planner, Luna, OpenAiSpeech -> openAiApiKey
            MistralSpeech -> sttApiKey
            Gemini -> geminiApiKey
            JevClef -> decisionApiKey
        }.trim()
        if (key.isEmpty()) return null
        digest(Json.encodeToString(listOf(provider, key)))
    }

    fun identity(prefs: LivePrefs): String? = with(prefs) {
        val account = account(prefs) ?: return null
        val destination = when (this@LiveService) {
            Planner -> listOf(plannerBaseUrl, plannerModel, plannerServiceTier)
            Luna -> listOf(plannerBaseUrl, decisionModel)
            OpenAiSpeech -> listOf(plannerBaseUrl, "gpt-4o-mini-transcribe", "whisper-1")
            MistralSpeech -> listOf("api.mistral.ai", "voxtral-mini-latest")
            JevClef -> listOf(decisionEndpoint)
            Gemini -> listOf(geminiModel)
        }
        if (destination.any { it.isBlank() }) return null
        digest(Json.encodeToString(listOf(name, account) + destination))
    }
}

@Serializable
data class LiveGrant(val identity: String, val ceilingMicros: Long)

@Serializable
data class LiveBilling(
    val ledgerId: String = "",
    val month: String = "",
    val monthlyMicros: Long = 0,
    val providerLimits: Map<String, Long> = emptyMap(),
    val grants: Map<LiveService, LiveGrant> = emptyMap(),
) {
    fun without(service: LiveService) = copy(grants = grants - service)
}

@Serializable
internal data class LiveCharges(
    val micros: Long = 0,
    val calls: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val audioMillis: Long = 0,
    val estimatedCalls: Long = 0,
)

@Serializable
private data class Hold(val bucket: String, val micros: Long)

@Serializable
private data class CheckedLedger(val checksum: String, val state: LedgerState)

@Serializable
private data class LedgerState(
    val id: String,
    val charges: Map<String, LiveCharges>,
    val holds: Map<String, Hold>,
    val blocked: Boolean,
    val savedPolicy: LiveBilling? = null,
) {
    fun used(prefix: String): Long {
        val settled = charges.filterKeys { it.startsWith(prefix) }.values.fold(0L) { sum, c -> Math.addExact(sum, c.micros) }
        return holds.values.filter { it.bucket.startsWith(prefix) }.fold(settled) { sum, h -> Math.addExact(sum, h.micros) }
    }
}

class LiveCostException(message: String) : IllegalStateException(message)

private fun guard(ok: Boolean, message: String) {
    if (!ok) throw LiveCostException(message)
}

private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

/**
 * USD in millionths. A verified worst-case charge is held before each network attempt.
 * Uncertain outcomes consume that ceiling. Orphan holds survive a crash and count in full.
 * All clients of the same profile share a file lock, including separate JVMs.
 */
class LiveCostLedger(
    private val dir: File = DesktopSettings.defaultDir(),
    private val clock: Clock = Clock.systemUTC(),
) {
    private val file = File(dir, "live-costs.json")
    val month: String get() = YearMonth.now(clock).toString()

    /** Called only by an explicit confirmation. Available funds exclude other commitments.
     * Reserve against all prior Live spend for that provider, even after switching credentials. */
    fun approve(
        prefs: LivePrefs,
        service: LiveService,
        monthlyMicros: Long,
        availableMicros: Long,
        ceilingMicros: Long,
    ): LiveBilling {
        val identity = service.identity(prefs) ?: throw LiveCostException("Save the account and model first.")
        guard(ceilingMicros in 1..minOf(monthlyMicros, availableMicros), "Invalid verified Live limits.")
        val current = month
        val before = prefs.billing
        val policy = before.takeIf { it.month == current } ?: LiveBilling()
        val id = access(before.ledgerId, initialize = true) { state ->
            guard(!state.blocked, "Live charges exceeded the verified price.")
            state to state.id
        }
        return policy.copy(
            ledgerId = id,
            month = current,
            monthlyMicros = monthlyMicros,
            providerLimits = policy.providerLimits + (service.provider to availableMicros),
            grants = policy.grants + (service to LiveGrant(identity, ceilingMicros)),
        )
    }

    // Publish changes under the reservation lock. In-flight requests can still settle,
    // but their old preference snapshot cannot authorize a retry after a revocation.
    internal fun publish(billing: LiveBilling) = access(billing.ledgerId) { state ->
        state.copy(savedPolicy = billing) to Unit
    }

    fun usedMicros(billing: LiveBilling): Long = access(billing.ledgerId) { it to it.used("$month/") }

    internal fun charges(billing: LiveBilling): Map<String, LiveCharges> = access(billing.ledgerId) { it to it.charges }

    fun reserveGemini(prefs: LivePrefs, model: String): LiveReservation {
        guard(model == prefs.geminiModel, "Gemini model differs from the verified price.")
        return reserve(prefs, LiveService.Gemini)
    }

    fun reserve(prefs: LivePrefs, service: LiveService): LiveReservation {
        val policy = prefs.billing
        val grant = policy.grants[service]
            ?: throw LiveCostException("Verify Live billing for $service in settings.")
        guard(grant.identity == service.identity(prefs), "Live account or model changed. Verify billing again.")
        val id = UUID.randomUUID().toString()
        return access(policy.ledgerId) { state ->
            guard(state.savedPolicy == null || state.savedPolicy == policy, "Live spending preferences changed.")
            val current = month
            val prefix = "$current/${service.provider}/"
            val funded = policy.providerLimits[service.provider] ?: 0L
            val amount = grant.ceilingMicros
            guard(!state.blocked && current == policy.month, "Verify this month's Live prices and funds.")
            guard(amount > 0 && funded > 0 && policy.monthlyMicros > 0 &&
                amount <= policy.monthlyMicros - state.used("$current/") &&
                amount <= funded - state.used(prefix), "Live allowance exhausted or unknown.")
            val hold = Hold("$prefix$service/${grant.identity}", amount)
            state.copy(holds = state.holds + (id to hold)) to LiveReservation(this, state.id, id)
        }
    }

    internal fun finish(
        ledgerId: String,
        id: String,
        actual: Long?,
        input: Long?,
        output: Long?,
        audio: Long?,
        unsent: Boolean,
    ) {
        val exceeded = access(ledgerId) { state ->
            val hold = state.holds.getValue(id)
            val released = state.copy(holds = state.holds - id)
            if (unsent) return@access released to false
            val prior = state.charges[hold.bucket] ?: LiveCharges()
            val known = actual?.takeIf { it >= 0 }
            val amount = known ?: hold.micros
            val charges = LiveCharges(
                micros = Math.addExact(prior.micros, amount),
                calls = Math.incrementExact(prior.calls),
                inputTokens = Math.addExact(prior.inputTokens, (input ?: 0L).coerceAtLeast(0)),
                outputTokens = Math.addExact(prior.outputTokens, (output ?: 0L).coerceAtLeast(0)),
                audioMillis = Math.addExact(prior.audioMillis, (audio ?: 0L).coerceAtLeast(0)),
                estimatedCalls = prior.estimatedCalls + if (known == null) 1 else 0,
            )
            val over = amount > hold.micros
            released.copy(charges = state.charges + (hold.bucket to charges), blocked = state.blocked || over) to over
        }
        guard(!exceeded, "Live billing paused. A charge exceeded the verified maximum.")
    }

    private fun <T> access(
        expected: String,
        initialize: Boolean = false,
        update: (LedgerState) -> Pair<LedgerState, T>,
    ): T = synchronized(LiveCostLedger::class.java) {
        try {
            dir.mkdirs()
            RandomAccessFile(File(dir, "live-costs.lock"), "rw").use { lock ->
                lock.channel.lock().use {
                    val exists = file.exists()
                    val state = if (exists) {
                        val saved = Json.decodeFromString<CheckedLedger>(file.readText())
                        check(saved.checksum == digest(Json.encodeToString(saved.state)))
                        saved.state
                    } else {
                        check(initialize && expected.isEmpty())
                        LedgerState(UUID.randomUUID().toString(), emptyMap(), emptyMap(), false)
                    }
                    check(state.id == expected || (initialize && expected.isEmpty()))
                    val (next, result) = update(state)
                    if (!exists || next !== state) {
                        val saved = CheckedLedger(digest(Json.encodeToString(next)), next)
                        val temp = File(dir, "live-costs.tmp")
                        temp.outputStream().use { out ->
                            out.write(Json.encodeToString(saved).toByteArray())
                            out.fd.sync()
                        }
                        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    }
                    result
                }
            }
        } catch (e: LiveCostException) {
            throw e
        } catch (e: Exception) {
            throw LiveCostException("Live spending history is unavailable. Paid calls are blocked.")
        }
    }
}

class LiveReservation internal constructor(
    private val ledger: LiveCostLedger,
    private val ledgerId: String,
    private val id: String,
) : AutoCloseable {
    private var finished = false

    @Synchronized
    fun settle(
        actualMicros: Long? = null,
        inputTokens: Long? = null,
        outputTokens: Long? = null,
        audioMillis: Long? = null,
    ) {
        if (finished) return
        finished = true
        ledger.finish(ledgerId, id, actualMicros, inputTokens, outputTokens, audioMillis, false)
    }

    internal fun recordUsage(usage: JsonObject?, audioMillis: Long? = null) {
        fun count(key: String) = (usage?.get(key) as? JsonPrimitive)?.longOrNull
        settle(
            inputTokens = count("input_tokens") ?: count("prompt_tokens"),
            outputTokens = count("output_tokens") ?: count("completion_tokens"),
            audioMillis = audioMillis,
        )
    }

    @Synchronized
    fun cancelBeforeDispatch() {
        if (finished) return
        ledger.finish(ledgerId, id, null, null, null, null, true)
        finished = true
    }

    override fun close() = settle()
}

// A retry is a new financial decision. Keep retries visible to the reservation layer.
internal fun OkHttpClient.liveRequestBuilder() = newBuilder()
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .followSslRedirects(false)
    .addInterceptor { chain ->
        val request = chain.request()
        val body = request.body ?: return@addInterceptor chain.proceed(request)
        // OkHttp can replay a 503 with Retry-After: 0 even with connection retries off.
        val once = object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
        chain.proceed(request.newBuilder().method(request.method, once).build())
    }
