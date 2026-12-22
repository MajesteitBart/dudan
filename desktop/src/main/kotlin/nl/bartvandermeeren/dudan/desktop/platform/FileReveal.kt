package nl.bartvandermeeren.dudan.desktop.platform

import androidx.compose.runtime.staticCompositionLocalOf
import java.io.File

/** Shows a file in the system's file manager, selected. It doesn't open the file: what the agent made isn't run. */
interface FileReveal {
    fun show(file: File)

    companion object {
        val current: FileReveal? by lazy { of(HostOs.current) }

        /** Null where dudan knows no file manager to ask. [start] runs a command line; a test only looks at it. */
        fun of(os: HostOs, start: (List<String>) -> Unit = { ProcessBuilder(it).start() }): FileReveal? = when (os) {
            HostOs.Windows -> Explorer(start)
            HostOs.MacOS -> Finder(start)
            HostOs.Other -> null
        }
    }
}

/** What the buttons use. Without one they stay away. */
val LocalFileReveal = staticCompositionLocalOf { FileReveal.current }

private class Explorer(private val start: (List<String>) -> Unit) : FileReveal {
    override fun show(file: File) {
        runCatching { start(listOf("explorer.exe", "/select,", file.absolutePath)) }
    }
}

private class Finder(private val start: (List<String>) -> Unit) : FileReveal {
    /** -R reveals; without it `open` would run a script or an app. */
    override fun show(file: File) {
        runCatching { start(listOf("/usr/bin/open", "-R", file.absolutePath)) }
    }
}
