package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.liveText

// Only known planning mistakes justify more reasoning. A helper failure needs a fresh
// observation or a user check, even when its outcome is unknown.
internal fun String?.isPlanningFailure() = when (this) {
    "verification_failed", "incomplete", "invalid_plan", "unknown_key" -> true
    else -> false
}

/** Only known refusals may lead to another input. A timeout can follow successful delivery. */
internal data class ExecutionIssue(
    val reason: String,
    val action: String,
    val message: String,
    val uncertain: Boolean = false,
) {
    fun observation() = buildJsonObject {
        put("reason", reason)
        put("action", action.take(200))
        put("outcome", if (uncertain) "unknown" else "failed")
        put("detail", message)
        if (reason == "unknown_key") put("validKeys", LiveKeys.validNames)
    }

    companion object {
        fun rejected(reason: String, action: String) = ExecutionIssue(reason, action, when (reason) {
            "unknown_key" -> liveText("I couldn't use that key.", "Ik kon die toets niet gebruiken.")
            "missing_target" -> liveText("I couldn't find that target.", "Ik kon het doel niet vinden.")
            "stale_target" -> liveText("The target changed before I could act.", "Het doel veranderde voordat ik iets kon doen.")
            "timeout" -> liveText("The control didn't respond in time.", "Het onderdeel reageerde niet op tijd.")
            "launch_failed" -> liveText("I couldn't open that app.", "Ik kon die app niet openen.")
            "verification_failed" -> liveText("I couldn't verify the last step.", "Ik kon de laatste stap niet controleren.")
            "incomplete" -> liveText("I couldn't verify the whole request.", "Ik kon niet alles controleren.")
            else -> liveText("I couldn't work out the next step.", "Ik kon de volgende stap niet bepalen.")
        })

        fun from(error: Exception, action: String): ExecutionIssue {
            val text = error.message.orEmpty().lowercase()
            return when {
                text == "launch_uncertain" -> ExecutionIssue("launch_uncertain", action, liveText(
                    "The app may still open. Check the screen before trying again.",
                    "De app kan nog openen. Controleer het scherm voordat je het opnieuw probeert.",
                ), uncertain = true)
                error is TypingUnverified || text == "typing_unverified" -> ExecutionIssue("typing_unverified", action, liveText(
                    "I typed it but couldn't confirm what the field shows.",
                    "Ik heb het getypt, maar kon niet controleren wat er in het veld staat.",
                ), uncertain = true)
                error is TypingInterrupted || text == "typing_interrupted" -> ExecutionIssue("typing_interrupted", action, liveText(
                    "Typing stopped. Check the last line before continuing.",
                    "Typen gestopt. Controleer de laatste regel voordat je doorgaat.",
                ), uncertain = true)
                text == "validation_timeout" -> rejected("timeout", action)
                error is UnknownLiveKey || text in setOf("unknown key", "unknown_key", "invalid_chord") ->
                    rejected("unknown_key", action)
                text.startsWith("no window matching ") || text.startsWith("no window with hwnd ") ||
                    text in setOf("missing_target", "target_missing", "window_not_found", "launch_failed") ->
                    rejected(if (text == "launch_failed") text else "missing_target", action)
                text.contains("foreground_changed") || text.startsWith("stale frame") ||
                    text.startsWith("stale planning frame") || text.startsWith("stale turn lease") ||
                    text == "stale_target" || text.contains("planning frame required") -> rejected("stale_target", action)
                error is TimeoutCancellationException || error is java.net.SocketTimeoutException ||
                    "timed out" in text || "timeout" in text -> ExecutionIssue("timeout", action, liveText(
                    "The app timed out. Check the last step before continuing.",
                    "De app reageerde te laat. Controleer de laatste stap voordat je doorgaat.",
                ), uncertain = true)
                else -> ExecutionIssue("helper_error", action, liveText(
                    "I couldn't confirm the last action. Check the screen before continuing.",
                    "Ik kon de laatste actie niet bevestigen. Controleer het scherm voordat je doorgaat.",
                ), uncertain = true)
            }
        }
    }
}
