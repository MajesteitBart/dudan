package nl.bartvandermeeren.dudan.desktop.live

import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Guardrails against runaway token usage and turn-by-turn context re-billing in long-running
 * always-on and Live sessions.
 */
data class LiveSessionBudgetConfig(
    /** Compress rolling context once active context hits this size. */
    val compressionTriggerTokens: Int = 24_000,
    /** Target window size retained after compression. */
    val compressionTargetTokens: Int = 8_000,
    /** Rotate/reset long sessions after this cumulative token volume, carrying forward only a compact summary. */
    val maxSessionCumulativeTokens: Long = 60_000L,
    /** Maximum uninterrupted session age before forcing a clean context reset (ms). */
    val maxSessionAgeMs: Long = 10 * 60_000L,
    /** Close idle streaming WebSockets after this silence period while zero-cost local VAD stays awake. */
    val idleDisconnectMs: Long = 3 * 60_000L,
    /** Soft warning threshold for a single session (USD). */
    val softWarningUsd: Double = 0.50,
    /** Hard auto-pause cap for a single session (USD) so an open mic can never burn runaway spend. */
    val hardCapUsd: Double = 1.50,
    /** Maximum verbatim recent tasks kept before folding older turns into the compressed summary. */
    val maxRecentTasks: Int = 6,
)

enum class BudgetAlertLevel {
    Normal,
    SoftWarning,
    HardCapReached,
}

data class LiveSessionUsageSnapshot(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val activeContextTokens: Int = 0,
    val audioSeconds: Double = 0.0,
    val imageFrames: Int = 0,
    val turns: Int = 0,
    val compressionCount: Int = 0,
    val sessionResetCount: Int = 0,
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
        return buildString {
            append("$tok tokens (~$usd)")
            if (compressionCount > 0) append(" · $compressionCount compressed")
            if (sessionResetCount > 0) append(" · $sessionResetCount resets")
        }
    }
}

/**
 * Tracks real and estimated token consumption across the Live stack (`gpt-6.1-terra` / `gpt-6.3-astra`
 * planner turns, `gpt-6-luna` Decisions API calls, and `gpt-live-transcribe` / PTT speech audio),
 * maintains a strictly bounded rolling context across consecutive Live turns, and triggers periodic
 * compression and session resets.
 */
class LiveTokenBudget(
    val config: LiveSessionBudgetConfig = LiveSessionBudgetConfig(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var sessionStartedMs: Long = clockMs()
    private var lastActivityMs: Long = sessionStartedMs

    private var sessionInputTokens: Long = 0L
    private var sessionCachedInputTokens: Long = 0L
    private var sessionOutputTokens: Long = 0L
    private var cumulativeSinceResetTokens: Long = 0L
    private var activeContextTokens: Int = 0
    private var audioSeconds: Double = 0.0
    private var imageFrames: Int = 0
    private var turns: Int = 0
    private var decisionCalls: Int = 0
    private var decisionTotalLatencyMs: Long = 0L
    private var compressionCount: Int = 0
    private var sessionResetCount: Int = 0
    private var estimatedCostUsd: Double = 0.0

    private val recentTasks = ArrayDeque<String>()
    private var compressedSummary: String = ""

    /**
     * Records a completed planner turn (OpenAI Responses or fallback) using real API usage when
     * provided, or conservative token estimates otherwise, and applies compression/reset rules.
     *
     * Returns `true` if a clean session reset was triggered (caller should close/rotate sockets).
     */
    fun recordPlannerTurn(
        distilledTask: String,
        actualInputTokens: Long? = null,
        actualOutputTokens: Long? = null,
        framesSent: Int = 1,
        audioSecs: Double = 0.0,
        isGeminiLive: Boolean = false,
        cachedInputTokens: Long = 0L,
        model: String = LivePrefs.DEFAULT_PLANNER_MODEL,
    ): Boolean = synchronized(lock) {
        val now = clockMs()
        lastActivityMs = now
        turns++
        imageFrames += framesSent.coerceAtLeast(0)
        audioSeconds += audioSecs.coerceAtLeast(0.0)

        val inTok = actualInputTokens?.takeIf { it > 0 } ?: (
            framesSent.coerceAtLeast(0) * TOKENS_PER_FRAME +
                (audioSecs.coerceAtLeast(0.0) * TOKENS_PER_AUDIO_SEC).toLong() +
                activeContextTokens.toLong() +
                350L
            )
        val cachedTok = cachedInputTokens.coerceIn(0L, inTok)
        val outTok = actualOutputTokens?.takeIf { it > 0 } ?: 64L

        sessionInputTokens += inTok
        sessionCachedInputTokens += cachedTok
        sessionOutputTokens += outTok
        cumulativeSinceResetTokens += inTok + outTok
        activeContextTokens = (activeContextTokens + (framesSent * TOKENS_PER_FRAME).toInt() +
            (audioSecs * TOKENS_PER_AUDIO_SEC).toInt() + outTok.toInt() + 120)

        estimatedCostUsd += estimateTurnCostUsd(
            inputTokens = inTok,
            outputTokens = outTok,
            framesSent = framesSent,
            audioSecs = audioSecs,
            isGeminiLive = isGeminiLive,
            cachedInputTokens = cachedTok,
            model = model,
        )

        val cleanTask = distilledTask.trim()
        if (cleanTask.isNotEmpty()) {
            recentTasks.addLast(cleanTask)
        }

        // 1. Periodic context compression when active window crosses trigger threshold or task queue grows.
        if (activeContextTokens >= config.compressionTriggerTokens || recentTasks.size > config.maxRecentTasks) {
            compressLocked()
        }

        // 2. Full session reset on cumulative token threshold or max continuous session age.
        val ageExceeded = (now - sessionStartedMs) >= config.maxSessionAgeMs && turns >= 2
        val volumeExceeded = cumulativeSinceResetTokens >= config.maxSessionCumulativeTokens
        if (ageExceeded || volumeExceeded) {
            rotateSessionLocked(now)
            return@synchronized true
        }
        false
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
        cumulativeSinceResetTokens += inTok + outTok
        estimatedCostUsd += (inTok / 1_000_000.0) * LUNA_INPUT_USD_PER_M +
            (outTok / 1_000_000.0) * LUNA_OUTPUT_USD_PER_M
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
    ): Boolean {
        val outTok = (outputAudioSecs.coerceAtLeast(0.0) * TOKENS_PER_AUDIO_SEC).toLong() + 48L
        return recordPlannerTurn(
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
        buildString {
            if (compressedSummary.isNotBlank()) {
                append("Earlier: ").append(compressedSummary)
            }
            if (recentTasks.isNotEmpty()) {
                if (isNotEmpty()) append(" | ")
                append("Recent: ").append(recentTasks.takeLast(4).joinToString(" -> "))
            }
        }.take(260)
    }

    fun shouldDisconnectIdle(): Boolean = synchronized(lock) {
        turns > 0 && (clockMs() - lastActivityMs) >= config.idleDisconnectMs
    }

    fun snapshot(): LiveSessionUsageSnapshot = synchronized(lock) {
        val alert = when {
            estimatedCostUsd >= config.hardCapUsd -> BudgetAlertLevel.HardCapReached
            estimatedCostUsd >= config.softWarningUsd -> BudgetAlertLevel.SoftWarning
            else -> BudgetAlertLevel.Normal
        }
        LiveSessionUsageSnapshot(
            inputTokens = sessionInputTokens,
            outputTokens = sessionOutputTokens,
            activeContextTokens = activeContextTokens,
            audioSeconds = audioSeconds,
            imageFrames = imageFrames,
            turns = turns,
            compressionCount = compressionCount,
            sessionResetCount = sessionResetCount,
            estimatedCostUsd = estimatedCostUsd,
            alertLevel = alert,
            cachedInputTokens = sessionCachedInputTokens,
            decisionCalls = decisionCalls,
            decisionTotalLatencyMs = decisionTotalLatencyMs,
        )
    }

    /** Manual or hard reset clearing all counters and rolling memory. */
    fun resetAll() = synchronized(lock) {
        val now = clockMs()
        sessionStartedMs = now
        lastActivityMs = now
        sessionInputTokens = 0L
        sessionCachedInputTokens = 0L
        sessionOutputTokens = 0L
        cumulativeSinceResetTokens = 0L
        activeContextTokens = 0
        audioSeconds = 0.0
        imageFrames = 0
        turns = 0
        decisionCalls = 0
        decisionTotalLatencyMs = 0L
        compressionCount = 0
        sessionResetCount = 0
        estimatedCostUsd = 0.0
        recentTasks.clear()
        compressedSummary = ""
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

    private fun compressLocked() {
        val folded = mutableListOf<String>()
        if (compressedSummary.isNotBlank()) folded.add(compressedSummary)
        while (recentTasks.size > 2) {
            folded.add(recentTasks.removeFirst())
        }
        compressedSummary = folded.joinToString("; ").takeLast(180)
        activeContextTokens = activeContextTokens.coerceAtMost(config.compressionTargetTokens)
        compressionCount++
    }

    private fun rotateSessionLocked(nowMs: Long) {
        compressLocked()
        sessionStartedMs = nowMs
        cumulativeSinceResetTokens = 0L
        activeContextTokens = 160 // compact summary seed only
        sessionResetCount++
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
