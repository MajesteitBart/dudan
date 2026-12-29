package nl.bartvandermeeren.dudan.chat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import nl.bartvandermeeren.dudan.data.AttachmentNotes
import nl.bartvandermeeren.dudan.data.HermesJson
import nl.bartvandermeeren.dudan.data.HermesMessage
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.data.WorkerReports
import nl.bartvandermeeren.dudan.data.contentImages
import nl.bartvandermeeren.dudan.data.contentText
import nl.bartvandermeeren.dudan.data.scheduledName

/**
 * Turns a Hermes transcript into chat bubbles. Tool calls and the text a model writes beside them
 * collapse into the steps of the next answer, the way Gemini folds its work under one reply.
 * A scheduled task's result is an answer of its own: it can land in the middle of a turn, and that
 * turn's work stays with the turn's answer. Work that never got an answer, such as a stopped turn's,
 * stays where it started, before any results that came in after it.
 */
object HistoryMapper {
    fun map(messages: List<HermesMessage>): List<UiMessage> {
        val out = mutableListOf<UiMessage>()
        val steps = mutableListOf<Step>()
        val reasoning = StringBuilder()
        // Files the agent returned wait for the next reply, like the steps.
        val files = mutableListOf<OutboundAttachment>()
        var turnStartedAt: Long? = null
        var answeringWorker = false
        // Where the waiting work goes in [out], and the row it started on, which names it, so rows added later
        // don't move it or change its id.
        var workAt: Int? = null
        var workRow: String? = null

        fun clearWork() {
            steps.clear()
            reasoning.setLength(0)
            files.clear()
            workAt = null
            workRow = null
        }

        fun flushWork(index: Int, finishedAt: Long?) {
            if (steps.isEmpty() && reasoning.isEmpty() && files.isEmpty()) return
            val work = UiMessage(
                id = "h_work_${workRow ?: index}",
                role = Role.Assistant,
                attachments = files.toList(),
                steps = steps.toList(),
                reasoning = reasoning.toString(),
                startedAtMs = turnStartedAt,
                finishedAtMs = finishedAt,
            )
            out.add(workAt ?: out.size, work)
            clearWork()
        }

        // Compression can leave two copies of one delivery; show it once.
        val delivered = mutableSetOf<String>()
        // Clark can list an answer's files on more than one of its rows, the one that called attach_file
        // among them; each file shows once.
        val shownFiles = mutableSetOf<Triple<String, String, Int>>()

        messages.forEachIndexed { index, message ->
            val timestampMs = message.timestamp?.let { (it * 1000).toLong() }
            if (WorkerReports.isReport(message)) {
                flushWork(index, timestampMs)
                answeringWorker = true
                turnStartedAt = timestampMs
                return@forEachIndexed
            }
            if (message.displayKind == "hidden") return@forEachIndexed
            if (message.role == "user") answeringWorker = false
            // A background result is stored as a user row for the model's sake; nobody typed it.
            if (BackgroundWork.isDelivery(message)) {
                flushWork(index, timestampMs)
                val result = BackgroundWork.parse(message)
                if (delivered.add(result.key)) {
                    out += UiMessage(
                        id = message.id?.let { "h_$it" } ?: "h_$index",
                        role = Role.Background,
                        serverId = message.id,
                        linkedChats = message.linkedChats,
                        text = result.summary,
                        finishedAtMs = timestampMs,
                        background = result,
                    )
                }
                turnStartedAt = timestampMs
                return@forEachIndexed
            }
            // Leaves the turn around it as it is: its steps, reasoning, files and start.
            if (message.isScheduledResult) {
                val text = message.content.contentText()
                val attachments = message.attachments.filter { shownFiles.add(Triple(it.sessionId, it.inputId, it.index)) }
                if (text.isNotBlank() || attachments.isNotEmpty()) {
                    out += UiMessage(
                        id = message.id?.let { "h_$it" } ?: "h_$index",
                        role = Role.Assistant,
                        serverId = message.id,
                        linkedChats = message.linkedChats,
                        text = text,
                        attachments = attachments,
                        finishedAtMs = timestampMs,
                        scheduled = ScheduledLabel(scheduledName(message.scheduled?.title ?: message.scheduled?.jobId),
                            timestampMs, message.scheduled?.jobId, message.deliveryId),
                    )
                }
                return@forEachIndexed
            }
            when (message.role) {
                "user" -> {
                    flushWork(index, timestampMs)
                    // Attached files travel as notes in the text; show them as files again.
                    val (text, files) = AttachmentNotes.parse(message.content.contentText())
                    val images = message.content.contentImages().map(::ImageRef)
                    if (text.isNotBlank() || images.isNotEmpty() || files.isNotEmpty()) {
                        out += UiMessage(
                            id = message.id?.let { "h_$it" } ?: "h_$index", role = Role.User, text = text, images = images, files = files,
                            serverId = message.id, quote = message.quote, quoteHidden = message.quoteHidden, linkedChats = message.linkedChats,
                        )
                    }
                    turnStartedAt = timestampMs
                }
                "assistant" -> {
                    message.reasoning?.takeIf { it.isNotBlank() }?.let { reasoning.append(it.trim()).append("\n\n") }
                    val content = message.content.contentText()
                    val silent = answeringWorker && message.toolCalls.isEmpty() && content.trim() == "[SILENT]"
                    val text = if (silent) "" else content
                    message.attachments.filterTo(files) { shownFiles.add(Triple(it.sessionId, it.inputId, it.index)) }
                    if (message.toolCalls.isEmpty() && (content.isNotBlank() || files.isNotEmpty())) answeringWorker = false
                    if (silent && files.isEmpty()) {
                        clearWork()
                        return@forEachIndexed
                    }
                    if (message.toolCalls.isNotEmpty()) {
                        if (text.isNotBlank()) steps += Step(StepKind.Commentary, text.trim())
                        message.toolCalls.forEach { call ->
                            steps += Step(StepKind.Tool, call.name, detail = summarizeArguments(call.arguments), callId = call.id)
                        }
                    } else if (text.isNotBlank() || files.isNotEmpty()) {
                        out += UiMessage(
                            id = message.id?.let { "h_$it" } ?: "h_$index",
                            role = Role.Assistant,
                            serverId = message.id,
                            linkedChats = message.linkedChats,
                            text = text,
                            attachments = files.toList(),
                            steps = steps.toList(),
                            reasoning = reasoning.toString().trim(),
                            startedAtMs = turnStartedAt,
                            finishedAtMs = timestampMs,
                        )
                        clearWork()
                    }
                    if (workAt == null && (steps.isNotEmpty() || reasoning.isNotEmpty() || files.isNotEmpty())) {
                        workAt = out.size
                        workRow = message.id ?: index.toString()
                    }
                }
                "tool" -> {
                    val result = message.content.contentText()
                    val stepIndex = steps.indexOfLast { it.callId != null && it.callId == message.toolCallId }
                        .takeIf { it >= 0 } ?: steps.indexOfLast { it.kind == StepKind.Tool && it.result == null }
                    if (stepIndex >= 0) {
                        steps[stepIndex] = steps[stepIndex].copy(result = result.take(500), failed = looksFailed(result))
                    }
                }
            }
        }
        flushWork(messages.size, null)
        return out
    }

    /**
     * Merges a fresh transcript into what a chat shows. The transcript replaces it once it holds the
     * last turn this app ran. That turn is the first question with the same text after the last item
     * the chat already took from the transcript, so turns other clients added later don't hide it.
     * Until the transcript holds it, because the turn never reached Hermes, was stopped, or its reply
     * isn't saved yet, the chat keeps its own turn and only gains the background results and scheduled
     * task results it doesn't show, placed before or after that turn as in the transcript. Background
     * results are matched by delivery, since compression can copy a row under a new id; scheduled
     * results by id. A scheduled result is never the turn's answer.
     */
    fun reconcile(shown: List<UiMessage>, transcript: List<UiMessage>): Reconciled {
        val questionIndex = shown.indexOfLast { it.role == Role.User }
        val question = shown.getOrNull(questionIndex)
        if (question == null || question.id.startsWith("h_")) return Reconciled(keepReplyIds(shown, transcript), caughtUp = true)
        val anchor = shown.subList(0, questionIndex).lastOrNull { it.id.startsWith("h_") }?.id
        val from = anchor?.let { id -> transcript.indexOfFirst { it.id == id } + 1 } ?: 0
        val savedQuestion = (from until transcript.size).firstOrNull {
            transcript[it].matchesQuestion(question)
        }
        val answer = shown.drop(questionIndex + 1).lastOrNull { it.role == Role.Assistant && it.scheduled == null }
        if (savedQuestion != null && holdsTurn(transcript, savedQuestion, answer)) {
            return Reconciled(keepReplyIds(shown, transcript), caughtUp = true)
        }
        val known = shown.mapNotNullTo(mutableSetOf()) { it.background?.key }
        val shownIds = shown.mapTo(HashSet()) { it.id }
        fun results(indices: IntRange) = indices.map { transcript[it] }.filter {
            (it.role == Role.Background && it.background?.key !in known) || (it.scheduled != null && it.id !in shownIds)
        }
        val before = if (savedQuestion != null) results(from until savedQuestion) else emptyList()
        val after = results((savedQuestion?.plus(1) ?: from) until transcript.size)
        // A stopped or unsent turn stays local. Refresh access-sensitive references on the saved rows anyway.
        val saved = transcript.associateBy { it.serverId }
        val updated = shown.mapIndexed { index, item ->
            val row = item.serverId?.let { saved[it] }
            when {
                index == questionIndex && savedQuestion != null && transcript[savedQuestion].quoteHidden ->
                    item.copy(quote = null, quoteHidden = true)
                row != null -> item.copy(quote = row.quote, quoteHidden = row.quoteHidden, linkedChats = row.linkedChats)
                else -> item
            }
        }
        return Reconciled(updated.subList(0, questionIndex) + before + updated.subList(questionIndex, updated.size) + after, caughtUp = false)
    }

    private fun UiMessage.matchesQuestion(local: UiMessage): Boolean =
        role == Role.User && text.trim() == local.text.trim() &&
            (if (quoteHidden) local.quoteHidden || local.quote != null
             else !local.quoteHidden && (quote?.matches(local.quote) ?: (local.quote == null)))

    /** [caughtUp] is true when the transcript held everything the chat showed and replaced it. */
    data class Reconciled(val messages: List<UiMessage>, val caughtUp: Boolean)

    /** Whether the transcript's copy of this app's last turn, asked at [savedQuestion], can replace it. */
    private fun holdsTurn(transcript: List<UiMessage>, savedQuestion: Int, answer: UiMessage?): Boolean {
        // A stopped turn stays as the user left it; Hermes may have saved half a reply.
        if (answer?.state == MessageState.Cancelled) return false
        val savedReply = transcript.drop(savedQuestion + 1).takeWhile { it.role != Role.User }.any {
            it.role == Role.Assistant && it.scheduled == null && (it.text.isNotBlank() || it.attachments.isNotEmpty())
        }
        return savedReply || answer == null || (answer.state == MessageState.Done && answer.text.isBlank() && answer.attachments.isEmpty())
    }

    /**
     * Replies this app streamed keep their ids on the saved copies, so a reply being read aloud keeps
     * its stop button and a file being saved keeps its row. Each question is matched to its saved copy
     * in order (by id when it has one, else the next question with the same text), and a reply only
     * within its own question's turn: by its text, or by its files when it has no text. A scheduled
     * task's result is never that reply.
     */
    private fun keepReplyIds(shown: List<UiMessage>, transcript: List<UiMessage>): List<UiMessage> {
        val ids = mutableMapOf<Int, String>()
        var next = 0
        var turn = -1
        shown.forEach { message ->
            if (message.role == Role.User) {
                turn = if (message.id.startsWith("h_")) transcript.indexOfFirst { it.id == message.id }
                else (next until transcript.size).firstOrNull { transcript[it].matchesQuestion(message) } ?: -1
                if (turn >= 0) next = turn + 1
                return@forEach
            }
            if (message.role != Role.Assistant || message.id.startsWith("h_") || turn < 0) return@forEach
            if (message.text.isBlank() && message.attachments.isEmpty()) return@forEach
            val end = (turn + 1 until transcript.size).firstOrNull { transcript[it].role == Role.User } ?: transcript.size
            // A reply with only files is matched by them, on the saved reply or on the work that holds them.
            val files = message.attachments.mapTo(HashSet()) { Triple(it.sessionId, it.inputId, it.index) }
            val reply = (turn + 1 until end).lastOrNull { i ->
                val saved = transcript[i]
                saved.role == Role.Assistant && saved.scheduled == null && if (message.text.isNotBlank()) saved.text.trim() == message.text.trim()
                else saved.attachments.any { Triple(it.sessionId, it.inputId, it.index) in files }
            }
            if (reply != null) ids[reply] = message.id
        }
        return if (ids.isEmpty()) transcript else transcript.mapIndexed { index, message -> ids[index]?.let { id ->
            val original = shown.firstOrNull { it.id == id }
            message.copy(id = id, steeringInputs = original?.steeringInputs.orEmpty())
        } ?: message }
    }

    /** One-line summary of tool arguments: the command, query, URL or path when there is one. */
    fun summarizeArguments(arguments: String?): String? {
        if (arguments.isNullOrBlank()) return null
        val obj = runCatching { HermesJson.parseToJsonElement(arguments) }.getOrNull() as? JsonObject
            ?: return arguments.take(200)
        val preferred = listOf("command", "query", "url", "path", "file_path", "goal", "task", "prompt", "text", "name")
        val value = preferred.firstNotNullOfOrNull { key -> (obj[key] as? JsonPrimitive)?.contentOrNull }
            ?: obj.values.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
        return value?.take(200)
    }

    private fun looksFailed(result: String): Boolean {
        val head = result.take(200).lowercase()
        return head.startsWith("{\"error\"") || head.startsWith("error:") || head.startsWith("blocked:")
    }
}
