package nl.bartvandermeeren.dudan

import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.data.HermesApi
import okhttp3.OkHttpClient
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
}
