package nl.bartvandermeeren.dudan.desktop.live

import java.net.URI
import kotlinx.coroutines.Job

/** The speech producer owns stability and revisions. The router owns intent and permission. */
internal fun interface StableClauseSink {
    fun offer(itemId: String, order: Long, revision: Int, transcript: String, clause: String, sensitive: Boolean)
}

/** A decision can withdraw authority early. It can never create authority early. */
internal object StableClausePolicy {
    enum class Effect { Wait, Withdraw, Redirect, Start }

    fun stillPresent(transcript: String, prefix: String): Boolean =
        prefix.isNotBlank() && transcript.startsWith(prefix, true) &&
            (transcript.length == prefix.length || !transcript[prefix.length].isLetterOrDigit())

    fun effect(decision: DecisionOutput, acting: Boolean): Effect {
        if (!decision.forMe || decision.route != LiveRoute.ScreenAction) return Effect.Wait
        return when (decision.intent) {
            ConversationIntent.Cancel, ConversationIntent.Retarget -> Effect.Withdraw
            ConversationIntent.Correct, ConversationIntent.Replace -> if (acting) Effect.Redirect else Effect.Start
            ConversationIntent.Start -> if (acting) Effect.Wait else Effect.Start
            else -> Effect.Wait
        }
    }

    /** The model cannot choose arbitrary input. Only one independently safe step may run. */
    fun allows(action: LocalActionResult.Commands): Boolean = when (action.commands.singleOrNull()) {
        is LiveCommand.FocusWindow, is LiveCommand.Scroll, is LiveCommand.ArrangeWindow -> true
        else -> false
    }

    fun allowsOrigin(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
            uri.rawPath in setOf("", "/") && uri.rawQuery == null && uri.rawFragment == null && uri.port == -1
    }.getOrDefault(false)
}

/** At most one speculative model call. A final never waits for a decision on its prefix. */
internal class ProvisionalRoute {
    private var order = 0L
    private var words = ""
    private var job: Job? = null

    fun offer(number: Long, clause: String, launch: () -> Job) {
        if (number < order || (number == order && clause == words)) return
        job?.cancel()
        order = number
        words = clause
        job = launch()
    }

    fun reconcile(number: Long, transcript: String) {
        if (number == order && !StableClausePolicy.stillPresent(transcript, words)) discard(number)
    }

    fun discard(number: Long? = null) {
        if (number != null && order != number) return
        job?.cancel()
        job = null
        order = 0L
        words = ""
    }
}
