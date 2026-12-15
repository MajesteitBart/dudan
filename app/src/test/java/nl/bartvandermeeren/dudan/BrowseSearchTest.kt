package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.ui.extras.BrowseTargets
import nl.bartvandermeeren.dudan.ui.extras.browseMatches
import org.junit.Assert.*
import org.junit.Test

class BrowseSearchTest {
    @Test
    fun keepsPartialAndMultiWordMatchesAndToleratesOneTypo() {
        assertTrue(browseMatches("texl", "Nacht op Texel"))
        assertTrue(browseMatches("Texell foto", "Texel", "Foto’s"))
        assertTrue(browseMatches("briet", "daily-brief"))
        assertTrue(browseMatches("prep me", "prep-for-meetings", null))
        assertFalse(browseMatches("textiel", "Texel"))
        assertFalse(browseMatches("texl fiets", "Wandelen op Texel"))
        assertFalse(browseMatches("vis", "vos"))
    }

    @Test
    fun historyIsBoundedDeduplicatedAndClearedWithTheAccount() {
        val targets = BrowseTargets()
        listOf("foto", "brief", "Texl", " agenda ", " BRIEF ", "").forEach(targets::record)
        assertEquals(listOf("BRIEF", "agenda", "Texl"), targets.recent.toList())
        targets.skill = "daily-brief"
        targets.clear()
        assertNull(targets.skill)
        assertTrue(targets.recent.isEmpty())
    }
}
