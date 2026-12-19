package nl.bartvandermeeren.dudan.desktop.live

import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.util.Base64
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.desktop.liveText

/** Only a target-specific transition establishes success. Pixel change alone can be a hover. */
internal class LiveActionEvidence(
    val before: HelperFrame,
    val command: LiveCommand,
    private val control: HelperUiElement?,
    private val window: HelperWindow?,
    private val controls: List<HelperUiElement> = emptyList(),
    private val focus: LiveInputTarget? = null,
) {
    /** A terminal click with identical pixels and unchanged control state has no verified effect. */
    fun unchangedClick(after: PlannerRequest, currentFocus: LiveInputTarget?): Boolean {
        if (!after.frame.sameTargetAs(before) || before.jpegB64.isEmpty() || before.jpegB64 != after.frame.jpegB64) return false
        return when (command) {
            is LiveCommand.ClickElement -> control != null && control.toSummary() in after.uiElements
            is LiveCommand.Click -> focus != null && currentFocus?.copy(token = focus.token) == focus
            else -> false
        }
    }

    // A one-character change may be below the threshold used for whole-screen comparison.
    // Only the literal that was sent, appended in the same field, permits another identical key.
    fun literalAppeared(after: PlannerRequest): Boolean {
        val letter = (command as? LiveCommand.Press)?.chord?.singleOrNull() ?: return false
        if (!letter.isLetterOrDigit() || !after.frame.sameTargetAs(before)) return false
        return controls.any { old ->
            if (old.controlType != "text" && !(old.focused && old.controlType == "edit")) return@any false
            val current = after.uiElements.singleOrNull {
                it.controlType == old.controlType && it.focused == old.focused &&
                    it.centerX == old.centerX && it.centerY == old.centerY
            }
            current?.name == old.name + letter
        }
    }

    fun confirmedFocus(after: PlannerRequest): String? {
        val frame = after.frame
        if (window != null && window.hwnd != 0L && before.foregroundHwnd != window.hwnd &&
            frame.foregroundHwnd == window.hwnd && frame.activeWindow == window.title &&
            frame.activeProcess.equals(window.process, true) && frame.monitorIndex == window.monitorIndex
        ) {
            return liveText("Focused " + window.title, "Venster actief: " + window.title)
        }
        if (control == null || control.focused || control.name.isBlank() ||
            !control.controlType.equals("edit", true) || !frame.sameTargetAs(before)
        ) return null
        val current = after.uiElements.singleOrNull { it.name == control.name && it.controlType == control.controlType }
        if (current?.focused != true || current.centerX != control.centerX || current.centerY != control.centerY) return null
        return liveText("Selected " + control.name, "Geselecteerd: " + control.name)
    }

    /** Compare locally. Only the original masked JPEG has native clearance for upload. */
    suspend fun changedRegion(after: HelperFrame): Rectangle? {
        if (!after.sameTargetAs(before) || before.jpegB64 == after.jpegB64) return null
        val (x, y) = when {
            control != null -> before.toImagePoint(control.centerX, control.centerY) ?: return null
            command is LiveCommand.Click -> command.x to command.y
            else -> return null
        }
        return changedRegion(after, Rectangle(x - 160, y - 96, 320, 192), stride = 2)
    }

    suspend fun changedRegion(after: HelperFrame, bounds: Rectangle, stride: Int): Rectangle? {
        val region = bounds.intersection(Rectangle(after.imageWidth, after.imageHeight))
        if (region.isEmpty) return null
        return withContext(Dispatchers.Default) {
            runCatching {
                val previous = readRegion(before, region)
                val current = readRegion(after, region)
                region.takeIf { changed(previous, current, stride) }
            }.getOrNull()
        }
    }

    private fun readRegion(frame: HelperFrame, rect: Rectangle): BufferedImage {
        val reader = ImageIO.getImageReadersByFormatName("jpeg").next()
        try {
            MemoryCacheImageInputStream(Base64.getDecoder().decode(frame.jpegB64).inputStream()).use {
                reader.input = it
                check(reader.getWidth(0) == frame.imageWidth && reader.getHeight(0) == frame.imageHeight)
                return reader.read(0, reader.defaultReadParam.apply { sourceRegion = rect })
            }
        } finally {
            reader.dispose()
        }
    }

    private fun changed(previous: BufferedImage, current: BufferedImage, stride: Int): Boolean {
        var count = 0
        for (y in 0 until current.height step stride) for (x in 0 until current.width step stride) {
            val a = previous.getRGB(x, y)
            val b = current.getRGB(x, y)
            fun delta(shift: Int) = kotlin.math.abs(((a shr shift) and 255) - ((b shr shift) and 255))
            if (delta(0) + delta(8) + delta(16) > 90 && ++count >= 8) return true
        }
        return false
    }
}
