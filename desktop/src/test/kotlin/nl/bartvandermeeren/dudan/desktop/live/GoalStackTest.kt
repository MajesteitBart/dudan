package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

class GoalStackTest {
    private val first = GoalAnchor(17, "reader.exe", "Issue 105", 10, GoalAnchor.Selection("row", "Build 21"))

    @Test fun correctionsKeepThePlaceAndConfirmedResultsButNoQueuedInputOrAuthority() {
        val stack = GoalStack()
        stack.begin("Open the GitHub issues.", false)
        stack.observe(first)
        stack.confirm("Issue 105 is visible")
        stack.propose("Next page")
        stack.begin("Actually, open Excalidraw and draw the architecture.", false)
        stack.begin("Make that box smaller.", true)
        stack.begin("Move it left.", true)
        assertEquals("Move it left.", stack.current!!.correction)
        assertTrue(stack.current!!.instruction.contains("draw the architecture"))
        val earlier = stack.find(stack.choices().single().first)!!
        assertEquals(first, earlier.observed)
        assertNull(earlier.pending)
        assertEquals(listOf("Issue 105 is visible"), earlier.confirmed)
        stack.begin("Go back to the issue we were looking at.", false, earlier)
        assertEquals(first, stack.current!!.observed)
        assertNull(stack.find(earlier.id))
        repeat(15) { stack.observe(first.copy(hwnd = it + 1L)); stack.begin("Next $it", false) }
        assertEquals(8, stack.choices().size)
        stack.clear()
        assertTrue(stack.choices().isEmpty())
        assertNull(stack.current)
    }

    @Test fun returnRequiresTheSameWindowAndChecksTheSelectedRow() = runTest {
        var window = HelperWindow(17, "Issue 105", "reader.exe")
        var label = "Build 21"
        val helper = object : LiveHelper by FakeLiveHelper() {
            override suspend fun listWindows() = listOf(window)
            override suspend fun focusedUiElement(hwnd: Long) = HelperUiElement(1, label, "row", focused = true)
        }
        var focusCalls = 0
        suspend fun restore() = helper.restoreGoal(first) { hwnd ->
            assertEquals(17L, hwnd)
            focusCalls++
            window = window.copy(focused = true)
            window
        }
        assertEquals(ReturnResult.Restored, restore())
        label = "Build 22"
        assertEquals(ReturnResult.ChangedPlace, restore())
        window = window.copy(focused = false, title = "Other page")
        assertEquals(ReturnResult.Navigate, restore())
        assertTrue(window.focused)
        window = window.copy(focused = false, title = "Issue 105", process = "other.exe")
        assertEquals(ReturnResult.Missing, restore())
        assertEquals(2, focusCalls)
    }

    @Test fun staleGenerationCannotDispatchAfterSuspendedLookup() = runTest {
        var generation = 1L
        val helper = object : LiveHelper by FakeLiveHelper() {
            override suspend fun listWindows(): List<HelperWindow> {
                delay(1)
                generation++
                return listOf(HelperWindow(17, "Issue 105", "reader.exe"))
            }
        }
        val error = runCatching {
            withContext(GoalExecution(1) { it == generation }) {
                helper.restoreGoal(first) { error("Superseded input") }
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }
}
