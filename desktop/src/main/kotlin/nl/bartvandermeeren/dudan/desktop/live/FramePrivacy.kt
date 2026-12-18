package nl.bartvandermeeren.dudan.desktop.live

import java.security.MessageDigest
import java.util.Base64

internal data class FrameMask(
    val frameId: Long,
    val width: Int,
    val height: Int,
    val maskedRegions: Int,
    val wholeScreen: Boolean,
)

/**
 * The helper masks before JPEG encoding. Bind that result to the exact image bytes so
 * a source image, recalled JPEG or attachment cannot inherit another frame's clearance.
 * Only hashes and dimensions live here. Eviction makes the image ineligible for upload.
 */
internal object FramePrivacy {
    private const val MAX_PROOFS = 8192
    private val proofs = linkedMapOf<String, FrameMask>()

    private fun digest(jpeg: String) = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(jpeg.toByteArray(Charsets.US_ASCII)),
    )

    fun acceptNative(frame: HelperFrame, expectedWholeScreen: Boolean): HelperFrame {
        if (frame.maskedRegions < 0 || frame.wholeScreen != expectedWholeScreen ||
            frame.imageWidth <= 0 || frame.imageHeight <= 0 || frame.foregroundHwnd == 0L
        ) throw HelperCaptureBlockedException()
        val key = digest(frame.jpegB64)
        val mask = FrameMask(frame.frameId, frame.imageWidth, frame.imageHeight, frame.maskedRegions, frame.wholeScreen)
        synchronized(proofs) {
            proofs.remove(key)
            proofs[key] = mask
            while (proofs.size > MAX_PROOFS) proofs.remove(proofs.keys.first())
        }
        return frame
    }

    fun requireMasked(jpeg: String, allowWholeScreen: Boolean = false): FrameMask {
        val key = digest(jpeg)
        return synchronized(proofs) {
            val mask = proofs[key] ?: throw HelperCaptureBlockedException()
            if (mask.wholeScreen) {
                if (!allowWholeScreen) throw HelperCaptureBlockedException()
                proofs.remove(key)
            }
            mask
        }
    }

    fun trace(frame: HelperFrame, span: TraceSpan?) {
        span?.event("privacy.frame", "frame" to frame.frameId, "maskedRegions" to frame.maskedRegions,
            "width" to frame.imageWidth, "height" to frame.imageHeight, "wholeScreen" to frame.wholeScreen)
    }
}
