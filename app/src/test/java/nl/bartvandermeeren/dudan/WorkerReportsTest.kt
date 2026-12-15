package nl.bartvandermeeren.dudan

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.libraryFiles
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.ToolCallRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerReportsTest {
    private val batch = "[Background worker batch bat_a123 finished: 3 of 3 workers answered."
    private val single = "[Background worker wrk_b234 (research) finished. Objective: Check totals"
    private val failed = "[Background worker wrk_c345 did not finish (timeout). Objective: Check dates]"
    private fun report(header: String) = Deliveries.row(1, "user",
        "$header\nThis is an internal worker-completion event, not a message from Alex.\nReport body")

    @Test
    fun silentReportHidesItsWorkAndLeavesInterleavedScheduledResults() {
        val rows = listOf(
            report(batch),
            Deliveries.row(2, "assistant", "Checking").copy(toolCalls = listOf(ToolCallRef("t", "read", null))),
            Deliveries.row(3, "tool", "Result").copy(toolCallId = "t"),
            ScheduledRows.result(4, "Today's report", 50.0),
            Deliveries.row(5, "assistant", " [SILENT]\n").copy(reasoning = "Done"),
        )
        assertEquals(listOf("Today's report"), HistoryMapper.map(rows).map { it.text })
    }

    @Test
    fun realAnswersAndSteeringSurviveReports() {
        val rows = listOf(
            report(single),
            Deliveries.row(2, "assistant", "New result"),
            report(failed),
            Deliveries.row(3, "user", "What does [SILENT] look like?"),
            Deliveries.row(4, "assistant", "[SILENT]"),
            Deliveries.row(5, "user", batch),
            Deliveries.row(6, "assistant", "A header"),
        )
        assertEquals(listOf("New result", "What does [SILENT] look like?", "[SILENT]", batch, "A header"),
            HistoryMapper.map(rows).map { it.text })
    }

    @Test
    fun filesAttachedToSilentAnswersRemainAvailable() {
        val files = ScheduledRows.result(2, "", 50.0, ScheduledRows.file).attachments
        val row = Deliveries.row(2, "assistant", "[SILENT]").copy(attachments = files)
        val reply = HistoryMapper.map(listOf(report(single), row)).single()
        assertEquals("", reply.text)
        assertEquals(files, reply.attachments)
        assertTrue(libraryFiles("task-brief", "Chat", report(single).copy(attachments = files), 0) { _, _ -> }.isEmpty())
    }

    @Test
    fun truncatedReportHeadersStayOutOfSessionTitlesAndPreviews() {
        val chat = SessionSummary.from(buildJsonObject {
            put("id", "example")
            put("title", single)
            put("preview", batch)
        })!!
        assertNull(chat.preview)
        assertEquals("", chat.displayTitle)
    }
}
