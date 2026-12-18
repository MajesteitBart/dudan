package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.ConcurrentHashMap

/**
 * Result of matching an utterance against [LocalCommandGrammar.matchAction].
 * Extends Tier-1 local execution with URL navigation and app launching without modifying [LiveCommand].
 */
sealed interface LocalActionResult {
    /** Directly executable existing [LiveCommand] sequence (~1 ms). */
    data class Commands(val commands: List<LiveCommand>) : LocalActionResult

    /** Direct URL / website navigation ("ga naar marktplaats.nl", "open github.com", "go to github"). */
    data class OpenUrl(
        val url: String,
        val displayLabel: String,
    ) : LocalActionResult

    /** Direct app launch or window focus ("open de browser", "open chrome", "open kladblok", "open excalidraw"). */
    data class LaunchApp(
        val appId: String,
        val executableOrUri: String,
        val windowHints: List<String>,
        val displayLabel: String,
    ) : LocalActionResult
}

/**
 * Tier-1 zero-API command grammar (~1 ms).
 * Matches common English and Dutch navigation, scrolling, tab, window tiling, app launch,
 * URL navigation, typing, chord, and control phrases locally without waiting on any model,
 * plus session-learned voice macros.
 */
class LocalCommandGrammar {
    private val macros = ConcurrentHashMap<String, String>()

    fun learnMacro(trigger: String, commandLine: String) {
        val key = normalize(trigger)
        if (key.isNotEmpty() && commandLine.isNotBlank()) {
            macros[key] = commandLine.trim()
        }
    }

    fun macros(): Map<String, String> = macros.toMap()

    /**
     * Full local Tier-1 matcher returning either [LocalActionResult.Commands], [LocalActionResult.OpenUrl],
     * or [LocalActionResult.LaunchApp].
     */
    fun matchAction(raw: String): LocalActionResult? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        // Check existing LiveCommand matches first (macros, typing, chords, tabs, tiling, focus, etc.).
        match(trimmed)?.let { return LocalActionResult.Commands(it) }

        val stripped = cleanCommand(stripLeadingFillers(trimmed))
        if (stripped.isEmpty()) return null

        // Avoid hijacking multi-clause utterances into a single-target URL or app launch.
        if (CONTAINS_MULTI_CLAUSE.containsMatchIn(stripped)) return null

        matchUrlNavigation(stripped)?.let { return it }
        matchAppLaunch(stripped)?.let { return it }

        return null
    }

    fun match(raw: String): List<LiveCommand>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val rawNorm = normalize(trimmed)
        // Check session-learned macros on exact utterance first ("when I say archive do press e").
        macros[rawNorm]?.let { line ->
            val parsed = CommandDslParser.parseLine(line)
            if (parsed != null) return listOf(parsed)
        }

        val stripped = stripLeadingFillers(trimmed)
        if (stripped.isEmpty()) return null
        val strippedNorm = normalize(stripped)

        if (strippedNorm != rawNorm) {
            macros[strippedNorm]?.let { line ->
                val parsed = CommandDslParser.parseLine(line)
                if (parsed != null) return listOf(parsed)
            }
        }

        // Macro teaching phrase: "when I say <trigger> do <command>" / "als ik zeg <trigger> doe <command>"
        LEARN_EN.matchEntire(stripped)?.let { m ->
            val trigger = m.groupValues[1].trim()
            val action = m.groupValues[2].trim()
            if (trigger.isNotEmpty() && action.isNotEmpty()) {
                return listOf(LiveCommand.LearnMacro(trigger, action))
            }
        }
        LEARN_NL.matchEntire(stripped)?.let { m ->
            val trigger = m.groupValues[1].trim()
            val action = m.groupValues[2].trim()
            if (trigger.isNotEmpty() && action.isNotEmpty()) {
                return listOf(LiveCommand.LearnMacro(trigger, action))
            }
        }

        if (stripped.contains("excel", ignoreCase = true)) {
            spokenExcelTable(stripped)?.let { return listOf(it) }
            spokenExcelChart(stripped)?.let { return listOf(it) }
        }

        // Literal typing: "type hello world" / "typ hallo wereld" (preserves original casing)
        TYPE_PREFIX.matchEntire(stripped)?.let { m ->
            val text = m.groupValues[2].trim()
            if (text.isEmpty() || !isDirectDictation(stripped)) return null
            return listOf(LiveCommand.TypeText(text))
        }

        // Strip trailing polite fillers ("please", "alsjeblieft") for non-typing commands.
        val cleanCommand = cleanCommand(stripped)
        if (cleanCommand.isEmpty()) return null
        val norm = normalize(cleanCommand)

        // Direct key chord: "press ctrl+shift+t" / "druk op alt+tab"
        PRESS_PREFIX.matchEntire(cleanCommand)?.let { m ->
            val chord = m.groupValues[2].trim().replace(' ', '+')
            // "Press Downloads" and "druk op de knop" refer to controls, not keys.
            if (chord.split('+').all { KEY_NAME.matches(it) }) return listOf(LiveCommand.Press(chord))
        }

        // Check fixed EN/NL command phrases (including filler-cleaned variant such as "scroll even naar beneden").
        matchFixedPhrase(norm)?.let { return it }
        val innerFillerRemoved = removeInnerSoftFillers(norm)
        if (innerFillerRemoved != norm) {
            matchFixedPhrase(innerFillerRemoved)?.let { return it }
        }

        // Targeted window tiling: "Zet de browser links", "Zet Kladblok rechts", "Put Notepad on the right"
        matchTargetedWindowArrange(cleanCommand)?.let { return it }
        val cleanInnerRemoved = removeInnerSoftFillersPreservingCase(cleanCommand)
        if (!cleanInnerRemoved.equals(cleanCommand, ignoreCase = true)) {
            matchTargetedWindowArrange(cleanInnerRemoved)?.let { return it }
        }

        // Focus window: "switch to zen", "focus notepad", "ga naar slack"
        // Exclude monitor/screen phrases, URLs, known websites, and multi-clause/UI-location targets.
        FOCUS_PREFIX.matchEntire(cleanCommand)?.let { m ->
            val query = m.groupValues[2].trim().trimEnd('.', '?', '!')
            val lowerQuery = query.lowercase()
            val mentionsMonitor = MONITOR_WORDS.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lowerQuery) }
            val isUrlOrSite = parseDomainOrSite(lowerQuery) != null
            val hasMultiClause = CONTAINS_MULTI_CLAUSE.containsMatchIn(lowerQuery)
            val hasNonWindowWord = NON_WINDOW_TARGET_WORDS.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lowerQuery) }
            if (query.isNotEmpty() && !mentionsMonitor && !isUrlOrSite && !hasMultiClause && !hasNonWindowWord &&
                lowerQuery !in WINDOW_STOPWORDS
            ) {
                return listOf(LiveCommand.FocusWindow(query))
            }
        }

        return null
    }

    private fun matchFixedPhrase(norm: String): List<LiveCommand>? = when (norm) {
        // Stop / listening / speed controls
        "stop", "cancel", "abort", "halt", "annuleer", "stoppen",
        "nee stop", "no stop", "ho stop", "wacht stop", "stop maar", "stop nu", "stop daarmee",
        "stop please", "stop now", "cancel that", "abort that", "hou op", "kappen",
        -> listOf(LiveCommand.Stop)
        "pause listening", "stop listening", "mute live", "pauzeer luisteren", "stop met luisteren" ->
            listOf(LiveCommand.PauseAlwaysOn)
        "faster", "go faster", "sneller", "ga sneller" -> listOf(LiveCommand.SetSpeed(CursorSpeed.Fast))
        "instant", "instant cursor", "direct" -> listOf(LiveCommand.SetSpeed(CursorSpeed.Instant))
        "slower", "go slower", "langzamer", "ga langzamer" -> listOf(LiveCommand.SetSpeed(CursorSpeed.Slow))
        "normal speed", "normale snelheid" -> listOf(LiveCommand.SetSpeed(CursorSpeed.Normal))

        // Scrolling
        "scroll down", "down", "scroll naar beneden", "scroll omlaag", "omlaag", "naar beneden",
        "naar beneden scrollen", "omlaag scrollen", "scrollen naar beneden", "scrollen omlaag",
        -> listOf(LiveCommand.Scroll(dy = -5))
        "scroll down a lot", "scroll way down", "scroll ver omlaag", "scroll verder omlaag", "ver naar beneden scrollen" ->
            listOf(LiveCommand.Scroll(dy = -14))
        "scroll down a little", "scroll down a bit", "klein stukje omlaag", "iets omlaag", "stukje naar beneden" ->
            listOf(LiveCommand.Scroll(dy = -2))
        "scroll up", "up", "scroll omhoog", "scroll naar boven", "omhoog", "naar boven",
        "naar boven scrollen", "omhoog scrollen", "scrollen naar boven", "scrollen omhoog",
        -> listOf(LiveCommand.Scroll(dy = 5))
        "scroll up a lot", "scroll way up", "scroll ver omhoog", "ver naar boven scrollen" ->
            listOf(LiveCommand.Scroll(dy = 14))
        "scroll up a little", "scroll up a bit", "klein stukje omhoog", "iets omhoog", "stukje naar boven" ->
            listOf(LiveCommand.Scroll(dy = 2))
        "scroll left", "scroll naar links", "naar links scrollen" -> listOf(LiveCommand.Scroll(dx = -4))
        "scroll right", "scroll naar rechts", "naar rechts scrollen" -> listOf(LiveCommand.Scroll(dx = 4))
        "page down", "pagina omlaag", "volgende pagina" -> listOf(LiveCommand.Press("pgdn"))
        "page up", "pagina omhoog", "vorige pagina" -> listOf(LiveCommand.Press("pgup"))
        "top", "top of page", "scroll to top", "back to top", "bovenaan", "naar bovenkant", "naar de bovenkant" ->
            listOf(LiveCommand.Press("ctrl+home"))
        "bottom", "bottom of page", "scroll to bottom", "onderaan", "naar onderkant", "naar de onderkant" ->
            listOf(LiveCommand.Press("ctrl+end"))

        // Tabs & browser navigation
        "next tab", "switch to the next tab", "switch to next tab",
        "go to the next tab", "go to next tab", "open the next tab", "open next tab",
        "volgende tab", "volgend tabblad", "volgende tabblad",
        "naar volgend tabblad", "naar het volgende tabblad",
        "wissel naar het volgende tabblad", "wissel naar volgend tabblad", "wissel naar volgende tabblad",
        "ga naar het volgende tabblad", "ga naar volgend tabblad",
        "open het volgende tabblad", "open volgend tabblad",
        -> listOf(LiveCommand.Press("ctrl+tab"))
        "previous tab", "prev tab", "last tab",
        "switch to the previous tab", "switch to previous tab",
        "switch to the prev tab", "switch to prev tab",
        "switch to the last tab", "switch to last tab",
        "go to the previous tab", "go to previous tab",
        "go to the prev tab", "go to prev tab",
        "open the previous tab", "open previous tab",
        "vorige tab", "vorig tabblad", "vorige tabblad",
        "naar vorig tabblad", "naar het vorige tabblad",
        "wissel naar het vorige tabblad", "wissel naar vorig tabblad", "wissel naar vorige tabblad",
        "ga naar het vorige tabblad", "ga naar vorig tabblad",
        "open het vorige tabblad", "open vorig tabblad",
        -> listOf(LiveCommand.Press("ctrl+shift+tab"))
        "new tab", "open new tab", "open a new tab", "nieuwe tab", "nieuw tabblad", "nieuwe tabblad",
        "open nieuw tabblad", "open een nieuw tabblad", "nieuw tabblad openen", "een nieuw tabblad openen",
        -> listOf(LiveCommand.Press("ctrl+t"))
        "close tab", "close this tab", "sluit tab", "sluit tabblad", "sluit dit tabblad", "tabblad sluiten", "dit tabblad sluiten" ->
            listOf(LiveCommand.Press("ctrl+w"))
        "reopen tab", "reopen closed tab", "heropen tab", "heropen tabblad" -> listOf(LiveCommand.Press("ctrl+shift+t"))
        "go back", "ga terug", "teruggaan", "terug gaan" -> listOf(LiveCommand.Press("alt+left"))
        "go forward", "forward", "ga vooruit", "vooruit" -> listOf(LiveCommand.Press("alt+right"))
        "refresh", "reload", "reload page", "ververs", "vernieuwen", "herlaad", "herladen" -> listOf(LiveCommand.Press("ctrl+r"))
        "address bar", "url bar", "focus url", "adresbalk" -> listOf(LiveCommand.Press("ctrl+l"))

        // Window tiling, layout & zoom
        "zet links", "zet dit links", "zet hem links", "zet venster links", "links zetten", "naar links zetten",
        "put on the left", "put it on the left", "put this on the left", "tile left", "snap left",
        "move window left", "snap window left", "tile to the left",
        -> listOf(LiveCommand.Press("win+left"))
        "zet rechts", "zet dit rechts", "zet hem rechts", "zet venster rechts", "rechts zetten", "naar rechts zetten",
        "put on the right", "put it on the right", "put this on the right", "tile right", "snap right",
        "move window right", "snap window right", "tile to the right",
        -> listOf(LiveCommand.Press("win+right"))
        "zoom in", "zoom in a little", "zoom in a bit", "zoom een beetje in", "iets inzoomen", "inzoomen" ->
            listOf(LiveCommand.Press("ctrl+plus"))
        "zoom out", "zoom uit", "zoom out a little", "zoom out a bit", "zoom een beetje uit", "iets uitzoomen", "uitzoomen" ->
            listOf(LiveCommand.Press("ctrl+minus"))
        "reset zoom", "zoom reset", "standaard zoom" -> listOf(LiveCommand.Press("ctrl+0"))
        "fullscreen", "full screen", "toggle fullscreen", "volledig scherm" -> listOf(LiveCommand.Press("f11"))
        "switch window", "next window", "other window", "the other window",
        "wissel venster", "ander venster", "andere venster", "het andere venster", "volgend venster",
        -> listOf(LiveCommand.Press("alt+tab"))
        "minimize", "minimize window", "minimize this window", "minimaliseer", "minimaliseren",
        "minimaliseer venster", "minimaliseer dit venster", "venster minimaliseren",
        -> listOf(LiveCommand.Press("win+down"))
        "maximize", "maximize window", "maximize this window", "maximaliseer", "maximaliseren",
        "maximaliseer venster", "maximaliseer dit venster", "venster maximaliseren",
        -> listOf(LiveCommand.Press("win+up"))

        // Editing & common shortcuts
        "copy", "kopieer", "kopieren", "kopiëren" -> listOf(LiveCommand.Press("ctrl+c"))
        "paste", "plak", "plakken" -> listOf(LiveCommand.Press("ctrl+v"))
        "cut", "knip", "knippen" -> listOf(LiveCommand.Press("ctrl+x"))
        "undo", "ongedaan maken" -> listOf(LiveCommand.Press("ctrl+z"))
        "redo", "opnieuw uitvoeren" -> listOf(LiveCommand.Press("ctrl+y"))
        "select all", "selecteer alles", "alles selecteren" -> listOf(LiveCommand.Press("ctrl+a"))
        "save", "sla op", "opslaan" -> listOf(LiveCommand.Press("ctrl+s"))
        "find", "find on page", "zoek op pagina" -> listOf(LiveCommand.Press("ctrl+f"))
        "enter", "press enter", "hit enter", "druk op enter" -> listOf(LiveCommand.Press("enter"))
        "escape", "press escape", "esc", "druk op escape" -> listOf(LiveCommand.Press("esc"))
        "tab", "press tab", "druk op tab" -> listOf(LiveCommand.Press("tab"))
        "backspace", "delete word" -> listOf(LiveCommand.Press(if (norm == "delete word") "ctrl+backspace" else "backspace"))
        "mute", "unmute", "dempen" -> listOf(LiveCommand.Press("volume_mute"))
        "volume up", "harder", "geluid harder" -> listOf(LiveCommand.Press("volume_up"))
        "volume down", "zachter", "geluid zachter" -> listOf(LiveCommand.Press("volume_down"))
        "play", "pause", "play pause", "pauzeer", "afspelen" -> listOf(LiveCommand.Press("media_play_pause"))

        else -> null
    }

    private fun matchTargetedWindowArrange(cleaned: String): List<LiveCommand>? {
        val trimmed = cleaned.trim().trimEnd('.', '?', '!')
        if (trimmed.isEmpty()) return null
        val match = ARRANGE_NL.matchEntire(trimmed) ?: ARRANGE_EN.matchEntire(trimmed) ?: return null
        val verb = match.groupValues[1].lowercase()
        val rawTarget = match.groupValues[2].trim()
        val rawSide = match.groupValues[3].lowercase()
        val layout = when (rawSide) {
            "links", "linkerkant", "left" -> "left"
            "rechts", "rechterkant", "right" -> "right"
            "boven", "top" -> "top"
            "onder", "bottom" -> "bottom"
            else -> return null
        }
        val targetNorm = normalize(rawTarget)
        if (targetNorm.isEmpty()) return null
        if (targetNorm in PREPOSITION_ONLY_TARGETS) return null
        // Reserve "move/sleep/schuif it/this/that left" for canvas/in-app elements, not window tiling.
        if (verb in CANVAS_MOVE_VERBS && targetNorm in PRONOUN_TILING_TARGETS) return null
        if (targetNorm in GENERIC_TILING_TARGETS) {
            return listOf(LiveCommand.ArrangeWindow(layout = layout, target = ""))
        }
        if (CONTAINS_MULTI_CLAUSE.containsMatchIn(rawTarget)) return null
        val lowerTarget = rawTarget.lowercase()
        if (MONITOR_WORDS.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lowerTarget) }) return null
        val strippedTarget = stripLeadingTargetArticle(rawTarget)
        val strippedNorm = normalize(strippedTarget)
        if (strippedNorm.isEmpty() || strippedNorm in NON_TILING_TARGETS || strippedNorm in PREPOSITION_ONLY_TARGETS) return null
        if (verb in CANVAS_MOVE_VERBS && strippedNorm in PRONOUN_TILING_TARGETS) return null
        if (strippedNorm in GENERIC_TILING_TARGETS) {
            return listOf(LiveCommand.ArrangeWindow(layout = layout, target = ""))
        }
        return listOf(LiveCommand.ArrangeWindow(layout = layout, target = strippedTarget))
    }

    private fun matchUrlNavigation(cleaned: String): LocalActionResult.OpenUrl? {
        val m = URL_NAV_PREFIX.matchEntire(cleaned) ?: return null
        val target = m.groupValues[2].trim().trimEnd('.', '?', '!')
        if (target.isEmpty()) return null
        val (url, label) = parseDomainOrSite(target) ?: return null
        return LocalActionResult.OpenUrl(url = url, displayLabel = label)
    }

    private fun matchAppLaunch(cleaned: String): LocalActionResult.LaunchApp? {
        val m = OPEN_APP_PREFIX.matchEntire(cleaned) ?: return null
        return lookupKnownApp(m.groupValues[2])
    }

    companion object {
        private val LEARN_EN = Regex("""(?i)^when i say ["']?(.+?)["']?\s+(?:do|run|press)\s+(.+)$""")
        private val LEARN_NL = Regex("""(?i)^als ik zeg ["']?(.+?)["']?\s+(?:doe|voer uit)\s+(.+)$""")
        private val TYPE_PREFIX = Regex("""(?i)^(type|typ)\s+(.+)$""")
        // Dictation into an app or field requires the planner to locate the destination first.
        // When “in” might be part of the text itself, leave that distinction to the planner.
        private val TYPE_DESTINATION = Regex("""(?i)\b(?:into|in|on|op)\b""")
        private val TYPE_CONTINUATION = Regex(
            """(?i)(?:\b(?:and|en|then|dan|daarna|vervolgens)|[,;.!?])\s+(?:(?:then|dan)\s+)?""" +
                """(?:press|hit|click|open|go to|switch|send|save|druk|klik|ga naar|verstuur|stuur|sla)\b""",
        )

        // A colon may separate spoken instructions from the text to enter. Let the
        // planner see the whole request instead of typing the introduction literally.
        internal fun isDirectDictation(text: String): Boolean =
            !text.endsWith(':') && ": " !in text &&
                !TYPE_DESTINATION.containsMatchIn(text) && !TYPE_CONTINUATION.containsMatchIn(text)

        private val PRESS_PREFIX = Regex("""(?i)^(press|hit|druk op)\s+([a-z0-9_+ -]{1,32})$""")
        private val KEY_NAME = Regex(
            """(?i)[a-z0-9-]|f(?:[1-9]|1\d|2[0-4])|(?:right_?|r|l)?(?:ctrl|alt|shift|win)|control|option|altgr|meta|super|cmd|command|""" +
                """enter|ret(?:urn)?|esc(?:ape)?|tab|space(?:bar)?|backspace|bksp|bs|del(?:ete)?|ins(?:ert)?|home|end|page_?(?:up|down)|""" +
                """pgup|pgdn|(?:arrow_?)?(?:up|down|left|right)|plus|equals?|minus|dash|comma|period|dot|slash|backslash|semicolon|""" +
                """quote|apostrophe|[lr]bracket|(?:open|close)bracket|grave|backquote|tilde|caps_?lock|printscreen|prtsc|snapshot|pause|break""",
        )
        private val FOCUS_PREFIX = Regex("""(?i)^(switch to|focus|go to window|ga naar|wissel naar)\s+(.+)$""")
        private val URL_NAV_PREFIX = Regex("""(?i)^(ga naar|naar|go to|navigate to|open|browse to)\s+(.+)$""")
        private val OPEN_APP_PREFIX = Regex("""(?i)^(open|start|launch|openen)\s+(.+)$""")
        private val ARRANGE_NL = Regex(
            """(?i)^(zet|set|plaats|schuif|sleep)\s+(.+?)\s+(?:(?:aan|naar)\s+de\s+|naar\s+)?(links|rechts|linkerkant|rechterkant|boven|onder)$""",
        )
        private val ARRANGE_EN = Regex(
            """(?i)^(put|set|tile|snap|move|place)\s+(.+?)\s+(?:on\s+the\s+|to\s+the\s+|on\s+|to\s+)?(left|right|top|bottom)$""",
        )
        private val LEADING_TARGET_ARTICLE = Regex("""(?i)^(?:de|het|the|my|mijn|een|a|an)\s+""")

        private val LEADING_FILLER_STEP = Regex(
            """(?i)^(?:hey\s+dudan|dudan|ja|oké|oke|okay|ok|nou|eh|uh|um|well|so|dus|""" +
                """(?:kun|kan|wil|zou)\s+(?:je|jij)|(?:kunt|wilt|zou)\s+u|(?:can|could|would|will)\s+you|""" +
                """please|alsjeblieft|alstublieft|even|effe|graag|nu|just|voor\s+(?:mij|me))(?:[,:\s]+|$)""",
        )
        private val TRAILING_POLITE_FILLER = Regex(
            """(?i)[,\s]+(?:please|alsjeblieft|alstublieft|even|eens|maar|nu|now|voor\s+(?:mij|me)|for\s+me)[.?!]*$""",
        )
        private val INNER_SOFT_FILLER = Regex("""(?i)\b(?:even|eens|please|alsjeblieft|alstublieft|maar)\b""")
        private val DUTCH_LAUNCH = Regex("""(?i)^(.+?)\s+(?:(?:willen|kunnen)\s+)?(openen|starten|opstarten)$""")
        private val LAUNCH_FILLER = Regex("""(?i)^(open|start|launch)\s+(?:even|effe|eens|please|alsjeblieft|alstublieft)\s+""")
        private val CONTAINS_MULTI_CLAUSE = Regex("""(?i)\b(?:and|en|meanwhile|ondertussen|intussen|then|daarna)\b""")

        private val SPOKEN_DOT_WORD = Regex("""(?i)[,\s]+(?:punt|dot)[,\s.]*""")
        private val SPOKEN_OR_SPACED_DOT = Regex("""(?i)(?:[,\s]+(?:punt|dot)[,\s.]*|\s*\.\s*)""")
        private val DOMAIN_PATTERN = Regex(
            """(?i)^(?:https?://)?(?:www\.)?([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*\.(?:nl|com|org|net|io|dev|ai|eu|co|app|gg|tv|be|de|uk|gov|edu))(?:/[^\s]*)?$""",
        )

        private val KNOWN_SITES = mapOf(
            "github" to ("https://github.com" to "GitHub"),
            "marktplaats" to ("https://marktplaats.nl" to "Marktplaats"),
            "gmail" to ("https://mail.google.com" to "Gmail"),
            "youtube" to ("https://youtube.com" to "YouTube"),
            "wikipedia" to ("https://www.wikipedia.org" to "Wikipedia"),
            "google" to ("https://google.com" to "Google"),
            "linear" to ("https://linear.app" to "Linear"),
            "notion" to ("https://notion.so" to "Notion"),
            "chatgpt" to ("https://chatgpt.com" to "ChatGPT"),
        )

        // Keep canonical IDs aligned with validate_launch_target in dudan-live-win/src/input.rs.
        // Match spoken aliases separately from process and window hints ("olk", "winword", ...).
        private val KNOWN_APPS = buildMap<String, LocalActionResult.LaunchApp> {
            fun app(
                id: String,
                executable: String,
                label: String,
                hints: List<String> = listOf(id),
                vararg aliases: String,
            ) {
                val launch = LocalActionResult.LaunchApp(id, executable, hints, label)
                put(label.lowercase(), launch)
                aliases.forEach { put(it, launch) }
            }
            app("tldraw", "tldraw", "tldraw", listOf("tldraw office", "tldraw offline", "tldraw"), "tldraw office", "tldraw offline")
            app("browser", "https://", "Browser", listOf("zen", "chrome", "msedge", "edge", "firefox", "brave", "arc"))
            app("browser", "https://", "Zen Browser", listOf("zen", "zen browser"), "zen")
            app("chrome", "chrome.exe", "Chrome", listOf("chrome", "google chrome"), "google chrome")
            app("edge", "msedge.exe", "Edge", listOf("msedge", "edge", "microsoft edge"), "msedge", "microsoft edge")
            app("firefox", "firefox.exe", "Firefox", listOf("firefox"), "mozilla firefox")
            app("brave", "brave.exe", "Brave", listOf("brave"), "brave browser")
            app("notepad", "notepad.exe", "Notepad", listOf("notepad", "kladblok"), "kladblok")
            app("obsidian", "obsidian://", "Obsidian")
            app("excalidraw", "https://excalidraw.com", "Excalidraw")
            app("vscode", "code", "VS Code", listOf("visual studio code", "code"), "vscode", "visual studio code")
            val terminal = listOf("windows terminal", "powershell", "terminal")
            app("terminal", "wt.exe", "PowerShell", terminal)
            app("terminal", "wt.exe", "Terminal", terminal, "windows terminal", "wt")
            // Bare "settings" usually refers to the current app.
            app("settings", "ms-settings:", "Windows Settings", listOf("systemsettings", "windows settings", "windows-instellingen"),
                "windows instellingen", "windows-instellingen", "windows-settings")
            app("explorer", "explorer.exe", "Explorer", listOf("explorer", "file explorer", "verkenner"), "file explorer", "verkenner")
            app("calculator", "calc.exe", "Calculator", listOf("calculator", "rekenmachine"), "rekenmachine", "calc")
            app("outlook", "outlook.exe", "Outlook", listOf("outlook", "olk"), "microsoft outlook")
            app("word", "winword.exe", "Word", listOf("winword", "microsoft word"), "microsoft word")
            app("excel", "excel.exe", "Excel", listOf("excel"), "microsoft excel")
            app("powerpoint", "powerpnt.exe", "PowerPoint", listOf("powerpnt", "powerpoint"), "power point", "microsoft powerpoint")
            app("teams", "msteams:", "Teams", listOf("teams", "ms-teams"), "microsoft teams")
            app("slack", "slack:", "Slack")
            app("spotify", "spotify:", "Spotify")
            app("whatsapp", "whatsapp:", "WhatsApp")
            app("discord", "discord:", "Discord")
            app("figma", "figma:", "Figma")
            app("linear", "linear:", "Linear")
            app("notion", "notion:", "Notion")
            app("paint", "mspaint.exe", "Paint", listOf("mspaint", "paint"), "mspaint", "microsoft paint")
            app("taskmgr", "taskmgr.exe", "Task Manager", listOf("taskmgr", "task manager", "taakbeheer"), "taakbeheer", "taskmgr")
            app("snip", "ms-screenclip:", "Snipping Tool", listOf("snippingtool", "snipping tool", "knipprogramma"),
                "knipprogramma", "snippingtool", "snip")
        }

        private val CANVAS_MOVE_VERBS = setOf("move", "sleep", "schuif")
        private val PRONOUN_TILING_TARGETS = setOf(
            "dit", "hem", "het", "deze", "it", "this", "that",
        )
        private val GENERIC_TILING_TARGETS = PRONOUN_TILING_TARGETS + setOf(
            "window", "venster", "this window", "dit venster", "het venster", "the window",
        )
        private val PREPOSITION_ONLY_TARGETS = setOf(
            "to", "to the", "on", "on the", "aan", "aan de", "naar", "naar de", "in", "in de", "op", "op de",
        )
        private val NON_TILING_TARGETS = setOf(
            "mouse", "muis", "cursor", "pointer",
        )

        internal val launchAliases: String by lazy { KNOWN_APPS.values.map { it.appId }.distinct().joinToString() }

        private val nextClause = Regex("""(?i)[.,;!]\s+|\s+(?:and|en|then|daarna)\s+""")

        internal fun leadingClause(text: String): String? =
            nextClause.find(text)?.let { text.take(it.range.first) }

        /** A local pause may move focus to an existing app, never launch it or type ahead. */
        internal fun localFocusTarget(text: String): LocalActionResult.LaunchApp? {
            val target = FOCUS_PREFIX.matchEntire(text.trimEnd('.', '!'))?.groupValues?.get(2) ?: return null
            return lookupKnownApp(target)?.takeIf { it.executableOrUri.endsWith(".exe") }
        }

        internal fun lookupKnownApp(rawTarget: String): LocalActionResult.LaunchApp? {
            val rawNorm = normalize(rawTarget)
            if (rawNorm.isEmpty()) return null
            val stripped = rawNorm
                .removePrefix("de ")
                .removePrefix("het ")
                .removePrefix("the ")
                .removePrefix("my ")
                .removePrefix("mijn ")
                .removePrefix("een ")
                .removePrefix("a ")
                .removePrefix("an ")
                .trim()
            return KNOWN_APPS[rawNorm] ?: KNOWN_APPS[stripped]
        }

        private fun stripLeadingTargetArticle(rawTarget: String): String =
            LEADING_TARGET_ARTICLE.replaceFirst(rawTarget.trim(), "").trim()

        private val WINDOW_STOPWORDS = setOf(
            "top", "bottom", "next", "previous", "back", "forward", "the", "this", "that",
            "terug", "boven", "beneden", "links", "rechts", "omhoog", "omlaag",
        )
        private val MONITOR_WORDS = setOf(
            "screen", "screens", "monitor", "monitors", "display", "displays",
            "scherm", "schermen", "monitoren", "beeldscherm", "hoofdscherm",
        )
        private val NON_WINDOW_TARGET_WORDS = setOf(
            "favorieten", "bookmarks", "bovenkant", "onderkant", "tabblad", "pagina", "page",
            "thread", "voorstel", "proposal", "issue", "issues", "comment", "opmerking", "mijn", "my",
        )

        internal fun stripLeadingFillers(text: String): String {
            var current = text.trim()
            while (current.isNotEmpty()) {
                val match = LEADING_FILLER_STEP.find(current) ?: break
                val next = current.substring(match.range.last + 1).trim()
                if (next.isEmpty()) break
                current = next
            }
            return current
        }

        internal fun stripTrailingPoliteFillers(text: String): String {
            var current = text.trim()
            while (current.isNotEmpty()) {
                val next = TRAILING_POLITE_FILLER.replace(current, "").trim()
                if (next == current || next.isEmpty()) break
                current = next
            }
            return current
        }

        private fun cleanCommand(stripped: String): String {
            val command = stripTrailingPoliteFillers(stripped).trimEnd('.', '?', '!')
            // “Kun je Kladblok even openen?” and “Open even Kladblok” name the same target.
            DUTCH_LAUNCH.matchEntire(command)?.let { m ->
                val target = stripTrailingPoliteFillers(m.groupValues[1])
                val verb = if (m.groupValues[2].equals("openen", ignoreCase = true)) "open" else "start"
                return "$verb $target"
            }
            return LAUNCH_FILLER.replaceFirst(command, "$1 ")
        }

        private fun removeInnerSoftFillers(norm: String): String =
            INNER_SOFT_FILLER.replace(norm, " ").replace(Regex("""\s+"""), " ").trim()

        private fun removeInnerSoftFillersPreservingCase(text: String): String =
            INNER_SOFT_FILLER.replace(text, " ").replace(Regex("""\s+"""), " ").trim()

        private fun parseDomainOrSite(rawTarget: String): Pair<String, String>? {
            val cleaned = rawTarget.trim().trimEnd('.', '?', '!')
            if (cleaned.isEmpty()) return null
            val lower = cleaned.lowercase()
            KNOWN_SITES[lower]?.let { return it }

            val hasSpokenDotWord = SPOKEN_DOT_WORD.containsMatchIn(lower)
            val withDot = SPOKEN_OR_SPACED_DOT.replace(lower, ".").replace(Regex("""\.{2,}"""), ".")
            // Only collapse remaining spaces when spoken "punt"/"dot" was used (e.g. "markt plaats punt nl").
            val domainInput = if (hasSpokenDotWord) withDot.replace(" ", "") else withDot
            if (domainInput.contains(' ')) return null
            if (!DOMAIN_PATTERN.matches(domainInput)) return null
            val url = if (domainInput.startsWith("http://") || domainInput.startsWith("https://")) {
                domainInput
            } else {
                "https://$domainInput"
            }
            val label = domainInput.removePrefix("https://").removePrefix("http://").removePrefix("www.")
            return url to label
        }

        fun normalize(text: String): String = text
            .lowercase()
            .replace(Regex("""[.,!?;:'"()]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }
}
