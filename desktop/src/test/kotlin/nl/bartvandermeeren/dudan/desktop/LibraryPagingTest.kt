package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.*
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalTestApi::class)
class LibraryPagingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun changingFiltersDoesNotReadOlderChats() = runDesktopComposeUiTest(width = 1120, height = 800) {
        val locale = Locale.getDefault()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val server = MockWebServer()
        val olderReads = AtomicInteger()
        val files = (1..20).joinToString(",") {
            """{"id":"$it","role":"user","content":"[The user sent a document: 'file$it.pdf'. It is saved at: /test/$it.pdf. Its text is not inlined here.]"}"""
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val body = when (url.encodedPath) {
                    "/api/sessions" -> """{"data":[{"id":"recent","last_active":3},{"id":"older","last_active":2,"source":"dudan"}]}"""
                    "/api/sessions/recent/messages" -> """{"pagination":{"order":"latest"},"data":[$files]}"""
                    "/api/sessions/older/messages" -> {
                        // Only the library reads pages of 40. Fail its first read so we can test retry.
                        if (url.queryParameter("limit") == "40" && olderReads.incrementAndGet() == 1) {
                            return MockResponse().setResponseCode(503)
                        }
                        val title = if (url.queryParameter("limit") == "40") "Trip notes" else "Updated trip notes"
                        """{"pagination":{"order":"latest"},"data":[{"id":"21","role":"assistant","content":"```openui-lang\nroot = Document(\"trip\", \"$title\", \"Take the train\")\n```"}]}"""
                    }
                    else -> "{}"
                }
                return MockResponse().setBody(body)
            }
        }
        try {
            Locale.setDefault(Locale.US)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val store = DesktopSettings(folder.root)
            runBlocking { store.saveSetup(server.url("/").toString(), "mock-only", "Alex", "Nova") }
            val vm = MainViewModel(store, scope)
            setContent { DudanRoot(vm, OverlayHost(), ChatHostActions({}, {}), shortcutTaken = false) }
            waitUntil(timeoutMillis = 10_000) { vm.sessions.value.loadedOnce }
            runOnIdle { vm.screen = Screen.Library }
            waitForText("20", substring = false)
            for (tab in listOf("Documents", "All", "Documents", "Lists")) {
                onNodeWithText(tab).performClick()
                waitForIdle()
                assertEquals("Switched to $tab", 0, olderReads.get())
                if (tab == "All") onNodeWithText("20").assertExists()
                else onNodeWithText("Load more history").assertIsDisplayed()
            }
            shot("library-filter-empty")
            onNodeWithText("All").performClick()
            onNodeWithText("Search your library").performTextInput("train")
            onNodeWithText("Load more history").assertIsDisplayed()
            assertEquals("Typed a search", 0, olderReads.get())
            onNodeWithText("Load more history").performClick()
            waitForText("Retry")
            assertEquals(1, olderReads.get())
            shot("library-filter-retry")
            onNodeWithText("Retry").performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasContentDescription("Trip notes,", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(2, olderReads.get())
            onNodeWithText("Load more history").assertDoesNotExist()
            shot("library-filter-older")

            // Start over. Reaching the bottom with the wheel should still read the older chat.
            onNodeWithContentDescription("Clear search").performClick()
            onNodeWithContentDescription("Refresh").performClick()
            waitForText("20", substring = false)
            val grid = onNode(hasScrollToIndexAction() and hasAnyDescendant(hasContentDescription(".pdf,", substring = true)))
            grid.performMouseInput { moveTo(center); scroll(80f) }
            waitForText("21", substring = false)
            assertEquals(3, olderReads.get())

            // Booper returns "dudan" for app chats. The open chat can be ahead of the cached page.
            runOnIdle {
                vm.screen = Screen.Chat
                vm.engine.load("older", force = true)
            }
            waitUntil(timeoutMillis = 5_000) { vm.engine.conversation("older").value.savedCards()["trip"]?.title == "Updated trip notes" }
            runOnIdle { vm.screen = Screen.Library }
            onNodeWithText("Documents").performClick()
            waitUntil { onAllNodes(hasContentDescription("Updated trip notes,", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            scope.cancel()
            server.shutdown()
            Locale.setDefault(locale)
        }
    }
}
