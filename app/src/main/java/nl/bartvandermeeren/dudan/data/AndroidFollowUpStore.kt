package nl.bartvandermeeren.dudan.data

import android.content.Context
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.FollowUpStore

/** Only the active run, queued text and a request awaiting acknowledgement. Never store the bearer. */
internal class AndroidFollowUpStore(context: Context) : FollowUpStore {
    private val prefs = context.getSharedPreferences("follow_ups", Context.MODE_PRIVATE)
    var account: String? = null

    private fun key(session: String) = PushWakes.sha256("$account\n$session")

    override fun read(sessionId: String): FollowUpQueue? {
        val blob = prefs.getString(key(sessionId), null) ?: return null
        return SecretBox.decrypt(blob)?.let { Json.decodeFromString<FollowUpQueue>(it) }
    }

    override fun write(sessionId: String, queue: FollowUpQueue) {
        val key = key(sessionId)
        if (queue.isEmpty && queue.runId == null) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, SecretBox.encrypt(Json.encodeToString(queue))).apply()
    }
}
