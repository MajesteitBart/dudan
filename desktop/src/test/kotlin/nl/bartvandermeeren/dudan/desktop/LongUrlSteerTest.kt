package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.util.Locale
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.ui.chat.FollowUpStrip
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LongUrlSteerTest {
    @Test
    fun longUrlLeavesSteerVisible() = checkSteer(3)

    @Test
    fun newestActionStaysInViewWhenQueueOverflows() = checkSteer(6)

    // The remaining chat width at 600 dp with the sidebar and both margins.
    private fun checkSteer(count: Int) = runDesktopComposeUiTest(width = 287, height = 184) {
        val locale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("nl-NL"))
            val url = "https://example.org/" + "a".repeat(8192)
            val queue = (1 until count).fold(FollowUpQueue()) { q, i ->
                q.enqueue("short-$i", "Bericht $i")
            }.enqueue("link", url)
            var steered: String? = null
            setContent {
                DudanTheme(textScale = 1.5f) {
                    FollowUpStrip(
                        queue = queue, busy = true, canSteer = true, error = null, checking = false,
                        onSteer = { steered = it }, onCancel = {}, onSendAll = {}, onDismissFailed = {},
                    )
                }
            }

            val action = onNodeWithContentDescription("Nu aan dit antwoord toevoegen: $url")
            val node = action.assertIsDisplayed().fetchSemanticsNode()
            val bounds = node.boundsInRoot
            assertEquals(node.size.width.toFloat(), bounds.width, 0f)
            assertEquals(node.size.height.toFloat(), bounds.height, 0f)
            assertTrue(onNodeWithText(url).fetchSemanticsNode().boundsInRoot.right <= bounds.left)
            action.performMouseInput { click() }
            runOnIdle { assertEquals("link", steered) }
        } finally {
            Locale.setDefault(locale)
        }
    }
}
