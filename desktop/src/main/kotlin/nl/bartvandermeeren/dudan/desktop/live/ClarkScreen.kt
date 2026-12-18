package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.data.AttachmentNotes
import nl.bartvandermeeren.dudan.data.UploadClient

/** Pin the time of the Clark clause. Repeated finals and a later desktop clause must not move it.
 * Only the timestamp and matching bounds are kept here. Pixels stay in bounded local recall. */
internal class ClarkReference {
    private var clause = ""
    private var at = 0L
    private var session = -1L
    private var foreground = 0L
    private var crossedWindow = false
    private var bounds: HelperWindow? = null
    private var measured: VisualObservation? = null
    private var lookup: Job? = null

    fun mark(
        text: String, timing: SpeechTiming, visuals: LiveVisualObserver, helper: LiveHelper, scope: CoroutineScope,
    ) {
        if (crossedWindow || isClarkLead(text)) return
        val spoken = (splitAssignment(text, partial = true)?.first ?: text).trimEnd(' ', '.', ',', '?', '!', ':', ';')
        if (spoken.equals(clause, ignoreCase = true)) return
        val obs = visuals.latestObservation()
        // The reference was still being revised across a switch or a private interval.
        // Do not guess which side of that boundary the speaker meant.
        if (clause.isNotEmpty() && (obs?.sessionGen != session || obs.foregroundHwnd != foreground)) {
            crossedWindow = true
            lookup?.cancel()
            return
        }
        clause = spoken
        at = timing.speechEndMs.takeIf { it > 0 } ?: timing.emittedMs.takeIf { it > 0 } ?: System.nanoTime() / 1_000_000L
        session = obs?.sessionGen ?: -1L
        foreground = obs?.foregroundHwnd ?: 0L
        if (obs?.observationId == measured?.observationId) return
        measured = obs
        lookup?.cancel()
        bounds = obs?.windows?.singleOrNull { it.focused }
        if (obs == null || obs.windows != null) return

        // Streaming frames omit window geometry. Accept an enumeration only while
        // the same foreground frame is still current, never after switching apps.
        lookup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val windows = try {
                helper.listWindows()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return@launch
            }
            if (visuals.latestObservation()?.observationId == obs.observationId && measured?.observationId == obs.observationId) {
                bounds = windows.singleOrNull { it.focused }
            }
        }
    }

    /** Name only the window pinned for this clause, even if the desktop has since switched. */
    fun focusedWindow(visuals: LiveVisualObserver) = measured?.takeIf {
        !crossedWindow && foreground != 0L && visuals.isObserving && visuals.state.value.sessionGen == session
    }

    fun evidence(visuals: LiveVisualObserver): ClarkScreen? {
        val named = focusedWindow(visuals) ?: return null
        val moment = visuals.recallAt(at) as? VisualRecallResult.Found ?: return null
        val obs = moment.observation ?: return null
        if (obs.activeWindow != named.activeWindow || obs.activeProcess != named.activeProcess) return null
        if (obs.sessionGen != session || obs.foregroundHwnd == 0L || obs.foregroundHwnd != foreground) return null
        val window = if (obs.windows != null) obs.windows.singleOrNull { it.focused } else {
            val geometry = measured ?: return null
            if (geometry.observationId != obs.observationId) {
                // Recall coalesces identical frames. Reuse bounds only if both timestamps
                // resolve to the very same stored image and the monitor layout still fits.
                val sample = visuals.recallAt(geometry.observedAtMs) as? VisualRecallResult.Found ?: return null
                if (sample.observation?.observationId != obs.observationId ||
                    geometry.originX != obs.originX || geometry.originY != obs.originY ||
                    geometry.screenWidth != obs.screenWidth || geometry.screenHeight != obs.screenHeight
                ) return null
            }
            bounds
        }
        if (window == null || window.minimized || window.hwnd != obs.foregroundHwnd ||
            window.title != obs.activeWindow || window.process != obs.activeProcess || window.monitorIndex != obs.monitorIndex ||
            window.width <= 0 || window.height <= 0 || obs.screenWidth <= 0 || obs.screenHeight <= 0
        ) return null
        return ClarkScreen(moment.frame, obs, window) {
            visuals.isObserving && visuals.state.value.sessionGen == obs.sessionGen
        }
    }
}

/** No file on disk and no image in the prompt, title, routing memory or trace. */
class ClarkScreen internal constructor(
    private val frame: RecalledFrame,
    private val obs: VisualObservation,
    private val window: HelperWindow,
    internal val shared: () -> Boolean,
) {
    internal val context = "Referenced window: " + window.title.take(120) + " (" + window.process.take(48) + ")"

    internal suspend fun source(current: () -> Boolean = shared): UploadClient.Source = withContext(Dispatchers.Default) {
        check(shared())
        val image = requireNotNull(ImageIO.read(MemoryCacheImageInputStream(frame.jpeg.inputStream())))
        require(image.width == obs.imageWidth && image.height == obs.imageHeight)
        // Round inwards, including on monitors to the left of the primary display.
        fun x(value: Long) = ((value - obs.originX) * image.width.toDouble() / obs.screenWidth).coerceIn(0.0, image.width.toDouble())
        fun y(value: Long) = ((value - obs.originY) * image.height.toDouble() / obs.screenHeight).coerceIn(0.0, image.height.toDouble())
        val left = ceil(x(window.x.toLong())).toInt()
        val top = ceil(y(window.y.toLong())).toInt()
        val right = floor(x(window.x.toLong() + window.width)).toInt()
        val bottom = floor(y(window.y.toLong() + window.height)).toInt()
        require(right > left && bottom > top)
        val crop = image.getSubimage(left, top, right - left, bottom - top)
        val buffer = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(buffer).use { check(ImageIO.write(crop, "jpg", it)) }
        val bytes = buffer.toByteArray()
        object : UploadClient.Source {
            override val name = "shared-window.jpg"
            override val mime = "image/jpeg"
            override val size = bytes.size.toLong()
            override fun open(offset: Long): java.io.InputStream {
                check(current())
                return bytes.inputStream(offset.toInt(), bytes.size - offset.toInt())
            }
        }
    }
}

/** Keep admission and steering on the existing keyed run path. Only an unadmitted upload can be discarded. */
internal suspend fun ClarkScreen.deliver(
    uploader: UploadClient,
    text: String,
    current: () -> Boolean,
    admit: suspend (String) -> ChatEngine.LiveDelivery,
): ChatEngine.LiveDelivery {
    var handle: UploadClient.UploadHandle? = null
    var keep = false
    try {
        val file = try {
            val source = source(current)
            check(current())
            uploader.upload(source, onCreated = {
                handle = it
                check(current())
            }, onProgress = { check(current()) })
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return ChatEngine.LiveDelivery.Unavailable
        }
        if (!current()) return ChatEngine.LiveDelivery.Unavailable
        keep = true // Cancellation while posting can mean Clark already received it.
        val result = admit(AttachmentNotes.compose(text, listOf(file)))
        keep = result != ChatEngine.LiveDelivery.Unavailable
        return result
    } finally {
        if (!keep) handle?.let { withContext(NonCancellable) { runCatching { uploader.delete(it) } } }
    }
}
