package nl.bartvandermeeren.dudan.live

import android.content.Intent
import java.nio.ByteBuffer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveCallTest {
    private class Fixture(private val scope: TestScope) : CallApi, CallPeer, CallResources {
        val finished = mutableListOf<Boolean>()
        val call = LiveCall("test", "Robin", LiveCapability("Robin", true, true, true), "nl",
            scope.backgroundScope, this, this, { scope.testScheduler.currentTime }, { preparations++ }, finished::add)
        val state get() = call.state.value
        var preparations = 0
        var startKey = ""
        var startDelay = 0L
        var starts = 0
        var failure: LiveFailure? = null
        var heartbeatFailure = false
        var closeFailure = false
        override var finalized = false
        var video = true
        var failCamera = false
        var captures = 0
        var playout: Long? = null
        var activity = false
        var now = Pulse("connected", 240, listOf("active"), null, listOf(Caption(true, "Hello")))
        val sources = mutableListOf<Sharing>()
        val foregrounds = mutableListOf<Sharing>()
        val routes = mutableListOf<Int>()
        val muted = mutableListOf<Boolean>()
        val actions = mutableListOf<String>()
        val photos = mutableListOf<List<Byte>?>()

        override suspend fun start(offer: String, language: String, key: String): Negotiated {
            starts++
            startKey = key
            assertEquals("offer", offer)
            assertEquals("nl", language)
            delay(startDelay)
            failure?.let { throw it }
            return Negotiated("lease", "answer", 240)
        }

        override suspend fun heartbeat(id: String, source: Sharing, firstPlayout: Long?, audioActive: Boolean, revision: Int): Pulse {
            assertEquals("lease", id)
            if (heartbeatFailure) throw LiveFailure(0, null)
            playout = firstPlayout
            activity = audioActive
            return now
        }
        override suspend fun reference(id: String, request: PictureRequest, jpeg: ByteArray?) {
            assertEquals("lease", id)
            assertEquals(now.picture, request)
            photos.add(jpeg?.toList())
            now = now.copy(picture = null)
        }
        override suspend fun stop(id: String, work: String): Boolean {
            actions += "stop $work"
            now = now.copy(work = emptyList())
            return true
        }
        override suspend fun end(id: String) {
            actions += "end $id"
            if (closeFailure) throw LiveFailure(0, null)
        }
        override suspend fun cancelStart(key: String) {
            assertEquals(startKey, key)
            actions += "cancel"
        }
        override suspend fun offer(video: Boolean): String { assertTrue(video); return "offer" }
        override suspend fun answer(sdp: String): Boolean { assertEquals("answer", sdp); return video }
        override suspend fun mute(muted: Boolean) { this.muted += muted }
        override suspend fun share(kind: Sharing, grant: Intent?): VideoFeed? {
            sources += kind
            if (failCamera && kind.camera) error("Camera not available")
            return if (kind == Sharing.None) null else object : VideoFeed {
                override suspend fun selected(): ByteArray {
                    captures++
                    return byteArrayOf(7, 42, 8)
                }
            }
        }
        override suspend fun level() = 0.3f
        override suspend fun close() { actions += "media" }
        override fun foreground(kind: Sharing) { foregrounds += kind }
        override fun chooseOutput(id: Int): Boolean { routes += id; return true }
        override fun release() { actions += "release" }

        fun connect() {
            call.awaitService()
            call.begin(this)
            call.begin(this)
            scope.runCurrent()
            assertEquals(CallPhase.Connecting, state.phase)
            call.event(MediaEvent.TransportUp)
            assertTrue(state.connected)
        }
    }

    @Test fun oneStartAudioRoutingMuteAndEndingDoNotCancelTheRequest() = runTest {
        val f = Fixture(this)
        f.connect()
        assertTrue(f.sources.isEmpty())
        assertEquals(1, f.preparations)
        assertEquals(1, f.starts)
        assertEquals(listOf("active"), f.state.work)
        assertEquals("Hello", f.state.captions.single().words)
        f.call.toggleMute()
        runCurrent()
        f.call.toggleMute()
        val headset = Output(4, OutputKind.Bluetooth)
        f.call.routes(headset, listOf(headset, Output(5, OutputKind.Phone)))
        f.call.chooseOutput(7)
        f.call.chooseOutput(5)
        advanceTimeBy(600)
        f.call.event(MediaEvent.FirstPlayout)
        advanceTimeBy(2_000)
        assertEquals(600L, f.playout)
        assertTrue(f.activity)
        assertEquals(listOf(true, false), f.muted)
        assertEquals(listOf(5), f.routes)
        f.call.end()
        f.call.end()
        runCurrent()
        assertEquals(CallPhase.Ended, f.state.phase)
        assertTrue(f.state.captions.isEmpty())
        assertEquals(listOf("end lease", "media", "release").sorted(), f.actions.sorted())
        assertEquals(listOf(true), f.finished)
        f.call.event(MediaEvent.TransportUp)
        assertFalse(f.state.connected)
    }

    @Test fun negotiationCancellationUsesTheOriginalKeyAndNeverRedials() = runTest {
        val f = Fixture(this)
        f.startDelay = 15_000
        f.call.begin(f)
        advanceTimeBy(1_000)
        assertFalse(f.startKey.isBlank())
        f.call.end()
        advanceTimeBy(70_000)
        assertEquals(listOf("cancel", "media", "release").sorted(), f.actions.sorted())
        assertEquals(1, f.starts)
        assertEquals(CallPhase.Ended, f.state.phase)
    }

    @Test fun noLeaseOrPermissionMeansNoSecondStart() = runTest {
        val f = Fixture(this)
        f.failure = LiveFailure(429, "limit")
        f.call.begin(f)
        advanceTimeBy(50_000)
        assertEquals(1, f.starts)
        assertEquals(CallProblem.Budget, f.state.problem)
        val missing = Fixture(this)
        missing.call.awaitService()
        advanceTimeBy(7_500)
        missing.call.begin(missing)
        assertEquals(CallPhase.Ended, missing.state.phase)
        assertEquals(0, missing.starts)
    }

    @Test fun matchingWorkOnlyAndNoAmbiguousRetryAfterNetworkLoss() = runTest {
        val f = Fixture(this)
        f.connect()
        f.call.stopWork("some-other-task")
        f.call.stopWork("active")
        runCurrent()
        assertEquals(listOf("stop active"), f.actions)
        f.call.event(MediaEvent.Reconnecting)
        assertEquals(CallPhase.Reconnecting, f.state.phase)
        advanceTimeBy(2_000)
        f.call.event(MediaEvent.TransportUp)
        assertEquals(0L, f.state.connectedAt)
        f.heartbeatFailure = true
        advanceTimeBy(2_000)
        assertEquals(CallPhase.Reconnecting, f.state.phase)
        f.heartbeatFailure = false
        advanceTimeBy(1_400)
        assertTrue(f.state.connected)
        f.heartbeatFailure = true
        advanceTimeBy(15_000)
        assertEquals(CallPhase.Ended, f.state.phase)
        assertEquals(CallProblem.Lost, f.state.problem)
        assertEquals(listOf(false), f.finished)
        assertEquals(1, f.starts)
    }

    @Test fun mediaFailureAudioInterruptionTimeoutAndUncertainCloseAlwaysRelease() = runTest {
        for (event in listOf(MediaEvent.AudioError, MediaEvent.Failed, MediaEvent.Ended)) {
            val f = Fixture(this)
            f.connect()
            f.call.event(event)
            runCurrent()
            assertEquals(CallPhase.Ended, f.state.phase)
            assertTrue(f.actions.containsAll(listOf("release", "media", "end lease")))
        }
        val waiting = Fixture(this)
        waiting.call.begin(waiting)
        advanceTimeBy(14_000)
        assertEquals(CallProblem.Offline, waiting.state.problem)
        val interrupted = Fixture(this)
        interrupted.connect()
        interrupted.call.end(CallProblem.Interrupted)
        runCurrent()
        assertEquals(CallProblem.Interrupted, interrupted.state.problem)
        val closed = Fixture(this)
        closed.connect()
        closed.closeFailure = true
        closed.call.end()
        runCurrent()
        assertEquals(CallProblem.Unconfirmed, closed.state.problem)
        assertTrue(closed.actions.contains("release"))
        val direct = Fixture(this)
        direct.connect()
        direct.closeFailure = true
        direct.finalized = true
        direct.call.end()
        runCurrent()
        assertNull(direct.state.problem)
    }

    @Test fun sharingIsOptInAndStillNeedsAFreshMatchingQuestionAndConfirmation() = runTest {
        val f = Fixture(this)
        f.connect()
        f.call.share(Sharing.Screen) // No projection grant.
        runCurrent()
        assertTrue(f.sources.isEmpty())
        f.now = f.now.copy(picture = PictureRequest("1", Sharing.Rear, "Is this compatible?"))
        f.call.share(Sharing.Rear)
        runCurrent()
        assertEquals(f.now.picture, f.state.picture)
        assertEquals(0, f.captures)
        f.call.submitPicture(true)
        runCurrent()
        assertTrue(f.photos.isEmpty())
        f.call.selectPicture()
        runCurrent()
        val selected = f.state.selected!!.bytes
        assertEquals(1, f.captures)
        assertTrue(f.photos.isEmpty())
        f.call.share(Sharing.Front)
        runCurrent()
        assertNull(f.state.picture)
        assertNull(f.state.selected)
        assertTrue(selected.all { it == 0.toByte() })
        f.call.submitPicture(true)
        runCurrent()
        assertTrue(f.photos.isEmpty())
        f.now = f.now.copy(picture = PictureRequest("2", Sharing.Front, "Is this the plug?"))
        advanceTimeBy(2_600)
        f.call.selectPicture()
        runCurrent()
        f.call.submitPicture(true)
        f.call.submitPicture(true)
        runCurrent()
        assertEquals(listOf<Byte>(7, 42, 8), f.photos.single())
        f.now = f.now.copy(picture = PictureRequest("3", Sharing.Front, "Which?"))
        advanceTimeBy(2_600)
        f.call.submitPicture(false)
        runCurrent()
        assertEquals(2, f.photos.size)
        assertNull(f.photos.last())
        f.call.event(MediaEvent.ShareEnded)
        runCurrent()
        assertEquals(listOf(Sharing.Rear, Sharing.Front, Sharing.None), f.sources)
        assertEquals(f.sources, f.foregrounds)
        assertEquals(Sharing.None, f.state.sharing)
        assertTrue(f.state.connected)
        f.call.end()
        runCurrent()
    }

    @Test fun cameraFailureDoesNotDropAudioAndUnsupportedVideoDoesNotOpenAnything() = runTest {
        val f = Fixture(this)
        f.connect()
        f.failCamera = true
        f.call.share(Sharing.Rear)
        runCurrent()
        assertEquals(CallNotice.Camera, f.state.notice)
        assertTrue(f.state.connected)
        assertEquals(Sharing.None, f.state.sharing)
        f.call.end()
        val audio = Fixture(this)
        audio.video = false
        audio.connect()
        audio.call.share(Sharing.Front)
        runCurrent()
        assertTrue(audio.sources.isEmpty())
        assertEquals(CallNotice.NoVideo, audio.state.notice)
        audio.call.end()
        runCurrent()
    }

    @Test fun headsetLossFallsBackPrivatelyRegardlessOfCallbackOrder() {
        val headset = Output(4, OutputKind.Bluetooth)
        val speaker = Output(2, OutputKind.Loudspeaker)
        val phone = Output(1, OutputKind.Phone)
        val guard = PrivateOutputGuard()
        assertFalse(guard.needsReceiver(headset))
        assertTrue(guard.needsReceiver(speaker))
        assertFalse(guard.needsReceiver(phone, setOf(4)))
        assertFalse(guard.needsReceiver(headset))
        assertTrue(guard.needsReceiver(null, setOf(4)))
        assertFalse(guard.needsReceiver(headset))
        guard.selected(speaker)
        assertFalse(guard.needsReceiver(headset))
        assertFalse(guard.needsReceiver(speaker))
        assertFalse(guard.needsReceiver(speaker, setOf(4)))
        assertFalse(guard.needsReceiver(headset))
        assertFalse(guard.needsReceiver(phone))
        assertFalse(guard.needsReceiver(phone, setOf(4)))
    }

    @Test fun strideAwareChromaProjectionSizeAndCodecNegotiation() {
        val y = ByteBuffer.wrap(byteArrayOf(0, 1, 2, 3, 4, 99, 99, 5, 6, 7, 8)).apply { position(1) }
        val u = ByteBuffer.wrap(byteArrayOf(9, 10))
        val v = ByteBuffer.wrap(byteArrayOf(11, 12))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 11, 9, 12, 10), nv21(4, 2, y, 6, u, 2, v, 2))
        assertEquals(1, y.position())
        assertEquals(800 to 1600, captureSize(1200, 2400))
        assertEquals(1600 to 800, captureSize(2400, 1200))
        val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=video 9 UDP/TLS/RTP/SAVPF 102\r\n" +
            "a=recvonly\r\na=rtpmap:102 H264/90000\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        assertTrue(usableOffer(sdp))
        assertTrue(receivesVideo(sdp))
        assertFalse(receivesVideo(sdp.replace("video 9", "video 0")))
        assertFalse(receivesVideo(sdp.replace("recvonly", "inactive")))
        assertFalse(usableOffer(sdp.replace("H264", "VP8")))
        assertFalse(usableOffer(sdp.replace("m=application", "unsupported")))
        assertEquals("nl", callLanguage("nl-NL"))
        assertEquals("en", callLanguage("en_US"))
        assertEquals("auto", callLanguage("fr"))
    }
}
