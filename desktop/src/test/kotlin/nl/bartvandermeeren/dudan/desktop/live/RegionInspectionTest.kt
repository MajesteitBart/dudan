package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class RegionInspectionTest {
    private val overview = HelperFrame(
        frameId = 10, foregroundHwnd = 77, activeWindow = "Atlas", activeProcess = "fixture",
        screenWidth = 1440, screenHeight = 2560, originX = -1440, originY = -300,
        imageWidth = 540, imageHeight = 960, jpegB64 = "AQ==",
    )

    @Test fun closeUpsAreStrictlyBoundedAndFencedToTheOriginalWindow() = runBlocking {
        val helper = FakeLiveHelper(overview)
        val inspect = RegionInspection()
        for (invalid in listOf("-1 1 4 4", "0 0 0 2", "1 2 3", "0 0 4 4 click", "2147483648 0 5 5")) {
            assertNull(CommandDslParser.parseLine("inspect $invalid"))
        }
        assertNull(CommandDslParser.parseLine("confirm inspect 1 1 2 2"))
        assertFalse(inspect.request(overview, HelperRect(Int.MAX_VALUE, 0, 100, 8)))
        assertFalse(inspect.request(overview, HelperRect(0, 0, 540, 960)))
        val edge = HelperRect(539, 959, 1, 1)
        assertEquals(HelperRect(-3, 2257, 3, 3), overview.nativeRegion(edge))
        assertTrue(inspect.request(overview, edge))
        assertNull(inspect.take(helper, overview.copy(foregroundHwnd = 78)))
        assertTrue(helper.snapshotMonitors.isEmpty())
        assertTrue(inspect.request(overview, edge))
        assertNull(inspect.take(helper, overview)) // Helper fell back to the full frame.
        assertFalse(inspect.request(overview, edge))
        assertNull(inspect.take(helper, overview))
        assertFalse(inspect.request(overview, edge))
        inspect.afterInput()
        assertTrue(inspect.request(overview, edge))
    }

    @Test fun endlesslyInspectingTheSameAreaStopsAfterTwoCloseUpsAndOneRetry() = runBlocking {
        val base = FakeLiveHelper(overview)
        var crops = 0
        val helper = object : LiveHelper by base {
            override suspend fun snapshotCropped(
                crop: HelperRect, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
            ): HelperFrame {
                crops++
                return overview.copy(
                    frameId = 10L + crops, jpegB64 = "Ag==", originX = crop.x, originY = crop.y,
                    screenWidth = crop.width, screenHeight = crop.height, imageWidth = crop.width, imageHeight = crop.height,
                ).asMaskedFixture()
            }
        }
        val script = Script()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/v1/responses") script.responses.add("inspect 30 60 120 180")
            script.intercept(chain)
        }.build()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        lateinit var speech: TranscriptReplay
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { LivePrefs(enabled = true, openAiApiKey = "fixture") },
            speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        try {
            live.applyPrefs(LivePrefs(enabled = true, openAiApiKey = "fixture"))
            withTimeout(5_000) {
                while (!live.state.value.helperRunning) delay(5)
                live.startConversation(allowApiPlanning = true)
                while (!live.conversation.state.value.sharing) delay(5)
                speech.finish("Find the narrowest contour in this map and select it")
                while (live.conversation.state.value.pendingQuestion.isBlank()) delay(5)
            }
            val reply = live.conversation.state.value.reply
            assertTrue(reply, reply.startsWith("I couldn't read that") || reply.startsWith("Ik kon dat niet lezen"))
            assertEquals(2, crops)
            assertEquals(4, script.plans.size)
            assertEquals(listOf(1, 2, 2, 1), script.images.map { it.size })
            assertTrue(base.actions.none { it.startsWith("click:") })
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun plannerGetsOneNativeCloseUpAndClicksOnlyOnTheOverview() = runBlocking {
        val base = FakeLiveHelper(overview)
        var crops = 0
        val helper = object : LiveHelper by base {
            override suspend fun snapshotCropped(
                crop: HelperRect, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
            ): HelperFrame {
                crops++
                assertEquals(HelperRect(-1360, -140, 320, 480), crop)
                assertEquals(480, maxWidth)
                assertEquals(0, monitor)
                return overview.copy(
                    frameId = 11, jpegB64 = "Ag==", originX = crop.x, originY = crop.y,
                    screenWidth = crop.width, screenHeight = crop.height, imageWidth = crop.width, imageHeight = crop.height,
                ).asMaskedFixture()
            }
        }
        val script = Script()
        script.responses.add("inspect 30 60 120 180\nclick 1 2 \"Obsolete\"")
        script.responses.add("click 90 120 \"Contour\"")
        script.responses.add("done \"Selected the contour\"")
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        lateinit var speech: TranscriptReplay
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { LivePrefs(enabled = true, openAiApiKey = "fixture") },
            speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        try {
            live.applyPrefs(LivePrefs(enabled = true, openAiApiKey = "fixture"))
            withTimeout(5_000) {
                while (!live.state.value.helperRunning) delay(5)
                live.startConversation(allowApiPlanning = true)
                while (!live.conversation.state.value.sharing) delay(5)
                speech.finish("Find the narrowest contour in this map and select it")
                while (live.conversation.state.value.reply != "Selected the contour") delay(5)
            }
            assertEquals(1, crops)
            assertEquals(listOf(listOf("AQ=="), listOf("AQ==", "Ag=="), listOf("AQ==")), script.images)
            assertTrue(script.plans[1].contains("close-up of 30 60 120 180"))
            val (x, y) = overview.toScreenPoint(90, 120)
            assertEquals(listOf("click:$x,$y:left:1"), base.actions.filter { it.startsWith("click:") })
            speech.finish("What was on screen ten seconds ago?")
            withTimeout(5_000) {
                while (!live.conversation.state.value.missed) delay(5)
            }
            assertTrue(live.conversation.state.value.reply.contains("earlier view") ||
                live.conversation.state.value.reply.contains("eerdere beeld"))
            assertEquals(3, script.plans.size)
        } finally {
            live.stopService()
            scope.cancel()
        }
    }
}
