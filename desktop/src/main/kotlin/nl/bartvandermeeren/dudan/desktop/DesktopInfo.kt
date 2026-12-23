package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.chat.TurnInstructions
import nl.bartvandermeeren.dudan.desktop.platform.HostOs

object DesktopInfo {
    /** The installer's version (jpackage sets it); "dev" when run from Gradle. */
    val version: String = System.getProperty("jpackage.app-version")?.takeIf { it.isNotBlank() } ?: "dev"

    /** The app's name on this system, at the bottom of Settings. */
    fun appName(os: HostOs = HostOs.current): String = when (os) {
        HostOs.Windows -> "dudan for Windows"
        HostOs.MacOS -> "dudan for Mac"
        HostOs.Other -> "dudan"
    }

    /** What every turn tells the agent the user is on. */
    fun computer(os: HostOs = HostOs.current): String = when (os) {
        HostOs.Windows -> TurnInstructions.WINDOWS_PC
        HostOs.MacOS -> "Mac"
        HostOs.Other -> "computer"
    }
}
