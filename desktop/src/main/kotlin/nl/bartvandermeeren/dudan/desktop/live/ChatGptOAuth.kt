package nl.bartvandermeeren.dudan.desktop.live

import com.sun.net.httpserver.HttpServer
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Persisted ChatGPT subscription connection (DPAPI-encrypted tokens in DesktopSettings).
 * Follows OpenAI's official Sign in with ChatGPT DevKit (`oauth.ts`) so Dudan uses your
 * ChatGPT plan directly with zero Codex wrapper and zero mandatory planner API key.
 */
data class ChatGptAuth(
    val clientId: String = "",
    val subject: String = "",
    val email: String = "",
    val name: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val scopes: List<String> = emptyList(),
) {
    val isConnected: Boolean
        get() = clientId.isNotBlank() && accessToken.isNotBlank()

    val hasDirectTokenSharing: Boolean
        get() = isConnected && (scopes.isEmpty() || ChatGptOAuth.SHARING_SCOPE in scopes)

    val displayAccount: String
        get() = email.ifBlank { name }.ifBlank { "ChatGPT account" }
}

/**
 * Native Kotlin port of OpenAI's Sign in with ChatGPT OAuth 2.0 + PKCE + Dynamic Client Registration
 * (`https://github.com/openai/sign-in-with-chatgpt-devkit/blob/main/packages/local/src/oauth.ts`).
 */
class ChatGptOAuth(
    http: OkHttpClient,
    private val issuer: String = DEFAULT_ISSUER,
    private val resource: String = DEFAULT_RESOURCE,
    private val appName: String = "Dudan Live",
    private val egress: EgressGate = EgressGate(),
    private val browserOpener: (String) -> Unit = ::openSystemBrowser,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = http.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private val refreshLock = Mutex()

    @Volatile private var cachedDiscovery: Discovery? = null
    @Volatile private var cachedJwks: Map<String, java.security.PublicKey> = emptyMap()

    internal data class Discovery(
        val issuer: String,
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val jwksUri: String,
        val revocationEndpoint: String?,
    )

    private data class CallbackPayload(val code: String, val clientId: String)

    /**
     * Launches a loopback listener on `127.0.0.1:0/auth/callback`, opens the user's browser to
     * OpenAI's ChatGPT sign-in & consent page, exchanges the PKCE authorization code, and verifies
     * the RS256 ID token against OpenAI's JWKS.
     */
    suspend fun signIn(
        previous: ChatGptAuth,
        onRegistration: suspend (clientId: String) -> Unit = {},
        timeoutMs: Long = 5 * 60_000L,
    ): ChatGptAuth = withContext(Dispatchers.IO) {
        val disc = discover()
        val state = randomBase64Url(32)
        val nonce = randomBase64Url(32)
        val verifier = randomBase64Url(32)
        val challenge = sha256Base64Url(verifier)
        val savedClientId = previous.clientId.takeIf { it.isNotBlank() }

        val callbackDeferred = CompletableDeferred<CallbackPayload>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4)
        val port = server.address.port
        val redirectUri = "http://127.0.0.1:$port$CALLBACK_PATH"

        server.createContext(CALLBACK_PATH) { exchange ->
            try {
                val hostHeader = exchange.requestHeaders.getFirst("Host")
                if (!exchange.requestMethod.equals("GET", ignoreCase = true) ||
                    hostHeader != "127.0.0.1:$port" ||
                    callbackDeferred.isCompleted
                ) {
                    sendPlain(exchange, 404, "Not found")
                    return@createContext
                }
                val params = parseQuery(exchange.requestURI.rawQuery.orEmpty())
                val returnedStates = params["state"].orEmpty()
                if (returnedStates.size != 1 || !constantTimeEquals(returnedStates[0], state)) {
                    sendPlain(exchange, 400, "Invalid sign-in state. Return to the browser tab that started sign-in.")
                    return@createContext
                }

                sendCallbackHtml(exchange)

                val err = params["error"]?.firstOrNull()
                if (!err.isNullOrBlank()) {
                    val desc = params["error_description"]?.firstOrNull()
                    callbackDeferred.completeExceptionally(
                        IllegalStateException(desc?.takeIf { it.isNotBlank() } ?: "ChatGPT sign-in failed ($err)."),
                    )
                    return@createContext
                }

                val codes = params["code"].orEmpty()
                val clientIds = params["client_id"].orEmpty()
                val returnedClientId = clientIds.firstOrNull()?.takeIf { it.isNotBlank() }
                val effectiveClientId = returnedClientId ?: savedClientId
                if (codes.size != 1 || codes[0].isBlank() || clientIds.size > 1 ||
                    effectiveClientId.isNullOrBlank() ||
                    !CLIENT_ID_REGEX.matches(effectiveClientId) ||
                    effectiveClientId == DYNAMIC_CLIENT_ID ||
                    (savedClientId != null && returnedClientId != null && savedClientId != returnedClientId)
                ) {
                    callbackDeferred.completeExceptionally(
                        IllegalStateException("ChatGPT did not complete app registration. Try signing in again."),
                    )
                    return@createContext
                }

                callbackDeferred.complete(CallbackPayload(codes[0], effectiveClientId))
            } catch (t: Throwable) {
                runCatching { sendPlain(exchange, 500, "Sign-in error") }
                callbackDeferred.completeExceptionally(t)
            }
        }

        server.start()
        try {
            val authUrl = buildString {
                append(disc.authorizationEndpoint)
                append("?client_id=").append(enc(savedClientId ?: DYNAMIC_CLIENT_ID))
                append("&response_type=code")
                append("&redirect_uri=").append(enc(redirectUri))
                append("&scope=").append(enc(SCOPES))
                append("&resource=").append(enc(resource))
                append("&state=").append(enc(state))
                append("&nonce=").append(enc(nonce))
                append("&code_challenge_method=S256")
                append("&code_challenge=").append(enc(challenge))
                if (savedClientId == null) {
                    append("&agent_name_hint=").append(enc(appName))
                }
                if (previous.email.isNotBlank()) {
                    append("&login_hint=").append(enc(previous.email))
                }
            }

            browserOpener(authUrl)

            val cb = withTimeout(timeoutMs) { callbackDeferred.await() }
            // Persist the issued client_id before consuming the one-time authorization code.
            onRegistration(cb.clientId)

            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("client_id", cb.clientId)
                .add("code", cb.code)
                .add("code_verifier", verifier)
                .add("redirect_uri", redirectUri)
                .add("resource", resource)
                .build()
            val tokenData = postToken(disc.tokenEndpoint, form)

            val idToken = tokenData["id_token"]?.jsonPrimitive?.contentOrNull
                ?: error("ChatGPT did not return a verifiable identity. Try signing in again.")
            val verified = verifyIdToken(idToken, cb.clientId, expectedNonce = nonce, disc = disc)
            val parsed = parseAuthFromTokenResponse(
                data = tokenData,
                clientId = cb.clientId,
                subject = verified.subject,
                email = verified.email,
                name = verified.name,
                fallbackScopes = emptyList(),
            )
            if (previous.subject.isNotBlank() && previous.subject != verified.subject) {
                runCatching { revoke(parsed) }
                error("Signed in to a different ChatGPT account. Sign out first to switch accounts.")
            }
            parsed
        } finally {
            runCatching { server.stop(0) }
        }
    }

    /**
     * Returns a valid access token, transparently refreshing via `refresh_token` if the token
     * expires within 60 seconds. Reads [currentProvider] inside [refreshLock] so consecutive or
     * concurrent planner turns never reuse a stale pre-refresh token snapshot. Calls [onPersisted]
     * with `(previous, refreshed)` before returning whenever tokens rotate; if [onPersisted] returns
     * `false` (for example, the user signed out or switched accounts while refresh was in flight),
     * the newly rotated token is revoked and an exception is thrown instead of resurrecting the
     * session.
     */
    suspend fun ensureFreshToken(
        currentProvider: () -> ChatGptAuth,
        onPersisted: suspend (previous: ChatGptAuth, refreshed: ChatGptAuth) -> Boolean,
    ): ChatGptAuth = refreshLock.withLock {
        val current = currentProvider()
        if (!current.isConnected) error("Sign in with ChatGPT to use your plan.")
        val now = System.currentTimeMillis()
        if (current.expiresAtMs > now + 60_000L) return@withLock current
        if (current.refreshToken.isBlank()) {
            error("Your ChatGPT sign-in expired. Sign in again.")
        }
        val refreshed = refresh(current)
        val persisted = onPersisted(current, refreshed)
        if (!persisted) {
            withContext(NonCancellable) {
                runCatching { revoke(refreshed) }
            }
            error("Your ChatGPT session changed while refreshing. Sign in again.")
        }
        refreshed
    }

    suspend fun refresh(current: ChatGptAuth): ChatGptAuth = withContext(Dispatchers.IO) {
        val disc = discover()
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", current.clientId)
            .add("refresh_token", current.refreshToken)
            .add("resource", resource)
            .build()
        val data = postToken(disc.tokenEndpoint, form)

        val idToken = data["id_token"]?.jsonPrimitive?.contentOrNull
        var subject = current.subject
        var email = current.email
        var name = current.name
        if (!idToken.isNullOrBlank()) {
            val verified = verifyIdToken(idToken, current.clientId, expectedNonce = null, disc = disc)
            if (current.subject.isNotBlank() && verified.subject != current.subject) {
                error("Refreshed ChatGPT identity did not match. Sign in again.")
            }
            subject = verified.subject
            if (verified.email.isNotBlank()) email = verified.email
            if (verified.name.isNotBlank()) name = verified.name
        }

        parseAuthFromTokenResponse(
            data = data,
            clientId = current.clientId,
            subject = subject,
            email = email,
            name = name,
            fallbackScopes = current.scopes,
            fallbackRefreshToken = current.refreshToken,
        )
    }

    suspend fun revoke(current: ChatGptAuth): Boolean = withContext(Dispatchers.IO) {
        val token = current.refreshToken.ifBlank { current.accessToken }
        if (token.isBlank() || current.clientId.isBlank()) return@withContext true
        runCatching {
            val disc = discover()
            val endpoint = disc.revocationEndpoint ?: return@runCatching false
            val form = FormBody.Builder()
                .add("token", token)
                .add("token_type_hint", if (current.refreshToken.isNotBlank()) "refresh_token" else "access_token")
                .add("client_id", current.clientId)
                .build()
            val req = Request.Builder().url(endpoint).post(form).build()
            egress.call(client, req, EgressPurpose.Connection).execute().use { it.code == 200 }
        }.getOrDefault(false)
    }

    internal suspend fun discover(): Discovery = withContext(Dispatchers.IO) {
        cachedDiscovery?.let { return@withContext it }
        val expectedOrigin = originOf(issuer)
        val req = Request.Builder()
            .url("${issuer.trimEnd('/')}/.well-known/openid-configuration")
            .header("Accept", "application/json")
            .get()
            .build()
        val obj = egress.call(client, req, EgressPurpose.Connection).execute().use { resp ->
            if (!resp.isSuccessful) error("Couldn't verify ChatGPT sign-in configuration (HTTP ${resp.code}).")
            json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
        }
        val discIssuer = obj["issuer"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val authEp = obj["authorization_endpoint"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val tokenEp = obj["token_endpoint"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val jwksUri = obj["jwks_uri"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val revokeEp = obj["revocation_endpoint"]?.jsonPrimitive?.contentOrNull

        require(discIssuer == issuer.trimEnd('/')) { "ChatGPT issuer mismatch." }
        for (ep in listOfNotNull(authEp, tokenEp, jwksUri, revokeEp)) {
            require(originOf(ep) == expectedOrigin) { "ChatGPT sign-in endpoint origin mismatch." }
        }
        Discovery(discIssuer, authEp, tokenEp, jwksUri, revokeEp).also { cachedDiscovery = it }
    }

    private fun postToken(endpoint: String, form: FormBody): JsonObject {
        val req = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .post(form)
            .build()
        egress.call(client, req, EgressPurpose.Connection).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (!resp.isSuccessful) {
                val msg = parsed?.get("error_description")?.jsonPrimitive?.contentOrNull
                    ?: parsed?.get("error")?.jsonPrimitive?.contentOrNull
                    ?: "HTTP ${resp.code}"
                error("ChatGPT sign-in failed: $msg")
            }
            return parsed ?: error("ChatGPT returned an invalid token response.")
        }
    }

    private fun parseAuthFromTokenResponse(
        data: JsonObject,
        clientId: String,
        subject: String,
        email: String,
        name: String,
        fallbackScopes: List<String>,
        fallbackRefreshToken: String = "",
    ): ChatGptAuth {
        val accessToken = data["access_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(accessToken.isNotBlank()) { "ChatGPT did not return an access token." }
        val expiresIn = data["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
        require(expiresIn > 0) { "ChatGPT returned an invalid token expiry." }
        val refreshToken = data["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { fallbackRefreshToken }
        val scopeStr = data["scope"]?.jsonPrimitive?.contentOrNull
        val scopes = scopeStr?.split(Regex("\\s+"))?.filter { it.isNotBlank() } ?: fallbackScopes
        return ChatGptAuth(
            clientId = clientId,
            subject = subject,
            email = email,
            name = name,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            scopes = scopes,
        )
    }

    internal data class VerifiedIdentity(val subject: String, val email: String, val name: String)

    internal fun verifyIdToken(
        jwt: String,
        clientId: String,
        expectedNonce: String?,
        disc: Discovery,
    ): VerifiedIdentity {
        val parts = jwt.split('.')
        require(parts.size == 3) { "Invalid ChatGPT ID token format." }
        val header = json.parseToJsonElement(decodeBase64Url(parts[0]).decodeToString()).jsonObject
        val payload = json.parseToJsonElement(decodeBase64Url(parts[1]).decodeToString()).jsonObject
        val signatureBytes = decodeBase64Url(parts[2])

        val alg = header["alg"]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(alg == "RS256") { "Unsupported ChatGPT ID token algorithm: $alg" }
        val kid = header["kid"]?.jsonPrimitive?.contentOrNull

        val pubKey = resolveRsaKey(disc.jwksUri, kid)
            ?: error("Couldn't verify ChatGPT signing key. Try signing in again.")
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(pubKey)
        verifier.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
        require(verifier.verify(signatureBytes)) { "ChatGPT ID token signature verification failed." }

        val nowSec = System.currentTimeMillis() / 1000L
        val iss = payload["iss"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val sub = payload["sub"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val exp = payload["exp"]?.jsonPrimitive?.longOrNull ?: 0L
        val iat = payload["iat"]?.jsonPrimitive?.longOrNull ?: 0L
        val audElement = payload["aud"]
        val audList = when (audElement) {
            is JsonArray -> audElement.mapNotNull { it.jsonPrimitive.contentOrNull }
            else -> listOfNotNull(audElement?.jsonPrimitive?.contentOrNull)
        }
        val azp = payload["azp"]?.jsonPrimitive?.contentOrNull
        val tokenNonce = payload["nonce"]?.jsonPrimitive?.contentOrNull

        require(iss == disc.issuer) { "ChatGPT ID token issuer mismatch." }
        require(sub.isNotBlank()) { "ChatGPT ID token missing subject." }
        require(clientId in audList) { "ChatGPT ID token audience mismatch." }
        require(azp == null || azp == clientId) { "ChatGPT ID token authorized party mismatch." }
        require(exp + 10 >= nowSec) { "ChatGPT ID token expired." }
        require(iat - 30 <= nowSec) { "ChatGPT ID token issued in the future." }
        if (expectedNonce != null) {
            require(tokenNonce == expectedNonce) { "ChatGPT ID token nonce mismatch." }
        }

        val email = payload["email"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val name = payload["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return VerifiedIdentity(subject = sub, email = email, name = name)
    }

    private fun resolveRsaKey(jwksUri: String, kid: String?): java.security.PublicKey? {
        if (kid != null) cachedJwks[kid]?.let { return it }
        if (kid == null && cachedJwks.size == 1) return cachedJwks.values.first()

        val req = Request.Builder().url(jwksUri).header("Accept", "application/json").get().build()
        val obj = egress.call(client, req, EgressPurpose.Connection).execute().use { resp ->
            if (!resp.isSuccessful) return null
            json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
        }
        val keys = obj["keys"]?.jsonArray ?: return null
        val factory = KeyFactory.getInstance("RSA")
        val parsed = LinkedHashMap<String, java.security.PublicKey>()
        for (el in keys) {
            val k = el.jsonObject
            if (k["kty"]?.jsonPrimitive?.contentOrNull != "RSA") continue
            val nStr = k["n"]?.jsonPrimitive?.contentOrNull ?: continue
            val eStr = k["e"]?.jsonPrimitive?.contentOrNull ?: continue
            val keyId = k["kid"]?.jsonPrimitive?.contentOrNull ?: "default"
            val mod = BigInteger(1, decodeBase64Url(nStr))
            val exp = BigInteger(1, decodeBase64Url(eStr))
            parsed[keyId] = factory.generatePublic(RSAPublicKeySpec(mod, exp))
        }
        if (parsed.isNotEmpty()) cachedJwks = parsed
        return if (kid != null) parsed[kid] else parsed.values.firstOrNull()
    }

    companion object {
        const val DEFAULT_ISSUER = "https://auth.openai.com"
        const val DEFAULT_RESOURCE = "https://api.openai.com/v1"
        const val SHARING_SCOPE = "chatgpt.tokens.use.direct"
        private const val SCOPES = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
        private const val CALLBACK_PATH = "/auth/callback"
        private const val DYNAMIC_CLIENT_ID = "dynamic_agent_client"
        private val CLIENT_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,200}$")
        private val rng = SecureRandom()

        internal fun randomBase64Url(bytes: Int): String {
            val buf = ByteArray(bytes)
            rng.nextBytes(buf)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
        }

        internal fun sha256Base64Url(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        private fun decodeBase64Url(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

        private fun enc(v: String): String = URLEncoder.encode(v, Charsets.UTF_8)

        private fun originOf(rawUrl: String): String {
            val u = URI(rawUrl)
            val port = if (u.port > 0) ":${u.port}" else ""
            return "${u.scheme.lowercase()}://${u.host.lowercase()}$port"
        }

        private fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        private fun parseQuery(query: String): Map<String, List<String>> {
            if (query.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, MutableList<String>>()
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val idx = pair.indexOf('=')
                val k = URLDecoder.decode(if (idx >= 0) pair.substring(0, idx) else pair, Charsets.UTF_8)
                val v = URLDecoder.decode(if (idx >= 0) pair.substring(idx + 1) else "", Charsets.UTF_8)
                out.getOrPut(k) { mutableListOf() }.add(v)
            }
            return out
        }

        private fun sendPlain(exchange: com.sun.net.httpserver.HttpExchange, code: Int, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.responseHeaders.set("Referrer-Policy", "no-referrer")
            exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        private fun sendCallbackHtml(exchange: com.sun.net.httpserver.HttpExchange) {
            val script = """history.replaceState(null, "", "/auth/complete");"""
            val hash = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8)),
            )
            val html = """<!doctype html><html lang="en"><meta charset="utf-8"><title>Return to dudan</title><style>body{font:17px system-ui;max-width:30rem;margin:18vh auto;padding:24px;color:#202123}h1{font-size:24px}</style><h1>Return to dudan</h1><p>Finishing your ChatGPT connection. You can close this tab.</p><script>$script</script></html>"""
            val bytes = html.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.responseHeaders.set("Referrer-Policy", "no-referrer")
            exchange.responseHeaders.set(
                "Content-Security-Policy",
                "default-src 'none'; script-src 'sha256-$hash'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'",
            )
            exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        private fun openSystemBrowser(url: String) {
            val os = System.getProperty("os.name").lowercase()
            val cmd = when {
                "win" in os -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
                "mac" in os -> listOf("open", url)
                else -> listOf("xdg-open", url)
            }
            ProcessBuilder(cmd).start()
        }

        /**
         * Returns true only when [stored] still represents the same active ChatGPT session as
         * [expected] (not signed out or replaced by another sign-in while a refresh was in flight).
         */
        fun matchesSessionForRefresh(stored: ChatGptAuth, expected: ChatGptAuth): Boolean =
            stored.isConnected &&
                stored.refreshToken == expected.refreshToken &&
                stored.subject == expected.subject
    }
}
