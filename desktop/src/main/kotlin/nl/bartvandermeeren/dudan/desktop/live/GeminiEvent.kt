package nl.bartvandermeeren.dudan.desktop.live

/**
 * GeminiLiveClient(apiKey: String, onEvent: (GeminiEvent) -> Unit) : AutoCloseable
 * start(), sendFrame(jpeg: ByteArray), sendContext(text: String), sendText(text: String),
 * close() all return Unit. Wait for Ready before sending. Send current task state including
 * revision on every Ready. A fresh client starts with no history. Error is terminal.
 * User and Reply are transcript fragments for display only. Directive contains steer args.
 */
sealed interface GeminiEvent {
    data class User(val text: String) : GeminiEvent
    data class Reply(val text: String) : GeminiEvent
    data class Directive(val json: String) : GeminiEvent
    /** Local preview request only. No image goes into the tool response. */
    data class Recall(val secondsAgo: Int) : GeminiEvent
    data class Usage(val inputTokens: Long, val outputTokens: Long) : GeminiEvent
    data class Ready(val resumed: Boolean = false) : GeminiEvent
    data class Error(val message: String, val idle: Boolean = false) : GeminiEvent
}
