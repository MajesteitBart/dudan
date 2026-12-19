package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.liveText

/** Only a report from the separate verification request can enter confirmed history. */
internal data class ProgressReport(val observed: String, val remaining: String) : LiveCommand {
    companion object {
        fun parse(text: String): ProgressReport? {
            val result = text.substringBefore('|').trim()
            val remaining = text.substringAfter('|', "").trim()
            if (result.isEmpty() || remaining.isEmpty()) return null
            return ProgressReport(result.take(160), remaining.take(600))
        }
    }
}

internal class PlannerCallLimit : IllegalStateException("Planner run call limit reached")

/** One execution run. A correction starts another run without losing task evidence.
 * A late request from a superseded run can only draw on its own allowance. */
internal class PlannerCallBudget(val limit: Int = DEFAULT_LIMIT) {
    companion object { const val DEFAULT_LIMIT = 512 }

    @Volatile var calls = 0
        private set

    // Selector and verifier can race. Reserve at dispatch so fallback and compact retries count too.
    @Synchronized fun reserve() {
        if (calls >= limit) throw PlannerCallLimit()
        calls++
    }
}

/** Lives exactly as long as LiveMemory.Task. Stores no screenshots, leases or approvals. */
internal class PlannerProgress {
    val outcomes = TaskOutcomes()
    private val rendered = linkedSetOf<String>()
    @Volatile var confirmed = 0
        private set
    @Volatile var delivered = 0
        private set
    @Volatile var paused = false
        private set
    private var goal = ""
    private var remaining = ""
    private val results = ArrayDeque<String>()
    @Volatile var unverified = ""
        private set
    @Volatile var inputView: Int? = null
        private set
    @Volatile var needsResumeCheck = false
        private set
    @Volatile var needsGestureView = false
        private set
    private var awaitingInputReply = false
    private var unverifiedReply = ""
    @Volatile var guardAnsweredInput = false
        private set
    private var lastInputKey: Int? = null
    private var resultView: Int? = null

    // Fingerprints can veto a replay on resume. They never identify a target or authorize input.
    @Synchronized fun wouldRepeat(key: LiveCommand, view: Int, resumedPending: Boolean) =
        key.hashCode() == lastInputKey && (guardAnsweredInput || view == inputView || view == resultView ||
            (resumedPending && (key is LiveCommand.Press || key is LiveCommand.TypeText)))

    @Synchronized fun input(description: String, key: LiveCommand, view: Int) {
        lastInputKey = key.hashCode()
        guardAnsweredInput = false
        awaitingInputReply = false
        needsGestureView = key is LiveCommand.Drag || key is LiveCommand.Stroke
        inputView = view
        resultView = null
        delivered++
        unverified = description.take(240)
    }

    @Synchronized fun verify(result: String, view: Int, next: String = "") {
        if (unverified.isBlank()) return
        resultView = view
        confirmed++
        results.addLast(result.take(160))
        while (results.size > 16) results.removeFirst()
        unverified = ""
        needsResumeCheck = false
        needsGestureView = false
        remaining = next.take(600)
        LiveTrace.current()?.event("executor.progress", "confirmed" to confirmed, "delivered" to delivered)
    }

    @Synchronized fun markVisible(description: String) {
        if (!rendered.add(description.take(180))) return
        delivered++
        confirmed++
        results.addLast("Visible mark: " + description.take(140))
        while (results.size > 16) results.removeFirst()
        LiveTrace.current()?.event("executor.progress", "confirmed" to confirmed, "delivered" to delivered)
    }

    @Synchronized fun checkpoint(): String {
        val parts = outcomes.snapshot()
        if (confirmed == 0 && goal.isBlank() && parts.isEmpty() && unverifiedReply.isEmpty()) return ""
        return buildJsonObject {
            if (goal.isNotBlank()) put("goal", goal)
            put("requestedParts", parts)
            put("confirmedCount", confirmed)
            put("recentResults", results.joinToString(" → "))
            if (unverified.isNotEmpty()) put("deliveredButUnverified", unverified)
            if (unverifiedReply.isNotEmpty()) put("unverifiedReply", unverifiedReply)
            put("remaining", remaining.ifEmpty { "Unfinished parts of the current goal" })
        }.toString()
    }

    // A checkpoint invites continuation. A verification question asks for new
    // information, even if it arose during the first check after a continuation.
    @Synchronized fun askedAboutInput() {
        awaitingInputReply = !paused && unverified.isNotEmpty()
    }

    @Synchronized fun answerInputQuestion(reply: String) {
        if (!awaitingInputReply || unverified.isEmpty()) return
        awaitingInputReply = false
        unverifiedReply = "$unverified (unverified, user replied: " + reply.take(600) + ")"
        unverified = ""
        needsResumeCheck = false
        needsGestureView = false
        guardAnsweredInput = true
        // Discard cached controls and obtain a fresh observation. The answer is
        // context only. It neither confirms an effect nor permits replay.
        paused = true
        LiveTrace.current()?.event("executor.input_reply", "confirmed" to confirmed, "delivered" to delivered)
    }

    @Synchronized fun resume() {
        if (paused) LiveTrace.current()?.event("executor.resume", "confirmed" to confirmed)
        paused = false
    }

    @Synchronized fun pause(
        instruction: String, plan: String, reason: String, canResume: Boolean, budget: PlannerCallBudget,
    ): String {
        goal = instruction.take(1_200)
        val missing = outcomes.missing().takeIf { it.isNotBlank() && outcomes.hasReview() }
            ?: remaining.takeIf { unverified.isEmpty() && it.isNotBlank() }?.take(180)
            ?: outcomes.missing().takeIf { it.isNotBlank() }
        if (remaining.isBlank()) remaining = plan.take(600)
        paused = true
        awaitingInputReply = false
        needsResumeCheck = unverified.isNotEmpty()
        LiveTrace.current()?.event("executor.checkpoint", "reason" to reason, "confirmed" to confirmed,
            "delivered" to delivered, "calls" to budget.calls, "limit" to budget.limit)
        if (reason == "stale_target") return liveText(
            "The target changed three times before I could act. Which window or control should I use now?",
            "Het doel veranderde drie keer voordat ik kon handelen. Welk venster of onderdeel moet ik nu gebruiken?",
        )
        val count = when (delivered) {
            0 -> liveText("I haven't verified a step yet.", "Ik heb nog geen stap kunnen bevestigen.")
            1 -> if (confirmed == 1) liveText("I verified one action.", "Ik heb één actie bevestigd.")
                 else liveText("I couldn't verify the action.", "Ik kon de actie niet bevestigen.")
            else -> liveText("I verified $confirmed of $delivered actions.", "Ik heb $confirmed van de $delivered acties bevestigd.")
        }
        val why = when (reason) {
            "call_limit" -> liveText("I reached the limit of ${budget.limit} planner calls for this run.",
                "Ik heb de limiet van ${budget.limit} planneraanvragen voor deze beurt bereikt.")
            "wait_limit" -> liveText("I'm still waiting for the screen to change.", "Ik wacht nog op een verandering op het scherm.")
            "no_command" -> liveText("I couldn't find the next step.", "Ik kon de volgende stap niet bepalen.")
            "deadline" -> liveText("The planner timed out.", "De planner reageerde te laat.")
            else -> liveText("I couldn't verify further progress.", "Ik kon geen verdere voortgang vaststellen.")
        }
        if (reason == "no_command") return "$why " + liveText("What should I do next?", "Wat moet ik nu doen?")
        val next = if (canResume) liveText("Say “continue” to keep going.", "Zeg “ga door” om verder te gaan.")
            else liveText("Start a new task for the remaining work.", "Start een nieuwe taak voor het resterende werk.")
        return listOfNotNull("$count $why", missing, next).joinToString(" ")
    }
}
