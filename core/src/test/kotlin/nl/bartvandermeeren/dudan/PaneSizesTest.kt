package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.ui.DocumentRest
import nl.bartvandermeeren.dudan.ui.PaneSizes
import nl.bartvandermeeren.dudan.ui.PaneSizes.CHAT_MIN
import nl.bartvandermeeren.dudan.ui.PaneSizes.CHAT_SHARE
import nl.bartvandermeeren.dudan.ui.PaneSizes.DOCUMENT_MIN
import nl.bartvandermeeren.dudan.ui.PaneSizes.LIST_MAX
import nl.bartvandermeeren.dudan.ui.PaneSizes.LIST_MIN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneSizesTest {
    @Test fun everyWideWindowKeepsTheChatReadable() {
        for (room in 600..2600) for (chose in listOf(null, 0f, 300f, 5000f)) {
            val list = PaneSizes.list(room.toFloat(), chose, 320f)
            assertTrue("$room $chose", list in LIST_MIN..LIST_MAX && room - list >= CHAT_MIN)
            for (share in listOf(0f, CHAT_SHARE, 1f)) {
                val document = PaneSizes.document(room.toFloat(), share)
                assertTrue("$room $share", document >= DOCUMENT_MIN && room - document >= CHAT_MIN)
            }
        }
        // A window too narrow for both still gets two panes, without a range that is upside down.
        assertEquals(200f, PaneSizes.document(400f, CHAT_SHARE), 0f)
    }

    @Test fun theListStaysWhereItIsLeftAndClosesPastHalf() {
        assertEquals(350f, PaneSizes.releaseList(841f, 350f, 0f)!!, 0f)
        assertEquals(LIST_MIN, PaneSizes.releaseList(841f, 180f, 0f)!!, 0f)
        assertEquals(LIST_MAX, PaneSizes.releaseList(841f, 700f, 0f)!!, 0f)
        assertNull(PaneSizes.releaseList(841f, 120f, 0f))
        // A flick closes it from its full width, and back opens it from nearly shut.
        assertNull(PaneSizes.releaseList(841f, 320f, -1500f))
        assertEquals(LIST_MIN, PaneSizes.releaseList(841f, 60f, 900f)!!, 0f)
    }

    @Test fun aDocumentRestsWhereItIsLeftAndClosesOrFillsTheWindowAtTheEnds() {
        fun release(width: Float, speed: Float = 0f) = PaneSizes.releaseDocument(841f, width, speed)
        val rest = release(400f) as DocumentRest.Beside
        assertEquals(400f, PaneSizes.document(841f, rest.chatShare), .01f)
        assertEquals(DOCUMENT_MIN, PaneSizes.document(841f, (release(200f) as DocumentRest.Beside).chatShare), .01f)
        assertEquals(841f - CHAT_MIN, PaneSizes.document(841f, (release(650f) as DocumentRest.Beside).chatShare), .01f)
        assertEquals(DocumentRest.Closed, release(100f))
        assertEquals(DocumentRest.Full, release(760f))
        assertEquals(DocumentRest.Closed, release(440f, -2500f))
        assertEquals(DocumentRest.Full, release(440f, 2500f))
    }
}
