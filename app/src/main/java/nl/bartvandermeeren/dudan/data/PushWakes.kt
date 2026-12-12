package nl.bartvandermeeren.dudan.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.voice.SpeechText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

/**
 * The phone side of push wakes (see [PushWake] in :core). A push provider's service hands each
 * message's data to [handle]; nothing here depends on a particular provider, so a build without one
 * configured uses [PushTransport.None] and has no push at all.
 *
 * Nothing from the push itself reaches the screen. The wake id is looked up on the app's own server
 * with the app's own key, and only a wake for the server and account set up now leads to a
 * notification, which opens that chat when tapped.
 */
class PushWakes(
    private val context: Context,
    private val api: HermesApi,
    private val settings: SettingsRepository,
) {
    private val prefs = context.getSharedPreferences("push_wakes", Context.MODE_PRIVATE)
    private val dedup = WakeDeduper(prefs.getString(SEEN, "").orEmpty().split(',').filter { it.isNotEmpty() })

    /** Handles one push. Returns true when it led to a notification. */
    suspend fun handle(data: Map<String, String>): Boolean {
        val wake = PushWake.parse(data) ?: return false
        if (!dedup.firstSeen(wake.id)) return false
        prefs.edit().putString(SEEN, dedup.snapshot().joinToString(",")).apply()
        val target = try {
            api.pushWake(wake)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Offline or the server is away: the reply shows the next time the chat opens.
            null
        } ?: return false
        // Heartbeats keep going out over WhatsApp; a wake for one is acknowledged and nothing more.
        if (target.kind != WakeTarget.Kind.Reply) return false
        if (AppVisibility.shows(target.sessionId)) return false
        val current = settings.current()
        val body = try {
            api.sessionTail(target.sessionId, 4).messages.lastOrNull { it.role == "assistant" }?.content?.let(::plainText)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        postChatNotification(
            context,
            target.sessionId,
            CHANNEL,
            R.string.notification_channel_replies,
            current.assistantName,
            body?.let(SpeechText::fromMarkdown)?.takeIf { it.isNotBlank() } ?: context.getString(R.string.push_reply_ready),
            tag = "wake",
        )
        return true
    }

    /**
     * Brings this phone's push registration in line with the current server and the notification
     * permission. A provider's service calls this on start and on every new token; [transport] is
     * [PushTransport.None] on builds without one. Previous registrations on another server are
     * removed only when that server is still the one [api] talks to, so a switch never sends the old
     * device id to a new server.
     */
    suspend fun syncRegistration(transport: PushTransport, enabled: Boolean) {
        val server = settings.current().server
        if (server.baseUrl.isBlank()) return
        val account = accountOf(server)
        val previous = prefs.getString(REG_ACCOUNT, null)?.let {
            PushRegistrationState(it, prefs.getString(REG_DEVICE, null), prefs.getString(REG_TOKEN, null), prefs.getBoolean(REG_UNSUPPORTED, false))
        }
        // The old server isn't reachable through [api] any more; its row expires there on its own.
        val carried = previous?.takeIf { it.account == account }
        val instance = prefs.getString(INSTANCE, null) ?: java.util.UUID.randomUUID().toString().also { prefs.edit().putString(INSTANCE, it).apply() }
        val state = PushRegistrar(transport, ::sha256).sync(carried, api, account, api, instance, enabled)
        prefs.edit()
            .putString(REG_ACCOUNT, state.account)
            .putString(REG_DEVICE, state.deviceId)
            .putString(REG_TOKEN, state.tokenHash)
            .putBoolean(REG_UNSUPPORTED, state.unsupported)
            .apply()
    }

    private fun plainText(content: JsonElement): String? = when (content) {
        is JsonPrimitive -> content.contentOrNull
        is JsonArray -> content.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }.joinToString("\n")
        else -> null
    }

    companion object {
        private const val SEEN = "seen"
        private const val INSTANCE = "instance"
        private const val REG_ACCOUNT = "reg_account"
        private const val REG_DEVICE = "reg_device"
        private const val REG_TOKEN = "reg_token"
        private const val REG_UNSUPPORTED = "reg_unsupported"
        const val CHANNEL = "replies"

        /** The account a registration belongs to: server and key, hashed, so the key itself is never stored twice. */
        fun accountOf(server: HermesApi.ServerConfig): String = sha256(server.baseUrl + "\n" + server.apiKey)

        fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
