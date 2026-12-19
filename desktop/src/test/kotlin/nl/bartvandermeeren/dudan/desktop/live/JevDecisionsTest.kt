package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun JsonObject.jevReply(
    intent: String = "refinement", addressed: Double = 0.99, authorized: Double = 0.0,
    assignment: String = "none", place: String = "none", probability: Double = 0.97,
    assignmentProbability: Double = 0.96, distribution: Map<String, Double>? = null,
    detail: String = "none", restatement: Double = 0.0,
    dictationTurn: String = "other", dictationProbability: Double = 0.97,
    continuation: Double = 0.0, resume: Double = 0.0,
): String {
    val questions = getValue("questions").jsonObject
    fun choice(key: String, value: String, top: Double) = buildJsonObject {
        val options = questions.getValue(key).jsonObject.getValue("criteria").jsonObject.keys
        put("type", "choice")
        put("choice", value)
        put("confidence", 0.91)
        putJsonObject("probabilities") {
            options.forEach {
                put(it, when {
                    key == "intent" && distribution != null -> distribution[it] ?: 0.0
                    it == value -> top
                    else -> (1.0 - top) / (options.size - 1)
                })
            }
        }
    }
    fun noul(p: Double) = buildJsonObject { put("type", "noul"); put("noul", p) }
    return buildJsonObject {
        putJsonObject("answers") {
            put("intent", choice("intent", intent, probability))
            put("addressed", noul(addressed))
            put("authorize", noul(authorized))
            if ("restatement" in questions) put("restatement", noul(restatement))
            if ("continuation" in questions) put("continuation", noul(continuation))
            if ("resume" in questions) put("resume", noul(resume))
            if ("dictationTurn" in questions) put("dictationTurn", choice("dictationTurn", dictationTurn, dictationProbability))
            if ("detail" in questions) put("detail", choice("detail", detail, 0.97))
            if ("assignment" in questions) put("assignment", choice("assignment", assignment, assignmentProbability))
            if ("place" in questions) put("place", choice("place", place, 0.99))
        }
    }.toString()
}

class JevDecisionsTest {
    @get:Rule val folder = TemporaryFolder()
    private val direct = "https://api.typesafe.ai/v1/systemone"
    private val router = "https://openrouter.ai/api/v1/decisions"
    private val openAi = "https://planner.invalid/v1/decisions"
    private val prefs = LivePrefs(typeSafeApiKey = "fixture-direct", openRouterApiKey = "fixture-proxy",
        openAiApiKey = "fixture-openai", plannerBaseUrl = "https://planner.invalid/v1")
    private val input = DecisionInput("Nee, het andere venster.", acting = true, activeWindow = "Archive",
        conversation = ConversationContext("Compare drafts", partial = false, pending = false,
            previousGoals = listOf(18L to "Original draft")))
    private val sent = mutableListOf<String>()
    private val payloads = mutableListOf<JsonObject>()
    private val luna = """{"answers":[{"name":"route","type":"choice","choice":"Correct"}]}"""

    private fun judgment(choice: String, p: Double) =
        """{"answers":[{"name":"route","type":"choice","choice":"$choice","probability":$p}]}"""

    private fun jev(
        intent: String = "refinement", addressed: Double = 0.99, authorized: Double = 0.0,
        assignment: String = "none", place: String = "none", probability: Double = 0.97,
        assignmentProbability: Double = 0.96,
    ) = payloads.last().jevReply(intent, addressed, authorized, assignment, place, probability, assignmentProbability)

    private fun gate(reply: (String) -> Pair<Int, String>) = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val url = request.url.toString()
        sent += url
        val expected = when (url) {
            direct -> prefs.typeSafeApiKey
            router -> prefs.openRouterApiKey
            openAi -> prefs.openAiApiKey
            else -> error("Unexpected destination")
        }
        assertEquals("Bearer $expected", request.header("Authorization"))
        assertEquals("POST", request.method)
        val raw = Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
        assertFalse("fixture-" in raw)
        val body = Json.parseToJsonElement(raw).jsonObject
        payloads += body
        if (url == openAi) {
            assertTrue(body["questions"] is JsonArray)
        } else {
            assertEquals(if (url == direct) "jev-1.16.0" else "typesafe/jev-1.16", body.requiredText("model"))
            assertEquals(setOf("model", "state", "questions"), body.keys)
            val state = body.getValue("state").jsonObject
            assertEquals("Archive", state.requiredText("window"))
            assertEquals("Compare drafts", state.requiredText("conversation"))
            assertTrue(state.keys.none { it in setOf("expected", "route", "intent", "answer", "authorize", "addressed") })
            val questions = body.getValue("questions").jsonObject
            assertFalse(questions.toString().contains(state.requiredText("utterance")))
            assertFalse(questions.toString().contains("Original draft"))
            assertFalse(questions.toString().contains("Archive"))
            assertEquals("noul", questions.getValue("addressed").jsonObject.requiredText("type"))
            assertEquals("noul", questions.getValue("authorize").jsonObject.requiredText("type"))
            assertTrue(questions.values.all { it.jsonObject.requiredText("instructions").isNotBlank() })
            val intent = questions.getValue("intent").jsonObject
            assertEquals("choice", intent.requiredText("type"))
            val options = intent.getValue("criteria").jsonObject
            assertTrue(options.keys.containsAll(listOf("instruction", "refinement", "redirection", "aside",
                "other_person", "clark", "dictation", "rule", "no_match")))
            assertFalse("ApprovalAllow" in options)
        }
        val (status, data) = reply(url)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
            .body(data.toResponseBody()).build()
    }.build())

    @Test fun directAsksParallelQuestionsOverOneStateAndUsesTheSelectedProbability() = runBlocking {
        val result = gate { 200 to jev() }.evaluate(input, prefs)
        assertEquals(listOf(direct), sent)
        assertEquals("typesafe", result.provider)
        assertEquals(ConversationIntent.Correct, result.intent)
        assertEquals(0.97, result.confidence!!, 0.0001)
        val body = payloads.single()
        assertEquals(input.utterance, body.getValue("state").jsonObject.requiredText("utterance"))
        assertEquals(setOf("intent", "addressed", "authorize", "place"), body.getValue("questions").jsonObject.keys)
    }

    @Test fun routerWorksAloneAndAfterRateLimiting() = runBlocking {
        val backend = gate { if (it == direct) 429 to "{}" else 200 to jev() }
        assertEquals("openrouter", backend.evaluate(input, prefs.copy(typeSafeApiKey = "")).provider)
        assertEquals("openrouter", backend.evaluate(input, prefs).provider)
        assertEquals(listOf(router, direct, router), sent)
        assertEquals(payloads[1]["questions"], payloads[2]["questions"])
        assertEquals(payloads[1]["state"], payloads[2]["state"])
    }

    @Test fun everyTurnHasTheSameBoundedGoalProgressHistoryAndFocusFields() = runBlocking {
        val ctx = input.conversation!!.copy(goal = "Compare drafts", correction = "Only the headers",
            confirmedResults = listOf("First draft open"), pendingSteps = listOf("Compare titles"))
        val turn = input.copy(conversation = ctx, activeProcess = "reader.exe",
            recentActions = (1..20).map { "turn $it" })
        val backend = gate { 200 to jev() }
        backend.evaluate(turn, prefs)
        backend.evaluate(turn.copy(conversation = ctx.copy(partial = true, stableClause = "Only titles")), prefs)
        backend.evaluate(input.copy(acting = false), prefs)
        val states = payloads.map { it.getValue("state").jsonObject }
        assertEquals(1, states.map { it.keys }.distinct().size)
        for (state in states.take(2)) {
            assertEquals("Compare drafts", state.requiredText("goal"))
            assertEquals("Only the headers", state.requiredText("correction"))
            assertEquals("First draft open", state.getValue("confirmedResults").jsonArray.single().jsonPrimitive.content)
            assertEquals("Compare titles", state.getValue("pendingSteps").jsonArray.single().jsonPrimitive.content)
            assertEquals("reader.exe", state.requiredText("process"))
            assertEquals((15..20).map { "turn $it" }, state.getValue("turns").jsonArray.map { it.jsonPrimitive.content })
        }
        assertTrue(states.last().getValue("confirmedResults").jsonArray.isEmpty())
        assertTrue(states.last().getValue("pendingSteps").jsonArray.isEmpty())
    }

    @Test fun explicitProviderPreferencesSkipUnselectedServices() = runBlocking {
        val backend = gate { if (it == openAi) 200 to luna else 200 to jev() }
        backend.evaluate(input, prefs.copy(conversationProvider = ConversationProvider.OpenRouter))
        backend.evaluate(input, prefs.copy(conversationProvider = ConversationProvider.OpenAi))
        val local = prefs.copy(decisionProvider = DecisionProvider.LocalOnly)
        assertEquals(ConversationIntent.Ignore, backend.evaluate(input, local).intent)
        assertEquals(ConversationIntent.Hold, backend.evaluate(input.copy(utterance = "Wacht"), local).intent)
        assertEquals(ConversationIntent.Cancel, backend.evaluate(input.copy(utterance = "Stop"), local).intent)
        assertEquals(listOf(router, openAi), sent)
    }

    @Test fun everyAttemptIncludingFallbacksIsTimedInTheSameTurnWithoutKeys() = runBlocking {
        val backend = gate { url ->
            when (url) {
                direct -> 429 to "{}"
                router -> 503 to "{}"
                else -> 200 to luna
            }
        }
        val trace = LiveTrace(this, folder.root)
        trace.start(prefs)
        try {
            withContext(trace.span(42)!!.context()) {
                assertEquals("openai-decisions", backend.evaluate(input, prefs).provider)
            }
        } finally {
            trace.stop("test")?.join()
        }
        val log = folder.root.walkTopDown().single { it.name == "events.jsonl" }.readText()
        assertFalse("fixture-" in log)
        val attempts = log.lineSequence().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
            .filter { it.requiredText("event") == "decision.attempt" }.toList()
        assertEquals(listOf("typesafe", "openrouter", "openai-decisions"), attempts.map { it.requiredText("provider") })
        assertEquals(3, attempts.map { it["callId"] }.distinct().size)
        assertTrue(attempts.all { it.getValue("latencyMs").jsonPrimitive.long >= 0 && it.getValue("turn").jsonPrimitive.int == 42 })
        assertEquals(listOf(direct, router, openAi), sent)
        val result = backend.evaluate(input, prefs.copy(openAiApiKey = ""))
        assertEquals("unavailable", result.provider)
        assertFalse(result.forMe)
        assertNull(result.intent)
        assertEquals(listOf(direct, router, openAi, direct, router), sent)
    }

    @Test fun uncertainFinalAsksAnIndependentModelForAddressedActiveAndJustFinishedWork() = runBlocking {
        val ctx = input.conversation!!
        for ((turn, addressed) in listOf(
            input to 0.99,
            input to 0.1,
            input.copy(acting = false) to 0.99,
            input.copy(acting = false, conversation = ctx.copy(goal = "Make an index", recentTask = true)) to 0.2,
        )) {
            val backend = gate {
                if (it == openAi) 200 to judgment("Correct", 0.97)
                else 200 to jev("aside", addressed = addressed, probability = 0.63)
            }
            val result = backend.evaluate(turn, prefs)
            assertEquals(ConversationIntent.Correct, result.intent)
            assertEquals("openai-decisions", result.provider)
            assertEquals(0.63, result.confidence!!, 0.0001)
            assertEquals(0.97, result.secondOpinionConfidence!!, 0.0001)
            assertFalse(result.needsRepeat)
            assertEquals(listOf(direct, openAi), sent.takeLast(2))
        }
        assertEquals(8, sent.size)
    }

    @Test fun uncertainCommandsAndConflictingAddresseeScoresGetASecondOpinionDuringWork() = runBlocking {
        for ((intent, probability, addressed) in listOf(
            Triple("refinement", 0.50, 0.99), Triple("instruction", 0.69, 0.93),
            Triple("dictation", 0.62, 0.98), Triple("refinement", 0.96, 0.48),
        )) {
            val result = gate {
                if (it == openAi) 200 to judgment("Correct", 0.94)
                else 200 to payloads.last().jevReply(intent, addressed = addressed,
                    distribution = mapOf(intent to probability, "aside" to (1.0 - probability)))
            }.evaluate(input, prefs)
            assertEquals(ConversationIntent.Correct, result.intent)
            assertEquals(listOf(direct, openAi), sent.takeLast(2))
        }
        val aside = gate { 200 to jev("other_person", probability = 0.55) }.evaluate(input, prefs)
        assertEquals(ConversationIntent.SideTalk, aside.intent)
        assertFalse(aside.needsRepeat)
        assertEquals(9, sent.size)
    }

    @Test fun anIdleImperativeCanStartEvenWhenTheDesktopChoicesSplitTheVote() = runBlocking {
        val idle = input.copy(acting = false, utterance = "Dudan make a rectangle in the center of this empty canvas")
        val result = gate {
            200 to payloads.last().jevReply("instruction", addressed = 0.70,
                distribution = mapOf("instruction" to 0.40, "refinement" to 0.20, "redirection" to 0.10, "aside" to 0.30))
        }.evaluate(idle, prefs)
        assertEquals(ConversationIntent.Start, result.intent)
        assertEquals(0.40, result.confidence!!, 0.0001)
        assertEquals(listOf(direct), sent)
    }

    @Test fun theTopDesktopChoiceStillDeterminesWhetherToKeepOrFenceTheOldGoal() = runBlocking {
        val turn = input.copy(acting = false, conversation = input.conversation!!.copy(pendingQuestion = "Which part?"))
        for ((winner, expected) in listOf("refinement" to ConversationIntent.Correct,
            "instruction" to ConversationIntent.Replace, "redirection" to ConversationIntent.Replace)) {
            val other = if (winner == "instruction") "refinement" else "instruction"
            val result = gate {
                200 to payloads.last().jevReply(winner, distribution = mapOf(winner to 0.45, other to 0.40, "aside" to 0.15))
            }.evaluate(turn, prefs)
            assertEquals(expected, result.intent)
            assertEquals(ActionRisk.Safe, result.risk)
            assertEquals(ConversationState.Outcome.Acted, result.outcome())
        }
        assertEquals(List(3) { direct }, sent)
    }

    @Test fun aLeadingAsideCanOnlyBeOutweighedOnAnIdleFinalWithoutAnAuthorizationConflict() = runBlocking {
        val local = prefs.copy(openAiApiKey = "")
        val idle = input.copy(acting = false)
        for (winner in listOf("aside", "no_match")) {
            val split = mapOf(winner to 0.28, "instruction" to 0.27, "refinement" to 0.24, "redirection" to 0.21)
            val backend = gate { 200 to payloads.last().jevReply(winner, distribution = split) }
            val acting = backend.evaluate(input, local)
            assertEquals(ConversationIntent.Ignore, acting.intent)
            assertEquals(ConversationState.Outcome.Repeat, acting.outcome())
            assertEquals(ConversationIntent.Start, backend.evaluate(idle, local).intent)
            val partial = idle.copy(conversation = idle.conversation!!.copy(partial = true))
            assertEquals(ConversationIntent.Ignore, backend.evaluate(partial, local).intent)
            assertTrue(backend.evaluate(idle.copy(utterance = "Delete both copies"), local).needsRepeat)
            val conflict = gate { 200 to payloads.last().jevReply(winner, authorized = 1.0, distribution = split) }
            assertTrue(conflict.evaluate(idle, local).needsRepeat)
        }
    }

    @Test fun aSplitRedirectionKeepsOnlyActiveWorkButAClearRedirectionReplacesIt() = runBlocking {
        val backend = gate {
            200 to payloads.last().jevReply("redirection", addressed = 0.8,
                distribution = mapOf("redirection" to 0.45, "refinement" to 0.35, "aside" to 0.20))
        }
        val partial = input.copy(conversation = input.conversation!!.copy(partial = true))
        val interim = backend.evaluate(partial, prefs)
        assertEquals(StableClausePolicy.Effect.Wait, StableClausePolicy.effect(interim, acting = true))
        assertFalse(interim.needsRepeat)
        assertEquals(ConversationIntent.Correct, backend.evaluate(input, prefs).intent)
        val recent = input.copy(acting = false, conversation = input.conversation.copy(recentTask = true))
        assertEquals(ConversationIntent.Start, backend.evaluate(recent, prefs).intent)
        val clear = gate { 200 to jev("redirection", probability = 0.70) }
        assertEquals(ConversationIntent.Replace, clear.evaluate(input, prefs).intent)
        assertEquals(List(4) { direct }, sent)
    }

    @Test fun aSplitDesktopVoteOnlyWithdrawsPendingAuthority() = runBlocking {
        val ctx = input.conversation!!
        val backend = gate {
            200 to payloads.last().jevReply("refinement",
                distribution = mapOf("refinement" to 0.45, "instruction" to 0.40, "aside" to 0.15))
        }
        for (pending in listOf(ctx.copy(pending = true), ctx.copy(pendingSendQuestion = true), ctx.copy(pendingAuthority = true))) {
            val result = backend.evaluate(input.copy(conversation = pending), prefs)
            assertEquals(ConversationIntent.Cancel, result.intent)
            assertEquals(StableClausePolicy.Effect.Withdraw, StableClausePolicy.effect(result, acting = true))
        }
        assertEquals(List(3) { direct }, sent)
    }

    @Test fun unrelatedChoicesCannotContributeToDesktopActionOrBorrowItsProbability() = runBlocking {
        val turn = input.copy(conversation = input.conversation!!.copy(extendedIntents = true, pendingQuestion = "Which part?"))
        val local = prefs.copy(openAiApiKey = "")
        for (excluded in listOf("send", "consequential", "return", "rule", "clark", "both", "pause_assignment", "dictation")) {
            for ((winner, other) in listOf(excluded to "instruction", "instruction" to excluded)) {
                val result = gate {
                    200 to payloads.last().jevReply(winner, authorized = if (winner == "send") 1.0 else 0.0, place = "p0",
                        distribution = mapOf(winner to 0.50, other to 0.40, "aside" to 0.10))
                }.evaluate(turn, local)
                assertTrue("$winner and $other", result.intent in setOf(ConversationIntent.Ignore, ConversationIntent.Clarify))
                assertNull(result.returnGoalId)
                assertNull(result.assignmentId)
                assertNull(result.ruleUtterance)
            }
        }
    }

    @Test fun anIdleRequestWithoutAMissingDetailGetsAnIndependentJudgmentInsteadOfAGenericQuestion() = runBlocking {
        val idle = input.copy(acting = false, conversation = input.conversation!!.copy(extendedIntents = true))
        val result = gate {
            if (it == openAi) 200 to judgment("Start", 0.96)
            else 200 to payloads.last().jevReply("instruction", probability = 0.55, detail = "none")
        }.evaluate(idle, prefs)
        assertEquals(ConversationIntent.Start, result.intent)
        assertEquals(listOf(direct, openAi), sent)
        assertNull(result.missingDetail)
    }

    @Test fun bothProvidersNameTheSameSpecificGapInAnIncompleteRequest() = runBlocking {
        val idle = input.copy(acting = false, conversation = input.conversation!!.copy(extendedIntents = true))
        val backend = gate {
            if (it == openAi) 200 to judgment("ClarifyContent", 0.96)
            else 200 to payloads.last().jevReply("dictation", probability = 0.58, detail = "Content")
        }
        for (provider in listOf(ConversationProvider.Automatic, ConversationProvider.OpenAi)) {
            val result = backend.evaluate(idle, prefs.copy(conversationProvider = provider))
            assertEquals(ConversationIntent.Clarify, result.intent)
            assertEquals(MissingDetail.Content, result.missingDetail)
        }
        assertEquals(listOf(direct, openAi), sent)
    }

    private fun afterClarification(words: String) = input.copy(acting = false, utterance = words,
        conversation = input.conversation!!.copy(extendedIntents = true, sharingScreen = true,
            clarifiedRequest = "Move the selected entries", pendingQuestion = "Where should I put them?"))

    @Test fun aDifferentRequestAfterClarificationUsesNormalRoutingAndAWeakVoteStillEscalates() = runBlocking {
        val turn = afterClarification("Compare the totals instead")
        val result = gate {
            if (it == openAi) 200 to judgment("Replace", 0.95)
            else 200 to payloads.last().jevReply("redirection", probability = 0.56, restatement = 0.03)
        }.evaluate(turn, prefs)
        assertEquals(listOf(direct, openAi), sent)
        assertEquals(ConversationIntent.Replace, result.intent)
        assertFalse(result.resumeFromObservation)
    }

    @Test fun anAsideAfterClarificationCannotUseTheScreenCheckWithoutADesktopPlurality() = runBlocking {
        val turn = afterClarification("That sounded familiar")
        val split = mapOf("aside" to 0.48, "instruction" to 0.24, "refinement" to 0.15, "redirection" to 0.05, "rule" to 0.08)
        val result = gate {
            if (it == openAi) 200 to judgment("Ignore", 0.98)
            else 200 to payloads.last().jevReply("aside", distribution = split, restatement = 0.99)
        }.evaluate(turn, prefs)
        assertEquals(listOf(direct, openAi), sent)
        assertEquals(ConversationIntent.Ignore, result.intent)
        assertFalse(result.forMe)
        assertFalse(result.resumeFromObservation)
    }

    @Test fun neitherAConsequentialRepeatNorAWeakRestatementCanBypassAnIndependentJudgment() = runBlocking {
        for ((words, score) in listOf("Delete the selected entries" to 1.0, "Move the selected entries" to 0.69)) {
            val result = gate {
                if (it == openAi) 200 to judgment("SendMessage", 1.0)
                else 200 to payloads.last().jevReply("instruction", probability = 0.56, restatement = score)
            }.evaluate(afterClarification(words), prefs)
            assertEquals(listOf(direct, openAi), sent.takeLast(2))
            assertEquals(ConversationIntent.Ignore, result.intent)
            assertTrue(result.needsRepeat)
            assertFalse(result.resumeFromObservation)
        }
    }

    @Test fun restatementRequiresASafeIdleFinalWithAnOpenQuestion() = runBlocking {
        val turn = afterClarification("Please move those rows")
        val ctx = turn.conversation!!
        for (ineligible in listOf(turn.copy(acting = true), turn.copy(conversation = ctx.copy(partial = true)),
            turn.copy(conversation = ctx.copy(pending = true)), turn.copy(conversation = ctx.copy(pendingAuthority = true)),
            turn.copy(conversation = ctx.copy(pendingSendQuestion = true)), turn.copy(conversation = ctx.copy(sharingScreen = false)),
            turn.copy(conversation = ctx.copy(pendingQuestion = "")))) {
            val result = gate {
                assertFalse("restatement" in payloads.last().getValue("questions").jsonObject)
                200 to payloads.last().jevReply("instruction", probability = 0.56, restatement = 1.0)
            }.evaluate(ineligible, prefs.copy(openAiApiKey = ""))
            assertFalse(result.resumeFromObservation)
        }
    }

    @Test fun aClearAsideUnaddressedIdleSpeechAndPartialSpeechDoNotEscalate() = runBlocking {
        val partial = input.copy(conversation = input.conversation!!.copy(partial = true))
        for ((turn, p) in listOf(input to 0.98, input to 0.70, input.copy(acting = false) to 0.63, partial to 0.63)) {
            val result = gate { 200 to jev("aside", addressed = 0.01, probability = p) }.evaluate(turn, prefs)
            assertTrue(result.isAside)
            assertFalse(result.needsRepeat)
        }
        assertEquals(List(4) { direct }, sent)
    }

    @Test fun aNearlySpentTurnDoesNotStartAnotherRequest() = runBlocking {
        val backend = gate { 200 to jev("refinement", probability = 0.63) }
        val ctx = input.conversation!!.copy(decisionDeadlineNanos = System.nanoTime() + 140_000_000L)
        val result = backend.evaluate(input.copy(conversation = ctx), prefs)
        assertTrue(result.needsRepeat)
        assertEquals(listOf(direct), sent)
    }

    @Test fun expiryDuringARequestCannotLeakTheQuestionToAnotherProviderOrReviveASend() = runBlocking {
        for (retry in listOf(false, true)) {
            var open = true
            val ctx = input.conversation!!.copy(pendingQuestion = "Which address?", pendingSendQuestion = true,
                extendedIntents = true, questionCurrent = { open })
            val result = gate {
                open = false
                if (retry) 503 to "{}" else 200 to jev("send", authorized = 1.0)
            }.evaluate(input.copy(conversation = ctx), prefs)
            assertEquals(ConversationIntent.Ignore, result.intent)
            assertTrue(result.needsRepeat)
            assertFalse(result.forMe)
        }
        assertEquals(listOf(direct, direct), sent)
    }

    @Test fun aConfidentChangeOfRecipientCanOnlyWithdrawThePreviousTarget() = runBlocking {
        val turn = input.copy(conversation = input.conversation!!.copy(pending = true))
        val result = gate {
            if (it == openAi) 200 to judgment("Retarget", 0.98)
            else 200 to jev("no_match", probability = 0.59)
        }.evaluate(turn, prefs)
        assertEquals(ConversationIntent.Cancel, result.intent)
        assertEquals(listOf(direct, openAi), sent)
    }

    @Test fun weakInvalidMissingAndAuthorityGrantingSecondOpinionsCanOnlyAskForRepetition() = runBlocking {
        val turn = input.copy(conversation = input.conversation!!.copy(extendedIntents = true))
        for (reply in listOf(200 to judgment("Cancel", 0.49), 200 to judgment("Correct", 0.63),
            200 to judgment("SendMessage", 1.0), 200 to judgment("Consequential", 1.0),
            200 to judgment("Return0", 1.0), 200 to judgment("Rule", 1.0), 200 to luna, 200 to "{}", 503 to "{}")) {
            val result = gate {
                if (it == openAi) reply else 200 to jev("no_match", probability = 0.50)
            }.evaluate(turn, prefs)
            assertEquals(ConversationIntent.Ignore, result.intent)
            assertFalse(result.forMe)
            assertTrue(result.needsRepeat)
            assertNull(result.assignmentId)
            assertNull(result.returnGoalId)
            assertEquals(0.50, result.confidence!!, 0.0001)
            assertEquals(ActionRisk.Safe, result.risk)
            assertEquals(listOf(direct, openAi), sent.takeLast(2))
        }
        val missing = gate { 200 to jev("no_match", probability = 0.59) }
            .evaluate(turn, prefs.copy(openAiApiKey = ""))
        assertTrue(missing.needsRepeat)
        assertEquals(direct, sent.last())
    }

    @Test fun uncertainRefinementsKeepWorkRunningUntilAConfidentCorrectionAndTraceEveryFinal() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val trace = LiveTrace(this, folder.root)
        val memory = LiveMemory()
        val budget = LiveTokenBudget()
        val jobs = mutableListOf<String>()
        var releases = 0
        val helper = FakeLiveHelper().apply { start() }
        val backend = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
            sent += request.url.toString()
            payloads += body
            val reply = when (sent.size) {
                1 -> body.jevReply("instruction")
                2 -> body.jevReply("other_person", addressed = 0.02)
                3, 5, 7 -> body.jevReply("aside", probability = 0.63)
                4 -> judgment("Cancel", 0.55)
                6 -> {
                    val end = System.nanoTime() + 3_000_000_000L
                    while (!chain.call().isCanceled() && System.nanoTime() < end) Thread.sleep(5)
                    throw java.io.IOException("No reply")
                }
                else -> judgment("Correct", 0.96)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(reply.toResponseBody()).build()
        }.build())
        val session = LiveConversation(scope, helper, memory,
            factory = { _, callback -> object : RealtimeSpeech {
                override fun start() = callback(SpeechEvent.Ready)
                override fun close() {}
            } },
            gate = backend, debugTrace = trace, budget = budget, approvals = LiveApprovals(), acting = { jobs.isNotEmpty() },
            release = { releases++ }, execute = { goal, _ -> jobs += goal }, answer = { _, _ -> "" })
        suspend fun speak(number: Long, text: String, expected: ConversationState.Outcome) {
            session.speech(text, true, "turn$number")
            val settled = withTimeout(3_000) { session.state.first { it.feedback?.turn == number } }
            assertEquals(expected, settled.feedback!!.outcome)
        }
        trace.start(prefs)
        try {
            session.start(prefs.copy(enabled = true), shareImmediately = true)
            withTimeout(2_000) { session.state.first { it.sharing } }
            speak(1, "Compare these samples", ConversationState.Outcome.Acted)
            val task = memory.task
            session.goals.confirm("First pair visible")
            session.goals.propose("Inspect the next pair")
            speak(2, "Sam, will you bring the keys?", ConversationState.Outcome.Aside)
            assertEquals("", session.state.value.reply)
            speak(3, "The upper pair instead", ConversationState.Outcome.Repeat)
            val start = System.nanoTime()
            speak(4, "A little further up", ConversationState.Outcome.Repeat)
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            println("Stalled second judgment to repeat prompt: $elapsed ms")
            assertTrue("Exceeded the one-second cap: $elapsed", elapsed <= 1_000)
            assertEquals(0, releases)
            assertSame(task, memory.task)
            assertFalse(task.sendingMessage)
            assertTrue(task.openQuestion.isBlank())
            assertEquals(listOf("Compare these samples"), jobs)
            val state = payloads[2].getValue("state").jsonObject
            assertEquals(jobs.single(), state.requiredText("goal"))
            assertTrue("First pair visible" in state.getValue("confirmedResults").toString())
            assertTrue("Inspect the next pair" in state.getValue("pendingSteps").toString())
            speak(5, "Use only those at the top", ConversationState.Outcome.Acted)
            assertEquals(2, jobs.size)
            assertTrue("Compare these samples" in jobs.last() && "Use only those at the top" in jobs.last())
            assertEquals(listOf(direct, direct, direct, openAi, direct, openAi, direct, openAi), sent)
            assertEquals(3, budget.snapshot().decisionCalls)
        } finally {
            session.stop()
            scope.cancel()
            trace.stop("test")?.join()
        }
        val events = folder.root.walkTopDown().single { it.name == "events.jsonl" }.readLines()
            .map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(3, events.count { it.requiredText("event") == "decision.escalated" })
        val calls = events.filter { it.requiredText("event") == "usage.decision" }
        assertEquals(3, calls.size)
        val routes = events.filter { it.requiredText("event") == "route.decision" }.takeLast(3)
        assertTrue(routes[1].getValue("latencyMs").jsonPrimitive.long >= calls[1].getValue("latencyMs").jsonPrimitive.long)
        assertEquals(List(3) { 0.63 }, routes.map { it.getValue("confidence").jsonPrimitive.double })
        assertEquals(listOf(0.55, null, 0.96), routes.map { it["secondOpinionConfidence"]?.jsonPrimitive?.doubleOrNull })
        assertEquals(listOf("Cancel", null, "Correct"), routes.map { it["secondOpinionIntent"]?.jsonPrimitive?.contentOrNull })
        assertEquals(listOf("Acted", "Aside", "Repeat", "Repeat", "Acted"),
            events.filter { it.requiredText("event") == "decision.ack" }.map { it.requiredText("outcome") })
        assertEquals(listOf("Direct", "SideTalk", "Uncertain", "Uncertain", "SecondOpinion"),
            events.filter { it.requiredText("event") == "route.reason" }.map { it.requiredText("reason") })
    }

    @Test fun missingKeysAndInventedChoicesNeverDispatchAnything() = runBlocking {
        val backend = gate { 200 to jev("Return92") }
        assertNull(backend.evaluate(input, LivePrefs()).intent)
        assertTrue(sent.isEmpty())
        assertNull(backend.evaluate(input, LivePrefs(typeSafeApiKey = "fixture-direct")).intent)
        assertEquals(listOf(direct), sent)
    }

    @Test fun malformedQuestionsAndProbabilitiesFailClosed() = runBlocking {
        val mutations = listOf<(String) -> String>(
            { it.replace("\"intent\"", "\"invented\"") },
            { it.replace("\"refinement\"", "\"ApprovalAllow\"") },
            { it.replace("\"type\":\"noul\"", "\"type\":\"choice\"") },
            { it.replace("\"noul\":0.99", "\"noul\":\"0.99\"") },
            { it.replace("\"noul\":0.0", "\"noul\":1.01") },
            { it.replace("\"confidence\":0.91", "\"confidence\":null") },
            { it.replace("\"probabilities\"", "\"missing\"") },
            { it.replace("\"refinement\":0.97", "\"refinement\":-1") },
            { it.replace("\"authorize\"", "\"missing\"") },
        )
        for (mutate in mutations) {
            val result = gate { 200 to mutate(jev()) }.evaluate(input, prefs)
            assertNull(result.intent)
            assertFalse(result.forMe)
        }
        assertEquals(List(mutations.size) { direct }, sent)
    }

    @Test fun recoveredAuthorizationAtTheThresholdCannotBeReclassifiedAsRoutineWork() = runBlocking {
        val recovered = input.copy(conversation = input.conversation!!.copy(recovered = true))
        val backend = gate {
            if (it == openAi) 200 to judgment("Correct", 0.97)
            else 200 to jev("instruction", addressed = 0.2, authorized = JevQuestions.MIN_AUTHORIZATION)
        }
        val result = backend.evaluate(recovered, prefs)
        assertEquals(ConversationIntent.Ignore, result.intent)
        assertTrue(result.needsRepeat)
        assertTrue(result.authorizationDetected)
        assertEquals(listOf(direct), sent)
        val ordinary = gate { 200 to jev("instruction", authorized = JevQuestions.MIN_AUTHORIZATION - 0.01) }
        assertFalse(ordinary.evaluate(recovered, prefs).authorizationDetected)
    }

    @Test fun recoveredAuthorizationCannotBecomeDictationContent() = runBlocking {
        val ctx = input.conversation!!.copy(recovered = true, previousWasDictation = true, extendedIntents = true)
        val result = gate {
            200 to payloads.last().jevReply("instruction", authorized = JevQuestions.MIN_AUTHORIZATION, dictationTurn = "content")
        }.evaluate(input.copy(conversation = ctx), prefs)
        assertTrue(result.authorizationDetected)
        assertTrue(result.needsRepeat)
        assertEquals(ConversationIntent.Ignore, result.intent)
        assertEquals(listOf(direct), sent)
    }

    @Test fun sendNeedsBothPredicatesAndACompleteTurnWithoutPendingApproval() = runBlocking {
        val ctx = input.conversation!!.copy(extendedIntents = true)
        val complete = input.copy(utterance = "Bezorg mijn bericht nu bij Mira.", conversation = ctx)
        val partial = complete.copy(conversation = ctx.copy(partial = true, stableClause = "Bezorg mijn bericht"))
        val approve = gate { 200 to jev("send", authorized = 0.99) }
        assertEquals(ConversationIntent.Ignore, approve.evaluate(partial, prefs).intent)
        assertEquals("Bezorg mijn bericht", payloads.single().getValue("state").jsonObject.requiredText("stableClause"))
        assertEquals(ConversationIntent.Cancel, approve.evaluate(complete.copy(conversation = ctx.copy(pending = true)), prefs).intent)
        assertEquals(ConversationIntent.SendMessage, approve.evaluate(complete, prefs).intent)
        assertEquals(ConversationIntent.Ignore, gate { 200 to jev("send", authorized = 0.94) }.evaluate(complete, prefs).intent)
        val ambiguous = gate {
            if (it == openAi) 200 to judgment("SendMessage", 1.0)
            else 200 to jev("send", addressed = 0.4, authorized = 1.0)
        }.evaluate(complete, prefs)
        assertFalse(ambiguous.forMe)
        assertTrue(ambiguous.needsRepeat)
        assertEquals(ConversationIntent.Replace, gate { 200 to jev("instruction", authorized = 0.9) }.evaluate(complete, prefs).intent)
        assertEquals(List(5) { direct } + listOf(openAi, direct), sent)
    }

    @Test fun weakRefinementsLeaveWorkAndPendingQuestionsAloneAndOnlyClarifyWhenIdle() = runBlocking {
        val weak = gate { if (it == openAi) 200 to judgment("Correct", 0.53)
            else 200 to payloads.last().jevReply("refinement", probability = 0.6, detail = "Target") }
        val ctx = input.conversation!!
        val clause = input.copy(conversation = ctx.copy(partial = true, stableClause = input.utterance))
        for (turn in listOf(input, clause, clause.copy(acting = false),
            input.copy(acting = false, conversation = ctx.copy(pendingQuestion = "Which row?")))) {
            val decision = weak.evaluate(turn, prefs)
            assertEquals(ConversationIntent.Ignore, decision.intent)
            assertEquals(!turn.conversation!!.partial, decision.needsRepeat)
            assertEquals(StableClausePolicy.Effect.Wait, StableClausePolicy.effect(decision, turn.acting))
        }
        assertEquals(ConversationIntent.Clarify, weak.evaluate(input.copy(acting = false), prefs).intent)
        for (pending in listOf(ctx.copy(pending = true), ctx.copy(pendingSendQuestion = true), ctx.copy(pendingAuthority = true))) {
            assertEquals(ConversationIntent.Cancel, weak.evaluate(input.copy(conversation = pending), prefs).intent)
        }
        for (p in listOf(0.31, 0.6, 0.94)) {
            val routine = gate { 200 to jev("refinement", authorized = p) }.evaluate(input, prefs)
            assertEquals(ConversationIntent.Correct, routine.intent)
            assertEquals(ActionRisk.Safe, routine.risk)
        }
    }

    @Test fun confirmedContinuationCannotSwallowAClearAsideOrNewInstruction() = runBlocking {
        val ctx = input.conversation!!.copy(previousRequest = "Sort these drawings")
        for (intent in listOf("aside", "instruction", "redirection")) {
            val result = gate { 200 to payloads.last().jevReply(intent, continuation = 0.72) }
                .evaluate(input.copy(utterance = "That seems fine.", conversation = ctx), prefs.copy(openAiApiKey = ""))
            assertEquals(ConversationIntent.Ignore, result.intent)
            assertTrue(result.needsRepeat)
            assertFalse(result.continuesRequest)
        }
    }

    @Test fun onlyAnAffirmativeResumeJudgmentCanContinueAPausedTask() = runBlocking {
        val ctx = input.conversation!!.copy(awaitingResume = true, previousWasDictation = true)
        for ((question, replies) in listOf(
            "Should I stop this task?" to listOf("Yes.", "No.", "Please continue."),
            "Zal ik deze taak stoppen?" to listOf("Ja, graag.", "Nee.", "Ga verder."),
        )) {
            for ((words, p) in replies.zip(listOf(0.03, 0.70, 0.98))) {
                val turn = input.copy(acting = false, utterance = words, conversation = ctx.copy(pendingQuestion = question))
                val answer = gate { 200 to payloads.last().jevReply("refinement", resume = p) }.evaluate(turn, prefs)
                assertEquals(if (p >= 0.70) ConversationIntent.Correct else ConversationIntent.Cancel, answer.intent)
                val questions = payloads.last().getValue("questions").jsonObject
                assertEquals("noul", questions.getValue("resume").jsonObject.requiredText("type"))
                assertFalse("dictationTurn" in questions)
            }
        }
    }

    @Test fun anOpenStopQuestionStillAllowsIndependentRequestsAtBothProviders() = runBlocking {
        val ctx = input.conversation!!.copy(awaitingResume = true, pendingQuestion = "Should I stop?",
            assignments = listOf("archive" to "Check the index"))
        for ((words, intent, route) in listOf(
            Triple("Clark, check the labels.", "clark", "Assign"),
            Triple("Clark, check the index again.", "clark", "FollowUp0"),
            Triple("Show the newest diagram.", "instruction", "Replace"),
            Triple("How many rows are visible?", "question", "Question"),
            Triple("Mira, do you have time?", "other_person", "SideTalk"),
        )) {
            val turn = input.copy(acting = false, utterance = words, conversation = ctx)
            val expected = if (route == "FollowUp0") ConversationIntent.FollowUp else ConversationIntent.valueOf(route)
            val jev = gate { 200 to payloads.last().jevReply(intent, assignment = if (route == "FollowUp0") "a0" else "new") }
            assertEquals(words, expected, jev.evaluate(turn, prefs).intent)
            assertEquals(words, expected, gate { 200 to judgment(route, 0.96) }
                .evaluate(turn, prefs.copy(conversationProvider = ConversationProvider.OpenAi)).intent)
        }
    }

    @Test fun aWeakOpenAiResumeKeepsTheTaskPaused() = runBlocking {
        val turn = input.copy(acting = false, utterance = "Please continue.",
            conversation = input.conversation!!.copy(awaitingResume = true, pendingQuestion = "Should I stop?"))
        val provider = prefs.copy(conversationProvider = ConversationProvider.OpenAi)
        for (weak in listOf(luna, judgment("Correct", 0.48))) {
            assertEquals(ConversationIntent.Hold, gate { 200 to weak }.evaluate(turn, provider).intent)
        }
        assertEquals(ConversationIntent.Correct, gate { 200 to judgment("Correct", 0.97) }.evaluate(turn, provider).intent)
    }

    @Test fun anOpenAiWithdrawalNeedsAChoiceProbabilityToDiscardWork() = runBlocking {
        val onlyOpenAi = prefs.copy(conversationProvider = ConversationProvider.OpenAi)
        val missing = """{"answers":[{"name":"route","type":"choice","choice":"Cancel","confidence":0.99}]}"""
        assertEquals(ConversationIntent.Hold, gate { 200 to missing }.evaluate(input, onlyOpenAi).intent)
        assertEquals(ConversationIntent.Cancel, gate { 200 to judgment("Cancel", 0.87) }.evaluate(input, onlyOpenAi).intent)
    }

    @Test fun anUncertainWithdrawalOnlyHoldsInputWhileAClearStopCancels() = runBlocking {
        for (partial in listOf(false, true)) {
            val turn = input.copy(utterance = "Keep that position.", conversation = input.conversation!!.copy(partial = partial))
            for (p in listOf(0.6, 0.70)) {
                val result = gate { 200 to jev("withdraw", addressed = 0.05, probability = p) }.evaluate(turn, prefs)
                val hold = p < JevQuestions.MIN_INTENT
                assertEquals(if (hold) ConversationIntent.Hold else ConversationIntent.Cancel, result.intent)
                assertEquals(if (hold) StableClausePolicy.Effect.Hold else StableClausePolicy.Effect.Withdraw,
                    StableClausePolicy.effect(result, true))
            }
        }
    }

    @Test fun aNameInRequestedTextDoesNotExcludeDictationAtEitherProvider() = runBlocking {
        val ctx = input.conversation!!.copy(pendingQuestion = "What text?", pendingDetail = MissingDetail.Content,
            goal = "Write a note", extendedIntents = true)
        val words = input.copy(acting = false, utterance = "Clark, send the samples to the lab.", conversation = ctx)
        val result = gate { 200 to payloads.last().jevReply("aside", addressed = 0.09, probability = 0.55, dictationTurn = "content") }
            .evaluate(words, prefs)
        assertEquals(ConversationIntent.Dictate, result.intent)
        assertEquals(DictationMode.RequestedText, result.dictationMode)
        assertEquals(ActionRisk.Safe, result.risk)
        assertNull(result.clarkPart)
        assertEquals(listOf(direct), sent)
        val fallback = gate { url -> if (url == openAi) 200 to judgment("Dictate", 0.94) else 503 to "{}" }
        for (context in listOf(ctx, ctx.copy(pendingQuestion = "", pendingDetail = null, previousWasDictation = true,
                dictationField = "editable document"))) {
            assertEquals(ConversationIntent.Dictate, fallback.evaluate(words.copy(conversation = context), prefs).intent)
            val payload = payloads.last()
            val options = payload.getValue("questions").jsonArray.single().jsonObject.getValue("choices").jsonArray
            assertTrue(options.any { it.jsonObject.requiredText("value") == "Dictate" })
            assertTrue(payload.requiredText("input").contains(if (context.awaitingText) "asked for text" else "editable document"))
        }
    }

    @Test fun unrelatedAnswersToAContentQuestionAreNeverTyped() = runBlocking {
        val ctx = input.conversation!!.copy(pendingQuestion = "What text?", pendingDetail = MissingDetail.Content,
            goal = "Write a note", extendedIntents = true)
        val question = input.copy(acting = false, utterance = "What was that number again?", conversation = ctx)
        val request = question.copy(utterance = "Clark, check the sample log first.")
        val backend = gate { 200 to payloads.last().jevReply(if (sent.size == 1) "question" else "clark", dictationTurn = "other") }
        assertEquals(ConversationIntent.Question, backend.evaluate(question, prefs).intent)
        assertEquals(ConversationIntent.Assign, backend.evaluate(request, prefs).intent)
        val weak = gate { 200 to payloads.last().jevReply("question", dictationTurn = "content", dictationProbability = 0.56) }
            .evaluate(question, prefs.copy(openAiApiKey = ""))
        assertEquals(ConversationIntent.Ignore, weak.intent)
        assertTrue(weak.needsRepeat)
        val recovered = gate { 200 to payloads.last().jevReply("dictation", authorized = 0.99, dictationTurn = "content") }
            .evaluate(question.copy(conversation = ctx.copy(recovered = true)), prefs)
        assertTrue(recovered.authorizationDetected)
        assertEquals(ConversationIntent.Ignore, recovered.intent)
    }

    @Test fun aSplitVoteForUnrelatedSpeechCannotBecomeRequestedText() = runBlocking {
        val turn = input.copy(acting = false, utterance = "Maybe later.",
            conversation = input.conversation!!.copy(pendingQuestion = "What text?", pendingDetail = MissingDetail.Content))
        for (kind in listOf("other", "instruction", "aside", "content")) {
            val result = gate { 200 to payloads.last().jevReply("refinement", probability = 0.46,
                dictationTurn = kind, dictationProbability = 0.48) }.evaluate(turn, prefs.copy(openAiApiKey = ""))
            assertEquals(kind, ConversationIntent.Ignore, result.intent)
            assertTrue(kind, result.needsRepeat)
        }
    }

    @Test fun anUncertainAnswerToARequestForTextNeedsIndependentConfirmation() = runBlocking {
        val turn = input.copy(acting = false, utterance = "The gate is green.",
            conversation = input.conversation!!.copy(pendingQuestion = "What text?", pendingDetail = MissingDetail.Content))
        for ((intent, probability) in listOf("refinement" to 0.96, "dictation" to 0.48)) {
            val result = gate { url ->
                if (url == openAi) 200 to judgment("Dictate", 0.97)
                else 200 to payloads.last().jevReply(intent, probability = probability,
                    dictationTurn = "content", dictationProbability = 0.51)
            }.evaluate(turn, prefs)
            assertEquals(listOf(direct, openAi), sent.takeLast(2))
            assertEquals(RouteReason.SecondOpinion, result.reason)
            assertEquals(ConversationIntent.Dictate, result.intent)
            assertEquals(DictationMode.RequestedText, result.dictationMode)
        }
    }

    @Test fun dictationDistinguishesARealAssignmentAndOtherSpeechFromTheWordsBeingComposed() = runBlocking {
        val ctx = input.conversation!!.copy(previousWasDictation = true, extendedIntents = true, goal = "Compose a note")
        val named = input.copy(utterance = "Clark, investigate the missing measurements.", conversation = ctx)
        val assignment = gate { 200 to payloads.last().jevReply("clark", dictationTurn = "instruction") }.evaluate(named, prefs)
        assertEquals(ConversationIntent.Assign, assignment.intent)
        assertEquals(named.utterance, assignment.clarkPart)
        val literal = gate { 200 to payloads.last().jevReply("clark", dictationTurn = "content") }.evaluate(named, prefs)
        assertEquals(ConversationIntent.Dictate, literal.intent)
        assertNull(literal.clarkPart)
        val untyped = ctx.copy(previousWasDictation = false, pendingQuestion = "What goes in the note?")
        val supplied = gate { 200 to payloads.last().jevReply("aside", addressed = 0.19, dictationTurn = "content") }
            .evaluate(named.copy(conversation = untyped), prefs)
        assertEquals(DictationMode.RequestedText, supplied.dictationMode)
        val line = gate { 200 to payloads.last().jevReply("refinement", dictationTurn = "line") }
            .evaluate(input.copy(utterance = "Begin a fresh line.", conversation = ctx), prefs)
        assertEquals(DictationMode.Line, line.dictationMode)
        for ((relation, expected) in mapOf("aside" to ConversationIntent.Ignore, "other_person" to ConversationIntent.SideTalk,
            "withdraw" to ConversationIntent.Cancel)) {
            val response = gate { 200 to payloads.last().jevReply(relation, dictationTurn = relation) }
                .evaluate(input.copy(conversation = ctx), prefs)
            assertEquals(expected, response.intent)
            assertNull(response.dictationMode)
        }
    }

    @Test fun uncertainDictatedWordsCanGetASecondOpinionEvenWhenTheySeemToAddressClark() = runBlocking {
        val ctx = input.conversation!!.copy(previousWasDictation = true, extendedIntents = true, goal = "Compose a note")
        val named = input.copy(utterance = "Clark, bring the blue folder.", conversation = ctx)
        val result = gate { url ->
            if (url == openAi) 200 to judgment("Dictate", 0.94)
            else 200 to payloads.last().jevReply("aside", addressed = 0.13, dictationTurn = "content", dictationProbability = 0.60)
        }.evaluate(named, prefs)
        assertEquals(listOf(direct, openAi), sent)
        assertEquals(ConversationIntent.Dictate, result.intent)
        assertEquals(RouteReason.SecondOpinion, result.reason)
        assertNull(result.clarkPart)
    }

    @Test fun stoppingAClarkAssignmentCannotWithdrawLocalWork() = runBlocking {
        for (partial in listOf(true, false)) {
            val turn = input.copy(utterance = "Clark, stop working on the fix",
                conversation = input.conversation!!.copy(partial = partial, extendedIntents = true))
            val result = gate { 200 to jev("withdraw") }.evaluate(turn, prefs)
            assertEquals(ConversationIntent.Ignore, result.intent)
            assertEquals(StableClausePolicy.Effect.Wait, StableClausePolicy.effect(result, acting = true))
        }
    }

    @Test fun anUncertainClarkAddressAsksOnceOnFinalAndCannotDelegateDictation() = runBlocking {
        val ctx = input.conversation!!.copy(assignments = listOf("private-one" to "Reservoir"), extendedIntents = true)
        for (choice in listOf("clark", "pause_assignment", "both")) {
            val words = "Clark, check the levels." + if (choice == "both") " Meanwhile, zoom in." else ""
            val named = input.copy(utterance = words, conversation = ctx)
            val weak = gate { 200 to jev(choice, addressed = 0.36, probability = 0.62, assignment = "a0") }
            val result = weak.evaluate(named, prefs)
            assertEquals(ConversationIntent.Clarify, result.intent)
            assertTrue(result.clarifyClark)
            assertNull(result.assignmentId)
            assertNull(result.clarkPart)
            assertNull(result.desktopPart)
            assertEquals(ConversationIntent.Ignore, weak.evaluate(named.copy(conversation = ctx.copy(partial = true)), prefs).intent)
        }
        val words = input.copy(utterance = "Write the words Clark came early.")
        assertEquals(ConversationIntent.Dictate, gate { 200 to jev("dictation") }.evaluate(words, prefs).intent)
        val indirect = input.copy(utterance = "Could he also check the levels?")
        assertTrue(gate { 200 to jev("clark", probability = 0.62) }.evaluate(indirect, prefs).clarifyClark)
    }

    @Test fun anUnclearRecipientCorrectionWithdrawsAuthorityEvenDuringPartialSpeech() = runBlocking {
        val ctx = input.conversation!!.copy(pending = true, partial = true, stableClause = "To somebody else")
        val turn = input.copy(utterance = "To somebody else please", conversation = ctx)
        for ((p, addressed) in listOf(0.55 to 0.9, 0.99 to 0.5, 0.99 to 0.95)) {
            val decision = gate { 200 to jev("retarget", addressed, authorized = 0.99, probability = p) }.evaluate(turn, prefs)
            assertEquals(StableClausePolicy.Effect.Withdraw, StableClausePolicy.effect(decision, acting = true))
        }
        val aside = gate { 200 to jev("aside", addressed = 0.5) }.evaluate(turn, prefs)
        assertEquals(StableClausePolicy.Effect.Wait, StableClausePolicy.effect(aside, acting = true))
    }

    @Test fun choicesResolveOnlyUniqueOfferedPlacesAndAssignments() = runBlocking {
        val back = gate { 200 to jev("return", place = "p0") }.evaluate(input, prefs)
        assertEquals(18L, back.returnGoalId)
        val named = input.copy(utterance = "Clark, neem het meetrapport ook mee.", conversation = input.conversation!!.copy(
            assignments = listOf("private-one" to "Reservoir", "private-two" to "Meetrapport"), extendedIntents = true))
        val follow = gate { 200 to jev("clark", addressed = 0.0, assignment = "a1") }.evaluate(named, prefs)
        assertEquals(ConversationIntent.FollowUp, follow.intent)
        assertEquals("private-two", follow.assignmentId)
        assertFalse("private-two" in payloads.last().toString())
        assertFalse("Meetrapport" in payloads.last().getValue("questions").toString())
        assertTrue("Meetrapport" in payloads.last().getValue("state").toString())
        val pause = gate { 200 to jev("pause_assignment", addressed = 0.0, assignment = "a0") }.evaluate(named, prefs)
        assertEquals("private-one", pause.assignmentId)
        assertTrue(pause.pauseAssignment)
        val weak = gate { 200 to jev("clark", assignment = "a1", assignmentProbability = 0.6) }.evaluate(named, prefs)
        assertEquals(ConversationIntent.Clarify, weak.intent)
        assertTrue(weak.clarifyClark)
        assertNull(weak.assignmentId)
        assertFalse(gate { 200 to jev("clark", assignment = "none") }.evaluate(named, prefs).forMe)
        assertFalse(gate { 200 to jev("clark") }.evaluate(input, prefs).forMe)
    }

    @Test fun aSeparateDesktopClauseNeedsItsOwnAddresseeAndKeepsTheOriginalSpans() = runBlocking {
        val ctx = input.conversation!!.copy(assignments = listOf("private-one" to "Reservoir"), extendedIntents = true)
        val named = input.copy(utterance = "Clark, compare the readings.", conversation = ctx)
        val job = gate { 200 to jev("clark", addressed = 0.02, assignment = "new") }.evaluate(named, prefs)
        assertEquals(ConversationIntent.Assign, job.intent)
        assertNull(job.assignmentId)
        val split = named.copy(utterance = "Clark, compare the readings. Meanwhile, zoom in on the scale.")
        val rejected = gate { 200 to jev("both", addressed = 0.12, assignment = "a0") }.evaluate(split, prefs)
        assertFalse(rejected.forMe)
        val result = gate { 200 to jev("both", assignment = "a0") }.evaluate(split, prefs)
        assertEquals(ConversationIntent.Both, result.intent)
        assertEquals("private-one", result.assignmentId)
        assertEquals("Clark, compare the readings", result.clarkPart)
        assertEquals("zoom in on the scale.", result.desktopPart)
    }

    @Test fun differentLanguagesAndStableClausesUseTheSameUnlabelledQuestions() = runBlocking {
        val cases = listOf(
            Triple("Keep the thin border but round off its corners.", "refinement", ConversationIntent.Correct),
            Triple("Die kaart kan weg, laat het getijdenboek zien.", "redirection", ConversationIntent.Replace),
            Triple("Ja hoor, looks good zo.", "aside", ConversationIntent.Ignore),
            Triple("Ada, pak jij even de fietssleutel?", "other_person", ConversationIntent.SideTalk),
            Triple("Schrijf letterlijk Clark will join later.", "dictation", ConversationIntent.Dictate),
            Triple("Voor deze sessie mag iedere ster de kantlijn zwart maken.", "rule", ConversationIntent.Rule),
            Triple("Toch voor Nuri, keep the wording.", "retarget", ConversationIntent.Retarget),
            Triple("Uhm, misschien iets met dat...", "no_match", ConversationIntent.Ignore),
        )
        val ctx = input.conversation!!.copy(extendedIntents = true, previousGoals = emptyList())
        for ((words, choice, expected) in cases) {
            val turn = input.copy(utterance = words, conversation = ctx)
            val backend = gate { 200 to jev(choice) }
            assertEquals(expected, backend.evaluate(turn, prefs).intent)
            val clause = turn.copy(conversation = ctx.copy(partial = true, stableClause = words))
            val provisional = backend.evaluate(clause, prefs)
            assertEquals(if (choice in setOf("dictation", "rule")) ConversationIntent.Ignore else expected, provisional.intent)
        }
        assertEquals(1, payloads.map { it["questions"] }.distinct().size)
        assertEquals(cases.size * 2, sent.size)
    }
}
