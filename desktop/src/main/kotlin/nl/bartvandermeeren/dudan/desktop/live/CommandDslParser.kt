package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull

/**
 * Parses Freefall-style plain-text one-command-per-line DSL emitted by the streaming planner.
 * Each line is parsed and executed the millisecond its newline arrives over SSE.
 */
object CommandDslParser {
    private val quotedPayload = Regex("""(?i)^(?:(?:[-*•]|\d+[.)])\s+)?(?:confirm\s+)?(?:type|write|remember)\s+(["'])""")

    /** A literal line break inside a payload is text, even when the next line resembles a command. */
    internal fun awaitingClosingQuote(line: String): Boolean {
        val opening = quotedPayload.find(line) ?: return false
        val start = opening.range.last
        val quote = line[start]
        // Dutch elisions like 's middags are unquoted text. Keep legacy single-quoted payloads.
        if (quote == '\'' && line.getOrNull(start + 2)?.isWhitespace() == true &&
            line[start + 1].lowercaseChar() in "stn") return false
        var open = true
        var lastQuote = start
        var i = start + 1
        while (i < line.length) {
            when (line[i]) {
                '\\' -> i++ // skip the escaped character, including a literal backslash
                quote -> {
                    if (quote == '"' || i == line.lastIndex) {
                        open = !open
                        lastQuote = i
                    }
                }
            }
            i++
        }
        // A malformed suffix must never absorb the next command into a note.
        check(open || lastQuote == line.lastIndex) { "Unexpected text after quoted payload" }
        return open
    }

    private val RISKY_KEYWORDS_REGEX = Regex(
        """(?i)(?<![\p{L}\d])(?:""" + listOf(
            "send", "resend", "verstuur", "versturen", "verzend", "verzenden",
            "delete", "deleting", "verwijder", "verwijderen", "remove", "removing",
            "pay", "paying", "payment", "betaal", "betalen", "purchase", "koop", "kopen", "buy", "buying",
            "checkout", "check out", "place order", "bestel", "bestellen", "bestelling plaatsen", "submit payment",
            "publish", "publishing", "publiceer", "publiceren", "deploy", "deploying", "merge", "merging",
            "transfer", "overmaken", "grant", "revoke", "approve", "goedkeuren",
            "confirm order", "bevestig bestelling", "format disk", "format drive", "format volume", "schijf formatteren", "wipe", "shutdown",
        ).joinToString("|") { Regex.escape(it) } + """)(?![\p{L}\d])""",
    )

    fun isRiskyLabel(label: String): Boolean {
        if (label.isBlank()) return false
        return RISKY_KEYWORDS_REGEX.containsMatchIn(label)
    }

    private fun excelTable(payload: String): LiveCommand.ExcelTable? {
        val table = runCatching { Json.decodeFromString<LiveCommand.ExcelTable>(payload) }.getOrNull() ?: return null
        fun valid(value: String, limit: Int) = value.isNotBlank() && value.length <= limit &&
            value.trimStart().first() !in "=+-@" && value.none(Char::isISOControl)

        val width = table.headers.size
        if (width !in 2..12 || table.rows.size !in 1..100 || table.headers.any { !valid(it, 64) } ||
            table.headers.map { it.trim().lowercase() }.distinct().size != width
        ) return null
        if (table.barTitle != null && (width != 2 || !valid(table.barTitle, 120))) return null
        return table.takeIf {
            it.rows.all { row ->
                row.size == width && (table.barTitle == null || (row[0].isString && !row[1].isString)) &&
                    row.all { cell ->
                        if (cell.isString) valid(cell.content, 256) else cell.doubleOrNull?.isFinite() == true
                    }
            }
        }
    }

    fun parseLine(rawLine: String): LiveCommand? {
        var line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("//") || line.startsWith("```")) {
            return null
        }
        // Strip leading bullet or step numbers if the model ever emits them (e.g. "1. click 100 200").
        line = line.replace(Regex("""^(?:[-*•]|\d+[.)])\s+"""), "").trim()
        if (line.isEmpty()) return null

        var forcedRisky = false
        if (line.startsWith("confirm ", ignoreCase = true)) {
            forcedRisky = true
            line = line.substring(8).trim()
        }

        val verb = line.substringBefore(' ').lowercase()
        val rest = line.substringAfter(' ', "").trim()

        return when (verb) {
            "reflex", "reflex_el" -> if (forcedRisky) null else ReflexCommand.parse(rest, verb == "reflex_el")
            "click", "left_click" -> parseClick(rest, button = "left", count = 1, forcedRisky = forcedRisky)
            "double_click", "dclick", "doubleclick" -> parseClick(rest, button = "left", count = 2, forcedRisky = forcedRisky)
            "triple_click", "tclick" -> parseClick(rest, button = "left", count = 3, forcedRisky = forcedRisky)
            "right_click", "rclick", "rightclick" -> parseClick(rest, button = "right", count = 1, forcedRisky = forcedRisky)
            "middle_click", "mclick" -> parseClick(rest, button = "middle", count = 1, forcedRisky = forcedRisky)
            "click_el", "click_element", "el_click" -> parseClickElement(rest, defaultButton = "left", count = 1, forcedRisky = forcedRisky)
            "double_click_el", "dclick_el", "double_click_element" -> parseClickElement(rest, defaultButton = "left", count = 2, forcedRisky = forcedRisky)
            "right_click_el", "rclick_el", "right_click_element" -> parseClickElement(rest, defaultButton = "right", count = 1, forcedRisky = forcedRisky)
            "middle_click_el", "mclick_el" -> parseClickElement(rest, defaultButton = "middle", count = 1, forcedRisky = forcedRisky)
            "annotate" -> parseAnnotate(rest)
            "clear_annotations", "clear_annotation", "unannotate" -> LiveCommand.ClearAnnotations
            "tile", "arrange", "arrange_window" -> parseArrangeWindow(rest)
            "launch", "open_app", "open_url" -> {
                val target = unquote(rest).trim()
                if (target.isEmpty()) null else LiveCommand.LaunchApp(target)
            }
            "move", "hover" -> {
                val nums = extractInts(rest, 2) ?: return null
                LiveCommand.Move(nums[0], nums[1])
            }
            "drag" -> {
                val nums = extractInts(rest, 4) ?: return null
                LiveCommand.Drag(nums[0], nums[1], nums[2], nums[3])
            }
            "excel_table" -> if (forcedRisky) null else excelTable(rest)
            "excel_bar_chart" -> when {
                forcedRisky -> null
                rest.isBlank() -> LiveCommand.ExcelBarChart()
                else -> runCatching { Json.decodeFromString<String>(rest) }.getOrNull()
                    ?.takeIf { it.isNotBlank() && it.length <= 120 && it.trimStart().first() !in "=+-@" && it.none(Char::isISOControl) }
                    ?.let { LiveCommand.ExcelBarChart(it) }
            }
            "stroke" -> {
                val coords = rest.split(Regex("""\s+"""), limit = 129)
                if (coords.size !in 4..128 || coords.size % 2 != 0) return null
                val values = coords.map { it.toIntOrNull() ?: return null }
                LiveCommand.Stroke(values.chunked(2) { (x, y) -> x to y })
            }
            "scroll" -> parseScroll(rest)
            "remember" -> unquote(rest).takeIf { it.isNotBlank() }?.let { LiveCommand.Remember(it) }
            "type", "write" -> {
                val text = unquote(rest)
                if (text.isEmpty()) null else LiveCommand.TypeText(text)
            }
            "press", "key", "hotkey" -> {
                if (rest.isEmpty()) return null
                val (chord, label) = splitFirstTokenAndLabel(rest)
                if (chord.isEmpty()) null
                else LiveCommand.Press(chord, label = label, risky = forcedRisky || isRiskyLabel(label))
            }
            "focus", "window", "focus_window" -> {
                val query = unquote(rest).trim()
                if (query.isEmpty()) null else LiveCommand.FocusWindow(query)
            }
            "inspect" -> if (forcedRisky) null else InspectRegion.parse(rest)
            "monitor", "switch_monitor", "inspect_monitor", "screen" -> {
                val nums = extractInts(rest, 1) ?: return null
                val idx = nums[0]
                if (idx < 0) null else LiveCommand.InspectMonitor(idx)
            }
            "ask", "ask_user", "clarify" -> {
                val question = unquote(rest).trim()
                if (question.isEmpty()) null else LiveCommand.AskUser(question)
            }
            "wait", "sleep" -> {
                val ms = rest.substringBefore(' ').toLongOrNull()?.coerceIn(50L, 5000L) ?: 300L
                LiveCommand.Wait(ms)
            }
            "highlight", "box" -> {
                val nums = extractInts(rest, 4) ?: return null
                val label = extractQuotedTail(rest)
                LiveCommand.Highlight(nums[0], nums[1], nums[2], nums[3], label)
            }
            "say", "status", "caption" -> {
                val text = unquote(rest).trim()
                if (text.isEmpty()) null else LiveCommand.Say(text)
            }
            "task", "title" -> {
                val title = unquote(rest).trim()
                if (title.isEmpty()) null else LiveCommand.TaskTitle(title)
            }
            "done", "finish" -> LiveCommand.Done(unquote(rest).trim().ifEmpty { "Done" })
            "agent", "ask_agent", "assistant", "escalate", "not_for_me" -> {
                val prompt = unquote(rest).trim()
                if (prompt.isEmpty()) null else LiveCommand.AskAgent(prompt, attachScreen = true)
            }
            "stop" -> LiveCommand.Stop
            else -> null
        }
    }

    private fun parseClick(rest: String, button: String, count: Int, forcedRisky: Boolean): LiveCommand.Click? {
        val nums = extractInts(rest, 2) ?: return null
        val label = extractQuotedTail(rest)
        val risky = forcedRisky || isRiskyLabel(label)
        return LiveCommand.Click(nums[0], nums[1], button = button, count = count, label = label, risky = risky)
    }

    private fun parseClickElement(
        rest: String,
        defaultButton: String,
        count: Int,
        forcedRisky: Boolean,
    ): LiveCommand.ClickElement? {
        val nums = extractInts(rest, 1) ?: return null
        val elementId = nums[0]
        if (elementId < 0) return null
        val headTokens = rest.substringBefore('"').trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val button = headTokens.drop(1).firstOrNull { it.lowercase() in setOf("left", "right", "middle") }?.lowercase()
            ?: defaultButton
        val label = extractQuotedTail(rest)
        val risky = forcedRisky || isRiskyLabel(label)
        return LiveCommand.ClickElement(
            elementId = elementId,
            button = button,
            count = count,
            label = label,
            risky = risky,
        )
    }

    private fun parseAnnotate(rest: String): LiveCommand.Annotate? {
        if (rest.isEmpty()) return null
        val rawKind = rest.substringBefore(' ').lowercase()
        val kind = when (rawKind) {
            "circle", "ring", "oval" -> "circle"
            "box", "rect", "rectangle" -> "box"
            "arrow", "point", "pointer" -> "arrow"
            "callout", "note", "badge", "label" -> "callout"
            else -> return null
        }
        val body = rest.substringAfter(' ', "").trim()
        if (body.isEmpty()) return null
        val colorHex = COLOR_HEX_REGEX.find(stripQuotedSegments(body))?.value.orEmpty()
        val label = extractQuotedTail(body)
        val head = body.substringBefore('"')
        val nums = Regex("""-?\d+""").findAll(head.replace(COLOR_HEX_REGEX, " "))
            .mapNotNull { it.value.toIntOrNull() }
            .toList()
        return when (kind) {
            "circle", "box" -> {
                if (nums.size < 4) return null
                LiveCommand.Annotate(
                    kind = kind,
                    x = nums[0],
                    y = nums[1],
                    w = nums[2].coerceAtLeast(1),
                    h = nums[3].coerceAtLeast(1),
                    label = label,
                    colorHex = colorHex,
                )
            }
            "arrow", "callout" -> {
                if (nums.size < 2) return null
                val w = if (nums.size >= 4) nums[2] else 0
                val h = if (nums.size >= 4) nums[3] else 0
                LiveCommand.Annotate(
                    kind = kind,
                    x = nums[0],
                    y = nums[1],
                    w = w,
                    h = h,
                    label = label,
                    colorHex = colorHex,
                )
            }
            else -> null
        }
    }

    private fun parseArrangeWindow(rest: String): LiveCommand.ArrangeWindow? {
        if (rest.isEmpty()) return null
        val rawLayout = rest.substringBefore(' ').lowercase()
        val layout = when (rawLayout) {
            "left", "half_left", "snap_left" -> "left"
            "right", "half_right", "snap_right" -> "right"
            "max", "maximize", "maximized", "full", "fullscreen" -> "max"
            "min", "minimize", "minimized" -> "min"
            "restore", "normal", "unmaximize" -> "restore"
            "top", "up" -> "top"
            "bottom", "down" -> "bottom"
            "center", "centre" -> "center"
            else -> return null
        }
        val tail = rest.substringAfter(' ', "").trim()
        if (tail.isEmpty()) return LiveCommand.ArrangeWindow(layout = layout)
        val quotedTarget = extractQuotedTail(tail)
        val outsideQuotes = stripQuotedSegments(tail).trim()
        val monitorRegex = Regex("""\b(?:(?:monitor|screen|mon)\s+)?(\d+)\b""", RegexOption.IGNORE_CASE)
        val monitorIdx = monitorRegex.find(outsideQuotes)?.groupValues?.get(1)?.toIntOrNull()
        val target = if (quotedTarget.isNotEmpty()) {
            quotedTarget
        } else {
            outsideQuotes.replace(monitorRegex, "").replace(Regex("""\s+"""), " ").trim()
        }
        return LiveCommand.ArrangeWindow(layout = layout, target = target, monitorIndex = monitorIdx)
    }

    private fun stripQuotedSegments(text: String): String =
        text.replace(Regex(""""(?:\\.|[^"\\])*""""), " ")

    private val COLOR_HEX_REGEX = Regex("""#[0-9A-Fa-f]{6}\b""")

    private fun parseScroll(rest: String): LiveCommand.Scroll? {
        val lower = rest.lowercase()
        if (lower.startsWith("down")) {
            val amount = rest.substringAfter(' ', "5").trim().toIntOrNull()?.coerceIn(1, 30) ?: 5
            return LiveCommand.Scroll(dy = -amount)
        }
        if (lower.startsWith("up")) {
            val amount = rest.substringAfter(' ', "5").trim().toIntOrNull()?.coerceIn(1, 30) ?: 5
            return LiveCommand.Scroll(dy = amount)
        }
        val ints = Regex("""-?\d+""").findAll(rest).mapNotNull { it.value.toIntOrNull() }.toList()
        return when (ints.size) {
            1 -> LiveCommand.Scroll(dy = ints[0].coerceIn(-30, 30))
            2 -> LiveCommand.Scroll(dx = ints[0].coerceIn(-30, 30), dy = ints[1].coerceIn(-30, 30))
            3 -> LiveCommand.Scroll(x = ints[0], y = ints[1], dy = ints[2].coerceIn(-30, 30))
            4 -> LiveCommand.Scroll(x = ints[0], y = ints[1], dx = ints[2].coerceIn(-30, 30), dy = ints[3].coerceIn(-30, 30))
            else -> null
        }
    }

    private fun extractInts(text: String, needed: Int): List<Int>? {
        val head = text.substringBefore('"')
        val found = Regex("""-?\d+""").findAll(head).mapNotNull { it.value.toIntOrNull() }.toList()
        return if (found.size >= needed) found.take(needed) else null
    }

    private fun extractQuotedTail(text: String): String {
        val firstQuote = text.indexOf('"')
        if (firstQuote < 0) return ""
        var i = firstQuote + 1
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                i += 2
            } else if (c == '"') {
                return unquote(text.substring(firstQuote, i + 1))
            } else {
                i++
            }
        }
        return unquote(text.substring(firstQuote))
    }

    private fun splitFirstTokenAndLabel(text: String): Pair<String, String> {
        val firstQuote = text.indexOf('"')
        return if (firstQuote >= 0) {
            text.substring(0, firstQuote).trim() to unquote(text.substring(firstQuote)).trim()
        } else {
            val token = text.substringBefore(' ').trim()
            val tail = text.substringAfter(' ', "").trim()
            token to tail
        }
    }

    internal fun unquote(raw: String): String {
        val t = raw.trim()
        if (t.length >= 2 && ((t.startsWith('"') && t.endsWith('"')) || (t.startsWith('\'') && t.endsWith('\'')))) {
            val inner = t.substring(1, t.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val c = inner[i]
                if (c == '\\' && i + 1 < inner.length) {
                    when (val n = inner[i + 1]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        '"' -> sb.append('"')
                        '\'' -> sb.append('\'')
                        '\\' -> sb.append('\\')
                        else -> {
                            sb.append('\\')
                            sb.append(n)
                        }
                    }
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }
        return t
    }
}
