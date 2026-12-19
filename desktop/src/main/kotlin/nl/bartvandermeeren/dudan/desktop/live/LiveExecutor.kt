package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.desktop.liveText

enum class PlannerStage { Direct, Plan, Select, Verify }
internal data object RequestReplan : LiveCommand

/** Per goal. A plan describes outcomes, never reusable ids, coordinates or permission to act. */
internal class LiveExecutor(
    private val planner: StreamingPlanner,
    private val progress: PlannerProgress = PlannerProgress(),
) {
    private var plan = ""
    private val resuming = progress.paused
    private var pending = if (resuming) progress.unverified else ""
    private var evidence: LiveActionEvidence? = null
    private var finalFocus = false
    private var skippedLines = 0
    private var lastKey: Pair<Long, String>? = null
    private var keyCount = 0
    private var noProgress = 0
    private var confirmedAtStart = progress.confirmed
    private var observation = 0
    private var screenProblem: ExecutionIssue? = null
    private val calls = mutableMapOf<PlannerStage, Int>()
    var issue: ExecutionIssue? = null
        private set
    var literalAppeared = false
        private set
    var lastWasCoordinateClick = false
        private set
    val failureMessage get() = issue?.message ?: screenProblem?.message

    fun missedScreen(error: Exception) {
        // A failed observation is not a failed input. Keep the pending verification and never
        // suggest replaying an action on the basis of an unreadable screen.
        val reason = ExecutionIssue.from(error, "snapshot").reason
        screenProblem = ExecutionIssue(reason, "snapshot", liveText(
            "I couldn't see the latest screen. Check the result before continuing.",
            "Ik kon het laatste scherm niet zien. Controleer het resultaat voordat je doorgaat.",
        ))
        LiveTrace.current()?.event("executor.observation_failed", "reason" to reason)
    }

    fun recordFailure(problem: ExecutionIssue) {
        if (issue?.uncertain != true) issue = problem
        LiveTrace.current()?.event("executor.failure", "reason" to problem.reason, "uncertain" to problem.uncertain)
    }

    fun recordInput(
        event: PlannerEvent.Command,
        frame: HelperFrame,
        controls: List<HelperUiElement>,
        focused: HelperWindow?,
        focus: LiveInputTarget?,
        inputKey: LiveCommand = event.command,
    ) {
        lastWasCoordinateClick = event.command is LiveCommand.Click
        val target = (event.command as? LiveCommand.ClickElement)?.let { click ->
            controls.firstOrNull { it.id == click.elementId }
        }
        pending = event.rawLine.take(240) + (target?.let { " (observed control: " + it.name.take(100) + ")" } ?: "")
        val key = (event.command as? LiveCommand.Press)?.let { frame.foregroundHwnd to it.chord }
        keyCount = if (key != null && key == lastKey) keyCount + 1 else 1
        lastKey = key
        evidence = LiveActionEvidence(frame, event.command, target, focused, controls, focus)
        skippedLines = 0
        finalFocus = false
        issue = null
        progress.input(pending, inputKey, observation)
    }

    fun discarded(command: LiveCommand) {
        // A terminal hint is never evidence. Only a fresh, matching focus transition can close the task.
        finalFocus = ++skippedLines == 1 && command is LiveCommand.Done
    }

    fun repeatsCheckpoint(key: LiveCommand) = resuming && progress.wouldRepeat(key, observation)
    val atCallLimit get() = progress.calls >= progress.limit
    val needsProof get() = noProgress >= MAX_STALLED_ROUNDS

    // A round at the boundary may still dispatch an input. Give it a fresh observation
    // and a chance to prove the effect before permitting any further input.
    fun finishRound(acted: Boolean): Boolean {
        if (progress.confirmed == confirmedAtStart) noProgress++
        confirmedAtStart = progress.confirmed
        return needsProof && !acted
    }

    private fun verified(result: String, remaining: String = "") {
        progress.verify(result, observation, remaining)
        noProgress = 0
    }

    fun pause(goal: String, reason: String, canResume: Boolean) = progress.pause(goal, plan, reason, canResume)

    private fun completion(elapsedMs: Long) = PlannerEvent.Command(LiveCommand.Done(
        liveText("Task complete.", "Taak afgerond."),
    ), "done", elapsedMs)

    private companion object {
        const val MAX_STALLED_ROUNDS = 8
    }

    fun traceCalls() {
        LiveTrace.current()?.event("executor.calls",
            "taskCalls" to progress.calls, "limit" to progress.limit, "confirmed" to progress.confirmed,
            "planner" to (calls.getOrDefault(PlannerStage.Direct, 0) + calls.getOrDefault(PlannerStage.Plan, 0)),
            "selector" to calls.getOrDefault(PlannerStage.Select, 0),
            "verifier" to calls.getOrDefault(PlannerStage.Verify, 0))
    }

    /** Returns true when the proposal was discarded and another observation is needed. */
    suspend fun step(
        screen: PlannerRequest,
        prefs: LivePrefs,
        focus: LiveInputTarget?,
        observe: (PlannerRequest, LivePrefs, PlannerEvent) -> Unit,
        execute: suspend (PlannerEvent.Command) -> Unit,
    ): Boolean {
        // A self-reported effect on an unchanged view cannot renew the task budget.
        observation = listOf(screen.frame.foregroundHwnd, screen.frame.activeWindow,
            screen.frame.jpegB64.hashCode(), screen.uiElements.map { it.copy(id = 0) }).hashCode()
        val proof = evidence?.confirmedFocus(screen)
        literalAppeared = evidence?.literalAppeared(screen) == true
        if (proof != null) verified(proof)
        else if (literalAppeared && !planner.reusePlan) verified(pending)
        if (proof != null && finalFocus && issue == null && !screen.sendingMessage) {
            execute(PlannerEvent.Command(LiveCommand.Done(proof), "done", 0))
            return false
        }
        if (finalFocus && issue == null && !screen.sendingMessage && evidence?.unchangedClick(screen, focus) == true) {
            val question = liveText("I couldn't see a change after that click. What should I do next?",
                "Ik zag geen verandering na die klik. Wat moet ik nu doen?")
            execute(PlannerEvent.Command(LiveCommand.AskUser(question), "ask", 0))
            return false
        }
        val changed = if (proof == null && screen.imageDetail == "low" && screen.inspectedRegion == null)
            evidence?.changedRegion(screen.frame) else null
        val missed = screenProblem
        val request = screen.copy(
            previousInput = pending,
            checkpoint = progress.checkpoint(),
            actionError = issue?.observation(),
            imageDetail = if (changed != null) "high" else screen.imageDetail,
            history = buildList {
                addAll(screen.history)
                if (changed != null) add("Pixels changed near the previous input. Verify the effect before assuming success.")
                if (missed != null) add("Observation: " + missed.observation())
                lastKey?.let { (_, chord) -> add("Consecutive inputs delivered: $chord x$keyCount. Verify the effect on screen.") }
            },
        )
        screenProblem = null
        evidence = null
        fun count(stage: PlannerStage) {
            calls[stage] = calls.getOrDefault(stage, 0) + 1
        }
        if (!planner.reusePlan) {
            count(PlannerStage.Direct)
            if (proof != null || literalAppeared) pending = ""
            var verifyWithoutReport = false
            supervisorScope {
                val events = planner.streamPlan(request, prefs, progress).produceIn(this)
                try {
                    for (event in events) {
                        val report = (event as? PlannerEvent.Command)?.command as? ProgressReport
                        if (report != null) {
                            if (pending.isNotEmpty() && issue == null && progress.inputView != observation) {
                                verified(report.observed, report.remaining)
                                pending = ""
                            }
                            continue
                        }
                        if (event is PlannerEvent.Command && needsProof && !atCallLimit && issue == null &&
                            pending.isNotEmpty() && progress.inputView != observation &&
                            event.command !is LiveCommand.Done && event.command !is LiveCommand.AskUser &&
                            event.command !is LiveCommand.TaskTitle && event.command !is LiveCommand.Say &&
                            event.command != LiveCommand.Stop && event.command != LiveCommand.PauseAlwaysOn
                        ) {
                            // Some providers omit progress lines. Discard the speculative command
                            // and spend one bounded call checking the changed view independently.
                            verifyWithoutReport = true
                            continue
                        }
                        if (verifyWithoutReport && event is PlannerEvent.Command) continue
                        if (event is PlannerEvent.Command) execute(event) else observe(request, prefs, event)
                        if (evidence != null) {
                            // The old frame can no longer authorize input. Collect only trailing hints
                            // and usage, then move on to fresh evidence even if the provider hangs.
                            val drained = withTimeoutOrNull(250L) {
                                while (true) {
                                    val tail = events.receiveCatching().getOrNull() ?: break
                                    if (tail is PlannerEvent.Command) execute(tail) else observe(request, prefs, tail)
                                }
                                true
                            }
                            if (drained == null) LiveTrace.current()?.event("planner.deadline",
                                "reason" to "input_sent", "iteration" to request.iteration)
                            break
                        }
                    }
                } finally {
                    events.cancel()
                }
            }
            if (verifyWithoutReport && needsProof) {
                val verify = request.copy(stage = PlannerStage.Verify)
                count(verify.stage)
                val events = planner.streamPlan(verify, prefs, progress).toList()
                events.forEach { if (it !is PlannerEvent.Command) observe(verify, prefs, it) }
                val result = events.filterIsInstance<PlannerEvent.Command>().singleOrNull()
                when (val verdict = result?.command) {
                    is LiveCommand.AskUser -> execute(result)
                    is LiveCommand.Done -> if (verdict.summary == "verified" || verdict.summary == "complete") {
                        verified(pending)
                        pending = ""
                        if (verdict.summary == "verified") return true
                        execute(completion(result.elapsedMs))
                    }
                    else -> Unit
                }
            }
            return false
        }

        // Auxiliary responses are data. They cannot dispatch commands or modify memory.
        if (plan.isEmpty()) {
            val planning = request.copy(stage = PlannerStage.Plan)
            count(planning.stage)
            val events = planner.streamPlan(planning, prefs, progress).toList()
            events.forEach { if (it !is PlannerEvent.Command) observe(planning, prefs, it) }
            val result = events.filterIsInstance<PlannerEvent.Command>().singleOrNull()
            when (val command = result?.command) {
                is LiveCommand.Remember -> {
                    plan = command.notes.take(1200)
                    if (issue?.reason == "invalid_plan") issue = null
                }
                is LiveCommand.AskUser -> execute(result)
                else -> recordFailure(ExecutionIssue.rejected("invalid_plan", "plan"))
            }
            // The screen can change while the planner is thinking. Select on a new view.
            return result?.command !is LiveCommand.AskUser
        }

        val fast = prefs.copy(plannerModel = LivePrefs.DEFAULT_DECISION_MODEL, plannerReasoningEffort = "none")
        val select = request.copy(stage = PlannerStage.Select, plan = plan,
            sourceJpeg = request.sourceJpeg.takeIf { request.inspectedRegion != null })
        val verify = select.copy(stage = PlannerStage.Verify)
        val checkLast = pending.isNotEmpty() && proof == null
        if (proof != null) pending = ""
        // Spend the last call checking the previous effect, never on a speculative selection.
        val verifyOnly = checkLast && progress.calls == progress.limit - 1
        if (!verifyOnly) count(select.stage)
        if (checkLast) count(verify.stage)
        val (choices, checks) = coroutineScope {
            val check = if (checkLast) async { planner.streamPlan(verify, fast, progress).toList() } else null
            val proposal = if (verifyOnly) emptyList() else planner.streamPlan(select, fast, progress).toList()
            proposal to check?.await()
        }
        choices.forEach { if (it !is PlannerEvent.Command) observe(select, fast, it) }
        val commands = choices.filterIsInstance<PlannerEvent.Command>().filterNot { it.command is ProgressReport }
        // A trailing "done" after a proposed action describes a future screen, not this one.
        val finish = commands.firstOrNull {
            it.command !is LiveCommand.TaskTitle && it.command !is LiveCommand.Remember && it.command !is LiveCommand.Say
        }
            ?.takeIf { it.command is LiveCommand.Done }
        // A wait or replan can separate the final selection from the last input.
        val verification = checks ?: if (finish != null && issue == null) {
            count(verify.stage)
            planner.streamPlan(verify, fast, progress).toList()
        } else null
        if (verification != null) {
            verification.forEach { if (it !is PlannerEvent.Command) observe(verify, fast, it) }
            val result = verification.filterIsInstance<PlannerEvent.Command>().singleOrNull()
            val last = pending
            pending = ""
            when (val verdict = result?.command) {
                is LiveCommand.AskUser -> {
                    execute(result)
                    return false
                }
                is LiveCommand.Wait -> {
                    pending = last
                    execute(result)
                    return false
                }
                is LiveCommand.Done -> when (verdict.summary) {
                    "complete" -> {
                        if (checkLast && progress.inputView != observation) verified(last)
                        // Discard any speculative input once the verifier sees the whole goal.
                        if (issue?.uncertain != true) issue = null
                        execute(finish ?: completion(result.elapsedMs))
                        return false
                    }
                    "verified" -> {
                        if (checkLast && progress.inputView != observation) verified(last)
                        if (finish != null || !checkLast) {
                            recordFailure(ExecutionIssue.rejected("incomplete", last))
                            return true
                        }
                    }
                    else -> {
                        pending = last
                        recordFailure(ExecutionIssue.rejected("verification_failed", last))
                        return true
                    }
                }
                else -> {
                    if (verdict !is LiveCommand.Say || verdict.text != "failed") pending = last
                    recordFailure(ExecutionIssue.rejected("verification_failed", last))
                    return true
                }
            }
        }
        if (commands.singleOrNull()?.command == RequestReplan) {
            plan = ""
            return true
        }
        commands.forEach { execute(it) }
        return false
    }
}
