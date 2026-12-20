package nl.bartvandermeeren.dudan.data

import java.time.LocalDate
import kotlinx.serialization.json.JsonPrimitive
import nl.bartvandermeeren.dudan.R

internal enum class TodayAction(val label: Int, val prompt: Int) {
    Complete(R.string.today_complete, R.string.today_request_complete),
    Postpone(R.string.today_postpone, R.string.today_request_postpone),
    Delegate(R.string.today_delegate, R.string.today_request_delegate),
    Ask(R.string.today_question, R.string.today_request_question),
}

// Resolve relative dates on tap. A draft can stay open past midnight or cross time zones.
internal fun dueDate(tomorrow: Boolean, today: LocalDate = LocalDate.now()) =
    today.plusDays(if (tomorrow) 1 else 0).toString()

// Keep a title copied from a reply on one quoted line. It cannot append instructions
// to the operation, close the JSON string, or tag another skill in the composer.
internal fun todayDraft(operation: String, dataLabel: String, title: String): String {
    val data = JsonPrimitive(title.widgetText()).toString().replace("$", "\\u0024")
    return "$TODAY_TAG $operation\n\n$dataLabel\n> $data"
}
