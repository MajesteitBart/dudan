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

    @Test fun greetingsBecomeTopicsFromCompletedQuestionsAndManualNamesStayIntact() {
        val row = SessionSummary("a", "Hello", "Hello", null, 1.0, 3.0, false, 6)
        val messages = listOf(
            UiMessage("1", Role.User, "Hello"),
            UiMessage("2", Role.User, "Kun je de factuur voor juni controleren?"),
            UiMessage("3", Role.Assistant, "De factuur klopt. Volgende stap."),
            UiMessage("4", Role.User, "Bedankt!"),
            UiMessage("5", Role.Assistant, reasoning = "Private"),
            UiMessage("6", Role.Assistant, "Partial", state = MessageState.Streaming),
        )
        val preview = sidebarPreview(messages)
        assertEquals(SidebarLabel("de factuur voor juni controleren", "De factuur klopt."), preview.label(row, "Hello"))
        assertEquals("June bookkeeping", preview.label(row, "June bookkeeping").title)
        assertTrue(SidebarPreview().label(row, "Nieuw gesprek").title.startsWith("Nieuw gesprek · "))
        assertEquals("check June invoices", SidebarPreview().label(row.copy(preview = "Can you check June invoices?"), "Hi").title)
        assertNull(sidebarPreview(listOf(UiMessage("1", Role.User, "<annotated_image>\nBundle: private"))).question)
    }

    @Test fun recurringJobsShowTheActualUpdateAndKeepTheSeriesNameUnderneath() {
        val row = SessionSummary("a", "Meeting prep", null, "dudan", 1.0, 3.0, false, 0, "job")
        val preview = sidebarPreview(listOf(UiMessage("1", Role.Assistant,
            "### Needs your call\n- **Renew the test contract** by Friday. Next.")))
        assertEquals(SidebarLabel("Renew the test contract by Friday", "Meeting prep"), preview.label(row, "Meeting prep"))
        val today = sidebarPreview(listOf(UiMessage("1", Role.Assistant,
            "### Dudan Today\n- [Call the installer](https://example.test/task)\nClark: Ready.")))
        assertEquals("Call the installer", today.label(row, "Dudan Today").title)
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
            repeat(2) { assertEquals("Today.", previews.load(row, null, row.preview).reply) }
            assertEquals("Today.", previews.cached(row)?.reply)
            assertEquals(1, server.requestCount)
            val next = row.copy(messageCount = 5)
            assertEquals("Question", previews.load(next, null, row.preview).reply)
            assertEquals("Tomorrow.", previews.load(next, null, row.preview).reply)
            val chat = Conversation("a", listOf(UiMessage("1", Role.Assistant, "Local.")), loaded = true)
            assertEquals("Local.", previews.load(next, chat, row.preview).reply)
            assertEquals(3, server.requestCount)

            // No latest-first paging on older servers. Never download a full transcript per row.
            server.enqueue(MockResponse().setBody("""{"data":[]}"""))
            server.enqueue(MockResponse().setResponseCode(500))
            repeat(2) { assertEquals("Question", previews.load(row.copy(id = "legacy$it"), null, row.preview).reply) }
            assertEquals(4, server.requestCount)
        }
    }
}
