package nl.bartvandermeeren.dudan.desktop.live

import java.util.Locale

/**
 * Local timing measurements attached to speech events (milliseconds on the session's monotonic clock).
 * Captures client-side audio, endpointing, and wire dispatch timing only. On a live connection,
 * remote provider inference and network RTT sit inside the gap between [committedMs] and [emittedMs]
 * (or between audio transmission and partial emission).
 */
data class SpeechTiming(
    /** Monotonic ms when voiced speech onset was detected for this turn (`0` if unknown/reset). */
    val speechStartMs: Long = 0L,
    /** Monotonic ms when trailing silence began after the last voiced frame (`0` if still speaking). */
    val speechEndMs: Long = 0L,
    /** Monotonic ms when `input_audio_buffer.commit` was sent (`0` if uncommitted). */
    val committedMs: Long = 0L,
    /** Monotonic ms when this event was emitted locally (`0` if unknown/reset). */
    val emittedMs: Long = 0L,
) {
    /** Elapsed ms from detected speech onset to this event. */
    val fromSpeechStartMs: Long
        get() = if (speechStartMs > 0L && emittedMs >= speechStartMs) emittedMs - speechStartMs else 0L

    /** Elapsed ms from end-of-speech to this event; negative if emitted before speech ended. */
    val fromSpeechEndMs: Long?
        get() = if (speechEndMs > 0L && emittedMs > 0L) emittedMs - speechEndMs else null

    /** Elapsed ms from end-of-speech to local commit (client-side endpointing wait). */
    val endpointWaitMs: Long?
        get() = if (speechEndMs > 0L && committedMs >= speechEndMs) committedMs - speechEndMs else null

    /** Elapsed ms from local commit to this event (round-trip + remote finalization). */
    val commitToEmitMs: Long?
        get() = if (committedMs > 0L && emittedMs >= committedMs) emittedMs - committedMs else null

    companion object {
        val EMPTY = SpeechTiming()
    }
}

/** Provider-side streaming delay tier for `gpt-live-transcribe` (`audio.input.transcription.delay`). */
enum class TranscriptionDelay(val wireValue: String) {
    Minimal("minimal"),
    Low("low"),
    Medium("medium"),
    High("high"),
    XHigh("xhigh"),
}

/** Optional provider-side noise reduction (`audio.input.noise_reduction`). */
enum class NoiseReductionMode(val wireValue: String) {
    NearField("near_field"),
    FarField("far_field"),
}

/**
 * Local VAD and adaptive endpointing timings in 20 ms audio frames.
 *
 * The defaults target responsive English/Dutch desktop commands while keeping hesitation pauses
 * intact and rejecting brief clicks/coughs and sustained background noise.
 */
data class EndpointingConfig(
    /** Consecutive strongly voiced frames required to open a turn (2 = 40 ms). */
    val fastOnsetFrames: Int = 2,
    /** Consecutive soft-speech frames required to open a turn (3 = 60 ms). */
    val softOnsetFrames: Int = 3,
    /** Quiet lead-in frames prepended before speech onset (15 = 300 ms). */
    val preRollFrames: Int = 15,
    /** Brief trailing quiet before marking an active partial as settling (6 = 120 ms). */
    val settlingSilenceFrames: Int = 6,
    /** Trailing silence before committing when partial ends in `.`, `?`, or `!` (11 = 220 ms). */
    val punctuationCommitSilenceFrames: Int = 11,
    /** Trailing silence before committing a complete non-dangling partial phrase (14 = 280 ms). */
    val completePhraseCommitSilenceFrames: Int = 14,
    /** Trailing silence before committing when no partial deltas have arrived yet (22 = 440 ms). */
    val acousticOnlyCommitSilenceFrames: Int = 22,
    /** Trailing silence before committing when partial ends mid-thought/dangling (36 = 720 ms). */
    val hesitationCommitSilenceFrames: Int = 36,
    /** Trailing silence after a tiny sub-speech transient before clearing instead of committing (8 = 160 ms). */
    val transientClearSilenceFrames: Int = 8,
    /** Minimum voiced frames required to commit when zero partial deltas arrived (6 = 120 ms). */
    val minCommitVoicedFrames: Int = 6,
    /** Continuous unpaused audio with zero deltas treated as sustained background noise (300 = 6 s). */
    val noDeltaNoiseClearFrames: Int = 300,
    /** Hard upper bound on a single uncommitted turn even with active deltas (3,000 = 60 s). */
    val maxUtteranceFrames: Int = 3_000,
    /** Maximum silence saved when several deltas agree and the tail has stopped changing. */
    val stableReductionFrames: Int = 3,
) {
    init {
        require(fastOnsetFrames in 1..10)
        require(softOnsetFrames in fastOnsetFrames..15)
        require(preRollFrames in 1..25)
        require(settlingSilenceFrames in 1..30)
        require(punctuationCommitSilenceFrames in 1..50)
        require(completePhraseCommitSilenceFrames in 1..60)
        require(acousticOnlyCommitSilenceFrames in 1..80)
        require(hesitationCommitSilenceFrames in 1..100)
        require(transientClearSilenceFrames in 1..40)
        require(minCommitVoicedFrames in 0..50)
        require(noDeltaNoiseClearFrames in 50..maxUtteranceFrames)
        require(maxUtteranceFrames >= 50)
        require(stableReductionFrames in 0..10)
    }

    companion object {
        /** Matches the original 14933d3 fixed-600 ms / 10-frame pre-roll baseline for A/B comparisons. */
        val LEGACY_BASELINE = EndpointingConfig(
            fastOnsetFrames = 3,
            softOnsetFrames = 3,
            preRollFrames = 10,
            settlingSilenceFrames = 30,
            punctuationCommitSilenceFrames = 30,
            completePhraseCommitSilenceFrames = 30,
            acousticOnlyCommitSilenceFrames = 30,
            hesitationCommitSilenceFrames = 30,
            transientClearSilenceFrames = 30,
            minCommitVoicedFrames = 0,
            noDeltaNoiseClearFrames = 3_000,
            maxUtteranceFrames = 3_000,
            stableReductionFrames = 0,
        )
    }
}

/** Local milestones only. No audio, provider messages or transcript content. */
enum class SpeechStage {
    Connecting, Configuring, OpeningMicrophone, Listening, FirstFrame, Committed, TranscriptExpired,
}

enum class SpeechFailure(val retryable: Boolean) {
    Unknown(false),
    Connection(true),
    SetupTimeout(true),
    CaptureTimeout(true),
    Microphone(false),
    Backpressure(true),
    TranscriptTimeout(true),
    Provider(false),
    Quota(false),
    Protocol(false),
}

/** Configuration for [OpenAiRealtimeSpeech]. All fields have fast bilingual English/Dutch defaults. */
data class RealtimeSpeechConfig(
    val delay: TranscriptionDelay = TranscriptionDelay.Low,
    val languages: List<String> = defaultBilingualLanguages(),
    val prompt: String = DEFAULT_BILINGUAL_PROMPT,
    val keywords: List<String> = DEFAULT_KEYWORDS,
    val noiseReduction: NoiseReductionMode? = NoiseReductionMode.NearField,
    val endpointing: EndpointingConfig = EndpointingConfig(),
    /** Java Sound ring buffer size in 20 ms frames (5 = 100 ms; lower than 200 ms reduces capture lag). */
    val audioBufferFrames: Int = 5,
    /** Coalesce pre-roll + onset audio into a single WebSocket append message on utterance start. */
    val coalescePreRoll: Boolean = true,
    /** Optional normalized audio level callback (`0f..1f`) for visual feedback (e.g. Live overlay orb). */
    val onAudioLevel: ((Float) -> Unit)? = null,
    /** Preferred Windows audio input device name (blank = system default; overridden by `DUDAN_LIVE_MIC`). */
    val microphoneDevice: String = "",
    /** Synchronous, non-blocking local diagnostics. */
    val onStage: ((SpeechStage) -> Unit)? = null,
    /** Borrowed 20 ms frames, 24 kHz mono PCM16 LE. Copy before returning if queuing locally. */
    val onPcmFrame: ((ByteArray) -> Unit)? = null,
    /** Session configuration only. Audio buffer messages never enter this callback. */
    val onSessionUpdate: ((String) -> Unit)? = null,
    val onServerStatus: ((type: String, item: String?, code: String?) -> Unit)? = null,
) {
    init {
        require(languages.isNotEmpty() && languages.all { it.isNotBlank() })
        require(audioBufferFrames in 2..20)
    }

    companion object {
        const val DEFAULT_BILINGUAL_PROMPT =
            "Strictly bilingual English and Dutch (Netherlands / Nederlands) Windows desktop commands and dictation ONLY. Keep whichever of English or Dutch is spoken without translating. Never output Afrikaans, West Frisian (Frysk), German, or any other language."
        val DEFAULT_KEYWORDS = listOf(
            "Dudan", "Clark", "Notepad", "Kladblok", "Excel", "Word", "GitHub", "Marktplaats",
            "favorieten", "Chrome", "Zen", "Obsidian", "Excalidraw", "tldraw", "Windows",
            "Documents", "Documenten", "instellingen", "tabblad", "pull request",
        )

        /** Orders bilingual languages with the user's locale first while always keeping both EN and NL. */
        fun defaultBilingualLanguages(locale: Locale = Locale.getDefault()): List<String> =
            if (locale.language.equals("nl", ignoreCase = true)) listOf("nl", "en") else listOf("en", "nl")

        /** Matches the original 14933d3 behavior for deterministic local benchmark comparisons. */
        val LEGACY_BASELINE = RealtimeSpeechConfig(
            delay = TranscriptionDelay.Low,
            languages = listOf("en", "nl"),
            prompt = "",
            keywords = emptyList(),
            noiseReduction = null,
            endpointing = EndpointingConfig.LEGACY_BASELINE,
            audioBufferFrames = 10,
            coalescePreRoll = false,
        )
    }
}

internal enum class EndpointHint {
    None,
    TerminalPunctuation,
    CompletePhrase,
    Hesitation,
}

internal data class PartialAnalysis(
    val stableText: String,
    val stableClause: String,
    val endpointHint: EndpointHint,
    /** Non-null only when [stableClause] is safe and ready for provisional early execution. */
    val earlyActionableClause: String? = null,
    /** True when the utterance touches sensitive/irreversible boundaries (send, delete, buy, publish, merge, permissions). */
    val isLikelySensitive: Boolean = false,
)

/**
 * Pure structural English/Dutch partial transcript analyzer.
 *
 * Extracts:
 * - [PartialAnalysis.stableText]: word-boundary-committed prefix (never splits an in-flight word).
 * - [PartialAnalysis.stableClause]: earliest/longest completed clause prefix when a clean EN/NL
 *   clause boundary or brief settling pause is reached (always provisional; routing & safety live
 *   in the controller/decision gate, never here).
 * - [PartialAnalysis.endpointHint]: guides local adaptive commit silence duration.
 */
internal object BilingualClauseAnalyzer {
    private val WHITESPACE = Regex("""\s+""")
    private val CONTROL_SEPARATOR = Regex("""[,\s]+""")
    private val HARD_STOPS = setOf(
        "stop", "cancel", "abort", "halt", "annuleer", "stoppen",
        "nee stop", "no stop", "ho stop", "wacht stop", "stop maar", "stop nu", "stop daarmee",
        "stop please", "stop now", "cancel that", "abort that", "annuleer dat", "hou op", "kappen",
        "never mind", "nevermind", "laat maar",
    )
    private val HOLD_CUES = setOf(
        "wait", "no wait", "hold on", "no hold on", "hang on",
        "wacht", "wacht even", "nee wacht", "nee wacht even",
    )
    private val DUTCH_MODAL_REQUEST = Regex(
        """(?i)^(?:(?:hey|hé|hoi|dudan|clark|oké|nou)[,\s]+)*(?:kun|kan|wil|zou|kunt|wilt)\s+(?:je|jij|u)\b""",
    )
    private val DUTCH_NON_VERB_ENDINGS = setOf(
        "even", "misschien", "meteen", "alleen", "binnen", "beneden", "boven", "tussen",
        "documenten", "bestanden", "vensters", "instellingen", "berichten", "tabbladen",
    )

    // In "Kun je de tweede pull request ... openen?" the infinitive often arrives after a pause.
    // This only extends the endpoint, so an unusual ending can still complete on acoustic silence.
    private fun incompleteDutchRequest(text: String): Boolean {
        val lead = DUTCH_MODAL_REQUEST.find(text) ?: return false
        val tail = text.substring(lead.range.last + 1).trim()
        val last = normalizeWord(tail.substringAfterLast(' '))
        if (last == "gaan" || last == "zijn") return false
        return last.length < 4 || !last.endsWith("en") || last in DUTCH_NON_VERB_ENDINGS
    }

    private fun controlPhrase(text: String): String =
        text.lowercase().trim().trimEnd('.', '!', ',').replace(CONTROL_SEPARATOR, " ").trim()
            .removePrefix("hey dudan ").removePrefix("dudan ")

    /** Only an entire, affirmative final can supersede an older committed turn. */
    fun isHardStop(text: String): Boolean = controlPhrase(text) in HARD_STOPS

    /** May temporarily hold work on a partial. A mention inside dictation is never a cue. */
    fun isInterruptionCue(text: String): Boolean {
        val phrase = controlPhrase(text)
        return phrase in HARD_STOPS || phrase in HOLD_CUES
    }

    // Abbreviations ending in '.' that do not end a sentence.
    private val NON_TERMINAL_ABBREVIATIONS = setOf(
        "e.g.", "i.e.", "dr.", "mr.", "mrs.", "ms.", "st.", "vs.", "etc.", "no.", "nr.",
        "bijv.", "o.a.", "d.w.z.", "m.b.t.", "t.o.v.", "a.u.b.", "ca.",
    )

    // English and Dutch words that strongly indicate the speaker is mid-phrase when trailing.
    private val DANGLING_WORDS = setOf(
        // English
        "a", "an", "the", "to", "of", "in", "on", "at", "for", "with", "from", "by", "into",
        "onto", "about", "and", "or", "but", "so", "because", "if", "when", "while", "that",
        "which", "who", "where", "whether", "than", "then", "also", "actually", "meanwhile",
        "uh", "uhh", "um", "umm", "er", "erm", "hmm", "hm",
        // Dutch
        "de", "het", "een", "van", "op", "aan", "met", "voor", "naar", "bij", "uit", "over",
        "onder", "tussen", "door", "om", "te", "en", "of", "maar", "want", "dus", "als",
        "wanneer", "terwijl", "dat", "die", "wat", "waar", "waarom", "hoe", "dan", "daarna",
        "ook", "eigenlijk", "ondertussen", "eh", "ehm", "uhm", "nou",
    )

    // Coordinating / sequential connectors that separate independent clauses in EN & NL.
    private val CLAUSE_CONNECTORS = setOf(
        "and", "then", "meanwhile", "while",
        "en", "dan", "daarna", "terwijl", "ondertussen", "intussen",
    )

    // Provisional / negated clause openers that must never early-execute before completion.
    private val PROVISIONAL_OPENERS = setOf(
        "if", "unless", "maybe", "perhaps", "don't", "dont", "never",
        "als", "tenzij", "misschien", "niet", "nooit",
    )

    // Bilingual temporary-rule lead-ins that should hold across a comma pause until the action clause arrives.
    private val RULE_OPENER_PREFIX = Regex(
        """(?i)^(?:(?:hey|hi|ok|okay|oké|ja|nou|dudan|please|alsjeblieft)[,:\s]+)*(?:whenever\s+i\s+say|when\s+i\s+say|every\s+time\s+i\b|whenever\s+i\b|while\s+we(?:'re| are)\b|during\s+this\s+session\b|when\s+clark\b|whenever\s+clark\b|wanneer\s+ik\b|elke\s+keer\s+als\s+ik\b|telkens\s+als\s+ik\b|tijdens\s+(?:dit|deze)\b|als\s+clark\b)""",
    )

    // Bare vocative openers ("Hey Clark,", "Clark.", "Hey Dudan") that should wait across the vocative pause (720 ms).
    private val BARE_VOCATIVE_OPENER = Regex(
        """(?i)^(?:(?:hey|hi|hé|hoi|hallo|actually|eigenlijk)[,:\s]+)?(?:clark|dudan)[,.:;!?]*$""",
    )

    private val SENSITIVE_CLAUSE_PATTERNS = listOf(
        Regex("""(?i)\b(?:send|verstuur|verzenden|stuur|mailen)\b"""),
        Regex("""(?i)\b(?:delete|verwijder|verwijderen|wis|wissen|erase|remove permanently)\b"""),
        Regex("""(?i)\b(?:pay|betaal|betalen|buy|purchase|koop|kopen|bestel|bestellen|transfer|overmaken)\b"""),
        Regex("""(?i)\b(?:publish|publiceer|publiceren|merge|deploy|release|shutdown|wipe|format)\b"""),
        Regex("""(?i)\b(?:permission|permissions|toestemming|rechten|grant|revoke|approve|bevestig)\b"""),
    )

    // Discourse openers or vocatives that should not be emitted alone as a completed clause on a comma.
    private val NON_ACTIONABLE_OPENERS = setOf(
        "hey", "hi", "hello", "yo", "hallo", "hoi", "ok", "okay", "oké", "well", "nou", "dus",
        "so", "wait", "wacht", "actually", "eigenlijk", "sorry", "no", "nee", "yes", "ja",
        "meanwhile", "ondertussen", "look", "kijk", "please", "alsjeblieft", "alstublieft",
    )

    // Bare directional words that commonly form pairs like "scroll up and down" or "left and right".
    private val PAIRED_DIRECTION_WORDS = setOf(
        "up", "down", "left", "right", "in", "out", "back", "forth",
        "omhoog", "omlaag", "links", "rechts", "heen", "weer", "hoog", "laag",
    )

    private val PAIRED_RIGHT_WORDS = setOf(
        "down", "up", "right", "left", "out", "in", "forth", "back",
        "omlaag", "omhoog", "rechts", "links", "weer", "heen", "laag", "hoog",
    )

    // Common English and Dutch phrasal/separable verbs whose trailing particle completes a command
    // (e.g. "Zoom in", "Hold on", "Log uit", "Zet aan", "Ga door") rather than dangling for an object.
    private val COMPLETE_PHRASAL_PAIRS = setOf(
        "zoom in", "zoom out", "zoom uit",
        "log in", "log out", "log uit", "sign in", "sign out",
        "hold on", "hang on", "move on", "carry on",
        "turn on", "turn off", "switch on", "switch off",
        "zet aan", "zet uit", "doe aan", "doe uit",
        "ga door", "ga uit", "sluit af", "kijk uit", "vul in",
    )

    fun analyze(rawText: String, isSettling: Boolean): PartialAnalysis {
        if (rawText.isBlank()) {
            return PartialAnalysis("", "", EndpointHint.None, earlyActionableClause = null, isLikelySensitive = false)
        }
        val trimmed = rawText.trim()
        val hint = classifyEndpointHint(trimmed)
        val stableText = extractStableText(rawText, isSettling)
        val stableClause = extractStableClause(stableText, hint, isSettling)
        val sensitive = isSensitiveText(trimmed) || (stableClause.isNotEmpty() && isSensitiveText(stableClause))
        val earlyActionable = if (stableClause.isNotEmpty() && !sensitive &&
            !isProvisionalOrNegated(stableClause) && !isIncompleteRuleOpener(stableClause)
        ) {
            stableClause
        } else {
            null
        }
        return PartialAnalysis(
            stableText = stableText,
            stableClause = stableClause,
            endpointHint = hint,
            earlyActionableClause = earlyActionable,
            isLikelySensitive = sensitive,
        )
    }

    private fun isSensitiveText(text: String): Boolean =
        CommandDslParser.isRiskyLabel(text) || SENSITIVE_CLAUSE_PATTERNS.any { it.containsMatchIn(text) }

    private fun isProvisionalOrNegated(clause: String): Boolean {
        val words = clause.trim().split(WHITESPACE).map(::normalizeWord).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        if (words[0] in PROVISIONAL_OPENERS) return true
        if (words.size >= 2 && words[0] == "do" && words[1] == "not") return true
        return false
    }

    private fun extractStableText(rawText: String, isSettling: Boolean): String {
        val last = rawText.last()
        val trailingConfirmed = isSettling ||
            last.isWhitespace() ||
            last in ".?!,;:"
        if (trailingConfirmed) return rawText.trim()
        val cut = rawText.indexOfLast { it.isWhitespace() }
        return if (cut <= 0) "" else rawText.substring(0, cut).trim()
    }

    internal fun isIncompleteRuleOpener(trimmed: String): Boolean {
        if (trimmed.isEmpty() || trimmed.endsWith('?')) return false
        if (!RULE_OPENER_PREFIX.containsMatchIn(trimmed)) return false
        return !LiveRuleEngine.looksLikeRuleStatement(trimmed)
    }

    private fun classifyEndpointHint(trimmed: String): EndpointHint {
        if (trimmed.isEmpty()) return EndpointHint.None
        if (BARE_VOCATIVE_OPENER.matches(trimmed)) {
            return EndpointHint.Hesitation
        }
        if (trimmed.endsWith("...") || trimmed.endsWith("…") ||
            trimmed.endsWith(",") || trimmed.endsWith(";") || trimmed.endsWith(":") ||
            trimmed.endsWith("-") || trimmed.endsWith("—") || trimmed.endsWith("–")
        ) {
            return EndpointHint.Hesitation
        }
        if (isIncompleteRuleOpener(trimmed) || incompleteDutchRequest(trimmed)) {
            return EndpointHint.Hesitation
        }
        val lastChar = trimmed.last()
        if (lastChar == '?' || lastChar == '!') {
            return EndpointHint.TerminalPunctuation
        }
        if (lastChar == '.') {
            val lastToken = trimmed.substringAfterLast(' ').lowercase()
            return if (lastToken in NON_TERMINAL_ABBREVIATIONS) {
                EndpointHint.Hesitation
            } else {
                EndpointHint.TerminalPunctuation
            }
        }
        val words = trimmed.split(WHITESPACE).map(::normalizeWord).filter { it.isNotEmpty() }
        val lastWord = words.lastOrNull().orEmpty()
        if (lastWord.isEmpty()) return EndpointHint.Hesitation
        if (lastWord in DANGLING_WORDS && !endsWithCompletePhrasalPair(words)) {
            return EndpointHint.Hesitation
        }
        return EndpointHint.CompletePhrase
    }

    private fun endsWithCompletePhrasalPair(words: List<String>): Boolean {
        if (words.size < 2) return false
        return "${words[words.size - 2]} ${words[words.size - 1]}" in COMPLETE_PHRASAL_PAIRS
    }

    private fun extractStableClause(
        stableText: String,
        hint: EndpointHint,
        isSettling: Boolean,
    ): String {
        if (stableText.isEmpty()) return ""
        // Once briefly settling on a non-dangling phrase, the full stable text is ready.
        if (isSettling && (hint == EndpointHint.TerminalPunctuation || hint == EndpointHint.CompletePhrase)) {
            if (isValidStandaloneClause(stableText, allowSingleWord = true)) {
                return stableText
            }
        }
        // Scan for the longest completed clause boundary inside stableText while still speaking.
        var best = ""

        // 1. Terminal punctuation boundaries ('.', '?', '!', ';')
        var i = 0
        while (i < stableText.length) {
            val ch = stableText[i]
            val atEnd = i == stableText.lastIndex
            val followedBySpace = !atEnd && stableText[i + 1].isWhitespace()
            if ((ch == '?' || ch == '!' || ch == ';') && (atEnd || followedBySpace)) {
                val candidate = stableText.substring(0, i + 1).trim()
                if (isValidStandaloneClause(candidate, allowSingleWord = true)) {
                    best = candidate
                }
            } else if (ch == '.' && (atEnd || followedBySpace)) {
                val isEllipsis = (i > 0 && stableText[i - 1] == '.') || (!atEnd && stableText[i + 1] == '.')
                if (!isEllipsis) {
                    val candidate = stableText.substring(0, i + 1).trim()
                    val lastToken = candidate.substringAfterLast(' ').lowercase()
                    if (lastToken !in NON_TERMINAL_ABBREVIATIONS &&
                        isValidStandaloneClause(candidate, allowSingleWord = true)
                    ) {
                        best = candidate
                    }
                }
            }
            i++
        }

        // 2. Comma boundaries (guarding against short vocatives / discourse openers like "Hey Clark," or "Actually,")
        i = 0
        while (i < stableText.length) {
            if (stableText[i] == ',' && (i == stableText.lastIndex || stableText[i + 1].isWhitespace())) {
                val candidate = stableText.substring(0, i).trim()
                if (candidate.length > best.length && isValidStandaloneClause(candidate, allowSingleWord = false)) {
                    best = candidate
                }
            }
            i++
        }

        // 3. Multi-clause coordinating/sequential connectors ("Open GitHub and ...", "Open Chrome en ...")
        val tokens = splitTokensWithOffsets(stableText)
        for (idx in tokens.indices) {
            val word = normalizeWord(tokens[idx].text)
            if (word !in CLAUSE_CONNECTORS) continue
            if (idx < 2) continue // Require >= 2 words before connector so "Copy and paste" never splits.
            val prevWord = normalizeWord(tokens[idx - 1].text)
            if (prevWord in DANGLING_WORDS) continue
            if (prevWord in PAIRED_DIRECTION_WORDS) {
                val nextWord = tokens.getOrNull(idx + 1)?.text?.let(::normalizeWord)
                // Guard short paired idioms like "Scroll up and down" / "Move left and right" (idx <= 3),
                // and always guard when the following word is an explicit antonym ("links en rechts").
                if (nextWord in PAIRED_RIGHT_WORDS || (idx <= 3 && nextWord == null)) continue
            }
            val candidate = stableText.substring(0, tokens[idx].start).trimEnd(' ', ',', ';', ':')
            if (candidate.length > best.length && isValidStandaloneClause(candidate, allowSingleWord = false)) {
                best = candidate
            }
        }

        return best
    }

    private fun isValidStandaloneClause(candidate: String, allowSingleWord: Boolean): Boolean {
        val trimmed = candidate.trim()
        if (BARE_VOCATIVE_OPENER.matches(trimmed) || incompleteDutchRequest(trimmed)) return false
        val hasTerminalPunct = trimmed.endsWith('.') && !trimmed.endsWith("...") ||
            trimmed.endsWith('?') || trimmed.endsWith('!')
        val cleaned = trimmed.trimEnd('.', '?', '!', ';', ',', ':').trim()
        if (cleaned.isEmpty()) return false
        val words = cleaned.split(WHITESPACE).map(::normalizeWord).filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        if (!allowSingleWord && words.size < 2) return false
        if (!hasTerminalPunct && words.last() in DANGLING_WORDS && !endsWithCompletePhrasalPair(words)) {
            return false
        }
        if (words.size == 1 && words[0] in NON_ACTIONABLE_OPENERS) return false
        // Guard against 2-word discourse openers/vocatives like "Hey Clark", "Nee wacht", "No wait".
        if (words.size == 2 && words[0] in NON_ACTIONABLE_OPENERS &&
            (words[1] in NON_ACTIONABLE_OPENERS || !hasTerminalPunct)
        ) {
            return false
        }
        return true
    }

    private data class TokenSpan(val text: String, val start: Int, val end: Int)

    private fun splitTokensWithOffsets(text: String): List<TokenSpan> {
        val result = mutableListOf<TokenSpan>()
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            val start = i
            while (i < text.length && !text[i].isWhitespace()) i++
            result.add(TokenSpan(text.substring(start, i), start, i))
        }
        return result
    }

    private fun normalizeWord(token: String): String =
        token.lowercase().trim { !it.isLetterOrDigit() && it != '\'' }
}
