package nl.bartvandermeeren.dudan.data

/**
 * Push for finished replies, built so the push provider learns nothing: a push only carries an opaque
 * wake id. The app then asks its own server, with its own key, what the wake is about
 * ([HermesApi.pushWake]) and builds the notification from that answer. Chat text, titles, session ids,
 * names and keys never travel through the provider.
 *
 * Wire contract (see docs/mobile-relay.md):
 * - push data: `{"v":"1","w":"<wake id, 16-128 chars [A-Za-z0-9_-]>"}`; anything else is ignored.
 * - `POST /v1/push/devices` `{"token","platform":"android","instance"}` -> `{"device_id"}`
 * - `DELETE /v1/push/devices/{device_id}`
 * - `GET /v1/push/wakes/{wake_id}` -> `{"kind":"reply"|"heartbeat","session_id","run_id"?}`, 404 once expired.
 */
data class PushWake(val id: String) {
    companion object {
        private val ID = Regex("^[A-Za-z0-9_-]{16,128}$")

        /** The wake in a push's data, or null for anything that isn't exactly a version 1 wake. */
        fun parse(data: Map<String, String>): PushWake? {
            if (data.size != 2 || data["v"] != "1") return null
            val id = data["w"] ?: return null
            return if (ID.matches(id)) PushWake(id) else null
        }
    }
}

/** What a wake points at, fetched with the app's own credentials. */
data class WakeTarget(val kind: Kind, val sessionId: String, val runId: String?, val resultId: String? = null) {
    enum class Kind { Reply, Heartbeat }
}

/**
 * Wake ids already handled, newest last. A provider may deliver a push twice, or the app may have
 * shown the reply already; each wake notifies at most once. The app persists [snapshot].
 */
class WakeDeduper(seen: List<String> = emptyList(), private val capacity: Int = 200) {
    private val order = ArrayDeque(seen.takeLast(capacity))
    private val set = order.toHashSet()

    /** True the first time [id] is seen. */
    @Synchronized
    fun firstSeen(id: String): Boolean {
        if (!set.add(id)) return false
        order.addLast(id)
        while (order.size > capacity) set.remove(order.removeFirst())
        return true
    }

    @Synchronized
    fun snapshot(): List<String> = order.toList()
}

/** Where push tokens come from. Without a configured provider the app uses [None] and simply has no push. */
interface PushTransport {
    /** The provider's current token, or null when push isn't available on this build or device. */
    suspend fun token(): String?

    /** Drops the token at the provider, so pushes to it stop. */
    suspend fun revoke()

    object None : PushTransport {
        override suspend fun token(): String? = null
        override suspend fun revoke() {}
    }
}

/** The server side of registration; [HermesApi] implements it. */
interface PushDevices {
    /** Registers [token]; returns the device id, or null when the server has no push endpoint. */
    suspend fun registerPushDevice(token: String, instance: String): String?
    suspend fun unregisterPushDevice(deviceId: String)
}

/** What the app remembers about its registration, per server and account. */
data class PushRegistrationState(
    /** Which server and key this registration belongs to; a hash, never the key itself. */
    val account: String,
    val deviceId: String?,
    /** A hash of the token registered, to notice a refreshed token. */
    val tokenHash: String?,
    /** The server answered that it has no push endpoint; don't ask again for this account. */
    val unsupported: Boolean = false,
)

/**
 * Keeps exactly one device registration for the current account. Runs on app start, on a token
 * refresh, after a server or key change, and when notifications get turned off.
 */
class PushRegistrar(
    private val transport: PushTransport,
    private val hash: (String) -> String,
) {
    /**
     * Brings the registration in line with [account] on [devices]. [enabled] is false when the user
     * turned notifications off or Android denied the permission: then any registration is removed.
     * [previous] is the state saved last time, with [previousDevices] the server it belongs to, so a
     * server switch removes the old registration first.
     */
    suspend fun sync(
        previous: PushRegistrationState?,
        previousDevices: PushDevices?,
        account: String,
        devices: PushDevices,
        instance: String,
        enabled: Boolean,
    ): PushRegistrationState {
        var state = previous
        if (state != null && state.account != account) {
            state.deviceId?.let { id ->
                runCatching { previousDevices?.unregisterPushDevice(id) }
                transport.revoke()
            }
            state = null
        }
        val current = state ?: PushRegistrationState(account, null, null)
        if (!enabled) {
            current.deviceId?.let {
                try { devices.unregisterPushDevice(it) } finally { transport.revoke() }
            }
            return current.copy(deviceId = null, tokenHash = null)
        }
        if (current.unsupported) return current
        val token = transport.token() ?: run {
            current.deviceId?.let { devices.unregisterPushDevice(it) }
            return current.copy(deviceId = null, tokenHash = null)
        }
        val tokenHash = hash(token)
        if (current.deviceId != null && current.tokenHash == tokenHash) return current
        // A refreshed token replaces the old device row rather than adding a second one.
        val deviceId = devices.registerPushDevice(token, instance)
            ?: return current.copy(deviceId = null, tokenHash = null, unsupported = true)
        current.deviceId?.takeIf { it != deviceId }?.let { devices.unregisterPushDevice(it) }
        return current.copy(deviceId = deviceId, tokenHash = tokenHash)
    }
}
