package nl.bartvandermeeren.dudan.desktop.live

/**
 * Parses Freefall-style plain-text one-command-per-line DSL emitted by the streaming planner.
 * Each line is parsed and executed the millisecond its newline arrives over SSE.
 */
object CommandDslParser {
    private val RISKY_KEYWORDS = listOf(
        "send", "verstuur", "verzenden", "delete", "verwijder", "remove permanently",
        "pay", "betaal", "purchase", "koop", "buy now", "place order", "bestel",
        "submit payment", "merge", "publish", "publiceren", "format", "wipe", "shutdown",
        "transfer", "overmaken", "confirm order", "bevestig bestelling",
    )

    fun isRiskyLabel(label: String): Boolean {
        val lower = label.lowercase()
        return RISKY_KEYWORDS.any { lower.contains(it) }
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
            "click", "left_click" -> parseClick(rest, button = "left", count = 1, forcedRisky = forcedRisky)
            "double_click", "dclick", "doubleclick" -> parseClick(rest, button = "left", count = 2, forcedRisky = forcedRisky)
            "triple_click", "tclick" -> parseClick(rest, button = "left", count = 3, forcedRisky = forcedRisky)
            "right_click", "rclick", "rightclick" -> parseClick(rest, button = "right", count = 1, forcedRisky = forcedRisky)
            "middle_click", "mclick" -> parseClick(rest, button = "middle", count = 1, forcedRisky = forcedRisky)
            "move", "hover" -> {
                val nums = extractInts(rest, 2) ?: return null
                LiveCommand.Move(nums[0], nums[1])
            }
            "drag" -> {
                val nums = extractInts(rest, 4) ?: return null
                LiveCommand.Drag(nums[0], nums[1], nums[2], nums[3])
            }
            "scroll" -> parseScroll(rest)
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
