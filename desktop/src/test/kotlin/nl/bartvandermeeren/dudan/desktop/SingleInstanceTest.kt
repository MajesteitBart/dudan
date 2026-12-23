package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import nl.bartvandermeeren.dudan.desktop.platform.AppDirs
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SingleInstanceTest {
    private fun freePort() = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    @Test
    fun aSecondStartShowsTheFirstAndStops() {
        val port = freePort()
        val shown = CountDownLatch(1)
        val first = SingleInstance("bart|", port) { shown.countDown() }
        try {
            assertTrue(first.claim())
            assertFalse(SingleInstance("bart|", port) {}.claim())
            assertTrue("the first dudan was asked to show itself", shown.await(2, TimeUnit.SECONDS))
        } finally {
            first.release()
        }
    }

    @Test
    fun anotherProgramOnThePortDoesNotKeepDudanFromStarting() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { stranger ->
            // It accepts the connection but never answers as dudan would.
            assertTrue(SingleInstance("bart|", stranger.localPort) {}.claim())
        }
    }

    @Test
    fun eachAccountAndProfileIsADudanOfItsOwn() {
        val installed = SingleInstance.identityOf("Bart", null)
        val folder = File("build", "dudan-dev")
        val profile = SingleInstance.identityOf("Bart", folder.path)
        assertTrue(profile != installed)
        assertTrue(SingleInstance.identityOf("Sanne", null) != installed)
        // The same folder, written another way, is the same profile, and a blank one is none.
        assertTrue(profile == SingleInstance.identityOf("bart", folder.absolutePath.uppercase()))
        assertTrue(installed == SingleInstance.identityOf("Bart", " "))
        assertTrue(SingleInstance.portFor(installed) in 48652 until 49652)
    }

    @Test
    fun aWindowsProfileIsTheSameWithEitherSlash() {
        assumeTrue(HostOs.current == HostOs.Windows)
        assertTrue(SingleInstance.identityOf("Bart", "E:/tmp/dudan-dev") == SingleInstance.identityOf("bart", "e:\\TMP\\dudan-dev"))
    }

    @Test
    fun anotherAccountsDudanOnThePortIsNotThisOne() {
        val port = freePort()
        var shown = false
        val other = SingleInstance("sanne|", port) { shown = true }
        try {
            assertTrue(other.claim())
            // Bart's dudan finds Sanne's on the port, which doesn't answer him, so his runs.
            assertTrue(SingleInstance("bart|", port) {}.claim())
            Thread.sleep(200)
            assertFalse("the other account's dudan was asked to show itself", shown)
        } finally {
            other.release()
        }
    }

    @Test
    fun aLinkToAProfileFolderIsTheSameDudan() {
        val root = Files.createTempDirectory("dudan-instance").toFile()
        try {
            // Before the first save there is no folder yet, only the one it will be in.
            val folder = File(root, "Library/Application Support/dudan").apply { parentFile.mkdirs() }
            val link = File(root, "link")
            // Not every Windows account may make links. The other paths count there too.
            val linked = runCatching { Files.createSymbolicLink(link.toPath(), folder.toPath().parent) }.isSuccess
            fun started(home: File?) = AppDirs(HostOs.MacOS, { name -> home?.path.takeIf { name == "DUDAN_HOME" } }, userHome = root.path).profile
            // Without DUDAN_HOME, then with it, on the default folder itself and through a link.
            val default = started(null)
            val others = listOfNotNull(started(folder), if (linked) started(File(link, "dudan")) else null)
            val identity = SingleInstance.identityOf("Bart", default)
            others.forEach { assertEquals(identity, SingleInstance.identityOf("bart", it)) }
            assertTrue(folder.mkdir())
            (others + default + started(File(folder, "../dudan"))).forEach { assertEquals(identity, SingleInstance.identityOf("bart", it)) }
            others.flatMap { listOf(default to it, it to default) }.forEach { (first, second) ->
                val port = freePort()
                val shown = CountDownLatch(1)
                val running = SingleInstance(SingleInstance.identityOf("Bart", first), port) { shown.countDown() }
                try {
                    assertTrue(running.claim())
                    assertFalse("$second after $first", SingleInstance(SingleInstance.identityOf("Bart", second), port) {}.claim())
                    assertTrue(shown.await(2, TimeUnit.SECONDS))
                } finally {
                    running.release()
                }
            }
            assertNotEquals(identity, SingleInstance.identityOf("Bart", File(folder.parentFile, "dudan2")))
            assertNotEquals(identity, SingleInstance.identityOf("Sanne", folder))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theFolderDecidesEverywhereButOnWindows() {
        val user = System.getProperty("user.name")
        val home = System.getenv("DUDAN_HOME")
        val expected = if (HostOs.current == HostOs.Windows) SingleInstance.identityOf(user, home) else SingleInstance.identityOf(user, AppDirs.current().profile)
        assertEquals(expected, SingleInstance.defaultIdentity())
        // What a running Windows dudan answers to, and where.
        assertEquals("bart|", SingleInstance.identityOf("Bart", null))
        assertEquals("bart|" + File("Dev").absolutePath.lowercase(), SingleInstance.identityOf("Bart", "Dev"))
        assertEquals(48711, SingleInstance.portFor("bart|"))
    }
}
