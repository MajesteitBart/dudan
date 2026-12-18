package nl.bartvandermeeren.dudan

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.placementAccount
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class LiveStopAdmissionTest {
    @Test fun pauseDuringTypedMessageAdmissionStopsTheRunWhenItsIdArrives() = pauseDuringAdmission(batch = false)

    @Test fun pauseDuringFollowUpAdmissionKeepsTheBatchUntilItsRunIdArrives() = pauseDuringAdmission(batch = true)

    private fun pauseDuringAdmission(batch: Boolean) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val posted = CompletableDeferred<Unit>()
        val returnId = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val admissions = AtomicInteger()
        val stops = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    fun event(json: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("data: $json\n\n")
                    return when (request.path) {
                        "/v1/runs" -> {
                            if (admissions.incrementAndGet() == 1 && batch) {
                                return MockResponse().setBody("""{"run_id":"first"}""")
                            }
                            posted.complete(Unit)
                            returnId.await(10, TimeUnit.SECONDS)
                            MockResponse().setBody("""{"run_id":"pending"}""")
                        }
                        "/v1/runs/first/events" -> event("""{"event":"run.completed","output":"First answer"}""")
                        "/v1/runs/pending/stop" -> {
                            stops.incrementAndGet()
                            stopped.countDown()
                            MockResponse().setBody("""{"status":"stopping"}""")
                        }
                        "/v1/runs/pending/events" -> {
                            stopped.await(5, TimeUnit.SECONDS)
                            event("""{"event":"run.cancelled"}""")
                        }
                        else -> MockResponse().setBody("""{"data":[]}""")
                    }
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val settings = AppSettings(server.url("/").toString(), "fixture")
            val api = HermesApi(OkHttpClient()) { settings.server }
            val engine = ChatEngine(api, scope, device = TurnOrigin.Device.Desktop) { settings }
            val thread = ChatEngine.LiveThread()
            val chat = engine.conversation(thread.id)
            try {
                withTimeout(8_000) {
                    assertTrue(engine.send(thread.id, "Typed from the chat window"))
                    if (batch) assertTrue(engine.queueFollowUp(thread.id, "Queued for the next turn"))
                    posted.await()
                    val pending = chat.value.followUps.admitting
                    if (batch) assertNotNull(pending?.body)
                    val result = engine.handoffLive(
                        thread, create = false, account = settings.server.placementAccount(),
                        requestId = "pause", text = "Pause this assignment", stopIfUnsteerable = true,
                    ) { true }
                    assertEquals(ChatEngine.LiveDelivery.StopRequested, result)
                    assertTrue(chat.value.followUps.stopped)
                    assertEquals(pending, chat.value.followUps.admitting)
                    assertEquals(0, stops.get())
                    returnId.countDown()
                    val settled = chat.first { !it.isBusy }
                    assertEquals(1, stops.get())
                    assertEquals(if (batch) 2 else 1, admissions.get())
                    assertNull(settled.followUps.admitting)
                    assertEquals(MessageState.Cancelled, settled.messages.last().state)
                }
            } finally {
                returnId.countDown()
                stopped.countDown()
                scope.cancel()
            }
        }
    }
}
