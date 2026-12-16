package com.uzairansar.hermex

import android.app.Application
import com.uzairansar.hermex.core.network.HermesApiClient
import com.uzairansar.hermex.core.network.HttpKanbanEventStreamingClient
import com.uzairansar.hermex.core.network.PersistentCookieJar
import com.uzairansar.hermex.core.network.SseStreamClient
import com.uzairansar.hermex.core.network.hermes.HermesConnectionManager
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.core.network.hermes.ServerKind
import com.uzairansar.hermex.data.db.HermexDatabase
import com.uzairansar.hermex.data.db.ServerCacheOwnership
import com.uzairansar.hermex.data.preferences.LocalSettingsRepository
import com.uzairansar.hermex.data.repository.AuthRepository
import com.uzairansar.hermex.data.repository.CacheMaintenanceRepository
import com.uzairansar.hermex.data.repository.ChatRepository
import com.uzairansar.hermex.data.repository.GitRepository
import com.uzairansar.hermex.data.repository.KanbanBrowseDataSource
import com.uzairansar.hermex.data.repository.KanbanRepository
import com.uzairansar.hermex.data.repository.PanelsRepository
import com.uzairansar.hermex.data.repository.SessionRepository
import com.uzairansar.hermex.data.repository.WorkspaceRepository
import com.uzairansar.hermex.data.secure.AndroidSecretStore
import com.uzairansar.hermex.data.secure.ServerRegistry
import com.uzairansar.hermex.data.secure.UnavailableSecretStore
import com.uzairansar.hermex.data.share.SharedDraftStore
import com.uzairansar.hermex.ui.chat.StreamRecoveryService
import com.uzairansar.hermex.ui.createExportDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class HermexApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        AppVisibilityTracker.register(this)
        container = AppContainer(this)
    }

    suspend fun resetSecureStorage(): Result<Unit> {
        val replacement = withContext(Dispatchers.IO) {
            runCatching {
                AndroidSecretStore.reset(this@HermexApplication)
                AppContainer(this@HermexApplication)
            }
        }
        replacement.onSuccess { container = it }
        return replacement.map { }
    }
}

class AppContainer(private val application: Application) {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val secretStoreResult = runCatching { AndroidSecretStore(application) }
    private val secretStore = secretStoreResult.getOrElse(::UnavailableSecretStore)
    val registry = ServerRegistry(secretStore)
    val secureStorageFailure: Throwable? = secretStoreResult.exceptionOrNull() ?: registry.loadFailure
    val localSettingsRepository = LocalSettingsRepository(application)
    val sharedDraftStore = SharedDraftStore(application)
    private val cookieJar = PersistentCookieJar(secretStore)
    private val okHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val database = HermexDatabase.create(application)
    private val cacheOwnership = ServerCacheOwnership()
    val cacheMaintenanceRepository = CacheMaintenanceRepository(database.cacheDao(), cacheOwnership)

    val hermesConnectionManager = HermesConnectionManager(
        baseOkHttpClient = okHttpClient,
        registry = registry,
        onSignInRejected = { serverId, _ ->
            val account = registry.snapshot.value.servers.firstOrNull { it.id == serverId }
            val url = account?.urlString?.let { runCatching { okhttp3.HttpUrl.Companion.run { it.toHttpUrl() } }.getOrNull() }
            if (url != null) {
                val gen = authRepository.currentAuthGeneration(url)
                applicationScope.launch { authRepository.handleUnauthorized(url, gen) }
            }
        },
    )

    val authRepository: AuthRepository = AuthRepository(
        registry = registry,
        clientFactory = ::apiClient,
        probeClientFactory = { baseUrl, headers ->
            HermesApiClient(
                baseUrl = baseUrl,
                client = okHttpClient,
                customHeaders = { headers },
            )
        },
        cookieJar = cookieJar,
        clearCachedServer = { serverUrl ->
            StreamRecoveryService.clearServer(application, serverUrl)
            cacheOwnership.invalidateAndClear(serverUrl) { database.cacheDao().clearServer(serverUrl) }
        },
        okHttpClient = okHttpClient,
        hermesConnectionManager = hermesConnectionManager,
    )

    fun hermesSession(baseUrl: HttpUrl): HermesServerSession? =
        if (registry.serverKind(baseUrl) == ServerKind.HERMES) {
            hermesConnectionManager.sessionFor(baseUrl)
        } else {
            null
        }

    fun apiClient(baseUrl: HttpUrl): HermesApiClient {
        val authGeneration = authRepository.currentAuthGeneration(baseUrl)
        // Direct Hermes sign-in cookies live in the connection's in-memory jar; share it so
        // gateway REST calls authenticate like the RPC/WS path instead of arriving cookie-less.
        val directCookieJar = hermesSession(baseUrl)?.connection?.sessionCookieJar
        return HermesApiClient(
            baseUrl = baseUrl,
            client = okHttpClient,
            cookieJarOverride = directCookieJar,
            customHeaders = {
                val serverId = ServerRegistry.normalizedId(baseUrl)
                registry.customHeaders(serverId)
            },
            onUnauthorized = { server ->
                applicationScope.launch { authRepository.handleUnauthorized(server, authGeneration) }
            },
            onProfileChanged = { server, _ ->
                val serverUrl = server.toString()
                cacheOwnership.invalidateAndClear(serverUrl) { database.cacheDao().clearServer(serverUrl) }
            },
        )
    }

    fun sessionRepository(baseUrl: HttpUrl): SessionRepository =
        SessionRepository(
            apiClient(baseUrl),
            database.cacheDao(),
            cacheOwnership,
            exportDirectoryProvider = { application.createExportDirectory("session") },
            hermesSession = hermesSession(baseUrl),
        )

    fun chatRepository(baseUrl: HttpUrl): ChatRepository {
        val client = apiClient(baseUrl)
        val authGeneration = authRepository.currentAuthGeneration(baseUrl)
        return ChatRepository(
            client = client,
            cacheDao = database.cacheDao(),
            cacheOwnership = cacheOwnership,
            sse = SseStreamClient(
                baseUrl = baseUrl,
                client = okHttpClient,
                onUnauthorized = { server ->
                    applicationScope.launch { authRepository.handleUnauthorized(server, authGeneration) }
                },
                customHeaders = {
                    registry.customHeaders(ServerRegistry.normalizedId(baseUrl))
                },
            ),
            hermesSession = hermesSession(baseUrl),
        )
    }

    fun panelsRepository(baseUrl: HttpUrl): PanelsRepository =
        PanelsRepository(apiClient(baseUrl), hermesSession = hermesSession(baseUrl))

    fun workspaceRepository(baseUrl: HttpUrl): WorkspaceRepository =
        WorkspaceRepository(
            client = apiClient(baseUrl),
            hermesSession = hermesSession(baseUrl),
            sessionCwdResolver = { sessionId ->
                database.cacheDao()
                    .cachedSessions(baseUrl.toString(), System.currentTimeMillis(), includeArchived = true)
                    .firstOrNull { it.sessionId == sessionId }
                    ?.workspace
            },
        )

    fun kanbanRepository(baseUrl: HttpUrl): KanbanBrowseDataSource {
        hermesSession(baseUrl)?.let { return it.kanban }
        val authGeneration = authRepository.currentAuthGeneration(baseUrl)
        return KanbanRepository(
            client = apiClient(baseUrl),
            streamingClient = HttpKanbanEventStreamingClient(
                baseUrl = baseUrl,
                client = okHttpClient,
                onUnauthorized = { server ->
                    applicationScope.launch { authRepository.handleUnauthorized(server, authGeneration) }
                },
                customHeaders = {
                    registry.customHeaders(ServerRegistry.normalizedId(baseUrl))
                },
            ),
        )
    }

    fun gitRepository(baseUrl: HttpUrl): GitRepository =
        GitRepository(
            client = apiClient(baseUrl),
            hermesSession = hermesSession(baseUrl),
            sessionCwdResolver = { sessionId ->
                database.cacheDao()
                    .cachedSessions(baseUrl.toString(), System.currentTimeMillis(), includeArchived = true)
                    .firstOrNull { it.sessionId == sessionId }
                    ?.workspace
            },
        )
}
