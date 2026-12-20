package nl.bartvandermeeren.dudan

import java.time.ZonedDateTime
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.data.*
import org.junit.Assert.*
import org.junit.Test

class TodayWidgetTest {
    @Test fun restoredDateAndCompactListsDoNotStretchOnTallWidgets() {
        for (height in listOf(460f, 600f)) {
            val size = todaySize(264f, height, 1f, 2)
            assertEquals(TodayHeights(66f, 68f, 36f, 30f, 40f),
                size.heights(todaySpace(height, size.bar), 1f, 2))
        }
    }

    @Test fun splitHeaderDoesNotPushInboxDownToTheFirstTask() {
        val size = todaySize(630f, 260f, 1f, 2)
        val h = size.heights(todaySpace(260f, size.bar), 1f, 4)
        assertEquals(34f, h.heading)
        assertTrue(h.heading + h.reply / 2 < h.date)
    }

    @Test fun compactRowsFitNarrowAndSplitLayoutsWithLargerText() {
        for (font in listOf(1f, 1.3f, 1.6f)) for (width in listOf(264f, 630f)) {
            for (height in 102..500 step 3) for (tasks in listOf(null, 0, 1, 2)) {
                val size = todaySize(width, height.toFloat(), font, tasks)
                if (size.messages == 0) continue
                val space = todaySpace(height.toFloat(), size.bar)
                val h = size.heights(space, font, size.messages)
                val agenda = h.date + h.signal + h.task * size.tasks
                val inbox = h.heading + h.reply * size.messages
                assertTrue(h.date >= 48f * font - .01f)
                if (size.signal) assertTrue(h.signal >= 48f * font - .01f)
                val used = if (size.split) maxOf(agenda, inbox) else agenda + inbox
                assertTrue(used <= space + .01f)
            }
        }
    }

    private val now = ZonedDateTime.parse("2026-12-18T10:00:00+01:00[Europe/Amsterdam]")
    private val time = now.toInstant().toEpochMilli()
    private val session = SessionSummary("a", "Agenda", "Question", "api_server", 1.0, 3.0, false, 2)

    @Test fun resizeChangesContentAndFetchBudget() {
        assertTrue(todaySize(64f, 64f, 1f).face)
        assertEquals(TodaySize(0, 0, false, true), todaySize(300f, 70f, 1f))
        assertEquals(TodaySize(1, 0, false, false), todaySize(300f, 144f, 1f))
        assertEquals(TodaySize(1, 2, false, true, true), todaySize(320f, 300f, 1f, 2))
        assertEquals(TodaySize(4, 2, true, true, true), todaySize(630f, 260f, 1f, 2))
        assertEquals(TodaySize(4, 0, false, true), todaySize(320f, 300f, 1f))
        assertEquals(5, todaySize(630f, 300f, 1f, 2).messages)
        assertTrue(todaySize(320f, 300f, 1.5f, 2).tasks < 2)
    }

    @Test fun tasksRoundTripAndReplayedChecksCannotToggleOrCompleteAnotherRow() {
        val added = TodayList().add("  Book\ntrain  ").add("Book train").add("  ")
        assertEquals(listOf("Book train", "Book train"), added.tasks.map { it.text })
        val id = added.tasks.last().id
        val saved = Json.decodeFromString<TodayList>(Json.encodeToString(added.check(id, true)))
        assertEquals(listOf(false, true), saved.tasks.map { it.done })
        assertEquals(saved, saved.check(id, true))
        assertEquals(saved, saved.check("stale", true))
        assertEquals(added, saved.check(id, false))
    }

    @Test fun approvalTemporarilyLeadsAndMuteStillWins() {
        val sessions = listOf(session, session.copy(id = "b"), session.copy(id = "c"), session.copy(id = "d"))
        val marks = mapOf("a" to ChatMark(priorityUntil = time + 1), "d" to ChatMark(muted = true))
        val work = mapOf("b" to ChatWork(WorkState.Running, time), "c" to ChatWork(WorkState.Approval, time),
            "d" to ChatWork(WorkState.Approval, time + 1))
        val active = todayStatusChats(widgetChats(sessions, marks, work))
        assertEquals(listOf("c", "a", "b"), active.map { it.row.id })
        assertEquals(Pose.Question, todayPose(now, active, null))
        assertEquals(Pose.Working, todayPose(now, active.drop(1), null))
        assertEquals("a", todayChats(widgetChats(sessions, marks, emptyMap())).first().row.id)
    }

    @Test fun onlyInboxTitlesAppearWithoutFallbackToMessagesOrInternalRequests() {
        val listed = listOf(session, session.copy(id = "active"), session.copy(id = "job", jobId = "scheduled"),
            session.copy(id = "task", preview = "$TODAY_TAG Complete"), session.copy(id = "untitled", title = null),
            session.copy(id = "link", title = "dudan://threads/private"), session.copy(id = "hidden"))
        val chats = widgetChats(listed, mapOf("hidden" to ChatMark(placement = InboxPlacement())),
            mapOf("active" to ChatWork(WorkState.Running, time)))
        val rows = todayChats(chats)
        assertEquals(listOf("a", "untitled", "link"), rows.map { it.row.id })
        assertEquals(listOf("Agenda", null, null), rows.map { it.row.todayTitle() })
        assertEquals(Pose.Working, todayPose(now, todayStatusChats(chats), null))
    }

    @Test fun oldCalendarSettingsDefaultToClarkWithoutLosingLocalTasks() {
        val list = Json.decodeFromString<TodayList>("""{"calendar":true,"tasks":[{"text":"Local","id":"a"}]}""")
        assertTrue(list.agentFirst)
        assertEquals("Local", list.tasks.single().text)
    }

    @Test fun quietHoursAndMeetingWindowReturnToIdle() {
        val event = Appointment("Call", time + MEETING_WINDOW, time + MEETING_WINDOW * 2)
        assertEquals(Pose.Idle, todayPose(now.minusSeconds(1), emptyList(), event))
        assertEquals(Pose.Meeting, todayPose(now, emptyList(), event))
        assertEquals(Pose.Idle, todayPose(now.plusMinutes(16), emptyList(), event))
        assertEquals(Pose.Sleep, todayPose(now.withHour(23), emptyList(), null))
        assertEquals(Pose.Idle, todayPose(now.withHour(7), emptyList(), null))
    }
}
