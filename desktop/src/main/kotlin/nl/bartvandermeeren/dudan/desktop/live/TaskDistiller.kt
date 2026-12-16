package nl.bartvandermeeren.dudan.desktop.live

/**
 * Distills messy spoken Dutch or English utterances into a crisp 2-6 word task title
 * in sub-millisecond time so the overlay never flashes raw voice transcriptions.
 */
object TaskDistiller {
    private val LEADING_FILLERS = listOf(
        "uhh ", "uh ", "um ", "umm ", "eh ", "ehm ", "nou ", "dus ", "oké ", "okay ", "ok ",
        "hey dudan ", "hi dudan ", "dudan ", "hey ", "hoi ", "hallo ",
        "can you please ", "could you please ", "would you please ", "please ",
        "can you just ", "could you just ", "can you ", "could you ", "would you ", "just ",
        "i want you to ", "i need you to ", "help me ", "go ahead and ",
        "kun je alsjeblieft ", "zou je alsjeblieft ", "wil je alsjeblieft ",
        "kun je heel even ", "zou je heel even ", "wil je heel even ",
        "kun je even ", "zou je even ", "wil je even ",
        "kun je ", "zou je ", "wil je ", "mag je ", "ga even ", "doe even ", "even ", "heel even ",
        "alsjeblieft ", "effe ",
    )

    private val TRAILING_FILLERS = listOf(
        " for me please", " for me", " please", " thanks", " thank you",
        " voor mij alsjeblieft", " voor mij", " alsjeblieft", " dank je", " bedankt", " graag",
    )

    private val PRESERVE_ACRONYMS = mapOf(
        "captcha" to "CAPTCHA",
        "api" to "API",
        "url" to "URL",
        "pr" to "PR",
        "prs" to "PRs",
        "pdf" to "PDF",
        "sql" to "SQL",
        "html" to "HTML",
        "css" to "CSS",
        "ui" to "UI",
        "ux" to "UX",
        "ai" to "AI",
        "llm" to "LLM",
        "vpn" to "VPN",
        "github" to "GitHub",
        "youtube" to "YouTube",
        "chatgpt" to "ChatGPT",
        "openai" to "OpenAI",
        "minecraft" to "Minecraft",
        "dudan" to "Dudan",
    )

    fun distill(rawUtterance: String, maxWords: Int = 6, maxChars: Int = 38): String {
        // A resumed hands-free instruction also carries corrections and prior step details.
        var text = rawUtterance.removePrefix("Keep unfinished parts of: ").substringBefore("\nCorrection: ")
            .replace(Regex("""[\r\n\t]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimEnd('.', '!', '?', ',', ';')

        if (text.isEmpty()) return "Working"

        // Strip repeated conversational filler prefixes ("uhh hey can you please ...").
        var changed = true
        while (changed) {
            changed = false
            val lower = text.lowercase()
            for (prefix in LEADING_FILLERS) {
                if (lower.startsWith(prefix) && text.length > prefix.length) {
                    text = text.substring(prefix.length).trimStart(',', ' ')
                    changed = true
                    break
                }
            }
        }

        // Strip polite trailing tails ("... for me please").
        changed = true
        while (changed) {
            changed = false
            val lower = text.lowercase()
            for (suffix in TRAILING_FILLERS) {
                if (lower.endsWith(suffix) && text.length > suffix.length + 2) {
                    text = text.substring(0, text.length - suffix.length).trimEnd(',', ' ')
                    changed = true
                    break
                }
            }
        }

        val words = text.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return "Working"

        val normalized = words.take(maxWords).mapIndexed { idx, token ->
            val cleanLower = token.lowercase().trim(',', '.', '!', '?')
            val known = PRESERVE_ACRONYMS[cleanLower]
            when {
                known != null -> token.replace(cleanLower, known, ignoreCase = true)
                idx == 0 -> token.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                else -> token
            }
        }

        val joined = normalized.joinToString(" ")
        return if (joined.length <= maxChars) {
            joined
        } else {
            val cut = joined.take(maxChars - 1)
            val boundary = cut.lastIndexOf(' ')
            val trimmed = if (boundary >= 12) cut.substring(0, boundary) else cut
            "$trimmed…"
        }
    }

    fun distillLocalCommands(commands: List<LiveCommand>, fallbackUtterance: String): String {
        val first = commands.firstOrNull() ?: return distill(fallbackUtterance)
        return when (first) {
            is LiveCommand.Scroll -> when {
                first.dy < 0 -> "Scroll down"
                first.dy > 0 -> "Scroll up"
                first.dx < 0 -> "Scroll left"
                else -> "Scroll right"
            }
            is LiveCommand.FocusWindow -> "Switch to ${distill(first.query, maxWords = 3, maxChars = 24)}"
            is LiveCommand.TypeText -> "Type message"
            is LiveCommand.Press -> when (first.chord.lowercase()) {
                "ctrl+t" -> "New tab"
                "ctrl+w" -> "Close tab"
                "ctrl+tab" -> "Next tab"
                "ctrl+shift+tab" -> "Previous tab"
                "ctrl+shift+t" -> "Reopen tab"
                "alt+left" -> "Go back"
                "alt+right" -> "Go forward"
                "ctrl+r" -> "Refresh page"
                "ctrl+c" -> "Copy"
                "ctrl+v" -> "Paste"
                "ctrl+z" -> "Undo"
                else -> "Press ${first.chord}"
            }
            is LiveCommand.ClickElement -> if (first.label.isNotBlank()) "Click ${distill(first.label, maxWords = 3, maxChars = 24)}" else "Click control"
            is LiveCommand.ArrangeWindow -> "Tile ${first.layout}"
            is LiveCommand.LaunchApp -> "Open ${distill(first.target, maxWords = 3, maxChars = 24)}"
            is LiveCommand.Annotate -> if (first.label.isNotBlank()) "Highlight ${distill(first.label, maxWords = 3, maxChars = 24)}" else "Highlight item"
            LiveCommand.ClearAnnotations -> "Clear highlights"
            is LiveCommand.SetSpeed -> "Cursor speed ${first.speed.id}"
            is LiveCommand.LearnMacro -> "Save shortcut"
            LiveCommand.PauseAlwaysOn -> "Pause listening"
            LiveCommand.Stop -> "Stop"
            else -> distill(fallbackUtterance)
        }
    }
}
