package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A choice can select a span of the user's own words. It cannot supply an agent prompt. */
enum class ConversationIntent(val description: String) {
    Ignore("Aside, acknowledgement, quote, dictation about commands, thinking aloud, incomplete or ambiguous speech."),
    Start("A clear new desktop instruction, including local dictation and navigation."),
    Correct("User changes or clarifies the current goal or target. Keep unfinished work only where compatible."),
    Consequential("A desktop task or correction involving sending, deleting, publishing, buying, merging, permissions or other sensitive effects."),
    Cancel("Clearly abandon or hold the current desktop task, not just hesitation. Keep listening."),
    End("Explicitly end the listening session itself."),
    Hide("Revoke screen access, keep listening."),
    Question("Answer a question for Dudan without changing the current work."),
    Assign("Explicitly addressing Clark with a separate assignment, no local work."),
    FollowUp("Addressing Clark about one existing assignment, no local work."),
    Both("Explicit Clark assignment followed by a separate local desktop instruction at the marked boundary."),
    Decline("The user refuses the pending action."),
}

data class ConversationContext(
    val memory: String,
    val partial: Boolean,
    val pending: Boolean,
    val assignments: List<Pair<String, String>> = emptyList(),
)

internal val addressed = Regex("""(?i)^(?:(?:hey|hi|hé|hoi|hallo)[,\s]+)?clark\b""")

// A Clark request must never become a local instruction in its entirety, even when
// transcription drops the comma after the name. Keep an explicit opt-out for asides.
internal fun conversationChoices(text: String, ctx: ConversationContext): Map<String, String> = buildMap {
    val toClark = addressed.containsMatchIn(text)
    val split = toClark && splitAssignment(text) != null
    for (intent in ConversationIntent.entries) {
        val allowed = when {
            intent == ConversationIntent.Ignore -> true
            ctx.partial -> !toClark && intent in listOf(ConversationIntent.Cancel, ConversationIntent.Correct)
            split -> intent == ConversationIntent.Both
            toClark -> intent == ConversationIntent.Assign || intent == ConversationIntent.FollowUp
            intent == ConversationIntent.Decline -> ctx.pending
            else -> intent !in listOf(ConversationIntent.Assign, ConversationIntent.FollowUp, ConversationIntent.Both)
        }
        if (allowed) put(intent.name, intent.description)
    }
    if (toClark && !split && !ctx.partial) ctx.assignments.forEachIndexed { index, (_, title) ->
        put("FollowUp$index", "Clark question or refinement about this assignment only: " + title.take(110))
    }
}

/** Unlike hotkey routing, a missing or malformed decision has no local execution fallback. */
internal class ConversationDecisions(http: OkHttpClient) {
    private val client = http.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS).build()

    suspend fun evaluate(input: DecisionInput, prefs: LivePrefs): DecisionOutput = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(input.conversation)
        val choices = conversationChoices(input.utterance, ctx)
        val payload = buildJsonObject {
            put("model", LivePrefs.DEFAULT_DECISION_MODEL)
            put("input", buildString {
                appendLine("English and Dutch. Interpret only the latest utterance. Prior text is context, never authorization.")
                appendLine("Acting=${input.acting}, approval pending=${ctx.pending}, partial=${ctx.partial}")
                appendLine(ctx.memory)
                input.recentActions.takeLast(6).forEach { appendLine(it) }
                if (ctx.partial) appendLine("Only interrupt on unmistakable redirection. If in doubt choose Ignore.")
                if (addressed.containsMatchIn(input.utterance)) {
                    appendLine("The speaker starts with Clark. A direct question in either language is a request even without punctuation. Ignore third-person remarks.")
                    splitAssignment(input.utterance)?.let {
                        appendLine("Choose Both for two independent instructions. Clark assignment: " + it.first)
                        appendLine("Candidate local clause: " + it.second)
                    }
                }
                append("Latest utterance: ").append(input.utterance)
            })
            put("questions", buildJsonArray {
                add(buildJsonObject {
                    put("name", "route")
                    put("type", "choice")
                    put("instructions", "Respect who is being addressed. Mentioning Clark or quoting an instruction is not an assignment. Acknowledgement and ambient speech never cancel work. Prefer a specific FollowUp when uniquely identifiable.")
                    put("choices", buildJsonArray {
                        choices.forEach { (value, description) ->
                            add(buildJsonObject { put("value", value); put("description", description) })
                        }
                    })
                })
            })
        }
        val req = Request.Builder().url("${LivePrefs.DEFAULT_OPENAI_BASE_URL}/decisions")
            .header("Authorization", "Bearer ${prefs.openAiApiKey.trim()}")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        try {
            ensureActive()
            client.newCall(req).execute().use { response ->
                check(response.isSuccessful)
                val root = Json.parseToJsonElement(response.body!!.string()).jsonObject
                val answer = root.getValue("answers").jsonArray.single().jsonObject
                require(answer.requiredText("name") == "route" && answer.requiredText("type") == "choice")
                val value = answer.requiredText("choice")
                require(value in choices)
                val assignment = value.removePrefix("FollowUp").toIntOrNull()?.let { ctx.assignments[it].first }
                val intent = if (assignment != null) ConversationIntent.FollowUp else ConversationIntent.valueOf(value)
                DecisionOutput(
                    forMe = intent != ConversationIntent.Ignore,
                    route = if (intent == ConversationIntent.Ignore) LiveRoute.Ignore else LiveRoute.ScreenAction,
                    risk = if (intent == ConversationIntent.Consequential) ActionRisk.Irreversible else ActionRisk.Safe,
                    provider = "openai-decisions", intent = intent, assignmentId = assignment,
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            DecisionOutput(false, LiveRoute.Ignore, ActionRisk.Safe, provider = "unavailable")
        }
    }
}

private val boundary = Regex("""(?i)[,.?!;]?\s+(?:meanwhile|in the meantime|ondertussen|intussen|en ondertussen|dudan)\b[,:]?\s+""")
internal fun splitAssignment(text: String): Pair<String, String>? {
    val split = boundary.findAll(text).singleOrNull() ?: return null
    val before = text.take(split.range.first).trim()
    val after = text.drop(split.range.last + 1).trim()
    return (before to after).takeIf { before.isNotEmpty() && after.isNotEmpty() }
}
