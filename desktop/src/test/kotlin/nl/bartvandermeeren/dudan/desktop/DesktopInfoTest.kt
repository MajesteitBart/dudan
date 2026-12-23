package nl.bartvandermeeren.dudan.desktop

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What dudan calls itself and the computer it runs on. */
class DesktopInfoTest {
    @Test
    fun theAppAndTheComputerGoByTheirSystem() {
        assertEquals("dudan for Windows" to "Windows PC", DesktopInfo.appName(HostOs.Windows) to DesktopInfo.computer(HostOs.Windows))
        assertEquals("dudan for Mac" to "Mac", DesktopInfo.appName(HostOs.MacOS) to DesktopInfo.computer(HostOs.MacOS))
        assertEquals("dudan" to "computer", DesktopInfo.appName(HostOs.Other) to DesktopInfo.computer(HostOs.Other))
    }

    /** Through the app's own view model: the engine alone would say it's a Windows PC. */
    @Test
    fun aTurnTellsTheAgentWhichComputerItCameFrom() {
        val profile = Files.createTempDirectory("dudan-computer").toFile()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody("{}")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(profile)
            runBlocking { store.saveSetup(server.url("/").toString(), "", "Alex", "Nova") }
            val engine = MainViewModel(store, scope).engine
            SwingUtilities.invokeAndWait { engine.send(engine.startNew(), "What's on today?") }
            val sent = generateSequence { server.takeRequest(5, TimeUnit.SECONDS)?.body?.readUtf8() }.firstOrNull { "## This turn" in it }
            assertTrue(sent, sent.orEmpty().contains("the chat app on their ${DesktopInfo.computer()}."))
        } finally {
            scope.cancel()
            server.shutdown()
            profile.deleteRecursively()
        }
    }
}
