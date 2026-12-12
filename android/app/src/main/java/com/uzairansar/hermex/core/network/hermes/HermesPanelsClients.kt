package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.model.CronCreateRequest
import com.uzairansar.hermex.core.model.CronDeliveryOptionsResponse
import com.uzairansar.hermex.core.model.CronDeliveryPlatform
import com.uzairansar.hermex.core.model.CronHistoryResponse
import com.uzairansar.hermex.core.model.CronJob
import com.uzairansar.hermex.core.model.CronMutationResponse
import com.uzairansar.hermex.core.model.CronOutputItem
import com.uzairansar.hermex.core.model.CronOutputResponse
import com.uzairansar.hermex.core.model.CronRunSummary
import com.uzairansar.hermex.core.model.CronStatusResponse
import com.uzairansar.hermex.core.model.CronUpdateRequest
import com.uzairansar.hermex.core.model.InsightsDailyToken
import com.uzairansar.hermex.core.model.InsightsModelBreakdown
import com.uzairansar.hermex.core.model.InsightsResponse
import com.uzairansar.hermex.core.model.KanbanAddCommentResponse
import com.uzairansar.hermex.core.model.KanbanAssigneeHistory
import com.uzairansar.hermex.core.model.KanbanBoardMutationEnvelope
import com.uzairansar.hermex.core.model.KanbanBoardSnapshot
import com.uzairansar.hermex.core.model.KanbanBoardSummary
import com.uzairansar.hermex.core.model.KanbanBoardsResponse
import com.uzairansar.hermex.core.model.KanbanBulkActionEnvelope
import com.uzairansar.hermex.core.model.KanbanBulkActionRequestBody
import com.uzairansar.hermex.core.model.KanbanCardDetailEnvelope
import com.uzairansar.hermex.core.model.KanbanCardMutationEnvelope
import com.uzairansar.hermex.core.model.KanbanCompatibilityReport
import com.uzairansar.hermex.core.model.KanbanConfiguration
import com.uzairansar.hermex.core.model.KanbanContractViolation
import com.uzairansar.hermex.core.model.KanbanCreateBoardRequest
import com.uzairansar.hermex.core.model.KanbanCreateCardRequestBody
import com.uzairansar.hermex.core.model.KanbanDependencyMutationEnvelope
import com.uzairansar.hermex.core.model.KanbanDependencyRequestBody
import com.uzairansar.hermex.core.model.KanbanDispatchResult
import com.uzairansar.hermex.core.model.KanbanEditBoardRequest
import com.uzairansar.hermex.core.model.KanbanEditCardRequestBody
import com.uzairansar.hermex.core.model.KanbanEventsEnvelope
import com.uzairansar.hermex.core.model.KanbanStats
import com.uzairansar.hermex.core.model.KanbanWorkerLog
import com.uzairansar.hermex.core.model.MemoryResponse
import com.uzairansar.hermex.core.model.MemoryWriteResponse
import com.uzairansar.hermex.core.model.SkillContentResponse
import com.uzairansar.hermex.core.model.SkillSummary
import com.uzairansar.hermex.core.model.ToggleSkillResponse
import com.uzairansar.hermex.core.network.HermesJson
import com.uzairansar.hermex.core.network.KanbanStreamFrame
import com.uzairansar.hermex.data.repository.KanbanBrowseDataSource
import com.uzairansar.hermex.data.repository.KanbanBrowseFilters
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Base64
import java.util.UUID

/**
 * Direct Hermes Tasks (Cron) client including stop mid-flight (`POST .../cancel`),
 * missed-run policy (`catch_up`), delivery targets, and per-task run history/output.
 */
class HermesCronClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun listJobs(): List<CronJob> {
        val elem = conn.getJson("/api/cron/jobs")
        val arr = when (elem) {
            is JsonArray -> elem
            is JsonObject -> (elem["jobs"] as? JsonArray) ?: (elem["crons"] as? JsonArray) ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val sanitized = stripHermesHome(obj)
            runCatching { HermesJson.decodeFromJsonElement<CronJob>(sanitized) }.getOrNull()
        }
    }

    suspend fun createJob(request: CronCreateRequest, catchUp: Boolean? = null): CronMutationResponse {
        val query = request.profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        val body = buildJsonObject {
            put("schedule", request.schedule)
            put("prompt", request.prompt)
            request.name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
            request.deliver?.takeIf { it.isNotBlank() }?.let { put("deliver", it) }
            if (request.skills.isNotEmpty()) {
                put("skills", buildJsonArray { request.skills.forEach { add(JsonPrimitive(it)) } })
            }
            request.model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
            request.provider?.takeIf { it.isNotBlank() }?.let { put("provider", it) }
            if (catchUp != null) put("catch_up", catchUp)
        }
        return try {
            val resp = conn.postJson("/api/cron/jobs", body, query).jsonObject
            val job = runCatching { HermesJson.decodeFromJsonElement<CronJob>(stripHermesHome(resp)) }.getOrNull()
            CronMutationResponse(ok = true, job = job, jobId = job?.jobId ?: job?.id)
        } catch (error: HermesFailure.Http) {
            // 424 means saved with a host warning
            if (error.statusCode == 424) {
                CronMutationResponse(ok = true, error = error.message)
            } else {
                throw error
            }
        }
    }

    suspend fun updateJob(request: CronUpdateRequest, catchUp: Boolean? = null): CronMutationResponse {
        val query = request.profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        val updates = buildJsonObject {
            request.prompt?.let { put("prompt", it) }
            request.schedule?.let { put("schedule", it) }
            request.name?.let { put("name", it) }
            request.deliver?.let { put("deliver", it) }
            request.skills?.let { skills ->
                put("skills", buildJsonArray { skills.forEach { add(JsonPrimitive(it)) } })
            }
            request.model?.let { put("model", it) }
            request.provider?.let { put("provider", it) }
            if (catchUp != null) put("catch_up", catchUp)
        }
        val resp = conn.putJson(
            "/api/cron/jobs/${request.jobId}",
            buildJsonObject { put("updates", updates) },
            query,
        ).jsonObject
        val job = runCatching { HermesJson.decodeFromJsonElement<CronJob>(stripHermesHome(resp)) }.getOrNull()
        return CronMutationResponse(ok = true, job = job, jobId = request.jobId)
    }

    suspend fun triggerJob(jobId: String, profile: String? = null): CronMutationResponse {
        val query = profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        conn.postJson(
            "/api/cron/jobs/$jobId/trigger",
            buildJsonObject {},
            query,
            deadline = HermesConnection.Deadline.PROVISIONING,
        )
        return CronMutationResponse(ok = true, jobId = jobId, status = "running")
    }

    suspend fun cancelRunningJob(jobId: String, profile: String? = null): CronMutationResponse {
        val query = profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        val resp = conn.postJson("/api/cron/jobs/$jobId/cancel", buildJsonObject {}, query).jsonObject
        val cancelled = resp["cancelled"]?.jsonPrimitive?.booleanOrNull != false
        return CronMutationResponse(
            ok = cancelled,
            jobId = jobId,
            status = if (cancelled) "cancelled" else "running",
            error = resp["detail"]?.jsonPrimitive?.contentOrNull,
        )
    }

    suspend fun pauseJob(jobId: String, profile: String? = null): CronMutationResponse {
        val query = profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        conn.postJson("/api/cron/jobs/$jobId/pause", buildJsonObject {}, query)
        return CronMutationResponse(ok = true, jobId = jobId, status = "paused")
    }

    suspend fun resumeJob(jobId: String, profile: String? = null): CronMutationResponse {
        val query = profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        conn.postJson("/api/cron/jobs/$jobId/resume", buildJsonObject {}, query)
        return CronMutationResponse(ok = true, jobId = jobId, status = "active")
    }

    suspend fun deleteJob(jobId: String, profile: String? = null): CronMutationResponse {
        val query = profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        conn.deleteJson("/api/cron/jobs/$jobId", queryParameters = query)
        return CronMutationResponse(ok = true, jobId = jobId)
    }

    suspend fun deliveryTargets(profile: String? = null): CronDeliveryOptionsResponse {
        val query = profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        val obj = conn.getJson("/api/cron/delivery-targets", query).jsonObject
        val targets = (obj["targets"] as? JsonArray)?.mapNotNull { elem ->
            val t = elem as? JsonObject ?: return@mapNotNull null
            val id = t["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = t["name"]?.jsonPrimitive?.contentOrNull ?: id
            CronDeliveryPlatform(value = id, label = name)
        }.orEmpty()
        return CronDeliveryOptionsResponse(platforms = targets)
    }

    suspend fun runHistory(jobId: String, profile: String? = null, limit: Int = 100): CronHistoryResponse {
        val query = linkedMapOf<String, String?>("limit" to limit.toString())
        if (!profile.isNullOrBlank()) query["profile"] = profile
        val obj = conn.getJson("/api/cron/jobs/$jobId/runs", query).jsonObject
        val runs = (obj["runs"] as? JsonArray)?.mapNotNull { elem ->
            val r = elem as? JsonObject ?: return@mapNotNull null
            CronRunSummary(
                filename = r["id"]?.jsonPrimitive?.contentOrNull,
                modified = r["started_at"]?.jsonPrimitive?.doubleOrNull,
            )
        }.orEmpty()
        return CronHistoryResponse(jobId = jobId, runs = runs, total = runs.size)
    }

    suspend fun latestOutput(jobId: String, profile: String? = null): CronOutputResponse {
        val query = linkedMapOf<String, String?>("limit" to "10")
        if (!profile.isNullOrBlank()) query["profile"] = profile
        val obj = conn.getJson("/api/cron/jobs/$jobId/runs", query).jsonObject
        val outputs = (obj["runs"] as? JsonArray)?.mapNotNull { elem ->
            val r = elem as? JsonObject ?: return@mapNotNull null
            CronOutputItem(
                filename = r["id"]?.jsonPrimitive?.contentOrNull,
                content = r["preview"]?.jsonPrimitive?.contentOrNull,
            )
        }.orEmpty()
        return CronOutputResponse(outputs = outputs)
    }

    suspend fun status(): CronStatusResponse {
        val jobs = listJobs()
        val runningMap = jobs.filter { it.running == true }.associate { job ->
            (job.jobId ?: job.id ?: "job") to 0.0
        }
        return CronStatusResponse(runningJobs = runningMap)
    }

    private fun stripHermesHome(obj: JsonObject): JsonObject =
        JsonObject(obj.filterKeys { it != "hermes_home" })
}

/**
 * Direct Hermes Kanban client implementing [KanbanBrowseDataSource] + Reclaim, Terminate Run,
 * Per-card Model/Thinking overrides, and WebSocket live updates (`/api/plugins/kanban/events`).
 */
class HermesKanbanClient(
    private val pool: HermesGatewayPool,
) : KanbanBrowseDataSource {
    private val conn: HermesConnection get() = pool.connection

    override suspend fun compatibilityHandshake(): KanbanCompatibilityReport {
        val configObj = sanitizeKanbanJson(conn.getJson("/api/plugins/kanban/config")).jsonObject
        val config = HermesJson.decodeFromJsonElement<KanbanConfiguration>(configObj)
        val boardsResp = boards()
        val boardList = boardsResp.boards.orEmpty()
        val currentSlug = boardsResp.current
            ?: boardList.firstOrNull { it.isCurrent == true }?.slug
            ?: boardList.firstOrNull()?.slug
            ?: throw KanbanContractViolation.MissingCurrentBoard
        val currentBoard = boardList.firstOrNull { it.slug == currentSlug }
            ?: KanbanBoardSummary(slug = currentSlug, name = currentSlug)
        val snapshot = boardSnapshot(currentSlug, KanbanBrowseFilters(includeArchived = true))
        return KanbanCompatibilityReport(
            configuration = config,
            boards = boardList,
            currentBoard = currentBoard,
            snapshot = snapshot,
            warnings = emptyList(),
            boardsReadOnly = false,
        )
    }

    override suspend fun boards(): KanbanBoardsResponse {
        val obj = sanitizeKanbanJson(conn.getJson("/api/plugins/kanban/boards")).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun boardSnapshot(board: String, filters: KanbanBrowseFilters): KanbanBoardSnapshot {
        val query = linkedMapOf<String, String?>(
            "board" to board,
            "include_archived" to filters.includeArchived.toString(),
        )
        if (!filters.tenant.isNullOrBlank()) query["tenant"] = filters.tenant
        val obj = sanitizeKanbanJson(conn.getJson("/api/plugins/kanban/board", query)).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun stats(board: String): KanbanStats {
        val obj = sanitizeKanbanJson(conn.getJson("/api/plugins/kanban/stats", mapOf("board" to board))).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun assignees(board: String): KanbanAssigneeHistory {
        val obj = sanitizeKanbanJson(conn.getJson("/api/plugins/kanban/assignees", mapOf("board" to board))).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun cardDetail(cardId: String, board: String): KanbanCardDetailEnvelope {
        val obj = sanitizeKanbanJson(conn.getJson("/api/plugins/kanban/tasks/$cardId", mapOf("board" to board))).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun workerLog(cardId: String, board: String, tailBytes: Int): KanbanWorkerLog {
        val obj = sanitizeKanbanJson(
            conn.getJson("/api/plugins/kanban/tasks/$cardId/log", mapOf("board" to board, "tail" to tailBytes.toString())),
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun addComment(cardId: String, board: String, body: String): KanbanAddCommentResponse {
        val obj = conn.postJson(
            "/api/plugins/kanban/tasks/$cardId/comments",
            buildJsonObject { put("body", body) },
            mapOf("board" to board),
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun createCard(board: String, body: KanbanCreateCardRequestBody): KanbanCardMutationEnvelope {
        val payload = buildJsonObject {
            put("title", body.title)
            body.body?.let { put("body", it) }
            val cleanAssignee = body.assignee?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanAssignee != null) put("assignee", cleanAssignee) else put("assignee", JsonNull)
            body.tenant?.let { put("tenant", it) }
            body.priority?.let { put("priority", it) }
            put("workspace_kind", body.workspaceKind)
            put("triage", body.status == "triage")
            put("idempotency_key", body.idempotencyKey.ifBlank { UUID.randomUUID().toString() })
        }
        val obj = sanitizeKanbanJson(conn.postJson("/api/plugins/kanban/tasks", payload, mapOf("board" to board))).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun editCard(cardId: String, board: String, body: KanbanEditCardRequestBody): KanbanCardMutationEnvelope {
        val payload = buildJsonObject {
            body.title?.let { put("title", it) }
            body.body?.let { put("body", it) }
            body.priority?.let { put("priority", it) }
            body.assignee?.let { put("assignee", it) }
        }
        val obj = sanitizeKanbanJson(conn.patchJson("/api/plugins/kanban/tasks/$cardId", payload, mapOf("board" to board))).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    suspend fun patchCardOverrides(
        cardId: String,
        board: String,
        modelOverride: String? = null,
        providerOverride: String? = null,
        clearModelOverride: Boolean = false,
        reasoningEffort: String? = null,
        clearReasoningEffort: Boolean = false,
    ): KanbanCardMutationEnvelope {
        val payload = buildJsonObject {
            if (clearModelOverride) {
                put("clear_model_override", true)
            } else if (!modelOverride.isNullOrBlank()) {
                put("model_override", modelOverride)
                if (!providerOverride.isNullOrBlank()) put("provider_override", providerOverride)
            }
            if (clearReasoningEffort) {
                put("clear_reasoning_effort", true)
            } else if (!reasoningEffort.isNullOrBlank()) {
                put("reasoning_effort", reasoningEffort)
            }
        }
        val obj = sanitizeKanbanJson(conn.patchJson("/api/plugins/kanban/tasks/$cardId", payload, mapOf("board" to board))).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun setCardStatus(cardId: String, board: String, status: String): KanbanCardMutationEnvelope {
        val obj = sanitizeKanbanJson(
            conn.patchJson("/api/plugins/kanban/tasks/$cardId", buildJsonObject { put("status", status) }, mapOf("board" to board)),
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun blockCard(cardId: String, board: String, reason: String?): KanbanCardMutationEnvelope {
        val obj = sanitizeKanbanJson(
            conn.patchJson(
                "/api/plugins/kanban/tasks/$cardId",
                buildJsonObject {
                    put("status", "blocked")
                    if (!reason.isNullOrBlank()) put("block_reason", reason)
                },
                mapOf("board" to board),
            ),
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun unblockCard(cardId: String, board: String): KanbanCardMutationEnvelope =
        setCardStatus(cardId, board, "ready")

    suspend fun reclaimCard(cardId: String, board: String, reason: String): Boolean {
        val obj = conn.postJson(
            "/api/plugins/kanban/tasks/$cardId/reclaim",
            buildJsonObject { put("reason", reason) },
            mapOf("board" to board),
        ).jsonObject
        return obj["ok"]?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun terminateRun(runId: String, board: String, reason: String): Boolean {
        val obj = conn.postJson(
            "/api/plugins/kanban/runs/$runId/terminate",
            buildJsonObject { put("reason", reason) },
            mapOf("board" to board),
        ).jsonObject
        return obj["ok"]?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun modelOptions(): JsonObject =
        conn.getJson("/api/plugins/kanban/model-options").jsonObject

    override suspend fun addDependency(board: String, body: KanbanDependencyRequestBody): KanbanDependencyMutationEnvelope {
        val obj = conn.postJson(
            "/api/plugins/kanban/links",
            buildJsonObject {
                put("parent_id", body.prerequisiteId)
                put("child_id", body.dependentId)
            },
            mapOf("board" to board),
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun removeDependency(board: String, body: KanbanDependencyRequestBody): KanbanDependencyMutationEnvelope {
        val obj = conn.deleteJson(
            "/api/plugins/kanban/links",
            queryParameters = mapOf("board" to board, "parent_id" to body.prerequisiteId, "child_id" to body.dependentId),
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun performBulkAction(board: String, body: KanbanBulkActionRequestBody): KanbanBulkActionEnvelope {
        val payload = HermesJson.encodeToJsonElement(KanbanBulkActionRequestBody.serializer(), body)
        val obj = conn.postJson("/api/plugins/kanban/tasks/bulk", payload, mapOf("board" to board)).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun createBoard(body: KanbanCreateBoardRequest): KanbanBoardMutationEnvelope {
        val payload = HermesJson.encodeToJsonElement(KanbanCreateBoardRequest.serializer(), body)
        val obj = sanitizeKanbanJson(conn.postJson("/api/plugins/kanban/boards", payload)).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun editBoard(body: KanbanEditBoardRequest): KanbanBoardMutationEnvelope {
        val payload = buildJsonObject {
            put("name", body.name)
            put("description", body.description)
            put("icon", body.icon)
            put("color", body.color)
        }
        val obj = sanitizeKanbanJson(conn.patchJson("/api/plugins/kanban/boards/${body.slug}", payload)).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun archiveBoard(slug: String): KanbanBoardMutationEnvelope {
        val obj = sanitizeKanbanJson(conn.deleteJson("/api/plugins/kanban/boards/$slug", queryParameters = mapOf("delete" to "false"))).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun makeBoardActive(slug: String): KanbanBoardMutationEnvelope {
        val obj = sanitizeKanbanJson(conn.postJson("/api/plugins/kanban/boards/$slug/switch", buildJsonObject {})).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    override suspend fun dispatch(board: String, dryRun: Boolean): KanbanDispatchResult {
        val obj = conn.postJson(
            "/api/plugins/kanban/dispatch",
            buildJsonObject {},
            mapOf("board" to board, "dry_run" to dryRun.toString(), "max" to "8"),
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    /**
     * Connects to the Direct Hermes Kanban WebSocket (`/api/plugins/kanban/events?board=<slug>&since=<cursor>&ticket=<wsTicket>`).
     * Uses 25s protocol pings to survive reverse proxy idle cutoffs.
     */
    override fun eventStream(board: String, since: Int): Flow<KanbanStreamFrame> = callbackFlow {
        val topology = conn.signIn()
        val ticketOrToken = conn.mintWebSocketTicket(profile = null)
        val query = linkedMapOf<String, String?>(
            "board" to board,
            "since" to since.toString(),
        )
        if (topology.authRequired) {
            query["ticket"] = ticketOrToken
        } else {
            query["token"] = ticketOrToken
        }
        val wsUrl = HermesAddress.resolveWebSocketUrl(conn.baseUrl, "/api/plugins/kanban/events", query)
        val reqBuilder = Request.Builder().url(wsUrl)
        conn.currentCustomHeaders().forEach { reqBuilder.header(it.name, it.value) }

        val wsClient = conn.webSocketOkHttpClient.newBuilder()
            .pingInterval(25, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        val ws = wsClient.newWebSocket(
            reqBuilder.build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val sanitized = runCatching { sanitizeKanbanJson(HermesJson.parseToJsonElement(text)).jsonObject }.getOrNull()
                        ?: return
                    val envelope = runCatching { HermesJson.decodeFromJsonElement<KanbanEventsEnvelope>(sanitized) }.getOrNull()
                        ?: return
                    trySend(
                        KanbanStreamFrame.Events(
                            events = envelope.events.orEmpty(),
                            cursor = envelope.cursor ?: since,
                            frameId = null,
                        ),
                    )
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    close(t)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    close()
                }
            },
        )

        val keepaliveJob = launch {
            while (true) {
                delay(25_000L)
                // Protocol ping handled by OkHttp pingInterval
            }
        }

        awaitClose {
            keepaliveJob.cancel()
            ws.close(1000, "kanban_stream_closed")
        }
    }

    companion object {
        private val SENSITIVE_KEYS = setOf(
            "workspace_path",
            "stored_path",
            "path",
            "db_path",
            "default_workdir",
            "new_path",
            "worker_pid",
            "claim_lock",
        )

        internal fun sanitizeKanbanJson(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(
                element.filterKeys { it !in SENSITIVE_KEYS }.mapValues { (_, v) -> sanitizeKanbanJson(v) },
            )
            is JsonArray -> JsonArray(element.map(::sanitizeKanbanJson))
            else -> element
        }
    }
}

/**
 * Direct Hermes Skills client (`GET /api/skills`, `GET /api/skills/content`, `PUT /api/skills/toggle`, linked files).
 */
class HermesSkillsClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun listSkills(profile: String? = null): List<SkillSummary> {
        val query = profile?.takeIf { it.isNotBlank() }?.let { mapOf("profile" to it) } ?: emptyMap()
        val elem = conn.getJson("/api/skills", query)
        val arr = when (elem) {
            is JsonArray -> elem
            is JsonObject -> (elem["skills"] as? JsonArray) ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull != false
            SkillSummary(
                name = obj["name"]?.jsonPrimitive?.contentOrNull,
                category = obj["category"]?.jsonPrimitive?.contentOrNull,
                description = obj["description"]?.jsonPrimitive?.contentOrNull,
                enabled = enabled,
                disabled = !enabled,
            )
        }
    }

    suspend fun skillContent(name: String, profile: String? = null): SkillContentResponse {
        val query = linkedMapOf<String, String?>("name" to name)
        if (!profile.isNullOrBlank()) query["profile"] = profile
        val obj = conn.getJson("/api/skills/content", query).jsonObject
        val rawPath = obj["path"]?.jsonPrimitive?.contentOrNull
        val folder = rawPath?.removeSuffix("/SKILL.md")?.takeIf { it.isNotBlank() && it != rawPath }
        val linkedFiles = folder?.let { listLinkedFiles(it) }.orEmpty()
        return SkillContentResponse(
            name = obj["name"]?.jsonPrimitive?.contentOrNull ?: name,
            content = obj["content"]?.jsonPrimitive?.contentOrNull,
            files = linkedFiles,
        )
    }

    suspend fun toggleSkill(name: String, enabled: Boolean, profile: String? = null): ToggleSkillResponse {
        val body = buildJsonObject {
            put("name", name)
            put("enabled", enabled)
            if (!profile.isNullOrBlank()) put("profile", profile)
        }
        val obj = conn.putJson("/api/skills/toggle", body).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    private suspend fun listLinkedFiles(folder: String): List<String> = runCatching {
        val obj = conn.getJson("/api/fs/list", mapOf("path" to folder)).jsonObject
        (obj["entries"] as? JsonArray)?.mapNotNull { elem ->
            val name = (elem as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (name == "SKILL.md" || name.startsWith(".")) null else name
        }.orEmpty()
    }.getOrDefault(emptyList())
}

/**
 * Direct Hermes Memory & Soul client (`MEMORY.md`, `USER.md`, `GET/PUT /api/profiles/{name}/soul`).
 */
class HermesMemoryClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun loadMemory(profile: String = "default"): MemoryResponse {
        val profileHome = resolveProfileHome(profile)
        val memoryPath = profileHome?.let { "$it/memories/MEMORY.md" }
        val userPath = profileHome?.let { "$it/memories/USER.md" }
        val memoryText = memoryPath?.let { readOptionalFile(it) }
        val userText = userPath?.let { readOptionalFile(it) }
        val soulText = runCatching {
            conn.getJson("/api/profiles/$profile/soul").jsonObject["content"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()

        return MemoryResponse(
            memory = memoryText?.let(::JsonPrimitive),
            user = userText,
            soul = soulText,
            memoryPath = memoryPath,
            userPath = userPath,
        )
    }

    suspend fun writeMemory(section: String, content: String, profile: String = "default"): MemoryWriteResponse {
        if (section.equals("soul", ignoreCase = true)) {
            conn.putJson("/api/profiles/$profile/soul", buildJsonObject { put("content", content) })
            return MemoryWriteResponse(ok = true, section = "soul")
        }
        val profileHome = resolveProfileHome(profile)
            ?: return MemoryWriteResponse(ok = false, section = section, error = "Profile home directory unavailable.")
        val targetPath = when (section.lowercase()) {
            "user", "user_profile" -> "$profileHome/memories/USER.md"
            else -> "$profileHome/memories/MEMORY.md"
        }
        val canonical = canonicalizeEntries(content)
        val b64 = Base64.getEncoder().encodeToString(canonical.toByteArray(Charsets.UTF_8))
        conn.postJson(
            "/api/files/upload",
            buildJsonObject {
                put("path", targetPath)
                put("overwrite", true)
                put("data_url", "data:text/plain;base64,$b64")
            },
        )
        return MemoryWriteResponse(ok = true, section = section, path = targetPath)
    }

    private suspend fun resolveProfileHome(profile: String): String? {
        val rpc = HermesRpc(pool.shared(), conn)
        val list = runCatching { rpc.profilesList(includeSessions = false) }.getOrNull() ?: return null
        val match = (list["profiles"] as? JsonArray)?.firstOrNull { elem ->
            (elem as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull == profile
        } as? JsonObject
        return match?.get("path")?.jsonPrimitive?.contentOrNull
    }

    private suspend fun readOptionalFile(path: String): String? = try {
        val obj = conn.getJson("/api/files/read", mapOf("path" to path)).jsonObject
        obj["content"]?.jsonPrimitive?.contentOrNull ?: obj["text"]?.jsonPrimitive?.contentOrNull
    } catch (error: HermesFailure.Http) {
        if (error.statusCode == 404) "" else throw error
    }

    companion object {
        internal fun canonicalizeEntries(raw: String): String =
            raw.removePrefix("\uFEFF")
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .split("§")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString("\n§\n")
    }
}

/**
 * Direct Hermes Usage, Insights, and `hermex-push` provider limits client.
 */
class HermesInsightsClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun loadInsights(days: Int = 30, profile: String? = null): InsightsResponse {
        val clampedDays = days.coerceIn(1, 365)
        val query = linkedMapOf<String, String?>("days" to clampedDays.toString())
        if (!profile.isNullOrBlank()) query["profile"] = profile

        val usageObj = conn.getJson("/api/analytics/usage", query).jsonObject
        val modelsObj = runCatching { conn.getJson("/api/analytics/models", query).jsonObject }.getOrNull()
        val totals = (usageObj["totals"] as? JsonObject) ?: JsonObject(emptyMap())
        val totalInput = totals["total_input"]?.jsonPrimitive?.intOrNull ?: 0
        val totalOutput = totals["total_output"]?.jsonPrimitive?.intOrNull ?: 0
        val totalCacheRead = totals["total_cache_read"]?.jsonPrimitive?.intOrNull ?: 0
        val totalSessions = totals["total_sessions"]?.jsonPrimitive?.intOrNull ?: 0
        val totalCost = totals["total_estimated_cost"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val cacheHitPercent = if (totalInput + totalCacheRead > 0) {
            (totalCacheRead.toDouble() / (totalInput + totalCacheRead).toDouble()) * 100.0
        } else {
            0.0
        }

        val totalMessages = runCatching {
            HermesRpc(pool.shared(), conn).insightsGet(clampedDays, profile)["messages"]?.jsonPrimitive?.intOrNull
        }.getOrNull()

        val daily = (usageObj["daily"] as? JsonArray)?.mapNotNull { elem ->
            val d = elem as? JsonObject ?: return@mapNotNull null
            InsightsDailyToken(
                date = d["day"]?.jsonPrimitive?.contentOrNull,
                inputTokens = d["input_tokens"]?.jsonPrimitive?.intOrNull,
                outputTokens = d["output_tokens"]?.jsonPrimitive?.intOrNull,
                sessions = d["sessions"]?.jsonPrimitive?.intOrNull,
                cost = d["estimated_cost"]?.jsonPrimitive?.doubleOrNull,
            )
        }.orEmpty()

        val models = (modelsObj?.get("models") as? JsonArray)?.mapNotNull { elem ->
            val m = elem as? JsonObject ?: return@mapNotNull null
            val input = m["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
            val output = m["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0
            val cache = m["cache_read_tokens"]?.jsonPrimitive?.intOrNull ?: 0
            val hitPct = if (input + cache > 0) (cache.toDouble() / (input + cache).toDouble()) * 100.0 else 0.0
            InsightsModelBreakdown(
                model = m["model"]?.jsonPrimitive?.contentOrNull,
                sessions = m["sessions"]?.jsonPrimitive?.intOrNull,
                inputTokens = input,
                outputTokens = output,
                totalTokens = input + output,
                cost = m["estimated_cost"]?.jsonPrimitive?.doubleOrNull,
                cacheHitPercent = hitPct,
            )
        }.orEmpty()

        return InsightsResponse(
            periodDays = clampedDays,
            totalSessions = totalSessions,
            totalMessages = totalMessages,
            totalInputTokens = totalInput,
            totalOutputTokens = totalOutput,
            totalTokens = totalInput + totalOutput,
            totalCost = totalCost,
            totalCacheReadTokens = totalCacheRead,
            totalCacheHitPercent = cacheHitPercent,
            models = models,
            dailyTokens = daily,
        )
    }

    suspend fun providerQuota(provider: String, profile: String? = null, refresh: Boolean = false): JsonObject? {
        val caps = runCatching { conn.getJson("/api/plugins/hermex-push/capabilities").jsonObject }.getOrNull()
            ?: return null
        val routes = (caps["routes"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        if ("GET /provider-quota" !in routes) return null
        val query = linkedMapOf<String, String?>("provider" to provider)
        if (!profile.isNullOrBlank()) query["profile"] = profile
        if (refresh) query["refresh"] = "1"
        return conn.getJson(
            "/api/plugins/hermex-push/provider-quota",
            query,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
    }
}
