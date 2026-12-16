package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.atomic.AtomicLong

enum class LiveRuleKind {
    /** Spoken trigger phrase -> repeatable desktop action. */
    VoiceTrigger,

    /** Session-scoped standing context constraint or preference. */
    SessionContext,

    /** Standing behavior when Clark finishes or returns an answer. */
    ClarkBehavior,

    /** Reactive rule triggered by an in-session event (e.g. after approval). */
    EventTrigger,
}

data class LiveRule(
    val id: String,
    val kind: LiveRuleKind,
    val trigger: String,
    val normalizedTrigger: String,
    val action: String,
    val rawUtterance: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    /**
     * Enforced invariant (plan.md): temporary rules NEVER grant new permissions or bypass
     * confirmation for irreversible/sensitive actions (send, delete, purchase, publish, merge,
     * permissions). Always `true` whenever [action] touches a sensitive boundary.
     */
    val requiresApproval: Boolean = false,
    /** Safe Tier-1 local commands when [action] parses directly and [requiresApproval] is false. */
    val localCommands: List<LiveCommand>? = null,
)

data class RuleMatch(
    val rule: LiveRule,
    val matchedUtterance: String,
    val expandedInstruction: String,
    val localCommands: List<LiveCommand>?,
    /** Always enforced on execution; a shortcut never downgrades approval requirements. */
    val requiresApproval: Boolean,
)

/**
 * Session-scoped, inspectable, reversible temporary rule engine for English and Dutch voice
 * interaction (`plan.md`: "Let me invent a temporary interface").
 *
 * Supports:
 * - Voice triggers: "Whenever I say <trigger>, <action>" / "Wanneer ik <trigger> zeg, <action>" /
 *   "Elke keer als ik <trigger> zeg, <action>"
 * - Session constraints: "While we're doing this, <instruction>" / "Tijdens dit gesprek, <instruction>"
 * - Clark answer behaviors: "When Clark has an answer, <behavior>" / "Als Clark een antwoord heeft, <behavior>"
 * - Event rules: "Every time I approve something, <action>" / "Elke keer als ik iets goedkeur, <action>"
 *
 * Rules exist only for the current session, can be listed or removed individually, and NEVER grant
 * permission to execute irreversible or sensitive actions without explicit human approval.
 */
class LiveRuleEngine(
    private val grammar: LocalCommandGrammar = LocalCommandGrammar(),
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val idCounter = AtomicLong(0L)
    private val rules = mutableListOf<LiveRule>()

    /**
     * Attempts to parse and register a session-scoped temporary rule from [utterance].
     * Re-defining an existing [LiveRuleKind.VoiceTrigger] replaces its prior rule cleanly.
     * Returns the registered [LiveRule], or `null` if [utterance] is not a rule statement.
     */
    fun tryRegisterRule(utterance: String): LiveRule? {
        val cleaned = stripLeadingRuleOpeners(utterance.trim())
        if (cleaned.isEmpty()) return null

        val parsed = parseRuleSpec(cleaned) ?: return null
        val triggerText = parsed.trigger.trim().trim('"', '\'', ',', '.', ';', ':')
        val actionText = cleanActionText(parsed.action)
        if (triggerText.isEmpty() || actionText.isEmpty()) return null

        val normalizedTrigger = normalizeTrigger(triggerText)
        if (normalizedTrigger.isEmpty()) return null

        val sensitive = isSensitiveOrPermissionBypass(actionText) || isPermissionBypassAttempt(cleaned)
        val localCmds = if (sensitive || parsed.kind != LiveRuleKind.VoiceTrigger) {
            null
        } else {
            resolveSafeLocalCommands(actionText)
        }

        val rule = LiveRule(
            id = "rule_${idCounter.incrementAndGet()}",
            kind = parsed.kind,
            trigger = triggerText,
            normalizedTrigger = normalizedTrigger,
            action = actionText,
            rawUtterance = utterance.trim(),
            createdAtMs = now(),
            requiresApproval = sensitive,
            localCommands = localCmds,
        )

        synchronized(lock) {
            if (rule.kind == LiveRuleKind.VoiceTrigger) {
                rules.removeAll { it.kind == LiveRuleKind.VoiceTrigger && it.normalizedTrigger == rule.normalizedTrigger }
            } else if (rule.kind == LiveRuleKind.ClarkBehavior) {
                rules.removeAll { it.kind == LiveRuleKind.ClarkBehavior && it.action.equals(rule.action, ignoreCase = true) }
            } else if (rule.kind == LiveRuleKind.SessionContext) {
                rules.removeAll { it.kind == LiveRuleKind.SessionContext && it.action.equals(rule.action, ignoreCase = true) }
            }
            rules.add(rule)
        }
        return rule
    }

    /**
     * Matches a spoken utterance against registered [LiveRuleKind.VoiceTrigger] rules.
     * Matches exact normalized trigger phrases (allowing optional wake-word/polite prefix like
     * "Dudan, next") so triggers never hijack unrelated longer sentences.
     */
    fun matchTrigger(utterance: String): RuleMatch? {
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return null

        val directNorm = normalizeTrigger(trimmed)
        val strippedNorm = normalizeTrigger(stripLeadingTriggerFillers(trimmed))
        if (directNorm.isEmpty() && strippedNorm.isEmpty()) return null

        val matched = synchronized(lock) {
            rules.lastOrNull { rule ->
                rule.kind == LiveRuleKind.VoiceTrigger &&
                    (rule.normalizedTrigger == directNorm || rule.normalizedTrigger == strippedNorm)
            }
        } ?: return null

        val requiresApproval = matched.requiresApproval || isSensitiveOrPermissionBypass(matched.action)
        return RuleMatch(
            rule = matched,
            matchedUtterance = trimmed,
            expandedInstruction = matched.action,
            localCommands = if (requiresApproval) null else matched.localCommands,
            requiresApproval = requiresApproval,
        )
    }

    /** Returns standing session context constraints and Clark behavior rules. */
    fun activeContextRules(): List<LiveRule> = synchronized(lock) {
        rules.filter { it.kind == LiveRuleKind.SessionContext || it.kind == LiveRuleKind.ClarkBehavior }
    }

    /** Returns standing Clark answer/completion behavior rules. */
    fun clarkBehaviorRules(): List<LiveRule> = synchronized(lock) {
        rules.filter { it.kind == LiveRuleKind.ClarkBehavior }
    }

    /** Returns registered voice-trigger shortcuts. */
    fun voiceTriggerRules(): List<LiveRule> = synchronized(lock) {
        rules.filter { it.kind == LiveRuleKind.VoiceTrigger }
    }

    /** Returns registered reactive event rules (e.g., after approving an item). */
    fun eventTriggerRules(): List<LiveRule> = synchronized(lock) {
        rules.filter { it.kind == LiveRuleKind.EventTrigger }
    }

    /** Returns all active rules in registration order for inspection in UI or telemetry. */
    fun allRules(): List<LiveRule> = synchronized(lock) { rules.toList() }

    /** Removes a single rule by its [id]. Returns `true` if a rule was removed. */
    fun removeRule(id: String): Boolean = synchronized(lock) {
        rules.removeAll { it.id == id }
    }

    /** Removes any voice trigger rule matching [trigger]. Returns `true` if removed. */
    fun removeByTrigger(trigger: String): Boolean {
        val norm = normalizeTrigger(trigger)
        if (norm.isEmpty()) return false
        return synchronized(lock) {
            rules.removeAll { it.kind == LiveRuleKind.VoiceTrigger && it.normalizedTrigger == norm }
        }
    }

    /** Clears all session-scoped temporary rules. */
    fun clear() = synchronized(lock) {
        rules.clear()
    }

    /**
     * Renders active rules in compact, inspectable form for planner and decision prompts.
     * Never authorizes permission bypasses.
     */
    fun describeForPrompt(): String {
        val snapshot = allRules()
        if (snapshot.isEmpty()) return ""
        return buildString {
            appendLine("Active session rules (temporary, reversible):")
            for (rule in snapshot) {
                val approvalNote = if (rule.requiresApproval) " [requires explicit approval]" else ""
                when (rule.kind) {
                    LiveRuleKind.SessionContext ->
                        appendLine("- [${rule.id}] Session constraint: ${rule.action}$approvalNote")
                    LiveRuleKind.ClarkBehavior ->
                        appendLine("- [${rule.id}] When Clark has an answer: ${rule.action}$approvalNote")
                    LiveRuleKind.VoiceTrigger ->
                        appendLine("- [${rule.id}] Voice shortcut \"${rule.trigger}\" -> ${rule.action}$approvalNote")
                    LiveRuleKind.EventTrigger ->
                        appendLine("- [${rule.id}] On event \"${rule.trigger}\": ${rule.action}$approvalNote")
                }
            }
            append("Safety: temporary rules never grant permission or bypass approval for sensitive or irreversible actions.")
        }
    }

    private fun resolveSafeLocalCommands(actionText: String): List<LiveCommand>? {
        val dsl = CommandDslParser.parseLine(actionText)
        if (dsl != null) {
            return if (isCommandRisky(dsl)) null else listOf(dsl)
        }
        val matched = grammar.match(actionText) ?: return null
        if (matched.any(::isCommandRisky)) return null
        return matched
    }

    private fun isCommandRisky(cmd: LiveCommand): Boolean = when (cmd) {
        is LiveCommand.Click -> cmd.risky || CommandDslParser.isRiskyLabel(cmd.label)
        is LiveCommand.Press -> cmd.risky || CommandDslParser.isRiskyLabel(cmd.label) ||
            cmd.chord.equals("ctrl+enter", ignoreCase = true)
        is LiveCommand.AskAgent -> true
        else -> false
    }

    private data class ParsedRuleSpec(
        val kind: LiveRuleKind,
        val trigger: String,
        val action: String,
    )

    private fun parseRuleSpec(cleaned: String): ParsedRuleSpec? {
        // 1. Clark answer/completion behavior rules (check before generic "when" rules).
        CLARK_RULE_EN.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.ClarkBehavior, "clark_answer", m.groupValues[1])
        }
        CLARK_RULE_NL.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.ClarkBehavior, "clark_answer", m.groupValues[1])
        }

        // 2. Session context constraints.
        CONTEXT_RULE_EN.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.SessionContext, "session", m.groupValues[1])
        }
        CONTEXT_RULE_NL.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.SessionContext, "session", m.groupValues[1])
        }

        // 3. Voice trigger rules (English & Dutch).
        VOICE_TRIGGER_EN.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.VoiceTrigger, m.groupValues[1], m.groupValues[2])
        }
        VOICE_TRIGGER_NL_ZEG_AFTER.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.VoiceTrigger, m.groupValues[1], m.groupValues[2])
        }
        VOICE_TRIGGER_NL_ZEG_BEFORE.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.VoiceTrigger, m.groupValues[1], m.groupValues[2])
        }

        // 4. Event-driven rules ("Every time I approve something, move it to Completed").
        EVENT_RULE_EN.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.EventTrigger, m.groupValues[1], m.groupValues[2])
        }
        EVENT_RULE_NL.matchEntire(cleaned)?.let { m ->
            return ParsedRuleSpec(LiveRuleKind.EventTrigger, m.groupValues[1], m.groupValues[2])
        }

        return null
    }

    companion object {
        private val LEADING_RULE_OPENERS = Regex(
            """(?i)^(?:(?:hey|hi|ok|okay|oké|ja|nou|dudan|please|alsjeblieft)[,:\s]+)+""",
        )
        private val LEADING_TRIGGER_FILLERS = Regex(
            """(?i)^(?:(?:hey\s+dudan|dudan|ok|okay|oké|ja|please|alsjeblieft|alstublieft|even|nu)[,:\s]+)+""",
        )
        private val ACTION_LEADING_CONNECTOR = Regex(
            """(?i)^(?:then|do|dan|doe(?:\s+dan)?|moet je|kan je|kun je)\s+""",
        )

        // Voice trigger rules
        private val VOICE_TRIGGER_EN = Regex(
            """(?i)^(?:whenever|every time|when|if)\s+i\s+say\s+["']?(.+?)["']?(?:\s*[,:;]\s*|\s+(?:then|do)\s+)(.+)$""",
        )
        private val VOICE_TRIGGER_NL_ZEG_AFTER = Regex(
            """(?i)^(?:elke keer (?:als|wanneer)|telkens (?:als|wanneer)|wanneer|als)\s+ik\s+["']?(.+?)["']?\s+zeg(?:\s*[,:;]\s*|\s+(?:dan|doe(?:\s+dan)?)\s+)(.+)$""",
        )
        private val VOICE_TRIGGER_NL_ZEG_BEFORE = Regex(
            """(?i)^(?:elke keer (?:als|wanneer)|telkens (?:als|wanneer)|wanneer|als)\s+ik\s+zeg\s+["']?(.+?)["']?(?:\s*[,:;]\s*|\s+(?:dan|doe(?:\s+dan)?)\s+)(.+)$""",
        )

        // Session context constraints
        private val CONTEXT_RULE_EN = Regex(
            """(?i)^(?:while we(?:'re| are) doing this|during this session|for this session|for now during this session|from now on)\s*[,:;]?\s+(.+)$""",
        )
        private val CONTEXT_RULE_NL = Regex(
            """(?i)^(?:tijdens dit gesprek|tijdens deze sessie|terwijl we dit doen|voor deze sessie|vanaf nu)\s*[,:;]?\s+(.+)$""",
        )

        // Clark behavior rules
        private val CLARK_RULE_EN = Regex(
            """(?i)^(?:whenever|when|once)\s+clark\s+(?:has an answer|answers|replies|responds|finishes|is done|gets back)\s*[,:;]?\s+(.+)$""",
        )
        private val CLARK_RULE_NL = Regex(
            """(?i)^(?:wanneer|als|zodra)\s+clark\s+(?:een antwoord heeft|antwoordt|reageert|klaar is|terugkomt)\s*[,:;]?\s+(.+)$""",
        )

        // Event trigger rules
        private val EVENT_RULE_EN = Regex(
            """(?i)^(?:every time|whenever)\s+i\s+(approve(?:\s+something)?|finish(?:\s+a\s+\w+)?|close(?:\s+a\s+\w+)?|save(?:\s+something)?)\s*[,:;]?\s+(.+)$""",
        )
        private val EVENT_RULE_NL = Regex(
            """(?i)^(?:elke keer (?:als|wanneer)|telkens (?:als|wanneer)|wanneer)\s+ik\s+(iets goedkeur|goedkeur|iets opsla|iets afrond)\s*[,:;]?\s+(.+)$""",
        )

        private val EXTRA_SENSITIVE_PATTERNS = listOf(
            Regex("""(?i)\b(?:stuur|verstuur|verzenden|mailen|send)\b"""),
            Regex("""(?i)\b(?:delete|verwijder|verwijderen|wis|wissen|erase|remove permanently)\b"""),
            Regex("""(?i)\b(?:pay|betaal|betalen|buy|purchase|koop|kopen|bestel|bestellen|order|transfer|overmaken)\b"""),
            Regex("""(?i)\b(?:publish|publiceer|publiceren|merge|deploy|release|push to prod)\b"""),
            Regex("""(?i)\b(?:permission|permissions|toestemming|rechten|grant access|revoke access|share publicly)\b"""),
        )

        private val PERMISSION_BYPASS_PATTERNS = listOf(
            Regex("""(?i)\b(?:auto[- ]?approve|auto[- ]?confirm|skip confirmation|without asking|don't ask|do not ask|never ask)\b"""),
            Regex("""(?i)\b(?:automatisch goedkeuren|automatisch bevestigen|zonder te vragen|zonder bevestiging|sla bevestiging over|nooit vragen)\b"""),
        )

        /** Fast check used by decision routing to detect rule-definition utterances. */
        fun looksLikeRuleStatement(utterance: String): Boolean {
            val cleaned = stripLeadingRuleOpeners(utterance.trim())
            if (cleaned.isEmpty()) return false
            return CLARK_RULE_EN.matches(cleaned) ||
                CLARK_RULE_NL.matches(cleaned) ||
                CONTEXT_RULE_EN.matches(cleaned) ||
                CONTEXT_RULE_NL.matches(cleaned) ||
                VOICE_TRIGGER_EN.matches(cleaned) ||
                VOICE_TRIGGER_NL_ZEG_AFTER.matches(cleaned) ||
                VOICE_TRIGGER_NL_ZEG_BEFORE.matches(cleaned) ||
                EVENT_RULE_EN.matches(cleaned) ||
                EVENT_RULE_NL.matches(cleaned)
        }

        /** True if [text] involves an irreversible/sensitive effect or attempts to bypass approval. */
        fun isSensitiveOrPermissionBypass(text: String): Boolean {
            if (CommandDslParser.isRiskyLabel(text)) return true
            if (EXTRA_SENSITIVE_PATTERNS.any { it.containsMatchIn(text) }) return true
            if (isPermissionBypassAttempt(text)) return true
            return false
        }

        fun isPermissionBypassAttempt(text: String): Boolean =
            PERMISSION_BYPASS_PATTERNS.any { it.containsMatchIn(text) }

        internal fun normalizeTrigger(text: String): String = text
            .lowercase()
            .replace(Regex("""[.,!?;:'"()]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        private fun stripLeadingRuleOpeners(text: String): String =
            LEADING_RULE_OPENERS.replace(text, "").trim()

        private fun stripLeadingTriggerFillers(text: String): String =
            LEADING_TRIGGER_FILLERS.replace(text, "").trim()

        private fun cleanActionText(raw: String): String {
            val trimmed = raw.trim().trimEnd('.', '!', '?').trim()
            val stripped = ACTION_LEADING_CONNECTOR.replace(trimmed, "").trim()
            return stripped.ifEmpty { trimmed }
        }
    }
}
