package nl.bartvandermeeren.dudan.desktop.live

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PlannerSourcePrivacyTest {
    private val script = Script()
    private val gate = EgressGate()
    private val planner = StreamingPlanner(
        OkHttpClient.Builder().addInterceptor(script).build(), preferWebSocket = false, egress = gate,
    )
    private val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")

    @Test fun expiredSourceIsOmittedWithItsCaptionButNotesAndCurrentViewReachThePlanner() = runBlocking {
        val task = LiveMemory.Task()
        val original = HelperFrame(frameId = 1, activeWindow = "Archive", jpegB64 = "original").asMaskedFixture()
        task.source = original
        task.remember("Offer valid until Friday")
        val current = original.copy(frameId = 9000, activeWindow = "Draft", jpegB64 = "current")
        val request = PlannerRequest(
            "Draft the offer", current, emptyList(), emptyList(), 12,
            taskNotes = task.notes, sourceJpeg = task.sourceFor(current),
        )
        assertEquals(original.jpegB64, request.sourceJpeg)
        // The reference was still eligible when the request was built. Age it out before dispatch.
        repeat(8192) { original.copy(frameId = it + 2L, jpegB64 = "other-$it").asMaskedFixture() }
        current.asMaskedFixture()
        assertThrows(HelperCaptureBlockedException::class.java) { FramePrivacy.requireMasked(original.jpegB64) }
        assertNull(task.sourceFor(current))
        script.responses.add("ask \"Which recipient?\"")
        val budget = PlannerCallBudget(limit = 1)
        val events = planner.streamPlan(request, prefs, budget).toList()
        assertEquals(1, budget.calls)
        assertEquals(1, (events.last() as PlannerEvent.Complete).framesSent)
        assertEquals(listOf(listOf("current")), script.images)
        assertTrue(task.notes in script.plans.single())
        assertFalse("original source" in script.plans.single())
        assertNull(task.sourceFor(current.copy(frameId = 9001)))
        assertEquals(1, gate.entries().count { it.kind == EgressKind.Image })
    }

    @Test fun anExpiredOrIdenticalBeforeViewCannotProveAGesture() = runBlocking {
        val current = HelperFrame(jpegB64 = "fresh-gesture-view").asMaskedFixture()
        val request = PlannerRequest("Move the object", current, emptyList(), emptyList(), 3,
            sourceJpeg = "expired-gesture-view", compareGesture = true, stage = PlannerStage.Verify)
        assertFalse("before the gesture" in planner.buildUserContext(request.copy(sourceJpeg = null)))
        for (reference in listOf(request.sourceJpeg, current.jpegB64, null)) {
            val budget = PlannerCallBudget(limit = 1)
            val progress = PlannerProgress()
            progress.input("drag 10 20 30 40", LiveCommand.Drag(10, 20, 30, 40), 1)
            val failure = runCatching { planner.streamPlan(request.copy(sourceJpeg = reference), prefs, budget).toList() }
            assertTrue(failure.exceptionOrNull() is MissingGestureView)
            assertEquals(1, budget.calls)
            assertEquals(0, progress.confirmed)
            assertTrue(progress.unverified.isNotEmpty())
        }
        assertTrue(script.checks.isEmpty())
        assertTrue(gate.entries().isEmpty())
    }

    @Test fun missingProofForTheCurrentViewStillBlocksBeforeAnySubmission() {
        val request = PlannerRequest(
            "Draft the offer", HelperFrame(jpegB64 = "never-authorized"), emptyList(), emptyList(), 1,
            sourceJpeg = "missing-source", taskNotes = "Offer valid until Friday",
        )
        assertThrows(HelperCaptureBlockedException::class.java) {
            runBlocking { planner.streamPlan(request, prefs).toList() }
        }
        assertTrue(script.images.isEmpty())
        assertTrue(gate.entries().isEmpty())
    }

    @Test fun socketSendsOnlyOnePlanWithoutAnUnprovenReference() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    sent += text
                    webSocket.send("""{"type":"response.completed","response":{"status":"completed"}}""")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }))
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val socket = StreamingPlanner(OkHttpClient(), egress = gate)
            val current = HelperFrame(jpegB64 = "fresh-view").asMaskedFixture()
            val request = PlannerRequest(
                "Draft the offer", current, emptyList(), emptyList(), 1,
                sourceJpeg = "missing-source", taskNotes = "Offer valid until Friday",
            )
            try {
                val local = prefs.copy(plannerBaseUrl = server.url("/v1").toString())
                val budget = PlannerCallBudget(limit = 1)
                val events = withTimeout(5_000) { socket.streamPlan(request, local, budget).toList() }
                assertEquals(1, budget.calls)
                assertEquals("ws", (events.last() as PlannerEvent.Complete).transport)
                val payload = sent.single()
                assertTrue("fresh-view" in payload && request.taskNotes in payload)
                assertFalse("missing-source" in payload || "original source" in payload)
                assertEquals(1, gate.entries().count { it.kind == EgressKind.Image })
            } finally {
                socket.close()
            }
        }
    }
}
