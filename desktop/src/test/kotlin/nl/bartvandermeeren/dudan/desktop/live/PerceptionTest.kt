package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.Json
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

class PerceptionTest {
    private val monitors = listOf(
        HelperMonitor(primary = true),
        HelperMonitor(index = 1, x = -2560, width = 2560, scalePercent = 150),
    )
    private val studio = HelperWindow(32, "Coral survey", "ReefAtlas.exe", -2210, 76, 860, 850, 1, minimized = true)

    private fun resolve(vararg windows: HelperWindow) =
        MonitorNavigator.resolveInitialMonitor("Bring up the coral survey", monitors, windows.toList(), 0, 0)

    @Test fun aTaskMonitorOnlyFollowsTheSameVisibleWindowOnAGuardedRead() {
        val choice = PlannerMonitor(0, PlannerMonitor.Basis.User, studio.hwnd)
        val moved = studio.copy(focused = true, minimized = false)
        fun frame(window: HelperWindow) = HelperFrame(
            foregroundHwnd = window.hwnd, monitors = monitors, windows = listOf(window),
            monitorIndex = 0, cursorX = moved.x,
        )
        assertEquals(choice, choice.focused(moved))
        assertEquals(choice, choice.observe(frame(moved), guarded = false, excluded = emptySet()))
        assertEquals(choice, choice.observe(frame(moved), guarded = true, excluded = setOf(1)))
        for (window in listOf(moved.copy(hwnd = 44), moved.copy(minimized = true), moved.copy(x = 75))) {
            assertEquals(choice, choice.observe(frame(window), guarded = true, excluded = emptySet()))
        }
        val relocated = choice.observe(frame(moved), guarded = true, excluded = emptySet())
        assertEquals(1, relocated.index)
        assertTrue(relocated.moved)
        val oldLocation = frame(moved.copy(x = 80, monitorIndex = 0)).copy(monitorIndex = 1)
        assertEquals(relocated, relocated.observe(oldLocation, guarded = true, excluded = emptySet()))
    }

    @Test fun onlyTheCurrentInstructionCanClaimAUserMonitorChoice() {
        val user = PlannerMonitor(0, PlannerMonitor.Basis.User)
        assertEquals(PlannerMonitor(0, PlannerMonitor.Basis.Target), user.resumed())
        val continued = MonitorNavigator.resolveInitialMonitor(
            "Use the second monitor\nCorrection: Continue\nAlready done: inspected monitor 2",
            monitors, emptyList(), 0, 0,
        )
        assertEquals(MonitorNavigator.InitialMonitorResolution.Selected(0, "active_or_cursor_fallback"), continued)
    }

    @Test fun plannerChoiceSurvivesResumeFocusAndWindowInventoryChanges() {
        val planner = PlannerMonitor(0, PlannerMonitor.Basis.Planner, studio.hwnd)
        val window = studio.copy(focused = true, minimized = false)
        val frame = HelperFrame(foregroundHwnd = studio.hwnd, monitors = monitors, windows = listOf(window))
        assertEquals(planner, planner.resumed())
        assertEquals(planner, planner.focused(window.copy(hwnd = 44)))
        assertEquals(planner, planner.observe(frame, guarded = true, excluded = emptySet()))
    }

    @Test fun incidentalWordsAndRepeatedBackdropProcessesKeepTheActiveDisplay() {
        val page = studio.copy(title = "The Verge - Google Chrome", process = "chrome.exe", minimized = true)
        val backdrop = studio.copy(title = "The blue backdrop", process = "stagecraft.exe", minimized = false)
        val both = listOf(backdrop, backdrop.copy(hwnd = 44, monitorIndex = 0))
        fun resolveGoal(goal: String, windows: List<HelperWindow>) =
            MonitorNavigator.resolveInitialMonitor(goal, monitors, windows, cursorMonitor = 1, activeWindowMonitor = 0)
        val fallback = MonitorNavigator.InitialMonitorResolution.Selected(0, "active_or_cursor_fallback")
        assertEquals(fallback, resolveGoal("click the blue button", listOf(page)))
        assertEquals(fallback, resolveGoal("click the blue button", both))
        assertEquals(fallback, resolveGoal("click the blue blue button", both))
        assertEquals(fallback, resolveGoal("klik op het vak van het scherm", both))
        assertTrue(resolveGoal("show stagecraft", both) is MonitorNavigator.InitialMonitorResolution.Ambiguous)
        assertTrue(resolveGoal("show blue backdrop", both) is MonitorNavigator.InitialMonitorResolution.Ambiguous)
    }

    @Test fun restoredWindowIsDiscoverableByTitleAcrossDisplays() {
        val inventory = List(25) { studio.copy(title = "Other $it", hwnd = it + 1L) } + studio
        val selected = resolve(*inventory.toTypedArray()) as MonitorNavigator.InitialMonitorResolution.Selected
        assertEquals(1, selected.monitorIndex)
        assertEquals(studio.hwnd, selected.hwnd)
        assertFalse(selected.explicit)
        assertEquals(studio, MonitorNavigator.forPlanner("Coral survey", inventory).first())
        assertTrue(resolve(studio, studio.copy(hwnd = 33, monitorIndex = 0)) is MonitorNavigator.InitialMonitorResolution.Ambiguous)
    }

    @Test fun dialogWinsATieAndOldWindowPayloadsStillDecode() {
        val dialog = Json.decodeFromString<HelperWindow>(
            """{"hwnd":9,"title":"Coral survey","layer":"dialog","owner":32,"focused":true,"z_order":2}""",
        )
        assertEquals(2, dialog.zOrder)
        assertEquals(32L, dialog.owner)
        assertEquals(0, (resolve(studio, dialog) as MonitorNavigator.InitialMonitorResolution.Selected).monitorIndex)
        assertEquals("window", Json.decodeFromString<HelperWindow>("{}").layer)
    }

    @Test fun matchingLinkSurvivesLargeToolbarAndHeadingsProvideContextOnly() {
        val link = Json.decodeFromString<HelperUiElement>(
            """{"id":2123456789,"runtime_id":2123456789,"control_type":"link","name":"Bathymetry","ancestor":"Reef charts"}""",
        )
        val controls = List(270) { HelperUiElement(it, "Tool $it", "button") } +
            link.copy(id = 44, controlType = "heading") + link
        assertEquals(link.id.toString(), controls.forSelection("Bathymetry").first().id)
        assertTrue(controls.forPlanner("Bathymetry").any { it.id == link.id && "Reef charts" in it.name })
        assertEquals(link.id, (CommandDslParser.parseLine("click_el ${link.id}") as LiveCommand.ClickElement).elementId)
        assertFalse(ValidateUiElementResult(valid = true, element = link.copy(runtimeId = 82)).matchesTarget(link))
        assertTrue(ValidateUiElementResult(valid = true, element = link).matchesTarget(link))
    }

    @Test fun aMissingLiveHitCannotAuthorizeAClickEvenWithoutARuntimeId() {
        val target = HelperUiElement(1, "Details", "button")
        assertFalse(ValidateUiElementResult(valid = true).matchesTarget(target))
    }

    @Test fun nonModalWidgetLeavesExposedPlannerTargetsAvailableForLiveValidation() {
        val link = HelperUiElement(17, "Depth profiles", "link", runtimeId = 83)
        val heading = HelperUiElement(18, "Reef charts", "heading")
        val widget = HelperUiElement(19, "Dismiss", "button", layer = 1, dialog = "Consent")
        val controls = listOf(link, heading, widget)
        val offered = controls.forPlanner("Open depth profiles").single { it.id == link.id }
        val target = requireNotNull(controls.plannerTarget(offered.id))
        assertEquals(link, target)
        assertNull(controls.plannerTarget(heading.id))
        assertFalse(ValidateUiElementResult(valid = false, reason = "window_changed").matchesTarget(target))
        assertFalse(ValidateUiElementResult(valid = true, element = widget).matchesTarget(target))
        assertTrue(ValidateUiElementResult(valid = true, element = link).matchesTarget(target))
    }

    @Test fun frontmostMenuWinsAndDuplicateNamesPromptForClarification() {
        val behind = HelperUiElement(1, "Report", "button", focused = true)
        val menuItem = behind.copy(id = 2, controlType = "menuitem", focused = false, layer = 3, dialog = "Transect")
        val list = listOf(behind, menuItem)
        assertEquals("2", list.forSelection("Report").single().id)
        assertTrue(UiElementListResult(elements = list).plannerHint("Click Report").isBlank())
        val duplicate = UiElementListResult(elements = list + menuItem.copy(id = 3))
        assertTrue(duplicate.plannerHint("Click Report").contains("Ask"))
        assertTrue(Json.decodeFromString<FindUiElementResult>("""{"ambiguous":true}""").ambiguous)
    }

    @Test fun zOrderBreaksPopupTiesButNeverChoosesBetweenDocuments() {
        val focused = studio.copy(focused = true, minimized = false)
        val other = focused.copy(hwnd = 35, focused = false, zOrder = 8)
        assertEquals(2, listOf(focused, other).windowTargets("ReefAtlas").size)
        val popup = other.copy(hwnd = 39, layer = "popup", owner = 32, title = "")
        val menu = popup.copy(hwnd = 73, layer = "menu", zOrder = 1)
        assertEquals(menu, listOf(focused, popup, menu).windowTargets("ReefAtlas").single())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun slowWindowCostsOneBudgetPerTurnAndOnlyThatWindowFallsBack() = runTest {
        val calls = mutableListOf<Long?>()
        val controls = LiveControlsLookup(object : LiveHelper by FakeLiveHelper() {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                calls.add(hwnd)
                assertEquals(145L, timeoutMs)
                if (hwnd == null) delay(500)
                return UiElementListResult(hwnd = requireNotNull(hwnd))
            }
        }) { testScheduler.currentTime }
        val turn = TurnControlReads()
        val slow = HelperFrame(foregroundHwnd = 32)
        assertTrue(turn.observe(controls) { slow }.second!!.timedOut)
        assertEquals(175L, testScheduler.currentTime)
        assertNull(turn.observe(controls) { slow }.second)
        assertEquals(47L, turn.observe(controls) { HelperFrame(foregroundHwnd = 47) }.second!!.hwnd)
        assertNull(turn.observe(controls) { slow }.second)
        assertEquals(175L, testScheduler.currentTime)
        assertTrue(TurnControlReads().observe(controls) { slow }.second!!.timedOut)
        assertEquals(350L, testScheduler.currentTime)
        assertEquals(listOf(null, 47L, null), calls)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun timedOutSpeechProbeDoesNotRepeatOnHandoffToPlanner() = runTest {
        var calls = 0
        val controls = LiveControlsLookup(object : LiveHelper by FakeLiveHelper() {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                calls++
                delay(500)
                return UiElementListResult()
            }
            override val capabilities = setOf("uia")
        }) { testScheduler.currentTime }
        controls.prepare(this, "Click Bathymetry")
        val first = requireNotNull(controls.take(32))
        assertTrue(first.timedOut)
        val turn = TurnControlReads(first)
        val slow = HelperFrame(foregroundHwnd = 32)
        assertSame(first, turn.observe(controls) { slow }.second)
        assertNull(turn.observe(controls) { slow }.second)
        assertEquals(1, calls)
        assertEquals(175L, testScheduler.currentTime)
    }

    @Test fun partialTimeoutsKeepReturningFreshControlsOnLaterPlannerSteps() = runTest {
        var reads = 0
        val controls = LiveControlsLookup(object : LiveHelper by FakeLiveHelper() {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                val link = HelperUiElement(++reads, "Survey page $reads", "link")
                return UiElementListResult(hwnd = 32, elements = listOf(link), truncated = true, timedOut = true)
            }
        }) { 0L }
        val turn = TurnControlReads(controls.take(32))
        repeat(3) { step ->
            val result = turn.observe(controls) { HelperFrame(foregroundHwnd = 32) }.second
            assertEquals(step + 1, result?.elements?.single()?.id)
        }
        assertEquals(3, reads)
    }

    @Test fun partialRowsStayWithTheirWindowEvenIfFocusMovesDuringHandoff() = runTest {
        val link = HelperUiElement(7, "Reef charts", "link")
        val partial = UiElementListResult(hwnd = 32, elements = listOf(link), truncated = true, timedOut = true)
        val controls = LiveControlsLookup(object : LiveHelper by FakeLiveHelper() {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long) =
                if (hwnd == 47L) UiElementListResult(hwnd = 47) else partial
        }) { 0L }
        val first = controls.take(32)
        val original = HelperFrame(foregroundHwnd = 32)
        assertSame(partial, TurnControlReads(first).observe(controls) { original }.second)
        val changed = TurnControlReads(first)
        val current = changed.observe(controls) { HelperFrame(foregroundHwnd = 47) }.second
        assertEquals(47L, current!!.hwnd)
        assertTrue(current.elements.isEmpty())
        assertSame(partial, changed.observe(controls) { original }.second)
    }

    @Test fun routingReusesOneInventoryUntilTheWindowChangesOrTheReadExpires() = runBlocking {
        var count = 0
        var now = 0L
        val inventory = TurnWindows(object : LiveHelper by FakeLiveHelper() {
            override suspend fun listWindows(): List<HelperWindow> =
                listOf(studio.copy(hwnd = (++count).toLong(), focused = true))
        }) { now }
        assertEquals(1L, inventory.read().single().hwnd)
        assertEquals(1L, inventory.read(1L).single().hwnd)
        assertEquals(2L, inventory.read(2L).single().hwnd)
        now += 121
        assertEquals(3L, inventory.read().single().hwnd)
    }
}
