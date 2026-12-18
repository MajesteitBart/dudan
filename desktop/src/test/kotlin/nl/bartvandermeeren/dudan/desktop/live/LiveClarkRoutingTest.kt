package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.*
import org.junit.Test

class LiveClarkRoutingTest {
    private val context = ConversationContext("", partial = false, pending = false, extendedIntents = true)
    private val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
    private val decisions = ConcurrentLinkedQueue<String>()
    private val prompts = ConcurrentLinkedQueue<String>()
    private val gate = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        prompts += Buffer().apply { req.body!!.writeTo(this) }.readUtf8()
        val route = checkNotNull(decisions.poll())
        Response.Builder().request(req).code(200).message("OK").protocol(Protocol.HTTP_1_1)
            .body("""{"answers":[{"name":"route","type":"choice","choice":"$route"}]}""".toResponseBody()).build()
    }.build())

    @Test fun directRequestsNeedAnExplicitDecision() = runBlocking {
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
            decisions += "Assign"
            val result = gate.evaluate(DecisionInput(text, conversation = context), prefs)
            assertEquals(text, ConversationIntent.Assign, result.intent)
            assertEquals(text, result.clarkPart)
            assertNull(result.desktopPart)
        }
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
        decisions += "BothFollowUp0"
        val result = gate.evaluate(DecisionInput(text, acting = true, conversation = ctx), prefs)
        assertEquals(ConversationIntent.Both, result.intent)
        assertEquals("job-91", result.assignmentId)
        assertEquals(text.substringBefore(". Meanwhile"), result.clarkPart)
        assertEquals("open Mail.", result.desktopPart)
        assertFalse(result.attachScreenForAgent)
    }

    @Test fun modelSelectsMeaningFromSummariesAndNeverDefaultsToTheNewestJob() = runBlocking {
        val deploy = LiveAssignment("d", "Investigate the warning", summary = "Blue rollout, missing token")
        val fix = LiveAssignment("f", "Investigate a different warning", summary = "Editor patch awaiting review")
        val ctx = context.copy(assignments = listOf(deploy, fix).map { it.id to it.routingSummary() })
        suspend fun route(text: String, choice: String): DecisionOutput {
            decisions += choice
            return gate.evaluate(DecisionInput(text, conversation = ctx), prefs)
        }
        val pause = route("Clark, leave the fix for now, but keep looking into the deployment.", "PauseAssignment1")
        assertTrue("Blue rollout, missing token" in prompts.first() && "Editor patch awaiting review" in prompts.first())
        assertEquals(ConversationIntent.PauseAssignment, pause.intent)
        assertEquals("f", pause.assignmentId)
        val migration = route("Clark, check whether yesterday's migration had anything to do with it.", "FollowUp0")
        assertEquals("d", migration.assignmentId)
        assertFalse(migration.attachScreenForAgent)
        val result = route("Clark, wat kwam er uit het onderzoek naar de uitrol?", "Result0")
        assertEquals(ConversationIntent.Result, result.intent)
        assertEquals("d", result.assignmentId)
        val ambiguous = route("Clark, what about the warning?", "WhichAssignment")
        assertEquals(ConversationIntent.FollowUp, ambiguous.intent)
        assertNull(ambiguous.assignmentId)
        assertNull(route("Clark, inspect the warning.", "FollowUp5").intent)
        assertEquals(ConversationIntent.Assign, route("Clark, investigate a different bug", "Assign").intent)
    }

    @Test fun partialSpeechMentionsAndWithdrawnRequestsNeverAuthorizeHandoffs() = runBlocking {
        decisions += "Assign"
        assertNull(gate.evaluate(DecisionInput("Hey Clark, check the build", conversation = context.copy(partial = true)), prefs).intent)
        for (text in listOf(
            "Type Clark reviewed the proposal", "Typ Clark in de titel", "Clark said the job finished",
            "Clark heeft het verslag al gemaakt", "Clark, check the build, actually never mind",
            "Laat Clark met rust", "Laat Clark niet verder zoeken",
            "Clark, onderzoek de", "Hey Clark", "Ask Clark to", "When Clark replies, show me",
        )) {
            decisions += "Ignore"
            assertEquals(text, ConversationIntent.Ignore, gate.evaluate(DecisionInput(text, conversation = context), prefs).intent)
        }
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
                    return gate.evaluate(input, prefs)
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
            decisions += "Both"
            repeat(2) {
                conversation.speech("onderzoek de deployment open ondertussen Notepad", final = true, id = "body")
            }
            withTimeout(3_000) { while (requests.isEmpty()) delay(5) }
            assertEquals("Oké, Clark, onderzoek de deployment", requests.single().brief)
            assertEquals(listOf("open ondertussen Notepad"), desktop)
            working = true
            decisions += "FollowUp0"
            conversation.speech("Clark, check whether yesterday's migration affected it.", final = true, id = "follow")
            withTimeout(3_000) { while (requests.size < 2) delay(5) }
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
