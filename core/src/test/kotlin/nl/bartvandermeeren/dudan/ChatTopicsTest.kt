package nl.bartvandermeeren.dudan

import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.ChatTopics
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.chat.chatTopic
import nl.bartvandermeeren.dudan.chat.needsTopic
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.SessionSummary
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTopicsTest {
    private val row = SessionSummary("a", "Hello", "Hello", null, 1.0, 3.0, false, 6)

    @Test fun onlyMeaninglessNamesOfOrdinaryChatsNeedATopic() {
        for (name in listOf("Hello", "hoi Clark!", "Nieuw gesprek", "Bedankt.", "")) assertTrue(name, row.needsTopic(name))
        for (name in listOf("June bookkeeping", "Hello world in Rust", "Heartbeat monitor")) assertFalse(name, row.needsTopic(name))
        assertFalse(row.copy(jobId = "job").needsTopic("heartbeat"))
    }

    @Test fun theNewestQuestionWithSubstanceBecomesTheTopic() {
        val messages = listOf(
            UiMessage("1", Role.User, "Hello"),
            UiMessage("2", Role.User, "Kun je de factuur voor juni controleren?"),
            UiMessage("3", Role.Assistant, "De factuur klopt. Volgende stap."),
            UiMessage("4", Role.User, "Bedankt!"),
            UiMessage("5", Role.Assistant, "Partial", state = MessageState.Streaming),
        )
        assertEquals("De factuur voor juni controleren", chatTopic(messages))
        assertEquals("De factuur klopt", chatTopic(messages.drop(2)))
        assertNull(chatTopic(listOf(UiMessage("1", Role.User, "Hello"), UiMessage("2", Role.Assistant, "Hi!"))))
        assertNull(chatTopic(listOf(UiMessage("1", Role.User, "<annotated_image>\nBundle: private"))))
    }

    @Test fun aTopicIsReadOncePerRevisionAndNeverFromAFullTranscript() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val api = HermesApi(OkHttpClient()) { HermesApi.ServerConfig(server.url("/").toString(), "test") }
            fun question(text: String) = MockResponse().setBody(
                """{"session_id":"a","pagination":{"order":"latest"},"data":[{"id":"1","role":"user","content":"$text"}]}""")
            val topics = ChatTopics(api)
            server.enqueue(question("Plan the garden"))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(question("Plan the shed"))
            repeat(2) { assertEquals("Plan the garden", topics.load(row, null)) }
            assertEquals("Plan the garden", topics.cached(row))
            val next = row.copy(messageCount = 7)
            assertNull(topics.load(next, null))
            assertEquals("Plan the shed", topics.load(next, null))
            val open = Conversation("a", listOf(UiMessage("1", Role.User, "Plan the pond")), loaded = true)
            assertEquals("Plan the pond", topics.load(next, open))
            assertEquals(3, server.requestCount)
            server.enqueue(MockResponse().setBody("""{"data":[]}"""))
            repeat(2) { assertNull(topics.load(row.copy(id = "legacy$it"), null)) }
            assertEquals(4, server.requestCount)
        }
    }
}
