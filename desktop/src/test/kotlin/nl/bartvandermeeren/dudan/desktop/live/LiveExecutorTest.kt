package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Full controller and Responses streaming parser, with in-process models and a synthetic helper. */
class LiveExecutorTest {
    private class Models(
        private val reuse: Boolean,
        private val inspectFrame: (String?) -> Unit,
        private val inspectDetail: (String?) -> Unit,
        private val inspectEffort: (String) -> Unit,
        private val answer: (PlannerStage, String) -> String,
    ) : Interceptor {
        val calls = CopyOnWriteArrayList<PlannerStage>()
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
            val instructions = body.getValue("instructions").jsonPrimitive.content
            val stage = when {
                instructions.startsWith("Plan the requested") -> PlannerStage.Plan
                instructions.startsWith("Check the previous") -> PlannerStage.Verify
                "Select one step" in instructions -> PlannerStage.Select
                else -> PlannerStage.Direct
            }
            val step = instructions.startsWith("Check the previous input only")
            val fast = step || stage == PlannerStage.Select
            assertEquals(if (fast) "gpt-6-luna" else "gpt-6.1-terra", body.getValue("model").jsonPrimitive.content)
            val content = body.getValue("input").jsonArray.single().jsonObject.getValue("content").jsonArray
            val current = content.lastOrNull { "image_url" in it.jsonObject }?.jsonObject
            if (!step) {
                inspectEffort(body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
                inspectFrame(current?.getValue("image_url")?.jsonPrimitive?.content?.substringAfter(','))
                inspectDetail(current?.getValue("detail")?.jsonPrimitive?.content)
            }
            val text = content.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }.joinToString("\n")
            calls += stage
            val commands = when {
                !reuse && step -> "progress \"Effect visible | Check remaining work\""
                !reuse && stage == PlannerStage.Verify -> "outcomes [[\"verified\",\"Result visible\"]]"
                else -> answer(stage, text).let { line ->
                    when {
                        step && line.startsWith("outcomes ") -> "done \"complete\""
                        step && line == "done \"verified\"" -> "progress \"Effect visible | Check remaining work\""
                        else -> line
                    }
                }
            }
            val delta = buildJsonObject { put("type", "response.output_text.delta"); put("delta", commands + "\n") }
            return Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .body("data: $delta\n\ndata: {\"type\":\"response.completed\"}\n\n".toResponseBody()).build()
        }
    }

    private fun exercise(
        goal: String,
        helper: LiveHelper,
        reuse: Boolean,
        expected: List<Int>,
        inspectFrame: (String?) -> Unit = {},
        inspectDetail: (String?) -> Unit = {},
        inspectEffort: (String) -> Unit = {},
        answer: (PlannerStage, String) -> String,
    ): LiveUiState = runBlocking {
        val models = Models(reuse, inspectFrame, inspectDetail, inspectEffort, answer)
        val http = OkHttpClient.Builder().addInterceptor(models).build()
        val planner = StreamingPlanner(http, preferWebSocket = false, reusePlan = reuse)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture", decisionProvider = DecisionProvider.LocalOnly)
        val controller = LiveSessionController(scope, helper, DecisionGate(http), planner, SpeechTranscriber(http),
            prefsProvider = { prefs })
        try {
            withTimeout(10_000) {
                controller.runCommandPipeline(goal, 0, precomputedDecision = DecisionOutput(true, LiveRoute.ScreenAction, ActionRisk.Safe))
            }
            assertEquals(models.calls.toString(), expected, PlannerStage.entries.map { role -> models.calls.count { it == role } })
            assertEquals(expected.sum(), controller.budget.snapshot().turns)
            controller.state.value
        } finally {
            scope.cancel()
            planner.close()
        }
    }

    @Test fun scientificModeCorrectsAnUnexpectedReciprocalBeforeMultiplication() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        var display = "Standard 0"
        fun redraw() {
            base.uiElements.clear()
            base.uiElements.add(HelperUiElement(1, display, "text"))
            base.uiElements.add(HelperUiElement(2, "Square root", "button", centerX = -1600, centerY = 350))
            base.uiElements.add(HelperUiElement(3, "Scientific", "button", centerX = -1800, centerY = 220))
            base.uiElements.add(HelperUiElement(4, "Reciprocal", "button", centerX = -1700, centerY = 280))
        }
        redraw()
        val helper = object : LiveHelper by base {
            override suspend fun press(chord: String, gen: Long?) {
                base.press(chord, gen)
                display = when (chord) {
                    "1", "4" -> display.removeSuffix("0") + chord
                    "r" -> "1/" + display.substringAfter(' ')
                    "multiply" -> "$display ×"
                    "3" -> "$display 3"
                    "enter" -> display.split(" × ").map(String::toInt).reduce(Int::times).toString()
                    else -> error("Unexpected key $chord")
                }
                redraw()
            }
            override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) {
                base.click(x, y, button, count, speed, gen)
                display = when (base.uiElements.single { it.centerX == x && it.centerY == y }.name) {
                    "Scientific" -> display.replace("Standard", "Scientific")
                    "Reciprocal" -> display.removePrefix("1/")
                    "Square root" -> kotlin.math.sqrt(display.toDouble()).toInt().toString()
                    else -> error("Unexpected control")
                }
                redraw()
            }
        }
        val proposed = CountDownLatch(1)
        val state = exercise("In Windows Calculator, scientific mode, square root of 144 times 3",
            helper, true, listOf(0, 1, 12, 11)) { role, prompt ->
            assertTrue(prompt, "[1] text \"$display\"" in prompt)
            when (role) {
                PlannerStage.Plan -> "remember \"Select scientific mode. Take the square root of 144. Multiply 12 by 3. Verify 36.\""
                PlannerStage.Verify -> when (display) {
                    "1/144" -> {
                        assertTrue("Previous input to verify: \"press r\"" in prompt)
                        assertTrue("Selector should overlap verification", proposed.await(3, TimeUnit.SECONDS))
                        assertEquals(listOf("press:1", "press:4", "press:4", "press:r"),
                            base.actions.filter { it.startsWith("press:") })
                        "say \"failed\""
                    }
                    "36" -> "outcomes [[\"verified\",\"Result visible\"]]"
                    else -> "done \"verified\""
                }
                else -> when (display) {
                    "Standard 0" -> "click_el 3 \"Scientific\""
                    "Scientific 0" -> "press 1"
                    "Scientific 1", "Scientific 14" -> "press 4"
                    "Scientific 144" -> "press r\npress multiply\npress 3\npress enter\ndone \"Premature\""
                    "1/144" -> if ("verification_failed" in prompt) "click_el 4 \"Reciprocal\"" else {
                        proposed.countDown()
                        "press multiply"
                    }
                    "144" -> "click_el 2 \"Square root\""
                    "12" -> "press multiply"
                    "12 ×" -> "press 3"
                    "12 × 3" -> "press enter"
                    "36" -> "done \"36\""
                    else -> error("Unexpected display $display")
                }
            }
        }
        assertEquals("36", display)
        assertEquals(display, state.statusText)
        assertEquals(listOf("click:-1800,220:left:1", "press:1", "press:4", "press:4",
            "press:r", "click:-1700,280:left:1", "click:-1600,350:left:1",
            "press:multiply", "press:3", "press:enter"), base.actions.filter { it.startsWith("press:") || it.startsWith("click:") })
        assertEquals(13, base.snapshotMonitors.size)
    }

    @Test fun noEchoDoesNotAllowAnotherIdenticalKeyOnAnUnchangedScreen() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        base.uiElements.add(HelperUiElement(1, "14", "text"))
        val state = exercise("Set the projector to slide 144", base, false, listOf(2, 0, 0, 1)) { _, _ ->
            "press 4\ndone \"144\""
        }
        assertEquals(1, base.actions.count { it == "press:4" })
        assertTrue(state.statusText.endsWith("?"))
    }

    @Test fun scientificCalculatorRecoversFromLegacyMultiplyRejectionEvenWhenUiaTimesOut() {
        val displays = listOf("Standard 144", "Scientific 144", "12", "12 x", "12 x 3", "36")
        val images = displays.associateWith { display ->
            val image = java.awt.image.BufferedImage(320, 160, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            try {
                g.drawString(display, 30, 30)
                g.drawString("Scientific       Square root       Multiply", 10, 100)
            } finally {
                g.dispose()
            }
            val bytes = java.io.ByteArrayOutputStream()
            javax.imageio.ImageIO.write(image, "jpg", bytes)
            java.util.Base64.getEncoder().encodeToString(bytes.toByteArray())
        }
        val template = HelperFrame(activeWindow = "Calculator", activeProcess = "fixture",
            screenWidth = 320, screenHeight = 160, imageWidth = 320, imageHeight = 160)
        val base = FakeLiveHelper(template).apply { strictGenerations = true }
        var display = displays.first()
        var observed: String? = null
        var rejected = 0
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long) =
                UiElementListResult(timedOut = true)

            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ) = base.snapshot(maxWidth, quality, includeWindows, monitor).copy(jpegB64 = images.getValue(display)).asMaskedFixture()

            override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) {
                base.click(x, y, button, count, speed, gen)
                display = when (x) {
                    30 -> display.replace("Standard", "Scientific")
                    120 -> kotlin.math.sqrt(display.substringAfter("Scientific ").toDouble()).toInt().toString()
                    200 -> "$display x"
                    else -> error("Unexpected target")
                }
            }

            override suspend fun press(chord: String, gen: Long?) {
                if (chord == "multiply") {
                    rejected++
                    error("unknown key")
                }
                base.press(chord, gen)
                display = when (chord) {
                    "3" -> "$display 3"
                    "enter" -> display.split(" x ").map(String::toInt).reduce(Int::times).toString()
                    else -> error("Unexpected input")
                }
            }
        }
        val result = exercise("In Calculator, switch to scientific mode, square root of 144 times 3",
            helper, false, listOf(7, 0, 0, 6), inspectFrame = { frame ->
                observed = images.entries.single { it.value == frame }.key
            }) { _, text ->
            assertTrue("\"action\":\"list_controls\"" in text)
            when (observed) {
                "Standard 144" -> "click 30 100"
                "Scientific 144" -> "click 120 100"
                "12" -> if (rejected == 0) "press multiply\npress 3\npress enter" else {
                    assertTrue("\"reason\":\"unknown_key\"" in text && "validKeys" in text)
                    "click 200 100"
                }
                "12 x" -> "press 3"
                "12 x 3" -> "press enter"
                "36" -> "done \"36\""
                else -> error("Missing screenshot")
            }
        }
        assertEquals(1, rejected)
        assertEquals("36", result.statusText)
        assertEquals(listOf("press:3", "press:enter"), base.actions.filter { it.startsWith("press:") })
    }

    @Test fun countedZoomRejectsBlindSuffixAndSpeculativeThirdPress() {
        for (reuse in listOf(false, true)) {
            val base = FakeLiveHelper().apply { strictGenerations = true }
            val levels = listOf(100, 110, 125, 150)
            var opened = false
            var presses = 0
            base.uiElements.add(HelperUiElement(7, "Dictionaries", "button", centerX = -1200, centerY = 250))
            base.onClickStarted = { opened = true }
            val helper = object : LiveHelper by base {
                override suspend fun guardedSnapshot(
                    gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                    crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
                ): HelperFrame {
                    val section = if (opened) "Dictionaries" else "Library"
                    return base.snapshot(maxWidth, quality, includeWindows, monitor)
                        .copy(activeWindow = "$section at " + levels[presses] + "%")
                }

                override suspend fun press(chord: String, gen: Long?) {
                    assertTrue(opened)
                    assertEquals("ctrl+plus", chord)
                    base.press(chord, gen)
                    presses++
                }
            }
            val calls = if (reuse) listOf(0, 1, 4, 4) else listOf(4, 0, 0, 4)
            exercise("Open the Dictionaries section and zoom in twice", helper, reuse, calls) { role, prompt ->
                if (opened) assertTrue(prompt, "Dictionaries at " + levels[presses] + "%" in prompt)
                if (presses > 0) assertTrue(prompt, "Consecutive inputs delivered: ctrl+plus x$presses" in prompt)
                when {
                    role == PlannerStage.Plan -> "remember \"Open Dictionaries. Increase zoom exactly twice.\""
                    role == PlannerStage.Verify -> if (presses == 2) "outcomes [[\"verified\",\"Result visible\"]]" else "done \"verified\""
                    !opened -> "click_el 7"
                    presses == 0 -> "press Ctrl+plus\npress Ctrl+plus\npress Ctrl+plus\ndone \"Zoomed twice\""
                    presses == 1 -> "press ctrl++"
                    reuse -> "press ctrl+plus"
                    else -> "done \"Dictionaries at 125%\""
                }
            }
            assertEquals(2, presses)
            assertEquals(125, levels[presses])
        }
    }

    @Test fun reorderReacquiresIdsAfterRefusalLateResortAndDisappearance() = reorder(true)

    @Test fun sameReorderingListWithDirectPlanning() = reorder(false)

    private fun reorder(reuse: Boolean) {
        val base = FakeLiveHelper(capabilities = setOf("uia")).apply { strictGenerations = true }
        val wanted = listOf("Acme", "Birch", "Cobalt", "Delta")
        val checked = mutableSetOf("Acme")
        val clicked = mutableListOf<String>()
        var generation = 0
        var stale = false
        var hidden = false
        fun redraw() {
            generation++
            val rows = (wanted + "Echo").filterNot { hidden && it == "Cobalt" }
            base.uiElements.clear()
            for (i in rows.indices) {
                val name = rows[(i + generation) % rows.size]
                val state = if (name in checked) "checked" else "unchecked"
                base.uiElements += HelperUiElement(10 * generation + i, "$name March $state", "checkbox",
                    centerX = -1200 + generation * 10, centerY = 100 + 50 * i)
            }
        }
        redraw()
        val helper = object : LiveHelper by base {
            override suspend fun validateUiElement(
                hwnd: Long?, x: Int?, y: Int?, name: String?, controlType: String?, timeoutMs: Long,
            ): ValidateUiElementResult {
                if (clicked.size == 2 && !stale) {
                    stale = true
                    redraw()
                    return ValidateUiElementResult(valid = false, reason = "target_changed")
                }
                return base.validateUiElement(hwnd, x, y, name, controlType, timeoutMs)
            }
            override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) {
                base.click(x, y, button, count, speed, gen)
                val label = base.uiElements.single { it.centerX == x && it.centerY == y }.name.substringBefore(' ')
                assertTrue(label in wanted && label !in checked)
                clicked.add(label)
                if (clicked.size == 1) hidden = true else checked.add(label)
                redraw()
            }
        }
        val state = exercise("Select the March invoices from Acme, Birch, Cobalt and Delta. Nothing else.",
            helper, reuse, if (reuse) listOf(0, 1, 8, 5) else listOf(7, 0, 0, 5)) { role, prompt ->
            val rows = prompt.lines().filter { it.startsWith("[") && " checkbox " in it }
            val all = wanted.all { item -> rows.any { "$item March checked" in it } }
            when (role) {
                PlannerStage.Plan -> "remember \"Select only March invoices for Acme, Birch, Cobalt and Delta.\""
                PlannerStage.Verify -> when {
                    all -> "outcomes [[\"verified\",\"Result visible\"]]"
                    clicked.size == 1 -> "say \"failed\""
                    else -> "done \"verified\""
                }
                else -> {
                    assertEquals(reuse, "Plan (never authorization)" in prompt)
                    if (generation == 4) assertTrue("stale_target" in prompt)
                    val target = wanted.firstNotNullOfOrNull { item -> rows.find { "$item March unchecked" in it } }
                    when {
                        target != null -> "click_el " + target.substringAfter('[').substringBefore(']')
                        all -> "done \"Four selected\""
                        else -> {
                            hidden = false
                            redraw()
                            "wait 100"
                        }
                    }
                }
            }
        }
        assertTrue(stale)
        assertEquals(listOf("Birch", "Birch", "Delta", "Cobalt"), clicked)
        assertEquals(wanted.toSet(), checked)
        assertEquals("Four selected", state.statusText)
    }

    @Test fun repeatedFailureOfTheSameActionEscalatesOnlyAfterTheSecondMiss() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val efforts = mutableListOf<String>()
        val state = exercise("Select the marked row", base, false, listOf(4, 0, 0, 0),
            inspectEffort = { efforts.add(it) }) { _, _ ->
            when (efforts.size) {
                1 -> "click_el 403"
                2, 3 -> "click_el 404"
                else -> "ask \"Which row?\""
            }
        }
        assertEquals(listOf("none", "none", "none", "low"), efforts)
        assertEquals("Which row?", state.statusText)
        assertFalse(base.actions.any { it.startsWith("click:") })
    }

    @Test fun directPlannerRecoversFromUnknownKeyAndMissingTargetOnUnfamiliarSurface() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        base.uiElements.add(HelperUiElement(7, "Next folio", "button", centerX = -206, centerY = 18))
        base.onClickStarted = { base.uiElements.add(HelperUiElement(8, "Sheet 2 illuminated", "text")) }
        var turn = 0
        val efforts = mutableListOf<String>()
        val state = exercise("In Folio Loom, schuif het volgende blad onder de leeslamp",
            base, false, listOf(4, 0, 0, 2), inspectEffort = { efforts.add(it) }) { _, text ->
            when (++turn) {
                1 -> "press folio_next\npress enter\ndone \"Wrong\""
                2 -> {
                    assertTrue("\"reason\":\"unknown_key\"" in text && "validKeys" in text && "multiply" in text)
                    "click_el 404\npress enter"
                }
                3 -> {
                    assertTrue("\"reason\":\"missing_target\"" in text && "Next folio" in text)
                    "click_el 7"
                }
                else -> {
                    assertTrue("Previous input to verify:" in text && "Sheet 2 illuminated" in text)
                    "done \"Volgend blad\""
                }
            }
        }
        assertEquals("Volgend blad", state.statusText)
        assertEquals(listOf("none", "low", "none", "none", "none"), efforts)
        assertEquals(1, base.actions.count { it.startsWith("click:") })
        assertFalse(base.actions.any { it.startsWith("press:") })
    }

    @Test fun spindleAtlasFindsTheMarkedChordAfterAnInventedKeyAndChecksTheNamedSpool() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val name = "Zilte maan boven de duinen 🧵"
        val goal = "Geef in Spindle Atlas de getijdenklos de naam '$name' en laat drie windingen zien."
        var turns = 0
        val field = HelperUiElement(81, "Klosnaam", "edit", focused = true)
        base.uiElements.add(field)
        base.uiElements.add(HelperUiElement(82, "Wikkelen (Ctrl+Shift+F19)", "button"))
        val helper = object : LiveHelper by base {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ) = base.snapshot(maxWidth, quality, includeWindows, monitor)
                .copy(activeWindow = "Spindle Atlas · windingen $turns", activeProcess = "spindle-fixture")

            override suspend fun typeText(text: String, gen: Long?) {
                assertTrue(base.uiElements[0].focused)
                base.typeText(text, gen)
                base.uiElements[0] = field.copy(name = text)
            }

            override suspend fun press(chord: String, gen: Long?) {
                assertEquals(name, base.uiElements[0].name)
                assertEquals("ctrl+shift+f19", chord)
                base.press(chord, gen)
                turns++
            }
        }
        val state = exercise(goal, helper, true, listOf(0, 1, 6, 5)) { role, prompt ->
            assertTrue(goal in prompt && "Spindle Atlas · windingen $turns" in prompt)
            when {
                role == PlannerStage.Plan -> "remember \"Benoem de getijdenklos, wikkel drie slagen en controleer de stand.\""
                role == PlannerStage.Verify -> {
                    assertTrue("edit \"$name\"" in prompt)
                    if (turns == 3) "outcomes [[\"verified\",\"Result visible\"]]" else "done \"verified\""
                }
                "edit \"Klosnaam\"" in prompt -> if ("\"reason\":\"unknown_key\"" in prompt) {
                    assertTrue("draadslag" in prompt && "validKeys" in prompt)
                    "type \"$name\"\npress draadslag"
                } else "press draadslag\npress enter"
                turns == 3 -> "done \"Drie windingen\""
                else -> {
                    assertTrue("Wikkelen (Ctrl+Shift+F19)" in prompt)
                    if (turns > 0) assertTrue("ctrl+shift+f19 x$turns" in prompt)
                    "press VK_CONTROL+VK_SHIFT+VK_F19"
                }
            }
        }
        assertEquals(3, turns)
        assertEquals(1, base.actions.count { it.startsWith("type:") })
        assertEquals("Drie windingen", state.statusText)
    }

    @Test fun uncertainTimeoutReturnsAnObservationAndNeverReplaysThePress() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val helper = object : LiveHelper by base {
            override suspend fun press(chord: String, gen: Long?) {
                base.press(chord, gen)
                withTimeout(1) { awaitCancellation() }
            }
        }
        var turn = 0
        val state = exercise("Advance the projector by one slide", helper, false, listOf(2, 0, 0, 0)) { _, text ->
            if (++turn == 2) {
                assertTrue("\"reason\":\"timeout\"" in text && "\"outcome\":\"unknown\"" in text)
            }
            "press page down\ndone \"Advanced\""
        }
        assertEquals(1, base.actions.count { it == "press:pagedown" })
        assertEquals(ExecutionIssue.from(java.net.SocketTimeoutException(), "").message, state.statusText)
    }

    @Test fun detailIncreasesForEmptyControlListsAndCoordinateClicksOnly() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val details = mutableListOf<String?>()
        val helper = object : LiveHelper by base {
            override suspend fun press(chord: String, gen: Long?) {
                base.press(chord, gen)
                base.uiElements.add(HelperUiElement(8, "Set pivot", "button", centerX = -400, centerY = 180))
            }
        }
        exercise("In Reedwheel, centre the motif around its pivot", helper, false, listOf(4, 0, 0, 4),
            inspectDetail = { details.add(it) }) { _, _ ->
            when (details.size) {
                1 -> "press VK_F21"
                2 -> "click 50 50"
                3 -> "click_el 8"
                else -> "done \"Pivot set\""
            }
        }
        assertEquals(listOf("high", "low", "high", "low", "high"), details)
    }

    @Test fun autocompleteAfterFullDeliveryReportsUnverifiedAndNeverRepeatsTheText() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val field = HelperUiElement(7, "Collection", "edit", focused = true)
        base.uiElements.add(field)
        val failure = typingFailure(IllegalStateException("typing_unverified"))
        assertTrue(failure is TypingUnverified)
        val helper = object : LiveHelper by base {
            override suspend fun typeText(text: String, gen: Long?) {
                base.typeText(text, gen)
                base.uiElements[0] = field.copy(name = "$text 2027")
                throw failure
            }
        }
        val state = exercise("Find the dune glass collection in Reedwheel", helper, false, listOf(2, 0, 0, 0)) { _, text ->
            if (base.actions.any { it.startsWith("type:") }) {
                assertTrue("Dune glass collection 2027" in text)
                assertTrue("\"reason\":\"typing_unverified\"" in text && "\"outcome\":\"unknown\"" in text)
            }
            "type \"Dune glass collection\"\npress enter"
        }
        assertEquals(ExecutionIssue.from(failure, "").message, state.statusText)
        assertNotEquals(ExecutionIssue.from(TypingInterrupted(failure), "").message, state.statusText)
        assertEquals(listOf("type:Dune glass collection"), base.actions.filter { it.startsWith("type:") || it.startsWith("press:") })
    }

    @Test fun typingAfterDispatchStaysUncertainAcrossNativeAndTransportFailures() {
        for (error in listOf(
            typingFailure(HelperCaptureBlockedException()),
            typingFailure(IllegalStateException("typing_interrupted")),
            TypingInterrupted(IllegalStateException("stale frame")),
            TypingInterrupted(IllegalStateException("foreground_changed")),
        )) {
            val issue = ExecutionIssue.from(error, "type")
            assertEquals("typing_interrupted", issue.reason)
            assertTrue(issue.uncertain)
        }
    }

    @Test fun partialAddressNeverTriggersEnterOrAnAutomaticRetry() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val url = "https://example.invalid/" + "x".repeat(42)
        val field = HelperUiElement(7, "Destination", "edit", focused = true)
        base.uiElements.add(field)
        val interrupted = TypingInterrupted(IllegalStateException("typing_interrupted"))
        val helper = object : LiveHelper by base {
            override suspend fun typeText(text: String, gen: Long?) {
                assertEquals(url, text)
                base.typeText(text.take(32), gen)
                base.uiElements[0] = field.copy(name = text.take(32))
                throw interrupted
            }
        }
        val state = exercise("Find me a cycling route on this map", helper, false, listOf(2, 0, 0, 0)) { _, text ->
            if (base.actions.any { it.startsWith("type:") }) {
                assertTrue("\"reason\":\"typing_interrupted\"" in text && "\"outcome\":\"unknown\"" in text)
            }
            "type \"$url\"\npress enter\ndone \"Route found\""
        }
        assertEquals(66, url.length)
        assertEquals(ExecutionIssue.from(interrupted, "").message, state.statusText)
        assertEquals(listOf("type:" + url.take(32)), base.actions.filter { it.startsWith("type:") || it.startsWith("press:") })
    }

    @Test fun missedSnapshotPreservesVerificationAndNeverReplaysTheInput() {
        val base = FakeLiveHelper(capabilities = setOf("uia", "authorize_turn")).apply { strictGenerations = true }
        var frames = 0
        val helper = object : LiveHelper by base {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                assertTrue(requireNotNull(leaseSteps) > 1)
                assertEquals(false, allowHwndChange)
                if (++frames == 2) throw java.net.SocketTimeoutException()
                return base.snapshot(maxWidth, quality, includeWindows, monitor)
            }
        }
        val state = exercise("Advance the projector by one slide", helper, false, listOf(2, 0, 0, 1)) { _, text ->
            if (frames == 1) "press page down\npress enter" else {
                assertTrue(text, "\"reason\":\"timeout\"" in text && "\"action\":\"snapshot\"" in text)
                assertTrue(text, "Previous input to verify: \"press page down\"" in text)
                "ask \"Can you see the new slide?\""
            }
        }
        assertEquals(3, frames)
        assertEquals(listOf("press:pagedown"), base.actions.filter { it.startsWith("press:") })
        assertEquals("Can you see the new slide?", state.statusText)
    }

    @Test fun unavailableHelperExplainsWhyWorkCouldNotStart() {
        val helper = object : LiveHelper by FakeLiveHelper() {
            override suspend fun start(): Boolean = false
        }
        val state = exercise("Advance the projector by one slide", helper, false, listOf(0, 0, 0, 0)) { _, _ ->
            error("Cannot plan with no screen")
        }
        assertEquals(LivePhase.Error, state.phase)
        assertTrue("Dudan Live" in state.statusText)
    }

    @Test fun localShortcutFailureFallsThroughToPlannerWithNoBlindRetry() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val helper = object : LiveHelper by base {
            override suspend fun press(chord: String, gen: Long?) {
                base.press(chord, gen)
                throw java.net.SocketTimeoutException()
            }
        }
        val state = exercise("Press enter", helper, false, listOf(1, 0, 0, 0)) { _, text ->
            assertTrue(text, "\"reason\":\"timeout\"" in text && "\"outcome\":\"unknown\"" in text)
            "ask \"Did Enter work?\""
        }
        assertEquals("Did Enter work?", state.statusText)
        assertEquals(1, base.actions.count { it == "press:enter" })
    }

    @Test fun failedFocusCannotAuthorizeTypingInTheOldWindow() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val helper = object : LiveHelper by base {
            override suspend fun focusWindow(query: String, gen: Long?) =
                HelperWindow(28, query, "fixture", 0, 0, 320, 160, focused = false)
        }
        val state = exercise("Write hello in the reading journal", helper, false, listOf(2, 0, 0, 0)) { _, text ->
            if ("\"reason\":\"stale_target\"" in text) "ask \"Can you open the journal?\""
            else "focus \"Journal\"\ntype \"Hello\""
        }
        assertEquals("Can you open the journal?", state.statusText)
        assertFalse(base.actions.any { it.startsWith("type:") })
    }

    @Test fun localFocusProofNeedsTheActualEditAndUsesAFreshObservation() {
        val base = FakeLiveHelper().apply { strictGenerations = true }
        val field = HelperUiElement(7, "Folio", "edit", centerX = -206, centerY = 18)
        base.uiElements.add(field)
        base.onClickStarted = { base.uiElements[0] = field.copy(focused = true) }
        val state = exercise("Put the caret inside the Folio field", base, false, listOf(1, 0, 0, 1)) { _, _ ->
            "click_el 7\ndone \"Untrusted summary\""
        }
        assertEquals(2, base.snapshotMonitors.size)
        assertTrue(state.statusText.contains("Folio"))
        assertFalse(state.statusText.contains("Untrusted"))
    }

    @Test fun terminalClickWithUnchangedControlAndPixelsAsksWithoutClaimingSuccess() {
        val base = FakeLiveHelper(capabilities = setOf("uia")).apply { strictGenerations = true }
        base.uiElements.add(HelperUiElement(7, "Side panel", "button", centerX = -206, centerY = 18))
        val state = exercise("Bring up the side panel", base, false, listOf(1, 0, 0, 0)) { _, _ ->
            "click_el 7\ndone \"Panel visible\""
        }
        assertEquals(2, base.snapshotMonitors.size)
        assertEquals(1, base.actions.count { it.startsWith("click:") })
        assertTrue(state.statusText.endsWith("?"))
        assertFalse(state.statusText.contains("Panel visible"))
    }

    @Test fun singleClickShortcutAlsoObservesTheEffectInPushToTalk() {
        val base = FakeLiveHelper(capabilities = setOf("uia"))
        val field = HelperUiElement(7, "Folio", "edit", centerX = -206, centerY = 18)
        base.uiElements.add(field)
        base.onClickStarted = { base.uiElements[0] = field.copy(focused = true) }
        var after = 0
        val helper = object : LiveHelper by base {
            override suspend fun listUiElements(hwnd: Long?, maxElements: Int, timeoutMs: Long): UiElementListResult {
                if (base.actions.any { it.startsWith("click:") }) after++
                return base.listUiElements(hwnd, maxElements, timeoutMs)
            }
        }
        val state = exercise("Click Folio", helper, false, listOf(0, 0, 0, 0)) { _, _ ->
            error("Fresh focus is sufficient")
        }
        assertEquals(1, after)
        assertTrue("Folio" in state.statusText)
    }

    @Test fun motionElsewhereCannotProveAClickAndAChangedCropIsEvidenceOnly() = runBlocking {
        fun image(x: Int): String {
            val pixels = java.awt.image.BufferedImage(640, 480, java.awt.image.BufferedImage.TYPE_INT_RGB)
            for (i in 0..15) for (j in 0..15) pixels.setRGB(x + i, 100 + j, 0xffffff)
            val bytes = java.io.ByteArrayOutputStream()
            javax.imageio.ImageIO.write(pixels, "jpg", bytes)
            return java.util.Base64.getEncoder().encodeToString(bytes.toByteArray())
        }
        val before = HelperFrame(imageWidth = 640, imageHeight = 480, foregroundHwnd = 1, jpegB64 = image(600))
        val evidence = LiveActionEvidence(before, LiveCommand.Click(120, 110), null, null)
        assertNull(evidence.changedRegion(before.copy(jpegB64 = image(480))))
        val after = before.copy(jpegB64 = image(120))
        assertNotNull(evidence.changedRegion(after))
        assertNull(evidence.confirmedFocus(PlannerRequest("Show titles", after, emptyList(), emptyList(), 2)))
        assertNull(evidence.changedRegion(after.copy(foregroundHwnd = 2)))
        val drag = LiveActionEvidence(before, LiveCommand.Drag(60, 110, 120, 110), null, null)
        assertFalse(drag.gestureVisible(before.copy(jpegB64 = image(480), cursorX = 120, cursorY = 110)))
        assertTrue(drag.gestureVisible(after))
    }

    @Test fun selectorCanRequestANewPlanAndAskBeforeActing() {
        val base = FakeLiveHelper()
        var plans = 0
        val state = exercise("Light up the next empty workbench", base, true, listOf(0, 2, 2, 0)) { role, prompt ->
            when (role) {
                PlannerStage.Plan -> "remember \"Find workbench " + (++plans) + "\""
                else -> if (plans == 1) "replan" else {
                    assertTrue("Find workbench 2" in prompt)
                    "ask \"Which workbench?\"\npress enter"
                }
            }
        }
        assertEquals("Which workbench?", state.statusText)
        assertFalse(base.actions.any { it.startsWith("press:") })
    }

    @Test fun incompleteFinalCheckDiscardsSuccessAndAllowsClarification() {
        val base = FakeLiveHelper()
        val state = exercise("Place both pages on the light table", base, true, listOf(0, 1, 3, 3)) { role, prompt ->
            when (role) {
                PlannerStage.Plan -> "remember \"Check both pages on the light table.\""
                PlannerStage.Verify -> "done \"verified\""
                else -> when {
                    "\"reason\":\"incomplete\"" in prompt -> "ask \"Where is the second page?\""
                    "Previous input to verify" in prompt -> "say \"All good\"\ndone \"Both pages\""
                    else -> "press enter"
                }
            }
        }
        assertEquals("Where is the second page?", state.statusText)
        assertEquals(1, base.actions.count { it.startsWith("press:") })
    }

    @Test fun controlValidationAndAuthorizationOverlapButAnInvalidTargetNeverReceivesInput() {
        val base = FakeLiveHelper(capabilities = setOf("uia", "authorize_turn")).apply { strictGenerations = true }
        base.uiElements.add(HelperUiElement(7, "Folio", "button", centerX = -206, centerY = 18))
        val validating = CompletableDeferred<Unit>()
        val authorized = CompletableDeferred<Unit>()
        val helper = object : LiveHelper by base {
            override suspend fun validateUiElement(
                hwnd: Long?, x: Int?, y: Int?, name: String?, controlType: String?, timeoutMs: Long,
            ): ValidateUiElementResult {
                validating.complete(Unit)
                authorized.await()
                return ValidateUiElementResult(valid = false, reason = "timeout")
            }

            override suspend fun authorizeTurn(
                gen: Long, maxSteps: Int, ttlMs: Long, allowHwndChange: Boolean, sourceFrame: Long?,
            ): TurnLease {
                validating.await()
                val lease = base.authorizeTurn(gen, maxSteps, ttlMs, allowHwndChange, sourceFrame)
                authorized.complete(Unit)
                return lease
            }
        }
        val state = exercise("Click Folio", helper, false, listOf(1, 0, 0, 0)) { _, text ->
            assertTrue(text, "\"reason\":\"timeout\"" in text && "\"outcome\":\"failed\"" in text)
            "ask \"Is the folio still open?\""
        }
        assertEquals("Is the folio still open?", state.statusText)
        assertTrue(authorized.isCompleted)
        assertFalse(base.actions.any { it.startsWith("click:") })
    }
}
