package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVisualObserverTest {

    private class SyntheticLiveHelper : LiveHelper {
        private val _events = MutableSharedFlow<HelperEvent>(extraBufferCapacity = 64)
        override val events: SharedFlow<HelperEvent> = _events.asSharedFlow()
        override var isRunning: Boolean = true

        val streamStartCalls = CopyOnWriteArrayList<StreamStartCall>()
        val streamStopCount = CopyOnWriteArrayList<Long>()
        val snapshotCalls = CopyOnWriteArrayList<SnapshotCall>()
        val cursorInfoCalls = CopyOnWriteArrayList<Long>()
        val ringGetCalls = CopyOnWriteArrayList<Long>()
        val inputCalls = CopyOnWriteArrayList<String>()

        var streamRunningNow: Boolean = false
        var startStreamEntered: CompletableDeferred<Unit>? = null
        var startStreamGate: CompletableDeferred<Unit>? = null
        var failStartStream: Boolean = false
        var failSnapshot: Boolean = false
        var failCursorInfo: Boolean = false

        var snapshotHandler: (SnapshotCall) -> HelperFrame = { call ->
            syntheticFrame(
                frameId = 900L + snapshotCalls.size,
                monitorIndex = call.monitor ?: 0,
                activeWindow = "Snapshot Window",
                activeProcess = "app.exe",
                payload = byteArrayOf(42, (call.monitor ?: 0).toByte()),
                includeWindows = call.includeWindows,
            )
        }
        var cursorHandler: () -> HelperCursorInfo = {
            HelperCursorInfo(
                x = 400,
                y = 300,
                monitorIndex = 0,
                activeWindowMonitor = 0,
                activeWindow = "Editor",
                activeProcess = "code.exe",
            )
        }
        val ringFrames = LinkedHashMap<Long, HelperFrame>()

        data class StreamStartCall(val maxWidth: Int, val quality: Int, val intervalMs: Long, val ringSeconds: Long)
        data class SnapshotCall(val maxWidth: Int, val quality: Int, val includeWindows: Boolean, val monitor: Int?)

        fun emit(event: HelperEvent) {
            assertTrue("Event buffer should accept synthetic event", _events.tryEmit(event))
        }

        override suspend fun start(): Boolean {
            isRunning = true
            return true
        }

        override suspend fun configure(hotkey: String, inkRgb: Int, bgRgb: Int, accentRgb: Int) {}

        override suspend fun setActing(acting: Boolean, gen: Long?) {
            inputCalls.add("setActing:$acting")
        }

        override suspend fun cancel(gen: Long?) {
            inputCalls.add("cancel")
        }

        override suspend fun startStream(maxWidth: Int, quality: Int, intervalMs: Long, ringSeconds: Long) {
            streamStartCalls.add(StreamStartCall(maxWidth, quality, intervalMs, ringSeconds))
            startStreamEntered?.complete(Unit)
            startStreamGate?.await()
            if (failStartStream) error("start_stream failed")
            streamRunningNow = true
        }

        override suspend fun stopStream() {
            streamStopCount.add(System.nanoTime())
            streamRunningNow = false
        }

        override suspend fun snapshot(
            maxWidth: Int,
            quality: Int,
            includeWindows: Boolean,
            monitor: Int?,
        ): HelperFrame {
            val call = SnapshotCall(maxWidth, quality, includeWindows, monitor)
            snapshotCalls.add(call)
            if (failSnapshot) error("snapshot failed")
            return snapshotHandler(call)
        }

        override suspend fun ringList(limit: Int): List<HelperRingMeta> =
            ringFrames.values.reversed().take(limit).map {
                HelperRingMeta(
                    frameId = it.frameId,
                    tsMs = it.tsMs,
                    monitorIndex = it.monitorIndex,
                    activeWindow = it.activeWindow,
                    activeProcess = it.activeProcess,
                    imageWidth = it.imageWidth,
                    imageHeight = it.imageHeight,
                    bytes = it.jpegB64.length,
                )
            }

        override suspend fun ringGet(frameId: Long): HelperFrame {
            ringGetCalls.add(frameId)
            return ringFrames[frameId] ?: error("frame $frameId not found")
        }

        override suspend fun cursorInfo(): HelperCursorInfo {
            cursorInfoCalls.add(System.nanoTime())
            if (failCursorInfo) error("cursor_info failed")
            return cursorHandler()
        }

        override suspend fun listWindows(): List<HelperWindow> = emptyList()
        override suspend fun move(x: Int, y: Int, speed: CursorSpeed, gen: Long?) { inputCalls.add("move") }
        override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) { inputCalls.add("click") }
        override suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, button: String, speed: CursorSpeed, gen: Long?) { inputCalls.add("drag") }
        override suspend fun scroll(dx: Int, dy: Int, x: Int?, y: Int?, gen: Long?) { inputCalls.add("scroll") }
        override suspend fun typeText(text: String, gen: Long?) { inputCalls.add("type") }
        override suspend fun press(chord: String, gen: Long?) { inputCalls.add("press") }
        override suspend fun focusWindow(query: String, gen: Long?): HelperWindow {
            inputCalls.add("focus")
            error("not used")
        }
        override suspend fun overlayUpdate(
            state: String,
            caption: String,
            targetX: Int?,
            targetY: Int?,
            fromX: Int?,
            fromY: Int?,
            highlight: IntArray?,
            countdownMs: Long?,
            countdownTotalMs: Long?,
            subPill: String?,
            bubbleText: String?,
            bubbleTyping: Boolean?,
            monitor: Int?,
        ) {}
        override suspend fun overlayClear() {}
        override fun close() {
            isRunning = false
            streamRunningNow = false
        }
    }

    private companion object {
        fun syntheticFrame(
            frameId: Long,
            tsMs: Long = 10_000L + frameId,
            monitorIndex: Int = 0,
            activeWindow: String = "Editor",
            activeProcess: String = "code.exe",
            cursorX: Int = 640,
            cursorY: Int = 360,
            hash: String = "",
            captureMs: Long = 8L,
            payload: ByteArray = byteArrayOf(1, 2, 3, frameId.toByte()),
            includeWindows: Boolean = false,
            monitors: List<HelperMonitor>? = null,
        ): HelperFrame = HelperFrame(
            frameId = frameId,
            tsMs = tsMs,
            monitorIndex = monitorIndex,
            originX = monitorIndex * 1920,
            originY = 0,
            screenWidth = 1920,
            screenHeight = 1080,
            imageWidth = 960,
            imageHeight = 540,
            activeWindow = activeWindow,
            activeProcess = activeProcess,
            cursorX = cursorX,
            cursorY = cursorY,
            hash = hash,
            captureMs = captureMs,
            backend = "dxgi",
            jpegB64 = Base64.getEncoder().encodeToString(payload),
            windows = if (includeWindows) {
                listOf(
                    HelperWindow(
                        hwnd = frameId,
                        title = activeWindow,
                        process = activeProcess,
                        x = monitorIndex * 1920,
                        y = 0,
                        width = 1200,
                        height = 800,
                        monitorIndex = monitorIndex,
                        focused = true,
                    ),
                )
            } else {
                null
            },
            monitors = monitors,
        )
    }

    @Test
    fun optInConsentRequiredAndObserverNeverTouchesInputRpcs() = runTest {
        var time = 1_000L
        val helper = SyntheticLiveHelper()
        val recall = ScreenRecall { time }
        recall.changed(byteArrayOf(9, 9))

        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            recall = recall,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )

        assertFalse(observer.isObserving)
        assertFalse(observer.hasConsent)
        assertNull(observer.latestObservation())
        assertTrue(helper.streamStartCalls.isEmpty())
        assertTrue(helper.snapshotCalls.isEmpty())

        val noConsentCtx = observer.decisionContext(includeImage = true)
        assertFalse(noConsentCtx.observing)
        assertNull(noConsentCtx.observation)
        assertNull(noConsentCtx.imageJpeg)
        assertTrue(helper.snapshotCalls.isEmpty())

        val deniedRecall = observer.recallSecondsAgo(0)
        assertTrue(deniedRecall is VisualRecallResult.Missing)
        assertEquals(MissingRecallReason.NoConsent, (deniedRecall as VisualRecallResult.Missing).reason)

        // Starting with consent = false refuses to start and clears any bound recall.
        assertFalse(observer.start(consent = false))
        assertNull(recall.at(0))
        assertTrue(helper.streamStartCalls.isEmpty())
        assertTrue(helper.inputCalls.isEmpty())
    }

    @Test
    fun changedFrameStreamEliminatesOneHertzBottleneckWithoutRedundantSnapshotsOrUploads() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val recall = ScreenRecall { time }
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            recall = recall,
            config = VisualObserverConfig(
                streamIntervalMs = 100L,
                decisionMaxAgeMs = 150L,
                heartbeatIntervalMs = 0L,
            ),
            nowMs = { time },
        )

        assertTrue(observer.start(consent = true))
        assertEquals(1, helper.streamStartCalls.size)
        assertEquals(100L, helper.streamStartCalls.single().intervalMs)

        // Simulate 8 screen changes inside 1 second (1 Hz polling would see at most 1 and average ~500 ms stale).
        val changeTimes = listOf(100L, 220L, 340L, 470L, 590L, 710L, 830L, 950L)
        val observedAges = mutableListOf<Long>()
        val baseline1HzAges = mutableListOf<Long>()
        var last1HzSample = 0L

        for ((idx, changeAt) in changeTimes.withIndex()) {
            time = changeAt
            helper.emit(
                HelperEvent.FrameChanged(
                    syntheticFrame(
                        frameId = idx + 1L,
                        captureMs = 8L,
                        activeWindow = "Target #$idx",
                        payload = byteArrayOf(10, idx.toByte()),
                    ),
                ),
            )
            runCurrent()

            // Decision arrives 30 ms after the screen changed.
            time = changeAt + 30L
            if (time - last1HzSample >= 1_000L) last1HzSample = (time / 1_000L) * 1_000L
            baseline1HzAges += (time - last1HzSample)

            val ctx = observer.decisionContext(includeImage = false)
            assertTrue(ctx.observing)
            val obs = checkNotNull(ctx.observation)
            assertEquals(idx + 1L, obs.frameId)
            assertTrue(ctx.timing.usedCachedStreamFrame)
            assertEquals(30L, ctx.timing.sourceAgeMs)
            assertEquals(8L, ctx.timing.captureMs)
            assertEquals(0L, ctx.timing.fetchMs)
            // Zero image bytes returned or decoded for upload unless explicitly requested.
            assertNull(ctx.helperFrame)
            assertNull(ctx.recalledFrame)
            assertNull(ctx.imageJpeg)
            observedAges += obs.totalVisualAgeMs(time)
        }

        // Zero targeted snapshots were needed during the fresh changed-frame burst.
        assertTrue(helper.snapshotCalls.isEmpty())
        assertTrue(helper.inputCalls.isEmpty())
        assertTrue("Every decision visual age must stay <= 150ms, got $observedAges", observedAges.all { it <= 150L })
        val meanFreshAge = observedAges.average()
        val mean1HzAge = baseline1HzAges.average()
        assertTrue(
            "Changed-frame mean age (${meanFreshAge}ms) should be far below 1Hz baseline (${mean1HzAge}ms)",
            meanFreshAge < 50.0 && mean1HzAge > 450.0,
        )
        observer.close()
    }

    @Test
    fun disappearingWarningIsRecallableAtOriginalTimeAndNeverActionable() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val recall = ScreenRecall { time }
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            recall = recall,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        val normalBytes = byteArrayOf(1, 1, 1)
        val warningBytes = byteArrayOf(9, 9, 9)

        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1, activeWindow = "Deploy", payload = normalBytes)))
        runCurrent()

        // Warning flashes for 250 ms at t=1000..1250 and disappears before the next 1 Hz tick at t=2000.
        time = 1_000L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 2, activeWindow = "Deploy", payload = warningBytes)))
        runCurrent()

        time = 1_250L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 3, activeWindow = "Deploy", payload = normalBytes)))
        runCurrent()

        // At t=2000, user asks: "What was that warning a second ago?"
        time = 2_000L
        val recalledSec = observer.recallSecondsAgo(1)
        assertTrue(recalledSec is VisualRecallResult.Found)
        val foundSec = recalledSec as VisualRecallResult.Found
        assertArrayEquals(warningBytes, foundSec.frame.jpeg)
        val foundObs = checkNotNull(foundSec.observation)
        assertFalse("Recalled frame must never be marked actionable", foundObs.actionable)
        assertEquals(ObservationSource.Recall, foundObs.source)

        // Sub-second timestamp recall and frameId recall both find the transient warning locally.
        val recalledAt = observer.recallAt(1_080L)
        assertTrue(recalledAt is VisualRecallResult.Found)
        assertArrayEquals(warningBytes, (recalledAt as VisualRecallResult.Found).frame.jpeg)
        assertEquals(80L, recalledAt.deltaMs)

        val byId = observer.recallFrameById(2L, allowHelperRingFallback = false)
        assertTrue(byId is VisualRecallResult.Found)
        assertArrayEquals(warningBytes, (byId as VisualRecallResult.Found).frame.jpeg)
        assertTrue(helper.ringGetCalls.isEmpty())

        // Trying to authorize a live input action with a recalled observation is rejected.
        val validation = observer.validateForAction(foundObs)
        assertTrue(validation is ActionVisualValidation.Stale)
        assertEquals(
            StaleVisualReason.HistoricalRecallNotActionable,
            (validation as ActionVisualValidation.Stale).reason,
        )

        // Recent change feed captures the transient flash for "what changed since I last looked?".
        val changes = observer.recentChanges(sinceMs = 900L)
        assertEquals(2, changes.size)
        assertEquals(VisualChangeKind.PixelsChanged, changes[0].kind)
        assertEquals(2L, changes[0].frameId)
        assertEquals(3L, changes[1].frameId)
        observer.close()
    }

    @Test
    fun movingTargetFreshnessWaitBudgetAndTargetedRefresh() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(
                decisionMaxAgeMs = 150L,
                actionMaxAgeMs = 200L,
                heartbeatIntervalMs = 0L,
            ),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        time = 100L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1, captureMs = 15L, payload = byteArrayOf(1))))
        runCurrent()
        val obs1 = checkNotNull(observer.latestObservation())

        // 50 ms later: still fresh; requested 200 ms wait accounts for 50 ms elapsed + 15 ms capture = 65 ms.
        time = 150L
        val valid = observer.validateForAction(obs1, maxAgeMs = 150L)
        assertTrue(valid is ActionVisualValidation.Valid)
        assertEquals(50L, (valid as ActionVisualValidation.Valid).ageMs)
        assertEquals(65L, valid.totalVisualAgeMs)
        assertEquals(135L, observer.remainingDelayMs(200L, obs1))

        // Target moves at t=170 -> strict rejectIfScreenChanged invalidates obs1 immediately.
        time = 170L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 2, captureMs = 10L, payload = byteArrayOf(2))))
        runCurrent()
        val staleChanged = observer.validateForAction(obs1, maxAgeMs = 200L, rejectIfScreenChanged = true)
        assertEquals(StaleVisualReason.ScreenChanged, (staleChanged as ActionVisualValidation.Stale).reason)

        // At t=400, obs2 is 230 ms old -> too old for action and triggers targeted snapshot when unchanged reuse is disabled.
        time = 400L
        val obs2 = checkNotNull(observer.latestObservation())
        val tooOld = observer.validateForAction(obs2, maxAgeMs = 200L)
        assertEquals(StaleVisualReason.TooOld, (tooOld as ActionVisualValidation.Stale).reason)

        val freshCtx = observer.decisionContext(
            freshness = VisualFreshnessPolicy.PreferFreshStream(maxAgeMs = 150L, allowConfirmedUnchanged = false),
            includeWindows = true,
        )
        assertEquals(1, helper.snapshotCalls.size)
        assertFalse(freshCtx.timing.usedCachedStreamFrame)
        assertNotNull(freshCtx.observation?.windows)
        assertEquals(0L, freshCtx.timing.sourceAgeMs)
        observer.close()
    }

    @Test
    fun windowMovedBetweenMonitorsTriggersTargetedSnapshotAndInvalidatesOldMonitorAction() = runTest {
        var time = 100L
        val helper = SyntheticLiveHelper()
        val mon0 = HelperMonitor(index = 0, primary = true, x = 0, y = 0, width = 1920, height = 1080)
        val mon1 = HelperMonitor(index = 1, primary = false, x = 1920, y = 0, width = 1920, height = 1080)
        helper.snapshotHandler = { call ->
            syntheticFrame(
                frameId = 50L,
                monitorIndex = call.monitor ?: 1,
                activeWindow = "Proposal.docx",
                activeProcess = "winword.exe",
                payload = byteArrayOf(7, 8, 9),
                includeWindows = call.includeWindows,
                monitors = listOf(mon0, mon1),
            )
        }

        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        helper.emit(
            HelperEvent.FrameChanged(
                syntheticFrame(
                    frameId = 10L,
                    monitorIndex = 0,
                    activeWindow = "Proposal.docx",
                    activeProcess = "winword.exe",
                    payload = byteArrayOf(1, 2, 3),
                ),
            ),
        )
        runCurrent()
        val obsMon0 = checkNotNull(observer.latestObservation())

        // Native event lane pushes lightweight cursor/window metadata showing Proposal.docx moved to monitor 1.
        time = 140L
        val drifted = observer.ingestCursorInfo(
            HelperCursorInfo(
                x = 2400,
                y = 400,
                monitorIndex = 1,
                activeWindowMonitor = 1,
                activeWindow = "Proposal.docx",
                activeProcess = "winword.exe",
                monitors = listOf(mon0, mon1),
            ),
        )
        assertTrue(drifted)
        val staleMon = observer.validateForAction(obsMon0, expectedMonitor = 0)
        assertEquals(StaleVisualReason.MonitorChanged, (staleMon as ActionVisualValidation.Stale).reason)

        // Decision targeting monitor 1 refuses monitor 0 cache and takes a targeted snapshot of monitor 1.
        val ctx = observer.decisionContext(targetMonitor = 1, includeWindows = true)
        assertEquals(1, helper.snapshotCalls.size)
        assertEquals(1, helper.snapshotCalls.single().monitor)
        assertEquals(1, ctx.observation?.monitorIndex)
        assertEquals("Proposal.docx", ctx.observation?.activeWindow)
        assertTrue(observer.recentChanges().any { it.kind == VisualChangeKind.WindowMovedMonitor })
        observer.close()
    }

    @Test
    fun implicitAndExplicitGapsStayMissingEvenAfterSameScreenReturns() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val recall = ScreenRecall { time }
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            recall = recall,
            config = VisualObserverConfig(gapThresholdMs = 1_600L, heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        val screenA = byteArrayOf(5, 5, 5)
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1, payload = screenA)))
        runCurrent()

        // Within 1600 ms coverage window -> covered.
        time = 1_600L
        assertTrue(observer.recallAt(1_600L) is VisualRecallResult.Found)

        // Past 1600 ms without any frame or heartbeat -> missing.
        time = 1_601L
        val justExpired = observer.recallAt(1_601L)
        assertTrue(justExpired is VisualRecallResult.Missing)
        assertEquals(MissingRecallReason.CaptureGap, (justExpired as VisualRecallResult.Missing).reason)

        // Same screen returns at t=5000 -> gap [1601, 5000) MUST remain missing, while t=0 remains recallable!
        time = 5_000L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 2, payload = screenA)))
        runCurrent()

        val insideGapSec = observer.recallSecondsAgo(2) // t=3000
        assertTrue(insideGapSec is VisualRecallResult.Missing)
        assertEquals(MissingRecallReason.CaptureGap, (insideGapSec as VisualRecallResult.Missing).reason)
        assertEquals(1_601L, insideGapSec.gap?.startMs)
        assertEquals(5_000L, insideGapSec.gap?.endMs)

        val beforeGapSec = observer.recallSecondsAgo(5) // t=0
        assertTrue(beforeGapSec is VisualRecallResult.Found)
        assertArrayEquals(screenA, (beforeGapSec as VisualRecallResult.Found).frame.jpeg)

        // Explicit disconnect gap at t=6000 -> even after recovery at t=7000, t=6000 stays missing.
        val obsAt5000 = checkNotNull(observer.latestObservation())
        time = 6_000L
        helper.emit(HelperEvent.Disconnected(exitCode = 1))
        runCurrent()
        assertEquals(
            StaleVisualReason.InterruptedByControlChange,
            (observer.validateForAction(obsAt5000, maxAgeMs = 5_000L) as ActionVisualValidation.Stale).reason,
        )

        time = 7_000L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 3, payload = screenA)))
        runCurrent()

        val disconnectMoment = observer.recallSecondsAgo(1) // t=6000
        assertTrue(disconnectMoment is VisualRecallResult.Missing)
        assertEquals(MissingRecallReason.CaptureGap, (disconnectMoment as VisualRecallResult.Missing).reason)
        assertEquals("helper_disconnected", disconnectMoment.gap?.reason)

        // Oversized or blank JPEG creates an explicit gap and never pollutes recall.
        time = 8_000L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 4, payload = byteArrayOf())))
        runCurrent()
        val blankGap = observer.recallSecondsAgo(0)
        assertTrue(blankGap is VisualRecallResult.Missing)
        assertEquals(MissingRecallReason.CaptureGap, (blankGap as VisualRecallResult.Missing).reason)
        observer.close()
    }

    @Test
    fun staticScreenHeartbeatMaintainsContinuousRecallWithZeroSnapshotsAndDetectsFailureGaps() =
        runTest(StandardTestDispatcher()) {
            val helper = SyntheticLiveHelper()
            val recall = ScreenRecall { testScheduler.currentTime }
            val observer = LiveVisualObserver(
                helper = helper,
                scope = backgroundScope,
                recall = recall,
                config = VisualObserverConfig(
                    heartbeatIntervalMs = 1_000L,
                    gapThresholdMs = 1_600L,
                    recallRepeatMinIntervalMs = 800L,
                ),
                nowMs = { testScheduler.currentTime },
            )
            assertTrue(observer.start(consent = true))

            val staticScreen = byteArrayOf(21, 22, 23)
            helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1, activeWindow = "Editor", payload = staticScreen)))
            runCurrent()

            // Advance 5 seconds on an unchanged screen: heartbeat probes cursorInfo(), takes zero snapshots,
            // keeps ScreenRecall continuous with zero gaps.
            advanceTimeBy(5_000L)
            runCurrent()

            assertTrue(helper.snapshotCalls.isEmpty())
            assertTrue("Expected lightweight cursorInfo heartbeats", helper.cursorInfoCalls.size >= 4)
            assertTrue(observer.recordedGaps().isEmpty())

            val recalled3s = observer.recallSecondsAgo(3)
            assertTrue(recalled3s is VisualRecallResult.Found)
            assertArrayEquals(staticScreen, (recalled3s as VisualRecallResult.Found).frame.jpeg)

            val ctx = observer.decisionContext(
                freshness = VisualFreshnessPolicy.PreferFreshStream(maxAgeMs = 150L, allowConfirmedUnchanged = true),
            )
            assertTrue(ctx.timing.usedCachedStreamFrame)
            assertTrue(ctx.confirmedUnchanged)
            assertTrue(helper.snapshotCalls.isEmpty())

            // When cursorInfo() fails, heartbeat immediately marks an explicit gap instead of fabricating continuity.
            helper.failCursorInfo = true
            advanceTimeBy(1_000L)
            runCurrent()
            val gaps = observer.recordedGaps()
            assertTrue(gaps.any { it.reason == "heartbeat_failed" })
            observer.close()
        }

    @Test
    fun takeoverAndControlChangesInvalidateInputGrantsWhilePreservingReadOnlyRecall() = runTest {
        var time = 1_000L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1, payload = byteArrayOf(7, 7))))
        runCurrent()
        val obs = checkNotNull(observer.latestObservation())
        assertTrue(observer.validateForAction(obs) is ActionVisualValidation.Valid)

        time = 1_040L
        helper.emit(HelperEvent.UserTakeover(reason = "mouse", tsMs = time))
        runCurrent()

        val afterTakeover = observer.validateForAction(obs)
        assertEquals(
            StaleVisualReason.InterruptedByControlChange,
            (afterTakeover as ActionVisualValidation.Stale).reason,
        )
        // Read-only recall still answers contextual questions.
        assertTrue(observer.recallSecondsAgo(0) is VisualRecallResult.Found)

        // Fresh post-takeover observation becomes valid again.
        time = 1_080L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 2, payload = byteArrayOf(8, 8))))
        runCurrent()
        val fresh = checkNotNull(observer.latestObservation())
        assertTrue(observer.validateForAction(fresh) is ActionVisualValidation.Valid)

        // Explicit steering invalidation also invalidates prior observation.
        observer.invalidateActions("goal_changed")
        assertEquals(
            StaleVisualReason.InterruptedByControlChange,
            (observer.validateForAction(fresh) as ActionVisualValidation.Stale).reason,
        )
        observer.close()
    }

    @Test
    fun imageAttachmentIsOptInDefensiveAndDeduplicatedAgainstRepeatedUploads() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        val frameBytes = byteArrayOf(11, 22, 33)
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1, hash = "h1", payload = frameBytes)))
        runCurrent()

        val firstCtx = observer.decisionContext(includeImage = true)
        assertTrue(firstCtx.changedSinceLastShared)
        assertNotNull(firstCtx.helperFrame)
        val returnedBytes = checkNotNull(firstCtx.imageJpeg)
        assertArrayEquals(frameBytes, returnedBytes)
        // Mutating caller's copy cannot mutate internal observer memory.
        returnedBytes[0] = 99
        assertArrayEquals(frameBytes, observer.decisionContext(includeImage = true).imageJpeg)

        observer.markFrameShared(checkNotNull(firstCtx.observation))
        assertFalse(observer.shouldShareImage(firstCtx.observation))
        assertFalse(observer.decisionContext(includeImage = false).changedSinceLastShared)

        // New frame with identical hash still reports unchanged; different hash flips back to true.
        time = 50L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 2, hash = "h1", payload = frameBytes)))
        runCurrent()
        assertFalse(observer.decisionContext().changedSinceLastShared)

        time = 100L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 3, hash = "h2", payload = byteArrayOf(44, 55, 66))))
        runCurrent()
        assertTrue(observer.decisionContext().changedSinceLastShared)
        observer.close()
    }

    @Test
    fun closeAndRevokeConsentClearMemoryFenceNativeRingAndBlockLateOrRacingStarts() = runTest {
        var time = 1_000L
        val helper = SyntheticLiveHelper()
        val recall = ScreenRecall { time }
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            recall = recall,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )

        // 1. In-flight start() racing with close() cannot leave helper streaming.
        helper.startStreamEntered = CompletableDeferred()
        helper.startStreamGate = CompletableDeferred()
        val racingStart = async { observer.start(consent = true) }
        helper.startStreamEntered!!.await()
        observer.close()
        helper.startStreamGate!!.complete(Unit)
        assertFalse(racingStart.await())
        runCurrent()
        assertFalse(helper.streamRunningNow)
        assertTrue(observer.isClosed)
        assertFalse(observer.isObserving)
        assertEquals(1, helper.streamStopCount.size)

        // 2. Late start() after close() is immediately rejected without touching helper.startStream.
        val startsBeforeLate = helper.streamStartCalls.size
        assertFalse(observer.start(consent = true))
        assertEquals(startsBeforeLate, helper.streamStartCalls.size)

        // 3. Separate reusable observer: revokeConsent() clears recall, fences old native ring frames,
        //    blocks late start() until explicit grantConsent(), and rejects stale consentEpoch tokens.
        helper.startStreamEntered = null
        helper.startStreamGate = null
        val observer2 = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            recall = recall,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        val token1 = observer2.grantConsent()
        assertTrue(observer2.start(consent = true, consentEpoch = token1))
        val preRevokeFrame = syntheticFrame(frameId = 10L, payload = byteArrayOf(1, 2, 3))
        helper.ringFrames[10L] = preRevokeFrame
        helper.emit(HelperEvent.FrameChanged(preRevokeFrame))
        runCurrent()
        assertNotNull(recall.at(0))

        observer2.revokeConsent()
        assertNull("Bound ScreenRecall must be cleared on revokeConsent()", recall.at(0))
        assertFalse(helper.streamRunningNow)
        assertFalse("Late start() without re-grant must fail after revokeConsent()", observer2.start(consent = true))

        // Re-grant consent: stale token1 must still be rejected; fresh token2 succeeds.
        val token2 = observer2.grantConsent()
        assertFalse(observer2.start(consent = true, consentEpoch = token1))
        var liveConsentFlag = true
        assertTrue(
            observer2.start(
                consent = true,
                consentEpoch = token2,
                isConsentStillGranted = { liveConsentFlag },
            ),
        )

        // Native helper ring still holds pre-revocation frameId 10, but observer fences it out!
        val fencedOld = observer2.recallFrameById(10L, allowHelperRingFallback = true)
        assertTrue(fencedOld is VisualRecallResult.Missing)
        assertTrue(helper.ringGetCalls.isEmpty())

        // A genuinely new frameId > baseline (e.g. 25) CAN be retrieved via opt-in native ring fallback, non-actionable.
        helper.ringFrames[25L] = syntheticFrame(frameId = 25L, payload = byteArrayOf(77, 88))
        val allowedNew = observer2.recallFrameById(25L, allowHelperRingFallback = true)
        assertTrue(allowedNew is VisualRecallResult.Found)
        assertFalse((allowedNew as VisualRecallResult.Found).observation!!.actionable)
        assertEquals(ObservationSource.NativeRing, allowedNew.observation!!.source)

        // Flipping external consent predicate immediately blocks observation & recall.
        liveConsentFlag = false
        assertFalse(observer2.hasConsent)
        assertEquals(MissingRecallReason.NoConsent, (observer2.recallSecondsAgo(0) as VisualRecallResult.Missing).reason)
        observer2.close()
    }

    @Test
    fun localRecallTimelineAndChangeBuffersRemainStrictlyBounded() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(
                heartbeatIntervalMs = 0L,
                maxTimelineEntries = 10,
                maxLocalRecallImages = 4,
                maxLocalRecallBytes = 40,
                maxChangeEvents = 6,
                maxGaps = 3,
                recallChangeMinIntervalMs = 0L,
            ),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        // Push 12 distinct 10-byte frames: local recall image cap is 4 (40 bytes), change cap is 6.
        for (i in 1..12) {
            time += 100L
            helper.emit(
                HelperEvent.FrameChanged(
                    syntheticFrame(
                        frameId = i.toLong(),
                        payload = ByteArray(10) { i.toByte() },
                    ),
                ),
            )
            runCurrent()
        }

        // Oldest frames were evicted from local high-res recall; newest 4 remain.
        assertTrue(observer.recallFrameById(1L) is VisualRecallResult.Missing)
        assertTrue(observer.recallFrameById(8L) is VisualRecallResult.Missing)
        assertTrue(observer.recallFrameById(9L) is VisualRecallResult.Found)
        assertTrue(observer.recallFrameById(12L) is VisualRecallResult.Found)
        assertTrue(observer.recentChanges(limit = 50).size <= 6)

        // Push 5 explicit gaps -> capped at maxGaps = 3.
        repeat(5) { idx ->
            time += 200L
            observer.recordGap("gap_$idx")
            time += 200L
            helper.emit(
                HelperEvent.FrameChanged(
                    syntheticFrame(
                        frameId = 100L + idx,
                        payload = ByteArray(10) { (100 + idx).toByte() },
                    ),
                ),
            )
            runCurrent()
        }
        assertEquals(3, observer.recordedGaps().size)
        assertEquals("gap_2", observer.recordedGaps().first().reason)
        assertEquals("gap_4", observer.recordedGaps().last().reason)
        observer.close()
    }

    @Test
    fun snapshotFailureRecordsGapAndRefusesStaleFallbackWhenFreshSnapshotRequired() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1, monitorIndex = 0, payload = byteArrayOf(1, 2))))
        runCurrent()

        time = 200L
        helper.failSnapshot = true
        val ctx = observer.decisionContext(freshness = VisualFreshnessPolicy.RequireSnapshot, includeImage = true)
        assertTrue(ctx.observing)
        assertNull("Failed required snapshot must not silently serve an older frame", ctx.observation)
        assertNull(ctx.imageJpeg)
        assertTrue(ctx.gaps.any { it.reason == "snapshot_failed" })
        assertTrue(ctx.promptSummary.contains("observation gap", ignoreCase = true))
        observer.close()
    }

    @Test
    fun inFlightSnapshotDroppedIfClosedBeforeReturning() = runTest {
        var time = 100L
        val helper = SyntheticLiveHelper()
        val recall = ScreenRecall { time }
        val snapEntered = CompletableDeferred<Unit>()
        val snapGate = CompletableDeferred<Unit>()
        val racingHelper = object : LiveHelper by helper {
            override suspend fun snapshot(
                maxWidth: Int,
                quality: Int,
                includeWindows: Boolean,
                monitor: Int?,
            ): HelperFrame {
                snapEntered.complete(Unit)
                snapGate.await()
                return syntheticFrame(frameId = 77L, payload = byteArrayOf(9, 8, 7))
            }
        }

        val observer = LiveVisualObserver(
            helper = racingHelper,
            scope = backgroundScope,
            recall = recall,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertTrue(observer.start(consent = true))

        val pendingDecision = async {
            observer.decisionContext(freshness = VisualFreshnessPolicy.RequireSnapshot, includeImage = true)
        }
        snapEntered.await()
        observer.close()
        snapGate.complete(Unit)

        val ctx = pendingDecision.await()
        assertFalse(ctx.observing)
        assertNull(ctx.observation)
        assertNull(ctx.imageJpeg)
        assertNull("Late snapshot must never repopulate cleared ScreenRecall", recall.at(0))
    }

    @Test
    fun heartbeatDetectsWindowMovedMonitorAndCapturesTargetedMonitor() = runTest(StandardTestDispatcher()) {
        val helper = SyntheticLiveHelper()
        var activeMon = 0
        helper.cursorHandler = {
            HelperCursorInfo(
                x = if (activeMon == 0) 400 else 2300,
                y = 300,
                monitorIndex = activeMon,
                activeWindowMonitor = activeMon,
                activeWindow = "Proposal.docx",
                activeProcess = "winword.exe",
            )
        }
        helper.snapshotHandler = { call ->
            syntheticFrame(
                frameId = 88L,
                monitorIndex = call.monitor ?: activeMon,
                activeWindow = "Proposal.docx",
                activeProcess = "winword.exe",
                payload = byteArrayOf(5, 6, 7),
                includeWindows = call.includeWindows,
            )
        }

        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(heartbeatIntervalMs = 1_000L),
            nowMs = { testScheduler.currentTime },
        )
        assertTrue(observer.start(consent = true))

        helper.emit(
            HelperEvent.FrameChanged(
                syntheticFrame(
                    frameId = 1L,
                    monitorIndex = 0,
                    activeWindow = "Proposal.docx",
                    activeProcess = "winword.exe",
                    payload = byteArrayOf(1, 2, 3),
                ),
            ),
        )
        runCurrent()

        // Active window moves to monitor 1 without a stream event; next heartbeat detects drift and snapshots monitor 1.
        activeMon = 1
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(1, helper.snapshotCalls.size)
        assertEquals(1, helper.snapshotCalls.single().monitor)
        assertEquals(1, observer.latestObservation()?.monitorIndex)
        assertTrue(observer.recentChanges().any { it.kind == VisualChangeKind.WindowMovedMonitor })
        observer.close()
    }

    @Test
    fun bindRecallIsolatesConversationsAndClearsPreviousSession() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val recall1 = ScreenRecall { time }
        val recall2 = ScreenRecall { time }
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            recall = recall1,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )

        assertTrue(observer.start(consent = true))
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1L, payload = byteArrayOf(1, 2))))
        runCurrent()
        assertNotNull(recall1.at(0))

        // Swapping to conversation 2 stops conversation 1 and wipes recall1 without leaking into recall2.
        observer.bindRecall(recall2)
        runCurrent()
        assertFalse(observer.isObserving)
        assertNull(recall1.at(0))
        assertNull(recall2.at(0))

        assertTrue(observer.start(consent = true))
        time = 100L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 2L, payload = byteArrayOf(3, 4))))
        runCurrent()
        assertNull(recall1.at(0))
        assertArrayEquals(byteArrayOf(3, 4), recall2.at(0)?.jpeg)
        observer.close()
    }

    @Test
    fun freshFrameIfRecentReusesSub120MsLiveFrameAndRejectsStaleDriftedOrInvalidatedFrames() = runTest {
        var time = 1_000L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(heartbeatIntervalMs = 0L),
            nowMs = { time },
        )
        assertNull(observer.freshFrameIfRecent())
        assertTrue(observer.start(consent = true))

        helper.emit(
            HelperEvent.FrameChanged(
                syntheticFrame(
                    frameId = 10L,
                    monitorIndex = 0,
                    activeWindow = "GitHub - Issues",
                    includeWindows = true,
                    payload = byteArrayOf(1, 2, 3),
                ),
            ),
        )
        runCurrent()

        // 80 ms later: reusable with zero duplicate snapshot RPC!
        time = 1_080L
        val reused = observer.freshFrameIfRecent(maxAgeMs = 120L, targetMonitor = 0, requireWindows = true)
        assertNotNull(reused)
        assertEquals(10L, reused?.frameId)
        assertTrue(helper.snapshotCalls.isEmpty())

        // Wrong monitor rejected.
        assertNull(observer.freshFrameIfRecent(maxAgeMs = 120L, targetMonitor = 1))

        // Past 120 ms rejected.
        time = 1_125L
        assertNull(observer.freshFrameIfRecent(maxAgeMs = 120L))

        // Fresh frame invalidated by cursor window drift or takeover -> rejected.
        time = 2_000L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 11L, monitorIndex = 0, activeWindow = "GitHub", payload = byteArrayOf(4, 5))))
        runCurrent()
        assertNotNull(observer.freshFrameIfRecent(maxAgeMs = 120L))
        assertNull(observer.freshFrameIfRecent(maxAgeMs = 120L, requireWindows = true))

        time = 2_020L
        observer.ingestCursorInfo(HelperCursorInfo(x = 100, y = 100, monitorIndex = 0, activeWindowMonitor = 0, activeWindow = "Slack", activeProcess = "slack.exe"))
        assertNull("Newer window switch must reject cached frame", observer.freshFrameIfRecent(maxAgeMs = 120L))

        time = 2_100L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 12L, monitorIndex = 0, activeWindow = "Slack", payload = byteArrayOf(6, 7))))
        runCurrent()
        observer.invalidateActions("user_redirect")
        assertNull("Invalidated actionEpoch must reject cached frame", observer.freshFrameIfRecent(maxAgeMs = 120L))
        observer.close()
    }

    private fun lease(hwnd: Long = 7L, source: Long = 10L) = TurnLease(
        leaseId = 90, gen = 4, foregroundHwnd = hwnd, activeWindow = "Editor", activeProcess = "code.exe",
        maxSteps = 1, streamSource = source, streamAgeMs = 15, streamCursorX = -40, streamCursorY = 36,
    )

    @Test
    fun completedInputFencesQuestionsWindowsAndDelayedStreamPackets() = runTest {
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0L)) { 100L }
        assertTrue(observer.start(consent = true))
        val before = syntheticFrame(10, tsMs = 90, includeWindows = true, payload = byteArrayOf(1))
            .copy(foregroundHwnd = 10, maskedRegions = 0)
        helper.emit(HelperEvent.FrameChanged(FramePrivacy.acceptNative(before, false)))
        runCurrent()
        val pending = checkNotNull(observer.planningCandidate(0))
        assertNotNull(observer.planningFrame(pending, lease(hwnd = 10), 4))
        assertTrue(observer.decisionContext(includeWindows = true).timing.usedCachedStreamFrame)

        observer.inputCompleted(atMs = 100)
        // The helper finished encoding this packet after the key was released.
        helper.emit(HelperEvent.FrameChanged(before.copy(frameId = 11, tsMs = 99)))
        runCurrent()
        assertNull(observer.ingestFrame(before.copy(frameId = 11, tsMs = 100)))
        assertNull(observer.latestObservation())
        assertNull(observer.freshFrameIfRecent())
        assertNull(observer.planningCandidate(0))
        assertNull(observer.planningFrame(pending, lease(hwnd = 10), 4))
        assertNull(observer.decisionContext(VisualFreshnessPolicy.CachedOnly, includeImage = true).helperFrame)

        helper.snapshotHandler = { call ->
            syntheticFrame(12, tsMs = 101, activeWindow = "Preferences", payload = byteArrayOf(2),
                includeWindows = call.includeWindows)
        }
        val answer = observer.decisionContext(includeImage = true, includeWindows = true)
        assertFalse(answer.timing.usedCachedStreamFrame)
        assertEquals("Preferences", answer.helperFrame?.activeWindow)
        assertEquals("Preferences", answer.observation?.windows?.single()?.title)
        assertEquals(1, helper.snapshotCalls.size)
        observer.stop()
    }

    @Test
    fun aSnapshotStartedBeforeInputCannotBecomeTheCurrentAnswer() = runTest {
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0L)) { 100L }
        assertTrue(observer.start(consent = true))
        helper.snapshotHandler = {
            observer.inputCompleted(100)
            syntheticFrame(9, tsMs = 90, payload = byteArrayOf(1))
        }
        assertNull(observer.decisionContext(includeImage = true).helperFrame)
        assertNull(observer.latestObservation())
        observer.stop()
    }

    @Test
    fun planningUsesTheMaskInventoryAndRequiresAConfirmedImageAndMatchingLease() = runTest {
        var time = 0L
        val base = SyntheticLiveHelper()
        val helper = object : LiveHelper by base {
            override suspend fun listWindows(): List<HelperWindow> = error("Unexpected second inventory")
        }
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0L)) { time }
        assertTrue(observer.start(consent = true))
        val editor = HelperWindow(7L, "Editor", "code.exe", monitorIndex = 0, focused = true)
        val first = syntheticFrame(10L, captureMs = 165, payload = "masked stream".toByteArray())
            .copy(foregroundHwnd = 7L, windows = listOf(editor), maskedRegions = 2, completedMs = System.currentTimeMillis())
        base.emit(HelperEvent.FrameChanged(FramePrivacy.acceptNative(first, false)))
        runCurrent()
        assertNotNull(observer.freshFrameIfRecent())
        assertNull(observer.planningCandidate(targetMonitor = 1))
        time = 1_200
        assertNull(observer.freshFrameIfRecent())
        val candidate = checkNotNull(observer.planningCandidate(0))
        val frame = checkNotNull(observer.planningFrame(candidate, lease(), 4))
        assertEquals(first.tsMs, frame.tsMs)
        assertEquals(first.frameId, frame.frameId)
        assertEquals(-40, frame.cursorX)
        assertEquals(listOf(editor), frame.windows)
        assertTrue(base.snapshotCalls.isEmpty() && base.inputCalls.isEmpty())
        assertNull(observer.planningFrame(candidate, lease(8), 4))
        assertNull(observer.planningFrame(candidate, lease(), 5))
        assertNull(observer.planningFrame(candidate, lease(source = 9), 4))
        assertNull(observer.planningFrame(candidate, lease().copy(streamAgeMs = null), 4))
        assertNull(observer.planningFrame(candidate, lease().copy(streamAgeMs = 121), 4))
        assertNull(observer.planningFrame(candidate, lease().copy(allowHwndChange = true), 4))
        time += 106
        assertNull(observer.planningFrame(candidate, lease(), 4))

        val earlier = checkNotNull(observer.planningCandidate(0))
        observer.invalidateActions("steering", recheckIdleStream = true)
        assertNull(observer.planningFrame(earlier, lease(), 4))
        assertNull(observer.freshFrameIfRecent())
        val recheck = checkNotNull(observer.planningCandidate(0))
        assertNotNull(observer.planningFrame(recheck, lease().copy(gen = 5), 5))
        observer.invalidateActions()
        assertNull(observer.planningFrame(recheck, lease().copy(gen = 5), 5))
        assertNull(observer.planningCandidate(0))
        observer.close()
    }

    @Test
    fun noPlanningAcrossMissingProofWindowDriftOrAnInterveningFrame() = runTest {
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0L))
        assertTrue(observer.start(true))
        val editor = HelperWindow(7L, "Editor", "code.exe", focused = true)
        val raw = syntheticFrame(1, payload = "no proof for these bytes".toByteArray())
            .copy(foregroundHwnd = 7, maskedRegions = 0, windows = listOf(editor))
        helper.emit(HelperEvent.FrameChanged(raw))
        runCurrent()
        assertNull(observer.planningCandidate(0))
        val proven = FramePrivacy.acceptNative(raw.copy(frameId = 2, jpegB64 = "bWFza2Vk"), false)
        helper.emit(HelperEvent.FrameChanged(proven))
        runCurrent()
        val candidate = checkNotNull(observer.planningCandidate(0))
        helper.emit(HelperEvent.FrameChanged(proven.copy(frameId = 3, windows = listOf(editor.copy(hwnd = 8)))))
        runCurrent()
        assertNull(observer.planningFrame(candidate, lease(source = 2), 4))
        assertNull(observer.planningCandidate(0))
        helper.emit(HelperEvent.FrameChanged(proven.copy(frameId = 4, windows = null)))
        runCurrent()
        assertNull(observer.planningCandidate(0))
        helper.emit(HelperEvent.FrameChanged(proven.copy(frameId = 5)))
        runCurrent()
        observer.ingestCursorInfo(HelperCursorInfo(activeWindow = "Editor", activeProcess = "code.exe", foregroundHwnd = 8L))
        assertNull(observer.planningCandidate(0))
        helper.emit(HelperEvent.CaptureTransient("stream"))
        runCurrent()
        assertNull(observer.planningCandidate(0))
        observer.close()
    }

    @Test
    fun laterPlannerStepsReuseOnlyNewPostInputFramesAndRecentCursorProbes() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0)) { time }
        val display = HelperMonitor(0, width = 1920, height = 1080)
        val left = display.copy(index = 1, x = -1920)
        val frame = syntheticFrame(10, tsMs = 90, cursorX = -33, monitors = listOf(display, left))
            .copy(foregroundHwnd = 8, maskedRegions = 0, windows = listOf(HelperWindow(8, "Editor", "code.exe", focused = true)))
        FramePrivacy.acceptNative(frame, false)
        assertTrue(observer.start(true))
        helper.emit(HelperEvent.FrameChanged(frame))
        runCurrent()
        val cursor = checkNotNull(observer.freshCursorIfRecent())
        assertEquals(1, cursor.monitorIndex)
        assertEquals(0, cursor.activeWindowMonitor)
        assertEquals(-33, cursor.x)
        assertNull(observer.planningCandidate(0, afterFrameId = 10))
        assertNull(observer.planningCandidate(0, afterFrameId = 9, afterInputMs = 90))
        time = 10
        helper.emit(HelperEvent.FrameChanged(frame.copy(frameId = 11, tsMs = 91)))
        runCurrent()
        val candidate = checkNotNull(observer.planningCandidate(0, afterFrameId = 10, afterInputMs = 90))
        assertEquals(11L, observer.planningFrame(candidate, lease(8, 11), 4)?.frameId)
        time += 121
        assertNull(observer.freshCursorIfRecent())
        assertNull(observer.planningFrame(candidate, lease(8, 11), 4))
        observer.ingestCursorInfo(cursor.copy(x = -99))
        assertEquals(-99, observer.freshCursorIfRecent()?.x)
        assertNull(observer.planningFrame(checkNotNull(observer.planningCandidate(0)), lease(8, 11).copy(streamAgeMs = null), 4))
        observer.invalidateActions()
        assertNull(observer.freshCursorIfRecent())
        assertTrue(helper.cursorInfoCalls.isEmpty() && helper.snapshotCalls.isEmpty())
        observer.close()
    }

    @Test
    fun queuedFramesCoalesceWithoutHidingTakeoverAndDelayedImagesCannotBecomeFresh() = runTest {
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0L))
        assertTrue(observer.start(consent = true))
        for (id in 1L..40L) helper.emit(HelperEvent.FrameChanged(syntheticFrame(id)))
        runCurrent()
        assertEquals(40L, observer.latestObservation()?.frameId)
        assertEquals(1L, observer.state.value.framesObserved)
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(39L)))
        runCurrent()
        assertEquals(40L, observer.latestObservation()?.frameId)

        helper.emit(HelperEvent.FrameChanged(syntheticFrame(41L)))
        helper.emit(HelperEvent.UserTakeover("keyboard", 0L))
        runCurrent()
        assertNull(observer.freshFrameIfRecent())

        helper.emit(HelperEvent.FrameChanged(syntheticFrame(42L, tsMs = System.currentTimeMillis() - 1_000L)))
        runCurrent()
        assertNull(observer.freshFrameIfRecent())
        val stale = observer.validateForAction(checkNotNull(observer.latestObservation()))
        assertEquals(StaleVisualReason.TooOld, (stale as ActionVisualValidation.Stale).reason)
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(43L, captureMs = 130L)))
        runCurrent()
        assertNull(observer.freshFrameIfRecent(maxAgeMs = 120L))
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(44L, captureMs = 180L)))
        runCurrent()
        val decision = observer.decisionContext()
        assertFalse(decision.timing.usedCachedStreamFrame)
        assertEquals(1, helper.snapshotCalls.size)
        observer.close()
    }

    @Test
    fun controlsReadDuringSpeechExpiresOnTheSameWindowWhenTheScreenChanges() = runTest {
        val base = SyntheticLiveHelper()
        var reads = 0
        val gate = CompletableDeferred<Unit>()
        val helper = object : LiveHelper by base {
            override val capabilities = setOf("uia")
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                val n = ++reads
                gate.await()
                return UiElementListResult(hwnd = 7L, elements = listOf(HelperUiElement(n, "Reports")))
            }
        }
        val lookup = LiveControlsLookup(helper) { testScheduler.currentTime }
        lookup.prepare(this, "Click Reports")
        lookup.prepare(this, "Click Reports")
        runCurrent()
        assertEquals(1, reads)
        val pending = async { lookup.take(7L) }
        runCurrent()
        lookup.invalidateScreen()
        gate.complete(Unit)
        val result = checkNotNull(pending.await())
        assertEquals(2, result.elements.single().id)
        assertTrue(lookup.isCurrent(result))
        lookup.invalidateScreen()
        assertFalse(lookup.isCurrent(result))
        val next = lookup.take(7L)
        assertTrue(lookup.isCurrent(next))
        advanceTimeBy(451L)
        assertFalse(lookup.isCurrent(next))
    }

    @Test
    fun lastLookComparesTheRequestedEndpointsAndTracksCaptureAndGeneration() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0)) { time }
        fun sample(id: Long, tile: Int) = syntheticFrame(id, cursorX = -80, cursorY = 37, tsMs = time).copy(
            imageWidth = 97, imageHeight = 65, originX = -145, screenWidth = 145, screenHeight = 98,
            tileHashes = List(6) { if (it == tile) 4_294_967_295L else 0L },
        )
        assertTrue(observer.start(true))
        val first = checkNotNull(observer.ingestFrame(sample(1, -1)))
        assertEquals(first.observationId, observer.observationGeneration)
        observer.markLook()
        repeat(125) { index ->
            time += 80
            observer.ingestFrame(sample(index + 2L, if (index == 124) 5 else index % 5))
        }
        val latest = checkNotNull(observer.latestObservation())
        assertEquals(10_000L, latest.helperTsMs)
        assertEquals(-80 to 37, latest.cursorX to latest.cursorY)
        assertTrue(checkNotNull(observer.observationGeneration) > first.observationId)
        assertEquals(first.frameId, (observer.recallSecondsAgo(10) as VisualRecallResult.Found).observation?.frameId)
        assertEquals(2, observer.recentChanges(limit = 1).single().regions.size)
        val result = observer.compareSinceLastLook() as VisualComparison.Compared
        assertEquals(first.frameId, result.before.frameId)
        assertEquals(latest.frameId, result.after.frameId)
        assertEquals(listOf(HelperRect(96, 48, 1, 17)), result.regions)
        assertFalse(result.hasGap)
        assertFalse(result.before.actionable || result.after.actionable)
        assertFalse((observer.compareSinceLastLook() as VisualComparison.Compared).pixelsChanged)
        observer.invalidateActions()
        assertNull(observer.observationGeneration)
        observer.recordGap("capture_lost")
        assertEquals(VisualComparison.Missing(MissingRecallReason.CaptureGap), observer.compareSinceLastLook())
        time += 250
        observer.ingestFrame(sample(127, 2))
        assertTrue((observer.compareSinceLastLook() as VisualComparison.Compared).hasGap)
        observer.stop()
        assertNull(observer.observationGeneration)
        assertTrue(observer.start(true))
        time += 100
        observer.ingestFrame(sample(128, 0))
        assertTrue(observer.compareSinceLastLook() is VisualComparison.Missing)
        assertTrue(observer.recallSecondsAgo(1) is VisualRecallResult.Missing)
        assertTrue(helper.inputCalls.isEmpty())
        observer.close()
    }

    @Test
    fun aLookAtAQuietViewUsesTheRequestedTimeEvenWhenItsKeyframeIsOlderThanTheLimit() = runTest {
        var time = 0L
        val observer = LiveVisualObserver(SyntheticLiveHelper(), backgroundScope,
            VisualObserverConfig(heartbeatIntervalMs = 0, retentionMs = 1_000)) { time }
        assertTrue(observer.start(true))
        val still = syntheticFrame(1)
        observer.ingestFrame(still)
        time = 900
        observer.ingestFrame(still.copy(frameId = 2))
        time = 1_200
        observer.ingestFrame(syntheticFrame(3))
        val look = observer.recallAt(800) as VisualRecallResult.Found
        assertEquals(1L, look.observation?.frameId)
        observer.markLook(look.observation, look.requestedAtMs)
        val comparison = observer.compareSinceLastLook() as VisualComparison.Compared
        assertTrue(comparison.pixelsChanged)
        assertEquals(1L, comparison.before.frameId)
        observer.close()
    }

    @Test
    fun historicalCropIsLocalAndNeverFallsBackToAFullOrNewerImage() = runTest {
        var time = 0L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(helper, backgroundScope, VisualObserverConfig(heartbeatIntervalMs = 0)) { time }
        assertTrue(observer.start(true))
        val image = java.awt.image.BufferedImage(135, 223, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = java.awt.Color.ORANGE
            fillRect(89, 180, 46, 43)
            dispose()
        }
        val bytes = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "jpg", it) }
        observer.ingestFrame(syntheticFrame(1, payload = bytes.toByteArray()).copy(imageWidth = 135, imageHeight = 223))
        time = 50
        observer.ingestFrame(syntheticFrame(2))
        time = 1_100
        val box = HelperRect(89, 180, 46, 43)
        val found = observer.recallRegionAt(20, box) as VisualRecallResult.Found
        assertEquals(box, found.region)
        assertFalse(checkNotNull(found.observation).actionable)
        val crop = javax.imageio.ImageIO.read(found.frame.jpeg.inputStream())
        assertEquals(46 to 43, crop.width to crop.height)
        assertTrue(java.awt.Color(crop.getRGB(22, 21)).red > 200)
        assertEquals(1L, (observer.recallSecondsAgo(1, 80) as VisualRecallResult.Found).observation?.frameId)
        assertTrue(observer.recallRegionAt(20, box.copy(width = 47)) is VisualRecallResult.Missing)
        assertTrue(observer.recallRegionAt(55, box) is VisualRecallResult.Missing)
        assertTrue(helper.snapshotCalls.isEmpty())
        observer.stop()
        assertTrue(observer.recallRegionAt(20, box) is VisualRecallResult.Missing)
    }

    @Test
    fun byteAndTimeEvictionAlsoInvalidateLastLookAndEarlierPreviews() = runTest {
        var time = 0L
        val recall = ScreenRecall { time }
        val observer = LiveVisualObserver(SyntheticLiveHelper(), backgroundScope, recall,
            VisualObserverConfig(heartbeatIntervalMs = 0, maxLocalRecallBytes = 7, retentionMs = 1_000)) { time }
        assertTrue(observer.start(true))
        observer.ingestFrame(syntheticFrame(1))
        val preview = checkNotNull(recall.at(0))
        observer.markLook()
        time = 1_000
        observer.ingestFrame(syntheticFrame(2))
        assertFalse(recall.contains(preview))
        assertEquals(VisualComparison.Missing(MissingRecallReason.EvictedOrUnavailable), observer.compareSinceLastLook())
        assertTrue(observer.recallSecondsAgo(1) is VisualRecallResult.Missing)
        time += 1_001
        assertTrue(observer.recallFrameById(2) is VisualRecallResult.Missing)
        assertEquals(MissingRecallReason.OutOfRange, (observer.recallAt(1_000) as VisualRecallResult.Missing).reason)
        observer.close()
    }

    @Test
    fun describeWhatChangedReportsObservedChangesAndHonestMissingIntervals() = runTest {
        var time = 20_000L
        val helper = SyntheticLiveHelper()
        val observer = LiveVisualObserver(
            helper = helper,
            scope = backgroundScope,
            config = VisualObserverConfig(gapThresholdMs = 1_600L, heartbeatIntervalMs = 0L),
            nowMs = { time },
        )

        // Without screen sharing consent -> honest refusal.
        val inactive = observer.describeWhatChanged(15)
        assertTrue(inactive.contains("inactive", ignoreCase = true))

        assertTrue(observer.start(consent = true))

        // First frame at t=20s (so for a 15s window at t=25s, the first 10s were unobserved!).
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 1L, activeWindow = "Inbox", payload = byteArrayOf(1, 1))))
        runCurrent()

        time = 22_000L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 2L, activeWindow = "PR #42", payload = byteArrayOf(2, 2))))
        runCurrent()

        // Explicit disconnect gap from t=23s..25s.
        time = 23_000L
        helper.emit(HelperEvent.Disconnected(exitCode = 1))
        runCurrent()

        time = 25_000L
        helper.emit(HelperEvent.FrameChanged(syntheticFrame(frameId = 3L, activeWindow = "PR #42", payload = byteArrayOf(3, 3))))
        runCurrent()

        val summary = observer.describeWhatChanged(sinceSeconds = 15)
        assertTrue("Must summarize window change: $summary", summary.contains("PR #42"))
        assertTrue("Must explicitly report missing/unobserved interval: $summary", summary.contains("Missing/unobserved"))
        assertTrue("Must name disconnect gap honestly: $summary", summary.contains("helper_disconnected"))
        assertTrue("Must note earlier unobserved start of window: $summary", summary.contains("unshared/unobserved"))

        // Remaining delay overload using raw frameCapturedAtMs subtracts elapsed latency cleanly.
        assertEquals(150L, observer.remainingDelayMs(requestedMs = 500L, frameCapturedAtMs = 24_650L))
        assertEquals(0L, observer.remainingDelayMs(requestedMs = 200L, frameCapturedAtMs = 24_500L))
        assertEquals(300L, LiveVisualObserver.remainingDelayMs(requestedMs = 500L, frameCapturedAtMs = 1_700_000_000_000L, nowMs = 1_700_000_000_200L))
        observer.close()
    }
}
