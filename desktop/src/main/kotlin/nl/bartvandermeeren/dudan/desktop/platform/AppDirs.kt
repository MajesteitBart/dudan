package nl.bartvandermeeren.dudan.desktop.platform

import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.text.Normalizer
import nl.bartvandermeeren.dudan.desktop.LiveTestLauncher

/**
 * Where a profile keeps its files: in the Live Test profile, else in a non-blank DUDAN_HOME, else where [os]
 * keeps an app's files. It works from the values it is given, so a test can check every system's paths on any
 * machine. A folder only Windows has is null elsewhere, and whoever asks for it then has nothing to do.
 */
internal class AppDirs(
    private val os: HostOs,
    // A lookup and not a map: on Windows, System.getenv(name) ignores case and the map from System.getenv() doesn't.
    private val env: (String) -> String?,
    private val userHome: String = System.getProperty("user.home"),
    liveTest: File? = null,
) {
    /** The one folder that holds everything of a Live Test or DUDAN_HOME profile. */
    private val home: File? = liveTest ?: text("DUDAN_HOME")?.let(::File)

    /** Settings, drafts, chat marks, and the temporary copies of returned files under cache/. */
    val profile: File
        get() = home ?: when (os) {
            HostOs.Windows -> File(text("APPDATA") ?: (userHome + "\\AppData\\Roaming"), "dudan")
            HostOs.MacOS -> File(userHome, "Library/Application Support/dudan")
            // A relative XDG_CONFIG_HOME is invalid by its own rules, and would make the profile depend on where dudan was started.
            HostOs.Other -> File(text("XDG_CONFIG_HOME")?.takeIf { File(it).isAbsolute } ?: "$userHome/.config", "dudan")
        }

    /**
     * The voice models: hundreds of megabytes that shouldn't roam with a Windows profile, so there they go under
     * %LOCALAPPDATA%, beside the folder the installer owns.
     */
    val voices: File
        get() = if (home == null && os == HostOs.Windows) File(localOrDefault, "dudan-voices") else File(profile, "voices")

    /** Where the Windows helper for Dudan Live is unpacked, the same one for every profile. */
    val helperBin: File? get() = if (os == HostOs.Windows) File(localOrDefault, "dudan\\bin") else null

    /** Where a local voice app leaves its questions. */
    val voiceInbox: File? get() = home?.let { File(it, "voice-inbox") } ?: localAppData?.let { File(it, "dudan-voice") }

    /** %LOCALAPPDATA% itself, for what has no other place to go: null when it's missing, as it is off Windows. */
    val localAppData: File? get() = if (os == HostOs.Windows) env("LOCALAPPDATA")?.let(::File) else null

    private val localOrDefault: String get() = text("LOCALAPPDATA") ?: (userHome + "\\AppData\\Local")

    private fun text(name: String): String? = env(name)?.takeIf { it.isNotBlank() }

    companion object {
        /** Read anew each time: the Live Test launcher sets its profile after classes have loaded. */
        fun current() = AppDirs(HostOs.current, System::getenv, liveTest = LiveTestLauncher.home)
    }
}

/**
 * The one name of [folder], however it is reached: its path without symbolic links and in the spelling on disk. The
 * settings make their folder at the first save, so the part that doesn't exist yet keeps its name, which is the path it
 * will have. Anything else that can't be followed, such as a link to a disk that isn't there, is an [java.io.IOException]:
 * its raw path would be a second name.
 */
internal fun realName(folder: File): String =
    // macOS treats both ways to write "ü" as one name, but not every JDK does.
    Normalizer.normalize(realPath(folder.toPath().toAbsolutePath()).toString(), Normalizer.Form.NFC)

private fun realPath(path: Path): Path = try {
    path.toRealPath()
} catch (e: NoSuchFileException) {
    val parent = path.parent
    if (parent == null || Files.isSymbolicLink(path)) throw e
    realPath(parent).resolve(path.fileName).normalize()
}
