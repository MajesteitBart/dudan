package nl.bartvandermeeren.dudan.data

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import nl.bartvandermeeren.dudan.R

/** Device-wide appearance choice. Stable keys are independent of labels and drawable IDs. */
internal enum class ClarkAvatar(
    val key: String,
    @StringRes val label: Int,
    @DrawableRes val preview: Int,
    @DrawableRes val idle: Int = preview,
    @DrawableRes val listening: Int = idle,
    @DrawableRes val thinking: Int = idle,
    @DrawableRes val checking: Int = idle,
    @DrawableRes val ready: Int = idle,
    @DrawableRes val speaking: Int = idle,
) {
    Classic("classic", R.string.clark_classic, R.drawable.today_clark),
    Green(
        "green", R.string.clark_green, R.drawable.clark_green_preview,
        idle = R.drawable.clark_green_idle, listening = R.drawable.clark_green_listening,
        thinking = R.drawable.clark_green_thinking, checking = R.drawable.clark_green_checking,
        ready = R.drawable.clark_green_ready, speaking = R.drawable.clark_green_speaking,
    ),
    Purple(
        "purple", R.string.clark_purple, R.drawable.clark_purple_preview,
        idle = R.drawable.clark_purple_idle, listening = R.drawable.clark_purple_listening,
        thinking = R.drawable.clark_purple_thinking, checking = R.drawable.clark_purple_checking,
        ready = R.drawable.clark_purple_ready, speaking = R.drawable.clark_purple_speaking,
    );

    companion object {
        fun from(key: String?) = entries.firstOrNull { it.key == key } ?: Classic
    }

    @DrawableRes
    fun reply(work: WorkState?, unread: Boolean, sent: Boolean): Int = when (work) {
        WorkState.Approval, WorkState.Reconnecting -> checking
        WorkState.Running, WorkState.Background -> thinking
        WorkState.Stopping -> idle
        null -> when {
            unread -> ready
            sent -> listening
            else -> idle
        }
    }

    @DrawableRes
    fun header(speakingNow: Boolean, approval: Boolean, streaming: Boolean) = when {
        approval -> checking
        speakingNow -> speaking
        streaming -> thinking
        else -> idle
    }
}
