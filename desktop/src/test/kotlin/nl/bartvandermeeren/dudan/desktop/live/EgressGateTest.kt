package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

class EgressGateTest {
    private val request = Request.Builder().url("https://model.example.test/private?key=secret")
        .header("Authorization", "Bearer sensitive").build()
    private val http = OkHttpClient()
    private val gate = EgressGate { 123L }

    private inner class Socket : WebSocket {
        var sent = 0
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { sent++; return true }
        override fun send(bytes: ByteString) = error("binary")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {}
    }

    private fun payload(image: String, source: String? = null) = Json.parseToJsonElement(
        """{"model":"test","input":[{"text":"private"},{"image_url":"data:image/jpeg;base64,$image"}""" +
            (source?.let { """,{"image_url":{"url":"data:image/jpeg;base64,$it"}}""" } ?: "") + "]}",
    ).jsonObject

    @Test fun plannerChecksBothImageShapesAndRefusesAnUnmaskedSourceBeforeAnySend() {
        val socket = Socket()
        val frame = HelperFrame(frameId = 92, jpegB64 = "QUJD", imageWidth = 246, imageHeight = 126).asMaskedFixture()
        val source = HelperFrame(frameId = 83, jpegB64 = "ZGVm", imageWidth = 100, imageHeight = 80).asMaskedFixture()
        assertThrows(HelperCaptureBlockedException::class.java) {
            gate.plan(socket, payload(frame.jpegB64, "unmasked"), false)
        }
        assertThrows(HelperCaptureBlockedException::class.java) {
            gate.modelCall(http, request, EgressPurpose.Planner, payload("unmasked"))
        }
        assertThrows(HelperCaptureBlockedException::class.java) {
            val unknown = Json.parseToJsonElement("""{"attachment":"data:image/png;base64,QUJD"}""").jsonObject
            gate.modelCall(http, request, EgressPurpose.Decision, unknown)
        }
        assertEquals(0, socket.sent)
        assertTrue(gate.entries().isEmpty())

        val payload = payload(frame.jpegB64, source.jpegB64)
        assertTrue(gate.plan(socket, payload, false))
        val call = gate.modelCall(http, request, EgressPurpose.Planner, payload)
        val items = gate.entries()
        assertEquals(6, items.size)
        assertEquals(2 * call.request().body!!.contentLength(), items.sumOf { it.bytes })
        assertEquals(listOf(246, 100, 246, 100), items.mapNotNull { it.width })
        assertEquals(listOf(126, 80, 126, 80), items.mapNotNull { it.height })
        assertTrue(items.all { it.timeMs == 123L && it.host == "model.example.test" && it.retention.isNotBlank() })
        assertTrue(items.all { (it.estimatedUsd ?: 0.0) > 0.0 })
        for (secret in listOf("private", "secret", "sensitive", "QUJD", "ZGVm")) {
            assertFalse(items.toString().contains(secret))
        }
    }

    @Test fun plannerRetainsConnectionRecoveryAndChargesEachExchangeWithoutFollowingRedirects() {
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setResponseCode(408))
            server.enqueue(MockResponse().setResponseCode(200))
            val request = Request.Builder().url(server.url("/planner")).build()
            val frame = HelperFrame(jpegB64 = "cmV0cnk=").asMaskedFixture()
            val body = payload(frame.jpegB64)
            val call = gate.modelCall(http, request, EgressPurpose.Planner, body)
            call.execute().use { assertEquals(200, it.code) }
            assertEquals(2, server.requestCount)
            val items = gate.entries()
            assertEquals(2, items.count { it.kind == EgressKind.Text })
            assertEquals(2, items.count { it.kind == EgressKind.Image })
            assertEquals(server.takeRequest().bodySize + server.takeRequest().bodySize, items.sumOf { it.bytes })
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", server.url("/other")))
            server.enqueue(MockResponse().setResponseCode(200))
            gate.modelCall(http, request, EgressPurpose.Planner, body).execute().use { assertEquals(307, it.code) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun wholeScreenPermissionCannotBeReusedByAConnectionRetry() {
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setResponseCode(408))
            server.enqueue(MockResponse().setResponseCode(200))
            val request = Request.Builder().url(server.url("/planner")).build()
            val frame = FramePrivacy.acceptNative(
                HelperFrame(foregroundHwnd = 1, jpegB64 = "d2lkZQ==", maskedRegions = 1, wholeScreen = true), true,
            )
            gate.modelCall(http, request, EgressPurpose.Planner, payload(frame.jpegB64), readOnly = true)
                .execute().use { assertEquals(408, it.code) }
            assertEquals(1, server.requestCount)
            assertEquals(1, gate.entries().count { it.kind == EgressKind.Image })
        }
    }

    @Test fun chatRejectsSwappedBytesAndTracksOnlyTheActualDispatch() = runBlocking {
        val jpeg = HelperFrame(jpegB64 = "dGVzdA==").asMaskedFixture().jpegB64
        val url = "data:image/jpeg;base64,$jpeg"
        val server = "https://chat.example.test/secret"
        val result = runCatching {
            gate.handoff(server, "sensitive", PreparedImage(byteArrayOf(123), url)) { fail("unexpected dispatch") }
        }
        assertTrue(result.exceptionOrNull() is HelperCaptureBlockedException)
        assertTrue(gate.entries().isEmpty())
        gate.handoff(server, "é", PreparedImage(Base64.getDecoder().decode(jpeg), url)) {}
        assertEquals(listOf(2L, 8L), gate.entries().map { it.bytes })
        assertTrue(gate.entries().all { it.host == "chat.example.test" && it.purpose == EgressPurpose.Clark })
    }

    @Test fun transcriptionCountsEncodedFormAndWavSeparatelyAndRejectsOtherUploads() {
        fun upload(mime: String): Request {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", "test")
                .addFormDataPart("file", "test.wav", ByteArray(32044).toRequestBody(mime.toMediaType()))
                .build()
            return request.newBuilder().post(body).build()
        }
        assertThrows(IllegalArgumentException::class.java) {
            gate.call(http, upload("image/jpeg"), EgressPurpose.Transcription, 32044)
        }
        val wav = upload("audio/wav")
        gate.call(http, wav, EgressPurpose.Transcription, 32044)
        val items = gate.entries()
        assertEquals(2, items.size)
        assertEquals(wav.body!!.contentLength(), items.sumOf { it.bytes })
        val audio = items.single { it.kind == EgressKind.Audio }
        assertEquals(32044L, audio.bytes)
        assertEquals(LiveTokenBudget.STT_CLIP_USD_PER_SEC, audio.estimatedUsd!!, 0.00000001)
    }

    @Test fun sessionSummarySurvivesLedgerRolloverAndResetsWithCostMeter() {
        val budget = LiveTokenBudget()
        val gate = budget.egress
        val socket = Socket()
        repeat(4099) { gate.speech(socket, "encoded", 960) }
        gate.modelCall(http, request, EgressPurpose.Decision, Json.parseToJsonElement("""{"text":"secret"}""").jsonObject)
        gate.call(http, Request.Builder().url("https://source.example.test/query").build(), EgressPurpose.Connection)
        assertEquals(4096, gate.entries().size)
        val totals = gate.summary.value
        assertEquals(3, totals.size)
        val audio = totals.single { it.kind == EgressKind.Audio }
        assertEquals(4099L, audio.items)
        assertEquals(4099L * 7, audio.bytes)
        assertEquals(0.02 * LiveTokenBudget.REALTIME_AUDIO_USD_PER_SEC, gate.entries().first().estimatedUsd!!, 0.00000001)
        assertFalse(gate.entries().toString().contains("encoded"))
        budget.resetAll()
        assertTrue(gate.summary.value.isEmpty() && gate.entries().isEmpty())
    }

    @Test fun explicitWholeScreenQuestionRequiresOneApprovalAndCannotBeReplayedOrUsedForActions() = runBlocking {
        val ctx = ConversationContext("", partial = false, pending = false, sharingScreen = true)
        val name = ConversationIntent.WholeScreenQuestion.name
        assertTrue(name in conversationChoices("Describe the whole screen", ctx))
        assertFalse(name in conversationChoices("Describe the whole screen", ctx.copy(partial = true)))
        assertFalse(name in conversationChoices("Describe the whole screen", ctx.copy(sharingScreen = false)))
        assertFalse(name in conversationChoices("Describe the whole screen", ctx, acting = true))
        val task = HelperFrame(foregroundHwnd = 1, jpegB64 = "dGFzaw==", maskedRegions = 1)
        val base = FakeLiveHelper(task)
        val helper = object : LiveHelper by base {
            var captures = 0
            override suspend fun snapshotWholeScreen(): HelperFrame {
                captures++
                return FramePrivacy.acceptNative(task.copy(wholeScreen = true, jpegB64 = "bW9uaXRvcg=="), true)
            }
        }
        val approvals = LiveApprovals()
        suspend fun ask(allow: Boolean): String? {
            val result = async(start = CoroutineStart.UNDISPATCHED) { helper.approvedMonitorImage(approvals) { true } }
            approvals.respond(approvals.pending.value!!.id, allow)
            return result.await()
        }
        assertNull(ask(false))
        assertEquals(0, helper.captures)
        val monitor = payload(ask(true)!!)
        assertEquals(1, helper.captures)
        assertThrows(HelperCaptureBlockedException::class.java) { gate.plan(Socket(), monitor, false) }
        assertTrue(gate.plan(Socket(), monitor, true))
        assertThrows(HelperCaptureBlockedException::class.java) { gate.plan(Socket(), monitor, true) }
        Unit
    }

    @Test fun unrelatedDocumentTitlesStayOutOfPlannerText() {
        val active = HelperWindow(1, "Task", "one", focused = true)
        val other = HelperWindow(2, "Unrelated project", "two")
        val context = StreamingPlanner(http).buildUserContext(PlannerRequest(
            "inspect", HelperFrame(foregroundHwnd = 1), listOf(active, other), emptyList(), 1,
        ))
        assertTrue(context.contains("Task"))
        assertFalse(context.contains("Unrelated project"))
        val memory = LiveMemory()
        memory.recordLocation(other.title)
        memory.recordLocation(active.title)
        assertEquals(other.title, memory.previousLocation()?.windowTitle)
        assertFalse(memory.context(includeLocations = false).contains(other.title))
        assertFalse(memory.plannerContext("inspect").contains(other.title))
    }

    @Test fun liveTransportsCannotDispatchAroundTheGate() {
        val dir = "src/main/kotlin/nl/bartvandermeeren/dudan/desktop/live"
        val root = listOf(File(dir), File("desktop/$dir")).first { it.isDirectory }
        val direct = Regex("""\b(newCall|newWebSocket|openConnection|openStream|sendAsync|HttpURLConnection|HttpClient|WebSocketClient)\b|\.send\s*\(""")
        val violations = mutableListOf<String>()
        for (file in root.walkTopDown().filter { it.extension == "kt" && it.name != "EgressGate.kt" }) {
            val lines = file.readLines()
            for ((index, line) in lines.withIndex()) {
                val dispatch = line.contains("engine.handoffLive(") || line.contains("engine.stopLive(") ||
                    line.contains("onAskAgent(")
                if (direct.containsMatchIn(line) || dispatch &&
                    !lines.subList((index - 1).coerceAtLeast(0), index + 1).any { it.contains("egress.handoff(") }
                ) violations += file.name + ":" + (index + 1)
            }
        }
        assertEquals("Route new Live clients through EgressGate", emptyList<String>(), violations)
    }
}
