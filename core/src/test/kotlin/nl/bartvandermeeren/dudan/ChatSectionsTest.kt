package nl.bartvandermeeren.dudan

import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.chat.ChatSection.Kind
import nl.bartvandermeeren.dudan.chat.chatSections
import nl.bartvandermeeren.dudan.data.HermesJson
import nl.bartvandermeeren.dudan.data.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSectionsTest {
    private fun chat(id: String, project: String? = null, job: String? = null) =
        SessionSummary(id, id, null, "dudan", 1.0, 1.0, false, 1, jobId = job, project = project)

    private fun sections(vararg chats: SessionSummary) = chatSections(chats.toList()) { it }

    @Test fun projectsComeByNameThenOtherChatsThenScheduledTasks() {
        val list = sections(chat("brief", job = "j1"), chat("w1", "Website"), chat("loose"), chat("g1", "garden"),
            chat("w2", "website"), chat("filed task", "Website", "j2"))
        assertEquals(listOf(Kind.Project, Kind.Project, Kind.Other, Kind.Scheduled), list.map { it.kind })
        assertEquals(listOf("garden", "Website", null, null), list.map { it.project })
        assertEquals(listOf(listOf("g1"), listOf("w1", "w2"), listOf("loose"), listOf("brief", "filed task")),
            list.map { section -> section.rows.map { it.id } })
        assertTrue(list.all { it.headed })
        assertEquals(4, list.map { it.key }.distinct().size)
    }

    @Test fun withoutProjectsChatsNeedNoHeading() {
        assertEquals(listOf(false), sections(chat("a"), chat("b")).map { it.headed })
        assertEquals(listOf(false, true), sections(chat("task", job = "j"), chat("a")).map { it.headed })
        assertTrue(sections().isEmpty())
        // A chat that is only known from its mark has no session, so nothing says where it belongs.
        assertEquals(listOf(Kind.Other), chatSections(listOf("gone")) { null }.map { it.kind })
    }

    @Test fun aServerMayLeaveTheProjectOut() {
        fun parse(json: String) = SessionSummary.from(HermesJson.parseToJsonElement(json).jsonObject)!!.project
        assertEquals("Website", parse("""{"id":"a","project":" Website "}"""))
        for (json in listOf("""{"id":"a"}""", """{"id":"a","project":null}""", """{"id":"a","project":"  "}""")) assertNull(parse(json))
    }
}
