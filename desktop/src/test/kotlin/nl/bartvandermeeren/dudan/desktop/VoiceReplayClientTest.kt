package nl.bartvandermeeren.dudan.desktop

import java.io.IOException
import java.net.InetAddress
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceReplayClientTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val pin = "f".repeat(64)
    private val token = "T".repeat(43)
    private val instance = "V".repeat(22)
    private val welcome = """{"type":"welcome","protocol":2,"instance":"$instance","commandsOnly":true}"""
    private val requests = CopyOnWriteArrayList<JsonObject>()
    private val file get() = folder.root.resolve("bridge.json")
    private val client = VoiceReplayClient { file }

    @Before fun start() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        file.writeText("""{"protocol":2,"minProtocol":2,"port":${server.port},"token":"$token","instance":"$instance"}""")
    }

    @After fun stop() = server.shutdown()

    @Test fun livePairingNeverUsesAnInheritedDevelopmentProfile() {
        val live = folder.newFolder("live")
        val dev = folder.newFolder("dev")
        val env = mapOf("LOCALAPPDATA" to folder.root.path, "DUDAN_HOME" to dev.path)
        val overrides = env + ("RUKOO_VOICE_BRIDGE" to file.path)
        assertEquals(live.resolve("voice-bridge.json"), voiceDiscovery(live, overrides))
        live.resolve("replay.dpapi").createNewFile()
        assertEquals(folder.root.resolve("Rukoo Voice/bridge.json"), voiceDiscovery(live, overrides))
        assertEquals(dev.resolve("voice-bridge.json"), voiceDiscovery(null, env))
        assertEquals(file, voiceDiscovery(null, overrides))
    }

    @Test fun mcpOnlyReadsSentIntervalsUntilReleaseOrExpiry() = runBlocking {
        var now = 0L
        val shares = ReplayShares(client) { now }
        val secret = "s".repeat(43)
        shares.start(secret, 0)
        try {
            val url = URI("http://127.0.0.1:${shares.port}/mcp").toURL()
            fun rpc(method: String, key: String = secret, index: String = "0", expected: Int = 200): String {
                val http = url.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
                http.readTimeout = 5000
                http.doOutput = true
                http.setRequestProperty("Authorization", "Bearer $key")
                http.setRequestProperty("Content-Type", "application/json")
                val body = """{"jsonrpc":"2.0","id":1,"method":"$method","params":{"name":"screen_frame","arguments":{"pin":"$pin","index":$index}}}"""
                http.outputStream.use { it.write(body.toByteArray()) }
                assertEquals(expected, http.responseCode)
                return if (expected == 200) http.inputStream.bufferedReader().use { it.readText() } else ""
            }
            rpc("tools/list", key = token, expected = 401)
            assertTrue("2025-06-18" in rpc("initialize"))
            assertTrue("screen_frame" in rpc("tools/list"))
            assertTrue("Method not found" in rpc("replay.freeze"))
            respond("""{"pin":"$pin","offsetsMs":[0],"count":1}""")
            shares.freeze(60)
            assertFalse(shares.hasSharedPins())
            assertTrue("Frame unavailable" in rpc("tools/call"))
            assertTrue(shares.share(pin))
            assertFalse(shares.share(pin))
            assertTrue("Frame unavailable" in rpc("tools/call", index = "1"))
            assertTrue("Invalid replay arguments" in rpc("tools/call", index = "\"0\""))
            assertEquals(1, server.requestCount)
            respond("""{"jpeg":"/9j/2Q=="}""")
            assertTrue("/9j/2Q==" in rpc("tools/call"))
            respond("""{"released":true}""")
            shares.releaseAll()
            assertTrue("Frame unavailable" in rpc("tools/call"))
            respond("""{"pin":"$pin","offsetsMs":[0],"count":1}""")
            shares.freeze(300)
            assertTrue(shares.share(pin))
            now += TimeUnit.MINUTES.toNanos(30)
            assertTrue("Frame unavailable" in rpc("tools/call"))
            assertFalse(shares.hasPins())
            assertEquals(4, server.requestCount)
        } finally {
            shares.stop()
        }
    }

    private fun respond(result: String, handshake: String = welcome, id: String = "c-1") {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = Json.parseToJsonElement(text).jsonObject
                requests.add(msg)
                webSocket.send(
                    if (msg["type"] == JsonPrimitive("hello")) handshake
                    else """{"type":"reply","ok":true,"id":"$id","result":$result}""",
                )
            }
        }))
    }

    @Test fun oneAuthenticatedCommandPerConnection() {
        respond("""{"pin":"$pin","offsetsMs":[0,1040],"count":2}""")
        respond("""{"jpeg":"/9j/2Q=="}""")
        respond("""{"released":true}""")
        assertEquals(FrozenReplay(pin, listOf(0L, 1040L)), client.freeze(60))
        assertEquals("/9j/2Q==", client.frame(pin, 1))
        client.release(pin)
        assertEquals(6, requests.size)
        val commands = listOf("freeze", "frame", "release")
        val args = listOf("""{"seconds":60}""", """{"pin":"$pin","index":1}""", """{"pin":"$pin"}""")
        for (i in commands.indices) {
            val upgrade = server.takeRequest()
            assertEquals("/bridge", upgrade.path)
            assertNull(upgrade.getHeader("Origin"))
            assertFalse(upgrade.headers.toString().contains(token))
            val hello = requests[2 * i]
            assertEquals(JsonPrimitive("dudan"), hello["client"])
            assertEquals(JsonPrimitive(true), hello["commandsOnly"])
            assertEquals(JsonPrimitive(token), hello["token"])
            val command = requests[2 * i + 1]
            assertEquals(JsonPrimitive("replay.${commands[i]}"), command["command"])
            assertEquals(Json.parseToJsonElement(args[i]), command["args"])
            assertFalse(command.toString().contains(token))
        }
    }

    @Test fun noCommandToOldVoiceOrRedirectTarget() {
        respond("{}", handshake = """{"type":"welcome","protocol":2,"instance":"$instance"}""")
        assertThrows(IOException::class.java) { client.freeze(60) }
        assertEquals(1, requests.size)
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", server.url("/other")))
        assertThrows(IOException::class.java) { client.freeze(60) }
        assertEquals(2, server.requestCount)
    }

    @Test fun validatesRepliesAndNeverExposesPayloadsOnFailure() {
        respond("""{"pin":"$pin","offsetsMs":[0,70000],"count":2}""")
        assertThrows(IOException::class.java) { client.freeze(60) }
        respond("""{"jpeg":"private frame"}""")
        val error = assertThrows(IOException::class.java) { client.frame(pin, 0) }
        assertEquals("Screen replay unavailable", error.message)
        assertNull(error.cause)
        respond("""{"released":true}""", id = "unrelated")
        assertThrows(IOException::class.java) { client.release(pin) }
    }

    @Test fun refusesBadInputAndDiscoveryBeforeConnecting() {
        assertThrows(IOException::class.java) { client.freeze(301) }
        assertThrows(IOException::class.java) { client.frame(pin, 300) }
        assertThrows(IOException::class.java) { client.release("bad") }
        file.writeText(file.readText().replace(server.port.toString(), "\"80@127.0.0.1\""))
        assertThrows(IOException::class.java) { client.freeze(60) }
        file.writeText(" ".repeat(4097))
        assertThrows(IOException::class.java) { client.freeze(60) }
        assertEquals(0, server.requestCount)
    }
}
