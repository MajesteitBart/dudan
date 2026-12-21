package nl.bartvandermeeren.dudan.chat

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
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
    private val cache = LinkedHashMap<Revision, SidebarPreview>(64, 0.75f, true)
    private val requests = Semaphore(3)
    private var pagingUnsupported = false

    fun cached(session: SessionSummary, delivery: Long? = null): SidebarPreview? =
        cache[Revision(session.id, session.lastActive, session.messageCount, delivery)]

    // Called from the UI dispatcher. Reading a tail mustn't load a chat or start a background watch.
    suspend fun load(session: SessionSummary, open: Conversation?, fallback: String?, delivery: Long? = null): SidebarPreview {
        val key = Revision(session.id, session.lastActive, session.messageCount, delivery)
        val chat = open?.takeIf { it.sessionId == session.id && it.loaded }
        val text = when {
            chat != null -> withContext(Dispatchers.Default) { sidebarPreview(chat.messages) }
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
                    withContext(Dispatchers.Default) { sidebarPreview(HistoryMapper.map(rows)) }
                }.also {
                    if (it != null) cache[key] = it
                    if (cache.size > 100) cache.remove(cache.keys.first())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        if (text?.reply != null || fallback == null) return text ?: SidebarPreview()
        return withContext(Dispatchers.Default) {
            (text ?: SidebarPreview()).copy(reply = previewSentence(fallback))
        }
    }
}

// Derived only from the visible transcript tail already read for the sidebar.
// Keep the original name available for rename, search and scheduled series.
data class SidebarPreview(val question: String? = null, val reply: String? = null, val detail: String? = null) {
    fun label(session: SessionSummary, original: String): SidebarLabel {
        val generic = genericTitle.matches(original.trim()) || original.isBlank()
        val topic = when {
            session.jobId != null -> detail?.takeUnless { it.equals(original, true) }
            generic -> question ?: session.displayPreview?.let(::topicFrom) ?: detail
            else -> null
        }
        if (topic != null) {
            val secondary = if (session.jobId != null) original else reply
            return SidebarLabel(topic, secondary?.takeUnless { it.isBlank() || it.trimEnd('.', '!', '?').equals(topic, true) })
        }
        if (generic) {
            val at = session.lastActive ?: session.startedAt
            if (at != null && at > 0) {
                val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli((at * 1000).toLong()))
                return SidebarLabel("$original · $date", reply)
            }
        }
        return SidebarLabel(original, reply?.takeUnless { it.equals(original, true) })
    }
}

data class SidebarLabel(val title: String, val subtitle: String?)

private val genericTitle = Regex(
    """(?i)(?:(?:hello|hi|hey|hallo|hoi|goedemorgen|goedemiddag|goedenavond)(?:[, ]+clark)?|new (?:chat|conversation)|nieuw gesprek|nieuwe chat|untitled(?: chat)?|naamloos(?: gesprek)?|voice call|spraakgesprek|live call|heartbeat|ok(?:ay|é)?|yes|ja|thanks|bedankt|thank you|dank je(?: wel)?)[.!?… ]*""",
)
private val genericHeading = Regex("""(?i)(?:dudan today|needs your (?:priority )?(?:call|attention)|meeting prep|update|overzicht|samenvatting|summary|top priorities|follow[- ]?up)[.:! ]*""")
private val opener = Regex("""(?i)^(?:(?:hey|hi|hello|hallo|hoi)[, ]+(?:clark[, ]+)?|(?:can|could|would) you (?:please )?|(?:kan|kun|wil) je (?:even )?)""")

private fun topicFrom(text: String): String? {
    val source = text.trimStart().take(2000)
    if (source.startsWith("<annotated_") || source.startsWith("\$dudan-today") || source.startsWith("```")) return null
    return SpeechText.fromMarkdown(source).lineSequence()
        .flatMap { sentenceEnd.split(it).asSequence() }
        .map { it.trim().removePrefix("Clark: ").replaceFirst(opener, "").trim() }
        .firstOrNull { it.length >= 5 && !genericTitle.matches(it) && !genericHeading.matches(it) &&
            !it.contains("dudan://") && it.any(Char::isLetter) }
        ?.take(110)
}

internal fun sidebarPreview(messages: List<UiMessage>): SidebarPreview {
    val tail = messages.takeLast(12).asReversed()
    val question = tail.asSequence().filter { it.role == Role.User && it.state == MessageState.Done }
        .firstNotNullOfOrNull { topicFrom(it.text) }
    val answer = tail.firstOrNull { it.role != Role.User && it.state == MessageState.Done && it.text.isNotBlank() }
    return SidebarPreview(question, latestReply(messages), answer?.let { topicFrom(it.text) })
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
