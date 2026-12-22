package nl.bartvandermeeren.dudan.desktop.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.desktop.waitForText
import nl.bartvandermeeren.dudan.ui.chat.AttachmentSaves
import nl.bartvandermeeren.dudan.ui.chat.LocalProfileDir
import nl.bartvandermeeren.dudan.ui.chat.Media
import nl.bartvandermeeren.dudan.ui.chat.MediaViewer
import nl.bartvandermeeren.dudan.ui.chat.OutboundAttachments
import nl.bartvandermeeren.dudan.ui.components.LocalOverlayHost
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.LocalSystemAppearance
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class FileRevealTest {
    private val started = mutableListOf<List<String>>()
    private fun reveal(os: HostOs) = FileReveal.of(os) { started += it }

    /** The command line [os] gets for [file]. */
    private fun commandFor(os: HostOs, file: File): List<String> {
        started.clear()
        reveal(os)!!.show(file)
        return started.single()
    }

    /** Paths stay one argument, whatever is in them: nothing here goes through a shell. */
    private val paths = listOf("report.pdf", "map met spaties/verslag 2.pdf", "Überzicht ☕ 日本.csv", "it's \"quoted\" & \$HOME.sh", "-R")

    @Test
    fun windowsSelectsTheFileInExplorer() {
        paths.forEach { name ->
            val file = File("/tmp/dudan reveal", name)
            assertEquals(listOf("explorer.exe", "/select,", file.absolutePath), commandFor(HostOs.Windows, file))
        }
    }

    @Test
    fun macRevealsTheFileInFinderAndNeverOpensIt() {
        paths.forEach { name ->
            val file = File("/tmp/dudan reveal", name)
            assertEquals(listOf("/usr/bin/open", "-R", file.absolutePath), commandFor(HostOs.MacOS, file))
        }
        // Relative paths become absolute, so a name that starts with a dash is never an option.
        assertEquals(File("-a").absolutePath, commandFor(HostOs.MacOS, File("-a")).last())
    }

    @Test
    fun theButtonNamesTheFileManager() {
        val locale = Locale.getDefault()
        fun label(os: HostOs, language: String): String {
            Locale.setDefault(Locale.forLanguageTag(language))
            return runBlocking { getString(reveal(os)!!.label) }
        }
        try {
            assertEquals("Show in folder", label(HostOs.Windows, "en-US"))
            assertEquals("Tonen in map", label(HostOs.Windows, "nl-NL"))
            assertEquals("Show in Finder", label(HostOs.MacOS, "en-US"))
            assertEquals("Toon in Finder", label(HostOs.MacOS, "nl-NL"))
        } finally {
            Locale.setDefault(locale)
        }
    }

    @Test
    fun aSystemWithoutAKnownFileManagerHasNone() = assertNull(reveal(HostOs.Other))

    @Test
    fun aFileManagerThatDoesNotStartIsNoError() {
        listOf(HostOs.Windows, HostOs.MacOS).forEach { os ->
            FileReveal.of(os) { throw IOException("Cannot run program") }!!.show(File("report.pdf"))
        }
    }

    @Test
    fun aSavedFileIsRevealedFromItsCard() = english { folder ->
        val bytes = "a,b\n1,2\n".encodeToByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = OutboundAttachment("work", "i_1", 0, "numbers.csv", "text/csv", bytes.size.toLong(), digest)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(bytes.decodeToString()))
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api = HermesApi(OkHttpClient()) { HermesApi.ServerConfig(server.url("/").toString(), "mock-only") }
            val saves = AttachmentSaves(scope)
            val target = File(folder, "mijn cijfers.csv")
            setContent {
                FixedTheme {
                    CompositionLocalProvider(LocalProfileDir provides folder) {
                        // Both cards show the same save; only the one with a file manager offers to reveal it.
                        listOf(reveal(HostOs.MacOS), null).forEach { reveal ->
                            CompositionLocalProvider(LocalFileReveal provides reveal) { OutboundAttachments(api, "work", listOf(file), saves) }
                        }
                    }
                }
            }
            onAllNodesWithText("Show in Finder").assertCountEquals(0)
            runOnIdle { saves.start(api, file, target) }
            waitForText("Show in Finder")
            onNodeWithText("Show in Finder").performClick()
            assertEquals(target.absolutePath, started.single().last())
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun aVideoIsRevealedFromTheViewer() = english { folder ->
        val overlay = OverlayHost()
        val video = File(folder, "clip one.mp4")
        setContent {
            FixedTheme {
                CompositionLocalProvider(
                    LocalProfileDir provides folder,
                    LocalFileReveal provides reveal(HostOs.MacOS),
                    LocalOverlayHost provides overlay,
                ) {
                    MediaViewer(Media.Video("clip one.mp4") { video }, onClose = {})
                    overlay.Layers()
                }
            }
        }
        waitForText("Show in Finder")
        onNodeWithText("Show in Finder").performClick()
        assertEquals(video.absolutePath, started.single().last())
    }

    /** The theme without asking this machine for its own look. */
    @Composable
    private fun FixedTheme(content: @Composable () -> Unit) =
        CompositionLocalProvider(LocalSystemAppearance provides UnknownAppearance) { DudanTheme(content = content) }

    private fun english(block: ComposeUiTest.(folder: File) -> Unit) {
        val locale = Locale.getDefault()
        val folder = Files.createTempDirectory("dudan reveal").toFile()
        Locale.setDefault(Locale.US)
        try {
            runDesktopComposeUiTest(width = 900, height = 700) { block(folder) }
        } finally {
            Locale.setDefault(locale)
            folder.deleteRecursively()
        }
    }
}
