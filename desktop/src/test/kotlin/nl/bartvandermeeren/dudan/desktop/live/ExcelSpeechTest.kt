package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExcelSpeechTest {
    private fun row(name: String, count: Int) = listOf(JsonPrimitive(name), JsonPrimitive(count))

    @Test fun plannerGetsAnExcelActionForEditableExcelOnly() {
        val planner = StreamingPlanner(OkHttpClient())
        val request = PlannerRequest(
            "Make a sample table", HelperFrame(activeProcess = "EXCEL.EXE"), emptyList(), emptyList(), 1,
            supportsExcelTable = true,
        )
        assertTrue("excel_table" in planner.buildUserContext(request))
        assertFalse("excel_table" in planner.buildUserContext(request.copy(readOnly = true)))
        assertFalse("excel_table" in planner.buildUserContext(request.copy(supportsExcelTable = false)))
    }

    @Test fun anExistingTableNeedsOnlyAChartAction() {
        val command = LiveCommand.ExcelBarChart()
        assertEquals(command, CommandDslParser.parseLine("excel_bar_chart"))
        assertEquals(command, spokenExcelChart("In Excel, voeg een staafdiagram toe."))
        assertEquals(command, spokenExcelChart("In Excel, add a bar chart."))
        val titled = LiveCommand.ExcelBarChart("Regional orders")
        assertEquals(titled, CommandDslParser.parseLine("""excel_bar_chart "Regional orders" """))
        assertEquals(titled, spokenExcelChart("In Excel, add a bar chart called Regional orders."))
        assertNull(spokenExcelChart("In Excel, don't add a bar chart."))
        assertNull(spokenExcelChart("In Excel, add a bar chart and clear the table."))
        assertNull(CommandDslParser.parseLine("""excel_bar_chart "=1+2" """))
        assertNull(CommandDslParser.parseLine("excel_bar_chart and replace it"))
    }

    @Test fun plannerAcceptsLiteralTypedDataAndRejectsBrokenCharts() {
        val cmd = """excel_table {"headers":["Item","Qty"],"rows":[["001",9],["ABC",2]],"bar_title":"Sales"}"""
        assertEquals(
            LiveCommand.ExcelTable(listOf("Item", "Qty"), listOf(row("001", 9), row("ABC", 2)), "Sales"),
            CommandDslParser.parseLine(cmd),
        )
        for (invalid in listOf(
            "confirm $cmd", cmd.dropLast(1), cmd.replace("Qty", "item"), cmd.replace("001", "=2*3"),
            cmd.replace(",9", ""), cmd.replace(",9", ",false"), cmd.replace(",9", ",null"), cmd.replace(",9", ",\"9\""),
        )) assertNull(invalid, CommandDslParser.parseLine(invalid))
    }

    @Test fun recognizerDigitsAndSpokenNumbersProduceTheSameTableAndTitle() {
        val expected = LiveCommand.ExcelTable(
            listOf("Model", "Bikes sold"),
            listOf(row("City bikes", 42), row("Cargo bikes", 27), row("Road bikes", 36), row("Mountain bikes", 51)),
            "Bikes Sold",
        )
        for (pairs in listOf(
            "42 city bikes, 27 cargo bikes, 36 road bikes and 51 mountain bikes",
            "forty two city bikes twenty-seven cargo bikes thirty six road bikes and fifty one mountain bikes",
        )) {
            val text = "In this Excel workbook, create a formatted table of bikes sold by model, with $pairs, " +
                "then insert a horizontal bar chart titled Bikes Sold beside the table."
            assertEquals(expected, spokenExcelTable(text))
        }
    }

    @Test fun theHeadingCanEndWithASpokenPause() {
        val text = "Please make an Excel table of orders by region. East 24, West 62, North 43, and South 80. " +
            "Add a bar chart called regional orders."
        val expected = LiveCommand.ExcelTable(
            listOf("Region", "Orders"),
            listOf(row("East", 24), row("West", 62), row("North", 43), row("South", 80)),
            "Regional orders",
        )
        assertEquals(expected, spokenExcelTable(text))
        assertEquals(LocalActionResult.Commands(listOf(expected)), LocalCommandGrammar().matchAction(text))
    }

    @Test fun labelFirstAndDutchCompoundAmountsPreserveMultiwordCategories() {
        val text = "Maak in Excel een opgemaakte tabel van bezoekers per vestiging: " +
            "Den Haag tweeëntwintig, Utrecht dertien en Bergen op Zoom 130. " +
            "Voeg een horizontaal staafdiagram toe met als titel Bezoekers per vestiging."
        assertEquals(
            LiveCommand.ExcelTable(
                listOf("Vestiging", "Bezoekers"),
                listOf(row("Den Haag", 22), row("Utrecht", 13), row("Bergen op Zoom", 130)),
                "Bezoekers per vestiging",
            ),
            spokenExcelTable(text),
        )
    }

    @Test fun chartsAreOptionalAndOnlyUseTheMeasureAsTitleWhenNoTitleWasGiven() {
        val text = "Make an Excel table with support: zero, maintenance: eleven and operations: 65"
        val table = LiveCommand.ExcelTable(
            listOf("Category", "Count"),
            listOf(row("Support", 0), row("Maintenance", 11), row("Operations", 65)),
        )
        assertEquals(table, spokenExcelTable(text))
        assertEquals(table.copy(barTitle = "Count"), spokenExcelTable("$text and add a bar chart."))
        assertEquals(table.copy(barTitle = "Open Issues"), spokenExcelTable("$text and add a bar chart called “Open Issues”."))
    }

    @Test fun ignoreDictationNegationAndAmbiguousOrPartialCommands() {
        val request = "In Excel create a table with 4 pens and 5 books"
        for (text in listOf(
            "Type $request", "How do I $request?", "Don't $request", "$request, actually wait",
            "Create a table with 4 pens and 5 books", "Maak in Excel een tabel met 4 pennen en 5 boeken maar doe het niet",
            "$request and", "$request and rulers", "$request then insert a horizontal bar chart titled",
            "$request and add a bar chart titled Sales beside", "$request and add a bar chart called “Sales",
            "$request and add a pie chart", "$request and 3 pens", "$request and 2",
            "In Excel create a table with 3 pens, rulers and 2 books",
            "In Excel create a table with 3 pens, books 2",
            "Make an Excel table with one hundred pens and two books",
            "Make an Excel table with 3.5 pens and 2 books",
            "Make an Excel table with 3 pens and -5 books",
        )) assertNull(text, spokenExcelTable(text))
    }
}
