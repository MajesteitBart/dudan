package nl.bartvandermeeren.dudan.desktop.live

sealed interface LocalActionResult {
    val commands: List<LiveCommand>
    data class Commands(override val commands: List<LiveCommand>) : LocalActionResult
}

/** Only complete, literal commands for the current foreground. The planner chooses destinations. */
class LocalCommandGrammar {
    fun matchAction(raw: String): LocalActionResult? = match(raw)?.let { LocalActionResult.Commands(it) }

    fun match(raw: String): List<LiveCommand>? {
        if (BilingualClauseAnalyzer.isHardStop(raw)) return listOf(LiveCommand.Stop)
        val command = stripLeadingFillers(raw)
        if (isDirectDictation(raw)) return listOf(LiveCommand.TypeText(command.substringAfter(' ').trim()))
        val text = command.lowercase().trimEnd('.', '!', '?')
        return when (text) {
            "pause listening", "stop listening", "pauzeer luisteren", "stop met luisteren" ->
                listOf(LiveCommand.PauseAlwaysOn)
            "scroll down", "scroll omlaag", "scroll naar beneden" -> listOf(LiveCommand.Scroll(dy = -5))
            "scroll up", "scroll omhoog", "scroll naar boven" -> listOf(LiveCommand.Scroll(dy = 5))
            "scroll left", "scroll links" -> listOf(LiveCommand.Scroll(dx = -5))
            "scroll right", "scroll rechts" -> listOf(LiveCommand.Scroll(dx = 5))
            else -> {
                val keys = when {
                    text.startsWith("press ") -> text.removePrefix("press ")
                    text.startsWith("druk op ") -> text.removePrefix("druk op ")
                    else -> return null
                }.split('+', ' ')
                if (!keys.dropLast(1).all { it in modifiers }) return null
                val key = keys.last()
                if (!(key.length == 1 && key[0].isLetterOrDigit()) && key !in namedKeys) return null
                listOf(LiveCommand.Press(keys.joinToString("+")))
            }
        }
    }

    companion object {
        private val modifiers = setOf("ctrl", "alt", "shift", "win")
        private val namedKeys = setOf("enter", "return", "esc", "escape", "tab", "space", "backspace",
            "delete", "home", "end", "up", "down", "left", "right", "pgup", "pgdn", "plus", "minus") +
            (1..24).map { "f$it" }

        internal fun isDirectDictation(text: String): Boolean {
            val command = stripLeadingFillers(text)
            if (!command.startsWith("type ", true) && !command.startsWith("typ ", true)) return false
            val literal = command.substringAfter(' ').trim()
            return literal.isNotBlank() && !literal.endsWith(':') && ": " !in literal && !compound(literal) &&
                normalize(literal).split(' ').none { it in setOf("in", "into", "on", "op", "to", "naar") }
        }

        internal fun compound(text: String): Boolean =
            text.trimEnd('.', '!', '?').any { it in ",;.!?\n\r" } ||
                normalize(text).split(' ').any { it in setOf("and", "then", "en", "dan", "daarna",
                    "vervolgens", "meanwhile", "ondertussen", "instead", "toch", "or", "of",
                    "not", "niet", "but", "maar", "also", "ook") }

        internal fun stripLeadingFillers(text: String): String {
            var rest = text.trim()
            for (prefix in listOf("hey dudan", "dudan", "could you", "can you", "would you", "will you",
                "kun je", "kan je", "wil je", "zou je", "kunt u", "wilt u", "zou u",
                "please", "alsjeblieft", "alstublieft")) {
                if (rest.startsWith("$prefix ", true) || rest.startsWith("$prefix,", true)) {
                    rest = rest.drop(prefix.length).trimStart(' ', ',')
                }
            }
            return rest
        }

        internal fun stripTrailingPoliteFillers(text: String): String =
            text.trimEnd('.', '?', '!').removeSuffix(" please").removeSuffix(" alsjeblieft")

        // LocalRealtimeSpeech uses these only to label a provisional transcript.
        internal fun leadingClause(text: String): String? =
            text.findAnyOf(listOf(". ", ", ", "; ", " and ", " en "), ignoreCase = true)?.let { text.take(it.first) }

        internal fun localFocusTarget(text: String): String? {
            val prefix = listOf("switch to ", "wissel naar ", "focus ").firstOrNull { text.startsWith(it, true) }
                ?: return null
            return text.drop(prefix.length).trimEnd('.', '!').takeIf { it.isNotBlank() && !compound(it) }
        }

        fun normalize(text: String): String = text.lowercase()
            .split(' ', '.', ',', '!', '?', ';', ':', '\'', '"', '(', ')', '\n', '\t')
            .filter { it.isNotBlank() }.joinToString(" ")
    }
}
