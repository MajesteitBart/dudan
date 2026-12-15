package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class NativeGuardTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val payload = buildJsonObject {
        put("frame_id", 9)
        put("ts_ms", System.currentTimeMillis())
        put("foreground_hwnd", 1234567)
        put("backend", "foreground")
        put("jpeg_b64", "synthetic")
        put("hash", "a".repeat(64))
    }

    @Test fun localWindowIdentityCannotBeSerializedWithTheFrame() {
        val frame = json.decodeNativeFrame(payload)
        assertEquals(1234567L, frame.foregroundHwnd)
        assertFalse(json.encodeToString(frame).contains("1234567"))
    }

    @Test fun unsafeOrLegacyFrameIsBlockedBeforeUse() {
        for ((key, value) in listOf(
            "active_window" to JsonPrimitive("protected title"),
            "active_process" to JsonPrimitive("sensitive.exe"),
            "foreground_hwnd" to JsonPrimitive(0),
            "backend" to JsonPrimitive("dxgi"),
            "hash" to JsonPrimitive(""),
        )) {
            assertThrows(HelperCaptureBlockedException::class.java) {
                json.decodeNativeFrame(JsonObject(payload + (key to value)))
            }
        }
    }

    @Test fun onlyOneTickOfClockSkewIsAccepted() {
        val frame = JsonObject(payload + ("ts_ms" to JsonPrimitive(1000L)))
        assertEquals(9L, json.decodeNativeFrame(frame, nowMs = 984).frameId)
        assertThrows(HelperCaptureBlockedException::class.java) {
            json.decodeNativeFrame(frame, nowMs = 983)
        }
    }

    @Test fun staleFramesRequireExplicitHistoryLookup() {
        val stale = JsonObject(payload + ("ts_ms" to JsonPrimitive(1L)))
        assertThrows(HelperCaptureBlockedException::class.java) {
            json.decodeNativeFrame(stale, nowMs = 5_002)
        }
        assertEquals(9L, json.decodeNativeFrame(stale, history = true).frameId)
    }

    @Test fun oneSessionOneInstructionOneCommand() {
        val owner = Any()
        val permit = InputPermit(owner, 42, json.decodeNativeFrame(payload))
        assertThrows(IllegalStateException::class.java) { permit.claim(Any(), 42) }
        assertThrows(IllegalStateException::class.java) { permit.claim(owner, 41) }
        assertThrows(IllegalStateException::class.java) { permit.claim(owner, null) }
        val winners = AtomicInteger()
        List(8) {
            thread {
                if (runCatching { permit.claim(owner, 42) }.getOrNull() == 9L) winners.incrementAndGet()
            }
        }.forEach { it.join() }
        assertEquals(1, winners.get())
    }
}
