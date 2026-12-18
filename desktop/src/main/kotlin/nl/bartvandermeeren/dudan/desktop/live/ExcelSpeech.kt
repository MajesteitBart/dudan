package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.JsonPrimitive

private const val workbook = """in (?:(?:this|the|dit|de|deze) )?(?:microsoft )?excel(?:[ -]?(?:workbook|worksheet|sheet|werkmap|werkblad))?"""
private val tableRequest = Regex(
    """^(?:please )?(?:$workbook,? )?(create|make|maak) (?:$workbook )?(?:a |an |een )?""" +
        """(?:(?:formatted|opgemaakte) )?(?:excel[ -]?)?(?:table|tabel)(?: $workbook)?(?:[:,]? )""",
    RegexOption.IGNORE_CASE,
)
private const val word = """(?!(?:and|en)\b)\p{L}+(?:['’-]\p{L}+)*"""
private const val label = """$word(?: $word){0,5}"""
private val heading = Regex(
    """^(?:(?:of|for|showing|van|voor|with|met) )?($label) (?:by|per) ($label)(?:,? (?:with|met) |[:.,] )""",
    RegexOption.IGNORE_CASE,
)
private val chart = Regex(
    """[,.;]? (?:(?:(?:and|en) )?(?:(?:then|daarna) )?(?:insert|add|create|make|voeg|maak|plaats)|and|en) """ +
        """(?:a |een )?(?:(?:horizontal|horizontaal|horizontale) )?(?:bar (?:chart|graph)|staafdiagram|staafgrafiek)(?: toe)?""" +
        """(?:,? (?:titled|called|named|with the title|met (?:de |als )?titel) ("$label"|“$label”|$label?))?""" +
        """(?:,? (?:(?:beside|next to) the table|naast de tabel))?(?: toe)?$""",
    RegexOption.IGNORE_CASE,
)
private val uncertain = Regex(
    """\b(?:no|not|never|don['’]?t|without|cancel|stop|wait|actually|instead|maybe|if|unless|or|but|""" +
        """nee|niet|geen|nooit|zonder|annuleer|wacht|toch|misschien|(?<!met )als|tenzij|maar|ofwel)\b""",
    RegexOption.IGNORE_CASE,
)
private val invalidData = Regex(
    """\b(?:then|dan|daarna|with|met|by|per|of|chart|graph|grafiek|staafdiagram|staafgrafiek|titled|titel|""" +
        """in|for|voor|insert|add|create|make|voeg|maak|plaats|sort|sorteer|send|stuur|""" +
        """plus|except|behalve|probably|ongeveer|about|around|""" +
        """hundred|thousand|million|honderd|duizend|miljoen|minus|min|point|punt|komma)\b""",
    RegexOption.IGNORE_CASE,
)
private val amountFirst = Regex("""(\d+) ($label)""", RegexOption.IGNORE_CASE)
private val labelFirst = Regex("""($label):? (\d+)""", RegexOption.IGNORE_CASE)
private val separator = Regex("""(?:[,;.] ?| )(?:(?:and|en) )?""", RegexOption.IGNORE_CASE)

private val amounts = buildMap {
    putAll(countWords)
    put("zero", 0)
    put("nul", 0)
    fun series(start: Int, words: String) = words.split(' ').forEachIndexed { i, word -> put(word, start + i) }
    series(13, "thirteen fourteen fifteen sixteen seventeen eighteen nineteen")
    series(13, "dertien veertien vijftien zestien zeventien achttien negentien")
    val english = "twenty thirty forty fifty sixty seventy eighty ninety".split(' ')
    val dutch = "twintig dertig veertig vijftig zestig zeventig tachtig negentig".split(' ')
    for (i in english.indices) {
        val tens = (i + 2) * 10
        put(english[i], tens)
        put(dutch[i], tens)
        "one two three four five six seven eight nine".split(' ').forEachIndexed { j, unit ->
            put("${english[i]} $unit", tens + j + 1)
        }
        "een twee drie vier vijf zes zeven acht negen".split(' ').forEachIndexed { j, unit ->
            put(unit + "en" + dutch[i], tens + j + 1)
            if (unit.endsWith('e')) put(unit + "ën" + dutch[i], tens + j + 1)
        }
    }
}
private val spokenAmount = Regex(
    """\b(?:${amounts.keys.sortedByDescending { it.length }.joinToString("|").replace(" ", "[ -]")})\b""",
    RegexOption.IGNORE_CASE,
)

private val existingTable = Regex("""^(?:please )?$workbook,? (.+)$""", RegexOption.IGNORE_CASE)

/** The active Excel table supplies both axes and, by default, the value column title. */
internal fun spokenExcelChart(text: String): LiveCommand.ExcelBarChart? {
    val action = existingTable.matchEntire(text.trim().trimEnd('.', '!'))?.groupValues?.get(1) ?: return null
    if (uncertain.containsMatchIn(action)) return null
    val bar = chart.matchEntire(" $action") ?: return null
    val title = bar.groupValues[1].trim('"', '“', '”').ifBlank { null }
    if (title != null && title.length > 120) return null
    return LiveCommand.ExcelBarChart(title)
}

/** Only consume a whole, explicit Excel request with a consistent row order and at least two pairs. */
internal fun spokenExcelTable(text: String): LiveCommand.ExcelTable? {
    val phrase = text.trim().removeSuffix(".").removeSuffix("!").replace(Regex("""\s+"""), " ")
    val request = tableRequest.find(phrase) ?: return null
    if (!request.value.contains("excel", ignoreCase = true) || uncertain.containsMatchIn(phrase)) return null
    val dutch = request.groupValues[1].equals("maak", ignoreCase = true)
    var data = phrase.removePrefix(request.value)
    val bar = chart.find(data)
    if (bar != null) data = data.removeSuffix(bar.value)
    val columns = heading.find(data)
    val headers = if (columns != null) {
        data = data.removePrefix(columns.value)
        listOf(columns.groupValues[2], columns.groupValues[1]).map { it.replaceFirstChar(Char::uppercase) }
    } else {
        data = data.replaceFirst(Regex("^(with|met) ", RegexOption.IGNORE_CASE), "")
        if (dutch) listOf("Categorie", "Aantal") else listOf("Category", "Count")
    }
    if (headers.any { it.length > 64 } || invalidData.containsMatchIn(data)) return null
    val title = bar?.groupValues?.get(1)?.trim('"', '“', '”')?.ifEmpty { headers[1] }?.replaceFirstChar(Char::uppercase)
    if (title != null && (title.length > 120 || Regex("""(?i)\b(beside|next to|naast)\b""").containsMatchIn(title))) return null

    data = spokenAmount.replace(data) { amounts[it.value.lowercase().replace('-', ' ')]?.toString() ?: it.value }
    val first = data.firstOrNull()?.isDigit() ?: return null
    val pattern = if (first) amountFirst else labelFirst
    val rows = mutableListOf<List<JsonPrimitive>>()
    val seen = mutableSetOf<String>()
    var index = 0
    while (index < data.length) {
        if (rows.isNotEmpty()) index = separator.matchAt(data, index)?.range?.last?.plus(1) ?: return null
        val row = pattern.matchAt(data, index) ?: return null
        val name = row.groupValues[if (first) 2 else 1]
        val amount = row.groupValues[if (first) 1 else 2].toIntOrNull() ?: return null
        if (name.length > 256 || !seen.add(name.lowercase()) || rows.size == 100) return null
        rows.add(listOf(JsonPrimitive(name.replaceFirstChar(Char::uppercase)), JsonPrimitive(amount)))
        index = row.range.last + 1
    }
    return if (rows.size < 2) null else LiveCommand.ExcelTable(headers, rows, title)
}
