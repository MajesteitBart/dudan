package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class LiveCaptureRecoveryTest {
    private val base = FakeLiveHelper()
    private val script = Script()
    private lateinit var speech: TranscriptReplay

    private suspend fun until(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(5)
    }

    private fun session(helper: LiveHelper, test: suspend (LiveConversation) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val http = OkHttpClient.Builder().addInterceptor(script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, speechFactory = { _, emit -> TranscriptReplay(emit).also { speech = it } },
        )
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { live.conversation.visuals.state.value.streamActive }
            test(live.conversation)
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun tilingTheBrowserDiscardsMovingFramesAndVerifiesWithoutRepeatingTheInput() {
        var reads = 0
        val helper = object : LiveHelper by base {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame {
                if (base.actions.none { it.startsWith("arrange:") }) return base.snapshot()
                if (++reads <= 4) {
                    base._events.emit(HelperEvent.CaptureTransient("snapshot"))
                    throw HelperCaptureTransientException()
                }
                return base.snapshot().copy(frameId = 15, jpegB64 = "fresh", screenWidth = 1280).asMaskedFixture()
            }
        }
        session(helper) { session ->
            val epoch = session.visuals.state.value.actionEpoch
            base._events.emit(HelperEvent.CaptureTransient("stream"))
            until { session.visuals.state.value.actionEpoch > epoch }
            assertNull(session.visuals.freshFrameIfRecent())
            script.responses.addAll(listOf("tile left \"Zen Browser\"", "done \"Browser moved\""))
            speech.finish("Place the browser on the left side of this display")
            until { session.state.value.reply == "Browser moved" }
            assertEquals(5, reads)
            assertEquals(1, base.actions.count { it.startsWith("arrange:left:") })
            assertEquals(2, script.images.size)
            assertEquals(listOf("fresh"), script.images.last())
            assertTrue(session.active && session.state.value.sharing && session.visuals.state.value.streamActive)
            assertFalse(speech.closed)
        }
    }

    @Test fun protectedStreamStopsSharingButAcceptsNewConsentInTheSameConversation() = session(base) { session ->
        base._events.emit(HelperEvent.UserTakeover("capture_blocked", 0))
        until { session.state.value.notice == ConversationState.Notice.Protected }
        assertTrue(session.active && session.state.value.connected)
        assertFalse(speech.closed)
        assertFalse(session.state.value.sharing)
        assertFalse(session.visuals.state.value.streamActive)
        assertTrue(script.images.isEmpty())
        speech.finish("Share screen")
        until { session.visuals.state.value.streamActive }
        assertNull(session.state.value.notice)
    }

    @Test fun blockedSnapshotPausesVisualWorkEvenWhenTheStreamEventIsLate() {
        val helper = object : LiveHelper by base {
            override suspend fun guardedSnapshot(
                gen: Long, maxWidth: Int, quality: Int, includeWindows: Boolean, monitor: Int?,
                crop: HelperRect?, leaseSteps: Int?, allowHwndChange: Boolean?,
            ): HelperFrame = throw HelperCaptureBlockedException()
        }
        session(helper) { session ->
            speech.finish("Find the reports submitted this morning")
            until { session.state.value.notice == ConversationState.Notice.Protected }
            assertTrue(session.active && session.state.value.connected)
            assertFalse(session.state.value.sharing)
            assertFalse(base.isHelperActing)
            assertTrue(script.images.isEmpty())
        }
    }
}
