package nl.bartvandermeeren.dudan

import java.time.ZonedDateTime
import nl.bartvandermeeren.dudan.chat.TurnInstructions
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.data.ChatMark
import nl.bartvandermeeren.dudan.device.McpHandler
import nl.bartvandermeeren.dudan.device.ToolFailure
import nl.bartvandermeeren.dudan.device.widgetPriorityTool
import org.junit.Assert.*
import org.junit.Test

class WidgetPriorityToolTest {
    @Test fun toolIsExplicitScopedAndIdempotent() {
        val now = ZonedDateTime.parse("2026-03-29T00:15:00+01:00[Europe/Amsterdam]")
        var mark = ChatMark(saved = true)
        val tool = widgetPriorityTool({ now }) { reference, until ->
            if (reference != "this-turn") throw ToolFailure("Expired turn")
            mark.copy(priorityUntil = until).also { mark = it }
        }
        val mcp = McpHandler(listOf(tool), "test")
        fun call(priority: String, reference: String = "this-turn") =
            mcp.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"set_widget_priority","arguments":{"thread":"$reference","priority":"$priority"}}}""")!!
        assertTrue(call("on", "another").contains("Expired turn"))
        assertTrue(call("maybe").contains("\"isError\":true"))
        assertFalse(mark.priority)
        repeat(2) { assertTrue(call("on").contains("\"isError\":false")) }
        assertEquals(Long.MAX_VALUE, mark.priorityUntil)
        call("today")
        assertEquals(ZonedDateTime.parse("2026-03-30T00:00:00+02:00").toInstant().toEpochMilli(), mark.priorityUntil)
        call("off")
        assertEquals(ChatMark(saved = true), mark)
    }

    @Test fun instructionsOnlyOfferTheToolOnCapableAndroidTurns() {
        fun prompt(phone: Boolean?, device: TurnOrigin.Device = TurnOrigin.Device.Phone) =
            TurnInstructions.build(TurnOrigin(device = device), phone, false, widgetReference = "this-turn")
        assertTrue(prompt(true).contains("set_widget_priority"))
        assertTrue(prompt(true).contains("thread=this-turn"))
        assertTrue(prompt(false).contains("Give widget priority"))
        assertFalse(prompt(false).contains("set_widget_priority"))
        assertFalse(prompt(true, TurnOrigin.Device.Desktop).contains("widget"))
        assertFalse(prompt(null).contains("widget"))
    }
}
