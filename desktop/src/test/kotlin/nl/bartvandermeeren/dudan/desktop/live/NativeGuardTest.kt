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

/** Test doubles emulate the same mask attestation as the packaged native helper. */
internal fun HelperFrame.asMaskedFixture(): HelperFrame {
    FramePrivacy.acceptNative(copy(maskedRegions = 0, foregroundHwnd = 1), expectedWholeScreen = false)
    return this
}

class NativeGuardTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val payload = buildJsonObject {
        put("frame_id", 9)
        put("ts_ms", System.currentTimeMillis())
        put("foreground_hwnd", 1234567)
        put("backend", "dxgi")
        put("active_window", "Zen Browser")
        put("active_process", "zen.exe")
        put("jpeg_b64", "synthetic")
        put("masked_regions", 2)
        put("hash", "a".repeat(16))
    }

    @Test fun localWindowIdentityCannotBeSerializedWithTheFrame() {
        val frame = json.decodeNativeFrame(payload)
        assertEquals(1234567L, frame.foregroundHwnd)
        assertEquals("Zen Browser", frame.activeWindow)
        assertEquals("zen.exe", frame.activeProcess)
        assertFalse(json.encodeToString(frame).contains("1234567"))
    }

    @Test fun invalidOrMalformedFrameIsRejected() {
        for ((key, value) in listOf(
            "backend" to JsonPrimitive("unknown"),
            "jpeg_b64" to JsonPrimitive(""),
            "hash" to JsonPrimitive(""),
            "frame_id" to JsonPrimitive(0),
        )) {
            assertThrows(HelperCaptureBlockedException::class.java) {
                json.decodeNativeFrame(JsonObject(payload + (key to value)))
            }
        }
    }

    @Test fun missingMaskProofBlocksLiveFramesAndRecall() {
        for (history in listOf(false, true)) {
            assertThrows(HelperCaptureBlockedException::class.java) {
                json.decodeNativeFrame(JsonObject(payload - "masked_regions"), history)
            }
            assertThrows(HelperCaptureBlockedException::class.java) {
                json.decodeNativeFrame(JsonObject(payload + ("masked_regions" to JsonPrimitive(-1))), history)
            }
            assertThrows(HelperCaptureBlockedException::class.java) {
                json.decodeNativeFrame(JsonObject(payload + ("whole_screen" to JsonPrimitive(true))), history)
            }
        }
        val safe = json.decodeNativeFrame(payload)
        assertEquals(2, FramePrivacy.requireMasked(safe.jpegB64).maskedRegions)
        assertThrows(HelperCaptureBlockedException::class.java) { FramePrivacy.requireMasked(safe.jpegB64 + "changed") }
    }

    @Test fun smallClockSkewIsAcceptedAndLargeFutureSkewRejected() {
        val frame = JsonObject(payload + ("ts_ms" to JsonPrimitive(1000L)))
        assertEquals(9L, json.decodeNativeFrame(frame, nowMs = 950).frameId)
        assertThrows(HelperCaptureBlockedException::class.java) {
            json.decodeNativeFrame(frame, nowMs = 949)
        }
    }

    @Test fun staleFramesRequireExplicitHistoryLookup() {
        val stale = JsonObject(payload + ("ts_ms" to JsonPrimitive(1L)))
        assertThrows(HelperCaptureBlockedException::class.java) {
            json.decodeNativeFrame(stale, nowMs = 15_002)
        }
        assertEquals(9L, json.decodeNativeFrame(stale, history = true).frameId)
    }

    @Test fun followUpInputNeedsTheSameKnownWindowAndGeometry() {
        val planned = json.decodeNativeFrame(payload)
        assertTrue(planned.copy(frameId = 10, hash = "b".repeat(16)).sameTargetAs(planned))
        assertFalse(planned.copy(foregroundHwnd = 7654321).sameTargetAs(planned))
        assertFalse(planned.copy(activeWindow = "Other chat").sameTargetAs(planned))
        assertFalse(planned.copy(originX = 1920).sameTargetAs(planned))
        assertFalse(planned.copy(imageWidth = 640).sameTargetAs(planned))
        val unknown = planned.copy(foregroundHwnd = 0)
        assertFalse("Two unknown windows are not proof of the same target", unknown.sameTargetAs(unknown))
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

    @Test fun multiStepTurnLeaseEnforcesExactBudgetAndGeneration() {
        val owner = Any()
        val lease = TurnLease(
            leaseId = 77L,
            frameId = 77L,
            gen = 15L,
            foregroundHwnd = 999L,
            activeWindow = "GitHub - Chrome",
            activeProcess = "chrome.exe",
            maxSteps = 4,
            ttlMs = 8_000L,
            allowHwndChange = false,
            tsMs = System.currentTimeMillis(),
        )
        val permit = InputPermit(owner, 15L, lease)
        assertTrue(permit.isLease)
        assertThrows(IllegalStateException::class.java) { permit.claim(Any(), 15L) }
        assertThrows(IllegalStateException::class.java) { permit.claim(owner, 14L) }

        val winners = AtomicInteger()
        List(10) {
            thread {
                if (runCatching { permit.claim(owner, 15L) }.getOrNull() == 77L) winners.incrementAndGet()
            }
        }.forEach { it.join() }
        assertEquals("Multi-step lease must grant at most maxSteps atomic claims", 4, winners.get())
    }

    @Test fun newRustHelperDtosDeserializeExpectedWireSchema() {
        val cursorJson = """{"x":10,"y":20,"monitor_index":0,"active_window_monitor":0,"foreground_hwnd":4444,"active_window":"Notepad","active_process":"notepad.exe","monitors":[]}"""
        val cursor = json.decodeFromString(HelperCursorInfo.serializer(), cursorJson)
        assertEquals(4444L, cursor.foregroundHwnd)
        assertEquals("Notepad", cursor.activeWindow)

        val uiaJson = """{"hwnd":4444,"active_window":"Notepad","active_process":"notepad.exe","window_rect":{"x":100,"y":50,"width":800,"height":600},"elements":[{"id":1,"name":"Search","control_type":"edit","rect":{"x":120,"y":80,"width":200,"height":28},"center_x":220,"center_y":94,"focused":true,"hwnd":4444}],"total":1,"truncated":false,"timed_out":false,"uia_ms":12,"capture_ms":12}"""
        val uia = json.decodeFromString(UiElementListResult.serializer(), uiaJson)
        assertEquals(4444L, uia.hwnd)
        assertEquals(1, uia.elements.size)
        assertEquals("Search", uia.elements.single().name)
        assertEquals(220, uia.elements.single().centerX)
        assertEquals(12L, uia.uiaMs)
    }
}
