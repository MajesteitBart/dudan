package nl.bartvandermeeren.dudan.desktop.live

import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalRealtimeSpeechTest {
    @Test fun nonStreamingAudioAdaptsToEarlierPausesWithoutClippingTheNextWord() {
        val vad = VoiceActivityDetector()
        val voiced = ByteArray(1280) { if (it % 2 == 0) 0 else 8 }
        val silence = ByteArray(1280)
        repeat(10) { vad.processFrame(voiced) }
        repeat(9) { assertEquals(VadEvent.None, vad.processFrame(silence)) }
        assertTrue(vad.processFrame(silence) is VadEvent.SpeechEnded)

        repeat(10) { vad.processFrame(voiced) }
        repeat(9) { vad.processFrame(silence) }
        repeat(10) { vad.processFrame(voiced) }
        repeat(12) { assertEquals(VadEvent.None, vad.processFrame(silence)) }
        val clip = (vad.processFrame(silence) as VadEvent.SpeechEnded).audio
        assertEquals(42 * 40L, clip.durationMs)
        assertEquals(20 * 640, clip.wavBytes.drop(44).count { it == 8.toByte() })

        repeat(60) { vad.processFrame(voiced) }
        repeat(17) { assertEquals(VadEvent.None, vad.processFrame(silence)) }
        assertTrue(vad.processFrame(silence) is VadEvent.SpeechEnded)
    }

    private class Input : RealtimeMicrophone {
        lateinit var feed: (ByteArray) -> Unit
        lateinit var fail: () -> Unit
        val released = CountDownLatch(1)
        override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
            feed = capture
            fail = failed
        }

        // Reuse and overwrite the frame, just like Java Sound.
        private val buffer = ByteArray(FRAME_BYTES)
        fun frames(count: Int, voiced: Boolean = true) {
            for (i in buffer.indices step 2) buffer[i + 1] = if (voiced) -8 else 0
            repeat(count) { feed(buffer) }
        }

        override fun close() = released.countDown()
    }

    private class Probe : LocalCueDecoder {
        val audio = LinkedBlockingQueue<FloatArray>()
        val answers = LinkedBlockingQueue<String>()
        val events = LinkedBlockingQueue<SpeechEvent>()
        val released = CountDownLatch(1)
        val input = Input()
        val speech = LocalRealtimeSpeech({ this }, input, { events.add(it) })

        override fun decode(samples: FloatArray): String {
            audio.add(samples)
            return checkNotNull(answers.poll(5, TimeUnit.SECONDS))
        }

        override fun close() = released.countDown()
        fun nextAudio() = checkNotNull(audio.poll(5, TimeUnit.SECONDS))
        fun nextEvent() = checkNotNull(events.poll(5, TimeUnit.SECONDS))
        fun listen(): LocalRealtimeSpeech {
            speech.start()
            speech.start()
            assertEquals(SpeechEvent.Ready, nextEvent())
            return speech
        }
    }

    @Test fun longNumberListsSurviveCommaPausesAndConsecutiveTurns() {
        val p = Probe()
        val texts = listOf("Fill column A with 10, 20, 30 and 40.", "Vul kolom B met 1, 2, 3 en 4.")
        p.listen().use {
            for ((index, text) in texts.withIndex()) {
                repeat(4) {
                    p.input.frames(175)
                    p.input.frames(18, voiced = false)
                }
                p.input.frames(27, voiced = false)
                val samples = p.nextAudio()
                assertEquals(700 * FRAME_BYTES / 2, samples.count { it == -0.0625f })
                // The second turn also has nine pre-roll frames after the 720 ms endpoint.
                assertEquals((74 + index * 9) * FRAME_BYTES / 2, samples.count { it == 0f })
                p.answers.add("  $text  ")
            }
            texts.forEachIndexed { index, text ->
                val result = p.nextEvent() as SpeechEvent.Final
                assertEquals(text, result.text)
                assertEquals(index + 1L, result.turnSeq)
                assertEquals("local-${index + 1}", result.itemId)
                assertTrue(result.timing.committedMs > 0L)
                assertTrue(result.timing.emittedMs >= result.timing.committedMs)
            }
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
        assertTrue(p.input.released.await(5, TimeUnit.SECONDS))
        assertTrue(p.events.isEmpty())
    }

    @Test fun explicitCommitAndDiscardSuppressQueuedAndInFlightCommands() {
        val p = Probe()
        val levels = mutableListOf<Float>()
        p.listen().use { speech ->
            speech.setAudioLevelListener { levels.add(it) }
            p.input.frames(10)
            speech.commitNow()
            p.nextAudio()
            speech.setAudioLevelListener(null)
            p.input.frames(20)
            speech.commitNow()
            p.input.frames(30)
            speech.discardPending()
            p.input.frames(12)
            speech.commitNow()
            speech.commitNow()
            p.answers.add("Old command")
            assertEquals(12 * FRAME_BYTES / 2, p.nextAudio().size)
            p.answers.add("New command")
            assertEquals("New command", (p.nextEvent() as SpeechEvent.Final).text)
            assertEquals(10, levels.size)
            assertTrue(levels.all { it > 0f && it <= 1f })
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
        assertTrue(p.audio.isEmpty())
        assertTrue(p.events.isEmpty())
    }

    @Test fun aPausedSwitchPreviewsOnlyFocusAndKeepsTheSameTurnForTheRest() {
        val p = Probe()
        p.listen().use {
            p.input.frames(35)
            p.input.frames(10, voiced = false)
            p.nextAudio()
            p.answers.add("Switch to Excel.")
            val early = p.nextEvent() as SpeechEvent.Partial
            assertEquals("Switch to Excel.", early.clauseUpdate?.text)
            assertNull(early.earlyActionableClause)
            p.input.frames(60)
            it.commitNow()
            p.nextAudio()
            p.answers.add("Switch to Excel and make a table with apples 3 and pears 9.")
            val final = p.nextEvent() as SpeechEvent.Final
            assertEquals(early.itemId, final.itemId)
            assertEquals(early.turnSeq, final.turnSeq)
            assertEquals(early.clauseUpdate?.copy(state = SpeechClause.State.Confirmed), final.clauseUpdate)
            assertTrue(final.text.endsWith("pears 9."))
        }
        assertTrue(p.events.isEmpty())
    }

    @Test fun aLateSwitchCannotMoveFocusOnceMoreSpeechHasArrived() {
        val p = Probe()
        p.listen().use {
            p.input.frames(35)
            p.input.frames(10, voiced = false)
            p.nextAudio()
            p.input.frames(12)
            p.answers.add("Switch to Excel.")
            it.commitNow()
            p.nextAudio()
            p.answers.add("Switch to Excel. No, cancel that.")
            assertTrue(p.nextEvent() is SpeechEvent.Final)
        }
        assertTrue(p.events.isEmpty())
    }

    @Test fun localProbePreservesDictationAndRetractsWhenTheDecoderChangesItsMind() {
        val p = Probe()
        p.listen().use {
            p.input.frames(30)
            p.input.frames(10, voiced = false)
            p.nextAudio()
            p.answers.add("Switch to Atlas.")
            val early = (p.nextEvent() as SpeechEvent.Partial).clauseUpdate!!
            p.input.frames(20)
            p.input.frames(15, voiced = false)
            p.nextAudio()
            p.answers.add("Type Switch to Atlas.")
            val final = p.nextEvent() as SpeechEvent.Final
            assertEquals(early.copy(state = SpeechClause.State.Retracted), final.clauseUpdate)
            assertEquals("Type Switch to Atlas.", final.text)
        }
    }

    @Test fun standaloneStopCommitsAfterShortSilenceAndDecodesOnlyOnce() {
        val p = Probe()
        p.listen().use {
            p.input.frames(12)
            p.input.frames(10, voiced = false)
            p.nextAudio()
            p.answers.add("Stop nu!")
            assertEquals("Stop nu!", (p.nextEvent() as SpeechEvent.Partial).clauseUpdate?.text)
            p.input.frames(1, voiced = false)
            assertEquals("Stop nu!", (p.nextEvent() as SpeechEvent.Final).text)
            p.input.frames(50, voiced = false)
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
        assertTrue(p.audio.isEmpty())
        assertTrue(p.events.isEmpty())
    }

    @Test fun continuedSpeechInvalidatesASlowStopProbe() {
        val p = Probe()
        p.listen().use {
            p.input.frames(10)
            p.input.frames(20, voiced = false)
            p.nextAudio()
            p.input.frames(15)
            p.answers.add("Stop")
            it.commitNow()
            assertEquals(25 * FRAME_BYTES / 2, p.nextAudio().count { sample -> sample != 0f })
            p.answers.add("Stop de nummers in kolom A.")
            assertEquals("Stop de nummers in kolom A.", (p.nextEvent() as SpeechEvent.Final).text)
        }
    }

    @Test fun multipleCommaPausesDoNotFillTheQueueWhileTheFirstProbeIsBusy() {
        val p = Probe()
        p.listen().use {
            p.input.frames(3) // click, ignored
            p.input.frames(50, voiced = false)
            p.input.frames(8)
            p.input.frames(20, voiced = false)
            assertEquals(8 * FRAME_BYTES / 2, p.nextAudio().count { sample -> sample != 0f })
            repeat(5) {
                p.input.frames(8)
                p.input.frames(20, voiced = false)
            }
            p.input.frames(25, voiced = false)
            p.answers.add("One")
            assertEquals(48 * FRAME_BYTES / 2, p.nextAudio().count { sample -> sample != 0f })
            p.answers.add("One, two, three, four, five, six.")
            assertEquals("One, two, three, four, five, six.", (p.nextEvent() as SpeechEvent.Final).text)
        }
    }

    @Test fun closeReleasesMicrophoneWithoutRacingTheNativeDecoder() {
        val p = Probe()
        p.listen().use {
            p.input.frames(10)
            it.commitNow()
            p.nextAudio()
        }
        assertTrue(p.input.released.await(5, TimeUnit.SECONDS))
        assertEquals(1L, p.released.count)
        p.speech.start()
        p.answers.add("Late command")
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
        assertTrue(p.events.isEmpty())
    }

    @Test fun loadingAcrossAPauseReadsTheLatestAudioAndPreviewsOnlyTheCompleteFirstClause() {
        val p = Probe()
        val load = CountDownLatch(1)
        LocalRealtimeSpeech({ check(load.await(5, TimeUnit.SECONDS)); p }, p.input, { p.events.add(it) }).use {
            it.start()
            assertEquals(SpeechEvent.Ready, p.nextEvent())
            p.input.frames(40)
            p.input.frames(15, voiced = false)
            p.input.frames(100)
            load.countDown()
            assertEquals(140 * FRAME_BYTES / 2, p.nextAudio().count { sample -> sample != 0f })
            p.answers.add("Switch to Excel. Make a table of sales by day, with Monday 12 and")
            val partial = p.nextEvent() as SpeechEvent.Partial
            assertEquals("Switch to Excel.", partial.clauseUpdate?.text)
            p.input.frames(50)
            it.commitNow()
            p.nextAudio()
            p.answers.add("Switch to Excel. Make a table of sales by day with Monday 12 and Tuesday 19.")
            assertEquals(partial.itemId, (p.nextEvent() as SpeechEvent.Final).itemId)
        }
    }

    @Test fun theFirstRequestIsBufferedDuringAColdModelLoad() {
        val p = Probe()
        val load = CountDownLatch(1)
        LocalRealtimeSpeech({ check(load.await(5, TimeUnit.SECONDS)); p }, p.input, { p.events.add(it) }).use {
            it.start()
            assertEquals(SpeechEvent.Ready, p.nextEvent())
            p.input.frames(180)
            p.input.frames(45, voiced = false)
            p.answers.add("Create an Excel table")
            load.countDown()
            assertEquals("Create an Excel table", (p.nextEvent() as SpeechEvent.Final).text)
            assertEquals(1, p.audio.size)
        }
        assertTrue(p.released.await(5, TimeUnit.SECONDS))
    }

    @Test fun modelLoadFailureClosesCaptureAndDiscardsPendingAudio() {
        val input = Input()
        val events = LinkedBlockingQueue<SpeechEvent>()
        LocalRealtimeSpeech({ throw UnsatisfiedLinkError() }, input, { events.add(it) }).use {
            it.start()
            assertEquals(SpeechEvent.Ready, events.poll(5, TimeUnit.SECONDS))
            val error = events.poll(5, TimeUnit.SECONDS) as SpeechEvent.Error
            assertEquals(SpeechFailure.Provider, error.failure)
            assertTrue(input.released.await(5, TimeUnit.SECONDS))
            input.frames(1)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun captureFailureClosesTheWholeSessionOnce() {
        val p = Probe()
        p.listen().use {
            p.input.fail()
            p.input.fail()
            assertEquals(SpeechFailure.Microphone, (p.nextEvent() as SpeechEvent.Error).failure)
            assertTrue(p.released.await(5, TimeUnit.SECONDS))
            assertTrue(p.events.isEmpty())
        }
    }

    @Test fun excessiveContinuousAudioFailsWithoutDecodingAnIsolatedTail() {
        val p = Probe()
        p.listen().use {
            p.input.frames(1_600)
            p.input.frames(50, voiced = false)
            assertEquals(SpeechFailure.Backpressure, (p.nextEvent() as SpeechEvent.Error).failure)
            assertTrue(p.released.await(5, TimeUnit.SECONDS))
            assertTrue(p.audio.isEmpty())
        }
    }
}
