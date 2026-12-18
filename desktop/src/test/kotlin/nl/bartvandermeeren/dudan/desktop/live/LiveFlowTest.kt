package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Replays final and provisional turns through the controller, without a desktop or a network. */
class LiveFlowTest {
    private suspend fun until(condition: () -> Boolean) = withTimeout(4_000) {
        while (!condition()) delay(5)
    }

    private fun journey(helper: LiveHelper, block: suspend (LiveSessionController, Script, TranscriptReplay) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val script = Script()
            val http = OkHttpClient.Builder().addInterceptor(script).build()
            val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
            lateinit var speech: TranscriptReplay
            val live = LiveSessionController(
                scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
                prefsProvider = { prefs }, targetSelector = LunaTargetSelector(http),
                speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
            )
            try {
                live.applyPrefs(prefs)
                until { live.state.value.helperRunning }
                live.startConversation(allowApiPlanning = true)
                until { live.conversation.state.value.sharing }
                block(live, script, speech)
            } finally {
                live.stopService()
                scope.cancel()
            }
        }

    @Test fun systemPanelHasItsOwnNoticeAndKeepsListeningWithoutSendingAnImage() {
        val base = FakeLiveHelper()
        val helper = object : LiveHelper by base {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame = throw SystemPanelHidden()
        }
        journey(helper) { live, script, speech ->
            speech.finish("Find the invoices that arrived this morning")
            until { live.conversation.state.value.notice == ConversationState.Notice.SystemPanel }
            assertTrue(live.conversation.active)
            assertTrue(live.conversation.state.value.sharing)
            assertTrue(script.plans.isEmpty())
        }
    }

    @Test fun directControlsAreSingleExplicitTargetsOnly() {
        assertEquals("Downloads", directControlName("Dudan, klik op de Downloads."))
        assertEquals("Downloads", directControlName("Can you open Downloads please?"))
        for (text in listOf(
            "Draw a banana", "Open Settings and turn off sound", "Open Mail. Type hello",
            "Open Downloads en verwijder de eerste", "Maak een aap", "Summarize this page in my notes",
        )) assertNull(text, directControlName(text))
        val grammar = LocalCommandGrammar()
        assertNull(grammar.matchAction("Druk op de knop"))
        assertEquals(listOf(LiveCommand.Press("ctrl+tab")), grammar.match("Press ctrl tab"))
        assertEquals(listOf(LiveCommand.Press("ctrl+minus")), grammar.match("Kan je even uitzoomen nu?"))
        val controls = List(60) { HelperUiElement(it, if (it == 45) "Archived notices" else "Other $it") }
        assertEquals("45", controls.forSelection("my archived messages").first().id)
        assertEquals("tldraw", (grammar.matchAction("Open tldraw office") as LocalActionResult.LaunchApp).appId)
    }

    @Test fun partialReadsOnceAndClickRequiresAFinalEvenWhenFocusChanges() {
        val base = FakeLiveHelper(capabilities = setOf("uia", "authorize_turn"))
        val item = HelperUiElement(1, "Downloads", "button", centerX = 330, centerY = 150)
        base.uiElements.add(item)
        var reads = 0
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                reads++
                return base.listUiElements(hwnd, maxElements, timeoutMs)
            }
        }
        base.onClickStarted = { base.uiElements[0] = item.copy(focused = true) }
        journey(helper) { live, script, _ ->
            val session = live.conversation
            session.speech("Click Downloads", false, "click")
            until { reads > 0 }
            assertFalse(base.actions.any { it.startsWith("click:") })
            session.speech("Click Downloads.", true, "click")
            until { live.state.value.lastTelemetry?.route == "uia_exact" }
            assertEquals(2, reads) // Read while speaking, then verify the effect.
            assertEquals(1, base.actions.count { it.startsWith("click:") })
            assertTrue(script.prompts.isEmpty() && script.plans.isEmpty())
            assertEquals(ConversationState.ReplyKind.Completed, session.state.value.replyKind)
        }
    }

    @Test fun aStaleWindowAndDuplicateControlsNeverChooseTheFirstMatch() {
        val base = FakeLiveHelper(capabilities = setOf("uia"))
        var window = 3L
        var now = 0L
        var reads = 0
        val lookup = LiveControlsLookup(object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                reads++
                return UiElementListResult(hwnd = window)
            }
        }) { now }
        runBlocking {
            lookup.prepare(this, "Open Reports")
            yield()
            window = 4L
            assertEquals(4L, lookup.take(window)?.hwnd)
            lookup.prepare(this, "Open Reports")
            yield()
            now += 1_000L
            lookup.take(window)
            assertEquals(4, reads)
        }
        base.uiElements.addAll(listOf(HelperUiElement(1, "Reports"), HelperUiElement(2, "Reports")))
        journey(base) { live, script, speech ->
            script.responses.add("ask \"Which report?\"")
            speech.finish("Click Reports")
            until { live.conversation.state.value.pendingQuestion == "Which report?" }
            assertTrue(script.prompts.isEmpty())
            assertFalse(base.actions.any { it.startsWith("click:") })
        }
    }

    @Test fun unchangedOpenIsCheckedWithoutReplayingEvenIfTheReadOnlyModelSuggestsIt() {
        val base = FakeLiveHelper(capabilities = setOf("uia"))
        base.uiElements.add(HelperUiElement(1, "Reports", "button", centerX = 100, centerY = 200))
        journey(base) { live, script, speech ->
            script.responses.add("click 100 200 \"Reports\"\ndone \"The reports page is still closed.\"")
            speech.finish("Open Reports")
            until { live.conversation.state.value.reply.contains("still closed") }
            assertEquals(ConversationState.ReplyKind.Message, live.conversation.state.value.replyKind)
            assertEquals(1, base.actions.count { it.startsWith("click:") })
            assertEquals(1, script.plans.size)
        }
    }

    @Test fun plannerClicksTheValidatedLinkNextToANonModalWidget() {
        val helper = FakeLiveHelper(capabilities = setOf("uia"))
        helper.uiElements.add(HelperUiElement(17, "Depth profiles", "link", centerX = -1200, centerY = 250, runtimeId = 83))
        helper.uiElements.add(HelperUiElement(19, "Dismiss", "button", layer = 1, dialog = "Consent"))
        journey(helper) { _, script, speech ->
            script.responses.add("click_el 17\ndone \"Depth profiles opened.\"")
            speech.finish("Bring up the depth profiles")
            until { helper.actions.any { it.startsWith("click:") } }
            assertEquals(listOf("click:-1200,250:left:1"), helper.actions.filter { it.startsWith("click:") })
            assertTrue(script.plans.single().contains("Depth profiles"))
        }
    }

    @Test fun aSlowPostClickCheckFallsBackToTheScreenshotWithoutRetryingTheWindow() {
        val base = FakeLiveHelper(capabilities = setOf("uia"))
        base.uiElements.add(HelperUiElement(1, "Contours", "button", centerX = 100, centerY = 200))
        var checks = 0
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                if (base.actions.none { it.startsWith("click:") }) return base.listUiElements(hwnd, maxElements, timeoutMs)
                checks++
                return UiElementListResult(hwnd = 100, timedOut = true, truncated = true)
            }
        }
        journey(helper) { live, script, speech ->
            script.responses.add("done \"The contour map is visible.\"")
            speech.finish("Open Contours")
            until { live.conversation.state.value.reply.contains("contour map") }
            assertEquals(1, checks)
            assertEquals(1, base.actions.count { it.startsWith("click:") })
            assertEquals(1, script.plans.size)
        }
    }

    @Test fun correctionsAndStopPreemptASlowClickLocallyWhileAsidesDoNot() {
        val base = FakeLiveHelper(allWindows = listOf(HelperWindow(7, "Notepad", "notepad.exe")))
        var starts = 0
        base.clickDelayMs = 10_000
        base.onClickStarted = { starts++ }
        journey(base) { live, script, speech ->
            script.responses.add("task \"Open invoices\"\nclick 200 200 \"Invoices\"")
            speech.finish("Find the invoices that arrived this morning")
            until { starts == 1 }
            assertEquals("Open invoices", live.overlay.value?.caption)
            speech.finish("No, that's fine")
            until { script.prompts.size == 2 && live.conversation.state.value.thinking == 0 }
            assertTrue(base.isHelperActing)
            speech.finish("Actually, switch to Notepad.")
            until { base.actions.any { it.startsWith("focus:") } }
            assertEquals(2, script.prompts.size)
            script.responses.add("click 200 200 \"Invoices\"")
            speech.finish("Find yesterday's invoices")
            until { starts == 2 }
            speech.finish("Nee. Wacht.")
            until { !base.isHelperActing }
            assertTrue(live.conversation.active)
            assertEquals(3, script.prompts.size)
            assertFalse(base.actions.any { it.startsWith("click:") })
        }
    }

    @Test fun aRevisedClauseBoundaryDoesNotRepeatAnEarlyStep() {
        val base = FakeLiveHelper()
        val ready = CompletableDeferred<Unit>()
        val helper = object : LiveHelper by base {
            override suspend fun listWindows() = if (ready.isCompleted) {
                listOf(HelperWindow(7, "Notepad", "notepad.exe", focused = true))
            } else base.listWindows()
        }
        journey(helper) { live, script, _ ->
            val session = live.conversation
            session.speech("Open Notepad.", false, "a", earlyActionableClause = "Open Notepad.")
            until { base.actions.any { it == "launch:notepad" } }
            session.speech("Open Notepad and type hello", true, "a")
            delay(100)
            assertFalse(base.actions.any { it.startsWith("type:") })
            ready.complete(Unit)
            until { base.actions.contains("type:hello") }
            assertEquals(1, base.actions.count { it == "launch:notepad" })
            assertTrue(script.prompts.isEmpty())
            assertTrue(script.plans.isEmpty())
        }
    }

    @Test fun anExplicitCompletedSwitchCanInterruptBeforeFinalAndIsNeverRepeated() {
        val base = FakeLiveHelper(allWindows = listOf(HelperWindow(7, "Notepad", "notepad.exe")))
        base.clickDelayMs = 10_000
        var started = false
        base.onClickStarted = { started = true }
        journey(base) { live, script, speech ->
            script.responses.add("click 200 200 \"Invoices\"")
            speech.finish("Find this month's invoices")
            until { started }
            val session = live.conversation
            for (prefix in listOf("No.", "No. That's fine.", "Actually, switch to Not")) {
                session.speech(prefix, false, "change", earlyActionableClause = prefix)
                assertTrue(base.isHelperActing)
            }
            val switch = "Actually, switch to Notepad."
            val clause = BilingualClauseAnalyzer.analyze(switch, isSettling = false).earlyActionableClause
            session.speech(switch, false, "change", earlyActionableClause = clause)
            until { base.actions.any { it.startsWith("focus") } }
            session.speech("Actually switch to Notepad", true, "change")
            yield()
            until { session.state.value.thinking == 0 }
            assertEquals(1, base.actions.count { it.startsWith("focus") })
            assertFalse(base.actions.any { it.startsWith("click:") })
            assertEquals(1, script.prompts.size)
        }
    }

    @Test fun anAcceptedSlowLaunchKeepsTheRestOfTheGoalForTheNextScreen() {
        val base = FakeLiveHelper()
        journey(base) { live, script, _ ->
            script.responses.add("ask \"Is Notepad still starting?\"")
            val session = live.conversation
            session.speech("Open Notepad", false, "slow", earlyActionableClause = "Open Notepad")
            until { base.actions.contains("launch:notepad") }
            session.speech("Open Notepad and type hello", true, "slow")
            until { session.state.value.thinking == 0 && live.state.value.lastTelemetry != null }
            assertEquals(1, base.actions.count { it.startsWith("launch:") })
            assertFalse(base.actions.any { it.startsWith("type:") })
            until { script.plans.isNotEmpty() || session.state.value.pendingQuestion.isNotBlank() }
            val prompt = script.plans.single()
            assertTrue("type hello" in prompt)
            assertTrue("Open Notepad" in prompt && "already accepted" in prompt)
        }
    }

    @Test fun failedLaunchCannotTypeIntoTheOldWindowOrShowSuccess() {
        val base = FakeLiveHelper()
        val helper = object : LiveHelper by base {
            override suspend fun launchApp(target: String, gen: Long?): LaunchAppResult {
                base.launchApp(target, gen)
                return LaunchAppResult(launched = false, target = target)
            }
        }
        journey(helper) { live, script, _ ->
            val session = live.conversation
            session.speech("Open Notepad", false, "a", earlyActionableClause = "Open Notepad")
            until { base.actions.contains("launch:notepad") }
            session.speech("Open Notepad and type hello", true, "a")
            until { session.state.value.thinking == 0 && live.state.value.lastTelemetry != null }
            assertEquals(ConversationState.ReplyKind.Message, session.state.value.replyKind)
            assertEquals(0, live.state.value.lastTelemetry?.commandsRun)
            assertEquals(1, base.actions.count { it.startsWith("launch:") })
            assertFalse(base.actions.any { it.startsWith("type:") })
            assertTrue(script.plans.isEmpty() && script.prompts.isEmpty())
        }
    }

    @Test fun theStreamAndBothApprovalSnapshotsUseOneCaptureProfile() {
        val base = FakeLiveHelper(capabilities = setOf("uia"))
        base.uiElements.add(HelperUiElement(1, "To Sam", "edit"))
        val reads = mutableListOf<Pair<Int, Long>>()
        val stream = CompletableDeferred<Pair<Int, Int>>()
        val snapshots = mutableListOf<Pair<Int, Int>>()
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                reads.add(maxElements to timeoutMs)
                return base.listUiElements(hwnd, maxElements, timeoutMs)
            }

            override suspend fun startStream(maxWidth: Int, quality: Int, intervalMs: Long, ringSeconds: Long) {
                stream.complete(maxWidth to quality)
            }

            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                snapshots.add(maxWidth to quality)
                return base.snapshot(maxWidth, quality, includeWindows, monitor)
            }
        }
        journey(helper) { live, script, speech ->
            script.responses.add("task \"Send proposal to Sam\"\nsay \"The draft is open\"\nconfirm press ctrl+enter \"Send\"")
            script.responses.add("done \"Sent to Sam\"")
            speech.finish("Send the proposal to Sam and please remember my request about the attachment")
            until { live.approval.value != null && stream.isCompleted }
            val request = live.approval.value!!
            assertTrue(request.sendMessage)
            assertTrue("Send proposal to Sam" in request.detail)
            assertTrue("To Sam" in request.detail)
            assertFalse("please remember" in request.detail)
            base._events.emit(HelperEvent.FrameChanged(request.frame!!.copy(frameId = 2)))
            base._events.emit(HelperEvent.SendNow(request.id))
            until { live.conversation.state.value.reply == "Sent to Sam" }
            assertEquals(ConversationState.ReplyKind.Completed, live.conversation.state.value.replyKind)
            assertTrue(snapshots.size >= 2)
            assertEquals(listOf(stream.await()), snapshots.distinct())
            assertTrue(reads.size >= 2 && reads.distinct().size == 1)
            assertEquals(1, base.actions.count { it == "press:ctrl+enter" })
        }
    }

    @Test fun correctionsKeepCompletedStepsAndANewGoalStartsClean() {
        val memory = LiveMemory()
        memory.steer("start", "Write a note about the agenda")
        memory.task.recordInput("launch notepad")
        memory.task.recordInput("type Agenda")
        memory.operator("Wait for the menu")
        val revised = memory.steer("correct", "Put the date below it")!!.instruction
        assertTrue(revised.contains("Already done: launch notepad → type Agenda"))
        memory.steer("start", "Open the calendar")
        assertEquals("", memory.task.progress())
    }

    @Test fun relabelingTheSameClickDoesNotRepeatItOnAnUnchangedScreen() {
        val base = FakeLiveHelper()
        journey(base) { live, script, speech ->
            script.responses.add("click 108 102 \"Reports button\"")
            script.responses.add("click 108 102 \"Reports\"")
            speech.finish("Show me last week's report")
            until { live.conversation.state.value.pendingQuestion.isNotBlank() }
            assertEquals(1, base.actions.count { it.startsWith("click:") })
        }
    }

    @Test fun aStableNamedReturnSwitchesEarlyAndOnlyOnce() {
        assertTrue(LiveSessionController.isSimpleWindowReturn("Ga terug naar de browser."))
        for (phrase in listOf(
            "Niet terug naar de browser", "Typ terug naar de browser", "Don't go back to Chrome",
            "I return to Chrome", "发 terug naar de browser en open mail", "发 terug naar budget",
        )) assertFalse(phrase, LiveSessionController.isSimpleWindowReturn(phrase))
        val base = FakeLiveHelper(allWindows = listOf(
            HelperWindow(1, "Notes", "notepad.exe", focused = true),
            HelperWindow(2, "Zen Browser", "zen.exe"),
        ))
        journey(base) { live, script, _ ->
            val session = live.conversation
            // The bilingual recognizer can revise an isolated first syllable in the final.
            val back = "发 terug naar de browser."
            session.speech(back, false, "return", earlyActionableClause = back)
            until { base.actions.contains("focus_hwnd:2") }
            session.speech("Ga terug naar de browser.", true, "return")
            yield()
            until { session.state.value.thinking == 0 }
            assertEquals(1, base.actions.count { it.startsWith("focus") })
            assertTrue(script.prompts.isEmpty() && script.plans.isEmpty())
        }
    }

    @Test fun aSpokenScreenCorrectionKeepsTheTaskAndMovesTheNextClick() {
        val monitors = listOf(
            HelperMonitor(0, primary = true, width = 1280, height = 720),
            HelperMonitor(1, x = -1280, width = 1280, height = 720),
        )
        val left = HelperFrame(
            monitorIndex = 1, originX = -1280, screenWidth = 1280, screenHeight = 720,
            imageWidth = 1280, imageHeight = 720, jpegB64 = "AA==", activeWindow = "Notes",
        )
        val base = FakeLiveHelper(monitors = monitors, framesByMonitor = mapOf(1 to left))
        journey(base) { live, script, speech ->
            script.responses.add("ask \"Which document?\"")
            speech.finish("Find this week's agenda")
            until { live.conversation.state.value.pendingQuestion.isNotBlank() }
            script.responses.add("click 500 300 \"Agenda\"")
            script.responses.add("done \"Found the agenda\"")
            speech.finish("Nee, het andere scherm")
            until { live.conversation.state.value.reply == "Found the agenda" }
            assertTrue(script.plans[1].contains("Find this week's agenda"))
            assertTrue(script.plans[1].contains("EXCLUDED BY USER"))
            assertEquals(listOf("click:-780,300:left:1"), base.actions.filter { it.startsWith("click:") })
        }
    }

    @Test fun redirectClosesAnSseStreamEvenWhenTheServerStopsResponding() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start(java.net.InetAddress.getLoopbackAddress(), 0)
            val prefs = LivePrefs(openAiApiKey = "fixture", plannerBaseUrl = server.url("/v1").toString())
            val planner = StreamingPlanner(OkHttpClient(), preferWebSocket = false)
            val request = PlannerRequest("Look here", HelperFrame(jpegB64 = "AA==").asMaskedFixture(), emptyList(), emptyList(), 1)
            val running = launch { planner.streamPlan(request, prefs).collect {} }
            assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) })
            withTimeout(1_500L) { running.cancelAndJoin() }
            planner.close()
        }
    }

    @Test fun drawingUsesMappedNativeStrokesThenInspectsTheResult() {
        val base = FakeLiveHelper(capabilities = setOf("stroke", "authorize_turn"))
        journey(base) { live, script, speech ->
            script.responses.add("stroke 100 100 110 120 90 140\nstroke 90 140 100 100\ndone \"Premature\"")
            script.responses.add("done \"Banaan getekend\"")
            speech.finish("Teken een banaan op het canvas")
            until { live.conversation.state.value.reply == "Banaan getekend" }
            assertEquals(listOf("stroke:-2360,200 -2340,240 -2380,280", "stroke:-2380,280 -2360,200"),
                base.actions.filter { it.startsWith("stroke:") })
            assertTrue("stroke x1" in script.plans.first())
            assertEquals(2, script.plans.size)
            assertFalse(base.actions.any { it.startsWith("type:") })
        }
    }
}
