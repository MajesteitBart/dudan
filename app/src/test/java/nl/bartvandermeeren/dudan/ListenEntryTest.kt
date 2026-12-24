package nl.bartvandermeeren.dudan

import android.service.voice.VoiceInteractionSession
import nl.bartvandermeeren.dudan.assist.OpenMode
import nl.bartvandermeeren.dudan.assist.Opener
import nl.bartvandermeeren.dudan.assist.isSystemGesture
import nl.bartvandermeeren.dudan.assist.waitsForService
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.ui.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenEntryTest {
    private val connected = AppSettings(serverUrl = "https://example.invalid", apiKey = "fixture", harness = Harness.Booper)

    @Test
    fun allAssistantEntrypointsPreferLiveOnlyWhenSelectedOnBooper() {
        val live = connected.copy(liveOnInvoke = true, listenOnInvoke = false)
        val fallback = MainViewModel.VoiceRequest(live = false, external = true, account = null, assistant = true)
        for (settings in listOf(connected, live.copy(harness = Harness.Hermes), live.copy(apiKey = ""))) {
            Opener.entries.forEach { assertEquals(null, it.liveMode(settings, trusted = true)) }
            assertFalse(fallback.opensLive(settings))
        }
        assertTrue(fallback.opensLive(live))
        assertFalse(fallback.copy(assistant = false).opensLive(live))
        assertTrue(fallback.copy(assistant = false, live = true).opensLive(connected))
        assertEquals(OpenMode.Live, Opener.Assist.liveMode(live, trusted = true))
        assertEquals(OpenMode.Live, Opener.WakeWord.liveMode(live, trusted = true))
        assertEquals(OpenMode.ConfirmLive, Opener.ListenEntry.liveMode(live, trusted = true))
        Opener.entries.forEach { assertEquals(OpenMode.ConfirmLive, it.liveMode(live, trusted = false)) }
    }

    @Test
    fun widgetAndAssistantCallsAlwaysAllocateNewThreadsRegardlessOfTrust() {
        var count = 0
        fun allocate(profile: ModelProfile) = "$profile-${++count}"
        val widget = MainViewModel.VoiceRequest(live = true, external = false, account = "account", assistant = false)
        assertEquals("Chats-1", widget.newThread(::allocate))
        assertEquals("Chats-2", widget.newThread(::allocate))
        assertEquals("Assistant-3", widget.copy(assistant = true).newThread(::allocate))
        assertEquals("Assistant-4", widget.copy(assistant = true, external = true, live = false).newThread(::allocate))
        assertEquals(null, widget.copy(live = false).newThread(::allocate))
        assertEquals(4, count)
    }

    @Test
    fun onlySystemGesturesAndPhysicalButtonsIdentifyUserInvocations() {
        val data = VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
        assertFalse(isSystemGesture(0))
        assertFalse(isSystemGesture(data))
        for (source in listOf(VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE, VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK)) {
            assertTrue(isSystemGesture(data or source))
            assertFalse(isSystemGesture(data or source or VoiceInteractionSession.SHOW_SOURCE_APPLICATION))
        }
    }

    @Test
    fun theListenEntryAndTheWakeWordListenAlsoWithListenRightAwayOff() {
        assertTrue(Opener.ListenEntry.listens(listenOnInvoke = false))
        assertTrue(Opener.WakeWord.listens(listenOnInvoke = false))
        assertFalse(Opener.Assist.listens(listenOnInvoke = false))
        Opener.entries.forEach { assertTrue(it.listens(listenOnInvoke = true)) }
    }

    @Test
    fun aSystemInvocationRequestsVoiceWhenEnabledEvenBeforeTheFirstPermissionGrant() {
        assertTrue(Opener.from(null).listens(listenOnInvoke = true))
        assertFalse(Opener.from(null).listens(listenOnInvoke = false))
    }

    @Test
    fun theShowArgumentsNameTheOpener() {
        Opener.entries.forEach { assertEquals(it, Opener.from(it.name)) }
        // The side button and other apps asking for the assistant name none.
        assertEquals(Opener.Assist, Opener.from(null))
        assertEquals(Opener.Assist, Opener.from("Bixby"))
    }

    @Test
    fun itWaitsOnlyForAnAssistantServiceThatIsStillConnecting() {
        assertTrue(waitsForService(connected = false, isAssistant = true))
        // A connected service that failed to show won't connect again, so the app opens right away.
        assertFalse(waitsForService(connected = true, isAssistant = true))
        // Without the assistant role there's no service to wait for.
        assertFalse(waitsForService(connected = false, isAssistant = false))
    }
}
