package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.AttachmentSaves
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MarkdownReaderTest {
    @Test
    fun citeReturnedMarkdownIntoExistingReply() = runDesktopComposeUiTest(width = 1180, height = 780) {
        val profile = Files.createTempDirectory("dudan-reader").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val locale = Locale.getDefault()
        val server = MockWebServer()
        val markdown = "# Project plan\n\n**Review the timeline**\n\n- Check dates\n- Publish the report"
        val bytes = markdown.encodeToByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val downloads = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/api/sessions" -> MockResponse().setBody("""{"data":[{"id":"work","title":"Weekly planning"}]}""")
                "/api/sessions/work/messages" -> MockResponse().setBody(
                    """{"session_id":"work","data":[{"id":1,"role":"user","content":"Prepare the schedule"},
                       {"id":2,"role":"assistant","content":"Here is the draft.","attachments":[
                        {"version":1,"session_id":"work","input_id":"i_plan","index":0,"name":"plan.md",
                         "mime_type":"application/octet-stream","size":${bytes.size},"sha256":"$digest"}]}]}""",
                )
                "/api/sessions/work/attachments/i_plan/0" -> MockResponse().setBody(
                    if (downloads.incrementAndGet() == 1) markdown.replace("plan", "fake") else markdown,
                )
                else -> MockResponse().setBody("{}")
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            Locale.setDefault(Locale.US)
            val store = DesktopSettings(profile)
            runBlocking { store.saveSetup(server.url("/").toString(), "mock-only", "Alex", "Nova") }
            val vm = MainViewModel(store, scope)
            val overlay = OverlayHost()
            setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
            waitForText("Weekly planning")
            onAllNodesWithText("Weekly planning").onFirst().performClick()
            waitForText("Save file")
            composer().performTextInput("Is Friday feasible?")
            shot("reader-card")
            assertEquals(0, downloads.get())
            onNodeWithText("plan.md").performClick()
            waitForText("Retry", substring = false)
            shot("reader-retry")
            onNodeWithText("Retry").performClick()
            waitForText("Project plan")
            assertTrue("the temporary copy goes in this profile", File(profile, "cache/attachments").isDirectory)
            shot("reader-open")
            fun cite(text: String) {
                onNode(hasText(text) and !isSelectable()).performMouseInput {
                    moveTo(Offset(1f, centerY))
                    press()
                    moveTo(Offset(width - 1f, centerY), delayMillis = 200)
                    release()
                    rightClick(center)
                }
                if (overlay.hasModal) shot("reader-selection")
                onNodeWithText("Cite").performClick()
            }
            cite("Review the timeline")
            waitUntil(timeoutMillis = 5_000) { vm.quoteFor("work") != null && !overlay.hasModal }
            val source = vm.conversation.value.messages.single { it.attachments.isNotEmpty() }
            val quote = checkNotNull(vm.quoteFor("work"))
            assertEquals(source.id, quote.messageId)
            assertEquals("plan.md", quote.fileName)
            assertEquals("Review the timeline", quote.excerpt)
            assertEquals("Is Friday feasible?", vm.composerText)
            assertEquals("> plan.md\n> Review the timeline\n\nReply: Is Friday feasible?",
                quote.withReply(vm.composerText, "Note", "Reply"))
            shot("reader-draft")

            onNodeWithText("Review the timeline").performClick()
            waitForText("Go to message")
            shot("reader-quote")
            onNodeWithText("Remove from draft").performClick()
            waitUntil(timeoutMillis = 5_000) { !overlay.hasModal && vm.quoteFor("work") == null }
            cite("Here is the draft.")
            waitUntil(timeoutMillis = 5_000) { vm.quoteFor("work") != null }
            assertEquals(null, vm.quoteFor("work")?.fileName)
            assertEquals("Here is the draft.", vm.quoteFor("work")?.excerpt)
            assertEquals("Is Friday feasible?", vm.composerText)

            val saved = File(profile, "plan.md")
            val saves = AttachmentSaves(scope)
            val file = source.attachments.single()
            runOnIdle { saves.start(vm.api, file, saved) }
            waitUntil(timeoutMillis = 5_000) { saves[file] is AttachmentSaves.State.Saved }
            assertEquals(markdown, saved.readText())
        } finally {
            scope.cancel()
            server.shutdown()
            profile.deleteRecursively()
            Locale.setDefault(locale)
        }
    }
}
