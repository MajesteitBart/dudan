package nl.bartvandermeeren.dudan.desktop.live

/** How Dudan Live listens for voice commands. */
enum class LiveActivationMode(val id: String) {
    PushToTalk("push_to_talk"),
    AlwaysOn("always_on");

    companion object {
        fun fromId(id: String): LiveActivationMode = entries.firstOrNull { it.id == id } ?: PushToTalk
    }
}

/** Cursor motion speed for visible smooth movement before clicks and drags. */
enum class CursorSpeed(val id: String) {
    Slow("slow"),
    Normal("normal"),
    Fast("fast"),
    Instant("instant");

    companion object {
        fun fromId(id: String): CursorSpeed = entries.firstOrNull { it.id == id } ?: Fast
    }
}

/** Fast decision model backend used for utterance routing, risk checks, and staleness. */
enum class DecisionProvider(val id: String) {
    OpenAiDecisions("openai_decisions"),
    JevClef("jev_clef"),
    LocalOnly("local_only");

    companion object {
        fun fromId(id: String): DecisionProvider = entries.firstOrNull { it.id == id } ?: OpenAiDecisions
    }
}

/** Direct STT provider used for push-to-talk voice commands. */
enum class SttProvider(val id: String) {
    OpenAi("openai"),
    Mistral("mistral");

    companion object {
        fun fromId(id: String): SttProvider = entries.firstOrNull { it.id == id } ?: OpenAi
    }
}

/**
 * All Dudan Live preferences, Sign in with ChatGPT credentials, and DPAPI-protected API keys.
 * The live screen planner connects directly via Sign in with ChatGPT (Astra 6.3 Low, priority tier,
 * persistent WebSocket), while Decisions API and voice transcription use the OpenAI API key.
 */
data class LivePrefs(
    val enabled: Boolean = false,
    val activationMode: LiveActivationMode = LiveActivationMode.PushToTalk,
    val hotkey: String = DEFAULT_HOTKEY,
    val chatGpt: ChatGptAuth = ChatGptAuth(),
    val openAiApiKey: String = "",
    val geminiApiKey: String = "",
    val decisionProvider: DecisionProvider = DecisionProvider.OpenAiDecisions,
    val decisionEndpoint: String = "",
    val decisionApiKey: String = "",
    val sttProvider: SttProvider = SttProvider.OpenAi,
    val sttApiKey: String = "",
    val plannerModel: String = DEFAULT_PLANNER_MODEL,
    val plannerServiceTier: String = DEFAULT_PLANNER_TIER,
    val plannerBaseUrl: String = DEFAULT_OPENAI_BASE_URL,
    val decisionModel: String = DEFAULT_DECISION_MODEL,
    val cursorSpeed: CursorSpeed = CursorSpeed.Fast,
    val confirmIrreversible: Boolean = true,
    val overlayAccentHex: String = "#0285FF",
    val overlayBgHex: String = "#12151C",
    val overlayInkHex: String = "#F3F5F8",
    val rollingContextDir: String = "",
    val billing: LiveBilling = LiveBilling(),
    val geminiModel: String = "gemini-4-live",
) {
    val meteredPlanner: Boolean get() = LiveService.Planner in billing.grants
    val hasPlannerCredentials: Boolean
        get() = if (meteredPlanner) {
            openAiApiKey.isNotBlank() && billing.grants[LiveService.Planner]?.identity == LiveService.Planner.identity(this)
        } else {
            chatGpt.hasDirectTokenSharing && StreamingPlanner.isOfficialOpenAiOrigin(plannerBaseUrl)
        }
    val hasPlannerKey: Boolean get() = hasPlannerCredentials
    val effectiveSttKey: String get() = when (sttProvider) {
        SttProvider.OpenAi -> openAiApiKey
        SttProvider.Mistral -> sttApiKey
    }
    val effectiveDecisionKey: String get() = when (decisionProvider) {
        DecisionProvider.OpenAiDecisions -> openAiApiKey
        DecisionProvider.JevClef -> decisionApiKey
        DecisionProvider.LocalOnly -> ""
    }

    companion object {
        const val DEFAULT_HOTKEY = "rctrl"
        const val DEFAULT_PLANNER_MODEL = "gpt-6.3-astra"
        const val DEFAULT_PLANNER_TIER = "priority"
        const val DEFAULT_DECISION_MODEL = "gpt-6-luna"
        const val DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1"

        val HOTKEY_PRESETS = listOf(
            "rctrl" to "Right Ctrl",
            "f9" to "F9",
            "Ctrl+Shift+Space" to "Ctrl+Shift+Space",
            "pause" to "Pause",
            "ralt" to "Right Alt",
        )

        fun parseHexColor(hex: String, fallback: Int): Int {
            val clean = hex.trim().removePrefix("#")
            return clean.toIntOrNull(16)?.and(0xFFFFFF) ?: fallback
        }
    }
}

/** One streamed or locally matched action emitted for immediate execution. */
sealed interface LiveCommand {
    data class Click(
        val x: Int,
        val y: Int,
        val button: String = "left",
        val count: Int = 1,
        val label: String = "",
        val risky: Boolean = false,
    ) : LiveCommand

    data class Move(val x: Int, val y: Int) : LiveCommand

    data class Drag(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val button: String = "left",
    ) : LiveCommand

    data class Scroll(
        val dx: Int = 0,
        val dy: Int = 0,
        val x: Int? = null,
        val y: Int? = null,
    ) : LiveCommand

    data class TypeText(val text: String) : LiveCommand

    data class Press(val chord: String, val label: String = "", val risky: Boolean = false) : LiveCommand

    data class FocusWindow(val query: String) : LiveCommand

    data class InspectMonitor(val monitorIndex: Int) : LiveCommand

    data class AskUser(val question: String) : LiveCommand

    data class Wait(val ms: Long) : LiveCommand

    data class Highlight(val x: Int, val y: Int, val width: Int, val height: Int, val label: String = "") : LiveCommand

    data class Say(val text: String) : LiveCommand

    data class TaskTitle(val title: String) : LiveCommand

    data class Done(val summary: String) : LiveCommand

    data class AskAgent(val prompt: String, val attachScreen: Boolean = false) : LiveCommand

    /** Local meta-control commands that do not hit the screen. */
    data object Stop : LiveCommand
    data object PauseAlwaysOn : LiveCommand
    data class SetSpeed(val speed: CursorSpeed) : LiveCommand
    data class LearnMacro(val trigger: String, val commandLine: String) : LiveCommand
}

/** Six-clock timing breakdown for a single Dudan Live turn (never stores screenshots or raw audio). */
data class SixClockSample(
    val tsMs: Long = System.currentTimeMillis(),
    val utterance: String,
    val route: String,
    val sttMs: Long = 0,
    val captureMs: Long = 0,
    val decisionMs: Long = 0,
    val firstTokenMs: Long = 0,
    val firstActionMs: Long = 0,
    val totalMs: Long = 0,
    val commandsRun: Int = 0,
    val transport: String = "",
    val returnedTier: String? = null,
    val requestedTier: String? = null,
    val cancelledReason: String? = null,
) {
    fun summaryLine(): String = buildString {
        append(route)
        if (transport.isNotBlank()) append("/").append(transport)
        append(" · ")
        if (sttMs > 0) append("stt ${sttMs}ms · ")
        if (captureMs > 0) append("cap ${captureMs}ms · ")
        if (decisionMs > 0) append("gate ${decisionMs}ms · ")
        if (firstTokenMs > 0) append("ttft ${firstTokenMs}ms · ")
        if (firstActionMs > 0) append("act1 ${firstActionMs}ms · ")
        append("total ${totalMs}ms · $commandsRun cmds")
        if (!requestedTier.isNullOrBlank()) append(" / requested=$requestedTier")
        if (!returnedTier.isNullOrBlank()) append(" · tier=$returnedTier")
        if (!cancelledReason.isNullOrBlank()) append(" · stopped: $cancelledReason")
    }
}

enum class LivePhase {
    Off,
    Idle,
    Waiting,
    Listening,
    Transcribing,
    Thinking,
    Acting,
    Confirming,
    Error,
}

data class LiveUiState(
    val phase: LivePhase = LivePhase.Off,
    val helperRunning: Boolean = false,
    val alwaysOnPaused: Boolean = false,
    val statusText: String = "",
    val distilledTask: String = "",
    val lastTranscript: String = "",
    val lastTelemetry: SixClockSample? = null,
    val sessionUsage: LiveSessionUsageSnapshot = LiveSessionUsageSnapshot(),
    val recentLogs: List<String> = emptyList(),
)
