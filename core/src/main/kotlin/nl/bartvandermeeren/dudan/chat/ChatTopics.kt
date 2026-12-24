package nl.bartvandermeeren.dudan.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.voice.SpeechText

/**
 * What a chat named "Hello" is about, for the chat list. One per connected account. Only composed rows with such a
 * name ask, never the entire list, and the chat keeps its name for renaming and search.
 */
class ChatTopics(private val api: HermesApi) {
    private data class Revision(val id: String, val at: Double?, val count: Int)
    private val cache = LinkedHashMap<Revision, String?>(64, 0.75f, true)
    private val requests = Semaphore(3)
    private var pagingUnsupported = false

    fun cached(session: SessionSummary): String? = cache[session.revision()]

    // Called from the UI dispatcher. Reading a tail mustn't load a chat or start a background watch.
    suspend fun load(session: SessionSummary, open: Conversation?): String? {
        val key = session.revision()
        val chat = open?.takeIf { it.sessionId == session.id && it.loaded }
        return when {
            chat != null -> withContext(Dispatchers.Default) { chatTopic(chat.messages) }
            key in cache -> cache[key]
            session.local || pagingUnsupported -> null
            else -> try {
                requests.withPermit {
                    if (pagingUnsupported) return@withPermit null
                    // A legacy server's default page may be hundreds of messages per visible row.
                    val rows = withContext(Dispatchers.IO) { api.sessionRowsBefore(session.id, 0, TAIL) }
                    if (rows == null) {
                        pagingUnsupported = true
                        return@withPermit null
                    }
                    withContext(Dispatchers.Default) { chatTopic(HistoryMapper.map(rows)) }.also {
                        cache[key] = it
                        if (cache.size > 100) cache.remove(cache.keys.first())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun SessionSummary.revision() = Revision(id, lastActive, messageCount)
}

/** A greeting, a thank-you or a stock name says nothing about the chat. Scheduled chats go by the name of their task. */
fun SessionSummary.needsTopic(title: String) = jobId == null && (title.isBlank() || vagueTitle.matches(title.trim()))

private const val TAIL = 12
private val vagueTitle = Regex(
    """(?i)(?:(?:hello|hi|hey|hallo|hoi|goedemorgen|goedemiddag|goedenavond)(?:[, ]+clark)?|new (?:chat|conversation)|nieuw gesprek|nieuwe chat|untitled(?: chat)?|naamloos(?: gesprek)?|voice call|spraakgesprek|live call|heartbeat|ok(?:ay|é)?|yes|ja|thanks|bedankt|thank you|dank je(?: wel)?)[.!?… ]*""",
)
private val vagueHeading = Regex("""(?i)(?:dudan today|needs your (?:priority )?(?:call|attention)|meeting prep|update|overzicht|samenvatting|summary|top priorities|follow[- ]?up)[.:! ]*""")
private val opener = Regex("""(?i)^(?:(?:hey|hi|hello|hallo|hoi)[, ]+(?:clark[, ]+)?|(?:can|could|would) you (?:please )?|(?:kan|kun|wil) je (?:even )?)""")
private val sentenceEnd = Regex("""(?<![A-Za-z]\.[A-Za-z])[.!?…]+[”’"')\]]*(?=\s|$)|[。！？]""")

/** The newest question that says something, else the first such sentence of the newest answer. */
internal fun chatTopic(messages: List<UiMessage>): String? {
    val tail = messages.takeLast(TAIL).asReversed().filter { it.state == MessageState.Done && it.text.isNotBlank() }
    return tail.asSequence().filter { it.role == Role.User }.firstNotNullOfOrNull { topicFrom(it.text) }
        ?: tail.firstOrNull { it.role != Role.User }?.let { topicFrom(it.text) }
}

private fun topicFrom(text: String): String? {
    val source = text.trimStart().take(2000)
    if (source.startsWith("<annotated_") || source.startsWith("\$dudan-today") || source.startsWith("```")) return null
    return SpeechText.fromMarkdown(source).lineSequence()
        .flatMap { sentenceEnd.split(it).asSequence() }
        .map { it.trim().removePrefix("Clark: ").replaceFirst(opener, "").trim() }
        .firstOrNull { it.length >= 5 && !vagueTitle.matches(it) && !vagueHeading.matches(it) &&
            !it.contains("dudan://") && it.any(Char::isLetter) }
        ?.take(110)?.replaceFirstChar(Char::uppercase)
}
