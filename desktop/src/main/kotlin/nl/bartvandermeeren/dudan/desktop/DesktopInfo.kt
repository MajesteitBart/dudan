package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.chat.TurnInstructions
import nl.bartvandermeeren.dudan.desktop.platform.HostOs

object DesktopInfo {
    val version: String = version(HostOs.current, System.getProperty("jpackage.app-version"), System.getProperty("dudan.version"))

    /**
     * The [installed] app's version (jpackage sets it); "dev" when run from Gradle. A Mac app has to count higher than
     * dudan does, so its build passes the real number as [product]. A Gradle run on a Mac gets that too and stays "dev".
     * Other systems ignore [product].
     */
    internal fun version(os: HostOs, installed: String?, product: String?): String = when {
        installed.isNullOrBlank() -> "dev"
        os == HostOs.MacOS && !product.isNullOrBlank() -> product
        else -> installed
    }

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
