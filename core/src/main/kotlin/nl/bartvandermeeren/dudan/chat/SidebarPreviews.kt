package nl.bartvandermeeren.dudan.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.voice.SpeechText

/** One per connected account. Only composed rows ask for a preview, never the entire chat list. */
class SidebarPreviews(private val api: HermesApi) {
    private data class Revision(val id: String, val at: Double?, val count: Int, val delivery: Long?)
    private val cache = LinkedHashMap<Revision, String?>(64, 0.75f, true)
    private val requests = Semaphore(3)
    private var pagingUnsupported = false

    fun cached(session: SessionSummary, delivery: Long? = null): String? =
        cache[Revision(session.id, session.lastActive, session.messageCount, delivery)]

    // Called from the UI dispatcher. Reading a tail mustn't load a chat or start a background watch.
    suspend fun load(session: SessionSummary, open: Conversation?, fallback: String?, delivery: Long? = null): String? {
        val key = Revision(session.id, session.lastActive, session.messageCount, delivery)
        val chat = open?.takeIf { it.sessionId == session.id && it.loaded }
        val text = when {
            chat != null -> withContext(Dispatchers.Default) { latestReply(chat.messages) }
            key in cache -> cache[key]
            session.local || pagingUnsupported -> null
            else -> try {
                requests.withPermit {
                    if (pagingUnsupported) return@withPermit null
                    // A legacy server's default page may be hundreds of messages per visible row.
                    val rows = withContext(Dispatchers.IO) { api.sessionRowsBefore(session.id, 0, 12) }
                    if (rows == null) {
                        pagingUnsupported = true
                        return@withPermit null
                    }
                    withContext(Dispatchers.Default) { latestReply(HistoryMapper.map(rows)) }
                }.also {
                    cache[key] = it
                    if (cache.size > 100) cache.remove(cache.keys.first())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        return text ?: fallback?.let { withContext(Dispatchers.Default) { previewSentence(it) } }
    }
}

internal fun latestReply(messages: List<UiMessage>): String? {
    val reply = messages.lastOrNull {
        it.role != Role.User && it.state == MessageState.Done && (it.text.isNotBlank() || it.attachments.isNotEmpty())
    } ?: return null
    return previewSentence(reply.text) ?: reply.attachments.firstOrNull()?.name
}

private val sentenceEnd = Regex("""(?<![A-Za-z]\.[A-Za-z])[.!?…]+[”’"')\]]*(?=\s|$)|[。！？]""")

internal fun previewSentence(markdown: String): String? {
    // A server preview can end halfway through a bold span. Keep only the label of a partial link.
    val source = markdown.take(2000)
    val plain = SpeechText.fromMarkdown(source).ifBlank {
        source.trimStart().takeIf { it.startsWith("```") }?.substringAfter('\n', "").orEmpty()
    }
        .lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        ?.replace(Regex("""!?\[([^]]+)]\([^)]*$"""), "$1")
        ?.trim('*', '_', '~', '`', ' ') ?: return null
    val end = sentenceEnd.find(plain)?.range?.last ?: plain.lastIndex
    return plain.take(end + 1).take(240).ifBlank { null }
}
