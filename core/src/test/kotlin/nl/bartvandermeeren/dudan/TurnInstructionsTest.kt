package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.chat.TurnInstructions
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.chat.TurnOrigin.Surface
import nl.bartvandermeeren.dudan.openui.OpenUiPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnInstructionsTest {
    @Test
    fun appTurnsSayTheUserIsOnTheirPhoneAndThatMarkdownRenders() {
        val text = TurnInstructions.context(TurnOrigin(), phoneControl = false)
        assertTrue(text, text.startsWith("The user is talking to you through dudan, the chat app on their Android phone."))
        assertTrue(text, text.contains("dudan renders Markdown"))
        assertFalse(text, text.contains("read aloud"))
        assertFalse(text, text.contains("side button"))
        assertFalse(text, text.contains("screenshot"))
    }

    @Test
    fun spokenTurnsAskForRepliesThatCanBeHeardInsteadOfMarkdown() {
        listOf(TurnOrigin(Surface.Assistant, spoken = true), TurnOrigin(Surface.Live, spoken = true)).forEach { origin ->
            val text = TurnInstructions.context(origin, phoneControl = false)
            assertTrue(text, text.contains("Your reply is read aloud"))
            assertFalse(text, text.contains("Markdown"))
        }
        assertTrue(TurnInstructions.context(TurnOrigin(Surface.Live, spoken = true), phoneControl = false).contains("Live mode"))
    }

    @Test
    fun spokenTurnsAskForTheReplyInTheSpeechLanguage() {
        val spoken = TurnInstructions.context(TurnOrigin(Surface.Assistant, spoken = true), phoneControl = false, speechLanguage = "nl_NL")
        assertTrue(spoken, spoken.contains("They speak Dutch to you, so answer in Dutch"))
        // Typed turns, and no setting: nothing about the language.
        val typed = TurnInstructions.context(TurnOrigin(Surface.Assistant), phoneControl = false, speechLanguage = "nl-NL")
        assertFalse(typed, typed.contains("answer in"))
        val automatic = TurnInstructions.context(TurnOrigin(Surface.Live, spoken = true), phoneControl = false, speechLanguage = "")
        assertFalse(automatic, automatic.contains("answer in"))
    }

    @Test
    fun assistantTurnsMentionTheSideButtonAndAnAttachedScreenshot() {
        val text = TurnInstructions.context(TurnOrigin(Surface.Assistant, screenshot = true), phoneControl = false)
        assertTrue(text, text.contains("with the side button"))
        assertTrue(text, text.contains("screenshot of their screen"))
        // Typed in the overlay: shown, not read aloud.
        assertTrue(text, text.contains("dudan renders Markdown"))
    }

    @Test
    fun phoneControlPointsTheAgentAtThePhoneToolsOrAtTheSetting() {
        val on = TurnInstructions.context(TurnOrigin(), phoneControl = true)
        assertTrue(on, on.contains("act on this same phone"))
        listOf("open_app", "list_apps", "open_link", "set_timer", "set_alarm", "media", "phone_status").forEach {
            assertTrue(it, on.contains(it))
        }
        val off = TurnInstructions.context(TurnOrigin(), phoneControl = false)
        assertFalse(off, off.contains("set_timer"))
        assertTrue(off, off.contains("turn on Phone control"))
        // Unknown, as for reviews: nothing about the phone tools either way.
        val neither = TurnInstructions.context(TurnOrigin(), phoneControl = null)
        assertFalse(neither, neither.contains("set_timer") || neither.contains("Phone control"))
    }

    @Test
    fun desktopTurnsSayTheUserIsOnTheirPcAndNeverMentionThePhone() {
        val app = TurnInstructions.context(TurnOrigin(device = TurnOrigin.Device.Desktop), phoneControl = true)
        assertTrue(app, app.startsWith("The user is talking to you through dudan, the chat app on their Windows PC."))
        assertTrue(app, app.contains("dudan renders Markdown"))
        val quick = TurnInstructions.context(TurnOrigin(Surface.Assistant, screenshot = true, device = TurnOrigin.Device.Desktop), phoneControl = false)
        assertTrue(quick, quick.contains("with a keyboard shortcut"))
        assertTrue(quick, quick.contains("screenshot of their screen"))
        listOf(app, quick).forEach { text ->
            assertFalse(text, text.contains("phone", ignoreCase = true) || text.contains("side button"))
        }
    }

    @Test
    fun aDesktopTurnFromAMacSaysMacAndChangesNothingElse() {
        val origin = TurnOrigin(device = TurnOrigin.Device.Desktop)
        val mac = TurnInstructions.build(origin, phoneControl = false, richReplies = true, computer = "Mac")
        assertTrue(mac, mac.contains("The user is talking to you through dudan, the chat app on their Mac."))
        assertEquals(TurnInstructions.build(origin, phoneControl = false, richReplies = true), mac.replace("their Mac.", "their Windows PC."))
        // The phone never says what a computer is called.
        assertEquals(TurnInstructions.context(TurnOrigin(), phoneControl = true), TurnInstructions.context(TurnOrigin(), phoneControl = true, computer = "Mac"))
    }

    @Test
    fun theOpenUiPromptComesFirstAndUnchangedSoItStaysCached() {
        val shown = TurnInstructions.build(TurnOrigin(), phoneControl = true, richReplies = true)
        assertTrue(shown.startsWith(OpenUiPrompt.instructions + "\n\n## This turn\n\n"))
        assertTrue(shown.endsWith(TurnInstructions.context(TurnOrigin(), phoneControl = true)))
        // Rich replies off: only the turn's context.
        assertEquals(
            "## This turn\n\n" + TurnInstructions.context(TurnOrigin(), phoneControl = true),
            TurnInstructions.build(TurnOrigin(), phoneControl = true, richReplies = false),
        )
    }

    @Test
    fun repliesThatAreReadAloudGetNoOpenUiPrompt() {
        val spoken = TurnOrigin(Surface.Live, spoken = true)
        val text = TurnInstructions.build(spoken, phoneControl = false, richReplies = true)
        assertFalse(text, text.contains("openui-lang"))
        assertEquals("## This turn\n\n" + TurnInstructions.context(spoken, phoneControl = false), text)
    }
}
