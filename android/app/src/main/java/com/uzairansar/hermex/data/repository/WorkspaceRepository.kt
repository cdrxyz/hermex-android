package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.model.DirectoryListResponse
import com.uzairansar.hermex.core.model.FileResponse
import com.uzairansar.hermex.core.model.WorkspaceRoot
import com.uzairansar.hermex.core.model.WorkspaceMutationResponse
import com.uzairansar.hermex.core.network.HermesApiClient
import com.uzairansar.hermex.core.network.hermes.HermesRpc
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class WorkspaceRepository(
    private val client: HermesApiClient,
    private val hermesSession: HermesServerSession? = null,
    private val sessionCwdResolver: suspend (sessionId: String) -> String? = { null },
) {
    suspend fun workspaces(): List<WorkspaceRoot> {
        val hermes = hermesSession
        if (hermes != null) {
            return hermes.sessions.loadProjects().mapNotNull { proj ->
                val name = proj.name ?: return@mapNotNull null
                WorkspaceRoot(path = name, name = name)
            }
        }
        val response = client.workspaces()
        return response.workspaces ?: response.roots.orEmpty()
    }

    suspend fun suggestions(prefix: String): List<String> {
        val hermes = hermesSession
        if (hermes != null) {
            val rpc = HermesRpc(hermes.pool.shared(), hermes.connection)
            val resp = rpc.completePath(word = prefix.ifBlank { "." })
            return (resp["items"] as? JsonArray)?.mapNotNull { elem ->
                (elem as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
            }.orEmpty()
        }
        return client.workspaceSuggestions(prefix).suggestions.orEmpty()
    }

    suspend fun add(path: String, name: String?, create: Boolean?): WorkspaceMutationResponse {
        val hermes = hermesSession
        if (hermes != null) {
            hermes.sessions.createProject(name = name ?: path.substringAfterLast('/'), folder = path)
            return WorkspaceMutationResponse(ok = true)
        }
        return client.addWorkspace(path, name, create)
    }

    suspend fun remove(path: String): WorkspaceMutationResponse =
        if (hermesSession != null) WorkspaceMutationResponse(ok = true) else client.removeWorkspace(path)

    suspend fun rename(path: String, name: String): WorkspaceMutationResponse =
        if (hermesSession != null) WorkspaceMutationResponse(ok = true) else client.renameWorkspace(path, name)

    suspend fun reorder(paths: List<String>): WorkspaceMutationResponse =
        if (hermesSession != null) WorkspaceMutationResponse(ok = true) else client.reorderWorkspaces(paths)

    suspend fun list(sessionId: String, path: String?): DirectoryListResponse {
        val hermes = hermesSession ?: return client.directoryList(sessionId, path)
        val cwd = sessionCwdResolver(sessionId)
            ?: return DirectoryListResponse(path = path.orEmpty(), entries = emptyList(), error = "Workspace directory unavailable.")
        return hermes.workspace.listDirectory(cwd, path)
    }

    suspend fun file(sessionId: String, path: String): FileResponse {
        val hermes = hermesSession ?: return client.file(sessionId, path)
        val cwd = sessionCwdResolver(sessionId)
            ?: return FileResponse(path = path, error = "Workspace directory unavailable.")
        return hermes.workspace.readTextFile(cwd, path)
    }

    suspend fun rawFile(sessionId: String, path: String): ByteArray {
        val hermes = hermesSession ?: return client.rawFile(sessionId, path)
        val cwd = sessionCwdResolver(sessionId) ?: ""
        val target = if (cwd.isNotBlank()) com.uzairansar.hermex.core.network.hermes.HermesWorkspaceClient.resolveChildPath(cwd, path) else path
        return hermes.workspace.downloadFile(target).bytes
    }

    suspend fun searchFiles(sessionId: String, query: String): List<String> {
        val hermes = hermesSession ?: return emptyList()
        val cwd = sessionCwdResolver(sessionId) ?: return emptyList()
        return hermes.workspace.searchWorkspaceFiles(cwd, query)
    }
}
