package nl.bartvandermeeren.dudan.chat

import nl.bartvandermeeren.dudan.data.ApprovalRequest
import nl.bartvandermeeren.dudan.data.FileRef
import nl.bartvandermeeren.dudan.data.LinkedChat
import nl.bartvandermeeren.dudan.data.MessageQuote
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.openui.CardChoices
import nl.bartvandermeeren.dudan.openui.CardReply
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.openui.SavedCards

/** [Background] is a result a subagent delivered after the agent's turn ended; see [BackgroundResult]. */
enum class Role { User, Assistant, Background }

enum class MessageState { Streaming, Done, Failed, Cancelled }

enum class StepKind { Tool, Commentary, Subagent }

data class Step(
    val kind: StepKind,
    val title: String,
    val detail: String? = null,
    val result: String? = null,
    val running: Boolean = false,
    val failed: Boolean = false,
    val durationSec: Double? = null,
    val callId: String? = null,
)

/** An image in a message; [source] is a data: URL or a content:// URI. */
data class ImageRef(val source: String)

/**
 * Marks an answer as a scheduled task's result, which arrives without a question. [title] names the task (its name,
 * else its id), [atMs] when Clark delivered it.
 */
data class ScheduledLabel(val title: String?, val atMs: Long?, val jobId: String? = null, val deliveryId: String? = null)

/** A steering message accepted into a reply, with any uploaded files that came with it. */
data class SteeredInput(val text: String, val files: List<FileRef> = emptyList())

/** What tapping Send does while a reply is already running. */
enum class BusySendMode { Steer, Queue }

data class UiMessage(
    val id: String,
    val role: Role,
    val text: String = "",
    val images: List<ImageRef> = emptyList(),
    /** Files the user attached; they are on the Hermes host, see data/AttachmentNotes. */
    val files: List<FileRef> = emptyList(),
    /** Files the agent returned with this answer; see data/OutboundAttachment. */
    val attachments: List<OutboundAttachment> = emptyList(),
    val steps: List<Step> = emptyList(),
    val reasoning: String = "",
    val state: MessageState = MessageState.Done,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val approval: ApprovalRequest? = null,
    val error: String? = null,
    /** True while the stream dropped and the app is polling Hermes for the run result. */
    val reconnecting: Boolean = false,
    /** Stop was requested; waiting for Hermes to confirm the run ended. */
    val stopping: Boolean = false,
    /** Set on [Role.Background] items. */
    val background: BackgroundResult? = null,
    /** Set on a user turn sent by "Review result and finish"; a retry checks again that nobody continued meanwhile. */
    val review: ReviewRequest? = null,
    /** Where a question sent from this app was asked; a retry sends it the same way. */
    val origin: TurnOrigin? = null,
    /** Set on a scheduled task's result. It is no turn's answer: see HistoryMapper. */
    val scheduled: ScheduledLabel? = null,
    /** Steering inputs accepted for this reply, keyed by local input ID. */
    val steeringInputs: Map<String, SteeredInput> = emptyMap(),
    private val waitingSince: Long? = null,
    private val waitedMs: Long = 0,
    /** The raw transcript row, even when [id] keeps the identity of a streamed bubble. */
    val serverId: String? = null,
    val quote: MessageQuote? = null,
    val quoteHidden: Boolean = false,
    val linkedChats: List<LinkedChat> = emptyList(),
    /** A one-use attachment cannot be recovered by pressing Retry on its public label. */
    val hadSecrets: Boolean = false,
) {
    val isStreaming: Boolean get() = state == MessageState.Streaming
    val reviewsBackground: Boolean get() = review != null
    fun withApproval(request: ApprovalRequest?, nowMs: Long): UiMessage {
        if (request != null) return copy(approval = request, waitingSince = waitingSince ?: nowMs)
        val pause = waitingSince?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
        return copy(approval = null, waitingSince = null, waitedMs = waitedMs + pause)
    }

    fun workingTime(nowMs: Long) = startedAtMs?.let { ((waitingSince ?: nowMs) - it - waitedMs).coerceAtLeast(0L) }
    val workedMs: Long? get() = finishedAtMs?.let(::workingTime)
}

/**
 * How a "Review result and finish" turn asked Hermes for its run: the idempotency key and, once sent,
 * the model and whether rich replies were on. A retry asks again with exactly these, since Hermes only
 * matches a repeated key with the same request.
 */
data class ReviewRequest(val key: String, val model: ModelChoice? = null, val richReplies: Boolean? = null)

data class Conversation(
    val sessionId: String,
    val messages: List<UiMessage> = emptyList(),
    /** Created locally; the Hermes session row does not exist until the first message is sent. */
    val isNew: Boolean = false,
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val loadError: String? = null,
    /** "Review and finish" is checking with Hermes before it starts the turn. */
    val reviewing: Boolean = false,
    val reviewError: String? = null,
    /** Messages typed while a turn runs, in order; see [FollowUpQueue]. */
    val followUps: FollowUpQueue = FollowUpQueue(),
    /** The photos in [followUps], by [QueuedImage.id]. */
    val queuedImages: Map<String, PreparedImage> = emptyMap(),
    /** Why the last steer didn't reach the running turn; the item stays queued. */
    val followUpError: FollowUpNotice? = null,
    val checkingQueue: Boolean = false,
    /** The run this chat's turn is in, once the server named it; only that run takes steers. */
    val activeRunId: String? = null,
    /** What the user ticked in this chat's cards, by card id; null until it is read from this device. */
    val cardChoices: Map<String, CardChoices>? = null,
) {
    /** The cards and documents the agent put in this chat, each in its latest version with the user's choices. */
    fun savedCards(): Map<String, SavedCard> = SavedCards.resolve(
        messages.filter { it.role == Role.Assistant }.map { CardReply(it.id, it.text, it.isStreaming) },
        cardChoices.orEmpty(),
    )

    /** The user's message right after the answer that brought in [card]; a form in it may have sent that. */
    fun replyTo(card: SavedCard): String? =
        messages.getOrNull(messages.indexOfFirst { it.id == card.messageId } + 1)?.takeIf { it.role == Role.User }?.text

    val isBusy: Boolean get() = messages.lastOrNull()?.isStreaming == true
    val showGreeting: Boolean get() = messages.isEmpty() && !loading && loadError == null

    /**
     * Background results came in after the agent's last turn and it hasn't looked at them. Only the
     * user continues from here: arriving results never start a turn by themselves. An early failure
     * notice alone doesn't count, because the rest of its batch is still running.
     */
    val awaitingReview: Boolean get() = reviewId != null

    /** The result that offers "Review result and finish": the latest of [latestResults], while [awaitingReview]. */
    val reviewId: String?
        get() {
            val results = latestResults(messages)
            return if (results.any { it.background?.interim == false }) results.last().id else null
        }

    /**
     * The answer that offers Retry: the last question's answer, when it failed or was stopped and nothing but
     * scheduled task results came in after it. Those answer no question, so they don't take Retry away.
     */
    val retryId: String?
        get() {
            val question = messages.indexOfLast { it.role == Role.User }
            if (question < 0) return null
            if (messages[question].quoteHidden || messages[question].hadSecrets) return null
            val answer = messages.subList(question + 1, messages.size).dropLastWhile { it.scheduled != null }.lastOrNull() ?: return null
            val retryable = answer.role == Role.Assistant && (answer.state == MessageState.Failed || answer.state == MessageState.Cancelled)
            return if (retryable) answer.id else null
        }

    companion object {
        /**
         * The background results that came in after the agent's last turn, oldest first. Scheduled task results
         * among or after them answer no question and start no turn, so they leave them waiting for review.
         */
        fun latestResults(messages: List<UiMessage>): List<UiMessage> =
            messages.filter { it.scheduled == null }.takeLastWhile { it.role == Role.Background }
    }
}

data class SessionsState(
    val items: List<SessionSummary> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val loadedOnce: Boolean = false,
    val messageReferences: Boolean = false,
    val secretAttachments: Boolean = false,
)
