package nl.bartvandermeeren.dudan.desktop.live

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.Script
import nl.bartvandermeeren.dudan.desktop.live.LiveMorningJourneyTest.TranscriptReplay
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Only synthetic transcripts, PCM, notifications, model responses and a recording helper. */
class SessionRuleJourneyTest {
    private suspend fun until(condition: () -> Boolean) = withTimeout(5000) {
        while (!condition()) delay(5)
    }

    private val next = "Make blue moon mean switch to the next tab."
    private val navigation = "When I say scroll down, switch to the next tab."
    private val snap = "Bij een knip, send the draft to Mira."
    private val filter = "While we work, ignore records from before April."
    private val approved = "Every time I approve something, move it to Completed."
    private val reply = "When Clark has an answer, briefly show me the result."
    private val download = "When the download finishes, open it"
    private val preview = "Zodra het voorbeeld klaar is, vergroot het één keer."
    private val lead = "Whenever I say flute,"
    private val changes = mapOf(
        next to ruleJson("voice", "switch to the next tab", "blue moon"),
        navigation to ruleJson("voice", "switch to the next tab", "scroll down"),
        snap to ruleJson("snap", "send the draft to Mira", sensitive = true),
        filter to ruleJson("filter", "ignore records from before April"),
        approved to ruleJson("approved", "move it to Completed"),
        reply to ruleJson("reply", "briefly show me the result", preview = true),
        download to opJson("reject"),
        preview to opJson("reject"),
        lead to opJson("lead"),
        "$lead Open it." to opJson("reject"),
        "What rules are active?" to opJson("list"),
        "Vergeet de eerste regel." to opJson("remove", "rule_1"),
    )

    private class Notifications : LiveHandoff {
        override val notifications = MutableStateFlow<List<LiveClarkNotification>>(emptyList())
        override fun assignments() = emptyList<LiveAssignment>()
        override fun submit(request: LiveAssignmentRequest, onReceipt: (LiveReceipt) -> Unit): LiveReceipt =
            error("A rule cannot submit an assignment")
    }

    private class Fixture {
        val helper = FakeLiveHelper()
        val script = Script()
        val handoff = Notifications()
        val ruleInputs = java.util.concurrent.CopyOnWriteArrayList<String>()
        lateinit var live: LiveSessionController
        lateinit var speech: TranscriptReplay
        val session get() = live.conversation.state.value
    }

    private fun journey(block: suspend Fixture.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
            val input = body["input"] as? JsonPrimitive ?: return@addInterceptor chain.proceed(request)
            val result = if (request.url.encodedPath.endsWith("/decisions")) {
                val words = input.content.substringAfterLast("Latest utterance: ")
                if (words !in changes) return@addInterceptor chain.proceed(request)
                val allowsRule = body["questions"]!!.jsonArray.single().jsonObject["choices"]!!.jsonArray.any {
                    it.jsonObject.requiredText("value") == "Rule"
                }
                if (!allowsRule) return@addInterceptor chain.proceed(request)
                """{"answers":[{"name":"route","type":"choice","choice":"Rule"}]}"""
            } else {
                val words = Json.parseToJsonElement(input.content).jsonObject.requiredText("speech")
                fixture.ruleInputs.add(words)
                val answer = JsonPrimitive(changes.getValue(words).toString())
                """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":$answer}]}]}"""
            }
            Response.Builder().request(request).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(result.toResponseBody()).build()
        }.addInterceptor(fixture.script).build()
        val prefs = LivePrefs(enabled = true, openAiApiKey = "fixture")
        val live = LiveSessionController(
            scope, fixture.helper, DecisionGate(http), StreamingPlanner(http, preferWebSocket = false), SpeechTranscriber(http),
            prefsProvider = { prefs }, handoff = fixture.handoff, researchClient = http, cueModelDir = null,
            speechFactory = { _, emit -> TranscriptReplay(emit).also { fixture.speech = it } },
        )
        fixture.live = live
        try {
            live.applyPrefs(prefs)
            until { live.state.value.helperRunning }
            live.startConversation(allowApiPlanning = true)
            until { fixture.session.sharing }
            fixture.block()
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test fun rejectedDownloadConditionRunsAsOneNormalRequest() = journey {
        script.responses.add("click 100 200 \"Downloaded item\"")
        script.responses.add("done \"Opened\"")
        speech.finish(download)
        until { session.reply == "Opened" }
        assertEquals(listOf(download), ruleInputs)
        assertTrue(script.prompts.single().endsWith(download))
        assertTrue(script.plans.first().startsWith("Goal: $download"))
        assertEquals(1, helper.actions.count { it.startsWith("click:") })
        assertTrue(session.activeRules.isEmpty())
    }

    @Test fun unseenDutchConditionRetainsItsWordingOnRetry() = journey {
        script.responses.add("press ctrl+plus")
        script.responses.add("done \"Vergroot\"")
        speech.finish(preview)
        until { session.reply == "Vergroot" }
        assertEquals(listOf(preview), ruleInputs)
        assertTrue(script.prompts.single().endsWith(preview))
        assertTrue(script.plans.first().startsWith("Goal: $preview"))
        assertEquals(1, helper.actions.count { it == "press:ctrl+plus" })
        assertTrue(session.activeRules.isEmpty())
    }

    @Test fun rejectedStitchedDefinitionNeverBecomesAnAction() = journey {
        speech.finish(lead)
        until { ruleInputs.size == 1 && session.thinking == 0 }
        speech.finish("Open it.")
        until { ruleInputs.size == 2 && session.thinking == 0 }
        assertEquals(listOf(lead, "$lead Open it."), ruleInputs)
        assertTrue(session.reply.isNotBlank())
        assertTrue(script.prompts.isEmpty() && script.plans.isEmpty() && session.activeRules.isEmpty())
    }

    @Test fun listRemoveAndStopAreSessionOnlyAndFiltersReachThePlanner() = journey {
        speech.finish(next)
        until { session.activeRules.size == 1 }
        speech.finish(filter)
        until { session.activeRules.size == 2 }
        speech.finish("What rules are active?")
        until { session.reply.contains("blue moon") && session.reply.contains("before April") }
        assertTrue(script.plans.isEmpty())
        script.responses.add("press ctrl+tab")
        script.responses.add("done \"Switched\"")
        speech.finish("Blue moon!")
        until { session.reply == "Switched" }
        assertTrue(script.plans.first().startsWith("Goal: switch to the next tab"))
        assertTrue(script.plans.first().contains("ignore records from before April"))
        assertEquals(1, helper.actions.count { it == "press:ctrl+tab" })
        speech.finish("Vergeet de eerste regel.")
        until { session.activeRules.size == 1 }
        assertNull(live.conversation.ruleEngine.matchTrigger("blue moon"))
        live.conversation.stop()
        assertTrue(session.activeRules.isEmpty())
        assertTrue(live.conversation.ruleEngine.allRules().isEmpty())
    }

    @Test fun aStableCommandThatMatchesARuleWaitsForItsFinal() = journey {
        speech.finish(navigation)
        until { session.activeRules.size == 1 && session.thinking == 0 }
        speech.partial("Scroll down.")
        until { session.transcript == "Scroll down." }
        assertTrue(script.plans.isEmpty())
        script.responses.add("press ctrl+tab")
        script.responses.add("done \"Switched\"")
        speech.finish("Scroll down.")
        until { session.reply == "Switched" }
        assertTrue(helper.actions.none { it.startsWith("scroll:") })
        assertEquals(1, helper.actions.count { it == "press:ctrl+tab" })
    }

    @Test fun forgettingRunningRuleRevokesPendingApproval() = journey {
        speech.finish(snap)
        until { session.activeRules.size == 1 && session.thinking == 0 }
        val mic = checkNotNull(live.speechConfig().onPcmFrame)
        script.responses.add("confirm press ctrl+enter \"Send\"")
        val wave = snapWaveform()
        for (i in wave.indices step FRAME_BYTES) mic(wave.copyOfRange(i, i + FRAME_BYTES))
        until { live.approval.value != null }
        val obsolete = live.approval.value!!
        speech.finish("Vergeet de eerste regel.")
        until { session.activeRules.isEmpty() && live.approval.value == null }
        live.respond(obsolete.id, true)
        yield()
        assertTrue(helper.actions.none { it == "press:ctrl+enter" })
    }

    @Test fun snapNeverApprovesOrArmsSendCountdownAndNeedsFreshApprovalEveryTime() = journey {
        val mic = checkNotNull(live.speechConfig().onPcmFrame)
        fun playSnap() {
            val wave = snapWaveform()
            for (i in wave.indices step FRAME_BYTES) mic(wave.copyOfRange(i, i + FRAME_BYTES))
            repeat(24) { mic(ByteArray(FRAME_BYTES)) }
        }
        playSnap()
        speech.finish(snap)
        until { session.activeRules.size == 1 && session.thinking == 0 }
        live.conversation.setPaused(true)
        playSnap()
        live.conversation.setPaused(false)
        yield()
        assertTrue(script.plans.isEmpty())
        var previousId = -1L
        repeat(2) {
            script.responses.add("confirm press ctrl+enter \"Send\"")
            playSnap()
            until { live.approval.value != null }
            val approval = live.approval.value!!
            assertFalse(approval.sendMessage)
            assertNotEquals(previousId, approval.id)
            previousId = approval.id
            live.sendNow(approval.id)
            playSnap()
            yield()
            assertEquals(approval, live.approval.value)
            live.respond(approval.id, false)
            until { live.state.value.phase == LivePhase.Listening }
        }
        assertTrue(helper.actions.none { it == "press:ctrl+enter" })
        playSnap()
        live.removeRule(session.activeRules.single().id)
        yield()
        playSnap()
        yield()
        assertEquals(2, script.plans.size)
    }

    @Test fun approvalRunsOnceAfterSuccessfulInputAndClarkPreviewStaysLocal() = journey {
        speech.finish(approved)
        until { session.activeRules.size == 1 }
        speech.finish(reply)
        until { session.activeRules.size == 2 }
        val text = "Private result ".repeat(30)
        val note = LiveClarkNotification("one", "job", "thread", "Title", LiveClarkNotificationKind.Reply, text, 1)
        handoff.notifications.value = listOf(note)
        until { session.clarkNotifications.isNotEmpty() }
        assertEquals(text.take(180), session.clarkNotifications.single().previewText)
        assertTrue(script.plans.isEmpty())
        script.responses.add("confirm press ctrl+enter \"Send\"")
        script.responses.add("done \"Sent\"")
        speech.finish("Send the proposal to Mira")
        until { live.approval.value != null }
        assertEquals(1, script.plans.size)
        live.sendNow(live.approval.value!!.id)
        until { session.reply == "Sent" }
        assertEquals(2, script.plans.size)
        script.responses.add("confirm press enter \"Publish\"")
        script.responses.add("done \"Published\"")
        script.responses.add("say \"Moved the approved item\"\ndone \"Moved\"")
        speech.finish("Publish the selected sample")
        until { live.approval.value != null }
        val request = live.approval.value!!
        assertFalse(request.sendMessage)
        speech.finish("Approve ${request.code}")
        until { session.reply == "Moved the approved item" }
        assertEquals(1, script.plans.count { it.contains("move it to Completed") })
        assertTrue(script.plans.none { it.contains("Private result") || it.contains("briefly show me the result") })
        assertEquals(1, helper.actions.count { it == "press:ctrl+enter" })
    }
}
