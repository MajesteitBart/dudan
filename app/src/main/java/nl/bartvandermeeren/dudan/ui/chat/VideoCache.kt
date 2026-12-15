package nl.bartvandermeeren.dudan.ui.chat

import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.data.UploadClient

/** Uploaded files have no download route. Keep only recent videos sent here, scoped to the account
 * and chat. A transcript path is an opaque key, never a playable URI or a local filename. */
internal class VideoCache(private val dir: File, private val budget: Long = 384L * 1024 * 1024) {
    private fun prefix(account: String, session: String) = PushWakes.sha256("${account.length}:$account$session") + "-"

    private fun entry(account: String, session: String, path: String) =
        File(dir, prefix(account, session) + PushWakes.sha256(path) + ".video")

    @Synchronized
    fun forget(account: String, session: String) {
        val chat = prefix(account, session)
        dir.listFiles()?.filter { it.name.startsWith(chat) }?.forEach { it.delete() }
    }

    fun find(account: String, session: String, path: String): File? =
        findDigest(account, session, PushWakes.sha256(path))

    fun findDigest(account: String, session: String, digest: String): File? {
        if (!digest.matches(Regex("[a-f0-9]{64}"))) return null
        return File(dir, prefix(account, session) + digest + ".video").takeIf { it.isFile }
    }

    // Mirror bytes as the uploader reads them, including retries. Cache failures never fail an upload.
    inner class Capture(private val source: UploadClient.Source) : UploadClient.Source by source {
        private var temp: File? = null
        private var disabled = false

        override fun open(offset: Long): InputStream {
            val stream = source.open(offset)
            if (disabled) return stream
            val out = runCatching {
                val file = temp ?: newTemp(size).also { temp = it }
                check(file.length() >= offset)
                RandomAccessFile(file, "rw").apply { seek(offset) }
            }.getOrNull() ?: run { discard(); return stream }
            return object : FilterInputStream(stream) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(bytes, off, len)
                    if (n > 0 && !disabled) runCatching { out.write(bytes, off, n) }.onFailure { discard() }
                    return n
                }

                override fun close() {
                    runCatching { out.close() }.onFailure { discard() }
                    super.close()
                }
            }
        }

        fun discard() {
            disabled = true
            temp?.delete()
            temp = null
        }

        fun commit(account: String, session: String, path: String) {
            val file = temp ?: return
            try {
                if (file.length() == size && size <= budget) publish(file, entry(account, session, path))
            } finally {
                discard()
            }
        }
    }

    private var swept = false

    @Synchronized
    private fun newTemp(size: Long): File {
        dir.mkdirs()
        if (!swept) {
            dir.listFiles()?.filter { it.extension == "part" }?.forEach { it.delete() }
            swept = true
        }
        check(size in 1..budget && dir.usableSpace > size + 32L * 1024 * 1024)
        return File.createTempFile("video", ".part", dir)
    }

    @Synchronized
    private fun publish(file: File, target: File) {
        if (!file.renameTo(target)) return
        var remaining = budget - target.length()
        for (old in dir.listFiles().orEmpty().filter { it != target && it.extension == "video" }.sortedByDescending { it.lastModified() }) {
            if (old.length() <= remaining) remaining -= old.length() else old.delete()
        }
    }
}
