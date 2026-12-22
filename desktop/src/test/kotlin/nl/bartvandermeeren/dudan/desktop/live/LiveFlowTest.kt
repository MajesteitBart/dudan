package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    private fun journey(helper: LiveHelper, jevKey: String = "", block: suspend (LiveSessionController, Script, TranscriptReplay) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val script = Script()
            val http = OkHttpClient.Builder().addInterceptor(script).build()
            val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture", jevApiKey = jevKey)
            lateinit var speech: TranscriptReplay
            val live = LiveSessionController(
                scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
                prefsProvider = { prefs }, targetSelector = LunaTargetSelector(http), jevSelector = JevTargetSelector(http),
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

    private fun painted(text: String, x: Int, y: Int) =
        text.split(' ').runningFold(UiWord("", HelperRect(x, y, 0, 14))) { last, word ->
            UiWord(word, HelperRect(last.rect.x + last.rect.width + 5, y, 8 * word.length, 14))
        }.drop(1)

    @Test fun aPaintedNameIsClickedWithoutThePlannerButOnlyWhenAskedToClick() {
        val base = FakeLiveHelper(capabilities = setOf("uia", "ui_text", "authorize_turn"))
        base.words = painted("Email queue", 400, 300)
        journey(base) { live, script, speech ->
            script.responses.add("done \"The email queue is selected.\"")
            speech.finish("Click Email queue")
            until { live.state.value.lastTelemetry?.route == "text_exact" }
            val (x, y) = base.actions.single { it.startsWith("click:") }.split(':')[1].split(',').map(String::toInt)
            assertTrue(base.words.any { (x to y) in it.rect })
            assertTrue(base.textReads.any { it != null }) // Read once more on the spot, right before the click.
            assertEquals(1, script.plans.size) // Only to describe the result.
        }
        // Text alone doesn't show that something opens, and a risky name always goes past the planner and approval.
        for ((shown, request) in listOf("Email queue" to "Open Email queue", "Delete all" to "Click Delete all")) {
            val other = FakeLiveHelper(capabilities = setOf("uia", "ui_text", "authorize_turn"))
            other.words = painted(shown, 400, 300)
            journey(other) { live, script, speech ->
                script.responses.add("ask \"Which one?\"")
                speech.finish(request)
                until { live.conversation.state.value.pendingQuestion == "Which one?" }
                assertFalse(request, other.actions.any { it.startsWith("click:") })
            }
        }
    }

    @Test fun anOutdatedLabelOrAChangedButtonIsNotClicked() {
        val button = HelperUiElement(1, "Vernieuwen", "button", HelperRect(400, 300, 150, 40), 475, 320)
        val steady = FakeLiveHelper(capabilities = setOf("uia", "ui_text", "authorize_turn"))
        steady.uiElements.add(button)
        steady.words = painted("Vernieuwen", 420, 313)
        journey(steady) { live, script, speech ->
            script.responses.add("done \"De lijst is vernieuwd.\"")
            speech.finish("Klik op Vernieuwen")
            until { live.state.value.lastTelemetry?.route == "uia_exact" }
            assertEquals(1, steady.actions.count { it.startsWith("click:") })
        }
        // The screen already says something else than the label.
        val lagging = FakeLiveHelper(capabilities = setOf("uia", "ui_text", "authorize_turn"))
        lagging.uiElements.add(button)
        lagging.words = painted("Vernieuwing", 420, 313)
        // Both agree at first. The button changes after it was found.
        val changing = FakeLiveHelper(capabilities = setOf("uia", "ui_text", "authorize_turn"))
        changing.uiElements.add(button)
        changing.words = painted("Vernieuwen", 420, 313)
        changing.validateUiHandler = { hwnd, _, _, _, _ ->
            changing.words = painted("Afsluiten", 420, 313)
            ValidateUiElementResult(valid = true, hwnd = hwnd ?: 1L, element = button)
        }
        for (base in listOf(lagging, changing)) journey(base) { live, script, speech ->
            script.responses.add("ask \"Welke knop?\"")
            speech.finish("Klik op Vernieuwen")
            until { live.conversation.state.value.pendingQuestion == "Welke knop?" }
            assertFalse(base.actions.any { it.startsWith("click:") })
        }
    }

    @Test fun thePlannerCanClickTextFromThePictureAndItIsCheckedAgain() {
        val base = FakeLiveHelper(capabilities = setOf("uia", "ui_text", "authorize_turn"))
        base.words = painted("Order database", 700, 200)
        journey(base) { live, script, speech ->
            script.responses.add("click_el 1 \"Order database\"")
            speech.finish("Select the box where the orders are stored")
            until { base.actions.any { it.startsWith("click:") } }
            assertTrue(base.textReads.any { it != null })
        }
    }

    @Test fun textThatLooksLikeASendButtonStillNeedsApprovalWhileSending() {
        val base = FakeLiveHelper(capabilities = setOf("uia", "ui_text", "authorize_turn"))
        base.words = painted("Post", 700, 200)
        journey(base) { live, script, speech ->
            script.responses.add("click_el 1 \"Post\"")
            speech.finish("Send the proposal to Sam")
            until { live.approval.value != null || base.actions.any { it.startsWith("click:") } }
            assertFalse(base.actions.any { it.startsWith("click:") })
            assertFalse("type text" in script.plans.single()) // Not offered either, so the planner uses the picture.
        }
    }

    private fun issuePage() = FakeLiveHelper(capabilities = setOf("uia", "authorize_turn")).apply {
        listOf("New issue", "Closed (24)", "Delete all").forEachIndexed { i, name ->
            uiElements.add(HelperUiElement(i + 1, name, "button", HelperRect(100, 100 + 60 * i, 120, 30), 160, 115 + 60 * i))
        }
    }

    @Test fun jevClicksWhatARequestMeansWithoutThePlanner() {
        // One names no control at all. The other asks for a click, so it does not have to be the whole job.
        for ((request, pick) in listOf(
            "Show the ones that are finished" to Triple("Closed", 0.95, 0.6),
            "Click the button to add one" to Triple("New issue", 0.95, 0.05),
        )) {
            val base = issuePage()
            journey(base, jevKey = "fixture") { live, script, speech ->
                script.jev = pick
                script.responses.add("done \"Here it is.\"")
                speech.finish(request)
                until { live.state.value.lastTelemetry?.route == "uia_jev" }
                val y = base.uiElements.first { pick.first in it.name }.centerY
                assertEquals(listOf("click:160,$y:left:1"), base.actions.filter { it.startsWith("click:") })
                assertEquals(1, script.plans.size) // Only to describe the result.
            }
        }
    }

    @Test fun jevStillGetsTheControlsAfterASlowDecision() {
        journey(issuePage(), jevKey = "fixture") { live, script, speech ->
            script.jev = Triple("Closed", 0.95, 0.6)
            script.decisionDelayMs = 700 // Longer than a list of controls stays valid.
            script.responses.add("done \"Here it is.\"")
            speech.finish("Show the ones that are finished")
            until { live.state.value.lastTelemetry?.route == "uia_jev" }
        }
    }

    @Test fun jevLeavesItToThePlannerWhenItIsUnsureTooLittleOrRisky() {
        for (pick in listOf(Triple("Closed", 0.6, 0.9), Triple("Closed", 0.95, 0.1), Triple("Delete all", 0.99, 0.9), null)) {
            val base = issuePage()
            journey(base, jevKey = "fixture") { live, script, speech ->
                script.jev = pick
                script.responses.add("ask \"Which one?\"")
                speech.finish("Show the ones that are finished")
                until { live.conversation.state.value.pendingQuestion == "Which one?" }
                assertEquals(1, script.jevRequests.size)
                assertFalse("$pick", base.actions.any { it.startsWith("click:") })
            }
        }
    }

    @Test fun jevIsNotAskedForANameOnScreenOrWithoutAKey() {
        val named = issuePage()
        journey(named, jevKey = "fixture") { live, script, speech ->
            script.responses.add("done \"The form is open.\"")
            speech.finish("Click New issue")
            until { live.state.value.lastTelemetry?.route == "uia_exact" }
            assertTrue(script.jevRequests.isEmpty())
        }
        journey(issuePage()) { live, script, speech ->
            script.responses.add("ask \"Which one?\"")
            speech.finish("Show the ones that are finished")
            until { live.conversation.state.value.pendingQuestion == "Which one?" }
            assertTrue(script.jevRequests.isEmpty())
        }
    }

    @Test fun oneOfSeveralEqualButtonsIsNeverAGuess() {
        fun rows() = FakeLiveHelper(capabilities = setOf("uia", "authorize_turn")).apply {
            repeat(3) { uiElements.add(HelperUiElement(it + 1, "Edit", "button", HelperRect(900, 100 + 60 * it, 60, 30), 930, 115 + 60 * it)) }
        }
        // Its name is all the request says, so there is nothing for Jev to add.
        for ((request, asked) in listOf("Click Edit" to 0, "Change an order" to 1)) {
            val base = rows()
            journey(base, jevKey = "fixture") { live, script, speech ->
                script.jev = Triple("Edit", 0.95, 0.9)
                script.responses.add("ask \"Which order?\"")
                speech.finish(request)
                until { live.conversation.state.value.pendingQuestion == "Which order?" }
                assertEquals(request, asked, script.jevRequests.size)
                assertFalse(request, base.actions.any { it.startsWith("click:") })
            }
        }
        val base = rows()
        journey(base, jevKey = "fixture") { live, script, speech ->
            script.jev = Triple("@800,60 ", 0.95, 0.9)
            script.jevWhich = 0.9
            base.uiWindowRect = HelperRect(100, 100, 1280, 720)
            script.responses.add("done \"The order is open.\"")
            speech.finish("Change the second order")
            until { live.state.value.lastTelemetry?.route == "uia_jev" }
            assertEquals(listOf("click:930,175:left:1"), base.actions.filter { it.startsWith("click:") })
        }
    }

    @Test fun aTaskWithACorrectionIsNeverOneClick() {
        val memory = LiveMemory()
        assertTrue(mayBeOneClick(memory.steer("start", "Show the closed ones")!!.instruction, ConversationIntent.Start))
        assertFalse(mayBeOneClick(memory.steer("correct", "And sort them")!!.instruction, ConversationIntent.Start))
        assertFalse(mayBeOneClick("Show the closed ones", ConversationIntent.Correct))
    }

    @Test fun jevSeesNamesAndPlacesInTheWindowAndNothingElse() {
        val base = issuePage()
        base.uiWindowRect = HelperRect(100, 40, 1280, 720)
        journey(base, jevKey = "fixture") { live, script, speech ->
            script.responses.add("ask \"Which one?\"")
            speech.finish("Show the ones that are finished")
            until { live.conversation.state.value.pendingQuestion == "Which one?" }
            val sent = script.jevRequests.single()
            assertEquals(setOf("model", "state", "questions"), sent.keys)
            assertEquals(setOf("request", "window"), sent["state"]!!.jsonObject.keys)
            val options = sent["questions"]!!.jsonObject["target"]!!.jsonObject["criteria"]!!.jsonObject
            assertEquals("[button] Closed (24) @0,120 120x30", options["c2"]!!.jsonPrimitive.content)
        }
    }

    @Test fun textIsOnlyReadWhenItCanMatter() = runBlocking {
        val base = FakeLiveHelper(capabilities = setOf("uia", "ui_text"))
        base.words = painted("Reports", 10, 10)
        val lookup = LiveControlsLookup(base)
        assertEquals(1, lookup.query(0L)!!.words.size) // No labels at all.
        base.uiElements.addAll(List(12) { HelperUiElement(it + 1, "Item $it", "button") })
        assertTrue(lookup.query(0L)!!.words.isEmpty())
        assertEquals(1, lookup.query(0L, TextUse.Always)!!.words.size)
        assertEquals(2, base.textReads.size)
    }

    @Test fun textIsNotReadWhileTheScreenIsNotShared() = runBlocking {
        val base = FakeLiveHelper(capabilities = setOf("uia", "ui_text"))
        base.words = painted("Reports", 10, 10)
        assertTrue(LiveControlsLookup(base, mayReadText = { false }).query(0L)!!.words.isEmpty())
        assertTrue(base.textReads.isEmpty())
        assertEquals(1, LiveControlsLookup(base).query(0L)!!.words.size)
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

    @Test fun typingBeforeConfirmationReplansOnTheEditedScreenWithoutRepeatingInput() {
        val blank = HelperFrame(activeWindow = "Notes", foregroundHwnd = 7, jpegB64 = "blank")
        val edited = blank.copy(frameId = 2, jpegB64 = "edited")
        val screens = mutableMapOf(0 to blank)
        val base = FakeLiveHelper(frame = blank, framesByMonitor = screens)
        val helper = object : LiveHelper by base {
            override suspend fun typeText(text: String, gen: Long?) {
                base.typeText(text, gen)
                screens[0] = edited
            }
        }
        journey(helper) { live, script, speech ->
            val goal = "Write Agenda in the note and close the window"
            script.responses.add("type \"Agenda\"\npress alt+f4\npress enter")
            script.responses.add("press alt+f4")
            script.responses.add("done \"Closed the note\"")
            speech.finish(goal)
            until { live.approval.value != null }
            val request = live.approval.value!!
            assertEquals("edited", request.frame?.jpegB64)
            assertEquals(listOf("blank", "edited"), script.images.map { it.first() })
            assertTrue(goal in script.plans.last())
            assertFalse(base.actions.any { it.startsWith("press:") })
            base._events.emit(HelperEvent.FrameChanged(edited))
            live.submitApproval(request.id, "bevestig")
            until { live.conversation.state.value.reply == "Closed the note" }
            assertEquals(listOf("type:Agenda", "press:alt+f4"), base.actions.filter {
                it.startsWith("type:") || it.startsWith("press:")
            })
        }
    }

    @Test fun aChangeDuringConfirmationStillStopsTheTask() {
        val helper = FakeLiveHelper()
        journey(helper) { live, script, speech ->
            script.responses.add("click 100 200 \"Notes\"\npress alt+f4")
            script.responses.add("press alt+f4")
            speech.finish("Select the note and close its window")
            until { live.approval.value != null }
            val request = live.approval.value!!
            helper._events.emit(HelperEvent.FrameChanged(request.frame!!.copy(foregroundHwnd = 99L)))
            until { live.state.value.lastTelemetry?.cancelledReason == "approval TargetChanged" }
            live.submitApproval(request.id, "bevestig")
            assertNull(live.approval.value)
            assertFalse(helper.actions.any { it.startsWith("press:") })
            assertEquals(2, script.plans.size)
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
            val request = PlannerRequest("Look here", HelperFrame(jpegB64 = "AA=="), emptyList(), emptyList(), 1)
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
