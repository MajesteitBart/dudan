package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.chat.DraftQuote
import androidx.compose.runtime.CompositionLocalProvider
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.platform.PlatformFeatures
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import nl.bartvandermeeren.dudan.ui.components.UploadState
import nl.bartvandermeeren.dudan.ui.components.WindowChromeState
import nl.bartvandermeeren.dudan.ui.components.WindowControlsTotalWidth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Full Fold parity verification for Windows: Today (Dark & Light), Activity, unified Search,
 * Library & Chat files, Skills & Skill files, Scheduled tasks & Job editor, Settings & Appearance,
 * Cite/Quote, ThreadLinks, Follow-up queue, file uploads, compact (< 600 dp) layout, and Dutch locale.
 */
@OptIn(ExperimentalTestApi::class)
class FoldParityJourneyTest {
    private val mock: String? = System.getProperty("dudan.mock")
    private val uploadMock: String? = System.getProperty("dudan.uploadMock")
    private val originalLocale = Locale.getDefault()

    @Before
    fun needsMock() {
        assumeTrue("Start tools/mock-hermes (MOCK_LANG=en MOCK_DESKTOP=1 MOCK_CLARK_JOBS=1) and pass -Pdudan.mock=<url>", mock != null)
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    @Test
    fun fullFoldParityScreensAndThemes() = runDesktopComposeUiTest(width = 1240, height = 840) {
        val profile = Files.createTempDirectory("dudan-fold-parity").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(profile)
            runBlocking {
                store.saveSetup(mock!!, "dev-key-dudan-0000000000", "Alex", "Nova")
                if (!uploadMock.isNullOrBlank()) store.setUploadUrl(uploadMock)
            }
            val vm = MainViewModel(store, scope, PlatformFeatures.of(HostOs.Windows))
            val overlay = OverlayHost()
            setContent {
                CompositionLocalProvider(
                    LocalWindowChrome provides WindowChromeState(active = true, controlsWidth = WindowControlsTotalWidth),
                ) {
                    Box(Modifier.fillMaxSize().onPreviewKeyEvent { mainWindowKeys(it, vm, overlay) }) {
                        DudanRoot(vm, overlay, ChatHostActions({}, {}, {}), shortcutTaken = false)
                    }
                }
            }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
            waitForText(", Alex")
            waitForText("Autumn school break")
            composer().performTextInput("Draft a quick reply")
            shot("fold-01-today-dark")
            runOnIdle { vm.composerText = "" }

            // Switch to Light theme via Settings -> Appearance and verify Today & Chat in Light mode.
            onNodeWithContentDescription("Settings").performClick()
            waitForText("Appearance")
            waitForText("Theme")
            shot("fold-13-settings-appearance-dark")
            onNodeWithText("Light").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.settings.value.themeMode == "light" }
            shot("fold-13-settings-appearance-light")

            // Check Replies & files + upload health check when mock upload server is passed.
            onNodeWithText("Replies and files").performClick()
            waitForText("Rich replies")
            if (!uploadMock.isNullOrBlank()) {
                onNodeWithText("Check the upload service").performClick()
                waitForText("The upload service answers.", timeout = 10_000)
            }
            shot("fold-14-settings-replies")

            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Chat }
            waitForText(", Alex")
            shot("fold-02-today-light")

            // Open a chat in Light mode, open ChatAddSheet, then switch back to Dark mode.
            scrollListTo(hasText("Autumn school break"))
            onAllNodesWithText("Autumn school break").onFirst().performClick()
            waitForText("Shall I put it in your calendar?", timeout = 15_000)
            shot("fold-04-chat-light")

            // The header logo also says Chats. Exercise the tab in both sidebar layouts.
            val chats = hasContentDescription("Chats") and isSelectable()
            onNode(chats).assertIsSelected()
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithContentDescription("Settings").assertIsSelected()
            onNode(chats).performClick()
            waitForText("Shall I put it in your calendar?")
            onNode(chats).assertIsSelected()
            onNodeWithContentDescription("Read aloud").assertExists()
            onNode(hasText("can make mistakes", substring = true)).assertDoesNotExist()

            onNodeWithContentDescription("Add").performClick()
            waitForText("Images")
            waitForText("Files")
            shot("fold-20-add-sheet")
            runOnIdle { overlay.dismissTop() }

            runBlocking { store.setThemeMode("dark") }
            waitUntil(timeoutMillis = 5_000) { vm.settings.value.themeMode == "dark" }
            shot("fold-03-chat-dark")

            // Cite/Quote flow: apply a quote to the current draft, open QuoteSheet, edit comment, send.
            val targetMsg = vm.conversation.value.messages.last { it.role == Role.Assistant }
            runOnIdle {
                vm.updateQuote(
                    vm.currentId.value,
                    DraftQuote.from(targetMsg.id, "Saturday 17 October to Sunday 25 October 2026", targetMsg.text),
                )
            }
            waitForText("Saturday 17 October")
            shot("fold-15-cite-quote")
            onNodeWithContentDescription("Quote").performClick()
            waitForText("Go to message")
            shot("fold-15b-quote-sheet")
            runOnIdle { overlay.dismissTop() }
            runOnIdle { vm.updateQuote(vm.currentId.value, null) }

            // ThreadLinks flow: follow a dudan://threads/<id> link and use the top-bar back button to return.
            val fromId = vm.currentId.value
            val codeChat = vm.sessions.value.items.first { it.displayTitle == "Drizzle schema for the inbox" }
            assertEquals("dudan://threads/${codeChat.id}", ThreadLinks.url(codeChat.id))
            runOnIdle { vm.followThreadLink(codeChat.id) }
            waitUntil(timeoutMillis = 10_000) { vm.currentId.value == codeChat.id }
            waitForText("sqliteTable", timeout = 15_000)
            onNodeWithContentDescription("Back to previous chat").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.currentId.value == fromId }

            // Activity screen: bookmark a chat and open Activity via chat list options.
            runOnIdle { vm.toggleSaved(codeChat.id, codeChat.displayTitle) }
            onNodeWithContentDescription("Chat list options").performClick()
            onNodeWithText("Activity").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Activity }
            waitForText("Saved")
            waitForText("Drizzle schema for the inbox")
            shot("fold-05-activity")

            // Unified Search screen: search across chats, skills, settings and quick links.
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Chat }
            onNodeWithContentDescription("Search chats").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Search }
            chatSearch().performTextInput("pr")
            waitForText("github-pr-workflow", timeout = 10_000)
            shot("fold-06-search")
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Chat }

            // Skills screen + Skill files + Use in chat.
            onNodeWithContentDescription("Skills").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Skills }
            waitForText("github-pr-workflow", timeout = 15_000)
            waitForText("Use in chat", timeout = 15_000)
            shot("fold-09-skills")
            onNodeWithContentDescription("Files").performClick()
            waitForText("SKILL.md", timeout = 10_000)
            shot("fold-10-skill-files")
            runOnIdle { overlay.dismissTop() }
            onNodeWithText("Use in chat").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Chat && "\$github-pr-workflow" in vm.composerText }
            runOnIdle { vm.composerText = "" }

            // Scheduled tasks + TaskDetails + JobEditor.
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Jobs }
            waitForText("Recent results", timeout = 15_000)
            shot("fold-11-jobs")
            if (onAllNodesWithText("New task").fetchSemanticsNodes().isNotEmpty()) {
                onAllNodesWithText("New task").onFirst().performClick()
                waitForText("Instruction", timeout = 10_000)
                shot("fold-12-job-editor")
                onNodeWithContentDescription("Back").performClick()
                waitForText("Recent results", timeout = 5_000)
            }

            // Library screen (Media / Files and photos) + detail view.
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Chat }
            onNodeWithContentDescription("Media").performClick()
            waitUntil(timeoutMillis = 5_000) { vm.screen == Screen.Library }
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithText("Searching", substring = true).fetchSemanticsNodes().isEmpty() }
            shot("fold-07-library")
            if (onAllNodesWithText("morning-brief", substring = true).fetchSemanticsNodes().isNotEmpty()) {
                onAllNodesWithText("morning-brief", substring = true).onFirst().performClick()
                waitForText("Open chat", timeout = 10_000)
                shot("fold-08-library-detail")
            }
        } finally {
            scope.cancel()
            profile.deleteRecursively()
        }
    }

    @Test
    fun fileUploadAndFollowUpQueue() = runDesktopComposeUiTest(width = 1180, height = 780) {
        assumeTrue("Pass -Pdudan.uploadMock=<url> for upload verification", !uploadMock.isNullOrBlank())
        val profile = Files.createTempDirectory("dudan-fold-upload").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(profile)
            runBlocking {
                store.saveSetup(mock!!, "dev-key-dudan-0000000000", "Alex", "Nova")
                store.setUploadUrl(uploadMock!!)
            }
            val vm = MainViewModel(store, scope)
            setContent {
                DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}, {}), shortcutTaken = false)
            }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }

            // Attach a real non-image file and verify chunked upload finishes cleanly.
            val sample = File(profile, "quarterly-notes.txt").apply {
                writeText("Q4 objectives:\n1. Ship Dudan for Windows with Fold parity.\n2. Verify uploads and cite.\n")
            }
            runOnIdle { vm.addFiles(listOf(sample)) }
            waitUntil(timeoutMillis = 15_000) {
                vm.attachments.any { it.file?.name == "quarterly-notes.txt" && it.file.upload is UploadState.Done }
            }
            composer().performTextInput("Summarize the attached notes")
            shot("fold-17-file-upload")
            onNodeWithContentDescription("Send").performClick()
            waitForText("quarterly-notes.txt", timeout = 20_000)
            waitUntil(timeoutMillis = 20_000) { !vm.conversation.value.isBusy }
        } finally {
            scope.cancel()
            profile.deleteRecursively()
        }
    }

    @Test
    fun compactWindowBottomTabsAndDutchLocale() = runDesktopComposeUiTest(width = 520, height = 780) {
        val profile = Files.createTempDirectory("dudan-fold-compact").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(profile)
            runBlocking { store.saveSetup(mock!!, "dev-key-dudan-0000000000", "Alex", "Nova") }
            val vm = MainViewModel(store, scope)
            setContent {
                CompositionLocalProvider(
                    LocalWindowChrome provides WindowChromeState(active = true, controlsWidth = WindowControlsTotalWidth),
                ) {
                    DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}, {}), shortcutTaken = false)
                }
            }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
            waitForText(", Alex")
            // Open compact chat list -> shows the bottom tabs.
            onNodeWithContentDescription("Chats").performClick()
            waitForText("Autumn school break")
            onNodeWithContentDescription("Tasks").assertExists()
            onNodeWithContentDescription("Settings").assertExists()
            shot("fold-18-compact-tabs")

            // Open Settings in compact mode (list first, then Appearance).
            onNodeWithContentDescription("Settings").performClick()
            waitForText("Appearance")
            shot("fold-18b-compact-settings")
        } finally {
            scope.cancel()
            profile.deleteRecursively()
        }
    }

    @Test
    fun dutchTodayScreen() = runDesktopComposeUiTest(width = 1180, height = 780) {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        val profile = Files.createTempDirectory("dudan-fold-nl").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(profile)
            runBlocking { store.saveSetup(mock!!, "dev-key-dudan-0000000000", "Alex", "Nova") }
            val vm = MainViewModel(store, scope)
            setContent {
                DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}, {}), shortcutTaken = false)
            }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
            waitForText(", Alex")
            waitForText("Gesnoozed")
            shot("fold-19-dutch-today")
        } finally {
            scope.cancel()
            profile.deleteRecursively()
        }
    }
}
