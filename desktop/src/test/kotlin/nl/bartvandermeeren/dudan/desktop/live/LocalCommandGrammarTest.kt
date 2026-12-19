package nl.bartvandermeeren.dudan.desktop.live

import org.junit.Assert.*
import org.junit.Test

class LocalCommandGrammarTest {
    private val grammar = LocalCommandGrammar()

    @Test fun destinationsAndFollowUpActionsNeverBecomeLiteralKeystrokes() {
        for (text in listOf(
            "Type hello world in Notepad", "Typ hallo in Kladblok", "Please type this in Slack.",
            "Type a title into the draft", "Typ Clark in de titel", "Typ hallo in het zoekveld",
            "Type hello and press Enter", "Typ hallo en stuur het bericht", "Type hello, press enter.",
        )) {
            assertFalse(text, LocalCommandGrammar.isDirectDictation(text))
            assertNull(text, grammar.match(text))
            assertNull(text, grammar.matchAction(text))
        }
        assertEquals(listOf(LiveCommand.TypeText("Hello, please!")), grammar.match("Type Hello, please!"))
        assertEquals(listOf(LiveCommand.TypeText("Ja graag.")), grammar.match("Typ Ja graag."))
    }

    @Test fun politeLaunchesResolveToNativeAliases() {
        for ((text, expected) in mapOf(
            "Kun je Kladblok openen?" to "notepad",
            "Zou jij Kladblok even willen openen?" to "notepad",
            "Zou je voor mij Kladblok kunnen openen?" to "notepad",
            "Kunt u Outlook voor mij openen?" to "outlook",
            "Open even Microsoft Word." to "word",
            "Kan je Slack opstarten?" to "slack",
            "Would you please launch Microsoft Teams?" to "teams",
            "Will you open Excel for me?" to "excel",
            "Open Windows Settings" to "settings",
            "Wil je de Windows-instellingen openen?" to "settings",
        )) {
            val action = grammar.matchAction(text) as? LocalActionResult.LaunchApp
            assertEquals(text, expected, action?.appId)
        }
        assertEquals(
            LocalActionResult.OpenUrl("https://github.com", "GitHub"),
            grammar.matchAction("Wil je GitHub even openen?"),
        )
        assertEquals(listOf(LiveCommand.Press("ctrl+t")), grammar.match("Kun je een nieuw tabblad openen?"))
    }

    @Test fun ambiguousTargetsAndCorrectionsStayOutOfLocalShortcuts() {
        for (text in listOf(
            "Open settings", "Open de instellingen", "Kun je instellingen openen?",
            "smaller", "groter", "kleiner", "opnieuw", "terug", "back",
            "Kun je Kladblok en Word openen?", "Open Word and type hello", "Kun je Kladblok niet openen?",
        )) assertNull(text, grammar.matchAction(text))
        assertEquals(listOf(LiveCommand.Press("alt+left")), grammar.match("Ga terug"))
        assertEquals(listOf(LiveCommand.Press("ctrl+y")), grammar.match("Opnieuw uitvoeren"))
        assertEquals(listOf(LiveCommand.Press("ctrl+plus")), grammar.match("Zoom in"))
    }
}
