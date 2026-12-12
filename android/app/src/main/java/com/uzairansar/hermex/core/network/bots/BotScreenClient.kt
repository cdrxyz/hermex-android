package com.uzairansar.hermex.core.network.bots

import com.uzairansar.hermex.core.network.hermes.HermesAddress
import com.uzairansar.hermex.core.network.hermes.HermesConnection
import com.uzairansar.hermex.core.network.hermes.HermesFailure
import com.uzairansar.hermex.core.network.hermes.HermesGatewayPool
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class BotScreenSource {
    BOT_DESKTOP,  // Stock Linux Xvnc / sandbox display.* RPC
    HOST_DESKTOP, // macOS / Windows hermex-screen plugin
}

enum class BotScreenPhase {
    IDLE,
    PROBING,
    STARTING,
    WATCHING,
    TAKING_OVER,
    CONTROLLING,
    PLUGIN_NOT_INSTALLED,
    PLUGIN_NEEDS_RESTART,
    UNAVAILABLE,
    FAILED,
}

data class BotScreenFrame(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray,
    val frameSequence: Long,
)

data class BotScreenState(
    val profile: String,
    val phase: BotScreenPhase = BotScreenPhase.IDLE,
    val source: BotScreenSource? = null,
    val leaseHolder: String? = null, // "agent" | "human"
    val viewerId: String? = null,
    val isHoldingControl: Boolean = false,
    val showIdleWarning: Boolean = false,
    val frame: BotScreenFrame? = null,
    val statusMessage: String? = null,
)

/**
 * Dual-source Bot Screen controller (stock Linux `display.*` RPC + `hermex-screen` plugin),
 * RFB 3.8 WebSocket streaming (1-frame-in-flight pacing @ ~15 fps, 25s pings, 1011 close invariant),
 * and 14m warning / 15m auto-release lease idle policy.
 *
 * Mirrors iOS `ScreenSession.swift`, `ScreenControl.swift`, and `RFBClient.swift`.
 */
class BotScreenClient(
    private val pool: HermesGatewayPool,
    private val profile: String,
) {
    private val conn: HermesConnection get() = pool.connection
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var decoder: RfbDecoder? = null

    @Volatile
    private var lastFrameMillis: Long = 0L

    @Volatile
    private var lastInputMillis: Long = 0L

    @Volatile
    private var frameSeq: Long = 0L

    private var idleWatchJob: Job? = null

    private val _state = MutableStateFlow(BotScreenState(profile = profile))
    val state: StateFlow<BotScreenState> = _state.asStateFlow()

    suspend fun connect(takeOverWhenLive: Boolean = false) {
        _state.update { it.copy(phase = BotScreenPhase.PROBING, statusMessage = null) }
        val gw = pool.shared()
        gw.connect()

        // 1. Always probe stock display.status first
        val stockStatus = try {
            gw.call("display.status", buildJsonObject { put("profile", profile) }).jsonObject
        } catch (error: HermesFailure.RpcError) {
            if (error.code == -32601) {
                _state.update { it.copy(phase = BotScreenPhase.UNAVAILABLE, statusMessage = "Bot Screen is not supported on this host.") }
                return
            }
            throw error
        }

        val stockSupported = stockStatus["supported"]?.jsonPrimitive?.booleanOrNull == true
        if (stockSupported) {
            connectBotDesktop(takeOverWhenLive, stockStatus)
        } else {
            connectHostDesktop(takeOverWhenLive)
        }
    }

    private suspend fun connectBotDesktop(takeOverWhenLive: Boolean, initialStatus: JsonObject) {
        val gw = pool.shared()
        val running = initialStatus["running"]?.jsonPrimitive?.booleanOrNull == true
        if (!running) {
            _state.update { it.copy(phase = BotScreenPhase.STARTING, source = BotScreenSource.BOT_DESKTOP) }
            gw.call("display.start", buildJsonObject { put("profile", profile) }, timeoutMillis = 120_000L)
        }
        val observe = gw.call("display.observe", buildJsonObject { put("profile", profile) }).jsonObject
        val ticket = observe["ticket"]?.jsonPrimitive?.contentOrNull
            ?: throw HermesFailure.Transport("Host did not return a display ticket.")
        val viewerId = observe["viewer_id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString()
        val holder = (observe["lease"] as? JsonObject)?.get("holder")?.jsonPrimitive?.contentOrNull

        _state.update {
            it.copy(
                source = BotScreenSource.BOT_DESKTOP,
                viewerId = viewerId,
                leaseHolder = holder,
                phase = BotScreenPhase.WATCHING,
            )
        }
        val wsUrl = HermesAddress.resolveWebSocketUrl(
            conn.baseUrl,
            "/api/display/ws",
            mapOf("display_ticket" to ticket),
        )
        openRfbSocket(wsUrl)
        if (takeOverWhenLive) {
            takeOver()
        }
    }

    private suspend fun connectHostDesktop(takeOverWhenLive: Boolean) {
        try {
            conn.getJson("/api/plugins/hermex-screen/capabilities")
        } catch (error: HermesFailure.Http) {
            val msg = error.message
            when {
                error.statusCode == 404 && msg.contains("Plugin not found", ignoreCase = true) -> {
                    _state.update {
                        it.copy(
                            source = BotScreenSource.HOST_DESKTOP,
                            phase = BotScreenPhase.PLUGIN_NOT_INSTALLED,
                            statusMessage = "Install the hermex-screen plugin on your Hermes host to view its desktop.",
                        )
                    }
                    return
                }
                error.statusCode == 404 -> {
                    _state.update {
                        it.copy(
                            source = BotScreenSource.HOST_DESKTOP,
                            phase = BotScreenPhase.PLUGIN_NEEDS_RESTART,
                            statusMessage = "Restart your Hermes host to activate hermex-screen.",
                        )
                    }
                    return
                }
                else -> throw error
            }
        }

        val observe = conn.postJson("/api/plugins/hermex-screen/observe", buildJsonObject {}).jsonObject
        val streamTicket = observe["stream_ticket"]?.jsonPrimitive?.contentOrNull
            ?: throw HermesFailure.Transport("hermex-screen did not return a stream ticket.")
        val viewerId = observe["viewer_id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString()
        val holder = (observe["lease"] as? JsonObject)?.get("holder")?.jsonPrimitive?.contentOrNull
        val topo = conn.signIn()
        val wsTicketOrToken = conn.mintWebSocketTicket(profile = null)
        val query = linkedMapOf<String, String?>("stream_ticket" to streamTicket)
        if (topo.authRequired) query["ticket"] = wsTicketOrToken else query["token"] = wsTicketOrToken

        _state.update {
            it.copy(
                source = BotScreenSource.HOST_DESKTOP,
                viewerId = viewerId,
                leaseHolder = holder,
                phase = BotScreenPhase.WATCHING,
            )
        }
        val wsUrl = HermesAddress.resolveWebSocketUrl(conn.baseUrl, "/api/plugins/hermex-screen/stream", query)
        openRfbSocket(wsUrl)
        if (takeOverWhenLive) {
            takeOver()
        }
    }

    suspend fun takeOver() {
        val st = _state.value
        val viewerId = st.viewerId ?: return
        _state.update { it.copy(phase = BotScreenPhase.TAKING_OVER) }
        when (st.source) {
            BotScreenSource.BOT_DESKTOP -> {
                pool.shared().call(
                    "display.lease.acquire",
                    buildJsonObject {
                        put("profile", profile)
                        put("viewer_id", viewerId)
                    },
                )
            }
            BotScreenSource.HOST_DESKTOP -> {
                conn.postJson("/api/plugins/hermex-screen/lease/acquire", buildJsonObject { put("viewer_id", viewerId) })
            }
            null -> return
        }
        lastInputMillis = System.currentTimeMillis()
        _state.update {
            it.copy(
                phase = BotScreenPhase.CONTROLLING,
                isHoldingControl = true,
                leaseHolder = "human",
                showIdleWarning = false,
            )
        }
        startIdlePolicyWatch()
    }

    suspend fun handBack(force: Boolean = false) {
        idleWatchJob?.cancel()
        val st = _state.value
        val viewerId = if (force) null else st.viewerId
        when (st.source) {
            BotScreenSource.BOT_DESKTOP -> {
                pool.shared().call(
                    "display.lease.release",
                    buildJsonObject {
                        put("profile", profile)
                        put("force", true)
                        if (viewerId != null) put("viewer_id", viewerId)
                    },
                )
            }
            BotScreenSource.HOST_DESKTOP -> {
                runCatching {
                    conn.postJson(
                        "/api/plugins/hermex-screen/lease/release",
                        buildJsonObject {
                            put("force", true)
                            if (viewerId != null) put("viewer_id", viewerId)
                        },
                    )
                }.onFailure {
                    // Fallback to stock display.lease.release if plugin route is unavailable
                    runCatching {
                        pool.shared().call("display.lease.release", buildJsonObject { put("profile", profile); put("force", true) })
                    }
                }
            }
            null -> Unit
        }
        _state.update {
            it.copy(
                phase = if (webSocket != null) BotScreenPhase.WATCHING else BotScreenPhase.IDLE,
                isHoldingControl = false,
                leaseHolder = "agent",
                showIdleWarning = false,
            )
        }
    }

    suspend fun installScreenPlugin() {
        conn.postJson(
            "/api/dashboard/agent-plugins/install",
            buildJsonObject {
                put("identifier", "uzairansaruzi/hermex-screen")
                put("enable", true)
                put("force", true)
            },
            deadline = HermesConnection.Deadline.PROVISIONING,
        )
        _state.update {
            it.copy(
                phase = BotScreenPhase.PLUGIN_NEEDS_RESTART,
                statusMessage = "hermex-screen installed. Restart your Hermes host to activate it.",
            )
        }
    }

    fun sendPointer(buttonMask: Int, x: Int, y: Int) {
        if (!_state.value.isHoldingControl) return
        lastInputMillis = System.currentTimeMillis()
        _state.update { it.copy(showIdleWarning = false) }
        webSocket?.send(RfbDecoder.buildPointerEvent(buttonMask, x, y).toByteString())
    }

    fun sendKey(keysym: Int, down: Boolean) {
        if (!_state.value.isHoldingControl) return
        lastInputMillis = System.currentTimeMillis()
        _state.update { it.copy(showIdleWarning = false) }
        webSocket?.send(RfbDecoder.buildKeyEvent(keysym, down).toByteString())
    }

    fun sendText(text: String) {
        if (!_state.value.isHoldingControl) return
        text.forEach { ch ->
            val keysym = ch.code
            sendKey(keysym, down = true)
            sendKey(keysym, down = false)
        }
    }

    fun keepControl() {
        lastInputMillis = System.currentTimeMillis()
        _state.update { it.copy(showIdleWarning = false) }
        // Send zero-delta pointer ping on hostDesktop to reset host idle timer
        sendPointer(0, 0, 0)
    }

    /**
     * Critical close invariant: ALWAYS closes with 1011 (`internalServerError`), NEVER 1000/1001,
     * so human control lease persists across app backgrounding.
     */
    fun disconnectStreamPreservingHold() {
        val ws = webSocket
        webSocket = null
        ws?.close(1011, "client_suspend")
        decoder?.close()
        decoder = null
    }

    fun close() {
        idleWatchJob?.cancel()
        disconnectStreamPreservingHold()
        scope.cancel()
    }

    private fun openRfbSocket(wsUrl: String) {
        disconnectStreamPreservingHold()
        val rfb = RfbDecoder()
        decoder = rfb

        val reqBuilder = Request.Builder().url(wsUrl)
        conn.currentCustomHeaders().forEach { reqBuilder.header(it.name, it.value) }
        val wsClient = conn.webSocketOkHttpClient.newBuilder()
            .pingInterval(25, TimeUnit.SECONDS)
            .build()

        webSocket = wsClient.newWebSocket(
            reqBuilder.build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val actions = rfb.feed(bytes.toByteArray())
                    actions.forEach { action ->
                        when (action) {
                            is RfbDecoder.Action.SendBytes -> webSocket.send(action.bytes.toByteString())
                            is RfbDecoder.Action.FrameUpdated -> {
                                frameSeq += 1
                                _state.update {
                                    it.copy(
                                        frame = BotScreenFrame(
                                            width = action.width,
                                            height = action.height,
                                            argbPixels = action.argbPixels,
                                            frameSequence = frameSeq,
                                        ),
                                    )
                                }
                                // 1-frame-in-flight pacing throttled to ~15 fps (66 ms)
                                scope.launch {
                                    val elapsed = System.currentTimeMillis() - lastFrameMillis
                                    if (elapsed < MIN_FRAME_INTERVAL_MS) {
                                        delay(MIN_FRAME_INTERVAL_MS - elapsed)
                                    }
                                    lastFrameMillis = System.currentTimeMillis()
                                    val nextReq = RfbDecoder.buildFramebufferUpdateRequest(
                                        0, 0, action.width, action.height,
                                        incremental = !action.requestFullNext,
                                    )
                                    webSocket.send(nextReq.toByteString())
                                }
                            }
                            is RfbDecoder.Action.Error -> {
                                _state.update { it.copy(phase = BotScreenPhase.FAILED, statusMessage = action.message) }
                                webSocket.close(1011, "rfb_error")
                            }
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleCloseCode(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    _state.update {
                        it.copy(
                            phase = BotScreenPhase.FAILED,
                            statusMessage = t.message ?: "Screen stream disconnected.",
                        )
                    }
                }
            },
        )
    }

    private fun handleCloseCode(code: Int, reason: String) {
        when (code) {
            4000 -> _state.update {
                it.copy(phase = BotScreenPhase.WATCHING, isHoldingControl = false, statusMessage = "Another viewer took control.")
            }
            4001 -> _state.update {
                it.copy(phase = BotScreenPhase.FAILED, statusMessage = reason.ifBlank { "Screen capture stopped on host." })
            }
            4002 -> _state.update {
                it.copy(phase = BotScreenPhase.WATCHING, isHoldingControl = false, statusMessage = "Control handed back to agent.")
            }
            1003 -> _state.update {
                it.copy(phase = BotScreenPhase.FAILED, statusMessage = "RFB protocol error.")
            }
        }
    }

    private fun startIdlePolicyWatch() {
        idleWatchJob?.cancel()
        idleWatchJob = scope.launch {
            while (_state.value.isHoldingControl) {
                delay(15_000L)
                val idleMs = System.currentTimeMillis() - lastInputMillis
                when {
                    idleMs >= IDLE_AUTORELEASE_MS -> {
                        runCatching { handBack(force = false) }
                        break
                    }
                    idleMs >= IDLE_WARNING_MS -> {
                        _state.update { it.copy(showIdleWarning = true) }
                    }
                }
            }
        }
    }

    companion object {
        private const val MIN_FRAME_INTERVAL_MS = 66L
        private const val IDLE_WARNING_MS = 14L * 60L * 1000L
        private const val IDLE_AUTORELEASE_MS = 15L * 60L * 1000L

        fun viewerHash(viewerId: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(viewerId.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(12)
        }
    }
}
