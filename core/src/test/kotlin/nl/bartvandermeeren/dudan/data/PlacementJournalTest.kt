package nl.bartvandermeeren.dudan.data

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PlacementJournalTest {
    @Test fun lostResponseFollowedByOfflineEditAndRestart() {
        val batch = PlacementJournal().edit("a", Placement(messageCount = 4)).prepare()
        val edited = batch.edit("a", null).edit("b", Placement(wakeAt = 2000))
        val restored = Json.decodeFromString<PlacementJournal>(Json.encodeToString(edited))
        assertEquals(batch.request(), restored.prepare().request())
        val reply = PlacementSnapshot(true, mapOf("a" to PlacementRow(1, Placement(messageCount = 4))))
        val queued = restored.merge(batch.request(), reply) { _, _ -> fail("overwrote a newer tap") }
        assertEquals(PlacementRow(1, null), queued.prepare().request().changes["a"])
        assertEquals(PlacementRow(0, Placement(wakeAt = 2000)), queued.prepare().request().changes["b"])
        assertNull(queued.request(mapOf("other" to Placement())).seed)
    }

    @Test fun staleEditsConvergeWithoutAffectingOtherIds() {
        val queued = PlacementJournal().edit("a", null).edit("b", Placement()).prepare()
        val unavailable = PlacementSnapshot(false, emptyMap())
        assertSame(queued, queued.merge(queued.request(), unavailable) { _, _ -> fail() })
        val applied = mutableMapOf<String, Placement?>()
        val rows = mapOf("a" to PlacementRow(3, Placement(wakeAt = 1000)), "b" to PlacementRow(1, Placement()))
        val merged = queued.merge(queued.request(), PlacementSnapshot(true, rows)) { id, p -> applied[id] = p }
        assertEquals(Placement(wakeAt = 1000), applied["a"])
        assertNull(applied["a"]!!.live(1000))
        assertEquals(Placement(), applied["b"])
        assertTrue(merged.pending.isEmpty())
        assertEquals(3L, merged.edit("a", null).pending.getValue("a").version)
    }
}
