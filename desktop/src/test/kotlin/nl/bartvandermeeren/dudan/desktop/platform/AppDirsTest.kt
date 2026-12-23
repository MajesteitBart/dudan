package nl.bartvandermeeren.dudan.desktop.platform

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppDirsTest {
    private val roaming = """C:\Users\bart\AppData\Roaming"""
    private val local = """C:\Users\bart\AppData\Local"""

    private fun dirs(os: HostOs, userHome: String, live: String?, vararg env: Pair<String, String>) =
        AppDirs(os, mapOf(*env)::get, userHome, live?.let(::File))

    /** The strings are what the code before AppDirs gave, written out. A Mac or Linux joins the last part with a slash. */
    private fun windows(profile: String, voices: String, inbox: String?, helper: String, vararg env: Pair<String, String>, live: String? = null) {
        val dirs = dirs(HostOs.Windows, """C:\Users\bart""", live, *env)
        fun File.windowsPath() = path.replace('/', '\\')
        val case = "$live ${env.toList()}"
        assertEquals(case, profile, dirs.profile.windowsPath())
        assertEquals(case, voices, dirs.voices.windowsPath())
        assertEquals(case, inbox, dirs.voiceInbox?.windowsPath())
        assertEquals(case, helper, dirs.helperBin?.windowsPath())
    }

    @Test
    fun windowsPathsStayWhereExistingProfilesHaveThem() {
        val set = arrayOf("APPDATA" to roaming, "LOCALAPPDATA" to local)
        windows("""$roaming\dudan""", """$local\dudan-voices""", """$local\dudan-voice""", """$local\dudan\bin""", *set)
        // Folders moved to another drive.
        windows("""D:\Roam\dudan""", """E:\Loc\dudan-voices""", """E:\Loc\dudan-voice""", """E:\Loc\dudan\bin""", "APPDATA" to """D:\Roam""", "LOCALAPPDATA" to """E:\Loc""")
        // Missing, the profile, voices and helper fall back to the account's folder. The inbox has no fallback.
        windows("""$roaming\dudan""", """$local\dudan-voices""", null, """$local\dudan\bin""")
        windows("""$roaming\dudan""", """$local\dudan-voices""", """ \dudan-voice""", """$local\dudan\bin""", "APPDATA" to " ", "LOCALAPPDATA" to " ")

        // DUDAN_HOME holds everything except the helper; a blank one is none.
        val home = "DUDAN_HOME" to """E:\tmp\dudan-dev"""
        windows("""E:\tmp\dudan-dev""", """E:\tmp\dudan-dev\voices""", """E:\tmp\dudan-dev\voice-inbox""", """$local\dudan\bin""", *set, home)
        windows("""E:\tmp\dudan-dev""", """E:\tmp\dudan-dev\voices""", """E:\tmp\dudan-dev\voice-inbox""", """$local\dudan\bin""", home)
        windows("""$roaming\dudan""", """$local\dudan-voices""", """$local\dudan-voice""", """$local\dudan\bin""", *set, "DUDAN_HOME" to " ")

        // The Live Test never adopts an inherited DUDAN_HOME.
        val live = """$local\Dudan Live Test"""
        windows(live, """$live\voices""", """$live\voice-inbox""", """$local\dudan\bin""", *set, home, live = live)
    }

    @Test
    fun aMacKeepsItsFilesInApplicationSupport() {
        // Windows' variables mean nothing here, even when something sets them.
        val mac = dirs(HostOs.MacOS, "/Users/bart", null, "APPDATA" to roaming, "LOCALAPPDATA" to local, "XDG_CONFIG_HOME" to "/x")
        assertEquals(File("/Users/bart/Library/Application Support/dudan"), mac.profile)
        assertEquals(File("/Users/bart/Library/Application Support/dudan/voices"), mac.voices)
        assertNull(mac.voiceInbox)
        assertNull(mac.helperBin)
        assertNull(mac.localAppData)

        val test = dirs(HostOs.MacOS, "/Users/bart", null, "DUDAN_HOME" to "/tmp/dudan-dev")
        assertEquals(File("/tmp/dudan-dev"), test.profile)
        assertEquals(File("/tmp/dudan-dev/voices"), test.voices)
    }

    @Test
    fun otherSystemsFollowXdg() {
        assertEquals(File("/home/bart/.config/dudan"), dirs(HostOs.Other, "/home/bart", null).profile)
        assertEquals(File("/home/bart/.config/dudan"), dirs(HostOs.Other, "/home/bart", null, "XDG_CONFIG_HOME" to " ").profile)
        assertEquals(File("/home/bart/.config/dudan"), dirs(HostOs.Other, "/home/bart", null, "XDG_CONFIG_HOME" to "config").profile)
        // Absolute for the system the test runs on: on Windows "/x" has no drive, so it would count as relative.
        val xdg = File("xdg").absoluteFile
        assertEquals(File(xdg, "dudan/voices"), dirs(HostOs.Other, "/home/bart", null, "XDG_CONFIG_HOME" to xdg.path).voices)
    }

    @Test
    fun theSystemIsReadFromItsJavaName() {
        assertEquals(HostOs.Windows, HostOs.of("Windows 11"))
        assertEquals(HostOs.MacOS, HostOs.of("Mac OS X"))
        assertEquals(HostOs.Other, HostOs.of("Linux"))
    }
}
