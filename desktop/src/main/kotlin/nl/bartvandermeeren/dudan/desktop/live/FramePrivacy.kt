package nl.bartvandermeeren.dudan.desktop.live

import java.security.MessageDigest
import java.util.Base64
import nl.bartvandermeeren.dudan.desktop.liveText
import nl.bartvandermeeren.dudan.desktop.message

internal class SystemPanelHidden : IllegalStateException(ConversationState.Notice.SystemPanel.message())

internal class HelperCaptureTransientException : IllegalStateException("stale frame: window changed during capture")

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

    fun clear() = synchronized(proofs) { proofs.clear() }

    private fun digest(jpeg: String) = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(jpeg.toByteArray(Charsets.UTF_8)),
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

    fun hasSourceProof(jpeg: String): Boolean {
        val key = digest(jpeg)
        return synchronized(proofs) { proofs[key]?.wholeScreen == false }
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

    // EgressGate checks the exact encoded payload before either transport sends it. A reference
    // can age out even during payload construction. Rebuild only on that local refusal, before
    // dispatch. The current view and native close-ups always require their own proofs.
    fun <T> submitPlan(request: PlannerRequest, submit: (PlannerRequest) -> T): T {
        try {
            return submit(request)
        } catch (blocked: HelperCaptureBlockedException) {
            val source = request.sourceJpeg ?: throw blocked
            if (request.readOnly || request.inspectedRegion != null) throw blocked
            val key = digest(source)
            if (synchronized(proofs) { key in proofs }) throw blocked
            LiveTrace.current()?.event("privacy.source_dropped", "iteration" to request.iteration)
            return submit(request.copy(sourceJpeg = null))
        }
    }

    fun trace(frame: HelperFrame, span: TraceSpan?) {
        span?.event("privacy.frame", "frame" to frame.frameId, "maskedRegions" to frame.maskedRegions,
            "width" to frame.imageWidth, "height" to frame.imageHeight, "wholeScreen" to frame.wholeScreen)
    }
}

/** Leave window discovery local. Never send background document titles as routing hints. */
internal fun HelperWindow.plannerLabel(frame: HelperFrame): String {
    val active = focused && (frame.foregroundHwnd == 0L || hwnd == frame.foregroundHwnd)
    return if (active) "${title.take(70)} [$process]" else "[background window]"
}

/** Navigation history stays local even when a recent change is useful to the current task. */
internal fun LiveVisualObserver.taskChanges(obs: VisualObservation?, limit: Int): List<VisualChangeEvent> {
    if (obs == null || obs.activeWindow.isBlank()) return emptyList()
    return recentChanges(sinceMs = obs.observedAtMs - 15_000, limit = limit).filter {
        it.activeWindow == obs.activeWindow && it.activeProcess == obs.activeProcess
    }
}

internal fun LiveVisualObserver.taskSummary(frame: HelperFrame? = null): String {
    val obs = latestObservation() ?: return ""
    if (frame != null && (obs.activeWindow != frame.activeWindow || obs.activeProcess != frame.activeProcess)) return ""
    return taskChanges(obs, 5).joinToString("; ") { it.detail }
}

/** A route may ask for consent. Only the user's answer may widen the next capture. */
internal suspend fun LiveHelper.approvedMonitorImage(
    approvals: LiveApprovals, stillSharing: () -> Boolean,
): String? {
    if (!stillSharing() || approvals.pending.value != null) return null
    val task = snapshot(includeWindows = false)
    if (!stillSharing() || approvals.pending.value != null || task.foregroundHwnd == 0L) return null
    val result = approvals.ask(
        liveText(
            "Share this entire monitor with the model once, including other visible windows?",
            "Dit hele scherm één keer met het model delen, inclusief andere zichtbare vensters?",
        ),
        frame = task, timeout = 60_000,
    )
    if (result != ApprovalResult.Allowed || !stillSharing()) return null
    val frame = snapshotWholeScreen()
    if (!stillSharing() || frame.monitorIndex != task.monitorIndex ||
        frame.foregroundHwnd != task.foregroundHwnd || !frame.wholeScreen
    ) return null
    return frame.jpegB64
}
