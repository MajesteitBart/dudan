package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import nl.bartvandermeeren.dudan.desktop.LiveTestLauncher
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Transient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

@Serializable
data class HelperMonitor(
    val index: Int = 0,
    val primary: Boolean = false,
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 1920,
    val height: Int = 1080,
    val name: String = "",
    @SerialName("dpi_x") val dpiX: Int = 96,
    @SerialName("dpi_y") val dpiY: Int = 96,
    @SerialName("scale_percent") val scalePercent: Int = 100,
) {
    val isPortrait: Boolean get() = height > width
    val centerX: Int get() = x + width / 2
    val centerY: Int get() = y + height / 2
}

@Serializable
data class HelperWindow(
    val hwnd: Long = 0,
    val title: String = "",
    val process: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("monitor_index") val monitorIndex: Int = 0,
    val focused: Boolean = false,
    val minimized: Boolean = false,
    @SerialName("z_order") val zOrder: Int = Int.MAX_VALUE,
    val owner: Long = 0L,
    val layer: String = "window",
)

@Serializable
data class HelperFrame(
    @SerialName("frame_id") val frameId: Long = 0,
    @SerialName("ts_ms") val tsMs: Long = 0,
    @SerialName("monitor_index") val monitorIndex: Int = 0,
    @SerialName("origin_x") val originX: Int = 0,
    @SerialName("origin_y") val originY: Int = 0,
    @SerialName("screen_width") val screenWidth: Int = 1920,
    @SerialName("screen_height") val screenHeight: Int = 1080,
    @SerialName("image_width") val imageWidth: Int = 1280,
    @SerialName("image_height") val imageHeight: Int = 720,
    @SerialName("active_window") val activeWindow: String = "",
    @SerialName("active_process") val activeProcess: String = "",
    @SerialName("cursor_x") val cursorX: Int = 0,
    @SerialName("cursor_y") val cursorY: Int = 0,
    val hash: String = "",
    @SerialName("capture_ms") val captureMs: Long = 0,
    val backend: String = "",
    @SerialName("jpeg_b64") val jpegB64: String = "",
    val windows: List<HelperWindow>? = null,
    val monitors: List<HelperMonitor>? = null,
    @Transient val foregroundHwnd: Long = 0,
    @SerialName("tile_hashes") val tileHashes: List<Long> = emptyList(),
    @SerialName("masked_regions") val maskedRegions: Int = -1,
    @SerialName("whole_screen") val wholeScreen: Boolean = false,
    @Transient val completedMs: Long? = null,
) {
    /**
     * Translates screenshot-space (x, y) into physical virtual-desktop coordinates using
     * pixel-center mapping strictly clamped within this monitor's bounds so negative-origin
     * monitors (left/above primary) never bleed across 0 onto an adjacent monitor.
     */
    fun toScreenPoint(imageX: Int, imageY: Int): Pair<Int, Int> {
        val w = imageWidth.coerceAtLeast(1)
        val h = imageHeight.coerceAtLeast(1)
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)
        val clampedX = imageX.coerceIn(0, w - 1)
        val clampedY = imageY.coerceIn(0, h - 1)
        val relX = ((((clampedX.toLong() * 2L + 1L) * sw.toLong() - w.toLong()).coerceAtLeast(0L)) / (2L * w.toLong()))
            .toInt()
            .coerceIn(0, sw - 1)
        val relY = ((((clampedY.toLong() * 2L + 1L) * sh.toLong() - h.toLong()).coerceAtLeast(0L)) / (2L * h.toLong()))
            .toInt()
            .coerceIn(0, sh - 1)
        return (originX + relX) to (originY + relY)
    }

    /**
     * Maps a physical virtual-desktop point into screenshot-space, returning null when the point
     * lies on a different monitor.
     */
    fun toImagePoint(screenX: Int, screenY: Int): Pair<Int, Int>? {
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)
        if (screenX < originX || screenX >= originX + sw || screenY < originY || screenY >= originY + sh) {
            return null
        }
        val w = imageWidth.coerceAtLeast(1)
        val h = imageHeight.coerceAtLeast(1)
        val ix = (((screenX - originX).toLong() * w.toLong()) / sw.toLong()).toInt().coerceIn(0, w - 1)
        val iy = (((screenY - originY).toLong() * h.toLong()) / sh.toLong()).toInt().coerceIn(0, h - 1)
        return ix to iy
    }
}

@Serializable
data class HelperRect(
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
)

@Serializable
data class TurnLease(
    @SerialName("lease_id") val leaseId: Long = 0L,
    @SerialName("frame_id") val frameId: Long = 0L,
    val gen: Long = 0L,
    @SerialName("foreground_hwnd") val foregroundHwnd: Long = 0L,
    @SerialName("active_window") val activeWindow: String = "",
    @SerialName("active_process") val activeProcess: String = "",
    @SerialName("max_steps") val maxSteps: Int = 16,
    @SerialName("ttl_ms") val ttlMs: Long = 8_000L,
    @SerialName("allow_hwnd_change") val allowHwndChange: Boolean = false,
    @SerialName("ts_ms") val tsMs: Long = 0L,
    @SerialName("stream_source") val streamSource: Long? = null,
    @SerialName("stream_age_ms") val streamAgeMs: Long? = null,
    @SerialName("stream_cursor_x") val streamCursorX: Int? = null,
    @SerialName("stream_cursor_y") val streamCursorY: Int? = null,
)

@Serializable
data class HelperUiElement(
    val id: Int = 0,
    val name: String = "",
    @SerialName("control_type") val controlType: String = "",
    val rect: HelperRect = HelperRect(),
    @SerialName("center_x") val centerX: Int = 0,
    @SerialName("center_y") val centerY: Int = 0,
    val focused: Boolean = false,
    val hwnd: Long = 0L,
    val layer: Int = 0,
    val ancestor: String = "",
    val dialog: String = "",
    @SerialName("runtime_id") val runtimeId: Int? = null,
) {
    fun toSummary(): UiElementSummary = UiElementSummary(
        id = id,
        name = name,
        controlType = controlType,
        x = rect.x,
        y = rect.y,
        w = rect.width,
        h = rect.height,
        centerX = centerX,
        centerY = centerY,
        focused = focused,
    )

    fun toControlCandidate(): UiControlCandidate = UiControlCandidate(
        id = id.toString(),
        name = name,
        role = controlType,
        bounds = "${rect.x},${rect.y} ${rect.width}x${rect.height}",
        state = listOfNotNull("focused".takeIf { focused }, contextLabel()).joinToString(", "),
    )
}

@Serializable
data class UiElementListResult(
    val hwnd: Long = 0L,
    @SerialName("active_window") val activeWindow: String = "",
    @SerialName("active_process") val activeProcess: String = "",
    @SerialName("window_rect") val windowRect: HelperRect = HelperRect(),
    val elements: List<HelperUiElement> = emptyList(),
    val total: Int = 0,
    val truncated: Boolean = false,
    @SerialName("timed_out") val timedOut: Boolean = false,
    @SerialName("uia_ms") val uiaMs: Long = 0L,
    @SerialName("capture_ms") val captureMs: Long = 0L,
)

@Serializable
data class FindUiElementResult(
    val hwnd: Long = 0L,
    val query: String = "",
    val elements: List<HelperUiElement> = emptyList(),
    val matched: HelperUiElement? = null,
    val ambiguous: Boolean = false,
    @SerialName("timed_out") val timedOut: Boolean = false,
    @SerialName("uia_ms") val uiaMs: Long = 0L,
    @SerialName("capture_ms") val captureMs: Long = 0L,
)

@Serializable
data class ValidateUiElementResult(
    val valid: Boolean = false,
    val hwnd: Long = 0L,
    val element: HelperUiElement? = null,
    val reason: String? = null,
    @SerialName("uia_ms") val uiaMs: Long = 0L,
    @SerialName("capture_ms") val captureMs: Long = 0L,
)

@Serializable
data class ArrangeWindowResult(
    val arranged: Boolean = false,
    val hwnd: Long = 0L,
    val layout: String = "",
    @SerialName("monitor_index") val monitorIndex: Int = 0,
    val rect: HelperRect = HelperRect(),
    val title: String = "",
    val process: String = "",
)

@Serializable
data class LaunchAppResult(
    val launched: Boolean = false,
    val target: String = "",
    val resolved: String = "",
    val kind: String = "",
    val candidates: List<String> = emptyList(),
)

@Serializable
data class LiveOverlayAnnotation(
    val id: String,
    val kind: String,
    val x: Int,
    val y: Int,
    val w: Int = 0,
    val h: Int = 0,
    val label: String? = null,
    @SerialName("color_hex") val colorHex: String? = null,
    @SerialName("anchor_hwnd") val anchorHwnd: Long? = null,
    @SerialName("rel_x") val relX: Int? = null,
    @SerialName("rel_y") val relY: Int? = null,
    @SerialName("ttl_ms") val ttlMs: Long? = null,
    val group: String? = null,
    val element: AnnotationElement? = null,
    @SerialName("anchor_width") val anchorWidth: Int? = null,
    @SerialName("anchor_height") val anchorHeight: Int? = null,
)

@Serializable
data class HelperCursorInfo(
    val x: Int = 0,
    val y: Int = 0,
    @SerialName("monitor_index") val monitorIndex: Int = 0,
    @SerialName("active_window_monitor") val activeWindowMonitor: Int = 0,
    @SerialName("active_window") val activeWindow: String = "",
    @SerialName("active_process") val activeProcess: String = "",
    val monitors: List<HelperMonitor> = emptyList(),
    @SerialName("foreground_hwnd") val foregroundHwnd: Long = 0L,
)

@Serializable
data class HelperRingMeta(
    @SerialName("frame_id") val frameId: Long = 0,
    @SerialName("ts_ms") val tsMs: Long = 0,
    @SerialName("monitor_index") val monitorIndex: Int = 0,
    @SerialName("active_window") val activeWindow: String = "",
    @SerialName("active_process") val activeProcess: String = "",
    @SerialName("image_width") val imageWidth: Int = 0,
    @SerialName("image_height") val imageHeight: Int = 0,
    val bytes: Int = 0,
)

sealed interface HelperEvent {
    data class Ready(val monitors: List<HelperMonitor>) : HelperEvent
    data class HotkeyDown(val tsMs: Long) : HelperEvent
    data class HotkeyUp(val tsMs: Long) : HelperEvent
    data class HotkeyCancel(val reason: String, val tsMs: Long) : HelperEvent
    data class SendNow(val request: Long) : HelperEvent
    data class KillEscTwice(val tsMs: Long) : HelperEvent
    data class UserTakeover(val reason: String, val tsMs: Long, val detail: JsonObject? = null) : HelperEvent
    data class OverlayStopClick(val tsMs: Long) : HelperEvent
    data class FrameChanged(val frame: HelperFrame) : HelperEvent
    data class CaptureTransient(val source: String) : HelperEvent
    data class Disconnected(val exitCode: Int?) : HelperEvent
}

class HelperCaptureBlockedException : IllegalStateException("Screen capture blocked")
private class StaleNativeTarget : IllegalStateException("stale frame: input target changed")

// Keep native diagnostics finite even when working with a different helper version.
private val targetReasons = setOf(
    "token", "gen", "foreground", "root", "role", "read_only", "path_len", "anchor_role",
    "anchor_name", "anchor_runtime", "same_element", "rect", "focus", "point", "provider",
    "deadline", "unavailable", "window", "region", "capture", "hover", "inspector", "view",
)
private val targetAnchors = setOf("leaf", "control", "row", "dialog", "document", "root")

interface LiveHelper {
    val events: SharedFlow<HelperEvent>
    val pointerVisible: StateFlow<Boolean> get() = MutableStateFlow(false)
    val isRunning: Boolean
    val capabilities: Set<String> get() = emptySet()
    val supportsLease: Boolean get() = "authorize_turn" in capabilities

    suspend fun start(): Boolean
    suspend fun configure(hotkey: String, inkRgb: Int, bgRgb: Int, accentRgb: Int)
    suspend fun setActing(acting: Boolean, gen: Long? = null)
    suspend fun cancel(gen: Long? = null)
    suspend fun startStream(maxWidth: Int = 1280, quality: Int = 78, intervalMs: Long = 300, ringSeconds: Long = 300)
    suspend fun stopStream()
    suspend fun snapshot(
        maxWidth: Int = 1280,
        quality: Int = 78,
        includeWindows: Boolean = true,
        monitor: Int? = null,
    ): HelperFrame
    /** One read-only image, requested only after explicit one-shot consent. */
    suspend fun snapshotWholeScreen(): HelperFrame = throw HelperCaptureBlockedException()
    suspend fun snapshotCropped(
        crop: HelperRect,
        maxWidth: Int = 1280,
        quality: Int = 78,
        includeWindows: Boolean = false,
        monitor: Int? = null,
    ): HelperFrame = snapshot(maxWidth, quality, includeWindows, monitor)
    suspend fun inputActivity(session: Long): JsonObject? = null
    suspend fun isDesktopUnlocked(): Boolean? = true

    /** Fast lightweight turn lease (~1 ms) authorizing a bounded multi-step batch on `(gen, foreground_hwnd)`. */
    suspend fun authorizeTurn(
        gen: Long,
        maxSteps: Int = 16,
        ttlMs: Long = 8_000L,
        allowHwndChange: Boolean = false,
        sourceFrame: Long? = null,
    ): TurnLease = TurnLease(
        leaseId = 0L,
        frameId = 0L,
        gen = gen,
        maxSteps = maxSteps,
        ttlMs = ttlMs,
        allowHwndChange = allowHwndChange,
    )

    /** One planning frame (or optional multi-step lease) per native command. Read-only snapshots never grant input. */
    suspend fun guardedSnapshot(
        gen: Long,
        maxWidth: Int = 1280,
        quality: Int = 78,
        includeWindows: Boolean = false,
        monitor: Int? = null,
        crop: HelperRect? = null,
        leaseSteps: Int? = null,
        allowHwndChange: Boolean? = null,
    ): HelperFrame = snapshot(maxWidth, quality, includeWindows, monitor)

    /** Null requests a lightweight turn lease (or fallback local frame) for a shortcut without a planner image. */
    suspend fun <T> guardedInput(frame: HelperFrame?, gen: Long, block: suspend () -> T): T = block()

    /** Runs a multi-step deterministic batch under one active [TurnLease]. */
    suspend fun <T> guardedLeaseInput(lease: TurnLease, gen: Long, block: suspend () -> T): T = block()

    /** Runs a single streamed step against an active multi-step [TurnLease], decrementing remaining steps. */
    suspend fun <T> guardedLeaseStep(lease: TurnLease, gen: Long, block: suspend () -> T): T = block()

    suspend fun ringList(limit: Int = 30): List<HelperRingMeta>
    suspend fun ringGet(frameId: Long): HelperFrame
    suspend fun ringClear(): Boolean = false
    suspend fun cursorInfo(): HelperCursorInfo
    suspend fun listWindows(): List<HelperWindow>
    suspend fun focusedUiElement(hwnd: Long): HelperUiElement? = null
    suspend fun inspectTarget(
        gen: Long, point: Pair<Int, Int>?, prior: Long? = null, controlType: String? = null,
    ): LiveInputTarget =
        error("Input target inspection unavailable")
    suspend fun listUiElements(
        hwnd: Long? = null,
        maxElements: Int = 200,
        timeoutMs: Long = 145L,
    ): UiElementListResult = UiElementListResult()
    suspend fun findUiElement(
        query: String,
        hwnd: Long? = null,
        controlType: String? = null,
        maxElements: Int = 10,
        timeoutMs: Long = 65L,
    ): FindUiElementResult = FindUiElementResult(query = query)
    suspend fun validateUiElement(
        hwnd: Long? = null,
        x: Int? = null,
        y: Int? = null,
        name: String? = null,
        controlType: String? = null,
        timeoutMs: Long = 65L,
    ): ValidateUiElementResult = ValidateUiElementResult(valid = false)
    suspend fun move(x: Int, y: Int, speed: CursorSpeed, gen: Long? = null)
    suspend fun click(x: Int, y: Int, button: String = "left", count: Int = 1, speed: CursorSpeed, gen: Long? = null)
    suspend fun reflexElement(rule: JsonObject, gen: Long): ReflexResult = error("Repeated control clicks unavailable")
    suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, button: String = "left", speed: CursorSpeed, gen: Long? = null)
    suspend fun stroke(points: List<Pair<Int, Int>>, speed: CursorSpeed, gen: Long? = null) {
        throw UnsupportedOperationException("Helper does not support strokes")
    }
    suspend fun scroll(dx: Int, dy: Int, x: Int? = null, y: Int? = null, gen: Long? = null)
    suspend fun typeText(text: String, gen: Long? = null)
    suspend fun press(chord: String, gen: Long? = null)
    suspend fun focusWindow(query: String, gen: Long? = null): HelperWindow
    suspend fun focusWindowByHwnd(hwnd: Long, gen: Long? = null): HelperWindow = focusWindow(hwnd.toString(), gen)
    suspend fun arrangeWindow(
        layout: String,
        hwnd: Long? = null,
        monitorIndex: Int? = null,
        gen: Long? = null,
    ): ArrangeWindowResult = ArrangeWindowResult(arranged = false, layout = layout)
    suspend fun launchApp(target: String, gen: Long? = null): LaunchAppResult = LaunchAppResult(launched = false, target = target)
    suspend fun overlayAnnotations(annotations: List<LiveOverlayAnnotation>, mode: String = "replace") {}
    suspend fun presentAnnotation(mark: LiveOverlayAnnotation): Long? {
        overlayAnnotations(listOf(mark), "upsert")
        return null
    }
    suspend fun overlayUpdate(
        state: String,
        caption: String,
        targetX: Int? = null,
        targetY: Int? = null,
        fromX: Int? = null,
        fromY: Int? = null,
        highlight: IntArray? = null,
        countdownMs: Long? = null,
        countdownTotalMs: Long? = null,
        subPill: String? = null,
        bubbleText: String? = null,
        bubbleTyping: Boolean? = null,
        monitor: Int? = null,
    )
    suspend fun overlayUpdateRich(
        state: String,
        caption: String,
        targetX: Int? = null,
        targetY: Int? = null,
        fromX: Int? = null,
        fromY: Int? = null,
        highlight: IntArray? = null,
        countdownMs: Long? = null,
        countdownTotalMs: Long? = null,
        subPill: String? = null,
        bubbleText: String? = null,
        bubbleTyping: Boolean? = null,
        monitor: Int? = null,
        annotations: List<LiveOverlayAnnotation>? = null,
        toastTitle: String? = null,
        toastBody: String? = null,
        toastBadge: String? = null,
        activeRules: List<String>? = null,
        micPaused: Boolean? = null,
    ) = overlayUpdate(
        state = state,
        caption = caption,
        targetX = targetX,
        targetY = targetY,
        fromX = fromX,
        fromY = fromY,
        highlight = highlight,
        countdownMs = countdownMs,
        countdownTotalMs = countdownTotalMs,
        subPill = subPill,
        bubbleText = bubbleText,
        bubbleTyping = bubbleTyping,
        monitor = monitor,
    )
    fun overlayAudio(level: Float) {}
    suspend fun sendKey(request: Long, enabled: Boolean) {}
    suspend fun overlayCapture(enabled: Boolean) {}
    suspend fun overlayClear()
    fun close()
}

/** Coroutine-local capability token supporting single-use planning frames and bounded multi-step turn leases. */
internal class InputPermit(
    private val session: Any,
    val generation: Long,
    private val tokenId: Long,
    maxSteps: Int = 1,
    val isLease: Boolean = false,
    val streamSource: Long? = null,
) : AbstractCoroutineContextElement(Key) {
    constructor(session: Any, generation: Long, frame: HelperFrame, maxSteps: Int = 1) : this(
        session = session,
        generation = generation,
        tokenId = frame.frameId,
        maxSteps = maxSteps,
        isLease = maxSteps > 1,
    )

    constructor(session: Any, generation: Long, lease: TurnLease) : this(
        session = session,
        generation = generation,
        tokenId = lease.leaseId.takeIf { it > 0L } ?: lease.frameId,
        maxSteps = lease.maxSteps.coerceAtLeast(1),
        isLease = true,
        streamSource = lease.streamSource,
    )

    companion object Key : CoroutineContext.Key<InputPermit>
    private val remaining = AtomicInteger(maxSteps.coerceAtLeast(1))
    @Volatile var observedFocus: LiveInputTarget? = null

    fun claim(owner: Any?, gen: Long?): Long {
        check(session === owner && generation == gen && tokenId > 0) {
            "Input does not belong to this session or instruction"
        }
        val left = remaining.getAndUpdate { if (it > 0) it - 1 else 0 }
        check(left > 0) { "Input frame already used" }
        return tokenId
    }
}

internal fun Json.decodeNativeFrame(
    data: JsonElement,
    history: Boolean = false,
    nowMs: Long = java.time.Instant.now().toEpochMilli(),
    expectedWholeScreen: Boolean = false,
): HelperFrame {
    val hwnd = data.jsonObject["foreground_hwnd"]?.jsonPrimitive?.longOrNull ?: 0L
    val frame = decodeFromJsonElement<HelperFrame>(data)
    if (frame.backend !in setOf("dxgi", "gdi", "foreground") || frame.jpegB64.isEmpty() ||
        frame.hash.isBlank() || frame.frameId <= 0 || frame.tsMs <= 0L ||
        (!history && nowMs - frame.tsMs !in -50L..15_000L)
    ) throw HelperCaptureBlockedException()
    return FramePrivacy.acceptNative(frame.copy(foregroundHwnd = hwnd), expectedWholeScreen)
}

/**
 * True when a newer guarded frame still shows the window and monitor the plan was made from.
 * Only then may a later input in the same instruction reuse the plan's coordinates. A different
 * window, title, process, monitor or scale means the target may have changed, so replan.
 */
fun HelperFrame.sameTargetAs(planned: HelperFrame): Boolean =
    foregroundHwnd != 0L && foregroundHwnd == planned.foregroundHwnd &&
        activeWindow == planned.activeWindow && activeProcess == planned.activeProcess &&
        monitorIndex == planned.monitorIndex && originX == planned.originX && originY == planned.originY &&
        screenWidth == planned.screenWidth && screenHeight == planned.screenHeight &&
        imageWidth == planned.imageWidth && imageHeight == planned.imageHeight

// The helper paces individual keys, including Shift and Unicode. Allow for scheduling jitter
// on top of that work. Takeover and cancellation still preempt a write immediately.
internal fun typingTimeoutMs(text: String): Long = 10_000L + 60L * text.length

internal sealed class TypingFailure(message: String, cause: Throwable) : Exception(message, cause)
internal class TypingInterrupted(cause: Throwable) : TypingFailure("typing_interrupted", cause)
internal class TypingUnverified(cause: Throwable) : TypingFailure("typing_unverified", cause)

// Rust reports window/lease rejection before sending any keys. Only uncertain delivery
// (including a broken connection) needs the non-replayable typing error.
internal fun typingFailure(error: Exception): Exception = when {
    error.message == "typing_unverified" -> TypingUnverified(error)
    error is java.io.IOException || error is HelperCaptureBlockedException ||
        error.message == "typing_interrupted" -> TypingInterrupted(error)
    else -> error
}

/**
 * Process supervisor and JSONL RPC client for Dudan's native Windows helper (`dudan-live-helper.exe`).
 * The helper normally exits on stdin EOF. A stuck process loses its tickets and pipes on retirement.
 */
class NativeHelperClient internal constructor(
    private val spawn: () -> Process?,
    private val openControl: () -> (Int, Long, Long) -> Boolean,
) : LiveHelper {
    constructor(exeResolver: () -> File? = ::resolveHelperExe) : this(
        spawn = { exeResolver()?.takeIf(File::isFile)?.let { ProcessBuilder(it.absolutePath, "--priority-control").start() } },
        openControl = { HelperTransport.windowsControl() },
    )

    internal var frameTrace: LiveTrace? = null
    internal var onReaderRestart: (() -> Unit)? = null

    private class ActiveInputToken(
        val owner: Any,
        val gen: Long,
        val tokenId: Long,
        val frameRef: WeakReference<HelperFrame>? = null,
        val leaseRef: WeakReference<TurnLease>? = null,
        var remainingSteps: Int = 1,
        val isLease: Boolean = false,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val seq = AtomicLong(1)
    private val annotationFrames = AnnotationFrames()
    private val stateLock = Any()
    private val startLock = Mutex()
    private var readerStarted = false
    private val supervisor = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycle = AtomicLong()
    @Volatile private var connection: HelperTransport? = null
    private var stopped = CompletableDeferred(Unit)
    private var configuration: JsonObject? = null
    private var highestGeneration = 0L
    private var revokedThrough = 0L
    private var lastRestartNanos = 0L
    @Volatile private var session: HelperTransport? = null
    private var activeToken: ActiveInputToken? = null

    // A late frame or lease acknowledgement cannot restore a revoked ticket.
    private fun fence(gen: Long) {
        revokedThrough = maxOf(revokedThrough, gen)
        if ((activeToken?.gen ?: 0) <= revokedThrough) activeToken = null
    }

    @Volatile private var _capabilities: Set<String> = emptySet()

    private val _events = MutableSharedFlow<HelperEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<HelperEvent> = _events.asSharedFlow()
    override val pointerVisible = MutableStateFlow(false)

    override val isRunning: Boolean
        get() = session?.process?.isAlive == true

    override val capabilities: Set<String>
        get() = _capabilities

    override suspend fun start(): Boolean = start(lifecycle.get())

    private suspend fun start(cycle: Long): Boolean = startLock.withLock {
        withContext(Dispatchers.IO) {
            if (cycle != lifecycle.get()) return@withContext false
            if (isRunning) return@withContext true
            session?.let { retire(it, "exit") }
            // Wait for revocation and the bounded shutdown attempt. A failed
            // termination must not permanently disable a later fresh start.
            synchronized(stateLock) { stopped }.await()
            if (cycle != lifecycle.get()) return@withContext false
            val post = openControl()
            val process = spawn() ?: return@withContext false
            val owner = HelperTransport(process, post, ::handleEvent, ::retire)
            val attached = synchronized(stateLock) {
                if (lifecycle.get() == cycle) connection = owner
                connection === owner
            }
            if (!attached) {
                owner.stop()
                return@withContext false
            }
            try {
                val ready = owner.start()
                val caps = ready["capabilities"]?.let { json.decodeFromJsonElement<List<String>>(it).toSet() }.orEmpty()
                if (ready["guard_version"]?.jsonPrimitive?.longOrNull != 1L ||
                    "frame_privacy" !in caps || "target_guard" !in caps
                ) return@withContext false
                val monitors = ready["monitors"]?.let { json.decodeFromJsonElement<List<HelperMonitor>>(it) }.orEmpty()
                // Restore only the hotkey and theme. Never replay a command, lease,
                // capture consent or arm from a disconnected process.
                synchronized(stateLock) { configuration }?.let { config ->
                    val id = seq.getAndIncrement()
                    val reply = owner.request(id, JsonObject(config + ("id" to JsonPrimitive(id))), 2_000L) {}
                    if (reply["ok"]?.jsonPrimitive?.booleanOrNull != true) return@withContext false
                }
                synchronized(stateLock) {
                    if (connection !== owner || lifecycle.get() != cycle) return@withContext false
                    _capabilities = caps
                    session = owner
                    if (readerStarted) {
                        frameTrace?.span()?.event("helper.reader.restart")
                        onReaderRestart?.invoke()
                    }
                    readerStarted = true
                    _events.tryEmit(HelperEvent.Ready(monitors))
                }
                true
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                false
            } finally {
                if (session !== owner) retire(owner, "handshake")
            }
        }
    }

    private fun retire(failed: HelperTransport?, reason: String) {
        val done = CompletableDeferred<Unit>()
        val owner: HelperTransport
        val cycle: Long
        val restart: Boolean
        val through: Long
        val backoff: Boolean
        synchronized(stateLock) {
            if (reason == "close") {
                lifecycle.incrementAndGet()
                configuration = null
            } else if (connection !== failed) return
            owner = connection ?: return
            cycle = lifecycle.get()
            restart = session === owner && reason != "close"
            val now = System.nanoTime()
            backoff = lastRestartNanos != 0L && now - lastRestartNanos < 1_000_000_000L
            if (restart) lastRestartNanos = now
            connection = null
            session = null
            stopped = done
            pointerVisible.value = false
            _capabilities = emptySet()
            activeToken = null
            fence(highestGeneration)
            through = revokedThrough
        }
        owner.revokeAll()
        if (restart) {
            if (reason == "input_timeout") frameTrace?.span()?.event(
                "helper.worker_restart", "worker" to "input", "reason" to "timeout", "gen" to through,
            )
            frameTrace?.span()?.event("helper.restart", "reason" to reason, "through" to through)
            _events.tryEmit(HelperEvent.Disconnected(runCatching { owner.process.exitValue() }.getOrNull()))
        }
        supervisor.launch {
            val exited = runCatching { owner.stop() }.getOrDefault(false)
            done.complete(Unit)
            if (!exited) {
                frameTrace?.span()?.event("helper.abandoned", "through" to through)
                System.getLogger("dudan.live").log(System.Logger.Level.WARNING,
                    "Revoked helper did not exit after forced shutdown. Abandoning its pipes.")
                owner.abandon()
            }
            if (restart && lifecycle.get() == cycle) {
                if (backoff) delay(1_000L)
                val running = runCatching { start(cycle) }.getOrDefault(false)
                frameTrace?.span()?.event("helper.restarted", "running" to running)
            }
        }
    }

    private fun handleEvent(owner: HelperTransport, name: String, obj: JsonObject) {
        if (connection !== owner) return
        val ts = obj["ts_ms"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        when (name) {
            "pointer_visible" -> synchronized(stateLock) {
                if (connection === owner) pointerVisible.value = obj["visible"]?.jsonPrimitive?.booleanOrNull == true
            }
            "worker_restart" -> {
                val gen = obj["gen"]?.jsonPrimitive?.longOrNull ?: return
                val revoked = obj["revoked"]?.jsonPrimitive?.booleanOrNull != false
                synchronized(stateLock) {
                    if (connection !== owner) return
                    if (revoked) fence(gen)
                }
                frameTrace?.span()?.event("helper.worker_restart", "worker" to obj["worker"],
                    "reason" to obj["reason"], "gen" to gen, "epoch" to obj["epoch"], "revoked" to revoked)
                if (obj["recycle"]?.jsonPrimitive?.booleanOrNull == true) {
                    val attached = obj["attached"]?.jsonPrimitive?.booleanOrNull == true
                    retire(owner, if (attached) "focus_attached" else "worker_limit")
                }
            }
            "annotation_visible", "annotation_dropped" -> annotationFrames.receive(obj)
            "hotkey_down" -> _events.tryEmit(HelperEvent.HotkeyDown(ts))
            "hotkey_up" -> _events.tryEmit(HelperEvent.HotkeyUp(ts))
            "hotkey_cancel" -> {
                val reason = obj["reason"]?.jsonPrimitive?.contentOrNull ?: "chord"
                _events.tryEmit(HelperEvent.HotkeyCancel(reason, ts))
            }
            "send_now" -> obj["request"]?.jsonPrimitive?.longOrNull?.let { _events.tryEmit(HelperEvent.SendNow(it)) }
            "kill_esc_twice" -> _events.tryEmit(HelperEvent.KillEscTwice(ts))
            "user_takeover" -> {
                val reason = obj["reason"]?.jsonPrimitive?.contentOrNull ?: "input"
                synchronized(stateLock) {
                    if (connection !== owner) return
                    fence(highestGeneration)
                }
                _events.tryEmit(HelperEvent.UserTakeover(reason, ts, obj["detail"] as? JsonObject))
            }
            "overlay_stop_click" -> _events.tryEmit(HelperEvent.OverlayStopClick(ts))
            "capture_transient" -> _events.tryEmit(HelperEvent.CaptureTransient("stream"))
            "frame_changed" -> {
                val frameEl = obj["frame"] ?: return
                runCatching { json.decodeNativeFrame(frameEl) }.getOrNull()?.let { frame ->
                    val completed = obj["completed_ms"]?.jsonPrimitive?.longOrNull
                        ?.takeIf { it in frame.tsMs..System.currentTimeMillis() }
                    if (connection === owner) _events.tryEmit(HelperEvent.FrameChanged(frame.copy(completedMs = completed)))
                }
            }
        }
    }

    private suspend fun call(payload: JsonObject, timeoutMs: Long = 10_000L): JsonElement {
        val owner = checkNotNull(session) { "Guarded helper unavailable" }
        val context = currentCoroutineContext()
        val cmdName = payload["cmd"]?.jsonPrimitive?.contentOrNull
        val isGuardedInput = cmdName in GUARDED_INPUT_COMMANDS
        var leaseId: Long? = null
        val source = if (isGuardedInput) {
            val permit = checkNotNull(context[InputPermit]) { "Input requires a guarded frame" }
            val id = permit.claim(owner, payload["gen"]?.jsonPrimitive?.longOrNull)
            if (permit.isLease) leaseId = id
            permit.streamSource ?: id
        } else {
            null
        }
        val targetToken = if (isGuardedInput) inputTargetToken(payload) else null
        val id = seq.getAndIncrement()
        val generation = payload["gen"]?.jsonPrimitive?.longOrNull

        val full = buildJsonObject {
            put("id", id)
            if (source != null) {
                put("source_frame", source)
                if (targetToken != null) put("target_token", targetToken)
                leaseId?.let { put("lease_id", it) }
            }
            payload.forEach { (k, v) -> put(k, v) }
        }

        val trace = if (isGuardedInput || cmdName in TRACE_OBSERVATIONS) LiveTrace.current() else null
        trace?.event("helper.request", "requestId" to id, "payload" to full)
        val resp = try {
            owner.request(id, full, timeoutMs) {
                context.ensureActive()
                if (isGuardedInput) checkNotNull(context[GoalExecution]) { "Input requires a goal generation" }.checkCurrent()
                synchronized(stateLock) {
                    check(owner === session) { "Helper session changed" }
                    if (generation != null) check(generation > revokedThrough) { "Revoked instruction" }
                }
            }.also {
                if (owner !== session) throw java.io.IOException("Helper session changed")
            }
        } catch (e: Exception) {
            trace?.event("helper.interrupted", "requestId" to id, "cause" to e.javaClass.simpleName)
            throw e
        }
        val ok = resp["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        trace?.event(
            "helper.response", "requestId" to id, "ok" to ok, "data" to resp["data"], "error" to resp["error"],
            "targetReason" to (resp["target_reason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it in targetReasons },
            "targetAnchor" to (resp["target_anchor"] as? JsonPrimitive)?.contentOrNull?.takeIf { it in targetAnchors },
        )
        if (!ok) {
            if (isGuardedInput || (generation != null && (cmdName == "snapshot" || cmdName == "authorize_turn"))) {
                synchronized(stateLock) {
                    val token = activeToken
                    if (token?.owner === owner && (generation == null || token.gen <= generation)) activeToken = null
                }
            }
            val err = resp["error"]?.jsonPrimitive?.contentOrNull ?: "Unknown helper error"
            if (err == "stale frame: input target changed") throw StaleNativeTarget()
            if (err == "capture_transient") {
                _events.tryEmit(HelperEvent.CaptureTransient(cmdName ?: "snapshot"))
                throw HelperCaptureTransientException()
            }
            if (err == "capture_blocked") throw HelperCaptureBlockedException()
            if (err == "system_panel_hidden") throw SystemPanelHidden()
            error(err)
        }
        return resp["data"] ?: buildJsonObject {}
    }

    override suspend fun configure(hotkey: String, inkRgb: Int, bgRgb: Int, accentRgb: Int) {
        val config = buildJsonObject {
            put("cmd", "configure")
            put("hotkey", hotkey)
            put("overlay_ink", inkRgb)
            put("overlay_bg", bgRgb)
            put("overlay_accent", accentRgb)
        }
        val owner = session
        call(config)
        synchronized(stateLock) { if (owner === session) configuration = config }
    }

    override suspend fun setActing(acting: Boolean, gen: Long?) {
        if (!acting) return cancel(gen)
        val generation = requireNotNull(gen)
        val owner = synchronized(stateLock) {
            check(generation > revokedThrough) { "Revoked instruction" }
            highestGeneration = maxOf(highestGeneration, generation)
            checkNotNull(session)
        }
        try {
            call(buildJsonObject {
                put("cmd", "set_acting")
                put("acting", true)
                put("gen", generation)
            })
        } catch (e: Exception) {
            if (session === owner) withContext(NonCancellable) { cancel(generation) }
            throw e
        }
    }

    override suspend fun cancel(gen: Long?) {
        val (owner, through) = synchronized(stateLock) {
            val through = gen ?: highestGeneration
            fence(through)
            (session ?: return) to through
        }
        runCatching { owner.revoke(seq.getAndIncrement(), through) }
    }

    override suspend fun startStream(maxWidth: Int, quality: Int, intervalMs: Long, ringSeconds: Long) {
        call(buildJsonObject {
            put("cmd", "start_stream")
            put("max_width", maxWidth)
            put("quality", quality)
            put("interval_ms", intervalMs)
            put("ring_seconds", ringSeconds)
        })
    }

    override suspend fun stopStream() {
        if (!isRunning) return
        runCatching { call(buildJsonObject { put("cmd", "stop_stream") }, timeoutMs = 2_000L) }
    }

    override suspend fun inputActivity(session: Long): JsonObject? = call(buildJsonObject {
        put("cmd", "input_activity")
        put("session", session)
    }, timeoutMs = 500L) as? JsonObject

    override suspend fun isDesktopUnlocked(): Boolean? = runCatching {
        call(buildJsonObject { put("cmd", "desktop_unlocked") }, timeoutMs = 1_000L)
            .jsonObject["unlocked"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
    }.getOrNull()

    override suspend fun authorizeTurn(
        gen: Long,
        maxSteps: Int,
        ttlMs: Long,
        allowHwndChange: Boolean,
        sourceFrame: Long?,
    ): TurnLease {
        val owner = checkNotNull(session) { "Guarded helper unavailable" }
        val data = call(buildJsonObject {
            put("cmd", "authorize_turn")
            put("gen", gen)
            if (sourceFrame != null) put("source_frame", sourceFrame)
            put("max_steps", maxSteps.coerceIn(1, 64))
            put("ttl_ms", ttlMs.coerceIn(500L, 15_000L))
            put("allow_hwnd_change", allowHwndChange)
        })
        val lease = json.decodeFromJsonElement<TurnLease>(data)
        val tokenId = lease.leaseId.takeIf { it > 0L } ?: lease.frameId
        check(tokenId > 0L) { "Invalid turn lease" }
        synchronized(stateLock) {
            check(owner === session) { "Helper session changed" }
            check(gen > revokedThrough && (activeToken?.gen ?: gen) <= gen) { "Stale turn lease" }
            activeToken = ActiveInputToken(
                owner = owner,
                gen = gen,
                tokenId = tokenId,
                leaseRef = WeakReference(lease),
                remainingSteps = lease.maxSteps.coerceIn(1, 64),
                isLease = true,
            )
        }
        return lease
    }

    private suspend fun failedStep(owner: HelperTransport, gen: Long, failure: Throwable): Nothing {
        if (failure is StaleNativeTarget) {
            // The read-only check failed before delivery. Discard its evidence,
            // but permit a new observation under the same instruction.
            synchronized(stateLock) {
                if (activeToken?.owner === owner && activeToken?.gen == gen) activeToken = null
            }
        } else withContext(NonCancellable) { if (owner === session) cancel(gen) }
        throw failure
    }

    override suspend fun <T> guardedInput(frame: HelperFrame?, gen: Long, block: suspend () -> T): T {
        val owner = checkNotNull(session)
        val permit = if (frame == null) {
            if (supportsLease) {
                val lease = authorizeTurn(gen, maxSteps = 1, ttlMs = 8_000L, allowHwndChange = true)
                synchronized(stateLock) {
                    check(session === owner && activeToken?.leaseRef?.get() === lease) { "Stale turn lease" }
                    activeToken = null
                }
                InputPermit(owner, gen, lease)
            } else {
                val source = guardedSnapshot(gen)
                synchronized(stateLock) {
                    check(session === owner && activeToken?.frameRef?.get() === source) { "Stale planning frame" }
                    activeToken = null
                }
                InputPermit(owner, gen, source)
            }
        } else {
            synchronized(stateLock) {
                val tok = activeToken
                check(
                    session === owner &&
                        tok != null &&
                        tok.owner === owner &&
                        tok.gen == gen &&
                        tok.frameRef?.get() === frame &&
                        tok.remainingSteps > 0,
                ) { "Stale planning frame" }
                tok.remainingSteps -= 1
                if (tok.remainingSteps <= 0) {
                    activeToken = null
                }
                InputPermit(owner, gen, tok.tokenId, maxSteps = 1, isLease = tok.isLease)
            }
        }
        return try {
            withContext(permit) { block() }
        } catch (failure: Throwable) {
            failedStep(owner, gen, failure)
        }
    }

    override suspend fun <T> guardedLeaseInput(lease: TurnLease, gen: Long, block: suspend () -> T): T {
        val owner = checkNotNull(session)
        val permit = synchronized(stateLock) {
            val tok = activeToken
            check(
                session === owner &&
                    tok != null &&
                    tok.owner === owner &&
                    tok.gen == gen &&
                    tok.leaseRef?.get() === lease &&
                    tok.remainingSteps > 0,
            ) { "Stale turn lease" }
            val steps = tok.remainingSteps
            activeToken = null
            InputPermit(owner, gen, tok.tokenId, maxSteps = steps, isLease = true, streamSource = lease.streamSource)
        }
        return try {
            withContext(permit) { block() }
        } catch (failure: Throwable) {
            failedStep(owner, gen, failure)
        }
    }

    override suspend fun <T> guardedLeaseStep(lease: TurnLease, gen: Long, block: suspend () -> T): T {
        val owner = checkNotNull(session)
        val permit = synchronized(stateLock) {
            val tok = activeToken
            check(
                session === owner &&
                    tok != null &&
                    tok.owner === owner &&
                    tok.gen == gen &&
                    tok.leaseRef?.get() === lease &&
                    tok.remainingSteps > 0,
            ) { "Stale turn lease" }
            tok.remainingSteps -= 1
            if (tok.remainingSteps <= 0) {
                activeToken = null
            }
            InputPermit(owner, gen, tok.tokenId, maxSteps = 1, isLease = true, streamSource = lease.streamSource)
        }
        return try {
            withContext(permit) { block() }
        } catch (failure: Throwable) {
            failedStep(owner, gen, failure)
        }
    }

    override suspend fun guardedSnapshot(
        gen: Long,
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
        crop: HelperRect?,
        leaseSteps: Int?,
        allowHwndChange: Boolean?,
    ): HelperFrame = capture(gen, maxWidth, quality, includeWindows, monitor, crop, leaseSteps, allowHwndChange)

    override suspend fun snapshot(
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
    ): HelperFrame = capture(null, maxWidth, quality, includeWindows, monitor, null, null, null)

    override suspend fun snapshotWholeScreen(): HelperFrame =
        capture(null, 1280, 78, false, null, null, null, null, wholeScreen = true)

    override suspend fun snapshotCropped(
        crop: HelperRect,
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
    ): HelperFrame = capture(null, maxWidth, quality, includeWindows, monitor, crop, null, null)

    private suspend fun capture(
        gen: Long?,
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
        crop: HelperRect?,
        leaseSteps: Int?,
        allowHwndChange: Boolean?,
        wholeScreen: Boolean = false,
    ): HelperFrame {
        val owner = checkNotNull(session)
        val data = call(buildJsonObject {
            put("cmd", "snapshot")
            if (wholeScreen) put("whole_screen", true)
            if (gen != null) put("gen", gen)
            if (monitor != null) put("monitor", monitor)
            put("max_width", maxWidth)
            put("quality", quality)
            put("include_windows", includeWindows)
            if (crop != null) {
                put("crop", buildJsonObject {
                    put("x", crop.x)
                    put("y", crop.y)
                    put("width", crop.width)
                    put("height", crop.height)
                })
            }
            if (leaseSteps != null && supportsLease) {
                put("lease_steps", leaseSteps.coerceIn(1, 64))
            }
            if (allowHwndChange != null && supportsLease) {
                put("allow_hwnd_change", allowHwndChange)
            }
        })
        val frame = json.decodeNativeFrame(data, expectedWholeScreen = wholeScreen)
        FramePrivacy.trace(frame, LiveTrace.current() ?: frameTrace?.span())
        synchronized(stateLock) {
            check(owner === session) { "Helper session changed" }
            if (gen != null) {
                check(gen > revokedThrough && (activeToken?.gen ?: gen) <= gen) { "Stale planning frame" }
                val effectiveSteps = if (supportsLease && leaseSteps != null) leaseSteps.coerceIn(1, 64) else 1
                activeToken = ActiveInputToken(
                    owner = owner,
                    gen = gen,
                    tokenId = frame.frameId,
                    frameRef = WeakReference(frame),
                    remainingSteps = effectiveSteps,
                    isLease = effectiveSteps > 1,
                )
            }
        }
        return frame
    }

    override suspend fun ringList(limit: Int): List<HelperRingMeta> {
        val data = call(buildJsonObject {
            put("cmd", "ring_list")
            put("limit", limit)
        })
        val arr = data.jsonObject["frames"] ?: return emptyList()
        return json.decodeFromJsonElement(arr)
    }

    override suspend fun ringGet(frameId: Long): HelperFrame {
        val data = call(buildJsonObject {
            put("cmd", "ring_get")
            put("frame_id", frameId)
        })
        return json.decodeNativeFrame(data, history = true).also {
            FramePrivacy.trace(it, LiveTrace.current() ?: frameTrace?.span())
        }
    }

    override suspend fun ringClear(): Boolean {
        if (!isRunning) return false
        return runCatching {
            call(buildJsonObject { put("cmd", "ring_clear") }, timeoutMs = 1_500L)
                .jsonObject["cleared"]?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
    }

    override suspend fun cursorInfo(): HelperCursorInfo {
        val data = call(buildJsonObject { put("cmd", "cursor_info") })
        return json.decodeFromJsonElement(data)
    }

    override suspend fun listWindows(): List<HelperWindow> {
        val data = call(buildJsonObject { put("cmd", "list_windows") })
        val arr = data.jsonObject["windows"] ?: return emptyList()
        return json.decodeFromJsonElement(arr)
    }

    override suspend fun focusedUiElement(hwnd: Long): HelperUiElement? {
        if ("uia_focus" !in capabilities || hwnd <= 0L) return null
        val focused = readUiElements(hwnd, 1, 120L, focusedOnly = true)
        if (focused.hwnd != hwnd || focused.timedOut) return null
        return focused.elements.singleOrNull()?.takeIf { it.hwnd == hwnd && it.focused }
    }

    override suspend fun listUiElements(
        hwnd: Long?,
        maxElements: Int,
        timeoutMs: Long,
    ) = readUiElements(hwnd, maxElements, timeoutMs, focusedOnly = false)

    private suspend fun readUiElements(
        hwnd: Long?,
        maxElements: Int,
        timeoutMs: Long,
        focusedOnly: Boolean,
    ): UiElementListResult {
        if (!isRunning) return UiElementListResult()
        val data = call(
            buildJsonObject {
                put("cmd", "list_ui_elements")
                if (focusedOnly) put("focused_only", true)
                if (hwnd != null && hwnd > 0L) put("hwnd", hwnd)
                put("max_elements", maxElements.coerceIn(1, 512))
                put("timeout_ms", timeoutMs.coerceIn(20L, 250L))
            },
            timeoutMs = (timeoutMs + 500L).coerceAtLeast(1_000L),
        )
        return json.decodeFromJsonElement<UiElementListResult>(data).also { bindObservedFocus(it) }
    }

    override suspend fun findUiElement(
        query: String,
        hwnd: Long?,
        controlType: String?,
        maxElements: Int,
        timeoutMs: Long,
    ): FindUiElementResult {
        if (!isRunning) return FindUiElementResult(query = query)
        val data = call(
            buildJsonObject {
                put("cmd", "find_ui_element")
                if (hwnd != null && hwnd > 0L) put("hwnd", hwnd)
                put("query", query)
                if (!controlType.isNullOrBlank()) put("control_type", controlType)
                put("max_elements", maxElements.coerceIn(1, 512))
                put("timeout_ms", timeoutMs.coerceIn(20L, 250L))
            },
            timeoutMs = (timeoutMs + 500L).coerceAtLeast(1_000L),
        )
        return json.decodeFromJsonElement(data)
    }

    override suspend fun inspectTarget(
        gen: Long, point: Pair<Int, Int>?, prior: Long?, controlType: String?,
    ): LiveInputTarget =
        json.decodeFromJsonElement(call(buildJsonObject {
            put("cmd", "inspect_target")
            put("gen", gen)
            if (point != null) put("point", JsonArray(listOf(JsonPrimitive(point.first), JsonPrimitive(point.second))))
            if (prior != null) put("prior", prior)
            if (controlType != null) put("control_type", controlType)
        }))

    override suspend fun validateUiElement(
        hwnd: Long?,
        x: Int?,
        y: Int?,
        name: String?,
        controlType: String?,
        timeoutMs: Long,
    ): ValidateUiElementResult {
        if (!isRunning) return ValidateUiElementResult(valid = false)
        val data = call(
            buildJsonObject {
                put("cmd", "validate_ui_element")
                if (hwnd != null && hwnd > 0L) put("hwnd", hwnd)
                if (x != null) put("x", x)
                if (y != null) put("y", y)
                if (!name.isNullOrBlank()) put("name", name)
                if (!controlType.isNullOrBlank()) put("control_type", controlType)
                put("timeout_ms", timeoutMs.coerceIn(20L, 250L))
            },
            timeoutMs = (timeoutMs + 500L).coerceAtLeast(1_000L),
        )
        return json.decodeFromJsonElement(data)
    }

    override suspend fun move(x: Int, y: Int, speed: CursorSpeed, gen: Long?) {
        call(buildJsonObject {
            put("cmd", "move")
            if (gen != null) put("gen", gen)
            put("x", x)
            put("y", y)
            put("speed", speed.id)
        })
    }

    override suspend fun reflexElement(rule: JsonObject, gen: Long): ReflexResult {
        val result = call(buildJsonObject {
            put("cmd", "reflex_el")
            put("gen", gen)
            put("rule", rule)
        }, timeoutMs = (rule["seconds"]?.jsonPrimitive?.longOrNull ?: 65L).coerceIn(1L, 65L) * 1_000L + 5_000L)
        return ReflexResult(
            result.jsonObject.getValue("clicks").jsonPrimitive.content.toInt(),
            result.jsonObject.getValue("reason").jsonPrimitive.content,
        )
    }

    override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) {
        call(buildJsonObject {
            put("cmd", "click")
            if (gen != null) put("gen", gen)
            put("x", x)
            put("y", y)
            put("button", button)
            put("count", count)
            put("speed", speed.id)
        })
    }

    override suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, button: String, speed: CursorSpeed, gen: Long?) {
        call(buildJsonObject {
            put("cmd", "drag")
            if (gen != null) put("gen", gen)
            put("x1", x1)
            put("y1", y1)
            put("x2", x2)
            put("y2", y2)
            put("button", button)
            put("speed", speed.id)
        })
    }

    override suspend fun stroke(points: List<Pair<Int, Int>>, speed: CursorSpeed, gen: Long?) {
        check("stroke" in capabilities) { "Helper does not support strokes" }
        require(points.size in 2..64)
        call(buildJsonObject {
            put("cmd", "stroke")
            if (gen != null) put("gen", gen)
            put("points", json.encodeToJsonElement(points.map { (x, y) -> listOf(x, y) }))
            put("speed", speed.id)
        })
    }

    override suspend fun scroll(dx: Int, dy: Int, x: Int?, y: Int?, gen: Long?) {
        call(buildJsonObject {
            put("cmd", "scroll")
            if (gen != null) put("gen", gen)
            if (x != null) put("x", x)
            if (y != null) put("y", y)
            put("dx", dx)
            put("dy", dy)
        })
    }

    override suspend fun typeText(text: String, gen: Long?) {
        try {
            call(buildJsonObject {
                put("cmd", "type_text")
                if (gen != null) put("gen", gen)
                put("text", text)
            }, timeoutMs = typingTimeoutMs(text))
        } catch (e: Exception) {
            throw typingFailure(e)
        }
    }

    override suspend fun press(chord: String, gen: Long?) {
        call(buildJsonObject {
            put("cmd", "press")
            if (gen != null) put("gen", gen)
            put("chord", LiveKeys.normalize(chord) ?: throw UnknownLiveKey())
        })
    }

    override suspend fun focusWindow(query: String, gen: Long?): HelperWindow {
        val data = call(buildJsonObject {
            put("cmd", "focus_window")
            if (gen != null) put("gen", gen)
            put("query", query)
        })
        return json.decodeFromJsonElement(data)
    }

    override suspend fun focusWindowByHwnd(hwnd: Long, gen: Long?): HelperWindow {
        val data = call(buildJsonObject {
            put("cmd", "focus_window")
            if (gen != null) put("gen", gen)
            put("hwnd", hwnd)
        })
        return json.decodeFromJsonElement(data)
    }

    override suspend fun arrangeWindow(
        layout: String,
        hwnd: Long?,
        monitorIndex: Int?,
        gen: Long?,
    ): ArrangeWindowResult {
        val data = call(buildJsonObject {
            put("cmd", "arrange_window")
            if (gen != null) put("gen", gen)
            if (hwnd != null && hwnd > 0L) put("hwnd", hwnd)
            put("layout", layout)
            if (monitorIndex != null) put("monitor_index", monitorIndex)
        })
        return json.decodeFromJsonElement(data)
    }

    override suspend fun launchApp(target: String, gen: Long?): LaunchAppResult {
        val data = call(buildJsonObject {
            put("cmd", "launch_app")
            if (gen != null) put("gen", gen)
            put("target", target)
        }, timeoutMs = 12_000L) // Leave time for the native ten-second launch verdict.
        return json.decodeFromJsonElement(data)
    }

    override suspend fun presentAnnotation(mark: LiveOverlayAnnotation): Long {
        check("annotation_frames" in capabilities) { "Annotation frames unavailable" }
        return annotationFrames.present(this, mark)
    }

    override suspend fun overlayAnnotations(annotations: List<LiveOverlayAnnotation>, mode: String) {
        if (!isRunning) return
        // Older helpers interpret unknown selectors as a replacement, clearing other marks.
        if (mode == "remove" || mode == "remove_last") check("annotation_frames" in capabilities)
        call(buildJsonObject {
            put("cmd", "overlay_annotations")
            put("mode", mode)
            put("annotations", json.encodeToJsonElement(annotations))
        })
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
    ) = overlayUpdateRich(
        state = state,
        caption = caption,
        targetX = targetX,
        targetY = targetY,
        fromX = fromX,
        fromY = fromY,
        highlight = highlight,
        countdownMs = countdownMs,
        countdownTotalMs = countdownTotalMs,
        subPill = subPill,
        bubbleText = bubbleText,
        bubbleTyping = bubbleTyping,
        monitor = monitor,
    )

    override suspend fun overlayUpdateRich(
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
        annotations: List<LiveOverlayAnnotation>?,
        toastTitle: String?,
        toastBody: String?,
        toastBadge: String?,
        activeRules: List<String>?,
        micPaused: Boolean?,
    ) {
        // Compose owns status and captions. The native pointer follows the input
        // command directly, so a status update needs no pipe write or acknowledgement.
        if ("input_glance" in capabilities && highlight == null && annotations == null) return
        call(buildJsonObject {
            put("cmd", "overlay_update")
            put("state", state)
            put("caption", caption)
            if (targetX != null) put("target_x", targetX)
            if (targetY != null) put("target_y", targetY)
            if (fromX != null) put("from_x", fromX)
            if (fromY != null) put("from_y", fromY)
            if (highlight != null && highlight.size == 4) {
                put("highlight", buildJsonObject {
                    put("x", highlight[0])
                    put("y", highlight[1])
                    put("width", highlight[2])
                    put("height", highlight[3])
                })
            }
            if (countdownMs != null) put("countdown_ms", countdownMs)
            if (countdownTotalMs != null) put("countdown_total_ms", countdownTotalMs)
            if (subPill != null) put("sub_pill", subPill)
            if (bubbleText != null) put("bubble_text", bubbleText)
            if (bubbleTyping != null) put("bubble_typing", bubbleTyping)
            if (monitor != null) put("monitor", monitor)
            if (annotations != null) put("annotations", json.encodeToJsonElement(annotations))
            if (toastTitle != null) put("toast_title", toastTitle)
            if (toastBody != null) put("toast_body", toastBody)
            if (toastBadge != null) put("toast_badge", toastBadge)
            if (activeRules != null) {
                put("active_rules", buildJsonArray { activeRules.forEach { add(JsonPrimitive(it)) } })
            }
            if (micPaused != null) put("mic_paused", micPaused)
        })
    }

    // The meter is drawn by Compose. The native helper ignores overlay_audio.

    override suspend fun sendKey(request: Long, enabled: Boolean) {
        call(buildJsonObject {
            put("cmd", "send_key")
            put("request", request)
            put("enabled", enabled)
        }, timeoutMs = 1000)
    }

    override suspend fun overlayCapture(enabled: Boolean) {
        call(buildJsonObject {
            put("cmd", "overlay_capture")
            put("enabled", enabled)
        })
    }

    override suspend fun overlayClear() {
        if (!isRunning) return
        runCatching { call(buildJsonObject { put("cmd", "overlay_clear") }, timeoutMs = 1_500L) }
    }

    override fun close() = retire(null, "close")

    companion object {
        private const val EXE_NAME = "dudan-live-helper.exe"
        private val TRACE_OBSERVATIONS = setOf("list_ui_elements", "find_ui_element", "validate_ui_element", "inspect_target", "list_windows")
        private val GUARDED_INPUT_COMMANDS = setOf(
            "reflex_el",
            "click", "move", "drag", "stroke", "scroll", "type_text", "press",
            "focus_window", "arrange_window", "launch_app",
        )

        fun resolveHelperExe(): File? {
            if (LiveTestLauncher.home != null) {
                return File(LiveTestLauncher.executable.parentFile, "app/$EXE_NAME").takeIf(File::isFile)
            }
            // 1. Explicit override (tests / custom installs).
            System.getenv("DUDAN_LIVE_HELPER")?.takeIf { it.isNotBlank() }?.let { path ->
                val f = File(path)
                if (f.isFile) return f
            }

            // 2. Packaged Compose Desktop app resources directory.
            System.getProperty("compose.application.resources.dir")?.takeIf { it.isNotBlank() }?.let { dir ->
                val f = File(dir, EXE_NAME)
                if (f.isFile) return f
            }

            // 3. Bundled classpath resource extracted once to %LOCALAPPDATA%\dudan\bin\.
            NativeHelperClient::class.java.getResourceAsStream("/native/$EXE_NAME")?.let { stream ->
                val localApp = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                    ?: (System.getProperty("user.home") + "\\AppData\\Local")
                val targetDir = File(localApp, "dudan\\bin").apply { mkdirs() }
                val target = File(targetDir, EXE_NAME)
                val tmp = File(targetDir, "$EXE_NAME.tmp")
                val extracted = runCatching {
                    stream.use { input -> Files.copy(input, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    target
                }.getOrNull() ?: target.takeIf(File::isFile)
                if (extracted != null) return extracted
            }

            // 4. Development repo release/debug builds (opt-in only, never checked in release runs from CWD).
            if (System.getProperty("dudan.devHelper").equals("true", ignoreCase = true)) {
                val devCandidates = listOf(
                    File("desktop/native/dudan-live-win/target/release/$EXE_NAME"),
                    File("native/dudan-live-win/target/release/$EXE_NAME"),
                    File("desktop/native/dudan-live-win/target/debug/$EXE_NAME"),
                    File("native/dudan-live-win/target/debug/$EXE_NAME"),
                )
                devCandidates.firstOrNull(File::isFile)?.let { return it }
            }
            return null
        }
    }
}
