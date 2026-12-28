package nl.bartvandermeeren.dudan.chat

import java.io.File
import java.io.IOException

/**
 * The photos waiting in one chat's queue, each encrypted in a file of its own. The queue only names them. An instance
 * stays with the account it was made for, so a slow write can't end up with another account. Not for the main thread.
 */
class FollowUpImages(
    private val dir: File,
    private val seal: (ByteArray) -> ByteArray,
    private val open: (ByteArray) -> ByteArray?,
) {
    private fun file(id: String): File {
        require(name.matches(id))
        return File(dir, id)
    }

    /** The photo is whole on disk when this returns, or it throws. */
    fun write(id: String, bytes: ByteArray) {
        val target = file(id)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Can't save the photo.")
        val part = File(dir, "$id.part")
        try {
            part.outputStream().use { out ->
                out.write(seal(bytes))
                out.fd.sync()
            }
            if (!part.renameTo(target)) throw IOException("Can't save the photo.")
        } finally {
            part.delete()
        }
    }

    fun read(id: String): ByteArray? = runCatching { open(file(id).readBytes()) }.getOrNull()

    fun delete(ids: Set<String>) {
        ids.forEach { file(it).delete() }
        dir.delete() // Only goes once it's empty.
    }

    /** Clears what a crash left behind. A photo of the last hour may belong to a message on its way into the queue. */
    fun sweep(keep: Set<String>, now: Long = System.currentTimeMillis()) {
        dir.listFiles()?.filter { it.name !in keep && it.lastModified() < now - 60 * 60_000L }?.forEach { it.delete() }
    }

    fun clear() {
        dir.deleteRecursively()
    }

    private companion object {
        val name = Regex("[\\w-]{1,64}")
    }
}
