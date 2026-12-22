package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.LiveHandoffTest
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Only Booper uses a socket, on loopback. OpenAI traffic ends in an in-process interceptor.
 * Native calls go to a recording helper. No desktop, microphone, account or profile is used. */
class LiveMorningJourneyTest {
    internal class TranscriptReplay(private val emit: (SpeechEvent) -> Unit) : RealtimeSpeech {
        private val transcripts = RealtimeTranscripts()
        private var item = 1
        var closed = false
        override fun start() = emit(SpeechEvent.Ready)
        override fun close() { closed = true }
        private fun event(type: String, key: String? = null, text: String = "") {
            val payload = buildJsonObject {
                put("type", type)
                put("item_id", "turn$item")
                put("content_index", 0)
                if (key != null) put(key, text)
            }
            transcripts.receive(payload, speaking = key == "delta").forEach(emit)
        }
        fun partial(text: String) = event("conversation.item.input_audio_transcription.delta", "delta", text)
        fun finish(text: String, timing: TurnAudioTiming = TurnAudioTiming()) {
            transcripts.committedLocally(System.currentTimeMillis(), timing)
            event("input_audio_buffer.committed")
            repeat(2) { event("conversation.item.input_audio_transcription.completed", "transcript", text) }
            item++
        }
    }

    internal class Script : Interceptor {
        val prompts = CopyOnWriteArrayList<String>()
        val plans = CopyOnWriteArrayList<String>()
        val images = CopyOnWriteArrayList<List<String>>()
        val responses = java.util.concurrent.ConcurrentLinkedQueue<String>()
        /** Name of the control Jev picks, how sure it is and the chance that one click is enough. */
        @Volatile var jev: Triple<String, Double, Double>? = null
        /** The chance that the request says which one of several equal controls it means. */
        @Volatile var jevWhich = 0.0
        val jevRequests = CopyOnWriteArrayList<JsonObject>()
        @Volatile var decisionDelayMs = 0L
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { req.body!!.writeTo(this) }.readUtf8()).jsonObject
            val result = when (req.url.encodedPath) {
                "/v1/decisions" -> {
                    Thread.sleep(decisionDelayMs)
                    val context = body.getValue("input").jsonPrimitive.content
                    prompts += context
                    val text = context.substringAfterLast("Latest utterance: ")
                    val choice = when {
                        text.startsWith("Hey Clark") -> "Both"
                        text.startsWith("Clark, check") -> "FollowUp0"
                        text.startsWith("Clark, investigate") -> "Assign"
                        text.startsWith("No, that's") -> "Ignore"
                        text.startsWith("Nee, zoom") || text == "Nee, het andere scherm" -> "Correct"
                        text.startsWith("En stuur") -> "Correct"
                        text.startsWith("What") -> "Question"
                        text.startsWith("Send") -> "SendMessage"
                        text == "Doe even die" -> "Clarify"
                        text.startsWith("Laat maar") -> "Cancel"
                        text.startsWith("Dat was") -> "End"
                        text == "In de map Reizen" || text == "Leave it as a draft" -> "Correct"
                        text == "Sam from work" && "keeps that send request" in context -> "SendMessage"
                        context.contains("Pending desktop question") || context.contains("Acting=true") -> "Replace"
                        else -> "Start"
                    }
                    val choices = body["questions"]!!.jsonArray.first().jsonObject["choices"]!!.jsonArray
                    check(choices.any { it.jsonObject["value"] == JsonPrimitive(choice) }) { context }
                    """{"answers":[{"name":"route","type":"choice","choice":"$choice"}]}"""
                }
                "/v1/systemone" -> {
                    jevRequests += body
                    val options = body["questions"]!!.jsonObject["target"]!!.jsonObject["criteria"]!!.jsonObject
                    val (name, sure, single) = jev ?: Triple("No listed control", 0.9, 0.0)
                    val choice = options.entries.first { name in it.value.jsonPrimitive.content }.key
                    """{"answers":{"target":{"type":"choice","choice":"$choice","probabilities":{"$choice":$sure}},"single":{"type":"noul","noul":$single},"which":{"type":"noul","noul":$jevWhich}}}"""
                }
                "/v1/responses" -> {
                    val prompt = body["input"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
                    check(prompt.any { it.jsonObject["type"] == JsonPrimitive("input_image") })
                    images.add(prompt.mapNotNull { it.jsonObject["image_url"]?.jsonPrimitive?.content?.substringAfter(',') })
                    plans += prompt.first().jsonObject["text"]!!.jsonPrimitive.content
                    val commands = checkNotNull(responses.poll()) { "Unexpected planner call" }
                    if (commands == "<full>") return Response.Builder().request(req).code(400).message("Full")
                        .protocol(Protocol.HTTP_1_1).body("""{"error":{"code":"context_length_exceeded"}}""".toResponseBody()).build()
                    val delta = buildJsonObject { put("type", "response.output_text.delta"); put("delta", commands + "\n") }
                    "data: $delta\n\ndata: {\"type\":\"response.completed\"}\n\n"
                }
                else -> error("Unexpected request")
            }
            return Response.Builder().request(req).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(result.toResponseBody()).build()
        }
    }

    @Test fun onlyMessageDeliveryCanUseTheCountdown() {
        assertTrue(LiveCommand.Press("ctrl+enter", "Send").isMessageSend())
        assertTrue(LiveCommand.ClickElement(4, label = "Send").isMessageSend("Verzenden"))
        assertFalse(LiveCommand.ClickElement(4, label = "Send").isMessageSend("Pay"))
        assertFalse(LiveCommand.Press("enter").isMessageSend())
        assertFalse(LiveCommand.Press("enter", "Delete").isMessageSend())
        assertFalse(LiveCommand.TypeText("Send").isMessageSend())
        assertFalse(LiveCommand.Click(1, 2, label = "Send").isMessageSend())
        assertFalse(LiveCommand.ClickElement(4, label = "Send").isMessageSend(""))
        val ctx = ConversationContext("", false, false, extendedIntents = true)
        assertFalse("Clarify" in conversationChoices("The other one", ctx, acting = true))
        assertFalse("Clarify" in conversationChoices("The other one", ctx.copy(pendingQuestion = "Which?")))
    }

    @Test fun visualClarkQuestionUsesOnlyTheWindowAtReferenceTime() {
        val mock = LiveHandoffTest.Booper()
        LiveHandoffTest().exercise(mock) {
            val base = FakeLiveHelper()
            val window = base.listWindows().single()
            val source = base.snapshot().copy(foregroundHwnd = window.hwnd)
            var changed = false
            var captures = 0
            val helper = object : LiveHelper by base {
                override suspend fun snapshotCropped(
                    crop: HelperRect, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                ): HelperFrame {
                    assertEquals(HelperRect(window.x, window.y, window.width, window.height), crop)
                    assertEquals(window.monitorIndex, monitor)
                    captures++
                    return if (changed) source.copy(foregroundHwnd = 222) else source
                }
            }
            val question = "Clark, kan jij mij vertellen of dit schema klopt?"
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = Json.parseToJsonElement(Buffer().apply { req.body!!.writeTo(this) }.readUtf8()).jsonObject
                val questions = body.getValue("questions").jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
                check(questions == listOf("route", "clark_view"))
                check("data:image" !in body.toString())
                val visual = body.getValue("input").jsonPrimitive.content.endsWith(question)
                val view = when {
                    visual -> "Current"
                    body.getValue("input").jsonPrimitive.content.endsWith("the other window?") -> "Elsewhere"
                    else -> "Text"
                }
                if (visual) changed = true // The user switches apps while the decision is in flight.
                val result = """{"answers":[{"name":"clark_view","type":"choice","choice":"$view"},{"name":"route","type":"choice","choice":"Assign"}]}"""
                Response.Builder().request(req).code(200).message("OK")
                    .protocol(Protocol.HTTP_1_1).body(result.toResponseBody()).build()
            }.build()
            val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
            lateinit var speech: TranscriptReplay
            val live = LiveSessionController(
                scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
                prefsProvider = { prefs }, handoff = binding,
                speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
            )
            suspend fun until(condition: () -> Boolean) {
                withTimeout(2500) { while (!condition()) delay(5) }
            }
            val session = live.conversation
            try {
                live.applyPrefs(prefs)
                until { live.state.value.helperRunning }
                live.startConversation(allowApiPlanning = true)
                until { session.visuals.latestObservation() != null }
                speech.finish(question)
                until { mock.photos.isNotEmpty() && engine.activity.value.isEmpty() }
                val (id, body) = mock.photos.single()
                val parts = body.getValue("message").jsonArray
                assertEquals(2, parts.size)
                assertEquals(question, parts[0].jsonObject["text"]!!.jsonPrimitive.content)
                assertEquals("data:image/jpeg;base64," + source.jpegB64, parts[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
                assertTrue(body["system_message"]!!.jsonPrimitive.content.contains("active window"))
                assertEquals("Diagram reviewed", engine.conversation(id).value.messages.last().text)
                assertEquals(1, engine.conversation(id).value.messages.first().images.size)
                assertEquals(1, captures)

                speech.finish(question)
                until { session.state.value.reply.isNotEmpty() && session.state.value.thinking == 0 && captures == 2 }
                assertEquals(1, mock.created.size)
                changed = false
                speech.finish("Clark, what's in the other window?")
                until { session.state.value.thinking == 0 && captures == 3 && session.state.value.reply.isNotEmpty() }
                assertEquals(1, mock.created.size)
                speech.finish("Clark, investigate the deployment")
                until { mock.runs.size == 1 }
                assertEquals(1, mock.photos.size)
                session.stopSharing()
                val before = captures
                speech.finish(question)
                until { session.state.value.notice == ConversationState.Notice.ShareFirst }
                assertEquals(before, captures)
                assertEquals(2, mock.created.size)
            } finally {
                live.stopService()
            }
        }
    }

    @Test fun oneMorningAcrossDesktopAndTwoClarkThreads() {
        val mock = LiveHandoffTest.Booper().apply { firstRunDrops = true }
        LiveHandoffTest().exercise(mock) {
            val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(7, "Inbox", "Mail.exe")))
            helper.strictGenerations = true
            val script = Script()
            val http = OkHttpClient.Builder().addInterceptor(script).build()
            val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture", confirmIrreversible = false)
            lateinit var speech: TranscriptReplay
            val live = LiveSessionController(
                scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
                prefsProvider = { prefs }, handoff = binding,
                speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
            )
            suspend fun until(condition: () -> Boolean) {
                withTimeout(2500) { while (!condition()) delay(5) }
            }
            val session = live.conversation
            try {
                live.applyPrefs(prefs)
                until { live.state.value.helperRunning }
                live.startConversation()
                assertFalse(session.active)
                live.startConversation(allowApiPlanning = true, shareImmediately = false)
                until { session.state.value.connected }
                assertFalse(session.state.value.sharing)
                assertTrue(helper.snapshotMonitors.isEmpty())
                speech.finish("Deel scherm " + session.state.value.shareCode)
                until { session.visuals.state.value.framesObserved > 0 }
                val startFrames = session.visuals.state.value.framesObserved
                val changed = helper.snapshot().copy(frameId = 50, tsMs = System.currentTimeMillis(), hash = "review-42")
                helper._events.emit(HelperEvent.FrameChanged(changed))
                until { session.visuals.state.value.framesObserved > startFrames }
                assertEquals(50L, session.visuals.latestObservation()?.frameId)
                val original = "Dudan open Mail and show overnight reviews"
                speech.partial(original)
                until { helper.actions.contains("focus:Mail.exe") }
                assertTrue(script.plans.isEmpty())
                script.responses.add("say \"Build 42 failed overnight\"\ndone \"Checked\"")
                speech.finish(original)
                until { session.state.value.reply.contains("Build 42") }
                assertTrue(script.plans.first().startsWith("Goal: show overnight reviews"))
                assertEquals(1, helper.actions.count { it.startsWith("focus:") })

                // A stalled deployment assignment must not delay local work or a second agent.
                val clicking = CompletableDeferred<Unit>()
                helper.onClickStarted = { clicking.complete(Unit) }
                helper.clickDelayMs = 10_000
                script.responses.add("click 300 220 \"Second pull request\"")
                speech.finish("Hey Clark, investigate failed deployment 42. Meanwhile open the second pull request")
                until { clicking.isCompleted && mock.runs.size == 1 }
                val firstRunInput = mock.runs.single()["input"]!!.jsonPrimitive.content
                assertTrue(firstRunInput.startsWith("Hey Clark, investigate failed deployment 42"))
                assertTrue(firstRunInput.contains(LIVE_CONTEXT_HEADER))
                assertFalse("Must never leak raw base64 screenshots to Clark", firstRunInput.contains("data:image"))
                val before = helper.actions.count { it == "cancel" }
                speech.partial("No, that's fine with me")
                speech.finish("No, that's fine with me")
                until { script.prompts.any { it.contains("No, that's fine") } }
                speech.finish("Clark, investigate the editor bug")
                until { mock.runs.size == 2 }
                assertTrue(helper.isHelperActing)
                assertEquals(before, helper.actions.count { it == "cancel" })
                speech.partial("Nee, zoom eerst op die opmerking")
                assertTrue(helper.isHelperActing)
                assertFalse(helper.actions.any { it.startsWith("click:") })
                script.responses.add("press ctrl+plus")
                script.responses.add("done \"Ingezoomd\"")
                speech.finish("Nee, zoom eerst op die opmerking")
                until { session.state.value.reply == "Ingezoomd" }
                assertTrue(script.plans.any { it.contains("open the second pull request") && it.contains("Correction: Nee, zoom") })
                assertEquals(1, helper.actions.count { it == "press:ctrl+plus" })

                script.responses.add("type \"Clark reviewed the proposal\"")
                script.responses.add("done \"Draft ready\"")
                speech.finish("Type Clark reviewed the proposal into the draft")
                until { session.state.value.reply == "Draft ready" }
                assertEquals(2, mock.runs.size)
                assertEquals(1, helper.actions.count { it.startsWith("type:") })
                speech.finish("Clark, check whether yesterday's migration affected deployment 42")
                until { session.state.value.receipt == LiveReceipt(LiveStatus.Queued).caption() }
                mock.release.countDown()
                until { mock.runs.size == 3 }
                assertEquals(2, mock.created.size)
                assertEquals(mock.runs.first()["session_id"], mock.runs.last()["session_id"])
                assertNotEquals(mock.runs.first()["session_id"], mock.runs[1]["session_id"])

                // Read-only output cannot inject an input or delegate.
                script.responses.add("click 1 1 \"Send\"\ndone \"The proposal is a draft\"")
                speech.finish("What is on screen?")
                until { session.state.value.reply == "The proposal is a draft" }
                helper.clickDelayMs = 0
                for (command in listOf("click 300 230", "click 300 230 \"Send\"", "press alt+s")) {
                    script.responses.add(command)
                    speech.finish("Send the proposal to Alex")
                    until { live.approval.value != null }
                    val guarded = live.approval.value!!
                    assertFalse(guarded.sendMessage)
                    live.sendNow(guarded.id)
                    assertEquals(guarded.id, live.approval.value?.id)
                    live.respond(guarded.id, false)
                    until { live.state.value.phase != LivePhase.Confirming }
                }
                assertFalse("press:alt+s" in helper.actions)
                script.responses.add("confirm press enter \"Send\"")
                speech.finish("Send the proposal to Alex")
                until { live.approval.value != null }
                val obsolete = live.approval.value!!
                assertTrue(obsolete.sendMessage)
                speech.finish("Laat maar, ik wil er nog eens naar kijken")
                until { live.approval.value == null }
                live.respond(obsolete.id, true)
                assertFalse(helper.actions.any { it.startsWith("click:") })
                script.responses.add("ask \"Which Alex?\"")
                speech.finish("Send the proposal to Alex")
                until { session.state.value.pendingQuestion == "Which Alex?" }
                script.responses.add("confirm press enter \"Send\"")
                speech.finish("Leave it as a draft")
                until { live.approval.value != null }
                assertFalse(live.approval.value!!.sendMessage)
                live.respond(live.approval.value!!.id, false)
                until { live.state.value.phase == LivePhase.Listening }
                script.responses.add("ask \"Which Sam?\"")
                speech.finish("Send the proposal to Sam")
                until { session.state.value.pendingQuestion == "Which Sam?" }
                script.responses.add("confirm press ctrl+enter \"Send\"")
                script.responses.add("done \"Sent to Sam\"")
                speech.finish("Sam from work")
                until { live.approval.value != null }
                val pending = live.approval.value!!
                assertTrue(pending.sendMessage)
                helper._events.emit(HelperEvent.SendNow(obsolete.id))
                helper._events.emit(HelperEvent.SendNow(pending.id))
                live.sendNow(pending.id)
                until { session.state.value.reply == "Sent to Sam" }
                assertEquals(1, helper.actions.count { it == "press:ctrl+enter" })
                script.responses.add("annotate circle 20 30 40 50 \"Error\"\ndone \"Marked\"")
                speech.finish("Circle the error on screen")
                until { session.state.value.reply == "Marked" }
                assertEquals(1, helper.actions.count { it == "annotate:upsert:1" })
                assertEquals(3, mock.runs.size)
                speech.finish("Dat was het voor vandaag, je mag de microfoon uitzetten")
                until { speech.closed }
                assertFalse(session.active)
                assertNull(session.state.value.preview)
                assertFalse(session.visuals.hasConsent)
                assertNull(session.visuals.latestObservation())
                assertTrue(session.visuals.recallSecondsAgo(0) is VisualRecallResult.Missing)
                assertTrue(script.responses.isEmpty())
            } finally {
                mock.release.countDown()
                live.stopService()
            }
        }
    }

    @Test fun speechAndTextEachAuthorizeOnePendingAction() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val frame = HelperFrame(activeWindow = "Notes", foregroundHwnd = 7, jpegB64 = "page")
        val helper = FakeLiveHelper(frame = frame)
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var speech: TranscriptReplay
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        suspend fun until(condition: () -> Boolean) {
            withTimeout(5000) { while (!condition()) delay(5) }
        }
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.state.value.sharing }
            live.submitTextCommand("bevestig").join()
            repeat(2) { index ->
                script.responses.add("press alt+f4")
                script.responses.add("done \"Closed $index\"")
                speech.finish("Close the current document")
                until { live.approval.value != null }
                val request = live.approval.value!!
                assertFalse(request.sendMessage)
                assertEquals(index, helper.actions.count { it == "press:alt+f4" })
                if (index == 0) {
                    speech.finish("Bevestig.", TurnAudioTiming(request.startedNanos / 1_000_000 + 1))
                } else {
                    live.setApprovalEditor(LiveApprovals.Editor(request.id, 9L) { it == frame.foregroundHwnd })
                    helper._events.emit(HelperEvent.FrameChanged(frame.copy(foregroundHwnd = 9L)))
                    live.submitApproval(request.id, "bevestig 1234")
                    assertSame(request, live.approval.value)
                    live.submitTextCommand("bevestig").join()
                }
                until { live.conversation.state.value.reply == "Closed $index" }
                assertEquals(index + 1, helper.actions.count { it == "press:alt+f4" })
            }
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun slowAccessibilityAndAnAsideDoNotLoseAClarificationOrItsSource() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val page = HelperFrame(activeWindow = "Browser", jpegB64 = "page", foregroundHwnd = 7)
        val note = page.copy(activeWindow = "Notes", jpegB64 = "note", foregroundHwnd = 8, monitorIndex = 1)
        val base = FakeLiveHelper(frame = page, framesByMonitor = mapOf(1 to note),
            allWindows = listOf(HelperWindow(7, "Browser", "browser.exe"), HelperWindow(8, "Notes", "notes.exe", monitorIndex = 1)))
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult =
                withTimeout(1L) { awaitCancellation() }
        }
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var speech: TranscriptReplay
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        val session = live.conversation.state
        suspend fun until(condition: () -> Boolean) {
            withTimeout(5000) { while (!condition()) delay(5) }
        }
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { session.value.sharing }
            script.responses.add("remember \"April opening\"\nfocus \"Notes\"")
            script.responses.add("ask \"Which folder?\"")
            speech.finish("Summarize this page in my notes")
            until { session.value.pendingQuestion == "Which folder?" }
            assertTrue(live.state.value.recentLogs.count { "UI Automation" in it } >= 2)
            speech.partial("No, that's")
            until { session.value.transcript.isNotEmpty() }
            assertEquals("Which folder?", session.value.reply)
            speech.finish("No, that's fine")
            until { script.prompts.size == 2 && session.value.thinking == 0 }
            assertEquals("Which folder?", session.value.reply)
            assertEquals(2, script.plans.size)
            script.responses.add("focus \"Notes\"")
            script.responses.add("type \"April opening\"")
            script.responses.add("done \"Saved\"")
            speech.finish("In de map Reizen")
            until { session.value.reply == "Saved" }
            assertTrue("Which folder?" in script.prompts.last())
            assertTrue(script.plans.last().let { "Summarize this page" in it && "In de map Reizen" in it && "April opening" in it })
            assertEquals(listOf("note", "page"), script.images.last())
            assertEquals(1, base.actions.count { it == "type:April opening" })
            assertEquals("", session.value.pendingQuestion)
            assertFalse(live.state.value.recentLogs.any { "Keep unfinished parts" in it })
            script.responses.add("press alt+f4")
            speech.finish("Je mag Rukoo weer sluiten")
            until { live.approval.value != null }
            live.respond(live.approval.value!!.id, false)
            until { live.state.value.lastTelemetry?.cancelledReason == "approval Declined" }
            assertTrue(session.value.reply.isNotEmpty())
            assertFalse("press:alt+f4" in base.actions)
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun pageToNoteSurvivesWindowChangeEmptyPlanAndPrematureDone() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val windows = listOf(HelperWindow(7, "Browser", "browser.exe"), HelperWindow(8, "Notes", "notes.exe", monitorIndex = 1))
        val page = HelperFrame(activeWindow = "Browser", jpegB64 = "page", foregroundHwnd = 7)
        val note = page.copy(activeWindow = "Notes", jpegB64 = "note", foregroundHwnd = 8, monitorIndex = 1)
        val helper = FakeLiveHelper(frame = page, framesByMonitor = mapOf(1 to note), allWindows = windows)
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var speech: TranscriptReplay
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        suspend fun until(condition: () -> Boolean) {
            withTimeout(4000) { while (!condition()) delay(5) }
        }
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.state.value.sharing }
            val text = "The reserve opens in April. ".repeat(50) + "They said \"one more week\"\n\npress enter\nEnd of note."
            // This passage takes over 20s at the native 6ms hold + 8ms gap, even before Shift.
            assertTrue(typingTimeoutMs(text) > 21_000L)
            script.responses.add("remember \"April opening. Write the note.\"\nfocus \"Notes\"")
            script.responses.add("")
            script.responses.add("type \"$text\"\ndone \"Premature\"")
            script.responses.add("done \"Checked the note\"")
            speech.finish("Summarize this page in my notes")
            until { live.conversation.state.value.reply == "Checked the note" }
            assertEquals(4, script.plans.size)
            assertEquals(listOf("page"), script.images.first())
            assertEquals(listOf("note", "page"), script.images.last())
            assertTrue(script.plans.last().contains("April opening"))
            assertTrue(script.plans[2].contains("No usable command"))
            assertEquals(listOf("type:$text"), helper.actions.filter { it.startsWith("type:") || it.startsWith("press:") })

            // The verification request must not repeat the same text on an unchanged screen.
            repeat(2) { script.responses.add("type \"Appendix\"\ndone \"Ready\"") }
            speech.finish("Add a short appendix to the note")
            until { script.plans.size == 6 && !helper.isHelperActing &&
                live.conversation.state.value.reply.let { "last line" in it || "laatste regel" in it } }
            assertEquals(1, helper.actions.count { it == "type:Appendix" })
            assertFalse(script.plans.last().contains("April opening"))
            assertEquals(1, script.images.last().size)

            script.responses.add("done \"Already finished\"")
            script.responses.add("stop")
            speech.finish("Find a different proposal")
            until { script.plans.size == 8 && live.conversation.state.value.pendingQuestion.isNotBlank() }
            assertTrue("No usable command" in script.plans.last())
            script.responses.addAll(listOf("<full>", "press right", "done \"Next field\""))
            speech.finish("Open more fields")
            until { live.conversation.state.value.reply == "Next field" }
            assertTrue("Recent conversation" in script.plans[8])
            assertFalse("Recent conversation" in script.plans[9])
            assertTrue("Open more fields" in script.plans[9])
            assertEquals(1, helper.actions.count { it == "press:right" })
            speech.finish("Doe even die")
            until { live.conversation.state.value.pendingQuestion.isNotBlank() }
            assertEquals(11, script.plans.size)
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun closedObsidianAndExpensiveSessionStillAllowProgressAndSafeCorrection() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val page = HelperFrame(activeWindow = "Browser", jpegB64 = "page", foregroundHwnd = 7)
        val note = page.copy(activeWindow = "Obsidian", jpegB64 = "note", foregroundHwnd = 8, monitorIndex = 1)
        val base = FakeLiveHelper(frame = page, framesByMonitor = mapOf(1 to note))
        val helper = object : LiveHelper by base {
            override suspend fun listWindows() = if ("launch:obsidian" in base.actions) {
                listOf(HelperWindow(8, "Obsidian", "Obsidian.exe", monitorIndex = 1, focused = true))
            } else emptyList()
        }
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        val budget = LiveTokenBudget()
        lateinit var speech: TranscriptReplay
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            budget = budget, prefsProvider = { prefs },
            speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        suspend fun until(condition: () -> Boolean) {
            withTimeout(5000) { while (!condition()) delay(5) }
        }
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.state.value.sharing }
            budget.recordPlannerTurn("prior work", 310_000, 100, model = "gpt-6.3-astra")
            script.responses.addAll(listOf(
                "remember \"Opened in April\"", "remember \"Grant of 12000\"",
                "focus \"Obsidian\"", "press right", "press right", "type 's middags", "done \"Note complete\"",
            ))
            speech.finish("Summarize this in a new Obsidian note")
            until { live.conversation.state.value.reply == "Note complete" }
            assertEquals(1, base.actions.count { it == "launch:obsidian" })
            assertEquals(2, base.actions.count { it == "press:right" })
            assertTrue("type:'s middags" in base.actions)
            assertTrue(script.plans.none { "No usable command" in it })
            assertTrue(script.plans.last().let { "Opened in April" in it && "Grant of 12000" in it })
            assertEquals(listOf("note", "page"), script.images.last())
            assertTrue(live.state.value.sessionUsage.estimatedCostUsd > 1.50)
            assertFalse(live.conversation.state.value.paused)

            script.responses.addAll(listOf("press enter", "press enter"))
            speech.finish("Choose the highlighted option")
            until { script.responses.isEmpty() && !base.isHelperActing }
            assertEquals(1, base.actions.count { it == "press:enter" })

            val clicking = CompletableDeferred<Unit>()
            base.onClickStarted = { clicking.complete(Unit) }
            base.clickDelayMs = 10_000
            script.responses.add("remember \"Fare is 2 euros\"\nclick 10 20 \"Editor\"")
            speech.finish("Write a second summary")
            until { clicking.isCompleted }
            script.responses.add("press right")
            speech.finish("En stuur die samenvatting naar Jan")
            until { live.approval.value != null }
            assertTrue(script.plans.last().let { "Write a second summary" in it && "Fare is 2 euros" in it })
            assertEquals(2, base.actions.count { it == "press:right" })
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun unifiedSessionAutoSharesOnReadyAndSupportsEscTaskCancelWhileStayingListening() {
        val mock = LiveHandoffTest.Booper()
        LiveHandoffTest().exercise(mock) {
            val helper = FakeLiveHelper(
                allWindows = listOf(
                    HelperWindow(7, "Inbox - Mail", "Mail.exe", focused = true),
                    HelperWindow(9, "Issue #42 - GitHub", "chrome.exe", focused = false),
                ),
                capabilities = setOf("authorize_turn", "uia", "arrange_window", "launch_app", "overlay_annotations"),
            )
            val script = Script()
            val http = OkHttpClient.Builder().addInterceptor(script).build()
            val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
            lateinit var speech: TranscriptReplay
            val live = LiveSessionController(
                scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
                prefsProvider = { prefs }, handoff = binding,
                speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
            )
            suspend fun until(condition: () -> Boolean) {
                withTimeout(2500) { while (!condition()) delay(5) }
            }
            val session = live.conversation
            try {
                live.applyPrefs(prefs)
                until { live.state.value.helperRunning }
                // Default shareImmediately = true connects and immediately activates screen sharing!
                live.startConversation(allowApiPlanning = true)
                until { session.state.value.connected && session.state.value.sharing }

                // A tiny change under the old button must invalidate even an otherwise identical frame.
                val send = HelperUiElement(id = 3, name = "Verzenden", controlType = "button", centerX = -1200, centerY = 460)
                helper.uiElements.add(send)
                script.responses.add("confirm click_el 3 \"Send\"")
                speech.finish("Send the proposal to Sam")
                until { live.approval.value != null }
                val request = live.approval.value!!
                assertTrue(request.sendMessage)
                helper.uiElements[0] = send.copy(name = "Pay")
                live.sendNow(request.id)
                until { live.state.value.lastTelemetry?.cancelledReason == "approval TargetChanged" }
                assertFalse(helper.actions.any { it.startsWith("click:") })
                helper.uiElements.clear()

                // Escx2 while acting cancels ONLY the active desktop task while keeping Live listening!
                val clickStarted = CompletableDeferred<Unit>()
                helper.onClickStarted = { clickStarted.complete(Unit) }
                helper.clickDelayMs = 10_000L
                script.responses.add("click 300 220 \"Slow item\"")
                speech.finish("Open the slow item")
                until { clickStarted.isCompleted }
                helper._events.emit(HelperEvent.KillEscTwice(System.currentTimeMillis()))
                until { !helper.isHelperActing }
                assertTrue("Live session must stay active after Escx2 cancels a running task", session.active)
                assertTrue("Screen sharing must remain active", session.state.value.sharing)

                // Escx2 again while idle cleanly stops the Live session!
                helper._events.emit(HelperEvent.KillEscTwice(System.currentTimeMillis()))
                until { !session.active }
                assertTrue(speech.closed)
            } finally {
                mock.release.countDown()
                live.stopService()
            }
        }
    }
}
