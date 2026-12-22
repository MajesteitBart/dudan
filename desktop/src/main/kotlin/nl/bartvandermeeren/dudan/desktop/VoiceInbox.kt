package nl.bartvandermeeren.dudan.desktop

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.StandardWatchEventKinds
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.desktop.platform.AppDirs
import nl.bartvandermeeren.dudan.desktop.platform.PlatformFeatures
import nl.bartvandermeeren.dudan.ui.components.ImageCodec

/**
 * Private Windows handoff for one-shot "Ask Dudan" packets (.ask) from a local voice app.
 * No command line, URL handler, or listening socket accepts a prompt.
 */
internal object VoiceInbox {
    // A producer can supply its existing DPAPI protocol label beside the packets.
    private fun entropy(dir: File): ByteArray {
        val label = File(dir, "protocol.txt")
        if (!label.exists()) return "dudan-voice/ask-dudan/v1".toByteArray()
        require(Files.isRegularFile(label.toPath(), LinkOption.NOFOLLOW_LINKS) && label.length() in 1..256)
        return label.readText().trim().also { require(it.isNotEmpty()) }.toByteArray()
    }
    private val name = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private const val TTL = 30_000L
    private val CLEANUP_EXTS = setOf("seen", "ack", "tmp", "claim")

    /** Null where the inbox has no producer, also with a DUDAN_HOME that has a folder for it: then [listen] does nothing. */
    internal fun directory(features: PlatformFeatures = PlatformFeatures.current): File? =
        if (features.voiceInbox) AppDirs.current().voiceInbox else null

    suspend fun listen(accept: suspend (String, PreparedImage) -> Boolean) {
        val dir = directory()?.takeIf { it.isAbsolute } ?: return
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            val lockChannel = runCatching {
                FileChannel.open(
                    File(dir, ".listener.lock").toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
            }.getOrNull()
            val watcher = runCatching {
                FileSystems.getDefault().newWatchService().also { ws ->
                    dir.toPath().register(
                        ws,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.OVERFLOW,
                    )
                }
            }.getOrNull()
            try {
                var lastSweep = 0L
                while (currentCoroutineContext().isActive) {
                    val now = System.currentTimeMillis()
                    val sweep = now - lastSweep > 2_000L
                    if (sweep) lastSweep = now
                    for (file in dir.listFiles().orEmpty()) {
                        val ext = file.extension
                        val stem = file.nameWithoutExtension
                        if (!name.matches(stem)) continue
                        if (ext == "ask") {
                            val claim = claimFile(file) ?: continue
                            launch { processClaimed(dir, stem, claim, accept) }
                        } else if (sweep && ext in CLEANUP_EXTS && now - file.lastModified() > 2 * TTL) {
                            file.delete()
                        }
                    }
                    if (watcher != null) {
                        val key = runCatching { watcher.poll(200, TimeUnit.MILLISECONDS) }.getOrNull()
                        if (key != null) {
                            key.pollEvents()
                            key.reset()
                        }
                    } else {
                        kotlinx.coroutines.delay(50)
                    }
                }
            } finally {
                runCatching { watcher?.close() }
                runCatching { lockChannel?.close() }
            }
        }
    }

    private fun claimFile(file: File): File? {
        val claim = File(file.parentFile, "${file.nameWithoutExtension}.claim")
        return try {
            Files.move(file.toPath(), claim.toPath(), StandardCopyOption.ATOMIC_MOVE)
            claim
        } catch (_: Exception) {
            null
        }
    }

    internal suspend fun receive(file: File, accept: (String, PreparedImage) -> Boolean) {
        val id = file.nameWithoutExtension
        if (!name.matches(id) || file.extension != "ask") return
        val dir = file.parentFile
        val claim = claimFile(file) ?: return
        processClaimed(dir, id, claim) { prompt, image ->
            withContext(Dispatchers.Main.immediate) { accept(prompt, image) }
        }
    }

    private suspend fun processClaimed(
        dir: File,
        id: String,
        claim: File,
        accept: suspend (String, PreparedImage) -> Boolean,
    ) {
        var accepted = false
        try {
            require(Files.isRegularFile(claim.toPath(), LinkOption.NOFOLLOW_LINKS))
            require(claim.length() in 1..12_000_000L)
            val plain = Crypt32Util.cryptUnprotectData(claim.readBytes(), entropy(dir), 1, null)
            val packet = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            require(packet.getValue("id").jsonPrimitive.content == id)
            val created = packet.getValue("created").jsonPrimitive.long
            fun fresh() = System.currentTimeMillis() - created in 0..TTL
            require(fresh())
            val prompt = packet.getValue("prompt").jsonPrimitive.content.trim()
            require(prompt.isNotEmpty())
            val rawJpeg = packet.getValue("jpeg").jsonPrimitive.content
            val decoded = Base64.getDecoder().decode(rawJpeg)
            val image = ImageCodec.prepare(decoded)
            if (!File(dir, "$id.seen").createNewFile()) return
            accepted = fresh() && accept(prompt, image)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Never log a parser exception containing private input.
        } finally {
            claim.delete()
            writeAckAtomic(dir, id, if (accepted) "accepted" else "rejected")
        }
    }

    private fun writeAckAtomic(dir: File, id: String, value: String) {
        runCatching {
            val tmp = File(dir, "$id.ack.tmp")
            tmp.writeText(value)
            Files.move(
                tmp.toPath(),
                File(dir, "$id.ack").toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.onFailure {
            runCatching { File(dir, "$id.ack").writeText(value) }
        }
    }
}
