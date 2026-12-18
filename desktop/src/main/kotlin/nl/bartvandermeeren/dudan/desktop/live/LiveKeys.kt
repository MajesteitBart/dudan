package nl.bartvandermeeren.dudan.desktop.live

/** Interpret planner key names before risk checks. Only one non-modifier per input batch. */
internal object LiveKeys {
    private val modifiers = setOf("ctrl", "alt", "shift", "win", "rctrl", "ralt", "rshift", "rwin")
    private fun token(name: String) = name.lowercase().filterNot { it.isWhitespace() || it == '_' }

    private val names = buildMap {
        fun key(canonical: String, vararg aliases: String) {
            put(token(canonical), canonical)
            for (name in aliases) put(token(name), canonical)
        }
        key("ctrl", "control", "lctrl", "lcontrol", "leftctrl", "leftcontrol")
        key("rctrl", "rcontrol", "rightctrl", "rightcontrol")
        key("alt", "option", "lalt", "lmenu", "leftalt")
        key("ralt", "rmenu", "rightalt", "altgr")
        key("shift", "lshift", "leftshift")
        key("rshift", "rightshift")
        key("win", "lwin", "meta", "super", "cmd", "command", "windows", "windowstoets")
        key("rwin", "rightwin")
        key("enter", "return", "ret", "invoertoets")
        key("esc", "escape")
        key("tab", "tabtoets")
        key("space", "spacebar", "spatie", "spatiebalk")
        key("backspace", "bs", "bksp")
        key("delete", "del", "verwijder", "wissen")
        key("insert", "ins", "invoegen")
        key("home", "begin")
        key("end", "einde")
        key("pageup", "pgup", "prior", "pagina omhoog")
        key("pagedown", "pgdn", "pgdown", "next", "pagina omlaag", "pagina naar beneden")
        key("up", "arrowup", "up arrow", "omhoog", "pijl omhoog")
        key("down", "arrowdown", "down arrow", "omlaag", "pijl omlaag")
        key("left", "arrowleft", "left arrow", "links", "pijl links", "pijl naar links")
        key("right", "arrowright", "right arrow", "rechts", "pijl rechts", "pijl naar rechts")
        key("multiply", "*", "×", "times", "asterisk", "numpad multiply", "keer", "maal", "vermenigvuldigen")
        key("divide", "/", "÷", "numpad divide", "delen", "gedeeld door")
        key("add", "+", "numpad add", "numpad plus", "optellen")
        key("subtract", "-", "−", "numpad subtract", "numpad minus", "min", "aftrekken")
        key("decimal", "numpad decimal")
        key("equals", "=", "equal", "oem plus", "is gelijk aan")
        key("dash", "oem minus")
        key("comma", ",", "komma", "oem comma")
        key("period", ".", "dot", "punt", "oem period")
        key("slash", "oem 2")
        key("backslash", "\\", "oem 5")
        key("semicolon", ";", "oem 1")
        key("quote", "'", "apostrophe", "oem 7")
        key("lbracket", "[", "openbracket", "oem 4")
        key("rbracket", "]", "closebracket", "oem 6")
        key("grave", "`", "backquote", "tilde", "oem 3")
        key("capslock", "capital")
        key("printscreen", "prtsc", "snapshot")
        key("pause", "break")
        key("apps", "menu", "contextmenu")
        key("browser_back", "back")
        key("browser_forward", "forward")
        key("browser_refresh")
        key("volume_mute", "mute")
        key("volume_up")
        key("volume_down")
        key("media_next", "media_next_track")
        key("media_prev", "media_prev_track")
        key("media_stop")
        key("media_play_pause", "play_pause")
        for (i in 1..24) key("f$i")
        for (i in 0..9) key("numpad$i")
    }

    val validNames = "A-Z, 0-9, F1-F24, numpad0-9, " +
        names.values.distinct().filterNot { it.last().isDigit() }.joinToString(", ")

    fun normalize(chord: String): String? {
        // A trailing plus is a key only on its own or after a separator ("ctrl++").
        val raw = chord.trim()
        val literalPlus = raw == "+" || raw.dropLast(1).trimEnd().endsWith('+') && raw.endsWith('+')
        val parts = (if (literalPlus) raw.dropLast(1) + "plus" else raw).split('+')
        if (parts.size !in 1..5) return null
        val keys = parts.map { part ->
            val lower = part.trim().lowercase()
            val name = token(lower.removePrefix("vk_"))
            when {
                lower == "vk_back" -> "backspace"
                lower == "vk_menu" -> "alt"
                name == "plus" -> if (parts.size == 1) "add" else "plus"
                name == "minus" -> if (parts.size == 1) "subtract" else "minus"
                name == "-" && parts.size > 1 -> "minus"
                name.length == 1 && (name[0] in 'a'..'z' || name[0] in '0'..'9') -> name
                else -> names[name] ?: return null
            }
        }
        if (keys.dropLast(1).any { it !in modifiers } || keys.distinct().size != keys.size) return null
        return keys.joinToString("+")
    }

    // Keep the side of each modifier for dispatch, but never let it bypass approval.
    fun sidedRisk(chord: String): Boolean {
        val generic = chord.split('+').joinToString("+") {
            when (it) {
                "rctrl", "ralt", "rshift" -> it.drop(1)
                else -> it
            }
        }
        return generic != chord && isDestructiveKeyChord(generic)
    }
}

internal class UnknownLiveKey : IllegalArgumentException("unknown_key")
