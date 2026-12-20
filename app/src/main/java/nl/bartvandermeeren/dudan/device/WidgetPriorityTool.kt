package nl.bartvandermeeren.dudan.device

import java.time.ZonedDateTime
import nl.bartvandermeeren.dudan.data.ChatMark

internal fun widgetPriorityTool(
    now: () -> ZonedDateTime = { ZonedDateTime.now() },
    apply: (reference: String, until: Long?) -> ChatMark,
) = PhoneTool(
    name = "set_widget_priority",
    description = "Give or remove home screen widget priority for this dudan chat only, on explicit user request. " +
        "Requires the thread reference from the current Android turn. Does not pin, unmute or move chats.",
    inputSchema = objectSchema(
        "thread" to stringProperty("Opaque thread reference from this turn's instructions"),
        "priority" to stringProperty("on until removed, today until local midnight, or off", listOf("on", "today", "off")),
        required = listOf("thread", "priority"),
    ),
) { args ->
    val reference = args.requireString("thread")
    val until = when (args.requireString("priority")) {
        "on" -> Long.MAX_VALUE
        "today" -> now().let { it.toLocalDate().plusDays(1).atStartOfDay(it.zone).toInstant().toEpochMilli() }
        "off" -> null
        else -> throw ToolFailure("Use on, today or off for priority.")
    }
    val mark = apply(reference, until)
    when {
        until == null -> "Removed widget priority for this chat."
        mark.muted || !mark.inInbox() -> "Priority saved. Muted, snoozed and settled chats stay hidden."
        until == Long.MAX_VALUE -> "Gave this chat widget priority until removed."
        else -> "Gave this chat widget priority until local midnight."
    }
}
