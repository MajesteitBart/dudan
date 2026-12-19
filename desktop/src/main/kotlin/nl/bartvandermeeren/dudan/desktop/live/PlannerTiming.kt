package nl.bartvandermeeren.dudan.desktop.live

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener

/** One row per transport attempt. Milestones share the original queue entry time across
 * fallback and compaction. A missing milestone is -1, distinct from a sub-ms result. */
internal class PlannerTiming(
    private val trace: TraceSpan,
    private val queuedAt: Long,
    private val queueMs: Long,
) : EventListener() {
    private fun elapsed() = (System.nanoTime() - queuedAt) / 1_000_000L
    private val attemptStartMs = elapsed()
    var callId = -1L
    private var connectStartNs = 0L
    private var connectMs = -1L
    private var reused = -1
    private var sentMs = -1L
    private var ttftMs = -1L
    private var firstCommandMs = -1L
    private var inputTokens = -1L
    private var cachedTokens = -1L
    private var outputTokens = -1L

    fun beginHandshake() {
        connectStartNs = System.nanoTime()
        reused = 0
    }

    fun endHandshake() {
        connectMs = (System.nanoTime() - connectStartNs) / 1_000_000L
    }

    fun reuseWebSocket() {
        reused = 1
        connectMs = 0L
    }

    // SSE is a synchronous OkHttp call. Headers arrive after server processing and
    // therefore cannot tell us how long it took to acquire the connection.
    override fun callStart(call: Call) {
        connectStartNs = System.nanoTime()
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        reused = 0
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        if (reused < 0) reused = 1
        endHandshake()
    }

    override fun callFailed(call: Call, ioe: IOException) {
        if (connectMs < 0) endHandshake()
    }

    override fun requestBodyEnd(call: Call, byteCount: Long) = sent()

    fun sent() {
        sentMs = elapsed()
    }

    fun observe(event: PlannerEvent) {
        when (event) {
            is PlannerEvent.FirstToken -> if (ttftMs < 0) ttftMs = elapsed()
            is PlannerEvent.Command -> if (firstCommandMs < 0) firstCommandMs = elapsed()
            is PlannerEvent.Complete -> {
                inputTokens = event.inputTokens ?: -1
                cachedTokens = event.cachedInputTokens ?: -1
                outputTokens = event.outputTokens ?: -1
            }
        }
    }

    fun finish() {
        trace.event("planner.timing", "callId" to callId, "queueMs" to queueMs,
            "attemptStartMs" to attemptStartMs, "connectMs" to connectMs, "socketReused" to reused,
            "sentMs" to sentMs, "ttftMs" to ttftMs, "firstCommandMs" to firstCommandMs,
            "totalMs" to elapsed(), "inputTokens" to inputTokens, "cachedTokens" to cachedTokens,
            "outputTokens" to outputTokens)
    }
}
