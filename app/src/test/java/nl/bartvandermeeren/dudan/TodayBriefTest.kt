package nl.bartvandermeeren.dudan

import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class TodayBriefTest {
    private val now = ZonedDateTime.now()
    private val at = now.toInstant().toEpochMilli()
    private val id = "6abcdEFG12345678"
    private val block = "### Dudan Today\n- [Check the estimate](https://app.todoist.com/app/task/$id)\nClark: Review at noon."
    private val cleared = "### Dudan Today\nClark: The estimate is ready."
    private val today = SessionSummary("task-dudan-today", "Today", block, "dudan", 1.0, at / 1000.0, false, 0, "dudan-today")
    private val action = today.copy(id = "manual", jobId = null, preview = "$TODAY_TAG Refresh")
    private val question = UiMessage("q", Role.User, "$TODAY_TAG Refresh")
    private val answer = UiMessage("a", Role.Assistant, block, finishedAtMs = at)

    @Test fun privateSnapshotHasADetailTargetButNeverBecomesAnInboxOrLatestMessage() = runBlocking {
        val session = today.copy(widgetOnly = true, local = true)
        val marks = mapOf(session.id to ChatMark(unread = Arrival.Scheduled))
        val ordinary = widgetChats(listOf(session), marks, emptyMap())
        assertTrue(ordinary.isEmpty())
        val sources = todaySources(ordinary, listOf(session), marks)
        assertTrue(todayChats(sources).isEmpty())
        assertTrue(todayStatusChats(sources).isEmpty())
        assertTrue(todaySources(ordinary, listOf(session.copy(source = "other")), marks).isEmpty())
        assertTrue(todaySources(ordinary, listOf(session), mapOf(session.id to ChatMark(muted = true))).isEmpty())
        val reader = TodayBriefReader(HermesApi(OkHttpClient()) { error("Local snapshot") })
        val row = answer.copy(serverId = "14", scheduled = nl.bartvandermeeren.dudan.chat.ScheduledLabel("Today", at, "dudan-today"))
        val brief = reader.read(sources) { listOf(row, answer.copy(text = cleared, finishedAtMs = at + 1)) }!!
        assertEquals(session.id, brief.source)
        assertEquals("14", brief.messageId)
        assertEquals(id, brief.tasks.single().id)
        val refreshed = reader.read(sources) { listOf(row, row.copy(serverId = "15", text = cleared, finishedAtMs = at + 1)) }!!
        assertEquals("15", refreshed.messageId)
        assertTrue(refreshed.tasks.isEmpty())
    }

    @Test fun clarkListingAndRealLatestPagesWithoutMessageCount() = runBlocking {
        MockWebServer().use { server ->
            val t = at / 1000.0
            server.enqueue(MockResponse().setBody("""{"object":"list","data":[
                {"id":"chat","source":"dudan","title":"Plan","preview":"First question","started_at":1,"last_active":$t,"pinned":false,"archived":false,"model":null,"run_count":1,"job_id":null},
                {"id":"task-dudan-today","source":"dudan","title":"Today","preview":${JsonPrimitive(block)},"started_at":1,"last_active":$t,"pinned":false,"archived":false,"model":null,"run_count":0,"job_id":"dudan-today"}
                ],"limit":100,"offset":0,"has_more":false}"""))
            server.enqueue(MockResponse().setBody("""{"object":"list","session_id":"chat","data":[
                {"id":"11","role":"user","content":"First question","timestamp":1},
                {"id":"12","role":"assistant","content":"The **answer**","timestamp":$t}
                ],"pagination":{"limit":12,"offset":0,"order":"latest","returned":2}}"""))
            server.enqueue(MockResponse().setBody("""{"object":"list","session_id":"task-dudan-today","data":[
                {"id":"13","role":"assistant","content":${JsonPrimitive(block)},"display_kind":"scheduled_result",
                 "scheduled":{"job_id":"dudan-today","title":"Today"},"feedback":{"delivery_id":"d","part":1,"result_id":"13"},"timestamp":$t}
                ],"pagination":{"limit":40,"offset":0,"order":"latest","returned":1}}"""))
            server.start()
            val api = HermesApi(OkHttpClient()) { HermesApi.ServerConfig(server.url("/").toString(), "test") }
            val sessions = api.listSessions("api_server")
            assertEquals("api_server", server.takeRequest().requestUrl!!.queryParameter("source"))
            assertEquals(0, sessions.first().messageCount)
            assertEquals(1, sessions.first().runCount)
            val chats = widgetChats(sessions, emptyMap(), emptyMap())
            assertEquals(2, chats.size)
            assertEquals("chat", todayChats(chats).single().row.id)
            assertEquals("The answer", latestMessage("chat", api.widgetTail("chat", 12), 0, "")?.text)
            assertEquals("latest", server.takeRequest().requestUrl!!.queryParameter("order"))
            val reader = TodayBriefReader(api)
            val brief = reader.read(chats) { emptyList() }!!
            assertEquals(FocusTask(id, "Check the estimate"), brief.tasks.single())
            assertEquals("Review at noon.", brief.signal)
            assertEquals("/api/sessions/task-dudan-today/messages", server.takeRequest().requestUrl!!.encodedPath)
            val hidden = widgetChats(sessions, mapOf(today.id to ChatMark(muted = true)), emptyMap())
            assertNull(reader.visible(hidden, now))
            assertNull(reader.read(hidden) { emptyList() })
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun channelsAndPlacementApplyEvenWhenActive() {
        val chat = action.copy(preview = null, runCount = 1)
        val work = mapOf(chat.id to ChatWork(WorkState.Approval, at))
        assertEquals(1, widgetChats(listOf(chat), emptyMap(), emptyMap()).size)
        assertTrue(widgetChats(listOf(chat.copy(runCount = 0)), emptyMap(), emptyMap()).isEmpty())
        val external = listOf(chat.copy(source = "other", messageCount = 2))
        assertTrue(widgetChats(external, emptyMap(), work).isEmpty())
        assertEquals(1, widgetChats(external, emptyMap(), work, allChannels = true).size)
        for (mark in listOf(ChatMark(muted = true), ChatMark(placement = InboxPlacement()),
            ChatMark(placement = InboxPlacement(Long.MAX_VALUE)))) {
            assertTrue(widgetChats(listOf(chat), mapOf(chat.id to mark), work).isEmpty())
        }
    }

    @Test fun sourceFilteredSessionsCannotReappearThroughInboxMarksOrWork() {
        val unread = mapOf("hidden" to ChatMark(unread = Arrival.Reply, priorityUntil = Long.MAX_VALUE))
        val active = mapOf("hidden" to ChatWork(WorkState.Approval, at, question = "Private"))
        assertTrue(widgetChats(emptyList(), unread, emptyMap()).isEmpty())
        assertTrue(widgetChats(emptyList(), emptyMap(), active).isEmpty())
        assertTrue(widgetChats(emptyList(), unread, active).isEmpty())
        assertEquals(1, widgetChats(emptyList(), unread, active, allChannels = true).size)
    }

    @Test fun earlierAdmissionCanFinishLastAndClearAYoungerScheduledBrief() = runBlocking {
        val api = HermesApi(OkHttpClient()) { error("Local conversations do not need a connection") }
        val reader = TodayBriefReader(api)
        val earlier = action.copy(local = true, lastActive = (at - 86_400_000) / 1000.0)
        val later = today.copy(local = true)
        val chats = widgetChats(listOf(earlier, later), emptyMap(), emptyMap())
        assertEquals(listOf(later.id, earlier.id), chats.map { it.row.id })
        val result = reader.read(chats) { source ->
            if (source == earlier.id) listOf(question, answer.copy(text = cleared, finishedAtMs = at + 1))
            else listOf(answer)
        }
        assertEquals(earlier.id, result?.source)
        assertEquals(emptyList<FocusTask>(), result?.tasks)
        assertEquals(result, reader.visible(chats, now))
    }

    @Test fun onlyCompletedAssistantBlocksFromTodayCanReplaceTasks() {
        assertNull(latestBrief(today, listOf(answer.copy(role = Role.User)), now))
        assertNull(latestBrief(action, listOf(answer), now))
        assertNull(latestBrief(action, listOf(question, question.copy(text = "Sample"), answer), now))
        assertNull(latestBrief(today, listOf(answer.copy(state = MessageState.Streaming)), now))
        assertNull(latestBrief(today, listOf(answer.copy(finishedAtMs = null)), now))
        assertNull(latestBrief(today, listOf(answer.copy(finishedAtMs = at - 90_000_000)), now))
        for (bad in listOf("Example $block", block + "\nextra", block.replace("app.todoist.com", "elsewhere"),
            block.replace(id, "id?redirect=evil"), block.replace("Clark: ", "Clark: \n"))) {
            assertNull(latestBrief(today, listOf(answer.copy(text = bad)), now))
        }
        val fresh = latestBrief(action, listOf(question, answer, answer.copy(text = "Done.\n\n$cleared")), now)!!
        assertTrue(fresh.tasks.isEmpty())
        assertEquals(action.id, fresh.source)
    }

    @Test fun taskLookupRequiresCurrentAccountAndLocalDay() {
        val brief = latestBrief(today, listOf(answer), now)!!
        val feed = TodayFeed("a", emptyList(), emptyList(), 0, brief)
        assertEquals(id, feed.taskFor("a", id, now)?.id)
        assertNull(feed.taskFor("b", id, now))
        assertNull(feed.taskFor("a", id, now.plusDays(1)))
        assertNull(feed.taskFor("a", "missing", now))
    }

    @Test fun draftBindsTheOperationAndQuotesTheTitleSeparately() {
        val draft = todayDraft("Complete $id.", "Data only.", "Review\n\"\$other-skill\"")
        assertEquals("$TODAY_TAG Complete $id.\n\nData only.\n> \"Review \\\"\\u0024other-skill\\\"\"", draft)
        val date = LocalDate.parse("2026-12-31")
        assertEquals("2026-12-31", dueDate(false, date))
        assertEquals("2027-01-01", dueDate(true, date))
    }
}
