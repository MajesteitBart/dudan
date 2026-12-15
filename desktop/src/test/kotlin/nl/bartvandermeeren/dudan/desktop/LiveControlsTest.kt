package nl.bartvandermeeren.dudan.desktop

import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import java.util.Locale
import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.desktop.live.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LiveControlsTest {
    @Test fun startBlockedWithoutFundingAndReviewExactHandoff() {
        val original = Locale.getDefault()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val helper = FakeLiveHelper().apply { isRunning = true }
        val http = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
        val controller = LiveSessionController(
            scope, helper, DecisionGate(http), StreamingPlanner(http), SpeechTranscriber(http),
            prefsProvider = { LivePrefs(enabled = true) },
            geminiFactory = { _, _ -> error("Unapproved") },
        )
        try {
            for (nl in listOf(false, true)) {
                Locale.setDefault(if (nl) Locale.forLanguageTag("nl-NL") else Locale.US)
                val tag = Locale.getDefault().language
                runDesktopComposeUiTest(width = 460, height = 180) {
                    setContent {
                        val state by controller.conversation.state.collectAsState()
                        Surface { ConversationBar(state, controller) }
                    }
                    runOnIdle { controller.startConversation() }
                    waitForText(if (nl) "Controleer de Gemini" else "Check the Gemini")
                    assertFalse(controller.conversation.active)
                    shot("live-funding-$tag")
                }
                val jpeg = java.io.ByteArrayOutputStream().apply {
                    val image = java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    image.createGraphics().apply {
                        color = java.awt.Color(0x243b51)
                        fillRect(0, 0, 640, 360)
                        color = java.awt.Color.WHITE
                        drawString(if (nl) "Voorbeeldvenster" else "Sample window", 24, 32)
                        dispose()
                    }
                    javax.imageio.ImageIO.write(image, "jpg", this)
                }.toByteArray()
                for (sharing in listOf(false, true)) runDesktopComposeUiTest(width = 720, height = 450) {
                    val frame = RecalledFrame(1, jpeg)
                    setContent { Surface { WindowPreview(frame, sharing, controller.conversation) } }
                    waitForText(if (sharing) {
                        if (nl) "Vraag Gemini" else "Ask Gemini"
                    } else if (nl) "Dit venster delen" else "Share this window")
                    shot("live-" + (if (sharing) "recall" else "preview") + "-$tag")
                }
                runDesktopComposeUiTest(width = 700, height = 460) {
                    val summary = if (nl) "Zoek uit waarom de export mislukte." else "Find out why the export failed."
                    val request = LiveApproval(13, LiveApproval.Kind.Handoff, summary, null)
                    var approved: Boolean? = null
                    setContent { Surface { ApprovalContent(request) { approved = it } } }
                    waitForText(summary)
                    shot("live-review-$tag")
                    assertNull(approved)
                    onNodeWithText(if (nl) "Annuleren" else "Cancel").performClick()
                    assertEquals(false, approved)
                    onNodeWithText(if (nl) "Deze tekst sturen" else "Send this text").performClick()
                    assertEquals(true, approved)
                }
                runDesktopComposeUiTest(width = 460, height = 180) {
                    setContent {
                        Surface { ConversationBar(ConversationState(active = true, connected = true, sharing = true), controller) }
                    }
                    waitForText(if (nl) "Delen stoppen" else "Stop sharing")
                    shot("live-sharing-$tag")
                }
            }
        } finally {
            controller.stopService()
            scope.cancel()
            Locale.setDefault(original)
        }
    }
}
