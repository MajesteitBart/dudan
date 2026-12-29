package nl.bartvandermeeren.dudan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.HermesMessage
import nl.bartvandermeeren.dudan.data.JobInfo
import nl.bartvandermeeren.dudan.data.JobResult
import nl.bartvandermeeren.dudan.data.LinkedChat
import nl.bartvandermeeren.dudan.data.MessageQuote
import nl.bartvandermeeren.dudan.data.ServerCapabilities
import nl.bartvandermeeren.dudan.data.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageReferencesTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun row(text: String) = HermesMessage.from(obj(text))

    @Test fun capabilitiesAreIndependentAndOlderServersKeepTheirExistingChats() {
        fun caps(features: String) = ServerCapabilities.from(obj("""{"features":{$features}}"""))
        val main = """ "main_chat":{"version":1,"session_id":"main","name":"Example"} """
        val refs = """ "message_references":{"version":1} """
        assertTrue(caps(refs).messageReferences)
        assertFalse(caps(main).messageReferences)
        assertFalse(caps(refs.replace("1", "2")).messageReferences)
        assertFalse(ServerCapabilities.from(obj("{}")).messageReferences)
        val old = SessionSummary.from(obj("""{"id":"task-old","job_id":"old"}"""))!!
        assertFalse(old.mainChat || old.widgetOnly || old.jobHistory)
        assertTrue(SessionSummary.from(obj("""{"id":"a","widget_only":true}"""))!!.widgetOnly)
        assertTrue(SessionSummary.from(obj("""{"id":"b","job_history":true}"""))!!.jobHistory)
        val chat = SessionSummary.from(obj("""{"id":"main","main_chat":true,"title":"Example","latest_delivery_id":"brief"}"""))!!
        assertTrue(chat.mainChat)
        assertEquals("Example", chat.displayTitle)
        assertEquals("Hello", chat.copy(title = "Hello", preview = "Other").displayTitle)
        assertEquals("brief", chat.latestDeliveryId)
        assertNull(JobInfo.from(obj("""{"id":"old"}"""))!!.recentResults)
        val job = JobInfo.from(obj("""{"id":"brief","recent_results":[
            {"status":"sent","at":"2026-03-10T07:00:00Z","text":"Decision","session_id":"main","delivery_id":"d1","message_id":"row"},
            {"status":"quiet","text":null}]}"""))!!
        assertEquals(listOf(JobResult("sent", "2026-03-10T07:00:00Z", "Decision", "main", "d1", "row"),
            JobResult("quiet", null, null, null, null, null)), job.recentResults)
    }

    private val quote = MessageQuote("main", "a", "Decision")
    private val source = row("""{"id":"a","role":"assistant","content":"Decision","display_kind":"scheduled_result",
        "scheduled":{"job_id":"brief"},"feedback":{"delivery_id":"d1"},
        "linked_chats":[{"session_id":"one","title":"First"},{"session_id":"two","title":"Second"}]}""")
    private val question = row("""{"id":"u","role":"user","content":"Why?",
        "quote":{"session_id":"main","message_id":"a","excerpt":"Decision"}}""")
    private val answer = row("""{"id":"answer","role":"assistant","content":"Because."}""")
    private val shown = listOf(UiMessage("local-q", Role.User, "Why?", quote = quote), UiMessage("local-a", Role.Assistant, "Because."))

    @Test fun sameWordsOnDifferentSourcesKeepTheCorrectStreamedIdentityThroughAnInterveningResult() {
        val other = question.copy(id = "other", quote = quote.copy(messageId = "different"))
        val wrongTurn = HistoryMapper.map(listOf(other, answer.copy(id = "earlier")))
        assertFalse(HistoryMapper.reconcile(shown, wrongTurn).caughtUp)
        val saved = wrongTurn + HistoryMapper.map(listOf(question, source, answer))
        val result = HistoryMapper.reconcile(shown, saved)
        assertTrue(result.caughtUp)
        assertEquals("answer", result.messages.last().serverId)
        assertEquals("local-a", result.messages.last().id)
        assertEquals("h_earlier", result.messages[1].id)
        assertEquals(quote, result.messages[2].quote)
        val scheduled = result.messages[3]
        assertEquals("a", scheduled.serverId)
        assertEquals("brief", scheduled.scheduled?.jobId)
        assertEquals("d1", scheduled.scheduled?.deliveryId)
        assertEquals(listOf(LinkedChat("one", "First"), LinkedChat("two", "Second")), scheduled.linkedChats)
        assertEquals(result, HistoryMapper.reconcile(result.messages, saved))
        assertNull(HistoryMapper.map(listOf(answer.copy(id = null))).single().serverId)
        val multiline = shown.first().copy(quote = quote.copy(excerpt = "New\n  decision"))
        val normalized = HistoryMapper.map(listOf(question.copy(quote = quote.copy(excerpt = "New decision")), answer))
        assertTrue(HistoryMapper.reconcile(listOf(multiline, shown.last()), normalized).caughtUp)
    }

    @Test fun archivingEitherEndRemovesReferencesEvenWhenAStoppedTurnIsKept() {
        val hidden = row("""{"id":"u","role":"user","content":"Why?","quote_hidden":true}""")
        val before = HistoryMapper.map(listOf(source)) + shown.dropLast(1) + shown.last().copy(state = MessageState.Cancelled)
        val after = HistoryMapper.map(listOf(source.copy(linkedChats = emptyList()), hidden))
        val merged = HistoryMapper.reconcile(before, after)
        assertFalse(merged.caughtUp)
        assertTrue(merged.messages.first().linkedChats.isEmpty())
        assertNull(merged.messages[1].quote)
        assertTrue(merged.messages[1].quoteHidden)
        assertEquals(MessageState.Cancelled, merged.messages.last().state)
        val fresh = HistoryMapper.reconcile(shown, HistoryMapper.map(listOf(hidden, answer)))
        assertTrue(fresh.caughtUp)
        assertNull(fresh.messages.first().quote)
    }
}
