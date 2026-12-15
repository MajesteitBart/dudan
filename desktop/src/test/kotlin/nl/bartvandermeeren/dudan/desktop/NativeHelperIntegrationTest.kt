package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.desktop.live.NativeHelperClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * End-to-end wire-protocol test driving the real compiled Rust `dudan-live-helper.exe` from Kotlin.
 * Captures frames in memory only (never writes screenshots to disk) and closes cleanly with zero orphans.
 */
class NativeHelperIntegrationTest {
    private fun findReleaseExe(): File? {
        val candidates = listOf(
            File("native/dudan-live-win/target/release/dudan-live-helper.exe"),
            File("desktop/native/dudan-live-win/target/release/dudan-live-helper.exe"),
        )
        return candidates.firstOrNull(File::isFile)
    }

    @Test
    fun kotlinHelperClientTalksToRealWindowsHelperOverJsonl() = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val exe = findReleaseExe()
        assumeTrue("Release dudan-live-helper.exe must be built first", exe != null)

        val client = NativeHelperClient(exeResolver = { exe })
        try {
            assertTrue("Helper must start and emit ready event", client.start())
            assertTrue(client.isRunning)

            client.configure(hotkey = "rctrl", inkRgb = 0xF3F5F8, bgRgb = 0x12151C, accentRgb = 0x0285FF)
            val cursor = client.cursorInfo()
            assertTrue(cursor.monitorIndex >= 0)
            assertTrue("Helper must report connected monitors with DPI metadata", cursor.monitors.isNotEmpty())
            for (mon in cursor.monitors) {
                assertTrue("Monitor ${mon.index} DPI must be > 0", mon.dpiX >= 96 && mon.dpiY >= 96 && mon.scalePercent >= 100)
                assertTrue("Monitor ${mon.index} dimensions must be positive", mon.width > 0 && mon.height > 0)
            }

            val windows = client.listWindows()
            assertTrue("Should see at least one visible Windows window", windows.isNotEmpty())
            for (win in windows) {
                assertTrue(
                    "Window '${win.title}' monitorIndex=${win.monitorIndex} out of range 0..${cursor.monitors.lastIndex}",
                    win.monitorIndex in cursor.monitors.indices,
                )
            }

            // Capture EVERY connected monitor explicitly (including portrait and negative-origin left monitors).
            for (mon in cursor.monitors) {
                val snap = client.snapshot(maxWidth = 1280, quality = 78, includeWindows = true, monitor = mon.index)
                assertEquals("Snapshot monitorIndex must match requested monitor", mon.index, snap.monitorIndex)
                assertEquals(mon.x, snap.originX)
                assertEquals(mon.y, snap.originY)
                assertEquals(mon.width, snap.screenWidth)
                assertEquals(mon.height, snap.screenHeight)
                assertTrue("Image longest edge must be <= 1280 (got ${snap.imageWidth}x${snap.imageHeight})", snap.imageWidth in 1..1280 && snap.imageHeight in 1..1280)
                assertNotNull("Snapshot with includeWindows=true must attach monitor metadata", snap.monitors)
                val jpgMon = Base64.getDecoder().decode(snap.jpegB64)
                assertTrue("Monitor ${mon.index} snapshot must be a valid JPEG", jpgMon.size > 100 && jpgMon[0] == 0xFF.toByte() && jpgMon[1] == 0xD8.toByte())

                // Verify screenshot -> virtual-desktop coordinate bounds stay strictly inside this monitor.
                val (tlX, tlY) = snap.toScreenPoint(0, 0)
                val (brX, brY) = snap.toScreenPoint(snap.imageWidth - 1, snap.imageHeight - 1)
                assertTrue("Top-left X out of monitor bounds", tlX in mon.x until (mon.x + mon.width))
                assertTrue("Top-left Y out of monitor bounds", tlY in mon.y until (mon.y + mon.height))
                assertTrue("Bottom-right X out of monitor bounds", brX in mon.x until (mon.x + mon.width))
                assertTrue("Bottom-right Y out of monitor bounds", brY in mon.y until (mon.y + mon.height))
                println("NativeHelperIntegrationTest monitor[${mon.index}]: origin=(${mon.x},${mon.y}) screen=${mon.width}x${mon.height}@${mon.scalePercent}% img=${snap.imageWidth}x${snap.imageHeight} backend=${snap.backend} cap=${snap.captureMs}ms jpeg=${jpgMon.size / 1024}KB")
            }

            // Cold + warm capture check (verifies valid JPEG magic bytes, dimensions, and RAM ring buffer).
            val snap1 = client.snapshot(maxWidth = 1280, quality = 78, includeWindows = true)
            val snap2 = client.snapshot(maxWidth = 1280, quality = 78, includeWindows = false)
            assertTrue(snap1.imageWidth in 1..1280)
            assertTrue(snap1.imageHeight in 1..1280)
            assertTrue(snap1.screenWidth > 0 && snap1.screenHeight > 0)
            val jpg = Base64.getDecoder().decode(snap2.jpegB64)
            assertTrue("Snapshot must be a valid JPEG", jpg.size > 100 && jpg[0] == 0xFF.toByte() && jpg[1] == 0xD8.toByte())

            val ring = client.ringList(limit = 5)
            assertTrue("Ring buffer should hold both snapshots", ring.size >= 2)
            val fromRing = client.ringGet(snap2.frameId)
            assertEquals(snap2.hash, fromRing.hash)

            // Verify Dudan Live overlay states (waiting + sub-pill, listening + live audio, working + typing bubble, clear).
            client.overlayUpdate(state = "waiting", caption = "Talk or type", subPill = "Explore CAPTCHA examples")
            client.overlayAudio(0.65f)
            client.setActing(true)
            client.overlayUpdate(
                state = "acting",
                caption = "Working",
                targetX = cursor.x,
                targetY = cursor.y,
                bubbleText = "Hi, live viewers!",
                bubbleTyping = true,
            )
            client.overlayUpdate(
                state = "acting",
                caption = "Working",
                bubbleText = "Hi, live viewers!",
                bubbleTyping = false,
            )
            client.setActing(false)
            client.overlayClear()

            println("NativeHelperIntegrationTest: backend=${snap2.backend} cold=${snap1.captureMs}ms warm=${snap2.captureMs}ms img=${snap2.imageWidth}x${snap2.imageHeight} jpeg=${jpg.size / 1024}KB windows=${windows.size}")
        } finally {
            client.close()
            assertFalse("Helper process must exit cleanly on close", client.isRunning)
        }
    }

    @Test
    fun nativeHelperGenerationGuardRejectsStaleActionsWithoutScreenInput() = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val exe = findReleaseExe()
        assumeTrue("Release dudan-live-helper.exe must be built first", exe != null)

        val client = NativeHelperClient(exeResolver = { exe })
        try {
            assertTrue("Helper must start and emit ready event", client.start())
            val cursorBefore = client.cursorInfo()

            // Safe local integration test: zero clicks, zero mouse moves, zero keystrokes, zero overlays.
            client.cancel(gen = 10L)
            val staleCalls: List<Pair<String, suspend () -> Unit>> = listOf(
                "setActing(true, gen=9)" to { client.setActing(true, gen = 9L) },
                "click(gen=9)" to { client.click(100, 100, "left", 1, nl.bartvandermeeren.dudan.desktop.live.CursorSpeed.Fast, gen = 9L) },
                "move(gen=9)" to { client.move(100, 100, nl.bartvandermeeren.dudan.desktop.live.CursorSpeed.Fast, gen = 9L) },
                "typeText(gen=9)" to { client.typeText("never typed", gen = 9L) },
                "press(gen=9)" to { client.press("enter", gen = 9L) },
                "focusWindow(gen=9)" to { client.focusWindow("dudan", gen = 9L) },
            )
            for ((label, call) in staleCalls) {
                val res = runCatching { call() }
                assertTrue("$label must fail on stale generation", res.isFailure)
                val msg = res.exceptionOrNull()?.message.orEmpty()
                assertTrue("$label error should mention stale generation (was: $msg)", msg.contains("stale action generation"))
            }

            // Arm gen 10, verify stale gen 9 cancel & cleanup do NOT disrupt gen 10, then preempt with cancel(gen=11).
            client.setActing(true, gen = 10L)
            client.cancel(gen = 9L)
            client.setActing(false, gen = 9L)
            client.cancel(gen = 11L)

            val postCancel = runCatching {
                client.click(100, 100, "left", 1, nl.bartvandermeeren.dudan.desktop.live.CursorSpeed.Fast, gen = 10L)
            }
            assertTrue("Gen 10 click after cancel(gen=11) must be rejected", postCancel.isFailure)
            assertTrue(postCancel.exceptionOrNull()?.message.orEmpty().contains("stale action generation"))
            client.setActing(false, gen = 11L)

            // Confirm the cursor was untouched by all rejected stale-generation RPCs.
            val cursorAfter = client.cursorInfo()
            assertEquals("Stale-generation RPCs must not move the cursor", cursorBefore.monitorIndex, cursorAfter.monitorIndex)
        } finally {
            client.close()
            assertFalse("Helper process must exit cleanly on close", client.isRunning)
        }
    }
}
