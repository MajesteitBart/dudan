package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import nl.bartvandermeeren.dudan.desktop.liveText

internal fun LiveMemory.recordVisualTarget(
    owner: LiveMemory.Task, frame: HelperFrame, command: LiveCommand, controls: List<HelperUiElement>,
) {
    when (command) {
        is LiveCommand.ClickElement -> {
            val target = controls.singleOrNull { it.id == command.elementId } ?: return
            val (x, y) = frame.toImagePoint(target.centerX, target.centerY) ?: return
            recordAnchor(owner, frame, HelperRect(x, y, 1, 1), target.name)
        }
        is LiveCommand.Highlight -> recordAnchor(owner, frame, HelperRect(command.x, command.y, command.width, command.height))
        is LiveCommand.Annotate -> recordAnchor(owner, frame, HelperRect(command.x, command.y, maxOf(1, command.w), maxOf(1, command.h)))
        else -> Unit
    }
}

/** Tile coordinates are in overview pixels on the observed monitor, including clipped edge tiles. */
internal fun VisualObservation.changedRegionsFrom(before: VisualObservation): List<HelperRect> {
    if (monitorIndex != before.monitorIndex || originX != before.originX || originY != before.originY ||
        screenWidth != before.screenWidth || screenHeight != before.screenHeight ||
        imageWidth != before.imageWidth || imageHeight != before.imageHeight ||
        imageWidth !in 1..8192 || imageHeight !in 1..8192
    ) return emptyList()
    val size = 48 // capture.rs tile_hashes
    val columns = (imageWidth + size - 1) / size
    val rows = (imageHeight + size - 1) / size
    if (tileHashes.size != columns * rows || before.tileHashes.size != tileHashes.size) return emptyList()
    return buildList {
        for (i in tileHashes.indices) {
            if (tileHashes[i] == before.tileHashes[i]) continue
            val x = i % columns * size
            val y = i / columns * size
            add(HelperRect(x, y, minOf(size, imageWidth - x), minOf(size, imageHeight - y)))
        }
    }
}

internal fun VisualObservation.regionNames(regions: List<HelperRect>): String {
    val labels = listOf(
        liveText("top left", "linksboven"), liveText("top centre", "middenboven"), liveText("top right", "rechtsboven"),
        liveText("left", "links"), liveText("centre", "midden"), liveText("right", "rechts"),
        liveText("bottom left", "linksonder"), liveText("bottom centre", "middenonder"), liveText("bottom right", "rechtsonder"),
    )
    val areas = regions.map { box ->
        val column = (box.x + box.width / 2) * 3 / imageWidth
        val row = (box.y + box.height / 2) * 3 / imageHeight
        labels[3 * row + column]
    }.distinct()
    return if (areas.size > 5) liveText("across the screen", "verspreid over het scherm") else areas.joinToString()
}

/** Never let ImageIO spill screen pixels to a temporary file. Decode only on explicit local recall. */
internal fun VisualRecallResult.Found.cropRegion(box: HelperRect): VisualRecallResult {
    fun missing() = VisualRecallResult.Missing(
        requestedAtMs, MissingRecallReason.EvictedOrUnavailable, message = "That region is unavailable in the saved view.",
    )
    val obs = observation ?: return missing()
    if (!box.fits(obs.imageWidth, obs.imageHeight)) return missing()
    val bytes = try {
        val image = MemoryCacheImageInputStream(ByteArrayInputStream(frame.jpeg)).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return missing()
            try {
                reader.input = input
                if (reader.getWidth(0) != obs.imageWidth || reader.getHeight(0) != obs.imageHeight) return missing()
                reader.read(0, reader.defaultReadParam.apply {
                    sourceRegion = java.awt.Rectangle(box.x, box.y, box.width, box.height)
                })
            } finally {
                reader.dispose()
            }
        }
        val output = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(output).use { if (!ImageIO.write(image, "jpg", it)) return missing() }
        output.toByteArray()
    } catch (_: java.io.IOException) {
        return missing()
    }
    return copy(frame = RecalledFrame(frame.capturedMs, bytes), region = box)
}

internal fun VisualComparison.describe(): String = when (this) {
    is VisualComparison.Missing -> when (reason) {
        MissingRecallReason.NoConsent, MissingRecallReason.NotObserving -> liveText(
            "I can only compare views while you’re sharing your screen.",
            "Ik kan beelden alleen vergelijken terwijl je je scherm deelt.",
        )
        MissingRecallReason.CaptureGap -> liveText(
            "I missed the latest view. Could you show it again?",
            "Ik heb het laatste beeld gemist. Kun je het opnieuw laten zien?",
        )
        else -> liveText(
            "I don’t have the earlier view. I can compare with this one next time.",
            "Ik heb het eerdere beeld niet. Volgende keer kan ik met dit beeld vergelijken.",
        )
    }
    is VisualComparison.Compared -> buildString {
        val old = before.activeWindow.take(80)
        val new = after.activeWindow.take(80)
        when {
            before.monitorIndex != after.monitorIndex ->
                append(liveText("The view moved to monitor ${after.monitorIndex}.", "Het beeld ging naar scherm ${after.monitorIndex}."))
            old != new -> append(liveText("The active window changed from ‘$old’ to ‘$new’.", "Het actieve venster ging van ‘$old’ naar ‘$new’."))
            !pixelsChanged -> append(liveText("The two views look the same.", "De twee beelden zien er hetzelfde uit."))
            regions.isEmpty() -> append(liveText("The view changed.", "Het beeld is veranderd."))
            else -> append(liveText("I see changes here", "Ik zie hier wijzigingen")).append(" (").append(after.regionNames(regions)).append(").")
        }
        if (hasGap) append(liveText(" I missed part of the interval.", " Een deel van die periode ontbreekt."))
    }
}
