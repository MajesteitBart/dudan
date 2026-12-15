package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.ui.live.LiveDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveDraftTest {
    @Test fun onlyTheRequestedRecordingGoesToTheDraft() {
        val drafts = mutableListOf<String>()
        val draft = LiveDraft()
        assertFalse(draft.consume("normal turn"))
        draft.request("first few") { drafts += it }
        assertTrue(draft.pending)
        assertTrue(draft.consume("first few words"))
        assertFalse(draft.pending)
        assertFalse(draft.consume("next turn"))
        assertEquals(listOf("first few words"), drafts)
    }

    @Test fun failedFinalTranscriptionKeepsWhatWasOnScreen() {
        val drafts = mutableListOf<String>()
        val draft = LiveDraft()
        draft.request("zichtbare tekst") { drafts += it }
        assertTrue(draft.consume(""))
        draft.request("") { drafts += it }
        assertTrue(draft.consume("  "))
        assertEquals(listOf("zichtbare tekst"), drafts)
    }

    @Test fun cancellationReleasesTheCallback() {
        val draft = LiveDraft()
        draft.request("partial") { error("cancelled draft delivered") }
        draft.cancel()
        assertFalse(draft.pending)
        assertFalse(draft.consume("later"))
    }
}
