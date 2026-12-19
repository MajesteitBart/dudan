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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import kotlinx.coroutines.flow.MutableStateFlow
import nl.bartvandermeeren.dudan.desktop.live.LiveSessionController
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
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
import nl.bartvandermeeren.dudan.ui.chat.LiveAction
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
    fun barPrioritizesApprovalsAndKeepsMessagesIntact() {
        val session = ConversationState(active = true, connected = true)
        val signal = LiveSessionController.Overlay("acting", "Summarize the page", null)
        assertEquals(BarMode.Listening, agentBarState(session, null, null)?.mode)
        assertEquals(BarMode.Working, agentBarState(session, null, signal)?.mode)
        assertFalse(agentBarState(session, null, signal)!!.pointing)
        assertFalse(agentBarState(session, null, signal.copy(state = "working"))!!.pointing)
        assertTrue(agentBarState(session, null, signal, pointing = true)!!.pointing)
        val long = "A very long report. ".repeat(120)
        val clark = LiveClarkNotification("one", "job", "chat", "Report", LiveClarkNotificationKind.Reply, long, 1)
        val arrival = session.copy(clarkNotifications = listOf(clark))
        assertEquals(AgentBarState(BarMode.Clark, long, notification = "one"), agentBarState(arrival, null, signal))
        val asking = arrival.copy(reply = long, replyKind = ConversationState.ReplyKind.Question)
        assertEquals(AgentBarState(BarMode.Question, long), agentBarState(asking, null, signal))
        val hearing = asking.copy(transcript = "Actually, wait")
        assertEquals(AgentBarState(BarMode.Hearing), agentBarState(hearing, null, null))
        assertEquals(AgentBarState(BarMode.Working, signal.caption), agentBarState(session.copy(transcript = "Hmm"), null, signal))
        assertEquals(BarMode.Working, agentBarState(session.copy(thinking = 1), null, signal)?.mode)
        assertEquals(BarMode.Thinking, agentBarState(session.copy(thinking = 1), null, null)?.mode)
        val approval = LiveApproval(42, "Send to Sam", null)
        assertEquals(approval, agentBarState(hearing, approval, signal)?.approval)
        assertEquals(BarMode.Done, agentBarState(session.copy(reply = "Typed", replyKind = ConversationState.ReplyKind.Completed), null, signal)?.mode)
        assertNull(agentBarState(ConversationState(), null, null))
    }

    @Test
    fun decisionFeedbackExpiresIndependentlyOfWorkQuestionsAndApprovals() {
        val original = Locale.getDefault()
        try {
            for (nl in listOf(false, true)) {
                Locale.setDefault(if (nl) Locale.forLanguageTag("nl-NL") else Locale.US)
                runDesktopComposeUiTest(width = 464, height = 260) {
                    mainClock.autoAdvance = false
                    val title = if (nl) "Titels vergelijken" else "Compare titles"
                    val audio = MutableStateFlow(0f)
                    var bar by mutableStateOf(AgentBarState(BarMode.Working, title))
                    var feedback by mutableStateOf(ConversationState.Feedback(1, ConversationState.Outcome.Repeat))
                    val prompt = if (nl) "Ik weet niet zeker" else "Not sure that was for me"
                    val sent = mutableListOf<Long>()
                    setContent {
                        Box(Modifier.fillMaxSize().padding(top = 16.dp), contentAlignment = Alignment.TopCenter) {
                            AgentBar(bar, audio, { sent += it }, feedback = feedback) {}
                        }
                    }
                    mainClock.advanceTimeBy(600)
                    onNodeWithText(title).assertIsDisplayed()
                    onNodeWithText(prompt, substring = true).assertIsDisplayed()
                    onAllNodes(hasClickAction()).assertCountEquals(0)
                    shot("live-repeat-" + Locale.getDefault().language)
                    val question = if (nl) "Welke rij?" else "Which row?"
                    runOnIdle { bar = AgentBarState(BarMode.Question, question) }
                    mainClock.advanceTimeBy(4600)
                    onNodeWithText(prompt, substring = true).assertDoesNotExist()
                    onNodeWithText(question).assertIsDisplayed()
                    val missed = if (nl) "Dat verstond ik niet, zeg het nog eens." else "I didn't catch that, please say it again."
                    runOnIdle { feedback = feedback.copy(repeatReason = ConversationState.RepeatReason.TranscriptExpired) }
                    mainClock.advanceTimeBy(300)
                    onNodeWithText(missed).assertIsDisplayed()
                    onNodeWithText(question).assertIsDisplayed()
                    shot("live-expired-" + Locale.getDefault().language)
                    val detail = if (nl) "Wijziging toestaan?" else "Allow this change?"
                    runOnIdle {
                        bar = AgentBarState(BarMode.Confirm, detail, LiveApproval(7, detail, null, code = 1234))
                        feedback = feedback.copy(repeatReason = ConversationState.RepeatReason.FreshSpeechRequired)
                    }
                    mainClock.advanceTimeBy(300)
                    onNodeWithText(missed).assertDoesNotExist()
                    onNodeWithText(detail, substring = true).assertIsDisplayed()
                    onNodeWithText(if (nl) "Dat kwam te laat. Zeg het nog eens ter bevestiging."
                        else "That came in late. Say it again to confirm.").assertIsDisplayed()
                    shot("live-recovered-approval-" + Locale.getDefault().language)
                    runOnIdle {
                        val approval = LiveApproval(8, "Sam", null, sendMessage = true)
                        bar = AgentBarState(BarMode.Confirm, approval.detail, approval)
                    }
                    mainClock.advanceTimeBy(3000)
                    runOnIdle { feedback = ConversationState.Feedback(2, ConversationState.Outcome.Aside) }
                    mainClock.advanceTimeBy(500)
                    onNodeWithText(if (nl) "Geen opdracht gehoord" else "Heard as an aside").assertIsDisplayed()
                    assertTrue(sent.isEmpty())
                    mainClock.advanceTimeBy(2400)
                    runOnIdle { assertEquals(listOf(8L), sent) }
                }
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun sendBarOffersOneActionAndExpiresOnlyWhileShown() {
        for (locale in listOf(Locale.US, Locale.forLanguageTag("nl-NL"))) {
            val original = Locale.getDefault()
            try {
                Locale.setDefault(locale)
                runDesktopComposeUiTest(width = 464, height = 240) {
                    mainClock.autoAdvance = false
                    var id by mutableStateOf(1L)
                    val sent = mutableListOf<Long>()
                    val audio = MutableStateFlow(0f)
                    setContent {
                        val request = LiveApproval(id, "Mail • Sam", null, sendMessage = true)
                        AgentBar(AgentBarState(BarMode.Confirm, request.detail, request), audio, { sent.add(it) }) {}
                    }
                    mainClock.advanceTimeBy(800)
                    onAllNodes(hasClickAction()).assertCountEquals(1)
                    onNodeWithText("Enter", substring = true).assertIsEnabled().performClick()
                    runOnIdle { assertEquals(listOf(1L), sent); id = 2L }
                    mainClock.advanceTimeBy(3000)
                    shot("live-send-" + locale.language)
                    mainClock.advanceTimeBy(2200)
                    runOnIdle { assertEquals(listOf(1L), sent) }
                    mainClock.advanceTimeBy(500)
                    runOnIdle { assertEquals(listOf(1L, 2L), sent) }
                }
            } finally {
                Locale.setDefault(original)
            }
        }
    }

    @Test
    fun clickThroughBarAndRecallRenderInEnglishAndDutch() {
        val original = Locale.getDefault()
        try {
            for (nl in listOf(false, true)) {
                Locale.setDefault(if (nl) Locale.forLanguageTag("nl-NL") else Locale.US)
                val tag = Locale.getDefault().language
                val jpeg = syntheticJpeg(if (nl) "Eerder scherm" else "Earlier screen")
                runDesktopComposeUiTest(width = 464, height = 220) {
                    mainClock.autoAdvance = false
                    val listening = ConversationState(active = true, connected = true)
                    var bar by mutableStateOf(agentBarState(listening, null, null)!!)
                    val audio = MutableStateFlow(.5f)
                    var closed = false
                    setContent {
                        Box(Modifier.fillMaxSize().padding(top = 16.dp), contentAlignment = Alignment.TopCenter) {
                            AgentBar(bar, audio) { closed = true }
                        }
                    }
                    fun show(next: AgentBarState, ms: Long = 640) {
                        runOnIdle { bar = next }
                        mainClock.advanceTimeBy(ms)
                        shot("live-bar-$tag-${next.mode}")
                        onAllNodes(hasClickAction()).assertCountEquals(0)
                    }
                    show(bar)
                    val meter = if (nl) "Luisteren" else "Listening"
                    onNodeWithContentDescription(meter).assertIsDisplayed()
                    val rule = LiveRule("1", LiveRuleKind.Snap, "", "", "Zoom", "")
                    val withRule = listening.copy(activeRules = listOf(rule))
                    show(agentBarState(withRule, null, null)!!)
                    onNodeWithText(if (nl) "1 regel" else "1 rule").assertIsDisplayed()
                    onNodeWithContentDescription(meter).assertIsDisplayed()
                    val hearing = listening.copy(transcript = if (nl) "Open de map" else "Open the folder")
                    show(agentBarState(hearing, null, null)!!)
                    onNodeWithContentDescription(meter).assertIsDisplayed()
                    onNodeWithText(hearing.transcript).assertDoesNotExist()
                    show(agentBarState(ConversationState(active = true, connected = true, thinking = 1), null, null)!!)
                    val title = if (nl) "Verslag samenvatten" else "Summarize report"
                    show(agentBarState(hearing, null, LiveSessionController.Overlay("working", title, null))!!)
                    onNodeWithText(title).assertIsDisplayed()
                    onNodeWithText(hearing.transcript).assertDoesNotExist()
                    val detail = if (nl) "Verstuur het verslag\nNaar Sam\nPostvak" else "Send the report\nTo Sam\nMailbox"
                    val longDetail = detail + if (nl) "\nRapport\nReis\nVeerboot\nVrijdag" else "\nReport\nTrip\nFerry\nFriday"
                    show(AgentBarState(BarMode.Confirm, longDetail, LiveApproval(5L, longDetail, null, code = 1234)), 9000L)
                    onNodeWithText(longDetail).assertIsDisplayed()
                    onNodeWithText("1234", substring = true).assertIsDisplayed()
                    show(AgentBarState(BarMode.Error, ConversationState.Notice.Connection.message()))
                    val question = if (nl) "In welke map?" else "Which folder?"
                    show(AgentBarState(BarMode.Question, question), 9000L)
                    assertFalse(closed)
                    val report = (1..9).joinToString("\n") { if (nl) "Regel $it" else "Line $it" }
                    show(AgentBarState(BarMode.Clark, report), 5000L)
                    onNodeWithText(report).assertIsDisplayed()
                    assertFalse(closed)
                    mainClock.advanceTimeBy(4000)
                    assertTrue(closed)
                }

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
                            trigger = if (nl) "volgende" else "next",
                            normalizedTrigger = if (nl) "volgende" else "next",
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
                        ),
                        LiveRule(
                            id = "rule_3",
                            kind = LiveRuleKind.Snap,
                            trigger = "",
                            normalizedTrigger = "",
                            action = if (nl) "Verstuur het concept" else "Send the draft",
                            condition = if (nl) "Als de ontvanger klopt" else "If the recipient matches",
                            rawUtterance = "",
                            requiresApproval = true,
                        ),
                    )
                    setContent {
                        DudanTheme {
                            GlassBackdrop(Modifier.fillMaxSize())
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                                LiveAction(
                                    LivePrefs(enabled = true, openAiApiKey = if (keyDirty) "" else "sk-synthetic", shareScreenOnStart = shareImmediately),
                                    session, LivePhase.Idle, compact = false,
                                    onSetup = { keyDirty = false }, onStop = { session = ConversationState() },
                                ) { share ->
                                    startCalls++
                                    lastShareFlag = share
                                    session = ConversationState(active = true, connected = true, sharing = share)
                                }
                                LiveSessionControls(
                                    session = session,
                                    prefs = LivePrefs(enabled = true, openAiApiKey = "sk-synthetic"),
                                    liveState = LiveUiState(phase = LivePhase.Idle, helperRunning = true),
                                    keyChanged = keyDirty,
                                    shareImmediately = shareImmediately,
                                    onShareImmediatelyChange = { shareImmediately = it },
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
                    onNodeWithText("Start Live").assertDoesNotExist()
                    onNodeWithText(if (nl) "Live instellen" else "Set up Live").performClick()
                    assertEquals(0, startCalls)
                    onNodeWithText("Start Live").assertDoesNotExist()
                    onNodeWithContentDescription("Start Live").assertIsEnabled().performClick()
                    assertEquals(1, startCalls)
                    assertEquals(true, lastShareFlag)
                    onNodeWithText("Stop Live").assertIsDisplayed()
                    runOnIdle { session = session.copy(pendingQuestion = "Which folder?") }
                    onNodeWithText(if (nl) "Wacht op je antwoord" else "Waiting for your answer", substring = true).assertIsDisplayed()
                    shot("live-controls-question-$tag")
                    runOnIdle { session = session.copy(pendingQuestion = "") }
                    onNodeWithText(if (nl) "Microfoon pauzeren" else "Pause mic").performClick()
                    assertEquals(1, pauseToggled)
                    onNodeWithText(if (nl) "Microfoon hervatten" else "Resume mic").assertIsDisplayed()
                    onNodeWithText(if (nl) "3. Vingerknip" else "3. Finger snap").performScrollTo().assertIsDisplayed()
                    onNodeWithText(rules.last().condition).performScrollTo().assertIsDisplayed()
                    onNodeWithText(rules.last().action).performScrollTo().assertIsDisplayed()
                    shot("live-controls-rules-$tag")

                    val removeLabel = if (nl) "Verwijder" else "Remove"
                    onAllNodes(hasText(removeLabel))[0].performClick()
                    assertEquals("rule_1", removedRuleId)

                    onNodeWithContentDescription("Stop Live").performClick()
                    onNodeWithContentDescription("Start Live").assertIsDisplayed()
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
                        onNodeWithText("Start Live").assertDoesNotExist()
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
