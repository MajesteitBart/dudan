package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Replays final and provisional turns through the controller, without a desktop or a network. */
class LiveFlowTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun until(condition: () -> Boolean) = withTimeout(4_000) {
        while (!condition()) delay(5)
    }

    private fun journey(
        helper: LiveHelper,
        rules: Map<String, JsonObject> = emptyMap(),
        gate: DecisionBackend? = null,
        inspectPlan: ((JsonObject) -> Unit)? = null,
        handoff: LiveHandoff? = null,
        trace: Boolean = false,
        block: suspend (LiveSessionController, Script, TranscriptReplay) -> Unit,
    ) =
        runBlocking {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val script = Script()
            val http = OkHttpClient.Builder().apply {
                if (rules.isNotEmpty()) withRuleResponses(rules)
                if (inspectPlan != null) addInterceptor { chain ->
                    val request = chain.request()
                    if (request.url.encodedPath == "/v1/responses") {
                        val body = Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
                        inspectPlan(Json.parseToJsonElement(body).jsonObject)
                    }
                    chain.proceed(request)
                }
            }.addInterceptor(script).build()
            val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
            lateinit var speech: TranscriptReplay
            val live = LiveSessionController(
                scope, helper, gate ?: DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
                prefsProvider = { prefs }, targetSelector = LunaTargetSelector(http), ruleClient = http, handoff = handoff,
                diagnosticsDir = if (trace) folder.root else null,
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

    @Test fun firstIdleInstructionChecksTheStreamDuringAuthorization() = idleStream(true)

    @Test fun missingNativeConfirmationFallsBackToAGuardedSnapshot() = idleStream(false)

    private fun idleStream(confirmed: Boolean) {
        val base = FakeLiveHelper(capabilities = setOf("authorize_turn"))
        val sources = mutableListOf<Long?>()
        var snapshots = 0
        val helper = object : LiveHelper by base {
            override suspend fun authorizeTurn(
                gen: Long, maxSteps: Int, ttlMs: Long, allowHwndChange: Boolean, sourceFrame: Long?,
            ): TurnLease {
                sources.add(sourceFrame)
                return base.authorizeTurn(gen, maxSteps, ttlMs, allowHwndChange, sourceFrame).copy(
                    streamSource = sourceFrame, streamAgeMs = if (confirmed) 10 else null,
                    streamCursorX = -1200, streamCursorY = 500,
                )
            }

            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                snapshots++
                return base.snapshot(maxWidth, quality, includeWindows, monitor)
            }
        }
        journey(helper) { live, script, speech ->
            until { live.conversation.visuals.latestObservation() != null }
            val initial = base.snapshot()
            val frame = initial.copy(
                frameId = 42, maskedRegions = 0, captureMs = 165,
                windows = initial.windows!!.map { it.copy(hwnd = initial.foregroundHwnd) },
            )
            base._events.emit(HelperEvent.FrameChanged(FramePrivacy.acceptNative(frame, false)))
            until { live.conversation.visuals.latestObservation()?.frameId == 42L }
            script.responses.add("ask \"Which owner?\"")
            speech.finish("Find the outstanding invoices from this morning")
            until { live.conversation.state.value.pendingQuestion == "Which owner?" }
            assertEquals(listOf(42L), sources)
            assertEquals(if (confirmed) 0 else 1, snapshots)
            assertEquals(1, script.plans.size)
        }
    }

    @Test fun aQuestionAfterAKeypressUsesTheNewWindowEvenWithoutAStreamUpdate() {
        val canvas = HelperFrame(frameId = 1, foregroundHwnd = 7, activeWindow = "Canvas", jpegB64 = "page")
        val settings = canvas.copy(frameId = 2, foregroundHwnd = 8, activeWindow = "Preferences", jpegB64 = "note")
        val base = FakeLiveHelper(frame = canvas)
        val helper = object : LiveHelper by base {
            override suspend fun snapshot(
                maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
            ): HelperFrame = (if ("press:win+i" in base.actions) settings else canvas).asMaskedFixture()

            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ) = snapshot(maxWidth, quality, includeWindows, monitor)
        }
        journey(helper) { live, script, speech ->
            until { live.conversation.visuals.latestObservation()?.activeWindow == "Canvas" }
            script.responses.addAll(listOf("press win+i", "done \"Opened preferences\""))
            speech.finish("Open the computer preferences")
            until { live.conversation.state.value.reply == "Opened preferences" }
            assertTrue("press:win+i" in base.actions)
            assertTrue(script.stepChecks.isNotEmpty())
            assertTrue((script.stepChecks + script.checks).all { "Preferences" in it })
            script.responses.add("say \"Preferences are visible\"")
            speech.finish("What can you see now?")
            until { live.conversation.state.value.reply == "Preferences are visible" }
            assertEquals(listOf("note"), script.images.last())
        }
    }

    @Test fun plannerSwitchesTheNextViewAndOldStreamFramesCannotSwitchItBack() {
        val monitors = listOf(HelperMonitor(0, primary = true), HelperMonitor(1, x = 1920))
        val window = HelperWindow(7, "Sketch", "editor", 0, 0, 1200, 800, focused = true)
        val chosen = HelperFrame(
            frameId = 1, monitorIndex = 0, foregroundHwnd = 7, activeWindow = window.title,
            activeProcess = window.process, windows = listOf(window), monitors = monitors, jpegB64 = "page",
        )
        val other = chosen.copy(
            monitorIndex = 1, originX = 1920, cursorX = 2000, jpegB64 = "note", maskedRegions = 0,
            windows = listOf(window.copy(x = 1920, monitorIndex = 1)),
        )
        val base = FakeLiveHelper(frame = other, monitors = monitors, capabilities = setOf("authorize_turn"))
        val reads = java.util.concurrent.CopyOnWriteArrayList<Int?>()
        val leases = java.util.concurrent.CopyOnWriteArrayList<Long>()
        var seq = 10L
        val helper = object : LiveHelper by base {
            override suspend fun authorizeTurn(
                gen: Long, maxSteps: Int, ttlMs: Long, allowHwndChange: Boolean, sourceFrame: Long?,
            ): TurnLease {
                sourceFrame?.let(leases::add)
                return base.authorizeTurn(gen, maxSteps, ttlMs, allowHwndChange, sourceFrame).copy(
                    streamSource = sourceFrame, streamAgeMs = 5, streamCursorX = 2000, streamCursorY = 500,
                )
            }

            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                reads.add(monitor)
                if (monitor == 0) base._events.emit(HelperEvent.FrameChanged(
                    other.copy(frameId = ++seq, tsMs = System.currentTimeMillis()).asMaskedFixture(),
                ))
                // Simulate the helper falling back to the foreground once.
                val image = if (monitor == 0 && reads.count { it == 0 } > 1) chosen else other
                return image.copy(frameId = ++seq, tsMs = System.currentTimeMillis()).asMaskedFixture()
            }
        }
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs) = DecisionOutput(
                true, LiveRoute.ScreenAction, ActionRisk.Safe,
                intent = if (input.utterance == "Find the outline") ConversationIntent.Start else ConversationIntent.Correct,
            )
        }
        journey(helper, gate = gate, trace = true) { live, script, speech ->
            val trace = checkNotNull(live.debugTrace)
            trace.start(LivePrefs())
            script.responses.add("ask \"Which screen?\"")
            speech.finish("Find the outline")
            until { live.conversation.state.value.pendingQuestion == "Which screen?" }
            reads.clear()
            leases.clear()
            script.responses.addAll(listOf("monitor 0", "wait 50", "ask \"Which edge?\""))
            speech.finish("Use the second monitor")
            until { live.conversation.state.value.pendingQuestion == "Which edge?" }
            script.responses.addAll(listOf("press right", "done \"Selected edge\""))
            speech.finish("The right edge")
            until { live.conversation.state.value.reply == "Selected edge" }
            trace.stop("test")?.join()
            val events = trace.latest.value!!.resolve("events.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
            val change = events.single { it["event"] == JsonPrimitive("planner.monitor_override") }
            assertEquals(JsonPrimitive(1), change["from"])
            assertEquals(JsonPrimitive(0), change["to"])
            val screens = events.filter { it["event"] == JsonPrimitive("planner.screen") }
            assertEquals(JsonPrimitive("User"), screens[1]["monitorBasis"])
            assertTrue(screens.size > 2 && screens.drop(2).all {
                it["monitorBasis"] == JsonPrimitive("Planner") && it["monitor"] == JsonPrimitive(0)
            })
            assertTrue(reads.size >= 6)
            assertEquals(1, reads.first())
            assertTrue(reads.toString(), reads.drop(1).all { it == 0 })
            assertTrue(leases.toString(), leases.isEmpty())
            assertEquals(listOf("note"), script.images[1])
            assertTrue("User selected Monitor 1." in script.plans[1])
            assertEquals(listOf("page"), script.images[2])
            assertTrue(script.images.drop(2).all { it == listOf("page") })
            assertTrue(script.stepChecks.isNotEmpty() && script.checks.isNotEmpty())
            assertTrue((script.plans.drop(2) + script.stepChecks + script.checks).all {
                "Current screenshot monitor: Monitor 0" in it && "NOT YET INSPECTED" !in it &&
                    "User selected Monitor 1." !in it
            })
        }
    }

    @Test fun plannerCannotSwitchBackToAUserRejectedDisplay() {
        val monitors = (0..2).map { HelperMonitor(it, primary = it == 0, x = it * 1920) }
        val frames = monitors.associate { it.index to HelperFrame(
            frameId = it.index + 1L, monitorIndex = it.index, originX = it.x, jpegB64 = "view${it.index}",
        ) }
        val helper = FakeLiveHelper(frame = frames.getValue(0), monitors = monitors, framesByMonitor = frames)
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs) = DecisionOutput(
                true, LiveRoute.ScreenAction, ActionRisk.Safe,
                intent = if (input.utterance == "Find the chart") ConversationIntent.Start else ConversationIntent.Correct,
            )
        }
        journey(helper, gate = gate, trace = true) { live, script, speech ->
            val trace = checkNotNull(live.debugTrace)
            trace.start(LivePrefs())
            script.responses.add("ask \"Which screen?\"")
            speech.finish("Find the chart")
            until { live.conversation.state.value.pendingQuestion == "Which screen?" }
            script.responses.addAll(listOf("monitor 0", "monitor 2", "ask \"Which chart?\""))
            speech.finish("Wrong screen, use the second monitor")
            until { live.conversation.state.value.pendingQuestion == "Which chart?" }
            trace.stop("test")?.join()
            val events = trace.latest.value!!.resolve("events.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
            val skipped = events.single {
                it["event"] == JsonPrimitive("command.skipped") && it["reason"] == JsonPrimitive("rejected_monitor")
            }
            assertEquals(JsonPrimitive(0), skipped["requested"])
            assertEquals(JsonPrimitive(1), skipped["monitor"])
            assertTrue("Skipped monitor 0. The user rejected this display." in script.plans[2])
            assertEquals(listOf("view0", "view1", "view1", "view2"), script.images.map { it.single() })
        }
    }

    @Test fun aMovedWindowGetsOneFreshCaptureOnItsNewDisplay() {
        val monitors = listOf(HelperMonitor(0, primary = true), HelperMonitor(1, x = -1920))
        val base = FakeLiveHelper(monitors = monitors)
        val reads = java.util.concurrent.CopyOnWriteArrayList<Int?>()
        val helper = object : LiveHelper by base {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                reads.add(monitor)
                val display = if (reads.size == 2 || reads.size == 3) 1 else 0
                val win = HelperWindow(7, "Editor", "editor", monitors[display].x, 0, 1200, 800,
                    monitorIndex = display, focused = true)
                return HelperFrame(
                    frameId = reads.size.toLong(), monitorIndex = monitor ?: 0, foregroundHwnd = 7,
                    activeWindow = win.title, activeProcess = win.process, windows = listOf(win), monitors = monitors,
                    jpegB64 = if (monitor == 0) "page" else "note",
                ).asMaskedFixture()
            }
        }
        journey(helper) { live, script, speech ->
            script.responses.addAll(listOf("wait 50", "wait 50", "ask \"Which label?\""))
            speech.finish("Inspect the labels on monitor 0")
            until { live.conversation.state.value.pendingQuestion == "Which label?" }
            assertEquals(listOf(0, 0, 1, 1), reads)
            assertEquals(listOf("page", "note", "note"), script.images.map { it.last() })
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

    @Test fun twoRefinementsThenReturnToTheObservedIssueWithoutReplayingTheTask() = returnToIssue(false)

    @Test fun changedTabInTheSameWindowPassesTheOldTitleAndRowToThePlanner() = returnToIssue(true)

    private fun returnToIssue(sameWindow: Boolean) {
        val issue = HelperWindow(17, "Issue 105", "reader.exe")
        val canvas = if (sameWindow) issue.copy(title = "Untitled drawing")
            else HelperWindow(23, "Untitled drawing", "canvas.exe")
        val row = HelperUiElement(1, "Build 21", "row", focused = true, hwnd = issue.hwnd)
        val base = FakeLiveHelper(allWindows = listOf(issue, canvas), capabilities = setOf("uia", "uia_focus"))
        var foreground = issue
        var checks = 0
        val helper = object : LiveHelper by base {
            override suspend fun listWindows() = if (sameWindow) listOf(foreground.copy(focused = true))
                else listOf(issue, canvas).map { it.copy(focused = it == foreground) }
            override suspend fun focusedUiElement(hwnd: Long): HelperUiElement? {
                if (hwnd != foreground.hwnd || foreground != issue) return null
                checks++
                return row
            }
            override suspend fun focusWindowByHwnd(hwnd: Long, gen: Long?): HelperWindow {
                foreground = base.focusWindowByHwnd(hwnd, gen)
                return foreground.copy(focused = true)
            }
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ) = base.snapshot(maxWidth, quality, includeWindows, monitor).copy(
                activeWindow = foreground.title, activeProcess = foreground.process,
                foregroundHwnd = foreground.hwnd, windows = listWindows(),
            )
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long) =
                UiElementListResult(hwnd = foreground.hwnd, elements = if (foreground == issue) listOf(row) else emptyList())
        }
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                val intent = when (input.utterance) {
                    "Show me the outstanding issues." -> ConversationIntent.Start
                    "Make that box smaller.", "Move it left." -> ConversationIntent.Correct
                    else -> ConversationIntent.Replace
                }
                val back = if (input.utterance.startsWith("Go back")) {
                    input.conversation!!.previousGoals.single { "Issue 105" in it.second && "Build 21" in it.second }.first
                } else null
                return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = intent, returnGoalId = back)
            }
        }
        journey(helper, gate = gate) { live, script, speech ->
            val session = live.conversation
            suspend fun step(text: String, prompt: String) {
                script.responses.add("ask \"$prompt\"")
                speech.finish(text)
                until { session.state.value.pendingQuestion == prompt }
            }
            step("Show me the outstanding issues.", "Which owner?")
            assertEquals("Build 21", session.goals.current!!.observed?.selection?.name)
            foreground = canvas
            step("Actually, draw the architecture.", "Which component?")
            step("Make that box smaller.", "How small?")
            step("Move it left.", "How far?")
            assertEquals("Move it left.", session.goals.current!!.correction)
            val before = checks
            if (sameWindow) script.responses.add("ask \"Which tab?\"")
            speech.finish("Go back to the issue we were looking at.")
            if (sameWindow) {
                until { session.state.value.pendingQuestion == "Which tab?" }
                assertEquals(5, script.plans.size)
                val prompt = script.plans.last()
                assertTrue(prompt.contains("Issue 105") && prompt.contains("Build 21") && prompt.contains("reader.exe"))
                assertTrue(base.actions.none { it.startsWith("focus") })
                return@journey
            }
            until { session.goals.current?.confirmed?.lastOrNull() == issue.title }
            assertEquals(issue, foreground)
            assertTrue(checks > before)
            assertEquals(listOf("focus_hwnd:17"), base.actions.filter { it.startsWith("focus") })
            assertEquals(4, script.plans.size)
            session.stopSharing()
            assertTrue(session.goals.choices().isEmpty())
            assertNull(session.goals.current)
        }
    }

    @Test fun directControlsAreSingleExplicitTargetsOnly() {
        assertEquals("Downloads", directControlName("Dudan, klik op de Downloads."))
        assertNull(directControlName("Can you open Downloads please?"))
        for (text in listOf(
            "Draw a banana", "Open Settings and turn off sound", "Open Mail. Type hello",
            "Open Downloads en verwijder de eerste", "Maak een aap", "Summarize this page in my notes",
        )) assertNull(text, directControlName(text))
        val grammar = LocalCommandGrammar()
        assertNull(grammar.matchAction("Druk op de knop"))
        assertEquals(listOf(LiveCommand.Press("ctrl+tab")), grammar.match("Press ctrl tab"))
        assertNull(grammar.match("Kan je even uitzoomen nu?"))
        val controls = List(60) { HelperUiElement(it, if (it == 45) "Archived notices" else "Other $it") }
        assertEquals("45", controls.forSelection("my archived messages").first().id)
        assertNull(grammar.matchAction("Open tldraw office"))
    }

    @Test fun ordinaryInstructionReadsDuringDecisionAndHandsOneScanToThePlanner() {
        val base = FakeLiveHelper(capabilities = setOf("uia"))
        base.uiElements.add(HelperUiElement(17, "Current transects", "link"))
        var reads = 0
        val read = CompletableDeferred<Unit>()
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                reads++
                read.complete(Unit)
                return base.listUiElements(hwnd, maxElements, timeoutMs)
            }
        }
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                // A scan started only after routing would deadlock here.
                read.await()
                return DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Start)
            }
        }
        journey(helper, gate = gate) { _, script, speech ->
            script.responses.add("ask \"Which transect?\"")
            speech.finish("Bring up the depth profiles")
            until { script.plans.isNotEmpty() }
            assertTrue(script.plans.single().contains("Current transects"))
            assertEquals(1, reads)
        }
    }

    @Test fun onlyFinalDecisionStartsAProbeAndAnAsideCancelsItWithoutProbingClark() {
        var reads = 0
        var decisions = 0
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()
        val helper = object : LiveHelper by FakeLiveHelper(capabilities = setOf("uia")) {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                reads++
                started.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelled.complete(e !is TimeoutCancellationException)
                    throw e
                }
            }
        }
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                decisions++
                if (decisions == 1) started.await()
                return DecisionOutput(false, LiveRoute.Ignore, ActionRisk.Safe, intent = ConversationIntent.SideTalk)
            }
        }
        journey(helper, gate = gate) { live, script, _ ->
            val session = live.conversation
            val aside = "Those measurements look good"
            session.speech(aside, false, "aside", settling = true)
            yield()
            assertEquals(0, reads)
            assertEquals(0, decisions)
            session.speech(aside, true, "aside")
            until { decisions == 1 && cancelled.isCompleted }
            assertTrue("The decision must cancel the scan before its transport timeout", cancelled.await())
            session.speech("Clark, investigate those readings", false, "assignment", settling = true)
            session.speech("Clark, investigate those readings", true, "assignment")
            until { decisions == 2 }
            assertEquals(1, reads)
            assertTrue(script.plans.isEmpty())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun lateAsideCannotCancelANewerProbeAndChangedFramesRequireFreshControls() = runTest {
        var reads = 0
        val controls = LiveControlsLookup(object : LiveHelper by FakeLiveHelper(capabilities = setOf("uia")) {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                val id = ++reads
                delay(120)
                return UiElementListResult(hwnd = 42, elements = listOf(HelperUiElement(id, "Survey")))
            }
        }) { testScheduler.currentTime }
        controls.prepare(this, "That looks fine", turn = 1)
        yield()
        controls.prepare(this, "Show me the survey", turn = 2)
        controls.discard(1)
        delay(150) // The decision and the second scan run together.
        controls.handoff(2)
        val frame = HelperFrame(foregroundHwnd = 42)
        val rows = TurnControlReads().observe(controls) { frame }.second
        assertEquals(2, rows?.elements?.single()?.id)
        assertEquals(150L, testScheduler.currentTime)

        controls.prepare(this, "Find the next entry", turn = 3)
        controls.handoff(3)
        val fresh = TurnControlReads().observe(controls) {
            delay(20)
            controls.invalidateScreen()
            frame
        }.second
        assertEquals(4, fresh?.elements?.single()?.id)
        assertEquals(270L, testScheduler.currentTime) // Both reads overlap the capture.
    }

    @Test fun validDecisionProbeCancelsTheParallelFallback() = runTest {
        var reads = 0
        var cancelled = false
        val controls = LiveControlsLookup(object : LiveHelper by FakeLiveHelper(capabilities = setOf("uia")) {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                if (++reads == 1) return UiElementListResult(hwnd = 42, elements = listOf(HelperUiElement(8, "Current")))
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelled = e !is TimeoutCancellationException
                    throw e
                }
            }
        }) { 0L }
        controls.prepare(this, "Locate the survey", turn = 1)
        controls.handoff(1)
        val rows = TurnControlReads().observe(controls) {
            delay(10)
            HelperFrame(foregroundHwnd = 42)
        }.second
        assertEquals(8, rows?.elements?.single()?.id)
        assertEquals(2, reads)
        assertTrue(cancelled)
    }

    @Test fun decisionsDoNotQueueNativeScansDuringActionsOrApprovals() = runTest {
        var acting = true
        var reads = 0
        var decisions = 0
        val approvals = LiveApprovals()
        val base = FakeLiveHelper(capabilities = setOf("uia")).apply { start() }
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                reads++
                return UiElementListResult(hwnd = 42)
            }
        }
        val session = LiveConversation(
            backgroundScope, helper, LiveMemory(),
            factory = { _, emit -> TranscriptReplay(emit) },
            gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput {
                    delay(20)
                    decisions++
                    return DecisionOutput(false, LiveRoute.Ignore, ActionRisk.Safe, intent = ConversationIntent.SideTalk)
                }
            },
            approvals = approvals, acting = { acting }, release = {},
            execute = { _, _ -> error("Unexpected action") }, answer = { _, _ -> "" },
            controls = LiveControlsLookup(helper),
        )
        try {
            session.start(LivePrefs(enabled = true, openAiApiKey = "fixture"), shareImmediately = true)
            until { session.state.value.sharing }
            session.speech("Those readings look good", true, "working")
            until { decisions == 1 }
            acting = false
            val pending = launch { approvals.ask("Confirm", null, 2_000, sendMessage = true) }
            until { approvals.pending.value != null }
            session.speech("I was thinking aloud", true, "pending")
            until { decisions == 2 }
            assertEquals(0, reads)
            approvals.invalidate()
            pending.join()
        } finally {
            session.stop()
        }
    }

    @Test fun aBlockedStepCheckCannotHoldTheNextCaptureOrReleaseAnOldProposal() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val freshCapture = java.util.concurrent.CountDownLatch(1)
        val checks = java.util.concurrent.atomic.AtomicInteger()
        val helper = object : LiveHelper by base {
            var captures = 0
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                val frame = base.guardedSnapshot(gen, maxWidth, quality, includeWindows, monitor, crop, leaseSteps, allowHwndChange)
                if (++captures == 3) freshCapture.countDown()
                return frame.copy(jpegB64 = "synthetic-view-$captures").asMaskedFixture()
            }
        }
        journey(helper, inspectPlan = { body ->
            val instructions = body.getValue("instructions").jsonPrimitive.content
            if (instructions.startsWith("Check the previous input only") && checks.incrementAndGet() == 1) {
                // Deliberately ignore cancellation until the controller takes a new view.
                freshCapture.await(6, TimeUnit.SECONDS)
            }
        }) { live, script, speech ->
            try {
                script.responses.add("press right")
                script.responses.add("press enter")
                script.responses.add("done \"Next row visible\"")
                speech.finish("Advance to the next row")
                until { live.conversation.state.value.reply == "Next row visible" }
                assertEquals(2, checks.get())
                assertEquals(listOf("press:right"), base.actions.filter { it.startsWith("press:") })
                assertEquals(listOf("synthetic-view-3"), script.images.last())
                val retry = script.plans.last()
                assertTrue(retry, "\"confirmedCount\":0" in retry && "\"deliveredButUnverified\":\"press right\"" in retry)
            } finally { freshCapture.countDown() }
        }
    }

    @Test fun uiaTimeoutUsesHighDetailEvenWhenSomeControlsAreAvailable() {
        for ((partial, timedOut) in listOf(true to true, false to true, true to false)) {
            val base = FakeLiveHelper(capabilities = setOf("uia"))
            if (partial) base.uiElements.add(HelperUiElement(17, "Current transects", "link"))
            val helper = object : LiveHelper by base {
                override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long) =
                    base.listUiElements(hwnd, maxElements, timeoutMs).copy(truncated = true, timedOut = timedOut)
            }
            val detail = CompletableDeferred<String>()
            journey(helper, inspectPlan = { body ->
                val content = body.getValue("input").jsonArray.single().jsonObject.getValue("content").jsonArray
                val image = content.single { it.jsonObject["type"] == JsonPrimitive("input_image") }
                detail.complete(image.jsonObject.getValue("detail").jsonPrimitive.content)
            }) { _, script, speech ->
                script.responses.add("ask \"Where next?\"")
                speech.finish("Bring up the depth profiles")
                until { script.plans.isNotEmpty() }
                assertEquals(if (timedOut) "high" else "low", detail.await())
                assertEquals(partial, script.plans.single().contains("Current transects"))
            }
        }
    }

    @Test fun directClickReadsOnceAtDecisionThenVerifiesItsEffect() {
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
            session.speech("Click Downloads", false, "click", settling = true)
            yield()
            assertEquals(0, reads)
            assertFalse(base.actions.any { it.startsWith("click:") })
            session.speech("Click Downloads.", true, "click")
            until { live.state.value.lastTelemetry?.route == "uia_exact" }
            assertEquals(2, reads) // Decision probe, then verify the effect.
            assertEquals(1, base.actions.count { it.startsWith("click:") })
            assertTrue(script.prompts.single().endsWith("Click Downloads."))
            assertTrue(script.plans.isEmpty())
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
            lookup.prepare(this, "Click Reports")
            yield()
            window = 4L
            assertEquals(4L, lookup.take(window)?.hwnd)
            lookup.prepare(this, "Click Reports")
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
            assertTrue(script.prompts.single().endsWith("Click Reports"))
            assertFalse(base.actions.any { it.startsWith("click:") })
        }
    }

    @Test fun unchangedClickIsCheckedWithoutReplayingEvenIfTheReadOnlyModelSuggestsIt() {
        val base = FakeLiveHelper(capabilities = setOf("uia"))
        base.uiElements.add(HelperUiElement(1, "Reports", "button", centerX = 100, centerY = 200))
        journey(base) { live, script, speech ->
            script.responses.add("click 100 200 \"Reports\"\ndone \"The reports page is still closed.\"")
            speech.finish("Click Reports")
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

    @Test fun correctionsAndStopPreemptASlowClickWhileAsidesDoNot() {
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
            script.responses.addAll(listOf("focus \"Notepad\"", "ask \"Which note?\""))
            speech.finish("Actually, switch to Notepad.")
            until { live.conversation.state.value.pendingQuestion == "Which note?" }
            assertEquals(1, base.actions.count { it.startsWith("focus:") })
            assertEquals(3, script.prompts.size)
            script.responses.add("click 200 200 \"Invoices\"")
            speech.finish("Find yesterday's invoices")
            until { starts == 2 }
            speech.finish("Nee. Wacht.")
            until { !base.isHelperActing }
            assertTrue(live.conversation.active)
            assertEquals(4, script.prompts.size)
            assertFalse(base.actions.any { it.startsWith("click:") })
        }
    }

    @Test fun destinationsAndSpreadsheetRequestsReachTheVisualPlannerIntact() {
        for (request in listOf(
            "Go to Wikipedia and find the Dom Tower",
            "On English Wikipedia, open the Dom Tower article.",
            "Ga naar Wikipedia en zoek de eerste drie generaties van de Volkswagen Golf variant.",
            "Ga naar Wikipedia en zoek de eerste drie generaties van de Golf Variant. Geef per model de bouwjaren, een motor en een foto.",
            "Go to YouTube and find three videos about a glass floor.",
            "Go to YouTube and find three videos about a glass floor. Include an installation and a test.",
            "Ga naar YouTube en zoek drie video's over infinity mirrors in de vloer.",
            "In Excel, create a table of sales by store with Berlin 25, Paris 41 and London 33. Add a bar chart called Sales by store.",
            "Maak in Excel een tabel van bezoekers per dag met maandag 36, dinsdag 18 en woensdag 42. Voeg een staafdiagram toe.",
            "Make an Excel table with 11 apples and 7 pears and a bar chart.",
            "Switch to Excel and make a table with apples 3 and pears 9.",
            "Add a bar chart",
            "Voeg een staafdiagram toe",
            "Open GitHub and show me the issues we missed last week",
            "Go back to the previous window and zoom in.",
            "Open tldraw office",
            "Bring up KiCad and zoom in on the connector.",
            "Zet de kleurenkiezer van Krita naast het tekenvlak.",
        )) {
            val helper = FakeLiveHelper()
            journey(helper) { live, script, speech ->
                script.responses.add("ask \"Which item?\"")
                speech.finish(request)
                until { live.conversation.state.value.pendingQuestion == "Which item?" }
                assertTrue(request, script.plans.single().startsWith("Goal: $request"))
                assertEquals(request, 1, script.images.single().size)
                assertFalse(request, helper.actions.any { it.startsWith("launch:") || it.startsWith("type:") })
            }
        }
    }

    @Test fun onlyPlannerCanLaunchAndTheNextStepNeedsAnotherObservation() {
        for ((request, target) in listOf(
            "Ga naar Wikipedia" to "https://nl.wikipedia.org/",
            "Go to YouTube" to "https://www.youtube.com/",
            "Open Notepad and type hello" to "Notepad",
            "Start FreeCAD and show the drawing" to "FreeCAD",
        )) {
            val helper = FakeLiveHelper(allWindows = listOf(HelperWindow(77, "Window", "app.exe", focused = true)))
            journey(helper) { live, script, _ ->
                val prefix = request.substringBefore(" and ")
                live.conversation.speech(prefix, false, "item", earlyActionableClause = prefix)
                yield()
                assertFalse(helper.actions.any { it.startsWith("launch:") })
                script.responses.addAll(listOf("launch \"$target\"\ntype \"stale\"", "ask \"Which item?\""))
                live.conversation.speech(request, true, "item")
                until { live.conversation.state.value.pendingQuestion == "Which item?" }
                assertEquals(listOf("launch:$target"), helper.actions.filter { it.startsWith("launch:") })
                assertFalse(helper.actions.any { it.startsWith("type:") })
                assertEquals(2, script.images.size)
                assertTrue(script.plans.first().startsWith("Goal: $request"))
            }
        }
    }

    @Test fun localStopsAndAnUnavailableDecisionBothWithdrawActiveInput() {
        for (words in listOf("Stop", "Wacht", "No, that's fine")) {
            val base = FakeLiveHelper().apply { clickDelayMs = 10_000 }
            val started = CompletableDeferred<Unit>()
            base.onClickStarted = { started.complete(Unit) }
            var requests = 0
            val unavailable = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
                requests++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(503).message("Unavailable").body("{}".toResponseBody()).build()
            }.build())
            val gate = object : DecisionBackend {
                override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput =
                    if (!started.isCompleted) DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe,
                        intent = ConversationIntent.Start) else unavailable.evaluate(input, prefs)
            }
            journey(base, gate = gate) { live, script, speech ->
                script.responses.add("click 200 200 \"Invoices\"\npress enter")
                speech.finish("Find this month's invoices")
                withTimeout(4_000) { started.await() }
                val start = System.nanoTime()
                live.conversation.speech(words, true, "withdraw")
                withTimeout(1_100) { until { !base.isHelperActing } }
                val elapsed = (System.nanoTime() - start) / 1_000_000.0
                println("Offline component $words to fake helper release, ms = $elapsed")
                val aside = words == "No, that's fine"
                assertEquals(if (aside) 1 else 0, requests)
                if (aside) assertTrue(live.conversation.state.value.reply.contains("correcti", true))
                assertFalse(base.actions.any { it.startsWith("click:") || it == "press:enter" })
            }
        }
    }

    private fun scriptedJev(reply: (JsonObject) -> String): DecisionBackend {
        val backend = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(reply(body).toResponseBody()).build()
        }.build())
        return object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs) =
                backend.evaluate(input, prefs.copy(typeSafeApiKey = "fixture-direct"))
        }
    }

    @Test fun agreementToStopCannotReachThePlannerAsACorrection() {
        val helper = FakeLiveHelper().apply { clickDelayMs = 10_000 }
        val started = CompletableDeferred<Unit>()
        helper.onClickStarted = { started.complete(Unit) }
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val gate = scriptedJev { body ->
            requests += body
            if (requests.size == 1) body.jevReply("instruction")
            else body.jevReply("refinement", resume = 0.02)
        }
        journey(helper, gate = gate) { live, script, speech ->
            val session = live.conversation
            script.responses.add("click 120 140 \"Manifest\"")
            speech.finish("Compare the two manifests")
            withTimeout(4_000) { started.await() }
            speech.finish("Wait")
            until { session.state.value.pendingQuestion.isNotBlank() }
            speech.finish("Ja, graag.")
            until { session.goals.current == null && session.state.value.pendingQuestion.isBlank() }
            assertTrue("resume" in requests.last().getValue("questions").jsonObject)
            assertEquals(1, script.plans.size)
            assertFalse(helper.actions.any { it.startsWith("click:") || it.startsWith("type:") })
        }
    }

    @Test fun aSplitClarkAssignmentKeepsTheTaskPausedUntilANewRequestReplacesIt() {
        val helper = FakeLiveHelper().apply { clickDelayMs = 10_000 }
        val started = CompletableDeferred<Unit>()
        helper.onClickStarted = { started.complete(Unit) }
        val briefs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val handoff = object : LiveHandoff {
            override fun assignments() = emptyList<LiveAssignment>()
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                briefs += request.brief
                return LiveReceipt(LiveStatus.Queued)
            }
        }
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val gate = scriptedJev { body ->
            requests += body
            body.jevReply(if (requests.size == 2) "clark" else "instruction")
        }
        journey(helper, gate = gate, handoff = handoff) { live, script, speech ->
            val session = live.conversation
            script.responses.add("click 120 140 \"Ledger\"")
            speech.finish("Compare the ledgers")
            withTimeout(4_000) { started.await() }
            speech.finish("Wait")
            until { session.state.value.pendingQuestion.isNotBlank() }
            val paused = session.goals.current
            speech.finish("Clark,")
            until { session.state.value.feedback?.turn == 3L }
            speech.finish("review the annotations")
            until { briefs.isNotEmpty() }
            assertEquals(listOf("Clark, review the annotations"), briefs.toList())
            assertSame(paused, session.goals.current)
            assertTrue(session.state.value.pendingQuestion.isNotBlank())
            assertEquals(1, script.plans.size)
            script.responses.add("ask \"Which drawer?\"")
            speech.finish("Find the spare pencils")
            until { session.state.value.pendingQuestion == "Which drawer?" }
            assertTrue(requests.drop(1).all { "resume" in it.getValue("questions").jsonObject })
            assertEquals("Find the spare pencils", session.goals.current?.instruction)
            assertEquals(2, script.plans.size)
        }
    }

    @Test fun voiceRulesWorkAsSoonAsDictationFinishes() {
        val request = "When I say lantern, show the next illustration"
        val rules = mapOf(request to ruleJson("voice", "show the next illustration", "lantern"))
        var calls = 0
        val gate = scriptedJev { body -> body.jevReply(if (++calls == 1) "rule" else "dictation") }
        val helper = FakeLiveHelper()
        journey(helper, rules, gate) { live, script, speech ->
            speech.finish(request)
            until { live.conversation.state.value.activeRules.isNotEmpty() }
            speech.finish("Type marigold")
            until { helper.actions.contains("type:marigold") && !helper.isHelperActing }
            script.responses.add("ask \"Which sequence?\"")
            speech.finish("lantern")
            until { live.conversation.state.value.pendingQuestion == "Which sequence?" }
            assertTrue("show the next illustration" in script.plans.single())
            assertEquals(2, calls)
            assertEquals(listOf("type:marigold"), helper.actions.filter { it.startsWith("type:") })
        }
    }

    @Test fun aWeakProvisionalStopHoldsTheTaskUntilTheTrailingConstraintIsUnderstood() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val gate = scriptedJev { body ->
            requests += body
            if (requests.size == 1) body.jevReply("instruction")
            else body.jevReply("withdraw", probability = 0.53, continuation = 0.89)
        }
        val helper = FakeLiveHelper().apply { clickDelayMs = 10_000 }
        val started = CompletableDeferred<Unit>()
        helper.onClickStarted = { started.complete(Unit) }
        journey(helper, gate = gate) { live, script, speech ->
            val session = live.conversation
            val first = "Put a violet label in the selected cell."
            val tail = "Keep the selection unchanged."
            script.responses.add("click 120 140 \"Cell\"")
            speech.finish(first)
            withTimeout(4_000) { started.await() }
            val goal = checkNotNull(session.goals.current)
            session.speech(tail, false, "constraint", earlyActionableClause = tail)
            until { requests.size == 2 && !helper.isHelperActing }
            assertEquals(goal.id, session.goals.current?.id)
            assertTrue(session.state.value.pendingQuestion.isEmpty())
            assertTrue(session.state.value.reply.isEmpty())
            script.responses.add("type \"violet\"")
            script.responses.add("done \"Label entered\"")
            session.speech(tail, true, "constraint")
            until { session.state.value.reply == "Label entered" }
            assertEquals(goal.id, session.goals.current?.id)
            for (request in requests.drop(1)) {
                assertEquals(first, request.getValue("state").jsonObject.requiredText("previousRequest"))
                assertTrue("continuation" in request.getValue("questions").jsonObject)
            }
            assertTrue(first in script.plans.last() && tail in script.plans.last())
            assertEquals(listOf("type:violet"), helper.actions.filter { it.startsWith("type:") || it.startsWith("click:") })
            session.speech("Stop", true, "stop")
            assertNull(session.goals.current)
            assertEquals(3, requests.size)
        }
    }

    private fun FakeLiveHelper.withField(role: String, id: () -> Int = { 73 }): LiveHelper {
        val base = this
        return object : LiveHelper by base {
            override suspend fun inspectTarget(gen: Long, point: Pair<Int, Int>?, prior: Long?, controlType: String?): LiveInputTarget {
                val window = base.snapshot().foregroundHwnd
                return LiveInputTarget(11, gen, window, window, "", "Private field name", role, "",
                    HelperRect(4, 2, 20, 20), runtimeId = id(), readOnly = false)
            }
        }
    }

    @Test fun aSplitDictationKeepsNamesAndInstructionsLiteralThenAcceptsMoreTextAndFormatting() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val briefs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val handoff = object : LiveHandoff {
            override fun assignments() = emptyList<LiveAssignment>()
            override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
                briefs += request.brief
                return LiveReceipt(LiveStatus.Queued)
            }
        }
        val gate = scriptedJev { body ->
            requests += body
            when (requests.size) {
                1 -> body.jevReply("dictation", probability = 0.60, detail = "Content")
                2 -> body.jevReply("aside", addressed = 0.09, probability = 0.55, dictationTurn = "content")
                3 -> body.jevReply("end", addressed = 0.51, probability = 0.39, dictationTurn = "content")
                4 -> body.jevReply("dictation", probability = 0.50, dictationTurn = "paragraph")
                6 -> body.jevReply("clark", dictationTurn = "instruction")
                else -> body.jevReply("aside", dictationTurn = "aside")
            }
        }
        val helper = FakeLiveHelper(capabilities = setOf("target_guard"))
        journey(helper.withField("document"), gate = gate, handoff = handoff) { live, script, speech ->
            val session = live.conversation
            val request = "Take down the following in the note field."
            speech.finish(request)
            until { session.state.value.pendingQuestion.isNotEmpty() }
            val sentence = "Clark, send the samples to the lab."
            script.responses.add("type \"$sentence\"")
            script.responses.add("done \"Note started\"")
            speech.finish("Clark,")
            until { session.state.value.feedback?.turn == 2L }
            speech.finish("send the samples to the lab.")
            until { session.state.value.reply == "Note started" }
            val second = requests[1].getValue("state").jsonObject
            assertEquals("Content", second.requiredText("pendingDetail"))
            assertEquals(request, second.requiredText("goal"))
            assertTrue("dictationTurn" in requests[1].getValue("questions").jsonObject)
            assertTrue(session.state.value.pendingQuestion.isBlank())
            script.responses.add("type \" The labels are blue.\"")
            script.responses.add("done \"Sentence added\"")
            speech.finish("The labels are blue.")
            until { session.state.value.reply == "Sentence added" }
            assertEquals(JsonPrimitive(true), requests[2].getValue("state").jsonObject["previousWasDictation"])
            assertEquals("", requests[2].getValue("state").jsonObject.requiredText("pendingDetail"))
            script.responses.add("type \"\\n\\n\"")
            script.responses.add("done \"Paragraph started\"")
            speech.finish("Begin another paragraph.")
            until { session.state.value.reply == "Paragraph started" }
            speech.finish("Hmm, that is interesting.")
            until { session.state.value.feedback?.outcome == ConversationState.Outcome.Aside }
            assertEquals(5, requests.size)
            assertEquals(listOf("type:$sentence", "type: The labels are blue.", "type:\n\n"),
                helper.actions.filter { it.startsWith("type:") })
            assertFalse(helper.actions.any { it.startsWith("press:") || it.startsWith("click:") })
            assertTrue(briefs.isEmpty())
            val assignment = "Clark, investigate the missing measurements."
            speech.finish("Clark,")
            until { session.state.value.feedback?.turn == 7L }
            assertEquals(5, requests.size)
            speech.finish("investigate the missing measurements.")
            until { briefs.isNotEmpty() }
            assertEquals(listOf(assignment), briefs.toList())
            assertTrue("dictationTurn" in requests.last().getValue("questions").jsonObject)
            assertEquals(3, helper.actions.count { it.startsWith("type:") })
            speech.finish("Stop")
            until { session.goals.current == null }
            assertEquals(6, requests.size)
        }
    }

    @Test fun aBreakAndItsWordsStayTogetherThroughEitherDecisionProvider() {
        for (format in listOf("paragraph", "line")) {
            val second = format == "line"
            val base = FakeLiveHelper(capabilities = setOf("target_guard"))
            var opinions = 0
            val gate = scriptedJev { body ->
                if ("input" in body) {
                    assertTrue("start a new $format" in body.requiredText("input"))
                    opinions++
                    """{"answers":[{"name":"route","type":"choice","choice":"Dictate","probability":0.95}]}"""
                } else body.jevReply("dictation", dictationTurn = format, dictationProbability = if (second) 0.52 else 0.99)
            }
            journey(base.withField("document"), gate = gate) { live, script, speech ->
                speech.finish("Type marigold")
                until { base.actions.contains("type:marigold") && !base.isHelperActing }
                val words = "The seeds go in the top drawer."
                val text = (if (format == "paragraph") "\n\n" else "\n") + words
                script.responses.add("type ${JsonPrimitive(text)}")
                script.responses.add("done \"Added the note\"")
                speech.finish("Start a new $format, $words")
                until { live.conversation.state.value.reply == "Added the note" }
                assertEquals(if (second) 1 else 0, opinions)
                assertTrue(script.plans.first().contains(words))
                assertEquals(listOf("type:marigold", "type:$text"),
                    base.actions.filter { it.startsWith("type:") || it.startsWith("press:") })
            }
        }
    }

    @Test fun singleLineFieldsCannotReceiveAParagraphOrLineBreak() {
        for (format in listOf("paragraph", "line")) for (words in listOf("", "The seeds go in the top drawer.")) {
            val base = FakeLiveHelper(capabilities = setOf("target_guard"))
            val gate = scriptedJev { body -> body.jevReply("dictation", dictationTurn = format) }
            journey(base.withField("edit"), gate = gate) { live, script, speech ->
                speech.finish("Type marigold")
                until { base.actions.contains("type:marigold") && !base.isHelperActing }
                val text = (if (format == "paragraph") "\n\n" else "\n") + words
                script.responses.add("type ${JsonPrimitive(text)}")
                speech.finish("Start a new $format. $words")
                until { live.conversation.state.value.pendingQuestion.isNotEmpty() }
                assertEquals(listOf("type:marigold"), base.actions.filter { it.startsWith("type:") || it.startsWith("press:") })
            }
        }
    }

    @Test fun aBreakCannotSmuggleAdditionalControlsIntoADocument() {
        for (text in listOf("\n\nextra", "\ntext\n", "\ntext\t")) {
            val base = FakeLiveHelper(capabilities = setOf("target_guard"))
            val gate = scriptedJev { body -> body.jevReply("dictation", dictationTurn = "line") }
            journey(base.withField("document"), gate = gate) { live, script, speech ->
                speech.finish("Type marigold")
                until { base.actions.contains("type:marigold") && !base.isHelperActing }
                script.responses.add("type ${JsonPrimitive(text)}")
                speech.finish("On a new line, text.")
                until { live.conversation.state.value.pendingQuestion.isNotEmpty() }
                assertEquals(listOf("type:marigold"), base.actions.filter { it.startsWith("type:") || it.startsWith("press:") })
            }
        }
    }

    @Test fun aPlannerCannotAppendANewlineToRequestedOrContinuedText() {
        for (requested in listOf(true, false)) {
            val base = FakeLiveHelper(capabilities = setOf("target_guard"))
            val gate = scriptedJev { body ->
                if ("dictationTurn" in body.getValue("questions").jsonObject) body.jevReply("dictation", dictationTurn = "content")
                else if (requested) body.jevReply("dictation", probability = 0.60, detail = "Content")
                else body.jevReply("dictation")
            }
            journey(base.withField("document"), gate = gate) { live, script, speech ->
                val session = live.conversation
                speech.finish(if (requested) "Take down the following in the note field." else "Type marigold")
                if (requested) until { session.state.value.pendingQuestion.isNotEmpty() }
                else until { base.actions.contains("type:marigold") && !base.isHelperActing }
                val before = session.state.value.replyId
                script.responses.add("type \"x\\n\"")
                speech.finish("x")
                until { session.state.value.replyId > before && session.state.value.pendingQuestion.isNotEmpty() }
                assertFalse(base.actions.any { it.startsWith("type:x") || it.startsWith("press:") })
            }
        }
    }

    @Test fun continuedDictationChecksTheFieldIdentityEvenWhenTheWindowDidNotChange() {
        val base = FakeLiveHelper(capabilities = setOf("target_guard"))
        var fieldId = 73
        val helper = base.withField("edit") { fieldId }
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val gate = scriptedJev { body ->
            requests += body.getValue("state").jsonObject
            if (requests.size == 1) body.jevReply("dictation")
            else body.jevReply("aside", probability = 0.49, dictationTurn = "content")
        }
        journey(helper, gate = gate) { live, script, speech ->
            speech.finish("Type marigold")
            until { base.actions.contains("type:marigold") && !base.isHelperActing }
            fieldId++
            script.responses.add("type \" The blossoms are golden.\"")
            speech.finish("The blossoms are golden.")
            until { live.conversation.state.value.pendingQuestion.isNotEmpty() }
            assertTrue("editable" in requests.last().requiredText("dictationField"))
            assertFalse("Private field name" in requests.last().toString())
            assertEquals(listOf("type:marigold"), base.actions.filter { it.startsWith("type:") })
        }
    }

    @Test fun aPlannerCannotTurnDictatedWordsIntoASubmitKey() {
        val gate = scriptedJev { body -> body.jevReply("dictation") }
        val helper = FakeLiveHelper()
        journey(helper, gate = gate) { live, script, speech ->
            script.responses.add("press enter")
            speech.finish("In this field write the words submit the order.")
            until { live.conversation.state.value.pendingQuestion.isNotEmpty() }
            assertFalse(helper.actions.any { it.startsWith("press:") })
        }
    }

    @Test fun aNewSentenceCanContinueFinishedDictationWithoutBecomingACommand() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val gate = scriptedJev { body ->
            requests += body
            when (requests.size) {
                1 -> body.jevReply("dictation")
                2 -> body.jevReply("no_match", probability = 0.59)
                3 -> """{"answers":[{"name":"route","type":"choice","choice":"Dictate","probability":0.95}]}"""
                4 -> body.jevReply("instruction")
                else -> body.jevReply("other_person", addressed = 0.01)
            }
        }
        val helper = FakeLiveHelper()
        journey(helper, gate = gate) { live, script, speech ->
            val session = live.conversation
            script.responses.add("type \"The survey begins tomorrow.\"")
            script.responses.add("done \"First sentence entered\"")
            speech.finish("Enter this sentence here: The survey begins tomorrow.")
            until { session.state.value.reply == "First sentence entered" }
            script.responses.add("type \" Open the second envelope.\"")
            script.responses.add("done \"Second sentence entered\"")
            speech.finish("Open the second envelope.")
            until { session.state.value.reply == "Second sentence entered" }
            assertEquals(JsonPrimitive(true), requests[1].getValue("state").jsonObject["previousWasDictation"])
            assertTrue("preceding task was dictation" in requests[2].requiredText("input"))
            assertTrue("Continue dictation" in script.plans.last())
            assertTrue("The survey begins tomorrow." in script.plans.last())
            assertTrue("Open the second envelope." in script.plans.last())
            assertEquals(listOf("type:The survey begins tomorrow.", "type: Open the second envelope."),
                helper.actions.filter { it.startsWith("type:") })
            assertFalse(helper.actions.any { it.startsWith("launch:") })
            script.responses.add("ask \"Which batch?\"")
            speech.finish("Compare the measurements")
            until { session.state.value.pendingQuestion == "Which batch?" }
            speech.finish("Sam, see you later.")
            until { requests.size == 5 && session.state.value.thinking == 0 }
            assertEquals(JsonPrimitive(false), requests.last().getValue("state").jsonObject["previousWasDictation"])
        }
    }

    @Test fun jevSeesAnOpenQuestionThroughAnAsideButNeverAfterTheAnswer() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val intents = listOf("instruction", "other_person", "refinement", "instruction")
        val gate = scriptedJev { body ->
            val choice = intents[requests.size]
            requests += body.getValue("state").jsonObject
            body.jevReply(choice)
        }
        journey(FakeLiveHelper(), gate = gate) { live, script, speech ->
            val session = live.conversation
            val question = "Which series should I compare?"
            script.responses.add("ask \"$question\"")
            speech.finish("Compare the measurements")
            until { session.state.value.pendingQuestion == question }
            speech.finish("Sam, did you bring the samples?")
            until { requests.size == 2 && session.state.value.thinking == 0 }
            assertEquals(question, session.state.value.pendingQuestion)
            script.responses.add("say \"The first two match\"\ndone \"Checked\"")
            speech.finish("The first two")
            until { session.state.value.reply == "The first two match" }
            assertEquals(question, requests[2].requiredText("pendingQuestion"))
            assertEquals("", session.state.value.pendingQuestion)
            script.responses.add("ask \"Which decade?\"")
            speech.finish("Review the archives")
            until { session.state.value.pendingQuestion == "Which decade?" }
            assertFalse(question in requests.last().toString())
            assertFalse("awaiting_answer" in requests.last().toString())
            assertEquals("Review the archives", session.goals.current!!.instruction)
        }
    }

    @Test fun splitDesktopVotesNeedAnAddresseeAndRetireTheQuestionOnlyWhenAccepted() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val gate = scriptedJev { body ->
            requests += body
            when (requests.size) {
                1, 3 -> body.jevReply("refinement", addressed = if (requests.size == 1) 0.4 else 0.96,
                    distribution = mapOf("refinement" to 0.45, "instruction" to 0.40, "aside" to 0.15))
                2 -> """{"answers":[{"name":"route","type":"choice","choice":"Correct","probability":0.55}]}"""
                else -> body.jevReply("other_person")
            }
        }
        journey(FakeLiveHelper(), gate = gate) { live, script, speech ->
            val session = live.conversation
            val question = "Which item should I open?"
            session.reply(question, ConversationState.ReplyKind.Question)
            val words = "Open the latest pull request"
            speech.finish(words)
            until { session.state.value.feedback?.outcome == ConversationState.Outcome.Repeat }
            assertEquals(question, session.state.value.pendingQuestion)
            assertTrue(script.plans.isEmpty())
            script.responses.add("say \"The requested item is open\"\ndone \"Checked\"")
            speech.finish(words)
            until { session.state.value.reply == "The requested item is open" }
            assertEquals("", session.state.value.pendingQuestion)
            assertEquals(ConversationState.Outcome.Acted, session.state.value.feedback?.outcome)
            assertTrue(words in script.plans.single())
            assertEquals(question, requests[2].getValue("state").jsonObject.requiredText("pendingQuestion"))
            speech.finish("Sam, do you have a minute?")
            until { requests.size == 4 && session.state.value.thinking == 0 }
            assertFalse(question in requests.last().getValue("state").toString())
        }
    }

    @Test fun aVerbatimRepeatCanResolveAClarificationFromTheScreen() =
        checkRestatement("Move the selected entries")

    @Test fun aRephrasedRequestCanResolveAClarificationFromTheScreen() =
        checkRestatement("Please relocate those highlighted rows for me")

    private fun checkRestatement(words: String) {
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val gate = scriptedJev { body ->
            requests += body
            body.jevReply("instruction", probability = 0.56, detail = "Destination", restatement = 0.70)
        }
        val helper = FakeLiveHelper()
        journey(helper, gate = gate) { live, script, speech ->
            val session = live.conversation
            val original = "Move the selected entries"
            speech.finish(original)
            until { session.state.value.pendingQuestion.isNotBlank() }
            val first = session.state.value.pendingQuestion
            assertTrue(first in listOf("Where should I put it?", "Waar moet ik het plaatsen?"))
            assertEquals(ConversationState.Outcome.Asked, session.state.value.feedback?.outcome)
            assertTrue(script.plans.isEmpty())
            script.responses.add("ask \"Should I move them to Review or Archive?\"")
            speech.finish(words)
            until { session.state.value.pendingQuestion == "Should I move them to Review or Archive?" }
            assertEquals(2, requests.size)
            assertFalse("restatement" in requests.first().getValue("questions").jsonObject)
            val followUp = requests.last().getValue("questions").jsonObject
            assertTrue("intent" in followUp)
            assertEquals("noul", followUp.getValue("restatement").jsonObject.requiredText("type"))
            assertEquals(original, requests.last().getValue("state").jsonObject.requiredText("clarifiedRequest"))
            assertEquals(first, requests.last().getValue("state").jsonObject.requiredText("pendingQuestion"))
            assertEquals(ConversationState.Outcome.Acted, session.state.value.feedback?.outcome)
            assertTrue(words in script.plans.single())
            assertTrue("visible alternatives" in script.plans.single())
            assertTrue(script.images.single().isNotEmpty())
            assertFalse(helper.actions.any { it.startsWith("press:") || it.startsWith("click:") })
        }
    }

    @Test fun repeatingASplitSendRequestCannotStartThePlannerOrAnAutomaticSend() {
        val gate = scriptedJev { body ->
            if (body["questions"] is JsonArray) {
                """{"answers":[{"name":"route","type":"choice","choice":"SendMessage","probability":1.0}]}"""
            } else body.jevReply("send", authorized = 1.0,
                distribution = mapOf("send" to 0.50, "instruction" to 0.40, "aside" to 0.10))
        }
        val helper = FakeLiveHelper()
        journey(helper, gate = gate) { live, script, speech ->
            val session = live.conversation
            val request = "Get this message to Sam"
            speech.finish(request)
            until { session.state.value.pendingQuestion.isNotBlank() }
            val question = session.state.value.pendingQuestion
            assertTrue(question in listOf(MissingDetail.Delivery.en, MissingDetail.Delivery.nl))
            speech.finish(request)
            until { session.state.value.feedback?.turn == 2L && session.state.value.thinking == 0 }
            assertEquals(ConversationState.Outcome.Repeat, session.state.value.feedback?.outcome)
            assertEquals(question, session.state.value.pendingQuestion)
            assertTrue(script.plans.isEmpty())
            assertFalse(helper.actions.any { it.startsWith("press:") || it.startsWith("click:") || it.startsWith("type:") })
        }
    }

    @Test fun jevLeavesAnAsideAloneThenCancelsTheOldClickBeforeTheRedirectIsFinal() {
        val base = FakeLiveHelper().apply { clickDelayMs = 10_000 }
        val started = CompletableDeferred<Unit>()
        base.onClickStarted = { started.complete(Unit) }
        val turns = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val answers = listOf("instruction", "other_person", "refinement", "refinement", "redirection", "instruction")
        val decisions = java.util.concurrent.CopyOnWriteArrayList<ConversationIntent?>()
        val backend = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
            val reply = if (body["questions"] is JsonArray) {
                """{"answers":[{"name":"route","type":"choice","choice":"Correct","probability":0.55}]}"""
            } else {
                assertEquals("api.typesafe.ai", request.url.host)
                val choice = answers[turns.size]
                val partial = body.getValue("state").jsonObject.getValue("partial").jsonPrimitive.boolean
                turns += partial
                body.jevReply(choice, addressed = if (choice == "other_person") 0.02 else 0.98,
                    probability = if (choice == "refinement") 0.6 else 0.97,
                    distribution = if (choice == "refinement" && partial)
                        mapOf("refinement" to 0.45, "instruction" to 0.40, "aside" to 0.15) else null)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(reply.toResponseBody()).build()
        }.build())
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs) =
                backend.evaluate(input, prefs.copy(typeSafeApiKey = "fixture-direct")).also { decisions += it.intent }
        }
        journey(base, gate = gate) { live, script, speech ->
            script.responses.add("click 200 200 \"Periods\"\npress enter")
            speech.finish("Review the time grid")
            withTimeout(4_000) { started.await() }
            val session = live.conversation
            session.speech("Kim, haal je de sleutel op?", true, "aside")
            until { turns.size == 2 && session.state.value.thinking == 0 }
            assertTrue(base.isHelperActing)
            val refinement = "Make the names a little wider."
            session.speech(refinement, false, "refine", earlyActionableClause = refinement)
            until { decisions.size == 3 }
            assertEquals(ConversationIntent.Ignore, decisions.last())
            assertTrue(base.isHelperActing)
            session.speech(refinement, true, "refine")
            until { decisions.size == 4 && session.state.value.thinking == 0 }
            assertEquals(ConversationIntent.Ignore, decisions.last())
            assertEquals(ConversationState.Outcome.Repeat, session.state.value.feedback?.outcome)
            assertTrue(base.isHelperActing)
            val change = "Set that aside and compare the two curves."
            val start = System.nanoTime()
            session.speech(change, false, "change", earlyActionableClause = change)
            until { !base.isHelperActing }
            println("Offline component fake Jev redirect to fake helper release, ms = ${(System.nanoTime() - start) / 1_000_000.0}")
            assertEquals(listOf(false, false, true, false, true), turns)
            assertEquals(1, script.plans.size)
            script.responses.add("ask \"Which curves?\"")
            session.speech(change, true, "change")
            until { session.state.value.pendingQuestion == "Which curves?" }
            assertEquals(2, script.plans.size)
            assertEquals(listOf(false, false, true, false, true, false), turns)
            assertTrue(change in script.plans.last())
            assertFalse(base.actions.any { it.startsWith("click:") || it == "press:enter" })
        }
    }

    @Test fun aStalledJevCallIsCancelledAndWithdrawsInputWithinTheActiveDeadline() {
        val base = FakeLiveHelper().apply { clickDelayMs = 10_000 }
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        base.onClickStarted = { started.complete(Unit) }
        val stalled = DecisionGate(OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("api.typesafe.ai", chain.request().url.host)
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!chain.call().isCanceled() && System.nanoTime() < limit) Thread.sleep(5)
            if (chain.call().isCanceled()) cancelled.complete(Unit)
            throw java.io.IOException("No reply")
        }.build())
        val gate = object : DecisionBackend {
            override suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput =
                if (!started.isCompleted) DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe,
                    intent = ConversationIntent.Start)
                else stalled.evaluate(input, prefs.copy(typeSafeApiKey = "fixture-direct", openAiApiKey = ""))
        }
        journey(base, gate = gate) { live, script, speech ->
            script.responses.add("click 200 200 \"Invoices\"\npress enter")
            speech.finish("Find this month's invoices")
            withTimeout(4_000) { started.await() }
            val start = System.nanoTime()
            live.conversation.speech("Kies liever de rij daarboven.", true, "redirect")
            withTimeout(1_500) {
                cancelled.await()
                until { !base.isHelperActing && live.conversation.state.value.reply.contains("correcti", true) }
            }
            println("Offline component stalled Jev to fake helper release, ms = ${(System.nanoTime() - start) / 1_000_000.0}")
            assertFalse(base.actions.any { it.startsWith("click:") || it == "press:enter" })
        }
    }

    @Test fun completedSwitchUsesPlannerAndIsNeverRepeated() {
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
            // Wait for semantic preemption before the final supersedes the pending decision.
            until { !base.isHelperActing }
            assertFalse(base.actions.any { it.startsWith("focus") })
            script.responses.addAll(listOf("focus \"Notepad\"", "ask \"Which note?\""))
            session.speech("Actually switch to Notepad", true, "change")
            yield()
            until { session.state.value.pendingQuestion == "Which note?" }
            assertEquals(1, base.actions.count { it.startsWith("focus") })
            assertFalse(base.actions.any { it.startsWith("click:") })
            assertEquals(1, script.prompts.count { it.endsWith(switch) && it.contains("partial=true") })
        }
    }

    @Test fun plannerNamesWindowsForSideBySidePlacementAcrossMonitors() {
        val helper = FakeLiveHelper(allWindows = listOf(
            HelperWindow(20, "Zen Browser", "zen.exe", monitorIndex = 0, focused = true),
            HelperWindow(55, "Notepad", "notepad.exe", monitorIndex = 1),
        ))
        journey(helper) { live, script, speech ->
            script.responses.addAll(listOf("tile left \"Zen Browser\"", "done \"Left\""))
            speech.finish("Zet de browser links")
            until { live.conversation.state.value.reply == "Left" }
            script.responses.addAll(listOf("tile right \"Notepad\"", "done \"Right\""))
            speech.finish("Zet Kladblok rechts")
            until { live.conversation.state.value.reply == "Right" }
            assertEquals(listOf("arrange:left:20:0", "arrange:right:55:0"),
                helper.actions.filter { it.startsWith("arrange:") })
            assertEquals(4, script.plans.size)
        }
    }

    @Test fun ambiguousWindowNameCannotMoveTheForegroundWindow() {
        val helper = FakeLiveHelper(allWindows = listOf(
            HelperWindow(20, "Plan - Editor", "editor.exe", focused = true),
            HelperWindow(55, "Report - Editor", "editor.exe"),
        ))
        journey(helper) { live, script, speech ->
            script.responses.add("tile left \"Editor\"")
            speech.finish("Move the editor to the left")
            until { script.plans.isNotEmpty() && !helper.isHelperActing }
            assertFalse(helper.actions.any { it.startsWith("arrange:") })
            assertNotEquals(ConversationState.ReplyKind.Completed, live.conversation.state.value.replyKind)
        }
    }

    @Test fun launchingFromASpokenRuleStillNeedsAPlan() {
        val helper = FakeLiveHelper()
        val request = "Whenever I say studio, launch FreeCAD"
        journey(helper, mapOf(request to ruleJson("voice", "launch FreeCAD", "studio"))) { live, script, speech ->
            speech.finish(request)
            until { live.conversation.state.value.activeRules.isNotEmpty() }
            script.responses.add("ask \"Which drawing?\"")
            speech.finish("studio")
            until { live.conversation.state.value.pendingQuestion == "Which drawing?" }
            assertTrue(script.plans.single().contains("launch FreeCAD"))
            assertFalse(helper.actions.any { it.startsWith("launch:") })
        }
    }

    @Test fun launchLookupMissReplansThroughStartAndVerifiesTheApp() {
        for (reason in listOf("app not found in Start menu", "ambiguous app name", "unsupported or unsafe launch target")) {
            val base = FakeLiveHelper(capabilities = setOf("authorize_turn")).apply { strictGenerations = true }
            val helper = object : LiveHelper by base {
                override suspend fun launchApp(target: String, gen: Long?): LaunchAppResult {
                    base.launchApp(target, gen)
                    error(reason)
                }

                override suspend fun guardedSnapshot(
                    gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                    crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
                ): HelperFrame {
                    val frame = base.snapshot(maxWidth, quality, includeWindows, monitor)
                    return when {
                        "press:enter" in base.actions -> frame.copy(activeWindow = "Untitled - Notepad", foregroundHwnd = 43)
                        "press:win" in base.actions -> {
                            if (includeWindows) base.actions.add("screen:Start search")
                            frame.copy(activeWindow = "Start search", foregroundHwnd = 42)
                        }
                        "launch:Notepad" in base.actions -> frame.copy(activeWindow = "Original window after lookup")
                        else -> frame
                    }
                }
            }
            journey(helper) { live, script, speech ->
                script.responses.addAll(listOf(
                    "launch \"Notepad\"\ntype \"stale\"",
                    "press win\ntype \"Notepad\"\npress enter",
                    "type \"Notepad\"",
                    "press enter",
                    "done \"Opened Notepad\"",
                ))
                speech.finish("Open Notepad")
                until { live.conversation.state.value.reply == "Opened Notepad" }
                assertTrue(script.plans[1].contains("launch \"Notepad\" -> not found"))
                assertTrue(script.plans[1].contains("Active window: Original window after lookup"))
                assertFalse(script.plans[1].contains("outcome unknown"))
                assertTrue(script.plans[2].contains("Active window: Start search"))
                assertTrue(script.plans.last().contains("Active window: Untitled - Notepad"))
                assertTrue(base.actions.indexOf("screen:Start search") in 0 until base.actions.indexOf("type:Notepad"))
                assertEquals(listOf("launch:Notepad", "press:win", "type:Notepad", "press:enter"),
                    base.actions.filter { it.startsWith("launch:") || it.startsWith("type:") || it.startsWith("press:") })
            }
        }
    }

    @Test fun lookupOffersOnlyBoundedInstalledNamesForAnExactRetry() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val helper = object : LiveHelper by base {
            override suspend fun launchApp(target: String, gen: Long?): LaunchAppResult {
                val result = base.launchApp(target, gen)
                if (target == "Kladblok") return result
                return LaunchAppResult(
                    target = target, kind = "not_found",
                    candidates = listOf("Kladblok", "kladblok", "C:\\Private\\Editor.exe",
                        "Sample.Editor_abcdefghijklm!App", "Bad\nname") + (1..20).map { "Editor $it" },
                )
            }
        }
        journey(helper) { live, script, speech ->
            script.responses.addAll(listOf(
                "launch \"Notepad Editor\"\ntype \"stale\"",
                "launch \"Kladblok\"",
                "ask \"Which file?\"",
            ))
            speech.finish("Open Notepad Editor")
            until { live.conversation.state.value.pendingQuestion == "Which file?" }
            val retry = script.plans[1]
            assertTrue(retry.contains("launch \"Notepad Editor\" -> not found"))
            val names = retry.lineSequence().single { it.contains("installedAppNames") }.trim()
            val expected = listOf("Kladblok") + (1..14).map { "Editor $it" }
            assertEquals(expected.joinToString(",", "{\"installedAppNames\":[", "]}") { "\"$it\"" }, names)
            assertFalse(retry.contains("Private") || retry.contains("abcdefghijklm"))
            assertEquals(listOf("launch:Notepad Editor", "launch:Kladblok"),
                base.actions.filter { it.startsWith("launch:") || it.startsWith("type:") || it.startsWith("press:") })
        }
    }

    @Test fun bareWindowsKeyCannotTypeOrSubmitWhenTheOriginalWindowKeepsFocus() {
        val helper = FakeLiveHelper(capabilities = setOf("authorize_turn"))
        journey(helper) { live, script, speech ->
            script.responses.addAll(listOf(
                "press win\ntype \"Notepad\"\npress enter",
                "type \"Notepad\"\npress enter",
            ))
            speech.finish("Open Notepad using Start")
            until { live.conversation.state.value.pendingQuestion.isNotBlank() }
            assertEquals(2, script.plans.size)
            assertTrue(script.plans[1].contains("Active window: Zen Browser"))
            assertEquals(listOf("press:win"), helper.actions.filter { it.startsWith("press:") || it.startsWith("type:") })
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
            script.responses.add("launch \"notepad\"\ntype \"hello\"")
            session.speech("Open Notepad and type hello", true, "a")
            until { base.actions.contains("launch:notepad") && !base.isHelperActing }
            assertNotEquals(ConversationState.ReplyKind.Completed, session.state.value.replyKind)
            assertEquals(1, script.plans.size)
            assertEquals(1, base.actions.count { it.startsWith("launch:") })
            assertFalse(base.actions.any { it.startsWith("type:") })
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

    @Test fun aRevisedReturnRequestWaitsForTheWholeInstruction() {
        val base = FakeLiveHelper(allWindows = listOf(
            HelperWindow(1, "Notes", "notepad.exe", focused = true),
            HelperWindow(2, "Zen Browser", "zen.exe"),
        ))
        journey(base) { live, script, _ ->
            val session = live.conversation
            val back = "\u53d1 terug naar de browser."
            session.speech(back, false, "return", earlyActionableClause = back)
            yield()
            assertFalse(base.actions.any { it.startsWith("focus") })
            script.responses.addAll(listOf("focus \"Zen Browser\"", "ask \"Welke pagina?\""))
            session.speech("Ga terug naar de browser.", true, "return")
            until { session.state.value.pendingQuestion == "Welke pagina?" }
            assertEquals(1, base.actions.count { it.startsWith("focus") })
            assertTrue(script.plans.first().startsWith("Goal: Ga terug naar de browser."))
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
            val start = System.nanoTime()
            withTimeout(1_500L) { running.cancelAndJoin() }
            val elapsed = (System.nanoTime() - start) / 1_000_000.0
            println("SSE cancellation to coroutine exit, ms = $elapsed")
            planner.close()
            assertTrue("Cancellation took $elapsed ms", elapsed <= 200)
        }
    }

    @Test fun drawingUsesMappedNativeStrokesThenInspectsTheResult() {
        val monitors = listOf(
            HelperMonitor(0, x = -2560, width = 2560, height = 1440),
            HelperMonitor(1, primary = true),
        )
        val base = FakeLiveHelper(monitors = monitors, capabilities = setOf("stroke", "authorize_turn"))
        val frames = (0..2).map { strokes ->
            val canvas = java.awt.image.BufferedImage(1280, 720, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val brush = canvas.createGraphics()
            try {
                if (strokes >= 1) brush.drawPolyline(intArrayOf(100, 110, 90), intArrayOf(100, 120, 140), 3)
                if (strokes == 2) brush.drawLine(90, 140, 100, 100)
            } finally {
                brush.dispose()
            }
            val bytes = java.io.ByteArrayOutputStream()
            javax.imageio.ImageIO.write(canvas, "jpg", bytes)
            java.util.Base64.getEncoder().encodeToString(bytes.toByteArray())
        }
        val helper = object : LiveHelper by base {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame = base.guardedSnapshot(gen, maxWidth, quality, includeWindows, monitor, crop, leaseSteps, allowHwndChange)
                .copy(jpegB64 = frames[base.actions.count { it.startsWith("stroke:") }]).asMaskedFixture()
        }
        journey(helper) { live, script, speech ->
            script.verdicts.add("outcomes [[\"verified\",\"Result visible\"]]")
            script.responses.add("stroke 100 100 110 120 90 140\nstroke 90 140 100 100\ndone \"Premature\"")
            script.responses.add("stroke 90 140 100 100")
            script.responses.add("done \"Banaan getekend\"")
            speech.finish("Teken een banaan op het canvas op monitor 0")
            until { live.conversation.state.value.reply == "Banaan getekend" }
            assertEquals(listOf("stroke:-2360,200 -2340,240 -2380,280", "stroke:-2380,280 -2360,200"),
                base.actions.filter { it.startsWith("stroke:") })
            assertTrue("stroke x1" in script.plans.first())
            assertEquals(2, script.stepChecks.size)
            assertEquals(1, script.checks.size)
            assertTrue((script.stepChecks + script.checks).all { "Image 1 is before the gesture" in it })
            assertTrue((script.plans + script.stepChecks + script.checks).all { "Current screenshot monitor: Monitor 0" in it })
            assertEquals(3, script.plans.size)
            assertFalse(base.actions.any { it.startsWith("type:") })
        }
    }
}
