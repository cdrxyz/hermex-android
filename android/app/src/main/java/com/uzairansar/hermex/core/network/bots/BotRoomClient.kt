package com.uzairansar.hermex.core.network.bots

import com.uzairansar.hermex.core.network.HermesJson
import com.uzairansar.hermex.core.network.hermes.HermesGatewayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.UUID

/**
 * Direct Hermes Group Bot Rooms RPC client (`groups.*`).
 * Mirrors iOS `BotGroupRoom.swift`, `BotRoomCreator.swift`, and `BotRoomReader.swift`.
 */
class BotRoomClient(
    private val pool: HermesGatewayPool,
) {
    suspend fun capabilities(): BotRoomCapabilities {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call("groups.capabilities", JsonObject(emptyMap())).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    suspend fun listRooms(): List<BotGroupRoom> {
        val gw = pool.shared()
        gw.connect()
        val all = mutableListOf<BotGroupRoom>()
        var offset: Int? = 0
        while (offset != null) {
            val obj = gw.call(
                "groups.list",
                buildJsonObject {
                    put("limit", 500)
                    put("offset", offset)
                },
            ).jsonObject
            (obj["rooms"] as? JsonArray)?.forEach { elem ->
                runCatching { HermesJson.decodeFromJsonElement<BotGroupRoom>(elem) }.getOrNull()
                    ?.takeIf { !it.isDisbanded }
                    ?.let(all::add)
            }
            offset = obj["next_offset"]?.jsonPrimitive?.intOrNull
        }
        return all
    }

    suspend fun createRoom(
        name: String,
        memberProfiles: List<Pair<String, String?>>, // (profileId, displayName?)
        roomId: String = UUID.randomUUID().toString(),
    ): BotGroupRoom {
        val unique = memberProfiles.distinctBy { it.first }
        require(unique.size in 2..6) { "Group rooms require 2 to 6 unique bots." }
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.create",
            buildJsonObject {
                put("room_id", roomId)
                put("name", name.trim().take(200))
                put("members", buildJsonArray {
                    unique.forEach { (profile, displayName) ->
                        add(buildJsonObject {
                            put("member_id", profile)
                            put("profile", profile)
                            put("handle", if (profile == "default") "hermes" else profile)
                            if (!displayName.isNullOrBlank()) put("display_name", displayName)
                        })
                    }
                })
            },
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj["room"]!!.jsonObject)
    }

    data class RoomStateSnapshot(
        val room: BotGroupRoom,
        val driverStatus: BotRoomDriverStatus,
    )

    suspend fun roomState(roomId: String): RoomStateSnapshot {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call("groups.state", buildJsonObject { put("room_id", roomId) }).jsonObject
        val room = HermesJson.decodeFromJsonElement<BotGroupRoom>(obj["room"]!!.jsonObject)
        val ds = obj["driver_status"] as? JsonObject ?: JsonObject(emptyMap())
        val counts = ds["counts"] as? JsonObject ?: JsonObject(emptyMap())
        val actions = (ds["pending_actions"] as? JsonArray)?.mapNotNull { elem ->
            runCatching { HermesJson.decodeFromJsonElement<BotRoomPendingAction>(elem) }.getOrNull()
        }.orEmpty()
        return RoomStateSnapshot(
            room = room,
            driverStatus = BotRoomDriverStatus(
                working = ds["working"]?.jsonPrimitive?.booleanOrNull == true,
                blocked = ds["blocked"]?.jsonPrimitive?.booleanOrNull == true,
                queuedCount = counts["queued"]?.jsonPrimitive?.intOrNull ?: 0,
                runningCount = counts["running"]?.jsonPrimitive?.intOrNull ?: 0,
                stoppingCount = counts["stopping"]?.jsonPrimitive?.intOrNull ?: 0,
                pendingActions = actions,
            ),
        )
    }

    data class RoomLogPage(
        val events: List<BotRoomEvent>,
        val cursor: Long,
        val hasMore: Boolean,
    )

    suspend fun roomLog(roomId: String, sinceSeq: Long = 0L, limit: Int = 200): RoomLogPage {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.log",
            buildJsonObject {
                put("room_id", roomId)
                put("since_seq", sinceSeq)
                put("limit", limit.coerceIn(1, 200))
            },
        ).jsonObject
        val events = (obj["events"] as? JsonArray)?.mapNotNull { elem ->
            runCatching { HermesJson.decodeFromJsonElement<BotRoomEvent>(elem) }.getOrNull()
        }.orEmpty()
        return RoomLogPage(
            events = events,
            cursor = obj["cursor"]?.jsonPrimitive?.longOrNull ?: events.maxOfOrNull { it.seq } ?: sinceSeq,
            hasMore = obj["has_more"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    suspend fun sendMessage(
        roomId: String,
        text: String,
        threadId: String = UUID.randomUUID().toString(),
        eventId: String = UUID.randomUUID().toString(),
    ): BotRoomEvent {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty() && trimmed.toByteArray(Charsets.UTF_8).size <= 64 * 1024) {
            "Message must be non-empty and under 64 KiB."
        }
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.send",
            buildJsonObject {
                put("room_id", roomId)
                put("event_id", eventId)
                put("payload", buildJsonObject {
                    put("text", trimmed)
                    put("thread_id", threadId)
                })
            },
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj["event"]!!.jsonObject)
    }

    suspend fun stopRoom(roomId: String): Int {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.stop",
            buildJsonObject {
                put("room_id", roomId)
                put("cancel_id", UUID.randomUUID().toString())
            },
        ).jsonObject
        return obj["cancelled"]?.jsonPrimitive?.intOrNull ?: 0
    }

    suspend fun approveAction(roomId: String, action: BotRoomPendingAction, choice: String): Boolean {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.approve",
            buildJsonObject {
                put("room_id", roomId)
                put("member_id", action.memberId)
                put("task_id", action.taskId)
                action.executionGeneration?.let { put("execution_generation", it) }
                action.requestId?.let { put("request_id", it) }
                put("choice", choice) // "once" | "deny"
            },
        ).jsonObject
        return obj["approved"]?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun retryAction(roomId: String, action: BotRoomPendingAction): Boolean {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.retry",
            buildJsonObject {
                put("room_id", roomId)
                put("task_id", action.taskId)
                put("member_id", action.memberId)
                action.executionGeneration?.let { put("execution_generation", it) }
            },
        ).jsonObject
        return obj["retried"]?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun discardAction(roomId: String, action: BotRoomPendingAction): Boolean {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.discard",
            buildJsonObject {
                put("room_id", roomId)
                put("task_id", action.taskId)
                put("member_id", action.memberId)
                action.executionGeneration?.let { put("execution_generation", it) }
            },
        ).jsonObject
        return obj["discarded"]?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun renameRoom(roomId: String, newName: String): BotGroupRoom {
        val gw = pool.shared()
        gw.connect()
        val obj = gw.call(
            "groups.rename",
            buildJsonObject {
                put("room_id", roomId)
                put("event_id", UUID.randomUUID().toString())
                put("name", newName.trim().take(200))
            },
        ).jsonObject
        return HermesJson.decodeFromJsonElement(obj["room"]!!.jsonObject)
    }

    suspend fun disbandRoom(roomId: String) {
        val gw = pool.shared()
        gw.connect()
        gw.call("groups.disband", buildJsonObject { put("room_id", roomId) })
    }

    companion object {
        /**
         * Server deduplication ID for a client-sent room message: `"user:" + sha256(clientEventId)`.
         */
        fun serverEventIdForClient(clientEventId: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(clientEventId.toByteArray(Charsets.UTF_8))
            return "user:" + digest.joinToString("") { "%02x".format(it) }
        }
    }
}

data class BotRoomReplyTarget(
    val actorName: String,
    val memberHandle: String?,
    val quoteLine: String,
    val threadId: String?,
)

data class BotRoomUiState(
    val room: BotGroupRoom? = null,
    val driverStatus: BotRoomDriverStatus = BotRoomDriverStatus(),
    val events: List<BotRoomEvent> = emptyList(),
    val visibleCount: Int = 50,
    val isReadOnlyForeignAuthority: Boolean = false,
    val isDisbanded: Boolean = false,
    val replyTarget: BotRoomReplyTarget? = null,
    val pendingInFlightClientEventId: String? = null,
    val errorMessage: String? = null,
) {
    val visibleTimeline: List<BotRoomEvent>
        get() {
            val filtered = events.filter { it.isVisible }
            return if (filtered.size > visibleCount) filtered.takeLast(visibleCount) else filtered
        }
    val hasEarlierEvents: Boolean
        get() = events.count { it.isVisible } > visibleCount
}

/**
 * Reactive Group Bot Room state machine with adaptive 2s (busy) / 10s (idle) polling
 * and flat chronological timeline + inline Reply support.
 */
class BotRoomEngine(
    private val client: BotRoomClient,
    private val roomId: String,
    private val localAuthorityGatewayId: String?,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private var cursor: Long = 0L

    private val _state = MutableStateFlow(BotRoomUiState())
    val state: StateFlow<BotRoomUiState> = _state.asStateFlow()

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (true) {
                try {
                    refreshOnce()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    _state.update { it.copy(errorMessage = error.message ?: "Room sync failed.") }
                }
                val interval = if (_state.value.driverStatus.isBusy) 2_000L else 10_000L
                delay(interval)
            }
        }
    }

    suspend fun refreshOnce() {
        val snap = client.roomState(roomId)
        val foreignAuthority = localAuthorityGatewayId != null &&
            snap.room.authorityGatewayId != null &&
            snap.room.authorityGatewayId != localAuthorityGatewayId
        if (snap.room.isDisbanded) {
            _state.update { it.copy(room = snap.room, isDisbanded = true) }
            return
        }
        val page = client.roomLog(roomId, sinceSeq = cursor, limit = 200)
        cursor = page.cursor
        _state.update { current ->
            val merged = (current.events + page.events)
                .distinctBy { it.seq to it.eventId }
                .sortedBy { it.seq }
            current.copy(
                room = snap.room,
                driverStatus = snap.driverStatus,
                events = merged,
                isReadOnlyForeignAuthority = foreignAuthority,
                errorMessage = null,
            )
        }
    }

    fun selectReplyTarget(event: BotRoomEvent) {
        val memberHandle = event.actor?.profile?.let { if (it == "default") "hermes" else it }
        val actorName = event.actor?.displayName ?: memberHandle ?: "You"
        val firstLine = event.payload.text.orEmpty()
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.take(80)
            .orEmpty()
        _state.update {
            it.copy(
                replyTarget = BotRoomReplyTarget(
                    actorName = actorName,
                    memberHandle = if (event.kind == "message.member") memberHandle else null,
                    quoteLine = firstLine,
                    threadId = event.payload.threadId,
                ),
            )
        }
    }

    fun clearReplyTarget() {
        _state.update { it.copy(replyTarget = null) }
    }

    fun loadMoreEarlier() {
        _state.update { it.copy(visibleCount = it.visibleCount + 50) }
    }

    suspend fun send(text: String) {
        val reply = _state.value.replyTarget
        val threadId = reply?.threadId ?: UUID.randomUUID().toString()
        val clientEventId = UUID.randomUUID().toString()
        _state.update { it.copy(pendingInFlightClientEventId = clientEventId, errorMessage = null) }
        try {
            val event = client.sendMessage(roomId, text, threadId = threadId, eventId = clientEventId)
            _state.update { current ->
                current.copy(
                    events = (current.events + event).distinctBy { it.seq to it.eventId }.sortedBy { it.seq },
                    replyTarget = null,
                    pendingInFlightClientEventId = null,
                )
            }
            refreshOnce()
        } catch (error: Throwable) {
            _state.update { it.copy(errorMessage = error.message ?: "Failed to send room message.") }
            throw error
        }
    }

    suspend fun stop() {
        client.stopRoom(roomId)
        refreshOnce()
    }

    suspend fun approve(action: BotRoomPendingAction, allow: Boolean) {
        client.approveAction(roomId, action, if (allow) "once" else "deny")
        refreshOnce()
    }

    suspend fun retry(action: BotRoomPendingAction) {
        client.retryAction(roomId, action)
        refreshOnce()
    }

    suspend fun discard(action: BotRoomPendingAction) {
        client.discardAction(roomId, action)
        refreshOnce()
    }

    fun close() {
        pollJob?.cancel()
        scope.cancel()
    }
}
