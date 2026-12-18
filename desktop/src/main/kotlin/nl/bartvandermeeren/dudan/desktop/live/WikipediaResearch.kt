package nl.bartvandermeeren.dudan.desktop.live

import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** Read public article HTML for evidence. Search snippets alone often describe the parent product. */
internal class WikipediaResearch(private val http: ResearchHttp) {
    private data class Page(val lang: String, val title: String, val excerpt: String = "") {
        val url = "https://$lang.wikipedia.org/wiki/" + encode(title.replace(' ', '_'))
    }

    suspend fun search(query: String, dutch: Boolean): List<ResearchItem> = coroutineScope {
        val topic = query.trim().replace(Regex("""\s+"""), " ")
        if (topic.isEmpty()) return@coroutineScope emptyList()
        val languages = if (dutch) listOf("nl", "en", "de") else listOf("en", "nl", "de")
        // One search and at most one article per edition. Keep the requested edition first on ties.
        val hits = languages.map { lang -> async { lookup(lang, topic) } }.awaitAll()
        val candidates = hits.mapNotNull { pages ->
            pages.firstOrNull { it.title.equals(topic, ignoreCase = true) }
                ?: pages.firstOrNull { sameSubject(topic, it.title) }
        }.ifEmpty { listOfNotNull(hits.firstNotNullOfOrNull { it.firstOrNull() }) }
        val articles = candidates.map { page ->
            async { attempt { parse(page, http.get(page.url)) }.orEmpty() }
        }.awaitAll()
        val best = articles.filter { it.isNotEmpty() }.maxByOrNull { items ->
            items.count { it.position != null } + items.count { it.engines.isNotEmpty() && it.imageUrl.isNotEmpty() }
        }.orEmpty()
        if (best.any { it.position != null }) return@coroutineScope best.take(20)
        val related = hits.firstOrNull { it.isNotEmpty() }.orEmpty()
            .filter { it.excerpt.isNotBlank() && (best.isEmpty() || !sameSubject(topic, it.title)) }
            .map { ResearchItem(it.title, it.url, it.excerpt) }
        (best + related).distinctBy { it.url }.take(20)
    }

    private suspend fun lookup(lang: String, topic: String): List<Page> {
        val url = "https://$lang.wikipedia.org/w/rest.php/v1/search/page?q=" + encode(topic) + "&limit=4"
        return attempt {
            Json.parseToJsonElement(http.get(url)).jsonObject.getValue("pages").jsonArray.take(4).mapNotNull {
                val hit = it.jsonObject
                val title = hit.text("title")
                if (!validTitle(title)) return@mapNotNull null
                Page(lang, title, Jsoup.parseBodyFragment(hit.text("excerpt")).text().take(400))
            }
        } ?: listOfNotNull(topic.takeIf(::validTitle)?.let { Page(lang, it) })
    }

    // Editions sometimes abbreviate a manufacturer. Keep every model qualifier, especially the last.
    private fun sameSubject(topic: String, title: String): Boolean {
        if (title.equals(topic, ignoreCase = true)) return true
        if (' ' !in topic) return false
        val model = title.substringAfter(' ', "")
        if (model.equals(topic, ignoreCase = true)) return true
        if (' ' !in model || !model.equals(topic.substringAfter(' '), ignoreCase = true)) return false
        val brand = topic.substringBefore(' ')
        val prefix = title.substringBefore(' ')
        val short = if (brand.length < prefix.length) brand else prefix
        val full = if (short == brand) prefix else brand
        return short.length in 2..4 && short.first().equals(full.first(), ignoreCase = true) &&
            short.all { full.contains(it, ignoreCase = true) }
    }

    private fun parse(page: Page, html: String): List<ResearchItem> {
        val doc = Jsoup.parse(html)
        val article = doc.selectFirst(".mw-parser-output") ?: doc.body()
        val title = doc.selectFirst("#firstHeading")?.text()?.takeIf(::validTitle) ?: page.title
        val url = page.copy(title = title).url
        article.select(".reference, .mw-editsection, .navbox, .metadata, .references, .hatnote").remove()
        val lead = article.selectFirst("section[data-mw-section-id=0]") ?: article
        val overview = lead.evidence().ifBlank { page.excerpt }.takeIf { it.isNotBlank() }?.let {
            val picture = lead.picture(title)
            ResearchItem(title, url, it, picture.first, picture.second, family = title)
        }
        val generations = mutableListOf<ResearchItem>()
        val used = mutableSetOf<Element>()
        for (heading in article.select("h2[id], h3[id]")) {
            val section = heading.closest("section") ?: continue
            // A generation may contain a sibling product with its own infobox and specifications.
            if (section.parents().any { it in used }) continue
            val label = heading.text()
            val box = section.select(".infobox").firstOrNull { it.closest("section") == section }
            val position = ordinal(box?.selectFirst("tr")?.text().orEmpty()) ?: ordinal(label) ?: continue
            used.add(section)
            val body = section.clone()
            body.select(".infobox").forEach { info ->
                val owner = info.closest("section")
                if (owner != null && owner != body) owner.remove()
            }
            val years = period.find(label)?.value ?: box?.select("tr")
                ?.firstOrNull { production.containsMatchIn(it.text()) }?.text()?.let { period.find(it)?.value }.orEmpty()
            val name = label.removeSuffix("($years)").trim()
            val picture = body.picture(name)
            val engines = body.engines()
            val evidence = body.evidence().ifBlank { box?.text().orEmpty().take(600) }
            if (evidence.isBlank()) continue
            generations += ResearchItem(
                name, url + "#" + heading.id(), evidence, picture.first, picture.second,
                years, engines, position, title,
            )
        }
        return listOfNotNull(overview) + generations.sortedBy { it.position }.distinctBy { it.position }
    }

    private fun Element.evidence(): String = select("p").asSequence()
        .filter { it.closest("table, figure, .thumb") == null }
        .map { it.text() }.filter { it.isNotBlank() }.take(3).joinToString(" ").take(750)

    private fun Element.engines(): List<String> = select("table.wikitable:not(.infobox)").asSequence()
        .filter { engineTable.containsMatchIn(it.text()) }
        .flatMap { it.selectFirst("tr")?.select("th").orEmpty().asSequence() }
        .map { it.text().substringBefore(" (").trim() }
        .filter { engine.matches(it) }.distinct().take(24).toList()

    private fun ordinal(text: String): Int? {
        val token = generation.find(text)?.groupValues?.get(1)?.lowercase() ?: return null
        return token.takeWhile(Char::isDigit).toIntOrNull()?.takeIf { it in 1..99 }
            ?: ordinals.indexOfFirst { token in it }.takeIf { it >= 0 }?.plus(1)
    }

    // Rebuild Wikimedia URLs from the original asset path. Ignore anchors, tracking and external hosts.
    private fun Element.picture(label: String): Pair<String, String> {
        val words = label.lowercase().split(' ')
        return select("img[src]").asSequence().mapNotNull { image ->
            val src = image.attr("src").substringBefore('?')
            val match = asset.matchEntire(src) ?: return@mapNotNull null
            val (storage, path, filename) = match.destructured
            val name = try {
                URLDecoder.decode(filename.replace("+", "%2B"), Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                return@mapNotNull null
            }
            if (name.any { it == '/' || it == '\\' || it.isISOControl() }) return@mapNotNull null
            val tokens = name.lowercase().split('_', '-', '.', ' ')
            val score = words.count { it in tokens }
            val credit = if (storage == "commons") "commons.wikimedia.org" else "$storage.wikipedia.org"
            val base = "https://upload.wikimedia.org/wikipedia/$storage"
            val width = image.attr("data-file-width").toIntOrNull()
            val photo = if ("/thumb/" in src && (width == null || width > 500)) {
                "$base/thumb/$path/$filename/500px-$filename"
            } else {
                "$base/$path/$filename"
            }
            score to (photo to "https://$credit/wiki/File:$filename")
        }.maxByOrNull { it.first }?.second ?: ("" to "")
    }

    private companion object {
        val generation = Regex("""(?i)\b(\d{1,2}(?:st|nd|rd|th|e|\.)?|[\p{L}]+)\s+(?:generation|generatie)\b""")
        val ordinals = listOf(
            setOf("first", "eerste", "erste"), setOf("second", "tweede", "zweite"),
            setOf("third", "derde", "dritte"), setOf("fourth", "vierde", "vierte"),
            setOf("fifth", "vijfde", "fünfte"), setOf("sixth", "zesde", "sechste"),
            setOf("seventh", "zevende", "siebte"), setOf("eighth", "achtste", "achte"),
            setOf("ninth", "negende", "neunte"), setOf("tenth", "tiende", "zehnte"),
            setOf("eleventh", "elfde", "elfte"), setOf("twelfth", "twaalfde", "zwölfte"),
        )
        val period = Regex("""(?i)\b(?:(?:seit|since|vanaf)\s+)?(?:18|19|20)\d{2}(?:\s*[-–—]\s*(?:\d{4}|present|heden|heute))?\b""")
        val production = Regex("""(?i)production|productie|produktion|bouwjaar""")
        val engineTable = Regex("""(?i)motor|engine|hubraum|cilinder""")
        val engine = Regex("""\d[.,]\d{1,2}(?: [\p{L}\d +.-]{1,35})?""")
        val asset = Regex(
            """(?:https:)?//(?:upload|thumb)\.wikimedia\.org/wikipedia/(commons|en|de|nl)/(?:thumb/)?""" +
                """([a-f0-9]/[a-f0-9]{2})/([^/?#\\]+\.(?i:jpe?g|png|webp))(?:/[^/]+)?""",
        )

        fun validTitle(title: String) = title.length in 1..250 && title !in listOf(".", "..") &&
            title.none { it in ":#\\/" || it.isISOControl() }

        fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

        fun JsonObject.text(name: String) = get(name)?.jsonPrimitive?.contentOrNull.orEmpty()

        suspend fun <T> attempt(block: suspend () -> T): T? = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}
