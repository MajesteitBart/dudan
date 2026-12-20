package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.data.ClarkAvatar
import nl.bartvandermeeren.dudan.data.WorkState
import org.junit.Assert.assertEquals
import org.junit.Test

class ClarkAvatarTest {
    @Test fun existingInstallAndUnknownPreferenceKeepClassic() {
        assertEquals(ClarkAvatar.Classic, ClarkAvatar.from(null))
        assertEquals(ClarkAvatar.Classic, ClarkAvatar.from("unknown"))
        for (avatar in ClarkAvatar.entries) assertEquals(avatar, ClarkAvatar.from(avatar.key))
        for (work in WorkState.entries) {
            assertEquals(R.drawable.today_clark, ClarkAvatar.Classic.reply(work, unread = true, sent = false))
        }
    }

    @Test fun currentWorkTakesPrecedenceOverAnEarlierReplyOrSentQuestion() {
        for (avatar in listOf(ClarkAvatar.Green, ClarkAvatar.Purple)) {
            assertEquals(avatar.checking, avatar.reply(WorkState.Approval, unread = true, sent = true))
            assertEquals(avatar.thinking, avatar.reply(WorkState.Running, unread = false, sent = true))
            assertEquals(avatar.thinking, avatar.reply(WorkState.Background, unread = true, sent = false))
            assertEquals(avatar.ready, avatar.reply(null, unread = true, sent = false))
            assertEquals(avatar.listening, avatar.reply(null, unread = false, sent = true))
            assertEquals(avatar.idle, avatar.reply(null, unread = false, sent = false))
        }
    }

    @Test fun separateArtForEachPoseAndFamily() {
        val artwork = listOf(ClarkAvatar.Green, ClarkAvatar.Purple).flatMap {
            listOf(it.preview, it.idle, it.thinking, it.checking, it.listening, it.ready, it.speaking)
        }
        assertEquals(14, artwork.distinct().size)
        val purple = ClarkAvatar.Purple
        assertEquals(R.drawable.clark_purple_speaking, purple.header(true, false, false))
        assertEquals(R.drawable.clark_purple_checking, purple.header(false, true, true))
        assertEquals(R.drawable.clark_purple_thinking, purple.header(false, false, true))
        assertEquals(R.drawable.clark_purple_idle, purple.header(false, false, false))
    }
}
