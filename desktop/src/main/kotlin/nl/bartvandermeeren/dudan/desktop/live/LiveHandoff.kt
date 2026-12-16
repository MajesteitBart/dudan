package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import nl.bartvandermeeren.dudan.chat.ChatEngine

/** The id is also the normal Booper chat id. The title intentionally excludes any supplied context. */
data class LiveAssignment(val id: String, val title: String)

/** One confirmed clause and, optionally, a fact the user permitted Clark to see. Never pass session history. */
data class LiveAssignmentRequest(
    val requestId: String,
    val brief: String,
    val followUp: Boolean = false,
    val assignmentId: String? = null,
    val context: String? = null,
)

enum class LiveStatus { Queued, Accepted, Uncertain, Ambiguous, Unavailable }
data class LiveReceipt(val status: LiveStatus, val assignmentId: String? = null)

interface LiveHandoff {
    fun assignments(): List<LiveAssignment>

    /**
     * Nonblocking. Reuse the same requestId for the same decision. Only the original submission
     * receives a callback, on the chat dispatcher. Accepted means Booper supplied a run id.
     */
    fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit = {}): LiveReceipt
}

/** Owns routing independently of the visible app, chat, draft and currently running desktop command. */
internal class LiveHandoffBinding(
    private val engine: ChatEngine,
    private val scope: CoroutineScope,
    private val currentAccount: () -> String?,
) : LiveHandoff {
    private class Target(val account: String, title: String) {
        val thread = ChatEngine.LiveThread()
        val assignment = LiveAssignment(thread.id, title)
        var tail: Job? = null
        var uncertain = false
    }

    private val targets = linkedMapOf<String, Target>()
    private val receipts = mutableMapOf<String, LiveReceipt>()

    @Synchronized
    override fun assignments(): List<LiveAssignment> {
        val account = currentAccount() ?: return emptyList()
        return targets.values.filter { it.account == account }.map { it.assignment }
    }

    @Synchronized
    fun reset() {
        targets.clear()
        // A delayed duplicate decision must not turn into a new assignment on another account.
        // Keep only the opaque request IDs, without old thread IDs, titles or delivery details.
        receipts.replaceAll { _, _ -> LiveReceipt(LiveStatus.Unavailable) }
    }

    @Synchronized
    fun forget(id: String) {
        targets.remove(id)
    }

    @Synchronized
    private fun current(target: Target): Boolean =
        targets[target.thread.id] === target && !target.uncertain && target.account == currentAccount()

    @Synchronized
    override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt {
        val refused = LiveReceipt(LiveStatus.Unavailable)
        val account = currentAccount() ?: return refused
        if (!scope.isActive || request.requestId.isBlank() || request.brief.isBlank() ||
            request.brief.length > 4096 || request.context.orEmpty().length > 2048) return refused
        receipts[request.requestId]?.let { receipt ->
            return receipt.takeIf { targets[it.assignmentId]?.account == account } ?: refused
        }
        val target = when {
            !request.followUp -> {
                if (request.assignmentId != null) return refused
                Target(account, request.brief.trim().lineSequence().first().take(96)).also { targets[it.thread.id] = it }
            }
            request.assignmentId != null -> targets[request.assignmentId] ?: return refused
            targets.size > 1 -> return LiveReceipt(LiveStatus.Ambiguous)
            else -> targets.values.singleOrNull() ?: return refused
        }
        if (!current(target)) return refused
        val id = target.thread.id
        val queued = LiveReceipt(LiveStatus.Queued, id)
        receipts[request.requestId] = queued
        val previous = target.tail
        target.tail = scope.launch {
            yield() // Even an immediate dispatcher must return the local id before starting I/O.
            previous?.join()
            val text = listOfNotNull(request.brief.trim(), request.context?.trim()?.takeIf { it.isNotEmpty() })
                .joinToString("\n\n")
            val delivery = if (!current(target)) ChatEngine.LiveDelivery.Unavailable else {
                engine.handoffLive(target.thread, !request.followUp, account, request.requestId, text) { current(target) }
            }
            val status = when (delivery) {
                ChatEngine.LiveDelivery.Accepted -> LiveStatus.Accepted
                ChatEngine.LiveDelivery.Uncertain -> LiveStatus.Uncertain
                ChatEngine.LiveDelivery.Unavailable -> LiveStatus.Unavailable
            }
            val receipt = LiveReceipt(status, id)
            synchronized(this@LiveHandoffBinding) {
                if (receipts[request.requestId] == queued) receipts[request.requestId] = receipt
                if (status == LiveStatus.Uncertain) target.uncertain = true
                if (!request.followUp && status == LiveStatus.Unavailable) targets.remove(id)
            }
            onReceipt(receipt)
        }
        return queued
    }
}
