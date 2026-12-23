package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore
import nl.bartvandermeeren.dudan.desktop.secrets.SecretProtector
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException
import nl.bartvandermeeren.dudan.desktop.secrets.protectText
import nl.bartvandermeeren.dudan.desktop.secrets.unprotectText

/** Encrypted follow-ups and draft text, separated by account and chat. Never stores the bearer. */
class DesktopFollowUpStore(private val dir: File, private val secrets: SecretProtector = SecretProtector.system(dir)) : FollowUpStore {
    @Serializable
    private data class Stored(
        val queues: Map<String, String> = emptyMap(),
        val drafts: Map<String, String> = emptyMap(),
    )

    private val file = File(dir, "followups.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    @Volatile var account: String? = null
    @Volatile private var stored: Stored = load()
    @Volatile private var dirty = false

    /** Drafts and queues that couldn't be encrypted, by their key in the file: in memory until [flush] can save them. */
    private val unsaved = ConcurrentHashMap<String, String>()
    private val unsavedQueues = ConcurrentHashMap<String, String>()

    private fun load(): Stored = runCatching { json.decodeFromString<Stored>(file.readText()) }.getOrElse { Stored() }

    private fun key(session: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$account\n$session".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun draftKey(session: String): String? = account?.let { "draft:" + key(session) }

    /**
     * Null when [text] can't be encrypted now. Typing and a running turn call this, so they go on without it, and
     * the text never reaches the file as it is. It waits in memory, and every [flush] tries again. Until one
     * succeeds the file keeps the last draft it has, but no queue, because after a restart an older one could send
     * a message again.
     */
    private fun protect(text: String): String? = try {
        secrets.protectText(text)
    } catch (_: SecretStoreException) {
        null
    }

    fun readDraft(key: String): String = unsaved[key] ?: stored.drafts[key]?.let(secrets::unprotectText).orEmpty()

    /** Updates the in-memory draft immediately so rapid chat switches always see the latest edit. */
    @Synchronized
    fun stageDraft(key: String, text: String) {
        val next = if (text.isBlank()) stored.copy(drafts = stored.drafts - key) else {
            val blob = protect(text)
            if (blob == null) {
                unsaved[key] = text
                return
            }
            stored.copy(drafts = stored.drafts + (key to blob))
        }
        unsaved.remove(key)
        if (next != stored) {
            stored = next
            dirty = true
        }
    }

    @Synchronized
    fun writeDraft(key: String, text: String) {
        stageDraft(key, text)
        flush()
    }

    /** Removes both queue and draft entries for a deleted chat. */
    @Synchronized
    fun forget(sessionId: String) {
        val k = key(sessionId)
        val dk = "draft:$k"
        unsaved.remove(dk)
        unsavedQueues.remove(k)
        val next = stored.copy(queues = stored.queues - k, drafts = stored.drafts - dk)
        if (next != stored) {
            stored = next
            dirty = true
            flush()
        }
    }

    override fun read(sessionId: String): FollowUpQueue? {
        val k = key(sessionId)
        val plain = unsavedQueues[k] ?: secrets.unprotectText(stored.queues[k] ?: return null)
        if (plain.isEmpty()) return null
        return runCatching { json.decodeFromString<FollowUpQueue>(plain) }.getOrNull()
    }

    @Synchronized
    override fun write(sessionId: String, queue: FollowUpQueue) {
        val k = key(sessionId)
        unsavedQueues.remove(k)
        val next = if (queue.isEmpty && queue.runId == null) {
            stored.copy(queues = stored.queues - k)
        } else {
            val encoded = json.encodeToString(FollowUpQueue.serializer(), queue)
            val blob = protect(encoded)
            if (blob == null) unsavedQueues[k] = encoded
            stored.copy(queues = blob?.let { stored.queues + (k to it) } ?: (stored.queues - k))
        }
        if (next != stored) {
            stored = next
            dirty = true
            flush()
        }
    }

    /** Another try for what couldn't be encrypted before, so it is saved once that works again and not only at its next edit. */
    private fun retryUnsaved() {
        if (unsaved.isEmpty() && unsavedQueues.isEmpty()) return
        var next = stored
        unsaved.forEach { (key, text) -> protect(text)?.let { next = next.copy(drafts = next.drafts + (key to it)); unsaved.remove(key) } }
        unsavedQueues.forEach { (key, queue) -> protect(queue)?.let { next = next.copy(queues = next.queues + (key to it)); unsavedQueues.remove(key) } }
        if (next != stored) {
            stored = next
            dirty = true
        }
    }

    @Synchronized
    fun flush() {
        retryUnsaved()
        if (!dirty) return
        val snapshot = stored
        runCatching {
            dir.mkdirs()
            val temp = File(dir, "followups.json.tmp")
            temp.writeText(json.encodeToString(Stored.serializer(), snapshot))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            dirty = false
        }
    }
}
