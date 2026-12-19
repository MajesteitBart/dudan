package nl.bartvandermeeren.dudan.desktop.live

import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** A single process owns its pipes, requests and control endpoint. No reply or queued
 * write can migrate to a new process, even if the old reader wakes up after teardown. */
internal class HelperTransport(
    val process: Process,
    private val post: (Int, Long, Long) -> Boolean,
    private val event: (HelperTransport, String, JsonObject) -> Unit,
    private val failed: (HelperTransport, String) -> Unit,
) {
    private class Write(val id: Long, val payload: JsonObject, val validate: () -> Unit) {
        @Volatile var flushed = false
    }

    private val writes = ArrayBlockingQueue<Write>(64)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    private val revocations = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()
    private val closed = AtomicBoolean()
    private val ready = CompletableDeferred<JsonObject>()
    @Volatile private var controlThread = 0

    suspend fun start(): JsonObject {
        read(process.inputStream, "stdout")
        read(process.errorStream, "control")
        thread(name = "dudan-live-writer", isDaemon = true) {
            try {
                val writer = process.outputStream
                while (!closed.get()) {
                    val item = writes.take()
                    if (closed.get()) break
                    val reply = pending[item.id] ?: continue
                    val line = (item.payload.toString() + "\n").toByteArray(Charsets.UTF_8)
                    try {
                        // Validate after encoding and queueing, immediately before dispatch.
                        item.validate()
                    } catch (e: Exception) {
                        reply.completeExceptionally(e)
                        continue
                    }
                    if (closed.get() || !pending.containsKey(item.id)) continue
                    writer.write(line)
                    writer.flush()
                    item.flushed = true
                }
                // Only flush on normal shutdown. Closing a buffered stream after a
                // failed write can repeat bytes whose delivery is already uncertain.
                writer.close()
            } catch (_: Exception) {
                if (!closed.get()) failed(this, "writer")
            }
        }
        return withTimeoutOrNull(4_000L) { ready.await() } ?: throw IOException("Helper handshake timed out")
    }

    private fun read(input: InputStream, source: String) {
        thread(name = "dudan-live-$source", isDaemon = true) {
            try {
                input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (closed.get()) break
                        val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        when (val name = obj["event"]?.jsonPrimitive?.contentOrNull) {
                            "ready" -> if (source == "stdout" && !ready.isCompleted) {
                                controlThread = obj["control_thread"]?.jsonPrimitive?.intOrNull ?: 0
                                if (controlThread == 0) throw IOException("Missing helper control channel")
                                ready.complete(obj)
                            }
                            "revoked" -> if (source == "control") {
                                obj["request"]?.jsonPrimitive?.longOrNull?.let { revocations.remove(it)?.complete(Unit) }
                            }
                            null -> obj["id"]?.jsonPrimitive?.longOrNull?.let { pending.remove(it)?.complete(obj) }
                            else -> event(this, name, obj)
                        }
                    }
                }
            } catch (_: Exception) {
                // Both EOF and a failed reader invalidate this process's tickets.
            } finally {
                if (!closed.get()) failed(this, source)
            }
        }
    }

    suspend fun request(id: Long, payload: JsonObject, timeoutMs: Long, validate: () -> Unit): JsonObject {
        val item = Write(id, payload, validate)
        val reply = CompletableDeferred<JsonObject>()
        pending[id] = reply
        try {
            return withTimeoutOrNull(timeoutMs) {
                if (closed.get()) throw IOException("Helper closed")
                if (!writes.offer(item)) throw IOException("Helper queue full")
                reply.await()
            } ?: run {
                if (!item.flushed) failed(this, "write_timeout")
                else if ("gen" in payload) failed(this, "input_timeout")
                throw IOException("Helper request timed out")
            }
        } finally {
            pending.remove(id)
            writes.remove(item)
        }
    }

    // PostThreadMessage is non-blocking and carries no input authority. Waiting for
    // acknowledgement suspends the caller without touching either bulk pipe.
    suspend fun revoke(id: Long, through: Long) {
        val ack = CompletableDeferred<Unit>()
        revocations[id] = ack
        try {
            if (closed.get()) return
            val sent = runCatching { post(controlThread, through, id) }.getOrDefault(false)
            if (!sent || withTimeoutOrNull(500L) { ack.await() } == null) {
                failed(this, "revocation")
                throw IOException("Helper revocation unavailable")
            }
        } finally {
            revocations.remove(id)
        }
    }

    fun revokeAll() {
        if (!closed.compareAndSet(false, true)) return
        if (controlThread != 0 && process.isAlive) runCatching { post(controlThread, Long.MAX_VALUE, 0) }
    }

    /** Called off the UI thread after the client has detached this session. A
     * blocked writer owns the stream lock. Never try to flush or close it here. */
    fun stop(): Boolean {
        revokeAll()
        val error = IOException("Helper disconnected")
        ready.completeExceptionally(error)
        pending.values.forEach { it.completeExceptionally(error) }
        revocations.values.forEach { it.completeExceptionally(error) }
        writes.clear()
        writes.offer(Write(0, JsonObject(emptyMap())) {})
        // EOF asks the helper to release held inputs and leave normally.
        if (process.waitFor(350, TimeUnit.MILLISECONDS)) return true
        process.destroyForcibly()
        return process.waitFor(1, TimeUnit.SECONDS)
    }

    fun abandon() {
        // A pipe can still be inside a kernel read. Never gate a new connection
        // on closing it, or flush the old writer's potentially partial input.
        thread(name = "dudan-live-abandon", isDaemon = true) {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }

    companion object {
        // WM_APP + 0xd4 in control.rs. Initialize JNA on the startup IO thread.
        fun windowsControl(): (Int, Long, Long) -> Boolean {
            val user32 = User32.INSTANCE
            return { threadId, gen, id ->
                user32.PostThreadMessage(threadId, 0x80d4, WinDef.WPARAM(gen), WinDef.LPARAM(id)) != 0
            }
        }
    }
}
