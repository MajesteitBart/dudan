package nl.bartvandermeeren.dudan.desktop.live

import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.desktop.liveText

/** Only a target-specific transition establishes success. Pixel change alone can be a hover. */
internal class LiveActionEvidence(
    private val before: HelperFrame,
    private val command: LiveCommand,
    private val control: HelperUiElement?,
    private val window: HelperWindow?,
    private val controls: List<HelperUiElement> = emptyList(),
) {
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

    /** Crop the immutable observation, never a later desktop. No disk cache or additional capture. */
    suspend fun changedRegion(after: HelperFrame): String? {
        if (!after.sameTargetAs(before) || before.jpegB64 == after.jpegB64) return null
        val (x, y) = when {
            control != null -> before.toImagePoint(control.centerX, control.centerY) ?: return null
            command is LiveCommand.Click -> command.x to command.y
            else -> return null
        }
        val region = Rectangle(x - 160, y - 96, 320, 192).intersection(Rectangle(after.imageWidth, after.imageHeight))
        if (region.isEmpty) return null
        return withContext(Dispatchers.Default) {
            runCatching {
                val previous = readRegion(before, region)
                val current = readRegion(after, region)
                if (!changed(previous, current)) return@runCatching null
                val output = ByteArrayOutputStream()
                MemoryCacheImageOutputStream(output).use { check(ImageIO.write(current, "jpg", it)) }
                Base64.getEncoder().encodeToString(output.toByteArray())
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

    private fun changed(previous: BufferedImage, current: BufferedImage): Boolean {
        var count = 0
        for (y in 0 until current.height step 2) for (x in 0 until current.width step 2) {
            val a = previous.getRGB(x, y)
            val b = current.getRGB(x, y)
            fun delta(shift: Int) = kotlin.math.abs(((a shr shift) and 255) - ((b shr shift) and 255))
            if (delta(0) + delta(8) + delta(16) > 90 && ++count >= 8) return true
        }
        return false
    }
}
