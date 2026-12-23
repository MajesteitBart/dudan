package nl.bartvandermeeren.dudan.desktop.platform

/** The system dudan runs on. Whatever differs per system asks this; only ChatGptOAuth still reads os.name itself. */
enum class HostOs {
    Windows, MacOS, Other;

    companion object {
        val current: HostOs by lazy { of(System.getProperty("os.name").orEmpty()) }

        fun of(osName: String): HostOs {
            val name = osName.lowercase()
            return when {
                name.startsWith("windows") -> Windows
                name.startsWith("mac") || name.startsWith("darwin") -> MacOS
                else -> Other
            }
        }
    }
}
