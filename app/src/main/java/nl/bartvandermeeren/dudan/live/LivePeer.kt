package nl.bartvandermeeren.dudan.live

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.Logging
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

internal enum class MediaEvent { TransportUp, Reconnecting, Started, Ended, Failed, AudioError, ShareEnded, ShareError, FirstPlayout }

internal interface CallPeer {
    val finalized: Boolean get() = false
    suspend fun offer(video: Boolean): String
    suspend fun answer(sdp: String): Boolean
    suspend fun mute(muted: Boolean)
    suspend fun share(kind: Sharing, grant: Intent?): VideoFeed?
    suspend fun level(): Float
    suspend fun close()
}

/** WebRTC negotiates an empty video sender, then attaches a track only after explicit consent. */
internal class LivePeer(private val app: Context, private val notify: (MediaEvent) -> Unit) : CallPeer {
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val closed = AtomicBoolean()
    private val ice = CompletableDeferred<Unit>()
    private val finalEvent = CompletableDeferred<Unit>()
    override val finalized get() = finalEvent.isCompleted
    private val firstPlayout = AtomicBoolean()
    @Volatile private var playing = false
    private var egl: EglBase? = null
    private var audio: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var data: DataChannel? = null
    private var source: AudioSource? = null
    private var mic: AudioTrack? = null
    private var sender: RtpSender? = null
    @Volatile private var visual: SharedVideo? = null
    private var active = false

    private fun emit(event: MediaEvent) {
        if (!closed.get()) notify(event)
    }

    private val observer = object : PeerConnection.Observer {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> emit(MediaEvent.TransportUp)
                PeerConnection.PeerConnectionState.DISCONNECTED -> emit(MediaEvent.Reconnecting)
                PeerConnection.PeerConnectionState.FAILED -> emit(MediaEvent.Failed)
                PeerConnection.PeerConnectionState.CLOSED -> emit(MediaEvent.Ended)
                else -> Unit
            }
        }
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) ice.complete(Unit)
        }
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            // The native audio module plays remote audio, including on headset changes.
            if (receiver.track()?.kind() == "audio") receiver.track()?.setEnabled(true)
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private val events = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit
        override fun onStateChange() = Unit
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() > 262144 || finalized) return
            // Credentials and control live on the server sideband. Never execute instructions arriving here.
            val payload = ByteArray(buffer.data.remaining())
            buffer.data.get(payload)
            val type = runCatching {
                val event = Json.parseToJsonElement(payload.decodeToString()) as JsonObject
                (event["type"] as? JsonPrimitive)?.content
            }.getOrNull()
            when (type) {
                "session.started" -> emit(MediaEvent.Started)
                "session.closed" -> { finalEvent.complete(Unit); emit(MediaEvent.Ended) }
            }
        }
    }

    override suspend fun offer(video: Boolean): String = withContext(worker) {
        check(!closed.get())
        initialize(app)
        val adm = JavaAudioDeviceModule.builder(app)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(voiceAttributes())
            .setEnableVolumeLogger(false)
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() { playing = true }
                override fun onWebRtcAudioTrackStop() { playing = false }
            })
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String) = emit(MediaEvent.AudioError)
                override fun onWebRtcAudioRecordError(errorMessage: String) = emit(MediaEvent.AudioError)
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode, errorMessage: String) = emit(MediaEvent.AudioError)
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String) = emit(MediaEvent.AudioError)
                override fun onWebRtcAudioTrackError(errorMessage: String) = emit(MediaEvent.AudioError)
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode, errorMessage: String) = emit(MediaEvent.AudioError)
            }).createAudioDeviceModule()
        audio = adm
        val builder = PeerConnectionFactory.builder().setAudioDeviceModule(adm)
        if (video) {
            val root = runCatching { EglBase.create() }.getOrNull()
            egl = root
            if (root != null) {
                builder.setVideoEncoderFactory(DefaultVideoEncoderFactory(root.eglBaseContext, true, true))
                builder.setVideoDecoderFactory(DefaultVideoDecoderFactory(root.eglBaseContext))
            }
        }
        val pcFactory = builder.createPeerConnectionFactory()
        factory = pcFactory
        val rtc = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val pc = checkNotNull(pcFactory.createPeerConnection(rtc, observer))
        peer = pc
        val input = pcFactory.createAudioSource(MediaConstraints())
        source = input
        val track = pcFactory.createAudioTrack("live-mic", input)
        mic = track
        checkNotNull(pc.addTrack(track, listOf("conversation")))
        if (egl != null) {
            val kind = MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
            val h264 = pcFactory.getRtpSenderCapabilities(kind).codecs.filter { it.name.equals("H264", ignoreCase = true) }
            if (h264.isNotEmpty()) {
                val transceiver = pc.addTransceiver(kind, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
                transceiver.setCodecPreferences(h264).throwError()
                sender = transceiver.sender
            }
        }
        data = checkNotNull(pc.createDataChannel("oai-events", DataChannel.Init().apply { ordered = true }))
            .also { it.registerObserver(events) }
        val created = DescriptionResult()
        pc.createOffer(created, MediaConstraints())
        val offer = checkNotNull(created.result.await())
        val set = DescriptionResult()
        pc.setLocalDescription(set, offer)
        set.result.await()
        if (pc.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) withTimeout(8_000) { ice.await() }
        val local = checkNotNull(pc.localDescription).description
        check(usableOffer(local))
        local
    }

    override suspend fun answer(sdp: String): Boolean = withContext(worker) {
        check(!closed.get())
        val set = DescriptionResult()
        checkNotNull(peer).setRemoteDescription(set, SessionDescription(SessionDescription.Type.ANSWER, sdp))
        set.result.await()
        active = true
        sender != null && receivesVideo(sdp)
    }

    override suspend fun mute(muted: Boolean) = withContext(worker) {
        if (closed.get()) return@withContext
        audio?.setMicrophoneMute(muted)
        check(mic?.setEnabled(!muted) != false)
    }

    override suspend fun share(kind: Sharing, grant: Intent?): FrameHub? = withContext(worker) {
        val old = visual
        visual = null
        old?.close()
        if (closed.get() || kind == Sharing.None) return@withContext null
        check(active)
        val capture = SharedVideo(app, checkNotNull(egl).eglBaseContext, checkNotNull(factory), checkNotNull(sender), worker) { source, error ->
            if (source === visual) emit(if (error) MediaEvent.ShareError else MediaEvent.ShareEnded)
        }
        visual = capture
        try {
            capture.start(kind, grant)
        } catch (e: Exception) {
            visual = null
            capture.close()
            throw e
        }
    }

    /** Only audio levels reported by RTP stats are used for feedback, never samples or a recording. */
    override suspend fun level(): Float = withContext(worker) {
        if (closed.get()) return@withContext 0f
        val pc = peer ?: return@withContext 0f
        val value = CompletableDeferred<Float>()
        pc.getStats { report ->
            // Playout proxy: an active output, emitted audio and a non-silent inbound level. Never infer that a person heard it.
            if (playing && !firstPlayout.get() && report.statsMap.values.any {
                    it.type == "inbound-rtp" && ((it.members["audioLevel"] as? Number)?.toFloat() ?: 0f) > 0.001f &&
                        ((it.members["jitterBufferEmittedCount"] as? Number)?.toLong() ?: 0L) > 0
                } && firstPlayout.compareAndSet(false, true)) emit(MediaEvent.FirstPlayout)
            val max = report.statsMap.values.asSequence().filter { it.type == "inbound-rtp" || it.type == "media-source" }
                .mapNotNull { (it.members["audioLevel"] as? Number)?.toFloat() }.maxOrNull() ?: 0f
            value.complete((max * 4f).coerceIn(0f, 1f))
        }
        withTimeout(1_500) { value.await() }
    }

    override suspend fun close() = withContext(worker) {
        if (!closed.compareAndSet(false, true)) return@withContext
        runCatching { mic?.setEnabled(false) }
        runCatching { audio?.setMicrophoneMute(true) }
        runCatching { peer?.setAudioRecording(false) }
        runCatching { peer?.setAudioPlayout(false) }
        visual?.close()
        visual = null
        // The server sends session.close in parallel. Keep listening for finalization with all
        // media off, then use the data channel if the server could not reach the provider.
        if (!finalized && data?.state() == DataChannel.State.OPEN) {
            withTimeoutOrNull(450) { finalEvent.await() }
            if (!finalized) runCatching {
                val sent = data?.takeIf { it.state() == DataChannel.State.OPEN }?.send(DataChannel.Buffer(ByteBuffer.wrap(
                    """{"type":"session.close","event_id":"${UUID.randomUUID()}"}""".toByteArray(),
                ), false))
                if (sent == true) withTimeoutOrNull(1_650) { finalEvent.await() }
            }
        }
        runCatching { data?.unregisterObserver() }
        runCatching { data?.close() }
        runCatching { data?.dispose() }
        runCatching { peer?.close() }
        runCatching { peer?.dispose() }
        runCatching { mic?.dispose() }
        runCatching { source?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { audio?.release() }
        runCatching { egl?.release() }
        data = null
        peer = null
        sender = null
        mic = null
        source = null
        factory = null
        audio = null
        egl = null
    }

    private class DescriptionResult : SdpObserver {
        val result = CompletableDeferred<SessionDescription?>()
        override fun onCreateSuccess(sdp: SessionDescription) { result.complete(sdp) }
        override fun onSetSuccess() { result.complete(null) }
        override fun onCreateFailure(reason: String) { result.completeExceptionally(IllegalStateException("Offer failed")) }
        override fun onSetFailure(reason: String) { result.completeExceptionally(IllegalStateException("Description failed")) }
    }

    private companion object {
        private var initialized = false
        @Synchronized fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE)
                .createInitializationOptions())
            initialized = true
        }
    }
}

internal fun voiceAttributes(): AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

internal fun usableOffer(sdp: String): Boolean = sdp.startsWith("v=0") && sdp.contains("m=audio ") &&
    sdp.contains("m=application ") && sdp.contains("webrtc-datachannel") &&
    (!sdp.contains("m=video ") || sdp.contains(" H264/90000", ignoreCase = true))

internal fun receivesVideo(sdp: String): Boolean {
    val video = sdp.replace("\r", "").split("\nm=").firstOrNull { it.startsWith("video ") } ?: return false
    return !video.startsWith("video 0 ") && !video.contains("\na=inactive") && !video.contains("\na=sendonly")
        && video.contains(" H264/90000", ignoreCase = true)
}
