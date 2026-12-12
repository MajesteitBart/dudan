package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.QueuedFollowUp.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpQueueTest {

    private fun queue(vararg texts: String) =
        texts.foldIndexed(FollowUpQueue()) { i, q, t -> q.enqueue("fu-$i", t) }

    @Test
    fun keepsTypedOrderAndIgnoresBlanksAndDuplicateIds() {
        val q = queue("first", "second").enqueue("fu-0", "again").enqueue("fu-9", "  ")
        assertEquals(listOf("first", "second"), q.items.map { it.text })
    }

    @Test
    fun cancelOnlyRemovesItemsNotSentYet() {
        val q = queue("a", "b").beginSteer("fu-0", "run1")!!
        val after = q.cancel("fu-0").cancel("fu-1")
        assertEquals(listOf("fu-0"), after.items.map { it.id })
        assertEquals(State.Steering, after.items.single().state)
    }

    @Test
    fun steerIsOnlyShownAsSentOnceAccepted() {
        val steering = queue("a").beginSteer("fu-0", "run1")!!
        assertEquals(State.Steering, steering.items.single().state)
        assertEquals(State.Steered, steering.steerAccepted("fu-0").items.single().state)
    }

    @Test
    fun refusedSteerGoesBackInLineWithItsText() {
        val q = queue("a", "b").beginSteer("fu-0", "run1")!!.steerRefused("fu-0")
        assertEquals(listOf("a", "b"), q.waiting.map { it.text })
        assertNull(q.items.first().steeredRun)
    }

    @Test
    fun aSecondSteerOfTheSameItemIsRefusedLocally() {
        val q = queue("a").beginSteer("fu-0", "run1")!!
        assertNull(q.beginSteer("fu-0", "run1"))
    }

    @Test
    fun untakenSteersComeBackFromPendingSteerInOrder() {
        val q = queue("one", "two", "three")
            .beginSteer("fu-0", "run1")!!.steerAccepted("fu-0")
            .beginSteer("fu-1", "run1")!!.steerAccepted("fu-1")
        // The model read "one"; "two" came back as pending_steer.
        val ended = q.runEnded("run1", "two")
        assertEquals(listOf("two", "three"), ended.waiting.map { it.text })
        assertTrue(ended.items.none { it.state == State.Steered })
    }

    @Test
    fun identicalFollowUpsAreRestoredOncePerPendingLine() {
        val q = queue("yes", "yes")
            .beginSteer("fu-0", "run1")!!.steerAccepted("fu-0")
            .beginSteer("fu-1", "run1")!!.steerAccepted("fu-1")
        assertEquals(1, q.runEnded("run1", "yes").waiting.size)
        assertEquals(2, q.runEnded("run1", "yes\nyes").waiting.size)
    }

    @Test
    fun anotherRunsEndLeavesSteersAlone() {
        val q = queue("a").beginSteer("fu-0", "run1")!!.steerAccepted("fu-0")
        assertEquals(q, q.runEnded("run2", "a"))
    }

    @Test
    fun noLaterMessageCanOvertakeAnUnconfirmedSteer() {
        val q = queue("a", "b", "c").beginSteer("fu-1", "run1")!!
        assertNull(q.drain())
        assertNull(q.steerAccepted("fu-1").drain())
        val (rest, batch) = q.steerRefused("fu-1").drain()!!
        assertEquals("a\nb\nc", batch.text)
        assertNull(rest.drain())
    }

    @Test
    fun matchingInputIdsSurviveDuplicatesAndMultilineMessages() {
        val q = queue("a\nb", "other", "a\nb")
            .beginSteer("fu-0", "run1")!!.steerAccepted("fu-0", "first")
            .beginSteer("fu-2", "run1")!!.steerAccepted("fu-2", "second")
        val end = q.runEnded("run1", "a\nb", mapOf("first" to true, "second" to false))
        assertEquals(listOf("other", "a\nb"), end.waiting.map { it.text })
        assertEquals(listOf("a\nb", "other"), q.runEnded("run1", "a\nb").waiting.map { it.text })
    }

    @Test
    fun theSameBatchAlwaysHasTheSameIdempotencyKey() {
        val one = queue("a", "b").drain()!!.second
        val again = queue("a", "b").drain()!!.second
        val other = queue("a").drain()!!.second
        assertEquals(one.idempotencyKey, again.idempotencyKey)
        assertNotEquals(one.idempotencyKey, other.idempotencyKey)
    }
}
