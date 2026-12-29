package nl.bartvandermeeren.dudan.ui.chat

import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.data.ChatSecret
import nl.bartvandermeeren.dudan.data.HermesApi

/** Ephemeral composer state. Never parked, serialized, or passed to a follow-up. */
class SecretDraft private constructor(
    private val sessionId: String,
    private val server: HermesApi.ServerConfig,
    private val entries: List<ChatSecret>,
) {
    val names = entries.map { it.name }

    fun belongsTo(id: String, account: HermesApi.ServerConfig) = id == sessionId && account == server

    fun remove(name: String): SecretDraft? = entries.filterNot { it.name == name }
        .takeIf { it.isNotEmpty() }?.let { SecretDraft(sessionId, server, it) }

    fun containsValue(text: String) = entries.any { it.visibleIn(text) }

    /** Keep values separate even when generating the public attachment receipt. */
    fun submit(
        chat: Conversation,
        account: HermesApi.ServerConfig,
        instruction: String,
        send: (String, List<ChatSecret>) -> Boolean,
    ): Boolean {
        if (!belongsTo(chat.sessionId, account) || !canAttach(chat) || instruction.isBlank()) return false
        val publicText = "$instruction\n\n\ud83d\udd12 " + names.joinToString(", ")
        return !containsValue(publicText) && send(publicText, entries)
    }

    companion object {
        const val LIMIT = 4

        fun canAttach(chat: Conversation) =
            chat.loaded && !chat.loading && chat.loadError == null && !chat.reviewing &&
                !chat.isBusy && chat.activeRunId == null && !chat.checkingQueue && chat.followUps.isEmpty &&
                chat.followUpError == null

        fun attach(
            current: SecretDraft?,
            id: String,
            account: HermesApi.ServerConfig,
            secret: ChatSecret,
        ): SecretDraft? {
            if (current != null && !current.belongsTo(id, account)) return null
            val entries = current?.entries.orEmpty() + secret
            if (!ChatSecret.validBatch(entries) || entries.any { item -> entries.any { item.visibleIn(it.name) } }) return null
            return SecretDraft(id, account, entries)
        }

        /** Only a single complete assignment pasted into an empty field may fill the public name. */
        fun pastedName(text: String, name: String): String? {
            val split = text.indexOf('=')
            if (split !in 1..48) return null
            val candidate = text.substring(0, split)
            if (name.isNotEmpty() && candidate != name || !ChatSecret.validName(candidate)) return null
            val value = text.substring(split + 1)
            if (value.all { it == '=' } || !ChatSecret.validValue(value) || candidate.contains(value)) return null
            return candidate
        }
    }
}
