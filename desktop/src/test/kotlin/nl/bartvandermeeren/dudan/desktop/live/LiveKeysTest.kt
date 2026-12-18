package nl.bartvandermeeren.dudan.desktop.live

import org.junit.Assert.*
import org.junit.Test

class LiveKeysTest {
    @Test fun plannerKeysAreCanonicalBeforeApprovalAndAtDispatch() {
        val cases = mapOf(
            "VK_MULTIPLY" to "multiply", "*" to "multiply", "maal" to "multiply",
            "gedeeld door" to "divide", "/" to "divide", "+" to "add", "-" to "subtract",
            "Ctrl + +" to "ctrl+plus", "VK_CONTROL+VK_RETURN" to "ctrl+enter",
            "control + page down" to "ctrl+pagedown", "pagina omlaag" to "pagedown",
            "escape" to "esc", "VK_NEXT" to "pagedown", "VK_BACK" to "backspace",
            "pijl naar rechts" to "right", "SHIFT + VK_NUMPAD2" to "shift+numpad2",
            "VK_OEM_MINUS" to "dash", "VK_F24" to "f24",
        )
        for ((key, expected) in cases) {
            assertEquals(key, expected, LiveKeys.normalize(key))
            assertEquals(key, expected, LiveKeys.normalize(expected))
            assertEquals(key, expected, (CommandDslParser.parseLine("press $key") as LiveCommand.Press).chord)
        }
        val send = CommandDslParser.parseLine("confirm press VK_CONTROL + VK_RETURN \"Send\"")!!
        assertTrue(send.isMessageSend())
        assertTrue(send.requiresLiveApproval(false))
        for (key in listOf("VK_MENU+VK_F4", "shift+verwijder", "VK_RSHIFT+VK_DELETE", "right ctrl+return")) {
            assertTrue(key, CommandDslParser.parseLine("press $key")!!.requiresLiveApproval(false))
        }
    }

    @Test fun invalidChordsNeverFallBackToAValidPrefix() {
        for (key in listOf("", "enter twice", "ctrl+", "ctrl++r", "x+y", "ctrl+ctrl+a", "f25", "sqrt")) {
            val proposal = CommandDslParser.parseLine("press $key") as LiveCommand.Press
            assertNull(key, LiveKeys.normalize(proposal.chord))
        }
    }
}
