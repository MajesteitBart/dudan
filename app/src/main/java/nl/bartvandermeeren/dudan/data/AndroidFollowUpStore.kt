package nl.bartvandermeeren.dudan.data

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.FollowUpImages
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore
import nl.bartvandermeeren.dudan.openui.CardChoices

/** Encrypted follow-ups, card choices and draft text, separated by account and chat. Never store the bearer. */
internal class AndroidFollowUpStore(
    private val prefs: SharedPreferences,
    private val photos: File,
    private val encryptText: (String) -> String = SecretBox::encrypt,
    private val decryptText: (String) -> String? = SecretBox::decrypt,
    private val sealBytes: (ByteArray) -> ByteArray = SecretBox::seal,
    private val openBytes: (ByteArray) -> ByteArray? = SecretBox::open,
) : FollowUpStore {
    constructor(context: Context) : this(
        context.getSharedPreferences("follow_ups", Context.MODE_PRIVATE),
        File(context.noBackupFilesDir, "follow-ups"),
    )

    /** An older dudan must still read the ticks beside what a newer one keeps with them. */
    private val cardJson = Json { ignoreUnknownKeys = true }
    var account: String? = null

    private fun key(session: String) = PushWakes.sha256("$account\n$session")

    fun draftKey(session: String): String? = account?.let { "draft:" + key(session) }

    fun readDraft(key: String) = prefs.getString(key, null)?.let(decryptText).orEmpty()

    fun writeDraft(key: String, text: String) {
        if (text.isBlank()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, encryptText(text)).apply()
    }

    override fun read(sessionId: String): FollowUpQueue? {
        val blob = prefs.getString(key(sessionId), null) ?: return null
        return decryptText(blob)?.let { Json.decodeFromString<FollowUpQueue>(it) }
    }

    override fun write(sessionId: String, queue: FollowUpQueue): Boolean = runCatching {
        commit(key(sessionId), if (queue.isEmpty && queue.runId == null) null else Json.encodeToString(queue))
    }.getOrDefault(false)

    override fun readCards(sessionId: String): Map<String, CardChoices> =
        prefs.getString("cards:" + key(sessionId), null)?.let(decryptText)
            ?.let { runCatching { cardJson.decodeFromString<Map<String, CardChoices>>(it) }.getOrNull() }.orEmpty()

    override fun writeCards(sessionId: String, cards: Map<String, CardChoices>): Boolean = runCatching {
        commit("cards:" + key(sessionId), if (cards.isEmpty()) null else Json.encodeToString(cards))
    }.getOrDefault(false)

    private fun commit(key: String, text: String?): Boolean {
        val previous = prefs.getString(key, null)
        val edit = if (text == null) prefs.edit().remove(key) else prefs.edit().putString(key, encryptText(text))
        if (edit.commit()) return true
        // SharedPreferencesImpl updates in-memory state before disk write; roll back so a later apply() cannot persist a rejected value.
        if (previous == null) prefs.edit().remove(key).commit()
        else prefs.edit().putString(key, previous).commit()
        return false
    }

    override fun images(sessionId: String) = FollowUpImages(File(photos, key(sessionId)), sealBytes, openBytes)
}
