package nl.bartvandermeeren.dudan.desktop.live

import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.Proxy as NetworkProxy
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.TargetDataLine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

class RealtimeSpeechTest {
    private companion object {
        val speech = ByteArray(960) { if (it % 2 == 0) 0 else -8 }
        val silence = ByteArray(960)
        const val READY = """{"type":"session.updated","session":{"type":"transcription","audio":{"input":{
            "format":{"type":"audio/pcm","rate":24000},"transcription":{"model":"gpt-live-transcribe"},
            "turn_detection":null
        }}}}"""
        fun ack(id: String, previous: String = "null") =
            """{"type":"input_audio_buffer.committed","item_id":"$id","previous_item_id":$previous}"""
        fun delta(id: String, text: String) =
            """{"type":"conversation.item.input_audio_transcription.delta","item_id":"$id","content_index":0,"delta":"$text"}"""
        fun final(id: String, text: String) =
            """{"type":"conversation.item.input_audio_transcription.completed","item_id":"$id","content_index":0,"transcript":"$text"}"""
    }

    internal class Sound : RealtimeMicrophone {
        var opening: () -> Unit = {}
        lateinit var capture: (ByteArray) -> Unit
        lateinit var failure: () -> Unit
        var opened = false
        var closed = false
        var unavailable = false
        override fun start(capture: (ByteArray) -> Unit, failed: () -> Unit) {
            check(!unavailable)
            opening()
            opened = true
            this.capture = capture
            failure = failed
        }
        fun phrase(speechFrames: Int = 8, silenceFrames: Int = 24, stepMs: () -> Unit = {}) {
            repeat(speechFrames) { capture(speech); stepMs() }
            repeat(silenceFrames) { capture(silence); stepMs() }
        }
        override fun close() { closed = true }
    }

    internal class Session(
        config: RealtimeSpeechConfig = RealtimeSpeechConfig(delay = TranscriptionDelay.Low),
        initialTime: Long = 1_000L,
    ) : WebSocket, WebSocket.Factory, AutoCloseable {
        val sound = Sound()
        val events = mutableListOf<SpeechEvent>()
        val sent = mutableListOf<JsonObject>()
        var time = initialTime
        var queued = 0L
        var cancelled = false
        var connections = 0
        var onReceive: (SpeechEvent) -> Unit = {}
        lateinit var req: Request
        lateinit var listener: WebSocketListener
        val gate = EgressGate()
        val client = OpenAiRealtimeSpeech("fixture", { events.add(it); onReceive(it) }, this, { sound }, { time }, config, egress = gate)
        init {
            client.start()
            listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
        }
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            connections++
            req = request
            this.listener = listener
            return this
        }
        override fun request() = req
        override fun queueSize() = queued
        override fun send(text: String): Boolean {
            sent.add(Json.parseToJsonElement(text).jsonObject)
            return true
        }
        override fun send(bytes: ByteString) = error("Unexpected binary frame")
        override fun close(code: Int, reason: String?) = error("Expected cancellation")
        override fun cancel() { cancelled = true }
        override fun close() = client.close()
        fun receive(text: String) = listener.onMessage(this, text)
        fun ready() = receive(READY)
        fun feed(frame: ByteArray, count: Int = 1) {
            repeat(count) {
                time += REALTIME_FRAME_MS
                sound.capture(frame)
            }
        }
    }

    @Test fun onlyConfirmedTranscriptionSessionsCanSendPcmAndCoalescePreRoll() = Session().use { s ->
        assertEquals("https://api.openai.com/v1/realtime?intent=transcription", s.req.url.toString())
        assertEquals("Bearer fixture", s.req.header("Authorization"))
        assertNull(s.req.header("OpenAI-Beta"))
        val update = s.sent.single()
        assertEquals("session.update", update.requiredText("type"))
        val config = update.getValue("session").jsonObject
        assertEquals("transcription", config.requiredText("type"))
        val input = config.getValue("audio").jsonObject.getValue("input").jsonObject
        assertEquals(JsonNull, input["turn_detection"])
        assertEquals(Json.parseToJsonElement("""{"type":"audio/pcm","rate":24000}"""), input["format"])
        val transcription = input.getValue("transcription").jsonObject
        assertEquals("gpt-live-transcribe", transcription.requiredText("model"))
        assertEquals("low", transcription.requiredText("delay"))
        val expectedLangs = RealtimeSpeechConfig.defaultBilingualLanguages().map { JsonPrimitive(it) }
        assertEquals(JsonArray(expectedLangs), transcription["languages"])
        assertTrue(transcription.requiredText("prompt").contains("Afrikaans"))
        assertTrue(transcription.requiredText("prompt").contains("West Frisian"))
        val sentKeywords = transcription.getValue("keywords").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("Dudan", "Clark", "Windows"), sentKeywords)
        assertEquals(Json.parseToJsonElement("""{"type":"near_field"}"""), input["noise_reduction"])

        s.receive("""{"type":"session.created"}""")
        assertFalse(s.sound.opened)
        s.ready()
        s.feed(silence, 100)
        assertEquals(1, s.sent.size)

        // 8 speech frames + 22 acoustic-only trailing silence frames -> 1 coalesced onset frame + 6 speech + 22 silence = 29 appends + 1 commit.
        s.feed(speech, 8)
        s.feed(silence, 30)
        val frames = s.sent.drop(1).dropLast(1)
        assertEquals(29, frames.size)
        val ledger = s.gate.entries()
        assertEquals(s.sent.size, ledger.size)
        assertTrue(ledger.all { it.host == s.req.url.host && it.purpose == EgressPurpose.Transcription })
        assertEquals(frames.size, ledger.count { it.kind == EgressKind.Audio })
        assertEquals(s.sent.sumOf { it.toString().toByteArray().size.toLong() }, ledger.sumOf { it.bytes })
        assertTrue(frames.all { it.requiredText("type") == "input_audio_buffer.append" })
        // First append coalesces 15 pre-roll quiet frames + 2 voiced onset frames = 17 * 960 bytes.
        val firstPcm = Base64.getDecoder().decode(frames[0].requiredText("audio"))
        assertEquals(17 * FRAME_BYTES, firstPcm.size)
        assertArrayEquals(speech, firstPcm.copyOfRange(15 * FRAME_BYTES, 16 * FRAME_BYTES))
        assertArrayEquals(speech, firstPcm.copyOfRange(16 * FRAME_BYTES, 17 * FRAME_BYTES))
        assertEquals("input_audio_buffer.commit", s.sent.last().requiredText("type"))
        assertEquals(listOf(SpeechEvent.Ready), s.events)
    }

    @Test fun setupParameterRejectionDropsOnlyRejectedParamAndPreservesPromptAndKeywords() = Session().use { s ->
        assertEquals(1, s.sent.size)
        // Reject ONLY noise_reduction -> retry keeps delay, prompt, and keywords!
        s.receive("""{"type":"error","error":{"type":"invalid_request_error","code":"unknown_parameter","param":"session.audio.input.noise_reduction","message":"Unknown parameter: noise_reduction"}}""")
        assertFalse(s.cancelled)
        assertEquals(2, s.sent.size)
        val afterNoiseDrop = s.sent.last().getValue("session").jsonObject
            .getValue("audio").jsonObject.getValue("input").jsonObject
        assertNull(afterNoiseDrop["noise_reduction"])
        val tr1 = afterNoiseDrop.getValue("transcription").jsonObject
        assertEquals("low", tr1.requiredText("delay"))
        assertTrue(tr1.requiredText("prompt").isNotBlank())
        assertTrue(tr1.getValue("keywords").jsonArray.isNotEmpty())

        // Reject ONLY delay -> retry STILL keeps prompt and keywords!
        s.receive("""{"type":"error","error":{"type":"invalid_request_error","code":"unknown_parameter","param":"session.audio.input.transcription.delay","message":"Unknown parameter: delay"}}""")
        assertFalse(s.cancelled)
        assertEquals(3, s.sent.size)
        val tr2 = s.sent.last().getValue("session").jsonObject
            .getValue("audio").jsonObject.getValue("input").jsonObject
            .getValue("transcription").jsonObject
        assertNull(tr2["delay"])
        assertTrue(tr2.requiredText("prompt").isNotBlank())
        assertTrue(tr2.getValue("keywords").jsonArray.isNotEmpty())

        s.ready()
        assertTrue(s.sound.opened)
        assertEquals(listOf(SpeechEvent.Ready), s.events)
        // Mid-session updateContext STILL works for prompt & keywords since only noise_reduction and delay were dropped.
        s.client.updateContext(prompt = "Custom", keywords = listOf("Slack"))
        assertEquals(4, s.sent.size)
    }

    @Test fun genericSetupParameterRejectionFallsBackToMinimalSessionUpdate() = Session(
        RealtimeSpeechConfig(languages = listOf("en", "nl")),
    ).use { s ->
        assertEquals(1, s.sent.size)
        s.receive("""{"type":"error","error":{"type":"invalid_request_error","code":"unknown_parameter","message":"Unknown parameter"}}""")
        assertFalse(s.cancelled)
        assertEquals(2, s.sent.size)
        val fallback = s.sent.last().getValue("session").jsonObject
            .getValue("audio").jsonObject.getValue("input").jsonObject
            .getValue("transcription").jsonObject
        assertEquals(Json.parseToJsonElement("""{"model":"gpt-live-transcribe","languages":["en","nl"]}"""), fallback)

        s.ready()
        assertTrue(s.sound.opened)
        assertEquals(listOf(SpeechEvent.Ready), s.events)
        // Mid-session updateContext becomes a safe no-op after all optional fields were dropped.
        s.client.updateContext(prompt = "Custom", keywords = listOf("Slack"))
        assertEquals(2, s.sent.size)
    }

    @Test fun minimalDelayIsOptInAndARejectedSettingNeverDropsTheLanguages() {
        assertEquals(TranscriptionDelay.Low, RealtimeSpeechConfig.configuredDelay(null))
        assertEquals(TranscriptionDelay.Low, RealtimeSpeechConfig.configuredDelay("bogus"))
        val delay = RealtimeSpeechConfig.configuredDelay(" Minimal ")
        Session(RealtimeSpeechConfig(delay = delay)).use { s ->
            fun transcription() = s.sent.last().getValue("session").jsonObject.getValue("audio").jsonObject
                .getValue("input").jsonObject.getValue("transcription").jsonObject
            assertEquals("minimal", transcription().requiredText("delay"))
            val languages = transcription()["languages"]
            s.receive("""{"type":"error","error":{"code":"invalid_value","param":"audio.input.transcription.delay"}}""")
            assertFalse("delay" in transcription())
            assertEquals(languages, transcription()["languages"])
            assertFalse(s.sound.opened)
            s.ready()
            assertTrue(s.sound.opened)
        }
    }

    @Test fun parallelListenerGetsTheSameEnergyAndDoesNotOwnTheCaptureBuffer() {
        val levels = mutableListOf<Double>()
        var frames = 0
        Session(RealtimeSpeechConfig(onPcmFrame = { frames++ }, onMeasuredFrame = { pcm, level ->
            assertEquals(FRAME_BYTES, pcm.size)
            levels.add(level)
        })).use { s ->
            s.ready()
            s.feed(silence)
            s.feed(speech, 8)
            s.feed(silence, 22)
            assertEquals(0.0, levels.first(), 0.0)
            assertEquals(List(8) { 2048.0 }, levels.subList(1, 9))
            assertEquals(31, levels.size)
            assertEquals(levels.size, frames)
            assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        }
    }

    @Test fun aLocalReadingUsesTheCommittedAudioSequenceBeforeTheServerAssignsAnId() {
        val decoded = LinkedBlockingQueue<String>()
        val decoder = object : LocalCueDecoder {
            override fun decode(samples: FloatArray) = "Verder naar boven."
            override fun close() {}
        }
        LocalSpeechCues({ decoder }, { decoded.add(it) }).use { cues ->
            Session().use { s ->
                s.client.localCues = cues
                cues.start()
                s.ready()
                s.feed(speech, 12)
                s.feed(silence, 4)
                assertNotNull(decoded.poll(5, TimeUnit.SECONDS))
                assertEquals(listOf(SpeechEvent.Ready), s.events)
                s.feed(silence, 10)
                val local = s.events.filterIsInstance<SpeechEvent.ProvisionalFinal>().single()
                assertEquals("Verder naar boven.", local.text)
                assertEquals(1L, local.turnSeq)
                assertNull(local.timing.commitToEmitMs)
                assertEquals(260L, local.timing.fromSpeechEndMs)
                s.feed(silence, 14)
                s.receive(ack("first"))
                s.receive(final("first", "verder naar boven"))
                val cloud = s.events.filterIsInstance<SpeechEvent.Final>().single()
                assertEquals(local.turnSeq, cloud.turnSeq)
                assertEquals(local.timing.speechEndMs, cloud.timing.speechEndMs)
                // This pause splits the local listener, but the cloud still owns one utterance.
                s.feed(speech, 12)
                s.feed(silence, 16)
                assertNotNull(decoded.poll(5, TimeUnit.SECONDS))
                // The worker can finish after the last synthetic frame. Let capture
                // publish the reading before the next voiced frame retracts it.
                s.feed(silence, 1)
                s.feed(speech, 12)
                s.feed(silence, 4)
                assertNotNull(decoded.poll(5, TimeUnit.SECONDS))
                s.feed(silence, 23)
                assertEquals(2, s.events.filterIsInstance<SpeechEvent.ProvisionalFinal>().size)
                assertEquals(2L, s.events.filterIsInstance<SpeechEvent.ProvisionalRetraction>().single().turnSeq)
            }
        }
    }

    @Test fun delayedDecoderCanJoinThePendingCommitButCannotReviveACompletedOne() {
        for (cloudFirst in listOf(false, true)) {
            val release = CountDownLatch(1)
            val decoded = CountDownLatch(1)
            val decoder = object : LocalCueDecoder {
                override fun decode(samples: FloatArray): String {
                    if (samples.any { it != 0f }) check(release.await(5, TimeUnit.SECONDS))
                    return "A little lower."
                }
                override fun close() {}
            }
            LocalSpeechCues({ decoder }, { decoded.countDown() }).use { cues ->
                Session().use { s ->
                    s.client.localCues = cues
                    cues.start()
                    s.ready()
                    s.feed(speech, 12)
                    s.feed(silence, 22)
                    s.receive(ack("first"))
                    if (cloudFirst) s.receive(final("first", "A little lower."))
                    release.countDown()
                    assertTrue(decoded.await(5, TimeUnit.SECONDS))
                    s.feed(silence, 3)
                    val local = s.events.filterIsInstance<SpeechEvent.ProvisionalFinal>()
                    if (cloudFirst) assertTrue(local.isEmpty()) else {
                        assertEquals(20L, local.single().timing.commitToEmitMs)
                        s.receive(final("first", "A little lower."))
                    }
                    assertEquals(1, s.events.filterIsInstance<SpeechEvent.Final>().size)
                }
            }
        }
    }

    @Test fun clearingAProposedTurnBeforeTheFirstServerIdStillEmitsAReset() {
        val decoded = LinkedBlockingQueue<String>()
        val decoder = object : LocalCueDecoder {
            override fun decode(samples: FloatArray) = "A little higher."
            override fun close() {}
        }
        LocalSpeechCues({ decoder }, { decoded.add(it) }).use { cues ->
            cues.start()
            val stream = RealtimeTranscripts()
            repeat(2) { index ->
                val start = index * 1_000L + 100L
                repeat(12) { cues.feed(speech, capturedMs = start + it * 20) }
                repeat(14) { cues.feed(silence, capturedMs = start + (it + 12) * 20) }
                assertNotNull(decoded.poll(5, TimeUnit.SECONDS))
                val proposal = stream.localUpdate(start + 520, cues, TurnAudioTiming(start, start + 240))
                assertTrue(proposal is SpeechEvent.ProvisionalFinal)
                val reset = checkNotNull(stream.clearUncommitted())
                assertEquals(index + 1L, reset.turnSeq)
                assertTrue(reset.itemId.isEmpty() && reset.text.isEmpty())
            }
        }
    }

    @Test fun missingLocalModelLeavesCloudCaptureAndDeliveryUnchanged() {
        val status = LinkedBlockingQueue<String>()
        LocalSpeechCues(java.io.File("missing-local-model"), { fail(it) }, { status.add(it) }).use { cues ->
            Session().use { s ->
                s.client.localCues = cues
                cues.start()
                assertEquals("unavailable", status.poll(5, TimeUnit.SECONDS))
                s.ready()
                s.feed(speech, 12)
                s.feed(silence, 24)
                s.receive(ack("one"))
                s.receive(final("one", "Bring up the timetable."))
                assertEquals(2, s.events.size)
                assertEquals("Bring up the timetable.", (s.events.last() as SpeechEvent.Final).text)
            }
        }
    }

    @Test fun bilingualLanguageOrderMatchesLocaleAndAlwaysIncludesBothLanguages() {
        assertEquals(listOf("nl", "en"), RealtimeSpeechConfig.defaultBilingualLanguages(Locale.forLanguageTag("nl-NL")))
        assertEquals(listOf("nl", "en"), RealtimeSpeechConfig.defaultBilingualLanguages(Locale.forLanguageTag("nl-BE")))
        assertEquals(listOf("en", "nl"), RealtimeSpeechConfig.defaultBilingualLanguages(Locale.US))
        assertEquals(listOf("en", "nl"), RealtimeSpeechConfig.defaultBilingualLanguages(Locale.GERMANY))
    }

    @Test fun updateSessionKeywordsDebouncesDefersWhileSpeakingAndDeduplicates() = Session().use { s ->
        s.ready()
        val initialSent = s.sent.size
        s.client.updateSessionKeywords(
            windowTitles = listOf("Pull Requests · MajesteitBart/dudan - Google Chrome", "Inbox - Outlook"),
            extraKeywords = listOf("T3 Code"),
        )
        assertEquals(initialSent + 1, s.sent.size)
        val firstKeywords = s.sent.last().getValue("session").jsonObject
            .getValue("audio").jsonObject.getValue("input").jsonObject
            .getValue("transcription").jsonObject.getValue("keywords").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(firstKeywords.contains("T3 Code"))
        assertTrue(firstKeywords.contains("MajesteitBart/dudan"))
        assertTrue(firstKeywords.contains("Dudan"))

        // Second change within 10s is debounced (no spam).
        s.time += 2_000L
        s.client.updateSessionKeywords(windowTitles = listOf("Excalidraw - Architecture"), extraKeywords = listOf("Supabase"))
        assertEquals(initialSent + 1, s.sent.size)

        // Identical keywords after 10s also do not send.
        s.time += 9_000L
        s.client.updateSessionKeywords(
            windowTitles = listOf("Pull Requests · MajesteitBart/dudan - Google Chrome", "Inbox - Outlook"),
            extraKeywords = listOf("T3 Code"),
        )
        assertEquals(initialSent + 1, s.sent.size)

        // While user is actively speaking, session.update MUST be deferred (never disrupts live audio buffer!).
        s.feed(speech, 6)
        val sentDuringSpeech = s.sent.size
        s.client.updateSessionKeywords(windowTitles = listOf("Architecture - Excalidraw"), extraKeywords = listOf("Supabase"))
        assertEquals(sentDuringSpeech, s.sent.size)

        // Once speech commits & finalizes (idle), distinct keywords send cleanly.
        s.feed(silence, 24)
        s.receive(ack("item_kw"))
        s.receive(final("item_kw", "Open Excalidraw"))
        val sentAfterFinal = s.sent.size
        s.client.updateSessionKeywords(windowTitles = listOf("Architecture - Excalidraw"), extraKeywords = listOf("Supabase"))
        assertEquals(sentAfterFinal + 1, s.sent.size)
        val secondKeywords = s.sent.last().getValue("session").jsonObject
            .getValue("audio").jsonObject.getValue("input").jsonObject
            .getValue("transcription").jsonObject.getValue("keywords").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(secondKeywords.contains("Supabase"))
    }

    @Test fun structuralBoundariesDoNotDecideWhetherSpeechCanAuthorizeAnAction() {
        val safeMultiClauseCases = listOf(
            "Open GitHub and " to "Open GitHub",
            "Ga naar Marktplaats.nl en " to "Ga naar Marktplaats.nl",
            "Open de browser en " to "Open de browser",
            "Open mijn pull requests links en " to "Open mijn pull requests links",
            "Open mijn pull requests links en mijn " to "Open mijn pull requests links",
            "Dudan open Mail and " to "Dudan open Mail",
        )
        for ((partial, expectedClause) in safeMultiClauseCases) {
            val analysis = BilingualClauseAnalyzer.analyze(partial, isSettling = false)
            assertEquals("Failed stableClause for '$partial'", expectedClause, analysis.stableClause)
            assertEquals("Failed earlyActionableClause for '$partial'", expectedClause, analysis.earlyActionableClause)
            assertFalse("Unexpected sensitive flag for '$partial'", isConsequentialUtterance(partial))
        }

        val sensitiveCases = listOf(
            "Send that to Alex and ",
            "Verstuur dit naar Alex en ",
            "Delete all old drafts and ",
            "Merge the pull request and ",
            "Koop dit product en ",
        )
        for (partial in sensitiveCases) {
            assertTrue("Expected decision-layer veto for '$partial'", isConsequentialUtterance(partial))
            Session().use { s ->
                s.ready()
                s.feed(speech, 10)
                s.receive(delta("id", partial))
                s.feed(silence, 6)
                val observation = s.events.last() as SpeechEvent.Partial
                assertEquals(partial, observation.text)
                assertNull(observation.earlyActionableClause)
                assertTrue(s.events.none { it is SpeechEvent.Final })
            }
        }
    }

    @Test fun quietLaptopSpeechAndBackgroundHumUseDifferentOnsetLevels() {
        fun pcm(sample: Int) = ByteArray(960) { if (it % 2 == 0) sample.toByte() else (sample shr 8).toByte() }
        var commits = 0
        val detector = RealtimeVoiceDetector({}, { commits++ }, { fail("Unexpected clear") })
        repeat(70) { detector.capture(pcm(15)) }
        repeat(12) { detector.capture(pcm(110)) }
        repeat(24) { detector.capture(pcm(15)) }
        assertEquals(1, commits)

        val fan = RealtimeVoiceDetector({}, { commits++ }, { fail("Unexpected clear") })
        repeat(80) { fan.capture(pcm(120)) }
        repeat(10) { fan.capture(pcm(190)) }
        assertFalse(fan.speaking)
        repeat(10) { fan.capture(pcm(600)) }
        repeat(24) { fan.capture(pcm(120)) }
        assertEquals(2, commits)
    }

    @Test fun transientNoiseClicksClearLocallyWithoutWastingACommit() = Session().use { s ->
        s.ready()
        s.feed(silence, 20)
        // 3 frames (60 ms) knock/cough with zero partial deltas followed by 160 ms silence.
        s.feed(speech, 3)
        s.feed(silence, 10)
        assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.clear" })
        assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        // No spurious empty Partial("") reset emitted for an unheard click.
        assertEquals(listOf(SpeechEvent.Ready), s.events)

        // Next real utterance still works immediately.
        s.feed(speech, 8)
        s.feed(silence, 24)
        assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        s.receive(ack("a"))
        s.receive(final("a", "Open GitHub"))
        val finalEvent = s.events.filterIsInstance<SpeechEvent.Final>().single()
        assertEquals("Open GitHub", finalEvent.text)
        assertEquals("a", finalEvent.itemId)
    }

    @Test fun sustainedNoiseRecoversInSixSecondsAndNextPhraseStillWorks() = Session().use { s ->
        s.ready()
        s.feed(speech, 5)
        s.receive(delta("noise", "Never submit"))
        s.client.discardPending()
        // Sustained constant noise with zero deltas clears after 6 s (300 frames), not 60 s.
        s.feed(speech, 400)
        val clears = s.sent.count { it.requiredText("type") == "input_audio_buffer.clear" }
        assertEquals(2, clears) // 1 on discardPending, 1 on 6 s sustained noise recovery
        assertEquals("input_audio_buffer.clear", s.sent.last().requiredText("type"))
        assertTrue(s.sent.none { it.requiredText("type") == "input_audio_buffer.commit" })
        assertEquals(SpeechEvent.Partial(""), s.events.last())

        s.receive("""{"type":"input_audio_buffer.cleared"}""")
        s.receive(final("noise", "Never submit"))
        s.feed(silence, 80)
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.receive(ack("b"))
        s.receive(final("b", "Fresh request"))
        val finals = s.events.filterIsInstance<SpeechEvent.Final>()
        assertEquals(listOf("Fresh request"), finals.map { it.text })
        assertEquals(listOf("b"), finals.map { it.itemId })
        assertFalse(s.cancelled)
    }

    @Test fun takeoverClearsUncommittedSpeechAndDoesNotBlockImmediateCorrection() = Session().use { s ->
        s.ready()
        s.feed(speech, 8)
        s.feed(silence, 24) // commits turn "a"
        s.feed(speech, 5)   // starts turn "b"
        s.receive(delta("b", "Open Slack"))

        // User cancels / takes over mid-speech.
        s.client.discardPending()
        assertEquals("input_audio_buffer.clear", s.sent.last().requiredText("type"))
        s.receive(delta("b", " stale tail")) // ignored (tombstoned!)

        // User immediately speaks a correction 40 ms later WITHOUT waiting 600 ms of silence!
        s.feed(speech, 8)
        s.receive(delta("c", "Nee, het andere scherm"))
        // Ack for discarded turn "a" arrives (no final for "a" yet!).
        s.receive(ack("a"))
        // Even before "a"'s slow final arrives, correction "c" partials are ALREADY visible!
        val correctionPartials = s.events.filterIsInstance<SpeechEvent.Partial>().filter { it.itemId == "c" }
        assertEquals(1, correctionPartials.size)
        assertEquals("Nee, het andere scherm", correctionPartials.single().text)

        // Finish correction "c" and commit (adaptive 280 ms = 14 quiet frames for complete phrase!).
        s.feed(silence, 14)
        assertEquals("input_audio_buffer.commit", s.sent.last().requiredText("type"))
        s.receive(ack("c", "\"a\""))
        s.receive(final("c", "Nee, het andere scherm"))

        // Correction "c" emits IMMEDIATELY without waiting for discarded turn "a"'s final!
        val finals = s.events.filterIsInstance<SpeechEvent.Final>()
        assertEquals(listOf("Nee, het andere scherm"), finals.map { it.text })
        assertEquals(listOf("c"), finals.map { it.itemId })
        assertEquals(correctionPartials.single().turnSeq, finals.single().turnSeq)

        // Late stale final or failure for discarded turn "a" or cleared "b" is safely ignored.
        s.receive(final("a", "old"))
        s.receive("""{"type":"conversation.item.input_audio_transcription.failed","item_id":"a"}""")
        s.receive(final("b", "cleared"))
        assertEquals(1, s.events.filterIsInstance<SpeechEvent.Final>().size)
        assertFalse(s.cancelled)
    }

    @Test fun discardedTurnWithKnownPreCommitIdDoesNotBlockNextCorrectionBeforeAck() = Session().use { s ->
        s.ready()
        s.feed(speech, 8)
        s.receive(delta("a", "Open mail"))
        s.feed(silence, 14) // commits "a" (knownId = "a", not yet acked)

        s.client.discardPending()
        s.receive(delta("a", " stale")) // ignored via discardedKnownIds

        // Next correction starts BEFORE ack("a") even arrives!
        s.feed(speech, 6)
        s.receive(delta("b", "Open GitHub "))
        val bPartials = s.events.filterIsInstance<SpeechEvent.Partial>().filter { it.itemId == "b" }
        assertEquals(1, bPartials.size)
        assertEquals("Open GitHub", bPartials.single().stableText)

        s.feed(silence, 14)
        s.receive(ack("a"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "Open GitHub"))
        assertEquals(listOf("Open GitHub"), s.events.filterIsInstance<SpeechEvent.Final>().map { it.text })
    }

    @Test fun discardedTurnWithUnknownIdHoldsAmbiguousDeltaUntilAckThenReleasesCorrection() = Session().use { s ->
        s.ready()
        // Turn "a" committed with zero pre-commit deltas (unknown server item_id).
        s.feed(speech, 8)
        s.feed(silence, 22)
        s.client.discardPending()

        // User starts speaking correction "b" before ack("a") arrives.
        s.feed(speech, 6)
        s.receive(delta("a", "stale from a"))
        s.receive(delta("b", "Open Chrome "))
        // Neither leaked while ambiguous!
        assertTrue(s.events.filterIsInstance<SpeechEvent.Partial>().isEmpty())

        // The instant ack("a") arrives, "a" is dropped and "b" flushes immediately!
        s.receive(ack("a"))
        val partials = s.events.filterIsInstance<SpeechEvent.Partial>()
        assertEquals(1, partials.size)
        assertEquals("b", partials.single().itemId)
        assertEquals("Open Chrome ", partials.single().text)
        assertEquals("Open Chrome", partials.single().stableText)
    }

    @Test fun adaptiveEndpointingCommitsEarlierOnPunctuationAndHoldsOnHesitation() {
        // 1. Terminal punctuation commits at 220 ms (11 quiet frames).
        Session().use { s ->
            s.ready()
            s.feed(speech, 8)
            s.receive(delta("p1", "Open GitHub."))
            s.feed(silence, 10)
            assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
            s.feed(silence, 1)
            assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        }

        // 2. Complete phrase without punctuation emits settling partial at 120 ms and commits at 280 ms.
        Session().use { s ->
            s.ready()
            s.feed(speech, 8)
            s.receive(delta("p2", "Scroll naar beneden"))
            s.feed(silence, 6) // 120 ms -> settling partial!
            val settling = s.events.filterIsInstance<SpeechEvent.Partial>().last()
            assertTrue(settling.isSettling)
            assertEquals("p2", settling.itemId)
            assertEquals("Scroll naar beneden", settling.stableText)
            assertEquals("Scroll naar beneden", settling.stableClause)
            assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
            s.feed(silence, 8) // total 14 frames = 280 ms -> commit!
            assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        }

        // 3. Hesitation / dangling Dutch article holds past 400 ms so speaker can finish the sentence!
        Session().use { s ->
            s.ready()
            s.feed(speech, 8)
            s.receive(delta("p3", "Open de "))
            s.feed(silence, 20) // 400 ms pause mid-sentence -> MUST NOT commit yet!
            assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
            // User resumes and completes the phrase.
            s.feed(speech, 8)
            s.receive(delta("p3", "tweede pull request."))
            s.feed(silence, 11) // 220 ms after terminal punctuation -> commits as ONE utterance!
            assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        }

        // 4. Late delta arriving during trailing silence immediately triggers commit without waiting for next frame.
        Session().use { s ->
            s.ready()
            s.feed(speech, 8)
            s.feed(silence, 12) // 240 ms quiet, no delta yet (acoustic fallback is 440 ms)
            assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
            s.receive(delta("p4", "Zoom in.")) // terminal punctuation target is 220 ms (11 frames <= 12)
            assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        }

        // 5. Incomplete bilingual rule openers hold across a comma pause (720 ms = 36 frames) instead of splitting early!
        for (lead in listOf("Whenever I say next", "Whenever I say next.", "Whenever I say next,", "Wanneer ik volgende zeg", "While we're doing this", "Zodra ik verder zeg.")) {
            val analysis = BilingualClauseAnalyzer.analyze(lead, isSettling = true)
            assertEquals("Expected Hesitation for incomplete rule lead '$lead'", EndpointHint.Hesitation, analysis.endpointHint)
            assertNull("Incomplete rule lead '$lead' must not expose earlyActionableClause", analysis.earlyActionableClause)
        }
        Session().use { s ->
            s.ready()
            s.feed(speech, 8)
            s.receive(delta("p5", "Whenever I say next,"))
            s.feed(silence, 30) // 600 ms comma pause -> MUST NOT commit before 720 ms (36 frames)!
            assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
            s.feed(speech, 8)
            s.receive(delta("p5", " switch to the next tab."))
            s.feed(silence, 11) // 220 ms after completed rule with terminal punctuation -> commits as ONE utterance!
            assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        }
    }

    @Test fun partialRuleDefinitionsNegationsAndSensitiveTailsWaitForFinalRouting() {
        for (text in listOf(
            "When I say next, open Atlas.", "Whenever I say start, focus Mosaic.",
            "Zodra ik verder zeg, open Atlas.", "Don't open Atlas.", "Open Atlas niet.",
            "Maybe open Atlas.", "Open Atlas and erase the draft.", "Open Atlas and send it.",
        )) {
            val analysis = BilingualClauseAnalyzer.analyze(text, isSettling = true)
            assertTrue(text, analysis.stableClause.isNotBlank())
            assertNull(text, analysis.earlyActionableClause)
        }
    }

    @Test fun dutchModalRequestWaitsForItsInfinitiveAcrossAPause() = Session().use { s ->
        for (lead in listOf("Kun je even", "Zou je de instellingen.", "Wil je de tweede pull request")) {
            val analysis = BilingualClauseAnalyzer.analyze(lead, isSettling = true)
            assertEquals(lead, EndpointHint.Hesitation, analysis.endpointHint)
            assertNull(lead, analysis.earlyActionableClause)
        }
        s.ready()
        s.feed(speech, 8)
        s.receive(delta("nl", "Kun je de tweede pull request"))
        s.feed(silence, 30)
        assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        s.feed(speech, 6)
        s.receive(delta("nl", " openen?"))
        s.feed(silence, 11)
        assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        assertTrue(s.events.filterIsInstance<SpeechEvent.Partial>().all { it.turnSeq == 1L })
    }

    @Test fun multiClauseEnglishAndDutchEmitEarlyStableClausesWithStableItemIds() = Session().use { s ->
        s.ready()
        // English multi-clause mid-speech
        s.feed(speech, 10)
        s.receive(delta("m1", "Open "))
        s.receive(delta("m1", "GitHub "))
        s.receive(delta("m1", "and "))
        val enPartials = s.events.filterIsInstance<SpeechEvent.Partial>().filter { it.itemId == "m1" }
        assertEquals("Open", enPartials[0].stableText)
        assertEquals("", enPartials[0].stableClause)
        assertEquals("Open GitHub", enPartials[1].stableText)
        assertEquals("", enPartials[1].stableClause)
        assertEquals("Open GitHub and", enPartials[2].stableText)
        assertTrue(enPartials.all { it.clauseUpdate == null && it.stableClause.isEmpty() })
        assertEquals(listOf(1, 2, 3), enPartials.map { it.revision })
        assertTrue(enPartials.all { it.itemId == "m1" && it.turnSeq == 1L })
        s.feed(speech, 5)
        val proposal = s.events.filterIsInstance<SpeechEvent.Partial>().mapNotNull { it.clauseUpdate }.single()
        assertEquals("Open GitHub", proposal.text)
        assertEquals(SpeechClause.State.Provisional, proposal.state)
        assertEquals("m1", proposal.itemId)
        assertEquals(1L, proposal.turnSeq)
        assertEquals(4, proposal.revision)
        assertTrue(proposal.stableAtMs - proposal.firstSeenMs in 40..100)
        // Still speaking — no commit yet!
        assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })

        s.receive(delta("m1", "show me the issues we missed last week."))
        s.feed(silence, 11)
        s.receive(ack("m1"))
        s.receive(final("m1", "Open GitHub and show me the issues we missed last week."))
        val enFinal = s.events.filterIsInstance<SpeechEvent.Final>().single()
        assertEquals("m1", enFinal.itemId)
        assertEquals(proposal.copy(state = SpeechClause.State.Confirmed), enFinal.clauseUpdate)
        assertEquals(1L, enFinal.turnSeq)

        // Dutch multi-clause mid-speech
        s.feed(speech, 10)
        s.receive(delta("m2", "  Open de tweede pull request en "))
        s.feed(speech, 6)
        assertNull((s.events.last() as SpeechEvent.Partial).clauseUpdate)
        s.receive(delta("m2", "bekijk "))
        val nlPartial = s.events.filterIsInstance<SpeechEvent.Partial>().last()
        assertEquals("m2", nlPartial.itemId)
        assertEquals("Open de tweede pull request", nlPartial.stableClause)
        val nl = checkNotNull(nlPartial.clauseUpdate)
        assertEquals(2, nl.start)
        assertEquals(nl.text, nlPartial.text.substring(nl.start, nl.endExclusive))
        assertEquals(2L, nlPartial.turnSeq)
    }

    @Test fun revisedMissingAndEmptyFinalsRevokeExactlyTheProposedSpan() {
        for (replacement in listOf("Don't open Mail.", "Open Mailbox.", "Open Mail Pro.", "", null)) Session().use { s ->
            s.ready()
            s.feed(speech, 10)
            s.receive(delta("id", "Open Mail "))
            s.feed(speech, 5)
            s.receive(delta("id", "and "))
            s.receive(delta("id", "read the draft."))
            s.feed(silence, 11)
            val proposal = s.events.filterIsInstance<SpeechEvent.Partial>().mapNotNull { it.clauseUpdate }.single()
            s.receive(ack("id"))
            if (replacement != null) s.receive(final("id", replacement)) else {
                s.feed(silence, 150)
                s.client.checkTimeout()
            }
            val last = s.events.last()
            val update = if (last is SpeechEvent.Final) last.clauseUpdate else (last as SpeechEvent.Partial).clauseUpdate
            assertEquals(proposal.copy(state = SpeechClause.State.Retracted), update)
            val size = s.events.size
            if (replacement == null) s.feed(silence, 101) // Past the late-final grace period.
            s.receive(final("id", "Open Mail."))
            assertEquals(size, s.events.size)
        }
    }

    @Test fun stableDeltasShortenTheEndpointButAResumedSyllableKeepsTheTurnOpen() = Session().use { s ->
        s.ready()
        s.feed(speech, 12)
        s.receive(delta("a", "Focus "))
        s.feed(speech, 5)
        s.receive(delta("a", "Atlas."))
        s.feed(silence, 7)
        assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        s.feed(silence)
        assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        s.receive(ack("a"))
        s.receive(final("a", "Focus Atlas."))
        s.feed(speech, 15)
        s.receive(delta("b", "Focus "))
        s.feed(silence, 7)
        s.feed(speech, 3)
        s.receive(delta("b", "Atlas."))
        s.feed(silence, 8)
        assertEquals(1, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
        s.feed(silence)
        assertEquals(2, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })
    }

    @Test fun lateDeltasNeedTheirOwnStabilityWindowEvenIfTheUserAlreadyPaused() = Session().use { s ->
        s.ready()
        s.feed(speech, 12)
        s.feed(silence, 7)
        s.receive(delta("a", "Focus Mail"))
        assertNull((s.events.last() as SpeechEvent.Partial).clauseUpdate)
        s.feed(silence, 1)
        s.receive(delta("a", "box."))
        assertTrue(s.events.filterIsInstance<SpeechEvent.Partial>().none { it.clauseUpdate != null })
        s.feed(silence, 4)
        s.receive(ack("a"))
        s.feed(silence, 4)
        val proposal = s.events.filterIsInstance<SpeechEvent.Partial>().mapNotNull { it.clauseUpdate }.single()
        assertEquals("Focus Mailbox.", proposal.text)
        assertTrue(proposal.stableAtMs - proposal.firstSeenMs >= 40)
        s.receive(final("a", "Focus Mailbox."))
        assertEquals(SpeechClause.State.Confirmed, (s.events.last() as SpeechEvent.Final).clauseUpdate?.state)
    }

    @Test fun aSlowProviderCanProposeAfterAckButNeverDuringTheFollowingUtterance() {
        for (resumed in listOf(false, true)) Session().use { s ->
            s.ready()
            s.feed(speech, 10)
            s.feed(silence, 24)
            s.receive(ack("a"))
            if (resumed) s.feed(speech, 10)
            s.receive(delta("a", "Wissel naar "))
            s.receive(delta("a", "Orion."))
            s.feed(if (resumed) speech else silence, 10)
            val proposals = s.events.filterIsInstance<SpeechEvent.Partial>().filter { it.clauseUpdate != null }
            if (resumed) assertTrue(proposals.isEmpty()) else {
                val proposal = proposals.single()
                assertEquals("Wissel naar Orion.", proposal.stableClause)
                assertTrue(proposal.timing.committedMs > 0)
            }
            s.receive(final("a", "Wissel naar Orion."))
            assertEquals(1L, (s.events.last() as SpeechEvent.Final).turnSeq)
        }
    }

    @Test fun aNewStopRetractsAnOutstandingProposalWhileSkippingItsMissingFinal() = Session().use { s ->
        s.ready()
        s.feed(speech, 8)
        s.receive(delta("a", "Open Atlas."))
        s.feed(silence, 11)
        val early = s.events.filterIsInstance<SpeechEvent.Partial>().mapNotNull { it.clauseUpdate }.single()
        s.receive(ack("a"))
        s.feed(speech, 10)
        s.feed(silence, 22)
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "Stop."))
        val reset = s.events.filterIsInstance<SpeechEvent.Partial>().last()
        assertEquals(early.copy(state = SpeechClause.State.Retracted), reset.clauseUpdate)
        assertEquals("", reset.text)
        assertEquals("b", s.events.filterIsInstance<SpeechEvent.Final>().single().itemId)
    }

    @Test fun clauseAnalyzerGuardsVocativesEllipsisAndPairedIdioms() {
        // Vocatives and discourse openers before comma should not emit as standalone clauses.
        assertEquals("", BilingualClauseAnalyzer.analyze("Hey Clark, ", isSettling = false).stableClause)
        assertEquals("", BilingualClauseAnalyzer.analyze("Actually, ", isSettling = false).stableClause)
        assertEquals("", BilingualClauseAnalyzer.analyze("Eigenlijk, ", isSettling = false).stableClause)

        // Full question before second clause emits cleanly.
        assertEquals(
            "Hey Clark, can you investigate that deployment failure?",
            BilingualClauseAnalyzer.analyze(
                "Hey Clark, can you investigate that deployment failure? Meanwhile",
                isSettling = false,
            ).stableClause,
        )

        // Ellipsis indicates hesitation, never a completed clause.
        val ellipsis = BilingualClauseAnalyzer.analyze("Send that to Alex...", isSettling = true)
        assertEquals(EndpointHint.Hesitation, ellipsis.endpointHint)
        assertEquals("", ellipsis.stableClause)

        // Paired idioms ("Copy and paste", "Zoek en vervang", "Scroll up and down") do not split prematurely.
        assertEquals("", BilingualClauseAnalyzer.analyze("Copy and ", isSettling = false).stableClause)
        assertEquals("", BilingualClauseAnalyzer.analyze("Zoek en ", isSettling = false).stableClause)
        assertEquals("", BilingualClauseAnalyzer.analyze("Scroll up and ", isSettling = false).stableClause)
        assertEquals("", BilingualClauseAnalyzer.analyze("Scroll up and down ", isSettling = false).stableClause)
        // Whereas a real second clause after direction DOES split once next word isn't an antonym.
        assertEquals("Scroll up", BilingualClauseAnalyzer.analyze("Scroll up and open ", isSettling = false).stableClause)

        // In-flight word is never split into stableText until space, punctuation, or settling.
        assertEquals("Open", BilingualClauseAnalyzer.analyze("Open Git", isSettling = false).stableText)
        assertEquals("Open GitHub", BilingualClauseAnalyzer.analyze("Open GitHub", isSettling = true).stableText)
    }

    @Test fun phrasalVerbsInEnglishAndDutchSettleAndCommitFastWhilePrepositionsHold() {
        // Complete EN/NL phrasal commands settle and use CompletePhrase (280 ms), not Hesitation (560 ms).
        for (phrase in listOf("Zoom in", "Zoom uit", "Log uit", "Zet aan", "Ga door", "Hold on")) {
            val analysis = BilingualClauseAnalyzer.analyze(phrase, isSettling = true)
            assertEquals("Expected CompletePhrase for '$phrase'", EndpointHint.CompletePhrase, analysis.endpointHint)
            assertEquals("Expected stableClause for '$phrase'", phrase, analysis.stableClause)
        }
        // Terminal punctuation always allows phrasal/particle clauses immediately.
        assertEquals(
            "Actually, hold on.",
            BilingualClauseAnalyzer.analyze("Actually, hold on. That comment looks interesting", isSettling = false).stableClause,
        )
        assertEquals(
            "Zoom in.",
            BilingualClauseAnalyzer.analyze("Zoom in.", isSettling = false).stableClause,
        )
        // Genuine preposition-dangling fragments still hold for the object!
        for (dangling in listOf("Click on", "Klik op", "Open de", "Ga naar", "Send to")) {
            val analysis = BilingualClauseAnalyzer.analyze(dangling, isSettling = true)
            assertEquals("Expected Hesitation for '$dangling'", EndpointHint.Hesitation, analysis.endpointHint)
            assertEquals("", analysis.stableClause)
        }
    }

    @Test fun discardPendingWhenPreAckFinalAlreadyArrivedPreservesAckChain() = Session().use { s ->
        s.ready()
        // Turn 1 committed & acked.
        s.feed(speech, 8)
        s.feed(silence, 22)
        s.receive(ack("a"))
        // Turn 2 committed, and its `completed` arrives BEFORE `ack("b")`.
        s.feed(speech, 8)
        s.feed(silence, 22)
        s.receive(final("b", "stale b"))
        // Turn 3 starts speaking, then user cancels!
        s.feed(speech, 5)
        s.receive(delta("c", "interrupted"))
        s.client.discardPending()

        // Delayed ack("b") MUST still advance `previous` to "b" so turn 4's ack("d", previous="b") succeeds!
        s.receive(ack("b", "\"a\""))
        s.feed(speech, 8)
        s.feed(silence, 22)
        s.receive(ack("d", "\"b\""))
        s.receive(final("d", "Recovered correction"))

        val finals = s.events.filterIsInstance<SpeechEvent.Final>()
        assertEquals(listOf("Recovered correction"), finals.map { it.text })
        assertEquals(listOf("d"), finals.map { it.itemId })
        assertFalse(s.cancelled)
    }

    @Test fun noDelaySocketFactoryEnablesTcpNoDelay() {
        NoDelaySocketFactory.createSocket().use { socket ->
            assertTrue("Expected TCP_NODELAY enabled", socket.tcpNoDelay)
        }
    }

    @Test fun commitNowAndUpdateContextWorkCleanlyMidSession() = Session().use { s ->
        s.ready()
        // No-op when idle
        s.client.commitNow()
        assertEquals(0, s.sent.count { it.requiredText("type") == "input_audio_buffer.commit" })

        // Immediate commit during speech (0 ms silence wait, e.g. PTT key release)
        s.feed(speech, 6)
        s.client.commitNow()
        assertEquals("input_audio_buffer.commit", s.sent.last().requiredText("type"))
        s.receive(ack("ptt1"))
        s.receive(final("ptt1", "Open terminal"))
        assertEquals("Open terminal", s.events.filterIsInstance<SpeechEvent.Final>().single().text)

        // Mid-session context update deduplicates and accepts subsequent session.updated cleanly.
        val before = s.sent.size
        s.client.updateContext(prompt = "Working in Excalidraw", keywords = listOf("Excalidraw", "Clark"))
        assertEquals(before + 1, s.sent.size)
        s.client.updateContext(prompt = "Working in Excalidraw", keywords = listOf("Excalidraw", "Clark"))
        assertEquals(before + 1, s.sent.size) // deduped
        s.receive(READY)
        assertEquals(1, s.events.count { it == SpeechEvent.Ready }) // no duplicate Ready
        assertFalse(s.cancelled)
    }

    @Test fun audioLevelCallbackReceivesNormalizedLevels() {
        val levels = mutableListOf<Float>()
        Session(RealtimeSpeechConfig(onAudioLevel = { levels.add(it) })).use { s ->
            s.ready()
            s.feed(silence, 2)
            s.feed(speech, 2)
            assertEquals(4, levels.size)
            assertEquals(0f, levels[0], 0.001f)
            assertTrue(levels[2] in 0.1f..1.0f)
        }
        // Closing resets live level cleanly to 0f.
        assertEquals(0f, levels.last(), 0.001f)

        // Late-attached setAudioLevelListener also receives every 20ms frame.
        val lateLevels = mutableListOf<Float>()
        Session().use { s ->
            s.client.setAudioLevelListener { lateLevels.add(it) }
            s.ready()
            s.feed(speech, 3)
            assertEquals(3, lateLevels.size)
            assertTrue(lateLevels.all { it in 0.1f..1.0f })
        }
    }

    @Test fun cumulativePartialsAndOnlyAuthoritativeFinalsInCommitOrder() = Session().use { s ->
        s.ready()
        s.feed(speech, 5)
        s.receive(delta("a", "Open"))
        s.receive(delta("a", " het"))
        s.feed(silence, 36)
        s.receive(ack("a"))
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.receive(final("b", "Next"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "replayed"))
        s.receive(delta("b", "too late"))

        val partialsBeforeFinal = s.events.filterIsInstance<SpeechEvent.Partial>().filter { !it.isSettling }
        assertEquals(listOf("Open", "Open het"), partialsBeforeFinal.map { it.text })
        assertTrue(partialsBeforeFinal.all { it.itemId == "a" })

        s.receive(final("a", "Open de map."))
        s.receive(ack("a"))
        s.receive(final("a", "replayed"))
        s.receive(delta("a", "stale"))
        s.receive(final("x", "unknown"))
        val finals = s.events.filterIsInstance<SpeechEvent.Final>()
        assertEquals(listOf("Open de map.", "Next"), finals.map { it.text })
        assertEquals(listOf("a", "b"), finals.map { it.itemId })

        s.feed(speech, 8)
        s.feed(silence, 24)
        s.receive(ack("c", "\"b\""))
        s.receive(final("c", "Next"))
        assertEquals(2, s.events.filterIsInstance<SpeechEvent.Final>().count { it.text == "Next" })
    }

    @Test fun lateDeltasDuringNewSpeechWaitForAckAndKeepEachUtteranceIdentity() = Session().use { s ->
        s.ready()
        s.sound.phrase()
        s.feed(speech, 8)
        s.receive(delta("a", "Open mail"))
        s.receive(delta("b", "Open Chrome"))
        assertTrue(s.events.filterIsInstance<SpeechEvent.Partial>().isEmpty())
        s.receive(ack("a"))
        s.feed(silence, 14)
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "Open Chrome"))
        assertTrue(s.events.filterIsInstance<SpeechEvent.Final>().isEmpty())
        s.receive(final("a", "Open mail"))
        val partials = s.events.filterIsInstance<SpeechEvent.Partial>()
        val finals = s.events.filterIsInstance<SpeechEvent.Final>()
        assertEquals(listOf(1L, 2L), finals.map { it.turnSeq })
        assertEquals(listOf("a", "b"), partials.map { it.itemId }.distinct())
        for (partial in partials) {
            assertEquals(finals.single { it.itemId == partial.itemId }.turnSeq, partial.turnSeq)
        }
    }

    @Test fun emptyFinalRevokesOnlyItsOwnPartialEvenWhenEarlierSpeechIsUnfinished() = Session().use { s ->
        s.ready()
        s.sound.phrase()
        s.receive(ack("first"))
        s.feed(speech, 8)
        s.receive(delta("next", "Open mail"))
        s.feed(silence, 14)
        s.receive(ack("next", "\"first\""))
        s.receive(final("next", ""))
        val reset = s.events.last() as SpeechEvent.Partial
        assertEquals("", reset.text)
        assertEquals("next", reset.itemId)
        assertEquals(2L, reset.turnSeq)
        s.receive(final("next", "stale"))
        s.receive(final("first", "Open Excel"))
        assertEquals("Open Excel", s.events.filterIsInstance<SpeechEvent.Final>().single().text)
    }

    @Test fun finalRacingTheWatchdogExpiresFirstAndRecoversExactlyOnce() {
        val transcripts = RealtimeTranscripts()
        transcripts.committedLocally(200L)
        transcripts.receive(Json.parseToJsonElement(ack("old")).jsonObject, speaking = false, now = 220L)
        val late = Json.parseToJsonElement(final("old", "Open mail")).jsonObject
        val batch = transcripts.receive(late, speaking = false, now = 3_200L)
        val reset = batch.first() as SpeechEvent.Partial
        assertEquals("old", reset.itemId)
        assertEquals("", reset.text)
        assertTrue(reset.expired)
        assertTrue((batch.last() as SpeechEvent.Final).recovered)
        assertTrue(transcripts.expire(3_210L).isEmpty())
        assertTrue(transcripts.receive(late, speaking = false, now = 3_220L).isEmpty())
    }

    @Test fun graceEndsOnNewAudioEvenWithoutTextOrACommitAndNeverExtendsPastFiveSeconds() {
        for (reason in listOf("started", "committed", "discarded", "too late", "invalid")) Session().use { s ->
            s.ready()
            s.sound.phrase()
            s.receive(ack("one"))
            s.feed(silence, 155)
            s.client.checkTimeout()
            assertTrue((s.events.last() as SpeechEvent.Partial).expired)
            when (reason) {
                "started" -> s.feed(speech, 6)
                "committed" -> s.sound.phrase()
                "discarded" -> s.client.discardPending()
                "too late" -> s.feed(silence, 96)
                "invalid" -> s.receive("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"one","content_index":0,"transcript":false}""")
            }
            s.receive(final("one", "late"))
            assertTrue(reason, s.events.none { it is SpeechEvent.Final })
            assertFalse(s.cancelled)
        }
    }

    @Test fun recoveryResetsMissingFinalStreakAndIgnoresLateDeltas() = Session().use { s ->
        s.ready()
        repeat(4) { i ->
            s.sound.phrase()
            s.receive(ack("turn$i", if (i == 0) "null" else "\"turn${i - 1}\""))
            s.feed(silence, 150)
            s.client.checkTimeout()
            if (i == 1) {
                s.receive(delta("turn$i", "stale partial"))
                s.receive(final("turn$i", "complete"))
            }
        }
        assertEquals("complete", s.events.filterIsInstance<SpeechEvent.Final>().single().text)
        assertTrue(s.events.filterIsInstance<SpeechEvent.Partial>().all { it.expired && it.text.isEmpty() })
        assertFalse(s.cancelled)
    }

    @Test fun missingFinalExpiresOnceAndReleasesCompletedSpeechWithoutClosingSocket() {
        val stages = mutableListOf<SpeechStage>()
        Session(RealtimeSpeechConfig(onStage = { stages.add(it) })).use { s ->
            s.ready()
            s.sound.phrase()
            s.receive(ack("a"))
            s.receive(delta("a", "Open mail"))
            s.time += 500L
            s.sound.phrase()
            s.receive(ack("b", "\"a\""))
            s.receive(final("b", "Type Stop."))
            s.time += 2_499L
            s.sound.capture(silence)
            s.client.checkTimeout()
            assertTrue(s.events.filterIsInstance<SpeechEvent.Final>().isEmpty())
            s.time++
            s.client.checkTimeout()
            val reset = s.events.filterIsInstance<SpeechEvent.Partial>().single { it.text.isEmpty() }
            assertEquals("a", reset.itemId)
            assertEquals(1L, reset.turnSeq)
            assertEquals("Type Stop.", (s.events.last() as SpeechEvent.Final).text)
            s.receive(final("a", "Stop."))
            s.receive(final("b", "duplicate"))
            s.receive(delta("a", "stale"))
            s.receive("""{"type":"conversation.item.input_audio_transcription.failed","item_id":"a","error":{"code":"late"}}""")
            repeat(32) {
                s.time += 1_000L
                s.sound.capture(silence)
                s.client.checkTimeout()
            }
            s.sound.phrase()
            s.receive(ack("c", "\"b\""))
            s.receive(final("c", "Open Chrome"))
            assertEquals(listOf("Type Stop.", "Open Chrome"), s.events.filterIsInstance<SpeechEvent.Final>().map { it.text })
            assertEquals(1, stages.count { it == SpeechStage.TranscriptExpired })
            assertFalse(s.cancelled)
        }
    }

    @Test fun backpressureDuringTakeoverNeverCombinesAbandonedAudioWithFreshInput() = Session().use { s ->
        s.ready()
        s.feed(speech, 8)
        s.queued = 65_536
        s.client.discardPending()
        assertTrue(s.cancelled)
        assertEquals(SpeechFailure.Backpressure, (s.events.last() as SpeechEvent.Error).failure)
        s.queued = 0
        s.sound.phrase()
        assertTrue(s.sent.none { it.requiredText("type") == "input_audio_buffer.commit" })
    }

    @Test fun missingAckIsRetryableAndDoesNotGuessWhichTurnCompleted() = Session().use { s ->
        s.ready()
        s.sound.phrase()
        s.receive(final("pending", "Open mail"))
        s.time += 3_000
        s.sound.capture(silence)
        s.client.checkTimeout()
        assertEquals(SpeechFailure.TranscriptTimeout, (s.events.last() as SpeechEvent.Error).failure)
        assertTrue(s.events.filterIsInstance<SpeechEvent.Partial>().single().expired)
        assertTrue(s.cancelled)
        s.receive(ack("pending"))
        assertTrue(s.events.filterIsInstance<SpeechEvent.Final>().isEmpty())
    }

    @Test fun onlyStandaloneStopsRevokeEarlierWorkAndOnlyAfterAck() {
        for (phrase in listOf(
            "Stop.", "Annuleer dat!", "STOP NU!", "Cancel that.",
            "Never mind.", "Nevermind!", "Laat maar.", "Hey Dudan, laat maar.",
        )) Session().use { s ->
            s.ready()
            s.sound.phrase()
            s.receive(ack("a"))
            s.sound.phrase()
            s.receive(final("b", phrase))
            assertTrue(s.events.filterIsInstance<SpeechEvent.Final>().isEmpty())
            s.receive(ack("b", "\"a\""))
            assertEquals(phrase, (s.events.last() as SpeechEvent.Final).text)
            s.receive(final("a", "Open mail"))
            s.receive(final("b", phrase))
            assertEquals(listOf(2L), s.events.filterIsInstance<SpeechEvent.Final>().map { it.turnSeq })
        }
        for (phrase in listOf(
            "Type Stop.", "Do not stop.", "No, that's fine.", "Typ: nee, wacht.", "Actually", "Stop sharing.",
            "Type never mind.", "Typ: laat maar.", "Open Atlas. Actually, never mind.",
        )) {
            assertFalse(phrase, BilingualClauseAnalyzer.isInterruptionCue(phrase))
        }
        for (phrase in listOf("Nee, wacht even!", "Hold on!", "No, wait.", "Wacht", "Hey Dudan, wacht even.")) {
            assertFalse(phrase, BilingualClauseAnalyzer.isHardStop(phrase))
            assertTrue(phrase, BilingualClauseAnalyzer.isInterruptionCue(phrase))
        }
    }

    @Test fun shuffledDuplicateFinalsKeepOrderAndNeverResurrectWorkBeforeStop() {
        val random = kotlin.random.Random(2892)
        repeat(300) { trial ->
            val transcripts = RealtimeTranscripts()
            val turns = 1..random.nextInt(2, 8)
            val stop = if (trial % 3 == 0) turns.random(random) else null
            val delivered = mutableListOf<Long>()
            fun receive(payload: String) {
                val events = transcripts.receive(Json.parseToJsonElement(payload).jsonObject, speaking = false)
                delivered.addAll(events.filterIsInstance<SpeechEvent.Final>().map { it.turnSeq })
            }
            for (id in turns) {
                transcripts.committedLocally(0)
                receive(ack("id$id", if (id == 1) "null" else "\"id" + (id - 1) + "\""))
            }
            for (id in turns.shuffled(random)) {
                val line = final("id$id", if (id == stop) "Stop." else "Sentence $id")
                receive(line)
                if (id == stop) assertTrue(id.toLong() in delivered)
                receive(line)
            }
            assertEquals(delivered.distinct().sorted(), delivered)
            assertTrue(((stop ?: 1)..turns.last).all { it.toLong() in delivered })
            assertFalse(transcripts.hasPendingCommits())
        }
    }

    @Test fun optionalDeltaFieldsAndRepeatTokensDoNotDuplicateEvents() = Session().use { s ->
        s.ready()
        s.feed(speech, 8)
        s.feed(silence, 24)
        val metadata = """{"type":"conversation.item.input_audio_transcription.delta","item_id":"a"}"""
        s.receive(metadata)
        val token = metadata.dropLast(1) + ""","event_id":"one","delta":"ha"}"""
        s.receive(token)
        s.receive(token)
        s.receive(token.replace("one", "two"))
        s.receive(ack("a"))
        s.receive(final("a", " "))
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "Hello"))
        val partials = s.events.filterIsInstance<SpeechEvent.Partial>()
        assertEquals(listOf("ha", "haha", ""), partials.map { it.text })
        assertTrue(partials.all { it.itemId == "a" && it.turnSeq == 1L })
        assertEquals(listOf("Hello"), s.events.filterIsInstance<SpeechEvent.Final>().map { it.text })
    }

    @Test fun takeoverInsideCallbackInvalidatesTheRestOfTheBatch() = Session().use { s ->
        s.ready()
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.receive(ack("a"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "later"))
        s.onReceive = { if (it is SpeechEvent.Final) s.client.discardPending() }
        s.receive(final("a", "first"))
        assertEquals(listOf("first"), s.events.filterIsInstance<SpeechEvent.Final>().map { it.text })
        assertFalse(s.cancelled)
    }

    @Test fun stopDropsOutstandingAndQueuedCallbacksAndCannotRestart() = Session().use { s ->
        s.ready()
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.receive(ack("a"))
        s.receive(ack("b", "\"a\""))
        s.receive(final("b", "later"))
        s.onReceive = { if (it is SpeechEvent.Final) s.close() }
        s.receive(final("a", "first"))
        val sent = s.sent.size
        s.feed(speech, 8)
        s.feed(silence, 24)
        s.receive(final("a", "after stop"))
        s.listener.onFailure(s, Exception("fixture"), null)
        s.client.start()
        assertTrue(s.cancelled && s.sound.closed)
        assertEquals(1, s.connections)
        assertEquals(sent, s.sent.size)
        assertEquals(listOf("first"), s.events.filterIsInstance<SpeechEvent.Final>().map { it.text })
    }

    @Test fun errorsCloseOnceWithoutExposingDiagnostics() {
        val failures = listOf<Session.() -> Unit>(
            { receive("""{"type":"error","error":{"message":"fixture"}}""") },
            { receive("""{"type":"conversation.item.input_audio_transcription.failed","item_id":"a"}""") },
            { listener.onClosing(this, 1000, "fixture") },
            { listener.onFailure(this, Exception("fixture"), null) },
            { receive("not JSON") },
            { sound.failure() },
            { sound.capture(ByteArray(0)) },
            { queued = 65_536; sound.phrase() },
            { time += 3_001; client.checkTimeout() },
            { sound.phrase(); time += 30_001; sound.capture(silence); client.checkTimeout() },
            { sound.phrase(); receive(ack("a", "\"unrelated\"")) },
            { repeat(9) { sound.phrase() } },
        )
        for (fail in failures) Session().use { s ->
            s.ready()
            fail(s)
            assertTrue(s.cancelled && s.sound.closed)
            s.listener.onClosed(s, 1000, "fixture")
            s.receive(final("a", "after failure"))
            val error = s.events.filterIsInstance<SpeechEvent.Error>().single()
            assertEquals(SpeechEvent.Ready, s.events.first())
            assertEquals(error, s.events.last())
            if (error.failure == SpeechFailure.TranscriptTimeout) {
                assertEquals(3, s.events.size)
                assertTrue((s.events[1] as SpeechEvent.Partial).expired)
            } else assertEquals(2, s.events.size)
            assertFalse(error.message.contains("fixture"))
        }
    }

    @Test fun aSpentBudgetIsDifferentFromAuthenticationOrTransientErrors() {
        for ((code, expected) in listOf(
            "organization_spend_limit_exceeded" to SpeechFailure.Quota,
            "insufficient_quota" to SpeechFailure.Quota,
            "invalid_api_key" to SpeechFailure.Provider,
        )) Session().use { s ->
            s.receive("""{"type":"error","error":{"code":"$code","message":"fixture"}}""")
            val error = s.events.single() as SpeechEvent.Error
            assertEquals(expected, error.failure)
            assertFalse(s.sound.opened)
            assertFalse(error.message.contains("fixture"))
        }
    }

    @Test fun microphoneFrameDeadlineStartsAtActualOpenAndObserversAreOptional() {
        for (openingMs in listOf(250L, 2_999L, 3_000L, 3_100L, 8_000L)) {
            val stages = mutableListOf<SpeechStage>()
            var frames = 0
            Session(RealtimeSpeechConfig(
                onStage = { stages.add(it) },
                onPcmFrame = { frames++; error("optional local recognizer unavailable") },
            )).use { s ->
                s.sound.opening = { s.time += openingMs }
                s.ready()
                s.client.checkTimeout()
                assertEquals(listOf(SpeechEvent.Ready), s.events)
                s.feed(silence, 2)
                assertEquals(2, frames)
                assertEquals(
                    listOf(SpeechStage.Connecting, SpeechStage.Configuring, SpeechStage.OpeningMicrophone,
                        SpeechStage.Listening, SpeechStage.FirstFrame),
                    stages,
                )
                s.time += 2_999
                s.client.checkTimeout()
                assertFalse(s.cancelled)
                s.time++
                s.client.checkTimeout()
                assertEquals(SpeechFailure.CaptureTimeout, (s.events.last() as SpeechEvent.Error).failure)
                s.feed(speech)
                assertEquals(2, frames)
            }
        }
        Session().use { s ->
            s.sound.opening = { s.time += 4_500 }
            s.ready()
            s.time += 3_000
            s.client.checkTimeout()
            assertEquals(SpeechFailure.CaptureTimeout, (s.events.last() as SpeechEvent.Error).failure)
        }
    }

    @Test fun stoppingWhileDriverOpensNeverWaitsForDriverOrAnnouncesReady() = Session().use { s ->
        val opening = CountDownLatch(1)
        val resume = CountDownLatch(1)
        s.sound.opening = {
            opening.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }
        val reader = kotlin.concurrent.thread { s.ready() }
        try {
            assertTrue(opening.await(2, TimeUnit.SECONDS))
            s.close()
            assertFalse(s.sound.opened)
            assertTrue(s.cancelled)
        } finally {
            resume.countDown()
            reader.join(2_000)
        }
        assertFalse(reader.isAlive)
        assertTrue(s.sound.closed)
        assertTrue(s.events.isEmpty())
    }

    @Test fun startupCannotReviveAStoppedSessionOrAnnounceAMissingMicrophone() {
        Session().use { s ->
            s.close()
            s.ready()
            s.client.start()
            assertFalse(s.sound.opened)
            assertTrue(s.events.isEmpty() && s.cancelled)
            assertEquals(1, s.connections)
        }
        Session().use { s ->
            s.sound.unavailable = true
            s.ready()
            assertEquals(SpeechFailure.Microphone, (s.events.single() as SpeechEvent.Error).failure)
            assertTrue(s.cancelled && s.sound.closed)
        }
    }

    @Test fun noCaptureOnWrongSettingsOrSetupTimeout() {
        for (response in listOf(READY.replace("24000", "16000"), READY.replace("gpt-live-transcribe", "other"), null)) {
            Session().use { s ->
                if (response != null) s.receive(response) else {
                    s.time += 15_001
                    s.client.checkTimeout()
                }
                s.ready()
                assertFalse(s.sound.opened)
                assertTrue(s.cancelled && s.events.single() is SpeechEvent.Error)
            }
        }
    }

    @Test fun javaSoundReadsMonoSignedLittleEndianAndFailsOnShortRead() {
        var format: AudioFormat? = null
        var closed = false
        var reads = 0
        val line = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TargetDataLine::class.java)) { _, method, args ->
            when (method.name) {
                "open" -> {
                    format = args[0] as AudioFormat
                    assertEquals(5, RealtimeSpeechConfig().audioBufferFrames)
                    assertEquals(5 * FRAME_BYTES, args[1])
                    null
                }
                "start" -> null
                "read" -> if (reads++ == 0) {
                    speech.copyInto(args[0] as ByteArray)
                    speech.size
                } else 0
                "close" -> { closed = true; null }
                else -> error(method.name)
            }
        } as TargetDataLine
        val frames = LinkedBlockingQueue<ByteArray>()
        RealtimeJavaSound(line).use { audio ->
            audio.start({ frames.add(it.copyOf()) }, { frames.add(ByteArray(0)) })
            assertArrayEquals(speech, frames.poll(2, TimeUnit.SECONDS))
            assertEquals(0, frames.poll(2, TimeUnit.SECONDS)?.size)
            val actual = checkNotNull(format)
            assertTrue(actual.encoding == AudioFormat.Encoding.PCM_SIGNED && !actual.isBigEndian)
            assertTrue(actual.channels == 1 && actual.sampleRate == 24_000f && actual.sampleSizeInBits == 16)
        }
        assertTrue(closed)
    }

    @Test fun loopbackStreamsPcmAndReceivesRealWebSocketEventsWithStableItemIds() {
        val events = LinkedBlockingQueue<SpeechEvent>()
        val transport = OkHttpClient.Builder().proxy(NetworkProxy.NO_PROXY).build()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (Json.parseToJsonElement(text).jsonObject.requiredText("type")) {
                        "session.update" -> webSocket.send(READY)
                        "input_audio_buffer.commit" -> {
                            webSocket.send(ack("a"))
                            webSocket.send(delta("a", "Goede "))
                            webSocket.send(final("a", "Goedemorgen"))
                        }
                    }
                }
            }))
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val loopback = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                    transport.newWebSocket(Request.Builder().url(server.url("/live")).build(), listener)
            }
            val sound = Sound()
            OpenAiRealtimeSpeech("fixture", { events.add(it) }, loopback, { sound }, { System.nanoTime() / 1_000_000L }).use { client ->
                client.start()
                assertEquals(SpeechEvent.Ready, events.poll(5, TimeUnit.SECONDS))
                sound.phrase()
                val partial = events.poll(5, TimeUnit.SECONDS) as SpeechEvent.Partial
                assertEquals("Goede ", partial.text)
                assertEquals("Goede", partial.stableText)
                assertEquals("a", partial.itemId)
                val final = events.poll(5, TimeUnit.SECONDS) as SpeechEvent.Final
                assertEquals("Goedemorgen", final.text)
                assertEquals("a", final.itemId)
                assertEquals(partial.turnSeq, final.turnSeq)
            }
        }
        transport.dispatcher.executorService.shutdown()
    }
}
