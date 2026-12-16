package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.network.CustomHeader
import com.uzairansar.hermex.core.network.HermesJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Ephemeral in-memory cookie jar scoped to a single [HermesConnection].
 * Password sign-in cookies live only in memory and are re-minted on 401 or relaunch.
 */
internal class EphemeralCookieJar : CookieJar {
    private val store = ConcurrentHashMap<String, List<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val key = "${url.scheme}://${url.host}:${url.port}"
        store.compute(key) { _, existing ->
            val map = linkedMapOf<String, Cookie>()
            existing.orEmpty().forEach { map[it.name] = it }
            cookies.forEach { cookie ->
                if (cookie.expiresAt <= System.currentTimeMillis() || cookie.value.isEmpty()) {
                    map.remove(cookie.name)
                } else {
                    map[cookie.name] = cookie
                }
            }
            map.values.toList()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val key = "${url.scheme}://${url.host}:${url.port}"
        return store[key].orEmpty().filter { it.expiresAt > now && it.matches(url) }
    }

    fun clear() {
        store.clear()
    }
}

/**
 * Single-flight HTTP + Auth + Topology + Ticket connection for a Direct Hermes host
 * (`hermes serve`, `hermes dashboard`, or gateway-hosted Hermes Webapp).
 *
 * Mirrors iOS `HermesConnection.swift`.
 */
class HermesConnection(
    val baseUrl: HttpUrl,
    private val baseOkHttpClient: OkHttpClient,
    private val credentialsProvider: () -> HermesServerCredentials?,
    private val credentialsUpdater: (HermesServerCredentials) -> Unit = {},
    private val customHeadersProvider: () -> List<CustomHeader> = { emptyList() },
    private val onSignInRejected: (HermesFailure) -> Unit = {},
) {
    enum class Deadline(val callTimeoutSeconds: Long, val readTimeoutSeconds: Long) {
        STANDARD(30, 15),
        PROVISIONING(180, 120),
        TRANSFER(0, 60),
    }

    private val cookieJar = EphemeralCookieJar()

    /**
     * The connection's in-memory session cookie jar. Shared with the legacy REST client for
     * this server so gateway REST calls carry the same sign-in cookies as the RPC/WS path
     * (password cookies stay in memory; nothing is persisted).
     */
    val sessionCookieJar: CookieJar get() = cookieJar
    private val signInMutex = Mutex()
    private val platformNoteProfiles = ConcurrentHashMap.newKeySet<String>()
    val unavailableMethods: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var isSignedIn: Boolean = false

    @Volatile
    private var rechecksShape: Boolean = false

    @Volatile
    private var accessToken: String? = null

    @Volatile
    private var pageSessionToken: String? = null

    @Volatile
    var topology: HermesTopology? = null
        private set

    private val standardClient: OkHttpClient by lazy { buildClient(Deadline.STANDARD, withCookies = true) }
    private val provisioningClient: OkHttpClient by lazy { buildClient(Deadline.PROVISIONING, withCookies = true) }
    private val transferClient: OkHttpClient by lazy { buildClient(Deadline.TRANSFER, withCookies = true) }
    private val publicClient: OkHttpClient by lazy { buildClient(Deadline.STANDARD, withCookies = false) }

    val webSocketOkHttpClient: OkHttpClient
        get() = baseOkHttpClient.newBuilder()
            .cookieJar(cookieJar)
            .followRedirects(false)
            .followSslRedirects(false)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(0, TimeUnit.MILLISECONDS)
            .build()

    fun markShapeNeedsRecheck() {
        rechecksShape = true
    }

    fun resetSessionState() {
        isSignedIn = false
        rechecksShape = true
        accessToken = null
        pageSessionToken = null
        cookieJar.clear()
        platformNoteProfiles.clear()
    }

    fun currentPageToken(): String? = pageSessionToken

    fun currentCustomHeaders(forBrowserSignIn: Boolean = false): List<CustomHeader> =
        HermesHeaders.filterSafe(customHeadersProvider(), forBrowserSignIn = forBrowserSignIn)

    /**
     * Ensures this connection is authenticated against the Hermes host.
     * Enforces version gate (`>= 0.21.3`), TOFU `install_id`, topology detection
     * (Legacy Dashboard vs Relayed Dashboard vs Gateway Webapp), and all 3 auth modes.
     */
    suspend fun signIn(force: Boolean = false): HermesTopology = signInMutex.withLock {
        val currentCreds = credentialsProvider()
            ?: throw HermesFailure.Unauthorized("No credentials configured for this Hermes host.")

        if (isSignedIn && !force && !rechecksShape) {
            topology?.let { return@withLock it }
        }

        val probe = probe(baseUrl, baseOkHttpClient, currentCustomHeaders(currentCreds.authMode == HermesAuthMode.BROWSER_PKCE))
        val publicTopology = when (probe) {
            is HermesProbeResult.HermesDetected -> probe.topology
            is HermesProbeResult.InvalidHostHeader -> throw HermesFailure.InvalidHostHeader(probe.detail)
            is HermesProbeResult.AccessProxyBlocked -> throw HermesFailure.AccessProxyBlocked(probe.statusCode)
            is HermesProbeResult.NotHermes -> throw HermesFailure.Transport(probe.reason ?: "Host did not answer as a Hermes server.")
        }

        // Check if topology shape changed since last sign-in
        val previous = topology
        val shapeChanged = previous != null && (
            previous.relaysSessions != publicTopology.relaysSessions ||
                (previous.publicInstallId != null) != (publicTopology.publicInstallId != null)
            )
        rechecksShape = false

        if (isSignedIn && !force && !shapeChanged) {
            topology = publicTopology.copy(
                signedInInstallId = previous?.signedInInstallId ?: publicTopology.publicInstallId,
                servesWebapp = previous?.servesWebapp ?: false,
            )
            return@withLock topology!!
        }

        // Enforce version gate before login
        if (!HermesCompatibility.supportsMinimum(publicTopology.version)) {
            throw HermesFailure.Outdated(publicTopology.version.orEmpty())
        }

        // Enforce host TOFU before login on dashboards (where public status returns install_id)
        val expectedInstallId = currentCreds.installId?.takeIf { it.isNotBlank() }
        val publicInstallId = publicTopology.publicInstallId?.takeIf { it.isNotBlank() }
        if (expectedInstallId != null && publicInstallId != null && expectedInstallId != publicInstallId) {
            throw HermesFailure.DifferentHost(expectedInstallId, publicInstallId)
        }

        // Detect auth mode drift
        val savedOpen = currentCreds.authMode == HermesAuthMode.OPEN
        if (savedOpen && publicTopology.authRequired) {
            val failure = HermesFailure.SignInChanged(nowRequiresAuth = true)
            onSignInRejected(failure)
            throw failure
        }
        if (!savedOpen && !publicTopology.authRequired) {
            val failure = HermesFailure.SignInChanged(nowRequiresAuth = false)
            onSignInRejected(failure)
            throw failure
        }

        // Perform mode-specific sign-in
        cookieJar.clear()
        accessToken = null
        pageSessionToken = null
        var updatedCreds = currentCreds

        when (currentCreds.authMode) {
            HermesAuthMode.PASSWORD -> {
                val password = currentCreds.password?.takeIf { it.isNotEmpty() }
                    ?: throw HermesFailure.Unauthorized("Enter your Hermes password.")
                val payload = buildJsonObject {
                    put("provider", "basic")
                    put("username", currentCreds.username.orEmpty())
                    put("password", password)
                }
                val loginResp = executeRaw(
                    method = "POST",
                    relativePath = "/auth/password-login",
                    bodyJson = payload,
                    deadline = Deadline.STANDARD,
                    authenticated = false,
                    client = standardClient,
                )
                if (loginResp.code == 401 || loginResp.code == 403) {
                    val failure = HermesFailure.Unauthorized("Incorrect password.")
                    onSignInRejected(failure)
                    throw failure
                }
                if (!loginResp.isSuccessful) {
                    throw HermesFailure.Http(loginResp.code, extractErrorDetail(loginResp.bodyText) ?: "Sign in failed (HTTP ${loginResp.code}).", loginResp.bodyText)
                }
                val me = executeJson(
                    method = "GET",
                    relativePath = "/api/auth/me",
                    deadline = Deadline.STANDARD,
                    authenticated = true,
                    retryOn401 = false,
                ).jsonObject
                val provider = me["provider"]?.jsonPrimitive?.contentOrNull
                if (provider != null && provider != "basic") {
                    throw HermesFailure.Unauthorized("Unexpected sign-in provider: $provider")
                }
            }

            HermesAuthMode.OPEN -> {
                val rootResp = executeRaw(
                    method = "GET",
                    relativePath = "/",
                    deadline = Deadline.STANDARD,
                    authenticated = false,
                    client = standardClient,
                )
                if (!rootResp.isSuccessful) {
                    throw HermesFailure.Http(rootResp.code, "Could not load Hermes host page (HTTP ${rootResp.code}).", rootResp.bodyText)
                }
                val tokenMatch = PAGE_TOKEN_REGEX.find(rootResp.bodyText)
                if (tokenMatch == null) {
                    if (GATEWAY_OPEN_REGEX.containsMatchIn(rootResp.bodyText)) {
                        throw HermesFailure.GatewayListener()
                    }
                    throw HermesFailure.Transport("Hermes page did not provide a session token.")
                }
                pageSessionToken = tokenMatch.groupValues[1]
                // Verify token works via /api/profiles/active
                executeRaw(
                    method = "GET",
                    relativePath = "/api/profiles/active",
                    deadline = Deadline.STANDARD,
                    authenticated = true,
                    client = standardClient,
                ).also { verifyResp ->
                    if (verifyResp.code == 401 || verifyResp.code == 403) {
                        pageSessionToken = null
                        val failure = HermesFailure.Unauthorized("Open session token was rejected.")
                        onSignInRejected(failure)
                        throw failure
                    }
                    if (!verifyResp.isSuccessful) {
                        throw HermesFailure.Http(verifyResp.code, "Could not verify open Hermes session (HTTP ${verifyResp.code}).", verifyResp.bodyText)
                    }
                }
            }

            HermesAuthMode.BROWSER_PKCE -> {
                val refreshToken = currentCreds.oauthRefreshToken?.takeIf { it.isNotBlank() }
                    ?: run {
                        val failure = HermesFailure.SignInExpired()
                        onSignInRejected(failure)
                        throw failure
                    }
                val provider = currentCreds.oauthProvider.orEmpty()
                val refreshBody = buildJsonObject {
                    put("refresh_token", refreshToken)
                    if (provider.isNotBlank()) put("provider", provider)
                }
                val refreshResp = executeRaw(
                    method = "POST",
                    relativePath = "/auth/native/refresh",
                    bodyJson = refreshBody,
                    deadline = Deadline.STANDARD,
                    authenticated = false,
                    client = standardClient,
                )
                if (refreshResp.code == 401 || refreshResp.code == 403) {
                    val failure = HermesFailure.SignInExpired()
                    onSignInRejected(failure)
                    throw failure
                }
                if (!refreshResp.isSuccessful) {
                    throw HermesFailure.Http(refreshResp.code, extractErrorDetail(refreshResp.bodyText) ?: "Browser session refresh failed (HTTP ${refreshResp.code}).", refreshResp.bodyText)
                }
                val json = HermesJson.parseToJsonElement(refreshResp.bodyText).jsonObject
                val newAccess = json["access_token"]?.jsonPrimitive?.contentOrNull
                    ?: throw HermesFailure.SignInExpired()
                val rotatedRefresh = json["refresh_token"]?.jsonPrimitive?.contentOrNull
                if (!rotatedRefresh.isNullOrBlank() && rotatedRefresh != refreshToken) {
                    updatedCreds = updatedCreds.copy(oauthRefreshToken = rotatedRefresh)
                    credentialsUpdater(updatedCreds)
                }
                accessToken = newAccess
                val me = executeJson(
                    method = "GET",
                    relativePath = "/api/auth/me",
                    deadline = Deadline.STANDARD,
                    authenticated = true,
                    retryOn401 = false,
                ).jsonObject
                val meProvider = me["provider"]?.jsonPrimitive?.contentOrNull
                val meUserId = me["user_id"]?.jsonPrimitive?.contentOrNull
                if (provider.isNotBlank() && meProvider != null && meProvider != provider) {
                    throw HermesFailure.SignInExpired()
                }
                if (!currentCreds.oauthUserId.isNullOrBlank() && meUserId != null && meUserId != currentCreds.oauthUserId) {
                    throw HermesFailure.SignInExpired()
                }
            }
        }

        // Signed-in GET /api/status detects Gateway Webapp (install_id omitted publicly, present signed-in)
        val signedInStatus = runCatching {
            executeJson(
                method = "GET",
                relativePath = "/api/status",
                deadline = Deadline.STANDARD,
                authenticated = true,
                retryOn401 = false,
            ).jsonObject
        }.getOrNull()

        val signedInInstallId = signedInStatus?.get("install_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val servesWebapp = publicInstallId == null && signedInInstallId != null
        val effectiveInstallId = signedInInstallId ?: publicInstallId

        if (expectedInstallId != null && effectiveInstallId != null && expectedInstallId != effectiveInstallId) {
            throw HermesFailure.DifferentHost(expectedInstallId, effectiveInstallId)
        }

        val finalTopology = publicTopology.copy(
            signedInInstallId = signedInInstallId,
            servesWebapp = servesWebapp,
            version = signedInStatus?.get("version")?.jsonPrimitive?.contentOrNull ?: publicTopology.version,
            multiplexStandaloneReason = signedInStatus?.get("multiplex_standalone_reason")?.jsonPrimitive?.contentOrNull,
            parkedProfiles = signedInStatus?.get("parked_profiles")?.let(::parseStringArray).orEmpty(),
            profiles = signedInStatus?.get("profiles")?.let(::parseStringArray).orEmpty(),
        )

        val nextCreds = updatedCreds.copy(
            installId = effectiveInstallId ?: updatedCreds.installId,
            serverVersion = finalTopology.version ?: updatedCreds.serverVersion,
            gatewayKind = finalTopology.gatewayKind,
        )
        if (nextCreds != updatedCreds) {
            credentialsUpdater(nextCreds)
        }

        topology = finalTopology
        isSignedIn = true
        platformNoteProfiles.clear()
        finalTopology
    }

    /**
     * Exchanges an authorization code from [HermesBrowserSignIn] for tokens via `POST /auth/native/token`.
     */
    suspend fun exchangePkceCode(
        code: String,
        codeVerifier: String,
    ): PkceTokenResult {
        val body = buildJsonObject {
            put("code", code)
            put("code_verifier", codeVerifier)
        }
        val resp = executeRaw(
            method = "POST",
            relativePath = "/auth/native/token",
            bodyJson = body,
            deadline = Deadline.STANDARD,
            authenticated = false,
            client = standardClient,
        )
        if (!resp.isSuccessful) {
            throw HermesFailure.BrowserSignInFailed(
                extractErrorDetail(resp.bodyText) ?: "Could not complete browser sign-in (HTTP ${resp.code}).",
            )
        }
        val obj = HermesJson.parseToJsonElement(resp.bodyText).jsonObject
        val access = obj["access_token"]?.jsonPrimitive?.contentOrNull
            ?: throw HermesFailure.BrowserSignInFailed("Server did not return an access token.")
        val refresh = obj["refresh_token"]?.jsonPrimitive?.contentOrNull
            ?: throw HermesFailure.BrowserSignInFailed("Server did not return a refresh token.")
        val provider = obj["provider"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val userId = obj["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        accessToken = access
        return PkceTokenResult(
            accessToken = access,
            refreshToken = refresh,
            provider = provider,
            userId = userId,
        )
    }

    data class PkceTokenResult(
        val accessToken: String,
        val refreshToken: String,
        val provider: String,
        val userId: String,
    )

    /**
     * Mints a single-use WebSocket ticket for either the shared socket or a profile-scoped Webapp socket.
     */
    suspend fun mintWebSocketTicket(profile: String? = null): String {
        val currentTopology = signIn()
        if (!currentTopology.authRequired) {
            // Open mode uses pageSessionToken query param instead of WS ticket; verify token is fresh.
            return pageSessionToken ?: run {
                signIn(force = true)
                pageSessionToken ?: throw HermesFailure.Unauthorized("Open session token unavailable.")
            }
        }
        val useWebappProfileTicket = currentTopology.servesWebapp && !profile.isNullOrBlank()
        val path = "/api/auth/ws-ticket"
        val resolvedPath = if (useWebappProfileTicket) "/api/webapp/socket-ticket" else path
        val query = if (useWebappProfileTicket) {
            mapOf("socket" to "gateway", "profile" to profile)
        } else {
            emptyMap()
        }
        val response = postJson(
            relativePath = resolvedPath,
            body = buildJsonObject {},
            queryParameters = query,
        ).jsonObject
        return response["ticket"]?.jsonPrimitive?.contentOrNull
            ?: throw HermesFailure.Transport("Server did not return a WebSocket ticket.")
    }

    /**
     * Ensures `platform_hints.gui.append` is set on the host profile once per sign-in.
     */
    suspend fun keepPlatformNote(profile: String?) {
        val normalizedProfile = profile?.trim().orEmpty()
        if (!platformNoteProfiles.add(normalizedProfile)) return
        runCatching {
            val query = if (normalizedProfile.isNotEmpty()) mapOf("profile" to normalizedProfile) else emptyMap()
            val config = getJson("/api/config", query).jsonObject
            val existing = config["platform_hints"]?.jsonObject
                ?.get("gui")?.jsonObject
                ?.get("append")?.jsonPrimitive?.contentOrNull
            if (existing != PLATFORM_NOTE) {
                val update = buildJsonObject {
                    put("config", buildJsonObject {
                        put("platform_hints", buildJsonObject {
                            put("gui", buildJsonObject {
                                put("append", PLATFORM_NOTE)
                            })
                        })
                    })
                }
                putJson("/api/config", update, query)
            }
        }.onFailure {
            platformNoteProfiles.remove(normalizedProfile)
        }
    }

    suspend fun getJson(
        relativePath: String,
        queryParameters: Map<String, String?> = emptyMap(),
        deadline: Deadline = Deadline.STANDARD,
    ): JsonElement = executeJson("GET", relativePath, queryParameters, null, deadline, authenticated = true, retryOn401 = true)

    suspend fun postJson(
        relativePath: String,
        body: JsonElement? = null,
        queryParameters: Map<String, String?> = emptyMap(),
        deadline: Deadline = Deadline.STANDARD,
    ): JsonElement = executeJson("POST", relativePath, queryParameters, body, deadline, authenticated = true, retryOn401 = true)

    suspend fun putJson(
        relativePath: String,
        body: JsonElement,
        queryParameters: Map<String, String?> = emptyMap(),
        deadline: Deadline = Deadline.STANDARD,
    ): JsonElement = executeJson("PUT", relativePath, queryParameters, body, deadline, authenticated = true, retryOn401 = true)

    suspend fun patchJson(
        relativePath: String,
        body: JsonElement,
        queryParameters: Map<String, String?> = emptyMap(),
        deadline: Deadline = Deadline.STANDARD,
    ): JsonElement = executeJson("PATCH", relativePath, queryParameters, body, deadline, authenticated = true, retryOn401 = true)

    suspend fun deleteJson(
        relativePath: String,
        body: JsonElement? = null,
        queryParameters: Map<String, String?> = emptyMap(),
        deadline: Deadline = Deadline.STANDARD,
    ): JsonElement = executeJson("DELETE", relativePath, queryParameters, body, deadline, authenticated = true, retryOn401 = true)

    suspend fun getPublicJson(
        relativePath: String,
        queryParameters: Map<String, String?> = emptyMap(),
        deadline: Deadline = Deadline.STANDARD,
    ): JsonElement = executeJson("GET", relativePath, queryParameters, null, deadline, authenticated = false, retryOn401 = false)

    suspend fun downloadBytes(
        relativePath: String,
        queryParameters: Map<String, String?> = emptyMap(),
        maxBytes: Long? = null,
        deadline: Deadline = Deadline.TRANSFER,
    ): DownloadedBinary {
        if (!isSignedIn) signIn()
        return downloadBytesOnce(relativePath, queryParameters, maxBytes, deadline, retryOn401 = true)
    }

    data class DownloadedBinary(
        val bytes: ByteArray,
        val contentType: String?,
        val contentDisposition: String?,
    )

    private suspend fun downloadBytesOnce(
        relativePath: String,
        queryParameters: Map<String, String?>,
        maxBytes: Long?,
        deadline: Deadline,
        retryOn401: Boolean,
    ): DownloadedBinary = withContext(Dispatchers.IO) {
        val url = HermesAddress.resolveUrl(baseUrl, relativePath, queryParameters)
        val req = buildRequest("GET", url, body = null, authenticated = true)
        val client = clientFor(deadline)
        client.newCall(req).execute().use { response ->
            if (response.code == 401 && retryOn401) {
                isSignedIn = false
                signIn(force = true)
                return@withContext downloadBytesOnce(relativePath, queryParameters, maxBytes, deadline, retryOn401 = false)
            }
            if (response.code in 300..399) {
                throw HermesFailure.AccessProxyBlocked(response.code)
            }
            if (!response.isSuccessful) {
                val errBody = response.body?.string().orEmpty()
                throw HermesFailure.Http(response.code, extractErrorDetail(errBody) ?: "Download failed (HTTP ${response.code}).", errBody)
            }
            val body = response.body ?: throw HermesFailure.Transport("Empty download response.")
            val bytes = if (maxBytes != null) {
                val stream = body.byteStream()
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        throw HermesFailure.Http(413, "File exceeds the ${maxBytes / (1024 * 1024)} MB preview limit.")
                    }
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            } else {
                body.bytes()
            }
            DownloadedBinary(
                bytes = bytes,
                contentType = response.header("Content-Type"),
                contentDisposition = response.header("Content-Disposition"),
            )
        }
    }

    private suspend fun executeJson(
        method: String,
        relativePath: String,
        queryParameters: Map<String, String?> = emptyMap(),
        bodyJson: JsonElement? = null,
        deadline: Deadline,
        authenticated: Boolean,
        retryOn401: Boolean,
    ): JsonElement {
        if (authenticated && !isSignedIn && retryOn401) {
            signIn()
        }
        val raw = executeRaw(
            method = method,
            relativePath = relativePath,
            queryParameters = queryParameters,
            bodyJson = bodyJson,
            deadline = deadline,
            authenticated = authenticated,
            client = if (authenticated) clientFor(deadline) else publicClient,
        )
        if (raw.code == 401 && authenticated && retryOn401) {
            isSignedIn = false
            signIn(force = true)
            return executeJson(method, relativePath, queryParameters, bodyJson, deadline, authenticated = true, retryOn401 = false)
        }
        if (raw.code == 401) {
            val failure = HermesFailure.Unauthorized(extractErrorDetail(raw.bodyText) ?: "Authentication required.")
            if (authenticated) onSignInRejected(failure)
            throw failure
        }
        if (raw.code in 300..399) {
            throw HermesFailure.AccessProxyBlocked(raw.code)
        }
        if (!raw.isSuccessful) {
            throw HermesFailure.Http(
                statusCode = raw.code,
                detail = extractErrorDetail(raw.bodyText) ?: "Request failed (HTTP ${raw.code}).",
                body = raw.bodyText,
            )
        }
        val text = raw.bodyText.trim()
        if (text.isEmpty()) return JsonObject(emptyMap())
        return runCatching { HermesJson.parseToJsonElement(text) }
            .getOrElse { error ->
                throw HermesFailure.Transport("Unexpected non-JSON response from Hermes host.", error)
            }
    }

    private data class RawResponse(
        val code: Int,
        val isSuccessful: Boolean,
        val bodyText: String,
        val locationHeader: String?,
        val contentType: String?,
    )

    private suspend fun executeRaw(
        method: String,
        relativePath: String,
        queryParameters: Map<String, String?> = emptyMap(),
        bodyJson: JsonElement? = null,
        deadline: Deadline,
        authenticated: Boolean,
        client: OkHttpClient,
    ): RawResponse = withContext(Dispatchers.IO) {
        val url = HermesAddress.resolveUrl(baseUrl, relativePath, queryParameters)
        val body: RequestBody? = when {
            bodyJson != null -> HermesJson.encodeToString(JsonElement.serializer(), bodyJson).toRequestBody(JSON_MEDIA_TYPE)
            method == "POST" || method == "PUT" || method == "PATCH" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        var currentUrl = url
        var redirects = 0
        while (true) {
            val sameOrigin = HermesAddress.isSameOrigin(baseUrl, currentUrl)
            val request = buildRequest(method, currentUrl, body, authenticated = authenticated && sameOrigin)
            val response: Response = try {
                client.newCall(request).execute()
            } catch (error: IOException) {
                throw HermesFailure.Transport(error.message ?: "Could not reach Hermes host.", error)
            }
            response.use { resp ->
                if (resp.code in 301..308 && redirects < 3) {
                    val location = resp.header("Location")
                    val nextUrl = location?.let { currentUrl.resolve(it) }
                    if (nextUrl != null && HermesAddress.isSameOrigin(baseUrl, nextUrl) && method == "GET") {
                        currentUrl = nextUrl
                        redirects += 1
                        return@use
                    }
                    return@withContext RawResponse(
                        code = resp.code,
                        isSuccessful = false,
                        bodyText = resp.body?.string().orEmpty(),
                        locationHeader = location,
                        contentType = resp.header("Content-Type"),
                    )
                }
                return@withContext RawResponse(
                    code = resp.code,
                    isSuccessful = resp.isSuccessful,
                    bodyText = resp.body?.string().orEmpty(),
                    locationHeader = resp.header("Location"),
                    contentType = resp.header("Content-Type"),
                )
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }

    private fun buildRequest(
        method: String,
        url: HttpUrl,
        body: RequestBody?,
        authenticated: Boolean,
    ): Request {
        val creds = credentialsProvider()
        val forBrowser = creds?.authMode == HermesAuthMode.BROWSER_PKCE
        val builder = Request.Builder().url(url).method(method, body)
        if (HermesAddress.isSameOrigin(baseUrl, url)) {
            currentCustomHeaders(forBrowserSignIn = forBrowser).forEach { header ->
                builder.header(header.name, header.value)
            }
            if (authenticated) {
                when (creds?.authMode) {
                    HermesAuthMode.BROWSER_PKCE -> {
                        accessToken?.takeIf { it.isNotBlank() }?.let {
                            builder.header("Authorization", "Bearer $it")
                        }
                    }
                    HermesAuthMode.OPEN -> {
                        pageSessionToken?.takeIf { it.isNotBlank() }?.let {
                            builder.header("X-Hermes-Session-Token", it)
                        }
                    }
                    HermesAuthMode.PASSWORD, null -> Unit
                }
            }
        }
        return builder.build()
    }

    private fun clientFor(deadline: Deadline): OkHttpClient = when (deadline) {
        Deadline.STANDARD -> standardClient
        Deadline.PROVISIONING -> provisioningClient
        Deadline.TRANSFER -> transferClient
    }

    private fun buildClient(deadline: Deadline, withCookies: Boolean): OkHttpClient =
        baseOkHttpClient.newBuilder()
            .cookieJar(if (withCookies) cookieJar else CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .readTimeout(deadline.readTimeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(deadline.callTimeoutSeconds, TimeUnit.SECONDS)
            .build()

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PAGE_TOKEN_REGEX = Regex("""__HERMES_SESSION_TOKEN__\s*=\s*"([^"\\]+)"""")
        private val GATEWAY_OPEN_REGEX = Regex("""__HERMES_AUTH_REQUIRED__\s*=\s*false""")
        const val PLATFORM_NOTE =
            "You are answering inside Hermex on Android. Keep responses crisp, scannable, and mobile-friendly when appropriate."

        /**
         * Public address-first probe (`GET <base>/api/status` without cookies).
         * Matches iOS `OnboardingViewModel.detectHermes`.
         */
        suspend fun probe(
            baseUrl: HttpUrl,
            baseOkHttpClient: OkHttpClient,
            customHeaders: List<CustomHeader> = emptyList(),
        ): HermesProbeResult = withContext(Dispatchers.IO) {
            val client = baseOkHttpClient.newBuilder()
                .cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false)
                .followSslRedirects(false)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()

            val url = HermesAddress.resolveUrl(baseUrl, "/api/status")
            val requestBuilder = Request.Builder().url(url).get()
            HermesHeaders.filterSafe(customHeaders).forEach { header ->
                requestBuilder.header(header.name, header.value)
            }

            val response = try {
                client.newCall(requestBuilder.build()).execute()
            } catch (error: IOException) {
                return@withContext HermesProbeResult.NotHermes(error.message)
            }

            response.use { resp ->
                val body = resp.body?.string().orEmpty()
                val contentType = resp.header("Content-Type").orEmpty()

                if (resp.code == 400) {
                    val detail = extractErrorDetail(body).orEmpty()
                    if (detail.startsWith("Invalid Host header", ignoreCase = true)) {
                        return@withContext HermesProbeResult.InvalidHostHeader(detail)
                    }
                }

                if (resp.code in 300..399) {
                    val location = resp.header("Location")
                    val nextUrl = location?.let { url.resolve(it) }
                    if (nextUrl == null || !HermesAddress.isSameOrigin(baseUrl, nextUrl)) {
                        return@withContext HermesProbeResult.AccessProxyBlocked(resp.code, "Redirected to access proxy.")
                    }
                    return@withContext HermesProbeResult.AccessProxyBlocked(resp.code, "Unexpected redirect ($location).")
                }

                if (resp.code == 401 && !contentType.contains("json", ignoreCase = true)) {
                    return@withContext HermesProbeResult.AccessProxyBlocked(resp.code, "Access proxy authentication required.")
                }

                if (resp.code != 200) {
                    return@withContext HermesProbeResult.NotHermes("HTTP ${resp.code}")
                }

                val parsed = runCatching { HermesJson.parseToJsonElement(body).jsonObject }.getOrNull()
                    ?: return@withContext HermesProbeResult.NotHermes("Non-JSON /api/status response.")

                val authRequired = parsed["auth_required"]?.jsonPrimitive?.booleanOrNull
                    ?: return@withContext HermesProbeResult.NotHermes("Missing auth_required field.")

                val offered = parseOfferedSignInMethods(authRequired, parsed)
                val publicInstallId = parsed["install_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val relaysSessions = parsed["session_relay"] is JsonObject
                val version = parsed["version"]?.jsonPrimitive?.contentOrNull

                HermesProbeResult.HermesDetected(
                    HermesTopology(
                        authRequired = authRequired,
                        version = version,
                        publicInstallId = publicInstallId,
                        relaysSessions = relaysSessions,
                        servesWebapp = false,
                        offeredSignInMethods = offered,
                        multiplexStandaloneReason = parsed["multiplex_standalone_reason"]?.jsonPrimitive?.contentOrNull,
                        parkedProfiles = parsed["parked_profiles"]?.let(::parseStringArray).orEmpty(),
                        profiles = parsed["profiles"]?.let(::parseStringArray).orEmpty(),
                    ),
                )
            }
        }

        internal fun parseOfferedSignInMethods(
            authRequired: Boolean,
            status: JsonObject,
        ): List<HermesSignInMethod> {
            if (!authRequired) return listOf(HermesSignInMethod.OPEN)
            val providers = status["auth_providers"]?.let(::parseStringArray).orEmpty()
            val flows = status["auth_flows"]?.let(::parseStringArray).orEmpty()
            val methods = mutableListOf<HermesSignInMethod>()
            if ("basic" in providers) methods += HermesSignInMethod.PASSWORD
            if ("native_pkce" in flows) methods += HermesSignInMethod.BROWSER_PKCE
            if (methods.isEmpty()) methods += HermesSignInMethod.PASSWORD
            return methods
        }

        internal fun parseStringArray(element: JsonElement): List<String> =
            (element as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

        internal fun extractErrorDetail(body: String): String? {
            if (body.isBlank()) return null
            val obj = runCatching { HermesJson.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val detail = obj["detail"]
            return when (detail) {
                is JsonPrimitive -> detail.contentOrNull
                is JsonObject -> detail["error"]?.jsonPrimitive?.contentOrNull
                    ?: detail["message"]?.jsonPrimitive?.contentOrNull
                else -> obj["error"]?.jsonPrimitive?.contentOrNull
                    ?: obj["message"]?.jsonPrimitive?.contentOrNull
            }?.takeIf { it.isNotBlank() }
        }
    }
}
