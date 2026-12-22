package nl.bartvandermeeren.dudan.desktop.platform

/**
 * What dudan can do on this system. Live, reading aloud, the voice inbox and screen replay need parts that
 * exist only for Windows (the Live helper, the packaged voice library, DPAPI packets), so elsewhere they
 * are off: not started and not offered. A saved setting for one stays as it is and does nothing.
 */
data class PlatformFeatures(val live: Boolean, val readAloud: Boolean, val voiceInbox: Boolean, val screenReplay: Boolean) {
    companion object {
        val current: PlatformFeatures by lazy { of(HostOs.current) }

        fun of(os: HostOs): PlatformFeatures {
            val windows = os == HostOs.Windows
            return PlatformFeatures(live = windows, readAloud = windows, voiceInbox = windows, screenReplay = windows)
        }
    }
}
