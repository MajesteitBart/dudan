package nl.bartvandermeeren.dudan.desktop.live

import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Local, opt-in Windows visual context observer and bounded recall coordinator for Dudan Live.
 *
 * Replaces 1 Hz periodic screen polling for decisions with:
 * - Event-driven ingestion of [LiveHelper.startStream] / [HelperEvent.FrameChanged] updates
 * - Targeted fresh [LiveHelper.snapshot] fallback when stale, on another monitor, or missing windows
 * - Lightweight [LiveHelper.cursorInfo] liveness checks that keep static-screen recall continuous
 *   without duplicating frames or uploading anything, while detecting window monitor moves and gaps
 * - Strict local bounds, explicit gap recording, outbound image deduplication, no stale input grants,
 *   and immediate wipe of local buffers and the bound [ScreenRecall] on stop, revocation, or close.
 *
 * Read-only by design: this class never invokes input or acting RPCs on [LiveHelper].
 *
 * Lifecycle notes:
 * - [close] is terminal (matching [OpenAiRealtimeSpeech]): once closed, no late [start] call can
 *   restart capture on this instance.
 * - [revokeConsent] stops and clears immediately and latches revocation until [grantConsent] is
 *   called again, preventing late [start] calls from restarting capture across consent revocation.
 * - [stop] / [stopNow] stops and clears a session while allowing a subsequent [start] on the same
 *   instance (pass `consentEpoch = grantConsent()` or `isConsentStillGranted` to also fence late
 *   starts across rapid stop/start toggles).
 * - Native stream stop clears the helper ring. The session high-water mark also fences
 *   earlier frames returned by a helper that retained its ring.
 */
class LiveVisualObserver internal constructor(
    private val helper: LiveHelper,
    private val scope: CoroutineScope,
    recall: ScreenRecall,
    private val config: VisualObserverConfig = VisualObserverConfig(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {

    constructor(
        helper: LiveHelper,
        scope: CoroutineScope,
        config: VisualObserverConfig = VisualObserverConfig(),
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    ) : this(
        helper = helper,
        scope = scope,
        recall = ScreenRecall(nowMs),
        config = config,
        nowMs = nowMs,
    )

    private class SharedImage(val bytes: ByteArray)

    private class LocalRecallEntry(
        val observation: VisualObservation,
        val image: SharedImage,
        var confirmedUntilMs: Long = observation.observedAtMs,
        var interruptedAtMs: Long? = null,
    ) {
        fun covers(timeMs: Long, toleranceMs: Long): Boolean {
            if (timeMs < observation.observedAtMs) return false
            if (interruptedAtMs != null && timeMs >= interruptedAtMs!!) return false
            return timeMs <= confirmedUntilMs + toleranceMs
        }
    }

    // Compose supplies Main.immediate. Keep its event loop free of base64 decoding,
    // pixel comparisons and recall copies. Non-UI scopes retain their own dispatcher.
    private val captureContext =
        if (scope.coroutineContext[ContinuationInterceptor] is MainCoroutineDispatcher) Dispatchers.Default
        else EmptyCoroutineContext

    private class PendingFrame(val frame: HelperFrame, val epoch: Long)
    private var pendingFrame: PendingFrame? = null
    private val lock = Any()
    private val streamMutex = Mutex()
    private var recall: ScreenRecall = recall.apply { limitTo(config) }
    private data class Look(val id: Long, val atMs: Long)
    private var lastLook: Look? = null

    private val _state = MutableStateFlow(VisualObserverState())
    val state: StateFlow<VisualObserverState> = _state.asStateFlow()

    val isObserving: Boolean get() = synchronized(lock) { isActivelyConsentedLocked() }
    val hasConsent: Boolean get() = synchronized(lock) { consented && !revoked && !closed && consentPredicate() }
    val isClosed: Boolean get() = synchronized(lock) { closed }
    val consentEpoch: Long get() = synchronized(lock) { currentConsentEpoch }

    private var closed: Boolean = false
    private var revoked: Boolean = false
    private var observing: Boolean = false
    private var consented: Boolean = false
    private var streamActive: Boolean = false
    private var sessionGen: Long = 0L
    private var currentConsentEpoch: Long = 0L
    private var actionEpoch: Long = 0L
    private var recheckEpoch: Long? = null
    private var nextObservationId: Long = 0L

    private var highestSeenFrameId: Long = 0L
    private var sessionBaselineFrameId: Long = 0L
    private var helperStreamStarted: Boolean = false
    private var consentPredicate: () -> Boolean = { true }

    private var collectorJob: Job? = null
    private var heartbeatJob: Job? = null

    private var latestObservation: VisualObservation? = null
    // Keep pre-input observations for explicit recall and pixel comparisons only.
    private var lastInputEpoch = 0L
    private var lastInputAtMs = Long.MIN_VALUE
    private val currentObservation get() = latestObservation?.takeIf { it.actionEpoch >= lastInputEpoch }
    private var latestHelperFrame: HelperFrame? = null
    private var latestImage: SharedImage? = null
    private var lastConfirmedAtMs: Long? = null
    private var lastRecallSampleMs: Long = Long.MIN_VALUE

    private var cursorDrifted = false
    private var latestCursorActiveWindow: String? = null
    private var latestCursorActiveMonitor: Int? = null
    private var latestCursorAtMs: Long = Long.MIN_VALUE
    private data class CursorSample(val value: HelperCursorInfo, val atMs: Long, val epoch: Long)
    private var lastProbe: CursorSample? = null

    private var openGapSinceMs: Long? = null
    private var openGapReason: String? = null

    private var knownMonitors: List<HelperMonitor> = emptyList()
    private var framesObserved: Long = 0L
    private var targetedSnapshots: Long = 0L
    private var lastSharedFrameId: Long? = null
    private var lastSharedHash: String? = null

    private val metadataTimeline = ArrayDeque<VisualObservation>()
    private val localSamples = ArrayDeque<LocalRecallEntry>()
    private var localRecallImages: Int = 0
    private var localRecallBytes: Int = 0
    private val changeEvents = ArrayDeque<VisualChangeEvent>()
    private val gaps = ArrayDeque<VisualGap>()

    /**
     * Explicitly grants (or re-grants after [revokeConsent]) screen consent and returns a monotonic
     * token that can be passed to [start] (`consentEpoch = token`) so a late [start] coroutine can
     * never restart capture across a later revocation, stop, or close.
     */
    fun grantConsent(): Long = synchronized(lock) {
        if (closed) return@synchronized -1L
        revoked = false
        currentConsentEpoch++
        publishStateLocked()
        currentConsentEpoch
    }

    /**
     * Binds a per-conversation [ScreenRecall]. If observation is currently active, it is stopped
     * and the previous conversation's buffers and recall are cleared first so context never bleeds
     * across conversations.
     */
    internal fun bindRecall(recall: ScreenRecall) {
        var prevCollector: Job? = null
        var prevHeartbeat: Job? = null
        var stopHelperStream = false
        synchronized(lock) {
            if (observing || streamActive) {
                prevCollector = collectorJob
                prevHeartbeat = heartbeatJob
                collectorJob = null
                heartbeatJob = null
                stopHelperStream = true
                sessionGen++
                currentConsentEpoch++
                actionEpoch++
                observing = false
                consented = false
                streamActive = false
                consentPredicate = { false }
                sessionBaselineFrameId = maxOf(sessionBaselineFrameId, highestSeenFrameId)
                clearLocked(clearRecall = true)
            } else {
                actionEpoch++
                clearLocked(clearRecall = false)
            }
            this.recall = recall.apply { limitTo(config) }
            publishStateLocked()
        }
        prevCollector?.cancel()
        prevHeartbeat?.cancel()
        if (stopHelperStream) {
            dispatchStopStreamLockedSafe()
        }
    }

    /**
     * Starts opt-in screen observation using [LiveHelper.startStream].
     *
     * Refuses to start (returning `false`) when:
     * - [consent] is `false` or [isConsentStillGranted] returns `false`
     * - this observer has been [close]d
     * - consent was revoked via [revokeConsent] and has not been re-granted via [grantConsent]
     * - [consentEpoch] does not match the current [LiveVisualObserver.consentEpoch]
     * - [LiveHelper.isRunning] is `false`
     */
    suspend fun start(
        consent: Boolean,
        targetMonitor: Int? = null,
        consentEpoch: Long? = null,
        isConsentStillGranted: () -> Boolean = { consent },
    ): Boolean {
        if (!consent || !isConsentStillGranted()) {
            stop()
            return false
        }
        if (!helper.isRunning) {
            return false
        }

        val myGen: Long
        val myConsentEpoch: Long
        val prevCollector: Job?
        val prevHeartbeat: Job?
        synchronized(lock) {
            if (closed || revoked) return false
            if (consentEpoch != null && consentEpoch != currentConsentEpoch) return false
            if (!isConsentStillGranted()) return false
            prevCollector = collectorJob
            prevHeartbeat = heartbeatJob
            collectorJob = null
            heartbeatJob = null
            sessionGen++
            myGen = sessionGen
            pendingFrame = null
            myConsentEpoch = currentConsentEpoch
            actionEpoch++
            consented = true
            observing = true
            streamActive = false
            consentPredicate = isConsentStillGranted
            openGapSinceMs = null
            openGapReason = null
            sessionBaselineFrameId = maxOf(sessionBaselineFrameId, highestSeenFrameId)
            publishStateLocked()
        }
        prevCollector?.cancel()
        prevHeartbeat?.cancel()

        // Fence native helper ring against any frames captured before this consented session.
        val ringHeadId = runCatching { helper.ringList(limit = 1).firstOrNull()?.frameId }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
        if (ringHeadId != null) {
            synchronized(lock) {
                if (sessionGen == myGen) {
                    sessionBaselineFrameId = maxOf(sessionBaselineFrameId, ringHeadId)
                }
            }
        }

        // Subscribe synchronously with UNDISPATCHED so the initial FrameChanged event is never missed.
        val collector = scope.launch(captureContext, start = CoroutineStart.UNDISPATCHED) {
            // Only images can be superseded. Never conflate takeover or disconnect events.
            val frames = Channel<PendingFrame>(Channel.CONFLATED)
            launch {
                for (pending in frames) {
                    ingestFrameInternal(
                        frame = pending.frame,
                        source = ObservationSource.StreamEvent,
                        expectedSessionGen = myGen,
                        countAsTargeted = false,
                        expectedActionEpoch = pending.epoch,
                        pending = pending,
                    )
                }
            }
            try {
                helper.events.collect { event ->
                    if (event is HelperEvent.FrameChanged) {
                        synchronized(lock) {
                            if (sessionGen != myGen || !isActivelyConsentedLocked()) return@synchronized
                            val id = event.frame.frameId
                            val lastId = latestObservation?.takeIf { it.sessionGen == myGen }?.frameId ?: 0L
                            if (id > 0L && id <= maxOf(lastId, pendingFrame?.frame?.frameId ?: 0L)) {
                                return@synchronized
                            }
                            val next = PendingFrame(event.frame, actionEpoch)
                            pendingFrame = next
                            frames.trySend(next)
                        }
                    } else {
                        onHelperEvent(event, myGen)
                    }
                }
            } finally {
                frames.cancel()
            }
        }
        val registered = synchronized(lock) {
            if (!isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) {
                false
            } else {
                collectorJob = collector
                true
            }
        }
        if (!registered) {
            collector.cancel()
            return false
        }

        // Serialize stream start/stop so a concurrent close/revoke/stop can never be outrun by startStream().
        val streamStarted = streamMutex.withLock {
            val allowedBeforeStart = synchronized(lock) {
                isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted) && helper.isRunning
            }
            if (!allowedBeforeStart) {
                return@withLock false
            }

            val startRes = runCatching {
                helper.startStream(
                    maxWidth = config.streamMaxWidth,
                    quality = config.streamQuality,
                    intervalMs = config.streamIntervalMs,
                    ringSeconds = minOf(config.ringSeconds, (config.retentionMs / 1_000).coerceAtLeast(1)),
                )
            }
            if (startRes.isFailure) {
                val err = startRes.exceptionOrNull()
                if (err is CancellationException) {
                    synchronized(lock) {
                        if (sessionGen == myGen) {
                            if (collectorJob === collector) collectorJob = null
                            observing = false
                            consented = false
                            streamActive = false
                            publishStateLocked()
                        }
                    }
                    collector.cancel()
                    throw err
                }
                synchronized(lock) {
                    if (sessionGen == myGen) {
                        if (collectorJob === collector) collectorJob = null
                        observing = false
                        consented = false
                        streamActive = false
                        recordGapLocked(nowMs(), "start_stream_failed")
                        publishStateLocked()
                    }
                }
                collector.cancel()
                return@withLock false
            }

            val allowedAfterStart = synchronized(lock) {
                helperStreamStarted = true
                if (!isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) {
                    false
                } else {
                    streamActive = true
                    publishStateLocked()
                    true
                }
            }
            if (!allowedAfterStart) {
                collector.cancel()
                if (helper.isRunning) {
                    runCatching { helper.stopStream() }
                }
                synchronized(lock) { helperStreamStarted = false }
                return@withLock false
            }
            true
        }

        if (!streamStarted) {
            collector.cancel()
            return false
        }

        if (config.captureInitialSnapshot) {
            val stillAllowed = synchronized(lock) {
                isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)
            }
            if (stillAllowed) {
                captureTargetedSnapshot(
                    monitor = targetMonitor,
                    includeWindows = false,
                    maxWidth = config.streamMaxWidth,
                    quality = config.streamQuality,
                )
            }
        }

        if (config.heartbeatIntervalMs > 0L) {
            val hb = scope.launch(captureContext) { runHeartbeatLoop(myGen, myConsentEpoch, isConsentStillGranted) }
            synchronized(lock) {
                if (isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) {
                    heartbeatJob = hb
                } else {
                    hb.cancel()
                }
            }
        }
        return synchronized(lock) {
            isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted) && streamActive
        }
    }

    /**
     * Stops screen observation, stops [LiveHelper] streaming, invalidates prior observations for
     * input, bumps [consentEpoch], and clears local buffers + bound [ScreenRecall].
     * Unlike [close], the instance may be started again later once consent is active.
     */
    suspend fun stop() {
        val teardown = beginTeardown(
            markClosed = false,
            markRevoked = false,
        )
        teardown.prevCollector?.cancel()
        teardown.prevHeartbeat?.cancel()
        if (teardown.shouldStopStream) {
            stopStreamSerialized()
        }
    }

    /** Non-suspending reusable stop+clear (use [close] for terminal teardown). */
    fun stopNow() {
        val teardown = beginTeardown(
            markClosed = false,
            markRevoked = false,
        )
        teardown.prevCollector?.cancel()
        teardown.prevHeartbeat?.cancel()
        if (teardown.shouldStopStream) {
            dispatchStopStreamLockedSafe()
        }
    }

    /**
     * Revokes screen consent immediately, stops streaming, clears all local visual buffers and the
     * bound [ScreenRecall], and latches revocation so no late [start] call can restart capture
     * until [grantConsent] is explicitly called again.
     */
    suspend fun revokeConsent() {
        val teardown = beginTeardown(
            markClosed = false,
            markRevoked = true,
        )
        teardown.prevCollector?.cancel()
        teardown.prevHeartbeat?.cancel()
        if (teardown.shouldStopStream) {
            stopStreamSerialized()
        }
    }

    /** Clears local buffers, gaps, dedup markers and the bound [ScreenRecall]. */
    fun clear() {
        synchronized(lock) {
            actionEpoch++
            sessionBaselineFrameId = maxOf(sessionBaselineFrameId, highestSeenFrameId)
            clearLocked(clearRecall = true)
            publishStateLocked()
        }
    }

    /**
     * Terminal, non-suspending teardown for synchronous lifecycle paths (such as service shutdown
     * or ending a live session).
     *
     * Immediately marks this observer closed (preventing any late [start] from restarting capture),
     * invalidates all action grants, wipes local buffers + the bound [ScreenRecall], and dispatches
     * a serialized [LiveHelper.stopStream] call.
     */
    override fun close() {
        val teardown = beginTeardown(
            markClosed = true,
            markRevoked = true,
        )
        teardown.prevCollector?.cancel()
        teardown.prevHeartbeat?.cancel()
        if (teardown.shouldStopStream) {
            dispatchStopStreamLockedSafe()
        }
    }

    /** Returns the newest local observation in O(1) without calling [LiveHelper]. */
    fun latestObservation(): VisualObservation? = synchronized(lock) {
        if (!isActivelyConsentedLocked()) null else currentObservation
    }

    /** Match a planned observationId immediately before acting. A pending frame invalidates the old one. */
    val observationGeneration: Long? get() = synchronized(lock) {
        if (!helper.isRunning) return@synchronized null
        val latest = latestObservation ?: return@synchronized null
        if (validateForAction(latest) is ActionVisualValidation.Valid) latest.observationId else null
    }

    /**
     * Returns the newest observed [HelperFrame] when it is still actionable, uninterrupted, and
     * at most [maxAgeMs] old so the acting loop can skip a redundant snapshot RPC.
     */
    fun freshFrameIfRecent(
        maxAgeMs: Long = 120L,
        targetMonitor: Int? = null,
        requireWindows: Boolean = false,
    ): HelperFrame? = synchronized(lock) {
        if (!isActivelyConsentedLocked() || !helper.isRunning || pendingFrame != null || cursorDrifted) return null
        val obs = currentObservation ?: return null
        val frame = latestHelperFrame ?: return null
        if (frame.jpegB64.isBlank()) return null
        if (!obs.actionable ||
            obs.source == ObservationSource.Recall ||
            obs.source == ObservationSource.NativeRing
        ) {
            return null
        }
        if (obs.sessionGen != sessionGen || obs.actionEpoch != actionEpoch) return null
        if (openGapSinceMs != null || gaps.any { it.endMs > obs.observedAtMs }) return null
        val now = nowMs()
        val age = if (frame.completedMs != null) obs.completionAgeMs(now) else obs.totalVisualAgeMs(now)
        if (age > maxAgeMs.coerceAtLeast(0L)) return null
        if (targetMonitor != null && obs.monitorIndex != targetMonitor) return null
        if (requireWindows && frame.windows == null) return null
        frame
    }

    /** Read-only routing context. Never use a later heartbeat to freshen a planning image. */
    internal fun freshCursorIfRecent(maxAgeMs: Long = 120L): HelperCursorInfo? = synchronized(lock) {
        if (!isActivelyConsentedLocked() || !helper.isRunning || pendingFrame != null || openGapSinceMs != null) return null
        lastProbe?.takeIf { it.epoch == actionEpoch && nowMs() - it.atMs in 0L..maxAgeMs }?.let { return it.value }
        val frame = freshFrameIfRecent(maxAgeMs) ?: return null
        if (latestObservation?.source != ObservationSource.StreamEvent || frame.foregroundHwnd == 0L) return null
        val monitors = frame.monitors ?: return null
        val display = monitors.singleOrNull { monitor ->
            frame.cursorX - monitor.x in 0 until monitor.width && frame.cursorY - monitor.y in 0 until monitor.height
        } ?: return null
        HelperCursorInfo(
            frame.cursorX, frame.cursorY, display.index, frame.monitorIndex, frame.activeWindow,
            frame.activeProcess, monitors, frame.foregroundHwnd,
        )
    }

    /**
     * Ask about only the latest local stream JPEG. Neither read-only heartbeats
     * nor the arrival time of an old JPEG can establish that it is still current.
     */
    internal fun planningCandidate(
        targetMonitor: Int?, afterFrameId: Long = 0L, afterInputMs: Long? = null,
    ): PlanningCandidate? {
        val candidate = synchronized(lock) {
            val frame = streamForPlanningLocked() ?: return null
            if (frame.frameId <= afterFrameId || (afterInputMs != null && frame.tsMs <= afterInputMs)) return null
            if (targetMonitor != null && frame.monitorIndex != targetMonitor) return null
            if (frame.foregroundHwnd == 0L || frame.maskedRegions < 0 || frame.wholeScreen) return null
            val focused = frame.windows?.singleOrNull { it.focused } ?: return null
            if (focused.hwnd != frame.foregroundHwnd || focused.title != frame.activeWindow ||
                focused.process != frame.activeProcess || focused.monitorIndex != frame.monitorIndex ||
                focused.minimized
            ) return null
            PlanningCandidate(frame, actionEpoch, nowMs())
        }
        return candidate.takeIf { FramePrivacy.hasSourceProof(it.frame.jpegB64) }
    }

    private fun streamForPlanningLocked(): HelperFrame? {
        if (!isActivelyConsentedLocked() || !streamActive || !helper.isRunning ||
            pendingFrame != null || cursorDrifted || openGapSinceMs != null
        ) return null
        val obs = currentObservation ?: return null
        if (!obs.actionable || obs.sessionGen != sessionGen || obs.source != ObservationSource.StreamEvent ||
            obs.frameId <= sessionBaselineFrameId || gaps.any { it.endMs > obs.observedAtMs }
        ) return null
        if (obs.actionEpoch != actionEpoch &&
            !(recheckEpoch == actionEpoch && obs.actionEpoch == actionEpoch - 1)
        ) return null
        return latestHelperFrame
    }

    /** Recheck after the RPC. A new generation needs its own single-use foreground lease. */
    internal fun planningFrame(
        candidate: PlanningCandidate, lease: TurnLease, gen: Long, maxAgeMs: Long = 120L,
    ): HelperFrame? {
        val frame = candidate.frame
        val age = lease.streamAgeMs ?: return null
        if (lease.gen != gen || lease.allowHwndChange || lease.maxSteps != 1 ||
            lease.streamSource != frame.frameId || (lease.leaseId <= 0L && lease.frameId <= 0L) ||
            lease.foregroundHwnd != frame.foregroundHwnd || lease.activeWindow != frame.activeWindow ||
            !lease.activeProcess.equals(frame.activeProcess, true) ||
            !FramePrivacy.hasSourceProof(frame.jpegB64)
        ) return null
        return synchronized(lock) {
            // Include the entire round trip conservatively. Native age starts
            // just before the screen copy or the last unchanged check.
            val elapsed = nowMs() - candidate.requestedAtMs
            if (elapsed !in 0L..maxAgeMs || age !in 0L..(maxAgeMs - elapsed) ||
                candidate.epoch != actionEpoch || streamForPlanningLocked() !== frame
            ) return null
            frame.copy(cursorX = lease.streamCursorX ?: return null, cursorY = lease.streamCursorY ?: return null)
        }
    }

    /**
     * Returns fresh visual context for decisions, contextual questions, or planning.
     *
     * Reuses sub-150 ms changed-frame events (or confirmed unchanged stream state) with zero extra
     * capture latency, and triggers a targeted [LiveHelper.snapshot] only when stale, on a different
     * monitor, missing window metadata, after an observation gap, or when explicitly required.
     *
     * Never uploads frames; image payloads are omitted unless [includeImage] is `true`.
     */
    suspend fun decisionContext(
        freshness: VisualFreshnessPolicy = VisualFreshnessPolicy.PreferFreshStream(config.decisionMaxAgeMs),
        targetMonitor: Int? = null,
        includeImage: Boolean = false,
        includeWindows: Boolean = false,
    ): DecisionVisualContext {
        val fetchStart = nowMs()
        val pre = synchronized(lock) {
            if (!isActivelyConsentedLocked()) {
                return DecisionVisualContext(
                    observing = false,
                    observation = null,
                    promptSummary = "Visual observation inactive (screen consent not granted).",
                )
            }
            pruneLocked(fetchStart)
            PreDecisionState(
                sessionGen = sessionGen,
                observation = currentObservation,
                lastConfirmedAtMs = lastConfirmedAtMs,
                needsRefresh = openGapSinceMs != null || cursorDrifted || pendingFrame != null,
                streamHealthy = streamActive && helper.isRunning && openGapSinceMs == null,
            )
        }

        val current = pre.observation
        val monitorMatches = targetMonitor == null || current?.monitorIndex == targetMonitor
        val windowsSatisfied = !includeWindows || current?.windows != null
        val currentAge = current?.totalVisualAgeMs(fetchStart) ?: Long.MAX_VALUE
        val confirmedAge = pre.lastConfirmedAtMs?.let { (fetchStart - it).coerceAtLeast(0L) } ?: Long.MAX_VALUE

        // A frame arriving late cannot confirm itself. Only a later heartbeat may
        // extend read-only context for a quiet screen. Input always uses the real age.
        val heartbeatConfirmed = current != null && pre.streamHealthy && !pre.needsRefresh &&
            (pre.lastConfirmedAtMs ?: Long.MIN_VALUE) > current.observedAtMs && confirmedAge <= config.gapThresholdMs
        val (canReuse, confirmedUnchanged) = when (freshness) {
            VisualFreshnessPolicy.CachedOnly -> true to (heartbeatConfirmed && currentAge > config.decisionMaxAgeMs)
            VisualFreshnessPolicy.RequireSnapshot -> false to false
            is VisualFreshnessPolicy.PreferFreshStream -> {
                if (current == null || !monitorMatches || !windowsSatisfied || pre.needsRefresh) {
                    false to false
                } else if (currentAge <= freshness.maxAgeMs.coerceAtLeast(0L)) {
                    true to false
                } else if (freshness.allowConfirmedUnchanged && heartbeatConfirmed) {
                    true to true
                } else {
                    false to false
                }
            }
        }

        var freshCaptureSucceeded = false
        val usedCached = if (canReuse) {
            current != null
        } else {
            val captured = captureTargetedSnapshot(
                monitor = targetMonitor,
                includeWindows = includeWindows,
                maxWidth = config.snapshotMaxWidth,
                quality = config.snapshotQuality,
                reportSystemPanel = includeImage,
            )
            freshCaptureSucceeded = captured != null
            false
        }

        val doneAt = nowMs()
        return synchronized(lock) {
            if (!isActivelyConsentedLocked() || sessionGen != pre.sessionGen) {
                return DecisionVisualContext(
                    observing = false,
                    observation = null,
                    promptSummary = "Visual observation stopped before context completed.",
                )
            }
            pruneLocked(doneAt)
            val candidate = currentObservation
            val candidateMatchesRequest = candidate != null &&
                (targetMonitor == null || candidate.monitorIndex == targetMonitor) &&
                (!includeWindows || candidate.windows != null) &&
                (usedCached || freshCaptureSucceeded)
            val obs = if (candidateMatchesRequest) candidate else null
            val helperFrameOut = if (includeImage && obs != null) latestHelperFrame else null
            val recalledOut = if (includeImage && obs != null && latestImage != null) {
                RecalledFrame.owned(obs.observedAtMs, latestImage!!.bytes)
            } else {
                null
            }
            val recent = recentChangesLocked(sinceMs = doneAt - 30_000L, limit = 8)
            val currentGaps = recordedGapsLocked(sinceMs = doneAt - config.retentionMs, includeOpenAtNow = doneAt)
            val fetchElapsed = (doneAt - fetchStart).coerceAtLeast(0L)
            val sourceAge = obs?.ageMs(doneAt) ?: 0L
            val unchangedFlag = usedCached && confirmedUnchanged && obs != null
            DecisionVisualContext(
                observing = true,
                observation = obs,
                helperFrame = helperFrameOut,
                recalledFrame = recalledOut,
                changedSinceLastShared = obs != null && shouldShareImageLocked(obs),
                confirmedUnchanged = unchangedFlag,
                recentChanges = recent,
                gaps = currentGaps,
                timing = VisualTimingMetrics(
                    captureMs = obs?.captureMs ?: 0L,
                    sourceAgeMs = sourceAge,
                    fetchMs = fetchElapsed,
                    usedCachedStreamFrame = usedCached && obs != null,
                ),
                promptSummary = buildPromptSummary(
                    obs = obs,
                    now = doneAt,
                    confirmedUnchanged = unchangedFlag,
                    recentChanges = recent,
                    gaps = currentGaps,
                    openGapSince = openGapSinceMs,
                ),
            )
        }
    }

    /**
     * Captures a targeted fresh snapshot from [LiveHelper] (for example after a window moved
     * monitors or when full window metadata is required), updates local timeline and [ScreenRecall],
     * and returns `null` if consent is inactive or capture fails.
     */
    suspend fun captureTargetedSnapshot(
        monitor: Int? = null,
        includeWindows: Boolean = true,
        maxWidth: Int = config.snapshotMaxWidth,
        quality: Int = config.snapshotQuality,
        reportSystemPanel: Boolean = false,
    ): HelperFrame? {
        val (myGen, epoch) = synchronized(lock) {
            if (!isActivelyConsentedLocked() || !helper.isRunning) return null
            sessionGen to actionEpoch
        }
        val result = runCatching {
            helper.snapshot(
                maxWidth = maxWidth,
                quality = quality,
                includeWindows = includeWindows,
                monitor = monitor,
            )
        }
        if (result.isFailure) {
            val err = result.exceptionOrNull()
            if (err is CancellationException) throw err
            synchronized(lock) {
                if (sessionGen == myGen && isActivelyConsentedLocked()) {
                    recordGapLocked(nowMs(), "snapshot_failed")
                    publishStateLocked()
                }
            }
            if (reportSystemPanel && err is SystemPanelHidden) throw err
            return null
        }
        val frame = result.getOrThrow()
        val obs = withContext(captureContext) {
            ingestFrameInternal(
                frame = frame,
                source = ObservationSource.TargetedSnapshot,
                expectedSessionGen = myGen,
                countAsTargeted = true,
                expectedActionEpoch = epoch,
            )
        }
        return synchronized(lock) {
            latestHelperFrame.takeIf {
                obs != null && currentObservation === obs && sessionGen == myGen && isActivelyConsentedLocked()
            }
        }
    }

    /** Marks [observation] as already sent externally so unchanged screens are not re-uploaded. */
    fun markFrameShared(observation: VisualObservation) {
        synchronized(lock) {
            if (!isActivelyConsentedLocked() || observation.sessionGen != sessionGen) return
            lastSharedFrameId = observation.frameId
            lastSharedHash = observation.hash
            publishStateLocked()
        }
    }

    /** Returns `true` only when [observation] differs from the last externally shared frame. */
    fun shouldShareImage(observation: VisualObservation?): Boolean = synchronized(lock) {
        if (!isActivelyConsentedLocked() || observation == null) return false
        shouldShareImageLocked(observation)
    }

    fun recallSecondsAgo(secondsAgo: Int, elapsedMs: Long = 0L): VisualRecallResult =
        recallAt(nowMs() - secondsAgo.toLong() * 1_000L - elapsedMs)

    /** Crop only a retained overview. Never substitute a live snapshot for a missing historical region. */
    suspend fun recallRegionAt(timestampMs: Long, region: HelperRect): VisualRecallResult {
        val result = recallAt(timestampMs)
        if (result !is VisualRecallResult.Found) return result
        val cropped = withContext(Dispatchers.Default) { result.cropRegion(region) }
        return synchronized(lock) {
            if (!isActivelyConsentedLocked() || result.observation?.sessionGen != sessionGen) {
                VisualRecallResult.Missing(timestampMs, MissingRecallReason.NoConsent, message = "Screen sharing ended.")
            } else {
                pruneLocked(nowMs())
                if (localSamples.none { it.observation.observationId == result.observation.observationId }) {
                    VisualRecallResult.Missing(timestampMs, MissingRecallReason.EvictedOrUnavailable, message = "The view expired.")
                } else cropped
            }
        }
    }

    /** Mark a view the user asked about. Passive observation and planner reads never move this bookmark. */
    fun markLook(observation: VisualObservation? = latestObservation(), requestedAtMs: Long? = null) = synchronized(lock) {
        if (!isActivelyConsentedLocked() || observation == null || observation.sessionGen != sessionGen) return@synchronized
        // A quiet keyframe can predate the requested moment by minutes.
        val at = requestedAtMs ?: lastConfirmedAtMs?.takeIf { latestObservation === observation } ?: observation.observedAtMs
        val entry = localSamples.lastOrNull { it.observation.observedAtMs <= at } ?: return@synchronized
        if (entry.observation.hash == observation.hash && entry.observation.monitorIndex == observation.monitorIndex &&
            entry.covers(at, config.gapThresholdMs)
        ) {
            lastLook = Look(entry.observation.observationId, at)
        }
    }

    /** Compare endpoints directly. A transient change that reverted is not a current difference. */
    fun compareSinceLastLook(): VisualComparison = synchronized(lock) {
        if (!isActivelyConsentedLocked()) return VisualComparison.Missing(MissingRecallReason.NoConsent)
        val now = nowMs()
        pruneLocked(now)
        val current = currentObservation ?: return VisualComparison.Missing(MissingRecallReason.NotObserving)
        if (openGapSinceMs != null || pendingFrame != null || cursorDrifted ||
            now - (lastConfirmedAtMs ?: current.observedAtMs) > config.gapThresholdMs
        ) return VisualComparison.Missing(MissingRecallReason.CaptureGap)
        val look = lastLook
        markLook(current)
        if (look == null || now - look.atMs > config.retentionMs) {
            return VisualComparison.Missing(MissingRecallReason.EvictedOrUnavailable)
        }
        val entry = localSamples.lastOrNull { it.observation.observationId == look.id }
            ?: return VisualComparison.Missing(MissingRecallReason.EvictedOrUnavailable)
        val before = entry.observation
        val regions = current.changedRegionsFrom(before)
        VisualComparison.Compared(
            before, current.copy(actionable = false),
            pixelsChanged = regions.isNotEmpty() || !entry.image.bytes.contentEquals(latestImage?.bytes),
            regions = regions,
            hasGap = gaps.any { it.endMs > look.atMs },
        )
    }

    /**
     * Sub-second local recall at monotonic [timestampMs] for disappearing warnings and transient UI.
     * Strictly refuses to bridge across explicit or inferred observation gaps.
     */
    fun recallAt(timestampMs: Long, toleranceMs: Long = config.gapThresholdMs): VisualRecallResult {
        val now = nowMs()
        val effectiveTolerance = toleranceMs.coerceIn(0L, config.gapThresholdMs)
        return synchronized(lock) {
            if (!consented || revoked || closed || !consentPredicate()) {
                return VisualRecallResult.Missing(
                    requestedAtMs = timestampMs,
                    reason = MissingRecallReason.NoConsent,
                    message = "Screen recall is unavailable without active screen consent.",
                )
            }
            if (!observing) {
                return VisualRecallResult.Missing(
                    requestedAtMs = timestampMs,
                    reason = MissingRecallReason.NotObserving,
                    message = "Screen observation is stopped.",
                )
            }
            pruneLocked(now)
            if (timestampMs > now || timestampMs < now - config.retentionMs) {
                return VisualRecallResult.Missing(
                    requestedAtMs = timestampMs,
                    reason = MissingRecallReason.OutOfRange,
                    message = "Requested timestamp is outside the local recall window.",
                )
            }
            val explicitGap = findCoveringGapLocked(timestampMs, now)
            if (explicitGap != null) {
                return VisualRecallResult.Missing(
                    requestedAtMs = timestampMs,
                    reason = MissingRecallReason.CaptureGap,
                    gap = explicitGap,
                    message = "That moment fell inside a ${explicitGap.durationMs}ms observation gap (${explicitGap.reason}).",
                )
            }
            val entry = localSamples.lastOrNull { it.observation.observedAtMs <= timestampMs }
            if (entry != null && entry.covers(timestampMs, effectiveTolerance)) {
                return VisualRecallResult.Found(
                    frame = recall.atTime(timestampMs)?.takeIf { it.matches(entry.image.bytes) }
                        ?: RecalledFrame(entry.observation.observedAtMs, entry.image.bytes),
                    observation = entry.observation.copy(actionable = false, source = ObservationSource.Recall),
                    requestedAtMs = timestampMs,
                    deltaMs = (timestampMs - entry.observation.observedAtMs).coerceAtLeast(0L),
                )
            }
            val inferredGap = inferMissingGapLocked(timestampMs, now, effectiveTolerance)
            if (inferredGap != null) {
                VisualRecallResult.Missing(
                    requestedAtMs = timestampMs,
                    reason = MissingRecallReason.CaptureGap,
                    gap = inferredGap,
                    message = "That moment was not covered due to an observation gap (${inferredGap.reason}).",
                )
            } else {
                VisualRecallResult.Missing(
                    requestedAtMs = timestampMs,
                    reason = MissingRecallReason.EvictedOrUnavailable,
                    message = "No local frame is available for that timestamp (not yet observed or evicted).",
                )
            }
        }
    }

    /**
     * Recalls a specific [frameId] from the bounded local cache, with opt-in fallback to the
     * native helper's local ring ([LiveHelper.ringGet]) strictly fenced to frames captured after
     * this consented session started.
     */
    suspend fun recallFrameById(
        frameId: Long,
        allowHelperRingFallback: Boolean = false,
    ): VisualRecallResult {
        val now = nowMs()
        val myGen: Long = synchronized(lock) {
            if (!consented || revoked || closed || !consentPredicate()) {
                return VisualRecallResult.Missing(
                    requestedAtMs = now,
                    reason = MissingRecallReason.NoConsent,
                    message = "Screen recall is unavailable without active screen consent.",
                )
            }
            if (!observing) {
                return VisualRecallResult.Missing(
                    requestedAtMs = now,
                    reason = MissingRecallReason.NotObserving,
                    message = "Screen observation is stopped.",
                )
            }
            pruneLocked(now)
            val local = localSamples.lastOrNull { it.observation.frameId == frameId }
            if (local != null) {
                return VisualRecallResult.Found(
                    frame = RecalledFrame(local.observation.observedAtMs, local.image.bytes),
                    observation = local.observation.copy(actionable = false, source = ObservationSource.Recall),
                    requestedAtMs = local.observation.observedAtMs,
                    deltaMs = 0L,
                )
            }
            if (!allowHelperRingFallback || !helper.isRunning || frameId <= sessionBaselineFrameId) {
                return VisualRecallResult.Missing(
                    requestedAtMs = now,
                    reason = MissingRecallReason.EvictedOrUnavailable,
                    message = "Frame $frameId is not available in the active session recall.",
                )
            }
            sessionGen
        }

        val ringResult = runCatching { helper.ringGet(frameId) }
        if (ringResult.isFailure) {
            val err = ringResult.exceptionOrNull()
            if (err is CancellationException) throw err
            return VisualRecallResult.Missing(
                requestedAtMs = nowMs(),
                reason = MissingRecallReason.EvictedOrUnavailable,
                message = "Frame $frameId could not be retrieved from the helper ring.",
            )
        }
        val ringFrame = ringResult.getOrThrow()
        val age = if (ringFrame.tsMs >= EPOCH_MS_THRESHOLD) {
            (System.currentTimeMillis() - ringFrame.tsMs).coerceAtLeast(0L)
        } else 0L
        if (ringFrame.frameId != frameId || age > config.retentionMs) {
            return VisualRecallResult.Missing(
                nowMs(), MissingRecallReason.EvictedOrUnavailable, message = "That frame is outside local recall.",
            )
        }
        val jpeg = decodeValidJpeg(ringFrame.jpegB64, minOf(config.maxFrameBytes, config.maxLocalRecallBytes))
            ?: return VisualRecallResult.Missing(
                requestedAtMs = nowMs(),
                reason = MissingRecallReason.EvictedOrUnavailable,
                message = "Frame $frameId payload was empty or exceeded the size limit.",
            )

        return synchronized(lock) {
            if (!isActivelyConsentedLocked() || sessionGen != myGen || frameId <= sessionBaselineFrameId) {
                VisualRecallResult.Missing(
                    requestedAtMs = nowMs(),
                    reason = MissingRecallReason.NotObserving,
                    message = "Observation ended before frame $frameId was returned.",
                )
            } else {
                val matched = metadataTimeline.lastOrNull { it.frameId == frameId }
                val effectiveTs = matched?.observedAtMs ?: (nowMs() - age)
                val obs = matched?.copy(actionable = false, source = ObservationSource.NativeRing)
                    ?: buildObservation(
                        frame = ringFrame,
                        observationId = ++nextObservationId,
                        frameId = frameId,
                        observedAtMs = effectiveTs,
                        effectiveHash = ringFrame.hash.ifBlank { computeFastHash(jpeg) },
                        source = ObservationSource.NativeRing,
                        actionable = false,
                    )
                VisualRecallResult.Found(
                    frame = RecalledFrame(effectiveTs, jpeg),
                    observation = obs,
                    requestedAtMs = effectiveTs,
                    deltaMs = 0L,
                )
            }
        }
    }

    /** Returns recent bounded change events (e.g., to answer "what changed since I last looked?"). */
    fun recentChanges(sinceMs: Long? = null, limit: Int = 12): List<VisualChangeEvent> = synchronized(lock) {
        if (!isActivelyConsentedLocked() || limit <= 0) return emptyList()
        pruneLocked(nowMs())
        recentChangesLocked(sinceMs, limit)
    }

    /** Returns explicit observation gaps recorded within the retention window. */
    fun recordedGaps(sinceMs: Long? = null): List<VisualGap> = synchronized(lock) {
        if (!isActivelyConsentedLocked()) return emptyList()
        val now = nowMs()
        pruneLocked(now)
        recordedGapsLocked(sinceMs, includeOpenAtNow = now)
    }

    /**
     * Summarizes what visually changed over the last [sinceSeconds] seconds for questions like
     * "What changed since I last looked?", explicitly naming any unshared or missing observation
     * intervals rather than guessing across gaps.
     */
    fun describeWhatChanged(sinceSeconds: Int = 15): String = synchronized(lock) {
        val requestedSecs = sinceSeconds.coerceAtLeast(1)
        if (!isActivelyConsentedLocked()) {
            return "Screen sharing is inactive, so I cannot tell what changed in the last ${requestedSecs}s."
        }
        val now = nowMs()
        pruneLocked(now)
        val maxWindowSecs = (config.retentionMs / 1_000L).toInt().coerceAtLeast(1)
        val clampedSecs = requestedSecs.coerceAtMost(maxWindowSecs)
        val windowStart = now - clampedSecs * 1_000L

        val changes = recentChangesLocked(sinceMs = windowStart, limit = 10)
            .filter { it.kind != VisualChangeKind.GapDetected && it.kind != VisualChangeKind.GapRecovered }
        val notableChanges = changes.filter { it.kind != VisualChangeKind.Initial }
        val missingNotes = mutableListOf<String>()

        if (requestedSecs > maxWindowSecs) {
            missingNotes += "local recall only covers the last ${maxWindowSecs}s"
        }

        val firstObsAt = metadataTimeline.firstOrNull()?.observedAtMs
        if (firstObsAt == null) {
            missingNotes += "no screen frame has been observed yet in the last ${clampedSecs}s"
        } else if (firstObsAt > windowStart + config.gapThresholdMs) {
            val unobservedMs = (firstObsAt - windowStart).coerceAtLeast(0L)
            val observedMs = (now - firstObsAt).coerceAtLeast(0L)
            missingNotes += "first ${formatDurationShort(unobservedMs)} unshared/unobserved (observation started ${formatDurationShort(observedMs)} ago)"
        }

        val windowGaps = recordedGapsLocked(sinceMs = windowStart, includeOpenAtNow = now)
        for (gap in windowGaps) {
            val clippedStart = maxOf(gap.startMs, windowStart)
            val clippedDur = (gap.endMs - clippedStart).coerceAtLeast(0L)
            if (clippedDur <= 0L && gap.durationMs <= 0L) continue
            val durLabel = formatDurationShort(maxOf(clippedDur, gap.durationMs))
            val endedAgo = (now - gap.endMs).coerceAtLeast(0L)
            val tail = if (openGapSinceMs != null && gap.startMs == openGapSinceMs) {
                "ongoing"
            } else {
                "ended ${formatDurationShort(endedAgo)} ago"
            }
            missingNotes += "$durLabel missing (${gap.reason}, $tail)"
        }

        val lastConfirmed = lastConfirmedAtMs
        if (openGapSinceMs == null && lastConfirmed != null && now - lastConfirmed > config.gapThresholdMs) {
            val silentMs = (now - lastConfirmed).coerceAtLeast(0L)
            missingNotes += "last ${formatDurationShort(silentMs)} unobserved (stream_gap, ongoing)"
        }

        val latest = currentObservation
        buildString {
            when {
                notableChanges.isNotEmpty() -> {
                    append("Changes in the last ${clampedSecs}s: ")
                    append(notableChanges.takeLast(6).joinToString("; ") { ev ->
                        val ago = formatDurationShort((now - ev.tsMs).coerceAtLeast(0L))
                        "$ago ago: ${ev.detail}"
                    })
                    append(".")
                }
                latest != null -> {
                    val winLabel = latest.activeWindow.ifBlank { latest.activeProcess.ifBlank { "desktop" } }
                    append("No visible changes observed in the last ${clampedSecs}s on Monitor ${latest.monitorIndex} ('$winLabel').")
                }
                else -> {
                    append("No screen activity observed in the last ${clampedSecs}s.")
                }
            }
            if (missingNotes.isNotEmpty()) {
                append(" Missing/unobserved interval(s): ")
                append(missingNotes.joinToString("; "))
                append(".")
            }
        }.take(520)
    }

    /**
     * Validates that [observation] is still fresh, belongs to the active consented session, has not
     * been invalidated by user takeover or control changes, and is not a historical recall frame.
     */
    fun validateForAction(
        observation: VisualObservation,
        maxAgeMs: Long = config.actionMaxAgeMs,
        expectedMonitor: Int? = null,
        expectedActiveWindow: String? = null,
        rejectIfScreenChanged: Boolean = false,
    ): ActionVisualValidation = synchronized(lock) {
        if (!consented || revoked || closed || !consentPredicate()) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.NoConsent,
                "Screen consent is not active.",
            )
        }
        if (!observing) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.NotObserving,
                "Visual observation is stopped.",
            )
        }
        if (!observation.actionable ||
            observation.source == ObservationSource.Recall ||
            observation.source == ObservationSource.NativeRing
        ) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.HistoricalRecallNotActionable,
                "Historical recalled frames cannot authorize desktop input.",
            )
        }
        if (observation.sessionGen != sessionGen) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.SessionMismatch,
                "Observation belongs to a superseded session.",
            )
        }
        if (observation.actionEpoch != actionEpoch) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.InterruptedByControlChange,
                "User takeover or control change invalidated earlier observations.",
            )
        }
        if (openGapSinceMs != null || gaps.any { it.endMs > observation.observedAtMs }) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.GapDetected,
                "An observation gap occurred after this frame.",
            )
        }
        val now = nowMs()
        val age = observation.ageMs(now)
        val totalAge = observation.totalVisualAgeMs(now)
        val clampedMaxAge = maxAgeMs.coerceAtLeast(0L)
        if (totalAge > clampedMaxAge) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.TooOld,
                "Observation is ${totalAge}ms old (limit ${clampedMaxAge}ms).",
            )
        }

        val latest = latestObservation
        val cursorIsNewer = latestCursorAtMs >= (latest?.observedAtMs ?: Long.MIN_VALUE)
        val currentMonitor = when {
            cursorIsNewer && latestCursorActiveMonitor != null -> latestCursorActiveMonitor!!
            latest != null -> latest.monitorIndex
            else -> observation.monitorIndex
        }
        if (expectedMonitor != null && currentMonitor != expectedMonitor) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.MonitorChanged,
                "Expected monitor $expectedMonitor, but current monitor is $currentMonitor.",
            )
        }

        if (!expectedActiveWindow.isNullOrBlank()) {
            val currentWindow = when {
                cursorIsNewer && latestCursorActiveWindow != null -> latestCursorActiveWindow!!
                latest != null -> latest.activeWindow
                else -> observation.activeWindow
            }
            if (!currentWindow.equals(expectedActiveWindow, ignoreCase = true)) {
                return ActionVisualValidation.Stale(
                    StaleVisualReason.WindowChanged,
                    "Expected active window '$expectedActiveWindow', but saw '$currentWindow'.",
                )
            }
        }

        if (cursorDrifted || (observation.foregroundHwnd != 0L && latest?.foregroundHwnd != observation.foregroundHwnd)) {
            return ActionVisualValidation.Stale(StaleVisualReason.WindowChanged, "Foreground window changed.")
        }
        if (pendingFrame != null) {
            return ActionVisualValidation.Stale(StaleVisualReason.ScreenChanged, "Newer frame pending.")
        }
        if (rejectIfScreenChanged &&
            latest != null &&
            latest.observationId != observation.observationId &&
            latest.hash != observation.hash
        ) {
            return ActionVisualValidation.Stale(
                StaleVisualReason.ScreenChanged,
                "Screen pixels changed since observation ${observation.observationId}.",
            )
        }

        ActionVisualValidation.Valid(ageMs = age, totalVisualAgeMs = totalAge)
    }

    /**
     * Subtracts time already elapsed since [observation] was captured from [requestedDelayMs] so
     * waiting does not double-count capture and decision latency.
     */
    fun remainingDelayMs(requestedDelayMs: Long, observation: VisualObservation): Long {
        if (requestedDelayMs <= 0L) return 0L
        return (requestedDelayMs - observation.totalVisualAgeMs(nowMs())).coerceAtLeast(0L)
    }

    /**
     * Subtracts time already elapsed since [frameCapturedAtMs] from [requestedMs] so
     * `LiveCommand.Wait` does not double-count capture, network, and planner latency.
     * Supports both observer monotonic timestamps and Unix epoch timestamps (`HelperFrame.tsMs`).
     */
    fun remainingDelayMs(requestedMs: Long, frameCapturedAtMs: Long): Long {
        if (requestedMs <= 0L) return 0L
        if (frameCapturedAtMs <= 0L) return requestedMs
        val observerNow = nowMs()
        val effectiveNow = if (frameCapturedAtMs >= EPOCH_MS_THRESHOLD && observerNow < EPOCH_MS_THRESHOLD) {
            System.currentTimeMillis()
        } else {
            observerNow
        }
        return Companion.remainingDelayMs(requestedMs, frameCapturedAtMs, effectiveNow)
    }

    /**
     * Additive hook for native/external event lanes to push fresh frames directly into the
     * observer without duplicating buffer/gap/recall logic. Ignored unless observing with consent.
     */
    fun ingestFrame(
        frame: HelperFrame,
        source: ObservationSource = ObservationSource.ExternalPush,
    ): VisualObservation? = ingestFrameInternal(
        frame = frame,
        source = source,
        expectedSessionGen = null,
        countAsTargeted = false,
    )

    /**
     * Additive hook for lightweight native cursor/window/monitor updates (zero JPEG overhead).
     * Returns `true` when the active window or active window's monitor changed relative to the
     * latest observed frame, signalling that a targeted snapshot is warranted.
     */
    fun ingestCursorInfo(cursor: HelperCursorInfo): Boolean = synchronized(lock) {
        if (!isActivelyConsentedLocked()) return false
        val now = nowMs()
        lastProbe = CursorSample(cursor, now, actionEpoch)
        if (cursor.monitors.isNotEmpty()) {
            knownMonitors = cursor.monitors
        }
        latestCursorActiveWindow = cursor.activeWindow
        latestCursorActiveMonitor = cursor.activeWindowMonitor
        latestCursorAtMs = now
        val latest = currentObservation ?: return true
        val windowChanged = cursor.windowChangedSince(latest)
        val movedMonitor = cursor.activeWindow.isNotBlank() &&
            cursor.activeWindow == latest.activeWindow &&
            cursor.activeWindowMonitor != latest.monitorIndex
        cursorDrifted = windowChanged || movedMonitor
        if (movedMonitor) {
            addChangeEventLocked(
                VisualChangeEvent(
                    tsMs = now,
                    kind = VisualChangeKind.WindowMovedMonitor,
                    monitorIndex = cursor.activeWindowMonitor,
                    activeWindow = cursor.activeWindow,
                    activeProcess = cursor.activeProcess,
                    detail = "Active window moved from monitor ${latest.monitorIndex} to monitor ${cursor.activeWindowMonitor}",
                ),
            )
            publishStateLocked()
        } else if (windowChanged) {
            addChangeEventLocked(
                VisualChangeEvent(
                    tsMs = now,
                    kind = VisualChangeKind.ActiveWindowChanged,
                    monitorIndex = cursor.activeWindowMonitor,
                    activeWindow = cursor.activeWindow,
                    activeProcess = cursor.activeProcess,
                    detail = "Active window changed to '${cursor.activeWindow}' on monitor ${cursor.activeWindowMonitor}",
                ),
            )
            publishStateLocked()
        }
        windowChanged || movedMonitor
    }

    private fun HelperCursorInfo.windowChangedSince(frame: VisualObservation): Boolean =
        activeWindow != frame.activeWindow || activeProcess != frame.activeProcess ||
            (foregroundHwnd != 0L && frame.foregroundHwnd != 0L && foregroundHwnd != frame.foregroundHwnd)

    /** Explicitly records an observation gap (e.g., DXGI ACCESS_LOST or secure desktop). */
    fun recordGap(reason: String) {
        synchronized(lock) {
            if (!isActivelyConsentedLocked()) return
            recordGapLocked(nowMs(), reason.ifBlank { "capture_gap" })
            publishStateLocked()
        }
    }

    /** Fence every live reader, including questions that never request an input lease.
     * A stream event may still be in the helper's encoder or IPC queue at this point. */
    internal fun inputCompleted(atMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        actionEpoch++
        lastInputEpoch = actionEpoch
        lastInputAtMs = atMs
        recheckEpoch = null
        pendingFrame = null
        lastProbe = null
        lastConfirmedAtMs = null
        publishStateLocked()
    }

    /**
     * Invalidates prior observations for live desktop input (e.g., user steering, goal change, or
     * takeover) while preserving read-only visual recall for contextual questions.
     */
    fun invalidateActions(reason: String = "control_change", recheckIdleStream: Boolean = false) {
        synchronized(lock) {
            actionEpoch++
            // Starting from idle still invalidates every earlier grant and candidate.
            // Only a new lease can confirm the existing bytes for that instruction.
            recheckEpoch = actionEpoch.takeIf { recheckIdleStream }
            publishStateLocked()
        }
    }

    private data class TeardownRefs(
        val prevCollector: Job?,
        val prevHeartbeat: Job?,
        val shouldStopStream: Boolean,
    )

    private fun beginTeardown(
        markClosed: Boolean,
        markRevoked: Boolean,
    ): TeardownRefs = synchronized(lock) {
        val prevCollector = collectorJob
        val prevHeartbeat = heartbeatJob
        collectorJob = null
        heartbeatJob = null
        val shouldStopStream = streamActive || observing
        if (markClosed) closed = true
        if (markRevoked) revoked = true
        sessionGen++
        currentConsentEpoch++
        actionEpoch++
        observing = false
        consented = false
        streamActive = false
        consentPredicate = { false }
        sessionBaselineFrameId = maxOf(sessionBaselineFrameId, highestSeenFrameId)
        clearLocked(clearRecall = true)
        publishStateLocked()
        TeardownRefs(prevCollector, prevHeartbeat, shouldStopStream)
    }

    private suspend fun stopStreamSerialized() {
        streamMutex.withLock {
            val shouldStop = synchronized(lock) { !observing && !streamActive && helperStreamStarted }
            if (shouldStop && helper.isRunning) {
                runCatching { helper.stopStream() }
            }
            if (shouldStop) {
                synchronized(lock) { helperStreamStarted = false }
            }
        }
    }

    private fun dispatchStopStreamLockedSafe() {
        scope.launch {
            stopStreamSerialized()
        }
    }

    private fun isActivelyConsentedLocked(): Boolean =
        observing && consented && !revoked && !closed && consentPredicate()

    private fun isStartStillCurrentLocked(
        expectedGen: Long,
        expectedConsentEpoch: Long,
        isConsentStillGranted: () -> Boolean,
    ): Boolean = !closed &&
        !revoked &&
        observing &&
        consented &&
        sessionGen == expectedGen &&
        currentConsentEpoch == expectedConsentEpoch &&
        isConsentStillGranted()

    private fun onHelperEvent(event: HelperEvent, expectedGen: Long) {
        when (event) {
            is HelperEvent.FrameChanged -> Unit // Handled by the conflated image collector.
            is HelperEvent.CaptureTransient -> synchronized(lock) {
                if (sessionGen == expectedGen && isActivelyConsentedLocked()) {
                    actionEpoch++
                    pendingFrame = null
                    recordGapLocked(nowMs(), "capture_transient")
                    publishStateLocked()
                }
            }
            is HelperEvent.Ready -> {
                synchronized(lock) {
                    if (sessionGen == expectedGen && event.monitors.isNotEmpty()) {
                        knownMonitors = event.monitors
                        publishStateLocked()
                    }
                }
            }
            is HelperEvent.UserTakeover,
            is HelperEvent.KillEscTwice,
            is HelperEvent.OverlayStopClick,
            -> {
                synchronized(lock) {
                    if (sessionGen == expectedGen) {
                        actionEpoch++
                        publishStateLocked()
                    }
                }
            }
            is HelperEvent.Disconnected -> {
                synchronized(lock) {
                    if (sessionGen == expectedGen && isActivelyConsentedLocked()) {
                        streamActive = false
                        actionEpoch++
                        pendingFrame = null
                        recordGapLocked(nowMs(), "helper_disconnected")
                        publishStateLocked()
                    }
                }
            }
            is HelperEvent.SendNow,
            is HelperEvent.HotkeyDown,
            is HelperEvent.HotkeyUp,
            is HelperEvent.HotkeyCancel,
            -> Unit
        }
    }

    private suspend fun runHeartbeatLoop(
        myGen: Long,
        myConsentEpoch: Long,
        isConsentStillGranted: () -> Boolean,
    ) {
        val interval = config.heartbeatIntervalMs
        if (interval <= 0L) return
        while (scope.isActive) {
            val waitMs = synchronized(lock) {
                if (!isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) return
                val last = lastConfirmedAtMs
                if (last == null) {
                    interval
                } else {
                    val elapsed = (nowMs() - last).coerceAtLeast(0L)
                    if (elapsed >= interval) 0L else (interval - elapsed)
                }
            }
            if (waitMs > 0L) {
                delay(waitMs)
            }

            val shouldProbe = synchronized(lock) {
                if (!isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) return
                val last = lastConfirmedAtMs
                last == null || (nowMs() - last) >= interval
            }
            if (!shouldProbe) continue

            if (!helper.isRunning) {
                synchronized(lock) {
                    if (isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) {
                        streamActive = false
                        recordGapLocked(nowMs(), "helper_not_running")
                        publishStateLocked()
                    }
                }
                delay(interval)
                continue
            }

            val probeStart = nowMs()
            val probeEpoch = synchronized(lock) { actionEpoch }
            val cursorRes = runCatching { helper.cursorInfo() }
            if (cursorRes.isFailure) {
                val err = cursorRes.exceptionOrNull()
                if (err is CancellationException) throw err
                synchronized(lock) {
                    if (isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) {
                        recordGapLocked(nowMs(), "heartbeat_failed")
                        publishStateLocked()
                    }
                }
                delay(interval)
                continue
            }

            val cursor = cursorRes.getOrThrow()
            val targetSnapshotMonitor = synchronized(lock) {
                if (!isStartStillCurrentLocked(myGen, myConsentEpoch, isConsentStillGranted)) return
                if (actionEpoch != probeEpoch || latestCursorAtMs > probeStart) return@synchronized null
                lastProbe = CursorSample(cursor, probeStart, probeEpoch)
                val now = nowMs()
                if (cursor.monitors.isNotEmpty()) {
                    knownMonitors = cursor.monitors
                }
                latestCursorActiveWindow = cursor.activeWindow
                latestCursorActiveMonitor = cursor.activeWindowMonitor
                latestCursorAtMs = now

                val latest = currentObservation
                val drifted = latest != null && (
                    cursor.windowChangedSince(latest) ||
                        (cursor.activeWindow.isNotBlank() && cursor.activeWindowMonitor != latest.monitorIndex)
                    )
                cursorDrifted = drifted
                if (drifted) {
                    cursor.activeWindowMonitor
                } else if (latest != null && streamActive && openGapSinceMs == null && latestImage != null) {
                    confirmUnchangedLocked(now)
                    publishStateLocked()
                    null
                } else {
                    null
                }
            }

            if (targetSnapshotMonitor != null) {
                captureTargetedSnapshot(
                    monitor = targetSnapshotMonitor,
                    includeWindows = false,
                    maxWidth = config.streamMaxWidth,
                    quality = config.streamQuality,
                )
            }
            delay(interval)
        }
    }

    private fun ingestFrameInternal(
        frame: HelperFrame,
        source: ObservationSource,
        expectedSessionGen: Long?,
        countAsTargeted: Boolean,
        expectedActionEpoch: Long? = null,
        pending: PendingFrame? = null,
    ): VisualObservation? {
        val jpeg = decodeValidJpeg(frame.jpegB64, config.maxFrameBytes)
        val computedHash = if (jpeg != null) {
            frame.hash.ifBlank { computeFastHash(jpeg) }
        } else {
            ""
        }

        return synchronized(lock) {
            if (!isActivelyConsentedLocked()) return null
            if (expectedSessionGen != null && expectedSessionGen != sessionGen) return null
            if (pending != null) {
                if (pendingFrame !== pending) return null
                pendingFrame = null
            }
            // Snapshot requests carry the epoch in which they started. A delayed
            // stream packet can arrive in a new epoch, so check native copy time too.
            if (expectedActionEpoch != null && expectedActionEpoch < lastInputEpoch) return null
            val requestedHere = source == ObservationSource.TargetedSnapshot && expectedActionEpoch != null
            if (!requestedHere && frame.tsMs <= lastInputAtMs) return null
            // Native IDs are allocated in capture order. A delayed stream JPEG must
            // never displace a newer targeted snapshot, or vice versa.
            if (latestObservation?.sessionGen == sessionGen &&
                frame.frameId > 0L && frame.frameId < (latestHelperFrame?.frameId ?: 0L)
            ) return null

            val now = nowMs()
            pruneLocked(now)

            if (jpeg == null) {
                recordGapLocked(now, "invalid_or_oversized_frame")
                publishStateLocked()
                return null
            }

            var recoveredFromGap = false
            val openStart = openGapSinceMs
            if (openStart != null) {
                addGapLocked(
                    VisualGap(
                        startMs = openStart,
                        endMs = now,
                        reason = openGapReason ?: "capture_gap",
                    ),
                )
                openGapSinceMs = null
                openGapReason = null
                recoveredFromGap = true
            } else {
                val prevConfirmed = lastConfirmedAtMs
                if (prevConfirmed != null && now - prevConfirmed > config.gapThresholdMs) {
                    val gapStart = (prevConfirmed + config.gapThresholdMs + 1L).coerceAtMost(now)
                    addGapLocked(
                        VisualGap(
                            startMs = gapStart,
                            endMs = now,
                            reason = "stream_gap",
                        ),
                    )
                    recoveredFromGap = true
                }
            }

            frame.monitors?.takeIf { it.isNotEmpty() }?.let { knownMonitors = it }

            val previous = latestObservation
            val previousImage = latestImage
            val samePixels = previousImage != null && previousImage.bytes.contentEquals(jpeg)
            val sameContent = previous != null && computedHash == previous.hash && samePixels &&
                previous.tileHashes == frame.tileHashes
            val monitorChanged = previous != null && frame.monitorIndex != previous.monitorIndex
            val windowChanged = previous != null && (
                frame.foregroundHwnd != previous.foregroundHwnd ||
                    frame.activeWindow != previous.activeWindow ||
                    frame.activeProcess != previous.activeProcess
                )

            val changeKind = when {
                previous == null -> VisualChangeKind.Initial
                monitorChanged && !windowChanged && frame.activeWindow.isNotBlank() -> VisualChangeKind.WindowMovedMonitor
                monitorChanged -> VisualChangeKind.MonitorChanged
                windowChanged -> VisualChangeKind.ActiveWindowChanged
                !sameContent -> VisualChangeKind.PixelsChanged
                else -> null
            }

            val obsId = ++nextObservationId
            val effectiveFrameId = if (frame.frameId > 0L) frame.frameId else obsId
            highestSeenFrameId = maxOf(highestSeenFrameId, effectiveFrameId)
            val actionable = source != ObservationSource.Recall && source != ObservationSource.NativeRing &&
                (expectedActionEpoch == null || expectedActionEpoch == actionEpoch)
            val obs = buildObservation(
                frame = frame,
                observationId = obsId,
                frameId = effectiveFrameId,
                observedAtMs = now,
                effectiveHash = computedHash,
                source = source,
                actionable = actionable,
            )

            val sharedImg = if (samePixels && !recoveredFromGap) {
                checkNotNull(previousImage)
            } else {
                SharedImage(jpeg)
            }

            recordLocalRecallLocked(obs, sharedImg, samePixels = sameContent && !recoveredFromGap, now = now)
            recordScreenRecallLocked(
                jpeg = jpeg,
                now = now,
                significantChange = recoveredFromGap ||
                    changeKind == VisualChangeKind.Initial ||
                    changeKind == VisualChangeKind.ActiveWindowChanged ||
                    changeKind == VisualChangeKind.MonitorChanged ||
                    changeKind == VisualChangeKind.WindowMovedMonitor,
                pixelsChanged = changeKind == VisualChangeKind.PixelsChanged,
            )

            metadataTimeline.addLast(obs)
            while (metadataTimeline.size > config.maxTimelineEntries) {
                metadataTimeline.removeFirst()
            }

            if (recoveredFromGap) {
                addChangeEventLocked(
                    VisualChangeEvent(
                        tsMs = now,
                        kind = VisualChangeKind.GapRecovered,
                        monitorIndex = obs.monitorIndex,
                        activeWindow = obs.activeWindow,
                        activeProcess = obs.activeProcess,
                        frameId = obs.frameId,
                        hash = obs.hash,
                        detail = "Observation resumed on monitor ${obs.monitorIndex}",
                    ),
                )
            }
            if (changeKind != null) {
                val regions = if (previous != null && !recoveredFromGap) obs.changedRegionsFrom(previous) else emptyList()
                val where = if (regions.isEmpty()) "" else " (${obs.regionNames(regions)})"
                addChangeEventLocked(
                    VisualChangeEvent(
                        tsMs = now,
                        kind = changeKind,
                        monitorIndex = obs.monitorIndex,
                        activeWindow = obs.activeWindow,
                        activeProcess = obs.activeProcess,
                        frameId = obs.frameId,
                        hash = obs.hash,
                        detail = formatChangeDetail(changeKind, previous, obs) + where,
                        regions = regions,
                    ),
                )
            }

            latestObservation = obs
            lastProbe = null
            latestHelperFrame = frame.copy(frameId = effectiveFrameId, hash = computedHash)
            latestImage = sharedImg
            lastConfirmedAtMs = now
            cursorDrifted = false
            latestCursorActiveWindow = obs.activeWindow
            latestCursorActiveMonitor = obs.monitorIndex
            latestCursorAtMs = now
            framesObserved++
            if (countAsTargeted) {
                targetedSnapshots++
            }
            pruneLocked(now)
            publishStateLocked()
            obs
        }
    }

    private fun confirmUnchangedLocked(now: Long) {
        val img = latestImage ?: return
        val lastLocal = localSamples.lastOrNull()
        if (lastLocal != null && lastLocal.interruptedAtMs == null && now <= lastLocal.confirmedUntilMs + config.gapThresholdMs) {
            lastLocal.confirmedUntilMs = now
        }
        lastConfirmedAtMs = now
        if (lastRecallSampleMs == Long.MIN_VALUE || now - lastRecallSampleMs >= config.recallRepeatMinIntervalMs) {
            recall.recordOwned(img.bytes, now)
            lastRecallSampleMs = now
        }
    }

    private fun recordLocalRecallLocked(
        obs: VisualObservation,
        sharedImg: SharedImage,
        samePixels: Boolean,
        now: Long,
    ) {
        val last = localSamples.lastOrNull()
        if (samePixels &&
            last != null &&
            last.interruptedAtMs == null &&
            last.image === sharedImg &&
            last.observation.monitorIndex == obs.monitorIndex &&
            last.observation.foregroundHwnd == obs.foregroundHwnd &&
            last.observation.originX == obs.originX && last.observation.originY == obs.originY &&
            last.observation.imageWidth == obs.imageWidth && last.observation.imageHeight == obs.imageHeight &&
            last.observation.screenWidth == obs.screenWidth && last.observation.screenHeight == obs.screenHeight &&
            last.observation.activeWindow == obs.activeWindow &&
            last.observation.activeProcess == obs.activeProcess &&
            now <= last.confirmedUntilMs + config.gapThresholdMs
        ) {
            last.confirmedUntilMs = now
            return
        }

        val sharesPreviousImage = last != null && last.image === sharedImg
        val entry = LocalRecallEntry(
            observation = obs.copy(actionable = false),
            image = sharedImg,
            confirmedUntilMs = now,
        )
        localSamples.addLast(entry)
        if (!sharesPreviousImage) {
            localRecallImages++
            localRecallBytes += sharedImg.bytes.size
        }
    }

    private fun recordScreenRecallLocked(
        jpeg: ByteArray,
        now: Long,
        significantChange: Boolean,
        pixelsChanged: Boolean,
    ) {
        val elapsed = if (lastRecallSampleMs == Long.MIN_VALUE) Long.MAX_VALUE else (now - lastRecallSampleMs)
        val crossedSecond = lastRecallSampleMs != Long.MIN_VALUE && (now / 1_000L != lastRecallSampleMs / 1_000L)
        val shouldRecord = when {
            lastRecallSampleMs == Long.MIN_VALUE -> true
            significantChange -> true
            pixelsChanged -> elapsed >= config.recallChangeMinIntervalMs || crossedSecond
            else -> elapsed >= config.recallRepeatMinIntervalMs
        }
        if (shouldRecord) {
            recall.recordOwned(jpeg, now)
            lastRecallSampleMs = now
        }
    }

    private fun recordGapLocked(now: Long, reason: String) {
        lastProbe = null
        localSamples.lastOrNull()?.let { last ->
            if (last.interruptedAtMs == null) {
                last.interruptedAtMs = now
            }
        }
        recall.recordOwned(byteArrayOf(), now)
        if (openGapSinceMs == null) {
            openGapSinceMs = now
            openGapReason = reason
            val latest = latestObservation
            addChangeEventLocked(
                VisualChangeEvent(
                    tsMs = now,
                    kind = VisualChangeKind.GapDetected,
                    monitorIndex = latest?.monitorIndex ?: 0,
                    activeWindow = latest?.activeWindow.orEmpty(),
                    activeProcess = latest?.activeProcess.orEmpty(),
                    detail = "Observation gap started ($reason)",
                ),
            )
        }
    }

    private fun pruneLocked(now: Long) {
        val cutoff = now - config.retentionMs
        while (metadataTimeline.isNotEmpty() && metadataTimeline.first().observedAtMs < cutoff) {
            metadataTimeline.removeFirst()
        }
        while (localSamples.isNotEmpty() && (
                localSamples.size > config.maxTimelineEntries ||
                    localRecallImages > config.maxLocalRecallImages ||
                    localRecallBytes > config.maxLocalRecallBytes ||
                    localSamples.first().confirmedUntilMs < cutoff
                )
        ) {
            val removed = localSamples.removeFirst()
            if (localSamples.none { it.image === removed.image }) {
                localRecallImages = (localRecallImages - 1).coerceAtLeast(0)
                localRecallBytes = (localRecallBytes - removed.image.bytes.size).coerceAtLeast(0)
            }
        }
        while (changeEvents.isNotEmpty() && (changeEvents.size > config.maxChangeEvents || changeEvents.first().tsMs < cutoff)) {
            changeEvents.removeFirst()
        }
        while (gaps.isNotEmpty() && (gaps.size > config.maxGaps || gaps.first().endMs < cutoff)) {
            gaps.removeFirst()
        }
    }

    private fun clearLocked(clearRecall: Boolean) {
        if (clearRecall) {
            recall.clear()
        }
        lastLook = null
        latestObservation = null
        pendingFrame = null
        latestHelperFrame = null
        latestImage = null
        lastConfirmedAtMs = null
        lastRecallSampleMs = Long.MIN_VALUE
        cursorDrifted = false
        latestCursorActiveWindow = null
        latestCursorActiveMonitor = null
        latestCursorAtMs = Long.MIN_VALUE
        lastProbe = null
        openGapSinceMs = null
        openGapReason = null
        lastSharedFrameId = null
        lastSharedHash = null
        metadataTimeline.clear()
        localSamples.clear()
        localRecallImages = 0
        localRecallBytes = 0
        changeEvents.clear()
        gaps.clear()
    }

    private fun shouldShareImageLocked(obs: VisualObservation): Boolean {
        if (lastSharedFrameId == obs.frameId) return false
        if (lastSharedHash != null && lastSharedHash == obs.hash) return false
        return true
    }

    private fun addChangeEventLocked(event: VisualChangeEvent) {
        changeEvents.addLast(event)
        while (changeEvents.size > config.maxChangeEvents) {
            changeEvents.removeFirst()
        }
    }

    private fun addGapLocked(gap: VisualGap) {
        gaps.addLast(gap)
        while (gaps.size > config.maxGaps) {
            gaps.removeFirst()
        }
    }

    private fun recentChangesLocked(sinceMs: Long?, limit: Int): List<VisualChangeEvent> {
        val filtered = if (sinceMs == null) {
            changeEvents.toList()
        } else {
            changeEvents.filter { it.tsMs >= sinceMs }
        }
        return if (filtered.size <= limit) filtered else filtered.takeLast(limit)
    }

    private fun recordedGapsLocked(sinceMs: Long?, includeOpenAtNow: Long? = null): List<VisualGap> {
        val out = mutableListOf<VisualGap>()
        for (gap in gaps) {
            if (sinceMs == null || gap.endMs >= sinceMs) {
                out.add(gap)
            }
        }
        val openStart = openGapSinceMs
        if (openStart != null && includeOpenAtNow != null) {
            val openGap = VisualGap(
                startMs = openStart,
                endMs = includeOpenAtNow.coerceAtLeast(openStart),
                reason = openGapReason ?: "capture_gap",
            )
            if (sinceMs == null || openGap.endMs >= sinceMs) {
                out.add(openGap)
            }
        }
        return out
    }

    private fun findCoveringGapLocked(timestampMs: Long, now: Long): VisualGap? {
        for (gap in gaps) {
            if (timestampMs >= gap.startMs && timestampMs < gap.endMs) {
                return gap
            }
        }
        val openStart = openGapSinceMs
        if (openStart != null && timestampMs >= openStart) {
            return VisualGap(
                startMs = openStart,
                endMs = now.coerceAtLeast(openStart),
                reason = openGapReason ?: "capture_gap",
            )
        }
        return null
    }

    private fun inferMissingGapLocked(timestampMs: Long, now: Long, toleranceMs: Long): VisualGap? {
        val before = localSamples.lastOrNull { it.observation.observedAtMs <= timestampMs } ?: return null
        if (before.interruptedAtMs != null && timestampMs >= before.interruptedAtMs!!) {
            val next = localSamples.firstOrNull { it.observation.observedAtMs > timestampMs }
            return VisualGap(
                startMs = before.interruptedAtMs!!,
                endMs = next?.observation?.observedAtMs ?: now,
                reason = "interrupted_stream",
            )
        }
        if (timestampMs > before.confirmedUntilMs + toleranceMs) {
            val next = localSamples.firstOrNull { it.observation.observedAtMs > timestampMs }
            return VisualGap(
                startMs = before.confirmedUntilMs,
                endMs = next?.observation?.observedAtMs ?: now,
                reason = "stream_gap",
            )
        }
        return null
    }


    private fun buildObservation(
        frame: HelperFrame,
        observationId: Long,
        frameId: Long,
        observedAtMs: Long,
        effectiveHash: String,
        source: ObservationSource,
        actionable: Boolean,
    ): VisualObservation = VisualObservation(
        observationId = observationId,
        frameId = frameId,
        sessionGen = sessionGen,
        actionEpoch = actionEpoch,
        observedAtMs = observedAtMs,
        helperTsMs = frame.tsMs,
        captureMs = frame.captureMs.coerceAtLeast(0L),
        foregroundHwnd = frame.foregroundHwnd,
        deliveryMs = if (frame.completedMs != null) {
            (System.currentTimeMillis() - frame.completedMs).coerceAtLeast(0L)
        } else if (frame.tsMs >= EPOCH_MS_THRESHOLD) {
            // The helper now stamps cursor and pixels together, before JPEG encoding.
            (System.currentTimeMillis() - frame.tsMs - frame.captureMs).coerceAtLeast(0L)
        } else 0L,
        monitorIndex = frame.monitorIndex,
        originX = frame.originX,
        originY = frame.originY,
        screenWidth = frame.screenWidth,
        screenHeight = frame.screenHeight,
        imageWidth = frame.imageWidth,
        imageHeight = frame.imageHeight,
        activeWindow = frame.activeWindow,
        activeProcess = frame.activeProcess,
        cursorX = frame.cursorX,
        cursorY = frame.cursorY,
        tileHashes = frame.tileHashes,
        hash = effectiveHash,
        backend = frame.backend,
        source = source,
        actionable = actionable,
        windows = frame.windows,
        monitors = frame.monitors,
    )

    private fun publishStateLocked() {
        val activeConsent = consented && !revoked && !closed && consentPredicate()
        _state.value = VisualObserverState(
            observing = observing && activeConsent,
            hasConsent = activeConsent,
            streamActive = streamActive && activeConsent,
            sessionGen = sessionGen,
            actionEpoch = actionEpoch,
            latestObservation = currentObservation,
            lastConfirmedAtMs = lastConfirmedAtMs,
            openGapSinceMs = openGapSinceMs,
            knownMonitors = knownMonitors,
            framesObserved = framesObserved,
            targetedSnapshots = targetedSnapshots,
            gapsRecorded = gaps.size + if (openGapSinceMs != null) 1 else 0,
            lastSharedFrameId = lastSharedFrameId,
            lastSharedHash = lastSharedHash,
        )
    }

    private data class PreDecisionState(
        val sessionGen: Long,
        val observation: VisualObservation?,
        val lastConfirmedAtMs: Long?,
        val needsRefresh: Boolean,
        val streamHealthy: Boolean,
    )

    companion object {
        private const val EPOCH_MS_THRESHOLD = 1_000_000_000_000L

        /** Computes remaining wait time after subtracting elapsed time since [frameCapturedAtMs]. */
        fun remainingDelayMs(
            requestedMs: Long,
            frameCapturedAtMs: Long,
            nowMs: Long = System.currentTimeMillis(),
        ): Long {
            if (requestedMs <= 0L) return 0L
            if (frameCapturedAtMs <= 0L) return requestedMs
            val elapsed = (nowMs - frameCapturedAtMs).coerceAtLeast(0L)
            return (requestedMs - elapsed).coerceAtLeast(0L)
        }

        private fun formatDurationShort(durationMs: Long): String {
            val ms = durationMs.coerceAtLeast(0L)
            return when {
                ms < 1_000L -> "${ms}ms"
                ms % 1_000L == 0L -> "${ms / 1_000L}s"
                ms < 10_000L -> String.format(java.util.Locale.US, "%.1fs", ms / 1_000.0)
                else -> "${ms / 1_000L}s"
            }
        }

        private fun decodeValidJpeg(jpegB64: String, maxBytes: Int): ByteArray? {
            val trimmed = jpegB64.trim()
            if (trimmed.isEmpty()) return null
            if ((trimmed.length.toLong() * 3L) / 4L > maxBytes.toLong() + 4L) return null
            val bytes = runCatching { Base64.getDecoder().decode(trimmed) }.getOrNull() ?: return null
            if (bytes.isEmpty() || bytes.size > maxBytes) return null
            return bytes
        }

        private fun computeFastHash(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = CharArray(16)
            val alphabet = "0123456789abcdef"
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                hex[i * 2] = alphabet[b ushr 4]
                hex[i * 2 + 1] = alphabet[b and 0x0F]
            }
            return String(hex)
        }

        private fun formatChangeDetail(
            kind: VisualChangeKind,
            previous: VisualObservation?,
            current: VisualObservation,
        ): String = when (kind) {
            VisualChangeKind.Initial ->
                "Started observing monitor ${current.monitorIndex} (${current.activeWindow.ifBlank { current.activeProcess.ifBlank { "desktop" } }})"
            VisualChangeKind.WindowMovedMonitor ->
                "'${current.activeWindow}' moved from monitor ${previous?.monitorIndex} to monitor ${current.monitorIndex}"
            VisualChangeKind.MonitorChanged ->
                "Switched focus from monitor ${previous?.monitorIndex} to monitor ${current.monitorIndex} (${current.activeWindow.ifBlank { "desktop" }})"
            VisualChangeKind.ActiveWindowChanged ->
                "Active window changed to '${current.activeWindow.ifBlank { current.activeProcess }}' on monitor ${current.monitorIndex}"
            VisualChangeKind.PixelsChanged ->
                "Screen updated on monitor ${current.monitorIndex} (${current.activeWindow.ifBlank { "desktop" }})"
            VisualChangeKind.GapDetected -> "Observation gap detected"
            VisualChangeKind.GapRecovered -> "Observation resumed"
        }

        private fun buildPromptSummary(
            obs: VisualObservation?,
            now: Long,
            confirmedUnchanged: Boolean,
            recentChanges: List<VisualChangeEvent>,
            gaps: List<VisualGap>,
            openGapSince: Long?,
        ): String = buildString {
            if (obs == null) {
                append("No screen frame captured yet.")
            } else {
                append("Screen: Monitor ").append(obs.monitorIndex)
                if (obs.activeWindow.isNotBlank()) {
                    append(", window '").append(obs.activeWindow.take(64)).append("'")
                }
                if (obs.activeProcess.isNotBlank()) {
                    append(" (").append(obs.activeProcess.take(32)).append(")")
                }
                append(", cursor (").append(obs.cursorX).append(",").append(obs.cursorY).append(")")
                append(", age ").append(obs.ageMs(now)).append("ms")
                if (obs.captureMs > 0L) append(" (cap ").append(obs.captureMs).append("ms)")
                if (confirmedUnchanged) append(" [unchanged]")
                append(".")
            }
            val notable = recentChanges.filter { it.kind != VisualChangeKind.Initial }.takeLast(3)
            if (notable.isNotEmpty()) {
                append(" Recent: ")
                append(notable.joinToString("; ") { ev ->
                    val ago = (now - ev.tsMs).coerceAtLeast(0L)
                    "${ago}ms ago ${ev.detail}"
                })
                append(".")
            }
            if (openGapSince != null) {
                val dur = (now - openGapSince).coerceAtLeast(0L)
                append(" Warning: active observation gap (${dur}ms missing).")
            } else if (gaps.isNotEmpty()) {
                val lastGap = gaps.last()
                val ago = (now - lastGap.endMs).coerceAtLeast(0L)
                append(" Note: ${lastGap.durationMs}ms gap ended ${ago}ms ago (${lastGap.reason}).")
            }
        }.take(420)
    }
}
