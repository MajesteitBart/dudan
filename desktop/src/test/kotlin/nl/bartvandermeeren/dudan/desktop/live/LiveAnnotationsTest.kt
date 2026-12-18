package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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

    @Test fun spokenRequestsReachThePlannerWithoutMovingOrTypingInTheKilnQueue() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper(
            frame = frame.copy(jpegB64 = FakeLiveHelper().snapshot().jpegB64, activeWindow = "Kiln queue"),
            capabilities = setOf("uia", "overlay_annotations"),
            uiWindowRect = HelperRect(-1560, -100, 1100, 800),
        )
        helper.uiElements.addAll(rows)
        val script = LiveMorningJourneyTest.Script()
        val http = okhttp3.OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var speech: LiveMorningJourneyTest.TranscriptReplay
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs },
            speechFactory = { _, emit -> LiveMorningJourneyTest.TranscriptReplay(emit).also { speech = it } },
        )
        suspend fun until(condition: () -> Boolean) {
            withTimeout(5000) { while (!condition()) delay(5) }
        }
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.state.value.connected && live.conversation.visuals.state.value.framesObserved > 0 }
            // Two target misses separated by a successful mark each get a fresh lookup.
            script.responses.add("annotate circle el 17 group=kilns")
            script.responses.add("annotate circle el 14 group=kilns\nannotate circle el 31 group=kilns")
            script.responses.add("annotate circle el 33 group=kilns\n" +
                "annotate circle el 99 group=kilns\ndone \"Marked\"")
            speech.finish("Circle the items that need attention")
            until { live.conversation.state.value.reply == "Marked" }
            assertEquals(3, script.plans.size)
            assertEquals(listOf(40, 100, 160), helper.annotations.map { it.y })
            assertTrue(helper.annotations.all { it.group == "kilns" && it.element != null })
            script.responses.add("clear_annotations circle\ndone \"Cleared\"")
            speech.finish("Remove the circles")
            until { live.conversation.state.value.reply == "Cleared" }
            assertTrue("annotate:remove:1" in helper.actions)
            script.responses.add("annotate note el 33 \"Waiting for inspection\"\nclick 10 20")
            speech.finish("What is holding up the second firing?")
            until { live.conversation.state.value.reply == "Waiting for inspection" }
            assertTrue(script.plans.last().contains("[33] (280,110)"))
            assertEquals("Waiting for inspection", helper.annotations.last().label)
            assertFalse(helper.actions.any { it.startsWith("click:") || it.startsWith("move:") || it.startsWith("type:") })
            live.conversation.stopSharing()
            until { helper.annotations.isEmpty() }
        } finally {
            live.stopService()
            scope.cancel()
        }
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

    @Test fun aStalledQueueCannotHoldThePlannerOrLeaveALateMark() = runBlocking {
        val fake = FakeLiveHelper().apply { start() }
        val helper = object : LiveHelper by fake {
            override suspend fun overlayAnnotations(annotations: List<LiveOverlayAnnotation>, mode: String) {
                fake.overlayAnnotations(annotations, mode)
                if (mode == "upsert") delay(10_000)
            }
        }
        val error = withTimeout(3_000) {
            runCatching { AnnotationFrames().present(helper, LiveOverlayAnnotation("slow", "pin", 1, 2)) }.exceptionOrNull()
        }
        assertTrue(error is MissingAnnotationTarget)
        assertTrue(fake.annotations.isEmpty())
    }

    @Test fun screenQuestionSharesOnlyCurrentPositionsAndCanOnlyLeaveATemporaryNote() = runBlocking {
        val helper = FakeLiveHelper().apply { start() }
        val request = PlannerRequest("What is holding this up?", frame.copy(jpegB64 = "synthetic"), emptyList(),
            emptyList(), 0, readOnly = true, uiElements = rows.map { it.toSummary() })
        val planner = StreamingPlanner(okhttp3.OkHttpClient())
        val prompt = planner.buildUserContext(request)
        assertTrue(prompt.contains("[33] (280,110)"))
        assertFalse(prompt.contains("Awaiting inspection"))
        assertFalse(planner.buildUserContext(request.copy(frame = frame)).contains("[33]"))
        val note = CommandDslParser.parseLine("""annotate note el 33 "Waiting on quality check" group=late ttl=0""") as LiveCommand.Annotate
        helper.showAnswerNote(note, "reply", frame, rows)
        helper.showAnswerNote(note.copy(kind = "circle"), "bad", frame, rows)
        helper.showAnswerNote(note.copy(elementId = null), "unbound", frame, rows)
        helper.showAnswerNote(note.copy(elementId = 58), "gone", frame, rows)
        val shown = helper.annotations.single()
        assertEquals(15_000L, shown.ttlMs)
        assertNull(shown.group)
        assertEquals("Waiting on quality check", shown.label)
        assertEquals(listOf("annotate:upsert:1"), helper.actions.toList())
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
        assertEquals(LiveCommand.ClearMarks(last = true), CommandDslParser.parseLine("clear_annotations last"))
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

    @Test fun incompleteWindowListBindsToTheVerifiedForegroundAndKeepsTheHighlightExpiry() = runBlocking {
        val helper = FakeLiveHelper().apply { start() }
        val command = CommandDslParser.parseLine("highlight 20 30 40 50") as LiveCommand.Highlight
        helper.showAnnotation(command.asTemporaryMark(), "temp", frame.copy(windows = null), emptyList(), null)
        val mark = helper.annotations.single()
        assertEquals(92L, mark.anchorHwnd)
        assertNull(mark.relX)
        assertNull(mark.anchorWidth)
        assertEquals(400L, mark.ttlMs)
        assertEquals("box", mark.kind)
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
