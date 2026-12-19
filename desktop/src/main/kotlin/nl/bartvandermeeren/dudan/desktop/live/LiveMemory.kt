package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.*

/** A visited desktop window/location tracked for voice back-navigation ("go back to the issue"). */
data class VisitedLocation(
    val windowTitle: String,
    val processName: String = "",
    val hwnd: Long = 0L,
    val urlHint: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
)

/** Task state survives planner socket rotation in memory only. Nothing is persisted. */
internal class LiveMemory {
    // A redirect can overlap teardown of the old run. Replace the object on a new goal so
    // a late result cannot put old screen contents into the next task.
    class Task {
        val plannerProgress = PlannerProgress()
        @Volatile var monitor: PlannerMonitor? = null
        @Volatile var sendingMessage = false
        @Volatile var dictating = false
        @Volatile var dictationField: DictationField? = null
        @Volatile var source: HelperFrame? = null
        @Volatile var notes: String = ""
        @Volatile var openQuestion: String = ""
        private val inputs = ArrayDeque<String>()

        @Synchronized fun recordInput(step: String) {
            inputs.addLast(step.take(220))
            if (inputs.size > 8) inputs.removeFirst()
        }

        // A takeover can cancel input after Windows already delivered it. Until the helper
        // confirms the step, later plans must treat it as uncertain and never repeat it blindly.
        @Synchronized fun beginInput(step: String) = recordInput("${step.take(180)} (interrupted, outcome unknown)")

        @Synchronized fun finishInput(step: String) {
            if (inputs.isNotEmpty()) inputs.removeLast()
            recordInput(step)
        }

        @Synchronized fun progress(): String = inputs.joinToString(" → ")

        fun inputHistory(): String {
            val actions = progress()
            if (plannerProgress.delivered == 0) return actions
            return "${plannerProgress.confirmed} verified actions. Input history (check outcomes separately): $actions"
        }

        fun remember(update: String) {
            val next = update.trim()
            if (next.isEmpty() || notes == next || notes.endsWith("\n$next")) return
            notes = if (next.startsWith(notes)) next.takeLast(8_000)
            else "$notes\n$next".takeLast(8_000)
        }

        fun sourceFor(frame: HelperFrame): String? = source?.takeIf {
            frame.jpegB64.isNotBlank() && it.jpegB64 != frame.jpegB64 &&
                (it.foregroundHwnd != frame.foregroundHwnd || it.monitorIndex != frame.monitorIndex ||
                    it.activeWindow != frame.activeWindow)
        }?.jpegB64?.takeIf(FramePrivacy::hasSourceProof)
    }

    @Volatile var task = Task()
        private set
    private data class Turn(val role: String, val text: String, val question: Boolean)
    private val turns = ArrayDeque<Turn>()
    private var goal = ""
    private val corrections = ArrayDeque<String>()
    // The goal the user withdrew by taking control or stopping. Context for a later
    // "continue with that", never a goal that new instructions are merged into.
    private var paused = ""
    // Index of the first turn spoken for the current goal. Older turns stay available to
    // decisions, but the planner only works on what was said since the last new goal.
    private var goalStart = 0
    private var operator = "Idle"
    private var revision = 0L

    private val locations = ArrayDeque<VisitedLocation>()
    private val decisions = ArrayDeque<String>()
    private val openTasks = ArrayDeque<String>()
    private val references = ArrayDeque<String>()
    private data class ScreenAnchor(val hwnd: Long, val title: String, val detail: String)
    private val screenAnchors = ArrayDeque<ScreenAnchor>()
    private val activeThreads = LinkedHashMap<String, String>()
    private var boundRecall: ScreenRecall? = null

    @Synchronized fun bindScreenRecall(recall: ScreenRecall?) {
        boundRecall = recall
    }

    @Synchronized fun add(role: String, text: String, question: Boolean = false) {
        if (text.isEmpty()) return
        val last = turns.lastOrNull()
        val previous = if (last?.role == role && !last.question && !question && turns.size > goalStart)
            turns.removeLast().text else ""
        turns.addLast(Turn(role, (previous + text.takeLast(420)).takeLast(420), question))
        while (turns.size > MAX_TURNS) {
            turns.removeFirst()
            if (goalStart > 0) goalStart--
        }
    }

    // The planner needs the question beside its answer. Decisions get only the live question,
    // in a dedicated field, so a resolved question cannot resurface as another instruction.
    @Synchronized fun recent(includeQuestions: Boolean = true) = turns
        .filter { includeQuestions || !it.question }.map { (role, text) -> "$role: $text" }
    @Synchronized fun recentForGoal() = turns.drop(goalStart).map { (role, text) -> "$role: $text" }
    @Synchronized fun operator(status: String) { operator = status.take(240) }
    @Synchronized fun goal(value: String) { goal = value.take(800) }
    @Synchronized fun invalidate() { revision++ }
    @Synchronized fun hasGoal() = goal.isNotBlank() || corrections.isNotEmpty()

    /** The user took control or stopped Dudan. The goal stops being current but stays available as context. */
    @Synchronized fun pause() {
        val current = (listOf(goal) + corrections).filter { it.isNotBlank() }.joinToString("\nCorrection: ")
        if (current.isNotEmpty()) {
            val done = task.inputHistory()
            paused = (if (done.isBlank()) current else "$current\nAlready done: $done").take(800)
            add("Dudan", "\nStopped by the user before finishing: ${current.take(200)}")
            task = Task()
            goal = ""
            corrections.clear()
            operator = "Idle"
        }
        revision++
    }

    /** Records a visited window/page onto the bounded navigation stack, deduplicating top repeats. */
    @Synchronized fun recordLocation(location: VisitedLocation) {
        val title = location.windowTitle.trim().take(160)
        val proc = location.processName.trim().take(80)
        val url = location.urlHint.trim().take(240)
        if (title.isEmpty() && proc.isEmpty()) return
        val normalized = location.copy(windowTitle = title, processName = proc, urlHint = url)
        val top = locations.lastOrNull()
        if (top != null &&
            top.windowTitle.equals(title, ignoreCase = true) &&
            top.processName.equals(proc, ignoreCase = true) &&
            top.urlHint.equals(url, ignoreCase = true) &&
            (top.hwnd == normalized.hwnd || top.hwnd == 0L || normalized.hwnd == 0L)
        ) {
            locations.removeLast()
            locations.addLast(
                top.copy(
                    hwnd = if (normalized.hwnd != 0L) normalized.hwnd else top.hwnd,
                    timestampMs = maxOf(top.timestampMs, normalized.timestampMs),
                ),
            )
            return
        }
        locations.addLast(normalized)
        while (locations.size > MAX_LOCATIONS) locations.removeFirst()
    }

    @Synchronized fun recordLocation(
        windowTitle: String,
        processName: String = "",
        hwnd: Long = 0L,
        urlHint: String = "",
        timestampMs: Long = System.currentTimeMillis(),
    ) = recordLocation(VisitedLocation(windowTitle, processName, hwnd, urlHint, timestampMs))

    /**
     * Returns the most recent prior location from the navigation stack.
     * When [excludingTitle] is supplied, skips entries matching the current window title;
     * when omitted, returns the entry immediately preceding the top of the stack.
     */
    @Synchronized fun previousLocation(excludingTitle: String? = null): VisitedLocation? {
        if (locations.isEmpty()) return null
        val excluded = excludingTitle?.trim().orEmpty()
        if (excluded.isNotEmpty()) {
            return locations.asReversed().firstOrNull { !it.windowTitle.equals(excluded, ignoreCase = true) }
        }
        return if (locations.size >= 2) locations[locations.size - 2] else null
    }

    /** Finds the most recent visited location matching [query] by window title, process, or URL hint. */
    @Synchronized fun findLocation(query: String, excludingTitle: String? = null): VisitedLocation? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return previousLocation(excludingTitle)
        val excluded = excludingTitle?.trim().orEmpty()
        return locations.asReversed().firstOrNull { loc ->
            (excluded.isEmpty() || !loc.windowTitle.equals(excluded, ignoreCase = true)) && (
                loc.windowTitle.lowercase().contains(q) ||
                    loc.processName.lowercase().contains(q) ||
                    loc.urlHint.lowercase().contains(q)
                )
        }
    }

    @Synchronized fun visitedLocations(): List<VisitedLocation> = locations.toList()

    @Synchronized fun recordDecision(decision: String) = addBoundedUnique(decisions, decision)

    @Synchronized fun recordOpenTask(task: String) = addBoundedUnique(openTasks, task)

    @Synchronized fun completeOpenTask(task: String) {
        val needle = task.trim().take(160)
        if (needle.isEmpty()) return
        openTasks.removeAll { it.equals(needle, ignoreCase = true) }
    }

    @Synchronized fun recordReference(reference: String) = addBoundedUnique(references, reference)

    /** Historical context only. Resolve any target again against a current frame and current controls. */
    @Synchronized fun recordAnchor(owner: Task, frame: HelperFrame, box: HelperRect, element: String = "") {
        if (owner !== task || !box.fits(frame.imageWidth, frame.imageHeight)) return
        val window = frame.activeWindow.ifBlank { frame.activeProcess }.take(40)
        val name = element.trim().take(44)
        val region = "M${frame.monitorIndex} ${box.x},${box.y} ${box.width}x${box.height} of ${frame.imageWidth}x${frame.imageHeight}"
        val detail = listOf(window, name, region).filter { it.isNotBlank() }.joinToString(" / ").take(160)
        val anchor = ScreenAnchor(frame.foregroundHwnd, frame.activeWindow, detail)
        screenAnchors.remove(anchor)
        screenAnchors.addLast(anchor)
        while (screenAnchors.size > MAX_SUMMARY_ITEMS) screenAnchors.removeFirst()
    }

    @Synchronized fun rememberQuestion(question: String) {
        task.openQuestion = question.trim().take(160)
    }

    @Synchronized fun recordActiveThread(id: String, title: String) {
        val cleanId = id.trim().take(80)
        val cleanTitle = title.trim().take(120)
        if (cleanId.isEmpty() || cleanTitle.isEmpty()) return
        activeThreads.remove(cleanId)
        activeThreads[cleanId] = cleanTitle
        while (activeThreads.size > MAX_SUMMARY_ITEMS) {
            val oldestKey = activeThreads.entries.first().key
            activeThreads.remove(oldestKey)
        }
    }

    @Synchronized fun removeActiveThread(id: String) {
        activeThreads.remove(id.trim())
    }

    /** Keep room for each kind of reference even after a long run of corrections. */
    @Synchronized fun workingSummary(includeLocations: Boolean = true, frame: HelperFrame? = null): String = buildList {
        fun section(name: String, items: List<String>, budget: Int) {
            if (items.isEmpty()) return
            val newest = buildString {
                for (raw in items.asReversed()) {
                    if (isNotEmpty() && length + raw.length + 2 > budget) break
                    if (isNotEmpty()) append("; ")
                    append(raw.take(budget).filterNot(Char::isISOControl))
                }
            }
            add("$name: $newest")
        }
        section("Decisions", decisions, 160)
        section("Open tasks", openTasks, 160)
        if (task.openQuestion.isNotEmpty()) section("Awaiting answer", listOf(task.openQuestion), 160)
        section("Refs", references, 120)
        val relevant = screenAnchors.filter {
            frame == null || (it.hwnd != 0L && it.hwnd == frame.foregroundHwnd && it.title == frame.activeWindow)
        }
        section("Earlier views", relevant.map { it.detail }, 200)
        section("Clark threads", activeThreads.entries.map { "${it.key}:${it.value}" }, 220)
        if (includeLocations) {
            section("Places", locations.takeLast(4).map { it.windowTitle.take(40) }, 120)
        } else {
            // Only the top of the navigation stack can describe the current view.
            locations.lastOrNull()?.takeIf {
                frame == null || (it.hwnd != 0L && it.hwnd == frame.foregroundHwnd && it.windowTitle == frame.activeWindow)
            }?.let { section("Current window", listOf(it.windowTitle.take(40)), 40) }
        }
    }.joinToString(" | ")

    /**
     * Clears screen-derived memory (recalled screen frames, active screen goal/corrections,
     * operator status, and window location stack) WITHOUT wiping conversational turns, decisions,
     * open tasks, references, or active Clark threads.
     */
    @Synchronized fun clearScreenMemory(recall: ScreenRecall? = null) {
        task = Task()
        recall?.clear()
        boundRecall?.clear()
        goal = ""
        corrections.clear()
        paused = ""
        operator = "Idle"
        locations.clear()
        screenAnchors.clear()
        revision++
    }

    /**
     * Clears conversational memory (transcript turns, decisions, open tasks, references, and
     * active Clark thread summaries) separately from screen frames.
     */
    @Synchronized fun clearConversation() {
        turns.clear()
        task.openQuestion = ""
        goalStart = 0
        decisions.clear()
        openTasks.clear()
        references.clear()
        activeThreads.clear()
        revision++
    }

    @Synchronized fun clear() {
        task = Task()
        turns.clear()
        goalStart = 0
        goal = ""
        corrections.clear()
        paused = ""
        operator = "Idle"
        locations.clear()
        screenAnchors.clear()
        decisions.clear()
        openTasks.clear()
        references.clear()
        activeThreads.clear()
        boundRecall?.clear()
        revision++
    }

    @Synchronized fun context(includeLocations: Boolean = true) = buildJsonObject {
        put("revision", revision)
        put("goal", goal)
        put("correction", corrections.joinToString("\n"))
        put("operator", operator)
        if (paused.isNotEmpty()) put("paused_goal", paused)
        if (decisions.isNotEmpty()) {
            put("decisions", buildJsonArray { decisions.forEach { add(JsonPrimitive(it)) } })
        }
        if (openTasks.isNotEmpty()) {
            put("open_tasks", buildJsonArray { openTasks.forEach { add(JsonPrimitive(it)) } })
        }
        if (task.openQuestion.isNotEmpty()) put("awaiting_answer", task.openQuestion)
        if (includeLocations && screenAnchors.isNotEmpty()) put("earlier_views", buildJsonArray {
            screenAnchors.takeLast(2).forEach { add(JsonPrimitive(it.detail)) }
        })
        if (references.isNotEmpty()) {
            put("references", buildJsonArray { references.forEach { add(JsonPrimitive(it)) } })
        }
        if (activeThreads.isNotEmpty()) {
            put(
                "active_threads",
                buildJsonObject { activeThreads.forEach { (id, title) -> put(id, title) } },
            )
        }
        if (includeLocations && locations.isNotEmpty()) {
            put(
                "recent_locations",
                buildJsonArray { locations.takeLast(5).forEach { add(JsonPrimitive(it.windowTitle)) } },
            )
        }
    }.toString()

    /** Decisions already receive the goal, latest correction and open question separately.
     * Leave out earlier locations, private thread IDs and the full correction log. */
    @Synchronized fun decisionSummary() = buildList {
        if (operator != "Idle") add("Operator: ${operator.take(140)}")
        if (paused.isNotEmpty()) add("Stopped goal (context only): ${paused.take(200)}")
        if (decisions.isNotEmpty()) add("Prior decisions: ${decisions.takeLast(2).joinToString(" | ")}")
        if (openTasks.isNotEmpty()) add("Open tasks: ${openTasks.takeLast(2).joinToString(" | ")}")
        if (references.isNotEmpty()) add("Reference: ${references.last()}")
    }.joinToString("\n")

    @Synchronized fun plannerContext(summary: String, frame: HelperFrame? = null): String {
        val base = "Prior steps (context only): ${operator.take(140)} | ${summary.takeLast(120)}"
        val working = workingSummary(includeLocations = false, frame = frame)
        val stopped = if (paused.isEmpty()) "" else
            " | Stopped by the user before finishing (not the current goal, resume only if asked): ${paused.take(300)}"
        return (if (working.isBlank()) base else "$base | $working") + stopped
    }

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
                task.plannerProgress.answerInputQuestion(text)
                task.openQuestion = ""
                // Corrections change how the original outcomes are checked. The verifier
                // sees them in the effective goal, never as separate physical results.
                if (goal.isNotBlank()) task.plannerProgress.outcomes.begin(goal)
                // Keep whole refinements in order. Never truncate the middle of a constraint.
                corrections.addLast(text)
                while (corrections.size > 8) corrections.removeFirst()
                val changes = corrections.joinToString("\nCorrection: ")
                val progress = task.inputHistory().ifBlank { operator }
                if (goal.isEmpty()) changes else "Keep unfinished parts of: $goal\nCorrection: $changes\nAlready done: $progress"
            }
            "cancel" -> ""
            else -> return null
        }
        if (kind == "start" || kind == "cancel") {
            // Carry forward the last short user refinement as context, never as an active instruction.
            if (kind == "start") corrections.lastOrNull()?.takeIf { it.length <= 160 }?.let { recordDecision(it) }
            task = Task()
            operator = "Idle"
            corrections.clear()
            goal(instruction)
            goalStart = turns.size
            if (kind == "cancel") paused = ""
        }
        revision++
        return Steering(kind, instruction)
    }

    private fun addBoundedUnique(target: ArrayDeque<String>, raw: String) {
        val clean = raw.trim().take(160)
        if (clean.isEmpty()) return
        target.removeAll { it.equals(clean, ignoreCase = true) }
        target.addLast(clean)
        while (target.size > MAX_SUMMARY_ITEMS) target.removeFirst()
    }

    companion object {
        const val MAX_TURNS = 24
        const val MAX_LOCATIONS = 24
        const val MAX_SUMMARY_ITEMS = 8
    }
}

internal data class Steering(val kind: String, val instruction: String)

class RecalledFrame private constructor(val capturedMs: Long, private val image: Image) {
    private class Image(val bytes: ByteArray)

    constructor(capturedMs: Long, jpeg: ByteArray) : this(capturedMs, Image(jpeg.copyOf()))
    internal companion object {
        // Only the observer owns this decoded array. All outward reads still make a defensive copy.
        fun owned(time: Long, jpeg: ByteArray) = RecalledFrame(time, Image(jpeg))
    }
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
    private var maxImages = 300
    private var maxBytes = 24 * 1024 * 1024
    private var retentionMs = 300_000L

    @Synchronized fun limitTo(config: VisualObserverConfig) {
        maxImages = config.maxLocalRecallImages
        maxBytes = config.maxLocalRecallBytes
        retentionMs = config.retentionMs
        trim(now())
    }

    private fun trim(time: Long) {
        // Consecutive repeats share an image. Allow two samples per second plus the initial one.
        while (samples.isNotEmpty() && (samples.size > 601 || images > maxImages || bytes > maxBytes ||
                time - samples.first().frame.capturedMs > retentionMs)) {
            val removed = samples.removeFirst().frame
            if (!removed.sharesImage(samples.firstOrNull()?.frame)) {
                bytes -= removed.size
                images--
            }
        }
    }

    @Synchronized fun changed(jpeg: ByteArray): Boolean = recordOwned(jpeg.copyOf(), now())

    @Synchronized fun recordOwned(jpeg: ByteArray, time: Long): Boolean {
        trim(time)
        val previous = samples.lastOrNull()
        if (jpeg.isEmpty() || jpeg.size > 2_000_000) {
            if (previous != null && previous.interruptedAt == null) previous.interruptedAt = time
            return false
        }
        val repeated = previous?.takeIf { it.covers(time) && it.frame.matches(jpeg) }
        val frame = repeated?.frame?.repeatAt(time) ?: RecalledFrame.owned(time, jpeg).also {
            bytes += it.size
            images++
        }
        samples.addLast(Sample(frame))
        trim(time)
        return repeated == null
    }

    @Synchronized fun at(secondsAgo: Int): RecalledFrame? {
        if (secondsAgo !in 0..300) return null
        return atTime(now() - secondsAgo * 1000L)
    }

    @Synchronized fun atTime(time: Long): RecalledFrame? {
        trim(now())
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
