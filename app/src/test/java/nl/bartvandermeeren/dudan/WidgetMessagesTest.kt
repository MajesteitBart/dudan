package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.*
import org.junit.Assert.*
import org.junit.Test

class WidgetMessagesTest {
    private val chat = SessionSummary("a", "Agenda", "Opening question", "api_server", 1.0, 3.0, false, 2)

    @Test fun latestCompletedMessageWinsOverOpeningQuestionAndWorkInProgress() {
        val history = listOf(
            UiMessage("1", Role.User, "Opening question"),
            UiMessage("2", Role.Assistant, "The **latest**\n reply", finishedAtMs = 2500),
            UiMessage("3", Role.Assistant, reasoning = "hidden"),
            UiMessage("4", Role.Assistant, "partial", state = MessageState.Streaming),
        )
        assertEquals(WidgetMessage("The latest reply", 2500), latestMessage("a", history, 3000, "Photo"))
        assertEquals(WidgetMessage("Opening question", 3000, true), latestMessage("a", history.take(1), 3000, "Photo"))
    }

    @Test fun onlyThisChatsFilesCanSupplyAPreview() {
        val file = OutboundAttachment("a", "input", 0, "demo.mp4", "video/mp4", 10, "a".repeat(64))
        val history = listOf(UiMessage("1", Role.Assistant, attachments = listOf(file)))
        assertNull(latestMessage("b", history, 1, "Photo"))
        assertEquals("demo.mp4", latestMessage("a", history, 1, "Photo")?.text)
    }

    @Test fun newestFirstRegardlessOfPinsOnePerChatWithWorkAndDelivery() {
        val sessions = listOf(chat.copy(pinned = true), chat.copy(id = "b", lastActive = 4.0), chat.copy(id = "c"), chat)
        val work = mapOf("b" to ChatWork(WorkState.Approval, 5000))
        val marks = mapOf("c" to ChatMark(unread = Arrival.Background, changed = 6000, title = "Trip"))
        val rows = widgetChats(sessions, marks, work, 3)
        assertEquals(listOf("c", "b", "a"), rows.map { it.row.id })
        assertEquals(WorkState.Approval, rows[1].row.work?.state)
        assertEquals(listOf("b"), widgetChats(sessions, emptyMap(), work, 1).map { it.row.id })
    }

    @Test fun mutedSettledSnoozedAndEmptyStayOffHomeScreen() {
        val marks = mapOf(
            "m" to ChatMark(muted = true, unread = Arrival.Reply),
            "s" to ChatMark(placement = InboxPlacement()),
            "z" to ChatMark(placement = InboxPlacement(Long.MAX_VALUE), unread = Arrival.Scheduled),
        )
        val sessions = marks.keys.map { chat.copy(id = it) } + chat.copy(messageCount = 0)
        assertTrue(widgetChats(sessions, marks, emptyMap(), 5).isEmpty())
    }

    @Test fun priorityOnlySharesAllTheSpaceAndNeverLeaksOrdinaryChats() {
        val sessions = listOf(chat.copy(pinned = true, lastActive = 10.0), chat.copy(id = "b"), chat.copy(id = "c", lastActive = 4.0))
        val priority = ChatMark(priorityUntil = Long.MAX_VALUE)
        val rows = widgetChats(sessions, mapOf("b" to priority, "c" to priority), emptyMap())
        fun ids(mode: WidgetMode) = widgetPage(rows, mode, 320f, 1f, 0).rows.map { it.row.id }
        assertEquals(listOf("c", "b", "a"), ids(WidgetMode.PriorityFirst))
        assertEquals(listOf("c", "b"), ids(WidgetMode.PriorityOnly))
        assertEquals(listOf("a", "c", "b"), ids(WidgetMode.Latest))
        assertTrue(widgetPage(rows.take(1), WidgetMode.PriorityOnly, 320f, 1f, 0).rows.isEmpty())
        assertEquals(250f, widgetRowHeight(WidgetMode.PriorityOnly, 320f, 1f, 1, 1, true))
        assertEquals(125f, widgetRowHeight(WidgetMode.PriorityOnly, 320f, 1f, 2, 2, true))
        assertEquals(250f, 2 * widgetRowHeight(WidgetMode.PriorityFirst, 320f, 1f, 3, 2, true) +
            widgetRowHeight(WidgetMode.PriorityFirst, 320f, 1f, 3, 2, false))
    }

    @Test fun smallWidgetsPageThroughPriorityChatsAndClampAfterRemoval() {
        val ids = listOf("a", "b", "c")
        val rows = widgetChats(ids.map { chat.copy(id = it) }, ids.associateWith { ChatMark(priorityUntil = 500) }, emptyMap())
        val page = widgetPage(rows, WidgetMode.PriorityOnly, 110f, 1f, 1)
        assertEquals(3, page.pages)
        assertEquals(page, widgetPage(rows, WidgetMode.PriorityFirst, 110f, 1f, 1))
        assertEquals("b", page.rows.single().row.id)
        assertEquals(0, widgetPage(rows.take(1), WidgetMode.PriorityOnly, 110f, 1f, 2).page)
    }

    @Test fun onlyFinitePrioritiesScheduleColdWidgetRefreshes() {
        val marks = mapOf("a" to ChatMark(priorityUntil = Long.MAX_VALUE), "b" to ChatMark(priorityUntil = 500),
            "c" to ChatMark(priorityUntil = 100), "d" to ChatMark(placement = InboxPlacement(50)))
        assertEquals(100L, marks.nextPriorityExpiry())
        assertEquals(500L, marks.atTime(100).nextPriorityExpiry())
        assertNull(marks.atTime(500).nextPriorityExpiry())
        assertNull(emptyMap<String, ChatMark>().nextPriorityExpiry())
    }

    @Test fun priorityDoesNotOverridePlacementOrMuteAndCanExpireIndependently() {
        val mark = ChatMark(priorityUntil = 100)
        assertFalse(mark.empty)
        val marks = mapOf("a" to mark, "b" to mark.copy(muted = true), "c" to mark.copy(placement = InboxPlacement()))
        val rows = widgetChats(marks.keys.map { chat.copy(id = it) }, marks.atTime(99), emptyMap())
        assertEquals("a", rows.single().row.id)
        assertEquals(mapOf("b" to ChatMark(muted = true), "c" to ChatMark(placement = InboxPlacement())), marks.atTime(100))
        val long = "A longer opening sentence. ".repeat(20).trim()
        assertEquals(long, latestMessage("a", listOf(UiMessage("1", Role.Assistant, long)), 1, "Photo")?.text)
    }
}
