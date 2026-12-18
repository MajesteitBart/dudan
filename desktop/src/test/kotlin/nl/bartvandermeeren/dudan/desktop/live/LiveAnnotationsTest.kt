package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

class LiveAnnotationsTest {
    private val frame = HelperFrame(
        foregroundHwnd = 92, originX = -1920, originY = -100, screenWidth = 1920, screenHeight = 1080,
        imageWidth = 960, imageHeight = 540,
        windows = listOf(
            HelperWindow(18, "Dispatch", "sample.exe", -1920, -100, 350, 800),
            HelperWindow(92, "Kiln queue", "sample.exe", -1560, -100, 1100, 800, focused = true),
        ),
    )
    private val rows = listOf(14, 33, 99).mapIndexed { index, id ->
        val top = 40 + 60 * index
        HelperUiElement(id, "Awaiting inspection", "listitem", HelperRect(-1510, top, 300, 40),
            -1360, top + 20, hwnd = 92)
    }

    @Test fun aQueueReceiptAndAnUnrelatedFrameCannotConfirmVisibility() = runBlocking {
        val helper = FakeLiveHelper().apply { start() }
        val frames = AnnotationFrames()
        val mark = LiveOverlayAnnotation("a1", "pin", 12, 31)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { frames.present(helper, mark) }
        assertEquals(listOf(mark), helper.annotations.toList())
        frames.receive(buildJsonObject { put("annotation_id", "other"); put("render_ms", 7) })
        assertFalse(waiting.isCompleted)
        frames.receive(buildJsonObject { put("annotation_id", "a1"); put("render_ms", 28) })
        assertEquals(28L, waiting.await())
        assertEquals(listOf(mark), helper.annotations.toList())
    }

    @Test fun anEarlyDropOrCancellationRemovesOnlyTheUnconfirmedMark() = runBlocking {
        val fake = FakeLiveHelper().apply { start() }
        val frames = AnnotationFrames()
        val mark = LiveOverlayAnnotation("old", "circle", 5, 6)
        fake.overlayAnnotations(listOf(mark))
        val helper = object : LiveHelper by fake {
            override suspend fun overlayAnnotations(annotations: List<LiveOverlayAnnotation>, mode: String) {
                fake.overlayAnnotations(annotations, mode)
                if (mode == "upsert") frames.receive(buildJsonObject { put("annotation_id", "gone") })
            }
        }
        val failure = runCatching { frames.present(helper, mark.copy(id = "gone")) }.exceptionOrNull()
        assertTrue(failure is MissingAnnotationTarget)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { frames.present(helper, mark.copy(id = "later")) }
        pending.cancelAndJoin()
        assertEquals(listOf(mark), fake.annotations.toList())
    }

    @Test fun sixShapesAndSelectiveClears() {
        for ((token, kind) in listOf("ellipse" to "circle", "highlight" to "box", "underline" to "underline",
            "point" to "pin", "arrow" to "arrow", "note" to "callout")) {
            assertEquals(
                LiveCommand.Annotate(kind, 0, 0, label = "Zone 3", elementId = 33, group = "left-2", ttlMs = null),
                CommandDslParser.parseLine("""annotate $token el 33 "Zone 3" group=left-2 ttl=0"""),
            )
            assertEquals(LiveCommand.ClearMarks(kind), CommandDslParser.parseLine("clear_annotations $token"))
        }
        assertEquals(LiveCommand.ClearAnnotations, CommandDslParser.parseLine("clear_annotations"))
        assertEquals(LiveCommand.ClearMarks(group = "left-2"), CommandDslParser.parseLine("clear_annotations group=left-2"))
    }

    @Test fun malformedTargetsCannotBecomeCoordinatesOrClearAll() {
        for (line in listOf("annotate note el 3", "annotate point el -1", "annotate circle el 4 2 3 6",
            "annotate underline 1 1 0 2", "annotate box el 1 ttl=-1", "clear_annotations group=",
            "clear_annotations unknown", "annotate note el 1 \"unfinished", "annotate arrow 1 2 group=red group=blue")) {
            assertNull(line, CommandDslParser.parseLine(line))
        }
    }

    @Test fun sameNamedRowsKeepPhysicalBoundsAndDoNotMoveThePointer() = runBlocking {
        val helper = FakeLiveHelper().apply { start() }
        val command = CommandDslParser.parseLine("""annotate underline el 33 "Controle 7" ttl=7000 group=late""") as LiveCommand.Annotate
        helper.showAnnotation(command, "a1", frame, rows, null)
        val mark = helper.annotations.single()
        assertEquals(AnnotationElement("Awaiting inspection", "listitem"), mark.element)
        assertEquals(-1510, mark.x)
        assertEquals(100, mark.y)
        assertEquals(300, mark.w)
        assertEquals(40, mark.h)
        assertEquals(92L, mark.anchorHwnd)
        assertEquals("late", mark.group)
        assertEquals(7000L, mark.ttlMs)
        assertEquals(listOf("annotate:upsert:1"), helper.actions.toList())
        val wire = Json.encodeToJsonElement(mark).jsonObject
        assertEquals("\"listitem\"", wire.getValue("element").jsonObject.getValue("control_type").toString())
    }

    @Test fun missingAmbiguousAndReassignedRowsNeverFallBackToScreenOrigin() = runBlocking {
        val helper = FakeLiveHelper().apply { start() }
        val command = CommandDslParser.parseLine("annotate circle el 33") as LiveCommand.Annotate
        for (stale in listOf(rows.take(1), rows + rows[1], rows.map { it.copy(hwnd = 93) })) {
            val result = runCatching { helper.showAnnotation(command, "a2", frame, stale, null) }
            assertTrue(result.exceptionOrNull() is MissingAnnotationTarget)
        }
        assertTrue(helper.actions.isEmpty())
    }

    @Test fun screenshotRegionUsesWindowUnderTargetEvenOutsideForeground() = runBlocking {
        val helper = FakeLiveHelper().apply { start() }
        val command = CommandDslParser.parseLine("annotate box 10 100 80 20") as LiveCommand.Annotate
        helper.showAnnotation(command, "a3", frame, rows, HelperRect(-1560, -100, 1100, 800))
        val mark = helper.annotations.single()
        assertEquals(18L, mark.anchorHwnd)
        assertEquals(20, mark.relX)
        assertEquals(200, mark.relY)
        assertEquals(160, mark.w)
        assertEquals(40, mark.h)
        assertEquals(350, mark.anchorWidth)
        assertEquals(800, mark.anchorHeight)
        assertNull(mark.element)
    }
}
