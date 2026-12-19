package nl.bartvandermeeren.dudan.desktop.live

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class LiveInputTargetTest {
    private fun page(color: Int): String {
        val image = BufferedImage(80, 60, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 80) for (y in 0 until 60) image.setRGB(x, y, color)
        return ByteArrayOutputStream().use {
            ImageIO.write(image, "jpg", it)
            Base64.getEncoder().encodeToString(it.toByteArray())
        }
    }

    private val frame = HelperFrame(
        frameId = 17, foregroundHwnd = 12, activeWindow = "Pelagic Atlas", activeProcess = "pelagic.exe",
        imageWidth = 80, imageHeight = 60, screenWidth = 80, screenHeight = 60, jpegB64 = page(0),
    )
    private val chart = HelperUiElement(
        id = 4, name = "Tides", controlType = "button", hwnd = 12, rect = HelperRect(4, 2, 20, 20),
    )
    private val click = LiveCommand.Click(8, 8, label = "Tides")
    private var observed = LiveInputTarget(11, 31, 12, 12, "Wave icon", "Tides", "button", "Chart settings", chart.rect)
    private val observation = InputObservation(frame.frameId, 31, null)
    private var screen = frame
    private val requests = mutableListOf<Triple<Long, Pair<Int, Int>?, Long?>>()
    private val helper = object : LiveHelper by FakeLiveHelper(capabilities = setOf("target_guard")) {
        override suspend fun inspectTarget(gen: Long, point: Pair<Int, Int>?, prior: Long?, controlType: String?): LiveInputTarget {
            requests += Triple(gen, point, prior)
            return observed
        }
        override suspend fun snapshot(maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?) = screen
    }

    private suspend fun stale(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected the old plan to be discarded")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("stale frame"))
        }
    }

    @Test fun plannedClickChecksTheRealControlWindowGenerationAndPage() = runTest {
        suspend fun inspect() = helper.plannedInputTarget(click, frame, listOf(chart), null, 31, observation)
        assertEquals(observed, inspect())
        assertEquals(Triple(31L, 8 to 8, null), requests.single())
        val valid = observed
        for (other in listOf(
            valid.copy(name = "Currents"), valid.copy(role = "link"), valid.copy(gen = 30),
            valid.copy(hwnd = 21), valid.copy(foreground = 21), valid.copy(rect = chart.rect.copy(x = 6)),
        )) {
            observed = other
            stale { inspect() }
        }
        observed = valid
        stale { helper.plannedInputTarget(click, frame, listOf(chart), null, 31, observation.copy(frameId = 16)) }
        stale { helper.plannedInputTarget(click, frame, listOf(chart), null, 31, observation.copy(generation = 30)) }
        screen = frame.copy(frameId = 18, jpegB64 = page(0xffffff))
        stale { inspect() }
    }

    @Test fun navigationInANestedWindowRequiresTheSameDialogForBothClickForms() = runTest {
        val row = chart.copy(controlType = "listitem", runtimeId = 92)
        val focus = observed.copy(role = "edit", name = "Search", dialog = "", runtimeId = 93)
        val plan = observation.copy(focus = focus)
        val ordinary = observed.copy(role = row.controlType, runtimeId = row.runtimeId, dialog = "")
        val modal = ordinary.copy(inDialog = true, dialog = "Choose chart", dialogId = 42)
        for (command in listOf(click, LiveCommand.ClickElement(row.id))) {
            suspend fun inspect(listed: HelperUiElement, before: InputObservation) =
                helper.plannedInputTarget(command, frame, listOf(listed), 8 to 8, 31, before)

            observed = ordinary
            assertEquals(ordinary, inspect(row, plan))
            // Same list item, pixel, ID and foreground. Only the enclosing window changed.
            observed = modal
            stale { inspect(row, plan) }
            val inside = plan.copy(focus = focus.copy(inDialog = true, dialog = modal.dialog, dialogId = 42))
            assertEquals(modal, inspect(row.copy(layer = 1, dialog = modal.dialog), inside))
        }
    }

    @Test fun clippedOrRepaintedControlsNeedTheSameNativeIdentityAndCheckedPixel() {
        val listed = chart.copy(runtimeId = 92, dialog = "Chart settings", layer = 1)
        val hit = observed.copy(runtimeId = 92, inDialog = true, rect = HelperRect(-5, 0, 40, 30))
        assertTrue(hit.matches(listed, 8 to 8))
        assertTrue(hit.copy(rect = chart.rect.copy(x = 6)).matches(listed, 8 to 8))
        assertFalse(hit.matches(listed, 2 to 8))
        assertFalse(hit.copy(runtimeId = 91).matches(listed, 8 to 8))
        assertFalse(hit.copy(runtimeId = null).matches(listed, 8 to 8))
        assertFalse(hit.copy(dialog = "New chart").matches(listed, 8 to 8))
        assertFalse(hit.matches(listed.copy(layer = 0, dialog = ""), 8 to 8))
    }

    @Test fun anOpaqueHitNeedsTheSameSurfaceAndPinnedPixels() = runTest {
        val guarded = object : LiveHelper by helper {
            override val capabilities = setOf("target_guard", "target_region")
        }
        val canvas = chart.copy(controlType = "custom", name = "Sketch", rect = HelperRect(0, 0, 80, 60))
        observed = observed.copy(role = "unknown", rect = canvas.rect, name = "", dialog = "")
        val drag = LiveCommand.Drag(8, 8, 35, 40)
        suspend fun inspect(el: HelperUiElement, desktop: LiveHelper = guarded) =
            desktop.plannedInputTarget(drag, frame, listOf(el), null, 31, observation)
        assertEquals(observed, inspect(canvas))
        val page = canvas.copy(controlType = "document", runtimeId = 51)
        stale { guarded.plannedInputTarget(drag, frame, listOf(page, canvas), null, 31, observation) }
        observed = observed.copy(documents = listOf(51))
        assertEquals(observed, guarded.plannedInputTarget(drag, frame, listOf(page, canvas), null, 31, observation))
        stale { inspect(canvas, helper) }
        stale { inspect(canvas.copy(runtimeId = 24)) }
        stale { inspect(canvas.copy(hwnd = 21)) }
        stale { inspect(canvas.copy(layer = 1)) }
        stale { inspect(canvas.copy(rect = chart.rect)) }
        stale { inspect(canvas.copy(name = "Delete")) }
        stale { inspect(chart) }
        val button = canvas.copy(controlType = "button")
        observed = observed.copy(name = button.name)
        assertEquals(observed, guarded.plannedInputTarget(
            LiveCommand.ClickElement(button.id), frame, listOf(button), 8 to 8, 31, observation,
        ))
        observed = observed.copy(inDialog = true)
        stale { inspect(canvas) }
    }

    @Test fun aPaintedActionCannotChangeItsLabelBetweenInventoryAndClick() = runTest {
        val guarded = object : LiveHelper by helper {
            override val capabilities = setOf("target_guard", "target_region")
        }
        val action = chart.copy(controlType = "custom", name = "Follow")
        suspend fun inspect() = guarded.plannedInputTarget(
            LiveCommand.ClickElement(action.id), frame, listOf(action), 8 to 8, 31, observation,
        )
        observed = observed.copy(role = "unknown", name = "Unfollow", dialog = "")
        stale { inspect() }
        observed = observed.copy(name = "Delete")
        stale { inspect() }
        observed = observed.copy(name = "follow")
        assertEquals(observed, inspect())
        observed = observed.copy(name = "")
        assertEquals(observed, inspect())
    }

    @Test fun aLookalikePageOrNewDialogCannotRedeemAPlannedCoordinate() = runTest {
        val page = chart.copy(id = 100, controlType = "document", runtimeId = 100)
        observed = observed.copy(dialog = "", documents = listOf(100))
        val before = observed
        suspend fun inspect() = helper.plannedInputTarget(click, frame, listOf(page, chart), null, 31, observation)
        assertEquals(before, inspect())
        observed = before.copy(documents = listOf(101))
        stale { inspect() }
        observed = before.copy(dialog = "Range", inDialog = true, dialogId = 42)
        stale { helper.plannedInputTarget(click, frame, emptyList(), null, 31, observation) }
        val inDialog = observation.copy(focus = observed)
        assertEquals(observed, helper.plannedInputTarget(click, frame, emptyList(), null, 31, inDialog))
        observed = observed.copy(dialogId = 43)
        stale { helper.plannedInputTarget(click, frame, emptyList(), null, 31, inDialog) }
    }

    @Test fun allowingWaitsForEveryQueuedFrameButTakeoverNeverWaitsForDecoding() = runTest {
        val approvals = LiveApprovals(StandardTestDispatcher(testScheduler))
        fun ask() = async(start = UNDISPATCHED) { approvals.ask("Delete chart", frame, 60_000) }
        fun checkFrame(other: HelperFrame) = async(start = UNDISPATCHED) {
            approvals.invalidateIfTargetChanged(other)
        }
        val changed = frame.copy(frameId = 18, jpegB64 = page(0xffffff))
        val first = ask()
        val matching = checkFrame(frame)
        val stale = checkFrame(changed)
        approvals.respond(approvals.pending.value!!.id, true)
        assertNotNull(approvals.pending.value)
        assertFalse(matching.await())
        assertTrue(stale.await())
        assertEquals(ApprovalResult.TargetChanged, first.await())

        val second = ask()
        val oldCheck = checkFrame(changed)
        approvals.invalidate()
        assertNull(approvals.pending.value)
        assertFalse(oldCheck.isCompleted)
        val replacement = ask()
        checkFrame(frame)
        approvals.respond(approvals.pending.value!!.id, true)
        assertEquals(ApprovalResult.Invalidated, second.await())
        assertFalse(oldCheck.await())
        assertEquals(ApprovalResult.Allowed, replacement.await())
    }

    @Test fun aPageChangeDiscardsTheRemainingPlanAndReobservesBeforeTheOnlyClick() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val native = FakeLiveHelper(frame, capabilities = setOf("target_guard", "authorize_turn")).apply {
            strictGenerations = true
            start()
        }
        val next = frame.copy(frameId = 18, jpegB64 = page(0xffffff))
        val generations = mutableListOf<Long>()
        val desktop = object : LiveHelper by native {
            override suspend fun inspectTarget(gen: Long, point: Pair<Int, Int>?, prior: Long?, controlType: String?): LiveInputTarget {
                if (point != null) generations.add(gen)
                return observed.copy(gen = gen)
            }
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ) = (if (generations.isEmpty()) frame else next).asMaskedFixture()
            override suspend fun snapshot(maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?) = next
        }
        val script = LiveMorningJourneyTest.Script()
        script.responses.add("click 8 8 \"Tides\"\npress enter")
        script.responses.add("click 24 12 \"Tides\"\ndone \"Opened\"")
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val controller = LiveSessionController(
            scope, desktop, LocalHeuristicDecisionBackend(), StreamingPlanner(http, preferWebSocket = false),
            SpeechTranscriber(http), prefsProvider = { LivePrefs(enabled = true, openAiApiKey = "fixture") },
        )
        try {
            controller.runCommandPipeline("Bring the tide chart in Pelagic Atlas into view.", sttMs = 0L)
            assertEquals(2, script.plans.size)
            assertEquals(2, generations.distinct().size)
            assertEquals(listOf("click:24,12:left:1"), native.actions.filter {
                it.startsWith("click:") || it.startsWith("press:")
            })
        } finally {
            controller.stopService()
            scope.cancel()
        }
    }

    @Test fun plannerElementUsesOneInspectionWithoutASecondFrameOrValidationRpc() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val native = FakeLiveHelper(frame, capabilities = setOf("target_guard", "target_region", "uia")).apply {
            uiElements += chart.copy(centerX = 14, centerY = 12, runtimeId = 92)
            validateUiHandler = { _, _, _, _, _ -> error("Duplicate point validation") }
            start()
        }
        val points = mutableListOf<Pair<Int, Int>>()
        val desktop = object : LiveHelper by native {
            override suspend fun inspectTarget(
                gen: Long, point: Pair<Int, Int>?, prior: Long?, controlType: String?,
            ): LiveInputTarget {
                if (point != null) {
                    points += point
                    assertEquals("button", controlType)
                }
                return observed.copy(gen = gen, runtimeId = 92, dialog = "")
            }

            override suspend fun snapshot(maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?) =
                error("Unexpected full-frame check")
        }
        val script = LiveMorningJourneyTest.Script()
        script.responses.add("click_el 4\ndone \"Opened\"")
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val controller = LiveSessionController(
            scope, desktop, LocalHeuristicDecisionBackend(), StreamingPlanner(http, preferWebSocket = false),
            SpeechTranscriber(http), prefsProvider = { LivePrefs(enabled = true, openAiApiKey = "fixture") },
        )
        try {
            controller.runCommandPipeline("Bring the tide chart in Pelagic Atlas into view.", sttMs = 0L)
            assertEquals(listOf(14 to 12), points)
            assertEquals(listOf("click:14,12:left:1"), native.actions.filter { it.startsWith("click:") })
        } finally {
            controller.stopService()
            scope.cancel()
        }
    }

    @Test fun keyboardUsesFocusAndTheContainerCanChangeTheRisk() = runTest {
        val key = LiveCommand.Press("enter", label = "Tides")
        val focus = chart.copy(focused = true)
        suspend fun inspect() = helper.plannedInputTarget(
            key, frame, listOf(focus), null, 31, observation.copy(focus = helper.planningFocus(31)),
        )
        assertFalse(inspect()!!.riskyFor(key))
        assertNull(requests.single().second)
        observed = observed.copy(dialog = "Delete chart")
        assertTrue(inspect()!!.riskyFor(key))
        assertFalse(inspect()!!.riskyFor(LiveCommand.Press("ctrl+l")))
        observed = observed.copy(name = "Another field")
        stale { inspect() }
    }

    @Test fun foregroundFocusAndInventoryMayObserveTheSameControlAcrossReflow() = runTest {
        val listed = chart.copy(focused = true, runtimeId = 43)
        val moved = observed.copy(rect = chart.rect.copy(x = 6, y = 1, width = 24), runtimeId = 43)
        val plan = observation.copy(focus = moved)
        suspend fun inspect(el: HelperUiElement) =
            helper.plannedInputTarget(LiveCommand.Press("home"), frame, listOf(el), null, 31, plan)
        assertEquals(moved, inspect(listed))
        stale { inspect(listed.copy(runtimeId = 44)) }
        stale { inspect(listed.copy(runtimeId = null)) }
    }

    @Test fun anIdenticalScreenCannotReplaceTheKeyboardFocusSeenWhilePlanning() = runTest {
        val key = LiveCommand.Press("enter", label = "Tides")
        val plan = observation.copy(focus = helper.planningFocus(31))
        observed = observed.copy(token = 22)
        val bound = helper.plannedInputTarget(key, frame, emptyList(), null, 31, plan)
        assertEquals(11L, bound?.token)
        assertEquals(1, requests.size)
        stale { helper.plannedInputTarget(key, frame, emptyList(), null, 31, observation) }
        stale { helper.plannedInputTarget(key, frame, emptyList(), null, 32, plan) }
    }

    @Test fun aMissedPlanningProbeCanRecoverPlainTypingInTheForegroundEditor() = runTest {
        val field = chart.copy(focused = true, controlType = "edit", runtimeId = 42)
        observed = observed.copy(role = "edit", dialog = "", runtimeId = 42)
        suspend fun recover(command: LiveCommand = LiveCommand.TypeText("north")) =
            helper.plannedInputTarget(command, frame, listOf(field), null, 31, observation)
        val target = recover()
        assertEquals(Triple(31L, null, null), requests.single())
        val payload = Json.parseToJsonElement("""{"cmd":"type_text","text":"north","gen":31}""").jsonObject
        withInputTarget(target) { assertEquals(observed.token, helper.inputTargetToken(payload)) }
        assertEquals(observed, recover(LiveCommand.Press("tab")))
        val valid = observed
        for (invalid in listOf(
            valid.copy(foreground = 23), valid.copy(hwnd = 23), valid.copy(inDialog = true),
            valid.copy(dialog = "New chart"), valid.copy(runtimeId = 91), valid.copy(readOnly = true), valid.copy(role = "button"),
        )) {
            observed = invalid
            stale { recover() }
        }
        stale { helper.plannedInputTarget(LiveCommand.TypeText("x"), frame, emptyList(), null, 31, observation) }
    }

    @Test fun recoveredNavigationCannotChangeAnUnobservedSelectionOrValue() = runTest {
        suspend fun recover(key: String) =
            helper.plannedInputTarget(LiveCommand.Press(key), frame, emptyList(), null, 31, observation)
        val navigation = listOf("up", "arrowdown", "left", "right", "pgup", "pagedown", "home", "end", "ctrl+a")
        for (role in listOf("combobox", "listitem", "radio", "slider", "unknown")) {
            observed = observed.copy(role = role, dialog = "")
            for (key in navigation) stale { recover(key) }
            assertEquals(observed, recover("tab"))
            assertEquals(observed, recover("shift+tab"))
        }
        for (role in listOf("edit", "document")) {
            observed = observed.copy(role = role, dialog = "")
            for (key in navigation) assertEquals(observed, recover(key))
            for (key in listOf("ctrl+l", "ctrl+f")) stale { recover(key) }
        }
    }

    @Test fun aGenericDocumentNeedsPositiveEvidenceThatItCanAcceptText() = runTest {
        observed = observed.copy(role = "document", dialog = "")
        suspend fun type() = helper.plannedInputTarget(LiveCommand.TypeText("north"), frame, emptyList(), null, 31, observation)
        stale { type() }
        observed = observed.copy(readOnly = false)
        assertEquals(observed, type())
    }

    @Test fun aMissedPlanningProbeNeverAuthorizesASubmitOrDestructiveKey() = runTest {
        observed = observed.copy(role = "edit", inDialog = true, dialog = "Publish now")
        for (key in listOf("enter", "ctrl+return", "space", "alt+f4", "shift+delete", "ctrl+s")) {
            stale { helper.plannedInputTarget(LiveCommand.Press(key), frame, emptyList(), null, 31, observation) }
        }
        stale { helper.plannedInputTarget(LiveCommand.TypeText("x\n"), frame, emptyList(), null, 31, observation) }
        assertTrue(requests.isEmpty())
    }

    @Test fun oneAuthorizedStringCompletesWhenTheEditorGrowsAndMarksTheTitleDirty() = runTest {
        val original = frame.copy(activeWindow = "Untitled")
        val field = chart.copy(name = "Draft", controlType = "edit", focused = true)
        screen = original
        observed = observed.copy(name = field.name, role = field.controlType)
        val typed = StringBuilder()
        val editor = object : LiveHelper by helper {
            override suspend fun typeText(text: String, gen: Long?) {
                val payload = Json.parseToJsonElement("""{"cmd":"type_text","gen":$gen}""").jsonObject
                assertEquals(observed.token, inputTargetToken(payload))
                for (character in text) {
                    if (character == '\n') observed = observed.copy(rect = observed.rect.copy(height = 40))
                    screen = screen.copy(activeWindow = "*Untitled")
                    assertEquals(original.foregroundHwnd, screen.foregroundHwnd)
                    typed.append(character)
                }
            }
        }
        val command = LiveCommand.TypeText("Harbor East\nHigh water at noon")
        val plan = observation.copy(focus = editor.planningFocus(31))
        val target = editor.plannedInputTarget(command, original, listOf(field), null, 31, plan)
        withInputTarget(target) { editor.typeText(command.text, 31) }
        assertEquals(command.text, typed.toString())
        assertEquals(1, requests.size)
        assertNotEquals(field.rect, observed.rect)
        assertNotEquals(original.activeWindow, screen.activeWindow)
        // A separate command still needs a fresh plan.
        stale { editor.plannedInputTarget(command, original, listOf(field), null, 31, plan) }
    }

    @Test fun directSelectionAlsoUsesTheSameSingleNativeHit() = runTest {
        val direct = object : LiveHelper by helper {
            override val capabilities = setOf("target_guard", "target_region")
            override suspend fun validateUiElement(
                hwnd: Long?, x: Int?, y: Int?, name: String?, controlType: String?, timeoutMs: Long,
            ): ValidateUiElementResult = error("Redundant validation")
        }
        val selection = chart.copy(centerX = 8, centerY = 8)
        val checked = direct.checkControl(UiElementListResult(hwnd = 12, elements = listOf(selection)), selection, 31)
        assertEquals(observed, checked.inspected)
        assertEquals(Triple(31L, 8 to 8, null), requests.single())
    }

    @Test fun directClickMustStillMatchTheOriginallySelectedControl() = runTest {
        val controls = UiElementListResult(hwnd = 12, elements = listOf(chart))
        suspend fun inspect() = helper.validatedClickTarget(31, 8, 8, chart.name, controls)
        assertEquals(observed, inspect())
        observed = observed.copy(role = "link")
        stale { inspect() }
        observed = observed.copy(role = "button", rect = chart.rect.copy(x = 5))
        stale { inspect() }
    }

    @Test fun keysFollowingAFieldLookupStayBoundToThatFieldForThePermit() = runTest {
        val controls = UiElementListResult(hwnd = 12, elements = listOf(chart.copy(focused = true)))
        val key = Json.parseToJsonElement("""{"cmd":"press","gen":31,"chord":"enter"}""").jsonObject
        val typing = Json.parseToJsonElement("""{"cmd":"type_text","gen":31,"text":"harbor"}""").jsonObject
        withContext(InputPermit(Any(), 31, 123, maxSteps = 3)) {
            helper.bindObservedFocus(controls)
            assertEquals(11L, helper.inputTargetToken(typing))
            observed = observed.copy(token = 22, name = "Another field")
            assertEquals(11L, helper.inputTargetToken(key))
            assertEquals(1, requests.size)
        }
        withContext(InputPermit(Any(), 31, 124)) {
            stale { helper.bindObservedFocus(controls) }
        }
    }

    @Test fun plannerLabelCannotHideAPaymentButtonOrAuthorizeAnUnboundClick() = runTest {
        observed = observed.copy(name = "Pay", leaf = "Card icon")
        val target = helper.plannedInputTarget(click, frame, emptyList(), null, 31, observation)!!
        assertTrue(target.riskyFor(click))
        assertTrue("Pay" in target.approvalLabel(click))
        assertFalse("Tides" in target.approvalLabel(click))
        val before = UiElementListResult(hwnd = 12, elements = listOf(chart.copy(name = "Pay")))
        stale { helper.validatedClickTarget(31, 8, 8, "Pay", before) }
        val clickPayload = Json.parseToJsonElement("""{"cmd":"click","gen":31,"x":8,"y":8}""").jsonObject
        stale { helper.inputTargetToken(clickPayload) }
        stale { withInputTarget(target) { helper.inputTargetToken(clickPayload) } }
        assertEquals(11L, withInputTarget(target, approved = true) { helper.inputTargetToken(clickPayload) })
    }

    @Test fun onlyAnApprovalMayRebindTheOriginalNativeTokenAfterRearming() = runTest {
        val original = observed
        observed = original.copy(token = 22, gen = 32)
        val press = Json.parseToJsonElement("""{"cmd":"press","gen":32,"chord":"enter"}""").jsonObject
        stale { withInputTarget(original) { helper.inputTargetToken(press) } }
        assertTrue(requests.isEmpty())
        assertEquals(22L, withInputTarget(original, approved = true) { helper.inputTargetToken(press) })
        assertEquals(Triple(32L, null, 11L), requests.single())
    }
}
