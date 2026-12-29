package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.test.*
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.ui.chat.UserMessageItem
import nl.bartvandermeeren.dudan.ui.components.quoteText
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class QuoteMarkdownTest {
    @Test
    fun renderWholeBlocksAndOldCitationsButKeepSelectionsLiteral() = runDesktopComposeUiTest(width = 560, height = 460) {
        val source = "# Review\n\n- **Check** the date\n- *Read* [the plan](https://example.org)\n\n```txt\n**literal**\n```"
        setContent {
            DudanTheme {
                Surface { Column {
                    Text(quoteText(source, whole = true))
                    Text(quoteText("Selected **literal**", whole = false))
                    UserMessageItem(UiMessage("old", Role.User, "> plan.md\n> Review __init__.py\n\nAntwoord: Agreed."))
                } }
            }
        }
        onNodeWithText("Review\n• Check the date\n• Read the plan\n\u202F**literal**\u202F").assertExists()
        onNodeWithText("Selected **literal**").assertExists()
        onNodeWithText("plan.md\nReview __init__.py").assertExists()
        onNodeWithText("Agreed.").assertExists()
        shot("citation-legacy")
    }
}
