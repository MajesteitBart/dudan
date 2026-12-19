package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LiveSpeechTraceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun revisedWindowNameIsRoutedInFullAfterAnEarlyFocus() = runTest {
        val trace = LiveTrace(backgroundScope, folder.root)
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var emit: (SpeechEvent) -> Unit
        val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(1, "Atlas", "atlas.exe"))).apply { start() }
        val focused = mutableListOf<String>()
        val decisions = mutableListOf<Pair<String, Boolean>>()
        val goals = mutableListOf<String>()
        val conversation = LiveConversation(
            backgroundScope, helper, LiveMemory(),
            factory = { _, callback ->
                emit = callback
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    val partial = checkNotNull(input.conversation).partial
                    decisions += input.utterance to partial
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, provider = "openai-decisions",
                        intent = if (partial) ConversationIntent.Start else ConversationIntent.Replace)
                }
            },
            approvals = LiveApprovals(), acting = { false }, release = {},
            focus = { window, _ -> focused += window.title },
            execute = { goal, _ -> goals += goal }, answer = { _, _ -> "" }, debugTrace = trace,
        )
        trace.start(prefs)
        try {
            conversation.start(prefs, shareImmediately = true)
            runCurrent()
            val prefix = "Focus Atlas"
            val update = SpeechClause("id", 1, 2, prefix, 0, 100, 200)
            emit(SpeechEvent.Partial(prefix, "id", stableText = prefix, revision = 1, turnSeq = 1))
            runCurrent()
            assertTrue(focused.isEmpty())
            assertTrue(decisions.isEmpty())
            emit(SpeechEvent.Partial(prefix, "id", prefix, prefix, 2, 1, clauseUpdate = update))
            runCurrent()
            assertEquals(listOf("Atlas"), focused)
            assertEquals(listOf(prefix to true), decisions)
            assertTrue(goals.isEmpty())
            emit(SpeechEvent.Final("Focus Atlas Pro", "id", 1, clauseUpdate = update.copy(state = SpeechClause.State.Retracted)))
            runCurrent()
            assertEquals(listOf(prefix to true, "Focus Atlas Pro" to false), decisions)
            assertEquals(listOf("Focus Atlas Pro"), goals)
            assertEquals(listOf("Atlas"), focused)
        } finally {
            conversation.stop()
            trace.stop("test")?.join()
        }
        val routed = folder.root.walkTopDown().single { it.name == "events.jsonl" }.readLines()
            .map { Json.parseToJsonElement(it).jsonObject }
            .filter { it.getValue("event").jsonPrimitive.content == "route.decision" }
        assertEquals(listOf(Triple(1, "openai-decisions", "Start"), Triple(1, "openai-decisions", "Replace")),
            routed.map { Triple(it.getValue("turn").jsonPrimitive.int, it.getValue("provider").jsonPrimitive.content,
                it.getValue("intent").jsonPrimitive.content) })
    }

    @Test fun revisionsAndDelayedDecisionsKeepTheirTurnsButApprovalRepliesStayPrivate() = runTest {
        val trace = LiveTrace(backgroundScope, folder.root)
        val prefs = LivePrefs(enabled = true, openAiApiKey = "synthetic-key")
        val approvals = LiveApprovals()
        val delayFirst = CompletableDeferred<Unit>()
        lateinit var emit: (SpeechEvent) -> Unit
        val conversation = LiveConversation(
            backgroundScope, FakeLiveHelper().apply { start() }, LiveMemory(),
            factory = { _, callback ->
                emit = callback
                object : RealtimeSpeech {
                    override fun start() = callback(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    if (input.utterance == "first question") delayFirst.await()
                    LiveTrace.current()?.event("test.gate", "input" to input.utterance)
                    return DecisionOutput(true, LiveRoute.Ignore, ActionRisk.Safe, intent = ConversationIntent.Ignore)
                }
            },
            approvals = approvals, acting = { false }, release = {},
            execute = { _, _ -> error("unexpected command") }, answer = { _, _ -> "" }, debugTrace = trace,
        )
        trace.start(prefs)
        conversation.start(prefs)
        runCurrent()
        emit(SpeechEvent.Partial("first", "a", revision = 1, turnSeq = 1))
        emit(SpeechEvent.Partial("first thought", "a", revision = 2, turnSeq = 1))
        emit(SpeechEvent.Final("first question", "a", 1, SpeechTiming(5, 65, 305, 805)))
        runCurrent()
        emit(SpeechEvent.Final("second question", "b", 2))
        runCurrent()
        delayFirst.complete(Unit)
        runCurrent()
        assertNull(LiveTrace.current())

        launch { approvals.ask("synthetic", null, 2000) }
        runCurrent()
        emit(SpeechEvent.Partial("four eight", "c", revision = 1, turnSeq = 3))
        runCurrent()
        approvals.invalidate()
        emit(SpeechEvent.Final("four eight two one", "c", 3))
        runCurrent()
        conversation.stop()
        trace.stop("test")?.join()

        val lines = folder.root.walkTopDown().single { it.name == "events.jsonl" }.readLines()
        assertFalse(lines.any { "four eight" in it })
        val events = lines.map { Json.parseToJsonElement(it).jsonObject }
        fun named(name: String) = events.filter { it.getValue("event").jsonPrimitive.content == name }
        val partials = named("speech.partial")
        assertEquals(listOf("first", "first thought", null), partials.map { it["text"]?.jsonPrimitive?.contentOrNull })
        assertEquals(listOf(1, 2, 1), partials.map { it.getValue("revision").jsonPrimitive.int })
        val finals = named("speech.final")
        assertEquals(500, finals.first().getValue("commitToEmitMs").jsonPrimitive.int)
        assertTrue(finals.last().getValue("redacted").jsonPrimitive.boolean)
        assertEquals(listOf(2, 1), named("test.gate").map { it.getValue("turn").jsonPrimitive.int })
        assertEquals(listOf(2, 1), named("route.decision").map { it.getValue("turn").jsonPrimitive.int })
    }
}
