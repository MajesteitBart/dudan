package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.*

/** Only text needed for continuity survives a context rotation. Nothing is persisted. */
internal class LiveMemory {
    private val turns = ArrayDeque<Pair<String, String>>()
    private var goal = ""
    private val corrections = ArrayDeque<String>()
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
        corrections.clear()
        operator = "Idle"
        revision++
    }

    @Synchronized fun context() = buildJsonObject {
        put("revision", revision)
        put("goal", goal)
        put("correction", corrections.joinToString("\n"))
        put("operator", operator)
    }.toString()

    @Synchronized fun plannerContext(summary: String) =
        "Prior steps (context only): ${operator.take(140)} | ${summary.takeLast(120)}"

    /** Consume a revision only for a task change. Replayed calls cannot act twice. */
    @Synchronized fun steer(kind: String, instruction: String) = accept(buildJsonObject {
        put("revision", revision)
        put("kind", kind)
        put("instruction", instruction)
    }.toString())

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
                // Keep whole refinements in order. Never truncate the middle of a constraint.
                corrections.addLast(text)
                while (corrections.size > 8) corrections.removeFirst()
                val changes = corrections.joinToString("\nCorrection: ")
                if (goal.isEmpty()) changes else "Keep unfinished parts of: $goal\nCorrection: $changes\nAlready done: $operator"
            }
            "cancel" -> ""
            else -> return null
        }
        if (kind == "start" || kind == "cancel") {
            corrections.clear()
            goal(instruction)
        }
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
