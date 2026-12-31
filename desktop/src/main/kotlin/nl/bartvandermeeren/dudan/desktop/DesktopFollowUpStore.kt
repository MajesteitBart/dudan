package nl.bartvandermeeren.dudan.desktop

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.FollowUpImages
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore
import nl.bartvandermeeren.dudan.openui.CardChoices

/** DPAPI-encrypted follow-ups, card choices and draft text, separated by account and chat. Never stores the bearer. */
class DesktopFollowUpStore(private val dir: File) : FollowUpStore {
    @Serializable
    private data class Stored(
        val queues: Map<String, String> = emptyMap(),
        val drafts: Map<String, String> = emptyMap(),
        val cards: Map<String, String> = emptyMap(),
    )

    private val file = File(dir, "followups.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    @Volatile var account: String? = null
    @Volatile private var stored: Stored = load()
    @Volatile private var dirty = false

    private fun load(): Stored = runCatching { json.decodeFromString<Stored>(file.readText()) }.getOrElse { Stored() }

    private fun key(session: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$account\n$session".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun draftKey(session: String): String? = account?.let { "draft:" + key(session) }

    fun readDraft(key: String): String = stored.drafts[key]?.let(::unprotect).orEmpty()

    /** Updates the in-memory draft immediately so rapid chat switches always see the latest edit. */
    @Synchronized
    fun stageDraft(key: String, text: String) {
        val next = if (text.isBlank()) stored.copy(drafts = stored.drafts - key)
        else stored.copy(drafts = stored.drafts + (key to protect(text)))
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

    /** Removes the queue, card and draft entries for a deleted chat. */
    @Synchronized
    fun forget(sessionId: String) {
        val k = key(sessionId)
        val dk = "draft:$k"
        val next = stored.copy(queues = stored.queues - k, drafts = stored.drafts - dk - "$dk:reply", cards = stored.cards - k)
        if (next != stored) {
            stored = next
            dirty = true
            flush()
        }
    }

    override fun read(sessionId: String): FollowUpQueue? {
        val blob = stored.queues[key(sessionId)] ?: return null
        val plain = unprotect(blob)
        if (plain.isEmpty()) return null
        return runCatching { json.decodeFromString<FollowUpQueue>(plain) }.getOrNull()
    }

    @Synchronized
    override fun write(sessionId: String, queue: FollowUpQueue): Boolean = runCatching {
        val k = key(sessionId)
        val next = if (queue.isEmpty && queue.runId == null) {
            stored.copy(queues = stored.queues - k)
        } else {
            val encoded = json.encodeToString(FollowUpQueue.serializer(), queue)
            stored.copy(queues = stored.queues + (k to protect(encoded)))
        }
        if (next == stored && !dirty) true else persist(next)
    }.getOrDefault(false)

    override fun readCards(sessionId: String): Map<String, CardChoices> {
        val plain = stored.cards[key(sessionId)]?.let(::unprotect).orEmpty()
        return runCatching { json.decodeFromString<Map<String, CardChoices>>(plain) }.getOrDefault(emptyMap())
    }

    @Synchronized
    override fun writeCards(sessionId: String, cards: Map<String, CardChoices>): Boolean = runCatching {
        val k = key(sessionId)
        val next = stored.copy(cards = if (cards.isEmpty()) stored.cards - k else stored.cards + (k to protect(json.encodeToString(cards))))
        if (next == stored && !dirty) true else persist(next)
    }.getOrDefault(false)

    override fun images(sessionId: String) = FollowUpImages(
        File(File(dir, "followup-photos"), key(sessionId)),
        seal = { Crypt32Util.cryptProtectData(it) },
        open = { runCatching { Crypt32Util.cryptUnprotectData(it) }.getOrNull() },
    )

    @Synchronized
    fun flush(): Boolean = if (!dirty) true else persist(stored)

    private fun persist(snapshot: Stored): Boolean = runCatching {
        dir.mkdirs()
        val temp = File(dir, "followups.json.tmp")
        try {
            temp.writeText(json.encodeToString(Stored.serializer(), snapshot))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
        stored = snapshot
        dirty = false
        true
    }.getOrDefault(false)

    private companion object {
        fun protect(plain: String): String =
            if (plain.isEmpty()) "" else Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(plain.toByteArray(Charsets.UTF_8)))

        fun unprotect(stored: String): String =
            if (stored.isEmpty()) "" else runCatching { String(Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(stored)), Charsets.UTF_8) }.getOrDefault("")
    }
}
