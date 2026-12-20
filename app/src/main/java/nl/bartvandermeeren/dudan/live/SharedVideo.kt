package nl.bartvandermeeren.dudan.live

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.projection.MediaProjection
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

internal interface VideoFeed {
    val renderer: FrameHub? get() = null
    suspend fun selected(): ByteArray
}

/** Only the in-app view and a single explicit snapshot request can consume a local frame. */
internal class FrameHub(val context: EglBase.Context, private val requestFrame: () -> Unit) : VideoSink, VideoFeed {
    override val renderer get() = this
    private val preview = AtomicReference<VideoSink?>()
    private val next = AtomicReference<CompletableDeferred<ByteArray>?>()
    private val encoder = CoroutineScope(Dispatchers.Default)
    fun show(sink: VideoSink) { preview.set(sink) }
    fun detach(sink: VideoSink) { preview.compareAndSet(sink, null) }

    override suspend fun selected(): ByteArray {
        val request = CompletableDeferred<ByteArray>()
        check(next.compareAndSet(null, request))
        return try {
            // A static shared window may send no new frames. Ask the capturer for one on this tap only.
            requestFrame()
            withTimeout(3_500) { request.await() }
        } finally {
            next.compareAndSet(request, null)
            request.cancel()
        }
    }

    override fun onFrame(frame: VideoFrame) {
        preview.get()?.onFrame(frame)
        val selected = next.getAndSet(null) ?: return
        if (!selected.isActive) return
        frame.retain()
        encoder.launch {
            try {
                if (selected.isActive) {
                    val bytes = jpeg(frame)
                    if (!selected.complete(bytes)) bytes.fill(0)
                }
            } catch (e: Exception) {
                selected.completeExceptionally(e)
            } finally {
                frame.release()
            }
        }
    }

    fun clear() {
        preview.set(null)
        next.getAndSet(null)?.cancel()
    }
}

/** Copy an I420 buffer with arbitrary strides into the NV21 format Android can compress. */
internal fun nv21(width: Int, height: Int, y: ByteBuffer, strideY: Int, u: ByteBuffer, strideU: Int, v: ByteBuffer, strideV: Int): ByteArray {
    require(width in 2..2560 && height in 2..2560 && width % 2 == 0 && height % 2 == 0)
    require(strideY >= width && strideU >= width / 2 && strideV >= width / 2)
    val pixels = width * height
    val data = ByteArray(pixels * 3 / 2)
    val luma = y.duplicate()
    for (row in 0 until height) {
        luma.position(y.position() + row * strideY)
        luma.get(data, row * width, width)
    }
    var p = pixels
    for (row in 0 until height / 2) {
        for (x in 0 until width / 2) {
            data[p++] = v.get(v.position() + row * strideV + x)
            data[p++] = u.get(u.position() + row * strideU + x)
        }
    }
    return data
}

private fun jpeg(frame: VideoFrame): ByteArray {
    val buffer = frame.buffer.toI420() ?: error("No image")
    val width = buffer.width and -2
    val height = buffer.height and -2
    val data = try {
        nv21(width, height, buffer.dataY, buffer.strideY, buffer.dataU, buffer.strideU, buffer.dataV, buffer.strideV)
    } finally { buffer.release() }
    val raw = ByteArrayOutputStream()
    try {
        check(YuvImage(data, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), 92, raw))
    } finally { data.fill(0) }
    val bytes = raw.toByteArray()
    if (frame.rotation == 0 && bytes.size <= 2 * 1024 * 1024) return bytes
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("No image")
    bytes.fill(0)
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, width, height, Matrix().apply { postRotate(frame.rotation.toFloat()) }, true)
    return try {
        val out = ByteArrayOutputStream()
        check(rotated.compress(Bitmap.CompressFormat.JPEG, 85, out))
        check(out.size() <= 2 * 1024 * 1024)
        out.toByteArray()
    } finally {
        if (rotated !== bitmap) rotated.recycle()
        bitmap.recycle()
    }
}

internal fun captureSize(width: Int, height: Int): Pair<Int, Int> {
    val scale = minOf(1f, 1600f / max(width, height).coerceAtLeast(1))
    return ((width * scale).roundToInt().coerceAtLeast(2) and -2) to ((height * scale).roundToInt().coerceAtLeast(2) and -2)
}

/** The same negotiated send-only transceiver carries either a camera or a consented projection. */
internal class SharedVideo(
    private val app: Context,
    private val egl: EglBase.Context,
    private val factory: PeerConnectionFactory,
    private val sender: RtpSender,
    private val worker: CoroutineDispatcher,
    private val events: (SharedVideo, Boolean) -> Unit,
) {
    private var capture: VideoCapturer? = null
    @Volatile private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private val hub = FrameHub(egl) { if (!closed && projection) helper?.forceFrame() }
    private var projection = false
    @Volatile private var closed = false

    fun start(kind: Sharing, grant: Intent?): FrameHub {
        check(!closed && kind != Sharing.None)
        val screen = kind == Sharing.Screen
        projection = screen
        val capturer = if (screen) screen(requireNotNull(grant)) else camera(kind == Sharing.Front)
        capture = capturer
        val surface = checkNotNull(SurfaceTextureHelper.create("DudanLiveVideo", egl))
        helper = surface
        val video = factory.createVideoSource(screen)
        source = video
        capturer.initialize(surface, app, video.capturerObserver)
        val bounds = app.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val (w, h) = if (screen) captureSize(bounds.width(), bounds.height()) else (1280 to 720)
        val fps = if (screen) 8 else 15
        video.adaptOutputFormat(w, h, fps)
        val local = factory.createVideoTrack("live-visual", video)
        track = local
        local.addSink(hub)
        capturer.startCapture(w, h, fps)
        check(sender.setTrack(local, false))
        return hub
    }

    private fun camera(front: Boolean): CameraVideoCapturer {
        val cameras = if (Camera2Enumerator.isSupported(app)) Camera2Enumerator(app) else Camera1Enumerator(true)
        val name = cameras.deviceNames.firstOrNull {
            if (front) cameras.isFrontFacing(it) else cameras.isBackFacing(it)
        } ?: error("No camera")
        return checkNotNull(cameras.createCapturer(name, object : CameraVideoCapturer.CameraEventsHandler {
            private fun fail() { if (!closed) events(this@SharedVideo, true) }
            override fun onCameraError(errorDescription: String) = fail()
            override fun onCameraDisconnected() = fail()
            override fun onCameraFreezed(errorDescription: String) = fail()
            override fun onCameraOpening(cameraName: String) = Unit
            override fun onFirstFrameAvailable() = Unit
            override fun onCameraClosed() = Unit
        }))
    }

    private fun screen(grant: Intent) = ScreenCapturerAndroid(grant, object : MediaProjection.Callback() {
        override fun onStop() { if (!closed) events(this@SharedVideo, false) }
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (closed || width <= 0 || height <= 0) return
            val (w, h) = captureSize(width, height)
            CoroutineScope(worker).launch {
                if (!closed) runCatching {
                    source?.adaptOutputFormat(w, h, 8)
                    capture?.changeCaptureFormat(w, h, 8)
                }.onFailure { if (!closed) events(this@SharedVideo, true) }
            }
        }
    })

    fun close() {
        if (closed) return
        closed = true
        hub.clear()
        runCatching { track?.setEnabled(false) }
        runCatching { sender.setTrack(null, false) }
        runCatching { track?.removeSink(hub) }
        runCatching { capture?.stopCapture() }
        runCatching { capture?.dispose() }
        runCatching { track?.dispose() }
        runCatching { source?.dispose() }
        runCatching { helper?.dispose() }
        capture = null
        source = null
        track = null
        helper = null
    }
}
