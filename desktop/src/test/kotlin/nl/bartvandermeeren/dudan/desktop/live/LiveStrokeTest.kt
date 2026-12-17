package nl.bartvandermeeren.dudan.desktop.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveStrokeTest {
    @Test fun strokeKeepsEveryPointInOrderIncludingTheReturnToTheStart() {
        assertEquals(
            LiveCommand.Stroke(listOf(10 to 30, 20 to 40, 35 to 25, 10 to 30)),
            CommandDslParser.parseLine("stroke 10 30  20 40 35 25 10 30"),
        )
    }

    @Test fun strokeAcceptsTwoThroughSixtyFourPointsWithoutTruncating() {
        for (size in listOf(2, 64)) {
            val points = List(size) { it to it + 1 }
            val line = "stroke " + points.joinToString(" ") { (x, y) -> "$x $y" }
            assertEquals(LiveCommand.Stroke(points), CommandDslParser.parseLine(line))
            if (size == 64) assertNull(CommandDslParser.parseLine("$line 65 66"))
        }
    }

    @Test fun invalidStrokeRejectsTheEntireGesture() {
        for (body in listOf("", "10 20", "10 20 30 40 50", "1 2 x 4 5 6", "1 2 3 4.5", "1 2 3 2147483648")) {
            assertNull(body, CommandDslParser.parseLine("stroke $body"))
        }
    }
}
