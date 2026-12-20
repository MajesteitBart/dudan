package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.ScheduledLabel
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.ui.chat.replyTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatHeaderTest {
    @Test fun replyFooterUsesCompletionTimeWithoutRepeatingScheduledTime() {
        val reply = UiMessage("reply", Role.Assistant, startedAtMs = 10L, finishedAtMs = 20L)
        assertEquals(20L, reply.replyTime())
        assertEquals(10L, reply.copy(finishedAtMs = null).replyTime())
        assertNull(reply.copy(scheduled = ScheduledLabel("Update", 15L)).replyTime())
        assertEquals(20L, reply.copy(scheduled = ScheduledLabel("Update", null)).replyTime())
    }
}
