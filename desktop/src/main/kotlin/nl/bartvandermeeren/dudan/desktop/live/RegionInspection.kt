package nl.bartvandermeeren.dudan.desktop.live

/** Coordinates are always relative to image 1, including on the turn after a close-up. */
internal data class InspectRegion(val region: HelperRect) : LiveCommand {
    companion object {
        fun parse(arguments: String): InspectRegion? {
            val parts = arguments.split(Regex("""\s+"""), limit = 5)
            if (parts.size != 4) return null
            val (x, y, w, h) = parts.map { it.toIntOrNull() ?: return null }
            if (x < 0 || y < 0 || w <= 0 || h <= 0) return null
            return InspectRegion(HelperRect(x, y, w, h))
        }
    }
}

internal fun HelperRect.fits(width: Int, height: Int): Boolean =
    x >= 0 && y >= 0 && this.width > 0 && this.height > 0 &&
        x.toLong() + this.width <= width && y.toLong() + this.height <= height

// Half-open edges round outwards. Centre-of-pixel click mapping would lose edge text.
internal fun HelperFrame.nativeRegion(box: HelperRect): HelperRect? {
    if (!box.fits(imageWidth, imageHeight) || screenWidth <= 0 || screenHeight <= 0) return null
    val left = box.x.toLong() * screenWidth / imageWidth
    val top = box.y.toLong() * screenHeight / imageHeight
    val right = ((box.x.toLong() + box.width) * screenWidth + imageWidth - 1) / imageWidth
    val bottom = ((box.y.toLong() + box.height) * screenHeight + imageHeight - 1) / imageHeight
    if (originX + right > Int.MAX_VALUE || originY + bottom > Int.MAX_VALUE) return null
    return HelperRect(originX + left.toInt(), originY + top.toInt(), (right - left).toInt(), (bottom - top).toInt())
}

/** One-shot, read-only detail. Never replace the guarded view, lease, or task source. */
internal class RegionInspection {
    private var pending: Pair<HelperFrame, HelperRect>? = null
    private var consecutive = 0
    val hasPending get() = pending != null
    val hasInspected get() = consecutive > 0

    fun afterInput() {
        pending = null
        consecutive = 0
    }

    fun request(frame: HelperFrame, box: HelperRect): Boolean {
        val crop = frame.nativeRegion(box) ?: return false
        if (maxOf(crop.width, crop.height) > 1280 || consecutive >= 2) return false
        pending = frame to box
        consecutive++
        return true
    }

    data class Detail(val box: HelperRect, val frame: HelperFrame)

    suspend fun take(helper: LiveHelper, overview: HelperFrame): Detail? {
        val (original, box) = pending ?: return null
        pending = null
        if (!overview.sameTargetAs(original)) return null
        val crop = overview.nativeRegion(box) ?: return null
        val detail = helper.snapshotCropped(
            crop, maxWidth = maxOf(crop.width, crop.height), quality = 90, monitor = overview.monitorIndex,
        )
        if (detail.monitorIndex != overview.monitorIndex || detail.foregroundHwnd != overview.foregroundHwnd ||
            detail.activeWindow != overview.activeWindow || detail.activeProcess != overview.activeProcess ||
            detail.originX != crop.x || detail.originY != crop.y ||
            detail.screenWidth != crop.width || detail.screenHeight != crop.height ||
            detail.imageWidth != crop.width || detail.imageHeight != crop.height ||
            detail.frameId <= overview.frameId || detail.jpegB64.isBlank()
        ) return null
        return Detail(box, detail)
    }
}
