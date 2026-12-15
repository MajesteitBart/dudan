package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.sun.jna.platform.win32.Crypt32Util
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class VoiceInboxTest {
    @Test
    fun rejectsStaleChangedAndUnencryptedRequests() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = Files.createTempDirectory("dudan-voice-rejected").toFile()
        try {
            val image = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
            val jpeg = Base64.getEncoder().encodeToString(ScreenCapture.png(image))
            val entropy = "dudan-voice/ask-dudan/v1".toByteArray()
            fun checkRejected(age: Long, prompt: String = "Demo", rename: Boolean = false, plain: Boolean = false) {
                val id = UUID.randomUUID().toString()
                val created = System.currentTimeMillis() - age
                val data = """{"id":"$id","created":$created,"prompt":"$prompt","jpeg":"$jpeg"}""".toByteArray()
                val name = if (rename) UUID.randomUUID().toString() else id
                val file = File(dir, "$name.ask")
                file.writeBytes(if (plain) data else Crypt32Util.cryptProtectData(data, entropy, 1, "", null))
                var called = false
                runBlocking { VoiceInbox.receive(file) { _, _ -> called = true; true } }
                assertFalse(called)
                assertFalse(file.exists())
                assertFalse(File(dir, "$name.claim").exists())
                assertEquals("rejected", File(dir, "$name.ack").readText())
            }
            checkRejected(31_000)
            checkRejected(-60_000)
            checkRejected(0, prompt = " ")
            checkRejected(0, rename = true)
            checkRejected(0, plain = true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun supportsTheLocalProducersProtocolLabel() = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = Files.createTempDirectory("dudan-voice-label").toFile()
        try {
            val label = "demo-app/voice/v1"
            val image = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
            val jpeg = Base64.getEncoder().encodeToString(ScreenCapture.png(image))
            val id = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val data = """{"id":"$id","created":$now,"prompt":"Demo","jpeg":"$jpeg"}"""
            val encrypted = Crypt32Util.cryptProtectData(data.toByteArray(), label.toByteArray(), 1, "", null)
            val file = File(dir, "$id.ask")
            file.writeBytes(encrypted)
            var accepted = 0
            VoiceInbox.receive(file) { _, _ -> accepted++; true }
            assertEquals(0, accepted)
            File(dir, "protocol.txt").writeText("$label\n")
            file.writeBytes(encrypted)
            VoiceInbox.receive(file) { _, _ -> accepted++; true }
            assertEquals(1, accepted)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun prepareFastPassThroughValidJpeg() {
        val image = BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB)
        val jpegOut = java.io.ByteArrayOutputStream()
        assertTrue(javax.imageio.ImageIO.write(image, "jpg", jpegOut))
        val jpegBytes = jpegOut.toByteArray()
        assertEquals(640 to 360, ImageCodec.jpegDimensions(jpegBytes))
        val b64 = Base64.getEncoder().encodeToString(jpegBytes)
        val prepared = ImageCodec.prepareFast(jpegBytes, b64)
        assertArrayEquals(jpegBytes, prepared.bytes)
        assertEquals("data:image/jpeg;base64,$b64", prepared.dataUrl)
        // PNG falls back to Skia JPEG conversion cleanly.
        val pngPrepared = ImageCodec.prepareFast(ScreenCapture.png(image))
        assertTrue(pngPrepared.dataUrl.startsWith("data:image/jpeg;base64,"))
        assertEquals(640 to 360, ImageCodec.jpegDimensions(pngPrepared.bytes))
    }

    @Test
    fun newThreadWithOneSnapshotAndBackToDraft() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val root = Files.createTempDirectory("dudan-voice-demo").toFile()
        val inbox = File(root, "voice-inbox").apply { mkdirs() }
        val server = MockWebServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val locale = Locale.getDefault()
        val prompt = "What does this chart show?"
        val response = "This slide only shows a title, Sales 1. I need the chart or figures to describe a trend."
        val turns = CopyOnWriteArrayList<Pair<String, String>>()
        val created = CopyOnWriteArrayList<String>()
        val stt = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/v1/audio/transcriptions" -> {
                        if (request.body.readByteString().utf8().contains("RIFF")) stt.incrementAndGet()
                        MockResponse().setBody("""{"text":"$prompt"}""")
                    }
                    path == "/api/sessions" && request.method == "POST" -> {
                        val id = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("id").jsonPrimitive.content
                        created.add(id)
                        MockResponse().setResponseCode(201).setBody("""{"session":{"id":"$id"}}""")
                    }
                    path.endsWith("/chat/stream") -> {
                        turns.add(path.split("/")[3] to request.body.readUtf8())
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                            "event: assistant.delta\ndata: {\"delta\":\"$response\"}\n\n" +
                                "event: assistant.completed\ndata: {\"content\":\"$response\"}\n\nevent: run.completed\ndata: {}\n\nevent: done\ndata: {}\n\n",
                        )
                    }
                    else -> MockResponse().setBody("""{"data":[]}""")
                }
            }
        }
        try {
            Locale.setDefault(Locale.US)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val store = DesktopSettings(root)
            runBlocking { store.saveSetup(server.url("/").toString(), "demo-only", "Alex", "Dudan") }
            runDesktopComposeUiTest(width = 1180, height = 820) {
                val vm = MainViewModel(store, scope)
                val overlay = OverlayHost()
                setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
                val original = runOnIdle {
                    vm.composerText = "Unsent draft"
                    val draft = BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB)
                    vm.attachLater { ImageCodec.prepare(ScreenCapture.png(draft)) }
                    vm.currentId.value
                }
                waitUntil(timeoutMillis = 5_000) { vm.attachments.size == 1 }
                // Optional Voice test binary injects a keyboard, tone and synthetic slide.
                val producer = System.getenv("DUDAN_ASK_TEST")?.let { exe ->
                    File(root, "synthetic-test-only").createNewFile()
                    ProcessBuilder(exe, "--ignored", "--exact", "demo_handoff").apply {
                        environment()["DUDAN_HOME"] = root.absolutePath
                        environment()["LOCALAPPDATA"] = root.absolutePath
                        environment()["ASK_TEST_PORT"] = server.port.toString()
                        redirectErrorStream(true)
                    }.start()
                }
                if (producer == null) {
                    val id = UUID.randomUUID().toString()
                    val image = BufferedImage(600, 320, BufferedImage.TYPE_INT_RGB)
                    image.createGraphics().apply { drawString("Demo chart", 40, 100); dispose() }
                    val jpeg = Base64.getEncoder().encodeToString(ScreenCapture.png(image))
                    val now = System.currentTimeMillis()
                    val data = """{"id":"$id","created":$now,"prompt":"$prompt","jpeg":"$jpeg"}"""
                    val entropy = "dudan-voice/ask-dudan/v1".toByteArray()
                    File(inbox, "$id.ask").writeBytes(Crypt32Util.cryptProtectData(data.toByteArray(), entropy, 1, "", null))
                }
                waitUntil(timeoutMillis = 12_000) { inbox.listFiles().orEmpty().any { it.extension == "ask" } || producer?.isAlive == false }
                val packet = inbox.listFiles().orEmpty().single { it.extension == "ask" }
                val sealed = packet.readBytes()
                assertFalse(sealed.decodeToString().contains(prompt))
                runBlocking { VoiceInbox.receive(packet, vm::askFromVoice) }
                if (producer != null) {
                    assertTrue(producer.waitFor(10, TimeUnit.SECONDS))
                    assertEquals(0, producer.exitValue())
                    assertEquals(1, stt.get())
                }
                packet.writeBytes(sealed)
                runBlocking { VoiceInbox.receive(packet, vm::askFromVoice) }
                waitForText(response)
                waitUntil(timeoutMillis = 5_000) { vm.engine.completedTurns.value != null }
                assertNull(vm.conversation.value.messages.last().error)
                waitForIdle()
                assertEquals(1, turns.size)
                val (id, body) = turns.single()
                assertEquals(listOf(id), created.toList())
                assertNotEquals(original, id)
                assertEquals(id, vm.currentId.value)
                assertEquals(id, vm.conversation.value.sessionId)
                assertFalse(vm.sidebarOpen)
                assertTrue(vm.attachments.isEmpty())
                val parts = Json.parseToJsonElement(body).jsonObject.getValue("message").jsonArray
                assertEquals(2, parts.size)
                assertEquals(prompt, parts[0].jsonObject.getValue("text").jsonPrimitive.content)
                val url = parts[1].jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content
                assertTrue(url.startsWith("data:image/jpeg;base64,"))
                assertNotNull(javax.imageio.ImageIO.read(Base64.getDecoder().decode(url.substringAfter(',')).inputStream()))
                shot("ask-dudan")
                runOnIdle {
                    vm.returnToThread()
                    assertEquals(original, vm.currentId.value)
                    assertEquals("Unsent draft", vm.composerText)
                    assertEquals(1, vm.attachments.size)
                    assertTrue(vm.sidebarOpen)
                }
            }
        } finally {
            scope.cancel()
            server.shutdown()
            root.deleteRecursively()
            Locale.setDefault(locale)
        }
    }
}
