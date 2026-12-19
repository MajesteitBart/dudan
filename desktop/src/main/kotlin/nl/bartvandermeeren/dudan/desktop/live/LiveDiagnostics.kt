package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Best-effort, bounded milestone log. Only fixed event names and numbers go to disk. */
internal class LiveDiagnostics(scope: CoroutineScope, folder: File) {
    private val pending = Channel<String>(256, BufferOverflow.DROP_OLDEST)

    init {
        scope.launch(Dispatchers.IO) {
            val current = folder.resolve("live-timing.log")
            val previous = folder.resolve("live-timing.previous.log")
            for (line in pending) {
                runCatching {
                    folder.mkdirs()
                    if (current.length() >= 256 * 1024) {
                        Files.move(current.toPath(), previous.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    current.appendText(line)
                }
            }
        }
    }

    fun event(name: String) {
        if (name.length <= 100 && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-_" }) {
            pending.trySend("${Instant.now()} $name\n")
        }
    }

    fun timing(sample: SixClockSample) {
        with(sample) {
            pending.trySend(
                "${Instant.ofEpochMilli(tsMs)} turn stt=$sttMs capture=$captureMs decision=$decisionMs " +
                    "token=$firstTokenMs action=$firstActionMs total=$totalMs steps=$commandsRun\n",
            )
        }
    }
}
