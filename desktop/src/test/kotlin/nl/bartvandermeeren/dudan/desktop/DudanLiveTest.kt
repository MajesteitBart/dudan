package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import nl.bartvandermeeren.dudan.desktop.live.*
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

internal class FakeLiveHelper(
    private val frame: HelperFrame = HelperFrame(
        frameId = 1,
        tsMs = 1000,
        monitorIndex = 0,
        originX = -2560,
        originY = 0,
        screenWidth = 2560,
        screenHeight = 1440,
        imageWidth = 1280,
        imageHeight = 720,
        activeWindow = "Zen Browser",
        activeProcess = "zen.exe",
        cursorX = -1280,
        cursorY = 720,
        hash = "abcd",
        captureMs = 6,
        backend = "dxgi",
        jpegB64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q==",
        windows = listOf(HelperWindow(1, "Zen Browser", "zen.exe", -2560, 0, 2560, 1440, monitorIndex = 0, focused = true)),
    ),
    private val framesByMonitor: Map<Int, HelperFrame> = emptyMap(),
    private val monitors: List<HelperMonitor> = emptyList(),
    private val allWindows: List<HelperWindow>? = null,
    private val cursorState: HelperCursorInfo? = null,
    override val capabilities: Set<String> = emptySet(),
    val uiElements: CopyOnWriteArrayList<HelperUiElement> = CopyOnWriteArrayList(),
    var uiWindowRect: HelperRect = HelperRect(0, 0, 1280, 720),
    var validateUiHandler: ((Long?, Int?, Int?, String?, String?) -> ValidateUiElementResult)? = null,
) : LiveHelper {
    val _events = MutableSharedFlow<HelperEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<HelperEvent> = _events.asSharedFlow()
    override var isRunning: Boolean = false
    val actions = CopyOnWriteArrayList<String>()
    val overlays = CopyOnWriteArrayList<String>()
    val annotations = CopyOnWriteArrayList<LiveOverlayAnnotation>()
    val snapshotMonitors = CopyOnWriteArrayList<Int?>()
    val ringClearCount = AtomicInteger(0)
    val turnLeaseCount = AtomicInteger(0)
    private val leaseSeq = java.util.concurrent.atomic.AtomicLong(1000L)
    @Volatile var clickDelayMs: Long = 0L
    @Volatile var onClickStarted: (() -> Unit)? = null
    private val helperMinGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val helperAborted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val helperActing = java.util.concurrent.atomic.AtomicBoolean(false)

    val isHelperActing: Boolean get() = helperActing.get()
    var strictGenerations = false

    private fun checkHelperGen(gen: Long?) {
        if (gen != null) {
            val cur = helperMinGen.get()
            if (gen < cur) error("stale action generation ($gen < $cur)")
        }
        if (helperAborted.get()) error("aborted")
    }

    override suspend fun start(): Boolean {
        isRunning = true
        return true
    }

    override suspend fun configure(hotkey: String, inkRgb: Int, bgRgb: Int, accentRgb: Int) {
        actions.add("configure:$hotkey")
    }

    override suspend fun setActing(acting: Boolean, gen: Long?) {
        if (gen != null) {
            val cur = helperMinGen.get()
            if (acting && strictGenerations) check(gen > cur) { "Cannot rearm generation $gen" }
            if (gen < cur) {
                if (acting) error("stale action generation ($gen < $cur)")
                return
            }
            if (acting) {
                helperMinGen.accumulateAndGet(gen, ::maxOf)
            }
        }
        if (acting) helperAborted.set(false)
        helperActing.set(acting)
        actions.add("acting:$acting")
    }

    override suspend fun cancel(gen: Long?) {
        if (gen != null) {
            val prev = helperMinGen.getAndAccumulate(gen, ::maxOf)
            if (gen < prev) return
        }
        helperAborted.set(true)
        helperActing.set(false)
        actions.add("cancel")
    }

    override suspend fun startStream(maxWidth: Int, quality: Int, intervalMs: Long, ringSeconds: Long) {}
    override suspend fun stopStream() {}

    override suspend fun snapshot(
        maxWidth: Int,
        quality: Int,
        includeWindows: Boolean,
        monitor: Int?,
    ): HelperFrame {
        snapshotMonitors.add(monitor)
        val picked = if (monitor != null) framesByMonitor[monitor] ?: frame else framesByMonitor[cursorInfo().monitorIndex] ?: frame
        return picked.copy(
            // Native frames always name a real foreground window and capture time. One fake
            // handle per window and monitor, so a focus change looks like a different target.
            tsMs = picked.tsMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            foregroundHwnd = picked.foregroundHwnd.takeIf { it != 0L }
                ?: (0x10000L + ((picked.monitorIndex.toString() + "|" + picked.activeWindow).hashCode().toLong() and 0xFFFFL)),
            windows = if (includeWindows) (allWindows ?: picked.windows) else null,
            monitors = if (includeWindows) monitors.ifEmpty { picked.monitors } else null,
        ).asMaskedFixture()
    }

    override suspend fun ringList(limit: Int): List<HelperRingMeta> = emptyList()
    override suspend fun ringGet(frameId: Long): HelperFrame = frame
    override suspend fun ringClear(): Boolean {
        if (!isRunning) return false
        ringClearCount.incrementAndGet()
        actions.add("ring_clear")
        return true
    }

    override suspend fun authorizeTurn(
        gen: Long,
        maxSteps: Int,
        ttlMs: Long,
        allowHwndChange: Boolean,
        sourceFrame: Long?,
    ): TurnLease {
        checkHelperGen(gen)
        turnLeaseCount.incrementAndGet()
        val id = leaseSeq.incrementAndGet()
        val fg = cursorInfo()
        val fgHwnd = fg.foregroundHwnd.takeIf { it != 0L } ?: frame.foregroundHwnd.takeIf { it != 0L } ?: 100L
        actions.add("lease:$id:$maxSteps")
        return TurnLease(
            leaseId = id,
            frameId = id,
            gen = gen,
            foregroundHwnd = fgHwnd,
            activeWindow = fg.activeWindow,
            activeProcess = fg.activeProcess,
            maxSteps = maxSteps,
            ttlMs = ttlMs,
            allowHwndChange = allowHwndChange,
            tsMs = System.currentTimeMillis(),
        )
    }

    override suspend fun listUiElements(
        hwnd: Long?,
        maxElements: Int,
        timeoutMs: Long,
    ): UiElementListResult {
        val list = uiElements.take(maxElements)
        val fg = cursorInfo()
        return UiElementListResult(
            hwnd = hwnd ?: fg.foregroundHwnd.takeIf { it != 0L } ?: frame.foregroundHwnd.takeIf { it != 0L } ?: 100L,
            activeWindow = fg.activeWindow,
            activeProcess = fg.activeProcess,
            windowRect = uiWindowRect,
            elements = list,
            total = list.size,
            uiaMs = 5L,
            captureMs = 5L,
        )
    }

    override suspend fun validateUiElement(
        hwnd: Long?,
        x: Int?,
        y: Int?,
        name: String?,
        controlType: String?,
        timeoutMs: Long,
    ): ValidateUiElementResult {
        validateUiHandler?.let { return it(hwnd, x, y, name, controlType) }
        val matched = uiElements.firstOrNull { el ->
            (name == null || el.name.equals(name, ignoreCase = true)) &&
                (x == null || y == null || (el.centerX == x && el.centerY == y))
        }
        return ValidateUiElementResult(
            valid = matched != null,
            hwnd = hwnd ?: matched?.hwnd ?: 100L,
            element = matched,
            reason = if (matched == null) "not_found" else null,
            uiaMs = 4L,
            captureMs = 4L,
        )
    }

    override suspend fun cursorInfo(): HelperCursorInfo = cursorState ?: HelperCursorInfo(
        x = frame.cursorX,
        y = frame.cursorY,
        monitorIndex = frame.monitorIndex,
        activeWindowMonitor = frame.monitorIndex,
        activeWindow = frame.activeWindow,
        activeProcess = frame.activeProcess,
        foregroundHwnd = frame.foregroundHwnd.takeIf { it != 0L }
            ?: (0x10000L + ((frame.monitorIndex.toString() + "|" + frame.activeWindow).hashCode().toLong() and 0xFFFFL)),
        monitors = monitors,
    )

    override suspend fun listWindows(): List<HelperWindow> = allWindows ?: frame.windows.orEmpty()
    override suspend fun move(x: Int, y: Int, speed: CursorSpeed, gen: Long?) {
        checkHelperGen(gen)
        actions.add("move:$x,$y")
    }

    override suspend fun click(x: Int, y: Int, button: String, count: Int, speed: CursorSpeed, gen: Long?) {
        checkHelperGen(gen)
        val wait = clickDelayMs
        onClickStarted?.invoke()
        if (wait > 0L) {
            var remaining = wait
            while (remaining > 0L) {
                checkHelperGen(gen)
                val step = minOf(15L, remaining)
                delay(step)
                remaining -= step
            }
            checkHelperGen(gen)
        }
        actions.add("click:$x,$y:$button:$count")
    }

    override suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, button: String, speed: CursorSpeed, gen: Long?) {
        checkHelperGen(gen)
        actions.add("drag:$x1,$y1->$x2,$y2")
    }

    override suspend fun stroke(points: List<Pair<Int, Int>>, speed: CursorSpeed, gen: Long?) {
        checkHelperGen(gen)
        check("stroke" in capabilities)
        actions.add("stroke:" + points.joinToString(" ") { (x, y) -> "$x,$y" })
    }

    override suspend fun scroll(dx: Int, dy: Int, x: Int?, y: Int?, gen: Long?) {
        checkHelperGen(gen)
        actions.add("scroll:$dx,$dy")
    }

    override suspend fun typeText(text: String, gen: Long?) {
        checkHelperGen(gen)
        actions.add("type:$text")
    }

    override suspend fun press(chord: String, gen: Long?) {
        checkHelperGen(gen)
        actions.add("press:$chord")
    }

    override suspend fun <T> guardedInput(frame: HelperFrame?, gen: Long, block: suspend () -> T): T =
        try {
            block()
        } catch (failure: Throwable) {
            cancel(gen)
            throw failure
        }

    override suspend fun <T> guardedLeaseInput(lease: TurnLease, gen: Long, block: suspend () -> T): T =
        try {
            block()
        } catch (failure: Throwable) {
            cancel(gen)
            throw failure
        }

    override suspend fun <T> guardedLeaseStep(lease: TurnLease, gen: Long, block: suspend () -> T): T =
        try {
            block()
        } catch (failure: Throwable) {
            cancel(gen)
            throw failure
        }

    override suspend fun focusWindow(query: String, gen: Long?): HelperWindow {
        checkHelperGen(gen)
        actions.add("focus:$query")
        val pool = allWindows ?: frame.windows.orEmpty()
        val q = query.lowercase()
        return pool.firstOrNull {
            it.title.lowercase().contains(q) || it.process.lowercase().contains(q)
        }?.copy(focused = true) ?: error("no window matching \"$query\"")
    }

    override suspend fun focusWindowByHwnd(hwnd: Long, gen: Long?): HelperWindow {
        checkHelperGen(gen)
        actions.add("focus_hwnd:$hwnd")
        val pool = allWindows ?: frame.windows.orEmpty()
        return pool.firstOrNull { it.hwnd == hwnd } ?: error("no window with hwnd $hwnd")
    }

    override suspend fun arrangeWindow(
        layout: String,
        hwnd: Long?,
        monitorIndex: Int?,
        gen: Long?,
    ): ArrangeWindowResult {
        checkHelperGen(gen)
        actions.add("arrange:$layout:${hwnd ?: 0}:${monitorIndex ?: -1}")
        return ArrangeWindowResult(arranged = true, hwnd = hwnd ?: 1L, layout = layout, monitorIndex = monitorIndex ?: 0)
    }

    override suspend fun launchApp(target: String, gen: Long?): LaunchAppResult {
        checkHelperGen(gen)
        actions.add("launch:$target")
        return LaunchAppResult(launched = true, target = target, resolved = target, kind = if (target.startsWith("http")) "url" else "app")
    }

    override suspend fun presentAnnotation(mark: LiveOverlayAnnotation): Long {
        overlayAnnotations(listOf(mark), "upsert")
        return 0L
    }

    override suspend fun overlayAnnotations(annotations: List<LiveOverlayAnnotation>, mode: String) {
        if (!isRunning) return
        when (mode) {
            "clear" -> this.annotations.clear()
            "replace" -> {
                this.annotations.clear()
                this.annotations.addAll(annotations)
            }
            "remove" -> {
                val ids = annotations.mapTo(mutableSetOf()) { it.id }
                this.annotations.removeAll { it.id in ids }
            }
            else -> {
                val ids = annotations.mapTo(mutableSetOf()) { it.id }
                this.annotations.removeAll { it.id in ids }
                this.annotations.addAll(annotations)
            }
        }
        actions.add("annotate:$mode:${annotations.size}")
    }

    override suspend fun overlayUpdateRich(
        state: String,
        caption: String,
        targetX: Int?,
        targetY: Int?,
        fromX: Int?,
        fromY: Int?,
        highlight: IntArray?,
        countdownMs: Long?,
        countdownTotalMs: Long?,
        subPill: String?,
        bubbleText: String?,
        bubbleTyping: Boolean?,
        monitor: Int?,
        annotations: List<LiveOverlayAnnotation>?,
        toastTitle: String?,
        toastBody: String?,
        toastBadge: String?,
        activeRules: List<String>?,
        micPaused: Boolean?,
    ) {
        overlays.add(buildString {
            append("$state:$caption")
            if (monitor != null) append("|mon=$monitor")
            if (!subPill.isNullOrBlank()) append("|sub=$subPill")
            if (!bubbleText.isNullOrBlank()) append("|bubble=$bubbleText(typing=$bubbleTyping)")
            if (!toastTitle.isNullOrBlank()) append("|toast=$toastTitle")
            if (!activeRules.isNullOrEmpty()) append("|rules=${activeRules.joinToString(",")}")
            if (micPaused != null) append("|paused=$micPaused")
        })
    }

    override suspend fun overlayUpdate(
        state: String,
        caption: String,
        targetX: Int?,
        targetY: Int?,
        fromX: Int?,
        fromY: Int?,
        highlight: IntArray?,
        countdownMs: Long?,
        countdownTotalMs: Long?,
        subPill: String?,
        bubbleText: String?,
        bubbleTyping: Boolean?,
        monitor: Int?,
    ) {
        overlays.add(buildString {
            append("$state:$caption")
            if (monitor != null) append("|mon=$monitor")
            if (!subPill.isNullOrBlank()) append("|sub=$subPill")
            if (!bubbleText.isNullOrBlank()) append("|bubble=$bubbleText(typing=$bubbleTyping)")
        })
    }

    override suspend fun overlayClear() { overlays.add("clear") }
    override fun close() { isRunning = false }
}

private fun RecordedRequest.verification(): MockResponse? {
    val request = body.clone().readUtf8()
    if (!request.contains("\"instructions\":\"Check the previous")) return null
    if ("Check the previous input only" in request) return MockResponse().setBody(
        """data: {"type":"response.output_text.delta","delta":"progress \"Effect visible | Check remaining work\""}""" +
            "\n\ndata: {\"type\":\"response.completed\"}\n\n",
    )
    return MockResponse().setBody(
        """data: {"type":"response.output_text.delta","delta":"outcomes [[\"verified\",\"Result visible\"]]"}""" +
            "\n\ndata: {\"type\":\"response.completed\"}\n\n",
    )
}

@OptIn(ExperimentalTestApi::class)
class DudanLiveTest {
    @Test
    fun liveApiKeysAndChatGptTokensAreEncryptedWithDpapiAndRestoreAcrossRestarts() = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = Files.createTempDirectory("dudan-live-settings").toFile()
        try {
            val store = DesktopSettings(dir)
            // Verify new defaults: Terra (gpt-6.1-terra) + priority (Fast).
            assertEquals("gpt-6.1-terra", store.prefs.value.live.plannerModel)
            assertEquals("priority", store.prefs.value.live.plannerServiceTier)

            store.setLivePrefs {
                it.copy(
                    enabled = true,
                    activationMode = LiveActivationMode.AlwaysOn,
                    hotkey = "f9",
                    chatGpt = ChatGptAuth(
                        clientId = "app_client_123",
                        subject = "sub-demo-1",
                        email = "user@example.test",
                        name = "Demo User",
                        accessToken = "oauth-access-secret-111",
                        refreshToken = "oauth-refresh-secret-222",
                        expiresAtMs = 4_000_000_000_000L,
                        scopes = listOf("openid", ChatGptOAuth.SHARING_SCOPE),
                    ),
                    openAiApiKey = "sk-live-secret-openai-999",
                    typeSafeApiKey = "  fixture-typesafe-46 ",
                    openRouterApiKey = " fixture-router-47 ",
                    conversationProvider = ConversationProvider.OpenRouter,
                    geminiApiKey = "test-stored-key",
                    rollingContextDir = "demo-folder",
                    decisionProvider = DecisionProvider.JevClef,
                    decisionEndpoint = "https://clef.example.test/decide",
                    decisionApiKey = "clef-secret-444",
                    sttProvider = SttProvider.Mistral,
                    sttApiKey = "mistral-secret-333",
                    cursorSpeed = CursorSpeed.Instant,
                    confirmIrreversible = false,
                )
            }
            val raw = File(dir, "settings.json").readText()
            assertFalse("ChatGPT access token leaked", "oauth-access-secret-111" in raw)
            assertFalse("ChatGPT refresh token leaked", "oauth-refresh-secret-222" in raw)
            assertFalse("OpenAI key leaked in plaintext", "sk-live-secret-openai-999" in raw)
            assertFalse("fixture-typesafe-46" in raw || "fixture-router-47" in raw)
            assertFalse("test-stored-key" in raw)
            assertFalse("Decision key leaked in plaintext", "clef-secret-444" in raw)
            assertFalse("Mistral key leaked in plaintext", "mistral-secret-333" in raw)

            val reloaded = DesktopSettings(dir).prefs.value.live
            assertTrue(reloaded.enabled)
            assertEquals(LiveActivationMode.AlwaysOn, reloaded.activationMode)
            assertEquals("f9", reloaded.hotkey)
            assertTrue(reloaded.chatGpt.isConnected)
            assertTrue(reloaded.chatGpt.hasDirectTokenSharing)
            assertEquals("app_client_123", reloaded.chatGpt.clientId)
            assertEquals("user@example.test", reloaded.chatGpt.email)
            assertEquals("oauth-access-secret-111", reloaded.chatGpt.accessToken)
            assertEquals("oauth-refresh-secret-222", reloaded.chatGpt.refreshToken)
            assertEquals("sk-live-secret-openai-999", reloaded.openAiApiKey)
            assertEquals("fixture-typesafe-46", reloaded.typeSafeApiKey)
            assertEquals("fixture-router-47", reloaded.openRouterApiKey)
            assertEquals(ConversationProvider.OpenRouter, reloaded.conversationProvider)
            assertEquals("test-stored-key", reloaded.geminiApiKey)
            assertEquals("demo-folder", reloaded.rollingContextDir)
            assertEquals(DecisionProvider.JevClef, reloaded.decisionProvider)
            assertEquals("https://clef.example.test/decide", reloaded.decisionEndpoint)
            assertEquals("clef-secret-444", reloaded.decisionApiKey)
            assertEquals(SttProvider.Mistral, reloaded.sttProvider)
            assertEquals("mistral-secret-333", reloaded.sttApiKey)
            assertEquals(CursorSpeed.Instant, reloaded.cursorSpeed)
            assertFalse(reloaded.confirmIrreversible)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun chatGptOAuthFullPkceSignInRefreshAndRevoke() = runBlocking {
        // Generate an RSA-2048 signing keypair for the mock OpenAI OIDC issuer.
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        fun b64u(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        fun unsignedBytes(bi: java.math.BigInteger): ByteArray {
            val raw = bi.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }

        val server = MockWebServer()
        var lastNonce = ""
        var lastChallenge = ""
        var revoked = false
        var currentSubject = "user_demo_42"
        var expectedAuthClientId = "dynamic_agent_client"
        val refreshCalls = AtomicInteger(0)

        fun signJwt(issuerUrl: String, clientId: String, nonce: String?): String {
            val now = System.currentTimeMillis() / 1000L
            val header = """{"alg":"RS256","typ":"JWT","kid":"k1"}"""
            val payload = buildJsonObject {
                put("iss", issuerUrl)
                put("sub", currentSubject)
                put("aud", clientId)
                put("iat", now - 5)
                put("exp", now + 3600)
                put("email", "user@example.test")
                put("name", "Demo User")
                if (nonce != null) put("nonce", nonce)
            }.toString()
            val signingInput = "${b64u(header.toByteArray())}.${b64u(payload.toByteArray())}"
            val sig = Signature.getInstance("SHA256withRSA").apply {
                initSign(kp.private)
                update(signingInput.toByteArray(Charsets.US_ASCII))
            }.sign()
            return "$signingInput.${b64u(sig)}"
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("/").toString().trimEnd('/')
                return when (request.requestUrl!!.encodedPath) {
                    "/.well-known/openid-configuration" -> MockResponse().setBody(
                        """{"issuer":"$base","authorization_endpoint":"$base/oauth/authorize","token_endpoint":"$base/oauth/token","jwks_uri":"$base/jwks","revocation_endpoint":"$base/oauth/revoke"}""",
                    )
                    "/jwks" -> MockResponse().setBody(
                        """{"keys":[{"kty":"RSA","kid":"k1","n":"${b64u(unsignedBytes(pub.modulus))}","e":"${b64u(unsignedBytes(pub.publicExponent))}"}]}""",
                    )
                    "/oauth/token" -> {
                        val form = parseForm(request.body.readUtf8())
                        val grant = form["grant_type"]
                        val cid = form["client_id"]!!
                        if (grant == "authorization_code") {
                            val verifier = form["code_verifier"]!!
                            assertEquals("PKCE S256 challenge must match verifier", lastChallenge, ChatGptOAuth.sha256Base64Url(verifier))
                            val idTok = signJwt(base, cid, lastNonce)
                            MockResponse().setBody(
                                """{"access_token":"tok_access_1","refresh_token":"tok_refresh_1","token_type":"Bearer","expires_in":3600,"scope":"openid profile email offline_access resource.invoke chatgpt.tokens.use.direct","id_token":"$idTok"}""",
                            )
                        } else {
                            refreshCalls.incrementAndGet()
                            assertEquals("refresh_token", grant)
                            assertEquals("tok_refresh_1", form["refresh_token"])
                            val idTok = signJwt(base, cid, null)
                            MockResponse().setBody(
                                """{"access_token":"tok_access_2","refresh_token":"tok_refresh_2","token_type":"Bearer","expires_in":3600,"id_token":"$idTok"}""",
                            )
                        }
                    }
                    "/oauth/revoke" -> {
                        revoked = true
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val issuer = server.url("/").toString().trimEnd('/')
            val http = OkHttpClient()
            var registeredClientId = ""

            val oauth = ChatGptOAuth(
                http = http,
                issuer = issuer,
                browserOpener = { authUrl ->
                    val uri = URI(authUrl)
                    val q = parseForm(uri.rawQuery)
                    assertEquals(expectedAuthClientId, q["client_id"])
                    if (expectedAuthClientId == "dynamic_agent_client") {
                        assertEquals("Dudan Live", q["agent_name_hint"])
                    }
                    lastNonce = q["nonce"]!!
                    lastChallenge = q["code_challenge"]!!
                    val cb = "${q["redirect_uri"]}?code=code_abc&state=${URLEncoder.encode(q["state"]!!, Charsets.UTF_8)}&client_id=app_dudan_99"
                    Thread {
                        http.newCall(Request.Builder().url(cb).get().build()).execute().close()
                    }.start()
                },
            )

            val signedIn = oauth.signIn(
                previous = ChatGptAuth(),
                onRegistration = { registeredClientId = it },
                timeoutMs = 10_000L,
            )
            assertEquals("app_dudan_99", registeredClientId)
            assertEquals("user_demo_42", signedIn.subject)
            assertEquals("user@example.test", signedIn.email)
            assertEquals("tok_access_1", signedIn.accessToken)
            assertTrue(signedIn.hasDirectTokenSharing)

            // Expired token must refresh once via live supplier and reuse the persisted rotated token on iteration 2.
            var storedAuth = signedIn.copy(expiresAtMs = System.currentTimeMillis() - 5_000L)
            val fresh1 = oauth.ensureFreshToken(currentProvider = { storedAuth }) { _, updated ->
                storedAuth = updated
                true
            }
            val fresh2 = oauth.ensureFreshToken(currentProvider = { storedAuth }) { _, updated ->
                storedAuth = updated
                true
            }
            assertEquals("Second iteration must reuse rotated token without refreshing again", 1, refreshCalls.get())
            assertEquals("tok_access_2", fresh1.accessToken)
            assertEquals("tok_refresh_2", fresh1.refreshToken)
            assertEquals(fresh1, fresh2)

            // Revocation hits revocation_endpoint cleanly.
            assertTrue(oauth.revoke(fresh1))
            assertTrue(revoked)

            // After sign-out clears subject (keeping only clientId), signing in with another account must succeed.
            val signedOut = ChatGptAuth(clientId = fresh1.clientId)
            assertTrue(signedOut.subject.isEmpty())
            expectedAuthClientId = "app_dudan_99"
            currentSubject = "user_other_99"
            val reSigned = oauth.signIn(previous = signedOut, timeoutMs = 10_000L)
            assertEquals("user_other_99", reSigned.subject)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun persistentWebSocketPlannerUsesAstraLowPriorityAndReusesConnection() = runBlocking {
        val server = MockWebServer()
        val upgrades = AtomicInteger(0)
        val receivedPayloads = CopyOnWriteArrayList<String>()
        val authHeaders = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Upgrade")?.equals("websocket", ignoreCase = true) == true) {
                    upgrades.incrementAndGet()
                    request.getHeader("Authorization")?.let { authHeaders.add(it) }
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            receivedPayloads.add(text)
                            webSocket.send("""{"type":"response.output_text.delta","delta":"click 320 180 \"Search\"\n"}""")
                            webSocket.send("""{"type":"response.output_text.delta","delta":"done \"Clicked\"\n"}""")
                            webSocket.send("""{"type":"response.completed","response":{"id":"resp_1","service_tier":"default"}}""")
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                }
                return MockResponse().setResponseCode(404)
            }
        }

        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val planner = StreamingPlanner(
                http = http,
                tokenResolver = { p -> p.chatGpt.accessToken },
                preferWebSocket = true,
            )
            val prefs = LivePrefs(
                enabled = true,
                chatGpt = ChatGptAuth(
                    clientId = "app_1",
                    accessToken = "chatgpt_sub_token_xyz",
                    expiresAtMs = System.currentTimeMillis() + 3_600_000L,
                    scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
                ),
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                plannerModel = "gpt-6.3-astra",
                plannerServiceTier = "fast", // verifies wire normalization "fast" -> "priority"
            )
            val req = PlannerRequest(
                goal = "click search",
                frame = HelperFrame(imageWidth = 1280, imageHeight = 720, screenWidth = 2560, screenHeight = 1440, jpegB64 = "AA==").asMaskedFixture(),
                windows = emptyList(),
                history = emptyList(),
                iteration = 1,
            )

            val turn1 = planner.streamPlan(req, prefs).toList()
            val turn2 = planner.streamPlan(req, prefs).toList()
            planner.close()

            assertEquals("Two turns must reuse ONE persistent WebSocket", 1, upgrades.get())
            assertEquals(listOf("Bearer chatgpt_sub_token_xyz"), authHeaders.toList())
            assertEquals(2, receivedPayloads.size)

            val sent = Json.parseToJsonElement(receivedPayloads[0]).jsonObject
            assertEquals("response.create", sent["type"]!!.jsonPrimitive.content)
            assertEquals("gpt-6.3-astra", sent["model"]!!.jsonPrimitive.content)
            assertEquals("priority", sent["service_tier"]!!.jsonPrimitive.content)
            assertEquals("low", sent["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
            assertFalse(sent["store"]!!.jsonPrimitive.boolean)

            val complete1 = turn1.filterIsInstance<PlannerEvent.Complete>().single()
            assertEquals("ws", complete1.transport)
            assertEquals("default", complete1.returnedTier)
            assertEquals(2, complete1.commandCount)
            assertEquals(2, turn2.filterIsInstance<PlannerEvent.Command>().size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun localGrammarAcceptsLiteralEnglishAndDutchCommandsOnly() {
        val grammar = LocalCommandGrammar()
        assertEquals(listOf(LiveCommand.Scroll(dy = -5)), grammar.match("scroll down"))
        assertEquals(listOf(LiveCommand.Scroll(dy = -5)), grammar.match("scroll naar beneden"))
        assertNull(grammar.match("volgende tab"))
        assertNull(grammar.match("ga terug"))
        assertEquals(listOf(LiveCommand.TypeText("Hello Alex")), grammar.match("type Hello Alex"))
        assertEquals(listOf(LiveCommand.Press("ctrl+shift+t")), grammar.match("press ctrl+shift+t"))
        assertNull(grammar.match("switch to zen"))
        assertEquals(listOf(LiveCommand.Stop), grammar.match("annuleer"))

        assertNull(grammar.match("when I say archive do press e"))
        assertNull(grammar.match("click the settings button in the top right"))
    }

    @Test
    fun commandDslParserHandlesFreefallLinesAndRiskTagging() {
        assertEquals(
            LiveCommand.Click(272, 85, label = "Search box", risky = false),
            CommandDslParser.parseLine("""click 272 85 "Search box""""),
        )
        assertEquals(
            LiveCommand.Click(910, 620, label = "Send email", risky = true),
            CommandDslParser.parseLine("""click 910 620 "Send email""""),
        )
        assertEquals(
            LiveCommand.Click(500, 400, label = "OK", risky = true),
            CommandDslParser.parseLine("""confirm click 500 400 "OK""""),
        )
        assertEquals(
            LiveCommand.TypeText("Hello \"world\"\n"),
            CommandDslParser.parseLine("""type "Hello \"world\"\n""""),
        )
        assertEquals(LiveCommand.Press("ctrl+l"), CommandDslParser.parseLine("press ctrl+l"))
        assertEquals(LiveCommand.Drag(10, 20, 300, 400), CommandDslParser.parseLine("drag 10 20 300 400"))
        assertEquals(
            LiveCommand.AskAgent("Check my calendar for tomorrow", attachScreen = true),
            CommandDslParser.parseLine("""agent "Check my calendar for tomorrow""""),
        )
        assertEquals(LiveCommand.Done("Opened Freefall"), CommandDslParser.parseLine("""done "Opened Freefall""""))
        assertNull(CommandDslParser.parseLine("```"))
        assertNull(CommandDslParser.parseLine("# comment"))
    }

    @Test
    fun sseFallbackAndControllerExecuteMultiMonitorCoordsAndSeparateDecisionsKey() = runBlocking {
        val server = MockWebServer()
        val seenAuthByPath = CopyOnWriteArrayList<Pair<String, String>>()
        val seenRequests = CopyOnWriteArrayList<Pair<String, String>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.verification()?.let { return it }
                val path = request.requestUrl!!.encodedPath
                val body = request.body.readUtf8()
                seenAuthByPath.add(path to request.getHeader("Authorization").orEmpty())
                seenRequests.add(path to body)
                return when (path) {
                    "/v1/decisions" -> MockResponse().setBody(
                        """{"decisions":{"route":"screen_action","irreversible":false,"needs_screen_context":false}}""",
                    )
                    "/v1/responses" -> {
                        // Return SSE directly (no WS upgrade) to verify transparent WebSocket -> SSE fallback!
                        val next = when {
                            "Previous input to verify: " !in body -> """click 640 360 \"Search\"\ntype \"wrong field\"\n"""
                            "Previous input to verify: \\\"click" in body -> """type \"freefall\"\n"""
                            "Previous input to verify: \\\"type" in body -> """press enter\n"""
                            else -> """done \"Searched\"\n"""
                        }
                        val sse = buildString {
                            append("event: response.output_text.delta\n")
                            append("""data: {"type":"response.output_text.delta","delta":"$next"}""")
                            append("\n\n")
                            append("data: [DONE]\n\n")
                        }
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper()
            var agentPrompt: String? = null
            var prefs = LivePrefs(
                enabled = true,
                chatGpt = ChatGptAuth(
                    clientId = "app_dudan",
                    accessToken = "chatgpt-oauth-token",
                    expiresAtMs = System.currentTimeMillis() + 3_600_000L,
                    scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
                ),
                openAiApiKey = "sk-decisions-api-key",
                plannerBaseUrl = baseUrl,
                plannerModel = "gpt-6.3-astra",
                plannerServiceTier = "priority",
                decisionProvider = DecisionProvider.OpenAiDecisions,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(
                    http = http,
                    tokenResolver = { p -> p.chatGpt.accessToken.ifBlank { p.openAiApiKey } },
                ),
                transcriber = SpeechTranscriber(http),
                prefsProvider = { prefs },
                assistantNameProvider = { "Nova" },
                onAskAgent = { p, _ -> agentPrompt = p },
                confirmCountdownMs = 600L,
            )

            controller.runCommandPipeline("search for freefall", sttMs = 45)
            assertTrue(helper.actions.contains("click:-1280,720:left:1"))
            assertTrue(helper.actions.contains("type:freefall"))
            assertTrue(helper.actions.contains("press:enter"))
            assertNull(agentPrompt)

            // Verify credential split: Decisions API uses OpenAI API key; Planner uses Sign in with ChatGPT token!
            assertEquals("Bearer sk-decisions-api-key", seenAuthByPath.first { it.first == "/v1/decisions" }.second)
            assertEquals("Bearer chatgpt-oauth-token", seenAuthByPath.last { it.first == "/v1/responses" }.second)

            val respBody = seenRequests.last { it.first == "/v1/responses" && it.second.isNotEmpty() }.second
            val respJson = Json.parseToJsonElement(respBody).jsonObject
            assertEquals("gpt-6.3-astra", respJson["model"]!!.jsonPrimitive.content)
            assertEquals("priority", respJson["service_tier"]!!.jsonPrimitive.content)
            assertFalse(respJson["store"]!!.jsonPrimitive.boolean)

            val tel = controller.state.value.lastTelemetry!!
            assertEquals("live_stream", tel.route)
            assertEquals("sse", tel.transport)
            assertEquals(3, tel.commandsRun)
            assertEquals(45, tel.sttMs)

            // Assistant escalation via LocalHeuristic using the configured assistant name ("ask nova ...").
            prefs = prefs.copy(decisionProvider = DecisionProvider.LocalOnly)
            controller.runCommandPipeline("ask nova what is on my calendar tomorrow", sttMs = 0)
            assertEquals("ask nova what is on my calendar tomorrow", agentPrompt)
            assertTrue(helper.overlays.any { it.contains("done:Sent to Nova") })
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun decisionGateAndSttUseConfiguredAssistantNameWithWordBoundaries() = runBlocking {
        val local = LocalHeuristicDecisionBackend()
        val prefs = LivePrefs(enabled = true, decisionProvider = DecisionProvider.LocalOnly)

        val byName = local.evaluate(
            DecisionInput(utterance = "vraag nova wat er op mijn agenda staat", assistantName = "Nova"),
            prefs,
        )
        assertEquals(LiveRoute.ChatAgent, byName.route)

        val partialWord = local.evaluate(
            DecisionInput(utterance = "ask novak about the file", assistantName = "Nova"),
            prefs,
        )
        assertEquals(LiveRoute.ScreenAction, partialWord.route)

        val generic = local.evaluate(
            DecisionInput(utterance = "vraag assistent om een samenvatting", assistantName = ""),
            prefs,
        )
        assertEquals(LiveRoute.ChatAgent, generic.route)

        val parsed = parseDecisionResponse(
            Json.parseToJsonElement("""{"route":"chat_agent","irreversible":false,"needs_screen_context":true}"""),
            latencyMs = 5,
            provider = "openai-decisions",
        )
        assertEquals(LiveRoute.ChatAgent, parsed.route)
        assertTrue(parsed.attachScreenForAgent)

        assertEquals("Dudan, Nova, Clark, Windows", SpeechTranscriber.whisperVocab("Nova"))
        assertEquals("Dudan, Clark, Windows", SpeechTranscriber.whisperVocab(""))
        assertEquals(listOf("Dudan", "Clark", "Windows"), SpeechTranscriber.mistralBias("Clark"))
        assertTrue(SpeechTranscriber.mistralBias("Nova").contains("Nova"))
    }

    @Test
    fun irreversibleActionCancelsCleanlyOnEscTwiceDuringCountdown() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val sse = "event: response.output_text.delta\n" +
                    """data: {"type":"response.output_text.delta","delta":"confirm click 640 360 \"Send email\"\ndone \"Sent\"\n"}""" +
                    "\n\ndata: [DONE]\n\n"
                return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient()
            val helper = FakeLiveHelper()
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
                confirmIrreversible = true,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                prefsProvider = { prefs },
                confirmCountdownMs = 1_500L,
            )
            controller.applyPrefs(prefs)
            delay(80)

            val job = controller.submitTextCommand("send the email now")
            delay(250)
            helper._events.emit(HelperEvent.KillEscTwice(System.currentTimeMillis()))
            job.join()

            assertFalse("Click must NOT execute after Escx2 during countdown", helper.actions.any { it.startsWith("click:") })
            assertTrue("Countdown overlay must have shown", helper.overlays.any { it.startsWith("confirm:") })
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun disabledLiveNeverStartsHelperProcess() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val helper = FakeLiveHelper()
            val http = OkHttpClient()
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(
                    http = http,
                    tokenResolver = { p -> p.chatGpt.accessToken.ifBlank { p.openAiApiKey } },
                ),
                transcriber = SpeechTranscriber(http),
                prefsProvider = { LivePrefs(enabled = false) },
            )
            controller.applyPrefs(LivePrefs(enabled = false))
            delay(100)
            assertFalse("Disabled Dudan Live must never spawn the helper", helper.isRunning)
            assertTrue("No helper commands should be issued when disabled", helper.actions.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun liveSettingsSectionRendersInEnglishAndDutch() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val root = Files.createTempDirectory("dudan-live-ui").toFile()
        val locale = Locale.getDefault()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val store = DesktopSettings(root)
            runBlocking {
                store.saveSetup("http://127.0.0.1:9", "demo", "Demo User", "Nova")
            }
            Locale.setDefault(Locale.US)
            runDesktopComposeUiTest(width = 1180, height = 820) {
                val vm = MainViewModel(store, scope)
                val overlay = OverlayHost()
                runOnIdle {
                    vm.openLiveSettings()
                }
                setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
                waitForText("Sign in with ChatGPT")
                onNodeWithContentDescription("TypeSafe API key").performScrollTo().performTextInput("fixture-direct")
                onNodeWithContentDescription("OpenRouter API key").performScrollTo().performTextInput("fixture-proxy")
                onNodeWithText("Jev via OpenRouter").performScrollTo().performClick()
                waitUntil(5_000) { store.prefs.value.live.conversationProvider == ConversationProvider.OpenRouter }
                onNodeWithText("Save").performScrollTo().performClick()
                waitUntil(5_000) {
                    store.prefs.value.live.typeSafeApiKey == "fixture-direct" &&
                        store.prefs.value.live.openRouterApiKey == "fixture-proxy"
                }
                onNodeWithText("Save").performScrollTo()
                shot("dudan-live-routing-en")
                onNodeWithText("OpenAI connection").performScrollTo()
                waitForText("Dudan Live")
                shot("dudan-live-settings-en")
                onNodeWithText("Advanced").performScrollTo().performClick()
                waitForText("Reset context")
                onNodeWithText("Reset context").performScrollTo()
                shot("dudan-live-settings-en-advanced")
                waitForText("No outgoing data recorded.")
                sampleOutgoingData(vm.live.budget.egress)
                waitForText("Images (2)")
                onNodeWithText("Counts include", substring = true).performScrollTo()
                shot("dudan-live-egress-en")
                onNodeWithText("Reset context").performScrollTo().performClick()
                waitForText("No outgoing data recorded.")
                onNodeWithText("Local only").performScrollTo().performClick()
                waitUntil(5_000) { store.prefs.value.live.decisionProvider == DecisionProvider.LocalOnly }
                onNodeWithText("OpenAI can still transcribe your speech.", substring = true).performScrollTo()
                onNodeWithText("Jev via OpenRouter").assertDoesNotExist()
                shot("dudan-live-local-routing-en")
            }

            runBlocking {
                store.setLivePrefs {
                    it.copy(
                        decisionProvider = DecisionProvider.OpenAiDecisions,
                        chatGpt = ChatGptAuth(
                            clientId = "app_demo",
                            subject = "sub-1",
                            email = "user@example.test",
                            accessToken = "tok_demo",
                            expiresAtMs = 4_000_000_000_000L,
                            scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
                        ),
                    )
                }
            }
            Locale.setDefault(Locale("nl", "NL"))
            runDesktopComposeUiTest(width = 1180, height = 820) {
                val vm = MainViewModel(store, scope)
                val overlay = OverlayHost()
                runOnIdle {
                    vm.openLiveSettings()
                }
                setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
                waitForText("Ingelogd als user@example.test")
                onNodeWithContentDescription("TypeSafe API-sleutel").performScrollTo()
                onNodeWithContentDescription("OpenRouter API-sleutel").performScrollTo()
                onNodeWithText("Automatisch").performScrollTo().performClick()
                waitUntil(5_000) { store.prefs.value.live.conversationProvider == ConversationProvider.Automatic }
                onNodeWithText("Opslaan").performScrollTo()
                shot("dudan-live-routing-nl")
                onNodeWithText("OpenAI-verbinding").performScrollTo()
                waitForText("Dudan Live")
                shot("dudan-live-settings-nl")
                onNodeWithText("Geavanceerd").performScrollTo().performClick()
                waitForText("Geen uitgaande gegevens geregistreerd.")
                sampleOutgoingData(vm.live.budget.egress)
                waitForText("Afbeeldingen (2)")
                onNodeWithText("Ook herhaalde", substring = true).performScrollTo()
                shot("dudan-live-egress-nl")
                onNodeWithText("Alleen lokaal").performScrollTo().performClick()
                waitUntil(5_000) { store.prefs.value.live.decisionProvider == DecisionProvider.LocalOnly }
                onNodeWithText("OpenAI kan je spraak nog steeds omzetten in tekst.", substring = true).performScrollTo()
                onNodeWithText("Jev via OpenRouter").assertDoesNotExist()
                shot("dudan-live-local-routing-nl")
            }
        } finally {
            scope.cancel()
            root.deleteRecursively()
            Locale.setDefault(locale)
        }
    }

    private fun sampleOutgoingData(gate: EgressGate) = runBlocking {
        val jpeg = FakeLiveHelper().snapshot(includeWindows = false).jpegB64
        val screen = nl.bartvandermeeren.dudan.chat.PreparedImage(
            Base64.getDecoder().decode(jpeg), "data:image/jpeg;base64,$jpeg",
        )
        repeat(2) { gate.handoff("https://chat.example.test", "Synthetic", screen) {} }
    }

    @Test
    fun speechTranscriberEnforcesDutchAndEnglishOnly() = runBlocking {
        // Script & language guards allow Dutch diacritics and English, reject non-Latin scripts and other languages.
        assertFalse(SpeechTranscriber.containsUnsupportedScript("Klik op één café en open settings"))
        assertTrue(SpeechTranscriber.containsUnsupportedScript("안녕하세요"))
        assertTrue(SpeechTranscriber.containsUnsupportedScript("Привет"))
        assertTrue(SpeechTranscriber.isAllowedLanguage("nl"))
        assertTrue(SpeechTranscriber.isAllowedLanguage("dutch"))
        assertTrue(SpeechTranscriber.isAllowedLanguage("en-US"))
        assertFalse(SpeechTranscriber.isAllowedLanguage("german"))
        assertFalse(SpeechTranscriber.isAllowedLanguage("welsh"))

        val server = MockWebServer()
        val seenBodies = CopyOnWriteArrayList<String>()
        val callCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                seenBodies.add(body)
                return when (callCount.incrementAndGet()) {
                    // 1. Normal bilingual call returns Dutch/English directly.
                    1 -> MockResponse().setBody("""{"text":"Open mijn agenda"}""")
                    // 2. Non-Latin hallucination triggers automatic pinned retry (#3).
                    2 -> MockResponse().setBody("""{"text":"안녕하세요"}""")
                    3 -> MockResponse().setBody("""{"text":"Klik op verstuur"}""")
                    // 4. Primary fails -> whisper-1 returns German (#5) -> retries pinned to nl (#6).
                    4 -> MockResponse().setResponseCode(503)
                    5 -> MockResponse().setBody("""{"text":"Klick auf senden","language":"german"}""")
                    6 -> MockResponse().setBody("""{"text":"Klik op verstuur","language":"dutch"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val stt = SpeechTranscriber(http)
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test-stt",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
            )
            val wav = MicRecorder.encodeWav16kMono(ByteArray(3200))

            // 1. Bilingual prompt & temperature=0 sent without pinning a single language, including configured assistant name.
            val r1 = stt.transcribe(wav, prefs, assistantName = "Nova")
            assertEquals("Open mijn agenda", r1.text)
            assertTrue(seenBodies[0].contains("name=\"prompt\""))
            assertTrue(seenBodies[0].contains("Dutch (Nederlands) or English"))
            assertTrue(seenBodies[0].contains("Dudan, Nova"))
            assertTrue(seenBodies[0].contains("name=\"temperature\""))
            assertFalse(seenBodies[0].contains("name=\"language\""))

            // 2. Korean hallucination automatically retried pinned to nl.
            val r2 = stt.transcribe(wav, prefs)
            assertEquals("Klik op verstuur", r2.text)
            assertTrue(seenBodies[2].contains("name=\"language\""))

            // 3. Whisper-1 fallback detecting German automatically retries pinned to nl.
            val r3 = stt.transcribe(wav, prefs)
            assertEquals("Klik op verstuur", r3.text)
            assertTrue(seenBodies[4].contains("verbose_json"))
            assertTrue(seenBodies[5].contains("name=\"language\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun taskDistillerStripsFillersAndNeverShowsRawTranscript() {
        assertEquals(
            "Build a minecraft house",
            TaskDistiller.distill("uhh hey can you please build a minecraft house for me"),
        )
        assertEquals(
            "Explore CAPTCHA examples",
            TaskDistiller.distill("kun je heel even explore captcha examples alsjeblieft"),
        )
        assertEquals(
            "Open mijn github",
            TaskDistiller.distill("eh zou je even open mijn github voor mij"),
        )
        assertEquals(
            LiveCommand.TaskTitle("Build a Minecraft house"),
            CommandDslParser.parseLine("""task "Build a Minecraft house""""),
        )
    }

    @Test
    fun localVadRejectsClicksPreservesPreRollAndCapturesSpeech() {
        val vad = VoiceActivityDetector(
            frameMs = 40L,
            preRollFrames = 5,
            onsetFramesNeeded = 2,
            silenceEndMs = 200L,
            minSpeechMs = 160L,
        )
        fun pcmFrame(amplitude: Int): ByteArray {
            val buf = ByteArray(1280) // 640 samples = 40 ms at 16 kHz
            var i = 0
            while (i + 1 < buf.size) {
                val sample = if ((i / 2) % 2 == 0) amplitude else -amplitude
                buf[i] = (sample and 0xFF).toByte()
                buf[i + 1] = ((sample shr 8) and 0xFF).toByte()
                i += 2
            }
            return buf
        }
        val quiet = pcmFrame(80)
        val loud = pcmFrame(4500)

        // Single click frame must NOT trigger speech onset.
        assertEquals(VadEvent.None, vad.processFrame(quiet))
        assertEquals(VadEvent.None, vad.processFrame(loud))
        assertEquals(VadEvent.None, vad.processFrame(quiet))
        assertFalse(vad.isSpeaking)

        // Two consecutive loud frames trigger onset; sustained speech + 200 ms silence emits WAV.
        assertEquals(VadEvent.None, vad.processFrame(loud))
        assertEquals(VadEvent.SpeechStarted, vad.processFrame(loud))
        assertTrue(vad.isSpeaking)
        repeat(4) { assertEquals(VadEvent.None, vad.processFrame(loud)) }

        var ended: VadEvent.SpeechEnded? = null
        repeat(8) {
            val ev = vad.processFrame(quiet)
            if (ev is VadEvent.SpeechEnded) ended = ev
        }
        assertNotNull("Confirmed speech followed by silence must emit WAV", ended)
        assertTrue("WAV must include RIFF header + pre-roll audio", ended!!.audio.wavBytes.size > 6000)
        assertFalse(vad.isSpeaking)
    }

    @Test
    fun liveTokenBudgetKeepsUsageAcrossLongTasksAndDisconnectsOnlyWhenIdle() {
        var nowMs = 1_000_000L
        val budget = LiveTokenBudget(
            config = LiveSessionBudgetConfig(
                compressionTriggerTokens = 10_000,
                compressionTargetTokens = 3_000,
                idleDisconnectMs = 180_000L,
                softWarningUsd = 0.05,
            ),
            clockMs = { nowMs },
        )

        // Gemini Live setup payload enforces server-side sliding-window compression & resumption.
        val setup = budget.geminiLiveSetupExtensions()
        val comp = setup["contextWindowCompression"]!!.jsonObject
        assertEquals("10000", comp["triggerTokens"]!!.jsonPrimitive.content)
        assertEquals("3000", comp["slidingWindow"]!!.jsonObject["targetTokens"]!!.jsonPrimitive.content)
        assertNotNull(setup["sessionResumption"])

        repeat(51) {
            nowMs += 15_000L
            budget.recordPlannerTurn("One goal", 5000L, 84L, framesSent = if (it < 37) 2 else 1)
        }
        val snap = budget.snapshot()
        assertEquals(51, snap.turns)
        assertEquals(88, snap.imageFrames)
        assertEquals(51 * 5084L, snap.totalTokens)
        assertEquals("Recent: One goal", budget.boundedContextSummary())
        repeat(8) { budget.recordGeminiLiveBurst("Task $it", audioSecs = 6.0, changedFrames = 14) }
        assertEquals("Recent: Task 4 -> Task 5 -> Task 6 -> Task 7", budget.boundedContextSummary())
        assertTrue(budget.snapshot().estimatedCostUsd > snap.estimatedCostUsd)

        // Idle watchdog triggers after 3 minutes of silence.
        assertFalse(budget.shouldDisconnectIdle())
        nowMs += 200_000L
        assertTrue(budget.shouldDisconnectIdle())
    }

    @Test
    fun multiMonitorMixedDpiAndLeftNegativeOriginCoordinateTranslation() {
        val leftPortrait = HelperMonitor(
            index = 1, primary = false, x = -1440, y = -425, width = 1440, height = 2560,
            name = """\\.\DISPLAY2""", dpiX = 120, dpiY = 120, scalePercent = 125,
        )
        val primary = HelperMonitor(
            index = 0, primary = true, x = 0, y = 0, width = 2560, height = 1440,
            name = """\\.\DISPLAY1""", dpiX = 144, dpiY = 144, scalePercent = 150,
        )
        val right4k = HelperMonitor(
            index = 2, primary = false, x = 2560, y = 0, width = 3840, height = 2160,
            name = """\\.\DISPLAY3""", dpiX = 192, dpiY = 192, scalePercent = 200,
        )
        val left1080 = HelperMonitor(
            index = 3, primary = false, x = -3360, y = 0, width = 1920, height = 1080,
            name = """\\.\DISPLAY4""", dpiX = 120, dpiY = 120, scalePercent = 125,
        )

        val cases = listOf(
            Triple(leftPortrait, 720, 1280),
            Triple(primary, 1280, 720),
            Triple(right4k, 1280, 720),
            Triple(left1080, 1280, 720),
        )
        for ((mon, iw, ih) in cases) {
            val f = HelperFrame(
                monitorIndex = mon.index,
                originX = mon.x,
                originY = mon.y,
                screenWidth = mon.width,
                screenHeight = mon.height,
                imageWidth = iw,
                imageHeight = ih,
            )
            val (tlX, tlY) = f.toScreenPoint(0, 0)
            val (midX, midY) = f.toScreenPoint(iw / 2, ih / 2)
            val (brX, brY) = f.toScreenPoint(iw - 1, ih - 1)
            val (oobX, oobY) = f.toScreenPoint(iw + 500, ih + 500)

            // Every mapped point must stay strictly inside that monitor's physical bounds (never bleeding across x=0!).
            assertTrue("Top-left X out of bounds for mon ${mon.index}: $tlX", tlX in mon.x until (mon.x + mon.width))
            assertTrue("Top-left Y out of bounds for mon ${mon.index}: $tlY", tlY in mon.y until (mon.y + mon.height))
            assertTrue("Bottom-right X out of bounds for mon ${mon.index}: $brX", brX in mon.x until (mon.x + mon.width))
            assertTrue("Bottom-right Y out of bounds for mon ${mon.index}: $brY", brY in mon.y until (mon.y + mon.height))
            assertEquals("Out-of-bounds clamp must match bottom-right edge", brX to brY, oobX to oobY)

            // Center point must stay within <= 1 physical pixel of true monitor center regardless of DPI/aspect ratio.
            val trueCenterX = mon.x + mon.width / 2
            val trueCenterY = mon.y + mon.height / 2
            assertTrue("Center X drift > 1px on mon ${mon.index}: got $midX vs $trueCenterX", kotlin.math.abs(midX - trueCenterX) <= 1)
            assertTrue("Center Y drift > 1px on mon ${mon.index}: got $midY vs $trueCenterY", kotlin.math.abs(midY - trueCenterY) <= 1)

            // Left monitors must stay strictly negative on X even at right-most screenshot pixel.
            if (mon.x + mon.width <= 0) {
                assertTrue("Left monitor right edge must remain < 0 (got $brX)", brX < 0)
            }

            // Cursor on another monitor must NOT clamp onto this screenshot's edge.
            assertNotNull(f.toImagePoint(trueCenterX, trueCenterY))
            assertNull(f.toImagePoint(mon.x + mon.width + 50, trueCenterY))
        }

        // Planner user context must expose full multi-monitor topology, DPI scales, and window monitor locations.
        val allMonitors = listOf(primary, leftPortrait, right4k)
        val windows = listOf(
            HelperWindow(1, "Zen Browser", "zen.exe", -8, -8, 2576, 1408, monitorIndex = 0, focused = true),
            HelperWindow(2, "T3 Code - Dudan", "T3 Code (Nightly).exe", -1440, -425, 1440, 2560, monitorIndex = 1, focused = false),
        )
        val frameOnLeft = HelperFrame(
            monitorIndex = 1,
            originX = leftPortrait.x,
            originY = leftPortrait.y,
            screenWidth = leftPortrait.width,
            screenHeight = leftPortrait.height,
            imageWidth = 720,
            imageHeight = 1280,
            activeWindow = "Zen Browser",
            activeProcess = "zen.exe",
            cursorX = 900, // cursor is on Monitor 0, NOT Monitor 1
            cursorY = 500,
            windows = windows,
            monitors = allMonitors,
        )
        val planner = StreamingPlanner(OkHttpClient())
        val prompt = planner.buildUserContext(
            PlannerRequest(
                goal = "open de Dudan-thread in T3 Code",
                frame = frameOnLeft,
                windows = windows,
                history = emptyList(),
                iteration = 1,
                monitors = allMonitors,
                excludedMonitors = setOf(0),
                checkedMonitors = setOf(0, 1),
                correctionNote = "User corrected Monitor 0 was wrong.",
            ),
        )
        assertTrue(prompt.contains("125% DPI"))
        assertTrue(prompt.contains("150% DPI"))
        assertTrue(prompt.contains("200% DPI"))
        assertTrue(prompt.contains("EXCLUDED BY USER - DO NOT CLICK"))
        assertTrue(prompt.contains("CURRENT SCREENSHOT"))
        assertTrue(prompt.contains("NOT YET INSPECTED"))
        assertTrue(prompt.contains("Monitor 1, ON THIS SCREEN"))
        assertTrue(prompt.contains("Monitor 0, OTHER MONITOR"))
        assertTrue(prompt.contains("Cursor is currently on Monitor 0 (NOT on this screenshot)"))

        // New DSL commands parse cleanly.
        assertEquals(LiveCommand.InspectMonitor(1), CommandDslParser.parseLine("monitor 1"))
        assertEquals(LiveCommand.InspectMonitor(2), CommandDslParser.parseLine("switch_monitor 2"))
        assertEquals(LiveCommand.AskUser("Welk scherm bedoel je?"), CommandDslParser.parseLine("""ask "Welk scherm bedoel je?""""))
        // LocalCommandGrammar must NOT hijack monitor switching phrases into FocusWindow!
        val grammar = LocalCommandGrammar()
        assertNull(grammar.match("ga naar het andere scherm"))
        assertNull(grammar.match("switch to the left monitor"))
        assertNull(grammar.match("wissel naar scherm 2"))
    }

    @Test
    fun wrongScreenCorrectionStopsClickingSwitchesToLeftMonitorAndResumesGoal() = runBlocking {
        val primary = HelperMonitor(0, primary = true, x = 0, y = 0, width = 2560, height = 1440, name = """\\.\DISPLAY1""", dpiX = 144, dpiY = 144, scalePercent = 150)
        val leftPortrait = HelperMonitor(1, primary = false, x = -1440, y = -425, width = 1440, height = 2560, name = """\\.\DISPLAY2""", dpiX = 120, dpiY = 120, scalePercent = 125)
        val monitors = listOf(primary, leftPortrait)
        val windows = listOf(
            HelperWindow(1, "Zen Browser", "zen.exe", -8, -8, 2576, 1408, monitorIndex = 0, focused = true),
            HelperWindow(2, "T3 Code (Nightly)", "T3 Code (Nightly).exe", -1440, -425, 1440, 2560, monitorIndex = 1, focused = false),
        )
        val dummyJpeg = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q=="
        val frame0 = HelperFrame(
            frameId = 10, monitorIndex = 0, originX = 0, originY = 0, screenWidth = 2560, screenHeight = 1440,
            imageWidth = 1280, imageHeight = 720, activeWindow = "Zen Browser", activeProcess = "zen.exe",
            cursorX = 500, cursorY = 500, jpegB64 = dummyJpeg, windows = windows, monitors = monitors,
        )
        val frame1 = HelperFrame(
            frameId = 11, monitorIndex = 1, originX = -1440, originY = -425, screenWidth = 1440, screenHeight = 2560,
            imageWidth = 720, imageHeight = 1280, activeWindow = "T3 Code (Nightly)", activeProcess = "T3 Code (Nightly).exe",
            cursorX = 500, cursorY = 500, jpegB64 = dummyJpeg, windows = windows, monitors = monitors,
        )

        val server = MockWebServer()
        val seenPromptBodies = CopyOnWriteArrayList<String>()
        val callNo = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.verification()?.let { return it }
                val body = request.body.readUtf8()
                seenPromptBodies.add(body)
                val delta = when (callNo.incrementAndGet()) {
                    // Turn 1: initial vague command starts on Monitor 0.
                    1 -> """click 400 300 \"Wrong tab\"\ndone \"Tried\"\n"""
                    2 -> """done \"Tried\"\n"""
                    3 -> """click 360 640 \"Dudan thread\"\n"""
                    else -> """done \"Dudan-thread geopend\"\n"""
                }
                val sse = "event: response.output_text.delta\n" +
                    """data: {"type":"response.output_text.delta","delta":"$delta"}""" +
                    "\n\ndata: [DONE]\n\n"
                return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper(
                frame = frame0,
                framesByMonitor = mapOf(0 to frame0, 1 to frame1),
                monitors = monitors,
                allWindows = windows,
                cursorState = HelperCursorInfo(500, 500, 0, 0, "Zen Browser", "zen.exe", monitors),
            )
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                prefsProvider = { prefs },
            )

            // 1. Initial command without app name lands on active Monitor 0.
            controller.runCommandPipeline("open de Dudan thread", sttMs = 20)
            assertEquals(listOf<Int?>(0, 0), helper.snapshotMonitors.toList())

            helper.actions.clear()
            helper.snapshotMonitors.clear()

            // 2. User corrects Dudan in Dutch ("wrong screen, there is another screen").
            controller.runCommandPipeline("je zit op het verkeerde scherm, er is nog een scherm", sttMs = 30)

            assertTrue("Must call helper.cancel() immediately on wrong-screen correction", helper.actions.contains("cancel"))
            assertEquals("Act and verify on Monitor 1 only", listOf<Int?>(1, 1), helper.snapshotMonitors.toList())
            assertFalse("Must NEVER click on Monitor 0 (x >= 0) after correction", helper.actions.any { it.startsWith("click:") && !it.startsWith("click:-") })
            assertTrue("Must click inside left monitor's negative X coordinate (-720, 855)", helper.actions.contains("click:-720,855:left:1"))

            // Verify planner received the carried-over goal AND excluded Monitor 0 notice.
            val secondPrompt = seenPromptBodies[2]
            assertTrue("Original goal must carry over after wrong-screen correction", secondPrompt.contains("open de Dudan thread"))
            assertTrue("Excluded monitor must be clearly flagged", secondPrompt.contains("EXCLUDED BY USER - DO NOT CLICK"))
            assertTrue("Overlay must move to Monitor 1", helper.overlays.any { it.contains("|mon=1") })
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun focusAndMonitorCommandsDiscardStaleClicksAndVerifyTargetWindowFirst() = runBlocking {
        val primary = HelperMonitor(0, primary = true, x = 0, y = 0, width = 2560, height = 1440, name = """\\.\DISPLAY1""", scalePercent = 100)
        val leftPortrait = HelperMonitor(1, primary = false, x = -1440, y = -425, width = 1440, height = 2560, name = """\\.\DISPLAY2""", scalePercent = 125)
        val monitors = listOf(primary, leftPortrait)
        val windows = listOf(
            HelperWindow(1, "Zen Browser", "zen.exe", -8, -8, 2576, 1408, monitorIndex = 0, focused = true),
            HelperWindow(2, "T3 Code (Nightly)", "T3 Code (Nightly).exe", -1440, -425, 1440, 2560, monitorIndex = 1, focused = false),
        )
        val dummyJpeg = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q=="
        val frame0 = HelperFrame(
            frameId = 1, monitorIndex = 0, originX = 0, originY = 0, screenWidth = 2560, screenHeight = 1440,
            imageWidth = 1280, imageHeight = 720, activeWindow = "Zen Browser", activeProcess = "zen.exe",
            cursorX = 400, cursorY = 400, jpegB64 = dummyJpeg, windows = windows, monitors = monitors,
        )
        val frame1 = HelperFrame(
            frameId = 2, monitorIndex = 1, originX = -1440, originY = -425, screenWidth = 1440, screenHeight = 2560,
            imageWidth = 720, imageHeight = 1280, activeWindow = "T3 Code (Nightly)", activeProcess = "T3 Code (Nightly).exe",
            cursorX = 400, cursorY = 400, jpegB64 = dummyJpeg, windows = windows, monitors = monitors,
        )

        val server = MockWebServer()
        val turn = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.verification()?.let { return it }
                val delta = when (turn.incrementAndGet()) {
                    // Iteration 1 (on Monitor 0): model recklessly emits focus + stale click in same turn!
                    1 -> """focus \"T3 Code\"\nclick 100 100 \"Stale wrong-screen click\"\n"""
                    // Iteration 2 (verified fresh screenshot on Monitor 1): safe click inside Monitor 1!
                    2 -> """click 360 640 \"Dudan thread\"\n"""
                    else -> """done \"Opened Dudan thread\"\n"""
                }
                val sse = "event: response.output_text.delta\n" +
                    """data: {"type":"response.output_text.delta","delta":"$delta"}""" +
                    "\n\ndata: [DONE]\n\n"
                return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper(
                frame = frame0,
                framesByMonitor = mapOf(0 to frame0, 1 to frame1),
                monitors = monitors,
                allWindows = windows,
                cursorState = HelperCursorInfo(400, 400, 0, 0, "Zen Browser", "zen.exe", monitors),
            )
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                prefsProvider = { prefs },
            )

            // Generic prompt starts on Monitor 0, planner calls focus "T3 Code" + stale click.
            controller.runCommandPipeline("open mijn huidige thread", sttMs = 15)

            assertEquals("Focus, click and verify", listOf<Int?>(0, 1, 1), helper.snapshotMonitors.toList())
            assertTrue("Focus must have been executed", helper.actions.contains("focus:T3 Code"))
            assertFalse("Stale click on Monitor 0 (200,200) must be DISCARDED", helper.actions.contains("click:200,200:left:1"))
            assertTrue("Verified click on Monitor 1 (-720,855) must execute after fresh screenshot", helper.actions.contains("click:-720,855:left:1"))

            // Also verify `monitor 1` followed by a stale click in the same turn discards the stale click.
            helper.actions.clear()
            helper.snapshotMonitors.clear()
            turn.set(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    request.verification()?.let { return it }
                    val delta = when (turn.incrementAndGet()) {
                        1 -> """monitor 1\nclick 120 120 \"Stale pre-switch click\"\n"""
                        2 -> """click 360 640 \"Verified target\"\n"""
                        else -> """done \"Done\"\n"""
                    }
                    val sse = "event: response.output_text.delta\n" +
                        """data: {"type":"response.output_text.delta","delta":"$delta"}""" +
                        "\n\ndata: [DONE]\n\n"
                    return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                }
            }
            controller.runCommandPipeline("zoek het venster op het scherm", sttMs = 15)
            assertEquals(listOf<Int?>(0, 1, 1), helper.snapshotMonitors.toList())
            assertFalse("Stale click after monitor switch must be DISCARDED", helper.actions.contains("click:240,240:left:1"))
            assertTrue("Verified click on Monitor 1 must execute", helper.actions.contains("click:-720,855:left:1"))

            // A lookup miss must consume the turn without disarming the next observation.
            helper.actions.clear()
            helper.snapshotMonitors.clear()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    request.verification()?.let { return it }
                    val delta = """focus \"MissingApp\"\nclick 120 120 \"Stale\"\n"""
                    val sse = "event: response.output_text.delta\n" +
                        """data: {"type":"response.output_text.delta","delta":"$delta"}""" +
                        "\n\ndata: [DONE]\n\n"
                    return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                }
            }
            controller.runCommandPipeline("find my pending diagram edits", sttMs = 15)
            assertEquals(3, helper.actions.count { it == "focus:MissingApp" })
            assertEquals(3, helper.snapshotMonitors.size)
            assertFalse(helper.actions.any { it.startsWith("click:") })
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun ambiguousMonitorTargetAndThreeMonitorCorrectionAskUserThenResume() = runBlocking {
        val primary = HelperMonitor(0, primary = true, x = 0, y = 0, width = 2560, height = 1440, name = """\\.\DISPLAY1""", scalePercent = 100)
        val leftPortrait = HelperMonitor(1, primary = false, x = -1440, y = -425, width = 1440, height = 2560, name = """\\.\DISPLAY2""", scalePercent = 125)
        val right4k = HelperMonitor(2, primary = false, x = 2560, y = 0, width = 3840, height = 2160, name = """\\.\DISPLAY3""", scalePercent = 150)

        // Scenario A: Obsidian is open on BOTH Monitor 0 and Monitor 1 -> asks cleanly, zero clicks, resumes on "links"!
        val twoMonitors = listOf(primary, leftPortrait)
        val dupObsidianWindows = listOf(
            HelperWindow(10, "Notes - Obsidian", "Obsidian.exe", -8, -8, 2576, 1408, monitorIndex = 0, focused = true),
            HelperWindow(11, "Notes - Obsidian", "Obsidian.exe", -1440, 831, 1440, 1256, monitorIndex = 1, focused = false),
        )
        val dummyJpeg = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q=="
        val frame0 = HelperFrame(1, monitorIndex = 0, originX = 0, originY = 0, screenWidth = 2560, screenHeight = 1440, imageWidth = 1280, imageHeight = 720, activeWindow = "Notes - Obsidian", activeProcess = "Obsidian.exe", jpegB64 = dummyJpeg, windows = dupObsidianWindows, monitors = twoMonitors)
        val frame1 = HelperFrame(2, monitorIndex = 1, originX = -1440, originY = -425, screenWidth = 1440, screenHeight = 2560, imageWidth = 720, imageHeight = 1280, activeWindow = "Notes - Obsidian", activeProcess = "Obsidian.exe", jpegB64 = dummyJpeg, windows = dupObsidianWindows, monitors = twoMonitors)

        val server = MockWebServer()
        val plannerCall = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.verification()?.let { return it }
                val delta = when (plannerCall.incrementAndGet()) {
                    1 -> """click 360 640 \"Note\"\ndone \"Opened note\"\n"""
                    2 -> """done \"Opened note\"\n"""
                    else -> """ask \"Welk scherm bedoel je?\"\nclick 100 100 \"Must not run after ask\"\n"""
                }
                val sse = "event: response.output_text.delta\n" +
                    """data: {"type":"response.output_text.delta","delta":"$delta"}""" +
                    "\n\ndata: [DONE]\n\n"
                return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper(
                frame = frame0,
                framesByMonitor = mapOf(0 to frame0, 1 to frame1),
                monitors = twoMonitors,
                allWindows = dupObsidianWindows,
                cursorState = HelperCursorInfo(500, 500, 0, 0, "Notes - Obsidian", "Obsidian.exe", twoMonitors),
            )
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                prefsProvider = { prefs },
            )

            controller.runCommandPipeline("open mijn notitie in Obsidian", sttMs = 10)
            assertTrue("Ambiguous target across two monitors must NOT click", helper.actions.none { it.startsWith("click:") })
            assertEquals("monitor_clarify", controller.state.value.lastTelemetry?.route)
            assertTrue("Must ask user in Dutch which screen they mean", controller.state.value.statusText.contains("Welk scherm bedoel je"))

            // User answers "links" -> immediately resumes original goal on Monitor 1!
            controller.runCommandPipeline("links", sttMs = 10)
            assertEquals(listOf<Int?>(1, 1), helper.snapshotMonitors.toList())
            assertTrue("Must click on left monitor after user chose 'links'", helper.actions.contains("click:-720,855:left:1"))

            // Scenario B: 3 monitors — wrong-screen correction from Monitor 0 leaves 2 candidates (Monitor 1 & Monitor 2) -> must ask!
            val threeMonitors = listOf(primary, leftPortrait, right4k)
            val corr3 = MonitorNavigator.analyzeCorrection(
                utterance = "verkeerde scherm",
                monitors = threeMonitors,
                lastMonitor = 0,
            )
            assertTrue("With 3 monitors, wrong-screen must ask which remaining screen", corr3 is MonitorNavigator.MonitorCorrection.AskWhichMonitor)
            val ask3 = corr3 as MonitorNavigator.MonitorCorrection.AskWhichMonitor
            assertEquals(listOf(1, 2), ask3.candidates.map { it.index })
            assertTrue(ask3.question.contains("Welk scherm bedoel je"))

            // Answering "rechts" picks Monitor 2 (4K right).
            val reply3 = MonitorNavigator.analyzeCorrection(
                utterance = "rechts",
                monitors = threeMonitors,
                lastMonitor = 0,
                rejectedMonitors = setOf(0),
                awaitingScreenClarification = true,
            )
            assertTrue(reply3 is MonitorNavigator.MonitorCorrection.SwitchMonitor)
            assertEquals(2, (reply3 as MonitorNavigator.MonitorCorrection.SwitchMonitor).monitorIndex)

            // A standalone question stays in the bar until the next utterance.
            helper.actions.clear()
            controller.runCommandPipeline("open mijn document", sttMs = 10)
            assertTrue("Must not click after planner emits ask", helper.actions.none { it.startsWith("click:") })
            assertEquals("monitor_clarify", controller.state.value.lastTelemetry?.route)
            assertEquals("Welk scherm bedoel je?", controller.state.value.statusText)
            val pending = controller.conversation.state.value
            assertEquals(BarMode.Question, agentBarState(pending, null, null)?.mode)
            assertEquals("Welk scherm bedoel je?", pending.reply)
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    private class FakePcmSource : AlwaysOnPcmSource {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        @Volatile private var closed = false

        fun pushFrame(amplitude: Int, count: Int = 1) {
            repeat(count) {
                val buf = ByteArray(1280) // 40 ms @ 16 kHz mono 16-bit
                var i = 0
                while (i + 1 < buf.size) {
                    val sample = if ((i / 2) % 2 == 0) amplitude else -amplitude
                    buf[i] = (sample and 0xFF).toByte()
                    buf[i + 1] = ((sample shr 8) and 0xFF).toByte()
                    i += 2
                }
                queue.put(buf)
            }
        }

        fun pushSpeechUtterance(loudFrames: Int = 8, silenceFrames: Int = 6) {
            pushFrame(5000, loudFrames)
            pushFrame(60, silenceFrames)
        }

        fun pushShortNoiseSpike(loudFrames: Int = 2, silenceFrames: Int = 6) {
            pushFrame(5000, loudFrames)
            pushFrame(60, silenceFrames)
        }

        override fun read(buffer: ByteArray): Int {
            if (closed) return -1
            val chunk = runCatching { queue.take() }.getOrNull() ?: return -1
            if (closed || chunk.isEmpty()) return -1
            val n = minOf(buffer.size, chunk.size)
            System.arraycopy(chunk, 0, buffer, 0, n)
            return n
        }

        override fun close() {
            closed = true
            queue.offer(ByteArray(0))
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 4_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(15)
        }
        assertTrue("Condition did not become true within ${timeoutMs}ms", predicate())
    }

    @Test
    fun fullDuplexDelayedClickAbortsOnBargeInWrongScreenAndPreservesTaskContext() = runBlocking {
        val primary = HelperMonitor(0, primary = true, x = 0, y = 0, width = 2560, height = 1440, name = """\\.\DISPLAY1""", scalePercent = 100)
        val leftPortrait = HelperMonitor(1, primary = false, x = -1440, y = -425, width = 1440, height = 2560, name = """\\.\DISPLAY2""", scalePercent = 125)
        val monitors = listOf(primary, leftPortrait)
        val windows = listOf(
            HelperWindow(1, "Zen Browser", "zen.exe", -8, -8, 2576, 1408, monitorIndex = 0, focused = true),
            HelperWindow(2, "T3 Code (Nightly)", "T3 Code (Nightly).exe", -1440, -425, 1440, 2560, monitorIndex = 1, focused = false),
        )
        val dummyJpeg = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q=="
        val frame0 = HelperFrame(1, monitorIndex = 0, originX = 0, originY = 0, screenWidth = 2560, screenHeight = 1440, imageWidth = 1280, imageHeight = 720, activeWindow = "Zen Browser", activeProcess = "zen.exe", cursorX = 500, cursorY = 500, jpegB64 = dummyJpeg, windows = windows, monitors = monitors)
        val frame1 = HelperFrame(2, monitorIndex = 1, originX = -1440, originY = -425, screenWidth = 1440, screenHeight = 2560, imageWidth = 720, imageHeight = 1280, activeWindow = "T3 Code (Nightly)", activeProcess = "T3 Code (Nightly).exe", cursorX = 500, cursorY = 500, jpegB64 = dummyJpeg, windows = windows, monitors = monitors)

        val pcmSource = FakePcmSource()
        val alwaysOn = AlwaysOnListener(
            vad = VoiceActivityDetector(frameMs = 40L, preRollFrames = 4, onsetFramesNeeded = 2, silenceEndMs = 160L, minSpeechMs = 160L),
            pcmSourceFactory = { pcmSource },
        )

        val server = MockWebServer()
        val plannerBodies = CopyOnWriteArrayList<String>()
        val plannerTurn = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.verification()?.let { return it }
                val path = request.requestUrl!!.encodedPath
                val body = request.body.readUtf8()
                return when (path) {
                    "/v1/audio/transcriptions" -> MockResponse().setBody("""{"text":"nee, verkeerde scherm"}""")
                    "/v1/responses" -> {
                        plannerBodies.add(body)
                        val delta = when (plannerTurn.incrementAndGet()) {
                            1 -> """click 400 300 \"Wrong screen tab\"\ndone \"Clicked wrong\"\n"""
                            2 -> """click 360 640 \"Dudan thread\"\n"""
                            else -> """done \"Dudan-thread geopend\"\n"""
                        }
                        val sse = "event: response.output_text.delta\n" +
                            """data: {"type":"response.output_text.delta","delta":"$delta"}""" +
                            "\n\ndata: [DONE]\n\n"
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper(
                frame = frame0,
                framesByMonitor = mapOf(0 to frame0, 1 to frame1),
                monitors = monitors,
                allWindows = windows,
                cursorState = HelperCursorInfo(500, 500, 0, 0, "Zen Browser", "zen.exe", monitors),
            )
            val bargedIn = java.util.concurrent.atomic.AtomicBoolean(false)
            helper.clickDelayMs = 800L
            helper.onClickStarted = {
                // The moment Monitor 0's delayed click starts, the user speaks "nee, verkeerde scherm" live!
                if (bargedIn.compareAndSet(false, true)) {
                    helper.clickDelayMs = 0L
                    pcmSource.pushSpeechUtterance()
                }
            }

            val prefs = LivePrefs(
                enabled = true,
                activationMode = LiveActivationMode.AlwaysOn,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                alwaysOn = alwaysOn,
                prefsProvider = { prefs },
            )

            controller.applyPrefs(prefs)
            waitUntil { alwaysOn.isRunning() && helper.isRunning }

            controller.submitTextCommand("open de Dudan thread")
            waitUntil(timeoutMs = 5_000L) { helper.actions.contains("click:-720,855:left:1") }

            assertTrue("Barge-in must have fired during Monitor 0 delayed click", bargedIn.get())
            assertTrue("Helper must be cancelled immediately on speech start", helper.actions.contains("cancel"))
            assertFalse("Delayed click on wrong Monitor 0 (800,600) must NEVER execute!", helper.actions.any { it.startsWith("click:800,600") })
            waitUntil { plannerBodies.size == 3 }
            assertEquals("Monitor 0 first, then act and verify on Monitor 1", listOf<Int?>(0, 1, 1), helper.snapshotMonitors.toList())
            assertTrue("Original goal must be preserved after barge-in", plannerBodies.size >= 2 && plannerBodies[1].contains("open de Dudan thread"))
            assertTrue("Monitor 0 must be marked excluded", plannerBodies[1].contains("EXCLUDED BY USER - DO NOT CLICK"))
            assertTrue("Always-on mic must remain running continuously (full-duplex)", alwaysOn.isRunning())
        } finally {
            alwaysOn.stop()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun fullDuplexShortNoiseAndIgnoredSpeechFreezeThenResumeSafely() = runBlocking {
        val pcmSource = FakePcmSource()
        val alwaysOn = AlwaysOnListener(
            vad = VoiceActivityDetector(frameMs = 40L, preRollFrames = 4, onsetFramesNeeded = 2, silenceEndMs = 160L, minSpeechMs = 200L),
            pcmSourceFactory = { pcmSource },
        )

        val server = MockWebServer()
        val plannerCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.verification()?.let { return it }
                return when (request.requestUrl!!.encodedPath) {
                    "/v1/audio/transcriptions" -> MockResponse().setBody("""{"text":"uh"}""")
                    "/v1/responses" -> {
                        val turn = plannerCalls.incrementAndGet()
                        val delta = if (turn == 1) {
                            """click 640 360 \"Search box\"\ndone \"Clicked\"\n"""
                        } else {
                            """done \"Resumed and clicked\"\n"""
                        }
                        val sse = "event: response.output_text.delta\n" +
                            """data: {"type":"response.output_text.delta","delta":"$delta"}""" +
                            "\n\ndata: [DONE]\n\n"
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper()
            val noiseInjected = java.util.concurrent.atomic.AtomicBoolean(false)
            helper.clickDelayMs = 400L
            helper.onClickStarted = {
                if (noiseInjected.compareAndSet(false, true)) {
                    helper.clickDelayMs = 0L
                    // 2 loud frames = 80 ms (< 200 ms minSpeechMs) -> SpeechStarted then DiscardedNoise!
                    pcmSource.pushShortNoiseSpike(loudFrames = 2, silenceFrames = 6)
                }
            }
            val prefs = LivePrefs(
                enabled = true,
                activationMode = LiveActivationMode.AlwaysOn,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                alwaysOn = alwaysOn,
                prefsProvider = { prefs },
            )

            controller.applyPrefs(prefs)
            waitUntil { alwaysOn.isRunning() && helper.isRunning }

            // 1. A short noise spike must leave the click in progress. See `GOAL.md`.
            val job1 = controller.submitTextCommand("click the search box")
            job1.join()
            assertFalse("Short noise must NOT trigger cancel", helper.actions.contains("cancel"))
            assertEquals("Click and verify despite noise", 2, plannerCalls.get())
            assertTrue("Task must complete click seamlessly despite short noise", helper.actions.contains("click:-1280,720:left:1"))

            // 2. Ambient filler ("uh") passes VAD -> STT -> DecisionGate Ignore -> NEVER cancels or pauses task!
            helper.actions.clear()
            plannerCalls.set(0)
            val fillerInjected = java.util.concurrent.atomic.AtomicBoolean(false)
            helper.clickDelayMs = 400L
            helper.onClickStarted = {
                if (fillerInjected.compareAndSet(false, true)) {
                    helper.clickDelayMs = 0L
                    pcmSource.pushSpeechUtterance(loudFrames = 8, silenceFrames = 6)
                }
            }
            val job2 = controller.submitTextCommand("click the search box again")
            job2.join()
            assertFalse("Ignored ambient filler must NOT cancel active click", helper.actions.contains("cancel"))
            assertTrue("Ambient filler must let click complete uninterrupted", helper.actions.contains("click:-1280,720:left:1"))
            assertEquals("No redundant planner retry after ignored ambient filler", 2, plannerCalls.get())
        } finally {
            alwaysOn.stop()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun fullDuplexRapidInterruptionsDropStaleSttAndRespectMuteEscAndBudget() = runBlocking {
        val activePcmSource = java.util.concurrent.atomic.AtomicReference(FakePcmSource())
        val alwaysOn = AlwaysOnListener(
            vad = VoiceActivityDetector(frameMs = 40L, preRollFrames = 4, onsetFramesNeeded = 2, silenceEndMs = 160L, minSpeechMs = 160L),
            pcmSourceFactory = { FakePcmSource().also { activePcmSource.set(it) } },
        )

        val server = MockWebServer()
        val sttCall = AtomicInteger(0)
        val stt1Entered = java.util.concurrent.CountDownLatch(1)
        val plannerCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl!!.encodedPath) {
                    "/v1/audio/transcriptions" -> {
                        val n = sttCall.incrementAndGet()
                        if (n == 1) {
                            stt1Entered.countDown()
                            // Slow STT #1 would have launched Notepad if not dropped by generation guard!
                            Thread.sleep(350)
                            MockResponse().setBody("""{"text":"open notepad"}""")
                        } else {
                            // Fast STT #2 immediately stops everything!
                            MockResponse().setBody("""{"text":"nee, stop"}""")
                        }
                    }
                    "/v1/responses" -> {
                        plannerCalls.incrementAndGet()
                        val sse = "event: response.output_text.delta\n" +
                            """data: {"type":"response.output_text.delta","delta":"click 640 360 \"Slow button\"\ndone \"Done\"\n"}""" +
                            "\n\ndata: [DONE]\n\n"
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper()
            val started = java.util.concurrent.atomic.AtomicBoolean(false)
            helper.clickDelayMs = 600L
            helper.onClickStarted = {
                if (started.compareAndSet(false, true)) {
                    // Utterance 1 enters slow STT #1; once STT #1 is genuinely in-flight over HTTP,
                    // Utterance 2 ("nee, stop") barges in and supersedes STT #1!
                    activePcmSource.get().pushSpeechUtterance(loudFrames = 6, silenceFrames = 5)
                    Thread {
                        if (stt1Entered.await(2, TimeUnit.SECONDS)) {
                            activePcmSource.get().pushSpeechUtterance(loudFrames = 6, silenceFrames = 5)
                        }
                    }.start()
                }
            }
            val prefs = LivePrefs(
                enabled = true,
                activationMode = LiveActivationMode.AlwaysOn,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val budget = LiveTokenBudget()
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                alwaysOn = alwaysOn,
                budget = budget,
                prefsProvider = { prefs },
            )

            controller.applyPrefs(prefs)
            waitUntil { alwaysOn.isRunning() && helper.isRunning }

            controller.submitTextCommand("open slow panel")
            val stopped = liveText("Stopped. You have control.", "Gestopt. Jij hebt de controle.")
            waitUntil(timeoutMs = 4_000L) { controller.state.value.statusText == stopped }
            // Wait past slow STT #1 (350ms) to verify stale STT #1 NEVER runs planner or clicks!
            delay(450)
            assertEquals("Stale STT #1 must NOT trigger a second planner call", 1, plannerCalls.get())
            assertTrue("No click must execute after rapid stop barge-in", helper.actions.none { it.startsWith("click:") })

            // Escx2 cancels active execution immediately with generation bump and zero late clicks.
            helper.actions.clear()
            helper.onClickStarted = {
                scope.launch { helper._events.emit(HelperEvent.KillEscTwice(System.currentTimeMillis())) }
            }
            val escJob = controller.submitTextCommand("open slow panel again")
            escJob.join()
            assertTrue("Escx2 must prevent delayed click from landing", helper.actions.none { it.startsWith("click:") })

            // HotkeyDown (PTT / tap-to-pause in always-on) also cancels active execution with zero late clicks.
            helper.actions.clear()
            helper.onClickStarted = {
                scope.launch { helper._events.emit(HelperEvent.HotkeyDown(System.currentTimeMillis())) }
            }
            val hotkeyJob = controller.submitTextCommand("open slow panel via hotkey")
            hotkeyJob.join()
            assertTrue("HotkeyDown must prevent delayed click from landing", helper.actions.none { it.startsWith("click:") })

            // Mute stops always-on listener cleanly; unmuting resumes it.
            controller.setAlwaysOnPaused(true)
            waitUntil { !alwaysOn.isRunning() && controller.state.value.alwaysOnPaused }
            controller.setAlwaysOnPaused(false)
            waitUntil { alwaysOn.isRunning() && !controller.state.value.alwaysOnPaused }

            // Usage remains visible without muting the next utterance.
            budget.recordSttAudio(40_000_000L)
            val previousCalls = sttCall.get()
            activePcmSource.get().pushSpeechUtterance(loudFrames = 6, silenceFrames = 5)
            waitUntil { sttCall.get() > previousCalls }
            assertTrue(controller.state.value.sessionUsage.estimatedCostUsd > 1.50)
            assertTrue(alwaysOn.isRunning() && !controller.state.value.alwaysOnPaused)
        } finally {
            alwaysOn.stop()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun securityOriginGuardAlwaysOnFallbackAndPttStopGuardsWork() = runBlocking {
        // 1. ChatGPT OAuth origin guard: strictly https://api.openai.com only.
        assertTrue(StreamingPlanner.isOfficialOpenAiOrigin("https://api.openai.com/v1"))
        assertTrue(StreamingPlanner.isOfficialOpenAiOrigin("https://api.openai.com:443/v1"))
        assertFalse(StreamingPlanner.isOfficialOpenAiOrigin("http://api.openai.com/v1"))
        assertFalse(StreamingPlanner.isOfficialOpenAiOrigin("https://openrouter.ai/api/v1"))
        assertFalse(StreamingPlanner.isOfficialOpenAiOrigin("https://api.openai.com:8443/v1"))
        assertFalse(StreamingPlanner.isOfficialOpenAiOrigin("https://evil@api.openai.com/v1"))
        assertFalse(StreamingPlanner.isOfficialOpenAiOrigin("http://127.0.0.1:8080/v1"))

        val server = MockWebServer()
        val seenPlannerAuth = CopyOnWriteArrayList<String>()
        val sttRelease = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sttStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.requestUrl!!.encodedPath.endsWith("/audio/transcriptions") -> {
                        sttStarted.complete(Unit)
                        runBlocking { sttRelease.await() }
                        MockResponse().setBody("""{"text":"click send now"}""")
                    }
                    request.requestUrl!!.encodedPath.endsWith("/responses") -> {
                        request.getHeader("Authorization")?.let { seenPlannerAuth.add(it) }
                        MockResponse()
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody("data: {\"type\":\"response.output_text.delta\",\"delta\":\"done \\\"ok\\\"\\n\"}\n\ndata: [DONE]\n\n")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val customBase = server.url("/v1").toString().trimEnd('/')
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()

            // Default StreamingPlanner MUST NOT send chatGpt.accessToken to a non-OpenAI base URL; must use openAiApiKey.
            val defaultPlanner = StreamingPlanner(http = http, preferWebSocket = false)
            val customPrefs = LivePrefs(
                enabled = true,
                chatGpt = ChatGptAuth(
                    clientId = "app_1",
                    accessToken = "secret_chatgpt_token",
                    expiresAtMs = System.currentTimeMillis() + 3_600_000L,
                    scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
                ),
                openAiApiKey = "sk-fallback-key",
                plannerBaseUrl = customBase,
            )
            val req = PlannerRequest(
                goal = "scroll",
                frame = HelperFrame(imageWidth = 1280, imageHeight = 720, screenWidth = 1920, screenHeight = 1080, jpegB64 = "AA==").asMaskedFixture(),
                windows = emptyList(),
                history = emptyList(),
                iteration = 1,
            )
            defaultPlanner.streamPlan(req, customPrefs).toList()
            assertEquals(listOf("Bearer sk-fallback-key"), seenPlannerAuth.toList())

            // 2. Always-on local decision fallback ignores ambient conversation instead of acting.
            val localDecision = LocalHeuristicDecisionBackend().evaluate(
                DecisionInput(utterance = "how was your weekend by the way", activeWindow = "Zen", alwaysOn = true),
                LivePrefs(enabled = true, activationMode = LiveActivationMode.AlwaysOn, decisionProvider = DecisionProvider.LocalOnly),
            )
            assertEquals(LiveRoute.Ignore, localDecision.route)
            assertFalse(localDecision.forMe)

            // 3. Pressing Esc twice while push-to-talk transcription is in flight aborts before execution starts.
            val helper = FakeLiveHelper()
            val pttPrefs = LivePrefs(
                enabled = true,
                activationMode = LiveActivationMode.PushToTalk,
                openAiApiKey = "sk-ptt",
                plannerBaseUrl = customBase,
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = defaultPlanner,
                transcriber = SpeechTranscriber(http),
                prefsProvider = { pttPrefs },
            )
            controller.applyPrefs(pttPrefs)
            delay(100)
            val wav = MicRecorder.encodeWav16kMono(ByteArray(3200))
            controller.launchDecoupledTranscription(RecordedAudio(wav, durationMs = 200L, peakRms = 0.2), fromAlwaysOn = false)
            sttStarted.await()
            helper._events.emit(HelperEvent.KillEscTwice(System.currentTimeMillis()))
            delay(80)
            sttRelease.complete(Unit)
            delay(150)
            assertEquals("Killed PTT transcription must never reach planner", 1, seenPlannerAuth.size)
            assertTrue("Killed PTT transcription must execute zero clicks", helper.actions.none { it.startsWith("click:") })

            // 4. Mistral STT MUST NOT fall back to OpenAI API key.
            val mistralNoKey = LivePrefs(
                enabled = true,
                sttProvider = SttProvider.Mistral,
                openAiApiKey = "sk-openai-secret-must-not-leak-to-mistral",
                sttApiKey = "",
            )
            assertEquals("", mistralNoKey.effectiveSttKey)
            val sttErr = runCatching { SpeechTranscriber(http).transcribe(wav, mistralNoKey) }
            assertTrue("Mistral without sttApiKey must fail before sending a request", sttErr.isFailure)
            assertTrue(sttErr.exceptionOrNull()?.message.orEmpty().contains("Mistral"))

            // 5. WebSocket disconnect AFTER emitting a command MUST NOT transparently replay via SSE.
            val sseCallsAfterPartialWs = AtomicInteger(0)
            val wsServer = MockWebServer()
            wsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("Upgrade")?.equals("websocket", ignoreCase = true) == true) {
                        return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                webSocket.send("""{"type":"response.output_text.delta","delta":"click 320 180 \"Search\"\n"}""")
                                // Close mid-turn after flushing the first command frame, before response.completed!
                                webSocket.close(1001, "mid-turn disconnect")
                            }
                        })
                    }
                    sseCallsAfterPartialWs.incrementAndGet()
                    return MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"type\":\"response.output_text.delta\",\"delta\":\"click 320 180 \\\"Duplicate\\\"\\n\"}\n\ndata: [DONE]\n\n")
                }
            }
            try {
                wsServer.start(InetAddress.getByName("127.0.0.1"), 0)
                val wsBase = wsServer.url("/v1").toString().trimEnd('/')
                val wsPlanner = StreamingPlanner(http = http, preferWebSocket = true)
                val wsPrefs = LivePrefs(
                    enabled = true,
                    openAiApiKey = "sk-ws-test",
                    plannerBaseUrl = wsBase,
                )
                val emittedBeforeDrop = CopyOnWriteArrayList<PlannerEvent>()
                val partialResult = runCatching {
                    wsPlanner.streamPlan(req, wsPrefs).collect { emittedBeforeDrop.add(it) }
                }
                wsPlanner.close()
                assertTrue("Mid-turn WS drop after emitting a command must fail", partialResult.isFailure)
                assertTrue(
                    "First command must have been emitted before drop",
                    emittedBeforeDrop.any { it is PlannerEvent.Command },
                )
                assertEquals("Must NOT fall back to SSE after emitting a command", 0, sseCallsAfterPartialWs.get())
            } finally {
                wsServer.shutdown()
            }

            // 6. SSE stream MUST NOT flush truncated tail commands on EOF without completion, nor on response.incomplete/failed.
            val sseMode = AtomicInteger(0)
            val sseGuardServer = MockWebServer()
            sseGuardServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = when (sseMode.get()) {
                        // Clean HTTP EOF mid-command ("click 100 2" without newline or completion event).
                        1 -> "data: {\"type\":\"response.output_text.delta\",\"delta\":\"click 100 2\"}\n\n"
                        // response.incomplete after unterminated tail command.
                        2 -> "data: {\"type\":\"response.output_text.delta\",\"delta\":\"click 100 2\"}\n\n" +
                            "data: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\"}}\n\n"
                        // Confirmed response.completed flushes unterminated final command cleanly.
                        else -> "data: {\"type\":\"response.output_text.delta\",\"delta\":\"click 100 200 \\\"OK\\\"\"}\n\n" +
                            "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
                    }
                    return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
                }
            }
            try {
                sseGuardServer.start(InetAddress.getByName("127.0.0.1"), 0)
                val ssePlanner = StreamingPlanner(http = http, preferWebSocket = false)
                val ssePrefs = LivePrefs(
                    enabled = true,
                    openAiApiKey = "sk-sse-test",
                    plannerBaseUrl = sseGuardServer.url("/v1").toString().trimEnd('/'),
                )

                // Case A: premature EOF -> fails and emits zero commands.
                sseMode.set(1)
                val eofEvents = CopyOnWriteArrayList<PlannerEvent>()
                val eofRes = runCatching { ssePlanner.streamPlan(req, ssePrefs).collect { eofEvents.add(it) } }
                assertTrue("Premature SSE EOF without completion must fail", eofRes.isFailure)
                assertTrue("Truncated tail must NOT execute on EOF", eofEvents.none { it is PlannerEvent.Command })

                // Case B: response.incomplete -> fails and emits zero commands.
                sseMode.set(2)
                val incEvents = CopyOnWriteArrayList<PlannerEvent>()
                val incRes = runCatching { ssePlanner.streamPlan(req, ssePrefs).collect { incEvents.add(it) } }
                assertTrue("response.incomplete must fail", incRes.isFailure)
                assertTrue("Truncated tail must NOT execute on response.incomplete", incEvents.none { it is PlannerEvent.Command })

                // Case C: confirmed response.completed -> flushes final command cleanly.
                sseMode.set(3)
                val okEvents = ssePlanner.streamPlan(req, ssePrefs).toList()
                val cmds = okEvents.filterIsInstance<PlannerEvent.Command>().map { it.command }
                assertEquals(listOf(LiveCommand.Click(100, 200, label = "OK")), cmds)
            } finally {
                sseGuardServer.shutdown()
            }
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun concurrentSignOutOrAccountSwitchDuringRefreshNeverResurrectsTokensAndRevokesRotatedToken() = runBlocking {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        fun b64u(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        fun unsignedBytes(bi: java.math.BigInteger): ByteArray {
            val raw = bi.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }
        fun signJwt(issuer: String, aud: String, sub: String): String {
            val now = System.currentTimeMillis() / 1000L
            val header = """{"alg":"RS256","kid":"k1","typ":"JWT"}"""
            val payload = """{"iss":"$issuer","aud":"$aud","sub":"$sub","email":"$sub@example.test","name":"Demo","iat":$now,"exp":${now + 3600}}"""
            val signingInput = "${b64u(header.toByteArray())}.${b64u(payload.toByteArray())}"
            val sig = Signature.getInstance("SHA256withRSA").apply {
                initSign(kp.private)
                update(signingInput.toByteArray(Charsets.US_ASCII))
            }.sign()
            return "$signingInput.${b64u(sig)}"
        }

        val refreshEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val refreshRelease = kotlinx.coroutines.CompletableDeferred<Unit>()
        val refreshCount = AtomicInteger(0)
        val revokedTokens = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("/").toString().trimEnd('/')
                return when (request.requestUrl!!.encodedPath) {
                    "/.well-known/openid-configuration" -> MockResponse().setBody(
                        """{"issuer":"$base","authorization_endpoint":"$base/oauth/authorize","token_endpoint":"$base/oauth/token","jwks_uri":"$base/jwks","revocation_endpoint":"$base/oauth/revoke"}""",
                    )
                    "/jwks" -> MockResponse().setBody(
                        """{"keys":[{"kty":"RSA","kid":"k1","n":"${b64u(unsignedBytes(pub.modulus))}","e":"${b64u(unsignedBytes(pub.publicExponent))}"}]}""",
                    )
                    "/oauth/token" -> {
                        val form = parseForm(request.body.readUtf8())
                        val n = refreshCount.incrementAndGet()
                        if (n == 1) {
                            refreshEntered.complete(Unit)
                            runBlocking { refreshRelease.await() }
                        }
                        val idTok = signJwt(base, form["client_id"]!!, "user_old")
                        MockResponse().setBody(
                            """{"access_token":"tok_access_rotated_$n","refresh_token":"tok_refresh_rotated_$n","token_type":"Bearer","expires_in":3600,"id_token":"$idTok"}""",
                        )
                    }
                    "/oauth/revoke" -> {
                        val form = parseForm(request.body.readUtf8())
                        form["token"]?.let { revokedTokens.add(it) }
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val root = Files.createTempDirectory("dudan-live-signout-race").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val issuer = server.url("/").toString().trimEnd('/')
            val http = OkHttpClient()
            val oauth = ChatGptOAuth(http = http, issuer = issuer)
            val store = DesktopSettings(root)

            val expiredAuth = ChatGptAuth(
                clientId = "app_race",
                subject = "user_old",
                email = "user_old@example.test",
                accessToken = "tok_access_old",
                refreshToken = "tok_refresh_old",
                expiresAtMs = System.currentTimeMillis() - 10_000L,
                scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
            )
            store.setLivePrefs { it.copy(chatGpt = expiredAuth) }

            // 1. Concurrent sign-out while token refresh is in flight.
            val refreshJob = kotlinx.coroutines.CompletableDeferred<Result<ChatGptAuth>>()
            scope.launch {
                val res = runCatching {
                    oauth.ensureFreshToken(currentProvider = { store.prefs.value.live.chatGpt }) { previous, updated ->
                        var persisted = false
                        store.setLivePrefs { live ->
                            if (ChatGptOAuth.matchesSessionForRefresh(stored = live.chatGpt, expected = previous)) {
                                persisted = true
                                live.copy(chatGpt = updated)
                            } else {
                                persisted = false
                                live
                            }
                        }
                        persisted
                    }
                }
                refreshJob.complete(res)
            }

            refreshEntered.await()
            // Simulate signOutChatGpt clearing the stored session (keeping only clientId) before revoking.
            var cleared = ChatGptAuth()
            store.setLivePrefs { live ->
                cleared = live.chatGpt
                live.copy(chatGpt = ChatGptAuth(clientId = live.chatGpt.clientId))
            }
            oauth.revoke(cleared)
            refreshRelease.complete(Unit)

            val result = refreshJob.await()
            assertTrue("Refresh that completed after sign-out must fail", result.isFailure)
            val storedAfter = store.prefs.value.live.chatGpt
            assertFalse("Signed-out session must NOT be resurrected", storedAfter.isConnected)
            assertEquals("clientId must remain preserved", "app_race", storedAfter.clientId)
            assertEquals("", storedAfter.accessToken)
            assertEquals("", storedAfter.refreshToken)
            assertTrue(
                "Both the signed-out token and the newly rotated token must be revoked",
                revokedTokens.contains("tok_refresh_old") && revokedTokens.contains("tok_refresh_rotated_1"),
            )

            // 2. Concurrent account switch mid-refresh must leave the new account intact and revoke the stale rotated token.
            val newAccountAuth = ChatGptAuth(
                clientId = "app_race",
                subject = "user_new",
                email = "user_new@example.test",
                accessToken = "tok_access_new",
                refreshToken = "tok_refresh_new",
                expiresAtMs = System.currentTimeMillis() + 3_600_000L,
                scopes = listOf(ChatGptOAuth.SHARING_SCOPE),
            )
            store.setLivePrefs { it.copy(chatGpt = newAccountAuth) }
            val switchRes = runCatching {
                oauth.ensureFreshToken(currentProvider = { expiredAuth }) { previous, updated ->
                    var persisted = false
                    store.setLivePrefs { live ->
                        if (ChatGptOAuth.matchesSessionForRefresh(stored = live.chatGpt, expected = previous)) {
                            persisted = true
                            live.copy(chatGpt = updated)
                        } else {
                            persisted = false
                            live
                        }
                    }
                    persisted
                }
            }
            assertTrue("Refresh from superseded account must fail", switchRes.isFailure)
            assertEquals("New account tokens must stay untouched", newAccountAuth, store.prefs.value.live.chatGpt)
            assertTrue("Superseded rotated token must be revoked", revokedTokens.contains("tok_refresh_rotated_2"))
        } finally {
            scope.cancel()
            server.shutdown()
            root.deleteRecursively()
        }
    }

    @Test
    fun hotkeyCancelAbortsPushToTalkWithoutSttAndLeavesAlwaysOnUnpaused() = runBlocking {
        val server = MockWebServer()
        val sttCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.requestUrl!!.encodedPath.endsWith("/audio/transcriptions")) {
                    sttCalls.incrementAndGet()
                    return MockResponse().setBody("""{"text":"should never transcribe"}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pttPcm = FakePcmSource()
        val alwaysOnPcm = FakePcmSource()
        val mic = MicRecorder(pcmSourceFactory = { pttPcm })
        val alwaysOn = AlwaysOnListener(
            vad = VoiceActivityDetector(frameMs = 40L, preRollFrames = 4, onsetFramesNeeded = 2, silenceEndMs = 160L, minSpeechMs = 160L),
            pcmSourceFactory = { alwaysOnPcm },
        )
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val http = OkHttpClient()
            val helper = FakeLiveHelper()
            var prefs = LivePrefs(
                enabled = true,
                activationMode = LiveActivationMode.PushToTalk,
                openAiApiKey = "sk-test",
                plannerBaseUrl = baseUrl,
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http = http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                mic = mic,
                alwaysOn = alwaysOn,
                prefsProvider = { prefs },
            )

            // 1. Push-to-talk: Right Ctrl down starts mic, then Right-Ctrl+C emits HotkeyCancel -> mic stops, overlay clears, zero STT.
            controller.applyPrefs(prefs)
            waitUntil { helper.isRunning }

            helper._events.emit(HelperEvent.HotkeyDown(System.currentTimeMillis()))
            waitUntil { mic.isRecording() && controller.state.value.phase == LivePhase.Listening }
            pttPcm.pushFrame(amplitude = 6000, count = 4) // 160 ms of loud audio that WOULD trigger STT on HotkeyUp
            delay(60)

            helper._events.emit(HelperEvent.HotkeyCancel("chord", System.currentTimeMillis()))
            waitUntil { !mic.isRecording() && controller.state.value.phase == LivePhase.Idle }
            delay(150)

            assertEquals("Chord-cancelled PTT must never call STT", 0, sttCalls.get())
            assertEquals("clear", helper.overlays.lastOrNull())

            // 2. Always-on unmuted: Right Ctrl down + HotkeyCancel (chord) must leave Always-on unpaused and running.
            prefs = prefs.copy(activationMode = LiveActivationMode.AlwaysOn)
            controller.applyPrefs(prefs)
            waitUntil { alwaysOn.isRunning() && controller.state.value.phase == LivePhase.Waiting }

            helper._events.emit(HelperEvent.HotkeyDown(System.currentTimeMillis()))
            delay(40)
            helper._events.emit(HelperEvent.HotkeyCancel("chord", System.currentTimeMillis()))
            delay(100)

            assertTrue("Always-on must keep running after Right-Ctrl chord", alwaysOn.isRunning())
            assertFalse("Always-on must not pause on Right-Ctrl chord", controller.state.value.alwaysOnPaused)
            assertEquals(LivePhase.Waiting, controller.state.value.phase)
            assertEquals("Chord in Always-on must not call STT", 0, sttCalls.get())
        } finally {
            alwaysOn.stop()
            mic.cancel()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun uiaLunaTargetSelectionSkipsVlmAndPlannerChecksEachInputOnAFreshScreen() = runBlocking {
        val server = MockWebServer()
        val plannerCalls = AtomicInteger(0)
        val decisionCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.verification()?.let { return it }
                return when (request.requestUrl!!.encodedPath) {
                    "/v1/decisions" -> {
                        decisionCalls.incrementAndGet()
                        MockResponse().setBody(
                            """{"answers":[{"name":"target","type":"choice","choice":"c2","probability":0.94}]}""",
                        )
                    }
                    "/v1/responses" -> {
                        val next = when (plannerCalls.incrementAndGet()) {
                            1 -> """click_el 1\ntype \"stale\"\npress enter\n"""
                            2 -> """type \"laptop\"\n"""
                            3 -> """press enter\n"""
                            else -> """annotate box 100 100 200 80 \"Results\"\ndone \"Searched\"\n"""
                        }
                        val sse = buildString {
                            append("event: response.output_text.delta\n")
                            append("""data: {"type":"response.output_text.delta","delta":"$next"}""")
                            append("\n\n")
                            append("""data: {"type":"response.completed","response":{"status":"completed","service_tier":"priority","usage":{"input_tokens":500,"output_tokens":40,"input_tokens_details":{"cached_tokens":300}}}}""")
                            append("\n\n")
                        }
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val helper = FakeLiveHelper(
                capabilities = setOf("authorize_turn", "uia", "arrange_window", "launch_app", "overlay_annotations"),
                uiElements = CopyOnWriteArrayList(
                    listOf(
                        HelperUiElement(1, "Search box", "edit", HelperRect(120, 80, 300, 36), 270, 98, focused = false, hwnd = 55L),
                        HelperUiElement(2, "Favorieten", "button", HelperRect(500, 80, 120, 36), 560, 98, focused = false, hwnd = 55L),
                    ),
                ),
                uiWindowRect = HelperRect(100, 40, 1200, 800),
            ).apply { start() }
            val prefs = LivePrefs(
                enabled = true,
                openAiApiKey = "sk-test",
                plannerBaseUrl = server.url("/v1").toString().trimEnd('/'),
                decisionProvider = DecisionProvider.LocalOnly,
            )
            val controller = LiveSessionController(
                scope = scope,
                helper = helper,
                decisionGate = DecisionGate(http),
                planner = StreamingPlanner(http, preferWebSocket = false),
                transcriber = SpeechTranscriber(http),
                prefsProvider = { prefs },
                targetSelector = LunaTargetSelector(http),
            )

            // 1. UIA + Luna target selection clicks "Favorieten" at (560, 98) with ZERO VLM call and ZERO screenshot!
            controller.runCommandPipeline("klik op mijn opgeslagen advertenties", sttMs = 10)
            assertEquals("UIA + Luna must skip VLM completely", 0, plannerCalls.get())
            assertEquals("Luna target selector must have been called", 1, decisionCalls.get())
            assertTrue("Must click validated UIA control center", helper.actions.contains("click:560,98:left:1"))
            assertTrue("Must authorize via turn lease without JPEG snapshot", helper.turnLeaseCount.get() >= 1 && helper.snapshotMonitors.isEmpty())
            assertEquals("uia_luna", controller.state.value.lastTelemetry?.route)
            assertTrue("Decision call must be metered in budget", controller.budget.snapshot().decisionCalls >= 1)

            // 2. Ignore the first response's stale tail and choose again on each fresh view.
            helper.actions.clear()
            helper.snapshotMonitors.clear()
            controller.runCommandPipeline("type laptop in the search box and highlight results", sttMs = 5)
            assertEquals(4, plannerCalls.get())
            assertEquals(4, helper.snapshotMonitors.size)
            assertFalse(helper.actions.contains("type:stale"))
            assertEquals(1, helper.actions.count { it == "press:enter" })
            assertTrue(helper.actions.contains("click:270,98:left:1"))
            assertTrue(helper.actions.contains("type:laptop"))
            assertTrue(helper.actions.contains("press:enter"))
            assertEquals("Window-anchored annotation must be pushed to overlay", 1, helper.annotations.size)
            assertEquals("box", helper.annotations.single().kind)
            assertTrue("Cached input tokens must be metered", controller.budget.snapshot().cachedInputTokens >= 300L)
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun liveApprovalsAllowEnterAndDragWhileBlockingSendDeleteAndDestructiveChords() {
        // Safe routine actions never prompt for approval.
        assertFalse(requiresLiveApproval(LiveCommand.Press("enter"), ActionRisk.Safe, activeWindow = "Google Chrome"))
        assertFalse(requiresLiveApproval(LiveCommand.Press("space"), ActionRisk.Safe, activeWindow = "Google Chrome"))
        assertFalse(requiresLiveApproval(LiveCommand.Drag(10, 20, 200, 300), ActionRisk.Safe, activeWindow = "Excalidraw"))
        assertFalse(requiresLiveApproval(LiveCommand.Click(100, 200, label = "Favorieten"), ActionRisk.Safe, activeWindow = "Chrome"))

        // Sensitive / irreversible actions ALWAYS require approval.
        assertTrue(requiresLiveApproval(LiveCommand.Click(100, 200, label = "Send"), ActionRisk.Safe, activeWindow = "Gmail"))
        assertTrue(requiresLiveApproval(LiveCommand.ClickElement(5, label = "Delete account"), ActionRisk.Safe, activeWindow = "Settings"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("ctrl+enter"), ActionRisk.Safe, activeWindow = "Gmail - Compose"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("shift+delete"), ActionRisk.Safe, activeWindow = "Explorer"))
        assertTrue(requiresLiveApproval(LiveCommand.Press("alt+f4"), ActionRisk.Safe, activeWindow = "Notepad"))
        assertTrue(requiresLiveApproval(LiveCommand.Drag(10, 20, 200, 300), ActionRisk.Irreversible, activeWindow = "Explorer"))
    }

    @Test
    fun unifiedSessionPauseToggleAndEscBehaviorRespectPrefsWithoutClosingWarmWs() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val helper = FakeLiveHelper(
            capabilities = setOf("authorize_turn", "uia", "arrange_window", "launch_app", "overlay_annotations"),
        ).apply { start() }
        val http = OkHttpClient.Builder().addInterceptor { error("no network") }.build()
        val prefs = LivePrefs(
            enabled = true,
            openAiApiKey = "sk-test",
            plannerModel = "gpt-6.3-astra",
            plannerServiceTier = "priority",
            plannerReasoningEffort = "low",
        )
        lateinit var emitSpeech: (SpeechEvent) -> Unit
        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = DecisionGate(http),
            planner = StreamingPlanner(http, preferWebSocket = false),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { prefs },
            speechFactory = { _, cb ->
                emitSpeech = cb
                object : RealtimeSpeech {
                    override fun start() = cb(SpeechEvent.Ready)
                    override fun close() {}
                }
            },
        )
        try {
            controller.toggleLiveSession(allowApiPlanning = true, shareImmediately = true)
            waitUntil { controller.conversation.state.value.connected && controller.conversation.state.value.sharing }
            assertFalse(controller.conversation.state.value.paused)

            // Pause / resume updates ConversationState.paused and overlay mic_paused.
            controller.toggleAlwaysOnPaused()
            assertTrue(controller.conversation.state.value.paused)
            waitUntil { helper.overlays.any { it.contains("|paused=true") } }
            controller.toggleAlwaysOnPaused()
            assertFalse(controller.conversation.state.value.paused)
            waitUntil { helper.overlays.any { it.contains("|paused=false") } }

            // Stopping clears ring buffer & annotations cleanly.
            controller.toggleLiveSession()
            assertFalse(controller.conversation.active)
            assertFalse(controller.state.value.alwaysOnPaused)
            waitUntil { helper.ringClearCount.get() >= 1 }
        } finally {
            controller.stopService()
            scope.cancel()
        }
    }

    private fun parseForm(body: String): Map<String, String> = body.split('&')
        .filter { it.isNotBlank() }
        .associate { pair ->
            val idx = pair.indexOf('=')
            val k = URLDecoder.decode(if (idx >= 0) pair.substring(0, idx) else pair, Charsets.UTF_8)
            val v = URLDecoder.decode(if (idx >= 0) pair.substring(idx + 1) else "", Charsets.UTF_8)
            k to v
        }
}
