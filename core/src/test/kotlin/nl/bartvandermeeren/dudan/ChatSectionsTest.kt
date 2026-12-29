package nl.bartvandermeeren.dudan

import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.chat.ChatFiling
import nl.bartvandermeeren.dudan.chat.ChatSection.Kind
import nl.bartvandermeeren.dudan.chat.chatSections
import nl.bartvandermeeren.dudan.chat.jobPreference
import nl.bartvandermeeren.dudan.chat.previousTaskChats
import nl.bartvandermeeren.dudan.data.HermesJson
import nl.bartvandermeeren.dudan.data.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSectionsTest {
    private fun chat(id: String, project: String? = null, job: String? = null) =
        SessionSummary(id, id, null, "dudan", 1.0, 1.0, false, 1, jobId = job, project = project)

    private fun sections(vararg chats: SessionSummary) = chatSections(chats.toList(), { null }) { it }

    @Test fun serverOwnedRowsIgnorePriorFilingAndBulkChangesEvenWithMatchingTitles() {
        val main = chat("task-heartbeat", "Team", "heartbeat").copy(mainChat = true, title = "Blue")
        val history = chat("task-morning", job = "morning").copy(title = "Blue", jobHistory = true)
        val widget = chat("task-today", job = "today").copy(widgetOnly = true)
        val ordinary = chat("ordinary").copy(title = "Blue", pinned = true)
        val unchanged = chat("old", job = "other")
        val all = listOf(main, history, widget, ordinary, unchanged)
        val chosen = listOf(main, history, widget).associate { it.id to "Stale" }
        val filing = ChatFiling(chosen, all)
        assertTrue(filing.names.isEmpty())
        assertTrue(filing.move(main.id, "Team").isEmpty())
        assertEquals(mapOf("ordinary" to "Team"), filing.edit(null, "Team", chosen.keys + ordinary.id))
        assertEquals(listOf(ordinary, unchanged), chatSections(all, { chosen[it.id] }) { it }.flatMap { it.rows })
        assertEquals(listOf(history), all.previousTaskChats("blue morning"))
        assertTrue(all.previousTaskChats("today").isEmpty())
        assertEquals("task-morning", all.jobPreference("morning"))
        assertEquals("task:heartbeat", all.jobPreference("heartbeat"))
        assertEquals("task:new", all.jobPreference("new"))
    }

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
        assertEquals(listOf(Kind.Other), chatSections(listOf("gone"), { null }) { null }.map { it.kind })
    }

    @Test fun aServerMayLeaveTheProjectOut() {
        fun parse(json: String) = SessionSummary.from(HermesJson.parseToJsonElement(json).jsonObject)!!.project
        assertEquals("Website", parse("""{"id":"a","project":" Website "}"""))
        for (json in listOf("""{"id":"a"}""", """{"id":"a","project":null}""", """{"id":"a","project":"  "}""")) assertNull(parse(json))
    }

    @Test fun whatTheUserChoseWinsOverTheServer() {
        val chosen = mapOf("w1" to "Holiday", "w2" to "", "brief" to "Holiday", "gone" to "holiday")
        val chats = listOf(chat("w1", "Website"), chat("w2", "Website"), chat("w3", "Website"), chat("brief", job = "j"), chat("task", job = "j"))
        val rows = chats.map { it.id } + "gone"
        val list = chatSections(rows, chosen::get) { id -> chats.firstOrNull { it.id == id } }
        assertEquals(listOf("Holiday" to listOf("w1", "brief", "gone"), "Website" to listOf("w3"), null to listOf("w2"), null to listOf("task")),
            list.map { it.project to it.rows })
        assertEquals(listOf(Kind.Project, Kind.Project, Kind.Other, Kind.Scheduled), list.map { it.kind })
    }

    private val chats = listOf(chat("a"), chat("b"), chat("w1", "Website"), chat("w2", "Website"), chat("task", "Website", "j"))

    @Test fun aNewGroupTakesItsChatsFromWhereverTheyWere() {
        val changes = ChatFiling(emptyMap(), chats).edit(null, "Holiday", setOf("a", "w1"))
        assertEquals(mapOf("a" to "Holiday", "w1" to "Holiday"), changes)
        // A name that is taken joins that group, and the chats already in it need no change.
        assertEquals(mapOf("a" to "Website"), ChatFiling(emptyMap(), chats).edit(null, "website", setOf("a", "w1")))
    }

    @Test fun aRenamedGroupKeepsItsChatsIncludingUnlistedOnes() {
        val filing = ChatFiling(mapOf("a" to "Holiday", "gone" to "Holiday"), chats)
        assertEquals(listOf("Holiday", "Website"), filing.names)
        assertTrue(filing.own("holiday"))
        assertFalse(filing.own("Website"))
        assertEquals(setOf("a", "gone"), filing.members("Holiday"))
        assertEquals(mapOf("a" to "Lisbon", "gone" to "Lisbon"), filing.edit("Holiday", "Lisbon", setOf("a", "gone")))
        assertEquals(mapOf("a" to "holiday", "gone" to "holiday"), filing.edit("Holiday", "holiday", setOf("a", "gone")))
        assertTrue(filing.edit("Holiday", "Holiday", setOf("a", "gone")).isEmpty())
    }

    @Test fun aChatThatLeavesGoesBackToItsProjectAndOtherwiseStaysOut() {
        val filing = ChatFiling(mapOf("a" to "Holiday", "w1" to "Holiday"), chats)
        assertEquals(mapOf("a" to "", "w1" to null), filing.edit("Holiday", "Holiday", emptySet()))
        assertEquals(mapOf("w2" to "", "b" to "Website"), filing.edit("Website", "Website", setOf("b")))
        // The server may be about to file this one there too, also when it lists none of its own chats in that group.
        assertEquals(mapOf("b" to ""), ChatFiling(mapOf("b" to "Website"), listOf(chat("b"))).edit("Website", "Website", emptySet()))
        assertEquals(mapOf("b" to ""), ChatFiling(mapOf("b" to "Website"), chats).edit("Website", "Website", setOf("w1", "w2")))
    }

    @Test fun movingAChatToWhereItIsChangesNothing() {
        val filing = ChatFiling(mapOf("a" to "Holiday"), chats)
        assertEquals(mapOf("a" to ""), filing.move("a", null))
        assertEquals(mapOf("w1" to "Holiday"), filing.move("w1", "Holiday"))
        assertTrue(filing.move("w1", "Website").isEmpty())
        assertTrue(filing.move("b", null).isEmpty())
    }

    @Test fun groupNamesFitAHeading() {
        assertEquals("Summer in Lisbon", ChatFiling.name("  Summer\n in   Lisbon "))
        assertEquals(ChatFiling.NAME_LENGTH, ChatFiling.name("x".repeat(80)).length)
        assertEquals("", ChatFiling.name(" \n "))
    }
}
