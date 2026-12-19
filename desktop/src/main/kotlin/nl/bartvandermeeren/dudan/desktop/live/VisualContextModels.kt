package nl.bartvandermeeren.dudan.desktop.live

// Live compares streamed frames with planning and post-confirmation captures.
// Different sampling grids and JPEG quantization can make unchanged text look edited.
internal const val LIVE_FRAME_WIDTH = 960
internal const val LIVE_FRAME_QUALITY = 78

/**
 * Tuning and safety caps for [LiveVisualObserver].
 * Defaults keep capture local, opt-in, low-overhead (up to 12.5 Hz local DXGI change check instead of
 * 1 Hz polling), and strictly memory-bounded.
 */
data class VisualObserverConfig(
    val streamMaxWidth: Int = 960,
    val streamQuality: Int = 68,
    val streamIntervalMs: Long = 80L,
    val ringSeconds: Long = 300L,
    val snapshotMaxWidth: Int = LIVE_FRAME_WIDTH,
    val snapshotQuality: Int = LIVE_FRAME_QUALITY,
    val decisionMaxAgeMs: Long = 150L,
    val actionMaxAgeMs: Long = 250L,
    val gapThresholdMs: Long = 1_600L,
    val heartbeatIntervalMs: Long = 1_000L,
    val retentionMs: Long = 300_000L,
    val maxTimelineEntries: Int = 240,
    val maxChangeEvents: Int = 64,
    val maxGaps: Int = 32,
    val maxFrameBytes: Int = 2_000_000,
    val maxLocalRecallImages: Int = 192,
    val maxLocalRecallBytes: Int = 24 * 1024 * 1024,
    val recallRepeatMinIntervalMs: Long = 800L,
    val recallChangeMinIntervalMs: Long = 0L,
    val captureInitialSnapshot: Boolean = false,
) {
    init {
        require(streamMaxWidth > 0) { "streamMaxWidth must be positive" }
        require(streamQuality in 1..100) { "streamQuality must be in 1..100" }
        require(streamIntervalMs > 0L) { "streamIntervalMs must be positive" }
        require(ringSeconds > 0L) { "ringSeconds must be positive" }
        require(snapshotMaxWidth > 0) { "snapshotMaxWidth must be positive" }
        require(snapshotQuality in 1..100) { "snapshotQuality must be in 1..100" }
        require(decisionMaxAgeMs >= 0L) { "decisionMaxAgeMs must be non-negative" }
        require(actionMaxAgeMs >= 0L) { "actionMaxAgeMs must be non-negative" }
        require(gapThresholdMs > 0L) { "gapThresholdMs must be positive" }
        require(heartbeatIntervalMs >= 0L) { "heartbeatIntervalMs must be non-negative" }
        require(retentionMs > 0L) { "retentionMs must be positive" }
        require(maxTimelineEntries > 0) { "maxTimelineEntries must be positive" }
        require(maxChangeEvents > 0) { "maxChangeEvents must be positive" }
        require(maxGaps > 0) { "maxGaps must be positive" }
        require(maxFrameBytes > 0) { "maxFrameBytes must be positive" }
        require(maxLocalRecallImages > 0) { "maxLocalRecallImages must be positive" }
        require(maxLocalRecallBytes > 0) { "maxLocalRecallBytes must be positive" }
        require(recallRepeatMinIntervalMs >= 0L) { "recallRepeatMinIntervalMs must be non-negative" }
        require(recallChangeMinIntervalMs >= 0L) { "recallChangeMinIntervalMs must be non-negative" }
    }
}

enum class ObservationSource {
    StreamEvent,
    TargetedSnapshot,
    NativeRing,
    ExternalPush,
    Recall,
}

enum class VisualChangeKind {
    Initial,
    PixelsChanged,
    ActiveWindowChanged,
    MonitorChanged,
    WindowMovedMonitor,
    GapDetected,
    GapRecovered,
}

sealed interface VisualFreshnessPolicy {
    /**
     * Reuse the newest stream observation when it is within [maxAgeMs] old (or confirmed unchanged
     * while the change stream is healthy); otherwise trigger a targeted fresh snapshot.
     */
    data class PreferFreshStream(
        val maxAgeMs: Long = 150L,
        val allowConfirmedUnchanged: Boolean = true,
    ) : VisualFreshnessPolicy

    /** Always capture a targeted fresh snapshot from [LiveHelper]. */
    data object RequireSnapshot : VisualFreshnessPolicy

    /** Read only local observed state with zero helper RPCs. */
    data object CachedOnly : VisualFreshnessPolicy
}

/**
 * Lightweight, timestamped visual observation metadata.
 * Never carries raw image bytes so history stays compact; recalled historical observations always
 * set [actionable] to `false` so they cannot authorize desktop input.
 */
data class VisualObservation(
    val observationId: Long,
    val frameId: Long,
    val sessionGen: Long,
    val actionEpoch: Long,
    val observedAtMs: Long,
    val helperTsMs: Long,
    val captureMs: Long,
    val monitorIndex: Int,
    val originX: Int,
    val originY: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val activeWindow: String,
    val activeProcess: String,
    val cursorX: Int,
    val cursorY: Int,
    val hash: String,
    val backend: String,
    val source: ObservationSource,
    val actionable: Boolean,
    val windows: List<HelperWindow>? = null,
    val monitors: List<HelperMonitor>? = null,
    val foregroundHwnd: Long = 0L,
    val deliveryMs: Long = 0L,
    val tileHashes: List<Long> = emptyList(),
) {
    /** Elapsed monotonic milliseconds since this observation was recorded locally. */
    fun ageMs(nowMs: Long): Long = (nowMs - observedAtMs).coerceAtLeast(0L)

    /** Age at a planning read. Delivery still counts, encoding before completion does not. */
    fun completionAgeMs(nowMs: Long): Long = ageMs(nowMs) + deliveryMs

    /** End-to-end visual age including helper capture time. */
    fun totalVisualAgeMs(nowMs: Long): Long = ageMs(nowMs) + captureMs.coerceAtLeast(0L) + deliveryMs
}

/** An image to ask the helper about. It conveys no input authority. */
internal data class PlanningCandidate(
    val frame: HelperFrame,
    val epoch: Long,
    val requestedAtMs: Long,
)

data class VisualChangeEvent(
    val tsMs: Long,
    val kind: VisualChangeKind,
    val monitorIndex: Int,
    val activeWindow: String,
    val activeProcess: String,
    val frameId: Long? = null,
    val hash: String = "",
    val detail: String = "",
    val regions: List<HelperRect> = emptyList(),
)

data class VisualGap(
    val startMs: Long,
    val endMs: Long,
    val reason: String,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

data class VisualTimingMetrics(
    val captureMs: Long = 0L,
    val sourceAgeMs: Long = 0L,
    val fetchMs: Long = 0L,
    val usedCachedStreamFrame: Boolean = false,
)

/**
 * Visual context snapshot returned to decision gates, contextual Q&A, or planners.
 * Image data ([helperFrame], [recalledFrame], [imageJpeg]) is omitted unless explicitly requested.
 */
data class DecisionVisualContext(
    val observing: Boolean,
    val observation: VisualObservation?,
    val helperFrame: HelperFrame? = null,
    val recalledFrame: RecalledFrame? = null,
    val changedSinceLastShared: Boolean = false,
    val confirmedUnchanged: Boolean = false,
    val recentChanges: List<VisualChangeEvent> = emptyList(),
    val gaps: List<VisualGap> = emptyList(),
    val timing: VisualTimingMetrics = VisualTimingMetrics(),
    val promptSummary: String = "",
) {
    val imageJpeg: ByteArray? get() = recalledFrame?.jpeg
}

enum class MissingRecallReason {
    NoConsent,
    NotObserving,
    OutOfRange,
    CaptureGap,
    EvictedOrUnavailable,
}

sealed interface VisualRecallResult {
    data class Found(
        val frame: RecalledFrame,
        val observation: VisualObservation?,
        val requestedAtMs: Long,
        val deltaMs: Long,
        val region: HelperRect? = null,
    ) : VisualRecallResult

    data class Missing(
        val requestedAtMs: Long,
        val reason: MissingRecallReason,
        val gap: VisualGap? = null,
        val message: String,
    ) : VisualRecallResult
}

sealed interface VisualComparison {
    data class Missing(val reason: MissingRecallReason) : VisualComparison
    data class Compared(
        val before: VisualObservation,
        val after: VisualObservation,
        val pixelsChanged: Boolean,
        val regions: List<HelperRect>,
        val hasGap: Boolean,
    ) : VisualComparison
}

enum class StaleVisualReason {
    NoConsent,
    NotObserving,
    SessionMismatch,
    HistoricalRecallNotActionable,
    InterruptedByControlChange,
    TooOld,
    GapDetected,
    MonitorChanged,
    WindowChanged,
    ScreenChanged,
}

sealed interface ActionVisualValidation {
    data class Valid(val ageMs: Long, val totalVisualAgeMs: Long) : ActionVisualValidation
    data class Stale(val reason: StaleVisualReason, val detail: String) : ActionVisualValidation
}

data class VisualObserverState(
    val observing: Boolean = false,
    val hasConsent: Boolean = false,
    val streamActive: Boolean = false,
    val sessionGen: Long = 0L,
    val actionEpoch: Long = 0L,
    val latestObservation: VisualObservation? = null,
    val lastConfirmedAtMs: Long? = null,
    val openGapSinceMs: Long? = null,
    val knownMonitors: List<HelperMonitor> = emptyList(),
    val framesObserved: Long = 0L,
    val targetedSnapshots: Long = 0L,
    val gapsRecorded: Int = 0,
    val lastSharedFrameId: Long? = null,
    val lastSharedHash: String? = null,
)
