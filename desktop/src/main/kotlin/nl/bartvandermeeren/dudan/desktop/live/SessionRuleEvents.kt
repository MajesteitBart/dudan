package nl.bartvandermeeren.dudan.desktop.live

/** A listener belongs to one microphone connection. A replaced rule gets a fresh detector. */
internal class SnapListener(
    private val current: () -> LiveRule?,
    private val detected: (LiveRule) -> Unit,
) : (ByteArray) -> Unit {
    private var rule: LiveRule? = null
    private var detector: SoundTrigger? = null

    override fun invoke(frame: ByteArray) {
        val active = current()
        if (active !== rule) {
            rule = active
            detector = active?.let { SoundTrigger(it.sensitivity) }
        }
        if (active != null && detector?.feed(frame) == true) detected(active)
    }
}

/** Existing notifications and later re-emissions of the same reply are not new events. */
internal class SessionReplyEvents(initial: List<LiveClarkNotification>) {
    private val seen = initial.mapTo(mutableSetOf()) { it.id }

    fun newReplies(list: List<LiveClarkNotification>): List<LiveClarkNotification> =
        list.filter { it.kind == LiveClarkNotificationKind.Reply && seen.add(it.id) }
}

internal fun ConversationState.acceptsRuleEvent() =
    active && connected && !localOnly && !paused && sharing && thinking == 0 && pendingQuestion.isBlank()
