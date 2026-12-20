package nl.bartvandermeeren.dudan.live

import org.junit.Assert.*
import org.junit.Test

class LiveOutputTest {
    @Test fun onlyAnExplicitlyRememberedInAppCallSkipsConfirmation() {
        assertTrue(needsLiveApproval(external = false, remembered = false))
        assertFalse(needsLiveApproval(external = false, remembered = true))
        assertTrue(needsLiveApproval(external = true, remembered = true))
        assertTrue(needsLiveApproval(external = true, remembered = false))
    }

    private val phone = Output(1, OutputKind.Phone)
    private val speaker = Output(2, OutputKind.Loudspeaker)
    private val headset = Output(3, OutputKind.Bluetooth)

    @Test fun speakerSwitchUsesTheConfirmedRouteAndKeepsTheChooserForHeadsets() {
        val state = CallState(outputs = listOf(speaker, phone), output = phone)
        assertEquals(speaker, state.speakerTarget())
        assertEquals(phone, state.copy(output = speaker).speakerTarget())
        assertNull(state.copy(output = null).speakerTarget())
        assertNull(state.copy(outputs = listOf(phone)).speakerTarget())
        assertNull(state.copy(outputs = state.outputs + headset).speakerTarget())
        assertNull(state.copy(output = headset).speakerTarget())
    }

    @Test fun anUnconfirmedSpeakerRequestDoesNotDisableHeadsetProtection() {
        val guard = PrivateOutputGuard()
        assertFalse(guard.needsReceiver(headset))
        guard.selected(speaker)
        assertFalse(guard.needsReceiver(headset))
        assertEquals(speaker, guard.pending)
        guard.selected(null) // Verification timed out with the headset still active.
        assertTrue(guard.needsReceiver(speaker))
    }

    @Test fun staleDeviceCallbacksDoNotConfirmADifferentHeadsetOrOverrideANewerChoice() {
        val guard = PrivateOutputGuard()
        guard.selected(headset)
        assertFalse(guard.needsReceiver(headset.copy(id = 7)))
        assertEquals(headset, guard.pending)
        assertFalse(guard.needsReceiver(headset))
        assertNull(guard.pending)
        guard.selected(speaker)
        guard.selected(phone)
        assertTrue(guard.needsReceiver(speaker))
        assertEquals(phone, guard.pending)
        assertFalse(guard.needsReceiver(phone))
        assertNull(guard.pending)
    }
}
