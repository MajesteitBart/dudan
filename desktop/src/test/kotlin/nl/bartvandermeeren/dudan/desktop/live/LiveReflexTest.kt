package nl.bartvandermeeren.dudan.desktop.live

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class LiveReflexTest {
    private val frame = HelperFrame(
        frameId = 12, foregroundHwnd = 100, activeWindow = "Fixture", activeProcess = "fixture.exe",
        imageWidth = 160, imageHeight = 120, screenWidth = 320, screenHeight = 240, originX = -320,
        jpegB64 = ByteArrayOutputStream().let {
            ImageIO.write(BufferedImage(160, 120, BufferedImage.TYPE_INT_RGB), "jpg", it)
            Base64.getEncoder().encodeToString(it.toByteArray())
        },
    )
    private val line = "reflex 80 60 24 24 60 750 \"bright disc\""
    private val command = CommandDslParser.parseLine(line) as ReflexCommand

    @Test fun boundedRuleBindsTheActualApprovedCrop() {
        val target = command.ground(frame, emptyList())!!
        assertEquals(80 to 60, target.point)
        assertEquals(100, target.rule.getValue("proof").jsonArray.size)
        assertEquals(-184, target.rule.getValue("crop").jsonObject.getValue("x").jsonPrimitive.int)
        assertEquals(750, target.rule.getValue("limit").jsonPrimitive.int)
        assertNull(command.ground(frame, emptyList(), threshold = 89))
        assertEquals(98, command.ground(frame, emptyList(), threshold = 98)!!.rule.getValue("threshold").jsonPrimitive.int)
        val edge = command.copy(crop = HelperRect(0, 0, 20, 20)).ground(frame.copy(originX = 0), emptyList())!!
        assertEquals(0, edge.rule.getValue("crop").jsonObject.getValue("x").jsonPrimitive.int)
        assertNull(command.ground(frame.copy(jpegB64 = ""), emptyList()))
        assertNull(command.ground(frame.copy(foregroundHwnd = 0), emptyList()))
        assertNull(command.copy(crop = HelperRect(-1, 0, 20, 20)).ground(frame, emptyList()))
        for (invalid in listOf(
            line.replace("60 750", "66 750"), line.replace("750", "0"), line.replace("750", "1201"),
            line.replace("bright disc", "Send"), "confirm $line", "$line press enter", "reflex 12 13",
        )) assertNull(invalid, CommandDslParser.parseLine(invalid))
    }

    @Test fun accessibleRulesRequireAnUnambiguousNonCommandControl() {
        val cmd = CommandDslParser.parseLine("reflex_el 1 4 5 \"Option\"") as ReflexCommand
        val el = HelperUiElement(1, "Option", "listitem", HelperRect(-200, 80, 60, 40), hwnd = 100)
        val target = cmd.ground(frame, listOf(el))!!
        assertEquals("Option", target.rule.getValue("element").jsonObject.getValue("name").jsonPrimitive.content)
        assertNull(cmd.ground(frame, listOf(el, el.copy(id = 2))))
        assertNull(cmd.ground(frame, listOf(el.copy(name = "Delete"))))
        assertNull(cmd.ground(frame, listOf(el.copy(controlType = "button"))))
        assertNull(cmd.ground(frame, listOf(el.copy(hwnd = 101))))
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(8_000) {
        while (!condition()) delay(10)
    }

    private enum class Exit { Complete, Decline, Redirect, Takeover, Disabled }

    private fun journey(exit: Exit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var speech: TranscriptReplay
        val base = FakeLiveHelper(frame = frame, capabilities = setOf("reflex"))
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val helper = object : LiveHelper by base {
            override suspend fun reflex(rule: JsonObject, gen: Long): ReflexResult {
                assertTrue(started.complete(Unit))
                try {
                    if (exit != Exit.Complete) awaitCancellation()
                    return ReflexResult(17, "foreground_changed")
                } finally {
                    finished.complete(Unit)
                }
            }
        }
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, targetSelector = LunaTargetSelector(http),
            speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
            experimentalReflex = exit != Exit.Disabled,
        )
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.state.value.sharing }
            script.responses.add("$line\ntype \"ignored\"\npress enter")
            speech.finish(if (exit == Exit.Takeover) "Click the red target whenever it appears" else "Keep clicking the item that lights up")
            if (exit == Exit.Disabled) {
                until { live.conversation.state.value.reply.orEmpty().startsWith("Experiment") || live.approval.value != null }
                val plan = script.plans.single()
                assertTrue("reflex_el" in plan)
                assertFalse("reflex " in plan || "solid-color" in plan)
                assertNull(live.approval.value)
                assertFalse(started.isCompleted)
                assertTrue(base.actions.none { it.startsWith("press") || it.startsWith("type") || it.startsWith("click") })
                return@runBlocking
            }
            until { live.approval.value != null }
            assertTrue("reflex <centerX>" in script.plans.single())
            val request = live.approval.value!!
            assertFalse(request.sendMessage)
            assertTrue(request.detail.contains("750"))
            assertFalse(started.isCompleted)
            live.respond(request.id, exit != Exit.Decline)
            if (exit != Exit.Decline) {
                until { started.isCompleted }
                assertTrue(base.overlays.any { "bright disc" in it && "60" in it })
                if (exit != Exit.Complete) {
                    if (exit == Exit.Takeover) base._events.emit(HelperEvent.UserTakeover("mouse", 123))
                    else speech.finish("Nee. Wacht.")
                    until { finished.isCompleted && !base.isHelperActing }
                } else {
                    until { "17" in live.conversation.state.value.reply.orEmpty() }
                }
            } else {
                until { live.approval.value == null && !base.isHelperActing }
                assertFalse(started.isCompleted)
            }
            assertTrue("reflex_el" in script.plans.single())
            assertFalse(base.actions.any { it.startsWith("press") || it.startsWith("type") || it.startsWith("click") })
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun onePlanAndOneApprovalCoverTheWholeRule() = journey(Exit.Complete)
    @Test fun disabledVisualReflexIsOmittedAndRefusedBeforeApproval() = journey(Exit.Disabled)
    @Test fun decliningNeverArmsInput() = journey(Exit.Decline)
    @Test fun spokenStopCancelsRunningRule() = journey(Exit.Redirect)
    @Test fun takeoverEventCancelsRunningRule() = journey(Exit.Takeover)
}
