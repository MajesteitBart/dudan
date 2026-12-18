package nl.bartvandermeeren.dudan.desktop.live

import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class LiveSessionBudgetConfig(
    /** Sliding window parameters for the legacy Gemini setup payload. */
    val compressionTriggerTokens: Int = 24_000,
    /** Target window size retained after compression. */
    val compressionTargetTokens: Int = 8_000,
    /** Close idle streaming WebSockets after this silence period while zero-cost local VAD stays awake. */
    val idleDisconnectMs: Long = 3 * 60_000L,
    /** Soft warning threshold for a single session (USD). */
    val softWarningUsd: Double = 0.50,
)

enum class BudgetAlertLevel {
    Normal,
    SoftWarning,
}

data class LiveSessionUsageSnapshot(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val audioSeconds: Double = 0.0,
    val imageFrames: Int = 0,
    val turns: Int = 0,
    val estimatedCostUsd: Double = 0.0,
    val alertLevel: BudgetAlertLevel = BudgetAlertLevel.Normal,
    val cachedInputTokens: Long = 0L,
    val decisionCalls: Int = 0,
    val decisionTotalLatencyMs: Long = 0L,
) {
    val totalTokens: Long get() = inputTokens + outputTokens

    fun compactSummary(): String {
        val tok = when {
            totalTokens >= 1_000_000 -> String.format(Locale.US, "%.1fM", totalTokens / 1_000_000.0)
            totalTokens >= 1_000 -> String.format(Locale.US, "%.1fk", totalTokens / 1_000.0)
            else -> totalTokens.toString()
        }
        val usd = String.format(Locale.US, "$%.2f", estimatedCostUsd)
        return "$tok tokens (~$usd)"
    }
}

/** Session usage is cumulative. Each planner request builds its own bounded context. */
class LiveTokenBudget(
    val config: LiveSessionBudgetConfig = LiveSessionBudgetConfig(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    internal val egress = EgressGate(clockMs)
    private val lock = Any()
    private var lastActivityMs: Long = clockMs()

    private var sessionInputTokens: Long = 0L
    private var sessionCachedInputTokens: Long = 0L
    private var sessionOutputTokens: Long = 0L
    private var audioSeconds: Double = 0.0
    private var imageFrames: Int = 0
    private var turns: Int = 0
    private var decisionCalls: Int = 0
    private var decisionTotalLatencyMs: Long = 0L
    private var estimatedCostUsd: Double = 0.0

    private val recentTasks = ArrayDeque<String>()

    /** Record usage per call. Only the first call of a task supplies a title. */
    fun recordPlannerTurn(
        distilledTask: String,
        actualInputTokens: Long? = null,
        actualOutputTokens: Long? = null,
        framesSent: Int = 1,
        audioSecs: Double = 0.0,
        isGeminiLive: Boolean = false,
        cachedInputTokens: Long = 0L,
        model: String = LivePrefs.DEFAULT_PLANNER_MODEL,
    ) = synchronized(lock) {
        val now = clockMs()
        lastActivityMs = now
        turns++
        imageFrames += framesSent.coerceAtLeast(0)
        audioSeconds += audioSecs.coerceAtLeast(0.0)

        val inTok = actualInputTokens?.takeIf { it > 0 } ?: (
            framesSent.coerceAtLeast(0) * TOKENS_PER_FRAME +
                (audioSecs.coerceAtLeast(0.0) * TOKENS_PER_AUDIO_SEC).toLong() +
                350L
            )
        val cachedTok = cachedInputTokens.coerceIn(0L, inTok)
        val outTok = actualOutputTokens?.takeIf { it > 0 } ?: 64L

        sessionInputTokens += inTok
        sessionCachedInputTokens += cachedTok
        sessionOutputTokens += outTok
        val cost = estimateTurnCostUsd(
            inputTokens = inTok,
            outputTokens = outTok,
            framesSent = framesSent,
            audioSecs = audioSecs,
            isGeminiLive = isGeminiLive,
            cachedInputTokens = cachedTok,
            model = model,
        )

        estimatedCostUsd += cost
        LiveTrace.current()?.event("usage.planner", "model" to model, "inputTokens" to inTok,
            "outputTokens" to outTok, "cachedTokens" to cachedTok, "images" to framesSent,
            "estimatedUsd" to cost, "providerInput" to actualInputTokens, "providerOutput" to actualOutputTokens)
        val title = distilledTask.trim().take(60)
        if (title.isNotEmpty() && recentTasks.lastOrNull() != title) {
            recentTasks.addLast(title)
            while (recentTasks.size > 4) recentTasks.removeFirst()
        }
    }

    /** Records a `gpt-6-luna` Decisions API call (routing, risk classification, or steering probe). */
    fun recordDecisionCall(
        inputTokens: Long,
        latencyMs: Long = 0L,
        outputTokens: Long = 16L,
    ) = synchronized(lock) {
        val inTok = inputTokens.coerceAtLeast(0L)
        val outTok = outputTokens.coerceAtLeast(0L)
        decisionCalls++
        decisionTotalLatencyMs += latencyMs.coerceAtLeast(0L)
        sessionInputTokens += inTok
        sessionOutputTokens += outTok
        val cost = (inTok / 1_000_000.0) * LUNA_INPUT_USD_PER_M +
            (outTok / 1_000_000.0) * LUNA_OUTPUT_USD_PER_M
        estimatedCostUsd += cost
        LiveTrace.current()?.event("usage.decision", "estimatedInputTokens" to inTok,
            "estimatedOutputTokens" to outTok, "estimatedUsd" to cost, "latencyMs" to latencyMs)
        lastActivityMs = clockMs()
    }

    /** Records continuous `gpt-live-transcribe` realtime audio streaming seconds. */
    fun recordRealtimeAudioSeconds(seconds: Double) = synchronized(lock) {
        val secs = seconds.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
        if (secs <= 0.0) return@synchronized
        audioSeconds += secs
        estimatedCostUsd += secs * REALTIME_AUDIO_USD_PER_SEC
        lastActivityMs = clockMs()
    }

    /** Records an STT audio clip so Always-on / PTT speech cost is also visible in the session meter. */
    fun recordSttAudio(durationMs: Long) = synchronized(lock) {
        val secs = (durationMs.coerceAtLeast(0L)) / 1000.0
        audioSeconds += secs
        // OpenAI gpt-4o-mini-transcribe ~$0.003/min ($0.00005/sec).
        estimatedCostUsd += secs * STT_CLIP_USD_PER_SEC
        lastActivityMs = clockMs()
    }

    /** Legacy Gemini Live burst helper retained for existing budget tests. */
    fun recordGeminiLiveBurst(
        distilledTask: String,
        audioSecs: Double,
        changedFrames: Int,
        outputAudioSecs: Double = 0.0,
    ) {
        val outTok = (outputAudioSecs.coerceAtLeast(0.0) * TOKENS_PER_AUDIO_SEC).toLong() + 48L
        recordPlannerTurn(
            distilledTask = distilledTask,
            actualInputTokens = null,
            actualOutputTokens = outTok,
            framesSent = changedFrames,
            audioSecs = audioSecs,
            isGeminiLive = true,
        )
    }

    /** Returns a compact, strictly bounded rolling context snippet for the planner prompt. */
    fun boundedContextSummary(): String = synchronized(lock) {
        if (recentTasks.isEmpty()) "" else recentTasks.joinToString(" -> ", prefix = "Recent: ")
    }

    fun shouldDisconnectIdle(): Boolean = synchronized(lock) {
        turns > 0 && (clockMs() - lastActivityMs) >= config.idleDisconnectMs
    }

    fun snapshot(): LiveSessionUsageSnapshot = synchronized(lock) {
        val alert = when {
            estimatedCostUsd >= config.softWarningUsd -> BudgetAlertLevel.SoftWarning
            else -> BudgetAlertLevel.Normal
        }
        LiveSessionUsageSnapshot(
            inputTokens = sessionInputTokens,
            outputTokens = sessionOutputTokens,
            audioSeconds = audioSeconds,
            imageFrames = imageFrames,
            turns = turns,
            estimatedCostUsd = estimatedCostUsd,
            alertLevel = alert,
            cachedInputTokens = sessionCachedInputTokens,
            decisionCalls = decisionCalls,
            decisionTotalLatencyMs = decisionTotalLatencyMs,
        )
    }

    /** Manual reset clearing all counters and rolling memory. */
    fun resetAll() = synchronized(lock) {
        val now = clockMs()
        lastActivityMs = now
        sessionInputTokens = 0L
        sessionCachedInputTokens = 0L
        sessionOutputTokens = 0L
        audioSeconds = 0.0
        imageFrames = 0
        turns = 0
        decisionCalls = 0
        decisionTotalLatencyMs = 0L
        estimatedCostUsd = 0.0
        recentTasks.clear()
        egress.reset()
    }

    /** Legacy Gemini Live setup payload helper retained for existing budget tests. */
    fun geminiLiveSetupExtensions(): JsonObject = buildJsonObject {
        put("contextWindowCompression", buildJsonObject {
            put("triggerTokens", config.compressionTriggerTokens.toString())
            put("slidingWindow", buildJsonObject {
                put("targetTokens", config.compressionTargetTokens.toString())
            })
        })
        put("sessionResumption", buildJsonObject {})
    }

    companion object {
        const val TOKENS_PER_FRAME = 258L
        const val TOKENS_PER_AUDIO_SEC = 25.0

        // gpt-6.1-terra: $1.00 / 1M uncached input, $0.05 / 1M cached input, $5.00 / 1M output.
        const val TERRA_INPUT_USD_PER_M = 1.00
        const val TERRA_CACHED_INPUT_USD_PER_M = 0.05
        const val TERRA_OUTPUT_USD_PER_M = 5.00

        // gpt-6.3-astra: ~5x Terra ($5.00 / 1M uncached input, $0.50 / 1M cached input, $25.00 / 1M output).
        const val ASTRA_INPUT_USD_PER_M = 5.00
        const val ASTRA_CACHED_INPUT_USD_PER_M = 0.50
        const val ASTRA_OUTPUT_USD_PER_M = 25.00

        // gpt-6-luna Decisions API classifier rates.
        const val LUNA_INPUT_USD_PER_M = 0.10
        const val LUNA_OUTPUT_USD_PER_M = 0.40

        // gpt-live-transcribe realtime audio streaming (~$0.006/min = $0.0001/sec).
        const val REALTIME_AUDIO_USD_PER_SEC = 0.0001
        const val STT_CLIP_USD_PER_SEC = 0.00005

        internal fun estimateTurnCostUsd(
            inputTokens: Long,
            outputTokens: Long,
            framesSent: Int,
            audioSecs: Double,
            isGeminiLive: Boolean,
            cachedInputTokens: Long = 0L,
            model: String = LivePrefs.DEFAULT_PLANNER_MODEL,
        ): Double {
            if (isGeminiLive) {
                // Gemini Live paid-tier rates: Audio $3/$12 per 1M, Video $1/1M (~258 tok/frame), Text $0.75/$4.50 per 1M.
                val audioInTok = (audioSecs.coerceAtLeast(0.0) * TOKENS_PER_AUDIO_SEC).toLong()
                val frameTok = framesSent.coerceAtLeast(0) * TOKENS_PER_FRAME
                val textInTok = (inputTokens - audioInTok - frameTok).coerceAtLeast(0L)
                return (audioInTok / 1_000_000.0) * 3.0 +
                    (frameTok / 1_000_000.0) * 1.0 +
                    (textInTok / 1_000_000.0) * 0.75 +
                    (outputTokens / 1_000_000.0) * 4.50
            }
            val safeCached = cachedInputTokens.coerceIn(0L, inputTokens.coerceAtLeast(0L))
            val uncached = (inputTokens - safeCached).coerceAtLeast(0L)
            val isAstra = model.contains("astra", ignoreCase = true)
            val inRate = if (isAstra) ASTRA_INPUT_USD_PER_M else TERRA_INPUT_USD_PER_M
            val cachedRate = if (isAstra) ASTRA_CACHED_INPUT_USD_PER_M else TERRA_CACHED_INPUT_USD_PER_M
            val outRate = if (isAstra) ASTRA_OUTPUT_USD_PER_M else TERRA_OUTPUT_USD_PER_M
            return (uncached / 1_000_000.0) * inRate +
                (safeCached / 1_000_000.0) * cachedRate +
                (outputTokens.coerceAtLeast(0L) / 1_000_000.0) * outRate
        }
    }
}
