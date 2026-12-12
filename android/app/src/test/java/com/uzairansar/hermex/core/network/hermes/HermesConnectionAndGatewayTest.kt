package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.network.HermesJson
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HermesConnectionAndGatewayTest {
    private lateinit var server: MockWebServer
    private val httpClient = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun probeDetectsRelayedHermesDashboardAndOfferedSignInMethods() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body(
                    """
                    {
                      "auth_required": true,
                      "version": "1.0.0",
                      "install_id": "inst-123",
                      "auth_providers": ["basic"],
                      "auth_flows": ["native_pkce"],
                      "session_relay": {"mode": "gateway"}
                    }
                    """.trimIndent(),
                )
                .build(),
        )

        val result = HermesConnection.probe(server.url("/"), httpClient)
        assertTrue(result is HermesProbeResult.HermesDetected)
        val topo = (result as HermesProbeResult.HermesDetected).topology
        assertTrue(topo.authRequired)
        assertTrue(topo.relaysSessions)
        assertEquals("inst-123", topo.publicInstallId)
        assertEquals(listOf(HermesSignInMethod.PASSWORD, HermesSignInMethod.BROWSER_PKCE), topo.offeredSignInMethods)
    }

    @Test
    fun probeFlagsInvalidHostHeaderWithoutFallingBackToWebUi() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(400)
                .addHeader("Content-Type", "application/json")
                .body("""{"detail":"Invalid Host header: evil.example"}""")
                .build(),
        )

        val result = HermesConnection.probe(server.url("/"), httpClient)
        assertTrue(result is HermesProbeResult.InvalidHostHeader)
    }

    @Test
    fun signInEnforcesMinimumVersionAndTofuInstallId() = runTest {
        // Outdated version 0.21.2 must be rejected before login
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"auth_required":true,"version":"0.21.2","install_id":"inst-old"}""")
                .build(),
        )

        val creds = HermesServerCredentials(connectionId = "c1", authMode = HermesAuthMode.PASSWORD, password = "pw")
        val conn = HermesConnection(server.url("/"), httpClient, credentialsProvider = { creds })
        val outdatedError = runCatching { conn.signIn() }.exceptionOrNull()
        assertTrue(outdatedError is HermesFailure.Outdated)

        // TOFU install_id mismatch must be rejected
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"auth_required":true,"version":"1.0.0","install_id":"inst-different"}""")
                .build(),
        )
        val pinnedCreds = creds.copy(installId = "inst-expected")
        val conn2 = HermesConnection(server.url("/"), httpClient, credentialsProvider = { pinnedCreds })
        val tofuError = runCatching { conn2.signIn() }.exceptionOrNull()
        assertTrue(tofuError is HermesFailure.DifferentHost)
    }

    @Test
    fun signInDetectsGatewayWebappAndOpenGatewayListener() = runTest {
        // 1. Open gateway listener without session token -> HermesFailure.GatewayListener
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"auth_required":false,"version":"1.0.0"}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html")
                .body("""<html><script>window.__HERMES_AUTH_REQUIRED__ = false;</script></html>""")
                .build(),
        )
        val openCreds = HermesServerCredentials(connectionId = "c-open", authMode = HermesAuthMode.OPEN)
        val openConn = HermesConnection(server.url("/"), httpClient, credentialsProvider = { openCreds })
        assertTrue(runCatching { openConn.signIn() }.exceptionOrNull() is HermesFailure.GatewayListener)

        // 2. Gateway Webapp: public /api/status omits install_id; signed-in /api/status returns install_id
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"auth_required":true,"version":"1.0.0","auth_providers":["basic"]}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session=abc; Path=/")
                .body("""{"ok":true}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"provider":"basic","user_id":"admin"}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"auth_required":true,"version":"1.0.0","install_id":"webapp-inst-1"}""")
                .build(),
        )
        var savedCreds = HermesServerCredentials(connectionId = "c-web", authMode = HermesAuthMode.PASSWORD, password = "secret")
        val webConn = HermesConnection(
            baseUrl = server.url("/"),
            baseOkHttpClient = httpClient,
            credentialsProvider = { savedCreds },
            credentialsUpdater = { savedCreds = it },
        )
        val topo = webConn.signIn()
        assertTrue(topo.servesWebapp)
        assertEquals(HermesGatewayKind.WEBAPP, topo.gatewayKind)
        assertEquals("webapp-inst-1", savedCreds.installId)
    }

    @Test
    fun gatewayHandshakeAndCanonicalFenceRefusalWorkEndToEnd() = runBlocking {
        // Sign-in responses (open mode with page token)
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"auth_required":false,"version":"1.0.0","install_id":"inst-ws"}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""<script>window.__HERMES_SESSION_TOKEN__ = "tok-open-1";</script>""")
                .build(),
        )
        server.enqueue(MockResponse.Builder().code(200).body("""{"current":"default"}""").build())
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"auth_required":false,"version":"1.0.0","install_id":"inst-ws"}""")
                .build(),
        )

        // WebSocket upgrade response
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(
                                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"ep-1","session_authority":true,"change_events":true}}}""",
                            )
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = HermesJson.parseToJsonElement(text).jsonObject
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val method = obj["method"]?.jsonPrimitive?.content ?: return
                            when (method) {
                                "client.capabilities" -> webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":{"ok":true}}""")
                                "profiles.list" -> webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":{"profiles":[{"name":"default"}]}}""")
                                "session.mutate" -> webSocket.send(
                                    """{"jsonrpc":"2.0","id":$id,"error":{"code":4009,"message":"stale","data":{"reason":"stale_generation","revision":7,"generation":3}}}""",
                                )
                            }
                        }
                    },
                )
                .build(),
        )

        val creds = HermesServerCredentials(connectionId = "ws-1", authMode = HermesAuthMode.OPEN)
        val conn = HermesConnection(server.url("/"), httpClient, credentialsProvider = { creds })
        val gw = HermesGatewayClient(conn)
        try {
            val ready = gw.connect()
            assertTrue(ready.speaksCanonicalProtocol)
            assertEquals("ep-1", ready.replayEpoch)
            assertTrue(ready.supportsChangeEvents)

            val rpc = HermesRpc(gw, conn)
            val profiles = rpc.profilesList()
            assertNotNull(profiles["profiles"])

            val fenceError = runCatching {
                rpc.sessionMutate("s-1", "default", "rename", buildJsonObject { put("title", "New") }, expectedRevision = 1)
            }.exceptionOrNull()
            assertTrue(fenceError is HermesFailure.FenceRefusal)
            assertEquals("stale_generation", (fenceError as HermesFailure.FenceRefusal).reason)
            assertEquals(7L, fenceError.revision)
        } finally {
            gw.close()
        }
    }

    @Test
    fun closeCode4513ClassifiesTransientVsGatewayUnavailable() {
        val transient = HermesGatewayClient.classifyClose(4513, "relay:gateway_starting")
        assertTrue(transient is HermesFailure.Transport)
        val unavailable = HermesGatewayClient.classifyClose(4513, "profile_not_served")
        assertTrue(unavailable is HermesFailure.GatewayUnavailable)
        val relayDrop = HermesGatewayClient.classifyClose(4514, "dropped")
        assertTrue(relayDrop is HermesFailure.Transport)
    }

    @Test
    fun conversationEngineReducesStreamingEventsSandboxApprovalsAndPromptCache() {
        val creds = HermesServerCredentials(connectionId = "c-eng", authMode = HermesAuthMode.OPEN)
        val conn = HermesConnection(server.url("/"), httpClient, credentialsProvider = { creds })
        val pool = HermesGatewayPool(conn)
        val engine = HermesConversationEngine(pool, HermesConversationTarget.ExistingSession("default", "s-1"))
        try {
            engine.applyEvent(HermesGatewayEvent(type = "message.start", seq = 1, executionGeneration = 2), isLive = true)
            assertTrue(engine.state.value.isRunning)

            engine.applyEvent(
                HermesGatewayEvent(type = "reasoning.delta", seq = 2, payload = buildJsonObject { put("text", "Checking files") }),
                isLive = true,
            )
            engine.applyEvent(
                HermesGatewayEvent(
                    type = "tool.start",
                    seq = 3,
                    payload = buildJsonObject {
                        put("tool_id", "t1")
                        put("name", "computer_use")
                    },
                ),
                isLive = true,
            )
            assertTrue(engine.state.value.screenUseActive)

            // Sandbox website approval strips "session" from choices
            engine.applyEvent(
                HermesGatewayEvent(
                    type = "approval.request",
                    seq = 4,
                    payload = buildJsonObject {
                        put("prompt_id", "ap-1")
                        put("kind", "network")
                        put("host", "api.github.com")
                        put("choices", HermesJson.parseToJsonElement("""["once","session","always","deny"]"""))
                    },
                ),
                isLive = true,
            )
            val approval = engine.state.value.activeBlockingPrompt as HermesBlockingPrompt.Approval
            assertTrue(approval.isSandboxApproval)
            assertFalse("session" in approval.effectiveChoices)

            // Prompt cache warm-until
            engine.applyEvent(
                HermesGatewayEvent(
                    type = "session.usage",
                    seq = 5,
                    payload = buildJsonObject {
                        put("prompt_cache_warm_until", 1_800_000_000.0)
                        put("usage", buildJsonObject {
                            put("context_used", 4000)
                            put("context_max", 200000)
                        })
                    },
                ),
                isLive = true,
            )
            assertEquals(1_800_000_000.0, engine.state.value.promptCacheWarmUntilEpochSeconds!!, 0.01)
            assertEquals(4000, engine.state.value.contextWindow?.lastPromptTokens)

            // Turn only settles after BOTH message.complete AND session.info {running: false}
            engine.applyEvent(
                HermesGatewayEvent(type = "message.delta", seq = 6, payload = buildJsonObject { put("text", "Done!") }),
                isLive = true,
            )
            engine.applyEvent(
                HermesGatewayEvent(
                    type = "message.complete",
                    seq = 7,
                    executionGeneration = 2,
                    payload = buildJsonObject { put("status", "completed") },
                ),
                isLive = true,
            )
            assertTrue(engine.state.value.isRunning) // still waiting for session.info {running: false}
            engine.applyEvent(
                HermesGatewayEvent(type = "session.info", seq = 8, payload = buildJsonObject { put("running", false) }),
                isLive = true,
            )
            assertFalse(engine.state.value.isRunning)
            assertEquals("Done!", engine.state.value.messages.last().content)
        } finally {
            engine.close()
            pool.closeAll()
        }
    }

    @Test
    fun kanbanSanitizationAndMemoryCanonicalizationWork() {
        val raw = HermesJson.parseToJsonElement(
            """{"id":"1","workspace_path":"/Users/secret","worker_pid":123,"nested":{"db_path":"/tmp/x","title":"ok"}}""",
        )
        val clean = HermesKanbanClient.sanitizeKanbanJson(raw).jsonObject
        assertNull(clean["workspace_path"])
        assertNull(clean["worker_pid"])
        assertNull(clean["nested"]?.jsonObject?.get("db_path"))
        assertEquals("ok", clean["nested"]?.jsonObject?.get("title")?.jsonPrimitive?.content)

        val canonical = HermesMemoryClient.canonicalizeEntries("\uFEFF note A \r\n§\n\n§ note A § note B ")
        assertEquals("note A\n§\nnote B", canonical)
    }
}
