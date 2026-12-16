package nl.bartvandermeeren.dudan.desktop.live

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import nl.bartvandermeeren.dudan.desktop.LiveTestLauncher
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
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
data class HelperCursorInfo(
    val x: Int = 0,
    val y: Int = 0,
    @SerialName("monitor_index") val monitorIndex: Int = 0,
    @SerialName("active_window_monitor") val activeWindowMonitor: Int = 0,
    @SerialName("active_window") val activeWindow: String = "",
    @SerialName("active_process") val activeProcess: String = "",
    val monitors: List<HelperMonitor> = emptyList(),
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
    data class KillEscTwice(val tsMs: Long) : HelperEvent
    data class UserTakeover(val reason: String, val tsMs: Long) : HelperEvent
    data class OverlayStopClick(val tsMs: Long) : HelperEvent
    data class FrameChanged(val frame: HelperFrame) : HelperEvent
    data class Disconnected(val exitCode: Int?) : HelperEvent
}

class HelperCaptureBlockedException : IllegalStateException("Screen capture blocked")

interface LiveHelper {
    val events: SharedFlow<HelperEvent>
    val isRunning: Boolean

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
    suspend fun isDesktopUnlocked(): Boolean = true

    /** One planning frame per native command. Read-only snapshots never grant input. */
    suspend fun guardedSnapshot(
        gen: Long,
        maxWidth: Int = 1280,
        quality: Int = 78,
        includeWindows: Boolean = false,
        monitor: Int? = null,
    ): HelperFrame = snapshot(maxWidth, quality, includeWindows, monitor)

    /** Null requests a new local frame for a shortcut without a planner image. */
    suspend fun <T> guardedInput(frame: HelperFrame?, gen: Long, block: suspend () -> T): T = block()

    suspend fun ringList(limit: Int = 30): List<HelperRingMeta>
    suspend fun ringGet(frameId: Long): HelperFrame
    suspend fun cursorInfo(): HelperCursorInfo
    suspend fun listWindows(): List<HelperWindow>
    suspend fun move(x: Int, y: Int, speed: CursorSpeed, gen: Long? = null)
    suspend fun click(x: Int, y: Int, button: String = "left", count: Int = 1, speed: CursorSpeed, gen: Long? = null)
    suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, button: String = "left", speed: CursorSpeed, gen: Long? = null)
    suspend fun scroll(dx: Int, dy: Int, x: Int? = null, y: Int? = null, gen: Long? = null)
    suspend fun typeText(text: String, gen: Long? = null)
    suspend fun press(chord: String, gen: Long? = null)
    suspend fun focusWindow(query: String, gen: Long? = null): HelperWindow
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
    fun overlayAudio(level: Float) {}
    suspend fun overlayClear()
    fun close()
}

/** Coroutine-local, single-use capability. Sibling commands cannot borrow a newer frame. */
internal class InputPermit(
    private val session: Any,
    private val generation: Long,
    private val frame: HelperFrame,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<InputPermit>
    private val consumed = AtomicBoolean()

    fun claim(owner: Any?, gen: Long?): Long {
        check(session === owner && generation == gen && frame.frameId > 0) {
            "Input does not belong to this session or instruction"
        }
        check(consumed.compareAndSet(false, true)) { "Input frame already used" }
        return frame.frameId
    }
}

internal fun Json.decodeNativeFrame(
    data: JsonElement,
    history: Boolean = false,
    nowMs: Long = java.time.Instant.now().toEpochMilli(),
): HelperFrame {
    val hwnd = data.jsonObject["foreground_hwnd"]?.jsonPrimitive?.longOrNull ?: 0L
    val frame = decodeFromJsonElement<HelperFrame>(data)
    if (frame.backend !in setOf("dxgi", "gdi", "foreground") || frame.jpegB64.isEmpty() ||
        frame.hash.isBlank() || frame.frameId <= 0 || frame.tsMs <= 0L ||
        (!history && nowMs - frame.tsMs !in -50L..15_000L)
    ) throw HelperCaptureBlockedException()
    return frame.copy(foregroundHwnd = hwnd)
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

/**
 * Process supervisor and JSONL RPC client for Dudan's native Windows helper (`dudan-live-helper.exe`).
 * Because the helper exits automatically on stdin EOF, closing or crashing Dudan never leaves orphans.
 */
class NativeHelperClient(
    private val exeResolver: () -> File? = ::resolveHelperExe,
) : LiveHelper {
    private val json = Json { ignoreUnknownKeys = true }
    private val seq = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    private val writeLock = Any()
    private val startLock = Mutex()
    @Volatile private var session: Any? = null
    private val lifecycle = AtomicLong()
    @Volatile private var planningFrame: WeakReference<HelperFrame>? = null

    private val _events = MutableSharedFlow<HelperEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<HelperEvent> = _events.asSharedFlow()

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var readerThread: Thread? = null

    override val isRunning: Boolean
        get() = session != null && process?.isAlive == true

    override suspend fun start(): Boolean = startLock.withLock { startProcess() }

    private suspend fun startProcess(): Boolean = withContext(Dispatchers.IO) {
        if (isRunning) return@withContext true
        val cycle = lifecycle.get()
        val exe = exeResolver() ?: return@withContext false
        if (!exe.isFile) return@withContext false

        val proc = ProcessBuilder(exe.absolutePath)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val w = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        val r = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        synchronized(writeLock) {
            if (lifecycle.get() != cycle) {
                proc.outputStream.close()
                return@withContext false
            }
            session = null
            planningFrame = null
            process = proc
            writer = w
        }

        val ready = CompletableDeferred<Boolean>()
        readerThread = Thread({
            try {
                while (true) {
                    val line = r.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: continue
                    if (process !== proc) break
                    val eventName = obj["event"]?.jsonPrimitive?.contentOrNull
                    if (eventName != null) {
                        handleEvent(eventName, obj, ready)
                    } else {
                        val id = obj["id"]?.jsonPrimitive?.longOrNull
                        if (id != null) {
                            pending.remove(id)?.complete(obj)
                        }
                    }
                }
            } finally {
                ready.complete(false)
                val code = runCatching { proc.exitValue() }.getOrNull()
                synchronized(writeLock) {
                    if (process === proc) {
                        session = null
                        planningFrame = null
                        failAllPending("Helper process exited ($code)")
                        _events.tryEmit(HelperEvent.Disconnected(code))
                    }
                }
            }
        }, "dudan-live-helper-io").apply {
            isDaemon = true
            start()
        }

        val ok = runCatching { withTimeout(4_000L) { ready.await() } }.getOrDefault(false)
        if (!ok && process === proc) close()
        synchronized(writeLock) {
            if (ok && process === proc && proc.isAlive) session = Any()
            isRunning
        }
    }

    private fun handleEvent(name: String, obj: JsonObject, ready: CompletableDeferred<Boolean>) {
        val ts = obj["ts_ms"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        when (name) {
            "ready" -> {
                if (obj["guard_version"]?.jsonPrimitive?.longOrNull != 1L) {
                    ready.complete(false)
                    return
                }
                val monitors = obj["monitors"]?.let {
                    runCatching { json.decodeFromJsonElement<List<HelperMonitor>>(it) }.getOrDefault(emptyList())
                }.orEmpty()
                ready.complete(true)
                _events.tryEmit(HelperEvent.Ready(monitors))
            }
            "hotkey_down" -> _events.tryEmit(HelperEvent.HotkeyDown(ts))
            "hotkey_up" -> _events.tryEmit(HelperEvent.HotkeyUp(ts))
            "hotkey_cancel" -> {
                val reason = obj["reason"]?.jsonPrimitive?.contentOrNull ?: "chord"
                _events.tryEmit(HelperEvent.HotkeyCancel(reason, ts))
            }
            "kill_esc_twice" -> _events.tryEmit(HelperEvent.KillEscTwice(ts))
            "user_takeover" -> {
                val reason = obj["reason"]?.jsonPrimitive?.contentOrNull ?: "input"
                _events.tryEmit(HelperEvent.UserTakeover(reason, ts))
            }
            "overlay_stop_click" -> _events.tryEmit(HelperEvent.OverlayStopClick(ts))
            "frame_changed" -> {
                val frameEl = obj["frame"] ?: return
                runCatching { json.decodeNativeFrame(frameEl) }.getOrNull()?.let { frame ->
                    _events.tryEmit(HelperEvent.FrameChanged(frame))
                }
            }
        }
    }

    private fun failAllPending(reason: String) {
        val keys = pending.keys().toList()
        for (k in keys) {
            pending.remove(k)?.completeExceptionally(IllegalStateException(reason))
        }
    }

    private suspend fun call(payload: JsonObject, timeoutMs: Long = 10_000L): JsonElement {
        val owner = checkNotNull(session) { "Guarded helper unavailable" }
        val context = currentCoroutineContext()
        val source = when (payload["cmd"]?.jsonPrimitive?.contentOrNull) {
            "click", "move", "drag", "scroll", "type_text", "press", "focus_window" ->
                checkNotNull(context[InputPermit]) { "Input requires a guarded frame" }
                    .claim(owner, payload["gen"]?.jsonPrimitive?.longOrNull)
            else -> null
        }
        val id = seq.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred

        val full = buildJsonObject {
            put("id", id)
            if (source != null) put("source_frame", source)
            payload.forEach { (k, v) -> put(k, v) }
        }

        val resp = try {
            withContext(Dispatchers.IO) {
                synchronized(writeLock) {
                    context.ensureActive()
                    check(owner === session) { "Helper session changed" }
                    val w = writer ?: error("Helper writer closed")
                    w.write(full.toString())
                    w.newLine()
                    w.flush()
                }
            }
            withTimeout(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
        val ok = resp["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        if (!ok) {
            val err = resp["error"]?.jsonPrimitive?.contentOrNull ?: "Unknown helper error"
            if (err == "capture_blocked") throw HelperCaptureBlockedException()
            error(err)
        }
        return resp["data"] ?: buildJsonObject {}
    }

    override suspend fun configure(hotkey: String, inkRgb: Int, bgRgb: Int, accentRgb: Int) {
        call(buildJsonObject {
            put("cmd", "configure")
            put("hotkey", hotkey)
            put("overlay_ink", inkRgb)
            put("overlay_bg", bgRgb)
            put("overlay_accent", accentRgb)
        })
    }

    override suspend fun setActing(acting: Boolean, gen: Long?) {
        if (!acting && !isRunning) return
        call(buildJsonObject {
            put("cmd", "set_acting")
            put("acting", acting)
            if (gen != null) put("gen", gen)
        })
    }

    override suspend fun cancel(gen: Long?) {
        if (!isRunning) return
        runCatching {
            call(
                buildJsonObject {
                    put("cmd", "cancel")
                    if (gen != null) put("gen", gen)
                },
                timeoutMs = 1_500L,
            )
        }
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

    override suspend fun isDesktopUnlocked(): Boolean = runCatching {
        call(buildJsonObject { put("cmd", "desktop_unlocked") }, timeoutMs = 1_000L)
            .jsonObject["unlocked"]?.jsonPrimitive?.contentOrNull == "true"
    }.getOrDefault(false)

    override suspend fun <T> guardedInput(frame: HelperFrame?, gen: Long, block: suspend () -> T): T {
        val owner = checkNotNull(session)
        val source = frame ?: guardedSnapshot(gen)
        synchronized(writeLock) {
            check(session === owner && planningFrame?.get() === source) { "Stale planning frame" }
            planningFrame = null
        }
        return try {
            withContext(InputPermit(owner, gen, source)) { block() }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { if (owner === session) cancel(gen) }
            throw failure
        }
    }

    override suspend fun guardedSnapshot(
        gen: Long,
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
    ): HelperFrame = capture(gen, maxWidth, quality, includeWindows, monitor)

    override suspend fun snapshot(
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
    ): HelperFrame = capture(null, maxWidth, quality, includeWindows, monitor)

    private suspend fun capture(
        gen: Long?,
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
    ): HelperFrame {
        val owner = checkNotNull(session)
        val data = call(buildJsonObject {
            put("cmd", "snapshot")
            if (gen != null) put("gen", gen)
            if (monitor != null) put("monitor", monitor)
            put("max_width", maxWidth)
            put("quality", quality)
            put("include_windows", includeWindows)
        })
        val frame = json.decodeNativeFrame(data)
        synchronized(writeLock) {
            check(owner === session) { "Helper session changed" }
            if (gen != null) planningFrame = WeakReference(frame)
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
        return json.decodeNativeFrame(data, history = true)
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

    override suspend fun move(x: Int, y: Int, speed: CursorSpeed, gen: Long?) {
        call(buildJsonObject {
            put("cmd", "move")
            if (gen != null) put("gen", gen)
            put("x", x)
            put("y", y)
            put("speed", speed.id)
        })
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
        call(buildJsonObject {
            put("cmd", "type_text")
            if (gen != null) put("gen", gen)
            put("text", text)
        })
    }

    override suspend fun press(chord: String, gen: Long?) {
        call(buildJsonObject {
            put("cmd", "press")
            if (gen != null) put("gen", gen)
            put("chord", chord)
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
    ) {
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
        })
    }

    override fun overlayAudio(level: Float) {
        if (!isRunning) return
        val clamped = level.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val line = """{"cmd":"overlay_audio","level":${String.format(java.util.Locale.US, "%.3f", clamped)}}"""
        runCatching {
            synchronized(writeLock) {
                val w = writer ?: return
                w.write(line)
                w.newLine()
                w.flush()
            }
        }
    }

    override suspend fun overlayClear() {
        if (!isRunning) return
        runCatching { call(buildJsonObject { put("cmd", "overlay_clear") }, timeoutMs = 1_500L) }
    }

    override fun close() {
        val p = synchronized(writeLock) {
            lifecycle.incrementAndGet()
            val previous = process
            process = null
            session = null
            planningFrame = null
            runCatching {
                writer?.write("""{"cmd":"shutdown"}""")
                writer?.newLine()
                writer?.flush()
            }
            runCatching { writer?.close() }
            writer = null
            failAllPending("Helper closed")
            previous
        }
        if (p != null) {
            runCatching {
                if (!p.waitFor(1_500, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        }
    }

    companion object {
        private const val EXE_NAME = "dudan-live-helper.exe"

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
