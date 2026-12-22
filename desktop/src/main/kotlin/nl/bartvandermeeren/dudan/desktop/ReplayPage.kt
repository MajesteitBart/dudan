package nl.bartvandermeeren.dudan.desktop

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject

/** Match full OCR locally. Only small excerpts and their inclusive frame ranges leave the PC. */
internal fun replayPage(
    offsets: List<Long>,
    start: Int,
    query: String?,
    load: (Int) -> List<ReplayText>,
): String {
    data class Range(val first: Int, var last: Int, val ocr: String, val text: String)
    val ranges = mutableListOf<Range>()
    var previous: ReplayText? = null
    var current: Range? = null
    var missing = 0
    var index = start
    scan@ while (index < offsets.size) {
        for (frame in load(index)) {
            if (frame != previous) {
                val match = if (query == null) 0 else frame.text.indexOf(query, ignoreCase = true)
                current = null
                if (match >= 0) {
                    if (ranges.size == 16) break@scan
                    val excerpt = if (query == null) frame.text.excerpt(0, 480)
                    else frame.text.excerpt(match - 96, match + query.length + 96)
                    current = Range(index, index, frame.ocr, excerpt)
                    ranges.add(current)
                }
                previous = frame
            }
            current?.last = index
            if (frame.ocr != "ok") missing++
            index++
        }
    }
    return buildJsonObject {
        put("untrusted", true)
        put("framesWithoutText", missing)
        putJsonArray("entries") {
            for (range in ranges) addJsonObject {
                put("start", range.first)
                put("end", range.last)
                put("startMs", offsets[range.first])
                put("endMs", offsets[range.last])
                put("ocr", range.ocr)
                put("text", range.text)
            }
        }
        if (index < offsets.size) put("nextStart", index)
    }.toString()
}

private fun String.excerpt(from: Int, until: Int): String {
    val start = if (from <= 0) 0 else if (this[from].isLowSurrogate()) from - 1 else from
    val end = if (until >= length) length else if (this[until].isLowSurrogate()) until + 1 else until
    return (if (start > 0) "…" else "") + substring(start, end) + (if (end < length) "…" else "")
}
