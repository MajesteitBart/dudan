package nl.bartvandermeeren.dudan.desktop.platform

/**
 * What dudan can do on this system. Live, the voice inbox and screen replay need parts that exist only for
 * Windows (the Live helper, DPAPI packets), and reading aloud needs a voice library, which the build has for
 * Windows and macOS. Where one is missing the feature is off: not started and not offered. A saved setting
 * for it stays as it is and does nothing.
 *
 * Calls with Clark and the video shared in them don't need Live, but WebRTC's native library, which dudan
 * ships only for Windows, and Win32 for the windows they share. So they have a flag of their own.
 */
data class PlatformFeatures(
    val live: Boolean,
    val readAloud: Boolean,
    val voiceInbox: Boolean,
    val screenReplay: Boolean,
    val calls: Boolean,
) {
    companion object {
        val current: PlatformFeatures by lazy { of(HostOs.current) }

        fun of(os: HostOs): PlatformFeatures {
            val windows = os == HostOs.Windows
            return PlatformFeatures(live = windows, readAloud = windows || os == HostOs.MacOS, voiceInbox = windows, screenReplay = windows, calls = windows)
        }
    }
}
