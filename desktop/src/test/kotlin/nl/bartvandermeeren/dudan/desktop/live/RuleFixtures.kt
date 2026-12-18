package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ruleJson(
    kind: String,
    action: String,
    trigger: String = "",
    id: String = "",
    condition: String = "",
    sensitive: Boolean = false,
    preview: Boolean = false,
    sensitivity: String = "Normal",
) = buildJsonObject {
    put("op", "set")
    put("id", id)
    put("kind", kind)
    put("trigger", trigger)
    put("condition", condition)
    put("action", action)
    put("sensitive", sensitive)
    put("preview", preview)
    put("sensitivity", sensitivity)
}

internal fun opJson(op: String, id: String = "") = buildJsonObject {
    put("op", op)
    put("id", id)
}

internal fun fakeRuleEngine(responses: Map<String, JsonObject>) =
    LiveRuleEngine { text, _, _, _ -> responses.getValue(text) }

internal val fakeRuleDecision = DecisionOutput(
    true, LiveRoute.ScreenAction, ActionRisk.Safe, intent = ConversationIntent.Rule,
)

internal val ruleExamples = mapOf(
    "Whenever I say next, scroll down" to ruleJson("voice", "scroll down", "next"),
    "Whenever I say ship it, send email" to ruleJson("voice", "send email", "ship it", sensitive = true),
    "Whenever I say next, switch to the next tab" to ruleJson("voice", "switch to the next tab", "next"),
    "Whenever I say next," to opJson("lead"),
    "Whenever I say next, Switch to the next tab." to ruleJson("voice", "Switch to the next tab", "next"),
    "Wanneer ik archief zeg." to opJson("lead"),
    "Wanneer ik archief zeg. Druk op e." to ruleJson("voice", "Druk op e", "archief"),
    "Whenever I say stale," to opJson("lead"),
    "Whenever I say archive," to opJson("lead"),
    "Whenever I say archive, press e." to ruleJson("voice", "press e", "archive"),
)
