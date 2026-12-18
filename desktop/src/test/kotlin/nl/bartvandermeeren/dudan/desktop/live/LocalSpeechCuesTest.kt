package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalSpeechCuesTest {
    @Test fun onlyExplicitFirstCountsAreLimits() {
        assertEquals(2, liveCountChange("Actually, just the first two."))
        assertEquals(2, liveCountChange("Nee, wacht even. Alleen de eerste twee."))
        assertEquals(1, liveCountChange("Wacht even, de eerste één!"))
        assertEquals(3, liveCountChange("Only the first 3."))
        assertEquals(4, liveCountChange(" De eerste vier "))
        assertEquals(5, liveCountChange("Alleen de eerste vijf."))
        for (text in listOf(
            "two", "first", "the first -2", "first 0", "first .2", "first 2.5", "first 2 or 3",
            "the last two", "latest 3", "de laatste twee", "niet de eerste twee",
            "the first two?", "Type: just the first two.", "I liked the first two.",
            "Only the first two. Send it.", "Actually", "Nee, wacht even.", "No, that's fine.",
        )) assertNull(text, liveCountChange(text))
    }

    private val speech = ByteArray(FRAME_BYTES) { if (it % 2 == 0) 0 else -8 }
    private val silence = ByteArray(FRAME_BYTES)
    private fun LocalSpeechCues.phrase(frames: Int = 10) {
        repeat(frames) { feed(speech) }
        repeat(6) { feed(silence) }
    }

    // Block a decode deterministically while the capture thread keeps feeding audio.
    private class Probe : LocalCueDecoder {
        val audio = LinkedBlockingQueue<FloatArray>()
        val answer = LinkedBlockingQueue<String>()
        val cues = LinkedBlockingQueue<String>()
        val released = CountDownLatch(1)
        val listener = LocalSpeechCues({ this }, { cues.add(it) })
        override fun decode(samples: FloatArray): String {
            if (samples.all { it == 0f }) return "Stop!" // warm-up must be ignored
            audio.add(samples)
            return checkNotNull(answer.poll(5, TimeUnit.SECONDS))
        }
        override fun close() = released.countDown()
        fun nextAudio() = checkNotNull(audio.poll(5, TimeUnit.SECONDS))
        fun nextCue() = checkNotNull(cues.poll(5, TimeUnit.SECONDS))
    }

    @Test fun settlingKeepsContextAcrossMultiplePausesAndDeduplicatesRepeatedHypotheses() {
        val p = Probe()
        p.listener.use {
            it.start()
            it.start()
            it.phrase()
            val prefix = p.nextAudio()
            assertEquals(-0.0625f, prefix.first(), 0f)
            p.answer.add("  Nee, wacht even.  ")
            assertEquals("Nee, wacht even.", p.nextCue())

            it.phrase()
            p.answer.add("Nee, wacht even.")
            assertTrue(p.nextAudio().size > prefix.size)
            it.phrase()
            p.answer.add("Nee, wacht even. Alleen de eerste twee.")
            p.nextAudio()
            assertEquals("Nee, wacht even. Alleen de eerste twee.", p.nextCue())
            repeat(40) { _ -> it.feed(silence) }
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
        assertTrue(p.audio.isEmpty())
        assertTrue(p.cues.isEmpty())
    }

    @Test fun discardSuppressesInFlightAndKeepsOnlyTheNewestWaitingPrefix() {
        val p = Probe()
        p.listener.use {
            it.start()
            it.phrase()
            p.nextAudio()
            it.phrase()
            it.reset()
            it.phrase()
            it.phrase()
            p.answer.add("Stop.")
            assertEquals(20 * FRAME_BYTES / 2, p.nextAudio().count { sample -> sample != 0f })
            p.answer.add("Actually, just the first two.")
            assertEquals("Actually, just the first two.", p.nextCue())
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
    }

    @Test fun silenceClicksAndLongDictationNeverDecodeAnIsolatedTail() {
        val p = Probe()
        p.listener.use {
            it.start()
            it.phrase(2)
            repeat(40) { _ -> it.feed(silence) }
            it.phrase(400)
            it.phrase()
            repeat(40) { _ -> it.feed(silence) }
            it.phrase()
            p.answer.add("Stop!")
            assertEquals(10 * FRAME_BYTES / 2, p.nextAudio().count { sample -> sample != 0f })
            assertEquals("Stop!", p.nextCue())
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
    }

    @Test fun correctionAfterLongRequestHasItsOwnPrefix() {
        val p = Probe()
        p.listener.use {
            it.start()
            it.phrase(330)
            repeat(16) { _ -> it.feed(silence) } // 440 ms pause between requests
            it.phrase()
            p.answer.add("Actually, just the first two.")
            assertEquals(10 * FRAME_BYTES / 2, p.nextAudio().count { sample -> sample != 0f })
            assertEquals("Actually, just the first two.", p.nextCue())
        }
    }

    @Test fun theDecisionLayerReceivesUnabridgedObservationsAndCloseDoesNotWaitForNativeDecode() {
        val p = Probe()
        p.listener.use {
            it.start()
            for (text in listOf(
                "Type stop.", "No, that's fine.", "Actually.", "Open Notepad.",
                "No, wait. Show me only the first 3.", "Toon de eerste vier.", "Houd alleen de eerste vijf.",
                "Please leave those tabs alone.", "Tel de cijfers op maar laat dit open.",
            )) {
                it.phrase()
                p.nextAudio()
                p.answer.add(text)
                assertEquals(text, p.nextCue())
                assertFalse(BilingualClauseAnalyzer.isInterruptionCue(text))
                assertNull(liveCountChange(text))
                repeat(40) { _ -> it.feed(silence) }
            }
            it.phrase()
            p.nextAudio()
        }
        assertEquals(1L, p.released.count)
        p.answer.add("Stop!")
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
        assertTrue(p.cues.isEmpty())
    }

    @Test fun nextUtteranceSupersedesSlowRecognition() {
        val p = Probe()
        p.listener.use {
            it.start()
            it.phrase()
            p.nextAudio()
            repeat(40) { _ -> it.feed(silence) }
            it.phrase()
            p.answer.add("Stop.")
            p.nextAudio()
            p.answer.add("Hold on!")
            assertEquals("Hold on!", p.nextCue())
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
    }

    @Test fun missingModelDisablesOnlyTheOptionalListener() {
        val status = LinkedBlockingQueue<String>()
        LocalSpeechCues(File("missing-cue-model"), { fail(it) }, { status.add(it) }).use {
            it.start()
            assertEquals("unavailable", status.poll(5, TimeUnit.SECONDS))
            it.phrase()
        }
    }
}
