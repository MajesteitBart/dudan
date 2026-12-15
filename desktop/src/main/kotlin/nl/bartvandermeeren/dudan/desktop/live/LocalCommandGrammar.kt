package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.ConcurrentHashMap

/**
 * Tier-1 zero-API command grammar (~1 ms).
 * Matches common English and Dutch navigation, scrolling, tab, window, typing, chord, and control
 * phrases locally without waiting on any model, plus session-learned voice macros.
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

    fun match(raw: String): List<LiveCommand>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val norm = normalize(trimmed)

        // Check session-learned macros first ("when I say archive do press e").
        macros[norm]?.let { line ->
            val parsed = CommandDslParser.parseLine(line)
            if (parsed != null) return listOf(parsed)
        }

        // Macro teaching phrase: "when I say <trigger> do <command>" / "als ik zeg <trigger> doe <command>"
        LEARN_EN.matchEntire(trimmed)?.let { m ->
            val trigger = m.groupValues[1].trim()
            val action = m.groupValues[2].trim()
            if (trigger.isNotEmpty() && action.isNotEmpty()) {
                return listOf(LiveCommand.LearnMacro(trigger, action))
            }
        }
        LEARN_NL.matchEntire(trimmed)?.let { m ->
            val trigger = m.groupValues[1].trim()
            val action = m.groupValues[2].trim()
            if (trigger.isNotEmpty() && action.isNotEmpty()) {
                return listOf(LiveCommand.LearnMacro(trigger, action))
            }
        }

        // Literal typing: "type hello world" / "typ hallo wereld"
        TYPE_PREFIX.matchEntire(trimmed)?.let { m ->
            val text = m.groupValues[2].trim()
            if (text.isNotEmpty()) return listOf(LiveCommand.TypeText(text))
        }

        // Direct key chord: "press ctrl+shift+t" / "druk op alt+tab"
        PRESS_PREFIX.matchEntire(trimmed)?.let { m ->
            val chord = m.groupValues[2].trim().replace(' ', '+')
            if (chord.isNotEmpty()) return listOf(LiveCommand.Press(chord))
        }

        // Focus window: "switch to zen", "focus notepad", "ga naar slack"
        // Exclude monitor/screen phrases so multi-monitor switches are handled by MonitorNavigator.
        FOCUS_PREFIX.matchEntire(trimmed)?.let { m ->
            val query = m.groupValues[2].trim()
            val lowerQuery = query.lowercase()
            val mentionsMonitor = MONITOR_WORDS.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lowerQuery) }
            if (query.isNotEmpty() && !mentionsMonitor && lowerQuery !in WINDOW_STOPWORDS) {
                return listOf(LiveCommand.FocusWindow(query))
            }
        }

        return when (norm) {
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
            "scroll down", "down", "scroll naar beneden", "omlaag", "naar beneden" -> listOf(LiveCommand.Scroll(dy = -5))
            "scroll down a lot", "scroll way down", "scroll ver omlaag", "scroll verder omlaag" -> listOf(LiveCommand.Scroll(dy = -14))
            "scroll down a little", "scroll down a bit", "klein stukje omlaag", "iets omlaag" -> listOf(LiveCommand.Scroll(dy = -2))
            "scroll up", "up", "scroll omhoog", "omhoog", "naar boven" -> listOf(LiveCommand.Scroll(dy = 5))
            "scroll up a lot", "scroll way up", "scroll ver omhoog" -> listOf(LiveCommand.Scroll(dy = 14))
            "scroll up a little", "scroll up a bit", "klein stukje omhoog", "iets omhoog" -> listOf(LiveCommand.Scroll(dy = 2))
            "scroll left", "scroll naar links" -> listOf(LiveCommand.Scroll(dx = -4))
            "scroll right", "scroll naar rechts" -> listOf(LiveCommand.Scroll(dx = 4))
            "page down", "pagina omlaag", "volgende pagina" -> listOf(LiveCommand.Press("pgdn"))
            "page up", "pagina omhoog", "vorige pagina" -> listOf(LiveCommand.Press("pgup"))
            "top", "top of page", "scroll to top", "back to top", "bovenaan", "naar bovenkant" -> listOf(LiveCommand.Press("ctrl+home"))
            "bottom", "bottom of page", "scroll to bottom", "onderaan", "naar onderkant" -> listOf(LiveCommand.Press("ctrl+end"))

            // Tabs & browser navigation
            "next tab", "volgende tab", "volgend tabblad" -> listOf(LiveCommand.Press("ctrl+tab"))
            "previous tab", "prev tab", "last tab", "vorige tab", "vorig tabblad" -> listOf(LiveCommand.Press("ctrl+shift+tab"))
            "new tab", "nieuwe tab", "nieuw tabblad" -> listOf(LiveCommand.Press("ctrl+t"))
            "close tab", "sluit tab", "sluit tabblad" -> listOf(LiveCommand.Press("ctrl+w"))
            "reopen tab", "reopen closed tab", "heropen tab", "heropen tabblad" -> listOf(LiveCommand.Press("ctrl+shift+t"))
            "go back", "back", "ga terug", "terug" -> listOf(LiveCommand.Press("alt+left"))
            "go forward", "forward", "ga vooruit", "vooruit" -> listOf(LiveCommand.Press("alt+right"))
            "refresh", "reload", "reload page", "ververs", "vernieuwen", "herlaad" -> listOf(LiveCommand.Press("ctrl+r"))
            "address bar", "url bar", "focus url", "adresbalk" -> listOf(LiveCommand.Press("ctrl+l"))

            // Window & zoom
            "zoom in", "inzoomen", "groter" -> listOf(LiveCommand.Press("ctrl+plus"))
            "zoom out", "uitzoomen", "kleiner" -> listOf(LiveCommand.Press("ctrl+minus"))
            "reset zoom", "zoom reset", "standaard zoom" -> listOf(LiveCommand.Press("ctrl+0"))
            "fullscreen", "full screen", "toggle fullscreen", "volledig scherm" -> listOf(LiveCommand.Press("f11"))
            "switch window", "next window", "wissel venster", "ander venster" -> listOf(LiveCommand.Press("alt+tab"))
            "minimize", "minimize window", "minimaliseer", "minimaliseren" -> listOf(LiveCommand.Press("win+down"))
            "maximize", "maximize window", "maximaliseer", "maximaliseren" -> listOf(LiveCommand.Press("win+up"))

            // Editing & common shortcuts
            "copy", "kopieer", "kopieren" -> listOf(LiveCommand.Press("ctrl+c"))
            "paste", "plak", "plakken" -> listOf(LiveCommand.Press("ctrl+v"))
            "cut", "knip", "knippen" -> listOf(LiveCommand.Press("ctrl+x"))
            "undo", "ongedaan maken" -> listOf(LiveCommand.Press("ctrl+z"))
            "redo", "opnieuw" -> listOf(LiveCommand.Press("ctrl+y"))
            "select all", "alles selecteren" -> listOf(LiveCommand.Press("ctrl+a"))
            "save", "opslaan" -> listOf(LiveCommand.Press("ctrl+s"))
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
    }

    companion object {
        private val LEARN_EN = Regex("""(?i)^when i say ["']?(.+?)["']?\s+(?:do|run|press)\s+(.+)$""")
        private val LEARN_NL = Regex("""(?i)^als ik zeg ["']?(.+?)["']?\s+(?:doe|voer uit)\s+(.+)$""")
        private val TYPE_PREFIX = Regex("""(?i)^(type|typ)\s+(.+)$""")
        private val PRESS_PREFIX = Regex("""(?i)^(press|hit|druk op)\s+([a-z0-9_+ -]{1,32})$""")
        private val FOCUS_PREFIX = Regex("""(?i)^(switch to|focus|go to window|ga naar|wissel naar)\s+(.+)$""")
        private val WINDOW_STOPWORDS = setOf("top", "bottom", "next", "previous", "back", "forward", "the", "this", "that")
        private val MONITOR_WORDS = setOf("screen", "screens", "monitor", "monitors", "display", "displays", "scherm", "schermen", "monitoren", "beeldscherm", "hoofdscherm")

        fun normalize(text: String): String = text
            .lowercase()
            .replace(Regex("""[.,!?;:'"()]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }
}
