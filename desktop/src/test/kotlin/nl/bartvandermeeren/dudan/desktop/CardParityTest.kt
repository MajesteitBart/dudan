package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import nl.bartvandermeeren.dudan.openui.CardChoices
import nl.bartvandermeeren.dudan.openui.CardReply
import nl.bartvandermeeren.dudan.openui.SavedCards
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.openui.DocumentPane
import nl.bartvandermeeren.dudan.ui.openui.LocalCardMessage
import nl.bartvandermeeren.dudan.ui.openui.LocalOpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.LocalSavedCards
import nl.bartvandermeeren.dudan.ui.openui.OpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.SavedCardsHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same content in a card in the chat and in an open document, side by side. */
@OptIn(ExperimentalTestApi::class)
class CardParityTest {
    private val content = """["- [ ] Dog food", CheckBoxGroup("list", [CheckBoxItem("Eggs", null, "eggs")]), Chips("day", "single", [ChipItem("sat", "Sat"), ChipItem("sun", "Sun")]), form]
form = Form("rsvp", Buttons([Button("Reply", Action([@ToAssistant("My answer")]))]), [FormControl("Name", Input("name", "Your name", "text", {required: true})), FormControl("Extras", CheckBoxGroup("extras", [CheckBoxItem("Parking", null, "parking")]))])"""

    @Test
    fun cardsAndDocumentsTickKeepAndSendAlike() {
        for (document in listOf(false, true)) runDesktopComposeUiTest(width = 700, height = 900) {
            val text = "Here.\n\n```openui-lang\nroot = " + (if (document) "Document(\"x\", \"Party\", body)" else "SavedCard(\"x\", body)") + "\nbody = $content\n```"
            var choices by mutableStateOf(emptyMap<String, CardChoices>())
            val sent = mutableListOf<String>()
            setContent {
                val cards = SavedCards.resolve(listOf(CardReply("m0", text)), choices)
                val saved = SavedCardsHost(cards, save = { id, group, picks ->
                    val now = cards.getValue(id).choices
                    choices = mapOf(id to now.copy(groups = now.groups + (group to now.groups.getValue(group) + picks)))
                }, show = {})
                CompositionLocalProvider(
                    LocalSavedCards provides saved, LocalCardMessage provides "m0",
                    LocalOpenUiHost provides OpenUiHost(send = { sent += it; true }, openUrl = {}),
                ) {
                    if (document) DocumentPane(cards.getValue("x"), onClose = {}, Modifier.fillMaxHeight()) else Column { Markdown(text) }
                }
            }
            val boxes = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
            fun on() = boxes.fetchSemanticsNodes().map { it.config[SemanticsProperties.ToggleableState] == ToggleableState.On }
            assertEquals(listOf(false, false, false), on())
            boxes[0].performClick()
            boxes[1].performClick()
            onNodeWithText("Sun").performClick()
            boxes[2].performClick()
            waitForIdle()
            assertEquals(listOf(true, true, true), on())
            // The form's box is on screen and nowhere else.
            assertEquals(
                mapOf("list" to mapOf("eggs" to true), "day" to mapOf("sat" to false, "sun" to true), "tasks" to mapOf("dog-food" to true)),
                choices.getValue("x").groups,
            )
            onNodeWithText("Reply").performClick()
            assertTrue("A required field stops the form", sent.isEmpty())
            onNode(hasSetTextAction()).performTextInput("Sam")
            onNodeWithText("Reply").performClick()
            waitForIdle()
            assertEquals(listOf("My answer\n\nName: Sam\nExtras: Parking"), sent)
            onNodeWithText("Reply").assertDoesNotExist()
            shot("parity-form-" + if (document) "document" else "card")
        }
    }
}
