package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.placementAccount

/** Capture before listening. Submit only the approved text, once, after releasing local input. */
fun interface LiveHandoff {
    /** True means the server returned a run id. A missing receipt is unsafe to retry as a new request. */
    suspend fun submit(summary: String): Boolean
}

internal class LiveHandoffBinding(
    private val engine: ChatEngine,
    private val chatContext: CoroutineContext,
    private val current: () -> Target?,
) {
    // Keep only the account fingerprint. The generation also invalidates a switch away and back.
    internal data class Target(val account: String, val sessionId: String) {
        companion object {
            fun from(settings: AppSettings, account: String?, id: String, chat: Conversation): Target? {
                if (!settings.isConfigured || settings.harness != Harness.Booper || account == null ||
                    account != settings.server.placementAccount() || id.isBlank() || chat.sessionId != id ||
                    chat.isNew || !chat.loaded || chat.loading || chat.loadError != null) return null
                return Target(account, id)
            }
        }
    }

    private val generation = AtomicLong()

    fun invalidate() {
        generation.incrementAndGet()
    }

    fun bind(): LiveHandoff? {
        val start = generation.get()
        val target = current() ?: return null
        val used = AtomicBoolean()
        return LiveHandoff { summary ->
            if (!used.compareAndSet(false, true) || summary.isBlank()) return@LiveHandoff false
            withContext(chatContext) {
                engine.handoffLive(target.sessionId, summary) {
                    isActive && generation.get() == start && current() == target
                }
            }
        }
    }
}
