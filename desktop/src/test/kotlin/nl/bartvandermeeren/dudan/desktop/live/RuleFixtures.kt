package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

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

internal fun OkHttpClient.Builder.withRuleResponses(
    changes: Map<String, JsonObject>,
    record: (String) -> Unit = {},
) = addInterceptor { chain ->
    val request = chain.request()
    val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
    val input = body["input"] as? JsonPrimitive ?: return@addInterceptor chain.proceed(request)
    val result = if (request.url.encodedPath.endsWith("/decisions")) {
        val words = input.content.substringAfterLast("Latest utterance: ")
        if (words !in changes) return@addInterceptor chain.proceed(request)
        val allowsRule = body["questions"]!!.jsonArray.single().jsonObject["choices"]!!.jsonArray.any {
            it.jsonObject.requiredText("value") == "Rule"
        }
        if (!allowsRule) return@addInterceptor chain.proceed(request)
        """{"answers":[{"name":"route","type":"choice","choice":"Rule"}]}"""
    } else {
        val words = Json.parseToJsonElement(input.content).jsonObject.requiredText("speech")
        record(words)
        val answer = JsonPrimitive(changes.getValue(words).toString())
        """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":$answer}]}]}"""
    }
    Response.Builder().request(request).code(200).message("OK")
        .protocol(Protocol.HTTP_1_1).body(result.toResponseBody()).build()
}
