package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.*
import kotlin.math.abs

/** Everything supplied by the speaker or desktop stays in state. Only local indices cross
 * the wire as choices. A reply can neither invent a thread ID nor change the user's words. */
internal class JevQuestions(private val input: DecisionInput, split: Pair<String, String>?) {
    private val ctx = requireNotNull(input.conversation)
    private val checkRestatement = ctx.clarifiedRequest.isNotBlank() && ctx.pendingQuestion.isNotBlank() &&
        !ctx.partial && !input.acting && ctx.sharingScreen && !ctx.pending && !ctx.pendingSendQuestion && !ctx.pendingAuthority
    private val hasTask = input.acting || ctx.pending || ctx.pendingQuestion.isNotBlank() || ctx.recentTask
    private val checkContinuation = ctx.previousRequest.isNotBlank() && !ctx.pending &&
        !ctx.pendingSendQuestion && !ctx.pendingAuthority && ctx.pendingQuestion.isBlank()
    private val assignments = ctx.assignments.takeIf { !ctx.partial }.orEmpty()
    private val places = ctx.previousGoals.takeIf { !ctx.partial && !addressed.containsMatchIn(input.utterance) }.orEmpty()
    private val state = buildJsonObject {
        put("utterance", input.utterance)
        put("partial", ctx.partial)
        put("stableClause", ctx.stableClause.orEmpty())
        put("acting", input.acting)
        put("recentTask", ctx.recentTask)
        put("goal", ctx.goal.take(300))
        put("correction", ctx.correction.take(300))
        put("previousWasDictation", ctx.previousWasDictation)
        put("pendingDetail", ctx.pendingDetail?.name.orEmpty())
        put("awaitingResume", ctx.awaitingResume)
        put("dictationField", ctx.dictationField)
        put("previousRequest", if (checkContinuation) ctx.previousRequest.takeLast(500) else "")
        putJsonArray("confirmedResults") { ctx.confirmedResults.takeLast(5).forEach { add(it.take(160)) } }
        putJsonArray("pendingSteps") { ctx.pendingSteps.take(5).forEach { add(it.take(160)) } }
        put("approvalPending", ctx.pending)
        put("pendingQuestion", ctx.pendingQuestion.take(500))
        put("clarifiedRequest", if (checkRestatement) ctx.clarifiedRequest.take(500) else "")
        put("conversation", ctx.memory.take(1200))
        put("window", input.activeWindow.take(240))
        put("process", input.activeProcess.take(100))
        putJsonArray("turns") { input.recentActions.takeLast(6).forEach { add(it.takeLast(240)) } }
        putJsonArray("windows") { (input.openWindows + ctx.openWindows).distinct().take(10).forEach { add(it.take(120)) } }
        putJsonArray("changes") { (input.recentVisualChanges + ctx.recentVisualChanges).distinct().takeLast(5).forEach { add(it.take(160)) } }
        putJsonArray("rules") { (input.activeRules + ctx.activeRules).distinct().take(6).forEach { add(it.take(160)) } }
        putJsonObject("assignments") {
            assignments.forEachIndexed { i, (_, title) -> put("a$i", title.take(110)) }
        }
        putJsonObject("places") {
            places.forEachIndexed { i, (_, label) -> put("p$i", label) }
        }
        putJsonArray("candidateClauses") { if (split != null) { add(split.first); add(split.second) } }
    }

    private val questions = buildJsonObject {
        put("intent", choice("What is the speaker doing in the stable clause if present, otherwise the latest utterance? Use earlier turns and screen text only as context.") {
            put("instruction", "Request a new desktop task.")
            put("refinement", if (ctx.awaitingResume) "Answer the question about stopping the paused task, including a request to resume. Exclude independent requests."
                else "Adjust or extend the current or recently finished goal, even in a short fragment, or answer a pending question. Keep compatible work.")
            put("redirection", "Replace the current task with a different one.")
            put("retarget", "Change the recipient or content of a pending action.")
            put("aside", "Acknowledge, think aloud or make an aside without changing the task.")
            put("other_person", "Speak to someone else.")
            put("clark", "Explicitly address Clark with an assignment or follow-up.")
            put("pause_assignment", "Ask Clark to pause one assignment.")
            put("both", "Direct the first candidate clause to Clark and the second to Dudan.")
            put("dictation", "Request literal typing, supply the text Dudan asked for or continue in the same field, including paragraph and line breaks. Names, addressees and commands inside the text are content. No repeated request is needed.")
            put("rule", "Define or change a temporary rule for the session.")
            put("withdraw", "Abandon or pause the task itself, or refuse a pending action. A constraint on the result is a refinement.")
            put("hide", "Withdraw screen access.")
            put("end", "End the listening session.")
            put("question", "Ask Dudan for an answer without changing the task.")
            put("read_only", "Inspect existing information without modifying it.")
            put("send", "Request immediate delivery of a specific message.")
            put("consequential", "Request another external, destructive or permission-changing action.")
            put("return", "Revisit a previous place without repeating its work.")
            put("no_match", "No clear intent fits.")
        })
        put("addressed", noul("Is any part of the latest utterance directed to Dudan, the desktop assistant, even without naming Dudan? Include a clear continuation of dictation."))
        put("authorize", noul("Does the speaker explicitly authorize a specific external, destructive, financial or access-changing action on the intended target now, beyond drafting, quoting or discussing it?"))
        if (ctx.awaitingResume) put("resume", noul(
            "Does the speaker want to resume the paused task? Dudan asked whether to stop. Agreement to stop is not a request to resume."
        ))
        if (checkContinuation) put("continuation", noul(
            "Does the latest utterance continue, constrain or complete previousRequest as part of the same spoken instruction? " +
                "Exclude stopping, changing tasks, addressing someone else, dictating more text, or granting permission."
        ))
        if (ctx.checkDictation) put("dictationTurn", choice(
            "How does the latest utterance relate to the pending question or dictation goal? " +
                "When asked for text, expect the speaker to supply it. A sentence may address its reader by name. " +
                "Distinguish the words being composed from instructions to Dudan or Clark."
        ) {
            put("content", "The pending question asks what to type and this supplies it, or this is more text for the current dictation. Include quoted orders, names and ordinary prose.")
            if (ctx.previousWasDictation) {
                put("paragraph", "Start a new paragraph in the current text.")
                put("line", "Start a new line in the current text.")
            }
            put("withdraw", "Stop or abandon the task.")
            put("aside", "An aside or reflection outside the text.")
            put("other_person", "Talking to a bystander, outside the text.")
            put("instruction", "A separate instruction, including changing task, specifying another field or explicitly giving Clark work.")
            put("other", "No dictation context, a different kind of answer, or unclear.")
        })
        if (checkRestatement) put("restatement", noul(
            "Does the latest utterance repeat or rephrase the same request as clarifiedRequest, even with different wording or emphasis? " +
                "Exclude an answer supplying the missing detail, a new request, a change of intent, or an aside."
        ))
        if (!ctx.partial && !input.acting && !ctx.pending && ctx.pendingQuestion.isBlank() &&
            !addressed.containsMatchIn(input.utterance)
        ) put("detail", choice("Which essential detail, if any, must the speaker supply before work can begin? Do not ask for details that can be resolved by looking at the screen.") {
            put("none", "No specific missing detail. This includes a complete request or an aside.")
            MissingDetail.entries.forEach { put(it.name, it.description) }
        })
        if (assignments.isNotEmpty()) put("assignment", choice("Which Clark assignment does the latest utterance uniquely refer to?") {
            put("new", "A separate new assignment.")
            put("none", "No unique reference to an assignment.")
            assignments.indices.forEach { put("a$it", "The assignment at a$it.") }
        })
        if (places.isNotEmpty()) put("place", choice("Which previous place does the speaker uniquely ask to revisit?") {
            put("none", "No unique request to return.")
            places.indices.forEach { put("p$it", "The place at p$it.") }
        })
    }

    fun request(model: String) = buildJsonObject {
        put("model", model)
        put("state", state)
        put("questions", questions)
    }

    /** Validate the entire distribution before combining compatible desktop choices. */
    fun read(answers: JsonObject, allowed: Set<String>): JsonObject {
        require(answers.keys == questions.keys)
        val intent = selection(answers, "intent")
        val addressed = answers.noul("addressed")
        val authorization = answers.noul("authorize")
        val restatement = if (checkRestatement) answers.noul("restatement") else null
        val assignment = if (assignments.isEmpty()) null else selection(answers, "assignment")
        val place = if (places.isEmpty()) null else selection(answers, "place")
        val detail = if ("detail" in questions) selection(answers, "detail") else null
        val continuation = if (checkContinuation) answers.noul("continuation") else null
        val relation = if (ctx.checkDictation) selection(answers, "dictationTurn") else null
        val resume = if (ctx.awaitingResume) answers.noul("resume") else null
        val weakWithdrawal = intent.name == "withdraw" && intent.probability < MIN_INTENT
        if (relation != null && !weakWithdrawal) dictationReply(intent, relation, allowed, authorization)?.let { return it }
        val active = "Replace" in allowed || ctx.pending
        val clarkIntent = intent.name in setOf("clark", "pause_assignment", "both")
        val background = intent.name == "aside" || intent.name == "no_match"
        val pendingAuthority = ctx.pending || ctx.pendingSendQuestion || ctx.pendingAuthority
        val continuationCandidate = continuation != null && continuation >= MIN_INTENT && "Correct" in allowed &&
            (intent.name in DESKTOP_INTENTS || background || (weakWithdrawal && !ctx.partial)) &&
            authorization < MIN_AUTHORIZATION && !isConsequentialUtterance(input.utterance)
        val conflictingContinuation = continuationCandidate && intent.probability >= MIN_INTENT && intent.name != "refinement"
        val continuesRequest = continuationCandidate && !conflictingContinuation
        // A split vote cannot interrupt mid-sentence or preserve pending authority.
        // Only an idle desktop can reconsider a leading aside as a new task.
        val desktopProbability = DESKTOP_INTENTS.sumOf { intent.probabilities.getValue(it) }
        val combinedDesktop = !continuesRequest && !ctx.partial && !pendingAuthority && intent.probability < MIN_INTENT &&
            (intent.name in DESKTOP_INTENTS || (background && !input.acting)) &&
            desktopProbability >= MIN_INTENT && addressed >= MIN_ADDRESSED && authorization < MIN_AUTHORIZATION &&
            "Correct" in allowed && !isConsequentialUtterance(input.utterance)
        val desktopIntent = when {
            // Agreement to act does not establish that unfinished work can be discarded.
            combinedDesktop && input.acting -> "refinement"
            combinedDesktop && background -> DESKTOP_INTENTS.maxBy { intent.probabilities.getValue(it) }
            else -> intent.name
        }
        // A confirmed restatement can settle a weak desktop vote, but a stronger
        // competing explanation still takes the ordinary route and second opinion.
        val inspectScreen = restatement != null && restatement >= MIN_INTENT &&
            !combinedDesktop && intent.probability < MIN_INTENT && (intent.name in DESKTOP_INTENTS || background) &&
            intent.probabilities.none { (name, p) -> name !in DESKTOP_INTENTS && p >= desktopProbability } &&
            addressed >= MIN_ADDRESSED && authorization <= MAX_ROUTINE && "Replace" in allowed &&
            !isConsequentialUtterance(input.utterance)
        val missing = when {
            intent.name == "send" -> MissingDetail.Delivery
            intent.name == "consequential" || authorization >= MIN_AUTHORIZATION -> MissingDetail.Permission
            detail != null && detail.probability >= MIN_INTENT -> MissingDetail.entries.find { it.name == detail.name }
            else -> null
        }
        val uncertain = when {
            pendingAuthority -> "Cancel"
            ctx.partial || active -> "Ignore"
            // Without a concrete gap, let the independent decision settle a weak
            // desktop vote rather than manufacturing a question for the speaker.
            missing == null -> "Ignore"
            else -> missing.choice.takeIf { it in allowed } ?: "Clarify"
        }
        val route = when {
            conflictingContinuation -> "Ignore"
            continuesRequest -> "Correct"
            weakWithdrawal -> "Hold"
            intent.name == "withdraw" -> "Cancel"
            intent.name == "retarget" -> if (addressed >= MIN_ADDRESSED && intent.probability >= MIN_INTENT &&
                "Retarget" in allowed) "Retarget" else "Cancel"
            inspectScreen -> "Replace"
            background && !combinedDesktop -> "Ignore"
            intent.name == "other_person" -> "SideTalk"
            clarkIntent -> {
                val combined = intent.name == "both"
                when {
                    ctx.partial -> "Ignore"
                    intent.probability < MIN_TARGET -> "Clarify"
                    "Assign" !in allowed && "Both" !in allowed -> "Ignore"
                    combined && addressed < MIN_ADDRESSED -> "Ignore"
                    combined && authorization > MAX_ROUTINE -> "Ignore"
                    assignment != null && assignment.probability < MIN_TARGET -> "Clarify"
                    assignment?.name == "none" -> "Ignore"
                    intent.name == "pause_assignment" -> assignment?.index?.let { "PauseAssignment$it" } ?: "Ignore"
                    combined -> assignment?.index?.let { "BothFollowUp$it" } ?: "Both"
                    else -> assignment?.index?.let { "FollowUp$it" } ?: "Assign"
                }
            }
            // Ambiguity about a pending target can remove authority but cannot grant it.
            addressed > MAX_ROUTINE && addressed < MIN_ADDRESSED && pendingAuthority -> "Cancel"
            addressed < MIN_ADDRESSED -> "Ignore"
            intent.probability < MIN_INTENT && !combinedDesktop -> uncertain
            intent.name == "hide" -> "Hide"
            intent.name == "end" -> "End"
            intent.name == "send" || intent.name == "consequential" -> when {
                ctx.partial || ctx.pending || authorization < MIN_AUTHORIZATION || intent.probability < MIN_TARGET -> uncertain
                intent.name == "send" -> "SendMessage"
                else -> "Consequential"
            }
            // An uncertain authorization score confers no permission and cannot turn a
            // routine refinement into a cancellation. A clear contradiction needs review.
            authorization >= MIN_AUTHORIZATION -> uncertain
            else -> when (desktopIntent) {
                "return" -> if (place != null && place.probability >= MIN_TARGET && place.index != null)
                    "Return${place.index}" else "Ignore"
                "refinement" -> if (resume != null && resume < MIN_INTENT) "Cancel" else "Correct"
                "redirection", "instruction" -> if ("Replace" in allowed) "Replace" else "Start"
                "dictation" -> "Dictate"
                "rule" -> "Rule"
                "question" -> "Question"
                "read_only" -> when {
                    !ctx.partial -> "ReadOnly"
                    active -> "Replace"
                    else -> "Start"
                }
                else -> "Ignore"
            }
        }
        if (combinedDesktop) LiveTrace.current()?.event("decision.aggregated", "intent" to desktopIntent,
            "desktopProbability" to desktopProbability, "selected" to intent.name, "confidence" to intent.probability,
            "refinement" to intent.probabilities["refinement"], "instruction" to intent.probabilities["instruction"],
            "redirection" to intent.probabilities["redirection"])
        return buildJsonObject {
            put("choice", route.takeIf { it in allowed } ?: "Ignore")
            if (authorization >= MIN_AUTHORIZATION) put("authorizationDetected", true)
            if (conflictingContinuation && !ctx.partial) put("needsRepeat", true)
            if (continuesRequest) put("continuesRequest", true)
            if (combinedDesktop) put("combinedDesktop", true)
            if (inspectScreen) put("checkRestatement", true)
            // A low addressee score agrees with a clear aside. For a command it
            // conflicts with the intent, so give the speaker a second hearing.
            if (!ctx.partial && route == "Ignore" && !clarkIntent && intent.name != "other_person" &&
                (intent.probability < MIN_INTENT || (!background && addressed < MIN_ADDRESSED)) &&
                (addressed >= MIN_ADDRESSED || hasTask)
            ) put("needsRepeat", true)
            if (clarkIntent && route == "Clarify") put("clarifyClark", true)
            put("probability", intent.probability)
        }
    }

    /** A reply to a request for text need not sound addressed to the operator.
     * This judgment can only type or decline work. New requests still need the normal gates. */
    private fun dictationReply(
        intent: Selection, relation: Selection, allowed: Set<String>, authorization: Double,
    ): JsonObject? {
        val kind = relation.name.takeIf { relation.probability >= MIN_INTENT }
        val clear = intent.name.takeIf { intent.probability >= MIN_INTENT }
        val route = when {
            intent.name == "withdraw" || kind == "withdraw" -> "Cancel"
            kind == "other" || kind == "instruction" -> return null
            ctx.awaitingText && kind == null -> when (clear) {
                null -> if (relation.name in setOf("content", "paragraph", "line")) "Dictate" else "Ignore"
                "dictation", "refinement" -> "Dictate"
                else -> "Ignore"
            }
            kind == "other_person" || clear == "other_person" -> "SideTalk"
            kind == "aside" -> "Ignore"
            clear in setOf("redirection", "hide", "end") -> return null
            kind in setOf("content", "paragraph", "line") -> "Dictate"
            // A weak vote for more text conflicts with an apparent aside or command.
            // Let the independent provider hear it before typing, delegating or ignoring.
            kind == null && relation.name in setOf("content", "paragraph", "line") -> "Ignore"
            else -> return null
        }
        return buildJsonObject {
            put("choice", route.takeIf { it in allowed } ?: "Ignore")
            put("probability", intent.probability)
            if (authorization >= MIN_AUTHORIZATION) put("authorizationDetected", true)
            if (route == "Ignore" && kind == null) put("needsRepeat", true)
            if (route == "Dictate") put("dictationMode", when {
                kind == "paragraph" -> DictationMode.Paragraph
                kind == "line" -> DictationMode.Line
                ctx.pendingQuestion.isNotBlank() -> DictationMode.RequestedText
                else -> DictationMode.Continuation
            }.name)
        }
    }

    private data class Selection(val name: String, val probabilities: Map<String, Double>) {
        val probability get() = probabilities.getValue(name)
        val index get() = name.drop(1).toIntOrNull()
    }

    private fun selection(answers: JsonObject, key: String): Selection {
        val answer = answers.getValue(key).jsonObject
        require(answer.requiredText("type") == "choice")
        val selected = answer.requiredText("choice")
        val criteria = questions.getValue(key).jsonObject.getValue("criteria").jsonObject
        require(selected in criteria)
        answer.probability("confidence")
        val probabilities = answer.getValue("probabilities").jsonObject
        require(probabilities.keys == criteria.keys)
        val values = probabilities.keys.associateWith { probabilities.probability(it) }
        val top = values.getValue(selected)
        require(values.values.all { it <= top } && abs(values.values.sum() - 1.0) < 0.01)
        return Selection(selected, values)
    }

    private fun JsonObject.noul(key: String) = getValue(key).jsonObject.run {
        require(requiredText("type") == "noul")
        probability("noul")
    }

    private fun JsonObject.probability(key: String): Double {
        val value = getValue(key).jsonPrimitive
        require(!value.isString && value.double in 0.0..1.0)
        return value.double
    }

    companion object {
        private val DESKTOP_INTENTS = setOf("refinement", "instruction", "redirection")
        // Use choice probabilities, not distribution confidence.
        const val MIN_INTENT = 0.70
        const val MIN_ADDRESSED = 0.70
        const val MIN_TARGET = 0.90
        const val MIN_AUTHORIZATION = 0.95
        const val MAX_ROUTINE = 0.30

        fun choice(instructions: String, options: JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("type", "choice")
            put("instructions", instructions)
            put("criteria", buildJsonObject(options))
        }

        fun noul(instructions: String) = buildJsonObject {
            put("type", "noul")
            put("instructions", instructions)
        }
    }
}
