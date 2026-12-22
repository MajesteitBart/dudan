package nl.bartvandermeeren.dudan.live

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import dev.onvoid.webrtc.*
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import java.awt.image.BufferedImage
import java.net.InetAddress
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.CallAudio
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.desktop.QuickAsk
import nl.bartvandermeeren.dudan.desktop.live.LiveActivationMode
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.shot
import nl.bartvandermeeren.dudan.desktop.waitForText
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.DudanSurface
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.Attachment
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class WindowsCallTest {
    @Test
    fun approvalIsExplicitAndBoundToTheConnection() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        val profile = Files.createTempDirectory("dudan-calls").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val attempts = AtomicInteger()
        val finishDial = CountDownLatch(1)
        val controls = LivePrefs(enabled = true, activationMode = LiveActivationMode.AlwaysOn)
        val mock = MockWebServer()
        mock.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/v1/capabilities" -> MockResponse().setBody(
                    """{"features":{"live":{"version":1,"transport":"webrtc","agent":"Robin","screen":true,"video":true,"voices":["coral","marin"],"default_voice":"marin"}}}""")
                "/api/sessions" -> if (request.method == "POST") {
                    attempts.incrementAndGet()
                    finishDial.await(10, TimeUnit.SECONDS)
                    // Reject before opening any hardware.
                    MockResponse().setResponseCode(409).setBody("{}")
                } else MockResponse().setBody("""{"data":[]}""")
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        try {
            mock.start(InetAddress.getByName("127.0.0.1"), 0)
            val store = DesktopSettings(profile)
            val url = "http://127.0.0.1:${mock.port}"
            runBlocking { store.saveSetup(url, "test-credential", "Alex", "Robin", Harness.Booper) }
            val account = store.current().server.placementAccount()
            val vm = MainViewModel(store, scope)
            runDesktopComposeUiTest(width = 1180, height = 780) {
                val overlay = OverlayHost()
                setContent { DudanRoot(vm, overlay, ChatHostActions(onPickImages = {}, onScreenshot = {}), false) }
                fun dial() {
                    waitUntil(timeoutMillis = 10_000) { onAllNodesWithContentDescription("Call Robin").fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithContentDescription("Call Robin").performClick()
                }
                dial()
                waitForText("Call Robin?")
                onNodeWithText("Server default (Marin)").performClick()
                waitForText("Coral")
                shot("windows-call-voices")
                onNodeWithText("Coral").performClick()
                waitUntil(timeoutMillis = 5_000) { store.prefs.value.callVoices[account] == "coral" }
                shot("windows-call-approval")
                onNodeWithText("Don’t ask again", substring = true).performClick()
                onNodeWithText("Cancel").performClick()
                assertFalse(account in store.prefs.value.callApprovals)
                assertEquals(0, attempts.get())
                dial()
                onNodeWithText("Don’t ask again", substring = true).performClick()
                onNodeWithText("Start call").performClick()
                waitUntil(timeoutMillis = 5_000) { attempts.get() == 1 }
                assertTrue(vm.calls.ongoing)
                assertFalse(vm.calls.controlPrefs(controls).enabled)
                assertFalse(vm.calls.controlPrefs(controls.copy(activationMode = LiveActivationMode.PushToTalk)).enabled)
                finishDial.countDown()
                waitUntil(timeoutMillis = 10_000) { vm.calls.current?.state?.value?.phase == CallPhase.Ended && account in store.prefs.value.callApprovals }
                assertFalse(vm.calls.ongoing)
                assertEquals(controls, vm.calls.controlPrefs(controls))
                runOnIdle { vm.calls.dismiss(vm.calls.current!!) }
                dial()
                waitUntil(timeoutMillis = 10_000) { attempts.get() == 2 }
                assertEquals(2, attempts.get())
            }
            val reopened = DesktopSettings(profile)
            assertTrue(account in reopened.prefs.value.callApprovals)
            assertEquals("coral", reopened.prefs.value.callVoices[account])
            runBlocking {
                reopened.saveSetup(url, "another-credential", "Alex", "Robin", Harness.Booper)
                assertFalse(reopened.current().server.placementAccount() in reopened.prefs.value.callApprovals)
                reopened.setCallApproval(account, false)
            }
            assertTrue(DesktopSettings(profile).prefs.value.callApprovals.isEmpty())
        } finally {
            scope.cancel()
            finishDial.countDown()
            mock.shutdown()
            profile.deleteRecursively()
            Locale.setDefault(previous)
        }
    }

    @Test
    fun onlySharesTheChosenWindowAndKeepsVoiceOnStop() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        val profile = Files.createTempDirectory("dudan-call-panel").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vm = MainViewModel(DesktopSettings(profile), scope)
        val fake = TestCall()
        val call = LiveCall("private", "Robin", LiveCapability("Robin", true, true, false), "auto",
            scope, fake, fake, now = { System.nanoTime() / 1_000_000 }, prepare = {}, onClosed = {})
        val display = CallGrant.Desktop(0, false, "")
        val window = CallGrant.Desktop(1, true, "Sales forecast")
        var returned = false
        var audio by mutableStateOf(CallAudio(speaker = "Unplugged headset"))
        try {
            runDesktopComposeUiTest(width = 456, height = 536) {
                val overlay = OverlayHost()
                setContent {
                    DudanSurface(vm, overlay) {
                        CallPanel(call, sources = { listOf(display, window) },
                            audio = CallAudioPicker(audio, { CallDevices(listOf("Desk mic"), listOf("Headset", "Screen")) },
                                { audio = audio.copy(microphone = it) }, { audio = audio.copy(speaker = it) })) { returned = true }
                    }
                }
                runOnIdle { call.begin(fake); call.event(MediaEvent.TransportUp) }
                waitForText("Connected")
                shot("windows-call-voice")
                onNodeWithText("Audio").performClick()
                waitForText("Desk mic")
                // A device that is gone shows as the Windows default, for both the microphone and the speaker.
                onAllNodesWithText("Windows default").assertCountEquals(2)
                onNodeWithText("Headset").performClick()
                shot("windows-call-audio")
                assertEquals(CallAudio(speaker = "Headset"), audio)
                onNodeWithText("Done").performClick()
                runOnIdle { call.notice(CallNotice.AudioRoute) }
                waitForText("That device didn’t work", timeout = 3_000)
                onNodeWithText("Share screen").performClick()
                waitForText(window.label)
                onNodeWithText("Share").assertIsNotEnabled()
                onNodeWithText(window.label).performClick()
                shot("windows-call-picker")
                assertNull(fake.target)
                onNodeWithText("Share").performClick()
                waitForText("Stop sharing")
                assertEquals(window, fake.target)
                shot("windows-call-sharing")
                onNodeWithText("Mute").performClick()
                waitForText("Unmute")
                waitForText("Mic muted")
                shot("windows-call-muted")
                assertTrue(fake.silent)
                onNodeWithText("Unmute").performClick()
                waitForText("Connected")
                onNodeWithText("Stop sharing").performClick()
                waitUntil(timeoutMillis = 5000) { call.state.value.sharing == Sharing.None }
                assertNull(fake.target)
                assertTrue(call.state.value.connected)
                runOnIdle { call.event(MediaEvent.Reconnecting) }
                waitForText("Reconnecting")
                onNodeWithText("Share screen").assertIsNotEnabled()
                runOnIdle { call.event(MediaEvent.TransportUp) }
                waitForText("Connected")
                onNodeWithText("Hang up").performClick()
                waitUntil(timeoutMillis = 5_000) { returned }
                assertEquals(1, fake.ends)
            }
        } finally {
            scope.cancel()
            profile.deleteRecursively()
            Locale.setDefault(previous)
        }
    }

    /** From the shortcut to the request that opens the call, without media hardware. */
    @Test
    fun shortcutCallsInAFreshChatWithTheChosenVoiceAndLanguage() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        val profile = Files.createTempDirectory("dudan-call-voice").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val opened = java.util.concurrent.LinkedBlockingQueue<String>()
        val voices = java.util.concurrent.atomic.AtomicReference(""""coral","marin"""")
        val mock = MockWebServer()
        mock.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/v1/capabilities" -> MockResponse().setBody(
                        """{"features":{"live":{"version":1,"transport":"webrtc","agent":"Robin","voices":[${voices.get()}]}}}""")
                    path.endsWith("/live") && request.method == "POST" -> {
                        opened.add(path + " " + request.body.readUtf8())
                        MockResponse().setResponseCode(429).setBody("{}")
                    }
                    path == "/api/sessions" && request.method == "POST" -> MockResponse().setBody("{}")
                    else -> MockResponse().setBody("""{"data":[]}""")
                }
            }
        }
        try {
            mock.start(InetAddress.getByName("127.0.0.1"), 0)
            val store = DesktopSettings(profile)
            runBlocking { store.saveSetup("http://127.0.0.1:${mock.port}", "test-credential", "Alex", "Robin", Harness.Booper) }
            val server = store.current().server
            val account = server.placementAccount()
            runBlocking {
                store.setCallVoice(account, "coral")
                store.setCallLanguage("nl")
            }
            val vm = MainViewModel(store, scope)
            val fake = TestCall()
            val calls = DesktopCalls(vm, scope, okhttp3.OkHttpClient()) { _, _ -> fake }
            val asked = AtomicInteger()
            runDesktopComposeUiTest(width = 900, height = 700) {
                setContent { DudanRoot(vm, OverlayHost(), ChatHostActions(onPickImages = {}, onScreenshot = {}), false) }
                fun started() = opened.poll(10, TimeUnit.SECONDS)
                runOnIdle { calls.dialNew { asked.incrementAndGet() } }
                waitUntil(timeoutMillis = 10_000) { calls.offer != null }
                // Nothing is billed before the user agrees, and only the first call asks.
                assertEquals(1, asked.get())
                assertTrue(opened.isEmpty())
                val offer = calls.offer!!
                runOnIdle { calls.offer = null; calls.begin(offer.server, offer.session(), offer.capability, true) }
                val first = started()!!
                assertTrue(first, vm.currentId.value in first && "\"voice\":\"coral\"" in first && "\"language\":\"nl\"" in first)
                waitUntil(timeoutMillis = 10_000) { calls.current?.state?.value?.phase == CallPhase.Ended && account in store.prefs.value.callApprovals }
                // A voice the server dropped falls back to its default.
                voices.set(""""marin"""")
                runOnIdle { calls.dismiss(calls.current!!); calls.dialNew { asked.incrementAndGet() } }
                val second = started()!!
                assertFalse(second, "\"voice\"" in second)
                assertEquals(1, asked.get())
            }
        } finally {
            scope.cancel()
            mock.shutdown()
            profile.deleteRecursively()
            Locale.setDefault(previous)
        }
    }

    @Test
    fun callingKeepsWhatTheUserWasWriting() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        val profile = Files.createTempDirectory("dudan-call-draft").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val mock = MockWebServer()
        mock.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                if (request.requestUrl!!.encodedPath == "/v1/capabilities")
                    """{"features":{"live":{"version":1,"transport":"webrtc","agent":"Robin"}}}""" else """{"data":[]}""")
        }
        try {
            mock.start(InetAddress.getByName("127.0.0.1"), 0)
            val store = DesktopSettings(profile)
            runBlocking { store.saveSetup("http://127.0.0.1:${mock.port}", "test-credential", "Alex", "Robin", Harness.Booper) }
            val vm = MainViewModel(store, scope)
            val photo = Attachment(7, image = PreparedImage(byteArrayOf(1), "data:image/png;base64,AQ=="))
            runDesktopComposeUiTest(width = 900, height = 700) {
                setContent { DudanRoot(vm, OverlayHost(), ChatHostActions(onPickImages = {}, onScreenshot = {}), false) }
                val written = vm.currentId.value
                val quick = runOnIdle { QuickAsk(vm, scope) { null }.apply { newQuestion(); text = "Quick thought" } }
                runOnIdle { vm.composerText = "Unsent plan"; vm.attachments.add(photo); quick.call {} }
                waitForText("Call Robin?")
                onNodeWithText("Cancel").performClick()
                runOnIdle {
                    assertEquals(listOf(written, "Unsent plan"), listOf(vm.currentId.value, vm.composerText))
                    assertEquals(listOf(photo), vm.attachments.toList())
                    quick.open()
                    assertEquals("Quick thought", quick.text)
                    quick.call {}
                }
                waitUntil(timeoutMillis = 10_000) { vm.calls.offer != null }
                runOnIdle {
                    assertEquals(quick.sessionId, vm.calls.offer!!.session())
                    assertEquals(listOf(quick.sessionId, "Quick thought"), listOf(vm.currentId.value, vm.composerText))
                    vm.calls.offer = null
                    vm.newChat()
                    assertEquals(listOf(written, "Unsent plan"), listOf(vm.currentId.value, vm.composerText))
                    assertEquals(listOf(photo), vm.attachments.toList())
                }
            }
        } finally {
            scope.cancel()
            mock.shutdown()
            profile.deleteRecursively()
            Locale.setDefault(previous)
        }
    }

    /** A device can fail after the old stream stopped. The call must come back on one that works. */
    @Test
    fun aFailedDeviceFallsBackToSound() {
        val tried = mutableListOf<String>()
        fun switch(vararg broken: String) = firstWorking("New headset", "Desk") { tried += it; check(it !in broken) }
        assertEquals("New headset", switch())
        assertEquals("Desk", switch("New headset"))
        assertEquals("", switch("New headset", "Desk"))
        assertNull(switch("New headset", "Desk", ""))
        assertEquals(listOf("New headset", "New headset", "Desk", "New headset", "Desk", "", "New headset", "Desk", ""), tried)
    }

    private class TestCall : CallPeer, CallResources, CallApi {
        var target: CallGrant? = null
        var silent = false
        var ends = 0
        override fun foreground(kind: Sharing) = Unit
        override fun chooseOutput(id: Int) = false
        override fun release() = Unit
        override suspend fun offer(video: Boolean) = "v=0"
        override suspend fun answer(sdp: String) = true
        override suspend fun mute(muted: Boolean) { silent = muted }
        override suspend fun share(kind: Sharing, grant: CallGrant?): VideoFeed? {
            target = grant
            return grant?.let { VideoFeed(it).apply {
                preview.value = BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB).apply {
                    createGraphics().apply {
                        color = java.awt.Color.WHITE
                        fillRect(0, 0, 400, 200)
                        color = java.awt.Color(0x2c74d2)
                        for (i in 1..5) fillRect(i * 64, 170 - i * 27, 38, i * 27)
                        dispose()
                    }
                }
            } }
        }
        override suspend fun level() = 0.3f
        override suspend fun close() = Unit
        override suspend fun start(offer: String, language: String, key: String) = Negotiated("call", "answer", 1800)
        override suspend fun heartbeat(id: String, source: Sharing, firstPlayout: Long?, audioActive: Boolean, revision: Int) =
            Pulse("connected", 1800, emptyList(), null, emptyList())
        override suspend fun end(id: String) { ends++ }
        override suspend fun cancelStart(key: String) = Unit
        override suspend fun reference(id: String, request: PictureRequest, jpeg: ByteArray?) = Unit
        override suspend fun stop(id: String, work: String) = false
    }

    /** Exercise both sides of negotiation without opening a microphone, speaker, camera or desktop. */
    @Test
    fun windowsNegotiatesAnEmptyVideoSenderAndOrderedEvents() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        runBlocking {
            val connected = CompletableDeferred<Unit>()
            val local = WindowsPeer(::HeadlessAudioDeviceModule) { if (it == MediaEvent.TransportUp) connected.complete(Unit) }
            val audio = HeadlessAudioDeviceModule()
            val factory = PeerConnectionFactory(audio)
            val gathered = CompletableDeferred<Unit>()
            val events = CompletableDeferred<RTCDataChannel>()
            val remote = factory.createPeerConnection(RTCConfiguration(), object : PeerConnectionObserver {
                override fun onIceCandidate(candidate: RTCIceCandidate) = Unit
                override fun onIceGatheringChange(state: RTCIceGatheringState) {
                    if (state == RTCIceGatheringState.COMPLETE) gathered.complete(Unit)
                }
                override fun onDataChannel(dataChannel: RTCDataChannel) { events.complete(dataChannel) }
            })
            try {
                withTimeout(20_000) {
                    val offer = local.offer(true)
                    assertTrue(usableOffer(offer) && "m=video " in offer && "a=sendonly" in offer)
                    applyDescription { remote.setRemoteDescription(RTCSessionDescription(RTCSdpType.OFFER, offer), it) }
                    applyDescription { remote.setLocalDescription(it) }
                    gathered.await()
                    assertTrue(local.answer(remote.localDescription.sdp))
                    connected.await()
                    val channel = events.await()
                    assertEquals("oai-events", channel.label)
                    assertTrue(channel.isOrdered)
                    local.mute(true)
                    local.mute(false)
                    assertEquals(0f, local.level(), 0.01f)
                    channel.send(RTCDataChannelBuffer(java.nio.ByteBuffer.wrap("""{"type":"session.closed"}""".toByteArray()), false))
                    while (!local.finalized) delay(25)
                    channel.dispose()
                }
            } finally {
                local.close()
                remote.close()
                factory.dispose()
                audio.dispose()
            }
        }
    }

    private suspend fun applyDescription(set: (SetSessionDescriptionObserver) -> Unit) {
        val done = CompletableDeferred<Unit>()
        set(object : SetSessionDescriptionObserver {
            override fun onSuccess() { done.complete(Unit) }
            override fun onFailure(error: String) { done.completeExceptionally(IllegalStateException(error)) }
        })
        done.await()
    }
}
