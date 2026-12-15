package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** Only text needed for continuity survives a context rotation. Nothing is persisted. */
internal class LiveMemory {
    private val turns = ArrayDeque<Pair<String, String>>()
    private var goal = ""
    private var correction = ""
    private var operator = "Idle"
    private var revision = 0L

    @Synchronized fun add(role: String, text: String) {
        if (text.isEmpty()) return
        val last = turns.lastOrNull()
        val previous = if (last?.first == role) turns.removeLast().second else ""
        turns.addLast(role to (previous + text.takeLast(420)).takeLast(420))
        while (turns.size > 12) turns.removeFirst()
    }

    @Synchronized fun recent() = turns.map { (role, text) -> "$role: $text" }
    @Synchronized fun operator(status: String) { operator = status.take(240) }
    @Synchronized fun goal(value: String) { goal = value.take(800) }
    @Synchronized fun invalidate() { revision++ }
    @Synchronized fun clear() {
        turns.clear()
        goal = ""
        correction = ""
        operator = "Idle"
        revision++
    }

    @Synchronized fun context() = buildJsonObject {
        put("revision", revision)
        put("goal", goal)
        put("correction", correction)
        put("operator", operator)
    }.toString()

    @Synchronized fun plannerContext(summary: String) =
        "Prior steps (context only): ${operator.take(140)} | ${summary.takeLast(120)}"

    /** Consume a revision only for a task change. Replayed calls cannot act twice. */
    @Synchronized fun accept(json: String): Steering? {
        val args = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
        val version = args["revision"] as? JsonPrimitive ?: return null
        if (version.isString || version.longOrNull != revision) return null
        val kind = (args["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val raw = args["instruction"]
        if (raw != null && (raw !is JsonPrimitive || !raw.isString)) return null
        val text = raw?.content?.trim().orEmpty()
        if (text.length > 2000 || (kind != "cancel" && text.isBlank())) return null
        val instruction = when (kind) {
            "start", "handoff" -> text
            "correct" -> {
                correction = text.take(600)
                if (goal.isEmpty()) text else "Keep unfinished parts of: $goal\nCorrection: $text\nAlready done: $operator"
            }
            "cancel" -> ""
            else -> return null
        }
        if (kind != "correct") correction = ""
        if (kind == "start" || kind == "cancel") goal(instruction)
        revision++
        return Steering(kind, instruction)
    }
}

internal data class Steering(val kind: String, val instruction: String)

class RecalledFrame private constructor(val capturedMs: Long, private val image: Image) {
    private class Image(val bytes: ByteArray)

    constructor(capturedMs: Long, jpeg: ByteArray) : this(capturedMs, Image(jpeg.copyOf()))
    val jpeg get() = image.bytes.copyOf()

    internal val size get() = image.bytes.size
    internal fun matches(jpeg: ByteArray) = image.bytes.contentEquals(jpeg)
    internal fun repeatAt(time: Long) = RecalledFrame(time, image)
    internal fun sharesImage(other: RecalledFrame?) = image === other?.image
}

internal class ScreenRecall(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    // Keep individual observation times so a later capture cannot fill a gap retrospectively.
    private class Sample(val frame: RecalledFrame, var interruptedAt: Long? = null) {
        fun covers(time: Long) = time - frame.capturedMs in 0L..1600L &&
            (interruptedAt?.let { time < it } ?: true)
    }

    private val samples = ArrayDeque<Sample>()
    private var bytes = 0
    private var images = 0

    private fun trim(time: Long) {
        // Consecutive repeats share an image. Allow two samples per second plus the initial one.
        while (samples.isNotEmpty() && (samples.size > 601 || images > 300 || bytes > 24 * 1024 * 1024 ||
                time - samples.first().frame.capturedMs > 300_000)) {
            val removed = samples.removeFirst().frame
            if (!removed.sharesImage(samples.firstOrNull()?.frame)) {
                bytes -= removed.size
                images--
            }
        }
    }

    @Synchronized fun changed(jpeg: ByteArray): Boolean {
        val time = now()
        trim(time)
        val previous = samples.lastOrNull()
        if (jpeg.isEmpty() || jpeg.size > 2_000_000) {
            if (previous != null && previous.interruptedAt == null) previous.interruptedAt = time
            return false
        }
        val repeated = previous?.takeIf { it.covers(time) && it.frame.matches(jpeg) }
        val frame = repeated?.frame?.repeatAt(time) ?: RecalledFrame(time, jpeg).also {
            bytes += it.size
            images++
        }
        samples.addLast(Sample(frame))
        trim(time)
        return repeated == null
    }

    @Synchronized fun at(secondsAgo: Int): RecalledFrame? {
        val current = now()
        trim(current)
        if (secondsAgo !in 0..300) return null
        val time = current - secondsAgo * 1000L
        val sample = samples.lastOrNull { it.frame.capturedMs <= time } ?: return null
        return sample.frame.takeIf { sample.covers(time) }
    }

    @Synchronized fun contains(frame: RecalledFrame): Boolean {
        trim(now())
        return samples.any { it.frame === frame }
    }

    @Synchronized fun clear() {
        samples.clear()
        bytes = 0
        images = 0
    }
}

data class LiveApproval(
    val id: Long,
    val kind: Kind,
    val detail: String,
    val frame: HelperFrame?,
    val target: Pair<Int, Int>? = null,
) {
    enum class Kind { Input, Handoff }
}

internal class LiveApprovals {
    private var nextId = 0L
    private val state = MutableStateFlow<LiveApproval?>(null)
    val pending = state.asStateFlow()
    private var answer: CompletableDeferred<Boolean>? = null

    suspend fun ask(
        kind: LiveApproval.Kind,
        detail: String,
        frame: HelperFrame?,
        timeout: Long,
        target: Pair<Int, Int>? = null,
    ): Boolean {
        val result = CompletableDeferred<Boolean>()
        val previous = synchronized(this) {
            val old = answer
            answer = result
            state.value = LiveApproval(++nextId, kind, detail, frame, target)
            old
        }
        previous?.complete(false)
        return try {
            withTimeoutOrNull(timeout) { result.await() } == true
        } finally {
            synchronized(this) { if (answer === result) detach() }
        }
    }

    // Completing a deferred can immediately resume a caller that asks for another approval.
    private fun detach(): CompletableDeferred<Boolean>? {
        val old = answer
        answer = null
        state.value = null
        return old
    }

    fun respond(id: Long, allow: Boolean) {
        synchronized(this) {
            if (state.value?.id != id) return
            detach()
        }?.complete(allow)
    }

    fun invalidate() {
        synchronized(this) { detach() }?.complete(false)
    }
}

internal fun LiveCommand.isInput() = when (this) {
    is LiveCommand.Click, is LiveCommand.Drag, is LiveCommand.TypeText, is LiveCommand.Press,
    is LiveCommand.Move, is LiveCommand.Scroll, is LiveCommand.FocusWindow -> true
    else -> false
}

internal fun LiveCommand.description() = when (this) {
    is LiveCommand.TypeText -> "Type ${text.length} characters"
    is LiveCommand.Click -> "Click ($x, $y)"
    is LiveCommand.Drag -> "Drag ($x1, $y1) to ($x2, $y2)"
    is LiveCommand.Press -> "Press $chord"
    is LiveCommand.Scroll -> "Scroll $dx, $dy"
    is LiveCommand.Move -> "Move to ($x, $y)"
    else -> javaClass.simpleName
}

internal fun LiveCommand.requiresApproval() = when (this) {
    is LiveCommand.Click, is LiveCommand.Drag, is LiveCommand.TypeText -> true
    is LiveCommand.Press -> risky || chord.lowercase() !in setOf("ctrl+tab", "ctrl+shift+tab", "pagedown", "pageup")
    else -> false
}

private fun HelperFrame.sameWindow(other: HelperFrame) =
    foregroundHwnd != 0L && foregroundHwnd == other.foregroundHwnd && monitorIndex == other.monitorIndex &&
        originX == other.originX && originY == other.originY && screenWidth == other.screenWidth &&
        screenHeight == other.screenHeight && imageWidth == other.imageWidth && imageHeight == other.imageHeight

internal fun HelperFrame.sameTarget(other: HelperFrame) =
    sameWindow(other) && hash.isNotBlank() && hash == other.hash && jpegB64.isNotBlank() && jpegB64 == other.jpegB64

// A blinking caret can change phase during review. Never relax the pixel or native focus digest.
// Sample again without sending input, only while the same window stays in place.
internal suspend fun HelperFrame.matchAfterApproval(capture: suspend () -> HelperFrame): HelperFrame? {
    repeat(4) { attempt ->
        if (attempt > 0) kotlinx.coroutines.delay(180)
        val current = capture()
        if (!sameWindow(current)) return null
        if (sameTarget(current)) return current
    }
    return null
}
