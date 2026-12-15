package nl.bartvandermeeren.dudan

import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.ScheduledLabel
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.ActivityGroup
import nl.bartvandermeeren.dudan.data.AppVisibility
import nl.bartvandermeeren.dudan.data.ApprovalRequest
import nl.bartvandermeeren.dudan.data.Arrival
import nl.bartvandermeeren.dudan.data.ChatMark
import nl.bartvandermeeren.dudan.data.ChatWork
import nl.bartvandermeeren.dudan.data.Marks
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.WorkState
import nl.bartvandermeeren.dudan.data.activityRows
import nl.bartvandermeeren.dudan.data.updateMark
import nl.bartvandermeeren.dudan.data.work
import nl.bartvandermeeren.dudan.data.replyReceipt
import org.junit.Assert.*
import org.junit.Test

class ChatInboxTest {
    @Test fun anApprovalTakesPriorityWithoutDuplicatingSavedOrUnreadChats() {
        val saved = ChatMark(saved = true, title = "Old")
        val marks = mapOf(
            "saved" to saved, "question" to saved.received(Arrival.Reply, 10),
            "quiet" to ChatMark(muted = true), "task" to ChatMark(unread = Arrival.Scheduled, changed = 21),
            "reply" to ChatMark(unread = Arrival.Reply, changed = 19),
        )
        val work = mapOf("running" to ChatWork(WorkState.Running, 12), "question" to ChatWork(WorkState.Approval, 9))
        val session = SessionSummary("question", "Current", null, null, null, null, false, 1)
        val rows = activityRows(listOf(session), marks, work)
        assertEquals(listOf("question", "running", "task", "reply", "saved"), rows.map { it.id })
        assertEquals(ActivityGroup.NeedsYou, rows.first().group)
        assertEquals("Current", rows.first().title)
        assertEquals("Old", rows.last().title)
        assertEquals(ActivityGroup.New, activityRows(emptyList(), marks, emptyMap()).first { it.id == "question" }.group)
    }

    @Test fun muteKeepsNewResultsAndReadingDoesNotUnsave() {
        val marks: Marks = emptyMap()
        val saved = marks.updateMark("a", "One") { it.copy(saved = true, muted = true) }
        val received = saved.updateMark("a", "") { it.received(Arrival.Scheduled, 110) }
        assertEquals(received, Json.decodeFromString<Marks>(Json.encodeToString(received)))
        assertEquals(ActivityGroup.New, activityRows(emptyList(), received, emptyMap()).single().group)
        val read = received.updateMark("a", "") { it.read(110) }
        assertEquals(ChatMark(saved = true, muted = true, title = "One", changed = 110), read["a"])
        assertTrue(read.updateMark("a", "") { it.copy(saved = false, muted = false) }.isEmpty())
    }

    @Test fun aDelayedReadCannotClearANewerDeliveryEvenInTheSameMillisecond() {
        val prior = ChatMark().received(Arrival.Reply, 10)
        val next = prior.received(Arrival.Background, 10)
        assertEquals(Arrival.Background, next.read(prior.changed).unread)
        assertNull(next.read(next.changed).unread)
    }

    @Test fun aNewChatUsesTheQuestionBeforeTheServerHasATitle() {
        val c = Conversation("a", listOf(UiMessage("1", Role.User, "Prepare a briefing"), UiMessage("2", Role.Assistant)))
        val work = mapOf("a" to c.work(ChatEngine.Activity(10, true)))
        assertEquals("Prepare a briefing", activityRows(emptyList(), emptyMap(), work).single().title)
    }

    @Test fun pendingChoiceAndStoppingDoNotPromptForApprovalAgain() {
        val request = ApprovalRequest("run", null, null, listOf("once", "deny"), "prompt")
        val msg = UiMessage("reply", Role.Assistant, state = MessageState.Streaming, approval = request)
        fun status(m: UiMessage, turn: Boolean = true) = Conversation("a", messages = listOf(m))
            .work(ChatEngine.Activity(9, turn)).state
        assertEquals(WorkState.Approval, status(msg))
        assertEquals(WorkState.Running, status(msg.copy(approval = request.copy(pendingChoice = "once"))))
        assertEquals(WorkState.Stopping, status(msg.copy(stopping = true)))
        assertEquals(WorkState.Reconnecting, status(msg.copy(approval = null, reconnecting = true)))
        assertEquals(WorkState.Background, status(msg, false))
    }

    @Test fun staleHistoryDoesNotDismissRemoteUpdates() {
        val old = UiMessage("h_1", Role.Assistant, "Yesterday")
        val chat = Conversation("a", messages = listOf(old), loaded = true)
        val scheduled = ChatMark().received(Arrival.Scheduled, 110, "h_2")
        assertFalse(scheduled.visibleIn(chat))
        val row = old.copy(id = "h_2", scheduled = ScheduledLabel("Brief", 120))
        assertTrue(scheduled.visibleIn(chat.copy(messages = listOf(old, row))))
        val reply = ChatMark().received(Arrival.Reply, 130, replyReceipt("Today", emptyList()))
        assertFalse(reply.visibleIn(chat))
        assertTrue(reply.visibleIn(chat.copy(messages = listOf(old, old.copy(text = "Today")))))
    }

    @Test fun readingADifferentChatOrCoveringItDoesNotConsumeAnAlert() {
        try {
            AppVisibility.activityResumed = true
            AppVisibility.openSessionId = "a"
            AppVisibility.chatOnScreen = true
            assertTrue(AppVisibility.shows("a"))
            assertFalse(AppVisibility.shows("b"))
            AppVisibility.drawerCoversChat = true
            assertFalse(AppVisibility.shows("a"))
            AppVisibility.drawerCoversChat = false
            AppVisibility.chatOnScreen = false
            AppVisibility.liveOnScreen = true
            assertTrue(AppVisibility.showsReply("a"))
            assertFalse(AppVisibility.shows("a"))
            AppVisibility.overlayShown = true
            AppVisibility.overlaySessionId = "b"
            assertTrue(AppVisibility.shows("b"))
            assertFalse(AppVisibility.shows("a"))
        } finally {
            AppVisibility.overlaySessionId = null
            AppVisibility.openSessionId = null
            AppVisibility.drawerCoversChat = false
            AppVisibility.overlayShown = false
            AppVisibility.chatOnScreen = false
            AppVisibility.liveOnScreen = false
            AppVisibility.activityResumed = false
        }
    }
}
