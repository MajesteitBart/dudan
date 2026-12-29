package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.data.ChatSecret
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.ui.chat.SecretDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretDraftTest {
    private val server = HermesApi.ServerConfig("https://example.test", "synthetic")
    private val chat = Conversation("one", isNew = true, loaded = true)
    private fun add(current: SecretDraft?, name: String, value: String = "sample-$name") =
        SecretDraft.attach(current, chat.sessionId, server, ChatSecret(name, value))

    @Test fun onlyWholeAssignmentsFillThePublicField() {
        assertEquals("DEMO", SecretDraft.pastedName("DEMO=example=a==", ""))
        assertNull(SecretDraft.pastedName("DEMO=example", "OTHER"))
        assertNull(SecretDraft.pastedName("DEMO=one\nSECOND=two", ""))
        assertNull(SecretDraft.pastedName("TOKEN==", ""))
        assertNull(SecretDraft.pastedName("bare-token", ""))
        assertNull(SecretDraft.pastedName("SAMPLE=SAMPLE", ""))
    }

    @Test fun chipsAreUniqueBoundedAndRemovable() {
        val one = add(null, "ONE")!!
        assertNull(add(one, "ONE"))
        assertNull(add(one, "SECOND", "ONE"))
        val four = add(add(add(one, "TWO"), "THREE"), "FOUR")!!
        assertNull(add(four, "FIVE"))
        assertEquals(listOf("ONE", "THREE", "FOUR"), four.remove("TWO")!!.names)
        assertNull(one.remove("ONE"))
        assertFalse(one.toString().contains("sample-ONE"))
    }

    @Test fun onlyAnIdleMatchingChatGetsTheValuesAndReceipt() {
        val draft = add(add(null, "FIRST"), "SECOND")!!
        for (invalid in listOf(chat.copy(sessionId = "two"), chat.copy(checkingQueue = true),
            chat.copy(activeRunId = "busy"), chat.copy(loading = true), chat.copy(loaded = false))) {
            assertFalse(draft.submit(invalid, server, "Run") { _, _ -> error("invalid chat") })
        }
        assertFalse(draft.submit(chat, server.copy(apiKey = "other"), "Run") { _, _ -> error("wrong account") })
        assertFalse(draft.submit(chat, server, "sample-FIRST") { _, _ -> error("reflected value") })
        assertFalse(draft.submit(chat, server, " ") { _, _ -> error("blank instruction") })
        assertTrue(draft.submit(chat, server, "Run") { text, entries ->
            assertEquals("Run\n\n\ud83d\udd12 FIRST, SECOND", text)
            assertEquals(listOf("FIRST", "SECOND"), entries.map { it.name })
            true
        })
    }
}
