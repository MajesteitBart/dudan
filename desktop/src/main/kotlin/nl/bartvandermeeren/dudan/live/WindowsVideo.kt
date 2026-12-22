package nl.bartvandermeeren.dudan.live

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.RTCRtpSender
import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.video.*
import dev.onvoid.webrtc.media.video.desktop.DesktopCapturer
import dev.onvoid.webrtc.media.video.desktop.ScreenCapturer
import dev.onvoid.webrtc.media.video.desktop.WindowCapturer
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal sealed interface CallGrant {
    val kind: Sharing
    val label: String

    data class Camera(val device: VideoDevice) : CallGrant {
        override val kind = Sharing.Front
        override val label: String get() = device.name
    }
    data class Desktop(val id: Long, val window: Boolean, override val label: String) : CallGrant {
        override val kind = Sharing.Screen
    }
}

private fun targets(capturer: DesktopCapturer, window: Boolean): List<CallGrant.Desktop> = try {
    capturer.desktopSources.mapNotNull { source ->
        val title = source.title.orEmpty().trim()
        if (window && title.isEmpty()) null else CallGrant.Desktop(source.id, window, title)
    }
} finally {
    capturer.dispose()
}

internal suspend fun callSources(camera: Boolean): List<CallGrant> = withContext(Dispatchers.IO) {
    if (camera) MediaDevices.getVideoCaptureDevices().map { CallGrant.Camera(it) }
    else targets(ScreenCapturer(), false) + targets(WindowCapturer(), true)
}

private interface InputDesktop : StdCallLibrary {
    fun OpenInputDesktop(flags: Int, inherit: Boolean, access: Int): Pointer?
    fun GetUserObjectInformationW(handle: Pointer, index: Int, name: CharArray, size: Int, needed: IntArray): Boolean
    fun CloseDesktop(handle: Pointer): Boolean
}

private val user by lazy { Native.load("user32", InputDesktop::class.java) }

internal fun desktopAvailable(): Boolean {
    val desktop = user.OpenInputDesktop(0, false, 1) ?: return false
    return try {
        val name = CharArray(64)
        user.GetUserObjectInformationW(desktop, 2, name, name.size * 2, IntArray(1)) &&
            Native.toString(name).equals("Default", ignoreCase = true)
    } finally { user.CloseDesktop(desktop) }
}

/** The in-call preview and any confirmed still come from the same track sent to the peer. */
internal class VideoFeed(val grant: CallGrant) : VideoProcessor, VideoTrackSink {
    private lateinit var output: VideoTrackSink
    override fun setSink(sink: VideoTrackSink) { output = sink }
    val preview = MutableStateFlow<BufferedImage?>(null)
    private var screen: VideoDesktopSource? = null
    private var camera: VideoDeviceSource? = null
    private var track: VideoTrack? = null
    @Volatile private var stopped = false
    @Volatile private var lastFrame = System.nanoTime()
    private var lastPreview = 0L

    fun start(factory: PeerConnectionFactory, sender: RTCRtpSender) {
        check(desktopAvailable())
        val source = when (grant) {
            is CallGrant.Desktop -> {
                // A stale picker selection must never fall back to another window or a whole screen.
                val current = targets(if (grant.window) WindowCapturer() else ScreenCapturer(), grant.window)
                check(grant in current)
                VideoDesktopSource().also {
                    screen = it
                    it.setSourceId(grant.id, grant.window)
                    it.setMaxFrameSize(1600, 1000)
                    it.setFrameRate(5)
                }
            }
            is CallGrant.Camera -> VideoDeviceSource().also {
                camera = it
                it.setVideoCaptureDevice(grant.device)
                it.setVideoCaptureCapability(VideoCaptureCapability(1280, 720, 15))
            }
        }
        val video = factory.createVideoTrack("call-video", source).also { track = it }
        if (grant.kind == Sharing.Screen) video.contentHint = VideoContentHint.TEXT
        video.addTrackEndedListener { stopped = true }
        source.setVideoProcessor(this)
        video.addSink(this, VideoFrameAccess.SHARED)
        screen?.start()
        camera?.start()
        sender.replaceTrack(video)
    }

    // A processor borrows the frame. Check before forwarding, including during reconnection.
    override fun onFrameCaptured(frame: VideoFrame) {
        if (stopped || !desktopAvailable()) {
            stopped = true
            return
        }
        output.onVideoFrame(frame)
    }

    override fun onVideoFrame(frame: VideoFrame) {
        try {
            lastFrame = System.nanoTime()
            if (stopped || lastFrame - lastPreview < 240_000_000L) return
            lastPreview = lastFrame
            val buffer = frame.buffer
            val image = BufferedImage(buffer.width, buffer.height, BufferedImage.TYPE_3BYTE_BGR)
            VideoBufferConverter.convertFromI420(buffer, (image.raster.dataBuffer as DataBufferByte).data, FourCC.BG24)
            if (!stopped) preview.value = image
        } catch (_: Exception) {
            stopped = true
        } finally { frame.release() }
    }

    fun healthy() = !stopped && desktopAvailable() && System.nanoTime() - lastFrame < 5_000_000_000L

    suspend fun selected(): ByteArray = withContext(Dispatchers.Default) {
        val previous = preview.value
        val image = withTimeout(2_000) { preview.filterNotNull().first { it !== previous } }
        ByteArrayOutputStream().use {
            check(ImageIO.write(image, "jpg", it))
            it.toByteArray()
        }
    }

    fun close() {
        stopped = true
        runCatching { track?.isEnabled = false }
        runCatching { screen?.stop() }
        runCatching { camera?.stop() }
        runCatching { track?.dispose() }
        runCatching { screen?.dispose() }
        runCatching { camera?.dispose() }
        preview.value = null
    }
}
