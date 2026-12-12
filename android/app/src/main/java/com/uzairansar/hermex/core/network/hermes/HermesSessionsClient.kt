package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.model.ProjectMutationResponse
import com.uzairansar.hermex.core.model.ProjectSummary
import com.uzairansar.hermex.core.model.SessionBranchResponse
import com.uzairansar.hermex.core.model.SessionMutationResponse
import com.uzairansar.hermex.core.model.SessionSummary
import com.uzairansar.hermex.core.network.HermesJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Direct Hermes sessions, search, fenced metadata updates, export/import/duplicate,
 * branch/delete, projects (host folders), and live active-state client.
 *
 * Mirrors iOS `HermesSessionsClient` & `HermesREST` session routes.
 */
class HermesSessionsClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    data class ActiveSessionStatus(
        val runtimeId: String,
        val sessionKey: String,
        val status: String, // "waiting" | "working" | "starting" | "streaming" | "idle" | "resuming"
    )

    data class SessionsPageResult(
        val sessions: List<SessionSummary>,
        val total: Int,
        val archivedCount: Int? = null,
    )

    suspend fun listProfiles(): List<String> {
        val rpc = HermesRpc(pool.shared(), conn)
        val obj = rpc.profilesList(includeSessions = false)
        return obj["profiles"]?.jsonArray?.mapNotNull { elem ->
            (elem as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.orEmpty().ifEmpty { listOf("default") }
    }

    suspend fun activeProfile(): String {
        val resp = runCatching { conn.getJson("/api/profiles/active").jsonObject }.getOrNull()
        return resp?.get("current")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "default"
    }

    /**
     * Lists sessions for a single profile or merges across all profiles when [profile] is null.
     * Deduplicates by `_lineage_root_id ?? id` and excludes hidden Group Bot Room sessions.
     */
    suspend fun listSessions(
        profile: String? = null,
        includeArchived: Boolean = false,
        scheduledOnly: Boolean = false,
        limit: Int = 100,
        offset: Int = 0,
    ): SessionsPageResult {
        val profiles = if (!profile.isNullOrBlank()) listOf(profile) else listProfiles()
        val allRows = mutableListOf<SessionSummary>()
        var totalSum = 0

        for (p in profiles) {
            val query = linkedMapOf<String, String?>(
                "profile" to p,
                "order" to "recent",
                "archived" to if (includeArchived) "only" else "exclude",
                "limit" to limit.toString(),
                "offset" to offset.toString(),
                "exclude_sources" to if (includeArchived || scheduledOnly) {
                    "kanban,oneshot,subagent,tool"
                } else {
                    "cron,kanban,oneshot,subagent,tool"
                },
            )
            if (!includeArchived) {
                query["min_messages"] = "1"
            }
            if (scheduledOnly) {
                query["sources"] = "cron"
            }
            val resp = conn.getJson("/api/sessions", query).jsonObject
            totalSum += resp["total"]?.jsonPrimitive?.intOrNull ?: 0
            resp["sessions"]?.jsonArray?.forEach { elem ->
                val obj = elem as? JsonObject ?: return@forEach
                if (isRoomSession(obj)) return@forEach
                allRows += mapSessionSummary(obj, defaultProfile = p)
            }
        }

        // Deduplicate by lineage root (keeping most recently updated)
        val deduped = allRows
            .sortedByDescending { it.updatedAt ?: it.lastMessageAt ?: it.createdAt ?: 0.0 }
            .distinctBy { it.sessionId ?: it.stableId }

        val archivedCount = if (!includeArchived && !scheduledOnly) {
            runCatching { countArchived(profiles) }.getOrNull()
        } else {
            null
        }

        return SessionsPageResult(
            sessions = deduped,
            total = totalSum,
            archivedCount = archivedCount,
        )
    }

    suspend fun countArchived(profiles: List<String>): Int {
        var total = 0
        for (p in profiles) {
            val resp = conn.getJson(
                "/api/sessions",
                mapOf(
                    "profile" to p,
                    "archived" to "only",
                    "limit" to "0",
                    "exclude_sources" to "kanban,oneshot,subagent,tool",
                ),
            ).jsonObject
            total += resp["total"]?.jsonPrimitive?.intOrNull ?: 0
        }
        return total
    }

    suspend fun searchSessions(
        query: String,
        profile: String? = null,
        scheduledOnly: Boolean = false,
        limit: Int = 50,
    ): List<SessionSummary> {
        val profiles = if (!profile.isNullOrBlank()) listOf(profile) else listProfiles()
        val results = mutableListOf<SessionSummary>()
        for (p in profiles) {
            val params = linkedMapOf<String, String?>(
                "q" to query,
                "profile" to p,
                "limit" to limit.toString(),
                "exclude_sources" to if (scheduledOnly) "kanban,oneshot,subagent,tool" else "cron,kanban,oneshot,subagent,tool",
            )
            if (scheduledOnly) params["sources"] = "cron"
            val resp = conn.getJson("/api/sessions/search", params).jsonObject
            resp["results"]?.jsonArray?.forEach { elem ->
                val obj = elem as? JsonObject ?: return@forEach
                results += mapSessionSummary(obj, defaultProfile = p)
            }
        }
        return results
            .sortedByDescending { it.updatedAt ?: it.lastMessageAt ?: it.createdAt ?: 0.0 }
            .distinctBy { it.sessionId ?: it.stableId }
    }

    /**
     * Fetches live running/waiting states from `session.active_list` + `subagent.roster`.
     */
    suspend fun activeStatuses(profile: String? = null): List<ActiveSessionStatus> {
        val rpc = HermesRpc(pool.shared(), conn)
        val active = runCatching { rpc.sessionActiveList(profile) }.getOrNull()
        val items = active?.get("sessions")?.jsonArray?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val key = obj["session_key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val runtime = obj["id"]?.jsonPrimitive?.contentOrNull ?: key
            val status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "idle"
            ActiveSessionStatus(runtime, key, status)
        }.orEmpty()

        // Also promote idle sessions that still have running subagents/background commands
        val workingFromSubagents = runCatching {
            val roster = rpc.subagentRoster(profile)
            roster["sessions"]?.jsonArray?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val key = obj["session_key"]?.jsonPrimitive?.contentOrNull
                    ?: obj["session_id"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                val activeCount = obj["active_count"]?.jsonPrimitive?.intOrNull ?: 0
                if (activeCount > 0) ActiveSessionStatus(key, key, "working") else null
            }.orEmpty()
        }.getOrDefault(emptyList())

        return (items + workingFromSubagents).distinctBy { it.sessionKey }
    }

    /**
     * Fenced `PATCH /api/sessions/{key}` updating `title`, `pinned`, `archived`, or `unread`.
     * Reads `GET /api/sessions/{key}/mutation-snapshot` first when supported by the host.
     */
    suspend fun patchSessionMetadata(
        sessionKey: String,
        profile: String?,
        field: String,
        value: JsonElement,
    ): SessionMutationResponse {
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        val expectedRevision: Long? = try {
            val snap = conn.getJson("/api/sessions/$sessionKey/mutation-snapshot", query).jsonObject
            snap["runtime_revision"]?.jsonPrimitive?.longOrNull
        } catch (error: HermesFailure.Http) {
            if (error.statusCode == 404 && (
                    error.message.contains("No such API endpoint", ignoreCase = true) ||
                        error.message.contains("Headless backend", ignoreCase = true)
                    )
            ) {
                null // Host predates fenced PATCH
            } else {
                throw error
            }
        }

        val body = buildJsonObject {
            put(field, value)
            if (!profile.isNullOrBlank()) put("profile", profile)
            if (expectedRevision != null) {
                put("request_id", UUID.randomUUID().toString())
                put("expected_revision", expectedRevision)
            }
        }
        try {
            conn.patchJson("/api/sessions/$sessionKey", body)
            return SessionMutationResponse(ok = true)
        } catch (error: HermesFailure.Http) {
            if (error.statusCode == 409) {
                throw HermesFailure.FenceRefusal(error.message)
            }
            throw error
        }
    }

    suspend fun deleteSession(sessionKey: String, profile: String? = null, expectedRevision: Long = 0L): SessionMutationResponse {
        val gw = pool.forProfile(profile)
        val rpc = HermesRpc(gw, conn)
        if (gw.speaksCanonicalProtocol) {
            rpc.sessionMutate(
                sessionId = sessionKey,
                profile = profile,
                operation = "delete",
                payload = JsonObject(emptyMap()),
                expectedRevision = expectedRevision,
            )
        } else {
            rpc.sessionDelete(sessionKey, profile)
        }
        return SessionMutationResponse(ok = true)
    }

    suspend fun branchSession(
        sessionKey: String,
        profile: String? = null,
        title: String? = null,
        throughMessageId: Long? = null,
        expectedRevision: Long = 0L,
    ): SessionBranchResponse {
        val gw = pool.forProfile(profile)
        val rpc = HermesRpc(gw, conn)
        return if (gw.speaksCanonicalProtocol) {
            val reply = rpc.sessionMutate(
                sessionId = sessionKey,
                profile = profile,
                operation = "branch",
                payload = buildJsonObject {
                    if (!title.isNullOrBlank()) put("title", title)
                    if (throughMessageId != null) put("through_message_id", throughMessageId)
                },
                expectedRevision = expectedRevision,
            )
            SessionBranchResponse(
                sessionId = reply["branched_session_id"]?.jsonPrimitive?.contentOrNull,
                title = title,
                parentSessionId = sessionKey,
            )
        } else {
            val reply = rpc.sessionBranch(sessionKey, name = title)
            SessionBranchResponse(
                sessionId = reply["stored_session_id"]?.jsonPrimitive?.contentOrNull
                    ?: reply["session_id"]?.jsonPrimitive?.contentOrNull,
                title = title,
                parentSessionId = sessionKey,
            )
        }
    }

    suspend fun exportSession(sessionKey: String, profile: String? = null): JsonObject {
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        return conn.getJson("/api/sessions/$sessionKey/export", query, deadline = HermesConnection.Deadline.PROVISIONING).jsonObject
    }

    /**
     * Duplicates a session by exporting, stripping lineage/message IDs, generating a fresh
     * `YYYYMMDD_HHMMSS_<6hex>` ID, importing via `POST /api/sessions/import`, and patching its title.
     */
    suspend fun duplicateSession(
        sessionKey: String,
        sourceTitle: String,
        profile: String? = null,
    ): SessionSummary? {
        val exported = exportSession(sessionKey, profile)
        val messages = (exported["messages"] as? JsonArray).orEmpty()
        if (messages.size > 10_000) {
            throw HermesFailure.Http(413, "This session has more than 10,000 messages and cannot be duplicated.")
        }
        val newId = generateDuplicateSessionId()
        val strippedMessages = buildJsonArray {
            messages.forEach { elem ->
                val m = elem as? JsonObject ?: return@forEach
                add(buildJsonObject {
                    m.forEach { (k, v) ->
                        if (k != "id" && k != "timings") put(k, v)
                    }
                })
            }
        }
        val cloned = buildJsonObject {
            exported.forEach { (k, v) ->
                if (k.startsWith("_lineage_") || k == "parent_session_id" || k == "timings") return@forEach
                when (k) {
                    "id", "session_id" -> put(k, newId)
                    "title" -> put(k, JsonNull)
                    "archived" -> put(k, false)
                    "pinned" -> put(k, false)
                    "messages" -> put(k, strippedMessages)
                    else -> put(k, v)
                }
            }
            if (!exported.containsKey("id")) put("id", newId)
        }
        val serialized = HermesJson.encodeToString(JsonObject.serializer(), cloned)
        if (serialized.toByteArray(Charsets.UTF_8).size > 5 * 1024 * 1024) {
            throw HermesFailure.Http(413, "This session exceeds the 5 MB duplicate limit.")
        }

        val importBody = buildJsonObject {
            put("request_id", UUID.randomUUID().toString())
            put("expected_revision", 0)
            put("sessions", buildJsonArray { add(cloned) })
            if (!profile.isNullOrBlank()) put("profile", profile)
        }
        val importResp = conn.postJson(
            "/api/sessions/import",
            importBody,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        val importedId = importResp["imported_ids"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull ?: newId
        val copyTitle = if (sourceTitle.isBlank()) "Session (copy)" else "$sourceTitle (copy)"
        runCatching {
            patchSessionMetadata(importedId, profile, "title", JsonPrimitive(copyTitle))
        }
        return SessionSummary(
            sessionId = importedId,
            title = copyTitle,
            profile = profile,
            messageCount = messages.size,
            updatedAt = System.currentTimeMillis() / 1000.0,
        )
    }

    // --- Projects (Host Folders) ---

    suspend fun loadProjects(profile: String? = null): List<ProjectSummary> {
        val rpc = HermesRpc(pool.shared(), conn)
        val obj = rpc.projectsTree(profile)
        return obj["projects"]?.jsonArray?.mapNotNull { elem ->
            val p = elem as? JsonObject ?: return@mapNotNull null
            if (p["isNoProject"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
            ProjectSummary(
                projectId = p["id"]?.jsonPrimitive?.contentOrNull,
                name = p["label"]?.jsonPrimitive?.contentOrNull ?: p["name"]?.jsonPrimitive?.contentOrNull,
                color = p["color"]?.jsonPrimitive?.contentOrNull,
            )
        }.orEmpty()
    }

    suspend fun createProject(name: String, folder: String, profile: String? = null, color: String? = null): ProjectMutationResponse {
        val rpc = HermesRpc(pool.shared(), conn)
        rpc.projectsCreate(name = name, folder = folder, profile = profile, color = color)
        return ProjectMutationResponse(ok = true)
    }

    suspend fun updateProject(id: String, name: String, profile: String? = null, color: String? = null): ProjectMutationResponse {
        val rpc = HermesRpc(pool.shared(), conn)
        rpc.projectsUpdate(id = id, name = name, profile = profile, color = color)
        return ProjectMutationResponse(ok = true)
    }

    suspend fun deleteProject(id: String, profile: String? = null) {
        val rpc = HermesRpc(pool.shared(), conn)
        rpc.projectsDelete(id = id, profile = profile)
    }

    suspend fun moveSessionWorkspace(
        sessionKey: String,
        cwd: String,
        profile: String? = null,
        expectedRevision: Long = 0L,
    ): SessionMutationResponse {
        val gw = pool.forProfile(profile)
        val rpc = HermesRpc(gw, conn)
        if (gw.speaksCanonicalProtocol) {
            rpc.sessionMutate(
                sessionId = sessionKey,
                profile = profile,
                operation = "workspace",
                payload = buildJsonObject { put("cwd", cwd) },
                expectedRevision = expectedRevision,
            )
        } else {
            rpc.sessionWorkspaceMove(sessionKey, cwd, profile)
        }
        return SessionMutationResponse(ok = true)
    }

    companion object {
        private val DUPLICATE_TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC)

        internal fun generateDuplicateSessionId(now: Instant = Instant.now()): String {
            val hex = UUID.randomUUID().toString().replace("-", "").take(6)
            return "${DUPLICATE_TS_FORMAT.format(now)}_$hex"
        }

        internal fun isRoomSession(obj: JsonObject): Boolean {
            val hidden = obj["hidden"]?.jsonPrimitive?.booleanOrNull
            val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return hidden != false && title.startsWith("Group: ")
        }

        internal fun mapSessionSummary(obj: JsonObject, defaultProfile: String?): SessionSummary {
            val id = obj["session_id"]?.jsonPrimitive?.contentOrNull
                ?: obj["id"]?.jsonPrimitive?.contentOrNull
            val source = obj["source"]?.jsonPrimitive?.contentOrNull
                ?: obj["created_source"]?.jsonPrimitive?.contentOrNull
            val lastActive = obj["last_active"]?.jsonPrimitive?.doubleOrNull
                ?: obj["updated_at"]?.jsonPrimitive?.doubleOrNull
                ?: obj["session_started"]?.jsonPrimitive?.doubleOrNull
            val startedAt = obj["started_at"]?.jsonPrimitive?.doubleOrNull
                ?: obj["session_started"]?.jsonPrimitive?.doubleOrNull
            return SessionSummary(
                sessionId = id,
                title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["preview"]?.jsonPrimitive?.contentOrNull?.take(80),
                workspace = obj["cwd"]?.jsonPrimitive?.contentOrNull,
                model = obj["model"]?.jsonPrimitive?.contentOrNull,
                messageCount = obj["message_count"]?.jsonPrimitive?.intOrNull,
                createdAt = startedAt,
                updatedAt = lastActive,
                lastMessageAt = lastActive,
                pinned = obj["pinned"]?.jsonPrimitive?.booleanOrNull,
                archived = obj["archived"]?.jsonPrimitive?.booleanOrNull,
                profile = obj["profile"]?.jsonPrimitive?.contentOrNull ?: defaultProfile,
                parentSessionId = obj["parent_session_id"]?.jsonPrimitive?.contentOrNull,
                sourceTag = source,
                rawSource = source,
                isCliSession = source != null && source != "gui" && source != "web" && source != "webui",
            )
        }
    }
}
