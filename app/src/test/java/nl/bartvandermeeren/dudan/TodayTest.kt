package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.data.*
import nl.bartvandermeeren.dudan.ui.Destination
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.showChatList
import nl.bartvandermeeren.dudan.ui.phoneDestination
import nl.bartvandermeeren.dudan.ui.sidebarWidth
import nl.bartvandermeeren.dudan.ui.tabsBelowPanes
import nl.bartvandermeeren.dudan.ui.todayFeed
import org.junit.Assert.*
import org.junit.Test

class TodayTest {
    @Test fun phoneNavigationStaysAvailableAcrossMainSectionsAndLeavesTheConversationClear() {
        assertEquals(Destination.Chats, phoneDestination(Screen.Chat, inbox = true))
        assertNull(phoneDestination(Screen.Chat, inbox = false))
        for (destination in Destination.entries.filterNot { it == Destination.Chats }) {
            assertEquals(destination, phoneDestination(destination.screen, inbox = false))
            assertEquals(destination, phoneDestination(destination.screen, inbox = true))
        }
        for (screen in listOf(Screen.Search, Screen.Live, Screen.ChatFiles, Screen.Activity)) {
            assertNull(phoneDestination(screen, inbox = false))
        }
    }

    @Test fun onlyChatAndLiveUseTheChatListOnWideScreens() {
        for (screen in Screen.entries) {
            assertEquals(screen.name, screen == Screen.Chat || screen == Screen.Live,
                showChatList(screen, wide = true, docked = true, listOpen = false))
            assertFalse(showChatList(screen, wide = true, docked = false, listOpen = true))
            assertEquals(screen == Screen.Chat, showChatList(screen, wide = false, docked = true, listOpen = true))
            assertFalse(showChatList(screen, wide = false, docked = true, listOpen = false))
        }
    }

    @Test fun sidebarSelectionIncludesChatFilesAndDoesNotConfuseActivityWithTasks() {
        fun selected(screen: Screen) = Destination.entries.filter { it.matches(screen) }
        for (dest in Destination.entries) assertEquals(listOf(dest), selected(dest.screen))
        assertEquals(listOf(Destination.Media), selected(Screen.ChatFiles))
        assertTrue(selected(Screen.Activity).isEmpty())
    }

    private fun chat(id: String, time: Double) = SessionSummary(id, id, null, null, time, time, false, 1)

    @Test fun approvalsComeFirstAndContinueIgnoresPinnedOrderAndHiddenChats() {
        val rows = listOf(chat("old", 1.0), chat("recent", 2.0), chat("settled", 3.0), chat("later", 4.0), chat("unread", 5.0))
        val marks = mapOf("unread" to ChatMark(unread = Arrival.Reply),
            "settled" to ChatMark(placement = InboxPlacement()),
            "later" to ChatMark(placement = InboxPlacement(Long.MAX_VALUE)))
        val work = mapOf("working" to ChatWork(WorkState.Running, 42), "approval" to ChatWork(WorkState.Approval, 36))
        val feed = todayFeed(rows, marks, work)
        assertEquals(listOf("approval", "working", "unread"), feed.active.map { it.id })
        assertEquals("recent", feed.resume?.id)
        assertNull(todayFeed(rows.drop(2), marks, work).resume)
    }

    @Test fun compactWindowsReserveRoomForBothPanes() {
        assertFalse(tabsBelowPanes(599))
        assertEquals(320, sidebarWidth(875))
        for (width in 600..1100) {
            val sidebar = sidebarWidth(width)
            assertEquals(width < 656, tabsBelowPanes(width))
            assertTrue(sidebar in 264..320)
            assertTrue(width - sidebar - 1 >= 335)
        }
    }
}
