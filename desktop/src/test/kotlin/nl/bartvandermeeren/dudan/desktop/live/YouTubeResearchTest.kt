package nl.bartvandermeeren.dudan.desktop.live

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeResearchTest {
    @Test
    fun encodesTheQueryAndKeepsHighlightedRunsTogether() = runBlocking {
        val source = YouTubeResearch { url ->
            assertEquals("https://www.youtube.com/results?search_query=caf%C3%A9+%26+glas&hl=nl", url)
            page(
                """
                {"videoRenderer":{
                  "videoId":"abc_def-012",
                  "title":{"runs":[{"text":"Zo "},{"text":"werkt \"glas\" "}]},
                  "detailedMetadataSnippets":[{"snippetText":{"runs":[
                    {"text":"Bekijk de "},{"text":"test","bold":true},{"text":" met } en ; in beeld."}
                  ]}}],
                  "thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/vi/abc_def-012/hq720.jpg?x=1\u0026y=2"}]}
                }}
                """,
            )
        }
        val video = source.search(" café & glas ", dutch = true).single()
        assertEquals("Zo werkt \"glas\"", video.title)
        assertEquals("https://www.youtube.com/watch?v=abc_def-012", video.url)
        assertEquals("Bekijk de test met } en ; in beeld.", video.evidence)
        assertEquals("https://i.ytimg.com/vi/abc_def-012/hq720.jpg?x=1&y=2", video.imageUrl)
    }

    @Test
    fun prefersRegularResultsThenUniqueShortsAndIgnoresAdsAndMalformedRows() = runBlocking {
        fun short(id: String) = """
            {"shortsLockupViewModel":{
              "onTap":{"innertubeCommand":{"reelWatchEndpoint":{"videoId":"$id"}}},
              "overlayMetadata":{"primaryText":{"content":"Short clip"}}
            }}
        """
        val source = YouTubeResearch { url ->
            assertTrue(url.endsWith("&hl=en"))
            page(
                """
                {"gridShelfViewModel":{"contents":[${short("aaaaaaaaaaa")},${short("bbbbbbbbbbb")}]}},
                {"adSlotRenderer":{"videoRenderer":{"videoId":"ccccccccccc","title":{"simpleText":"Ad"}}}},
                {"videoRenderer":{"videoId":"bad?id=1234","title":{"simpleText":"Invalid"}}},
                {"videoRenderer":{"videoId":"ddddddddddd","title":{"runs":false}}},
                {"videoRenderer":{
                  "videoId":"bbbbbbbbbbb","title":{"simpleText":"Full clip"},
                  "descriptionSnippet":{"simpleText":"Overview"},
                  "thumbnail":{"thumbnails":[{"url":"https://example.org/untrusted.jpg"}]}
                }}
                """,
            )
        }
        val videos = source.search("clips", dutch = false)
        assertEquals(listOf("Full clip", "Short clip"), videos.map { it.title })
        assertEquals("Overview", videos.first().evidence)
        assertEquals("https://i.ytimg.com/vi/bbbbbbbbbbb/hqdefault.jpg", videos.first().imageUrl)
        assertEquals("https://www.youtube.com/watch?v=aaaaaaaaaaa", videos.last().url)
    }

    @Test
    fun unavailableOrEmptySearchReturnsNoCandidates() = runBlocking {
        for (html in listOf(
            "<html>Consent required</html>", page(""), "<script>var ytInitialData = {bad};</script>",
            "<script>var ytInitialData = {",
        )) {
            assertTrue(YouTubeResearch { html }.search("query", dutch = false).isEmpty())
        }
        val failed = YouTubeResearch { throw IOException("429") }
        assertTrue(failed.search("query", dutch = false).isEmpty())
    }

    @Test(expected = CancellationException::class)
    fun preservesCancellation() {
        runBlocking { YouTubeResearch { throw CancellationException() }.search("query", dutch = false) }
    }

    private fun page(rows: String) = """
        <script nonce="123">var ytInitialData = {
          "contents":{"twoColumnSearchResultsRenderer":{"primaryContents":{"sectionListRenderer":{
            "contents":[{"itemSectionRenderer":{"contents":[$rows]}}]
          }}}}
        };</script><script>other();</script>
    """
}
