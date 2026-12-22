package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import org.junit.Assert.*
import org.junit.Test

class ScreenTargetsTest {
    private var nextId = 1
    private fun control(name: String, type: String, x: Int, y: Int, w: Int, h: Int) =
        HelperUiElement(nextId++, name, type, HelperRect(x, y, w, h), x + w / 2, y + h / 2)

    private fun word(text: String, x: Int, y: Int, line: Int = 0) = UiWord(text, HelperRect(x, y, 8 * text.length, 12), line)
    private fun screen(controls: List<HelperUiElement> = emptyList(), vararg words: UiWord) =
        ScreenTargets(UiElementListResult(hwnd = 1, elements = controls, words = words.toList()))

    @Test fun anIconIsFoundByItsLabelAndPaintedTextByItsWords() {
        val screen = screen(listOf(control("Zoeken", "button", 100, 0, 30, 30)), word("Payment", 300, 200), word("service", 364, 200))
        assertEquals("button", screen.find("zoeken").target?.element?.controlType)
        val painted = screen.find("Payment service").target!!
        assertTrue(painted.onlyText)
        assertEquals("Payment service", painted.element.name)
    }

    @Test fun lookalikesAreNeverTheTarget() {
        val shown = mapOf(
            "Goedkeuring" to "Goedkeuren", "Projects" to "Project", "Save as" to "Save", "Order 1043" to "Order 1042",
            "Unsubscribe" to "Subscribe", "Reply" to "Replay",
        )
        for ((name, wanted) in shown) {
            assertNull(name, screen(listOf(control(name, "button", 0, 0, 120, 30))).find(wanted).target)
            assertNull(name, screen(emptyList(), word(name, 0, 0)).find(wanted).target)
        }
    }

    @Test fun smallReadingMistakesAreAccepted() {
        assertNotNull(screen(emptyList(), word("Busi", 0, 0), word("nesses", 34, 0)).find("Businesses").target)
        assertNotNull(screen(emptyList(), word("lnstellingen", 0, 0)).find("Instellingen").target)
        assertNotNull(screen(listOf(control("Wijzigen", "button", 0, 0, 90, 30)), word("Wijziqen", 8, 8)).find("Wijzigen").target)
    }

    @Test fun twoPlacesWithOneNameAreRefusedAndNestedOnesAreNot() {
        val twice = listOf(control("Delete", "button", 0, 0, 60, 20), control("Delete", "button", 0, 40, 60, 20))
        assertEquals(Refusal.Ambiguous, screen(twice).find("Delete").refusal)
        val nested = listOf(control("Views", "listitem", 0, 0, 240, 30), control("Views", "link", 20, 5, 60, 20))
        assertEquals("link", screen(nested).find("Views").target?.element?.controlType)
    }

    @Test fun aLabelThatContradictsTheScreenIsRefused() {
        val button = control("Goedkeuren", "button", 0, 0, 150, 40)
        assertEquals(Refusal.Contradiction, screen(listOf(button), word("Goedkeuring", 30, 14)).find("Goedkeuren").refusal)
        assertNotNull(screen(listOf(button), word("Goedkeuren", 30, 14)).find("Goedkeuren").target)
        // A field shows what is in it, and a label may say more than the screen does.
        assertNotNull(screen(listOf(control("Zoeken", "edit", 0, 0, 300, 24)), word("fietsen", 8, 6)).find("Zoeken").target)
        assertNotNull(screen(listOf(control("Labels 96", "link", 0, 0, 90, 24)), word("Labels", 8, 6)).find("Labels").target)
    }

    @Test fun aLinkInsideAFieldIsNotClickedForTheField() {
        val field = control("Zoeken", "edit", 0, 0, 300, 24)
        val target = screen(listOf(field), word("Waar", 180, 6), word("is", 216, 6), word("dit", 236, 6)).find("Zoeken").target!!
        assertEquals(150 to 12, target.point)
    }

    @Test fun aLinkThatWrapsIsClickedOnItsOwnWords() {
        val link = control("Time complexity", "link", 0, 0, 340, 32)
        val words = arrayOf(word("Time", 300, 0), word("complexity", 0, 20, line = 1))
        val point = screen(listOf(link), *words).find("Time complexity").target!!.point
        assertTrue(words.any { point in it.rect })
    }

    @Test fun aLinkInASentenceIsFoundButAShortLineIsAnotherButton() {
        val sentence = "Lees de privacyverklaring eerst door".split(' ')
        var x = 0
        val words = sentence.map { word(it, x, 0).also { w -> x += w.rect.width + 4 } }.toTypedArray()
        assertEquals("privacyverklaring", screen(emptyList(), *words).find("privacyverklaring").target?.element?.name)
        assertEquals(Refusal.Missing, screen(emptyList(), word("Opslaan", 0, 0), word("en", 60, 0), word("sluiten", 80, 0)).find("Opslaan").refusal)
    }

    @Test fun thePlannerGetsRelevantControlsAndTextOnlyWhenLabelsAreSparse() {
        val many = List(90) { control(if (it == 80) "Export invoices" else "Item $it", "button", 0, it * 30, 100, 24) }
        val rich = screen(many, word("Loose", 500, 0)).forPlanner("Export the invoices of last month")
        assertEquals(60, rich.size)
        assertTrue(rich.any { it.name == "Export invoices" })
        assertTrue(rich.none { it.controlType == ScreenTarget.TEXT })

        val sparse = screen(listOf(control("Close", "button", 0, 0, 40, 20)), word("Close", 2, 4), word("Rectangle", 200, 80, line = 1))
        val listed = sparse.forPlanner("Draw a rectangle")
        assertEquals(listOf("Close", "Rectangle"), listed.map { it.name })
        assertEquals(listed.last(), sparse.byId(listed.last().id)?.element)
    }

    @Test fun theLastLookComparesWhatTheTargetSays() = runBlocking {
        val helper = FakeLiveHelper(capabilities = setOf("ui_text"))
        val target = screen(listOf(control("Approve", "button", 0, 0, 100, 30)), word("Approve", 20, 9)).find("Approve").target!!
        helper.words = listOf(word("Approve", 24, 9)) // Moved a little while the pointer hovers over it.
        assertTrue(helper.stillShows(target))
        helper.words = listOf(word("Delete", 20, 9))
        assertFalse(helper.stillShows(target))
        helper.words = listOf(word("Approve", 20, 9))
        helper.covered = true
        assertFalse(helper.stillShows(target))
    }

    @Test fun textThatCannotBeReadAgainIsNotClicked() = runBlocking {
        val painted = screen(emptyList(), word("Warehouse", 20, 9)).find("Warehouse").target!!
        val labelled = screen(listOf(control("Print", "button", 0, 0, 30, 30))).find("Print").target!!
        val helper = FakeLiveHelper(capabilities = setOf("ui_text"))
        assertFalse(helper.stillShows(painted))
        assertTrue(helper.stillShows(labelled)) // An icon has no text. Windows has confirmed the control itself.
        assertEquals(HelperRect(-4, -4, 38, 38), helper.textReads.last()) // Letters at the edge need room to be read.
        assertFalse(FakeLiveHelper().stillShows(painted))
    }
}
