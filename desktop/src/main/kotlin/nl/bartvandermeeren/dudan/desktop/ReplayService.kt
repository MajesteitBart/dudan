package nl.bartvandermeeren.dudan.desktop

/** Frozen intervals stay private until an explicitly sent turn grants access. */
internal interface ReplayService {
    val enabled: Boolean
    suspend fun freeze(seconds: Int): ReplayPin
    suspend fun release(id: String)
    suspend fun releaseAll()
    fun hasPins(): Boolean
    fun hasSharedPins(): Boolean
    fun hasPin(id: String): Boolean
    fun share(id: String): Boolean
}
