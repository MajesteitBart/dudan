package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayInputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.liveText

internal const val REFLEX_SELECTION = "Select only a single immediate click. Choose replan for repeated or future clicks."
private const val VISUAL_REFLEX_GUIDANCE = """
reflex <centerX> <centerY> <width> <height> <seconds> <maxClicks> "<label>" for a distinct, solid-color shape on a drawing surface with no matching accessible control. Give the tight box in current screenshot pixels.
"""
internal fun reflexGuidance(visual: Boolean) = """
For an explicit standing request to repeatedly click one harmless item whenever it appears, emit just one command. This requires review. Never use for a single click, typing, sending, links, command buttons, purchases, approvals or destructive actions.
reflex_el <id> <seconds> <maxClicks> "<label>" for one visible named listitem, treeitem, tab, checkbox or radio control.${if (visual) VISUAL_REFLEX_GUIDANCE else ""}
Use 1-65 seconds and 1-1200 clicks. Respect shorter requested limits, default 60 seconds and 1200 clicks. The first example must be visible and unique. Ask if it is missing, ambiguous or unsafe.
"""

data class ReflexResult(val clicks: Int, val reason: String)

internal data class ReflexCommand(
    val elementId: Int?,
    val crop: HelperRect?,
    val seconds: Int,
    val limit: Int,
    val label: String,
) : LiveCommand {
    companion object {
        fun parse(rest: String, accessible: Boolean): ReflexCommand? {
            val label = rest.substringAfter('"', "").removeSuffix("\"").trim()
            if (!rest.endsWith('"') || label.length !in 1..64 || label.any { it == '"' || it.isISOControl() } ||
                CommandDslParser.isRiskyLabel(label)
            ) return null
            val parts = rest.substringBefore('"').trim().split(' ').filter(String::isNotEmpty)
            val args = parts.map { it.toIntOrNull()?.takeIf { n -> n in 0..65535 } ?: return null }
            if (args.size != (if (accessible) 3 else 6)) return null
            val seconds = args[args.lastIndex - 1]
            val limit = args.last()
            if (seconds !in 1..65 || limit !in 1..1200) return null
            if (accessible) return ReflexCommand(args[0], null, seconds, limit, label)
            val (x, y, w, h) = args
            if (w < 6 || h < 6) return null
            return ReflexCommand(null, HelperRect(x - w / 2, y - h / 2, w, h), seconds, limit, label)
        }
    }

    /** Bind the exact reviewed screenshot, never just the planner's description. */
    fun ground(
        frame: HelperFrame,
        controls: List<HelperUiElement>,
        threshold: Int = System.getProperty("dudan.reflex.threshold")?.toIntOrNull() ?: 95,
    ): ReflexTarget? {
        if (frame.foregroundHwnd == 0L || frame.activeWindow.isBlank() || threshold !in 90..100 ||
            frame.imageWidth <= 0 || frame.imageHeight <= 0 || frame.screenWidth <= 0 || frame.screenHeight <= 0
        ) return null
        val element = elementId?.let { id ->
            val el = controls.singleOrNull { it.id == id } ?: return null
            if (el.hwnd != frame.foregroundHwnd || el.name.isBlank() || el.name.length >= 120 ||
                el.controlType !in setOf("listitem", "treeitem", "tab", "checkbox", "radio") ||
                CommandDslParser.isRiskyLabel(el.name) || controls.count {
                    it.name == el.name && it.controlType == el.controlType
                } != 1
            ) return null
            el
        }
        val physical = element?.rect ?: crop?.let {
            if (it.x < 0 || it.y < 0 || it.x + it.width > frame.imageWidth || it.y + it.height > frame.imageHeight) return null
            // Convert exclusive edges, so a scaled crop includes the whole final pixel.
            fun x(edge: Int) = frame.originX + (edge.toLong() * frame.screenWidth / frame.imageWidth).toInt()
            fun y(edge: Int) = frame.originY + (edge.toLong() * frame.screenHeight / frame.imageHeight).toInt()
            HelperRect(x(it.x), y(it.y), x(it.x + it.width) - x(it.x), y(it.y + it.height) - y(it.y))
        } ?: return null
        if (physical.width !in 12..320 || physical.height !in 12..320 ||
            frame.toImagePoint(physical.x, physical.y) == null ||
            frame.toImagePoint(physical.x + physical.width - 1, physical.y + physical.height - 1) == null
        ) return null
        val point = frame.toImagePoint(physical.x + physical.width / 2, physical.y + physical.height / 2) ?: return null
        val image = runCatching { ImageIO.read(ByteArrayInputStream(Base64.getDecoder().decode(frame.jpegB64))) }
            .getOrNull() ?: return null
        if (image.width != frame.imageWidth || image.height != frame.imageHeight) return null
        val proof = buildJsonArray {
            for (row in 0..9) for (col in 0..9) {
                val (x, y) = checkNotNull(frame.toImagePoint(
                    physical.x + (2 * col + 1) * physical.width / 20,
                    physical.y + (2 * row + 1) * physical.height / 20,
                ))
                val rgb = image.getRGB(x, y)
                add(buildJsonArray { for (shift in listOf(16, 8, 0)) add(JsonPrimitive((rgb shr shift) and 255)) })
            }
        }
        val rule = buildJsonObject {
            put("hwnd", frame.foregroundHwnd)
            put("title", frame.activeWindow)
            put("monitor", frame.monitorIndex)
            put("crop", buildJsonObject {
                put("x", physical.x)
                put("y", physical.y)
                put("width", physical.width)
                put("height", physical.height)
            })
            put("proof", proof)
            put("seconds", seconds)
            put("limit", limit)
            put("threshold", threshold)
            if (element != null) put("element", buildJsonObject {
                put("name", element.name)
                put("role", element.controlType)
            })
        }
        val item = element?.name ?: label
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
