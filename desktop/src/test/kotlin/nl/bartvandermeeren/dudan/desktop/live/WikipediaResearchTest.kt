package nl.bartvandermeeren.dudan.desktop.live

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WikipediaResearchTest {
    @Test
    fun keepsTheSpecificModelAndUsesItsOwnInfoboxOrderAndTechnicalTables() = runBlocking {
        val wiki = WikipediaResearch { url ->
            when {
                "/search/page?" in url && url.startsWith("https://de.") -> """{"pages":[{"title":"NS River Tour"}]}"""
                "/search/page?" in url -> """{"pages":[{"title":"Northstar River","excerpt":"The original hatchback."}]}"""
                url == "https://de.wikipedia.org/wiki/NS_River_Tour" -> """
                    <section data-mw-section-id="0"><p>The Tour is an estate.</p></section>
                    <section><h2 id="River_V_Tour">River V Tour (seit 2010)</h2>
                      <table class="infobox"><tr><th>2. Generation</th></tr></table>
                      <p>Later cars used a revised body.</p>
                    </section>
                    <section><h2 id="River_IV_Tour">River IV Tour (2001–2010)</h2>
                      <table class="infobox"><tr><th>1. Generation</th></tr>
                        <tr><td><img src="//thumb.wikimedia.org/wikipedia/commons/thumb/a/ab/River.jpg/230px-River.jpg"></td></tr>
                      </table>
                      <p>The estate gained a folding rear seat.<sup class="reference">[1]</sup></p>
                      <img src="//thumb.wikimedia.org/wikipedia/commons/thumb/b/bc/River_IV_Tour.jpg/250px-River_IV_Tour.jpg?utm_source=x">
                      <section><h3 id="Technical">Technical data</h3>
                        <table class="wikitable"><tr><th>1.6</th><th>2.0 GT</th></tr><tr><td>Motoren</td></tr></table>
                      </section>
                      <section><h3 id="Sedan">River Sedan (2001–2004)</h3>
                        <table class="infobox"><tr><th>1. Generation</th></tr></table>
                        <p>The sedan has four doors.</p>
                        <section><table class="wikitable"><tr><th>4.5 V8</th></tr><tr><td>Motoren</td></tr></table></section>
                      </section>
                    </section>
                """
                else -> error("Unexpected URL $url")
            }
        }
        for ((topic, dutch) in listOf("Northstar River Tour" to false, "northstar river tour" to true, "River Tour" to true)) {
            val result = wiki.search(topic, dutch)
            assertEquals(listOf(null, 1, 2), result.map { it.position })
            assertEquals("seit 2010", result.last().years)
            with(result[1]) {
                assertEquals("NS River Tour", family)
                assertEquals("River IV Tour", title)
                assertEquals("2001–2010", years)
                assertEquals(listOf("1.6", "2.0 GT"), engines)
                assertEquals("The estate gained a folding rear seat.", evidence)
                assertEquals("https://de.wikipedia.org/wiki/NS_River_Tour#River_IV_Tour", url)
                assertEquals(
                    "https://upload.wikimedia.org/wikipedia/commons/thumb/b/bc/River_IV_Tour.jpg/500px-River_IV_Tour.jpg",
                    imageUrl,
                )
                assertEquals("https://commons.wikimedia.org/wiki/File:River_IV_Tour.jpg", creditUrl)
            }
        }
    }

    @Test
    fun prefersRequestedLanguageForEquivalentGenerationArticles() = runBlocking {
        val wiki = WikipediaResearch { url ->
            when {
                "/search/page?" in url -> """{"pages":[{"title":"Spectrum"}]}"""
                url.startsWith("https://nl.") -> """
                    <section><h2 id="Generaties">Generaties</h2>
                    <section><h3 id="A">Eerste generatie</h3><p>Een thuiscomputer.</p></section></section>
                """
                url.startsWith("https://en.") -> """
                    <section><h2 id="A">First generation</h2><p>A home computer.</p></section>
                """
                else -> throw IOException()
            }
        }
        assertEquals("Een thuiscomputer.", wiki.search("Spectrum", true).single { it.position == 1 }.evidence)
        assertEquals("A home computer.", wiki.search("Spectrum", false).single { it.position == 1 }.evidence)
    }

    @Test
    fun keepsPlainArticleEvidenceAndRejectsOffsitePicturesAndSpecialPageLinks() = runBlocking {
        val requests = mutableListOf<String>()
        val wiki = WikipediaResearch { url ->
            requests += url
            if ("/search/page?" in url) {
                """{"pages":[{"title":"Special:Redirect/123"},{"title":"Blue jay"},
                    {"title":"Jay","excerpt":"<span>Jays</span> are birds."}]}"""
            } else {
                """<h1 id="firstHeading">Blue jay</h1><p>A North American songbird.</p>
                    <img src="//upload.wikimedia.org.invalid/wikipedia/commons/a/ab/Blue_jay.jpg">"""
            }
        }
        val items = wiki.search("blue jay", false)
        assertTrue(requests.size <= 6)
        assertFalse(requests.any { "Special" in it })
        assertEquals("https://en.wikipedia.org/wiki/Blue_jay", items.first().url)
        assertTrue(items.first().imageUrl.isEmpty())
        assertEquals(listOf("A North American songbird.", "Jays are birds."), items.map { it.evidence })
    }

    @Test(expected = CancellationException::class)
    fun propagatesCancellation() = runBlocking {
        WikipediaResearch { throw CancellationException() }.search("River", true)
        Unit
    }
}
