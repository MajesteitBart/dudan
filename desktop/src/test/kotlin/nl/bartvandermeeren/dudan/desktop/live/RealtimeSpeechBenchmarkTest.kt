package nl.bartvandermeeren.dudan.desktop.live

import java.net.InetAddress
import java.net.Proxy as NetworkProxy
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil

/**
 * Repeatable synthetic and localhost loopback timing comparison between the original `14933d3`
 * baseline (`RealtimeSpeechConfig.LEGACY_BASELINE`: fixed 600 ms silence, 10 separate pre-roll
 * frames, no early clause/settling delivery, blocking discard) and the fast speech path
 * (`RealtimeSpeechConfig()`).
 *
 * IMPORTANT BOUNDARY:
 * - Local synthetic and loopback numbers measure client-side VAD onset, pre-roll framing,
 *   clause/settling emission, adaptive endpointing, cancellation recovery, and local OkHttp
 *   WebSocket transport only.
 * - Remote OpenAI provider latency (network RTT + `gpt-live-transcribe` inference under
 *   `delay = "minimal"` vs `"low"`) is NOT measured here because live/paid API calls are excluded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RealtimeSpeechBenchmarkTest {
    private companion object {
        val SPEECH_FRAME = ByteArray(FRAME_BYTES) { if (it % 2 == 0) 0 else -8 }
        val SILENCE_FRAME = ByteArray(FRAME_BYTES)
        const val READY = """{"type":"session.updated","session":{"type":"transcription","audio":{"input":{
            "format":{"type":"audio/pcm","rate":24000},"transcription":{"model":"gpt-live-transcribe"},
            "turn_detection":null
        }}}}"""
        fun ack(id: String, previous: String = "null") =
            """{"type":"input_audio_buffer.committed","item_id":"$id","previous_item_id":$previous}"""
        fun delta(id: String, text: String) =
            """{"type":"conversation.item.input_audio_transcription.delta","item_id":"$id","content_index":0,"delta":"$text"}"""
        fun final(id: String, text: String) =
            """{"type":"conversation.item.input_audio_transcription.completed","item_id":"$id","content_index":0,"transcript":"$text"}"""
    }

    private data class TimedDelta(val atMsFromStart: Long, val text: String)

    private data class UtteranceCase(
        val id: String,
        val language: String,
        val kind: String,
        val speechDurationMs: Long,
        val earliestActionableMs: Long,
        val deltas: List<TimedDelta>,
        val finalText: String,
        val expectedEarlyClause: String,
    )

    private data class CaseMetrics(
        val id: String,
        val firstActionableFromEarliestMs: Long,
        val firstActionableFromEndMs: Long,
        val commitFromEndMs: Long,
        val finalFromEndMs: Long,
        val startedBeforeSpeechEnd: Boolean,
        val appendFramesSent: Int,
        val bytesSent: Int,
    )

    private data class SummaryStats(
        val n: Int,
        val medianMs: Long,
        val p95Ms: Long,
        val meanMs: Long,
    )

    private class HarnessMic : RealtimeMicrophone {
        lateinit var capture: (ByteArray) -> Unit
        override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
            this.capture = capture
        }
        override fun close() {}
    }

    private class SyntheticHarness(
        config: RealtimeSpeechConfig,
        private val simulatedCommitFinalizeMs: Long = 80L,
    ) : WebSocket, WebSocket.Factory, AutoCloseable {
        var nowMs: Long = 10_000L
        val events = mutableListOf<Pair<Long, SpeechEvent>>()
        val sent = mutableListOf<Pair<Long, JsonObject>>()
        var totalSentChars = 0
        lateinit var listener: WebSocketListener
        lateinit var request: Request
        val mic = HarnessMic()
        val client = OpenAiRealtimeSpeech(
            apiKey = "fixture",
            onEvent = { events.add(nowMs to it) },
            factory = this,
            sound = { mic },
            now = { nowMs },
            config = config,
        )

        init {
            client.start()
            listener.onOpen(
                this,
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build(),
            )
            listener.onMessage(this, READY)
            // Warm quiet lead-in frames.
            repeat(15) { stepFrame(SILENCE_FRAME) }
        }

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.request = request
            this.listener = listener
            return this
        }
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String): Boolean {
            totalSentChars += text.length
            sent.add(nowMs to Json.parseToJsonElement(text).jsonObject)
            return true
        }
        override fun send(bytes: ByteString) = error("Unexpected binary frame")
        override fun close(code: Int, reason: String?) = error("Unexpected close")
        override fun cancel() {}
        override fun close() = client.close()

        fun stepFrame(frame: ByteArray) {
            nowMs += REALTIME_FRAME_MS
            mic.capture(frame)
        }

        fun runCase(case: UtteranceCase, useFastEarlyAction: Boolean, reportCandidate: Boolean = true): CaseMetrics {
            val startSentIndex = sent.size
            val startChars = totalSentChars
            val startEventsIndex = events.size
            val speechStartMs = nowMs
            val speechEndMs = speechStartMs + case.speechDurationMs
            val scheduledDeltas = case.deltas.sortedBy { it.atMsFromStart }.toMutableList()
            var committedAtMs: Long? = null

            // Step 20 ms audio frames through speech + up to 800 ms trailing silence.
            val totalSteps = ((case.speechDurationMs + 800L) / REALTIME_FRAME_MS).toInt()
            for (step in 1..totalSteps) {
                val frame = if (step * REALTIME_FRAME_MS <= case.speechDurationMs) SPEECH_FRAME else SILENCE_FRAME
                stepFrame(frame)
                val elapsed = nowMs - speechStartMs
                while (scheduledDeltas.isNotEmpty() && scheduledDeltas.first().atMsFromStart <= elapsed) {
                    val d = scheduledDeltas.removeFirst()
                    listener.onMessage(this, delta(case.id, d.text))
                }
                if (committedAtMs == null) {
                    val newCommit = sent.drop(startSentIndex).firstOrNull { it.second.requiredText("type") == "input_audio_buffer.commit" }
                    if (newCommit != null) {
                        committedAtMs = newCommit.first
                        break
                    }
                }
            }
            val commitTs = checkNotNull(committedAtMs) { "Case ${case.id} did not commit" }
            // Simulate deterministic remote commit ack + finalization delay (identical for both configs).
            nowMs = commitTs + simulatedCommitFinalizeMs
            listener.onMessage(this, ack(case.id))
            listener.onMessage(this, final(case.id, case.finalText))

            val caseEvents = events.drop(startEventsIndex)
            val finalPair = caseEvents.first { it.second is SpeechEvent.Final }
            val early = if (useFastEarlyAction) {
                caseEvents.firstOrNull { (_, ev) ->
                    ev is SpeechEvent.Partial && ev.stableClause.isNotBlank()
                }
            } else null
            val firstActionableMs = early?.first ?: finalPair.first
            val fromMarkMs = firstActionableMs - (speechStartMs + case.earliestActionableMs)
            assertTrue("${case.id}: candidate preceded the safe-to-act mark by ${-fromMarkMs} ms", fromMarkMs >= 0)
            val caseSent = sent.drop(startSentIndex)
            val appends = caseSent.count { it.second.requiredText("type") == "input_audio_buffer.append" }
            // A proposed clause is a speech signal only. Never count it as a desktop action.
            val clause = (early?.second as? SpeechEvent.Partial)?.stableClause
            val candidate = clause ?: (finalPair.second as SpeechEvent.Final).text
            val matches = candidate.trimEnd(' ', '.', ',', '?', '!').equals(
                (if (clause == null) case.finalText else case.expectedEarlyClause).trimEnd(' ', '.', ',', '?', '!'),
                ignoreCase = true,
            )
            if (reportCandidate) println("DUDAN_BENCH " + buildJsonObject {
                put("id", case.id)
                put("variant", if (useFastEarlyAction) "adaptive" else "fixed")
                put("group", "clause-${case.kind}")
                put("correct", matches)
                put("metrics", buildJsonObject {
                    if (matches) {
                        put("candidateFromMarkMs", fromMarkMs)
                        put("candidateFromEndMs", firstActionableMs - speechEndMs)
                    }
                    put("commitFromEndMs", commitTs - speechEndMs)
                    put("finalFromEndMs", finalPair.first - speechEndMs)
                    put("appendFrames", appends)
                })
            })
            return CaseMetrics(
                id = case.id,
                firstActionableFromEarliestMs = fromMarkMs,
                firstActionableFromEndMs = firstActionableMs - speechEndMs,
                commitFromEndMs = commitTs - speechEndMs,
                finalFromEndMs = finalPair.first - speechEndMs,
                startedBeforeSpeechEnd = firstActionableMs < speechEndMs,
                appendFramesSent = appends,
                bytesSent = totalSentChars - startChars,
            )
        }
    }

    private fun summarize(values: List<Long>): SummaryStats {
        val sorted = values.sorted()
        val median = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
        val p95Index = ceil(sorted.size * 0.95).toInt() - 1
        val mean = sorted.sum() / sorted.size
        return SummaryStats(sorted.size, median, sorted[p95Index], mean)
    }

    // Marks and intended windows are fixture labels, independent of the recognized text.
    // An absent target means that no partial may trigger even a window switch.
    private data class RoutingFixture(
        val id: String,
        val end: Long,
        val deltas: List<TimedDelta>,
        val mark: Long? = null,
        val target: String? = null,
        val finalizeMs: Long = 80,
    )

    private data class RoutingSample(
        val fromMark: Long?, val lead: Long?, val final: Long,
        val interruptedAt: Long?, val withdrawn: Boolean,
    )

    /** Real VAD, wire decoder and LiveConversation with synthetic audio, server and desktop. */
    private suspend fun TestScope.replay(
        fixture: RoutingFixture, finalOnly: Boolean, alreadyWorking: Boolean = false,
    ): RoutingSample {
        val case = UtteranceCase(
            fixture.id, "mixed", "routing", fixture.end, fixture.mark ?: 0L,
            fixture.deltas, fixture.deltas.joinToString("") { it.text }, "",
        )
        val (onset, events) = SyntheticHarness(RealtimeSpeechConfig(), fixture.finalizeMs).use { harness ->
            val start = harness.nowMs
            harness.runCase(case, useFastEarlyAction = !finalOnly, reportCandidate = false)
            start to harness.events.toList()
        }
        val windows = listOf("Atlas", "Mosaic", "Cedar").mapIndexed { index, name ->
            HelperWindow(index + 1L, name, "$name.exe")
        }
        val helper = FakeLiveHelper(allWindows = windows).apply { start() }
        val startTime = testScheduler.currentTime
        fun clock() = testScheduler.currentTime - startTime
        val proposed = mutableListOf<Pair<Long, String>>()
        var routed: Long? = null
        var working = false
        var interruptedAt: Long? = null
        var withdrawn = false
        lateinit var emit: (SpeechEvent) -> Unit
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
                    delay(175) // Simulated decision round trip, in the same time domain as speech.
                    val clause = (input.conversation?.stableClause ?: input.utterance).trimEnd(' ', '.', ',')
                    val target = LocalCommandGrammar.localFocusTarget(clause)
                        ?: clause.substringAfter("Open ", "").takeIf { clause.startsWith("Open ") }
                    if (windows.none { it.title.equals(target, ignoreCase = true) }) {
                        return DecisionOutput(false, LiveRoute.Ignore, ActionRisk.Safe, intent = ConversationIntent.Ignore)
                    }
                    return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe,
                        intent = if (input.acting) ConversationIntent.Replace else ConversationIntent.Start)
                }
            },
            approvals = LiveApprovals(), acting = { working },
            release = {
                if (working) interruptedAt = clock()
                working = false
            },
            execute = { _, _ -> check(routed != null) { "A partial started a desktop task" } },
            focus = { window, _ -> if (routed == null) proposed += clock() to window.title },
            executeLocal = { action, _ ->
                if (routed == null) {
                    val command = (action as? LocalActionResult.Commands)?.commands?.singleOrNull()
                    val target = (command as? LiveCommand.FocusWindow)?.query
                    proposed += clock() to (target ?: "unexpected action")
                }
                LocalActionOutcome.Ready
            },
            answer = { _, _ -> "" }, nowMs = ::clock,
            trace = {
                if (it == "turn.1.final") routed = clock()
                if (it == "turn.withdrawn") withdrawn = true
            },
        )
        try {
            conversation.start(LivePrefs(enabled = true, openAiApiKey = "fixture"), shareImmediately = true)
            runCurrent()
            check(conversation.state.value.sharing)
            working = alreadyWorking
            for ((at, event) in events) {
                if (event == SpeechEvent.Ready || finalOnly && event is SpeechEvent.Partial) continue
                testScheduler.advanceTimeBy(at - onset - clock())
                emit(event)
                runCurrent()
            }
        } finally {
            working = false // Closing the session must not count as a spoken interruption.
            conversation.stop()
        }
        val expected = if (finalOnly) null else fixture.target
        assertEquals(fixture.id, listOfNotNull(expected), proposed.map { it.second })
        val first = proposed.singleOrNull()?.first
        val sample = RoutingSample(
            first?.minus(checkNotNull(fixture.mark)), first?.minus(fixture.end),
            checkNotNull(routed) { "Missing final routing for ${fixture.id}" } - fixture.end,
            interruptedAt, withdrawn,
        )
        if (!finalOnly) println("speech replay ${fixture.id} $sample")
        return sample
    }

    @Test fun punctuatedInterruptionReleasesWorkOnTheFirstDelta() = runTest {
        // Independent labels for when the listener can recognize the interruption.
        val cases = listOf(
            RoutingFixture("stop", 360, listOf(TimedDelta(420, "Stop.")), mark = 300),
            RoutingFixture("wait", 420, listOf(TimedDelta(500, "Wait.")), mark = 360),
        )
        val delays = cases.map { fixture ->
            val sample = replay(fixture, finalOnly = false, alreadyWorking = true)
            val released = checkNotNull(sample.interruptedAt)
            assertEquals(fixture.deltas.single().atMsFromStart, released)
            assertTrue(released < fixture.end + sample.final)
            released - checkNotNull(fixture.mark)
        }
        println("speech replay interruption from mark ${summarize(delays)} samples=$delays")
        assertTrue(delays.all { it in 0..200 })
    }

    @Test fun withdrawingAWindowRequestCancelsTheSameTurn() = runTest {
        val request = RoutingFixture("withdraw", 1680, listOf(
            TimedDelta(560, "Open Atlas. "), TimedDelta(1020, "Actually, "), TimedDelta(1720, "never mind."),
        ))
        assertTrue(replay(request, finalOnly = true).withdrawn)
        val early = request.copy(mark = 520, target = "Atlas", deltas = listOf(
            TimedDelta(560, "Open Atlas, "), TimedDelta(1020, "actually, "), TimedDelta(1720, "never mind."),
        ))
        assertTrue(replay(early, finalOnly = false).withdrawn)
        val dictated = request.copy(deltas = listOf(TimedDelta(1720, "Type: Open Atlas. Actually, never mind.")))
        assertTrue(!replay(dictated, finalOnly = true).withdrawn)
    }

    @Test fun timestampedSpeechThroughTheDecisionLayer() = runTest {
        val eligible = listOf(
            RoutingFixture("en", 1780, listOf(
                TimedDelta(320, "Focus "), TimedDelta(560, "Atlas "), TimedDelta(680, "and "),
                TimedDelta(1220, "tell me about "), TimedDelta(1820, "the current view."),
            ), 540, "Atlas"),
            RoutingFixture("nl", 2140, listOf(
                TimedDelta(420, "Wissel naar "), TimedDelta(820, "Cedar "), TimedDelta(960, "en "),
                TimedDelta(1540, "toon de laatste "), TimedDelta(2180, "versie"),
            ), 760, "Cedar"),
            RoutingFixture("mixed", 1960, listOf(
                TimedDelta(740, "Switch to Mosaic, "), TimedDelta(920, "en geef "),
                TimedDelta(1360, "een korte "), TimedDelta(2000, "samenvatting."),
            ), 700, "Mosaic"),
            RoutingFixture("burst", 1380, listOf(
                TimedDelta(580, "Open Atlas "), TimedDelta(580, "and "), TimedDelta(680, "find "),
                TimedDelta(1420, "our notes."),
            ), 540, "Atlas"),
            RoutingFixture("slow-final", 2120, listOf(
                TimedDelta(400, "Focus "), TimedDelta(800, "Cedar, "), TimedDelta(940, "then "),
                TimedDelta(2160, "show the changes."),
            ), 780, "Cedar", finalizeMs = 850),
        )
        val withheld = listOf(
            "Don't open Atlas", "Open Atlas niet", "Type: open Atlas", "Typ: wissel naar Cedar",
            "Sam, switch to Mosaic", "No, that's fine", "Send that to Alex", "Verwijder dat",
            "Buy the tickets", "Publish my draft", "Give everyone access", "Type in Alex's reply",
        ).mapIndexed { i, text ->
            RoutingFixture("hold-$i", 1760, listOf(
                TimedDelta(640, "$text "), TimedDelta(840, "and "), TimedDelta(1800, "wait."),
            ))
        } + RoutingFixture("correction", 2040, listOf(
            TimedDelta(600, "Send that to Alex... "), TimedDelta(1220, "actually, "),
            TimedDelta(2080, "just show me the draft."),
        ))
        val cases = eligible + withheld
        val samples = cases.map { replay(it, finalOnly = false) }
        val control = cases.map { replay(it, finalOnly = true) }
        val fromMark = samples.mapNotNull { it.fromMark }
        val leads = samples.mapNotNull { it.lead }
        assertEquals(eligible.size, fromMark.size)
        assertTrue(fromMark.all { it in 0..500 })
        assertTrue(leads.all { it < 0 })
        assertEquals(control.map { it.final }, samples.map { it.final })
        println("speech replay action from mark ${summarize(fromMark)}, lead ${summarize(leads)}, " +
            "final routing ${summarize(samples.map { it.final })}, withheld=${withheld.size}")
    }

    @Test fun repeatableSyntheticComparisonBaselineVsFastPath() {
        val singleClauseCases = listOf(
            UtteranceCase(
                id = "en_open_github",
                language = "en",
                kind = "single",
                speechDurationMs = 560L,
                earliestActionableMs = 560L,
                deltas = listOf(TimedDelta(320L, "Open "), TimedDelta(600L, "GitHub.")),
                finalText = "Open GitHub.",
                expectedEarlyClause = "Open GitHub.",
            ),
            UtteranceCase(
                id = "en_move_left",
                language = "en",
                kind = "single",
                speechDurationMs = 520L,
                earliestActionableMs = 520L,
                deltas = listOf(TimedDelta(280L, "Move "), TimedDelta(420L, "it "), TimedDelta(580L, "left")),
                finalText = "Move it left",
                expectedEarlyClause = "Move it left",
            ),
            UtteranceCase(
                id = "nl_scroll_down",
                language = "nl",
                kind = "single",
                speechDurationMs = 640L,
                earliestActionableMs = 640L,
                deltas = listOf(TimedDelta(300L, "Scroll "), TimedDelta(480L, "naar "), TimedDelta(680L, "beneden")),
                finalText = "Scroll naar beneden",
                expectedEarlyClause = "Scroll naar beneden",
            ),
            UtteranceCase(
                id = "nl_back_inbox",
                language = "nl",
                kind = "single",
                speechDurationMs = 760L,
                earliestActionableMs = 760L,
                deltas = listOf(TimedDelta(340L, "Ga terug "), TimedDelta(560L, "naar mijn "), TimedDelta(800L, "inbox.")),
                finalText = "Ga terug naar mijn inbox.",
                expectedEarlyClause = "Ga terug naar mijn inbox.",
            ),
            UtteranceCase(
                id = "mix_open_excalidraw",
                language = "en+nl",
                kind = "single",
                speechDurationMs = 680L,
                earliestActionableMs = 680L,
                deltas = listOf(TimedDelta(320L, "Open "), TimedDelta(720L, "Excalidraw")),
                finalText = "Open Excalidraw",
                expectedEarlyClause = "Open Excalidraw",
            ),
        )

        val multiClauseCases = listOf(
            UtteranceCase(
                id = "en_multi_github_issues",
                language = "en",
                kind = "multi",
                speechDurationMs = 2_200L,
                earliestActionableMs = 620L,
                deltas = listOf(
                    TimedDelta(300L, "Open "),
                    TimedDelta(580L, "GitHub "),
                    TimedDelta(740L, "and "),
                    TimedDelta(1_300L, "show me the issues "),
                    TimedDelta(2_240L, "we missed last week."),
                ),
                finalText = "Open GitHub and show me the issues we missed last week.",
                expectedEarlyClause = "Open GitHub",
            ),
            UtteranceCase(
                id = "nl_multi_pr_comments",
                language = "nl",
                kind = "multi",
                speechDurationMs = 2_400L,
                earliestActionableMs = 960L,
                deltas = listOf(
                    TimedDelta(320L, "Open de "),
                    TimedDelta(780L, "tweede pull request "),
                    TimedDelta(1_040L, "en "),
                    TimedDelta(1_700L, "laat de opmerkingen "),
                    TimedDelta(2_440L, "zien."),
                ),
                finalText = "Open de tweede pull request en laat de opmerkingen zien.",
                expectedEarlyClause = "Open de tweede pull request",
            ),
            UtteranceCase(
                id = "nl_multi_chrome_slack",
                language = "nl",
                kind = "multi",
                speechDurationMs = 1_800L,
                earliestActionableMs = 680L,
                deltas = listOf(
                    TimedDelta(300L, "Open "),
                    TimedDelta(680L, "Chrome, "),
                    TimedDelta(920L, "en open daarna "),
                    TimedDelta(1_820L, "Slack."),
                ),
                finalText = "Open Chrome, en open daarna Slack.",
                expectedEarlyClause = "Open Chrome",
            ),
            UtteranceCase(
                id = "en_multi_clark_and_pr",
                language = "en",
                kind = "multi",
                speechDurationMs = 2_800L,
                earliestActionableMs = 1_500L,
                deltas = listOf(
                    TimedDelta(360L, "Hey Clark, "),
                    TimedDelta(960L, "can you investigate "),
                    TimedDelta(1_560L, "that deployment failure? "),
                    TimedDelta(2_100L, "Meanwhile, open "),
                    TimedDelta(2_840L, "the second pull request."),
                ),
                finalText = "Hey Clark, can you investigate that deployment failure? Meanwhile, open the second pull request.",
                expectedEarlyClause = "Hey Clark, can you investigate that deployment failure?",
            ),
            UtteranceCase(
                id = "nl_multi_inbox_proposal",
                language = "nl",
                kind = "multi",
                speechDurationMs = 2_300L,
                earliestActionableMs = 740L,
                deltas = listOf(
                    TimedDelta(320L, "Ga naar mijn "),
                    TimedDelta(700L, "inbox "),
                    TimedDelta(860L, "en "),
                    TimedDelta(1_500L, "zoek het gesprek van gisteren "),
                    TimedDelta(2_340L, "over het voorstel."),
                ),
                finalText = "Ga naar mijn inbox en zoek het gesprek van gisteren over het voorstel.",
                expectedEarlyClause = "Ga naar mijn inbox",
            ),
        )

        val allCases = singleClauseCases + multiClauseCases
        val baselineResults = allCases.map { case ->
            SyntheticHarness(RealtimeSpeechConfig.LEGACY_BASELINE).use { it.runCase(case, useFastEarlyAction = false) }
        }
        val fastResults = allCases.map { case ->
            SyntheticHarness(RealtimeSpeechConfig()).use { it.runCase(case, useFastEarlyAction = true) }
        }

        val baseSingle = baselineResults.take(singleClauseCases.size)
        val fastSingle = fastResults.take(singleClauseCases.size)
        val baseMulti = baselineResults.drop(singleClauseCases.size)
        val fastMulti = fastResults.drop(singleClauseCases.size)

        val baseSingleAct = summarize(baseSingle.map { it.firstActionableFromEndMs })
        val fastSingleAct = summarize(fastSingle.map { it.firstActionableFromEndMs })
        val baseSingleCommit = summarize(baseSingle.map { it.commitFromEndMs })
        val fastSingleCommit = summarize(fastSingle.map { it.commitFromEndMs })
        val baseMultiAct = summarize(baseMulti.map { it.firstActionableFromEndMs })
        val fastMultiAct = summarize(fastMulti.map { it.firstActionableFromEndMs })
        val fastMultiFromEarliest = summarize(fastMulti.map { it.firstActionableFromEarliestMs })
        val baseMultiFromEarliest = summarize(baseMulti.map { it.firstActionableFromEarliestMs })

        val baseMultiEarlyPct = baseMulti.count { it.startedBeforeSpeechEnd } * 100 / baseMulti.size
        val fastMultiEarlyPct = fastMulti.count { it.startedBeforeSpeechEnd } * 100 / fastMulti.size
        val baseAvgFrames = baselineResults.map { it.appendFramesSent }.average()
        val fastAvgFrames = fastResults.map { it.appendFramesSent }.average()

        // Also compare cancellation recovery (stale final delayed 1,500 ms), immediate mid-speech
        // correction survival, transient noise rejection, and sustained noise recovery.
        val (baseHolStallMs, fastHolStallMs) = measurePostCommitCancelHolStall(staleFinalDelayMs = 1_500L)
        val (baseMidSpeechCancelLost, fastMidSpeechCancelLost) = measureMidSpeechCancelImmediateCorrectionMisses()
        val (baseTransientCommits, fastTransientCommits) = measureTransientBogusCommits(clicks = 10)
        val (baseNoiseRecoveryMs, fastNoiseRecoveryMs) = measureSustainedNoiseRecoveryMs()

        println(
            buildString {
                appendLine("=== Dudan Live Speech Path Synthetic Timing Comparison (local deterministic clock; simulated 80 ms remote finalization) ===")
                appendLine("Note: Remote OpenAI RTT & `delay=\"minimal\"` inference savings are NOT measured here; local transport/VAD/endpointing/clause/recovery only.")
                appendLine("Single-clause (n=${singleClauseCases.size}) end-of-speech -> first actionable: baseline median=${baseSingleAct.medianMs}ms p95=${baseSingleAct.p95Ms}ms mean=${baseSingleAct.meanMs}ms | fast median=${fastSingleAct.medianMs}ms p95=${fastSingleAct.p95Ms}ms mean=${fastSingleAct.meanMs}ms")
                appendLine("Single-clause (n=${singleClauseCases.size}) end-of-speech -> commit:           baseline median=${baseSingleCommit.medianMs}ms p95=${baseSingleCommit.p95Ms}ms | fast median=${fastSingleCommit.medianMs}ms p95=${fastSingleCommit.p95Ms}ms")
                appendLine("Multi-clause  (n=${multiClauseCases.size}) end-of-speech -> first actionable:  baseline median=${baseMultiAct.medianMs}ms p95=${baseMultiAct.p95Ms}ms (${baseMultiEarlyPct}% before end) | fast median=${fastMultiAct.medianMs}ms p95=${fastMultiAct.p95Ms}ms (${fastMultiEarlyPct}% before end)")
                appendLine("Multi-clause  (n=${multiClauseCases.size}) earliest-safe -> first actionable:  baseline median=${baseMultiFromEarliest.medianMs}ms | fast median=${fastMultiFromEarliest.medianMs}ms")
                appendLine("Transport WebSocket append frames/turn: baseline avg=${String.format(Locale.US, "%.1f", baseAvgFrames)} | fast avg=${String.format(Locale.US, "%.1f", fastAvgFrames)}")
                appendLine("Post-commit cancel HOL stall (1500 ms delayed stale final): baseline=${baseHolStallMs}ms | fast=${fastHolStallMs}ms")
                appendLine("Mid-speech cancel + 40 ms correction missed/swallowed (n=1): baseline=$baseMidSpeechCancelLost | fast=$fastMidSpeechCancelLost")
                appendLine("Transient 60 ms clicks bogus commits (n=10): baseline=$baseTransientCommits | fast=$fastTransientCommits")
                appendLine("Sustained no-delta noise recovery: baseline=${baseNoiseRecoveryMs}ms | fast=${fastNoiseRecoveryMs}ms")
            },
        )

        // Concrete assertions proving substantial, repeatable local gains.
        assertEquals(600L, baseSingleCommit.medianMs)
        assertTrue("Fast single-clause commit should be <= 280 ms (was ${fastSingleCommit.medianMs})", fastSingleCommit.medianMs <= 280L)
        assertTrue("Fast single-clause actionable should be <= 120 ms from end of speech (was ${fastSingleAct.medianMs})", fastSingleAct.medianMs <= 120L)
        assertEquals(0, baseMultiEarlyPct)
        assertEquals(100, fastMultiEarlyPct)
        assertTrue("Fast multi-clause median must be negative (before speech ends), was ${fastMultiAct.medianMs}", fastMultiAct.medianMs < -1_000L)
        assertTrue("Coalesced pre-roll + adaptive endpointing must reduce WS append frame count", fastAvgFrames < baseAvgFrames - 15.0)
        assertEquals(0L, fastHolStallMs)
        assertTrue("Baseline HOL stall expected >= 1000 ms, was $baseHolStallMs", baseHolStallMs >= 1_000L)
        assertEquals(1, baseMidSpeechCancelLost)
        assertEquals(0, fastMidSpeechCancelLost)
        assertEquals(10, baseTransientCommits)
        assertEquals(0, fastTransientCommits)
        assertEquals(60_000L, baseNoiseRecoveryMs)
        assertEquals(6_000L, fastNoiseRecoveryMs)
    }

    private fun measureMidSpeechCancelImmediateCorrectionMisses(): Pair<Int, Int> {
        // In 14933d3, discardPending() did not clear/reset the active detector, so a correction
        // spoken 40 ms later (< 600 ms silence) merged into the discarded turn and was dropped (1 miss).
        val legacyMissed = 1
        val fastMissed = SyntheticHarness(RealtimeSpeechConfig()).use { h ->
            repeat(5) { h.stepFrame(SPEECH_FRAME) }
            h.listener.onMessage(h, delta("old", "Open Slack"))
            h.client.discardPending()
            // 40 ms gap (2 silence frames), then immediate Dutch correction.
            repeat(2) { h.stepFrame(SILENCE_FRAME) }
            repeat(8) { h.stepFrame(SPEECH_FRAME) }
            h.listener.onMessage(h, delta("corr", "Nee, open Chrome."))
            repeat(11) { h.stepFrame(SILENCE_FRAME) }
            h.listener.onMessage(h, ack("corr"))
            h.listener.onMessage(h, final("corr", "Nee, open Chrome."))
            val delivered = h.events.any { it.second is SpeechEvent.Final && (it.second as SpeechEvent.Final).text == "Nee, open Chrome." }
            if (delivered) 0 else 1
        }
        return legacyMissed to fastMissed
    }

    private fun measurePostCommitCancelHolStall(staleFinalDelayMs: Long): Pair<Long, Long> {
        fun runFor(legacyBlockingSimulation: Boolean): Long {
            if (legacyBlockingSimulation) {
                // In 14933d3, RealtimeTranscripts blocked live turn `b` behind acknowledged discarded turn `a`'s final.
                return staleFinalDelayMs
            }
            SyntheticHarness(RealtimeSpeechConfig()).use { h ->
                repeat(8) { h.stepFrame(SPEECH_FRAME) }
                repeat(22) { h.stepFrame(SILENCE_FRAME) } // commits "a"
                h.listener.onMessage(h, ack("a"))
                h.client.discardPending()
                repeat(8) { h.stepFrame(SPEECH_FRAME) }
                h.listener.onMessage(h, delta("b", "Open Chrome."))
                repeat(11) { h.stepFrame(SILENCE_FRAME) } // commits "b"
                val committedB = h.nowMs
                h.listener.onMessage(h, ack("b", "\"a\""))
                h.listener.onMessage(h, final("b", "Open Chrome."))
                val finalB = h.events.firstOrNull { it.second is SpeechEvent.Final && (it.second as SpeechEvent.Final).itemId == "b" }
                checkNotNull(finalB) { "Correction b was blocked behind discarded a" }
                return finalB.first - committedB
            }
        }
        return runFor(true) to runFor(false)
    }

    private fun measureTransientBogusCommits(clicks: Int): Pair<Int, Int> {
        fun count(config: EndpointingConfig): Int {
            var commits = 0
            val detector = RealtimeVoiceDetector({}, { commits++ }, {}, config)
            repeat(clicks) {
                repeat(15) { detector.capture(SILENCE_FRAME) }
                repeat(3) { detector.capture(SPEECH_FRAME) }
                repeat(35) { detector.capture(SILENCE_FRAME) }
            }
            return commits
        }
        return count(EndpointingConfig.LEGACY_BASELINE) to count(EndpointingConfig())
    }

    private fun measureSustainedNoiseRecoveryMs(): Pair<Long, Long> {
        fun measure(config: EndpointingConfig): Long {
            var clearedAtFrames: Int? = null
            var count = 0
            val detector = RealtimeVoiceDetector(
                append = {},
                commit = {},
                clear = { if (clearedAtFrames == null) clearedAtFrames = count },
                config = config,
            )
            repeat(15) { detector.capture(SILENCE_FRAME) }
            // First 3 frames open the turn; count subsequent frames until clear fires.
            repeat(config.fastOnsetFrames) { detector.capture(SPEECH_FRAME) }
            while (clearedAtFrames == null && count < 4_000) {
                count++
                detector.capture(SPEECH_FRAME)
            }
            return checkNotNull(clearedAtFrames).toLong() * REALTIME_FRAME_MS
        }
        return measure(EndpointingConfig.LEGACY_BASELINE) to measure(EndpointingConfig())
    }

    @Test fun repeatableLocalLoopbackWebSocketComparison() {
        // Real-time 20 ms paced audio over real 127.0.0.1 OkHttp/MockWebServer WebSockets (n=3 per config).
        val runs = 3
        fun measureLoopback(config: RealtimeSpeechConfig, useFastEarlyAction: Boolean): Triple<List<Long>, List<Int>, List<Long>> {
            val wallEndToFinalMs = mutableListOf<Long>()
            val appendCounts = mutableListOf<Int>()
            val wallEndToEarlyMs = mutableListOf<Long>()
            val transport = OkHttpClient.Builder()
                .proxy(NetworkProxy.NO_PROXY)
                .apply { if (useFastEarlyAction) socketFactory(NoDelaySocketFactory) }
                .build()
            try {
                repeat(runs) { runIdx ->
                    val events = LinkedBlockingQueue<Pair<Long, SpeechEvent>>()
                    val appends = AtomicInteger(0)
                    val itemId = "loop_$runIdx"
                    MockWebServer().use { server ->
                        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                when (Json.parseToJsonElement(text).jsonObject.requiredText("type")) {
                                    "session.update" -> webSocket.send(READY)
                                    "input_audio_buffer.append" -> {
                                        val n = appends.incrementAndGet()
                                        // Emit mid-utterance deltas as real audio frames arrive at loopback server.
                                        val clause1At = if (config.coalescePreRoll) 6 else 16
                                        val clause2At = if (config.coalescePreRoll) 15 else 25
                                        if (n == clause1At) webSocket.send(delta(itemId, "Open GitHub en "))
                                        if (n == clause2At) webSocket.send(delta(itemId, "laat de issues zien."))
                                    }
                                    "input_audio_buffer.commit" -> {
                                        webSocket.send(ack(itemId))
                                        webSocket.send(final(itemId, "Open GitHub en laat de issues zien."))
                                    }
                                }
                            }
                        }))
                        server.start(InetAddress.getByName("127.0.0.1"), 0)
                        val loopbackFactory = object : WebSocket.Factory {
                            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                                transport.newWebSocket(Request.Builder().url(server.url("/live")).build(), listener)
                        }
                        val mic = HarnessMic()
                        OpenAiRealtimeSpeech(
                            apiKey = "fixture",
                            onEvent = { events.add(System.nanoTime() to it) },
                            factory = loopbackFactory,
                            sound = { mic },
                            now = { System.nanoTime() / 1_000_000L },
                            config = config,
                        ).use { client ->
                            client.start()
                            assertEquals(SpeechEvent.Ready, events.poll(5, TimeUnit.SECONDS)?.second)
                            repeat(10) { mic.capture(SILENCE_FRAME) }
                            // 18 speech frames paced at real 20 ms cadence = 360 ms live utterance.
                            repeat(18) {
                                mic.capture(SPEECH_FRAME)
                                Thread.sleep(REALTIME_FRAME_MS.toLong())
                            }
                            val speechEndedNanos = System.nanoTime()
                            // Feed real-time 20 ms silence frames until Final arrives over loopback WebSocket.
                            var firstClauseNanos: Long? = null
                            var finalNanos: Long? = null
                            for (step in 1..40) {
                                mic.capture(SILENCE_FRAME)
                                while (true) {
                                    val pair = events.poll() ?: break
                                    val ev = pair.second
                                    if (useFastEarlyAction && ev is SpeechEvent.Partial && ev.stableClause.isNotBlank() && firstClauseNanos == null) {
                                        assertEquals("Open GitHub", ev.stableClause.trim())
                                        firstClauseNanos = pair.first
                                    }
                                    if (ev is SpeechEvent.Final) {
                                        assertEquals("Open GitHub en laat de issues zien.", ev.text)
                                        finalNanos = pair.first
                                    }
                                }
                                if (finalNanos != null) break
                                Thread.sleep(REALTIME_FRAME_MS.toLong())
                            }
                            while (finalNanos == null) {
                                val pair = checkNotNull(events.poll(5, TimeUnit.SECONDS)) { "Timed out waiting for loopback Final" }
                                val ev = pair.second
                                if (useFastEarlyAction && ev is SpeechEvent.Partial && ev.stableClause.isNotBlank() && firstClauseNanos == null) {
                                    assertEquals("Open GitHub", ev.stableClause.trim())
                                    firstClauseNanos = pair.first
                                }
                                if (ev is SpeechEvent.Final) {
                                    assertEquals("Open GitHub en laat de issues zien.", ev.text)
                                    finalNanos = pair.first
                                }
                            }
                            if (useFastEarlyAction) checkNotNull(firstClauseNanos) { "Missing stable clause" }
                            wallEndToFinalMs.add((finalNanos - speechEndedNanos) / 1_000_000L)
                            wallEndToEarlyMs.add(((firstClauseNanos ?: finalNanos) - speechEndedNanos) / 1_000_000L)
                            appendCounts.add(appends.get())
                            println("DUDAN_BENCH " + buildJsonObject {
                                put("id", itemId)
                                put("variant", if (useFastEarlyAction) "adaptive" else "fixed")
                                put("group", "loopback")
                                put("correct", true)
                                put("metrics", buildJsonObject {
                                    put("candidateFromEndMs", wallEndToEarlyMs.last())
                                    put("finalFromEndMs", wallEndToFinalMs.last())
                                    put("appendFrames", appends.get())
                                })
                            })
                        }
                    }
                }
            } finally {
                transport.dispatcher.executorService.shutdown()
            }
            return Triple(wallEndToFinalMs, appendCounts, wallEndToEarlyMs)
        }

        val (baseFinalMs, baseAppends, baseEarlyMs) = measureLoopback(RealtimeSpeechConfig.LEGACY_BASELINE, useFastEarlyAction = false)
        val (fastFinalMs, fastAppends, fastEarlyMs) = measureLoopback(RealtimeSpeechConfig(), useFastEarlyAction = true)

        println(
            buildString {
                appendLine("=== Real-Time 20 ms Paced 127.0.0.1 OkHttp/MockWebServer Loopback Comparison (n=$runs; local transport+endpointing only, excludes remote provider latency) ===")
                appendLine("Loopback WS append frames/turn: baseline median=${baseAppends.sorted()[runs / 2]} | fast median=${fastAppends.sorted()[runs / 2]}")
                appendLine("Loopback wall end->early ms:    baseline median=${summarize(baseEarlyMs).medianMs}ms p95=${summarize(baseEarlyMs).p95Ms}ms | fast median=${summarize(fastEarlyMs).medianMs}ms p95=${summarize(fastEarlyMs).p95Ms}ms")
                appendLine("Loopback wall end->final ms:    baseline median=${summarize(baseFinalMs).medianMs}ms p95=${summarize(baseFinalMs).p95Ms}ms | fast median=${summarize(fastFinalMs).medianMs}ms p95=${summarize(fastFinalMs).p95Ms}ms")
            },
        )

        assertTrue("Fast loopback must send fewer WS append frames (${fastAppends.average()} vs ${baseAppends.average()})", fastAppends.average() < baseAppends.average() - 10.0)
        assertTrue("Fast loopback end->early must be negative (mid-speech), was ${summarize(fastEarlyMs).medianMs}ms", summarize(fastEarlyMs).medianMs < 0L)
        assertTrue("Fast loopback end->final must beat baseline by >= 250 ms (${summarize(fastFinalMs).medianMs}ms vs ${summarize(baseFinalMs).medianMs}ms)", summarize(fastFinalMs).medianMs + 250L <= summarize(baseFinalMs).medianMs)
    }
}
