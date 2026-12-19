package nl.bartvandermeeren.dudan.desktop.live

import java.awt.Rectangle
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.desktop.liveText

enum class PlannerStage { Direct, Plan, Select, Verify }
internal data object RequestReplan : LiveCommand

// Three times measured p95 time to first text, rounded up to 100 ms.
// Fast checks 565 ms (n=29), direct plans 1,307 ms (n=246), reviews 1,499 ms (n=8).
// Selection uses the same fast model as the step check.
internal enum class StepDeadline(val limitMs: Long) {
    FAST_VERIFY(1_700), SELECT(1_700), PARALLEL_PLAN(4_000), GOAL_REVIEW(4_500);

    suspend fun <T : Any> await(started: Long, block: suspend () -> T): T {
        fun elapsedMs() = (System.nanoTime() - started) / 1_000_000L
        return withTimeoutOrNull(limitMs - elapsedMs()) { block() }
            ?: throw StepTimedOut(this, elapsedMs())
    }
}

private class StepTimedOut(val deadline: StepDeadline, val elapsedMs: Long) : Exception()

/** Per execution run. A plan describes outcomes, never reusable ids, coordinates or permission to act. */
internal class LiveExecutor(
    private val planner: StreamingPlanner,
    private val progress: PlannerProgress = PlannerProgress(),
    callLimit: Int = PlannerCallBudget.DEFAULT_LIMIT,
) {
    val budget = PlannerCallBudget(callLimit)
    private var plan = ""
    private val resumedPending = progress.needsResumeCheck || progress.guardAnsweredInput
    private val resuming = progress.paused || resumedPending
    private var pending = if (resuming) progress.unverified else ""
    private var evidence: LiveActionEvidence? = null
    private var finalFocus = false
    private var gesture: LiveActionEvidence? = null
    private var waitedForGesture = false
    private var skippedLines = 0
    private var lastKey: Pair<Long, String>? = null
    private var keyCount = 0
    private var noProgress = 0
    private var consecutiveWaits = 0
    private var totalWaitMs = 0L
    private var consecutiveRejections = 0
    private var confirmedAtStart = progress.confirmed
    private var observation = 0
    private var screenProblem: ExecutionIssue? = null
    private val calls = mutableMapOf<PlannerStage, Int>()
    var issue: ExecutionIssue? = null
        private set
    private var repeatedFailure = false
    val needsReasoning get() = issue?.let { it.reason.isPlanningFailure() || repeatedFailure } == true
    var missedAnnotation = false
    var needsFreshFrame = false
        private set
    var completionVerified = false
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
        if (issue?.uncertain != true) {
            repeatedFailure = problem.action.isNotBlank() && issue?.action == problem.action
            issue = problem
        }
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
        gesture = when (event.command) {
            is LiveCommand.Drag, is LiveCommand.Stroke, is LiveCommand.Move -> evidence
            else -> null
        }
        waitedForGesture = false
        skippedLines = 0
        finalFocus = false
        issue = null
        progress.input(pending, inputKey, observation)
    }

    fun discarded(command: LiveCommand) {
        // A terminal hint can request verification. It cannot establish success.
        finalFocus = ++skippedLines == 1 && command is LiveCommand.Done
    }

    fun repeatsCheckpoint(key: LiveCommand, navigation: Boolean) =
        resuming && (!navigation || resumedPending) && progress.wouldRepeat(key, observation, resumedPending)
    val hasPendingCheck get() = pending.isNotEmpty()
    val atCallLimit get() = budget.calls >= budget.limit
    val needsProof get() = noProgress >= MAX_STALLED_ROUNDS

    // Waiting and pre-dispatch refusals neither prove an effect nor consume the
    // action budget. Each has a separate bound, including very short repeated waits.
    fun finishRound(acted: Boolean, waitMs: Long = 0L, staleTarget: Boolean = false): String? {
        val advanced = progress.confirmed != confirmedAtStart
        confirmedAtStart = progress.confirmed
        if (advanced) noProgress = 0
        if (advanced || acted || waitMs == 0L) {
            consecutiveWaits = 0
            totalWaitMs = 0L
        }
        if (advanced || acted || !staleTarget) consecutiveRejections = 0
        if (!acted && staleTarget) {
            return if (++consecutiveRejections >= MAX_REJECTIONS) "stale_target" else null
        }
        if (!acted && waitMs > 0) {
            totalWaitMs += waitMs
            return if (++consecutiveWaits >= MAX_WAITS || totalWaitMs >= MAX_WAIT_MS) "wait_limit" else null
        }
        if (!advanced) noProgress++
        // A final delivered input still gets a fresh observation to prove its effect.
        return if (needsProof && !acted) "no_progress" else null
    }

    private fun verified(result: String, remaining: String = "") {
        progress.verify(result, observation, remaining)
        noProgress = 0
    }

    fun pause(goal: String, reason: String, canResume: Boolean) = progress.pause(goal, plan, reason, canResume, budget)

    private fun completion(elapsedMs: Long) = PlannerEvent.Command(LiveCommand.Done(
        liveText("Task complete.", "Taak afgerond."),
    ), "done", elapsedMs)

    private companion object {
        const val MAX_STALLED_ROUNDS = 8
        const val MAX_REJECTIONS = 3
        const val MAX_WAITS = 32
        const val MAX_WAIT_MS = 45_000L
    }

    fun traceCalls() {
        LiveTrace.current()?.event("executor.calls",
            "runCalls" to budget.calls, "limit" to budget.limit, "confirmed" to progress.confirmed,
            "planner" to (calls.getOrDefault(PlannerStage.Direct, 0) + calls.getOrDefault(PlannerStage.Plan, 0)),
            "selector" to calls.getOrDefault(PlannerStage.Select, 0),
            "verifier" to calls.getOrDefault(PlannerStage.Verify, 0))
    }

    private enum class Check { Proceed, Retry, Handled }

    /** The verifier can veto a proposal, but can never inject an input of its own. */
    private suspend fun checkResult(
        events: List<PlannerEvent>,
        finish: PlannerEvent.Command?,
        execute: suspend (PlannerEvent.Command) -> Unit,
    ): Check {
        val lines = events.filterIsInstance<PlannerEvent.Command>()
        val split = lines.firstOrNull()?.command as? RequestedParts
        val result = if (split != null && progress.outcomes.split(split)) lines.drop(1).singleOrNull()
            else lines.singleOrNull()
        val verdict = result?.command
        val review = (verdict as? OutcomeReview)?.takeIf { progress.outcomes.accept(it) }
        val complete = review?.rows?.all { it.status == "verified" } == true
        val partial = review != null || verdict is ProgressReport
        LiveTrace.current()?.event("executor.verification", "finishProposed" to (finish != null),
            "verdict" to when {
                complete -> "complete"
                partial -> "partial"
                verdict is LiveCommand.Wait -> "wait"
                verdict is LiveCommand.AskUser -> "uncertain"
                else -> "failed"
            })
        when (verdict) {
            is LiveCommand.AskUser, is LiveCommand.Wait -> {
                execute(result)
                return Check.Handled
            }
            else -> Unit
        }
        val last = pending
        if (!complete && !partial) {
            if (verdict is LiveCommand.Say && verdict.text == "failed") {
                pending = ""
                gesture = null
            }
            val reason = if (finish != null && verdict is LiveCommand.Done) "incomplete" else "verification_failed"
            recordFailure(ExecutionIssue.rejected(reason, last))
            return Check.Retry
        }
        val report = verdict as? ProgressReport
        val observed = report?.observed ?: review?.let { progress.outcomes.newEvidence }
        if (last.isNotEmpty() && observed != null &&
            (progress.inputView != observation || gesture?.command is LiveCommand.Move)) {
            verified(observed, report?.remaining.orEmpty())
        }
        pending = ""
        gesture = null
        if (review?.rows?.any { it.status == "blocked" } == true) {
            val message = liveText("I couldn't finish these parts.", "Ik kon deze onderdelen niet afronden.") +
                "\n" + progress.outcomes.missing()
            execute(PlannerEvent.Command(LiveCommand.AskUser(message), "ask", 0))
            return Check.Handled
        }
        if (complete) {
            if (issue?.uncertain != true) issue = null
            completionVerified = issue == null
            execute(finish?.takeIf { it.command is LiveCommand.Done || !completionVerified }
                ?: completion(requireNotNull(result).elapsedMs))
            return Check.Handled
        }
        if (finish != null || last.isEmpty()) {
            recordFailure(ExecutionIssue.rejected("incomplete", last))
            return Check.Retry
        }
        return Check.Proceed
    }

    /** Returns true when the proposal was discarded and another observation is needed. */
    suspend fun step(
        screen: PlannerRequest,
        prefs: LivePrefs,
        focus: LiveInputTarget?,
        observe: (PlannerRequest, LivePrefs, PlannerEvent) -> Unit,
        discarded: () -> Boolean = { false },
        execute: suspend (PlannerEvent.Command) -> Unit,
    ): Boolean {
        needsFreshFrame = false
        return try {
            stepOnView(screen, prefs, focus, observe, discarded, execute)
        } catch (timeout: StepTimedOut) {
            currentCoroutineContext().ensureActive()
            currentCoroutineContext()[GoalExecution]?.checkCurrent()
            // No proposal was authorized. Keep the input and its before-view pending
            // for the next observation, subject to the normal stall and call bounds.
            needsFreshFrame = true
            LiveTrace.current()?.event("planner.deadline", "reason" to timeout.deadline.name.lowercase(),
                "elapsedMs" to timeout.elapsedMs, "limitMs" to timeout.deadline.limitMs, "iteration" to screen.iteration)
            true
        }
    }

    private suspend fun stepOnView(
        screen: PlannerRequest,
        prefs: LivePrefs,
        focus: LiveInputTarget?,
        observe: (PlannerRequest, LivePrefs, PlannerEvent) -> Unit,
        discarded: () -> Boolean,
        execute: suspend (PlannerEvent.Command) -> Unit,
    ): Boolean {
        progress.outcomes.begin(screen.goal.substringBefore("\nAlready done:"))
        // A self-reported effect on an unchanged view cannot renew the task budget.
        observation = listOf(screen.frame.foregroundHwnd, screen.frame.activeWindow,
            screen.frame.jpegB64.hashCode(), screen.uiElements.map { it.copy(id = 0) }).hashCode()
        val proof = evidence?.confirmedFocus(screen)
        literalAppeared = evidence?.literalAppeared(screen) == true
        if (proof != null) verified(proof)
        else if (literalAppeared && !planner.reusePlan) verified("One typed character appeared in the target")
        val before = gesture?.takeUnless { it.command is LiveCommand.Move }?.before
        // The target may have moved between observations. Never compare a
        // gesture on one display against pixels from a different display.
        if (before != null && before.monitorIndex != screen.frame.monitorIndex) throw MissingGestureView()
        if (gesture?.gestureVisible(screen.frame) == false) {
            LiveTrace.current()?.event("executor.verification", "verdict" to "gesture_unobserved")
            if (!waitedForGesture) {
                waitedForGesture = true
                execute(PlannerEvent.Command(LiveCommand.Wait(150), "wait 150", 0))
            } else {
                val question = liveText("I couldn't see the requested movement. What should I change?",
                    "Ik zag de gevraagde beweging niet. Wat moet ik veranderen?")
                execute(PlannerEvent.Command(LiveCommand.AskUser(question), "ask", 0))
            }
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
            stalled = screen.stalled || needsReasoning,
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
        fun verificationRequest(base: PlannerRequest): PlannerRequest {
            val verify = base.copy(stage = PlannerStage.Verify, imageDetail = "high", checkpoint = progress.checkpoint())
            if (before == null) return verify
            return verify.copy(sourceJpeg = before.jpegB64, inspectedRegion = null, compareGesture = true)
        }
        if (proof != null || (literalAppeared && !planner.reusePlan)) pending = ""
        val fast = prefs.copy(plannerModel = LivePrefs.DEFAULT_DECISION_MODEL, plannerReasoningEffort = "none")
        suspend fun auxiliary(req: PlannerRequest, model: LivePrefs, deadline: StepDeadline): List<PlannerEvent> {
            val started = System.nanoTime()
            val events = planner.stepEvents(req, model, budget)
            try {
                return deadline.await(started) { events.toList() }
            } finally {
                // In particular, never accept a partial verdict or a late completion.
                events.cancel()
            }
        }
        suspend fun check(check: PlannerRequest, model: LivePrefs): List<PlannerEvent> {
            count(check.stage)
            val deadline = if (check.stepCheck) StepDeadline.FAST_VERIFY else StepDeadline.GOAL_REVIEW
            val events = auxiliary(check, model, deadline)
            events.forEach { if (it !is PlannerEvent.Command) observe(check, model, it) }
            return events
        }
        suspend fun verify(finish: PlannerEvent.Command?): Check =
            checkResult(check(verificationRequest(request), prefs), finish, execute)

        // A resumed task has no live lease or before-frame. Never speculate about the
        // next input until a fresh, independent check has resolved the previous one.
        if (progress.needsResumeCheck) {
            if (progress.needsGestureView) throw MissingGestureView()
            val events = check(verificationRequest(request).copy(stepCheck = true), fast)
            val result = events.filterIsInstance<PlannerEvent.Command>().singleOrNull()
            when {
                result?.command is ProgressReport && progress.inputView != observation -> {
                    checkResult(events, null, execute)
                    return true // select from a fresh screen and the updated checkpoint
                }
                result?.command == LiveCommand.Done("complete") -> return verify(completion(0)) == Check.Retry
                result?.command is LiveCommand.Wait || result?.command is LiveCommand.AskUser -> execute(result)
                else -> {
                    val question = liveText("I couldn't verify the previous input. Did it take effect?",
                        "Ik kon de vorige invoer niet controleren. Had die het gewenste effect?")
                    execute(PlannerEvent.Command(LiveCommand.AskUser(question), "ask", 0))
                }
            }
            return false
        }
        if (proof != null && finalFocus && issue == null && !screen.sendingMessage) {
            return verify(PlannerEvent.Command(LiveCommand.Done(proof), "done", 0)) == Check.Retry
        }
        // An invalid verifier reply leaves the prior effect unresolved. The error sent
        // to the next planner must never bypass the check on that next round.
        val stepCheck = if (pending.isNotEmpty() && issue?.uncertain != true)
            verificationRequest(request).copy(stepCheck = true, plan = plan) else null
        // Spend the last call on the result, never on a speculative selection.
        if (stepCheck != null && budget.calls == budget.limit - 1) return verify(null) != Check.Handled

        // A fast check can veto the next input or request a full review. It can never
        // approve completion. Defer credit until we know if a full review is needed.
        fun stepVerdict(events: List<PlannerEvent>) =
            events.filterIsInstance<PlannerEvent.Command>().singleOrNull()?.command

        suspend fun veto(events: List<PlannerEvent>): Check {
            val verdict = stepVerdict(events)
            if (verdict is ProgressReport || (verdict is LiveCommand.Done && verdict.summary == "complete")) {
                return Check.Proceed
            }
            return checkResult(if (verdict is LiveCommand.Wait || verdict is LiveCommand.AskUser ||
                verdict is LiveCommand.Say) events else emptyList(), null, execute)
        }

        suspend fun resolve(checks: List<PlannerEvent>?, finish: PlannerEvent.Command?): Check {
            if (checks != null && issue?.reason == "verification_failed") issue = null
            if (finish != null && (issue == null || issue?.reason == "incomplete")) return verify(finish)
            if (checks == null) return Check.Proceed
            if (stepVerdict(checks) is LiveCommand.Done) return verify(completion(0))
            return checkResult(checks, null, execute)
        }

        if (!planner.reusePlan) {
            count(PlannerStage.Direct)
            var retry = false
            supervisorScope {
                // Both requests use this observation. Buffer proposals until the fast check
                // returns. No controller callbacks run concurrently.
                val started = System.nanoTime()
                val events = planner.stepEvents(request, prefs, budget)
                var socket = false
                var backgroundDrain = false
                // Never wait on a stale plan for the next observation. Only the controller
                // can consume trailing hints, with input disabled for the rest of the turn.
                suspend fun drain() {
                    val drained = withTimeoutOrNull(250L) {
                        while (true) {
                            val tail = events.receiveCatching().getOrNull() ?: break
                            if (tail !is PlannerEvent.Command) observe(request, prefs, tail)
                            else if (evidence != null && discarded()) execute(tail)
                        }
                        true
                    }
                    if (drained == null) {
                        backgroundDrain = socket && evidence != null
                        LiveTrace.current()?.event("planner.deadline",
                            "reason" to if (evidence != null) "input_sent" else "turn_ended",
                            "backgroundDrain" to backgroundDrain, "iteration" to request.iteration)
                    }
                }
                try {
                    var checks = stepCheck?.let { check(it, fast) }
                    if (checks != null) {
                        val outcome = veto(checks)
                        if (outcome != Check.Proceed) {
                            retry = outcome == Check.Retry
                            drain()
                            return@supervisorScope
                        }
                    }
                    // Either transport can carry the proposal. The deadline runs from
                    // launch, including time spent waiting for its parallel verifier.
                    // It bounds only the wait for a usable proposal, never input delivery.
                    val iterator = events.iterator()
                    while (true) {
                        val available = if (checks == null) iterator.hasNext()
                            else StepDeadline.PARALLEL_PLAN.await(started) { iterator.hasNext() }
                        if (!available) break
                        val event = iterator.next()
                        if (event !is PlannerEvent.Command) {
                            if (event is PlannerEvent.FirstToken) socket = event.transport == "ws"
                            observe(request, prefs, event)
                            continue
                        }
                        val command = event.command
                        if (command is RequestedParts) {
                            progress.outcomes.split(command)
                            continue
                        }
                        if (command is OutcomeReview || command is ProgressReport) continue
                        val finish = !missedAnnotation && (command is LiveCommand.Done || command == LiveCommand.Stop)
                        if (command is LiveCommand.TaskTitle || command is LiveCommand.Remember || command is LiveCommand.Say) {
                            execute(event)
                            continue
                        }
                        val outcome = resolve(checks, event.takeIf { finish })
                        checks = null
                        if (outcome != Check.Proceed) {
                            retry = outcome == Check.Retry
                            drain()
                            break
                        }
                        execute(event)
                        if (evidence != null || discarded()) {
                            drain()
                            break
                        }
                    }
                    if (checks != null) retry = resolve(checks, null) == Check.Retry
                } finally {
                    if (backgroundDrain && currentCoroutineContext().isActive) planner.discardTail(events)
                    else events.cancel()
                }
            }
            return retry
        }

        // Auxiliary responses are data. They cannot dispatch commands or modify memory.
        if (plan.isEmpty()) {
            val planning = request.copy(stage = PlannerStage.Plan)
            count(planning.stage)
            val events = planner.streamPlan(planning, prefs, budget).toList()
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

        val select = request.copy(stage = PlannerStage.Select, plan = plan,
            sourceJpeg = request.sourceJpeg.takeIf { request.inspectedRegion != null })
        count(select.stage)
        val (choices, checks) = coroutineScope {
            val proposal = async { auxiliary(select, fast, StepDeadline.SELECT) }
            val checks = stepCheck?.let { check(it, fast) }
            proposal.await() to checks
        }
        choices.forEach { if (it !is PlannerEvent.Command) observe(select, fast, it) }
        val commands = choices.filterIsInstance<PlannerEvent.Command>().filterNot {
            if (it.command is RequestedParts) progress.outcomes.split(it.command)
            it.command is ProgressReport || it.command is RequestedParts || it.command is OutcomeReview
        }
        // A trailing "done" after a proposed action describes a future screen, not this one.
        val finish = commands.firstOrNull {
            it.command !is LiveCommand.TaskTitle && it.command !is LiveCommand.Remember && it.command !is LiveCommand.Say
        }
            ?.takeIf { it.command is LiveCommand.Done || it.command == LiveCommand.Stop }
        if (checks != null) {
            val outcome = veto(checks)
            if (outcome != Check.Proceed) return outcome == Check.Retry
        }
        when (resolve(checks, finish)) {
            Check.Retry -> return true
            Check.Handled -> return false
            Check.Proceed -> Unit
        }
        if (commands.singleOrNull()?.command == RequestReplan) {
            plan = ""
            return true
        }
        commands.forEach { execute(it) }
        return false
    }
}

/** Veto an unchanged gesture area even if an unrelated part of the screen is animated.
 * A change here still needs the verifier to compare the actual before/after result. */
internal suspend fun LiveActionEvidence.gestureVisible(after: HelperFrame): Boolean {
    if (command is LiveCommand.Move) {
        val (x, y) = before.toScreenPoint(command.x, command.y)
        return (after.cursorX != before.cursorX || after.cursorY != before.cursorY) &&
            kotlin.math.abs(after.cursorX - x) <= 2 && kotlin.math.abs(after.cursorY - y) <= 2
    }
    if (after.jpegB64.isBlank() || after.jpegB64 == before.jpegB64) return false
    // A moved window can change the crop. Compare the two views in the verifier.
    if (!after.sameTargetAs(before)) return true
    val points = when (command) {
        is LiveCommand.Drag -> listOf(command.x1 to command.y1, command.x2 to command.y2)
        is LiveCommand.Stroke -> command.points
        else -> return false
    }
    val bounds = Rectangle(points.first().first, points.first().second, 1, 1)
    points.forEach { (x, y) -> bounds.add(x, y) }
    bounds.grow(32, 32)
    return changedRegion(after, bounds, stride = 1) != null
}
