package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.chat.LibraryReply
import nl.bartvandermeeren.dudan.chat.libraryArtifacts
import nl.bartvandermeeren.dudan.openui.Board
import nl.bartvandermeeren.dudan.openui.BoardShape
import nl.bartvandermeeren.dudan.openui.CardChoices
import nl.bartvandermeeren.dudan.openui.CardKind
import nl.bartvandermeeren.dudan.openui.CardReply
import nl.bartvandermeeren.dudan.openui.OpenUiEvaluator
import nl.bartvandermeeren.dudan.openui.OpenUiParser
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.openui.SavedCards
import nl.bartvandermeeren.dudan.openui.UiNode
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardEditTest {
    private fun block(source: String) = "Here.\n\n```openui-lang\n$source\n```"
    private fun plain(text: String) = block("root = Document(\"plan\", \"Plan\", ${Json.encodeToString(text)})")
    private val mixed = block(
        "root = Document(\"party\", \"Party\", [intro, day, list])\nintro = \"Four guests.\"\n" +
            "day = RadioGroup(\"day\", [RadioItem(\"Saturday\", \"\", \"sat\"), RadioItem(\"Sunday\", \"\", \"sun\")])\n" +
            "list = \"## Shopping\\n\\n- [ ] Dog food\\n- [x] Coal\"",
    )

    private fun card(id: String, saved: CardChoices?, vararg replies: String): SavedCard =
        SavedCards.resolve(replies.mapIndexed { i, text -> CardReply("m$i", text) }, if (saved == null) emptyMap() else mapOf(id to saved)).getValue(id)

    @Test fun textTheUserWritesStaysThroughAnyReload() {
        val first = card("plan", null, plain("# One\n\nOld."))
        val saved = first.edited(mapOf(0 to "# One\n\nMine."), 10)
        // Through the store and back, as after a restart.
        val stored = Json.decodeFromString<CardChoices>(Json.encodeToString(CardChoices.serializer(), saved))
        val again = card("plan", stored, plain("# One\n\nOld."))
        assertEquals("# One\n\nMine.", again.texts()[0])
        assertEquals("# One\n\nMine.", again.copyText())
        assertFalse(again.newer)
        // What an older dudan stored has no text of the user's and still reads.
        assertNull(Json.decodeFromString<CardChoices>("{\"revision\":\"a#1\",\"groups\":{\"tasks\":{\"x\":true}}}").edit)
    }

    @Test fun componentsAndTicksSurviveEditingTheTextAroundThem() {
        var now = card("party", null, mixed)
        now = card("party", now.choices.copy(groups = now.choices.groups + mapOf("day" to mapOf("sat" to false, "sun" to true), "tasks/shopping" to mapOf("dog-food" to true, "coal" to true))), mixed)
        assertEquals(setOf(0, 2, 3), if (now.texts().size == 3) now.texts().keys else now.texts().keys + 3)
        assertEquals("## Shopping\n\n- [x] Dog food\n- [x] Coal", now.texts()[2])
        now = card("party", now.edited(mapOf(2 to "## Shopping\n\n- [x] Dog food\n- [ ] Coal\n- [ ] Milk"), 5), mixed)
        assertEquals(mapOf("dog-food" to true, "coal" to false, "milk" to false), now.choices.groups["tasks/shopping"])
        assertEquals(mapOf("sat" to false, "sun" to true), now.choices.groups["day"])
        // A tick after that is on top of the text, and the next edit starts from it.
        now = card("party", now.choices.copy(groups = now.choices.groups + ("tasks/shopping" to mapOf("dog-food" to true, "coal" to false, "milk" to true))), mixed)
        assertEquals("## Shopping\n\n- [x] Dog food\n- [ ] Coal\n- [x] Milk", now.texts()[2])
        now = card("party", now.edited(mapOf(0 to "Six guests."), 9), mixed)
        assertEquals(true, now.choices.groups["tasks/shopping"]?.get("milk"))
        val context = SavedCards.context(listOf(now), canUpdate = true)!!
        assertTrue(context, "\"current_content\":[\"Six guests.\",{\"unchanged_component\":\"RadioGroup\"},\"## Shopping\\n\\n- [x] Dog food\\n- [ ] Coal\\n- [x] Milk\"]" in context)
    }

    @Test fun restoringAfterAControlMovedUsesTheLayoutThatWasEdited() {
        val mine = card("party", null, mixed).edited(mapOf(2 to "Bring flowers."), 10)
        val changed = mixed.replace("[intro, day, list]", "[intro, list, day]")
        val accepted = card("party", card("party", mine, mixed, changed).takeNewer(), mixed, changed)
        val restored = card("party", accepted.restore(), mixed, changed)
        assertEquals("Bring flowers.", restored.texts()[2])
        assertTrue("Bring flowers." in restored.copyText())
        assertFalse(restored.newer)
    }

    @Test fun aVersionThatKnewTheTextReplacesItAndTheTextCanComeBack() {
        val one = plain("Old.")
        val two = plain("Agent's next.")
        val edited = card("plan", card("plan", null, one).edited(mapOf(0 to "Mine."), 10), one)
        val told = SavedCards.told(listOf(edited)).getValue("plan")
        val later = edited.edited(mapOf(0 to "Still writing."), 11)
        assertTrue(SavedCards.told(listOf(edited), mapOf("plan" to later)).isEmpty())
        assertTrue(card("plan", told, two).newer)
        assertTrue(SavedCards.told(listOf(card("plan", told, one))).isEmpty())
        val next = card("plan", told, one, two)
        assertEquals("Agent's next.", next.texts()[0])
        assertFalse(next.newer)
        val back = card("plan", next.restore(), one, two)
        assertEquals("Mine.", back.texts()[0])
        assertFalse(back.newer)
    }

    @Test fun aVersionThatDidNotKnowTheTextWaitsForTheUser() {
        val one = plain("Old.")
        val two = plain("Late.")
        // Written after the message went out, so the answer can't have known it.
        val told = SavedCards.told(listOf(card("plan", card("plan", null, one).edited(mapOf(0 to "Mine."), 10), one))).getValue("plan")
        val later = card("plan", card("plan", told, one).edited(mapOf(0 to "Mine, longer."), 11), one, two)
        assertEquals("Mine, longer.", later.texts()[0])
        assertTrue(later.newer)
        val kept = card("plan", later.keepMine(), one, two)
        assertEquals("Mine, longer." to false, kept.texts()[0] to kept.newer)
        val taken = card("plan", later.takeNewer(), one, two)
        assertEquals("Late." to false, taken.texts()[0] to taken.newer)
        assertNotNull(taken.choices.mine)
        // Sending a message while it waits doesn't make the waiting version one that knew the text.
        val waiting = card("plan", SavedCards.told(listOf(later)).getValue("plan"), one, two)
        assertEquals("Mine, longer." to true, waiting.texts()[0] to waiting.newer)
        val three = plain("Knew it.")
        assertEquals("Knew it.", card("plan", waiting.choices, one, two, three).texts()[0])
    }

    @Test fun theTextIsWholeWhenItsVersionIsNotLoaded() {
        val saved = card("plan", null, plain("Old.")).edited(mapOf(0 to "Mine."), 10)
        val elsewhere = card("plan", saved, plain("Another."))
        assertEquals("Mine." to true, elsewhere.texts()[0] to elsewhere.newer)
        assertEquals("Old.", card("plan", card("plan", saved, plain("Old.")).original(), plain("Old.")).texts()[0])
    }

    @Test fun documentsLeftOutOfTheRequestDoNotCountAsSeen() {
        val documents = (0..200).map { i ->
            val id = "plan-$i"
            val text = block("root = Document(\"$id\", \"Plan\", \"Old.\")")
            card(id, card(id, null, text).edited(mapOf(0 to "Edit $i."), 10), text)
        }
        val request = SavedCards.context(documents, true)!!
        assertFalse("Edit 0." in request)
        assertTrue("Edit 200." in request)
        assertEquals(documents.drop(1).map { it.id }.toSet(), SavedCards.told(documents).keys)
    }

    @Test fun theLibraryShowsEachThingOnceInItsLatestVersion() {
        val unnumbered = listOf(
            LibraryReply("a", "Trip", "abc", null, plain("Latest."), 0),
            LibraryReply("a", "Trip", "xyz", null, plain("Earlier."), 40),
        )
        assertEquals("Latest.", libraryArtifacts(unnumbered, { emptyMap() }).single().card.texts()[0])
        val rows = listOf(
            LibraryReply("a", "Trip", "1", 10.0, plain("First.")), LibraryReply("a", "Trip", "4", 40.0, plain("Second.")),
            LibraryReply("b", "Other", "2", 20.0, plain("Elsewhere.")), LibraryReply("a", "Trip", "1", 10.0, plain("First.")),
        )
        val all = libraryArtifacts(rows, { emptyMap() })
        assertEquals(listOf("a" to "Second.", "b" to "Elsewhere."), all.map { it.chat to it.card.texts()[0] })
        // The same id in another chat is another document, and an edit counts as recent.
        val edit = all[1].card.edited(mapOf(0 to "Mine."), 99_000)
        assertEquals(listOf("b" to "Mine.", "a" to "Second."), libraryArtifacts(rows, { if (it == "b") mapOf("plan" to edit) else emptyMap() }).map { it.chat to it.card.texts()[0] })
    }

    @Test fun aDesignIsShapesAndNothingElse() {
        val source = "root = Design(\"home\", \"Home\", [Frame(\"Start\", 390, 800, [Box(0, 0, 390, 80, \"#112233\"), Words(\"Hello\", 20, 24, 28, \"white\", \"bold\"), " +
            "Box(0, 0, 1e99, -5, \"url(x)\"), Script(\"alert(1)\")], \"#fff\"), Frame(\"Next\", 390, 800, [])])"
        val card = card("home", null, block(source))
        assertEquals(CardKind.Design, card.kind)
        val program = OpenUiParser.parse(source)
        val board = Board.of(OpenUiEvaluator(program, OpenUiEvaluator.stateDefaults(program)).root() as UiNode)
        assertEquals(listOf("Start", "Next"), board.frames.map { it.name })
        assertEquals(3, board.frames[0].shapes.size)
        assertEquals(470f, board.frames[1].left, 0f)
        assertEquals("Hello", (board.at(30f, 30f)?.second as BoardShape.Words).text)
        assertEquals(0xFF112233, Board.color("#112233"))
        assertNull(Board.color("url(x)"))
        assertTrue("Hello" in card.copyText())
    }
}
