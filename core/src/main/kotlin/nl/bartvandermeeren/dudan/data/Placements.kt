package nl.bartvandermeeren.dudan.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/** Only placement data crosses the relay. Null placement is an explicit reopen, never inferred from absence. */
@Serializable
data class Placement(val wakeAt: Long? = null, val messageCount: Int? = null) {
    fun live(now: Long) = takeIf { wakeAt == null || wakeAt > now }
}

@Serializable
data class PlacementRow(val version: Long, val value: Placement? = null)

@Serializable
data class PlacementRequest(
    val seed: Map<String, Placement>? = null,
    val changes: Map<String, PlacementRow> = emptyMap(),
)

@Serializable
data class PlacementSnapshot(val ready: Boolean, val rows: Map<String, PlacementRow>)

@Serializable
data class PlacementJournal(
    val initialized: Boolean = false,
    val versions: Map<String, Long> = emptyMap(),
    val pending: Map<String, PlacementRow> = emptyMap(),
    // Replay the exact outstanding batch after a lost response, even if a newer tap
    // has since replaced the pending value. The relay rejects duplicate versions.
    val sending: Map<String, PlacementRow> = emptyMap(),
) {
    fun edit(id: String, value: Placement?) =
        copy(pending = pending + (id to PlacementRow(versions[id] ?: 0L, value)))

    fun prepare() = if (sending.isEmpty() && pending.isNotEmpty()) copy(sending = pending) else this

    fun request(seed: Map<String, Placement>? = null) =
        PlacementRequest(seed?.takeUnless { initialized }, sending.ifEmpty { pending })

    // Called against the latest local state in the same transaction as the placement changes.
    // A later tap during the exchange stays queued. A stale offline write loses to a newer
    // remote revision for that chat only. Missing rows never clear local data.
    fun merge(sent: PlacementRequest, snapshot: PlacementSnapshot, apply: (String, Placement?) -> Unit): PlacementJournal {
        if (!snapshot.ready) return this
        val next = pending.toMutableMap()
        val known = versions.toMutableMap()
        for ((id, row) in snapshot.rows) {
            if (row.version < (versions[id] ?: 0L)) continue
            known[id] = row.version
            val local = pending[id]
            if (local != null && local != sent.changes[id]) {
                next[id] = local.copy(version = row.version)
            } else {
                next.remove(id)
                apply(id, row.value)
            }
        }
        return PlacementJournal(true, known, next)
    }
}

fun HermesApi.ServerConfig.placementAccount(): String = MessageDigest.getInstance("SHA-256")
    .digest((baseUrl + "\n" + apiKey).toByteArray()).joinToString("") { "%02x".format(it) }

/** One serial exchange per account. Edits and foreground refreshes also wake the retry loop. */
class PlacementSync {
    private val signals = Channel<Unit>(Channel.CONFLATED)
    fun refresh() { signals.trySend(Unit) }

    suspend fun run(visible: () -> Boolean, exchange: suspend () -> Unit) {
        var forced = true
        while (true) {
            if (forced || visible()) {
                try {
                    exchange()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Offline, locked storage or an older relay. Keep the durable outbox intact.
                }
            }
            forced = withTimeoutOrNull(30_000) { signals.receive() } != null
        }
    }
}
