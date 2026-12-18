package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResearchBrowserTest {
    private val page = "https://www.youtube.com/results?search_query=folding+chairs"
    private val screen = HelperCursorInfo(foregroundHwnd = 43, activeProcess = "chrome.exe")

    @Test fun chromeAndZenOpenTheSourceInTheirOwnProfile() = runTest {
        for ((target, role, name) in listOf(
            Triple(screen, "edit", "Address and search bar"),
            Triple(screen.copy(activeProcess = "zen.exe"), "combobox", "Zoeken…"),
        )) {
            val helper = FakeLiveHelper(cursorState = target)
            helper.uiElements.add(HelperUiElement(name = name, controlType = role, focused = true))
            assertTrue(helper.visitPublicSource(page, target, 1))
            assertEquals(listOf("press:ctrl+l", "type:$page", "press:delete", "press:alt+enter"), helper.actions)
        }
    }

    @Test fun reportsOnlyAnObservedTitleAndUsesTheOpenedTabForTheResult() = runTest {
        val before = screen.copy(activeWindow = "New Tab - Google Chrome")
        val loaded = screen.copy(activeWindow = "YouTube - Google Chrome")
        assertNull(FakeLiveHelper(cursorState = before).awaitSourceWindow(page, before))
        assertNull(FakeLiveHelper(cursorState = loaded.copy(foregroundHwnd = 12L)).awaitSourceWindow(page, before))
        val helper = FakeLiveHelper(cursorState = loaded)
        assertEquals(loaded, helper.awaitSourceWindow(page, before))
        helper.uiElements.add(HelperUiElement(name = "Address and search bar", controlType = "edit", focused = true))
        assertTrue(helper.visitPublicSource(page, loaded, 1, reuseTab = true))
        assertEquals(listOf("press:ctrl+l", "type:$page", "press:delete", "press:enter"), helper.actions)
    }

    @Test fun opensTheSiteWhileTheSubjectIsStillUnknownAndNeverOverwritesAnUnconfirmedTab() = runTest {
        for (loaded in listOf(screen, null)) {
            val opened = mutableListOf<Pair<String, HelperCursorInfo?>>()
            val r = LiveResearch(this, object : ResearchEngine {
                override suspend fun collect(goal: ResearchGoal, progress: (ResearchPanel) -> Unit): ResearchPanel =
                    goal.emptyPanel().copy(pageUrl = page, busy = false)
            }, { true }, worker = StandardTestDispatcher(testScheduler), visit = { url, tab ->
                opened.add(url to tab)
                loaded
            })
            assertTrue(r.preview(5, "Ga naar YouTube en zoek", "Ga naar YouTube", allowNavigation = true))
            runCurrent()
            assertEquals(listOf("https://www.youtube.com/" to null), opened)
            assertTrue(r.accept("Ga naar YouTube en zoek klapstoelen.", 5))
            runCurrent()
            if (loaded == null) assertEquals(1, opened.size) else assertEquals(page to screen, opened.last())
        }
    }

    @Test fun theFullSiteNameStartsOneVisitBeforeTheSearchVerb() = runTest {
        val opened = mutableListOf<String>()
        val r = LiveResearch(this, object : ResearchEngine {
            override suspend fun collect(goal: ResearchGoal, progress: (ResearchPanel) -> Unit): ResearchPanel {
                error("A destination alone must not start a search")
            }
        }, { true }, visit = { url, _ -> opened += url; screen })
        for (incomplete in listOf(
            "Go to You", "Open YouTube", "Open YouTube settings", "Ga even naar Wiki",
            "Type go to YouTube", "Clark, ga naar Wikipedia", "Don't go to YouTube",
        )) r.preview(1, incomplete, incomplete, allowNavigation = true)
        r.preview(1, "Ga naar Wikipedia", "Ga naar", allowNavigation = false)
        runCurrent()
        assertTrue(opened.isEmpty())
        assertTrue(r.preview(2, "Ga naar Wikipedia", "Ga naar", allowNavigation = true))
        runCurrent()
        assertEquals(listOf("https://www.wikipedia.org/"), opened)
        r.preview(2, "Ga naar Wikipedia en", "Ga naar Wikipedia", allowNavigation = true)
        assertTrue(r.accept("Ga naar Wikipedia.org, alsjeblieft.", 2))
        runCurrent()
        assertEquals(1, opened.size)
        assertTrue(r.preview(3, "Go to YouTube", "Go to", allowNavigation = true))
        runCurrent()
        assertTrue(r.preview(3, "Go to YouTube and search", "Go to YouTube", allowNavigation = true))
        assertTrue(r.accept("Go to YouTube.com, please.", 3))
        runCurrent()
        assertEquals(listOf("https://www.wikipedia.org/", "https://www.youtube.com/"), opened)
        // The general site can already be open when the rest names a more specific destination.
        // Leave that continuation to the desktop and never open a second homepage.
        assertTrue(r.preview(4, "Ga even naar Wikipedia", "Ga even naar", allowNavigation = true))
        runCurrent()
        assertTrue(r.preview(4, "Ga even naar Wikipedia of YouTube", "Ga even naar Wikipedia of", allowNavigation = true))
        assertFalse(r.accept("Ga even naar Wikipedia of YouTube.", 4))
        runCurrent()
        assertEquals(3, opened.size)
    }

    @Test fun useTheFocusedControlOnlyWhenItIsAnAddressOnTheTargetWindow() = runTest {
        val bar = HelperUiElement(name = "Address and search bar", controlType = "edit", focused = true, hwnd = 43)
        for (candidate in listOf(bar, null, bar.copy(name = "Find in page"), bar.copy(hwnd = 101), bar.copy(focused = false))) {
            val base = FakeLiveHelper(cursorState = screen)
            var scans = 0
            val helper = object : LiveHelper by base {
                override suspend fun focusedUiElement(hwnd: Long) = candidate
                override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                    scans++
                    return UiElementListResult(hwnd = 43, elements = listOf(bar))
                }
            }
            assertTrue(helper.visitPublicSource(page, screen, 1))
            assertEquals(if (candidate == bar) 0 else 1, scans)
            assertEquals(1, base.actions.count { it.startsWith("type:") })
        }
    }

    @Test fun neverTypesIntoAChangedWindowOrAnUnrelatedField() = runTest {
        val helper = FakeLiveHelper(cursorState = screen)
        assertFalse(helper.visitPublicSource(page, screen.copy(foregroundHwnd = 99L), 1))
        assertFalse(helper.visitPublicSource("https://example.test/wiki/Topic", screen, 1))
        assertTrue(helper.actions.isEmpty())
        helper.uiElements.add(HelperUiElement(name = "Find in page", controlType = "edit", focused = true))
        assertFalse(helper.visitPublicSource(page, screen, 2))
        assertEquals(listOf("press:ctrl+l", "press:esc"), helper.actions)
    }

    @Test fun navigationFollowsOneExplicitVisitAndNeverRunsWhenTheScreenIsPrivate() = runTest {
        val opened = mutableListOf<String>()
        val r = LiveResearch(this, object : ResearchEngine {
            override suspend fun collect(goal: ResearchGoal, progress: (ResearchPanel) -> Unit): ResearchPanel {
                val result = goal.emptyPanel().copy(pageUrl = page)
                progress(result)
                progress(result)
                return result.copy(busy = false)
            }
        }, { true }, worker = StandardTestDispatcher(testScheduler), visit = { url, _ -> opened += url; screen })
        val visit = "Go to YouTube and search for folding chairs."
        assertTrue(r.accept(visit, allowNavigation = false))
        runCurrent()
        assertTrue(r.accept("Find videos of bicycles on YouTube."))
        runCurrent()
        assertTrue(opened.isEmpty())
        assertTrue(r.preview(5, visit, visit, allowNavigation = true))
        runCurrent()
        assertTrue(r.accept(visit, 5))
        assertTrue(r.accept("Include an installation."))
        runCurrent()
        assertEquals(listOf("https://www.youtube.com/", page), opened)
    }
}
