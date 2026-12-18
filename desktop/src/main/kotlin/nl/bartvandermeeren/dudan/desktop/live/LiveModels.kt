package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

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

/** Provider preference for the continuous conversation, independent of push-to-talk. */
enum class ConversationProvider(val id: String) {
    Automatic("automatic"),
    OpenRouter("openrouter"),
    OpenAi("openai");

    companion object {
        fun fromId(id: String): ConversationProvider = entries.firstOrNull { it.id == id } ?: Automatic
    }
}

/** Fast decision model backend for standalone commands. */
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
 * Compact UI Automation control metadata supplied to the planner so it can target controls by ID
 * via `click_el <id>` with exact pixel coordinates.
 */
@Serializable
data class UiElementSummary(
    val id: Int,
    val name: String,
    val controlType: String,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val centerX: Int = x + w / 2,
    val centerY: Int = y + h / 2,
    val focused: Boolean = false,
)

/**
 * All Dudan Live preferences, Sign in with ChatGPT credentials, and DPAPI-protected API keys.
 * Default live screen planner: Terra (`gpt-6.1-terra`) with Fast (`service_tier: "priority"`)
 * over a persistent WebSocket (`wss://api.openai.com/v1/responses`), while Astra 6.3
 * (`gpt-6.3-astra`) remains supported when selected. Decisions API and voice transcription use
 * the OpenAI API key unless separate keys are set for conversation decisions.
 */
data class LivePrefs(
    val enabled: Boolean = false,
    val activationMode: LiveActivationMode = LiveActivationMode.PushToTalk,
    val hotkey: String = DEFAULT_HOTKEY,
    val chatGpt: ChatGptAuth = ChatGptAuth(),
    val openAiApiKey: String = "",
    /** Legacy field retained with empty default for backward-compatible settings.json loading. */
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
    val plannerReasoningEffort: String = DEFAULT_PLANNER_REASONING_EFFORT,
    val microphoneDevice: String = "",
    val shareScreenOnStart: Boolean = true,
    val fastFirst: Boolean = true,
    val localSpeechCues: Boolean = true,
    val typeSafeApiKey: String = "",
    val openRouterApiKey: String = "",
    val conversationProvider: ConversationProvider = ConversationProvider.Automatic,
) {
    /** Preserve the chosen exception model. Never opt a Terra user into Astra charges. */
    internal fun forLiveStep(stalled: Boolean): LivePrefs =
        if (fastFirst && !stalled && plannerModel.trim().equals("gpt-6.3-astra", true) &&
            StreamingPlanner.isOfficialOpenAiOrigin(plannerBaseUrl)
        ) copy(plannerModel = DEFAULT_PLANNER_MODEL, plannerReasoningEffort = "none") else this

    val hasPlannerCredentials: Boolean
        get() = (chatGpt.hasDirectTokenSharing && StreamingPlanner.isOfficialOpenAiOrigin(plannerBaseUrl)) ||
            openAiApiKey.isNotBlank()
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
        const val DEFAULT_PLANNER_MODEL = "gpt-6.1-terra"
        const val DEFAULT_PLANNER_TIER = "priority"
        const val DEFAULT_PLANNER_REASONING_EFFORT = "auto"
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

    data class Stroke(val points: List<Pair<Int, Int>>) : LiveCommand

    data class Scroll(
        val dx: Int = 0,
        val dy: Int = 0,
        val x: Int? = null,
        val y: Int? = null,
    ) : LiveCommand

    sealed interface ExcelEdit : LiveCommand

    data class ExcelBarChart(val title: String? = null) : ExcelEdit

    @Serializable
    data class ExcelTable(
        val headers: List<String>,
        val rows: List<List<JsonPrimitive>>,
        @SerialName("bar_title") val barTitle: String? = null,
    ) : ExcelEdit

    data class TypeText(val text: String) : LiveCommand
    data class Remember(val notes: String) : LiveCommand

    data class Press(val chord: String, val label: String = "", val risky: Boolean = false) : LiveCommand

    data class FocusWindow(val query: String) : LiveCommand

    data class InspectMonitor(val monitorIndex: Int) : LiveCommand

    data class AskUser(val question: String) : LiveCommand

    data class Wait(val ms: Long) : LiveCommand

    data class ClickElement(
        val elementId: Int,
        val button: String = "left",
        val count: Int = 1,
        val label: String = "",
        val risky: Boolean = false,
    ) : LiveCommand

    data class Annotate(
        val kind: String,
        val x: Int,
        val y: Int,
        val w: Int = 0,
        val h: Int = 0,
        val label: String = "",
        val colorHex: String = "",
    ) : LiveCommand

    data object ClearAnnotations : LiveCommand

    data class ArrangeWindow(
        val layout: String,
        val target: String = "",
        val monitorIndex: Int? = null,
    ) : LiveCommand

    data class LaunchApp(val target: String) : LiveCommand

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
