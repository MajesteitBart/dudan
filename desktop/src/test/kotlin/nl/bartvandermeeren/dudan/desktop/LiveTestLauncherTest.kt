package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiveTestLauncherTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun smokeChecksInstalledPayloadWithoutOpeningEitherProfile() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val exe = temp.newFile("Dudan Live Test.exe")
        val helper = File(temp.newFolder("app"), "dudan-live-helper.exe")
        val stable = File(temp.root, "stable")
        val local = File(temp.root, "local")
        val classpath = System.getProperty("java.class.path")
        val argFile = temp.newFile("classpath.txt")
        argFile.writeText("-cp \"" + classpath.replace('\\', '/') + "\"")
        fun smoke(version: String): Int {
            val child = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java.exe").path,
                "@$argFile", "-Djava.awt.headless=true", "-Djpackage.app-path=$exe",
                "-Djpackage.app-version=1.2.3", LiveTestLauncher::class.java.name, "--live-test-smoke", version,
            ).apply {
                environment()["LOCALAPPDATA"] = local.path
                environment()["DUDAN_HOME"] = stable.path
                environment()["DUDAN_LIVE_HELPER"] = exe.path
                inheritIO()
            }.start()
            assertTrue(child.waitFor(15, TimeUnit.SECONDS))
            return child.exitValue()
        }
        assertEquals(1, smoke("1.2.3"))
        javaClass.getResourceAsStream("/native/${helper.name}")!!.use { helper.writeBytes(it.readBytes()) }
        assertEquals(0, smoke("1.2.3"))
        assertEquals(1, smoke("1.2.4"))
        helper.appendText("corrupt")
        assertEquals(1, smoke("1.2.3"))
        assertFalse(stable.exists())
        assertFalse(local.exists())
    }
}
