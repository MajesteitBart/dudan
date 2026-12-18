package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveResearchTest {
    private val cards = (1..3).map {
        ResearchCard("Item $it", "Example", "https://example.test/$it", "photo-$it", engines = listOf("1.6"))
    }

    private fun TestScope.research(
        block: suspend (ResearchGoal) -> Unit = {},
    ) = LiveResearch(this, object : ResearchEngine {
        override suspend fun collect(goal: ResearchGoal, progress: (ResearchPanel) -> Unit): ResearchPanel {
            progress(goal.emptyPanel().copy(title = goal.text))
            block(goal)
            return goal.emptyPanel().copy(title = goal.text, items = cards, busy = false)
        }
    }, { true }, worker = StandardTestDispatcher(testScheduler), now = { testScheduler.currentTime })

    @Test fun splitDutchQuestionRetainsSubjectAndAdjustsExistingCards() = runTest {
        val goals = mutableListOf<ResearchGoal>()
        val r = research { goals += it }
        assertFalse(r.accept("Ga naar Wikipedia."))
        assertTrue(r.accept("En zoek de eerste drie generaties van de Volkswagen Golf variant."))
        runCurrent()
        assertTrue(r.accept("Geef me per model de bouwjaren"))
        assertTrue(r.accept("In voorbeeld van een motor en een foto."))
        assertTrue(r.accept("Nee, wacht even."))
        assertTrue(r.panel.value!!.paused)
        assertTrue(r.cue("Alleen de eerste twee."))
        assertTrue(r.accept("Alleen de eerste twee. Houd de foto's en de motoren erbij."))
        runCurrent()
        assertTrue(r.accept("How the foto's en de motoren erbij."))
        assertEquals(1, goals.size)
        assertEquals(ResearchSource.Wikipedia, goals.single().source)
        assertTrue(goals.single().dutch)
        assertEquals(cards.take(2), r.panel.value!!.items)
        assertFalse(r.panel.value!!.busy)
        assertFalse(r.panel.value!!.paused)
    }

    @Test fun aLaterFragmentSuppliesTheMissingTopic() = runTest {
        val r = research()
        assertTrue(r.accept("Go to Wikipedia and get pictures and short summaries"))
        assertTrue(r.accept("Of the first three Volkswagen Golf variant generations."))
        runCurrent()
        assertTrue(r.accept("Give me their model names."))
        assertTrue(r.accept("Years and an example engine for each."))
        assertTrue(r.accept("Actually, just the first two."))
        assertTrue(r.accept("Keep the pictures and the engine details."))
        val result = r.panel.value!!
        assertEquals(cards.take(2), result.items)
        assertTrue(result.title.contains("Volkswagen Golf variant"))
        assertTrue(result.title.contains("pictures"))
        assertTrue(r.accept("Stop."))
        assertNull(r.panel.value)
    }

    @Test fun aPartialMayBeWithdrawnAndNeverSwallowsDictationOrAssignments() = runTest {
        val r = research()
        val words = "Go to YouTube and find three videos about a glass floor."
        assertTrue(r.preview(5, words, words))
        runCurrent()
        assertNotNull(r.panel.value)
        assertFalse(r.accept("Type go to YouTube and find three videos about a glass floor.", 5))
        assertNull(r.panel.value)
        for (phrase in listOf(
            "Clark, find me videos on YouTube", "Open the YouTube settings", "Open another program",
            "Find videos on YouTube and send them to Peter", "Don't search Wikipedia for this",
        )) assertFalse(phrase, r.accept(phrase))
        assertTrue(r.accept(words))
        runCurrent()
        assertFalse(r.accept("Type the first two"))
        assertFalse(r.accept("No that's fine."))
        assertFalse(r.accept("Ik wil de eerste link openen."))
        assertFalse(r.accept("I want the second tab."))
        assertFalse(r.accept("Alleen het tweede tabblad openen."))
        assertEquals(cards, r.panel.value!!.items)
    }

    @Test fun staleRepliesCannotReplaceANewSearchOrReopenClosedPanel() = runTest {
        val blocked = CompletableDeferred<Unit>()
        val r = research { goal -> if (goal.source == ResearchSource.YouTube) withContext(NonCancellable) { blocked.await() } }
        assertTrue(r.accept("Ga naar YouTube en zoek drie video's over vloerafwerking."))
        runCurrent()
        assertTrue(r.working)
        assertTrue(r.accept("Find a history of trains on Wikipedia."))
        runCurrent()
        blocked.complete(Unit)
        runCurrent()
        assertEquals("Wikipedia", r.panel.value!!.source)
        assertEquals(cards, r.panel.value!!.items)
        r.dismiss()
        assertFalse(r.accept("Only the first two"))
        assertNull(r.panel.value)
    }

    @Test fun sameSourceRevisionPreservesExclusionsAndRequirements() = runTest {
        val r = research()
        assertTrue(r.accept("Ga naar YouTube en zoek drie video's over infinity mirrors in de vloer."))
        assertTrue(r.accept("Geen tafels of muren."))
        assertTrue(r.accept("Ik wil een installatie en een test zien. Geef per video de link en een korte uitleg."))
        runCurrent()
        val result = r.panel.value!!
        assertTrue(result.title.contains("in de vloer"))
        assertTrue(result.title.contains("Geen tafels"))
        assertTrue(result.title.contains("installatie"))
        assertEquals("YouTube", result.source)
    }

    @Test fun combinedFinalDoesNotPauseOldSourceOrRestartPreparedSearch() = runTest {
        val goals = mutableListOf<ResearchGoal>()
        val r = research { goals += it }
        assertTrue(r.accept("Find videos of deserts on YouTube."))
        runCurrent()
        val words = "Ga naar Wikipedia en zoek de eerste drie generaties van de Volkswagen Golf variant."
        assertTrue(r.preview(2, words, words))
        runCurrent()
        assertEquals("Wikipedia", r.panel.value!!.source)
        val add = "$words Geef me per model de bouwjaren, een voorbeeld van een motor en een foto."
        assertTrue(r.preview(2, add, add))
        assertTrue(r.cue("Nee, wacht even."))
        assertTrue(r.accept("$add Nee, wacht even", 2))
        assertTrue(r.panel.value!!.paused)
        assertTrue(r.accept("Alleen de eerste twee. Hou de foto's en de motoren erbij.", 3))
        runCurrent()
        assertEquals(2, goals.size)
        assertEquals(cards.take(2), r.panel.value!!.items)
        assertEquals("Wikipedia", r.panel.value!!.source)
        assertFalse(r.panel.value!!.paused)
    }

    @Test fun incrementalRequirementsStartBeforeTheFinalAndKeepTheLastResultVisible() = runTest {
        val wait = CompletableDeferred<Unit>()
        val calls = mutableListOf<ResearchGoal>()
        val r = research {
            calls.add(it)
            if (it.text.contains("test")) wait.await()
        }
        val subject = "Go to YouTube and find three videos about a glass floor."
        assertTrue(r.preview(1, subject, subject))
        runCurrent()
        val addition = "$subject Include an installation and a test."
        assertTrue(r.preview(1, addition, addition))
        runCurrent()
        assertTrue(r.working)
        assertEquals(cards, r.panel.value!!.items)
        assertTrue(r.accept("$addition Give me the links and say what each shows.", 1))
        assertEquals(2, calls.size)
        assertTrue(calls.last().text.contains("glass floor"))
        wait.complete(Unit)
        runCurrent()
        assertFalse(r.working)
        assertEquals(2, calls.size)
    }

    @Test fun narrowingDuringSearchAlsoAppliesToLateSummaries() = runTest {
        val finish = CompletableDeferred<Unit>()
        val r = research { finish.await() }
        assertTrue(r.accept("Search Wikipedia for three varieties of lavender"))
        runCurrent()
        assertTrue(r.cue("Actually, just the first two."))
        finish.complete(Unit)
        runCurrent()
        assertEquals(cards.take(2), r.panel.value!!.items)
    }

    @Test fun bareNavigationWithPrivateScreenCanContinueAsPublicResearch() = runTest {
        val r = research()
        assertTrue(r.accept("Ga naar Wikipedia.", allowNavigation = false))
        assertFalse(r.working)
        assertTrue(r.accept("En zoek historische gebouwen in Den Haag.", allowNavigation = false))
        runCurrent()
        assertEquals(cards, r.panel.value!!.items)
        assertFalse(r.accept("Open Kladblok"))
    }
}
