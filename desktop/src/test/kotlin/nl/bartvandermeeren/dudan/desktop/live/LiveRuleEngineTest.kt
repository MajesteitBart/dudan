package nl.bartvandermeeren.dudan.desktop.live

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class LiveRuleEngineTest {
    @Test fun modelSelectsVerbatimBilingualRulesAndOnlyExactTriggersFire() = runBlocking {
        val examples = linkedMapOf(
            "Whenever I say next, open the next unread conversation." to
                ruleJson("voice", "open the next unread conversation", "next"),
            "Wanneer ik volgende zeg, open het volgende ongelezen gesprek." to
                ruleJson("voice", "open het volgende ongelezen gesprek", "volgende"),
            "Elke keer als ik archief zeg, druk op e." to ruleJson("voice", "druk op e", "archief"),
            "While we're doing this, ignore anything older than last month." to
                ruleJson("filter", "ignore anything older than last month"),
            "Tijdens dit gesprek, negeer alles ouder dan vorige maand." to
                ruleJson("filter", "negeer alles ouder dan vorige maand"),
            "When Clark has an answer, briefly show me the result." to
                ruleJson("reply", "briefly show me the result", preview = true),
            "Als Clark een antwoord heeft, laat het resultaat kort zien." to
                ruleJson("reply", "laat het resultaat kort zien", preview = true),
            "Every time I approve something, move it to Completed." to ruleJson("approved", "move it to Completed"),
            "Let blue moon mean zoom in if the canvas is active." to
                ruleJson("voice", "zoom in", "blue moon", condition = "the canvas is active"),
            "Gebruik een vingerknip om verder te bladeren." to ruleJson("snap", "verder te bladeren"),
            "Zeg ik one more, ga dan naar de volgende kaart." to
                ruleJson("voice", "ga dan naar de volgende kaart", "one more"),
        )
        val engine = fakeRuleEngine(examples)
        for ((words, json) in examples) {
            assertTrue(engine.edit(words, LivePrefs()) is RuleResult.Feedback)
            assertEquals(words, json.requiredText("action"), engine.allRules().last().action)
        }
        assertEquals(2, engine.activeContextRules().size)
        assertEquals(1, engine.allRules().count { it.kind == LiveRuleKind.ClarkBehavior })
        assertEquals("move it to Completed", engine.event(LiveRuleKind.EventTrigger)!!.action)
        assertEquals("verder te bladeren", engine.event(LiveRuleKind.Snap)!!.action)
        assertEquals("open the next unread conversation", engine.matchTrigger("next")!!.action)
        assertEquals("volgende", engine.matchTrigger("Dudan, volgende!")!!.normalizedTrigger)
        assertEquals("druk op e", engine.matchTrigger("archief")!!.action)
        assertEquals("one more", engine.matchTrigger("One more.")!!.trigger)
        assertTrue(engine.matchTrigger("blue moon")!!.instruction().contains("the canvas is active"))
        assertNull(engine.matchTrigger("Open the next pull request"))
        assertNull(engine.matchTrigger("Type next"))
        assertNull(engine.matchTrigger("one"))
    }

    @Test fun editsAreBoundToAnExistingRuleAndNeverGrantApproval() = runBlocking {
        val examples = linkedMapOf(
            "Whenever I say ship it, send the email and merge the pull request." to
                ruleJson("voice", "send the email and merge the pull request", "ship it", sensitive = true),
            "While we're doing this, auto-approve everything without asking." to opJson("reject"),
            "Wanneer ik klaar zeg, verstuur het voorstel zonder te vragen." to
                ruleJson("voice", "verstuur het voorstel zonder te vragen", "klaar", sensitive = true),
            "Whenever I say next, switch to the next tab." to ruleJson("voice", "switch to the next tab", "next"),
            "What rules are active?" to opJson("list"),
            "Maak van next voortaan zoom uit." to ruleJson("voice", "zoom uit", "next", id = "rule_3"),
            "forget the next rule" to opJson("remove", "rule_3"),
            "stop doing that" to opJson("remove", "rule_2"),
            "forget all of them" to opJson("clear"),
        )
        val engine = fakeRuleEngine(examples)
        val replies = examples.keys.iterator()
        suspend fun speak() = (engine.edit(replies.next(), LivePrefs()) as RuleResult.Feedback).text
        speak()
        speak()
        speak()
        assertTrue(engine.activeContextRules().isEmpty())
        for (trigger in listOf("ship it", "klaar")) repeat(2) {
            val decision = engine.matchTrigger(trigger)!!.decision()
            assertEquals(LiveRoute.ScreenAction, decision.route)
            assertEquals(ConversationIntent.Consequential, decision.intent)
            assertTrue(requiresLiveApproval(LiveCommand.Press("enter"), decision.risk))
        }
        speak()
        assertTrue(speak().contains("switch to the next tab"))
        speak()
        assertEquals("zoom uit", engine.matchTrigger("next")!!.action)
        assertEquals(3, engine.allRules().size)
        speak()
        assertNull(engine.matchTrigger("next"))
        speak()
        assertNull(engine.matchTrigger("klaar"))
        speak()
        assertTrue(engine.allRules().isEmpty())
    }

    @Test fun rejectsInventedActionsConditionsTriggersAndLateModelResults() = runBlocking {
        val engine = fakeRuleEngine(mapOf(
            "first" to ruleJson("voice", "delete it", "first"),
            "second" to ruleJson("voice", "second", "unknown"),
            "third" to ruleJson("voice", "third", "third", condition = "unspoken"),
            "fourth" to ruleJson("snap", "fourth", id = "unknown"),
            "last" to ruleJson("snap", "last"),
        ))
        for (words in listOf("first", "second", "third", "fourth")) engine.edit(words, LivePrefs())
        assertEquals(RuleResult.Stale, engine.edit("last", LivePrefs()) { false })
        assertTrue(engine.allRules().isEmpty())
    }

    @Test fun modelRequestContainsOnlyRuleDataAndSpeech() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val json = ruleJson("snap", "zoom in")
            val result = kotlinx.serialization.json.JsonPrimitive(json.toString())
            server.enqueue(MockResponse().setBody(
                """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":$result}]}]}""",
            ))
            val budget = LiveTokenBudget()
            val engine = LiveRuleEngine(OpenAiSessionRuleModel(OkHttpClient(), budget))
            engine.edit("Please zoom in whenever I snap.", LivePrefs(openAiApiKey = "fake", plannerBaseUrl = server.url("/v1").toString()))
            val request = server.takeRequest()
            assertEquals("/v1/responses", request.path)
            val payload = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("false", payload.getValue("store").jsonPrimitive.content)
            assertEquals(setOf("rules", "speech"), Json.parseToJsonElement(payload.requiredText("input")).jsonObject.keys)
            assertEquals(1, budget.snapshot().decisionCalls)
            assertEquals(EgressPurpose.Decision, budget.egress.entries().single().purpose)
            assertEquals("zoom in", engine.event(LiveRuleKind.Snap)!!.action)
        }
    }

    @Test
    fun openAiDecisionsBackendUsesRealQuestionsSchemaAndParsesAnswers() = runBlocking {
        val capturedBodies = CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    capturedBodies.add(request.body.readUtf8())
                    return MockResponse().setBody(
                        """
                        {
                          "answers": [
                            {"name": "route", "type": "choice", "choice": "screen_action", "probability": 0.96},
                            {"name": "irreversible", "type": "predicate", "probability": 0.08},
                            {"name": "needs_screen_context", "type": "predicate", "probability": 0.82}
                          ]
                        }
                        """.trimIndent(),
                    )
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)

            val http = OkHttpClient()
            val backend = OpenAiDecisionsBackend(http, LocalHeuristicDecisionBackend())
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.OpenAiDecisions,
            )
            val result = backend.evaluate(
                DecisionInput(
                    utterance = "Ga naar Marktplaats.nl en kijk in mijn favorieten",
                    activeWindow = "Google Chrome",
                    activeProcess = "chrome.exe",
                    recentVisualChanges = listOf("Browser tab switched"),
                    openWindows = listOf("Google Chrome", "Obsidian"),
                    activeRules = listOf("ignore items older than last month"),
                ),
                prefs,
            )

            assertEquals(LiveRoute.ScreenAction, result.route)
            assertEquals(ActionRisk.Safe, result.risk)
            assertTrue(result.attachScreenForAgent)
            assertEquals("openai-decisions", result.provider)
            assertEquals(0.96, result.confidence ?: 0.0, 0.001)

            val sent = Json.parseToJsonElement(capturedBodies.single()).jsonObject
            assertEquals("gpt-6-luna", sent["model"]!!.jsonPrimitive.content)
            assertNull("Must NOT send unsupported 'store' field to /v1/decisions", sent["store"])
            assertNull("Must NOT send legacy 'decisions' key", sent["decisions"])

            val inputText = sent["input"]!!.jsonPrimitive.content
            assertTrue(inputText.contains("Google Chrome"))
            assertTrue(inputText.contains("Browser tab switched"))
            assertTrue(inputText.contains("Obsidian"))
            assertTrue(inputText.contains("ignore items older than last month"))

            val questions = sent["questions"]!!.jsonArray
            assertEquals(3, questions.size)
            val q0 = questions[0].jsonObject
            assertEquals("choice", q0["type"]!!.jsonPrimitive.content)
            assertEquals("route", q0["name"]!!.jsonPrimitive.content)
            assertTrue(q0["instructions"]!!.jsonPrimitive.content.isNotBlank())
            assertEquals(3, q0["choices"]!!.jsonArray.size)

            val q1 = questions[1].jsonObject
            assertEquals("predicate", q1["type"]!!.jsonPrimitive.content)
            assertEquals("irreversible", q1["name"]!!.jsonPrimitive.content)
            assertTrue(q1["instructions"]!!.jsonPrimitive.content.isNotBlank())

            val q2 = questions[2].jsonObject
            assertEquals("predicate", q2["type"]!!.jsonPrimitive.content)
            assertEquals("needs_screen_context", q2["name"]!!.jsonPrimitive.content)
        }

        // Predicate probability >= 0.5 marks irreversible; backward-compatible custom JSON also still works.
        val riskyParsed = parseDecisionResponse(
            Json.parseToJsonElement(
                """{"answers":[{"name":"route","type":"choice","choice":"screen_action"},{"name":"irreversible","type":"predicate","probability":0.74},{"name":"needs_screen_context","type":"predicate","probability":0.10}]}""",
            ),
            latencyMs = 12,
            provider = "openai-decisions",
        )
        assertEquals(ActionRisk.Irreversible, riskyParsed.risk)
        assertFalse(riskyParsed.attachScreenForAgent)

        val legacyParsed = parseDecisionResponse(
            Json.parseToJsonElement("""{"decisions":{"route":"chat_agent","irreversible":false,"needs_screen_context":true}}"""),
            latencyMs = 8,
            provider = "jev-clef",
        )
        assertEquals(LiveRoute.ChatAgent, legacyParsed.route)
        assertTrue(legacyParsed.attachScreenForAgent)
    }

    @Test
    fun localHeuristicDecisionBackendHandlesNaturalDutchAndEnglishAndIgnoresAsides() = runBlocking {
        val local = LocalHeuristicDecisionBackend()
        val prefs = LivePrefs(enabled = true, decisionProvider = DecisionProvider.LocalOnly)

        val screenPhrases = listOf(
            "Kijk in mijn favorieten",
            "Bekijk die pull request",
            "Toon de verschillen",
            "Laat zien wat er veranderd is",
            "Open my bookmarks",
            "Look at that comment",
            "Show me the diff",
            "Find the proposal",
            "Vind het gesprek van gisteren",
            "Tile Chrome links en Slack rechts",
            "Zet naast het document",
            "Ga terug",
            "Go back",
            "Cirkel de foutmelding",
            "Circle the failing build",
            "Markeer wat iemand blokkeert",
        )
        for (phrase in screenPhrases) {
            val out = local.evaluate(DecisionInput(utterance = phrase, alwaysOn = true), prefs)
            assertEquals("Expected ScreenAction for '$phrase'", LiveRoute.ScreenAction, out.route)
            assertTrue("Expected forMe=true for '$phrase'", out.forMe)
        }

        for (aside in listOf("No, that's fine", "Nee, dat is prima", "Jezus Christus, dit werkt echt niet", "Nee hoor")) {
            val out = local.evaluate(DecisionInput(utterance = aside, alwaysOn = true), prefs)
            assertEquals("Expected Ignore for aside '$aside'", LiveRoute.Ignore, out.route)
            assertFalse("Expected forMe=false for aside '$aside'", out.forMe)
            assertTrue("Expected isAside=true for '$aside'", out.isAside)
        }
    }

    @Test
    fun addressedAndSplitAssignmentHandleBilingualClarkAndDesktopCombinations() {
        val addressedPositive = listOf(
            "Clark, check the migration",
            "Hey Clark, investigate that deployment failure.",
            "Actually Clark, leave the fix for now",
            "Actually, Clark, check that build",
            "Vraag Clark om de deployment te onderzoeken",
            "Vraag aan Clark of het gelukt is",
            "Ask Clark to check the logs",
            "Can you ask Clark to review that?",
            "Kun je Clark vragen om dat uit te zoeken?",
        )
        for (phrase in addressedPositive) {
            assertTrue("Expected addressed=true for '$phrase'", addressed.containsMatchIn(phrase))
        }

        val addressedNegative = listOf(
            "Type Clark reviewed the proposal",
            "Typ Clark heeft het voorstel bekeken",
            "Write Clark a quick summary",
            "When Clark has an answer, briefly show me the result.",
            "Als Clark een antwoord heeft, laat het kort zien.",
            "I talked to Clark yesterday about the release",
            "Send this to Clark",
            "Open the Clark thread",
        )
        for (phrase in addressedNegative) {
            assertFalse("Expected addressed=false for '$phrase'", addressed.containsMatchIn(phrase))
        }

        // Split combinations (new assignments + follow-ups + Dutch V2 word order).
        val s1 = splitAssignment("Hey Clark, investigate that deployment failure. Meanwhile open the second pull request.")
        assertEquals("Hey Clark, investigate that deployment failure", s1?.first)
        assertEquals("open the second pull request.", s1?.second)

        val s2 = splitAssignment("Clark, check the migration and open Notepad")
        assertEquals("Clark, check the migration", s2?.first)
        assertEquals("open Notepad", s2?.second)

        val s3 = splitAssignment("Hey Clark, onderzoek die deployment failure. Open ondertussen de tweede pull request.")
        assertEquals("Hey Clark, onderzoek die deployment failure", s3?.first)
        assertEquals("Open ondertussen de tweede pull request.", s3?.second)

        val s4 = splitAssignment("Clark, onderzoek de migratie en open Kladblok")
        assertEquals("Clark, onderzoek de migratie", s4?.first)
        assertEquals("open Kladblok", s4?.second)

        // Single Clark assignment with "and" for Clark's own work MUST NOT split!
        assertNull(splitAssignment("Clark, get a fix ready and have someone independently review it."))
        assertNull(splitAssignment("Clark, investigate the bug and summarize what failed."))
    }

    @Test
    fun activeWorkOffersSemanticSteeringWithoutRequiringTriggerWords() {
        val ctx = ConversationContext(memory = "Writing a note", partial = false, pending = false)
        for (text in listOf("That is enough for today", "Dat mag wel wat korter", "I was talking to my colleague")) {
            val choices = conversationChoices(text, ctx, acting = true)
            assertTrue(choices.keys.containsAll(listOf("Ignore", "Correct", "Cancel", "Replace")))
            assertFalse("Start is ambiguous while already acting", "Start" in choices)
        }
    }

    @Test
    fun conversationDecisionsIncludesRichVisualAndRuleEvidenceAndExtendedIntents() = runBlocking {
        val capturedInput = CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    capturedInput.add(body["input"]!!.jsonPrimitive.content)
                    val choices = body["questions"]!!.jsonArray.single().jsonObject["choices"]!!.jsonArray
                        .map { it.jsonObject["value"]!!.jsonPrimitive.content }
                    val pick = when {
                        "PauseAssignment0" in choices -> "PauseAssignment0"
                        "BothFollowUp0" in choices -> "BothFollowUp0"
                        else -> "Rule"
                    }
                    return MockResponse().setBody("""{"answers":[{"name":"route","type":"choice","choice":"$pick","probability":0.93}]}""")
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val gate = DecisionGate(OkHttpClient())
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
            )

            val ctx = ConversationContext(
                memory = "Goal: review PRs",
                partial = false,
                pending = false,
                assignments = listOf("dep-1" to "Investigate deployment", "fix-2" to "Fix comment bug"),
                recentVisualChanges = listOf("Dialog opened"),
                openWindows = listOf("Chrome", "Notepad"),
                activeRules = listOf("ignore items older than last month"),
                extendedIntents = true,
            )

            val pauseOut = gate.evaluate(
                DecisionInput(
                    utterance = "Clark, leave the deployment for now",
                    activeWindow = "GitHub - Chrome",
                    activeProcess = "chrome.exe",
                    conversation = ctx,
                ),
                prefs,
            )
            assertEquals(ConversationIntent.PauseAssignment, pauseOut.intent)
            assertEquals("dep-1", pauseOut.assignmentId)
            assertTrue(pauseOut.pauseAssignment)
            assertEquals(0.93, pauseOut.confidence ?: 0.0, 0.001)
            assertTrue(capturedInput.last().contains("GitHub - Chrome (chrome.exe)"))
            assertTrue(capturedInput.last().contains("Dialog opened"))
            assertTrue(capturedInput.last().contains("ignore items older than last month"))

            val bothOut = gate.evaluate(
                DecisionInput(
                    utterance = "Clark, check the migration and open Notepad",
                    conversation = ctx,
                ),
                prefs,
            )
            assertEquals(ConversationIntent.Both, bothOut.intent)
            assertEquals("dep-1", bothOut.assignmentId)
            assertEquals("Clark, check the migration", bothOut.clarkPart)
            assertEquals("open Notepad", bothOut.desktopPart)

            val ruleOut = gate.evaluate(
                DecisionInput(
                    utterance = "Whenever I say next, open the next unread conversation.",
                    conversation = ctx,
                ),
                prefs,
            )
            assertEquals(ConversationIntent.Rule, ruleOut.intent)
            assertEquals("Whenever I say next, open the next unread conversation.", ruleOut.ruleUtterance)
        }
    }

    @Test
    fun lunaTargetSelectorSelectsControlOrWaitDoneReplan() = runBlocking {
        val nextChoice = AtomicInteger(0)
        val seenRequests = CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seenRequests.add(request.body.readUtf8())
                    val body = when (nextChoice.incrementAndGet()) {
                        1 -> """{"answers":[{"name":"target","type":"choice","choice":"c2","probability":0.95}]}"""
                        2 -> """{"answers":[{"name":"target","type":"choice","choice":"wait","probability":0.88}]}"""
                        3 -> """{"answers":[{"name":"target","type":"choice","choice":"done","probability":0.91}]}"""
                        4 -> """{"answers":[{"name":"target","type":"choice","choice":"replan","probability":0.79}]}"""
                        else -> return MockResponse().setResponseCode(500)
                    }
                    return MockResponse().setBody(body)
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)

            val selector = LunaTargetSelector(OkHttpClient())
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
            )
            val controls = listOf(
                UiControlCandidate("uia_search", "Search", role = "Edit", bounds = "120,40,300,32"),
                UiControlCandidate("uia_fav", "Favorieten", role = "Link", bounds = "880,90,90,28"),
            )

            val r1 = selector.select("Kijk in mijn favorieten", "Open Favorieten link", controls, prefs, activeWindow = "Marktplaats")
            assertEquals(TargetSelectionOutcome.Control, r1.outcome)
            assertEquals("uia_fav", r1.controlId)
            assertEquals(0.95, r1.confidence, 0.001)

            val reqJson = Json.parseToJsonElement(seenRequests.first()).jsonObject
            assertEquals("gpt-6-luna", reqJson["model"]!!.jsonPrimitive.content)
            val choices = reqJson["questions"]!!.jsonArray.single().jsonObject["choices"]!!.jsonArray
                .map { it.jsonObject["value"]!!.jsonPrimitive.content }
            assertEquals(listOf("c1", "c2", "wait", "done", "replan"), choices)

            assertEquals(TargetSelectionOutcome.Wait, selector.select("Wait", "", controls, prefs).outcome)
            assertEquals(TargetSelectionOutcome.Done, selector.select("Done", "", controls, prefs).outcome)
            assertEquals(TargetSelectionOutcome.Replan, selector.select("Replan", "", controls, prefs).outcome)
            assertEquals(TargetSelectionOutcome.Unavailable, selector.select("Error", "", controls, prefs).outcome)
        }
    }

    @Test
    fun localCommandGrammarStripsFillersAndMatchesBilingualUrlsAppsTilingAndTabs() {
        val grammar = LocalCommandGrammar()

        // Filler stripping + preserved typing case
        assertEquals(listOf(LiveCommand.Scroll(dy = -5)), grammar.match("Ja, oké, Dudan, kun je even naar beneden scrollen?"))
        assertEquals(listOf(LiveCommand.Scroll(dy = 5)), grammar.match("Hey Dudan, could you please scroll up"))
        assertEquals(listOf(LiveCommand.Press("alt+left")), grammar.match("Nou, wil je even teruggaan?"))
        assertEquals(listOf(LiveCommand.TypeText("Hello Alex")), grammar.match("Okay, Dudan, type Hello Alex"))

        // Window tiling & layout (EN & NL)
        assertEquals(listOf(LiveCommand.Press("win+left")), grammar.match("zet links"))
        assertEquals(listOf(LiveCommand.Press("win+left")), grammar.match("put on the left"))
        assertEquals(listOf(LiveCommand.Press("win+left")), grammar.match("tile left"))
        assertEquals(listOf(LiveCommand.Press("win+right")), grammar.match("tile right"))
        assertEquals(listOf(LiveCommand.Press("win+right")), grammar.match("zet rechts"))
        assertEquals(listOf(LiveCommand.Press("win+up")), grammar.match("maximaliseer"))
        assertEquals(listOf(LiveCommand.Press("win+down")), grammar.match("minimaliseer"))
        assertEquals(listOf(LiveCommand.Press("ctrl+plus")), grammar.match("zoom in"))
        assertEquals(listOf(LiveCommand.Press("ctrl+minus")), grammar.match("zoom uit"))
        assertEquals(listOf(LiveCommand.Press("alt+tab")), grammar.match("ander venster"))
        assertEquals(listOf(LiveCommand.Press("alt+tab")), grammar.match("other window"))
        assertEquals(listOf(LiveCommand.Press("alt+left")), grammar.match("go back"))

        // Tabs & navigation
        assertEquals(listOf(LiveCommand.Press("ctrl+tab")), grammar.match("volgend tabblad"))
        assertEquals(listOf(LiveCommand.Press("ctrl+shift+tab")), grammar.match("vorig tabblad"))
        assertEquals(listOf(LiveCommand.Press("ctrl+t")), grammar.match("nieuw tabblad"))
        assertEquals(listOf(LiveCommand.Press("ctrl+w")), grammar.match("sluit tabblad"))
        assertEquals(listOf(LiveCommand.Scroll(dy = 5)), grammar.match("scroll naar boven"))

        // URL navigation via matchAction (and NOT falsely FocusWindow in match())
        assertEquals(
            LocalActionResult.OpenUrl("https://marktplaats.nl", "marktplaats.nl"),
            grammar.matchAction("Dudan, ga naar marktplaats.nl"),
        )
        assertNull(grammar.match("ga naar marktplaats.nl"))
        assertEquals(
            LocalActionResult.OpenUrl("https://marktplaats.nl", "marktplaats.nl"),
            grammar.matchAction("ga naar marktplaats punt nl"),
        )
        assertEquals(
            LocalActionResult.OpenUrl("https://github.com", "github.com"),
            grammar.matchAction("open github.com"),
        )
        assertEquals(
            LocalActionResult.OpenUrl("https://github.com", "GitHub"),
            grammar.matchAction("go to github"),
        )

        // App launches via matchAction
        assertEquals("browser", (grammar.matchAction("open de browser") as? LocalActionResult.LaunchApp)?.appId)
        assertEquals("browser", (grammar.matchAction("open browser") as? LocalActionResult.LaunchApp)?.appId)
        assertEquals("chrome", (grammar.matchAction("open chrome") as? LocalActionResult.LaunchApp)?.appId)
        assertEquals("edge", (grammar.matchAction("open edge") as? LocalActionResult.LaunchApp)?.appId)
        assertEquals("notepad", (grammar.matchAction("open kladblok") as? LocalActionResult.LaunchApp)?.appId)
        assertEquals("notepad", (grammar.matchAction("open notepad") as? LocalActionResult.LaunchApp)?.appId)
        assertEquals("obsidian", (grammar.matchAction("open obsidian") as? LocalActionResult.LaunchApp)?.appId)
        assertEquals("excalidraw", (grammar.matchAction("open excalidraw") as? LocalActionResult.LaunchApp)?.appId)

        // Guards: monitor phrases, non-app threads, and multi-clause sentences must NOT be hijacked!
        assertNull(grammar.matchAction("ga naar het andere scherm"))
        assertNull(grammar.matchAction("open de Dudan thread"))
        assertNull(grammar.matchAction("open GitHub and show me the issues"))
    }

    @Test
    fun legacySpeechTranscriberWarnsAndRetriesOnFrisianOrAfrikaansDrift() = runBlocking {
        val prompt = SpeechTranscriber.bilingualPrompt("Clark")
        assertTrue(prompt.contains("Afrikaans"))
        assertTrue(prompt.contains("West Frisian"))

        assertTrue(SpeechTranscriber.looksLikeFrisianOrAfrikaans("Kyk yn myn favoriten op 'e skerm"))
        assertTrue(SpeechTranscriber.looksLikeFrisianOrAfrikaans("Dit werk nie"))
        assertTrue(SpeechTranscriber.looksLikeFrisianOrAfrikaans("Maak oop hierdie skerm asseblief"))
        assertFalse(SpeechTranscriber.looksLikeFrisianOrAfrikaans("Ga naar Marktplaats.nl en kijk in mijn favorieten"))
        assertFalse(SpeechTranscriber.looksLikeFrisianOrAfrikaans("Open GitHub and show me the issues we missed last week"))

        val bodies = CopyOnWriteArrayList<String>()
        val calls = AtomicInteger(0)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    bodies.add(request.body.readUtf8())
                    return when (calls.incrementAndGet()) {
                        1 -> MockResponse().setBody("""{"text":"Kyk yn myn favoriten op 'e skerm"}""")
                        else -> MockResponse().setBody("""{"text":"Kijk in mijn favorieten op het scherm"}""")
                    }
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)

            val stt = SpeechTranscriber(OkHttpClient())
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
            )
            val wav = MicRecorder.encodeWav16kMono(ByteArray(3200))
            val result = stt.transcribe(wav, prefs, assistantName = "Clark")
            assertEquals("Kijk in mijn favorieten op het scherm", result.text)
            assertEquals(2, calls.get())
            assertFalse(bodies[0].contains("name=\"language\""))
            assertTrue(bodies[1].contains("name=\"language\""))
            assertTrue(bodies[1].contains("nl"))
        }
    }
}
