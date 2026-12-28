package nl.bartvandermeeren.dudan.data

import android.content.Context
import java.io.File
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.FollowUpImages
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore

/** Encrypted follow-ups and draft text, separated by account and chat. Never store the bearer. */
internal class AndroidFollowUpStore(context: Context) : FollowUpStore {
    private val prefs = context.getSharedPreferences("follow_ups", Context.MODE_PRIVATE)
    private val photos = File(context.noBackupFilesDir, "follow-ups")
    var account: String? = null

    private fun key(session: String) = PushWakes.sha256("$account\n$session")

    fun draftKey(session: String): String? = account?.let { "draft:" + key(session) }

    fun readDraft(key: String) = prefs.getString(key, null)?.let(SecretBox::decrypt).orEmpty()

    fun writeDraft(key: String, text: String) {
        if (text.isBlank()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, SecretBox.encrypt(text)).apply()
    }

    override fun read(sessionId: String): FollowUpQueue? {
        val blob = prefs.getString(key(sessionId), null) ?: return null
        return SecretBox.decrypt(blob)?.let { Json.decodeFromString<FollowUpQueue>(it) }
    }

    override fun write(sessionId: String, queue: FollowUpQueue): Boolean = runCatching {
        val key = key(sessionId)
        val edit = if (queue.isEmpty && queue.runId == null) prefs.edit().remove(key)
        else prefs.edit().putString(key, SecretBox.encrypt(Json.encodeToString(queue)))
        edit.commit()
    }.getOrDefault(false)

    override fun images(sessionId: String) = FollowUpImages(File(photos, key(sessionId)), SecretBox::seal, SecretBox::open)
}
