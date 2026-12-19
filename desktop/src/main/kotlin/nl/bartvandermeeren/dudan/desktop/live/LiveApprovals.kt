package nl.bartvandermeeren.dudan.desktop.live

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.desktop.liveText

data class LiveApproval(
    val id: Long,
    val detail: String,
    val frame: HelperFrame?,
    val target: Pair<Int, Int>? = null,
    val recipientOrContent: String = "",
    val timeoutMs: Long = 60_000,
    val startedNanos: Long = System.nanoTime(),
    val sendMessage: Boolean = false,
) {
    /**
     * Verifies that this approval still applies to [currentFrame] and [currentRecipientOrContent].
     * Switching windows, changing recipients/content, or a major visual scene shift invalidates
     * the approval immediately; a blinking text cursor or taskbar clock tick does not.
     */
    fun matchesTarget(
        currentFrame: HelperFrame,
        currentRecipientOrContent: String = recipientOrContent,
    ): Boolean {
        val expectedFrame = frame ?: return false
        val expectedFingerprint = recipientOrContent.trim()
        val currentFingerprint = currentRecipientOrContent.trim()
        if (expectedFingerprint.isNotEmpty() || currentFingerprint.isNotEmpty()) {
            if (!expectedFingerprint.equals(currentFingerprint, ignoreCase = true)) {
                return false
            }
        }
        return expectedFrame.sameApprovalTarget(currentFrame)
    }
}

typealias LiveApprovalRequest = LiveApproval

internal enum class ApprovalResult { Allowed, Declined, TimedOut, TargetChanged, Invalidated }

// Both the text field and a completed transcript submit the entire reply. A question
// or a quoted word is not consent. Speech recognizers often add a full stop.
internal fun isApprovalReply(text: String): Boolean {
    return when (text.trim().lowercase()) {
        "bevestig", "bevestig.", "bevestig!" -> true
        else -> false
    }
}

internal class LiveApprovals {
    // The editor temporarily takes keyboard focus. Only its own HWND may interrupt
    // foreground tracking, and the original target is still rechecked before input.
    class Editor(val requestId: Long, val hwnd: Long, val restoreFocus: (Long) -> Boolean)
    @Volatile var editor: Editor? = null

    private var nextId = 0L
    private val state = MutableStateFlow<LiveApproval?>(null)
    val pending = state.asStateFlow()
    private var answer: CompletableDeferred<ApprovalResult>? = null

    suspend fun ask(
        detail: String,
        frame: HelperFrame?,
        timeout: Long,
        target: Pair<Int, Int>? = null,
        recipientOrContent: String = "",
        sendMessage: Boolean = false,
    ): ApprovalResult {
        val result = CompletableDeferred<ApprovalResult>()
        val previous = synchronized(this) {
            val old = detach()?.first
            answer = result
            state.value = LiveApproval(++nextId, detail, frame, target, recipientOrContent = recipientOrContent, timeoutMs = timeout, sendMessage = sendMessage)
            old
        }
        previous?.complete(ApprovalResult.Invalidated)
        return try {
            withTimeoutOrNull(timeout) { result.await() } ?: ApprovalResult.TimedOut
        } finally {
            synchronized(this) { if (answer === result) detach() }
        }
    }

    private fun releaseEditor(): Boolean {
        val request = state.value ?: return true
        val field = editor?.takeIf { it.requestId == request.id } ?: return true
        editor = null
        // The bar is excluded from capture. Never leave it in front of the next task,
        // including after a refusal, correction, replacement or timeout.
        return field.restoreFocus(request.frame?.foregroundHwnd ?: 0L)
    }

    // Complete outside the lock. The caller may immediately ask for another approval.
    private fun detach(): Pair<CompletableDeferred<ApprovalResult>, Boolean>? {
        val old = answer ?: return null
        val restored = releaseEditor()
        answer = null
        state.value = null
        return old to restored
    }

    fun confirm(id: Long, text: String): Boolean {
        if (!isApprovalReply(text)) return false
        if (state.value?.let { it.id == id && !it.sendMessage } != true) return false
        return finish(id, ApprovalResult.Allowed)
    }

    fun respond(id: Long, allow: Boolean) {
        // Only the separate timed Send control can allow a request without a reply.
        if (allow && state.value?.let { it.id == id && it.sendMessage } != true) return
        finish(id, if (allow) ApprovalResult.Allowed else ApprovalResult.Declined)
    }

    private fun finish(id: Long, result: ApprovalResult): Boolean {
        val (deferred, restored) = synchronized(this) {
            if (state.value?.id != id) return false
            detach() ?: return false
        }
        val outcome = if (!restored && result == ApprovalResult.Allowed) ApprovalResult.TargetChanged else result
        return deferred.complete(outcome) && outcome == result
    }

    fun invalidate() {
        synchronized(this) { detach() }?.first?.complete(ApprovalResult.Invalidated)
    }

    /** Immediately invalidates any pending approval if the target window, scene, or recipient changed. */
    fun invalidateIfTargetChanged(
        currentFrame: HelperFrame,
        currentRecipientOrContent: String? = null,
    ): Boolean {
        val stale = synchronized(this) {
            val current = state.value ?: return false
            val field = editor
            if (field?.requestId == current.id && currentFrame.foregroundHwnd == field.hwnd) return false
            val matches = current.matchesTarget(
                currentFrame = currentFrame,
                currentRecipientOrContent = currentRecipientOrContent ?: current.recipientOrContent,
            )
            if (matches) return false
            detach()?.first
        }
        stale?.complete(ApprovalResult.TargetChanged)
        return stale != null
    }
}

// The spoken intent authorizes only the message send, never a generic "confirm" action.
private val sendLabel = Regex("""(?i)(send|send message|send email|verzend|verzenden|verstuur|versturen|bericht verzenden|bericht versturen)(\s*\((ctrl\+)?enter\))?""")

internal fun LiveCommand.isMessageSend(elementLabel: String? = null): Boolean = when (this) {
    is LiveCommand.Press -> chord.lowercase() in setOf("enter", "return", "ctrl+enter", "ctrl+return") &&
        sendLabel.matches(label.trim())
    is LiveCommand.ClickElement -> count == 1 && button == "left" && sendLabel.matches(elementLabel.orEmpty().trim())
    else -> false
}

private val MESSAGING_WINDOW_HINTS = listOf(
    "outlook", "mail", "gmail", "proton", "thunderbird", "spark", "superhuman",
    "slack", "teams", "whatsapp", "mattermost", "discord", "telegram", "signal",
    "messages", "messenger", "linkedin", "compose", "draft", "concept", "reply",
    "beantwoord", "comment", "pull request", "github", "linear", "jira", "zendesk",
)

internal fun isMessagingOrEmailWindow(activeWindow: String): Boolean {
    if (activeWindow.isBlank()) return false
    val lower = activeWindow.lowercase()
    return MESSAGING_WINDOW_HINTS.any { lower.contains(it) }
}

internal fun isDestructiveKeyChord(chord: String, activeWindow: String = ""): Boolean {
    val parts = chord.lowercase().split('+').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    if (parts.isEmpty()) return false
    val hasAlt = "alt" in parts
    val hasShift = "shift" in parts
    val hasCtrl = "ctrl" in parts || "control" in parts
    val hasDelete = "delete" in parts || "del" in parts
    val hasEnter = "enter" in parts || "return" in parts

    if (hasAlt && "f4" in parts) return true
    if (hasShift && hasDelete) return true
    // Ctrl+Enter sends messages/emails in mail & chat apps; fail closed when window context is unknown.
    if (hasCtrl && hasEnter && (activeWindow.isBlank() || isMessagingOrEmailWindow(activeWindow))) {
        return true
    }
    return false
}

/**
 * Real human-sovereignty approval gate: requires explicit confirmation ONLY for genuinely
 * sensitive or irreversible actions, never for ordinary navigation clicks, Enter in search/URL
 * bars, Space, or normal Drags (e.g., moving shapes in Excalidraw).
 */
fun requiresLiveApproval(
    command: LiveCommand,
    decisionRisk: ActionRisk,
    activeWindow: String = "",
): Boolean = command.requiresLiveApproval(
    forceRisky = decisionRisk == ActionRisk.Irreversible,
    activeWindow = activeWindow,
)

@JvmName("commandRequiresLiveApproval")
internal fun LiveCommand.requiresLiveApproval(
    decisionRisk: ActionRisk,
    activeWindow: String = "",
): Boolean = requiresLiveApproval(
    forceRisky = decisionRisk == ActionRisk.Irreversible,
    activeWindow = activeWindow,
)

internal fun LiveCommand.requiresLiveApproval(
    forceRisky: Boolean,
    activeWindow: String = "",
): Boolean = when (this) {
    is LiveCommand.Click -> forceRisky || risky || CommandDslParser.isRiskyLabel(label)
    is LiveCommand.ClickElement -> forceRisky || risky || CommandDslParser.isRiskyLabel(label)
    is LiveCommand.Press -> forceRisky || risky || CommandDslParser.isRiskyLabel(label) ||
        isDestructiveKeyChord(chord, activeWindow)
    is LiveCommand.Drag, is LiveCommand.Stroke -> forceRisky
    is LiveCommand.TypeText, is LiveCommand.ExcelEdit -> forceRisky
    else -> false
}

internal fun HelperFrame.sameApprovalTarget(other: HelperFrame): Boolean {
    if (foregroundHwnd == 0L || other.foregroundHwnd == 0L) return false
    if (foregroundHwnd != other.foregroundHwnd) return false
    if (activeWindow != other.activeWindow || activeProcess != other.activeProcess) return false
    if (monitorIndex != other.monitorIndex || originX != other.originX || originY != other.originY) return false
    if (screenWidth != other.screenWidth || screenHeight != other.screenHeight) return false
    if (jpegB64.isBlank() || other.jpegB64.isBlank()) return false
    if (jpegB64 == other.jpegB64) return true
    return isVisuallyStableForApproval(jpegB64, other.jpegB64)
}

private fun downscaleForComparison(src: BufferedImage, targetW: Int, targetH: Int): BufferedImage {
    if (src.width == targetW && src.height == targetH) return src
    val out = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(src, 0, 0, targetW, targetH, null)
    } finally {
        g.dispose()
    }
    return out
}

/**
 * Perceptual stability check between two decoded frames of the same window & monitor.
 * Handles stream-vs-snapshot downscale differences (e.g. 960x540 vs 1280x720) by resampling
 * to the smaller dimensions when aspect ratios match. Tolerates a blinking text caret or
 * taskbar clock tick while rejecting visual content shifts. Falls back to false on non-images.
 */
internal fun isVisuallyStableForApproval(jpegB64A: String, jpegB64B: String): Boolean {
    val bytesA = runCatching { Base64.getDecoder().decode(jpegB64A.trim()) }.getOrNull() ?: return false
    val bytesB = runCatching { Base64.getDecoder().decode(jpegB64B.trim()) }.getOrNull() ?: return false
    val rawA = runCatching { ImageIO.read(ByteArrayInputStream(bytesA)) }.getOrNull() ?: return false
    val rawB = runCatching { ImageIO.read(ByteArrayInputStream(bytesB)) }.getOrNull() ?: return false

    if (rawA.width <= 0 || rawA.height <= 0 || rawB.width <= 0 || rawB.height <= 0) return false
    val aspectA = rawA.width.toDouble() / rawA.height.toDouble()
    val aspectB = rawB.width.toDouble() / rawB.height.toDouble()
    if (abs(aspectA - aspectB) > 0.03) return false

    val w = minOf(rawA.width, rawB.width)
    val h = minOf(rawA.height, rawB.height)
    val imgA = downscaleForComparison(rawA, w, h)
    val imgB = downscaleForComparison(rawB, w, h)

    // Ignore bottom Windows taskbar clock strip on full-height captures while checking the full window content.
    val contentHeight = if (h >= 300) h - (h * 45 / 1000).coerceIn(24, 48) else h
    val totalPixels = w.toLong() * contentHeight.toLong()
    if (totalPixels <= 0L) return false

    val pixelsA = IntArray(w * contentHeight)
    val pixelsB = IntArray(w * contentHeight)
    imgA.getRGB(0, 0, w, contentHeight, pixelsA, 0, w)
    imgB.getRGB(0, 0, w, contentHeight, pixelsB, 0, w)

    val blocksX = (w + 15) / 16
    val blocksY = (contentHeight + 15) / 16
    val blockDiffs = IntArray(blocksX * blocksY)

    var totalLumaDiff = 0L
    var changedPixels = 0L
    for (y in 0 until contentHeight) {
        val rowOff = y * w
        val blockRowOff = (y / 16) * blocksX
        for (x in 0 until w) {
            val idx = rowOff + x
            val a = pixelsA[idx]
            val b = pixelsB[idx]
            if (a == b) continue
            val lumaA = ((((a shr 16) and 0xFF) * 77) + (((a shr 8) and 0xFF) * 150) + ((a and 0xFF) * 29)) shr 8
            val lumaB = ((((b shr 16) and 0xFF) * 77) + (((b shr 8) and 0xFF) * 150) + ((b and 0xFF) * 29)) shr 8
            val diff = abs(lumaA - lumaB)
            totalLumaDiff += diff
            if (diff > 24) {
                changedPixels++
                blockDiffs[blockRowOff + (x / 16)]++
            }
        }
    }

    var changedBlocks = 0
    for (count in blockDiffs) {
        if (count >= 4) changedBlocks++
    }
    val meanAbsDiff = totalLumaDiff.toDouble() / totalPixels.toDouble()
    val changedRatio = changedPixels.toDouble() / totalPixels.toDouble()
    val maxAllowedBlocks = maxOf(4, (blockDiffs.size * 0.008).toInt())

    return changedRatio <= 0.0025 && meanAbsDiff <= 1.2 && changedBlocks <= maxAllowedBlocks
}

internal fun LiveCommand.approvalLabel(): String = when (this) {
    is LiveCommand.Click -> {
        val target = label.ifBlank { "($x, $y)" }
        val side = when (button) {
            "right" -> liveText("right", "rechts")
            "middle" -> liveText("middle", "midden")
            else -> liveText("left", "links")
        }
        liveText("Click $target", "Klik op $target") + " ($side × $count)"
    }
    is LiveCommand.ClickElement -> {
        val target = label.ifBlank { "#$elementId" }
        val side = when (button) {
            "right" -> liveText("right", "rechts")
            "middle" -> liveText("middle", "midden")
            else -> liveText("left", "links")
        }
        liveText("Click $target", "Klik op $target") + " ($side × $count)"
    }
    is LiveCommand.Press -> liveText("Press $chord", "Druk op $chord")
    is LiveCommand.ExcelEdit -> TaskDistiller.distillLocalCommands(listOf(this), "")
    is LiveCommand.TypeText -> liveText("Type “$text”", "Typ “$text”")
    is LiveCommand.Drag -> liveText("Drag", "Sleep") + " ($x1, $y1) → ($x2, $y2)"
    is LiveCommand.Stroke -> liveText("Draw a stroke", "Teken een lijn")
    else -> error("Unsupported approval")
}
