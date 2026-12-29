package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.ui.chat.SwipeOutcome
import nl.bartvandermeeren.dudan.ui.chat.replyTranslation
import nl.bartvandermeeren.dudan.ui.chat.resolveSwipeRelease
import nl.bartvandermeeren.dudan.ui.chat.swipeMetrics
import nl.bartvandermeeren.dudan.ui.chat.swipeVisuals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeThreadTest {
    @Test fun replyTracksTheFingerUntilArmedThenResistsOverpull() {
        assertEquals(0f, replyTranslation(-1f), 0f)
        for (pull in listOf(0f, .5f, 1f)) assertEquals(pull, replyTranslation(pull), 0f)
        val over = replyTranslation(1.25f)
        assertTrue(over > 1f && over < 1.25f)
        assertTrue(replyTranslation(10f) > over && replyTranslation(10f) < 1.5f)
    }

    @Test fun metricsKeepDistinctRevealAndFullSwipeThresholdsAcrossWidthsAndFontScales() {
        val cases = listOf(
            Triple(360f, 3f, 1.0f),   // standard phone / Fold cover
            Triple(310f, 3f, 1.0f),   // Fold unfolded sidebar
            Triple(240f, 3f, 1.0f),   // narrow split-screen
            Triple(360f, 3f, 1.35f),  // large font scale
            Triple(260f, 2f, 1.5f),   // narrow + max font scale
        )
        for ((widthDp, density, fontScale) in cases) {
            val rowPx = widthDp * density
            val m = swipeMetrics(rowPx, density, fontScale)
            assertTrue("reveal < action for $widthDp/$fontScale", m.revealThresholdPx > 0f && m.revealThresholdPx < m.actionWidthPx)
            assertTrue("action < fullSwipe for $widthDp/$fontScale", m.actionWidthPx < m.fullSwipeThresholdPx)
            assertTrue("fullSwipe <= row for $widthDp/$fontScale", m.fullSwipeThresholdPx <= m.maxRevealPx)
        }
        val standard = swipeMetrics(360f * 3f, 3f, 1f)
        assertEquals(360f * 3f * 0.58f, standard.fullSwipeThresholdPx, 0.5f)
        assertEquals(standard.actionWidthPx * 0.42f, standard.revealThresholdPx, 0.5f)
    }

    @Test fun shortSwipeRevealsButtonsAndLongSwipeAutoSettles() {
        val density = 3f
        val metrics = swipeMetrics(360f * density, density, 1f)
        val fling = 400f * density

        // Small drag below reveal threshold closes back.
        assertEquals(
            SwipeOutcome.Close,
            resolveSwipeRelease(metrics.revealThresholdPx - 5f, 0f, fling, metrics),
        )
        // Short drag between reveal threshold and full-swipe threshold opens the buttons.
        assertEquals(
            SwipeOutcome.Reveal,
            resolveSwipeRelease(metrics.revealThresholdPx + 5f, 0f, fling, metrics),
        )
        assertEquals(
            SwipeOutcome.Reveal,
            resolveSwipeRelease(metrics.actionWidthPx, 0f, fling, metrics),
        )
        assertEquals(
            SwipeOutcome.Reveal,
            resolveSwipeRelease(metrics.fullSwipeThresholdPx - 1f, 0f, fling, metrics),
        )
        // A fast short flick reveals buttons rather than accidentally settling.
        assertEquals(
            SwipeOutcome.Reveal,
            resolveSwipeRelease(metrics.revealThresholdPx * 0.5f, fling * 2f, fling, metrics),
        )
        // A fast fling back closes from revealed state.
        assertEquals(
            SwipeOutcome.Close,
            resolveSwipeRelease(metrics.actionWidthPx, -fling * 2f, fling, metrics),
        )
        // Crossing the full-swipe threshold auto-settles even when released from rest.
        assertEquals(
            SwipeOutcome.Settle,
            resolveSwipeRelease(metrics.fullSwipeThresholdPx, 0f, fling, metrics),
        )
        assertEquals(
            SwipeOutcome.Settle,
            resolveSwipeRelease(metrics.maxRevealPx * 0.8f, fling, fling, metrics),
        )
        // Flicking hard back toward closed cancels auto-settle even near the threshold.
        assertEquals(
            SwipeOutcome.Close,
            resolveSwipeRelease(metrics.fullSwipeThresholdPx + 4f, -fling * 1.5f, fling, metrics),
        )
    }

    @Test fun visualsFadeSnoozeAndSettleLabelAsPillStretchesToArmed() {
        val density = 3f
        val metrics = swipeMetrics(360f * density, density, 1f)

        val atRest = swipeVisuals(0f, metrics, density)
        assertEquals(0f, atRest.snoozeEntry, 0.001f)
        assertEquals(0f, atRest.settleEntry, 0.001f)
        assertEquals(0f, atRest.stretchPx, 0.001f)

        val revealed = swipeVisuals(metrics.actionWidthPx, metrics, density)
        assertEquals(1f, revealed.snoozeEntry, 0.001f)
        assertEquals(1f, revealed.settleEntry, 0.001f)
        assertEquals(0f, revealed.stretchPx, 0.001f)
        assertEquals(1f, revealed.snoozeAlpha, 0.001f)
        assertEquals(1f, revealed.settleLabelFade, 0.001f)

        val armed = swipeVisuals(metrics.fullSwipeThresholdPx, metrics, density)
        assertTrue(armed.stretchPx > 0f)
        assertTrue(armed.fullSwipeProgress > 0.5f)
        assertEquals(0f, armed.snoozeAlpha, 0.001f)
        assertEquals(0f, armed.settleLabelFade, 0.001f)

        val farPast = swipeVisuals(metrics.fullSwipeThresholdPx + 25f * density, metrics, density)
        assertEquals(0f, farPast.snoozeAlpha, 0.001f)
        assertEquals(1f, farPast.fullSwipeProgress, 0.001f)
    }
}
