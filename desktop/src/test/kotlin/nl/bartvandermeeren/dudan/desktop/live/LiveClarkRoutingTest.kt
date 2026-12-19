package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class LiveClarkRoutingTest {
    private val context = ConversationContext("", partial = false, pending = false, extendedIntents = true)
    private val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
    private val gate = DecisionGate(OkHttpClient.Builder().addInterceptor {
        error("A clear Clark request should not need a routing call")
    }.build())

    @Test fun directRequestsWorkWithoutASeparateDecisionService() = runBlocking {
        for (text in listOf(
            "Hey Clark, can you investigate that deployment failure?",
            "Clark wat staat er vandaag in mijn agenda?",
            "Hé, Clark! Kun je dit uitzoeken?",
            "Kan je aan Clark vragen of de build klaar is?",
            "Dudan, vraag Clark om het verslag samen te vatten.",
            "Hey Dudan, ask Clark to investigate Dudan crashes.",
            "Laat Clark uitzoeken waarom de build faalt",
            "Klark, investigate",
        )) {
            val result = gate.evaluate(DecisionInput(text, conversation = context), prefs)
            assertEquals(text, ConversationIntent.Assign, result.intent)
            assertEquals(text, result.clarkPart)
            assertNull(result.desktopPart)
        }
    }

    @Test fun outagePreservesClearTextRequestsWithoutSendingScreenshotsOrStartingLocalWork() = runBlocking {
        val offline = DecisionGate(OkHttpClient.Builder().addInterceptor { throw java.io.IOException() }.build())
        val ctx = context.copy(screenSharing = true)
        val question = offline.evaluate(DecisionInput("Clark, check the build", conversation = ctx), prefs)
        assertEquals(ConversationIntent.Assign, question.intent)
        assertFalse(question.attachScreenForAgent)
        val mixed = offline.evaluate(DecisionInput("Clark, check the build. Meanwhile, open Mail.", conversation = ctx), prefs)
        assertNull(mixed.intent)
    }

    @Test fun thirdPersonReportsNeverOfferAnAssignment() {
        for (text in listOf(
            "Clark heeft een PR gemaakt, open die", "Klark said the build is green, open the logs",
            "Clark's PR is ready, open it", "Clark created a PR and open the diff",
        )) {
            assertFalse(text, addressed.containsMatchIn(text))
            val choices = conversationChoices(text, context)
            assertTrue(text, "Start" in choices)
            assertFalse(text, choices.keys.any { it.startsWith("Both") || it == "Assign" || it.startsWith("FollowUp") })
        }
    }

    @Test fun readOnlyTopicsDoNotForceApprovalForTheWholeTask() {
        for (text in listOf(
            "Open deploy logs", "Show me merge conflicts", "Zoek huizen te koop in Breda",
            "Could you please open the deploy logs?", "Toon de merge conflicten",
        )) {
            assertTrue(text, CommandDslParser.isRiskyLabel(text))
            assertFalse(text, isConsequentialUtterance(text))
            assertFalse(text, "Consequential" in conversationChoices(text, context))
        }
        for (text in listOf(
            "Deploy logs", "Merge conflicts", "Koop een huis in Breda", "Open deploy logs and deploy the fix",
            "Show me merge conflicts, then push", "Zoek huizen te koop in Breda en stuur een bericht",
            "Open the delete dialog", "Click Send", "Klik op betalen", "Please approve the transfer",
        )) assertTrue(text, isConsequentialUtterance(text))
    }

    @Test fun followUpChoosesTheNamedThreadBeforeChangingWindows() = runBlocking {
        val jobs = listOf("job-91" to "Investigate deployment 42", "job-22" to "Check editor bug")
        val ctx = context.copy(assignments = jobs)
        val text = "Clark, check whether yesterday's migration affected deployment 42. Meanwhile, open Mail."
        val result = gate.evaluate(DecisionInput(text, acting = true, conversation = ctx), prefs)
        assertEquals(ConversationIntent.Both, result.intent)
        assertEquals("job-91", result.assignmentId)
        assertEquals(text.substringBefore(". Meanwhile"), result.clarkPart)
        assertEquals("open Mail.", result.desktopPart)
        assertNull(directClarkDecision("Clark, any updates?", ctx))
        assertNull(directClarkDecision("Clark, investigate a different bug", ctx))
        val one = ctx.copy(assignments = jobs.take(1))
        assertEquals("job-91", directClarkDecision("Clark, any updates?", one)?.assignmentId)
        assertNull(directClarkDecision("Clark, check whether my train is running", one))
    }

    @Test fun partialSpeechMentionsAndWithdrawnRequestsNeverTakeTheDirectRoute() {
        assertNull(directClarkDecision("Hey Clark, check the build", context.copy(partial = true)))
        for (text in listOf(
            "Type Clark reviewed the proposal", "Typ Clark in de titel", "Clark said the job finished",
            "Clark heeft het verslag al gemaakt", "Clark, check the build, actually never mind",
            "Laat Clark met rust", "Laat Clark niet verder zoeken",
            "Clark, onderzoek de", "Hey Clark", "Ask Clark to", "When Clark replies, show me",
        )) assertNull(text, directClarkDecision(text, context))
    }

    @Test fun splitMixedSpeechRoutesOnceAndALaterFollowUpLeavesDesktopWorkAlone() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        val requests = mutableListOf<LiveAssignmentRequest>()
        val desktop = mutableListOf<String>()
        var working = false
        var releases = 0
        val handoff = object : LiveHandoff {
            override fun assignments() = requests.take(1).map { LiveAssignment("job-42", it.brief) }
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                requests += request
                return if (request.followUp) LiveReceipt(LiveStatus.Unavailable) else LiveReceipt(LiveStatus.Accepted, "job-42")
            }
        }
        val conversation = LiveConversation(
            scope, helper, LiveMemory(),
            factory = { _, callback -> object : RealtimeSpeech {
                override fun start() = callback(SpeechEvent.Ready)
                override fun close() {}
            } },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance == "Typ Clark in de titel") {
                        return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
                    }
                    // This fixture exercises splitting and assignment targeting with a deterministic route.
                    return requireNotNull(directClarkDecision(input.utterance, input.conversation!!))
                }
            },
            approvals = LiveApprovals(), acting = { working }, release = { releases++ },
            execute = { goal, _ -> desktop += goal }, focus = { _, _ -> fail("Unexpected focus") },
            answer = { _, _ -> "" }, handoff = handoff,
        )
        try {
            conversation.start(prefs, shareImmediately = true)
            withTimeout(2000) { while (!conversation.state.value.sharing) yield() }
            conversation.speech("Oké, Clark!", final = true, id = "lead")
            conversation.speech("onderzoek de deployment", final = false, id = "body")
            yield()
            assertTrue(requests.isEmpty())
            repeat(2) {
                conversation.speech("onderzoek de deployment open ondertussen Notepad", final = true, id = "body")
            }
            yield()
            assertEquals("Oké, Clark, onderzoek de deployment", requests.single().brief)
            assertEquals(listOf("open ondertussen Notepad"), desktop)
            working = true
            conversation.speech("Clark, what did you find about the deployment?", final = true, id = "follow")
            yield()
            assertEquals(2, requests.size)
            assertTrue(requests.last().followUp)
            assertEquals("job-42", requests.last().assignmentId)
            assertEquals(1, desktop.size)
            assertEquals(0, releases)
            assertEquals(LiveReceipt(LiveStatus.Unavailable).caption(), conversation.state.value.reply)
            working = false
            conversation.speech("Hey Clark", final = true, id = "lead2")
            conversation.speech("Typ Clark in de titel", final = true, id = "dictate")
            yield()
            assertEquals("Typ Clark in de titel", desktop.last())
            assertEquals(2, requests.size)
        } finally {
            conversation.stop()
            scope.cancel()
        }
    }
}
