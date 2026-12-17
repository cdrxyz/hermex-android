package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.network.HermesJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * JSON-RPC 2.0 WebSocket gateway client for Direct Hermes (`hermes serve`, `hermes dashboard`,
 * and gateway-hosted Hermes Webapp). Mirrors iOS `HermesGateway.swift` & `HermesCanonicalProtocol.swift`.
 */
class HermesGatewayClient(
    private val connection: HermesConnection,
    val profileScope: String? = null,
    private val heartbeatIntervalMillis: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val silenceWatchdogMillis: Long = DEFAULT_SILENCE_WATCHDOG_MS,
    private val handoverProbeMillis: Long = DEFAULT_HANDOVER_PROBE_MS,
) {
    sealed interface ConnectionState {
        data object Disconnected : ConnectionState
        data object Connecting : ConnectionState
        data class Ready(
            val replayEpoch: String?,
            val speaksCanonicalProtocol: Boolean,
            val supportsChangeEvents: Boolean,
        ) : ConnectionState
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private val nextRpcId = AtomicInteger(1)
    private val nextHeartbeatId = AtomicLong(1)
    private val nextDetachId = AtomicLong(1)
    private val pendingRpc = ConcurrentHashMap<Int, CompletableDeferred<JsonElement>>()
    private val pendingMethods = ConcurrentHashMap<Int, String>()

    // Canonical protocol subscription ref-counting keyed by "profile|sessionId"
    private data class SubscriptionEntry(val subscriptionId: String, val refCount: Int)
    private val subscriptions = ConcurrentHashMap<String, SubscriptionEntry>()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var lastFrameMillis: Long = 0L

    @Volatile
    private var heartbeatJob: Job? = null

    @Volatile
    private var readyDeferred: CompletableDeferred<ConnectionState.Ready>? = null

    @Volatile
    private var handoverDeferred: CompletableDeferred<Unit>? = null

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<HermesGatewayEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<HermesGatewayEvent> = _events.asSharedFlow()

    private val _serverRequests = MutableSharedFlow<HermesServerRequest>(extraBufferCapacity = 64)
    val serverRequests: SharedFlow<HermesServerRequest> = _serverRequests.asSharedFlow()

    private val _disconnects = MutableSharedFlow<HermesFailure>(extraBufferCapacity = 16)
    val disconnects: SharedFlow<HermesFailure> = _disconnects.asSharedFlow()

    val speaksCanonicalProtocol: Boolean
        get() = (_state.value as? ConnectionState.Ready)?.speaksCanonicalProtocol == true

    val isConnected: Boolean
        get() = _state.value is ConnectionState.Ready && webSocket != null

    fun hasSubscription(profile: String?, sessionId: String): Boolean {
        if (!isConnected) return false
        if (!speaksCanonicalProtocol) return true
        val key = "${profile.orEmpty()}|$sessionId"
        return subscriptions.containsKey(key)
    }

    val replayEpoch: String?
        get() = (_state.value as? ConnectionState.Ready)?.replayEpoch

    /**
     * Connects (or reuses an existing Ready socket), completes the `gateway.ready` handshake,
     * sends `client.capabilities`, and starts the 15s heartbeat + 45s silence watchdog.
     */
    suspend fun connect(): ConnectionState.Ready = connectMutex.withLock {
        val current = _state.value
        if (current is ConnectionState.Ready && webSocket != null) {
            return@withLock current
        }
        return@withLock connectInternal()
    }

    private suspend fun connectInternal(): ConnectionState.Ready {
        _state.value = ConnectionState.Connecting
        val topology = connection.signIn()
        val effectiveProfile = profileScope?.takeIf { it.isNotBlank() && topology.usesPerProfileSockets }

        val ticketOrToken = connection.mintWebSocketTicket(profile = effectiveProfile)
        val query = linkedMapOf<String, String?>()
        if (!topology.authRequired) {
            query["token"] = ticketOrToken
        }
        if (topology.relaysSessions && !effectiveProfile.isNullOrBlank()) {
            query["profile"] = effectiveProfile
        }

        val wsUrl = HermesAddress.resolveWebSocketUrl(
            baseUrl = connection.baseUrl,
            relativePath = "/api/ws",
            queryParameters = query,
        )
        val reqBuilder = Request.Builder().url(wsUrl)
        if (topology.authRequired) {
            reqBuilder.header(
                "Sec-WebSocket-Protocol",
                "hermes-gateway-v1, hermes-gateway-ticket.$ticketOrToken",
            )
        }
        connection.currentCustomHeaders().forEach { header ->
            reqBuilder.header(header.name, header.value)
        }

        val ready = CompletableDeferred<ConnectionState.Ready>()
        readyDeferred = ready
        lastFrameMillis = System.currentTimeMillis()

        val ws = connection.webSocketOkHttpClient.newWebSocket(
            reqBuilder.build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    lastFrameMillis = System.currentTimeMillis()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    lastFrameMillis = System.currentTimeMillis()
                    handoverDeferred?.complete(Unit)
                    handleInboundText(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val failure = classifyClose(code, reason)
                    handleSocketDropped(webSocket, failure)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val statusCode = response?.code
                    val failure = when {
                        statusCode == 408 || statusCode == 429 || (statusCode != null && statusCode in 500..599) ->
                            HermesFailure.Transport("Gateway temporarily unavailable (HTTP $statusCode).", t)
                        statusCode != null && statusCode != 101 ->
                            HermesFailure.UpgradeRefused(statusCode, "Gateway rejected WebSocket upgrade (HTTP $statusCode).")
                        else -> HermesFailure.Transport(t.message ?: "WebSocket transport failure.", t)
                    }
                    handleSocketDropped(webSocket, failure)
                }
            },
        )
        webSocket = ws

        val readyState = try {
            withTimeout(topology.handshakeTimeoutMillis) {
                ready.await()
            }
        } catch (error: Throwable) {
            ws.cancel()
            if (webSocket === ws) {
                webSocket = null
                _state.value = ConnectionState.Disconnected
            }
            if (error is HermesFailure) throw error
            throw HermesFailure.Transport("Timed out waiting for Hermes gateway.ready.", error)
        }

        _state.value = readyState
        startHeartbeat(ws)

        // Advertise server_requests capability (ignore -32601 on hosts < 0.21.4)
        runCatching {
            callInternal(
                method = "client.capabilities",
                params = buildJsonObject { put("server_requests", true) },
                timeoutMillis = 10_000L,
                trackUnavailable = false,
            )
        }

        return readyState
    }

    /**
     * Executes a JSON-RPC 2.0 call over this WebSocket, connecting first if needed.
     */
    suspend fun call(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMillis: Long = DEFAULT_RPC_TIMEOUT_MS,
    ): JsonElement {
        if (_state.value !is ConnectionState.Ready || webSocket == null) {
            connect()
        }
        return callInternal(method, params, timeoutMillis, trackUnavailable = true)
    }

    private suspend fun callInternal(
        method: String,
        params: JsonObject,
        timeoutMillis: Long,
        trackUnavailable: Boolean,
    ): JsonElement {
        val ws = webSocket ?: throw HermesFailure.Transport("Gateway socket is not connected.")
        val id = nextRpcId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        pendingRpc[id] = deferred
        if (trackUnavailable) {
            pendingMethods[id] = method
        }
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        val sent = ws.send(HermesJson.encodeToString(JsonObject.serializer(), frame))
        if (!sent) {
            pendingRpc.remove(id)
            pendingMethods.remove(id)
            throw HermesFailure.Transport("Failed to enqueue RPC '$method' on gateway socket.")
        }
        return try {
            withTimeout(timeoutMillis) {
                deferred.await()
            }
        } catch (error: Throwable) {
            pendingRpc.remove(id)
            pendingMethods.remove(id)
            if (error is HermesFailure) throw error
            throw HermesFailure.Transport("RPC '$method' timed out.", error)
        }
    }

    /**
     * Sends a bare JSON-RPC 2.0 response frame for a server request (canonical sudo/secret/vault/theme).
     */
    fun sendServerRequestReply(requestId: String, result: JsonObject): Boolean {
        val ws = webSocket ?: return false
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("result", result)
        }
        return ws.send(HermesJson.encodeToString(JsonObject.serializer(), frame))
    }

    /**
     * Records a canonical subscription ref for `(profile, sessionId)`.
     */
    fun retainSubscription(profile: String?, sessionId: String, subscriptionId: String) {
        if (!speaksCanonicalProtocol) return
        val key = "${profile.orEmpty()}|$sessionId"
        subscriptions.compute(key) { _, existing ->
            SubscriptionEntry(
                subscriptionId = subscriptionId,
                refCount = (existing?.refCount ?: 0) + 1,
            )
        }
    }

    /**
     * Decrements a canonical subscription ref and sends fire-and-forget `session.detach` on 0.
     */
    fun releaseSubscription(profile: String?, sessionId: String) {
        if (!speaksCanonicalProtocol) return
        val key = "${profile.orEmpty()}|$sessionId"
        var toDetach: String? = null
        subscriptions.compute(key) { _, existing ->
            if (existing == null) {
                null
            } else if (existing.refCount <= 1) {
                toDetach = existing.subscriptionId
                null
            } else {
                existing.copy(refCount = existing.refCount - 1)
            }
        }
        val subId = toDetach ?: return
        val ws = webSocket ?: return
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "detach-${nextDetachId.getAndIncrement()}")
            put("method", "session.detach")
            put("params", buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
                put("session_id", sessionId)
                put("subscription_id", subId)
            })
        }
        ws.send(HermesJson.encodeToString(JsonObject.serializer(), frame))
    }

    /**
     * Probes socket liveness after a network handover (8s deadline); drops socket if silent.
     */
    suspend fun probeLiveness() {
        val ws = webSocket ?: return
        if (_state.value !is ConnectionState.Ready) return
        val probe = CompletableDeferred<Unit>()
        handoverDeferred = probe
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "probe")
            put("method", "gateway.ping")
            put("params", buildJsonObject {})
        }
        if (!ws.send(HermesJson.encodeToString(JsonObject.serializer(), frame))) {
            disconnect(markRecheck = true)
            return
        }
        val ok = runCatching {
            withTimeout(handoverProbeMillis) { probe.await() }
            true
        }.getOrDefault(false)
        if (!ok) {
            disconnect(markRecheck = true)
        }
    }

    fun disconnect(markRecheck: Boolean = true) {
        heartbeatJob?.cancel()
        heartbeatJob = null
        subscriptions.clear()
        val ws = webSocket
        webSocket = null
        ws?.close(1000, "client_disconnect")
        if (markRecheck) {
            connection.markShapeNeedsRecheck()
        }
        _state.value = ConnectionState.Disconnected
        failAllPending(HermesFailure.Transport("Gateway disconnected."))
    }

    fun close() {
        disconnect(markRecheck = false)
        scope.cancel()
    }

    private fun startHeartbeat(ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (webSocket === ws) {
                delay(heartbeatIntervalMillis)
                if (webSocket !== ws) break
                val silentFor = System.currentTimeMillis() - lastFrameMillis
                if (silentFor >= silenceWatchdogMillis) {
                    handleSocketDropped(ws, HermesFailure.Transport("Hermes gateway stopped responding."))
                    ws.cancel()
                    break
                }
                val ping = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", "heartbeat-${nextHeartbeatId.getAndIncrement()}")
                    put("method", "gateway.ping")
                    put("params", buildJsonObject {})
                }
                if (!ws.send(HermesJson.encodeToString(JsonObject.serializer(), ping))) {
                    handleSocketDropped(ws, HermesFailure.Transport("Failed to send gateway heartbeat."))
                    ws.cancel()
                    break
                }
            }
        }
    }

    internal fun handleInboundText(text: String) {
        val root = runCatching { HermesJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val method = root["method"]?.jsonPrimitive?.contentOrNull
        val idElement = root["id"]

        // 1. Event frame: method == "event"
        if (method == "event") {
            val params = root["params"] as? JsonObject ?: return
            val eventType = params["type"]?.jsonPrimitive?.contentOrNull ?: return
            val payload = (params["payload"] as? JsonObject) ?: JsonObject(emptyMap())
            val event = HermesGatewayEvent(
                type = eventType,
                sessionId = params["session_id"]?.jsonPrimitive?.contentOrNull
                    ?: payload["session_id"]?.jsonPrimitive?.contentOrNull,
                seq = params["seq"]?.jsonPrimitive?.longOrNull,
                executionGeneration = params["execution_generation"]?.jsonPrimitive?.longOrNull
                    ?: payload["execution_generation"]?.jsonPrimitive?.longOrNull,
                admissionId = params["admission_id"]?.jsonPrimitive?.contentOrNull
                    ?: payload["admission_id"]?.jsonPrimitive?.contentOrNull,
                payload = payload,
                rawParams = params,
            )
            if (eventType == "gateway.ready") {
                val readyState = ConnectionState.Ready(
                    replayEpoch = payload["replay_epoch"]?.jsonPrimitive?.contentOrNull,
                    speaksCanonicalProtocol = payload["session_authority"]?.jsonPrimitive?.booleanOrNull == true,
                    supportsChangeEvents = payload["change_events"]?.jsonPrimitive?.booleanOrNull == true,
                )
                readyDeferred?.complete(readyState)
            }
            _events.tryEmit(event)
            return
        }

        // 2. JSON-RPC server request: string id + non-empty method
        if (idElement is JsonPrimitive && idElement.isString && !method.isNullOrBlank()) {
            val params = (root["params"] as? JsonObject) ?: JsonObject(emptyMap())
            _serverRequests.tryEmit(
                HermesServerRequest(
                    id = idElement.content,
                    method = method,
                    params = params,
                ),
            )
            return
        }

        // 3. RPC reply: integer id
        val intId = (idElement as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return
        val deferred = pendingRpc.remove(intId) ?: return
        val rpcMethod = pendingMethods.remove(intId)
        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val code = errorObj["code"]?.jsonPrimitive?.intOrNull ?: -1
            val message = errorObj["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val data = errorObj["data"] as? JsonObject
            if (code == -32601 && rpcMethod != null) {
                connection.unavailableMethods.add(rpcMethod)
            }
            val reason = data?.get("reason")?.jsonPrimitive?.contentOrNull
            val failure: HermesFailure = when {
                speaksCanonicalProtocol && (reason == "stale_generation" || reason == "revision_conflict") ->
                    HermesFailure.FenceRefusal(
                        reason = reason,
                        revision = data["revision"]?.jsonPrimitive?.longOrNull,
                        generation = data["generation"]?.jsonPrimitive?.longOrNull
                            ?: data["execution_generation"]?.jsonPrimitive?.longOrNull,
                    )
                code == 4001 && rpcMethod == "session.resume" ->
                    HermesFailure.ResumeRefused(reason ?: message.ifBlank { "Session could not be resumed." })
                code == 4001 && rpcMethod == "session.create" ->
                    HermesFailure.CreateRefused(
                        data?.get("field")?.jsonPrimitive?.contentOrNull ?: reason ?: message.ifBlank { "Session could not be created." },
                    )
                else -> HermesFailure.RpcError(code, message, data)
            }
            deferred.completeExceptionally(failure)
            return
        }

        val result = root["result"] ?: JsonNull
        deferred.complete(result)
    }

    private fun handleSocketDropped(ws: WebSocket, failure: HermesFailure) {
        if (webSocket !== ws && readyDeferred == null) return
        heartbeatJob?.cancel()
        heartbeatJob = null
        subscriptions.clear()
        if (webSocket === ws) {
            webSocket = null
        }
        connection.markShapeNeedsRecheck()
        _state.value = ConnectionState.Disconnected
        readyDeferred?.let {
            if (!it.isCompleted) it.completeExceptionally(failure)
        }
        readyDeferred = null
        failAllPending(failure)
        _disconnects.tryEmit(failure)
    }

    private fun failAllPending(failure: HermesFailure) {
        val ids = pendingRpc.keys.toList()
        ids.forEach { id ->
            pendingMethods.remove(id)
            pendingRpc.remove(id)?.completeExceptionally(failure)
        }
    }

    companion object {
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 15_000L
        const val DEFAULT_SILENCE_WATCHDOG_MS = 45_000L
        const val DEFAULT_HANDOVER_PROBE_MS = 8_000L
        const val DEFAULT_RPC_TIMEOUT_MS = 30_000L

        private val TRANSIENT_4513_REASONS = setOf(
            "dial_failed",
            "dial_refused",
            "ticket_unavailable",
            "gateway_starting",
            "gateway_draining",
        )

        internal fun classifyClose(code: Int, reason: String?): HermesFailure {
            val trimmed = reason?.trim().orEmpty()
            return when (code) {
                4513 -> {
                    val afterColon = trimmed.substringAfter(':', missingDelimiterValue = trimmed).trim()
                    if (afterColon in TRANSIENT_4513_REASONS) {
                        HermesFailure.Transport("Hermes gateway is restarting ($afterColon).")
                    } else {
                        HermesFailure.GatewayUnavailable(code, trimmed.ifBlank { null })
                    }
                }
                4514 -> HermesFailure.Transport("Hermes gateway connection dropped under relay.")
                else -> HermesFailure.Transport(
                    if (trimmed.isNotBlank()) "Gateway closed ($code): $trimmed" else "Gateway closed ($code).",
                )
            }
        }
    }
}

/**
 * Manages the shared gateway socket + per-profile sockets for a single [HermesConnection],
 * along with the coalesced 1s `HermesChangeFeed` (`sessions.changed`, `projects.changed`,
 * `cron.changed`, `skills.changed`).
 */
class HermesGatewayPool(
    val connection: HermesConnection,
) {
    enum class ChangeTopic(val eventType: String) {
        SESSIONS("sessions.changed"),
        PROJECTS("projects.changed"),
        CRON("cron.changed"),
        SKILLS("skills.changed"),
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sharedClient = HermesGatewayClient(connection, profileScope = null)
    private val profileClients = ConcurrentHashMap<String, HermesGatewayClient>()
    private val changeDebounceJobs = ConcurrentHashMap<ChangeTopic, Job>()

    private val _changes = MutableSharedFlow<ChangeTopic>(extraBufferCapacity = 32)
    val changes: SharedFlow<ChangeTopic> = _changes.asSharedFlow()

    init {
        scope.launch {
            sharedClient.events.collect { event ->
                val topic = ChangeTopic.entries.firstOrNull { it.eventType == event.type } ?: return@collect
                scheduleCoalescedChange(topic)
            }
        }
    }

    fun shared(): HermesGatewayClient = sharedClient

    /**
     * Returns the appropriate gateway client for [profile]:
     * - On legacy single-socket dashboards: returns [sharedClient].
     * - On Gateway Webapp or Relayed 1.0 Dashboard: returns a per-profile socket (probing the shared
     *   socket on 403/4513 to distinguish `ProfileNotServed` from host downtime).
     */
    suspend fun forProfile(profile: String?): HermesGatewayClient {
        val topology = connection.signIn()
        val cleanProfile = profile?.trim()?.takeIf { it.isNotEmpty() }
        if (!topology.usesPerProfileSockets || cleanProfile == null) {
            sharedClient.connect()
            return sharedClient
        }
        val client = profileClients.computeIfAbsent(cleanProfile) {
            HermesGatewayClient(connection, profileScope = it)
        }
        try {
            client.connect()
            return client
        } catch (error: HermesFailure) {
            val maybeUnserved = (error is HermesFailure.UpgradeRefused && error.statusCode == 403) ||
                error is HermesFailure.GatewayUnavailable
            if (maybeUnserved) {
                val sharedWorks = runCatching { sharedClient.connect(); true }.getOrDefault(false)
                if (sharedWorks) {
                    val refreshed = runCatching { connection.signIn(force = true) }.getOrNull()
                    throw HermesFailure.ProfileNotServed(
                        profile = cleanProfile,
                        reason = refreshed?.multiplexStandaloneReason,
                    )
                }
            }
            throw error
        }
    }

    suspend fun probeAllLiveness() {
        sharedClient.probeLiveness()
        profileClients.values.forEach { it.probeLiveness() }
    }

    fun disconnectAll(markRecheck: Boolean = true) {
        sharedClient.disconnect(markRecheck)
        profileClients.values.forEach { it.disconnect(markRecheck) }
    }

    fun closeAll() {
        changeDebounceJobs.values.forEach { it.cancel() }
        changeDebounceJobs.clear()
        sharedClient.close()
        profileClients.values.forEach { it.close() }
        profileClients.clear()
        scope.cancel()
    }

    private fun scheduleCoalescedChange(topic: ChangeTopic) {
        changeDebounceJobs[topic]?.cancel()
        changeDebounceJobs[topic] = scope.launch {
            delay(1_000L)
            _changes.emit(topic)
        }
    }
}
