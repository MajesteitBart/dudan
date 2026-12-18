package nl.bartvandermeeren.dudan.desktop.live

import nl.bartvandermeeren.dudan.desktop.liveText
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskDistillerTest {
    @Test
    fun usesTheRequestAfterASpokenIntroduction() {
        assertEquals(
            "Tekening van een boot",
            TaskDistiller.distill("Oké, we gaan beginnen. Ik wil dat je een tekening maakt van een boot."),
        )
        assertEquals("De browser openen", TaskDistiller.distill("Good news! Laten we even de browser openen."))
        assertEquals("Open github", TaskDistiller.distill("Here we go. Hey, Dudan, could you please open github? Thanks!"))
        assertEquals("Draw a boat", TaskDistiller.distill("Nou, let’s draw a boat."))
    }

    @Test
    fun keepsPoliteRequestsShortAndTargetedDictationPrivate() {
        assertEquals("Kladblok openen", TaskDistiller.distill("Zou jij Kladblok even willen openen?"))
        assertEquals("Open outlook", TaskDistiller.distill("Will you please open outlook for me?"))
        for (text in listOf(
            "Type hello world in Notepad", "Typ hallo in Kladblok", "Type Hi. Call me tomorrow.",
            "Open Word and type Hi", "Open Kladblok en typ hallo",
        )) {
            assertEquals(text, liveText("Type text", "Tekst typen"), TaskDistiller.distill(text))
        }
    }

    @Test
    fun showsOnlyTheLatestCorrectionEvenWhenEarlierStepsAreComplete() {
        val memory = LiveMemory()
        memory.steer("start", "Draw a boat")
        memory.steer("correct", "Make it blue")
        memory.operator("Drew a blue boat")
        val next = checkNotNull(memory.steer("correct", "Kan je even uitzoomen nu?"))
        assertEquals("Uitzoomen", TaskDistiller.distill(next.instruction))
        val revised = checkNotNull(memory.steer("correct", "Actually, move it left."))
        assertEquals("Move it left", TaskDistiller.distill(revised.instruction))
    }

    @Test
    fun usesNeutralStatusForFillerIncompleteOrLongSpeech() {
        val working = liveText("Working…", "Bezig…")
        for (utterance in listOf(
            "Ehm, oké.", "Kun je even...", "Could you open the", "We are back.", "Ik wil dat je",
            "Please make a detailed drawing of the whole harbor",
            "Keep unfinished parts of: Draw a boat\nCorrection: Laten we\nAlready done: Drew hull",
        )) {
            assertEquals(utterance, working, TaskDistiller.distill(utterance))
        }
    }

    @Test
    fun localActionsNameTheEffectAndKeepDictationOutOfTheTitle() {
        fun title(command: LiveCommand) = TaskDistiller.distillLocalCommands(listOf(command), "")
        assertEquals(liveText("Zoom out", "Uitzoomen"), title(LiveCommand.Press("ctrl+minus")))
        assertEquals(liveText("Type text", "Tekst typen"), title(LiveCommand.TypeText("Test sentence")))
        assertEquals(liveText("Move Mail left", "Mail links zetten"), title(LiveCommand.ArrangeWindow("left", "Mail")))
    }

    @Test
    fun explicitTitlesPreserveWordsThatWouldBeFillersInSpeech() {
        assertEquals("Dudan Live openen", TaskDistiller.formatTitle("Dudan Live openen"))
        assertEquals("Open github", TaskDistiller.formatTitle("open\n github."))
    }
}
