package nl.bartvandermeeren.dudan.desktop.live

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
    val code: Int = java.security.SecureRandom().nextInt(9000) + 1000,
)

internal class LiveApprovals {
    private var nextId = 0L
    private val state = MutableStateFlow<LiveApproval?>(null)
    val pending = state.asStateFlow()
    private var answer: CompletableDeferred<Boolean>? = null

    suspend fun ask(
        detail: String,
        frame: HelperFrame?,
        timeout: Long,
        target: Pair<Int, Int>? = null,
    ): Boolean {
        val result = CompletableDeferred<Boolean>()
        val previous = synchronized(this) {
            val old = answer
            answer = result
            state.value = LiveApproval(++nextId, detail, frame, target)
            old
        }
        previous?.complete(false)
        return try {
            withTimeoutOrNull(timeout) { result.await() } == true
        } finally {
            synchronized(this) { if (answer === result) detach() }
        }
    }

    // Completing a deferred can immediately resume a caller that asks for another approval.
    private fun detach(): CompletableDeferred<Boolean>? {
        val old = answer
        answer = null
        state.value = null
        return old
    }

    fun respond(id: Long, allow: Boolean) {
        synchronized(this) {
            if (state.value?.id != id) return
            detach()
        }?.complete(allow)
    }

    fun invalidate() {
        synchronized(this) { detach() }?.complete(false)
    }
}

internal fun LiveCommand.requiresLiveApproval(forceRisky: Boolean) = when (this) {
    is LiveCommand.Click -> forceRisky || risky || label.isBlank() || CommandDslParser.isRiskyLabel(label)
    is LiveCommand.Press -> forceRisky || risky || chord.lowercase().split('+').any {
        it in setOf("enter", "return", "del", "delete", "space", "f4")
    }
    is LiveCommand.Drag -> true
    is LiveCommand.TypeText -> forceRisky || '\n' in text || '\r' in text
    else -> false
}

internal fun HelperFrame.sameApprovalTarget(other: HelperFrame) =
    sameTargetAs(other) && jpegB64.isNotBlank() && jpegB64 == other.jpegB64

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
    is LiveCommand.Press -> liveText("Press $chord", "Druk op $chord")
    is LiveCommand.TypeText -> liveText("Type “$text”", "Typ “$text”")
    is LiveCommand.Drag -> liveText("Drag", "Sleep") + " ($x1, $y1) → ($x2, $y2)"
    else -> error("Unsupported approval")
}
