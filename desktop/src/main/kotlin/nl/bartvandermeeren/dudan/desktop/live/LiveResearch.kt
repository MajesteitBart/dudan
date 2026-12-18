package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * One research goal per Live session. Only this owner (on the controller dispatcher) may publish
 * results. A newer instruction can narrow already verified results while summaries are in flight.
 */
internal class LiveResearch(
    private val scope: CoroutineScope,
    private val engine: ResearchEngine,
    private val enabled: () -> Boolean,
    private val trace: (String) -> Unit = {},
    private val worker: CoroutineContext = Dispatchers.Default,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val visit: (suspend (String, HelperCursorInfo?) -> HelperCursorInfo?)? = null,
) {
    private val mutable = MutableStateFlow<ResearchPanel?>(null)
    val panel = mutable.asStateFlow()
    private var goal: ResearchGoal? = null
    private var sourceLead: ResearchSource? = null
    private var lastSpeech = 0L
    private var revision = 0L
    // A recognized but incomplete preview can return true without starting work.
    internal val previewRevision get() = revision
    private var job: Job? = null
    private var available: ResearchPanel? = null
    private var visitPending = false
    private var visiting: Job? = null
    private var opening: Deferred<HelperCursorInfo?>? = null
    private var limit: Int? = null
    private data class Draft(val turn: Long, val words: String)
    private var draft: Draft? = null
    val working get() = mutable.value?.busy == true || visiting?.isActive == true || opening?.isActive == true

    private fun recent(window: Long = 20_000L) = now() - lastSpeech in 0..window

    /**
     * Act on a complete clause, including a new task while previous results are visible. A
     * recognizer may split the command into many items or emit the next correction in the same one.
     */
    fun preview(turn: Long, text: String, stableClause: String, allowNavigation: Boolean = false): Boolean {
        if (!enabled()) return false
        val explicit = sourceFor(text)
        val activeDraft = draft
        if (activeDraft != null && activeDraft.turn != turn) return explicit != null
        if (explicit == null && (goal == null && sourceLead == null || !recent() || !continuation(text))) return false
        if (excluded.containsMatchIn(text)) return false
        val stable = stableClause.trim()
        if (explicit != null && activeDraft == null && allowNavigation && visit != null) {
            // "Go to Wikipedia" is a complete action, even when the last word has no trailing
            // space yet. "Open YouTube ..." could still refer to settings or another control.
            val phrase = clean(text)
            if (directVisit.matches(phrase) ||
                (visitRequest.containsMatchIn(clean(stable)) && searchLead.containsMatchIn(phrase))
            ) openSite(explicit)
        }
        val end = sentenceEnd.findAll(stable).lastOrNull()?.range?.last ?: return true
        val words = stable.take(end + 1)
        if (activeDraft?.words == words || words.length < 8) return true
        val part = tail(words, activeDraft)
        if (part.isBlank() || navigation.matches(clean(part))) return true
        if (activeDraft == null && explicit != null && !search.containsMatchIn(part)) return true
        if (acceptPart(part, allowNavigation)) draft = Draft(turn, words)
        return true
    }

    // "Go to YouTube and find ..." commits only the site. Keep gathering the subject while the
    // homepage loads. Reuse this tab only after matching the foreground window and loaded title.
    private fun openSite(source: ResearchSource) {
        val open = visit ?: return
        if (sourceLead == source && opening != null && recent()) return
        dismiss()
        sourceLead = source
        lastSpeech = now()
        val home = if (source == ResearchSource.YouTube) "https://www.youtube.com/" else "https://www.wikipedia.org/"
        trace("research.destination")
        opening = scope.async(LiveTrace.context()) { open(home, null) }
    }

    private fun tail(text: String, previous: Draft?): String {
        if (previous == null) return text
        val prefix = previous.words.trimEnd('.', '!', '?', ' ')
        if (!text.startsWith(prefix, ignoreCase = true)) return text
        val separator = text.getOrNull(prefix.length)
        if (separator != null && separator !in " .,!?") return text
        return text.drop(prefix.length).trimStart(' ', '.', '!', '?', ',')
    }

    fun discardPreview(turn: Long?) {
        if (draft != null && (turn == null || turn == draft?.turn)) dismiss()
        else if (opening != null && goal == null) dismiss()
    }

    fun leaveForDesktop() {
        // Bare "go to <site>" keeps a short lead for an immediately following "and search ...".
        if (goal != null || opening != null) dismiss()
    }

    /** Return false to hand unrelated speech and ordinary browser operations to the desktop. */
    fun accept(text: String, turn: Long = 0, allowNavigation: Boolean = true): Boolean {
        if (!enabled() || text.isBlank()) return false
        val preview = draft?.takeIf { it.turn == turn }
        if (preview != null) {
            draft = null
            val remainder = tail(text, preview)
            if (remainder.isEmpty()) return true
            if (remainder != text && acceptPart(remainder, allowNavigation)) return true
            if (remainder == text) dismiss()
        }
        return acceptPart(text, allowNavigation)
    }

    private fun acceptPart(text: String, allowNavigation: Boolean): Boolean {
        // Split an in-line pause before extracting a query. It must not erase the requested order
        // or make a previous source the target of "wait".
        val stop = pauseClause.find(text)
        if (stop != null) {
            val before = text.take(stop.range.first).trim()
            val phrase = stop.groupValues[1]
            val after = text.drop(stop.range.last + 1).trimStart(' ', '.', ',', '!')
            if ((before.isBlank() || acceptPart(before, allowNavigation)) && cue(phrase)) {
                if (after.isBlank()) return true
                return acceptPart(after, allowNavigation)
            }
        }
        val explicit = sourceFor(text)
        val previous = goal
        if (previous != null && explicit == null && recent(90_000)) {
            if (cue(text)) return true
            val first = text.substringBefore(". ").trim()
            if (first != text && limitFrom(first) != null && detailsOnly(text.substringAfter(". "))) {
                return cue(first)
            }
        }
        if (explicit != null && navigation.matches(clean(LocalCommandGrammar.stripTrailingPoliteFillers(text)))) {
            if (allowNavigation && visit != null) {
                openSite(explicit)
                return true
            }
            if (previous != null) dismiss()
            sourceLead = explicit
            lastSpeech = now()
            if (allowNavigation) return false
            // A public source can still be searched with screen sharing off.
            val nl = dutch.containsMatchIn(text)
            mutable.value = ResearchGoal(explicit, "", nl).emptyPanel(
                if (nl) "Waar zal ik naar zoeken?" else "What should I look for?",
            )
            return true
        }
        val follow = explicit == null && recent() && continuation(text)
        val source = explicit ?: if (follow) previous?.source ?: sourceLead else null
        if (source == null || excluded.containsMatchIn(text) || isLikelyAside(text) ||
            (explicit != null && !search.containsMatchIn(text))
        ) {
            return false
        }
        if (follow && previous == null && !search.containsMatchIn(text)) return false
        val atSite = sourceLead == source && opening != null && recent()
        lastSpeech = now()
        sourceLead = null
        if (follow && previous != null && detailsOnly(text) &&
            (working || available?.items?.isNotEmpty() == true || mutable.value?.paused == true)
        ) {
            // Fields, links and captions are included from the outset.
            trace("research.fields-retained")
            return true
        }
        val accumulated = if (follow && previous != null) {
            val room = (3500 - text.length - 1).coerceAtLeast(0)
            previous.text.take(room) + " " + text
        } else text
        val nl = dutch.containsMatchIn(accumulated)
        val next = if (follow && previous != null) {
            // An exclusion or a request for another demonstration changes the selection,
            // not the public query. Still pass every constraint to the record selector.
            val sameTopic = source == ResearchSource.YouTube && refineVideos.containsMatchIn(clean(text))
            val topic = available?.takeIf { sameTopic && it.pageUrl.contains("/results?") }?.title.orEmpty()
            previous.copy(text = accumulated, dutch = nl, knownTopic = topic)
        } else ResearchGoal(source, accumulated, nl)
        if (!follow || previous == null) {
            if (!atSite) stopVisit()
            visitPending = allowNavigation && visit != null && (atSite || visitRequest.containsMatchIn(clean(text)))
            limit = null
            available = null
        }
        start(next)
        return true
    }

    fun cue(text: String): Boolean {
        val current = goal ?: run {
            if (opening == null || !BilingualClauseAnalyzer.isInterruptionCue(text)) return false
            dismiss()
            return true
        }
        if (BilingualClauseAnalyzer.isHardStop(text)) {
            dismiss()
            return true
        }
        if (BilingualClauseAnalyzer.isInterruptionCue(text)) {
            if (mutable.value?.paused == true) return true
            lastSpeech = now()
            cancel()
            stopVisit()
            mutable.value = mutable.value?.copy(busy = false, paused = true, message = "")
            trace("research.hold")
            return true
        }
        val count = limitFrom(text) ?: return false
        if (!recent(90_000)) return false
        lastSpeech = now()
        if (limit == count && mutable.value?.paused == false) return true
        limit = count
        val saved = available
        if (saved != null && saved.items.size >= count) {
            publish(saved)
            if (mutable.value?.busy == true && job?.isActive != true) start(current)
        } else if (job?.isActive != true || mutable.value?.paused == true) {
            start(current.copy(text = current.text + " " + text))
        }
        trace("research.limit")
        return true
    }

    private fun publish(result: ResearchPanel) {
        available = result
        mutable.value = result.copy(items = result.items.take(limit ?: result.items.size), paused = false)
        val open = visit ?: return
        if (!visitPending || result.paused || result.pageUrl.isBlank()) return
        // Wikipedia can give us the exact article. YouTube has a stable results URL immediately.
        if (result.items.isEmpty() && !result.pageUrl.startsWith("https://www.youtube.com/results?")) return
        visitPending = false
        val home = opening
        visiting = scope.launch(LiveTrace.context()) {
            val tab = if (home == null) null else home.await() ?: return@launch
            open(result.pageUrl, tab)
        }
    }

    private fun stopVisit() {
        opening?.cancel()
        opening = null
        visiting?.cancel()
        visiting = null
        visitPending = false
    }

    private fun start(next: ResearchGoal) {
        cancel()
        val version = revision
        goal = next
        lastSpeech = now()
        mutable.value = mutable.value?.takeIf { available != null && it.source == next.source.name }
            ?.copy(busy = true, paused = false, message = "") ?: next.emptyPanel()
        trace("research.begin.${next.source}")
        job = scope.launch(LiveTrace.context()) {
            val owner = this
            try {
                var finished = false
                val result = withContext(worker) {
                    engine.collect(next) { partial ->
                        owner.launch {
                            if (version == revision && !finished) {
                                if (partial.items.isNotEmpty() || mutable.value?.items.isNullOrEmpty()) publish(partial)
                                trace(if (partial.items.isEmpty()) "research.query" else "research.first-cards")
                            }
                        }
                    }
                }
                if (version != revision) return@launch
                finished = true
                publish(result)
                trace("research.result.${result.items.size}")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (version != revision) return@launch
                val message = if (next.dutch) "Zoeken is mislukt. Probeer het opnieuw." else "Search failed. Please try again."
                publish((available ?: next.emptyPanel()).copy(busy = false, message = message))
                trace("research.failed")
            }
        }
    }

    private fun cancel() {
        revision++
        job?.cancel()
        job = null
    }

    fun dismiss() {
        cancel()
        stopVisit()
        mutable.value = null
        sourceLead = null
        goal = null
        limit = null
        draft = null
        available = null
    }

    private fun limitFrom(text: String) = liveCountChange(text.trim().trimEnd('!', '.', ','))
    private fun clean(text: String) = LocalCommandGrammar.stripLeadingFillers(text).lowercase().trim().trimEnd('!', '.', '?', ',')
    private fun sourceFor(text: String): ResearchSource? {
        val normalized = clean(text)
        if (!request.containsMatchIn(normalized) || excluded.containsMatchIn(normalized)) return null
        val match = named.find(normalized)?.value ?: return null
        return if (match.startsWith("wiki")) ResearchSource.Wikipedia else ResearchSource.YouTube
    }

    private fun continuation(text: String): Boolean {
        val phrase = clean(text)
        if (desktopRequest.containsMatchIn(phrase)) return false
        return followup.containsMatchIn(phrase) || refineVideos.containsMatchIn(phrase) || detailsOnly(text)
    }
    private fun detailsOnly(text: String): Boolean {
        val phrase = clean(text)
        return detail.containsMatchIn(phrase) && !newSubject.containsMatchIn(phrase) &&
            !excluded.containsMatchIn(phrase) && (detailLead.containsMatchIn(phrase) ||
                dutchDetail.containsMatchIn(phrase))
    }

    private companion object {
        val sentenceEnd = Regex("""[.!?](?=\s|$)""")
        val pauseClause = Regex(
            """(?i)(?:^|[.!?]\s+)((?:(?:nee|no)[, ]+)?(?:wacht(?: even)?|wait|hold on)|stop(?: nu| now)?)(?=[.!?,]|$)""",
        )
        val named = Regex("""\b(?:you\s?tube|wiki\s?pedia)\b""")
        val prefix = """(?:(?:could you|can you|would you|please|wil je|kun je|kan je|zou je|ga even|even)\s+)?"""
        val site = """(?:you\s?tube(?:\.com)?|wiki\s?pedia(?:\.org)?)"""
        val go = """(?:go to|ga(?: even)? naar|visit|bezoek)"""
        val navigation = Regex("""$prefix(?:$go|open)\s+$site""")
        val directVisit = Regex("""$prefix$go\s+$site(?:[,.! ]+(?:and|en|then|daarna))?""")
        val visitRequest = Regex("""^${navigation.pattern}\b""")
        val searchLead = Regex("""^${navigation.pattern}[,.!? ]+(?:(?:and|en|then|daarna)\s+)?(?:find|search|look up|show|get|zoek|haal|vind|toon|geef|laat)\b""")
        val request = Regex("""^$prefix(?:go to|open|visit|find|search|look|list|show|get|give|i want|on|ga|bezoek|zoek|toon|vind|geef|laat|haal|ik wil|op|wikipedia|you\s?tube)\b""")
        val search = Regex("""(?i)\b(?:find|search|look up|list|show|get|give|collect|videos?|pictures?|summari[sz]e|zoek\w*|toon|vind\w*|geef|laat|haal|verzamel|samenvat\w*|foto\w*)\b""")
        val excluded = Regex("""(?i)\b(?:clark|klark|dictate|dicteer|typ|type|send|verstuur|stuur|upload|play|speel|subscribe|abonneer|delete|verwijder|download|publish|plaats|post|log in|sign in|like this)\b""")
        val dutch = Regex("""(?i)\b(?:zoek\w*|geef|naar|vind|toon|laat|bouwjaren|met|eerste|overzicht|foto|afbeelding\w*|samenvatting\w*|van de|op de)\b""")
        val refineVideos = Regex(
            """^(?:geen|zonder|without|exclude)\b|^(?:include|also include|ik wil|i want|waaronder)\s+(?:(?:an?|een)\s+)?(?:install\w*|test\w*|comparison|vergelijking|unboxing)\b""",
        )
        val desktopRequest = Regex("""\b(?:open|openen|click|klik|klikken|focus|switch to|wissel naar|scroll|tabblad|tab)\b""")
        val followup = Regex("""^(?:(?:and|en|then|daarna)\s+)?(?:find|search|look up|zoek|vind|of the|van de|van het|about|over|include|exclude|also include|without|geen|zonder|alleen|just the|only the|waaronder|ook een|neem ook|voeg|met een)\b""")
        val dutchDetail = Regex("""\b(?:foto|afbeelding\w*|motoren|bouwjaren)\b.*\berbij$""")
        val detailLead = Regex("""^(?:give|keep|include|add|show|with|for each|their|and|years?|model|links?|images?|pictures?|geef|behoud|houd?|met|per|en|in|een|voorbeeld|bouwjaren|foto)\b""")
        val detail = Regex("""\b(?:links?|urls?|pictures?|photos?|images?|summar\w*|engines?|years?|models?|names?|shows?|details?|afbeelding\w*|foto\w*|motor\w*|(?:bouw)?ja(?:ar|ren)|model\w*|namen|uitleg)\b""")
        val newSubject = Regex("""\b(?:of the|about|van de|over|instead|except|without|geen|zonder|alleen|only|last|first|eerste|laatste|nieuwe|ander\w*|other|different|change|replace|vervang|wijzig|table|test|install\w*)\b""")
    }
}
