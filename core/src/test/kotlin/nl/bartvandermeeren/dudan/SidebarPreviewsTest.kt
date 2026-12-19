package nl.bartvandermeeren.dudan

import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.*
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.SessionSummary
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SidebarPreviewsTest {
    @Test fun firstSentenceKeepsAmountsAndLinkText() {
        assertEquals("The €85.15 invoice for Example B.V. is due today.",
            previewSentence("**The €85.15 invoice** for [Example B.V.](https://example.test) is due today. Check it."))
        assertEquals("Update klaar!", previewSentence("## **Update klaar!** Nog iets?"))
        assertEquals("Meeting prep updated", previewSentence("**Meeting prep updated"))
        assertEquals("Run the tests", previewSentence("- Run the `tests`\n- Ship"))
    }

    @Test fun latestVisibleAgentReplyWinsEvenAfterAnotherQuestion() {
        val messages = listOf(
            UiMessage("old", Role.Assistant, "Old"),
            UiMessage("new", Role.Background, "**Ready**. More."),
            UiMessage("user", Role.User, "Next?"),
            UiMessage("tools", Role.Assistant, reasoning = "Private"),
            UiMessage("partial", Role.Assistant, "Wait", state = MessageState.Streaming),
        )
        assertEquals("Ready.", latestReply(messages))
        assertNull(latestReply(messages.drop(2)))
    }

    @Test fun scheduledRepliesRefreshPerRevisionAndFailuresCanRetry() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val api = HermesApi(OkHttpClient()) { HermesApi.ServerConfig(server.url("/").toString(), "mock-only") }
            val previews = SidebarPreviews(api)
            val row = SessionSummary("a", "Agenda", "**Question**", null, null, 1.0, false, 4)
            fun answer(text: String) = MockResponse().setBody("""
                {"session_id":"a","pagination":{"order":"latest"},"data":[
                    {"role":"assistant","content":"Old"},
                    {"role":"assistant","display_kind":"scheduled_result","content":"**$text**. Next."},
                    {"role":"assistant","display_kind":"hidden","content":"Hidden"}]}
            """.trimIndent())
            server.enqueue(answer("Today"))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(answer("Tomorrow"))
            repeat(2) { assertEquals("Today.", previews.load(row, null, row.preview)) }
            assertEquals("Today.", previews.cached(row))
            assertEquals(1, server.requestCount)
            val next = row.copy(messageCount = 5)
            assertEquals("Question", previews.load(next, null, row.preview))
            assertEquals("Tomorrow.", previews.load(next, null, row.preview))
            val chat = Conversation("a", listOf(UiMessage("1", Role.Assistant, "Local.")), loaded = true)
            assertEquals("Local.", previews.load(next, chat, row.preview))
            assertEquals(3, server.requestCount)

            // No latest-first paging on older servers. Never download a full transcript per row.
            server.enqueue(MockResponse().setBody("""{"data":[]}"""))
            server.enqueue(MockResponse().setResponseCode(500))
            repeat(2) { assertEquals("Question", previews.load(row.copy(id = "legacy$it"), null, row.preview)) }
            assertEquals(4, server.requestCount)
        }
    }
}
