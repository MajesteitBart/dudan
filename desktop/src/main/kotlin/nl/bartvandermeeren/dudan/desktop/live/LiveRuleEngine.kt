package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.desktop.liveText

enum class LiveRuleKind(internal val wire: String) {
    VoiceTrigger("voice"), SessionContext("filter"), ClarkBehavior("reply"), EventTrigger("approved"), Snap("snap"),
}

data class LiveRule(
    val id: String,
    val kind: LiveRuleKind,
    val trigger: String,
    val normalizedTrigger: String,
    val action: String,
    val rawUtterance: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val requiresApproval: Boolean = false,
    val condition: String = "",
    val sensitivity: SnapSensitivity = SnapSensitivity.Normal,
    val preview: Boolean = false,
) {
    internal fun label() = when (kind) {
        LiveRuleKind.VoiceTrigger -> liveText("When I say “$trigger”", "Wanneer ik “$trigger” zeg")
        LiveRuleKind.SessionContext -> liveText("Session filter", "Sessiefilter")
        LiveRuleKind.ClarkBehavior -> liveText("When Clark replies", "Als Clark antwoordt")
        LiveRuleKind.EventTrigger -> liveText("After I approve", "Na mijn bevestiging")
        LiveRuleKind.Snap -> when (sensitivity) {
            SnapSensitivity.Soft -> liveText("Soft finger snap", "Zachte vingerknip")
            SnapSensitivity.Normal -> liveText("Finger snap", "Vingerknip")
            SnapSensitivity.Loud -> liveText("Loud finger snap", "Harde vingerknip")
        }
    }

    internal fun summary() = listOf(label(), condition, action).filter { it.isNotBlank() }.joinToString(" → ")

    internal fun instruction(): String = buildString {
        if (kind == LiveRuleKind.EventTrigger) append("Only on the just-approved item, if uniquely identifiable. ")
        if (kind == LiveRuleKind.ClarkBehavior) append("Clark just replied. ")
        if (condition.isNotEmpty()) append("Only if you can verify this condition: «$condition». Otherwise do nothing. ")
        append(action)
    }

    /** A rule can request an action, never an approval, send countdown or handoff. */
    internal fun decision() = DecisionOutput(
        forMe = true,
        route = LiveRoute.ScreenAction,
        risk = if (requiresApproval) ActionRisk.Irreversible else ActionRisk.Safe,
        provider = "rule_engine",
        intent = if (requiresApproval) ConversationIntent.Consequential else ConversationIntent.Replace,
    )
}

internal sealed interface RuleResult {
    data object Lead : RuleResult
    data object Stale : RuleResult
    data class Feedback(val text: String, val rejectedByModel: Boolean = false) : RuleResult
}

/** Session-owned. Model output may select text and rule IDs, never executable commands. */
internal class LiveRuleEngine(private val model: SessionRuleModel? = null) {
    private var nextId = 0L
    private var revision = 0L
    private var recentId: String? = null
    var invocation: LiveRule? = null
        private set
    @Volatile private var rules = emptyList<LiveRule>()

    fun invoked(rule: LiveRule?) {
        invocation = rule
        if (rule != null) recentId = rule.id
    }

    fun allRules() = rules
    fun voiceTriggerRules() = rules.filter { it.kind == LiveRuleKind.VoiceTrigger }
    fun activeContextRules() = rules.filter { it.kind == LiveRuleKind.SessionContext }
    fun event(kind: LiveRuleKind) = rules.singleOrNull { it.kind == kind }

    /** Steering can reserve a stable trigger for its final without delaying unrelated redirects. */
    fun matchesStableTrigger(clause: String?): Boolean = !clause.isNullOrBlank() && matchTrigger(clause) != null

    fun matchTrigger(utterance: String): LiveRule? {
        val snapshot = rules
        if (snapshot.none { it.kind == LiveRuleKind.VoiceTrigger }) return null
        val phrase = normalized(utterance)
        val addressed = phrase.removePrefix("dudan ")
        var fallback: LiveRule? = null
        for (rule in snapshot) {
            if (rule.kind != LiveRuleKind.VoiceTrigger) continue
            if (rule.normalizedTrigger == phrase) return rule
            if (rule.normalizedTrigger == addressed) fallback = rule
        }
        return fallback
    }

    fun removeRule(id: String): Boolean {
        if (rules.none { it.id == id }) return false
        rules = rules.filterNot { it.id == id }
        if (recentId == id) recentId = null
        revision++
        return true
    }

    fun clear() {
        rules = emptyList()
        recentId = null
        revision++
    }

    suspend fun edit(text: String, prefs: LivePrefs, current: () -> Boolean = { true }): RuleResult {
        val before = revision
        val edit = checkNotNull(model).parse(text, rules, recentId, prefs)
        currentCoroutineContext().ensureActive()
        if (!current() || before != revision) return RuleResult.Stale
        val rejected = RuleResult.Feedback(liveText(
            "No rules changed. Say which rule and what it should do.",
            "Geen regels gewijzigd. Zeg welke regel je bedoelt en wat die moet doen.",
        ))
        return when (edit.requiredText("op")) {
            "reject" -> rejected.copy(rejectedByModel = true)
            "lead" -> RuleResult.Lead
            "list" -> RuleResult.Feedback(if (rules.isEmpty()) liveText("No active rules.", "Geen actieve regels.")
                else rules.mapIndexed { i, rule -> "${i + 1}. ${rule.summary()}" }.joinToString("\n"))
            "remove" -> {
                val rule = rules.singleOrNull { it.id == edit.requiredText("id") } ?: return rejected
                removeRule(rule.id)
                RuleResult.Feedback(liveText("Removed", "Verwijderd") + " · " + rule.summary())
            }
            "clear" -> {
                clear()
                RuleResult.Feedback(liveText("All rules removed.", "Alle regels verwijderd."))
            }
            "set" -> {
                val rule = validated(text, edit) ?: return rejected
                val index = rules.indexOfFirst { it.id == rule.id }
                rules = if (index < 0) rules + rule else rules.toMutableList().apply { set(index, rule) }
                recentId = rule.id
                revision++
                RuleResult.Feedback(liveText("Rule active", "Regel actief") + " · " + rule.summary())
            }
            else -> rejected
        }
    }

    private fun validated(text: String, edit: JsonObject): LiveRule? {
        fun field(key: String) = edit[key]?.jsonPrimitive?.takeIf { it.isString }?.content?.trim().orEmpty()
        val kind = LiveRuleKind.entries.singleOrNull { it.wire == field("kind") } ?: return null
        val id = field("id")
        val previous = rules.singleOrNull { it.id == id }
        if (id.isNotBlank() && previous == null) return null
        val trigger = field("trigger")
        val key = normalized(trigger)
        val condition = field("condition")
        val action = field("action")
        // Missing or malformed scope must never turn a conditional instruction into an unconditional one.
        if (edit["condition"]?.jsonPrimitive?.isString != true) return null
        val sensitive = edit["sensitive"]?.jsonPrimitive?.booleanOrNull ?: return null
        val preview = edit["preview"]?.jsonPrimitive?.booleanOrNull ?: false
        if (preview && (kind != LiveRuleKind.ClarkBehavior || condition.isNotEmpty() || sensitive)) return null
        if (kind == LiveRuleKind.SessionContext && (condition.isNotEmpty() || action.length > 160 || sensitive)) return null
        if (kind == LiveRuleKind.VoiceTrigger) {
            if (key.isEmpty() || trigger.length > 80 || trigger != previous?.trigger && !text.contains(trigger, true)) return null
        } else if (trigger.isNotEmpty()) return null
        if (action.isBlank() || action.length > 400 || condition.length > 160) return null
        if (action != previous?.action && !text.contains(action, true)) return null
        if (condition != previous?.condition && !text.contains(condition, true)) return null
        // At most one binding per phrase or event. Never dispatch competing desktop goals for one event.
        val existing = rules.singleOrNull { rule ->
            rule.kind == kind && when (kind) {
                LiveRuleKind.VoiceTrigger -> rule.normalizedTrigger == key
                LiveRuleKind.SessionContext -> rule.action.equals(action, true)
                else -> true
            }
        }
        if (existing != null && previous != null && existing != previous) return null
        val replacing = previous ?: existing
        if (replacing == null && rules.size >= 12) return null
        val sensitivity = SnapSensitivity.entries.firstOrNull { it.name == field("sensitivity") } ?: SnapSensitivity.Normal
        return LiveRule(
            id = replacing?.id ?: "rule_${++nextId}", kind = kind, trigger = trigger, normalizedTrigger = key,
            action = action, rawUtterance = text, condition = condition, sensitivity = sensitivity, preview = preview,
            requiresApproval = sensitive || isConsequentialUtterance(action) ||
                (replacing?.requiresApproval == true && action == replacing.action),
        )
    }

    private fun normalized(text: String) = text.lowercase().trim()
        .trimEnd('.', ',', '!', '?').replace(",", " ").split(' ').filter(String::isNotBlank).joinToString(" ")
}
