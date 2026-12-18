package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A list ID is scoped to one planner frame. The helper binds this fingerprint at the
 * supplied physical bounds and retains the actual UI Automation element from then on. */
@Serializable
data class AnnotationElement(val name: String, @SerialName("control_type") val controlType: String)

internal object AnnotationDsl {
    private val groupName = Regex("[a-zA-Z0-9_-]{1,48}")
    private val hex = Regex("#[a-fA-F0-9]{6}")
    private val quoted = Regex(""""(?:\\.|[^"\\])*"""")
    private val spaces = Regex("""\s+""")

    private fun kind(token: String) = when (token.lowercase()) {
        "circle", "ring", "oval", "ellipse" -> "circle"
        "box", "rect", "rectangle", "highlight" -> "box"
        "point", "pin", "pointer" -> "pin"
        "arrow" -> "arrow"
        "callout", "note", "badge", "label" -> "callout"
        "underline" -> "underline"
        else -> null
    }

    fun clear(rest: String): LiveCommand? {
        if (rest.isEmpty() || rest == "all") return LiveCommand.ClearAnnotations
        if (rest == "last") return LiveCommand.ClearMarks(last = true)
        if (rest.startsWith("group=")) {
            val group = rest.substringAfter('=').takeIf(groupName::matches) ?: return null
            return LiveCommand.ClearMarks(group = group)
        }
        return kind(rest)?.let { LiveCommand.ClearMarks(kind = it) }
    }

    fun parse(rest: String): LiveCommand.Annotate? {
        val labelToken = quoted.find(rest)?.value
        val label = labelToken?.let(CommandDslParser::unquote)?.trim().orEmpty()
        if (label.length > 96 || label.any(Char::isISOControl)) return null
        val body = if (labelToken == null) rest else rest.replaceFirst(labelToken, " ")
        val tokens = body.trim().split(spaces)
        val shape = kind(tokens.first()) ?: return null
        if (shape == "callout" && label.isEmpty()) return null
        val args = mutableListOf<String>()
        var group: String? = null
        var ttl: Long? = null
        var color = ""
        for (token in tokens.drop(1)) {
            when {
                token.startsWith("group=") && group == null ->
                    group = token.substringAfter('=').takeIf(groupName::matches) ?: return null
                token.startsWith("ttl=") && ttl == null ->
                    ttl = token.substringAfter('=').toLongOrNull()?.takeIf { it >= 0L } ?: return null
                hex.matches(token) && color.isEmpty() -> color = token
                else -> args += token
            }
        }
        val elementId = if (args.firstOrNull() == "el") {
            if (args.size != 2) return null
            args[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        } else null
        val coords = if (elementId != null) listOf(0, 0) else {
            val region = shape in setOf("circle", "box", "underline")
            if (args.size != 4 && (region || args.size != 2)) return null
            args.map { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: return null }.also {
                if (region && (it[2] == 0 || it[3] == 0)) return null
            }
        }
        return LiveCommand.Annotate(
            shape, coords[0], coords[1], coords.getOrElse(2) { 0 }, coords.getOrElse(3) { 0 },
            label, color, elementId, group, (ttl ?: 15_000L).takeUnless { it == 0L },
        )
    }
}

internal fun LiveCommand.Highlight.asTemporaryMark() =
    LiveCommand.Annotate("box", x, y, width, height, label, ttlMs = 400L)

internal class MissingAnnotationTarget : IllegalStateException("annotation_target_changed")

internal suspend fun LiveHelper.clearMarks(command: LiveCommand.ClearMarks) {
    if (command.last) return overlayAnnotations(emptyList(), mode = "remove_last")
    val selector = LiveOverlayAnnotation("", command.kind.orEmpty(), 0, 0, group = command.group)
    overlayAnnotations(listOf(selector), mode = "remove")
}

private fun HelperRect.contains(x: Int, y: Int) =
    x >= this.x && x.toLong() < this.x.toLong() + width &&
        y >= this.y && y.toLong() < this.y.toLong() + height

internal suspend fun LiveHelper.showAnnotation(
    command: LiveCommand.Annotate,
    id: String,
    frame: HelperFrame?,
    controls: List<HelperUiElement>,
    window: HelperRect?,
): Long? {
    if (frame == null) throw MissingAnnotationTarget()
    val element = command.elementId?.let { wanted ->
        controls.singleOrNull { it.id == wanted }?.takeIf {
            it.hwnd != 0L && it.hwnd == frame.foregroundHwnd && it.rect.width > 0 && it.rect.height > 0 &&
                it.controlType.isNotBlank() && frame.toImagePoint(it.centerX, it.centerY) != null
        } ?: throw MissingAnnotationTarget()
    }
    val bounds = element?.rect ?: with(command) {
        if (x !in 0 until frame.imageWidth || y !in 0 until frame.imageHeight ||
            w !in 0..(frame.imageWidth - x) || h !in 0..(frame.imageHeight - y)
        ) throw MissingAnnotationTarget()
        val (left, top) = frame.toScreenPoint(x, y)
        val (right, bottom) = frame.toScreenPoint(x + w, y + h)
        HelperRect(left, top, if (w == 0) 0 else (right - left).coerceAtLeast(1),
            if (h == 0) 0 else (bottom - top).coerceAtLeast(1))
    }
    val cx = bounds.x + bounds.width / 2
    val cy = bounds.y + bounds.height / 2
    val current = window?.takeIf { frame.foregroundHwnd != 0L && it.contains(cx, cy) }
    val candidate = frame.windows.orEmpty().filter {
        !it.minimized && it.hwnd != 0L && HelperRect(it.x, it.y, it.width, it.height).contains(cx, cy)
    }.let { windows ->
        windows.firstOrNull { it.hwnd == frame.foregroundHwnd || it.focused } ?: windows.singleOrNull()
    }
    // A snapshot can identify the foreground without listing its rectangle. Let the
    // helper measure it on arrival and verify the window under the mark before painting.
    val hwnd = element?.hwnd ?: if (current != null) frame.foregroundHwnd
        else candidate?.hwnd ?: frame.foregroundHwnd.takeIf { it != 0L }
    val anchor = current ?: candidate?.takeIf { it.hwnd == hwnd }?.let { HelperRect(it.x, it.y, it.width, it.height) }
    if (hwnd == null) throw MissingAnnotationTarget()
    val mark = LiveOverlayAnnotation(
        id, command.kind, bounds.x, bounds.y, bounds.width, bounds.height,
        label = command.label.ifBlank { null }, colorHex = command.colorHex.ifBlank { null },
        anchorHwnd = hwnd, relX = anchor?.let { bounds.x - it.x }, relY = anchor?.let { bounds.y - it.y },
        anchorWidth = anchor?.width, anchorHeight = anchor?.height,
        ttlMs = command.ttlMs, group = command.group,
        element = element?.let { AnnotationElement(it.name, it.controlType) },
    )
    return presentAnnotation(mark)
}

/** Screen questions already have the image. Only add IDs and image-relative positions,
 * so the read-only request exposes no additional accessibility text. */
internal fun StringBuilder.appendAnswerTargets(request: PlannerRequest) {
    val frame = request.frame
    val positions = request.uiElements.take(60).mapNotNull { element ->
        val (x, y) = frame.toImagePoint(element.centerX, element.centerY) ?: return@mapNotNull null
        "[${element.id}] ($x,$y)"
    }
    if (positions.isNotEmpty()) appendLine("Current control IDs and screenshot centers: ${positions.joinToString()}")
}

internal fun LiveCommand.Annotate.isAnswerNote() =
    kind == "callout" && elementId != null && label.isNotBlank() && label.length <= 96

/** No input dispatch, persistent marks, group changes or user-selected styling on
 * the read-only path. The ordinary written answer remains available if the target moved. */
internal suspend fun LiveHelper.showAnswerNote(
    command: LiveCommand.Annotate, id: String, frame: HelperFrame, controls: List<HelperUiElement>,
): Long? {
    if (!command.isAnswerNote()) return null
    val note = LiveCommand.Annotate("callout", 0, 0, label = command.label, elementId = command.elementId)
    return try {
        showAnnotation(note, id, frame, controls, null)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}
