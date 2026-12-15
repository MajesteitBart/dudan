package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.ScheduledLabel
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.ui.extras.taskEditDraft
import nl.bartvandermeeren.dudan.ui.extras.taskResults
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskDetailsTest {
    private fun delivery(id: String, job: String?) =
        UiMessage(id, Role.Assistant, scheduled = ScheduledLabel("Daily", null, job))

    private val chat = listOf(
        delivery("first", "a"),
        delivery("another", "b"),
        UiMessage("reply", Role.Assistant, "Daily"),
        delivery("legacy", null),
        delivery("last", "a"),
    )

    @Test fun editDraftIdentifiesTheSelectedJobAndKeepsItsScheduleOnOneLine() {
        assertEquals("09:00 Europe/Amsterdam · Paused · model-x\n\nChange “Daily brief” (ID b) as follows: ",
            taskEditDraft("b", "Daily\nbrief", "09:00 Europe/Amsterdam", "Europe/Amsterdam", "Paused", "model-x") {
                "Change $it as follows: "
            })
    }

    @Test fun editDraftFromAResultWorksWithoutTheSchedulerSummary() {
        assertEquals("“Daily” (ID a)", taskEditDraft("a", "Daily", null, null, null, null) { it })
        assertEquals("heartbeat", taskEditDraft("heartbeat", "heartbeat", null, null, null, null) { it })
    }

    @Test fun sharedChatUsesIdsAndShowsNewestFirst() {
        assertEquals(listOf("last", "first"), taskResults(chat, "a", null, null).map { it.id })
    }

    @Test fun dedicatedChatSuppliesOnlyMissingIds() {
        assertEquals(listOf("legacy", "another"), taskResults(chat, "b", "b", null).map { it.id })
    }

    @Test fun unidentifiedResultDoesNotCollectOtherTasks() {
        assertEquals(listOf("legacy"), taskResults(chat, null, null, "legacy").map { it.id })
    }
}
