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
    private val line = "reflex_el 81234 60 750 \"Option\""
    private val el = HelperUiElement(81234, "Option", "listitem", HelperRect(-200, 80, 60, 40),
        centerX = -170, centerY = 100, hwnd = 100, runtimeId = 81234)

    @Test fun onlyBoundedSelectionCommandsAreAccepted() {
        for (invalid in listOf(
            line.replace("60 750", "66 750"), line.replace("750", "0"), line.replace("750", "1201"),
            line.replace("Option", "Send"), "confirm $line", "$line press enter", "reflex_el 12 13",
        )) assertNull(invalid, CommandDslParser.parseLine(invalid))
    }

    @Test fun accessibleRulesRequireAnUnambiguousNonCommandControl() {
        val cmd = CommandDslParser.parseLine(line) as ReflexCommand
        val target = cmd.ground(frame, listOf(el))!!
        assertEquals(75 to 50, target.point)
        assertEquals(750, target.rule.getValue("limit").jsonPrimitive.int)
        assertEquals(81234, target.rule.getValue("element").jsonObject.getValue("runtime_id").jsonPrimitive.int)
        assertNull(cmd.ground(frame.copy(jpegB64 = ""), listOf(el)))
        assertNull(cmd.ground(frame.copy(foregroundHwnd = 0), listOf(el)))
        assertNull(cmd.ground(frame, emptyList()))
        assertEquals("Option", target.rule.getValue("element").jsonObject.getValue("name").jsonPrimitive.content)
        assertNull(cmd.ground(frame, listOf(el, el.copy(id = 2))))
        assertNull(cmd.ground(frame, listOf(el.copy(name = "Delete"))))
        assertNull(cmd.ground(frame, listOf(el.copy(controlType = "button"))))
        assertNull(cmd.ground(frame, listOf(el.copy(hwnd = 101))))
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(8_000) {
        while (!condition()) delay(10)
    }

    private enum class Exit { Complete, Decline, Redirect, Takeover }

    private fun journey(exit: Exit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var speech: TranscriptReplay
        val base = FakeLiveHelper(frame = frame, capabilities = setOf("uia", "reflex_el"))
        base.uiElements.add(el)
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val helper = object : LiveHelper by base {
            override suspend fun reflexElement(rule: JsonObject, gen: Long): ReflexResult {
                assertEquals(el.name, rule.getValue("element").jsonObject.getValue("name").jsonPrimitive.content)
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
        )
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.state.value.sharing }
            script.responses.add("$line\ntype \"ignored\"\npress enter")
            speech.finish("Keep selecting the Option list item whenever it appears")
            until { live.approval.value != null }
            val request = live.approval.value!!
            assertFalse(request.sendMessage)
            assertTrue(request.detail.contains("750"))
            assertFalse(started.isCompleted)
            live.respond(request.id, exit != Exit.Decline)
            if (exit != Exit.Decline) {
                until { started.isCompleted }
                assertTrue(base.overlays.any { el.name in it && "60" in it })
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
    @Test fun decliningNeverArmsInput() = journey(Exit.Decline)
    @Test fun spokenStopCancelsRunningRule() = journey(Exit.Redirect)
    @Test fun takeoverEventCancelsRunningRule() = journey(Exit.Takeover)
}
