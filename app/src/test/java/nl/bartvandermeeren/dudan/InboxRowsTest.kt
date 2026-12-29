package nl.bartvandermeeren.dudan

import java.time.ZonedDateTime
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.data.Arrival
import nl.bartvandermeeren.dudan.data.ChatMark
import nl.bartvandermeeren.dudan.data.ChatWork
import nl.bartvandermeeren.dudan.data.InboxGroup
import nl.bartvandermeeren.dudan.data.InboxPlacement
import nl.bartvandermeeren.dudan.data.Marks
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.SnoozeFor
import nl.bartvandermeeren.dudan.data.WorkState
import nl.bartvandermeeren.dudan.data.activityRows
import nl.bartvandermeeren.dudan.data.atTime
import nl.bartvandermeeren.dudan.data.file
import nl.bartvandermeeren.dudan.data.grouped
import nl.bartvandermeeren.dudan.data.inboxRows
import nl.bartvandermeeren.dudan.data.promote
import nl.bartvandermeeren.dudan.data.seed
import nl.bartvandermeeren.dudan.data.updateMark
import org.junit.Assert.*
import org.junit.Test

class InboxRowsTest {
    private val chat = SessionSummary("a", "Agenda", "Weekly updates", null, null, null, false, 3)
    private val settled = ChatMark(placement = InboxPlacement(messageCount = 3))
    private val later = ChatMark(placement = InboxPlacement(wakeAt = 900))

    @Test fun fallbackAndAnnotationTitlesDoNotRepeatThePrompt() {
        val long = "A long opening question ".repeat(9)
        val untitled = chat.copy(title = null, preview = long)
        assertNull(untitled.displayPreview)
        assertEquals("Long opening question A long opening", untitled.displayTitle)
        val video = chat.copy(title = null, preview = "<annotated_video>\nBundle: demo\n1. Move the controls up\n2. Fix the list")
        assertEquals("Move the controls up", video.displayTitle)
        assertNull(video.displayPreview)
        assertEquals("Review", video.copy(title = "Review").displayTitle)
        assertEquals("AnnotateThis", video.copy(preview = "<annotated_image>\nBundle: demo").displayTitle)
        assertEquals("Weekly updates", chat.displayPreview)
    }

    @Test fun previousIndexFormatDefaultsToInboxAndRoundTripsNewPlacements() {
        val old = Json.decodeFromString<Marks>("""{"a":{"muted":true}}""")
        assertTrue(old.getValue("a").inInbox(0))
        val next = old.updateMark("a", "Agenda") { it.copy(placement = settled.placement) }
            .updateMark("b", "Brief") { later }
        assertEquals(next, Json.decodeFromString<Marks>(Json.encodeToString(next)))
        assertTrue(next.getValue("a").muted)
        assertFalse(next.getValue("a").inInbox(999))
    }

    @Test fun deliveryRestoresSettledButPreservesSnoozeAndOtherFlags() {
        Arrival.entries.forEach { kind ->
            val received = settled.copy(saved = true, muted = true).received(kind, 10)
            assertTrue(received.saved && received.muted)
            assertTrue(received.inInbox(10))
            assertEquals(kind, received.unread)
            assertFalse(later.received(kind, 10).inInbox(10))
        }
    }

    @Test fun aDeadlineReturnsToInboxWithoutLosingUnreadMessages() {
        val marks = mapOf("a" to later.received(Arrival.Background, 100), "b" to later, "c" to settled)
        assertEquals(marks, marks.atTime(899))
        val next = marks.atTime(900)
        assertEquals(Arrival.Background, next.getValue("a").unread)
        assertNull(next.getValue("a").placement)
        assertNull(next["b"])
        assertEquals(settled, next["c"])
    }

    @Test fun promotionKeepsUnreadAndIsolatesTheOldJobsMuteAndSnooze() {
        val main = chat.copy(id = "task-check", mainChat = true)
        val old = later.copy(saved = true, unread = Arrival.Scheduled, group = "Team", muted = true)
        val previous = mapOf(main.id to old)
        val migrated = previous.promote(main.id)
        assertEquals(ChatMark(saved = true, unread = Arrival.Scheduled), migrated[main.id])
        assertEquals(later.copy(muted = true), migrated["task:check"])
        assertTrue(migrated.seed(10).isEmpty())
        assertEquals(previous, previous.promote("other"))
        val history = chat.copy(id = "task-brief", jobId = "brief", jobHistory = true)
        val widget = chat.copy(id = "today", widgetOnly = true)
        val marks = migrated + mapOf(history.id to old, widget.id to old)
        val running = ChatWork(WorkState.Running, 12)
        val rows = inboxRows(listOf(main, history, widget), marks, mapOf(main.id to running)).values.flatten()
        assertEquals(listOf(main.id), rows.map { it.id })
        assertEquals(running, rows.single().work)
        val activity = activityRows(listOf(main, history, widget), marks, emptyMap())
        assertEquals(setOf(main.id, history.id), activity.map { it.id }.toSet())
        val initial = inboxRows(listOf(main), previous, emptyMap()).getValue(InboxGroup.Inbox).single()
        assertNull(initial.mark.placement)
        assertNull(initial.mark.group)
        assertEquals(Arrival.Scheduled, initial.mark.unread)
    }

    @Test fun approvalsLeadWorkingAndEachChatAppearsOnce() {
        val work = mapOf("new" to ChatWork(WorkState.Running, 12, question = "Hi"), "a" to ChatWork(WorkState.Approval, 6))
        val groups = inboxRows(listOf(chat, chat.copy(id = "c")), mapOf("a" to later, "b" to settled), work)
        assertEquals(listOf("a", "new"), groups.getValue(InboxGroup.Active).map { it.id })
        assertEquals("b", groups.getValue(InboxGroup.Settled).single().id)
        assertEquals("c", groups.getValue(InboxGroup.Inbox).single().id)
        assertEquals(4, groups.values.flatten().size)
    }

    @Test fun inboxAndSettledKeepPinnedChatsFirst() {
        // As the engine lists them: pinned first, then by last activity.
        val listed = listOf(chat.copy(id = "pinned", pinned = true, lastActive = 1.0), chat.copy(id = "new", lastActive = 9.0), chat.copy(id = "old", lastActive = 4.0))
        val ids = listed.map { it.id }
        assertEquals(ids, inboxRows(listed, emptyMap(), emptyMap()).getValue(InboxGroup.Inbox).map { it.id })
        val marks = (ids + "unlisted").associateWith { settled }
        assertEquals(ids + "unlisted", inboxRows(listed, marks, emptyMap()).getValue(InboxGroup.Settled).map { it.id })
    }

    @Test fun aGroupIsStoredBesideTheOtherMarks() {
        val filed = mapOf("a" to settled).file(mapOf("a" to "Holiday", "old" to "Holiday", "out" to ""))
        assertEquals(filed, Json.decodeFromString<Marks>(Json.encodeToString(filed)))
        assertEquals(settled.copy(group = "Holiday"), filed["a"])
        assertEquals(setOf("a", "old"), filed.grouped())
        assertEquals("a", inboxRows(listOf(chat), filed, emptyMap()).getValue(InboxGroup.Settled).single().id)
        assertEquals("Holiday", filed.getValue("a").received(Arrival.Reply, 10).group)
        // Back to the server's filing. A mark that says nothing else goes away.
        assertEquals(mapOf("a" to settled), filed.file(filed.mapValues { null }))
    }

    @Test fun remoteMessagesWakeSettledChatsButRenamingDoesNot() {
        fun changed(session: SessionSummary) = inboxRows(listOf(session), mapOf("a" to settled), emptyMap())
            .getValue(InboxGroup.Settled).single().hasNewMessages
        assertTrue(changed(chat.copy(messageCount = 4)))
        assertFalse(changed(chat.copy(title = "Other", lastActive = 100.0)))
        assertFalse(changed(chat.copy(messageCount = 4, local = true)))
    }

    @Test fun snoozeUsesLocalMorningsAndAnElapsedHourAcrossClockChanges() {
        val now = ZonedDateTime.parse("2026-03-29T01:30:00+01:00[Europe/Amsterdam]")
        assertEquals(now.toInstant().toEpochMilli() + 3_600_000L, SnoozeFor.Hour.deadline(now))
        val monday = ZonedDateTime.parse("2026-03-30T09:00:00+02:00[Europe/Amsterdam]")
        assertEquals(monday.toInstant().toEpochMilli(), SnoozeFor.Tomorrow.deadline(now))
        assertEquals(monday.toInstant().toEpochMilli(), SnoozeFor.Monday.deadline(now))
        assertEquals(monday.plusWeeks(1).toInstant().toEpochMilli(), SnoozeFor.Monday.deadline(monday))
    }
}
