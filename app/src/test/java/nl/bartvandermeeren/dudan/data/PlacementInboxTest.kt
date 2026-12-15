package nl.bartvandermeeren.dudan.data

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PlacementInboxTest {
    @Test fun importKeepsPrivateFieldsAndNeverSeedsExpiredReminders() {
        val private = ChatMark(title = "private", muted = true, saved = true, unread = Arrival.Reply, changed = 11)
        val marks = (1..99).associate { "chat$it" to private.copy(placement = InboxPlacement(messageCount = 6)) } +
            ("chat0" to private.copy(placement = InboxPlacement(wakeAt = 100)))
        val oldData = Json.decodeFromString<Marks>(Json.encodeToString(marks))
        val batch = PlacementJournal().request(oldData.seed(100))
        assertEquals(99, batch.seed!!.size)
        val body = Json.encodeToString(batch)
        for (field in listOf("private", "title", "muted", "saved", "unread", "changed")) assertFalse(body.contains(field))
        val rows = batch.seed!!.mapValues { PlacementRow(0, it.value) }
        val (result, journal) = oldData.receivePlacements(PlacementJournal(), batch, PlacementSnapshot(true, rows), 100)
        assertEquals(private, result["chat0"])
        assertNull(journal.request(result.seed(100)).seed)
        val reply = PlacementSnapshot(true, rows + mapOf(
            "chat1" to PlacementRow(1), "chat2" to PlacementRow(1, Placement(wakeAt = 200)),
        ))
        val (updated, _) = result.receivePlacements(journal, journal.request(), reply, 110)
        assertEquals(private, updated["chat1"])
        assertEquals(200L, updated["chat2"]!!.placement!!.wakeAt)
        assertEquals(private, updated.atTime(200)["chat2"])
        val chats = (0..99).map { SessionSummary("chat$it", null, null, null, null, null, false, 6) }
        val groups = inboxRows(chats, updated, emptyMap())
        assertEquals(2, groups[InboxGroup.Inbox]!!.size)
        assertEquals(97, groups[InboxGroup.Settled]!!.size)
        assertEquals(1, groups[InboxGroup.Snoozed]!!.size)
    }
}
