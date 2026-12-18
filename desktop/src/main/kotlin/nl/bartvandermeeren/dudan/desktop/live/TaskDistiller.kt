package nl.bartvandermeeren.dudan.desktop.live

import nl.bartvandermeeren.dudan.desktop.liveText

/** Short provisional labels while the planner prepares a title. Never used to choose an action. */
object TaskDistiller {
    private val SPACE = Regex("""\s+""")
    private val SENTENCE_END = Regex("""[.!?;]+\s+""")
    private val LEADING_FILLER = Regex(
        """(?i)^(?:uh+|um+|ehm?|nou|dus|ok[ée]?|okay|well|so|hey|hi|hoi|hallo|dudan|actually|eigenlijk|""" +
            """(?:can|could|would|will) you|please|just|i (?:want|need) you to|i['’]d like you to|help me|go ahead and|let['’]s|""" +
            """(?:kun|kan|zou|wil|mag|kunt|wilt) (?:je|jij|u)|ik wil (?:graag )?dat je|laten we|ga even|doe even|(?:heel )?even|""" +
            """alsjeblieft|alstublieft|effe|graag|voor mij|voor me)(?:[,: ]+|$)""",
    )
    private val TRAILING_FILLER = Regex(
        """(?i)(?:^|[, ]+)(?:for me|please|thanks|thank you|voor mij|alsjeblieft|alstublieft|dank je|bedankt|graag|nu)$""",
    )
    private val CONVERSATIONAL_START = Regex("""(?i)^(?:i|we|you|ik|wij|jij|je|man|nee|no|ja|yes|hmm+)\b""")
    private val DUTCH_CREATION = Regex("""(?i)^een (.+?) maakt (van .+)$""")
    private val DUTCH_MODAL_ENDING = Regex("""(?i) (?:(?:even|voor mij|alsjeblieft|alstublieft) )?(?:(?:willen|kunnen) )?(openen|starten|sluiten)$""")
    private val DICTATION = Regex("""(?i)(?:^|[.?!;,] |\b(?:and|en|then|dan|daarna) )(?:type|typ)\s+""")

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
        "notepad" to "Notepad",
        "kladblok" to "Kladblok",
        "outlook" to "Outlook",
        "slack" to "Slack",
        "chrome" to "Chrome",
        "obsidian" to "Obsidian",
        "powerpoint" to "PowerPoint",
    )

    fun distill(rawUtterance: String, maxWords: Int = 6, maxChars: Int = 38): String {
        // LiveMemory appends refinements in order. Never use an earlier goal or completed step as the new title.
        val request = rawUtterance.substringBefore("\nAlready done:")
            .substringAfterLast("\nCorrection: ")
            .removePrefix("Keep unfinished parts of: ")
            .trim().replace(SPACE, " ")
        // A target or second sentence in dictation may require planning. Keep its contents off the bar.
        if (DICTATION.containsMatchIn(LocalCommandGrammar.stripLeadingFillers(request))) {
            return liveText("Type text", "Tekst typen")
        }
        val sentence = SENTENCE_END.split(request).lastOrNull { !TRAILING_FILLER.matches(it.trimEnd('.', '!', '?')) }
            .orEmpty()
        var text = sentence.trimEnd('.', '!', '?', ',', ';')
        while (LEADING_FILLER.containsMatchIn(text)) text = LEADING_FILLER.replaceFirst(text, "")
        while (TRAILING_FILLER.containsMatchIn(text)) text = TRAILING_FILLER.replaceFirst(text, "")
        if (DICTATION.containsMatchIn(text)) return liveText("Type text", "Tekst typen")
        text = DUTCH_MODAL_ENDING.replace(text, " $1")
        DUTCH_CREATION.matchEntire(text)?.let { text = it.groupValues[1] + " " + it.groupValues[2] }

        // A clipped conversational lead-in is worse than a neutral label. Wait for the planner
        // when there isn't a complete short phrase, including after a change of direction.
        if (text.isBlank() || text.length > maxChars || text.count { it == ' ' } >= maxWords ||
            CONVERSATIONAL_START.containsMatchIn(text) ||
            BilingualClauseAnalyzer.analyze(text, isSettling = true).stableClause != text
        ) return liveText("Working…", "Bezig…")
        return formatTitle(text, maxWords, maxChars)
    }

    /** Explicit planner titles and literal control names need formatting only. */
    internal fun formatTitle(title: String, maxWords: Int = 6, maxChars: Int = 38): String {
        val words = title.trim().trimEnd('.', '!', '?', ',', ';').split(SPACE)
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
        fun target(name: String) = formatTitle(name, maxWords = 3, maxChars = 24)
        return when (first) {
            is LiveCommand.Scroll -> when {
                first.dy < 0 -> liveText("Scroll down", "Omlaag scrollen")
                first.dy > 0 -> liveText("Scroll up", "Omhoog scrollen")
                first.dx < 0 -> liveText("Scroll left", "Naar links scrollen")
                else -> liveText("Scroll right", "Naar rechts scrollen")
            }
            is LiveCommand.FocusWindow -> liveText("Switch to ${target(first.query)}", "Naar ${target(first.query)}")
            is LiveCommand.ExcelBarChart -> liveText("Add a bar chart", "Staafdiagram toevoegen")
            is LiveCommand.ExcelTable -> if (first.barTitle == null) {
                liveText("Create Excel table", "Excel-tabel maken")
            } else {
                liveText("Create table and chart", "Tabel en grafiek maken")
            }
            is LiveCommand.TypeText -> liveText("Type text", "Tekst typen")
            is LiveCommand.Press -> when (first.chord.lowercase()) {
                "ctrl+t" -> liveText("New tab", "Nieuw tabblad")
                "ctrl+w" -> liveText("Close tab", "Tabblad sluiten")
                "ctrl+tab" -> liveText("Next tab", "Volgend tabblad")
                "ctrl+shift+tab" -> liveText("Previous tab", "Vorig tabblad")
                "ctrl+shift+t" -> liveText("Reopen tab", "Tabblad heropenen")
                "alt+left" -> liveText("Go back", "Terug")
                "alt+right" -> liveText("Go forward", "Vooruit")
                "ctrl+r" -> liveText("Refresh page", "Pagina vernieuwen")
                "ctrl+c" -> liveText("Copy", "Kopiëren")
                "ctrl+v" -> liveText("Paste", "Plakken")
                "ctrl+x" -> liveText("Cut", "Knippen")
                "ctrl+a" -> liveText("Select all", "Alles selecteren")
                "ctrl+s" -> liveText("Save", "Opslaan")
                "ctrl+f" -> liveText("Find", "Zoeken")
                "ctrl+l" -> liveText("Address bar", "Adresbalk")
                "ctrl+z" -> liveText("Undo", "Ongedaan maken")
                "ctrl+y" -> liveText("Redo", "Opnieuw uitvoeren")
                "ctrl+plus" -> liveText("Zoom in", "Inzoomen")
                "ctrl+minus" -> liveText("Zoom out", "Uitzoomen")
                "ctrl+0" -> liveText("Reset zoom", "Zoom herstellen")
                "win+left" -> liveText("Move window left", "Venster links zetten")
                "win+right" -> liveText("Move window right", "Venster rechts zetten")
                "win+up" -> liveText("Maximize window", "Venster maximaliseren")
                "win+down" -> liveText("Minimize window", "Venster minimaliseren")
                "alt+tab" -> liveText("Switch window", "Venster wisselen")
                "f11" -> liveText("Toggle fullscreen", "Volledig scherm wisselen")
                "pgdn" -> liveText("Page down", "Pagina omlaag")
                "pgup" -> liveText("Page up", "Pagina omhoog")
                "ctrl+home" -> liveText("Go to top", "Naar boven")
                "ctrl+end" -> liveText("Go to bottom", "Naar beneden")
                else -> liveText("Press ${first.chord}", "Druk op ${first.chord}")
            }
            is LiveCommand.ClickElement -> if (first.label.isNotBlank()) {
                liveText("Click ${target(first.label)}", "Klik op ${target(first.label)}")
            } else liveText("Click control", "Knop aanklikken")
            is LiveCommand.ArrangeWindow -> {
                val name = first.target.takeIf(String::isNotBlank)?.let(::target) ?: liveText("Window", "Venster")
                when (first.layout) {
                    "left" -> liveText("Move $name left", "$name links zetten")
                    "right" -> liveText("Move $name right", "$name rechts zetten")
                    "top" -> liveText("Move $name up", "$name boven zetten")
                    "bottom" -> liveText("Move $name down", "$name onder zetten")
                    else -> liveText("Arrange $name", "$name verplaatsen")
                }
            }
            is LiveCommand.LaunchApp -> liveText("Open ${target(first.target)}", "${target(first.target)} openen")
            is LiveCommand.Annotate -> if (first.label.isNotBlank()) {
                liveText("Highlight ${target(first.label)}", "${target(first.label)} markeren")
            } else liveText("Highlight item", "Onderdeel markeren")
            LiveCommand.ClearAnnotations, is LiveCommand.ClearMarks -> liveText("Clear highlights", "Markeringen wissen")
            is LiveCommand.SetSpeed -> liveText("Change cursor speed", "Cursorsnelheid wijzigen")
            is LiveCommand.LearnMacro -> liveText("Save shortcut", "Snelkoppeling opslaan")
            LiveCommand.PauseAlwaysOn -> liveText("Pause listening", "Luisteren pauzeren")
            LiveCommand.Stop -> liveText("Stop", "Stoppen")
            else -> distill(fallbackUtterance)
        }
    }
}
