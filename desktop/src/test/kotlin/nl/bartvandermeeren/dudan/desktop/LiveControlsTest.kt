package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Locale
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.desktop.live.ChatGptAuth
import nl.bartvandermeeren.dudan.desktop.live.ChatGptOAuth
import nl.bartvandermeeren.dudan.desktop.live.ConversationState
import nl.bartvandermeeren.dudan.desktop.live.HelperFrame
import nl.bartvandermeeren.dudan.desktop.live.LiveApproval
import nl.bartvandermeeren.dudan.desktop.live.LiveClarkNotification
import nl.bartvandermeeren.dudan.desktop.live.LiveClarkNotificationKind
import nl.bartvandermeeren.dudan.desktop.live.LivePhase
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.live.LiveRule
import nl.bartvandermeeren.dudan.desktop.live.LiveRuleKind
import nl.bartvandermeeren.dudan.desktop.live.LiveUiState
import nl.bartvandermeeren.dudan.desktop.live.RecalledFrame
import nl.bartvandermeeren.dudan.desktop.live.StreamingPlanner
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.components.GlassBackdrop
import nl.bartvandermeeren.dudan.ui.settings.LiveActiveRulesCard
import nl.bartvandermeeren.dudan.ui.settings.LiveSessionControls
import nl.bartvandermeeren.dudan.ui.settings.LiveSettingsSection
import nl.bartvandermeeren.dudan.ui.settings.MicrophoneDeviceRow
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LiveControlsTest {
    private fun syntheticJpeg(label: String): ByteArray = ByteArrayOutputStream().apply {
        val image = java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = java.awt.Color(0x243b51)
            fillRect(0, 0, 640, 360)
            color = java.awt.Color.WHITE
            drawString(label, 24, 32)
            dispose()
        }
        ImageIO.write(image, "jpg", this)
    }.toByteArray()

    @Test
    fun noPersistentSessionBarWindowOpensDuringNormalLiveListening() {
        val listening = ConversationState(
            active = true,
            connected = true,
            sharing = true,
            transcript = "Open GitHub pull requests",
        )
        val idleVisibility = resolveLiveFloatingVisibility(listening, pendingApproval = null)
        assertFalse("Normal active Live listening must not open any Compose popup window", idleVisibility.anyVisible)

        val withReply = listening.copy(reply = "Opened pull requests.")
        assertTrue(resolveLiveFloatingVisibility(withReply, null).showAnswerOrNotice)
        assertFalse(resolveLiveFloatingVisibility(withReply, null, dismissedReply = "Opened pull requests.").showAnswerOrNotice)

        val withNotice = listening.copy(notice = ConversationState.Notice.ShareFirst)
        assertTrue(resolveLiveFloatingVisibility(withNotice, null).showAnswerOrNotice)

        val withClark = listening.copy(
            clarkNotifications = listOf(
                LiveClarkNotification(
                    id = "n1",
                    assignmentId = "s1",
                    sessionId = "s1",
                    title = "Deployment failure",
                    kind = LiveClarkNotificationKind.Accepted,
                    previewText = "Investigating deployment logs",
                    timestampMs = 1L,
                ),
            ),
        )
        assertTrue(resolveLiveFloatingVisibility(withClark, null).showClarkNotifications)
        assertFalse(resolveLiveFloatingVisibility(withClark, null).showAnswerOrNotice)
    }

    @Test
    fun framelessApprovalRecallAnswerAndClarkCardsRenderInEnglishAndDutch() {
        val original = Locale.getDefault()
        try {
            for (nl in listOf(false, true)) {
                Locale.setDefault(if (nl) Locale.forLanguageTag("nl-NL") else Locale.US)
                val tag = Locale.getDefault().language
                val jpeg = syntheticJpeg(if (nl) "Eerder scherm" else "Earlier screen")

                // 1. Frameless approval card (target ring, voice code, Cancel & Allow once)
                runDesktopComposeUiTest(width = 560, height = 460) {
                    val detail = if (nl) "Klik op Versturen" else "Click Send email"
                    val recipient = if (nl) "Aan: alex@example.test" else "To: alex@example.test"
                    val request = LiveApproval(
                        id = 13L,
                        detail = detail,
                        frame = HelperFrame(jpegB64 = Base64.getEncoder().encodeToString(jpeg)),
                        target = 320 to 180,
                        code = 4821,
                        recipientOrContent = recipient,
                    )
                    var approved: Boolean? = null
                    setContent {
                        DudanTheme {
                            Box(Modifier.fillMaxSize().padding(14.dp)) {
                                ApprovalContent(request) { approved = it }
                            }
                        }
                    }
                    waitForText(detail)
                    onNodeWithText(recipient).assertIsDisplayed()
                    onNodeWithText(if (nl) "Bevestig 4821" else "Approve 4821", substring = true).assertIsDisplayed()
                    shot("live-approval-frameless-$tag")
                    assertNull(approved)
                    onNodeWithText(if (nl) "Annuleren" else "Cancel").performClick()
                    assertEquals(false, approved)
                    onNodeWithText(if (nl) "Een keer toestaan" else "Allow once").performClick()
                    assertEquals(true, approved)
                }

                // 2. Frameless recall preview (no internal model names like Astra)
                runDesktopComposeUiTest(width = 600, height = 430) {
                    val frame = RecalledFrame(1L, jpeg)
                    var dismissed = false
                    var askedFrame: RecalledFrame? = null
                    setContent {
                        DudanTheme {
                            Box(Modifier.fillMaxSize().padding(14.dp)) {
                                WindowPreview(
                                    frame = frame,
                                    sharing = true,
                                    onDismiss = { dismissed = true },
                                    onAsk = { askedFrame = it },
                                )
                            }
                        }
                    }
                    val askLabel = if (nl) "Vraag over dit scherm" else "Ask about this screen"
                    waitForText(askLabel)
                    onNodeWithText("Astra", substring = true).assertDoesNotExist()
                    shot("live-recall-frameless-$tag")
                    onNodeWithText(askLabel).performClick()
                    assertEquals(frame, askedFrame)
                    onNodeWithText(if (nl) "Sluiten" else "Close").performClick()
                    assertTrue(dismissed)
                }

                // 3. Discreet Answer / Notice card (Share screen shown ONLY on ShareFirst)
                runDesktopComposeUiTest(width = 460, height = 220) {
                    var notice by mutableStateOf<ConversationState.Notice?>(ConversationState.Notice.ShareFirst)
                    var reply by mutableStateOf("")
                    var shared = false
                    var dismissed = false
                    setContent {
                        DudanTheme {
                            Box(Modifier.fillMaxSize().padding(14.dp)) {
                                LiveAnswerNoticeCard(
                                    notice = notice,
                                    reply = reply,
                                    connected = true,
                                    onShareScreen = { shared = true },
                                    onDismiss = { dismissed = true },
                                )
                            }
                        }
                    }
                    val shareBtn = if (nl) "Scherm delen" else "Share screen"
                    waitForText(shareBtn)
                    shot("live-notice-share-$tag")
                    onNodeWithText(shareBtn).performClick()
                    assertTrue(shared)

                    runOnIdle {
                        notice = null
                        reply = if (nl) "De eerste tab is actief." else "The first tab is active."
                    }
                    waitForText(reply)
                    onNodeWithText(shareBtn).assertDoesNotExist()
                    shot("live-answer-card-$tag")
                    onNodeWithText(if (nl) "Sluiten" else "Close").performClick()
                    assertTrue(dismissed)
                }

                // 4. Discreet Clark notification card (title, preview, click-to-open, dismiss)
                runDesktopComposeUiTest(width = 400, height = 260) {
                    val notif1 = LiveClarkNotification(
                        id = "clark-1",
                        assignmentId = "thread-deploy",
                        sessionId = "thread-deploy",
                        title = if (nl) "Deployment-onderzoek" else "Deployment investigation",
                        kind = LiveClarkNotificationKind.Reply,
                        previewText = if (nl) "Gevonden in migratie van gisteren." else "Found root cause in yesterday's migration.",
                        timestampMs = 100L,
                    )
                    val notif2 = LiveClarkNotification(
                        id = "clark-2",
                        assignmentId = "thread-fix",
                        sessionId = "thread-fix",
                        title = if (nl) "Bugfix klaarzetten" else "Prepare bug fix",
                        kind = LiveClarkNotificationKind.ApprovalNeeded,
                        previewText = if (nl) "Wacht op goedkeuring voor testrun." else "Waiting for approval to run tests.",
                        timestampMs = 200L,
                    )
                    var openedSession: String? = null
                    var dismissedId: String? = null
                    setContent {
                        DudanTheme {
                            Box(Modifier.fillMaxSize().padding(14.dp)) {
                                ClarkNotificationStack(
                                    notifications = listOf(notif1, notif2),
                                    onOpen = { openedSession = it.sessionId },
                                    onDismiss = { dismissedId = it.id },
                                )
                            }
                        }
                    }
                    waitForText(notif1.title)
                    onNodeWithText(notif1.previewText).assertIsDisplayed()
                    onNodeWithText(notif2.title).assertIsDisplayed()
                    onNodeWithText(if (nl) "Goedkeuring nodig" else "Approval needed", substring = true).assertIsDisplayed()
                    shot("live-clark-notifications-$tag")

                    onNodeWithText(notif1.title).performClick()
                    assertEquals("thread-deploy", openedSession)

                    val dismissLabel = if (nl) "Sluiten" else "Dismiss"
                    onAllNodes(hasContentDescription(dismissLabel))[0].performClick()
                    assertEquals("clark-1", dismissedId)
                }
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun unifiedLiveSettingsShowsOneSwitchInlineScreenControlAndRemovableRules() {
        val original = Locale.getDefault()
        val root = Files.createTempDirectory("dudan-live-unified-settings").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(root)
            runBlocking {
                store.setLivePrefs {
                    it.copy(
                        enabled = false,
                        openAiApiKey = "sk-synthetic-demo-key",
                    )
                }
            }
            for (nl in listOf(false, true)) {
                Locale.setDefault(if (nl) Locale.forLanguageTag("nl-NL") else Locale.US)
                val tag = Locale.getDefault().language

                // Unified LiveSessionControls + Active rules
                runDesktopComposeUiTest(width = 680, height = 560) {
                    var session by mutableStateOf(ConversationState())
                    var shareImmediately by mutableStateOf(true)
                    var keyDirty by mutableStateOf(true)
                    var startCalls = 0
                    var lastShareFlag: Boolean? = null
                    var pauseToggled = 0
                    var removedRuleId: String? = null
                    val rules = listOf(
                        LiveRule(
                            id = "rule_1",
                            kind = LiveRuleKind.VoiceTrigger,
                            trigger = "next",
                            normalizedTrigger = "next",
                            action = if (nl) "Open het volgende ongelezen gesprek" else "Open the next unread conversation",
                            rawUtterance = "Whenever I say next, open the next unread conversation",
                        ),
                        LiveRule(
                            id = "rule_2",
                            kind = LiveRuleKind.SessionContext,
                            trigger = "session",
                            normalizedTrigger = "session",
                            action = if (nl) "Negeer alles ouder dan vorige maand" else "Ignore anything older than last month",
                            rawUtterance = "While we're doing this, ignore anything older than last month",
                            requiresApproval = true,
                        ),
                    )
                    setContent {
                        DudanTheme {
                            GlassBackdrop(Modifier.fillMaxSize())
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                                LiveSessionControls(
                                    session = session,
                                    prefs = LivePrefs(enabled = true, openAiApiKey = "sk-synthetic"),
                                    liveState = LiveUiState(phase = LivePhase.Idle, helperRunning = true),
                                    keyChanged = keyDirty,
                                    shareImmediately = shareImmediately,
                                    onShareImmediatelyChange = { shareImmediately = it },
                                    onStart = { _, share ->
                                        startCalls++
                                        lastShareFlag = share
                                        session = ConversationState(active = true, connected = true, sharing = share)
                                    },
                                    onStop = { session = ConversationState() },
                                    onTogglePause = {
                                        pauseToggled++
                                        session = session.copy(paused = !session.paused)
                                    },
                                    onShareScreen = { session = session.copy(sharing = true) },
                                    onStopSharing = { session = session.copy(sharing = false) },
                                )
                                LiveActiveRulesCard(
                                    rules = rules,
                                    onRemoveRule = { removedRuleId = it },
                                )
                            }
                        }
                    }
                    val allowScreen = if (nl) "Schermbesturing toestaan" else "Allow screen control"
                    onNodeWithText(allowScreen).assertIsDisplayed()
                    onNodeWithText("Start Live").assertIsNotEnabled()
                    runOnIdle { keyDirty = false }
                    onNodeWithText("Start Live").assertIsEnabled().performClick()
                    assertEquals(1, startCalls)
                    assertEquals(true, lastShareFlag)
                    onNodeWithText("Stop Live").assertIsDisplayed()
                    onNodeWithText(if (nl) "Microfoon pauzeren" else "Pause mic").performClick()
                    assertEquals(1, pauseToggled)
                    onNodeWithText(if (nl) "Microfoon hervatten" else "Resume mic").assertIsDisplayed()
                    shot("live-controls-rules-$tag")

                    val removeLabel = if (nl) "Verwijder" else "Remove"
                    onAllNodes(hasText(removeLabel))[0].performClick()
                    assertEquals("rule_1", removedRuleId)

                    onNodeWithText("Stop Live").performClick()
                    onNodeWithText("Start Live").assertIsDisplayed()
                }

                // Full LiveSettingsSection: no competing listening modes, one unified Live card, Advanced collapsed
                val vm = MainViewModel(store, scope)
                try {
                    runDesktopComposeUiTest(width = 760, height = 840) {
                        setContent {
                            DudanTheme {
                                GlassBackdrop(Modifier.fillMaxSize())
                                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                                    LiveSettingsSection(vm)
                                }
                            }
                        }
                        val enableLabel = if (nl) "Dudan Live aanzetten" else "Enable Dudan Live"
                        val openAiTitle = if (nl) "OpenAI-verbinding" else "OpenAI connection"
                        val advancedTitle = if (nl) "Geavanceerd" else "Advanced"
                        waitForText(enableLabel)
                        onNodeWithText(openAiTitle).performScrollTo().assertIsDisplayed()
                        onNodeWithText(if (nl) "Microfoon" else "Microphone").performScrollTo().assertIsDisplayed()
                        onNodeWithText(if (nl) "Standaard microfoon" else "System default").performScrollTo().assertIsDisplayed()
                        // Competing modes must be gone
                        onNodeWithText("Hands-free conversation").assertDoesNotExist()
                        onNodeWithText("Handsfree gesprek").assertDoesNotExist()
                        onNodeWithText("Listening mode").assertDoesNotExist()
                        onNodeWithText("Luistermodus").assertDoesNotExist()
                        onNodeWithText("Push to talk").assertDoesNotExist()
                        onNodeWithText("Always on").assertDoesNotExist()
                        shot("live-settings-unified-$tag")

                        // Expand Advanced -> Terra default + reasoning effort visible
                        onNodeWithText(advancedTitle).performScrollTo().performClick()
                        waitForText("gpt-6.1-terra")
                        onNodeWithText(if (nl) "Redeneerdiepte" else "Reasoning effort").performScrollTo().assertIsDisplayed()
                        shot("live-settings-advanced-$tag")
                    }
                } finally {
                    vm.live.stopService()
                }
            }
        } finally {
            scope.cancel()
            root.deleteRecursively()
            Locale.setDefault(original)
        }
    }

    @Test
    fun desktopSettingsPersistsReasoningEffortAndOpenLiveClarkThreadNavigates() = runBlocking {
        val dir = Files.createTempDirectory("dudan-live-effort").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(dir)
            assertEquals(LivePrefs.DEFAULT_PLANNER_REASONING_EFFORT, store.prefs.value.live.plannerReasoningEffort)
            assertEquals(LivePrefs.DEFAULT_PLANNER_MODEL, store.prefs.value.live.plannerModel)

            store.setLivePrefs { it.copy(plannerReasoningEffort = "low", plannerModel = "gpt-6.1-terra") }
            val reloaded = DesktopSettings(dir).prefs.value.live
            assertEquals("low", reloaded.plannerReasoningEffort)
            assertEquals("gpt-6.1-terra", reloaded.plannerModel)

            // Backward compatibility: older settings.json without plannerReasoningEffort loads default "auto"
            val jsonFile = File(dir, "settings.json")
            val legacyJson = jsonFile.readText().replace(Regex(""""plannerReasoningEffort"\s*:\s*"[^"]*",?\s*"""), "")
            jsonFile.writeText(legacyJson)
            assertEquals("auto", DesktopSettings(dir).prefs.value.live.plannerReasoningEffort)

            // API key priority preference check (stops OAuth from downgrading priority tier)
            val bothPrefs = LivePrefs(
                openAiApiKey = "sk-fast-key",
                plannerServiceTier = "priority",
                chatGpt = ChatGptAuth(
                    subject = "sub-1",
                    accessToken = "oauth-tok",
                    expiresAtMs = 4_000_000_000_000L,
                    scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
                ),
            )
            assertTrue(StreamingPlanner.shouldPreferApiKeyForPriority(bothPrefs))
            assertEquals("sk-fast-key", StreamingPlanner.resolveDefaultBearerToken(bothPrefs))

            // MainViewModel.openLiveClarkThread switches to that thread and brings window to front
            val vm = MainViewModel(store, scope)
            try {
                var broughtToFront = 0
                vm.onLiveBringToFront = { broughtToFront++ }
                vm.screen = Screen.Settings
                vm.openLiveClarkThread("clark-session-42")
                assertEquals(Screen.Chat, vm.screen)
                assertEquals("clark-session-42", vm.currentId.value)
                assertEquals(1, broughtToFront)
            } finally {
                vm.live.stopService()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun microphoneDeviceRowSelectsDevicesInEnglishAndDutch() {
        val original = Locale.getDefault()
        try {
            for (nl in listOf(false, true)) {
                Locale.setDefault(if (nl) Locale.forLanguageTag("nl-NL") else Locale.US)
                runDesktopComposeUiTest(width = 620, height = 360) {
                    var selected by mutableStateOf("")
                    var refreshes = 0
                    val sampleDevices = listOf(
                        "Microfoon (2- USB Audio CODEC )",
                        "Line 1 (Virtual Audio Cable)",
                    )
                    setContent {
                        DudanTheme {
                            Box(Modifier.fillMaxSize().padding(16.dp)) {
                                MicrophoneDeviceRow(
                                    selected = selected,
                                    onSelect = { selected = it },
                                    devicesProvider = {
                                        refreshes++
                                        sampleDevices
                                    },
                                )
                            }
                        }
                    }
                    val title = if (nl) "Microfoon" else "Microphone"
                    val defaultLabel = if (nl) "Standaard microfoon" else "System default"
                    waitForText(title)
                    assertEquals("Must lazy-load devices only when opening dropdown", 0, refreshes)
                    onNodeWithText(defaultLabel).assertIsDisplayed().performClick()
                    assertEquals(1, refreshes)
                    onNodeWithText("Line 1 (Virtual Audio Cable)").assertIsDisplayed().performClick()
                    assertEquals("Line 1 (Virtual Audio Cable)", selected)
                    onNodeWithText("Line 1 (Virtual Audio Cable)").assertIsDisplayed().performClick()
                    assertEquals(2, refreshes)
                    onNodeWithText(defaultLabel).assertIsDisplayed().performClick()
                    assertEquals("", selected)
                }
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
