package nl.bartvandermeeren.dudan.ui

/** Where a document's edge comes to rest when it is let go. */
sealed interface DocumentRest {
    data object Closed : DocumentRest
    data object Full : DocumentRest

    /** Beside the chat, which gets [chatShare] of the room they have together. */
    data class Beside(val chatShare: Float) : DocumentRest
}

/** How wide the list, the chat and an open document are beside each other, in dp. */
object PaneSizes {
    const val LIST_MIN = 264f
    const val LIST_MAX = 420f
    const val CHAT_MIN = 300f
    const val DOCUMENT_MIN = 300f

    /** The chat's part beside a document, until the user moves the edge. */
    const val CHAT_SHARE = .476f

    /** How far a flick carries an edge on, in seconds at the speed it had. */
    private const val FLICK = .15f

    /** The most the list can take in a window of [room] while the chat stays readable. */
    fun listMax(room: Float) = (room - CHAT_MIN).coerceIn(LIST_MIN, LIST_MAX)

    /** The list's width in a window of [room]: what the user [chose], or [usual]. */
    fun list(room: Float, chose: Float?, usual: Float) = (chose ?: usual).coerceIn(LIST_MIN, listMax(room))

    /** A document's width beside the chat in [room]. Where both minimums don't fit, they get half each. */
    fun document(room: Float, chatShare: Float) =
        (room * (1f - chatShare)).coerceIn(minOf(DOCUMENT_MIN, room / 2), maxOf(room - CHAT_MIN, room / 2))

    /** The width the list keeps after a drag to [width] in [room], or null when it was dragged shut. */
    fun releaseList(room: Float, width: Float, speed: Float): Float? =
        if (width + speed * FLICK < LIST_MIN / 2) null else width.coerceIn(LIST_MIN, listMax(room))

    /** Where a document goes after a drag to [width] in [room]. */
    fun releaseDocument(room: Float, width: Float, speed: Float): DocumentRest {
        val end = width + speed * FLICK
        return when {
            end < DOCUMENT_MIN / 2 -> DocumentRest.Closed
            room - end < CHAT_MIN / 2 -> DocumentRest.Full
            else -> DocumentRest.Beside(1f - document(room, 1f - width / room) / room)
        }
    }
}
