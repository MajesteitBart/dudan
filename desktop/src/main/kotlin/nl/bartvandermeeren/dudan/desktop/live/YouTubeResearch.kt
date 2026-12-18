package nl.bartvandermeeren.dudan.desktop.live

import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Parsed results live with a single spoken request and its refinements. Never retain the HTML. */
internal class VideoSearchHistory {
    private val recent = linkedMapOf<Pair<String, Boolean>, List<ResearchItem>>()

    suspend fun search(source: YouTubeResearch, query: String, dutch: Boolean): List<ResearchItem> {
        val key = query.trim().lowercase() to dutch
        synchronized(recent) { recent[key]?.let { return it } }
        val rows = source.search(query, dutch).take(20)
        if (rows.isNotEmpty()) synchronized(recent) {
            recent[key] = rows
            if (recent.size > 5) recent.remove(recent.keys.first())
        }
        return rows
    }
}

internal class YouTubeResearch(private val http: ResearchHttp) {
    suspend fun search(query: String, dutch: Boolean): List<ResearchItem> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query.trim(), Charsets.UTF_8)
        val language = if (dutch) "nl" else "en"
        val html = try {
            http.get("https://www.youtube.com/results?search_query=$encoded&hl=$language")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return emptyList()
        }

        // Read only the public search results. Suggested videos, ads and player metadata
        // also contain IDs, so looking for IDs throughout the page yields unrelated hits.
        val start = initialData.find(html)?.range?.last?.plus(1) ?: return emptyList()
        val end = html.indexOf("</script>", start)
        if (end < 0) return emptyList()
        val data = try {
            Json.parseToJsonElement(html.substring(start, end).trim().removeSuffix(";"))
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        val sections = data.path("contents", "twoColumnSearchResultsRenderer", "primaryContents", "sectionListRenderer")
        val results = sections.items("contents").flatMap { it.path("itemSectionRenderer").items("contents") }
        val videos = results.mapNotNull { it.path("videoRenderer")?.video() }
        val shorts = results.flatMap { it.path("gridShelfViewModel").items("contents") }
            .mapNotNull { it.path("shortsLockupViewModel")?.short() }
        return (videos + shorts).distinctBy { it.url }
    }

    private fun JsonElement.video(): ResearchItem? {
        val snippet = items("detailedMetadataSnippets").firstNotNullOfOrNull {
            it.path("snippetText").text().ifBlank { null }
        } ?: path("descriptionSnippet").text()
        return item(string("videoId"), path("title").text(), snippet, path("thumbnail").items("thumbnails"))
    }

    private fun JsonElement.short(): ResearchItem? = item(
        path("onTap", "innertubeCommand", "reelWatchEndpoint").string("videoId"),
        path("overlayMetadata", "primaryText").string("content"),
        "",
        path("thumbnailViewModel", "thumbnailViewModel", "image").items("sources"),
    )

    private fun item(id: String, title: String, snippet: String, thumbnails: List<JsonElement>): ResearchItem? {
        if (!videoId.matches(id) || title.isBlank()) return null
        val thumbnail = thumbnails.asReversed().map { it.string("url") }
            .firstOrNull { it.startsWith("https://i.ytimg.com/vi/$id/") }
        return ResearchItem(
            title = title.trim(),
            url = "https://www.youtube.com/watch?v=$id",
            evidence = snippet,
            imageUrl = thumbnail ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg",
        )
    }

    private fun JsonElement?.path(vararg keys: String): JsonElement? =
        keys.fold(this) { value, key -> (value as? JsonObject)?.get(key) }

    private fun JsonElement?.items(key: String): List<JsonElement> = (path(key) as? JsonArray).orEmpty()

    private fun JsonElement?.string(key: String): String =
        (path(key) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun JsonElement?.text(): String = string("simpleText").ifBlank {
        items("runs").joinToString("") { it.string("text") }
    }.trim()

    private companion object {
        val initialData = Regex("""(?:\bytInitialData|window\["ytInitialData"\])\s*=\s*(?=\{)""")
        val videoId = Regex("""[a-zA-Z0-9_-]{11}""")
    }
}
