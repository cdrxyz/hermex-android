package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.network.bots.BotInboxClient
import com.uzairansar.hermex.core.network.bots.BotRoomClient
import com.uzairansar.hermex.core.network.bots.BotScreenClient
import com.uzairansar.hermex.data.secure.ServerRegistry
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/**
 * Bundles the shared [HermesConnection], [HermesGatewayPool], and all Direct Hermes
 * domain clients for a single configured Direct Hermes server.
 */
class HermesServerSession(
    val serverId: String,
    val connection: HermesConnection,
    val pool: HermesGatewayPool,
) {
    val sessions = HermesSessionsClient(pool)
    val cron = HermesCronClient(pool)
    val kanban = HermesKanbanClient(pool)
    val skills = HermesSkillsClient(pool)
    val memory = HermesMemoryClient(pool)
    val insights = HermesInsightsClient(pool)
    val workspace = HermesWorkspaceClient(pool)
    val git = HermesGitClient(pool)
    val updates = HermesUpdateClient(pool)
    val env = HermesEnvironmentClient(pool)
    val plugins = HermesPluginsClient(pool)
    val connectedApps = HermesConnectedAppsClient(pool)
    val multiplex = HermesMultiplexClient(pool)
    val audioAndMedia = HermesAudioAndMediaClient(pool)
    val bots = BotInboxClient(pool)
    val botRooms = BotRoomClient(pool)

    fun createConversation(target: HermesConversationTarget): HermesConversationEngine =
        HermesConversationEngine(pool = pool, initialTarget = target)

    fun createScreenClient(profile: String): BotScreenClient =
        BotScreenClient(pool = pool, profile = profile)

    fun close() {
        pool.closeAll()
        connection.resetSessionState()
    }
}

/**
 * Manages live [HermesServerSession] instances keyed by canonical server ID, ensuring
 * one shared [HermesConnection] and [HermesGatewayPool] per Direct Hermes host.
 */
class HermesConnectionManager(
    private val baseOkHttpClient: OkHttpClient,
    private val registry: ServerRegistry,
    private val onSignInRejected: (serverId: String, HermesFailure) -> Unit = { _, _ -> },
) {
    private val sessions = ConcurrentHashMap<String, HermesServerSession>()

    fun sessionFor(baseUrl: HttpUrl): HermesServerSession {
        val serverId = HermesAddress.canonicalServerId(baseUrl)
        return sessions.computeIfAbsent(serverId) { id ->
            val connection = HermesConnection(
                baseUrl = baseUrl,
                baseOkHttpClient = baseOkHttpClient,
                credentialsProvider = { registry.hermesCredentials(id) },
                credentialsUpdater = { updated -> registry.saveHermesCredentials(id, updated) },
                customHeadersProvider = { registry.customHeaders(id) },
                onSignInRejected = { failure -> onSignInRejected(id, failure) },
            )
            HermesServerSession(
                serverId = id,
                connection = connection,
                pool = HermesGatewayPool(connection),
            )
        }
    }

    fun existingSession(serverId: String): HermesServerSession? = sessions[serverId]

    fun evict(serverId: String) {
        sessions.remove(serverId)?.close()
    }

    fun disconnectAll() {
        sessions.values.forEach { it.pool.disconnectAll(markRecheck = true) }
    }

    suspend fun probeAllLiveness() {
        sessions.values.forEach { it.pool.probeAllLiveness() }
    }
}
