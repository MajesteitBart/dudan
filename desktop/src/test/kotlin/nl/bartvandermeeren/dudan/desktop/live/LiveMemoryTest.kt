package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LiveMemoryTest {
    private var time = 0L
    private val recall = ScreenRecall { time }

    @Test fun disappearedWarningIsAvailableOnlyAtItsOriginalTime() {
        val normal = byteArrayOf(1)
        val warning = byteArrayOf(2)
        assertTrue(recall.changed(normal))
        time = 1000
        assertTrue(recall.changed(warning))
        warning[0] = 3
        time = 2000
        assertTrue(recall.changed(normal))
        val preview = checkNotNull(recall.at(1))
        preview.jpeg[0] = 4
        assertArrayEquals(byteArrayOf(2), recall.at(1)?.jpeg)
        assertArrayEquals(normal, recall.at(0)?.jpeg)
        assertArrayEquals(normal, recall.at(2)?.jpeg)
        assertNull(recall.at(3))
        assertNull(recall.at(-1))
        assertNull(recall.at(301))
        assertFalse(recall.contains(RecalledFrame(preview.capturedMs, preview.jpeg)))
        recall.clear()
        assertFalse(recall.contains(preview))
        assertNull(recall.at(1))
        assertTrue(recall.changed(normal))
    }

    @Test fun captureGapsStayMissingEvenAfterTheSameScreenReturns() {
        val image = byteArrayOf(1)
        recall.changed(image)
        time = 1600
        assertNotNull(recall.at(0))
        time++
        assertNull(recall.at(0))
        time = 5000
        assertTrue(recall.changed(image))
        assertNull(recall.at(2))
        assertNotNull(recall.at(5))
        time = 6000
        assertFalse(recall.changed(byteArrayOf()))
        assertNull(recall.at(0))
        time = 7000
        assertTrue(recall.changed(image))
        assertNull(recall.at(1))
        time = 8000
        assertFalse(recall.changed(ByteArray(2_000_001)))
        assertNull(recall.at(0))
    }

    @Test fun unchangedScreenSurvivesFiveMinutesWithoutKeepingExpiredPreviews() {
        val image = ByteArray(100_000)
        assertTrue(recall.changed(image))
        val first = checkNotNull(recall.at(0))
        repeat(300) {
            time += 1000
            assertFalse(recall.changed(image))
        }
        assertSame(first, recall.at(300))
        assertEquals(time, recall.at(0)?.capturedMs)
        time++
        assertFalse(recall.contains(first))
        assertNull(recall.at(300))
        assertNotNull(recall.at(0))
        time += 300_000
        assertNull(recall.at(300))
    }

    @Test fun imageAndByteLimitsEvictOldestFirstIncludingRepeatedSamples() {
        repeat(301) {
            time += 500
            assertTrue(recall.changed(byteArrayOf(it.toByte())))
        }
        assertNull(recall.at(150))
        assertNotNull(recall.at(149))
        recall.clear()
        repeat(13) { index ->
            val image = ByteArray(2_000_000).also { it[0] = index.toByte() }
            time += 1000
            assertTrue(recall.changed(image))
            time += 1000
            assertFalse(recall.changed(image))
        }
        assertNull(recall.at(24))
        assertNotNull(recall.at(23))
        assertNotNull(recall.at(0))
    }

    private fun directive(revision: Int, kind: String, text: String = "") =
        """{"revision":$revision,"kind":"$kind","instruction":"$text"}"""

    @Test fun transcriptAndPlannerContextAreBoundedAndCleared() {
        val memory = LiveMemory()
        repeat(14) { memory.add("speaker$it", "$it") }
        memory.add("speaker13", "x".repeat(500))
        memory.add("speaker13", " end")
        assertEquals(12, memory.recent().size)
        assertEquals("speaker2: 2", memory.recent().first())
        assertEquals("speaker13: " + "x".repeat(416) + " end", memory.recent().last())
        memory.goal("g".repeat(1000))
        memory.operator("o".repeat(500))
        val context = Json.parseToJsonElement(memory.context()).jsonObject
        assertEquals(800, context.getValue("goal").jsonPrimitive.content.length)
        assertEquals(240, context.getValue("operator").jsonPrimitive.content.length)
        assertEquals("Prior steps (context only): " + "o".repeat(140) + " | " + "s".repeat(120),
            memory.plannerContext("s".repeat(500)))
        memory.clear()
        assertTrue(memory.recent().isEmpty())
        assertEquals(LiveMemory().apply { invalidate() }.context(), memory.context())
    }

    @Test fun correctionPreservesUnfinishedGoalAndProgressUntilCancelled() {
        val memory = LiveMemory()
        val start = directive(0, "start", "prepare report")
        assertEquals(Steering("start", "prepare report"), memory.accept(start))
        assertNull(memory.accept(start))
        memory.operator("opened draft")
        assertNull(memory.accept(directive(1, "question", "finished?")))
        val correct = directive(1, "correct", "use Dutch")
        val change = checkNotNull(memory.accept(correct))
        assertEquals("correct", change.kind)
        assertTrue(change.instruction.contains("prepare report"))
        assertTrue(change.instruction.contains("opened draft"))
        assertTrue(change.instruction.contains("use Dutch"))
        assertTrue(memory.context().contains("use Dutch"))
        assertNull(memory.accept(correct))
        assertEquals(Steering("cancel", ""), memory.accept(directive(2, "cancel")))
        assertFalse(memory.context().contains("use Dutch"))
        assertFalse(memory.context().contains("prepare report"))
    }

    @Test fun successiveRefinementsSurviveAnIndependentHandoff() {
        val memory = LiveMemory()
        memory.accept(directive(0, "start", "prepare report"))
        memory.accept(directive(1, "correct", "use Dutch"))
        memory.accept(directive(2, "handoff", "investigate the deployment"))
        val change = checkNotNull(memory.accept(directive(3, "correct", "include a summary")))
        for (requirement in listOf("prepare report", "use Dutch", "include a summary")) {
            assertTrue(change.instruction.contains(requirement))
            assertTrue(memory.context().contains(requirement))
        }
        memory.accept(directive(4, "start", "open calendar"))
        assertFalse(memory.context().contains("use Dutch"))
    }

    @Test fun invalidAndLateDirectivesCannotConsumeTheCurrentRevision() {
        val memory = LiveMemory()
        memory.invalidate()
        assertNull(memory.accept(directive(0, "start", "old task")))
        memory.clear()
        assertNull(memory.accept(directive(1, "cancel")))
        assertNull(memory.accept("bad json"))
        assertNull(memory.accept("""{"revision":"2","kind":"start","instruction":"go"}"""))
        assertNull(memory.accept("""{"revision":2,"kind":"start","instruction":true}"""))
        assertNull(memory.accept(directive(2, "start", "  ")))
        assertNull(memory.accept(directive(2, "start", "x".repeat(2001))))
        val handoff = directive(2, "handoff", "draft")
        assertEquals(Steering("handoff", "draft"), memory.accept(handoff))
        assertNull(memory.accept(handoff))
    }
}
