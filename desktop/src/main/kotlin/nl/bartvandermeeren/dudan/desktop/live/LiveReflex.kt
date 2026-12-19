package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayInputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.liveText

internal const val REFLEX_SELECTION = "Select only a single immediate click. Choose replan for repeated or future clicks."
internal const val REFLEX_GUIDANCE = """
For an explicit standing request to repeatedly click one harmless named selection control whenever it appears, emit just one command. This requires review. Never use for a single click, typing, sending, links, command buttons, purchases, approvals or destructive actions.
reflex_el <id> <seconds> <maxClicks> "<label>" for one visible named listitem, treeitem, tab, checkbox or radio control.
Use 1-65 seconds and 1-1200 clicks. Respect shorter requested limits, default 60 seconds and 1200 clicks. The control must be visible and unique. Ask if it is missing, ambiguous or unsafe.
"""

data class ReflexResult(val clicks: Int, val reason: String)

internal data class ReflexCommand(
    val elementId: Int,
    val seconds: Int,
    val limit: Int,
) : LiveCommand {
    companion object {
        fun parse(rest: String): ReflexCommand? {
            val label = rest.substringAfter('"', "").removeSuffix("\"").trim()
            if (!rest.endsWith('"') || label.length !in 1..64 || label.any { it == '"' || it.isISOControl() } ||
                CommandDslParser.isRiskyLabel(label)
            ) return null
            val parts = rest.substringBefore('"').trim().split(' ').filter(String::isNotEmpty)
            if (parts.size != 3) return null
            val (id, seconds, limit) = parts.map { it.toIntOrNull() ?: return null }
            if (id <= 0 || seconds !in 1..65 || limit !in 1..1200) return null
            return ReflexCommand(id, seconds, limit)
        }
    }

    /** Bind the reviewed control and its screen position, never just the planner label. */
    fun ground(
        frame: HelperFrame,
        controls: List<HelperUiElement>,
    ): ReflexTarget? {
        if (frame.foregroundHwnd == 0L || frame.activeWindow.isBlank() ||
            frame.imageWidth <= 0 || frame.imageHeight <= 0 || frame.screenWidth <= 0 || frame.screenHeight <= 0
        ) return null
        val element = controls.singleOrNull { it.id == elementId } ?: return null
        if (element.hwnd != frame.foregroundHwnd || element.name.isBlank() || element.name.length >= 120 ||
            element.controlType !in setOf("listitem", "treeitem", "tab", "checkbox", "radio") ||
            CommandDslParser.isRiskyLabel(element.name) || controls.count {
                it.name == element.name && it.controlType == element.controlType
            } != 1
        ) return null
        val physical = element.rect
        if (physical.width !in 12..320 || physical.height !in 12..320 ||
            frame.toImagePoint(physical.x, physical.y) == null ||
            frame.toImagePoint(physical.x + physical.width - 1, physical.y + physical.height - 1) == null
        ) return null
        val point = frame.toImagePoint(physical.x + physical.width / 2, physical.y + physical.height / 2) ?: return null
        val image = runCatching { ImageIO.read(ByteArrayInputStream(Base64.getDecoder().decode(frame.jpegB64))) }
            .getOrNull() ?: return null
        if (image.width != frame.imageWidth || image.height != frame.imageHeight) return null
        val rule = buildJsonObject {
            put("hwnd", frame.foregroundHwnd)
            put("title", frame.activeWindow)
            put("monitor", frame.monitorIndex)
            put("rect", buildJsonObject {
                put("x", physical.x)
                put("y", physical.y)
                put("width", physical.width)
                put("height", physical.height)
            })
            put("seconds", seconds)
            put("limit", limit)
            put("element", buildJsonObject {
                put("name", element.name)
                put("role", element.controlType)
                element.runtimeId?.let { put("runtime_id", it) }
            })
        }
        val item = element.name
        return ReflexTarget(
            rule, point,
            liveText("Click $item repeatedly for up to $seconds s or $limit clicks?", "Herhaald klikken op $item gedurende maximaal $seconds s of $limit klikken?"),
            liveText("Auto-clicking $item · $seconds s max", "Automatisch klikken op $item · max. $seconds s"),
        )
    }
}

internal data class ReflexTarget(
    val rule: JsonObject,
    val point: Pair<Int, Int>,
    val review: String,
    val caption: String,
)
