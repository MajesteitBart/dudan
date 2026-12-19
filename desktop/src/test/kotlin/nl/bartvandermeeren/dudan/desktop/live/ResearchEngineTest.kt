package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ResearchEngineTest {
    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test fun spokenLimitsBeatMissingOrConflictingModelCountsAndOrder() = runTest {
        val pages = ResearchHttp { url ->
            if ("/search/page?" in url) """{"pages":[{"title":"Nimbus"}]}"""
            else (1..5).joinToString("") {
                """<section><h2 id="n$it">Nimbus $it (2000–2020)</h2>
                    <table class="infobox"><tr><th>$it. Generation</th></tr></table><p>Generation $it.</p></section>"""
            }
        }
        val engine = SourceResearch(pages) { _, _, plan ->
            if (plan) json("""{"subject":"Nimbus","count":0,"order":"all"}""")
            else json("""{"items":[{"id":1,"summary":"Second"},{"id":1,"summary":"duplicate"},
                {"id":22,"summary":"spurious"},{"id":0,"summary":"First"}]}""")
        }
        for ((request, expected) in listOf(
            "Zoek de eerste drie generaties van Nimbus. Geef 1 motor per auto." to listOf(1, 2, 3),
            "Get pictures of the latest two Nimbus generations." to listOf(5, 4),
            "Show the first 3 Nimbus models. Actually just the first 2." to listOf(1, 2),
        )) {
            val result = engine.collect(ResearchGoal(ResearchSource.Wikipedia, request, true)) { partial ->
                if (partial.items.isNotEmpty()) assertEquals(expected.size, partial.items.size)
            }
            assertEquals(expected.map { "Nimbus $it" }, result.items.map { it.title })
            assertEquals("Second", result.items[1].description)
            assertFalse(result.busy)
            if (expected.size > 2) assertTrue(result.message.isNotBlank())
        }
    }

    private fun page(vararg titles: Pair<String, String>): String {
        val rows = titles.joinToString(",") { (id, name) ->
            """{"videoRenderer":{"videoId":"$id","title":{"simpleText":"$name"}}}"""
        }
        return """<script>var ytInitialData = {"contents":{"twoColumnSearchResultsRenderer":{"primaryContents":{
            "sectionListRenderer":{"contents":[{"itemSectionRenderer":{"contents":[$rows]}}]}}}}};</script>"""
    }

    @Test fun broadResultsCanFillAnAspectWhenSpecializedSearchMisses() = runTest {
        val pages = ResearchHttp { url ->
            when {
                "install" in url -> page("wrong_item0" to "How to install a lamp")
                "test" in url -> page("example0002" to "Nimbus sensor pressure test")
                else -> page("example0001" to "How to install Nimbus sensors")
            }
        }
        val engine = SourceResearch(pages) { _, request, plan ->
            if (plan) json("""{"subject":"Nimbus sensors","count":8}""")
            else {
                val sent = json(request)
                assertEquals(2, sent["wanted"]!!.jsonPrimitive.int)
                val first = sent["records"]!!.jsonArray.take(2).map { it.jsonObject["supports"]!!.jsonPrimitive.content }
                assertEquals(listOf("installation", "test"), first)
                json("""{"items":[{"id":0,"summary":"Setup"},{"id":1,"summary":"Testing"},{"id":2,"summary":"Other"}]}""")
            }
        }
        val result = engine.collect(ResearchGoal(ResearchSource.YouTube,
            "Find two videos on Nimbus sensors. Include installation and a test.", false)) {}
        assertEquals(listOf("Setup", "Testing"), result.items.map { it.description })
        assertTrue(result.message.isEmpty())
    }

    @Test fun refinementsReuseTheOriginalQueryAndOnlyFetchMissingDemonstrations() = runTest {
        val pages = mutableListOf<String>()
        var plans = 0
        val engine = SourceResearch({ url ->
            pages += url
            page("example0001" to "Testing a Nimbus sensor")
        }) { _, _, plan ->
            if (plan) { plans++; json("""{"subject":"Nimbus sensor"}""") }
            else json("""{"items":[{"id":0,"summary":"A demo"}]}""")
        }
        val initial = ResearchGoal(ResearchSource.YouTube, "Find Nimbus sensor videos", false)
        val first = engine.collect(initial) {}
        val followup = initial.copy(text = initial.text + ". Include a test", knownTopic = first.title)
        engine.collect(followup) {}
        assertEquals(1, plans)
        assertEquals(2, pages.size)
        assertTrue(pages.last().contains("test"))
        engine.collect(ResearchGoal(ResearchSource.YouTube, initial.text, false)) {}
        assertEquals(3, pages.size)
    }

    @Test fun aGeneratedSummaryIsNotEvidenceForRequestedTest() = runTest {
        val engine = SourceResearch({ page("example0001" to "How to install a sensor") }) { _, _, plan ->
            if (plan) json("""{"subject":"sensor"}""")
            else json("""{"items":[{"id":0,"summary":"This is a test"}]}""")
        }
        val result = engine.collect(ResearchGoal(ResearchSource.YouTube, "Show installation and test", false)) {}
        assertTrue(result.message.contains("test"))
    }
}
