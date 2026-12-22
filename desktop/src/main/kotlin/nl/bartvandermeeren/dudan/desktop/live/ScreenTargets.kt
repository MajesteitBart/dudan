package nl.bartvandermeeren.dudan.desktop.live

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max

/**
 * Something on screen that can be clicked by name: a control Windows describes, or a line of text that was
 * only read from the picture. [words] is the text at that spot.
 */
internal class ScreenTarget(val element: HelperUiElement, val words: List<UiWord> = emptyList()) {
    val text = words.joinToString(" ") { it.text }
    val onlyText get() = element.controlType == TEXT

    /** The visible text says something else than the label. The label usually lags behind the screen. */
    fun contradicts(shown: String = text): Boolean {
        val a = ScreenNames.blur(ScreenNames.plain(shown))
        val b = ScreenNames.blur(ScreenNames.plain(element.name))
        // A field shows its contents, not its name. Icons are often read as a stray letter or two.
        if (element.controlType !in NAMED_BY_TEXT || a.length < 3 || b.isEmpty() || a in b || b in a) return false
        return ScreenNames.edits(a, b, b.length / 4) > b.length / 4 || a.takeLast(3) != b.takeLast(3)
    }

    /** The middle, or the word nearest to it for text and for a link that wraps, whose middle can be empty. */
    val point: Pair<Int, Int>
        get() {
            val middle = element.centerX to element.centerY
            if (!onlyText && words.distinctBy { it.line }.size < 2) return middle
            return words.map { it.rect.center }
                .minByOrNull { abs(it.first - middle.first) + abs(it.second - middle.second) } ?: middle
        }

    companion object {
        const val TEXT = "text"

        /** Controls whose visible text is their name, so text and label must tell the same story. */
        private val NAMED_BY_TEXT = setOf("button", "link", "menuitem", "tab", "checkbox", "radio", "treeitem")
    }
}

internal val HelperRect.center get() = x + width / 2 to y + height / 2
internal operator fun HelperRect.contains(point: Pair<Int, Int>) =
    point.first in x..x + width && point.second in y..y + height

internal enum class Refusal { Missing, Ambiguous, Contradiction }
internal data class TargetPick(val target: ScreenTarget? = null, val refusal: Refusal? = null)

/** Comparing names the way they appear on screen: forgiving about misread letters, strict about meaning. */
internal object ScreenNames {
    fun plain(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKD).lowercase().filter(Char::isLetterOrDigit)

    /** Letters that text recognition mixes up become the same letter. */
    fun blur(plain: String): String = plain.replace("rn", "m").replace("vv", "w")
        .replace('l', 'i').replace('1', 'i').replace('q', 'g').replace('0', 'o')

    fun edits(a: String, b: String, limit: Int): Int {
        if (abs(a.length - b.length) > limit) return limit + 1
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1).also { it[0] = i }
            for (j in 1..b.length) {
                next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            row = next
        }
        return row[b.length]
    }

    /** 3 exact, 2 a small reading mistake, 1 nearly the whole name, 0 something else. */
    fun fit(name: String, wanted: String): Int {
        val a = plain(name)
        val b = plain(wanted)
        // One letter is too easily a misread icon to bend the rules for.
        if (a.isEmpty() || b.length < 2) return if (name.isNotBlank() && name.trim() == wanted.trim()) 3 else 0
        if (a == b) return 3
        // Order 1042 and order 1043 are different things, however alike they look.
        if (numbers(a) != numbers(b)) return 0
        val x = blur(a)
        val y = blur(b)
        // A different beginning or ending is a different word: goedkeuren and goedkeuring, project and projects.
        if (x == y || y.length >= 8 && x.first() == y.first() && x.takeLast(3) == y.takeLast(3) && edits(x, y, 1) <= 1) return 2
        val names = name.split(spaces).map(::plain).filter(String::isNotEmpty)
        val goal = wanted.split(spaces).map(::plain).filter(String::isNotEmpty)
        return if (names.windowed(goal.size).any { it == goal } && b.length >= 0.8 * a.length) 1 else 0
    }

    /** Neighbouring words that together spell the name, also when it continues on the next line. */
    fun runs(words: List<UiWord>, wanted: String): List<List<UiWord>> {
        val goal = plain(wanted)
        if (goal.isEmpty()) return emptyList()
        return words.indices.mapNotNull { start ->
            var built = ""
            for (end in start until words.size) {
                built += plain(words[end].text)
                if (built == goal) return@mapNotNull words.subList(start, end + 1)
                if (!goal.startsWith(built)) return@mapNotNull null
            }
            null
        }
    }

    private fun numbers(text: String) = digits.findAll(text).map { it.value }.toList()
    private val digits = Regex("""\d+""")
    private val spaces = Regex("""\s+""")
}

/** Too few labels to know a window by, because the app describes little of itself or answered too late. */
internal val UiElementListResult.isSparse: Boolean
    get() = timedOut || elements.count { it.name.isNotBlank() && it.controlType != "document" } < FEW_CONTROLS

private const val FEW_CONTROLS = 12

/** Everything in a window that can be named, from Windows' own labels and the text in its picture. */
internal class ScreenTargets(private val list: UiElementListResult) {
    private val words = list.words
    private val lines = lines(words)

    val controls: List<ScreenTarget> = list.elements.map { control ->
        // A document covers the whole page, so its text says nothing about its name.
        if (control.controlType == "document") ScreenTarget(control)
        else ScreenTarget(control, words.filter { it.rect.center in control.rect }.sortedWith(compareBy({ it.line }, { it.rect.x })))
    }

    /** Lines that no label already covers, such as everything inside a drawing canvas. */
    val textOnly: List<ScreenTarget> = run {
        val first = (list.elements.maxOfOrNull { it.id } ?: 0) + 1
        val shown = lines.filter { line ->
            val middle = union(line).center
            val name = ScreenNames.plain(line.joinToString("") { it.text })
            name.length > 1 && controls.none {
                it.element.controlType != "document" && middle in it.element.rect && name in ScreenNames.plain(it.element.name)
            }
        }
        shown.mapIndexed { i, line -> ScreenTarget(textElement(first + i, line), line) }
    }

    /** Refuses when nothing fits, when two different places fit equally well, or when text and label disagree. */
    fun find(wanted: String): TargetPick {
        val ranked = (controls.filter { it.element.controlType != "document" } + textOnly).mapNotNull { target ->
            val level = max(ScreenNames.fit(target.text, wanted), ScreenNames.fit(target.element.name, wanted))
            // A real control wins over a caption with the same words beside it.
            if (level == 0) null else target to level * 2 + if (target.onlyText) 0 else 1
        }
        val top = ranked.maxOfOrNull { it.second } ?: return inSentence(wanted)
        val best = ranked.filter { it.second == top }.map { it.first }
        if (best.any { !samePlace(best.first(), it) }) return TargetPick(refusal = Refusal.Ambiguous)
        val target = best.minBy { it.element.rect.width.toLong() * it.element.rect.height }
        if (target.contradicts()) return TargetPick(refusal = Refusal.Contradiction)
        if (ScreenNames.fit(target.text, wanted) >= top / 2) return TargetPick(target)
        // The label matched, so other text inside may belong to something else, like a link in a search field.
        return TargetPick(ScreenTarget(target.element, ScreenNames.runs(target.words, wanted).firstOrNull().orEmpty()))
    }

    /**
     * The controls that share a word with the goal first, up to what a prompt can carry, in reading order. Text from
     * the picture only fills the gap when an app describes little of itself. Otherwise it repeats the labels.
     */
    fun forPlanner(goal: String, withText: Boolean = true): List<HelperUiElement> {
        val wanted = goal.split(Regex("""\W+""")).filter { it.length >= 3 }
        val shown = controls.map { it.element }
            .sortedByDescending { el -> if (el.focused) wanted.size + 1 else wanted.count { el.name.contains(it, ignoreCase = true) } }
            .take(PLANNER_CONTROLS).sortedBy { it.id }
        return if (withText && list.isSparse) shown + textOnly.take(PLANNER_LINES).map { it.element } else shown
    }

    fun byId(id: Int): ScreenTarget? = (controls + textOnly).firstOrNull { it.element.id == id }

    /** Such as a link. Short lines don't count: "Save and close" is a different button, not a place to click "Save". */
    private fun inSentence(wanted: String): TargetPick {
        if (ScreenNames.plain(wanted).length < 4) return TargetPick(refusal = Refusal.Missing)
        val buttons = controls.filter { it.element.controlType != "document" }.map { it.element.rect }
        val found = lines(words.filter { word -> buttons.none { word.rect.center in it } })
            .filter { it.size >= 5 }.flatMap { ScreenNames.runs(it, wanted) }
        val only = found.singleOrNull()
            ?: return TargetPick(refusal = if (found.isEmpty()) Refusal.Missing else Refusal.Ambiguous)
        return TargetPick(ScreenTarget(textElement(0, only), only))
    }

    private companion object {
        const val PLANNER_CONTROLS = 60
        const val PLANNER_LINES = 40
    }

    /** Without a size the place is unknown, so two of those are never the same one. */
    private fun samePlace(a: ScreenTarget, b: ScreenTarget) = a === b || a.element.rect.width > 0 && b.element.rect.width > 0 &&
        (b.element.rect.center in a.element.rect || a.element.rect.center in b.element.rect)

    private fun textElement(id: Int, line: List<UiWord>): HelperUiElement {
        val rect = union(line)
        return HelperUiElement(
            id = id, name = line.joinToString(" ") { it.text }, controlType = ScreenTarget.TEXT, rect = rect,
            centerX = rect.center.first, centerY = rect.center.second, hwnd = list.hwnd,
        )
    }

    /** Neighbouring words on one line, split at column-sized gaps. */
    private fun lines(words: List<UiWord>): List<List<UiWord>> {
        val found = mutableListOf<MutableList<UiWord>>()
        for (word in words.sortedWith(compareBy({ it.line }, { it.rect.x }))) {
            val last = found.lastOrNull()?.last()
            if (last != null && last.line == word.line &&
                word.rect.x - (last.rect.x + last.rect.width) < 1.5 * max(word.rect.height, 8)
            ) found.last() += word else found += mutableListOf(word)
        }
        return found
    }
}

internal fun union(words: List<UiWord>): HelperRect {
    val left = words.minOf { it.rect.x }
    val top = words.minOf { it.rect.y }
    return HelperRect(left, top, words.maxOf { it.rect.x + it.rect.width } - left, words.maxOf { it.rect.y + it.rect.height } - top)
}

/**
 * Reads the target again on the real screen, as the last step before a click. It compares what the target says, so
 * hovering or an animation is fine, while a target that moved, changed its name or got covered is not.
 */
internal suspend fun LiveHelper.stillShows(target: ScreenTarget): Boolean {
    if ("ui_text" !in capabilities) return !target.onlyText
    val expected = ScreenNames.runs(target.words, target.element.name).firstOrNull()
        ?: target.words.takeIf { it.size <= MAX_CHECKED_WORDS }.orEmpty()
    val spot = if (expected.isEmpty()) target.element.rect else union(expected)
    // A control the size of a page has no single name to check. Windows has already confirmed it.
    if (expected.isEmpty() && spot.width.toLong() * spot.height > MAX_ICON_AREA) return true
    // Cut out exactly along a link, "Betalingen" reads as "Betalinqer".
    val rect = HelperRect(spot.x - CHECK_MARGIN, spot.y - CHECK_MARGIN, spot.width + 2 * CHECK_MARGIN, spot.height + 2 * CHECK_MARGIN)
    val now = readUiText(target.element.hwnd, rect, timeoutMs = 120L)
    if (now.covered) return false
    val shown = now.words.joinToString(" ") { it.text }
    return when {
        now.timedOut || shown.isBlank() -> !target.onlyText
        expected.isEmpty() -> !target.contradicts(shown)
        else -> ScreenNames.fit(shown, expected.joinToString(" ") { it.text }) > 0
    }
}

private const val MAX_CHECKED_WORDS = 8
private const val CHECK_MARGIN = 4
private const val MAX_ICON_AREA = 60_000L
