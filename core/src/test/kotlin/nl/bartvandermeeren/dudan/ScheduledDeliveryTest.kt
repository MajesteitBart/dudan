package nl.bartvandermeeren.dudan

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.data.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ScheduledDeliveryTest {
    private val main = SessionSummary.from(HermesJson.parseToJsonElement(
        """{"id":"task-heartbeat","main_chat":true,"title":"Home","last_active":20,"latest_delivery_id":"brief"}"""
    ).jsonObject)!!

    private fun api(server: MockWebServer) = HermesApi(OkHttpClient()) { HermesApi.ServerConfig(server.url("/").toString(), "fixture") }
    private fun result(id: Int, delivery: String, job: String = "brief", time: Int = id) =
        """{"id":"$id","role":"assistant","content":"part $id","timestamp":$time,"display_kind":"scheduled_result",
            "scheduled":{"job_id":"$job","title":"Morning briefing"},"feedback":{"delivery_id":"$delivery","part":$id}}"""

    private fun MockWebServer.page(offset: Int, vararg rows: String) {
        enqueue(MockResponse().setBody("""{"session_id":"task-heartbeat","data":[${rows.joinToString()}],
            "pagination":{"order":"latest","limit":40,"offset":$offset}}"""))
    }

    @Test fun baselineAndCursorSurviveRestartAndDoNotAlertForOrdinaryReplies() {
        val initial = ScheduledCatchUp.start("a", 20.0, listOf(main))
        val stored = SeenMarks.decode(initial.encode())!!
        assertEquals(initial, stored)
        assertEquals("brief", stored.deliveries[main.id])
        assertTrue(ScheduledCatchUp.due(listOf(main.copy(lastActive = 30.0)), stored).isEmpty())
        val arrived = main.copy(latestDeliveryId = "pulse")
        val explicit = arrived.copy(id = "chat", mainChat = false, lastActive = 30.0)
        assertEquals(listOf(arrived, explicit), ScheduledCatchUp.due(listOf(arrived, explicit), stored))
        assertEquals(32.0, SeenMarks.decode("a\n20.0\nold\t32.0")!!.markFor("old"), 0.0)
    }

    @Test fun lateCommitAndMultipartBriefBehindFortyRepliesAreFoundOnce() = runBlocking {
        MockWebServer().use { server ->
            val stored = ScheduledCatchUp.start("a", 20.0, listOf(main.copy(latestDeliveryId = "old")))
            val replies = (1..40).map { """{"id":"answer-$it","role":"assistant","timestamp":${30 + it}}""" }
            server.page(0, *replies.toTypedArray())
            server.page(40, result(1, "old"), result(2, "brief", time = 19), result(3, "brief", time = 21),
                result(4, "discovery", job = "heartbeat", time = 22))
            val session = main.copy(latestDeliveryId = "discovery", lastActive = 70.0)
            val batch = ScheduledCatchUp.read(api(server), session, stored, 80.0)
            assertEquals(listOf("2", "4"), batch.rows.map { it.id })
            assertEquals("Morning briefing", ScheduledCatchUp.title(batch.rows.first(), session))
            assertEquals(ScheduledCatchUp.identity(main.id, batch.rows.first()), ScheduledCatchUp.identity("old", batch.rows.first().copy(id = "3")))
            assertEquals(70.0, batch.upTo, 0.0)
            val after = stored.seen(session.id, batch.upTo, session.latestDeliveryId)
            assertTrue(ScheduledCatchUp.due(listOf(session), after).isEmpty())
            assertEquals("0", server.takeRequest().requestUrl!!.queryParameter("offset"))
            assertEquals("40", server.takeRequest().requestUrl!!.queryParameter("offset"))
        }
    }

    @Test fun aPartialOrWrongTranscriptCannotAdvanceTheCursor() = runBlocking {
        MockWebServer().use { server ->
            val stored = ScheduledCatchUp.start("a", 10.0)
            server.page(0, result(5, "old"))
            server.enqueue(MockResponse().setBody("""{"session_id":"other","data":[${result(11, "brief")}]}"""))
            repeat(2) {
                assertTrue(runCatching { ScheduledCatchUp.read(api(server), main, stored, 30.0) }.isFailure)
            }
            server.page(0, result(5, "old"), result(11, "brief"))
            assertEquals(listOf("11"), ScheduledCatchUp.read(api(server), main, stored, 30.0).rows.map { it.id })
        }
    }

    @Test fun jobSilenceDoesNotMuteOtherDeliveriesOrMakeAWidgetAlert() = runBlocking {
        val pulse = HermesMessage.from(HermesJson.parseToJsonElement(result(1, "report", "pulse")).jsonObject)
        val heartbeat = pulse.copy(scheduled = ScheduledRef("heartbeat", "Discovery"))
        assertTrue(ScheduledCatchUp.quiet(main, pulse, { false }, { it == "task-pulse" }))
        assertTrue(ScheduledCatchUp.quiet(main, pulse, { it == "task:pulse" }, { false }))
        assertFalse(ScheduledCatchUp.quiet(main, heartbeat, { it == "task-pulse" }, { it == main.id }))
        assertTrue(ScheduledCatchUp.quiet(main, heartbeat, { it == "task:heartbeat" }, { false }))
        assertTrue(ScheduledCatchUp.quiet(main, pulse, { it == main.id }, { false }))
        val snapshot = main.copy(id = "task-dudan-today", mainChat = false, widgetOnly = true)
        val noNetwork = HermesApi(OkHttpClient()) { error("The widget reads its snapshot separately") }
        assertTrue(ScheduledCatchUp.read(noNetwork, snapshot, SeenMarks("a", 10.0), 30.0).rows.isEmpty())
        assertTrue(ScheduledCatchUp.quiet(snapshot, pulse, { false }, { false }))
    }

    @Test fun catchUpCanReachAnExplicitTargetOutsideTheFirstListPage() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"chat","last_active":25,"latest_delivery_id":"alarm"},
                {"id":"older","last_active":1}],"has_more":true}"""))
            val history = main.copy(id = "prior", mainChat = false, jobHistory = true, lastActive = 5.0)
            val listing = SessionListing(listOf(main, history), 30.0, hasMore = true)
            val sessions = ScheduledCatchUp.sessions(api(server), listing, 20.0, "api_server")
            assertEquals("chat", ScheduledCatchUp.due(sessions, ScheduledCatchUp.start("a", 20.0, listOf(main))).single().id)
            assertEquals("2", server.takeRequest().requestUrl!!.queryParameter("offset"))
        }
    }
}
