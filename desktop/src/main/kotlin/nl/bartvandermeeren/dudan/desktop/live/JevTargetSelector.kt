package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A fresh, short request. A goal that already carries a correction and earlier steps is never one click. */
internal fun mayBeOneClick(goal: String, intent: ConversationIntent?): Boolean =
    goal.length <= 160 && "\nCorrection: " !in goal &&
        (intent == null || intent == ConversationIntent.Start || intent == ConversationIntent.Replace)

/** [oneClick] is the chance that a single click finishes the request. */
data class JevPick(val controlId: Int, val confidence: Double, val oneClick: Double, val latencyMs: Long)

/**
 * TypeSafe Jev picks the control a request means when its name is not on screen, from every control in the window.
 * It only sees the request, the window title and the names, types and places of the controls.
 */
class JevTargetSelector(
    http: OkHttpClient,
    private val endpoint: HttpUrl = "https://api.typesafe.ai/v1/systemone".toHttpUrl(),
) {
    // The key only ever goes to TypeSafe. A slow answer is worth less than letting the planner start.
    private val client = http.newBuilder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .callTimeout(700, TimeUnit.MILLISECONDS).build()

    /** Null when nothing fits, several fit equally well, Jev is not sure or there is no answer in time. */
    suspend fun select(request: String, list: UiElementListResult, controls: List<HelperUiElement>, apiKey: String): JevPick? {
        val shown = controls.filter { it.name.isNotBlank() }.take(MAX_CONTROLS)
        if (shown.isEmpty()) return null
        val payload = buildJsonObject {
            put("model", MODEL)
            putJsonObject("state") {
                put("request", request.trim().take(300))
                put("window", list.activeWindow.take(120))
            }
            putJsonObject("questions") {
                putJsonObject("target") {
                    put("type", "choice")
                    put("instructions", TARGET)
                    putJsonObject("criteria") {
                        shown.forEachIndexed { i, el ->
                            val x = el.rect.x - list.windowRect.x
                            val y = el.rect.y - list.windowRect.y
                            put("c${i + 1}", "[${el.controlType}] ${el.name.take(80)} @$x,$y ${el.rect.width}x${el.rect.height}")
                        }
                        put(NONE, "No listed control does what the user asks.")
                    }
                }
                putJsonObject("single") {
                    put("type", "noul")
                    put("instructions", SINGLE)
                }
                putJsonObject("which") {
                    put("type", "noul")
                    put("instructions", WHICH)
                }
            }
        }
        val call = Request.Builder().url(endpoint).header("Authorization", "Bearer ${apiKey.trim()}")
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        val started = System.nanoTime()
        return withContext(Dispatchers.IO) {
            try {
                client.decisionResponse("decision.target.jev", call, payload) { raw ->
                    val answers = Json.parseToJsonElement(raw).jsonObject.getValue("answers").jsonObject
                    val target = answers.getValue("target").jsonObject
                    val choice = target.getValue("choice").jsonPrimitive.content
                    val sure = target.getValue("probabilities").jsonObject.getValue(choice).jsonPrimitive.double
                    val single = answers.getValue("single").jsonObject.getValue("noul").jsonPrimitive.double
                    val which = answers.getValue("which").jsonObject.getValue("noul").jsonPrimitive.double
                    LiveTrace.current()?.event("target.jev", "choice" to choice, "confidence" to sure, "oneClick" to single, "which" to which)
                    val control = if (choice == NONE || sure < MIN_CONFIDENCE) null else shown[choice.removePrefix("c").toInt() - 1]
                    if (control == null || which < MIN_WHICH && controls.any { it.repeats(control) }) null
                    else JevPick(control.id, sure, single, (System.nanoTime() - started) / 1_000_000)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
    }

    /** The same name somewhere else, such as a button in every row. */
    private fun HelperUiElement.repeats(other: HelperUiElement) = id != other.id && name.equals(other.name, ignoreCase = true) &&
        rect.center !in other.rect && other.rect.center !in rect

    companion object {
        const val MODEL = "jev-1.16.0"
        const val MIN_CONFIDENCE = 0.72

        /** Of 56 requests that need more than a click, none passed both limits. Where Jev did pick a control, they scored 0.16 at most. */
        const val MIN_ONE_CLICK = 0.25
        /** Without this Jev takes the first of six equal buttons. "Edit an order" scores 0.04 at most, "edit the third order" at least 0.69. */
        const val MIN_WHICH = 0.5
        private const val MAX_CONTROLS = 250 // The service accepts 255 options.
        private const val NONE = "none"
        private const val TARGET = "Which single control should be clicked now to do what `request` asks? Judge by meaning, in Dutch or " +
            "English, not only by matching words. Each option shows its type, its name and its place as @x,y widthxheight, so " +
            "controls in one row have about the same y. Choose none when no listed control does this."
        private const val SINGLE = "Is `request` finished after one click on one control in this window? No when it also needs typing, " +
            "dragging, drawing, scrolling, reading, several steps or another app."
        private const val WHICH = "Several controls can have the same name, such as the same button in every row of a table. Does `request` " +
            "itself say which one it means, by a name, number, place or property? No when it would fit each of them equally well."
    }
}
