package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.util.Locale
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.components.UploadState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * One name for a chat wherever it shows, and photos and files queued behind a running turn, across a restart. Off
 * screen, on a temporary profile, against tools/mock-hermes with MOCK_LANG=en MOCK_RUN_DELAY_MS=4000.
 */
@OptIn(ExperimentalTestApi::class)
class QueuedFilesJourneyTest {
    private val mock = System.getProperty("dudan.mock").orEmpty()
    private val uploadMock = System.getProperty("dudan.uploadMock").orEmpty()
    private val profile = Files.createTempDirectory("dudan-queued-files").toFile()
    private val samples = Files.createTempDirectory("dudan-samples").toFile()
    private val originalLocale = Locale.getDefault()
    private val overlay = OverlayHost()
    private val scopes = mutableListOf<CoroutineScope>()

    @Before fun setup() {
        val local = Regex("http://127[.]0[.]0[.]1:[0-9]+")
        assumeTrue("Pass -Pdudan.mock and -Pdudan.uploadMock", mock.matches(local) && uploadMock.matches(local))
        runBlocking {
            DesktopSettings(profile).run {
                saveSetup(mock, "dev-key-dudan-0000000000", "Alex", "Nova", Harness.Booper)
                setUploadUrl(uploadMock)
            }
        }
    }

    @After fun close() {
        scopes.forEach { it.cancel() }
        Locale.setDefault(originalLocale)
        profile.deleteRecursively()
        samples.deleteRecursively()
    }

    private fun open(): MainViewModel {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also(scopes::add)
        return MainViewModel(DesktopSettings(profile), scope)
    }

    private fun photo(name: String, color: Color) = File(samples, name).also { file ->
        val image = BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().run { this.color = color; fillRect(0, 0, 320, 240); dispose() }
        ImageIO.write(image, "png", file)
    }

    private fun ComposeUiTest.count(text: String) = onAllNodesWithText(text).fetchSemanticsNodes().size

    @Test fun english() = journey(Locale.US, "Queue this message for later", "Remove queued message: ", "Remove", "Rename", "Save", "More", "1 photo", "en")

    @Test fun dutch() = journey(Locale.forLanguageTag("nl-NL"), "Bericht in de wachtrij zetten", "Bericht uit de wachtrij halen: ", "Verwijderen", "Naam wijzigen", "Opslaan", "Meer", "1 foto", "nl")

    private fun journey(locale: Locale, queue: String, cancel: String, remove: String, rename: String, save: String, more: String, photoLabel: String, tag: String) =
        runDesktopComposeUiTest(width = 1240, height = 840) {
            Locale.setDefault(locale)
            var vm by mutableStateOf(open())
            setContent {
                key(vm) {
                    Box(Modifier.fillMaxSize().onPreviewKeyEvent { mainWindowKeys(it, vm, overlay) }) {
                        DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false)
                    }
                }
            }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
            val subject = "Ideas for my daughter's birthday party"
            fun say(text: String) {
                composer().performTextInput(text)
                runOnIdle { vm.send() }
            }
            fun idle() = waitUntil(timeoutMillis = 40_000) {
                vm.conversation.value.let { !it.isBusy && it.followUps.isEmpty && !it.checkingQueue && it.messages.lastOrNull()?.role == Role.Assistant }
            }
            runOnIdle { vm.newChat() }
            say("Hey Clark")
            idle()
            val id = vm.currentId.value
            // Nothing but a greeting so far. Header and list agree.
            waitUntil(timeoutMillis = 10_000) { count("Hey Clark") >= 2 }
            say("Search ideas for my daughter's birthday party")
            waitUntil(timeoutMillis = 5_000) { count(subject) == 2 }

            // Behind the running answer: a photo without words, text, a document, and a photo that is taken back.
            assertTrue(vm.conversation.value.isBusy)
            fun attach(file: File) {
                runOnIdle { vm.addFiles(listOf(file)) }
                waitUntil(timeoutMillis = 10_000) {
                    vm.attachments.singleOrNull()?.let { it.image != null || it.file?.upload is UploadState.Done } == true
                }
            }
            fun queued(n: Int) = waitUntil(timeoutMillis = 10_000) { vm.conversation.value.followUps.waiting.size == n && vm.attachments.isEmpty() }
            attach(photo("cake.png", Color.PINK))
            onNodeWithContentDescription(queue).performClick()
            queued(1)
            composer().performTextInput("Add six candles")
            onNodeWithContentDescription(queue).performClick()
            queued(2)
            attach(File(samples, "guests.pdf").apply { writeText("%PDF-1.4 synthetic") })
            composer().performTextInput("These are the guests")
            onNodeWithContentDescription(queue).performClick()
            queued(3)
            attach(photo("wrong.png", Color.BLUE))
            onNodeWithContentDescription(queue).performClick()
            queued(4)
            shot("queued-files-$tag")
            assertTrue(count(photoLabel) >= 1)
            // Inline photos stay in the queue; text and uploaded documents can join the running turn.
            assertEquals(listOf(false, true, true, false), vm.conversation.value.followUps.waiting.map { it.steerable })
            onAllNodesWithContentDescription(cancel, substring = true).onLast().performClick()
            shot("queued-remove-$tag")
            onNodeWithText(remove).performClick()
            queued(3)
            assertTrue(vm.conversation.value.isBusy)

            // The app is killed with the turn still running. Whatever the old one does afterwards never reaches the disk.
            val saved = File(samples, "disk").also { profile.copyRecursively(it) }
            scopes.last().cancel()
            waitForIdle()
            profile.deleteRecursively()
            saved.copyRecursively(profile, overwrite = true)
            runOnIdle { vm = open() }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.items.any { it.id == id } }
            runOnIdle { vm.openSession(id) }
            waitUntil(timeoutMillis = 10_000) { vm.conversation.value.run { loaded && followUps.waiting.size == 3 && queuedImages.size == 1 } }
            shot("queued-restart-$tag")
            idle()
            val rows = HistoryMapper.map(runBlocking { vm.api.sessionMessages(id).messages }).filter { it.role == Role.User }
            assertEquals(listOf("Hey Clark", "Search ideas for my daughter's birthday party", "", "Add six candles", "These are the guests"), rows.map { it.text })
            assertEquals(listOf(0, 0, 1, 0, 0), rows.map { it.images.size })
            assertEquals(listOf("guests.pdf"), rows.flatMap { it.files }.map { it.name })
            assertTrue(File(profile, "followup-photos").walk().none { it.isFile })
            shot("queued-delivered-$tag")

            // The talk moves on. The name stays, in the header, the list and search.
            say("Which venue in Utrecht is free on Saturday?")
            idle()
            assertEquals(2, count(subject))
            runOnIdle { vm.browseTargets.activeQuery = "birthday"; vm.screen = Screen.Search }
            waitForText(subject, substring = false)
            assertFalse(onAllNodesWithText("Hey Clark").fetchSemanticsNodes().isNotEmpty())
            shot("title-search-$tag")
            runOnIdle { vm.screen = Screen.Chat }

            // A short name of the user's own is as good as any. Both languages share a mock, so each has its own.
            val own = if (tag == "nl") "Ja" else "Ok"
            onAllNodesWithContentDescription(more).onFirst().performClick()
            onNodeWithText(rename).performClick()
            onNode(hasSetTextAction() and hasText(subject)).performTextReplacement(own)
            onNodeWithText(save).performClick()
            waitUntil(timeoutMillis = 5_000) { runBlocking { vm.api.listSessions(null).single { it.id == id }.title == own } }
            runOnIdle { vm.refreshSessions() }
            waitUntil(timeoutMillis = 10_000) { !vm.sessions.value.loading && count(own) == 2 }
            shot("title-renamed-$tag")
        }
}
