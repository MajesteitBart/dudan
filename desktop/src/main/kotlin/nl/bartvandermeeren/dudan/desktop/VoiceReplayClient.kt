package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.io.IOException
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.platform.AppDirs
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

internal data class FrozenReplay(val pin: String, val offsetsMs: List<Long>)
internal data class ReplayText(val text: String, val ocr: String)

/** Null when only the installed Voice app is left to try and there is no %LOCALAPPDATA% to find it in, as off Windows. */
internal fun voiceDiscovery(live: File?, env: Map<String, String>, os: HostOs = HostOs.current): File? {
    // A packaged Live profile pairs with installed Voice only by explicit local setup.
    if (live != null) {
        if (!File(live, "replay.dpapi").isFile) return File(live, "voice-bridge.json")
    } else {
        env["RUKOO_VOICE_BRIDGE"]?.takeIf { it.isNotBlank() }?.let { return File(it) }
        env["DUDAN_HOME"]?.takeIf { it.isNotBlank() }?.let { return File(it, "voice-bridge.json") }
    }
    return AppDirs(os, env::get).localAppData?.let { File(it, "Rukoo Voice/bridge.json") }
}

/** One local, command-only Voice connection per operation. Call off the UI thread. */
internal class VoiceReplayClient(private val discovery: () -> File? = { voiceDiscovery(LiveTestLauncher.home, System.getenv()) }) {
    private companion object {
        val pinPattern = Regex("[0-9a-f]{64}")
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    fun freeze(seconds: Int): FrozenReplay = checked {
        require(seconds in 1..300)
        val result = command("replay.freeze", buildJsonObject { put("seconds", seconds) })
        val pin = result.getValue("pin").jsonPrimitive.content
        val offsets = result.getValue("offsetsMs").jsonArray.map { it.jsonPrimitive.long }
        require(pin.matches(pinPattern) && result["count"] == JsonPrimitive(offsets.size))
        require(offsets.size in 1..300 && offsets.first() == 0L && offsets.last() < seconds * 1000L)
        require(offsets.zipWithNext().all { (a, b) -> a < b })
        FrozenReplay(pin, offsets)
    }

    fun frame(pin: String, index: Int): String = checked {
        require(pin.matches(pinPattern) && index in 0..299)
        val result = command("replay.frame", buildJsonObject {
            put("pin", pin)
            put("index", index)
        })
        val jpeg = result.getValue("jpeg").jsonPrimitive.content
        val bytes = Base64.getDecoder().decode(jpeg)
        require(bytes.size in 4..4 * 1024 * 1024 && jpeg.startsWith("/9j/"))
        jpeg
    }

    fun text(replay: FrozenReplay, start: Int): List<ReplayText> = checked {
        require(start in replay.offsetsMs.indices)
        val result = command("replay.text", buildJsonObject {
            put("pin", replay.pin)
            put("start", start)
        })
        val frames = result.getValue("frames").jsonArray
        require(frames.size == minOf(16, replay.offsetsMs.size - start))
        frames.map { frame ->
            val text = frame.jsonObject.getValue("text").jsonPrimitive
            val ocr = frame.jsonObject.getValue("ocr").jsonPrimitive
            require(text.isString && text.content.codePointCount(0, text.content.length) <= 8000)
            require(ocr.isString && ocr.content in setOf("ok", "none", "skipped", "failed"))
            ReplayText(text.content, ocr.content)
        }
    }

    fun release(pin: String) = checked {
        require(pin.matches(pinPattern))
        val result = command("replay.release", buildJsonObject { put("pin", pin) })
        require(result["released"] == JsonPrimitive(true))
    }

    // Parser and transport exceptions can contain the discovery token, pin or screen contents.
    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        throw IOException("Screen replay unavailable")
    }

    private fun command(name: String, args: JsonObject): JsonObject {
        val file = requireNotNull(discovery())
        require(file.isAbsolute && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val bytes = file.inputStream().use { it.readNBytes(4097) }
        require(bytes.size <= 4096)
        val info = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        require(info.getValue("minProtocol").jsonPrimitive.int in 1..2 && info.getValue("protocol").jsonPrimitive.int >= 2)
        val port = info.getValue("port").jsonPrimitive.int
        val token = info.getValue("token").jsonPrimitive
        val instance = info.getValue("instance").jsonPrimitive
        require(port in 1..65535 && info["port"] == JsonPrimitive(port))
        require(token.isString && token.content.matches(Regex("[A-Za-z0-9_-]{43}")))
        require(instance.isString && instance.content.matches(Regex("[A-Za-z0-9_-]{22}")))
        val request = Request.Builder().url("ws://127.0.0.1:$port/bridge").build()
        val hello = buildJsonObject {
            put("type", "hello")
            put("protocol", 2)
            put("client", "dudan")
            put("commandsOnly", true)
            put("instance", JsonNull)
            put("after", 0)
            put("token", token)
        }
        val command = buildJsonObject {
            put("type", "command")
            put("id", "c-1")
            put("command", name)
            put("args", args)
        }
        val reply = CompletableFuture<JsonObject?>()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            private var welcomed = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send(hello.toString())) reply.complete(null)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (reply.isDone) return
                try {
                    require(text.length <= 8 * 1024 * 1024)
                    val msg = Json.parseToJsonElement(text).jsonObject
                    if (!welcomed) {
                        require(msg["type"] == JsonPrimitive("welcome") && msg["protocol"] == JsonPrimitive(2))
                        require(msg["commandsOnly"] == JsonPrimitive(true) && msg["instance"] == instance)
                        welcomed = true
                        check(webSocket.send(command.toString()))
                    } else {
                        require(msg["type"] == JsonPrimitive("reply") && msg["id"] == command["id"])
                        require(msg["ok"] == JsonPrimitive(true))
                        reply.complete(msg.getValue("result").jsonObject)
                    }
                } catch (_: Exception) {
                    reply.complete(null)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { reply.complete(null) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { reply.complete(null) }
        })
        return try {
            checkNotNull(reply.get(6, TimeUnit.SECONDS))
        } finally {
            socket.cancel()
        }
    }
}
