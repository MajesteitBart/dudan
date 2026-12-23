package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.voice.ModelSpec
import nl.bartvandermeeren.dudan.voice.ModelStore
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelStoreTest {
    private val root: File = Files.createTempDirectory("dudan-voices").toFile()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val body = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }

    private fun spec() = ModelSpec(
        folder = "test",
        name = "test-voice",
        url = null,
        sizeBytes = body.size.toLong(),
        required = listOf("voice.bin"),
        extras = listOf(ModelSpec.Extra(server.url("/voice.bin").toString(), "voice.bin", sha256(body))),
    )

    @After
    fun cleanUp() {
        scope.cancel()
        server.shutdown()
        root.deleteRecursively()
    }

    @Test
    fun aDownloadInstallsAfterItsChecksum() {
        server.enqueue(MockResponse().setBody(Buffer().write(body)))
        val store = ModelStore(root, OkHttpClient(), scope, spec())
        store.download()
        waitFor { store.state.value !is ModelStore.State.Downloading && store.state.value != ModelStore.State.Missing }
        assertEquals(ModelStore.State.Ready, store.state.value)
        assertEquals(body.size.toLong(), File(store.dir, "voice.bin").length())
    }

    @Test
    fun stopDownloadStopsItAndInstallsNothing() {
        // Slow enough that the download is still running when it's stopped.
        server.enqueue(MockResponse().setBody(Buffer().write(body)).throttleBody(64 * 1024, 100, TimeUnit.MILLISECONDS))
        val store = ModelStore(root, OkHttpClient(), scope, spec())
        store.download()
        waitFor { (store.state.value as? ModelStore.State.Downloading)?.fraction?.let { it > 0f } == true }
        store.cancel()
        waitFor { store.state.value !is ModelStore.State.Downloading }
        // Long enough for a download that ignored the stop to finish.
        Thread.sleep(500)
        assertEquals(ModelStore.State.Missing, store.state.value)
        assertFalse(File(store.dir, ".complete").exists())
        assertFalse(File(root, "test/test-voice.partial").exists())
    }

    @Test
    fun stopBreaksOffARequestTheServerHoldsBack() {
        // The server never answers; a stop that missed the request would wait for OkHttp's read timeout.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val store = ModelStore(root, OkHttpClient(), scope, spec())
        store.download()
        waitFor { store.state.value is ModelStore.State.Downloading }
        server.takeRequest(5, TimeUnit.SECONDS)
        store.cancel()
        val started = System.currentTimeMillis()
        waitFor { store.state.value !is ModelStore.State.Downloading }
        assertEquals(ModelStore.State.Missing, store.state.value)
        assertTrue("took ${System.currentTimeMillis() - started} ms", System.currentTimeMillis() - started < 5_000)
    }

    @Test
    fun quittingWhileAVoiceLoadsKeepsItOnAMac() {
        assertEquals(ModelStore.State.Ready, afterLeaving(HostOs.MacOS, "quit"))
        assertEquals("a load that starts as dudan quits", ModelStore.State.Ready, afterLeaving(HostOs.MacOS, "quit first"))
    }

    @Test
    fun aCrashWhileAVoiceLoadsStillTurnsItOff() {
        assertEquals(ModelStore.State.Crashed, afterLeaving(HostOs.MacOS, "crash"))
        assertEquals(ModelStore.State.Crashed, afterLeaving(HostOs.Windows, "crash"))
    }

    @Test
    fun onWindowsQuittingWhileAVoiceLoadsIsStillTakenForACrash() {
        assertEquals(ModelStore.State.Crashed, afterLeaving(HostOs.Windows, "quit"))
    }

    /** The file there is then the next dudan's, or what an earlier crash left. */
    @Test
    fun onceQuittingADudanLeavesTheFileOfALoadAlone() {
        val guard = File(root, "test-loading")
        val quitting = ModelStore(root, OkHttpClient(), scope, spec(), HostOs.MacOS)
        quitting.guardLoad {
            quitting.quitting()
            assertFalse(guard.exists())
            guard.writeText("the next dudan's")
        }
        assertTrue("after its own load ended", guard.exists())
        ModelStore(root, OkHttpClient(), scope, spec(), HostOs.MacOS).quitting()
        assertTrue("without a load of its own", guard.exists())
    }

    /** What the next start makes of an installed voice, after [VoiceLoadProcess] left on [os] in this [way] during a load. */
    private fun afterLeaving(os: HostOs, way: String): ModelStore.State {
        root.deleteRecursively()
        File(root, "test/test-voice").mkdirs()
        File(root, "test/test-voice/.complete").writeText("test-voice")
        // Its own file, since the class path can be too long for a command on Windows.
        val arguments = File.createTempFile("dudan-class-path", ".txt")
        try {
            arguments.writeText("-cp \"" + System.getProperty("java.class.path").replace('\\', '/') + "\"")
            val java = File(System.getProperty("java.home"), if (HostOs.current == HostOs.Windows) "bin/java.exe" else "bin/java").path
            val child = ProcessBuilder(java, "@$arguments", "-Djava.awt.headless=true", VoiceLoadProcess::class.java.name, root.path, os.name, way)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            try {
                assertEquals("loading", child.inputStream.bufferedReader().readLine())
                if (way == "crash") child.destroyForcibly()
                assertTrue("still running", child.waitFor(20, TimeUnit.SECONDS))
                if (way != "crash") assertEquals(0, child.exitValue())
            } finally {
                child.destroyForcibly()
            }
        } finally {
            arguments.delete()
        }
        return ModelStore(root, OkHttpClient(), scope, spec(), os).state.value
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "timed out" }
            Thread.sleep(20)
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/** A dudan with a voice that never finishes loading, for the tests that need a process that ends. It loads no real voice. */
internal object VoiceLoadProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val (root, os, way) = args
        val spec = ModelSpec(folder = "test", name = "test-voice", url = null, sizeBytes = 0, required = emptyList())
        val store = ModelStore(File(root), OkHttpClient(), CoroutineScope(Dispatchers.IO), spec, HostOs.valueOf(os))
        val started = CountDownLatch(1)
        fun load() {
            thread(isDaemon = true) {
                store.guardLoad {
                    started.countDown()
                    Thread.sleep(Long.MAX_VALUE)
                }
            }
            started.await()
            println("loading")
        }
        if (way == "quit first") Runtime.getRuntime().addShutdownHook(Thread(::load)) else load()
        if (way == "crash") Thread.sleep(60_000)
        exitProcess(0)
    }
}
