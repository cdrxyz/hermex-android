package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.network.ApiError
import com.uzairansar.hermex.core.network.CustomHeader
import com.uzairansar.hermex.core.network.HermesApiClient
import com.uzairansar.hermex.core.network.PersistentCookieJar
import com.uzairansar.hermex.core.network.hermes.HermesAddress
import com.uzairansar.hermex.core.network.hermes.HermesAuthMode
import com.uzairansar.hermex.core.network.hermes.HermesBrowserSignIn
import com.uzairansar.hermex.core.network.hermes.HermesConnection
import com.uzairansar.hermex.core.network.hermes.HermesConnectionManager
import com.uzairansar.hermex.core.network.hermes.HermesFailure
import com.uzairansar.hermex.core.network.hermes.HermesGatewayClient
import com.uzairansar.hermex.core.network.hermes.HermesHeaders
import com.uzairansar.hermex.core.network.hermes.HermesProbeResult
import com.uzairansar.hermex.core.network.hermes.HermesServerCredentials
import com.uzairansar.hermex.core.network.hermes.HermesTopology
import com.uzairansar.hermex.core.network.hermes.ServerKind
import com.uzairansar.hermex.core.network.isPrivateNetworkHost
import com.uzairansar.hermex.core.network.requireAllowedServerTransport
import com.uzairansar.hermex.data.secure.ServerAccount
import com.uzairansar.hermex.data.secure.ServerRegistry
import okhttp3.OkHttpClient
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap

sealed interface AuthState {
    data object Unconfigured : AuthState
    data class LoggedOut(val server: okhttp3.HttpUrl) : AuthState
    data class LoggedIn(val server: okhttp3.HttpUrl, val account: ServerAccount) : AuthState
}

sealed interface ServerProbeResult {
    data class DirectHermes(
        val url: okhttp3.HttpUrl,
        val topology: HermesTopology,
    ) : ServerProbeResult

    data class LegacyWebUi(
        val url: okhttp3.HttpUrl,
        val authStatus: com.uzairansar.hermex.core.model.AuthStatusResponse,
    ) : ServerProbeResult
}

class AuthRepository(
    private val registry: ServerRegistry,
    private val clientFactory: (okhttp3.HttpUrl) -> HermesApiClient,
    private val probeClientFactory: (okhttp3.HttpUrl, List<CustomHeader>) -> HermesApiClient = { url, _ -> clientFactory(url) },
    private val cookieJar: PersistentCookieJar,
    private val clearCachedServer: suspend (String) -> Unit = {},
    private val okHttpClient: OkHttpClient? = null,
    private val hermesConnectionManager: HermesConnectionManager? = null,
) {
    private val authGenerations = ConcurrentHashMap<String, AtomicLong>()
    private val accountSelectionGeneration = AtomicLong()
    private val authMutationLocks = ConcurrentHashMap<String, Mutex>()
    private val restoredSessionValidationMutex = Mutex()
    @Volatile private var didValidateRestoredSession = false
    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<AuthState> = _state

    val servers = registry.snapshot

    suspend fun testConnection(
        serverUrlString: String,
        customHeaders: List<CustomHeader> = emptyList(),
    ): com.uzairansar.hermex.core.model.AuthStatusResponse {
        val url = normalizeServerUrl(serverUrlString)
        val client = probeClientFactory(url, customHeaders)
        return testConnection(client)
    }

    /**
     * Address-first unified server probe matching iOS `OnboardingViewModel.detectHermes`:
     * 1. Probes `GET <base>/api/status` for Direct Hermes (`hermes serve`, `hermes dashboard`, or Webapp).
     * 2. Stops immediately on `InvalidHostHeader` or `AccessProxyBlocked` (never falls back to webui).
     * 3. If not Hermes and URL has a subpath prefix, fails cleanly (webui is root-only).
     * 4. Otherwise falls back to legacy `hermes-webui` (`GET /health` + `GET /api/auth/status`).
     *
     * When [expectedKind] is set (Connect screen toggle), only that server family is probed:
     * an unreachable host then fails after one timeout cycle instead of two, with a message
     * that names the selected family and suggests switching.
     */
    suspend fun probeServer(
        serverUrlString: String,
        customHeaders: List<CustomHeader> = emptyList(),
        expectedKind: ServerKind? = null,
    ): ServerProbeResult {
        val hermesUrl = HermesAddress.parse(serverUrlString)
        val validatedHeaders = HermesHeaders.validate(customHeaders)
        val http = okHttpClient
        if (http != null && expectedKind != ServerKind.WEBUI) {
            when (val probe = HermesConnection.probe(hermesUrl, http, validatedHeaders)) {
                is HermesProbeResult.HermesDetected -> return ServerProbeResult.DirectHermes(hermesUrl, probe.topology)
                is HermesProbeResult.InvalidHostHeader -> throw HermesFailure.InvalidHostHeader(probe.detail)
                is HermesProbeResult.AccessProxyBlocked -> throw HermesFailure.AccessProxyBlocked(probe.statusCode)
                is HermesProbeResult.NotHermes -> {
                    if (expectedKind == ServerKind.HERMES) {
                        throw IllegalStateException(NO_HERMES_GATEWAY_MESSAGE)
                    }
                    if (HermesAddress.hasSubpathPrefix(hermesUrl)) {
                        throw IllegalStateException("Could not reach a Hermes server at ${hermesUrl}. Legacy hermes-webui does not support URL path prefixes.")
                    }
                }
            }
        }
        if (expectedKind == ServerKind.HERMES) {
            throw IllegalStateException("Direct Hermes connections require an HTTP client.")
        }
        val legacyUrl = normalizeServerUrl(serverUrlString)
        val status = try {
            testConnection(probeClientFactory(legacyUrl, customHeaders))
        } catch (error: Throwable) {
            if (expectedKind == ServerKind.WEBUI) {
                throw IllegalStateException(NO_WEBUI_MESSAGE, error)
            }
            throw error
        }
        return ServerProbeResult.LegacyWebUi(legacyUrl, status)
    }

    suspend fun configureDirectHermes(
        serverUrlString: String,
        authMode: HermesAuthMode,
        username: String = "",
        password: String = "",
        customHeaders: List<CustomHeader> = emptyList(),
        openBrowserForPkce: (suspend (authorizeUrl: String) -> Unit)? = null,
        displayName: String? = null,
        initials: String? = null,
        headerLogoColorHex: String? = null,
    ): ServerAccount {
        val http = okHttpClient
            ?: throw IllegalStateException("Direct Hermes connections require an HTTP client.")
        val url = HermesAddress.parse(serverUrlString)
        val validatedHeaders = HermesHeaders.validate(
            customHeaders,
            forBrowserSignIn = authMode == HermesAuthMode.BROWSER_PKCE,
        )
        val generation = advanceAuthGeneration(url)
        return withAuthMutation(url) {
            ensureCurrentAuthGeneration(url, generation)
            val serverId = ServerRegistry.normalizedId(url)
            val existingCreds = registry.hermesCredentials(serverId)
            val connectionId = existingCreds?.connectionId ?: UUID.randomUUID().toString()

            var workingCreds = HermesServerCredentials(
                connectionId = connectionId,
                authMode = authMode,
                username = username.trim().takeIf { it.isNotEmpty() },
                password = password.takeIf { authMode == HermesAuthMode.PASSWORD && it.isNotEmpty() },
                installId = existingCreds?.installId,
            )

            val tempConn = HermesConnection(
                baseUrl = url,
                baseOkHttpClient = http,
                credentialsProvider = { workingCreds },
                credentialsUpdater = { updated -> workingCreds = updated },
                customHeadersProvider = { validatedHeaders },
            )

            if (authMode == HermesAuthMode.BROWSER_PKCE) {
                val launcher = openBrowserForPkce
                    ?: throw IllegalStateException("Browser sign-in launcher is unavailable.")
                val authCode = HermesBrowserSignIn().authorize(url, launcher)
                val tokens = tempConn.exchangePkceCode(authCode.code, authCode.codeVerifier)
                workingCreds = workingCreds.copy(
                    oauthProvider = tokens.provider,
                    oauthUserId = tokens.userId,
                    oauthRefreshToken = tokens.refreshToken,
                )
            }

            // Verify sign-in + topology + TOFU + version gate
            tempConn.signIn(force = true)

            // Verify at least one gateway WebSocket handshake succeeds before persisting
            val verifySocket = HermesGatewayClient(tempConn, profileScope = null)
            try {
                verifySocket.connect()
            } finally {
                verifySocket.close()
            }

            ensureCurrentAuthGeneration(url, generation)
            runCatching { clearCachedServer(url.toString()) }
            ensureCurrentAuthGeneration(url, generation)
            accountSelectionGeneration.incrementAndGet()
            hermesConnectionManager?.evict(serverId)

            val account = withSecureStorage {
                registry.activate(
                    url = url,
                    displayName = displayName,
                    initials = initials,
                    headerLogoColorHex = headerLogoColorHex,
                    customHeaders = validatedHeaders,
                    loggedOut = false,
                    kind = ServerKind.HERMES,
                    hermesCredentials = workingCreds,
                )
            }
            _state.value = AuthState.LoggedIn(url, account)
            account
        }
    }

    private suspend fun testConnection(
        client: HermesApiClient,
    ): com.uzairansar.hermex.core.model.AuthStatusResponse {
        val health = client.health()
        if (health.status != "ok") throw ApiError.Http(200, "Unexpected health status.")
        return client.authStatus()
    }

    suspend fun configure(
        serverUrlString: String,
        password: String,
        customHeaders: List<CustomHeader> = emptyList(),
        username: String = "",
        expectedKind: ServerKind? = null,
    ) {
        // Auto-detect Direct Hermes hosts first when an OkHttpClient is available.
        // With expectedKind = WEBUI the direct probe is skipped entirely; with HERMES a
        // non-gateway response fails immediately instead of falling back to legacy webui.
        if (okHttpClient != null && expectedKind != ServerKind.WEBUI) {
            val hermesUrl = runCatching { HermesAddress.parse(serverUrlString) }.getOrNull()
            if (hermesUrl != null) {
                val validated = HermesHeaders.validate(customHeaders)
                when (val probe = HermesConnection.probe(hermesUrl, okHttpClient, validated)) {
                    is HermesProbeResult.HermesDetected -> {
                        val mode = if (probe.topology.authRequired) HermesAuthMode.PASSWORD else HermesAuthMode.OPEN
                        configureDirectHermes(
                            serverUrlString = serverUrlString,
                            authMode = mode,
                            username = username,
                            password = password,
                            customHeaders = validated,
                        )
                        return
                    }
                    is HermesProbeResult.InvalidHostHeader -> throw HermesFailure.InvalidHostHeader(probe.detail)
                    is HermesProbeResult.AccessProxyBlocked -> throw HermesFailure.AccessProxyBlocked(probe.statusCode)
                    is HermesProbeResult.NotHermes -> {
                        if (expectedKind == ServerKind.HERMES) {
                            throw IllegalStateException(NO_HERMES_GATEWAY_MESSAGE)
                        }
                        if (HermesAddress.hasSubpathPrefix(hermesUrl)) {
                            throw IllegalStateException("Could not reach a Hermes server at $hermesUrl.")
                        }
                    }
                }
            }
        }
        if (expectedKind == ServerKind.HERMES) {
            throw IllegalStateException("Direct Hermes connections require an HTTP client.")
        }
        val url = normalizeServerUrl(serverUrlString)
        val generation = advanceAuthGeneration(url)
        withAuthMutation(url) {
            ensureCurrentAuthGeneration(url, generation)
            val client = probeClientFactory(url, customHeaders)
            try {
                val status = testConnection(client)
                if (status.authEnabled == true) {
                    if (status.passwordAuthEnabled == false) {
                        throw IllegalStateException("This server signs in with passkeys, which Hermex doesn't support yet.")
                    }
                    if (password.isBlank()) throw IllegalArgumentException("Enter the server password.")
                    val login = client.login(password)
                    if (login.ok != true) throw ApiError.Unauthorized
                }
                ensureCurrentAuthGeneration(url, generation)
                clearCacheAfterAuthentication(url, client)
                ensureCurrentAuthGeneration(url, generation)
                accountSelectionGeneration.incrementAndGet()
                val account = withSecureStorage {
                    registry.activate(url, customHeaders = customHeaders, loggedOut = false)
                }
                _state.value = AuthState.LoggedIn(url, account)
            } catch (error: Throwable) {
                discardSupersededCookies(url, generation)
                throw error
            }
        }
    }

    suspend fun addServer(
        serverUrlString: String,
        password: String,
        customHeaders: List<CustomHeader> = emptyList(),
        displayName: String? = null,
        initials: String? = null,
        headerLogoColorHex: String? = null,
    ): AddServerResult {
        val url = normalizeServerUrl(serverUrlString)
        val generation = advanceAuthGeneration(url)
        return withAuthMutation(url) {
            ensureCurrentAuthGeneration(url, generation)
            val serverId = ServerRegistry.normalizedId(url)
            if (registry.snapshot.value.servers.any { it.id == serverId }) {
                throw IllegalArgumentException("This server is already configured.")
            }
            val client = probeClientFactory(url, customHeaders)
            try {
                val status = testConnection(client)
                if (status.authEnabled == true) {
                    if (status.passwordAuthEnabled == false) {
                        throw IllegalStateException("This server signs in with passkeys, which Hermex doesn't support yet.")
                    }
                    if (password.isBlank()) return@withAuthMutation AddServerResult.NeedsPassword
                    val login = client.login(password)
                    if (login.ok != true) throw ApiError.Unauthorized
                }
                ensureCurrentAuthGeneration(url, generation)
                clearCacheAfterAuthentication(url, client)
                ensureCurrentAuthGeneration(url, generation)
                accountSelectionGeneration.incrementAndGet()
                val account = withSecureStorage {
                    registry.activate(
                        url = url,
                        displayName = displayName,
                        initials = initials,
                        headerLogoColorHex = headerLogoColorHex,
                        customHeaders = customHeaders,
                        loggedOut = false,
                    )
                }
                _state.value = AuthState.LoggedIn(url, account)
                AddServerResult.Added(account)
            } catch (error: Throwable) {
                discardSupersededCookies(url, generation)
                throw error
            }
        }
    }

    suspend fun activate(id: String) {
        val selectionGeneration = accountSelectionGeneration.incrementAndGet()
        registry.snapshot.value.servers.firstOrNull { it.id == id }
            ?.urlString
            ?.let { runCatching { it.toHttpUrl() }.getOrNull() }
            ?.let(::advanceAuthGeneration)
        val restored = withSecureStorage {
            if (accountSelectionGeneration.get() != selectionGeneration) return@withSecureStorage restoreState()
            registry.setActive(id)
            restoreState()
        }
        if (accountSelectionGeneration.get() == selectionGeneration) _state.value = restored
    }

    fun customHeaders(serverId: String): List<CustomHeader> =
        registry.customHeaders(serverId)

    suspend fun saveCustomHeaders(serverId: String, headers: List<CustomHeader>) =
        withSecureStorage { registry.saveCustomHeaders(serverId, headers) }

    suspend fun updateServerIdentity(
        account: ServerAccount,
        displayName: String,
        initials: String,
        headerLogoColorHex: String,
    ): ServerAccount? {
        val updated = withSecureStorage {
            registry.update(
                account.copy(
                    displayName = displayName,
                    initials = initials,
                    headerLogoColorHex = headerLogoColorHex,
                ),
            )
        } ?: return null
        _state.value = withSecureStorage(::restoreState)
        return updated
    }

    suspend fun logout() {
        val loggedIn = _state.value as? AuthState.LoggedIn ?: return
        val server = loggedIn.server
        val generation = advanceAuthGeneration(server)
        withAuthMutation(server) {
            if (currentAuthGeneration(server) != generation) return@withAuthMutation
            if (loggedIn.account.kind == ServerKind.HERMES) {
                hermesConnectionManager?.evict(loggedIn.account.id)
                withContext(NonCancellable) {
                    if (currentAuthGeneration(server) == generation) {
                        markLoggedOut(server)
                    }
                }
                return@withAuthMutation
            }
            val client = clientFactory(server)
            var cancellation: CancellationException? = null
            try {
                client.logout()
            } catch (error: CancellationException) {
                cancellation = error
            } catch (_: Throwable) {
                // Local sign-out must still complete if the server is unavailable.
            }
            withContext(NonCancellable) {
                if (currentAuthGeneration(server) == generation) {
                    markLoggedOut(server)
                } else {
                    // No newer cookie mutation can run until this origin lock is released.
                    cookieJar.clear(server)
                }
            }
            cancellation?.let { throw it }
        }
    }

    suspend fun forget(id: String) {
        val account = registry.snapshot.value.servers.firstOrNull { it.id == id }
        val url = account?.let { runCatching { it.urlString.toHttpUrl() }.getOrNull() }
        if (url == null) {
            _state.value = withSecureStorage {
                registry.remove(id)
                restoreState()
            }
            return
        }
        withContext(NonCancellable + Dispatchers.IO) {
            withAuthMutation(url) {
                // Keep the configured account and its session intact if durable cache cleanup fails.
                hermesConnectionManager?.evict(id)
                clearCachedServer(url.toString())
                advanceAuthGeneration(url)
                cookieJar.whileClearing(url) { cookieMutation ->
                    registry.remove(id, cookieMutation)
                }
                _state.value = restoreState()
            }
        }
        currentCoroutineContext().ensureActive()
    }

    suspend fun validateRestoredSession(): Boolean {
        val restored = _state.value as? AuthState.LoggedIn ?: return false
        val generation = currentAuthGeneration(restored.server)
        if (restored.account.kind == ServerKind.HERMES) {
            val manager = hermesConnectionManager ?: return true
            return try {
                manager.sessionFor(restored.server).connection.signIn()
                true
            } catch (error: HermesFailure) {
                when (error) {
                    is HermesFailure.Unauthorized,
                    is HermesFailure.SignInExpired,
                    is HermesFailure.SignInChanged,
                    is HermesFailure.DifferentHost,
                    -> {
                        invalidateRestoredSession(restored.server, generation)
                        false
                    }
                    else -> true // Preserve offline access on transient transport errors
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                true
            }
        }
        val status = try {
            clientFactory(restored.server).authStatus()
        } catch (_: ApiError.Unauthorized) {
            invalidateRestoredSession(restored.server, generation)
            return false
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Preserve offline access when the server cannot be reached.
            return true
        }

        if (status.authEnabled != true || status.loggedIn == true) return true
        invalidateRestoredSession(restored.server, generation)
        return false
    }

    val restoredSessionValidationComplete: Boolean
        get() = didValidateRestoredSession || _state.value !is AuthState.LoggedIn

    suspend fun validateRestoredSessionOnce(): Boolean = restoredSessionValidationMutex.withLock {
        if (didValidateRestoredSession) return@withLock _state.value is AuthState.LoggedIn
        val valid = validateRestoredSession()
        didValidateRestoredSession = true
        valid
    }

    fun currentAuthGeneration(server: okhttp3.HttpUrl): Long = authGeneration(server).get()

    suspend fun handleUnauthorized(server: okhttp3.HttpUrl, requestGeneration: Long) {
        if (currentAuthGeneration(server) != requestGeneration) return
        val active = _state.value as? AuthState.LoggedIn ?: return
        if (ServerRegistry.normalizedId(active.server) != ServerRegistry.normalizedId(server)) return
        invalidateRestoredSession(active.server, requestGeneration)
    }

    private suspend fun invalidateRestoredSession(server: okhttp3.HttpUrl, expectedGeneration: Long) {
        if (!authGeneration(server).compareAndSet(expectedGeneration, expectedGeneration + 1)) return
        withAuthMutation(server) {
            withContext(NonCancellable) {
                markLoggedOut(server)
            }
        }
    }

    private suspend fun markLoggedOut(server: okhttp3.HttpUrl) {
        val serverId = ServerRegistry.normalizedId(server)
        val active = withSecureStorage {
            cookieJar.whileClearing(server) { cookieMutation ->
                registry.setLoggedOut(serverId, true, cookieMutation)
            }
            registry.activeServer()
        }
        runCatching { clearCachedServer(server.toString()) }
        if (active?.id == serverId) {
            _state.value = AuthState.LoggedOut(server)
        }
    }

    private suspend fun clearCacheAfterAuthentication(url: okhttp3.HttpUrl, client: HermesApiClient) {
        try {
            clearCachedServer(url.toString())
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    client.logout()
                } catch (_: Throwable) {
                    // The local cookie is the final rollback authority.
                }
                cookieJar.clear(url)
            }
            throw error
        }
    }

    private fun ensureCurrentAuthGeneration(server: okhttp3.HttpUrl, expectedGeneration: Long) {
        check(currentAuthGeneration(server) == expectedGeneration) {
            "Authentication was superseded by another account change."
        }
    }

    private suspend fun discardSupersededCookies(server: okhttp3.HttpUrl, expectedGeneration: Long) {
        if (currentAuthGeneration(server) != expectedGeneration) withSecureStorage { cookieJar.clear(server) }
    }

    private suspend fun <T> withAuthMutation(server: okhttp3.HttpUrl, block: suspend () -> T): T =
        authMutationLock(server).withLock { block() }

    private suspend fun <T> withSecureStorage(block: () -> T): T =
        withContext(Dispatchers.IO) { block() }

    private fun authMutationLock(server: okhttp3.HttpUrl): Mutex =
        authMutationLocks.getOrPut(ServerRegistry.normalizedId(server)) { Mutex() }

    private fun restoreState(): AuthState {
        val account = registry.activeServer() ?: return AuthState.Unconfigured
        val url = runCatching { account.urlString.toHttpUrl() }.getOrNull() ?: return AuthState.Unconfigured
        return if (registry.isLoggedOut(account.id)) AuthState.LoggedOut(url) else AuthState.LoggedIn(url, account)
    }

    private fun advanceAuthGeneration(server: okhttp3.HttpUrl): Long = authGeneration(server).incrementAndGet()

    private fun authGeneration(server: okhttp3.HttpUrl): AtomicLong =
        authGenerations.getOrPut(ServerRegistry.normalizedId(server)) { AtomicLong(0) }

    companion object {
        const val NO_HERMES_GATEWAY_MESSAGE =
            "No Hermes gateway at this address. Check the host and port, or switch to Hermes WebUI."
        const val NO_WEBUI_MESSAGE =
            "No Hermes WebUI at this address. Check the host and port, or switch to Hermes."

        fun normalizeServerUrl(input: String): okhttp3.HttpUrl {
            val trimmed = input.trim()
            val withScheme = if (trimmed.contains("://")) {
                trimmed
            } else {
                "${defaultScheme(trimmed)}://$trimmed"
            }
            val parsed = withScheme.toHttpUrl()
            val normalized = parsed.newBuilder()
                .host(normalizedHost(parsed.host))
                .encodedPath("/")
                .encodedQuery(null)
                .fragment(null)
                .build()
            requireAllowedServerTransport(normalized)
            return normalized
        }

        private fun normalizedHost(host: String): String =
            if (host.startsWith("www.webui.", ignoreCase = true)) host.drop(4) else host

        private fun defaultScheme(schemalessServer: String): String {
            val host = runCatching { "http://$schemalessServer".toHttpUrl().host.lowercase() }.getOrNull()
            return if (host != null && shouldDefaultToPlainHttp(host)) "http" else "https"
        }

        private fun shouldDefaultToPlainHttp(host: String): Boolean {
            if (host.endsWith(".test")) return false
            return isPrivateNetworkHost(host)
        }
    }
}

sealed interface AddServerResult {
    data class Added(val account: ServerAccount) : AddServerResult
    data object NeedsPassword : AddServerResult
}
