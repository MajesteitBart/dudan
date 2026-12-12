package nl.bartvandermeeren.dudan

import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.data.PushDevices
import nl.bartvandermeeren.dudan.data.PushRegistrar
import nl.bartvandermeeren.dudan.data.PushRegistrationState
import nl.bartvandermeeren.dudan.data.PushTransport
import nl.bartvandermeeren.dudan.data.PushWake
import nl.bartvandermeeren.dudan.data.WakeDeduper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushWakeTest {

    private val wakeId = "w_0123456789abcdef"

    @Test
    fun onlyAnExactVersionOneWakeIsAccepted() {
        assertEquals(PushWake(wakeId), PushWake.parse(mapOf("v" to "1", "w" to wakeId)))
        assertNull(PushWake.parse(mapOf("v" to "2", "w" to wakeId)))
        assertNull(PushWake.parse(mapOf("v" to "1", "w" to "short")))
        assertNull(PushWake.parse(mapOf("v" to "1", "w" to "../../v1/runs/x/stop")))
        assertNull(PushWake.parse(mapOf("v" to "1")))
    }

    @Test
    fun contentInAPushIsNeverPassedOn() {
        // A provider or a forged push can add fields; the app only keeps the wake id.
        val wake = PushWake.parse(mapOf("v" to "1", "w" to wakeId, "body" to "secret reply", "session_id" to "s1"))
        assertEquals(PushWake(wakeId), wake)
    }

    @Test
    fun eachWakeNotifiesOnceEvenAcrossRestarts() {
        val dedup = WakeDeduper()
        assertTrue(dedup.firstSeen("a"))
        assertFalse(dedup.firstSeen("a"))
        val restored = WakeDeduper(dedup.snapshot())
        assertFalse(restored.firstSeen("a"))
    }

    @Test
    fun dedupForgetsTheOldestBeyondCapacity() {
        val dedup = WakeDeduper(capacity = 2)
        dedup.firstSeen("a"); dedup.firstSeen("b"); dedup.firstSeen("c")
        assertEquals(listOf("b", "c"), dedup.snapshot())
        assertTrue(dedup.firstSeen("a"))
    }

    // ---- Registration, against local doubles ----------------------------------------------------

    private class FakeTransport(var current: String?) : PushTransport {
        var revoked = 0
        override suspend fun token() = current
        override suspend fun revoke() { revoked++ }
    }

    private class FakeServer(val supported: Boolean = true) : PushDevices {
        val devices = linkedMapOf<String, String>()
        private var next = 0
        override suspend fun registerPushDevice(token: String, instance: String): String? {
            if (!supported) return null
            val id = "d${next++}"
            devices[id] = token
            return id
        }
        override suspend fun unregisterPushDevice(deviceId: String) { devices.remove(deviceId) }
    }

    private val hash: (String) -> String = { "h:" + it.hashCode() }

    @Test
    fun registersOnceAndReplacesARefreshedToken() = runBlocking {
        val transport = FakeTransport("t1")
        val server = FakeServer()
        val registrar = PushRegistrar(transport, hash)
        var state = registrar.sync(null, null, "acct", server, "inst", enabled = true)
        state = registrar.sync(state, server, "acct", server, "inst", enabled = true)
        assertEquals(listOf("t1"), server.devices.values.toList())
        transport.current = "t2"
        state = registrar.sync(state, server, "acct", server, "inst", enabled = true)
        assertEquals(listOf("t2"), server.devices.values.toList())
        assertEquals(state.deviceId, server.devices.keys.single())
    }

    @Test
    fun turningNotificationsOffOrLosingTheTokenUnregisters() = runBlocking {
        val transport = FakeTransport("t1")
        val server = FakeServer()
        val registrar = PushRegistrar(transport, hash)
        var state = registrar.sync(null, null, "acct", server, "inst", enabled = true)
        state = registrar.sync(state, server, "acct", server, "inst", enabled = false)
        assertTrue(server.devices.isEmpty())
        assertNull(state.deviceId)
        state = registrar.sync(state, server, "acct", server, "inst", enabled = true)
        transport.current = null
        state = registrar.sync(state, server, "acct", server, "inst", enabled = true)
        assertTrue(server.devices.isEmpty())
    }

    @Test
    fun switchingAccountsRemovesTheOldRegistrationFirst() = runBlocking {
        val transport = FakeTransport("t1")
        val oldServer = FakeServer()
        val newServer = FakeServer()
        val registrar = PushRegistrar(transport, hash)
        val first = registrar.sync(null, null, "acct-a", oldServer, "inst", enabled = true)
        val second = registrar.sync(first, oldServer, "acct-b", newServer, "inst", enabled = true)
        assertTrue(oldServer.devices.isEmpty())
        assertEquals(1, newServer.devices.size)
        assertEquals("acct-b", second.account)
    }

    @Test
    fun aServerWithoutPushIsAskedOnceAndTheAppKeepsWorking() = runBlocking {
        val server = FakeServer(supported = false)
        val registrar = PushRegistrar(FakeTransport("t1"), hash)
        val state = registrar.sync(null, null, "acct", server, "inst", enabled = true)
        assertTrue(state.unsupported)
        assertEquals(state, registrar.sync(state, server, "acct", server, "inst", enabled = true))
    }

    @Test
    fun anUnconfiguredBuildHasNoPushAndRegistersNothing() = runBlocking {
        val server = FakeServer()
        val state = PushRegistrar(PushTransport.None, hash).sync(null, null, "acct", server, "inst", enabled = true)
        assertNull(state.deviceId)
        assertTrue(server.devices.isEmpty())
    }
}
