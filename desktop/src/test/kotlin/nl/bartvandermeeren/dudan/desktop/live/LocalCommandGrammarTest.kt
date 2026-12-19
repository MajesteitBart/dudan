package nl.bartvandermeeren.dudan.desktop.live

import org.junit.Assert.*
import org.junit.Test

class LocalCommandGrammarTest {
    private val grammar = LocalCommandGrammar()

    @Test fun politePrefixesPreserveTheRequestForRiskAssessment() {
        assertEquals("open the deploy logs?", LocalCommandGrammar.stripLeadingFillers("Could you please open the deploy logs?"))
        assertEquals("de logs openen?", LocalCommandGrammar.stripLeadingFillers("Dudan, kun je alsjeblieft de logs openen?"))
        assertNull(grammar.matchAction("Could you please open the deploy logs?"))
    }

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
        assertEquals(listOf(LiveCommand.TypeText("Hello!")), grammar.match("Type Hello!"))
        assertEquals(listOf(LiveCommand.TypeText("Ja graag.")), grammar.match("Typ Ja graag."))
    }

    @Test fun destinationsAndAmbiguousActionsRequirePlanning() {
        for (text in listOf(
            "Kun je Kladblok openen?", "Zou jij Kladblok even willen openen?", "Open even Microsoft Word.",
            "Would you please launch Microsoft Teams?", "Will you open Excel for me?", "Open Windows Settings",
            "Wil je GitHub even openen?", "Open https://example.org", "Kun je een nieuw tabblad openen?",
            "No, click Delete", "Klik niet op verwijderen", "Type hello but wait", "Typ alleen maar hallo",
            "Go back", "Scroll down and click Submit", "Press ctrl tab then enter", "Type hello and wait",
            "Type hello. Actually, open Calculator.", "Klik op details en open het rapport",
        )) {
            assertNull(text, grammar.matchAction(text))
            assertNull(text, directControlName(text))
        }
    }

    @Test fun ambiguousTargetsAndCorrectionsStayOutOfLocalShortcuts() {
        for (text in listOf(
            "Open settings", "Open de instellingen", "Kun je instellingen openen?",
            "smaller", "groter", "kleiner", "opnieuw", "terug", "back",
            "Kun je Kladblok en Word openen?", "Open Word and type hello", "Kun je Kladblok niet openen?",
        )) assertNull(text, grammar.matchAction(text))
    }
}
