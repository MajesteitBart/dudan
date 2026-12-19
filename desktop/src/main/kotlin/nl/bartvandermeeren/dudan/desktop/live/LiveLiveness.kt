package nl.bartvandermeeren.dudan.desktop.live

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

/** Give each attempt its own job. A cancelled attempt can restart, a cancelled owner cannot. */
internal suspend fun superviseLiveLoop(
    trace: LiveTrace?,
    name: String,
    clock: TimeSource = TimeSource.Monotonic,
    loop: suspend CoroutineScope.() -> Unit,
) {
    val initialDelay = 300.milliseconds
    var backoff = initialDelay
    while (currentCoroutineContext().isActive) {
        val started = clock.markNow()
        val cause = try {
            coroutineScope(loop)
            "returned"
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            e.javaClass.simpleName
        }
        if (started.elapsedNow() >= 5.seconds) backoff = initialDelay
        delay(backoff)
        trace?.span()?.event("$name.restart", "cause" to cause, "backoffMs" to backoff.inWholeMilliseconds)
        backoff = (backoff * 2).coerceAtMost(5.seconds)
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
