package nl.bartvandermeeren.dudan.desktop

import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import java.util.Locale
import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.live.*
import nl.bartvandermeeren.dudan.ui.settings.LiveSessionControls
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LiveControlsTest {
    @Test fun spokenWordsAndConsentFollowTheRunningSession() {
        val original = Locale.getDefault()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val helper = FakeLiveHelper().apply { isRunning = true }
        val http = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        lateinit var emit: (SpeechEvent) -> Unit
        var opened = 0
        var closed = 0
        val live = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http), SpeechTranscriber(http),
            prefsProvider = { prefs },
            speechFactory = { _, callback ->
                emit = callback
                object : RealtimeSpeech {
                    override fun start() { opened++ }
                    override fun close() { closed++ }
                }
            },
        )
        try {
            Locale.setDefault(Locale.US)
            runDesktopComposeUiTest(width = 500, height = 380) {
                setContent {
                    val session by live.conversation.state.collectAsState()
                    DudanTheme {
                        Surface {
                            if (session.active) ConversationBar(session, live)
                            else LiveSessionControls(session, prefs, true, false, live::startConversation, live::stopConversation)
                        }
                    }
                }
                onNodeWithText("Start microphone").assertIsNotEnabled()
                onNodeWithText("Use my API key", substring = true).performClick()
                onNodeWithText("Start microphone").performClick()
                waitForText("Connecting")
                onNodeWithText("Share screen").assertIsNotEnabled()
                runOnIdle { emit(SpeechEvent.Ready) }
                waitForText("Microphone on")
                assertTrue(helper.snapshotMonitors.isEmpty())
                assertEquals(1, opened)
                runOnIdle { emit(SpeechEvent.Partial("Open my", itemId = "one", revision = 1)) }
                waitForText("Open my")
                runOnIdle { emit(SpeechEvent.Partial("Open my proposal", itemId = "one", revision = 2)) }
                waitForText("Open my proposal")
                shot("live-session-mic")
                onNodeWithText("Share screen").performClick()
                waitForText("Mic and screen active")
                waitUntil(timeoutMillis = 2000) { live.conversation.visuals.state.value.framesObserved > 0 }
                onNodeWithText("Stop sharing").performClick()
                waitForText("Microphone on")
                assertFalse(live.conversation.visuals.hasConsent)
                onNodeWithText("End session").performClick()
                waitForText("Start microphone")
                onNodeWithText("Start microphone").assertIsNotEnabled()
                assertEquals(1, closed)
                runOnIdle { emit(SpeechEvent.Final("Old words", itemId = "one")) }
                onNodeWithText("Old words").assertDoesNotExist()
                assertNull(live.approval.value)
            }
        } finally {
            live.stopService()
            scope.cancel()
            Locale.setDefault(original)
        }
    }

    @Test fun startRequiresKeyAndControlsRenderCleanlyInEnglishAndDutch() {
        val original = Locale.getDefault()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val helper = FakeLiveHelper().apply { isRunning = true }
        val http = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
        val controller = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http), SpeechTranscriber(http),
            prefsProvider = { LivePrefs(enabled = true) },
            speechFactory = { _, _ -> error("Missing key") },
        )
        try {
            for (nl in listOf(false, true)) {
                Locale.setDefault(if (nl) Locale.forLanguageTag("nl-NL") else Locale.US)
                val tag = Locale.getDefault().language
                runDesktopComposeUiTest(width = 460, height = 180) {
                    setContent {
                        val state by controller.conversation.state.collectAsState()
                        DudanTheme { Surface { ConversationBar(state, controller) } }
                    }
                    runOnIdle { controller.startConversation() }
                    waitForText(if (nl) "Controleer je OpenAI" else "Check your OpenAI")
                    assertFalse(controller.conversation.active)
                    shot("live-funding-$tag")
                }
                val jpeg = java.io.ByteArrayOutputStream().apply {
                    val image = java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    image.createGraphics().apply {
                        color = java.awt.Color(0x243b51)
                        fillRect(0, 0, 640, 360)
                        color = java.awt.Color.WHITE
                        drawString(if (nl) "Eerder scherm" else "Earlier screen", 24, 32)
                        dispose()
                    }
                    javax.imageio.ImageIO.write(image, "jpg", this)
                }.toByteArray()
                runDesktopComposeUiTest(width = 720, height = 450) {
                    val frame = RecalledFrame(1, jpeg)
                    setContent { Surface { WindowPreview(frame, true, controller.conversation) } }
                    waitForText(if (nl) "Vraag Astra" else "Ask Astra")
                    shot("live-recall-$tag")
                }
                runDesktopComposeUiTest(width = 700, height = 460) {
                    val detail = if (nl) "Klik op Versturen" else "Click Send email"
                    val request = LiveApproval(13, detail, HelperFrame(jpegB64 = java.util.Base64.getEncoder().encodeToString(jpeg)), 320 to 180)
                    var approved: Boolean? = null
                    setContent { DudanTheme { Surface { ApprovalContent(request) { approved = it } } } }
                    waitForText(detail)
                    shot("live-review-$tag")
                    assertNull(approved)
                    onNodeWithText(if (nl) "Annuleren" else "Cancel").performClick()
                    assertEquals(false, approved)
                    onNodeWithText(if (nl) "Een keer toestaan" else "Allow once").performClick()
                    assertEquals(true, approved)
                }
                runDesktopComposeUiTest(width = 476, height = 260) {
                    val question = if (nl) "Welke tab is actief?" else "Which tab is active?"
                    val answer = if (nl) "De eerste tab is actief." else "The first tab is active."
                    var state by mutableStateOf(ConversationState(active = true, connected = true, sharing = true, transcript = question))
                    setContent {
                        DudanTheme { Surface { ConversationBar(state, controller) } }
                    }
                    waitForText(question)
                    runOnIdle { state = state.copy(transcript = "$question $question", reply = answer) }
                    onNodeWithText("$question $question").assertIsDisplayed()
                    onNodeWithText("Dudan").assertIsDisplayed()
                    onNodeWithText(answer).assertIsDisplayed()
                    shot("live-sharing-$tag")
                    runOnIdle { state = state.copy(transcript = "$question ".repeat(80), reply = "$answer ".repeat(80)) }
                    onNodeWithText(question, substring = true).assertIsDisplayed()
                    onNodeWithText(answer, substring = true).assertIsDisplayed()
                    onNodeWithText(if (nl) "Delen stoppen" else "Stop sharing").assertIsDisplayed()
                    onNodeWithText("-30 s").assertIsDisplayed()
                    onNodeWithText(if (nl) "Sessie stoppen" else "End session").assertIsDisplayed()
                    shot("live-long-$tag")
                    runOnIdle { state = state.copy(sharing = false, shareCode = 4231) }
                    onNodeWithText(if (nl) "Scherm delen" else "Share screen").assertIsDisplayed()
                    onNodeWithText("-30 s").assertDoesNotExist()
                    shot("live-paused-$tag")
                }
                val start = if (nl) "Microfoon starten" else "Start microphone"
                val stop = if (nl) "Sessie stoppen" else "End session"
                runDesktopComposeUiTest(width = 600, height = 390) {
                    var active by mutableStateOf(false)
                    var dirty by mutableStateOf(true)
                    setContent {
                        DudanTheme {
                            LiveSessionControls(
                                ConversationState(active = active),
                                LivePrefs(enabled = true, openAiApiKey = "synthetic-only", sttProvider = SttProvider.Mistral),
                                helperRunning = true, keyChanged = dirty, onStart = { active = true }, onStop = { active = false },
                            )
                        }
                    }
                    onNodeWithText(start).assertIsNotEnabled()
                    runOnIdle { dirty = false }
                    onNodeWithText(start).assertIsNotEnabled()
                    onNodeWithText(if (nl) "Gebruik deze sessie" else "Use my API key", substring = true).performClick()
                    shot("live-session-consent-$tag")
                    onNodeWithText(start).assertIsEnabled().performClick()
                    onNodeWithText(stop).performClick()
                    onNodeWithText(start).assertIsDisplayed()
                }
            }
        } finally {
            controller.stopService()
            scope.cancel()
            Locale.setDefault(original)
        }
    }
}
