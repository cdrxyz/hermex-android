package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.model.NewSessionRequest
import com.uzairansar.hermex.core.model.ProjectMutationResponse
import com.uzairansar.hermex.core.model.ProjectSummary
import com.uzairansar.hermex.core.model.SessionBranchResponse
import com.uzairansar.hermex.core.model.SessionClearResponse
import com.uzairansar.hermex.core.model.SessionDetail
import com.uzairansar.hermex.core.model.SessionExportFile
import com.uzairansar.hermex.core.model.SessionExportFormat
import com.uzairansar.hermex.core.model.SessionMutationResponse
import com.uzairansar.hermex.core.model.SessionSummary
import com.uzairansar.hermex.core.model.SessionUsageResponse
import com.uzairansar.hermex.core.model.isConfirmedMutation
import com.uzairansar.hermex.core.network.HermesApiClient
import com.uzairansar.hermex.core.network.ApiError
import com.uzairansar.hermex.core.network.hermes.HermesFailure
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.data.db.CacheDao
import com.uzairansar.hermex.data.db.CachedSessionEntity
import com.uzairansar.hermex.data.db.ServerCacheOwnership
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

data class SessionPage(
    val sessions: List<SessionSummary>,
    val archivedCount: Int? = null,
)

data class SessionDuplicateResult(
    val session: SessionSummary? = null,
    val errorMessage: String? = null,
)

class SessionRepository(
    private val client: HermesApiClient,
    private val cacheDao: CacheDao,
    private val cacheOwnership: ServerCacheOwnership,
    private val exportDirectoryProvider: (() -> File)? = null,
    private val hermesSession: HermesServerSession? = null,
) {
    private val serverUrl = client.baseUrl.toString()

    suspend fun loadCachedSessions(includeArchived: Boolean = false): SessionPage? =
        loadCachedSessions(
            includeArchived = includeArchived,
            now = System.currentTimeMillis(),
            cacheGeneration = cacheOwnership.generation(serverUrl),
        )

    suspend fun loadSessions(includeArchived: Boolean = false): ResultState<SessionPage> {
        val cacheGeneration = cacheOwnership.generation(serverUrl)
        val now = System.currentTimeMillis()
        return try {
            val hermes = hermesSession
            if (hermes != null) {
                val page = hermes.sessions.listSessions(includeArchived = includeArchived)
                val entities = page.sessions.mapNotNull { CachedSessionEntity.from(serverUrl, it, now) }
                cacheOwnership.writeIfCurrent(serverUrl, cacheGeneration) {
                    if (entities.isNotEmpty()) cacheDao.upsertSessions(entities)
                    cacheDao.maintenance(now)
                }
                return ResultState.Data(SessionPage(page.sessions, page.archivedCount))
            }
            val response = client.sessions(
                includeArchived = includeArchived,
                archivedLimit = ARCHIVED_SYNC_LIMIT.takeIf { includeArchived },
            )
            val allSessions = response.sessions.orEmpty()
            val sessions = allSessions.filter { includeArchived || it.archived != true }
            val entities = allSessions.mapNotNull { CachedSessionEntity.from(serverUrl, it, now) }
            val archivedReturned = allSessions.count { it.archived == true }
            val authoritative = includeArchived && response.archivedCount?.let { archivedReturned >= it } == true
            cacheOwnership.writeIfCurrent(serverUrl, cacheGeneration) {
                if (includeArchived) {
                    cacheDao.replaceSessions(serverUrl, entities, now, authoritative)
                } else {
                    if (entities.isNotEmpty()) cacheDao.upsertSessions(entities)
                    cacheDao.maintenance(now)
                }
            }
            ResultState.Data(SessionPage(sessions, response.archivedCount))
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (error is ApiError.Unauthorized) return ResultState.Error(error.userMessage(), error)
            if (!error.isCacheFallbackEligible()) return ResultState.Error(error.userMessage(), error)
            val cached = loadCachedSessions(includeArchived, now, cacheGeneration)
                ?: return ResultState.Error(error.userMessage(), error)
            ResultState.Data(cached, fromCache = true)
        }
    }

    suspend fun searchSessions(query: String, content: Boolean = true, depth: Int = 5): SessionPage {
        hermesSession?.let {
            val found = it.sessions.searchSessions(query = query)
            return SessionPage(found, found.size)
        }
        val response = client.searchSessions(query, content, depth)
        return SessionPage(response.sessions.orEmpty(), response.count)
    }

    suspend fun loadProjects(): List<ProjectSummary> =
        hermesSession?.sessions?.loadProjects() ?: client.projects().projects.orEmpty()
    suspend fun createProject(name: String, color: String?): ProjectMutationResponse =
        hermesSession?.sessions?.createProject(name = name, folder = name, color = color) ?: client.createProject(name, color)
    suspend fun renameProject(projectId: String, name: String, color: String?): ProjectMutationResponse =
        hermesSession?.sessions?.updateProject(id = projectId, name = name, color = color) ?: client.renameProject(projectId, name, color)
    suspend fun deleteProject(projectId: String): ProjectMutationResponse {
        val hermes = hermesSession
        return if (hermes != null) {
            hermes.sessions.deleteProject(projectId)
            ProjectMutationResponse(ok = true)
        } else {
            client.deleteProject(projectId)
        }
    }

    suspend fun createSession(profile: String? = null): SessionMutationResponse {
        val hermes = hermesSession
        if (hermes != null) {
            val gw = hermes.pool.forProfile(profile)
            val created = com.uzairansar.hermex.core.network.hermes.HermesRpc(gw, hermes.connection)
                .sessionCreate(profile = profile)
            val key = created["stored_session_id"]?.let { (it as? JsonPrimitive)?.content }
                ?: created["session_id"]?.let { (it as? JsonPrimitive)?.content }
            return SessionMutationResponse(
                ok = key != null,
                session = key?.let { SessionSummary(sessionId = it, profile = profile) },
            )
        }
        return client.newSession(NewSessionRequest(profile = profile?.trim()?.takeIf { it.isNotBlank() }))
    }

    suspend fun usage(sessionId: String): SessionUsageResponse = client.sessionUsage(sessionId)

    suspend fun rename(sessionId: String, title: String): SessionMutationResponse {
        val cacheGeneration = cacheOwnership.generation(serverUrl)
        val response = hermesSession?.sessions?.patchSessionMetadata(sessionId, null, "title", JsonPrimitive(title))
            ?: client.renameSession(sessionId, title)
        if (response.isConfirmedMutation()) {
            cacheOwnership.writeIfCurrent(serverUrl, cacheGeneration) {
                cacheDao.updateSessionTitle(serverUrl, sessionId, title)
            }
        }
        return response
    }

    suspend fun clear(sessionId: String): SessionClearResponse {
        val response = client.clearSession(sessionId)
        if (response.isConfirmedMutation()) {
            cacheOwnership.invalidateAndClear(serverUrl) {
                cacheDao.deleteCachedSessionMessages(serverUrl, sessionId)
            }
        }
        return response
    }

    suspend fun delete(sessionId: String): SessionMutationResponse {
        val response = hermesSession?.sessions?.deleteSession(sessionId) ?: client.deleteSession(sessionId)
        if (response.isConfirmedMutation()) {
            cacheOwnership.invalidateAndClear(serverUrl) {
                cacheDao.purgeSession(serverUrl, sessionId)
            }
        }
        return response
    }

    suspend fun pin(sessionId: String, pinned: Boolean): SessionMutationResponse {
        val cacheGeneration = cacheOwnership.generation(serverUrl)
        val response = hermesSession?.sessions?.patchSessionMetadata(sessionId, null, "pinned", JsonPrimitive(pinned))
            ?: client.pinSession(sessionId, pinned)
        if (response.isConfirmedMutation()) {
            cacheOwnership.writeIfCurrent(serverUrl, cacheGeneration) {
                cacheDao.updateSessionPinned(serverUrl, sessionId, pinned)
            }
        }
        return response
    }

    suspend fun archive(sessionId: String, archived: Boolean): SessionMutationResponse {
        val cacheGeneration = cacheOwnership.generation(serverUrl)
        val response = hermesSession?.sessions?.patchSessionMetadata(sessionId, null, "archived", JsonPrimitive(archived))
            ?: client.archiveSession(sessionId, archived)
        if (response.isConfirmedMutation()) {
            cacheOwnership.writeIfCurrent(serverUrl, cacheGeneration) {
                cacheDao.updateSessionArchived(serverUrl, sessionId, archived)
            }
        }
        return response
    }

    suspend fun move(sessionId: String, projectId: String?): SessionMutationResponse {
        val cacheGeneration = cacheOwnership.generation(serverUrl)
        val response = if (hermesSession != null && !projectId.isNullOrBlank()) {
            hermesSession.sessions.moveSessionWorkspace(sessionId, projectId)
        } else {
            client.moveSession(sessionId, projectId)
        }
        if (response.isConfirmedMutation()) {
            cacheOwnership.writeIfCurrent(serverUrl, cacheGeneration) {
                cacheDao.updateSessionProject(serverUrl, sessionId, projectId)
            }
        }
        return response
    }
    suspend fun branch(sessionId: String, title: String? = null): SessionBranchResponse =
        hermesSession?.sessions?.branchSession(sessionId, title = title) ?: client.branchSession(sessionId, title = title)
    suspend fun duplicate(sessionId: String, title: String): SessionDuplicateResult {
        hermesSession?.let {
            val dup = it.sessions.duplicateSession(sessionId, title)
            return SessionDuplicateResult(session = dup)
        }
        val response = client.branchSession(sessionId, title = title)
        val duplicateId = response.sessionId?.takeIf { it.isNotBlank() }
            ?: return SessionDuplicateResult(
                errorMessage = response.error ?: "The server did not return the duplicated session ID.",
            )
        val duplicate = client.session(duplicateId, includeMessages = false, limit = null).session
            ?: return SessionDuplicateResult(errorMessage = "The server did not return the duplicated session.")
        return SessionDuplicateResult(session = duplicate.toSummary())
    }

    suspend fun exportSession(sessionId: String, format: SessionExportFormat, fallbackTitle: String?): SessionExportFile =
        client.exportSession(sessionId, format, fallbackTitle, exportDirectoryProvider?.invoke())

    private suspend fun loadCachedSessions(
        includeArchived: Boolean,
        now: Long,
        cacheGeneration: Long,
    ): SessionPage? = cacheOwnership.readIfCurrent(serverUrl, cacheGeneration) {
        val allSessions = cacheDao.cachedSessions(serverUrl, now, includeArchived = true).map { it.toSummary() }
        if (allSessions.isEmpty()) {
            null
        } else {
            SessionPage(
                sessions = allSessions.filter { includeArchived || it.archived != true },
                archivedCount = allSessions.count { it.archived == true },
            )
        }
    }
}

private const val ARCHIVED_SYNC_LIMIT = 2_000

private fun Throwable.isCacheFallbackEligible(): Boolean = when (this) {
    is ApiError.Network -> true
    is ApiError.Http -> statusCode in setOf(408, 502, 503, 504)
    is HermesFailure.Transport -> true
    is HermesFailure.Http -> statusCode in setOf(408, 502, 503, 504)
    else -> false
}

private fun SessionDetail.toSummary(): SessionSummary = SessionSummary(
    sessionId = sessionId,
    title = title,
    workspace = workspace,
    model = model,
    modelProvider = modelProvider,
    messageCount = messageCount ?: messages?.size,
    createdAt = createdAt,
    updatedAt = updatedAt,
    lastMessageAt = lastMessageAt,
    pinned = pinned,
    archived = archived,
    projectId = projectId,
    profile = profile,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    estimatedCost = estimatedCost,
    activeStreamId = activeStreamId,
    isStreaming = isStreaming,
    isCliSession = isCliSession,
    sourceTag = sourceTag,
    rawSource = rawSource,
    sessionSource = sessionSource,
    sourceLabel = sourceLabel,
    parentSessionId = parentSessionId,
    relationshipType = relationshipType,
    readOnly = readOnly,
    isReadOnly = isReadOnly,
)
