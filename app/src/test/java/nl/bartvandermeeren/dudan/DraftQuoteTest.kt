package nl.bartvandermeeren.dudan

import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import nl.bartvandermeeren.dudan.ui.chat.CiteKey
import nl.bartvandermeeren.dudan.ui.chat.NewChatKey
import nl.bartvandermeeren.dudan.ui.chat.MessageReplies
import nl.bartvandermeeren.dudan.ui.chat.ReplySource
import nl.bartvandermeeren.dudan.ui.chat.SavedReply
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.MessageQuote
import nl.bartvandermeeren.dudan.ui.chat.QuoteSelectionMenu
import nl.bartvandermeeren.dudan.ui.chat.copyThenCite
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.ui.chat.DraftQuote
import nl.bartvandermeeren.dudan.ui.chat.LegacyCitation
import nl.bartvandermeeren.dudan.voice.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftQuoteTest {
    @Test fun recognizesOnlyLabelledCitationsWithoutChangingTheStoredReply() {
        val quote = DraftQuote("one", "**Friday**\nSecond line")
        for (label in listOf("Reply", "Antwoord")) {
            val text = quote.withReply("Yes!\n\nMore", "Note", label)
            assertEquals(LegacyCitation(quote.excerpt, "Yes!\n\nMore"), LegacyCitation.parse(text))
        }
        assertEquals(null, LegacyCitation.parse("> 4\n\nUnrelated"))
        assertEquals(null, LegacyCitation.parse("> Friday\nOther text\n\nReply: Ok"))
        assertEquals(null, LegacyCitation.parse("Review\n\nReply: Ok"))
    }

    @Test fun copyAndCiteLeadEveryToolbarRefreshWithoutDroppingExternalActions() {
        val copy = TextContextMenuItem(TextContextMenuKeys.CopyKey, "Kopi\u00ebren") {}
        val cite = TextContextMenuItem(CiteKey, "Citeren") {}
        val selectAll = TextContextMenuItem(TextContextMenuKeys.SelectAllKey, "Alles selecteren") {}
        val external = List(48) { TextContextMenuItem(Any(), if (it % 2 == 0) "Copy" else "Citeren") {} }
        val original = TextContextMenuData(external.take(3) + copy + selectAll + external.drop(3) + cite)
        val sorted = original.copyThenCite()
        val expected = listOf(copy, cite) + external.take(3) + selectAll + external.drop(3)
        assertEquals(expected, sorted.components)
        assertEquals(expected, sorted.copyThenCite().components)
        val newChat = TextContextMenuItem(NewChatKey, "Nieuwe chat") {}
        val withReplies = TextContextMenuData(listOf(newChat) + original.components).copyThenCite()
        assertEquals(listOf(copy, cite, newChat) + expected.drop(2), withReplies.components)
        assertEquals(withReplies.components, withReplies.copyThenCite().components)
        val otherMenu = TextContextMenuData(listOf(copy, selectAll) + external)
        assertSame(otherMenu, otherMenu.copyThenCite())
    }

    @Test fun citeRedirectsOnlyItsOwnCopyAndKeepsTheOriginalActions() {
        val menu = QuoteSelectionMenu()
        val session = object : TextContextMenuSession { override fun close() {} }
        var clipboard = "existing"
        var selected = "17 October"
        var excerpt = ""
        val copy = TextContextMenuItem(TextContextMenuKeys.CopyKey, "Kopi\u00ebren") {
            val receive = menu.takeReceiver()
            if (receive == null) clipboard = selected else receive(selected)
        }
        assertTrue(menu.keep(copy))
        assertTrue(menu.keep(TextContextMenuItem(TextContextMenuKeys.SelectAllKey, "Select all") { error("wrong action") }))
        menu.cite(session) { excerpt = it }
        assertEquals("17 October", excerpt)
        assertEquals("existing", clipboard)
        selected = "next selection"
        copy.onClick(session)
        assertEquals("next selection", clipboard)
        assertEquals("17 October", excerpt)
    }

    @Test fun keepsVisibleSelectionSeparateFromContextCommentAndReply() {
        val visible = SpeechText.fromMarkdown("- **Dates**: Schools close on **17 October**. Classes resume later.")
        val quote = DraftQuote.from("original", "Schools close on 17 October.", visible)
        assertEquals("Dates: ", quote.before)
        assertEquals(" Classes resume later.", quote.after)
        assertEquals("> Schools close on 17 October.", quote.withReply("", "Comment", "Reply"))
        assertEquals("> Schools close on 17 October.\n\nOpmerking: Check dit\n\nAntwoord: Wanneer?",
            quote.copy(comment = "Check dit").withReply("Wanneer?", "Opmerking", "Antwoord"))
    }

    @Test fun attachmentNameTravelsWithTheQuoteButNotTheCopiedPassage() {
        val quote = DraftQuote.from("answer", "Friday", "Due Friday").copy(fileName = "AGENTS.md")
        assertEquals("answer", quote.messageId)
        assertEquals("Friday", quote.excerpt)
        assertEquals("> AGENTS.md\n> Friday\n\nAntwoord: Akkoord", quote.withReply("Akkoord", "Opmerking", "Antwoord"))
    }

    @Test fun neverGuessesContextForDuplicatesOrReformatsSelection() {
        for (text in listOf("two two", "one")) {
            assertEquals(DraftQuote("id", "two"), DraftQuote.from("id", "two", text))
        }
        val excerpt = "  a  b\n\n\uD83C\uDFA7\tlink "
        assertEquals(">   a  b\n> \n> \uD83C\uDFA7\tlink \n\nReply: ok",
            DraftQuote("id", excerpt).withReply("ok", "Comment", "Reply"))
        val bounded = DraftQuote.from("id", "x", "abc ".repeat(100) + "x" + " def".repeat(100))
        assertTrue(bounded.before.length <= 81 && bounded.after.length <= 81)
    }

    @Test fun replyActionsUseStableSourceIdentityAndNeverInsertTheSelectionIntoTheInstruction() {
        val text = "Approve **one** item with \$example. Other topic: Friday."
        val row = UiMessage("temporary", Role.Assistant, text, serverId = "row:4")
        assertEquals(null, ReplySource.forMessage(false, "morning", row))
        assertEquals(null, ReplySource.forMessage(true, "morning", row.copy(serverId = null)))
        assertEquals(null, ReplySource.forMessage(true, "morning", row.copy(state = MessageState.Streaming)))
        val source = checkNotNull(ReplySource.forMessage(true, "morning", row))
        val choices = mutableListOf<Pair<DraftQuote, Boolean>>()
        val actions = MessageReplies(source) { draft, fresh -> choices += draft to fresh }
        actions.select("one item with \$example", SpeechText.fromMarkdown(text), true)
        actions.whole(false)
        val (selected, newChat) = choices.first()
        assertTrue(newChat)
        assertEquals("temporary", selected.messageId)
        assertEquals(MessageQuote("morning", "row:4", "one item with \$example"), selected.reference)
        assertEquals("Which item?", selected.withReply("Which item?", "Comment", "Reply"))
        assertEquals("Only this\n\nWhy?", selected.copy(comment = "Only this").withReply("Why?", "Comment", "Reply"))
        assertEquals(false, choices.last().second)
        assertEquals(MessageQuote("morning", "row:4", text, whole = true), choices.last().first.reference)
    }

    @Test fun encryptedDraftPayloadOnlyRestoresAfterRecheckingTheSameVisibleSource() {
        val original = UiMessage("old-local-id", Role.Assistant, "First task. Second task.", serverId = "brief-1")
        val source = checkNotNull(ReplySource.forMessage(true, "morning", original))
        val selected = source.selection("First task", original.text).copy(comment = "For review")
        val encoded = SavedReply.encode("morning", selected)
        val saved = checkNotNull(SavedReply.decode(encoded))
        val restored = checkNotNull(saved.restore("morning", original.copy(id = "fresh-local-id")))
        assertEquals("fresh-local-id", restored.messageId)
        assertEquals(selected.reference, restored.reference)
        assertEquals("For review", restored.comment)
        assertEquals(null, saved.restore("morning", null))
        assertEquals(null, saved.restore("morning", original.copy(text = "Second task.")))
        assertEquals(null, saved.restore("another", original))
        assertEquals(null, SavedReply.decode("bad data"))
        assertEquals("", SavedReply.encode("unsent", selected))
        assertEquals("", SavedReply.encode("morning", null))
    }

    @Test fun duplicateRenderedExcerptsAskForMoreContextAndNeverBecomeWholeReplies() {
        val row = UiMessage("local", Role.Assistant, "**One** task. One decision.", serverId = "brief-1")
        val source = checkNotNull(ReplySource.forMessage(true, "morning", row))
        val visible = SpeechText.fromMarkdown(row.text)
        val duplicate = source.selection("One", visible)
        assertTrue(duplicate.ambiguous)
        assertEquals(MessageQuote("morning", "brief-1", "One"), duplicate.reference)
        assertEquals(false, source.selection("One decision", visible).ambiguous)
        assertEquals(true, source.whole().reference?.whole)

        val old = row.copy(role = Role.User, text = "> On Friday?\n\nReply: Friday works.")
        val oldSource = checkNotNull(ReplySource.forMessage(true, "morning", old))
        assertTrue(oldSource.selection("Friday", old.text).ambiguous)
    }

    @Test fun queuedAndSteeredQuotesKeepTheirTextWithoutRequestingQuotedSkills() {
        val skills = listOf("example", "actual").map { SkillInfo(it, "", "") }
        val quote = DraftQuote("id", "\$example\ntry \$example")
        val body = quote.withReply("use \$actual", "Comment", "Reply")
        val queued = FollowUpQueue().enqueue("a", "first").enqueue("b", body)
        val steer = queued.beginSteer("b", "run")!!
        assertEquals(body, steer.items.last().text)
        val batch = steer.steerRefused("b").drain()!!.second.text
        assertEquals("first\n$body", batch)
        assertEquals(listOf("actual"), SkillTags.find(batch, skills))
        assertEquals(listOf("\$actual"), SkillTags.ranges(batch, setOf("example", "actual")).map { batch.substring(it) })
        assertEquals(emptyList<String>(), SkillTags.find(quote.withReply("", "", ""), skills))
    }
}
