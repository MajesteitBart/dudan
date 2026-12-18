package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** The RPC acknowledges the queue. Only a separate composition event confirms a mark.
 * Register before writing the RPC because the reader can see these in either order. */
internal class AnnotationFrames {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Long?>>()

    fun receive(event: JsonObject) {
        val id = event["annotation_id"]?.jsonPrimitive?.contentOrNull ?: return
        val elapsed = event["render_ms"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0L }
        pending[id]?.complete(elapsed)
    }

    suspend fun present(helper: LiveHelper, mark: LiveOverlayAnnotation): Long {
        val frame = CompletableDeferred<Long?>()
        check(pending.putIfAbsent(mark.id, frame) == null)
        var visible = false
        try {
            val elapsed = withTimeoutOrNull(500L) {
                helper.overlayAnnotations(listOf(mark), "upsert")
                frame.await()
            } ?: throw MissingAnnotationTarget()
            visible = true
            LiveTrace.current()?.event("annotation.visible", "renderMs" to elapsed, "id" to mark.id)
            return elapsed
        } finally {
            pending.remove(mark.id, frame)
            // A covered or slow target could surface after a correction or retry.
            if (!visible) withContext(NonCancellable) {
                val selector = LiveOverlayAnnotation(mark.id, "", 0, 0)
                runCatching { withTimeoutOrNull(100L) { helper.overlayAnnotations(listOf(selector), "remove") } }
                Unit
            }
        }
    }
}
