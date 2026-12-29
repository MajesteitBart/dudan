package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.data.Placement
import nl.bartvandermeeren.dudan.data.PlacementRow
import nl.bartvandermeeren.dudan.data.PlacementSnapshot
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.data.HermesApi
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.SeenMarks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGroupsTest {
    private val now = 1_800_000_000_000L
    private val nowS = now / 1000.0

    private fun chat(id: String, activeAgo: Double, title: String = id, pinned: Boolean = false, startedAgo: Double = activeAgo) =
        SessionSummary(id, title, "first question of $id", "api_server", nowS - startedAgo, nowS - activeAgo, pinned, 2)

    private val dir: File = Files.createTempDirectory("dudan-chats").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun cleanUp() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun mainIsAlwaysFirstEvenWhenFilteredBusyOrPreviouslyFiled() {
        val main = chat("task-watch", 30.0).copy(mainChat = true)
        val ordinary = chat("pinned", 1.0, pinned = true)
        val history = chat("task-daily", 0.0).copy(jobHistory = true, jobId = "daily")
        val widget = chat("task-today", 0.0).copy(widgetOnly = true)
        val sessions = listOf(ordinary, history, widget, main)
        val stale = ChatMark(snoozedUntil = now + 60_000, unread = true, group = "Filed")
        val marks = ServerMarks(baseline = nowS - 10_000, chats = mapOf(main.id to stale, history.id to stale, widget.id to stale.copy(saved = true)))
        val active = ChatEngine.Activity(now, turn = true)
        for (sort in ThreadSort.entries) {
            val groups = ChatGroups.arrange(sessions, marks, mapOf(main.id to active), now, sort)
            assertEquals(listOf(main, ordinary), groups.visible(ChatGroup.Active).map { it.session })
            assertEquals(listOf(main), groups.matching("irrelevant").visible(ChatGroup.Settled).map { it.session })
            assertEquals(active, groups.main?.activity)
            assertEquals(null, groups.main?.snoozedUntil)
            assertTrue(groups.main?.unread == true)
            assertEquals(ChatGroup.Snoozed, groups.row(history.id)?.group)
            assertTrue(groups.row(history.id)?.unread == true)
            assertFalse(activityRows(sessions, marks, emptyMap()).any { it.id == widget.id })
        }
    }

    @Test
    fun notificationCursorAndDeliveryReceiptsStayWithTheirAccountAcrossRestart() {
        val marks = ChatMarks(dir, scope).apply { use("one") }
        val cursor = SeenMarks("one", nowS).seen("main", nowS + 2, "brief")
        marks.checked(cursor, listOf("delivery:brief", "delivery:brief"))
        marks.use("two")
        marks.checked(cursor, listOf("late"))
        assertEquals(null, marks.current.value.scheduled)
        assertTrue(marks.current.value.announced.isEmpty())
        kotlinx.coroutines.runBlocking { marks.flush() }
        val restored = ChatMarks(dir, scope).apply { use("one") }.current.value
        assertEquals(cursor, SeenMarks.decode(restored.scheduled))
        assertEquals(listOf("delivery:brief"), restored.announced)
    }

    @Test
    fun promotingATaskSeparatesTheMuteAndSnoozeOnceAcrossRestarts() {
        val id = "task-watch"
        val marks = ChatMarks(dir, scope).apply { use("test") }
        marks.toggleMuted(id)
        marks.snooze(id, now + 100)
        marks.markUnread(id)
        marks.promote(id)
        assertTrue(marks.current.value.of(id).unread)
        assertFalse(marks.current.value.of(id).muted)
        assertEquals(null, marks.current.value.of(id).snoozedUntil)
        assertEquals(now + 100, marks.current.value.of("task:watch").snoozedUntil)
        assertTrue(marks.current.value.of("task:watch").muted)
        marks.toggleMuted(id)
        kotlinx.coroutines.runBlocking { marks.flush() }
        val again = ChatMarks(dir, scope).apply { use("test") }
        again.promote(id)
        again.wake(now + 101)
        assertTrue(again.current.value.of(id).muted)
        assertFalse(again.current.value.of("task:watch").unread)
    }

    @Test
    fun workingChatsLeadTheListWithNoDuplicateOrSnoozeClock() {
        val sessions = listOf(chat("open", 60.0), chat("running", 30.0), chat("snoozed", 600.0), chat("settled", 3600.0), chat("snoozedAndRunning", 10.0))
        val marks = ServerMarks(
            baseline = nowS - 10_000,
            chats = mapOf(
                "snoozed" to ChatMark(snoozedUntil = now + 3_600_000),
                "settled" to ChatMark(settled = nowS - 3600.0),
                "snoozedAndRunning" to ChatMark(snoozedUntil = now + 3_600_000),
            ),
        )
        val activity = mapOf("running" to ChatEngine.Activity(now - 5_000, turn = true), "snoozedAndRunning" to ChatEngine.Activity(now, turn = false))
        val groups = ChatGroups.arrange(sessions, marks, activity, now, ThreadSort.Activity)
        assertEquals(listOf("open"), groups.active.map { it.session.id })
        assertEquals(listOf("snoozedAndRunning", "running"), groups.working.map { it.session.id })
        assertEquals(null, groups.working.first().snoozedUntil)
        assertEquals(listOf("snoozedAndRunning", "running", "open"), groups.visible(ChatGroup.Active).map { it.session.id })
        assertEquals(groups.working, groups.visible(ChatGroup.Working))
        val inbox = groups.visible(ChatGroup.Active)
        assertEquals(inbox, groups.keyboardRows(ChatGroup.Working, "open", false, emptySet()))
        assertEquals(inbox + groups.settled, groups.keyboardRows(ChatGroup.Settled, "open", false, emptySet()))
        assertEquals(inbox + groups.snoozed + groups.settled, groups.keyboardRows(ChatGroup.Snoozed, "settled", false, emptySet()))
        assertEquals(listOf("snoozed"), groups.snoozed.map { it.session.id })
        assertEquals(listOf("settled"), groups.settled.map { it.session.id })
    }

    @Test
    fun movingThroughTheListFollowsItsSectionsAndSkipsClosedOnes() {
        val sessions = listOf(chat("task", 5.0).copy(jobId = "j"), chat("loose", 10.0), chat("site", 20.0).copy(project = "Website"),
            chat("shed", 30.0).copy(project = "Garden"), chat("old", 40.0).copy(project = "Garden"), chat("done", 50.0))
        val marks = ServerMarks(chats = listOf("old", "done").associateWith { ChatMark(settled = nowS) })
        val groups = ChatGroups.arrange(sessions, marks, emptyMap(), now, ThreadSort.Activity)
        fun order(group: ChatGroup, vararg toggled: String) = groups.visible(group, true, toggled.toSet()).map { it.session.id }
        fun first(group: ChatGroup) = groups.sections(group, true).first().keyIn(group)
        assertEquals(listOf("shed", "site", "loose", "task"), order(ChatGroup.Active))
        assertEquals(listOf("site", "loose", "task"), order(ChatGroup.Active, first(ChatGroup.Active)))
        assertEquals(emptyList<String>(), order(ChatGroup.Settled))
        assertEquals(listOf("old"), order(ChatGroup.Settled, first(ChatGroup.Settled)))
    }

    @Test
    fun groupsTheUserMakesSurviveARestart() {
        val sessions = listOf(chat("trip", 10.0), chat("site", 20.0).copy(project = "Website"), chat("wrong", 30.0).copy(project = "Website"))
        val marks = ChatMarks(dir, scope).apply { use("http://clark:8642") }
        marks.toggleSaved("trip")
        marks.file(mapOf("trip" to "Holiday", "old" to "Holiday", "wrong" to ""))
        kotlinx.coroutines.runBlocking { marks.flush() }
        val again = ChatMarks(dir, scope).apply { use("http://clark:8642") }
        assertTrue(again.current.value.of("trip").saved)
        assertEquals(listOf("Holiday", "Website"), again.current.value.filing(sessions).names)
        assertEquals(setOf("trip", "old"), again.current.value.grouped())
        val groups = ChatGroups.arrange(sessions, again.current.value, emptyMap(), now, ThreadSort.Activity)
        assertEquals(listOf("Holiday" to listOf("trip"), "Website" to listOf("site"), null to listOf("wrong")),
            groups.sections(ChatGroup.Active, true).map { section -> section.project to section.rows.map { it.session.chatTitle } })
        again.file(mapOf("trip" to null, "old" to null, "wrong" to null))
        assertEquals(setOf("trip"), again.current.value.chats.keys)
    }

    @Test
    fun labelsUseTheSameReadableTitleForSearchAndDisplay() {
        val generated = chat("one", 10.0, "Dutch title: “Begroting december”").copy(preview = "Controleer de facturen")
        val manual = chat("two", 20.0, "Draft Dutch title: final wording")
        val fallback = chat("three", 30.0, "Dutch title:").copy(preview = "Renew the lease")
        assertEquals("Begroting december", generated.chatTitle)
        assertEquals("Controleer de facturen", generated.chatPreview)
        assertEquals(manual.title, manual.chatTitle)
        assertEquals("Renew the lease", fallback.chatTitle)
        assertEquals(null, fallback.chatPreview)
        val question = "Compare the fixed energy contracts for me"
        assertEquals("Compare the fixed energy contracts", manual.copy(title = question.take(40), preview = question).chatTitle)
        assertEquals(null, manual.copy(preview = manual.title).chatPreview)
        val rows = ChatGroups.arrange(listOf(generated, manual, fallback), ServerMarks(), emptyMap(), now, ThreadSort.Title)
        assertEquals(listOf("one"), rows.matching("Facturen begroting").active.map { it.session.id })
        assertEquals(listOf("two"), rows.matching("Dutch title").active.map { it.session.id })
    }

    @Test
    fun newMessagesWakeSettledChatsEvenInTheSameSecond() {
        val session = chat("one", 1.0)
        val mark = ChatMark(settled = session.lastActive, settledCount = 2)
        assertTrue(ChatGroups.isSettled(session, mark))
        assertFalse(ChatGroups.isSettled(session.copy(messageCount = 4), mark))
    }

    @Test
    fun aSettledChatComesBackWhenSomethingNewArrives() {
        val mark = ChatMark(settled = nowS - 3600.0)
        assertTrue(ChatGroups.isSettled(chat("a", 3600.0), mark))
        assertFalse(ChatGroups.isSettled(chat("a", 60.0), mark))
    }

    @Test
    fun anExpiredSnoozeNoLongerHides() {
        val marks = ServerMarks(chats = mapOf("a" to ChatMark(snoozedUntil = now - 1)))
        val groups = ChatGroups.arrange(listOf(chat("a", 60.0)), marks, emptyMap(), now, ThreadSort.Activity)
        assertEquals(listOf("a"), groups.active.map { it.session.id })
    }

    @Test
    fun unreadCountsFromTheFirstListAndFromWhatWasSeen() {
        val old = chat("old", 7200.0)
        val new = chat("new", 60.0)
        // Nothing is unread before the first list sets the baseline.
        assertFalse(ChatGroups.isUnread(new, ChatMark(), baseline = null))
        assertFalse(ChatGroups.isUnread(old, ChatMark(), baseline = nowS - 3600))
        assertTrue(ChatGroups.isUnread(new, ChatMark(), baseline = nowS - 3600))
        assertFalse(ChatGroups.isUnread(new, ChatMark(seen = nowS - 60), baseline = nowS - 3600))
        assertTrue(ChatGroups.isUnread(old, ChatMark(unread = true), baseline = nowS))
        // A chat that exists only here goes by this PC's clock, so it isn't new by time; marked, it is.
        val local = new.copy(local = true)
        assertFalse(ChatGroups.isUnread(local, ChatMark(), baseline = nowS - 3600))
        assertTrue(ChatGroups.isUnread(local, ChatMark(unread = true), baseline = nowS - 3600))
    }

    @Test
    fun pinnedChatsLeadEverySort() {
        val sessions = listOf(chat("b", 10.0, title = "Beta", startedAgo = 500.0), chat("a", 20.0, title = "alpha", startedAgo = 100.0), chat("p", 900.0, title = "Zulu", pinned = true))
        fun order(sort: ThreadSort) = ChatGroups.arrange(sessions, ServerMarks(), emptyMap(), now, sort).active.map { it.session.id }
        assertEquals(listOf("p", "b", "a"), order(ThreadSort.Activity))
        assertEquals(listOf("p", "a", "b"), order(ThreadSort.Created))
        assertEquals(listOf("p", "a", "b"), order(ThreadSort.Title))
    }

    @Test
    fun searchLooksAtTitlesAndFirstQuestions() {
        val sessions = listOf(chat("one", 10.0, title = "Holiday plans"), chat("two", 20.0, title = "Taxes"))
        val groups = ChatGroups.arrange(sessions, ServerMarks(), emptyMap(), now, ThreadSort.Activity)
        assertEquals(listOf("one"), groups.matching("holiday").active.map { it.session.id })
        assertEquals(listOf("two"), groups.matching("question of two").active.map { it.session.id })
    }

    @Test
    fun aChatTheSearchHidesKeepsItsState() {
        val sessions = listOf(chat("settled", 3600.0, title = "Taxes"), chat("open", 60.0, title = "Holiday plans"))
        val groups = ChatGroups.arrange(sessions, ServerMarks(chats = mapOf("settled" to ChatMark(settled = nowS))), emptyMap(), now, ThreadSort.Activity)
        val shown = groups.matching("holiday")
        assertEquals(null, shown.row("settled"))
        // What the menu and Ctrl+E go by: the unfiltered groups.
        assertEquals(ChatGroup.Settled, groups.row("settled")?.group)
    }

    @Test
    fun withoutGroupsEveryListIsFlatAndPreservesPinOrder() {
        val sessions = listOf(chat("task", 5.0).copy(jobId = "j"), chat("loose", 30.0), chat("site", 20.0).copy(project = "Website"),
            chat("shed", 10.0), chat("done", 50.0, pinned = true).copy(project = "Garden"), chat("late", 40.0))
        val marks = ServerMarks(chats = mapOf("shed" to ChatMark(group = "Holiday"), "done" to ChatMark(settled = nowS), "late" to ChatMark(settled = nowS)))
        val groups = ChatGroups.arrange(sessions, marks, emptyMap(), now, ThreadSort.Activity)
        assertEquals(listOf("task", "shed", "site", "loose"), groups.visible(ChatGroup.Active).map { it.session.id })
        assertEquals(listOf("done", "late"), groups.visible(ChatGroup.Settled).map { it.session.id })
        assertTrue(ChatGroup.entries.all { groups.sections(it, grouped = false).none { section -> section.headed } })
    }

    @Test
    fun timesReadAsInT3Code() {
        assertEquals("now", ChatTimes.ago(nowS - 20, now, "now"))
        assertEquals("5m", ChatTimes.ago(nowS - 5 * 60, now, "now"))
        assertEquals("4h", ChatTimes.ago(nowS - 4 * 3600 - 59, now, "now"))
        assertEquals("3d", ChatTimes.ago(nowS - 3 * 86400, now, "now"))
        assertEquals("2w", ChatTimes.ago(nowS - 15 * 86400, now, "now"))
        assertEquals("15 Nov 2026", ChatTimes.ago(LocalDateTime.of(2026, 11, 15, 12, 0).toEpochSecond(ZoneOffset.UTC).toDouble(), now, "now", Locale.UK, ZoneId.of("UTC")))
        assertEquals("45m", ChatTimes.left(now + 45 * 60_000, now))
        assertEquals("4h", ChatTimes.left(now + 4 * 3_600_000 - 60_000, now))
        assertEquals("5d", ChatTimes.left(now + 5 * 86_400_000, now))
        assertEquals("2m", ChatTimes.running(now - 150_000, now))
    }

    @Test
    fun snoozesEndOnTheHourOrTheMorning() {
        val zone = ZoneId.of("Europe/Amsterdam")
        // A Wednesday evening.
        val wednesday = LocalDateTime.of(2026, 10, 28, 21, 13).atZone(zone).toInstant().toEpochMilli()
        fun at(option: SnoozeOption) = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(option.until(wednesday, zone)), zone)
        assertEquals(LocalDateTime.of(2026, 10, 28, 22, 13), at(SnoozeOption.OneHour))
        assertEquals(LocalDateTime.of(2026, 10, 29, 9, 0), at(SnoozeOption.Tomorrow))
        assertEquals(LocalDateTime.of(2026, 11, 2, 9, 0), at(SnoozeOption.NextWeek))
    }

    @Test
    fun firstWindowsLaunchDoesNotSeedAndOnlyExplicitChangesSurviveOffline() = kotlinx.coroutines.runBlocking {
        val first = HermesApi.ServerConfig("https://example.test", "a").placementAccount()
        val other = HermesApi.ServerConfig("https://example.test", "b").placementAccount()
        val chats = (0..99).map { chat("id$it", it.toDouble()) }.reversed()
        val seed = (1..99).associate { "id$it" to PlacementRow(0, Placement(messageCount = 2)) }
        val marks = ChatMarks(dir, scope).apply { use(first, true) }
        marks.markUnread("id1")
        marks.exchange(first) {
            assertTrue(it.seed == null && it.changes.isEmpty())
            PlacementSnapshot(false, emptyMap())
        }
        assertFalse(marks.current.value.journal.initialized)
        marks.exchange(first) { PlacementSnapshot(true, seed) }
        val groups = ChatGroups.arrange(chats, marks.current.value, emptyMap(), now, ThreadSort.Activity)
        assertEquals(99, groups.settled.size)
        assertEquals("id0", groups.active.single().session.id)
        assertTrue(marks.current.value.of("id1").unread)
        marks.unsettle("id1")
        marks.snooze("id2", now + 60000)
        marks.flush()
        val restored = ChatMarks(dir, scope).apply { use(first, true) }
        restored.exchange(first) { request ->
            assertEquals(setOf("id1", "id2"), request.changes.keys)
            assertEquals(null, request.changes.getValue("id1").value)
            PlacementSnapshot(true, seed + request.changes.mapValues { it.value.copy(version = 1) })
        }
        assertTrue(restored.current.value.journal.pending.isEmpty())
        restored.exchange(first) { PlacementSnapshot(true, mapOf("id1" to PlacementRow(2, Placement(messageCount = 2)))) }
        restored.newActivity(listOf(chat("id1", 0.0).copy(messageCount = 3)))
        assertFalse(restored.current.value.of("id1").remoteSettled)
        restored.wake(now + 60000)
        assertEquals(null, restored.current.value.of("id2").snoozedUntil)
        restored.exchange(first) {
            restored.use(other, true)
            PlacementSnapshot(true, seed)
        }
        assertEquals(ServerMarks(), restored.current.value)
        restored.flush()
    }

    @Test
    fun marksArePerServerAndSurviveARestart() {
        val marks = ChatMarks(dir, scope)
        marks.use("http://clark:8642")
        marks.startUnreadFrom(nowS - 100)
        marks.settle("a", nowS - 50)
        marks.snooze("b", now - 1)
        marks.wake(now)
        assertTrue(marks.current.value.of("b").unread)
        assertEquals(null, marks.current.value.of("b").snoozedUntil)
        marks.use("http://other:8642")
        assertEquals(ServerMarks(), marks.current.value)

        kotlinx.coroutines.runBlocking { marks.flush() }
        val again = ChatMarks(dir, scope).apply { use("http://clark:8642") }
        assertEquals(nowS - 100, again.current.value.baseline!!, 0.0)
        assertEquals(nowS - 50, again.current.value.of("a").settled!!, 0.0)
        assertTrue(again.current.value.of("b").unread)
        // Without a Hermes time, seeing it only clears unread: it sets no line for what counts as new.
        again.markUnread("c")
        again.seen("c", null)
        assertEquals(ChatMark(), again.current.value.of("c"))
        // Seeing it clears unread; a chat with nothing left to remember drops out of the file.
        again.seen("b", nowS)
        assertFalse(again.current.value.of("b").unread)
        again.forget("a")
        assertFalse("a" in again.current.value.chats)
    }
}
