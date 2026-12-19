package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.live.HelperFrame
import nl.bartvandermeeren.dudan.desktop.live.NativeHelperClient
import nl.bartvandermeeren.dudan.desktop.live.decodeNativeFrame
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeHelperIntegrationTest {
    @get:Rule val home = TemporaryFolder()

    private fun releaseExe(): File {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        return listOf(
            File("native/dudan-live-win/target/release/dudan-live-helper.exe"),
            File("desktop/native/dudan-live-win/target/release/dudan-live-helper.exe"),
        ).firstOrNull(File::isFile) ?: error("Build the release helper before running native tests")
    }

    @Test
    fun syntheticHelperExchangesJsonLinesWithoutDesktopAccess() {
        val exe = releaseExe()
        // Older helpers ignore arguments and would install hooks before sending ready.
        val fixture = "dudan-synthetic-smoke-v1"
        check(exe.readText(Charsets.ISO_8859_1).contains(fixture)) { "Rebuild helper with synthetic smoke support" }
        val process = ProcessBuilder(exe.absolutePath, "--synthetic-smoke").apply {
            environment()["DUDAN_HOME"] = home.root.absolutePath
        }.start()
        try {
            val json = Json { ignoreUnknownKeys = true }
            val reader = process.inputStream.bufferedReader()
            val writer = process.outputStream.bufferedWriter()
            fun read(): JsonObject {
                val line = CompletableFuture.supplyAsync { reader.readLine() }.get(5, TimeUnit.SECONDS)
                return json.parseToJsonElement(checkNotNull(line) { "Helper exited early" }).jsonObject
            }
            var id = 0
            fun rpc(cmd: String, ok: Boolean = true, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject {
                val request = buildJsonObject {
                    put("id", ++id)
                    put("cmd", cmd)
                    fields()
                }
                writer.write("$request\n")
                writer.flush()
                val response = read()
                assertEquals(id, response.getValue("id").jsonPrimitive.int)
                assertEquals(cmd, ok, response.getValue("ok").jsonPrimitive.boolean)
                return if (ok) response.getValue("data").jsonObject else response
            }

            val ready = read()
            assertEquals("ready", ready.getValue("event").jsonPrimitive.content)
            assertEquals(1, ready.getValue("guard_version").jsonPrimitive.int)
            assertEquals(fixture, ready.getValue("fixture").jsonPrimitive.content)
            assertEquals(ready.getValue("monitors"), rpc("ping").getValue("monitors"))
            val data = rpc("snapshot") {
                put("max_width", 32)
                put("include_windows", true)
            }
            val frame = json.decodeNativeFrame(data)
            assertEquals(42L, frame.foregroundHwnd)
            assertEquals(32, frame.imageWidth)
            assertEquals(16, frame.imageHeight)
            assertEquals(-64, frame.monitors!!.single().x)
            assertEquals(-2 to 30, frame.toScreenPoint(31, 15))
            assertForegroundFrame(frame)
            var previousId = frame.frameId
            repeat(100) {
                val next = json.decodeNativeFrame(rpc("snapshot"))
                assertTrue(next.frameId > previousId)
                assertNull(next.monitors)
                previousId = next.frameId
            }
            assertTrue(rpc("ring_list").getValue("frames").jsonArray.isEmpty())
            assertTrue(rpc("ring_clear").getValue("cleared").jsonPrimitive.boolean)
            assertEquals("frame not found", rpc("ring_get", false) {
                put("frame_id", frame.frameId)
            }.getValue("error").jsonPrimitive.content)
            assertEquals("disabled in synthetic smoke mode", rpc("click", false) {
                put("x", 0)
                put("y", 0)
            }.getValue("error").jsonPrimitive.content)
            assertTrue(rpc("shutdown").getValue("bye").jsonPrimitive.boolean)
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun assertForegroundFrame(frame: HelperFrame) {
        assertEquals("foreground", frame.backend)
        assertTrue(frame.foregroundHwnd != 0L)
        assertTrue(frame.activeWindow.isEmpty() && frame.activeProcess.isEmpty())
        assertNull(frame.windows)
        assertValidDecodedJpeg(frame)
    }

    private fun assertValidDecodedJpeg(frame: HelperFrame) {
        val jpeg = Base64.getDecoder().decode(frame.jpegB64)
        val image = ImageIO.read(MemoryCacheImageInputStream(jpeg.inputStream()))
        assertEquals(frame.imageWidth, image.width)
        assertEquals(frame.imageHeight, image.height)
    }

    /** Requires an isolated Windows session with a safe foreground window. Starts real hooks. */
    @Test
    fun realForegroundSnapshotsStayOutOfHistory() = runBlocking {
        assumeTrue(System.getenv("DUDAN_REAL_DESKTOP_TEST") == "1")
        val exe = releaseExe()
        val client = NativeHelperClient(exeResolver = { exe })
        try {
            assertTrue(client.start())
            for (includeWindows in listOf(true, false)) {
                val frame = client.snapshot(maxWidth = 1280, quality = 78, includeWindows = includeWindows)
                assertTrue("Unexpected backend: ${frame.backend}", frame.backend in setOf("dxgi", "gdi", "foreground"))
                assertTrue(frame.foregroundHwnd != 0L)
                assertValidDecodedJpeg(frame)
                assertTrue(frame.imageWidth in 1..1280 && frame.imageHeight in 1..1280)
                if (includeWindows) {
                    val monitor = frame.monitors!!.single { it.index == frame.monitorIndex }
                    assertEquals(monitor.x, frame.originX)
                    assertEquals(monitor.y, frame.originY)
                    assertEquals(monitor.width, frame.screenWidth)
                    assertEquals(monitor.height, frame.screenHeight)
                    assertNotNull(frame.windows)
                } else {
                    assertNull(frame.monitors)
                    assertNull(frame.windows)
                }
                assertTrue(client.ringList().isEmpty())
                val failure = runCatching { client.ringGet(frame.frameId) }.exceptionOrNull()
                assertTrue(failure?.message.orEmpty().contains("frame not found"))
            }
        } finally {
            client.close()
            assertFalse(client.isRunning)
        }
    }

    /** Observe the helper overlay without moving the mouse, clicking or capturing the desktop. */
    @Test
    fun avatarLeavesTheBarOnlyWhileTheNativeCompanionIsVisible() = runBlocking {
        assumeTrue(System.getenv("DUDAN_REAL_DESKTOP_TEST") == "1")
        val client = NativeHelperClient(exeResolver = { releaseExe() })
        try {
            assertTrue(client.start())
            assertFalse(client.pointerVisible.value)
            client.setActing(true, gen = 1L)
            withTimeout(3_000) { client.pointerVisible.first { it } }
            client.setActing(false, gen = 1L)
            withTimeout(3_000) { client.pointerVisible.first { !it } }
            client.setActing(true, gen = 2L)
            withTimeout(3_000) { client.pointerVisible.first { it } }
            client.cancel(gen = 2L)
            withTimeout(3_000) { client.pointerVisible.first { !it } }
        } finally {
            client.close()
        }
        assertFalse(client.pointerVisible.value)
    }

    /** Requires an isolated Windows session. Verifies turn leases, UIA, ring_clear, and overlay annotations. */
    @Test
    fun realHelperSupportsTurnLeaseUiaAndOverlayAnnotations() = runBlocking {
        assumeTrue(System.getenv("DUDAN_REAL_DESKTOP_TEST") == "1")
        val exe = releaseExe()
        val client = NativeHelperClient(exeResolver = { exe })
        try {
            assertTrue(client.start())
            assertTrue("Expected authorize_turn capability", client.supportsLease)
            assertTrue("Expected uia capability", "uia" in client.capabilities)
            assertTrue("Expected overlay_annotations capability", "overlay_annotations" in client.capabilities)

            assertTrue(client.ringClear())

            client.setActing(true, gen = 1L)
            val lease = client.authorizeTurn(gen = 1L, maxSteps = 4, ttlMs = 5_000L, allowHwndChange = false)
            assertTrue(lease.leaseId > 0L)
            assertEquals(1L, lease.gen)
            assertEquals(4, lease.maxSteps)
            client.setActing(false, gen = 1L)

            val uia = client.listUiElements(maxElements = 20, timeoutMs = 100L)
            assertTrue("Expected valid HWND from UIA", uia.hwnd != 0L)
            assertTrue(uia.uiaMs <= 500L)

            client.overlayAnnotations(
                listOf(
                    nl.bartvandermeeren.dudan.desktop.live.LiveOverlayAnnotation(
                        id = "smoke_1",
                        kind = "box",
                        x = 100,
                        y = 100,
                        w = 80,
                        h = 40,
                        label = "Smoke",
                        ttlMs = 1_500L,
                    ),
                ),
                mode = "replace",
            )
            client.overlayAnnotations(emptyList(), mode = "clear")
            client.overlayClear()
        } finally {
            client.close()
            assertFalse(client.isRunning)
        }
    }
}
