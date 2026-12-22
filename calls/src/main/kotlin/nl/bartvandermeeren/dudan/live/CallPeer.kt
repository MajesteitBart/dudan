package nl.bartvandermeeren.dudan.live

internal enum class MediaEvent { TransportUp, Reconnecting, Started, Ended, Failed, AudioError, ShareEnded, ShareError, FirstPlayout }

internal interface CallPeer {
    val finalized: Boolean get() = false
    suspend fun offer(video: Boolean): String
    suspend fun answer(sdp: String): Boolean
    suspend fun mute(muted: Boolean)
    suspend fun share(kind: Sharing, grant: CallGrant?): VideoFeed?
    suspend fun level(): Float
    suspend fun close()
}

internal fun usableOffer(sdp: String): Boolean = sdp.startsWith("v=0") && sdp.contains("m=audio ") &&
    sdp.contains("m=application ") && sdp.contains("webrtc-datachannel") &&
    (!sdp.contains("m=video ") || sdp.contains(" H264/90000", ignoreCase = true))

internal fun receivesVideo(sdp: String): Boolean {
    val video = sdp.replace("\r", "").split("\nm=").firstOrNull { it.startsWith("video ") } ?: return false
    return !video.startsWith("video 0 ") && !video.contains("\na=inactive") && !video.contains("\na=sendonly")
        && video.contains(" H264/90000", ignoreCase = true)
}
