package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

/** Give each attempt its own job. A cancelled attempt can restart, a cancelled owner cannot. */
internal suspend fun superviseLiveLoop(
    trace: LiveTrace?,
    name: String,
    loop: suspend CoroutineScope.() -> Unit,
) {
    while (currentCoroutineContext().isActive) {
        val cause = try {
            coroutineScope(loop)
            "returned"
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            e.javaClass.simpleName
        }
        delay(300)
        trace?.span()?.event("$name.restart", "cause" to cause)
    }
}

/** The ticker never calls the helper or reads the controller's mutable collections.
 * A growing watchdogAgeMs distinguishes a blocked controller from a busy one. */
internal class SessionPulse(private val trace: LiveTrace) {
    private data class Check(
        val at: Long, val helperMs: Long?, val unlocked: Boolean?, val acting: Boolean?, val unfinished: Int?,
    )

    @Volatile private var last = Check(System.nanoTime(), null, null, null, null)

    fun checked(started: Long, unlocked: Boolean?, acting: Boolean, unfinished: Int) {
        val now = System.nanoTime()
        last = Check(now, (now - started) / 1_000_000, unlocked, acting, unfinished)
    }

    suspend fun run(state: StateFlow<ConversationState>) = superviseLiveLoop(trace, "session.pulse") {
        while (isActive) {
            val check = last
            val session = state.value
            trace.span()?.event(
                "session.pulse", "watchdogAgeMs" to (System.nanoTime() - check.at) / 1_000_000,
                "helperMs" to check.helperMs, "unlocked" to check.unlocked, "acting" to check.acting,
                "unfinished" to check.unfinished, "connected" to session.connected, "paused" to session.paused,
            )
            delay(1_000)
        }
    }
}
