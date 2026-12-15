package nl.bartvandermeeren.dudan

import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.WakeTarget
import nl.bartvandermeeren.dudan.data.receivePrivateWake
import nl.bartvandermeeren.dudan.data.wakeChannelEnabled
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SteerProtocolTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun api() = HermesApi(OkHttpClient()) { HermesApi.ServerConfig(server.url("/").toString().trimEnd('/'), "secret-key-0123456789") }

    @Test
    fun acceptedSteerSendsTheKeyAndText() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"object":"hermes.run.steer","run_id":"r1","accepted":true,"steer_run_id":"r2","input_id":"i1","replayed":false}"""))
        assertTrue(api().steerRun("r1", "keep last week", "fu-1"))
        val request = server.takeRequest()
        assertEquals("/v1/runs/r1/steer", request.path)
        assertEquals("fu-1", request.getHeader("Idempotency-Key"))
        assertTrue(request.body.readUtf8().contains("keep last week"))
    }

    @Test
    fun aRunThatEndedRefusesWithoutAnError() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"message":"Run is not currently accepting steer input: r1","code":"run_not_accepting_steer"}}"""))
        assertFalse(api().steerRun("r1", "x", "fu-1"))
    }

    @Test
    fun anyOther200IsNotTakenAsSent() = runBlocking {
        // A server without the route that answers with the run's status must not show the steer as sent.
        server.enqueue(MockResponse().setBody("""{"object":"hermes.run","run_id":"r1","status":"running"}"""))
        assertFalse(api().steerRun("r1", "x", "fu-1"))
    }

    @Test
    fun pendingSteerComesBackOnTheRunStatus() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"run_id":"r1","status":"completed","output":"done","pending_steer":"two\nthree"}"""))
        assertEquals("two\nthree", api().runStatus("r1").pendingSteer)
    }

    @Test
    fun pairingRequiresItsOriginalHttpsOriginAndSplitsOutTheOriginBinding() = runBlocking {
        val origin = "https://chat.example.invalid"
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(origin.toByteArray())
        val host = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
        val credentials = listOf("a".repeat(32), "b".repeat(43), "c".repeat(43)).joinToString(".")
        val key = "dudan1.$host.$credentials"
        var attempts = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            attempts++
            val req = chain.request()
            assertEquals("Bearer dudan1.$credentials", req.header("Authorization"))
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body("{}".toResponseBody()).build()
        }.build()
        fun at(base: String) = HermesApi(client) { HermesApi.ServerConfig(base, key) }
        at(origin).verify()
        for (wrong in listOf("http://chat.example.invalid", "https://other.example.invalid", "$origin/path", "$origin:8443")) {
            assertTrue(runCatching { at(wrong).verify() }.exceptionOrNull() is HermesApi.HermesException)
        }
        assertEquals(1, attempts)
    }

    @Test
    fun aPrivateWakeNeedsAnOpaqueIdAndAnExplicitAcknowledgement() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody("""{"v":"1","w":"opaque_test_wake","text":"reject"}"""))
        server.enqueue(MockResponse().setBody("""{"v":"1","w":"opaque_test_wake"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        val client = api()
        assertEquals(null, client.nextPrivateWake())
        assertTrue(runCatching { client.nextPrivateWake() }.isFailure)
        val wake = requireNotNull(client.nextPrivateWake())
        repeat(3) { assertEquals("/v1/push/next", server.takeRequest().path) }
        client.acknowledgePrivateWake(wake)
        val ack = server.takeRequest()
        assertEquals("DELETE", ack.method)
        assertEquals("/v1/push/wakes/opaque_test_wake", ack.path)
    }

    @Test
    fun onlyAnExpiredTargetIsSkippedWhileTransientErrorsLeaveTheWakePending() = runBlocking {
        val client = api()
        for (error in listOf(503, 404)) {
            server.enqueue(MockResponse().setBody("""{"v":"1","w":"opaque_test_wake"}"""))
            server.enqueue(MockResponse().setResponseCode(error))
            if (error == 404) server.enqueue(MockResponse().setResponseCode(204))
            val result = runCatching { client.receivePrivateWake { client.runStatus("test-run") } }
            assertEquals(error == 404, result.isSuccess)
            assertEquals("/v1/push/next", server.takeRequest().path)
            assertEquals("/v1/runs/test-run", server.takeRequest().path)
            if (error == 404) assertEquals("DELETE", server.takeRequest().method)
            else assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun aMutedChannelDoesNotUnregisterOrSilenceTheOtherKindOfWake() {
        for (replies in listOf(false, true)) for (scheduled in listOf(false, true)) {
            val channels = mapOf("replies" to replies, "scheduled" to scheduled)
            assertEquals(replies || scheduled, wakeChannelEnabled(null, channels::getValue))
            assertEquals(replies, wakeChannelEnabled(WakeTarget.Kind.Reply, channels::getValue))
            assertEquals(scheduled, wakeChannelEnabled(WakeTarget.Kind.Heartbeat, channels::getValue))
        }
    }

    @Test
    fun onlyAReceiptForThisRunCountsAndPassiveWakesNameTheExactResult() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"accepted":true,"run_id":"other"}"""))
        assertTrue(runCatching { api().steerRun("r1", "x", "key") }.isFailure)
        server.enqueue(MockResponse().setBody("""{"kind":"heartbeat","session_id":"scheduled","result_id":"entry"}"""))
        val wake = api().pushWake(nl.bartvandermeeren.dudan.data.PushWake("opaque_test_wake"))
        assertEquals("scheduled", wake?.sessionId)
        assertEquals("entry", wake?.resultId)
    }
}
