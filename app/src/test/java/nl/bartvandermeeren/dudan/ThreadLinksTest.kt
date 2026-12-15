package nl.bartvandermeeren.dudan

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import nl.bartvandermeeren.dudan.ui.components.threadText
import org.junit.Assert.*
import org.junit.Test

class ThreadLinksTest {
    @Test fun onlyExactSessionReferencesAreRoutable() {
        for (id in listOf("dudan_aB_123", "task-heartbeat", "z".repeat(256))) {
            val url = ThreadLinks.url(id)!!
            assertEquals("dudan://threads/$id", url)
            assertEquals(id, ThreadLinks.target(url))
        }
        for (bad in listOf("", "a/b", "..", "a?key=x", "a#other", "ø", "a%2Fb", "a".repeat(257))) {
            assertNull(ThreadLinks.url(bad))
            val url = "dudan://threads/$bad"
            assertNull(ThreadLinks.target(url))
            assertFalse(ThreadLinks.matches(url).any())
        }
        assertNull(ThreadLinks.target("https://threads/abc"))
        assertFalse(ThreadLinks.matches("https://example.org/dudan://threads/abc").any())
    }

    @Test fun pastesKeepPunctuationAndStableDestinationsEvenForDuplicateTitles() {
        val text = "See (dudan://threads/a), then dudan://threads/b."
        val result = threadText(text, Color.Blue, mapOf("a" to "Notes", "b" to "Notes"))
        assertEquals("See (Notes), then Notes.", result.text)
        val links = result.getLinkAnnotations(0, result.length)
        assertEquals(listOf("a", "b"), links.map { ThreadLinks.target((it.item as LinkAnnotation.Url).url) })
        assertEquals(listOf("Notes", "Notes"), links.map { result.text.substring(it.start, it.end) })
    }

    @Test fun olderChatsWithoutACachedTitleRemainClickable() {
        val url = "dudan://threads/task-heartbeat"
        val result = threadText(url, Color.Blue, emptyMap())
        assertEquals(url, result.text)
        assertEquals(url, (result.getLinkAnnotations(0, result.length).single().item as LinkAnnotation.Url).url)
    }
}
