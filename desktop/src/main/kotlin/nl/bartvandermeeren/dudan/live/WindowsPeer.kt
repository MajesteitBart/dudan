package nl.bartvandermeeren.dudan.live

import dev.onvoid.webrtc.*
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.MediaType
import dev.onvoid.webrtc.media.audio.*
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One native peer per explicit dial. All device changes and disposal run serially off the UI thread. */
internal class WindowsPeer(
    private val devices: () -> AudioDeviceModuleBase = { AudioDeviceModule() },
    private val notify: (MediaEvent) -> Unit,
) : CallPeer {
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private var audio: AudioDeviceModuleBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: RTCPeerConnection? = null
    private var mic: AudioTrack? = null
    private var input: AudioTrackSource? = null
    private var audioSender: RTCRtpSender? = null
    private var videoLine: RTCRtpTransceiver? = null
    private var sender: RTCRtpSender? = null
    private var channel: RTCDataChannel? = null
    private val gathered = CompletableDeferred<Unit>()
    private val ended = CompletableDeferred<Unit>()
    override val finalized get() = ended.isCompleted
    private var firstPlayout = false
    @Volatile private var closed = false
    @Volatile private var feed: VideoFeed? = null

    private val observer = object : PeerConnectionObserver {
        override fun onIceCandidate(candidate: RTCIceCandidate) = Unit
        override fun onIceGatheringChange(state: RTCIceGatheringState) {
            if (state == RTCIceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onConnectionChange(state: RTCPeerConnectionState) {
            if (closed) return
            when (state) {
                RTCPeerConnectionState.CONNECTED -> notify(MediaEvent.TransportUp)
                RTCPeerConnectionState.DISCONNECTED -> notify(MediaEvent.Reconnecting)
                RTCPeerConnectionState.FAILED, RTCPeerConnectionState.CLOSED -> notify(MediaEvent.Failed)
                else -> Unit
            }
        }
    }

    private val events = object : RTCDataChannelObserver {
        override fun onBufferedAmountChange(sentDataSize: Long) = Unit
        override fun onStateChange() = Unit
        override fun onMessage(buffer: RTCDataChannelBuffer) {
            if (buffer.binary || buffer.data.remaining() > 262144 || finalized) return
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            val type = runCatching {
                val event = Json.parseToJsonElement(bytes.decodeToString()) as JsonObject
                (event["type"] as? JsonPrimitive)?.content
            }.getOrNull()
            when (type) {
                "session.started" -> notify(MediaEvent.Started)
                "session.closed" -> { ended.complete(Unit); notify(MediaEvent.Ended) }
            }
        }
    }

    override suspend fun offer(video: Boolean): String = withContext(worker) {
        check(!closed && factory == null)
        val adm = devices().also { audio = it }
        if (adm is AudioDeviceModule && (MediaDevices.getDefaultAudioCaptureDevice() == null ||
                MediaDevices.getDefaultAudioRenderDevice() == null)) {
            notify(MediaEvent.AudioError)
            error("Audio unavailable")
        }
        val rtc = PeerConnectionFactory(adm).also { factory = it }
        val pc = rtc.createPeerConnection(RTCConfiguration(), observer).also { peer = it }
        val source = rtc.createAudioSource(AudioOptions().apply {
            echoCancellation = true
            noiseSuppression = true
            autoGainControl = true
        }).also { input = it }
        val track = rtc.createAudioTrack("call-mic", source).also { mic = it }
        audioSender = pc.addTrack(track, listOf("conversation"))
        if (video) {
            val codecs = rtc.getRtpSenderCapabilities(MediaType.VIDEO).codecs.filter { it.name.equals("H264", true) }
            if (codecs.isNotEmpty()) {
                val line = pc.addTransceiver(MediaType.VIDEO, RTCRtpTransceiverInit().apply {
                    direction = RTCRtpTransceiverDirection.SEND_ONLY
                }).also { videoLine = it }
                line.setCodecPreferences(codecs)
                sender = line.sender
            }
        }
        channel = pc.createDataChannel("oai-events", RTCDataChannelInit()).also { it.registerObserver(events) }
        setDescription { pc.setLocalDescription(it) }
        withTimeout(8_000) { gathered.await() }
        pc.localDescription.sdp.also { check(usableOffer(it)) }
    }

    override suspend fun answer(sdp: String): Boolean = withContext(worker) {
        check(!closed)
        setDescription { checkNotNull(peer).setRemoteDescription(RTCSessionDescription(RTCSdpType.ANSWER, sdp), it) }
        sender != null && receivesVideo(sdp)
    }

    private suspend fun setDescription(set: (SetSessionDescriptionObserver) -> Unit) {
        val done = CompletableDeferred<Unit>()
        set(object : SetSessionDescriptionObserver {
            override fun onSuccess() { done.complete(Unit) }
            override fun onFailure(error: String) { done.completeExceptionally(IllegalStateException("Media negotiation failed")) }
        })
        done.await()
    }

    override suspend fun mute(muted: Boolean) = withContext(worker) {
        if (!closed) checkNotNull(mic).isEnabled = !muted
    }

    override suspend fun share(kind: Sharing, grant: CallGrant?): VideoFeed? = withContext(worker) {
        stopSharing()
        if (closed || kind == Sharing.None) return@withContext null
        require(grant != null && grant.kind == kind)
        val next = VideoFeed(grant)
        feed = next
        try {
            next.start(checkNotNull(factory), checkNotNull(sender))
            next
        } catch (e: Exception) {
            stopSharing()
            throw e
        }
    }

    private fun stopSharing() {
        val old = feed ?: return
        feed = null
        try { sender?.replaceTrack(null) } finally { old.close() }
    }

    override suspend fun level(): Float = withContext(worker) {
        if (closed) return@withContext 0f
        if (feed?.healthy() == false) {
            stopSharing()
            notify(MediaEvent.ShareError)
        }
        val result = CompletableDeferred<RTCStatsReport>()
        checkNotNull(peer).getStats { result.complete(it) }
        val stats = withTimeout(1_500) { result.await() }.stats.values
        var max = 0f
        for (stat in stats) {
            if (stat.type != RTCStatsType.INBOUND_RTP && stat.type != RTCStatsType.MEDIA_SOURCE) continue
            val level = (stat.attributes["audioLevel"] as? Number)?.toFloat() ?: continue
            if (stat.type == RTCStatsType.INBOUND_RTP && level > 0.001f && !firstPlayout &&
                (stat.attributes["jitterBufferEmittedCount"] as? Number)?.toLong()?.let { it > 0 } == true) {
                firstPlayout = true
                notify(MediaEvent.FirstPlayout)
            }
            if (stat.type == RTCStatsType.INBOUND_RTP || mic?.isEnabled == true) max = maxOf(max, level)
        }
        (max * 4f).coerceIn(0f, 1f)
    }

    override suspend fun close() = withContext(worker) {
        if (closed) return@withContext
        closed = true
        runCatching { mic?.isEnabled = false }
        runCatching { peer?.setAudioRecording(false) }
        runCatching { peer?.setAudioPlayout(false) }
        runCatching { stopSharing() }
        // Booper closes its lease concurrently. Give the media channel a chance to confirm closure too.
        val data = channel
        if (data != null && data.state == RTCDataChannelState.OPEN && !finalized) {
            withTimeoutOrNull(450) { ended.await() }
            if (!finalized) runCatching {
                val message = """{"type":"session.close","event_id":"${UUID.randomUUID()}"}"""
                data.send(RTCDataChannelBuffer(ByteBuffer.wrap(message.toByteArray()), false))
                withTimeoutOrNull(1_650) { ended.await() }
            }
        }
        runCatching { data?.unregisterObserver() }
        runCatching { data?.close() }
        runCatching { data?.dispose() }
        runCatching { sender?.dispose() }
        runCatching { videoLine?.dispose() }
        runCatching { audioSender?.dispose() }
        runCatching { peer?.close() }
        runCatching { mic?.dispose() }
        runCatching { input?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { audio?.dispose() }
        Unit
    }
}
