package nl.bartvandermeeren.dudan.chat

import nl.bartvandermeeren.dudan.voice.SpeechText

/**
 * A short name for a chat nobody named, made from the first thing its owner said that says something. Servers without a
 * title model rely on it, and it never changes once the chat has a subject. tools/edge-relay/titles.mjs skips the same
 * greetings.
 */
object ChatSubject {
    private const val MAX_WORDS = 6
    private const val MAX_CHARS = 48

    // No inline (?u): Android's regex engine refuses it.
    private val filler = Regex(
        """^(?:(?:hey|hi|hello|hallo|hoi|hai|good (?:morning|afternoon|evening)|goe(?:de|ie)(?:morgen|middag|navond)|clark|""" +
            """ok(?:ay|é|e)?|yes|no|ja|nee|thanks|thank you|bedankt|dank ?je(?: ?wel)?|please|alsjeblieft|how are you(?: doing)?(?: today)?|""" +
            """hoe (?:gaat|is) het(?: met (?:je|jou))?(?: vandaag)?|are you there|ben je er(?: al)?|test(?:ing)?|""" +
            """(?:can|could) you help(?: me)?(?: with (?:something|a question))?|""" +
            """kun je (?:me |mij )?(?:even )?(?:ergens mee )?helpen(?: met iets| ergens mee)?|i have a question|ik heb een vraag(?:je)?|""" +
            // Only by themselves: "Great Britain" and "Perfect gift" are subjects.
            """(?:great|perfect|awesome|sounds good|good idea|prima|super|goed idee|klinkt goed|doe maar)(?=\s*(?:[,.!…\p{S}]|$)))""" +
            """(?![\p{L}\p{N}])[\s\p{P}\p{S}]*)+""", RegexOption.IGNORE_CASE,
    )
    private val request = Regex(
        """^(?:(?:can|could|would|will) you(?: please| also)?|(?:kan|kun|wil|zou) (?:je|jij|u)(?: (?:even|eens|ook|me|mij|voor me|voor mij))*|""" +
            """help (?:me|us|mij|ons)(?: (?:to|with|met|om))?|i(?:'d| would) (?:like|love)(?: you)? to|i (?:want|need)(?: you)?(?: to)?|""" +
            """ik (?:wil|zou|moet|zoek)(?: graag)?(?: even)?|(?:i'm|i am|we're|we are) (?:looking for|trying to|planning)|""" +
            """(?:ik ben|we zijn) (?:op zoek naar|bezig met)|search(?: for)?|look (?:for|up)|find(?: me| us)?|""" +
            """zoek(?: eens| even)?(?: naar| voor (?:me|mij|ons))?|tell me(?: about)?|vertel(?: me| mij)?(?: over)?|""" +
            """what(?:'s| is| are)|wat (?:is|zijn)|how (?:do|can) i|hoe (?:kan|moet) ik)(?![\p{L}\p{N}])\s*""", RegexOption.IGNORE_CASE,
    )
    private val article = Regex("""^(?:a|an|the|some|de|het|een|wat)\s+""", RegexOption.IGNORE_CASE)
    private val dangling = setOf(
        "a", "an", "the", "of", "for", "to", "in", "on", "at", "with", "and", "or", "my", "our", "your", "from", "about", "is", "are", "that", "this",
        "de", "het", "een", "van", "voor", "naar", "op", "bij", "met", "en", "mijn", "onze", "ons", "je", "jouw", "over", "uit", "om", "te", "die", "dat", "deze", "dit",
    )
    private val stock = Regex(
        """(?:new (?:chat|conversation)|nieuw gesprek|nieuwe chat|untitled(?: chat)?|naamloos(?: gesprek)?|voice call|spraakgesprek|live call)[.!?… ]*""",
        RegexOption.IGNORE_CASE,
    )
    private val sentenceEnd = Regex("""(?<![A-Za-z]\.[A-Za-z])[.!?…]+[”’"')\]]*(?=\s|$)|[。！？]""")
    private val clauseEnd = Regex("""[,;:]\s| [-–—] """)
    private val space = Regex("""\s+""")

    /** A name servers fill in by themselves, which nobody chose. */
    fun isStock(name: String) = stock.matches(name.trim())

    /** A greeting, a thank-you or "can you help me?" says nothing about the chat. */
    fun isVague(text: String) = text.trim().replaceFirst(filler, "").letters() < 5

    fun of(text: String): String? {
        val source = text.trimStart().take(2000)
        if (source.startsWith("<annotated_") || source.startsWith("\$dudan-today") || source.startsWith("```")) return null
        return SpeechText.fromMarkdown(source).lineSequence()
            .flatMap { sentenceEnd.split(it).asSequence() }.firstNotNullOfOrNull(::shorten)
    }

    /** The first subject in [messages], which have to start where the chat does. */
    fun of(messages: List<UiMessage>): String? =
        messages.asSequence().filter { it.role == Role.User }.firstNotNullOfOrNull { of(it.text) }

    private fun shorten(sentence: String): String? {
        val said = sentence.trim().removePrefix("Clark: ").replaceFirst(filler, "")
        if (said.letters() < 5 || "dudan://" in said) return null
        val asked = said.replaceFirst(request, "").replaceFirst(article, "").takeIf { it.letters() >= 5 } ?: said
        val clause = asked.split(clauseEnd, limit = 2).first().takeIf { ' ' in it.trim() } ?: asked
        val all = clause.trim().split(space)
        val words = all.take(MAX_WORDS).toMutableList()
        // A name that was cut short shouldn't end on "for the".
        while (words.size > 1 && (words.sumOf { it.length + 1 } > MAX_CHARS || (words.size < all.size && words.last().lowercase() in dangling))) {
            words.removeAt(words.lastIndex)
        }
        return words.joinToString(" ").take(MAX_CHARS).trim(' ', ',', ';', ':', '-', '–', '"', '“', '”')
            .takeIf { it.isNotEmpty() }?.replaceFirstChar(Char::uppercase)
    }

    private fun String.letters() = count(Char::isLetter)
}
