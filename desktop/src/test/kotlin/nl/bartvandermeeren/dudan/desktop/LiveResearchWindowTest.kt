package nl.bartvandermeeren.dudan.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import java.awt.Insets
import java.awt.Rectangle
import nl.bartvandermeeren.dudan.desktop.live.ResearchCard
import nl.bartvandermeeren.dudan.desktop.live.ResearchPanel
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LiveResearchWindowTest {
    @Test
    fun fitsBesideOrBelowExpandedBarOnEitherMonitor() {
        val insets = Insets(32, 0, 0, 48)
        val wide = researchWindowBounds(1f, Rectangle(1920, 1080), insets)
        val tall = researchWindowBounds(1f, Rectangle(2560, 1440), insets)
        assertEquals(1920 - insets.right, wide.x + wide.width)
        assertEquals(insets.top, wide.y)
        assertTrue(tall.height > wide.height)
        for (scale in listOf(1f, 1.5f)) {
            for (width in listOf(1024, 1920, 2560)) {
                val screen = Rectangle(-width, -120, width, 768)
                val panel = researchWindowBounds(scale, screen, insets)
                val workArea = Rectangle(-width, -120 + insets.top, width - insets.right, 768 - insets.top)
                val bar = Rectangle(-width / 2 - (232 * scale).toInt(), workArea.y,
                    (464 * scale).toInt(), (260 * scale).toInt())
                assertTrue(workArea.contains(panel))
                assertFalse(bar.intersects(panel))
            }
        }
    }

    @Test
    fun keepsLinksDistinctAndListScrollableDuringUpdatesAndPause() = runDesktopComposeUiTest(width = 480, height = 360) {
        val page = "https://example.test/article"
        val first = ResearchCard(
            "First generation", "Compact model", "$page#one", "https://example.test/image",
            "https://example.test/credit", "1980–1984", listOf("1.2 L", "1.6 L"),
        )
        val cards = listOf(first) + (2..12).map { ResearchCard("Model $it", "Comparison", "$page#$it") }
        var state by mutableStateOf(ResearchPanel("Model history", "Wikipedia", cards, true, "", page))
        val opened = mutableListOf<String>()
        var closed = false
        setContent {
            DudanTheme {
                LiveResearchPanel(state, loadImage = { null }, onDismiss = { closed = true }, onOpen = { opened.add(it) })
            }
        }
        onNodeWithText(liveText("Updating…", "Bijwerken…"), substring = true).assertIsDisplayed()
        onNodeWithText("Wikipedia").performClick()
        onNodeWithText(first.years).assertIsDisplayed()
        onNodeWithText("1.2 L", substring = true).assertIsDisplayed()
        onNodeWithText(first.title).performClick()
        onNodeWithText(liveText("Photo credit", "Fotobron")).performClick()
        runOnIdle { state = state.copy(paused = true, busy = false) }
        onNodeWithText(liveText("Paused", "Gepauzeerd"), substring = true).assertIsDisplayed()
        scrollListTo(hasText(cards.last().title))
        onNodeWithText(cards.last().title).assertIsDisplayed().performClick()
        onNodeWithContentDescription(liveText("Close", "Sluiten")).performClick()
        runOnIdle {
            assertEquals(listOf(page, first.url, first.creditUrl, cards.last().url), opened)
            assertTrue(closed)
        }
    }

    @Test
    fun showsSearchFeedbackAndPreservesSourceFailure() = runDesktopComposeUiTest(width = 480, height = 240) {
        var state by mutableStateOf(ResearchPanel("Comets", "YouTube", emptyList(), true, "", ""))
        setContent { DudanTheme(themeMode = "light") { LiveResearchPanel(state, { null }, {}) } }
        onNodeWithText(liveText("Searching…", "Zoeken…")).assertIsDisplayed()
        runOnIdle { state = state.copy(busy = false) }
        onNodeWithText(liveText("No matches", "Geen resultaten")).assertIsDisplayed()
        runOnIdle { state = state.copy(message = "Service unavailable") }
        onNodeWithText("Service unavailable").assertIsDisplayed()
        onNodeWithText(liveText("No matches", "Geen resultaten")).assertDoesNotExist()
    }
}
