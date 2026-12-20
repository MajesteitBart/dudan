package nl.bartvandermeeren.dudan.live

import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.data.HermesApi
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class LiveApiTest {
    private val id = UUID.randomUUID().toString()
    private val ref = UUID.randomUUID().toString()
    private val key = UUID.randomUUID().toString()
    private val answer = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    private val client = OkHttpClient()

    private fun connection(host: MockWebServer, account: String = "fixture") =
        LiveApi(client, HermesApi.ServerConfig(host.url("/v1").toString(), account), "sample")
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun MockWebServer.received(path: String, method: String = "POST", start: Boolean = false): String {
        val request = checkNotNull(takeRequest(2, TimeUnit.SECONDS))
        assertEquals(path, request.path)
        assertEquals(method, request.method)
        assertEquals("Bearer fixture", request.getHeader("Authorization"))
        assertEquals(if (start) key else null, request.getHeader("Idempotency-Key"))
        assertEquals("no-store", request.getHeader("Cache-Control"))
        return request.body.readUtf8()
    }

    @Test fun pairedLiveUsesTheSameHttpsOriginAndCredentialAsChat() = runBlocking {
        val origin = "https://paired.example"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(origin.toByteArray())
        val binding = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        val device = listOf("a".repeat(32), "b".repeat(43), "c".repeat(43)).joinToString(".")
        val code = "dudan1.$binding.$device"
        val requests = mutableListOf<okhttp3.Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val payload = if (request.method == "GET")
                """{"features":{"live":{"version":1,"transport":"webrtc","agent":"Robin"}}}"""
            else """{"confirmed":true}"""
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(payload.toResponseBody()).build()
        }.build()
        fun api(url: String) = LiveApi(client, HermesApi.ServerConfig(url, code), "sample")
        assertEquals("Robin", api(origin).discover()?.agent)
        api(origin).end(id)
        assertTrue(runCatching { api("https://other.example").discover() }.isFailure)
        assertTrue(runCatching { api("http://paired.example").end(id) }.isFailure)
        assertEquals(listOf("/v1/capabilities", "/api/sessions/sample/live/$id/end"), requests.map { it.url.encodedPath })
        requests.forEach { assertEquals("Bearer dudan1.$device", it.header("Authorization")) }
    }

    @Test fun onlyAnAdvertisedVoiceIsUsedForTheNextStart() = runBlocking {
        MockWebServer().use { host ->
            host.enqueue(json("""{"features":{"live":{"version":1,"transport":"webrtc",
                "voices":["marin","cedar","cedar",null,"custom:id",true],"default_voice":"marin"}}}"""))
            val live = checkNotNull(connection(host).discover())
            host.received("/v1/capabilities", "GET")
            assertEquals(listOf("marin", "cedar"), live.voices)
            assertEquals("marin", live.defaultVoice)
            assertNull(live.supportedVoice("unknown"))
            assertNull(live.supportedVoice(null))
            assertNull(live.copy(voices = emptyList()).supportedVoice("cedar"))
            val config = HermesApi.ServerConfig(host.url("/v1").toString(), "fixture")
            val api = LiveApi(client, config, "sample", live.supportedVoice("cedar"))
            host.enqueue(json("""{"call_id":"$id","sdp":"v=0\r\nm=audio 9\r\n"}"""))
            api.start("offer", "nl", key)
            val payload = Json.parseToJsonElement(host.received("/api/sessions/sample/live", start = true)).jsonObject
            assertEquals("\"cedar\"", payload["voice"].toString())
        }
        Unit
    }

    @Test fun oneThreadFromDiscoveryToResultAndShutdown() = runBlocking {
        MockWebServer().use { host ->
            val api = connection(host)
            host.enqueue(json("""{"features":{"live":{"version":1,"transport":"webrtc","video":true,"screen":true,"confirmed_still":true,"agent":"Robin"}}}"""))
            assertEquals(LiveCapability("Robin", true, true, true), api.discover())
            host.received("/v1/capabilities", "GET")
            val path = "/api/sessions/sample/live"
            host.enqueue(json("""{"call_id":"$id","sdp":"v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n","max_seconds":90}""").setResponseCode(201))
            assertEquals(Negotiated(id, answer, 90), api.start("offer", "nl", key))
            val payload = Json.parseToJsonElement(host.received(path, start = true)).jsonObject
            assertEquals(setOf("start", "language", "sdp"), payload.keys)
            assertEquals("true", payload["start"].toString())
            host.enqueue(json("""{"call_id":"$id","state":"connected","remaining_seconds":77,"work":[{"id":"job"}],
                "reference":{"id":"$ref","source":"screen","question":"Which one?"},
                "transcript":[{"role":"user","text":"Which one?"},{"role":"assistant","text":"I’ll check."},{"role":"unknown","text":"Other"}]}"""))
            val pulse = api.heartbeat(id, Sharing.Screen, 850, true, 5)
            assertEquals(PictureRequest(ref, Sharing.Screen, "Which one?"), pulse.picture)
            assertEquals(2, pulse.captions.size)
            assertTrue(pulse.captions.first().caller)
            assertFalse(pulse.captions.last().caller)
            assertEquals(listOf("job"), pulse.work)
            val heartbeat = host.received("$path/$id/heartbeat")
            assertEquals(setOf("sharing", "first_playout_ms", "audio_active", "sharing_revision"), Json.parseToJsonElement(heartbeat).jsonObject.keys)
            host.enqueue(json("""{"received":true}""").setResponseCode(202))
            api.reference(id, pulse.picture!!, byteArrayOf(1, 2, 3))
            val image = Json.parseToJsonElement(host.received("$path/$id/reference")).jsonObject
            assertEquals(setOf("reference_id", "source", "confirmed", "jpeg"), image.keys)
            assertEquals("\"AQID\"", image["jpeg"].toString())
            host.enqueue(json("""{"received":true}"""))
            api.reference(id, pulse.picture, null)
            assertEquals(setOf("reference_id", "source", "without_image"),
                Json.parseToJsonElement(host.received("$path/$id/reference")).jsonObject.keys)
            host.enqueue(json("""{"stopped":true}"""))
            assertTrue(api.stop(id, "job"))
            assertEquals("""{"work_id":"job"}""", host.received("$path/$id/stop"))
            host.enqueue(json("""{"state":"ended","confirmed":true}"""))
            api.end(id)
            host.received("$path/$id/end")
            host.enqueue(json("""{"pending":1}"""))
            assertEquals(1, api.pending())
            host.received(path, "GET")
            host.enqueue(json("""{"state":"ended","confirmed":true}"""))
            api.cancelStart(key)
            host.received("$path/cancel", start = true)
        }
        Unit
    }

    @Test fun aLocalEndResponseIsNotProofOfProviderClosure() = runBlocking {
        MockWebServer().use { host ->
            val api = connection(host)
            host.enqueue(json("""{"state":"ended","confirmed":false}"""))
            assertEquals("close_unconfirmed", (runCatching { api.end(id) }.exceptionOrNull() as LiveFailure).code)
            host.enqueue(json("""{"state":"ended"}"""))
            assertTrue(runCatching { api.cancelStart(key) }.isFailure)
        }
    }

    @Test fun fallbackAndMismatchedCallOrSource() = runBlocking {
        MockWebServer().use { host ->
            val api = connection(host)
            assertTrue(runCatching { connection(host, "dudan1.relay").discover() }.isFailure)
            assertEquals(0, host.requestCount)
            host.enqueue(json("""{"features":{}}"""))
            assertNull(api.discover())
            host.enqueue(json("""{"features":{"live":{"version":2,"transport":"webrtc"}}}"""))
            assertNull(api.discover())
            host.enqueue(MockResponse().setResponseCode(404))
            assertNull(api.discover())
            host.enqueue(json("""{"call_id":"$ref","state":"connected","work":[{"id":"job"}]}"""))
            val rejected = runCatching { api.heartbeat(id, Sharing.None) }.exceptionOrNull()
            assertEquals("wrong_call", (rejected as LiveFailure).code)
            host.enqueue(json("""{"call_id":"$id","state":"connected","reference":{"id":"$ref","source":"rear","question":"What?"}}"""))
            assertNull(api.heartbeat(id, Sharing.Front).picture)
        }
    }

    @Test fun discoveryRecoversWhenTheRelayClosesAReusedConnection() = runBlocking {
        MockWebServer().use { host ->
            val api = connection(host)
            host.enqueue(json("{}"))
            assertNull(api.discover())
            host.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            host.enqueue(json("""{"features":{"live":{"version":1,"transport":"webrtc","agent":"Robin"}}}"""))
            assertEquals("Robin", api.discover()?.agent)
            repeat(3) { host.received("/v1/capabilities", "GET") }
        }
        Unit
    }

    @Test fun redirectsAndLostResponsesCannotCreateTwoSessionsOrForwardAuth() = runBlocking {
        MockWebServer().use { host ->
            MockWebServer().use { other ->
                val api = connection(host)
                host.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/other")))
                assertTrue(runCatching { api.start("synthetic-offer", "auto", key) }.isFailure)
                assertEquals(0, other.requestCount)
                host.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
                val error = runCatching { api.start("synthetic-offer", "auto", key) }.exceptionOrNull()
                assertTrue(error is LiveFailure)
                assertFalse(error.toString().contains("synthetic-offer"))
                assertFalse(error.toString().contains("fixture"))
                assertEquals(2, host.requestCount)
            }
        }
    }
}
