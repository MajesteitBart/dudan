package nl.bartvandermeeren.dudan.desktop.platform

import java.io.File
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
