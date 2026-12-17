package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.model.ChatMessage
import com.uzairansar.hermex.core.model.ContextWindowSnapshot
import com.uzairansar.hermex.core.model.ReasoningSegment
import com.uzairansar.hermex.core.model.ToolCall
import com.uzairansar.hermex.core.network.HermesJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

sealed interface HermesConversationTarget {
    val profile: String?

    data class CanonicalBotChat(override val profile: String) : HermesConversationTarget
    data class ExistingSession(override val profile: String?, val sessionKey: String) : HermesConversationTarget
    data class NewSession(
        override val profile: String?,
        val cwd: String? = null,
        val model: String? = null,
        val provider: String? = null,
    ) : HermesConversationTarget
}

enum class HermesAttachPhase {
    DISCONNECTED,
    ATTACHING,
    RECOVERING,
    CONNECTED,
    FAILED,
}

data class HermesLiveToolActivity(
    val toolId: String,
    val name: String,
    val args: Map<String, JsonElement> = emptyMap(),
    val result: String? = null,
    val isError: Boolean = false,
    val durationSeconds: Double? = null,
    val imagePath: String? = null,
    val isRunning: Boolean = true,
)

data class HermesTurnOutcome(
    val status: String, // "completed" | "interrupted" | "error"
    val errorMessage: String? = null,
    val billingUrl: String? = null,
    val warning: String? = null,
    val recoverable: Boolean = false,
    val resetsAt: String? = null,
)

data class HermesConversationState(
    val phase: HermesAttachPhase = HermesAttachPhase.DISCONNECTED,
    val storedSessionKey: String? = null,
    val runtimeSessionId: String? = null,
    val canonicalRootId: String? = null,
    val profile: String? = null,
    val title: String? = null,
    val model: String? = null,
    val provider: String? = null,
    val cwd: String? = null,
    val terminalBackend: String? = null,
    val reasoningEffort: String? = null,
    val reasoningEffortWire: String? = null,
    val fastMode: Boolean = false,
    val yoloMode: Boolean = false,
    val approvalMode: String? = null,
    val isRunning: Boolean = false,
    val isCompacting: Boolean = false,
    val turnStartedAtEpochSeconds: Double? = null,
    val messages: List<ChatMessage> = emptyList(),
    val hasOlderMessages: Boolean = false,
    val streamingText: String = "",
    val streamingReasoning: String = "",
    val liveTools: List<HermesLiveToolActivity> = emptyList(),
    val pendingAdmissions: List<HermesPendingAdmission> = emptyList(),
    val queueHeld: Boolean = false,
    val blockingPrompts: List<HermesBlockingPrompt> = emptyList(),
    val pendingConnection: HermesConnectionOperation? = null,
    val todoState: HermesTodoState? = null,
    val subagents: List<HermesSubagentInfo> = emptyList(),
    val hostNotices: List<HermesHostNotice> = emptyList(),
    val contextWindow: ContextWindowSnapshot? = null,
    val contextBreakdown: HermesContextBreakdown? = null,
    val promptCacheWarmUntilEpochSeconds: Double? = null,
    val lastTurnOutcome: HermesTurnOutcome? = null,
    val screenUseActive: Boolean = false,
    val followedReplacedBotChat: Boolean = false,
    val revision: Long = 0L,
    val executionGeneration: Long? = null,
    val errorMessage: String? = null,
) {
    /**
     * Highest-priority blocking prompt matching iOS priority:
     * Question > Approval > Credential/DesktopTask.
     */
    val activeBlockingPrompt: HermesBlockingPrompt?
        get() = blockingPrompts.minByOrNull { prompt ->
            when (prompt) {
                is HermesBlockingPrompt.Clarify -> 0
                is HermesBlockingPrompt.Approval -> 1
                is HermesBlockingPrompt.Credential -> 2
                is HermesBlockingPrompt.DesktopTask -> 3
            }
        }
}

/**
 * Full Direct Hermes & Hermes Webapp conversation attach, replay, streaming, queue management,
 * blocking-prompt, delegated-worker, and reconnect engine.
 *
 * Mirrors iOS `HermesConversation.swift` + `HermesChatTurnCoordinator.swift`.
 */
class HermesConversationEngine(
    private val pool: HermesGatewayPool,
    initialTarget: HermesConversationTarget,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var target: HermesConversationTarget = initialTarget

    @Volatile
    private var gateway: HermesGatewayClient? = null

    @Volatile
    private var rpc: HermesRpc? = null

    @Volatile
    private var lastSeq: Long = 0L

    @Volatile
    private var replayEpoch: String? = null

    @Volatile
    private var sawMessageComplete: Boolean = false

    @Volatile
    private var sawSessionIdle: Boolean = false

    @Volatile
    private var pendingEndOutcome: HermesTurnOutcome? = null

    @Volatile
    private var replacedChatWriteBlocked: Boolean = false

    private val attachMutex = Mutex()
    private val heldFrames = mutableListOf<HermesGatewayEvent>()
    private var eventCollectorJob: Job? = null
    private var requestCollectorJob: Job? = null
    private var disconnectCollectorJob: Job? = null
    private var reconnectJob: Job? = null
    private var subagentDebounceJob: Job? = null

    private val _state = MutableStateFlow(
        HermesConversationState(
            profile = initialTarget.profile,
            storedSessionKey = (initialTarget as? HermesConversationTarget.ExistingSession)?.sessionKey,
        ),
    )
    val state: StateFlow<HermesConversationState> = _state.asStateFlow()

    suspend fun attach(): HermesConversationState {
        if (currentCoroutineContext()[Job] != reconnectJob) {
            reconnectJob?.cancel()
        }
        return attachMutex.withLock {
            attachLocked()
        }
    }

    private suspend fun attachLocked(): HermesConversationState {
        _state.update {
            it.copy(
                phase = if (it.messages.isEmpty()) HermesAttachPhase.ATTACHING else HermesAttachPhase.RECOVERING,
                errorMessage = null,
            )
        }
        heldFrames.clear()

        val conn = pool.connection
        val profile = target.profile
        conn.keepPlatformNote(profile)

        val gw = pool.forProfile(profile)
        gateway = gw
        val currentRpc = HermesRpc(gw, conn)
        rpc = currentRpc
        subscribeToGatewayStreams(gw)

        // Step 1: Identify target session key
        val storedKey = when (val currentTarget = target) {
            is HermesConversationTarget.CanonicalBotChat -> {
                val list = currentRpc.sessionList(
                    profile = currentTarget.profile,
                    title = "Bot Chat",
                    includeHidden = true,
                )
                val rows = list["sessions"]?.jsonArray.orEmpty()
                val first = rows.firstOrNull()?.jsonObject
                    ?: throw HermesFailure.ResumeRefused("Bot Chat has not been initialized on this host yet.")
                val rootId = first["id"]?.jsonPrimitive?.contentOrNull
                    ?: throw HermesFailure.ResumeRefused("Bot Chat missing session id.")
                val tipId = first["resolved_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: rootId
                val previousRoot = _state.value.canonicalRootId
                if (previousRoot != null && previousRoot != rootId) {
                    replacedChatWriteBlocked = true
                    _state.update { it.copy(followedReplacedBotChat = true, canonicalRootId = rootId) }
                } else {
                    _state.update { it.copy(canonicalRootId = rootId) }
                }
                tipId
            }

            is HermesConversationTarget.ExistingSession -> currentTarget.sessionKey

            is HermesConversationTarget.NewSession -> {
                val created = currentRpc.sessionCreate(
                    profile = currentTarget.profile,
                    cwd = currentTarget.cwd,
                    model = currentTarget.model,
                    provider = currentTarget.provider,
                )
                val key = created["stored_session_id"]?.jsonPrimitive?.contentOrNull
                    ?: created["session_id"]?.jsonPrimitive?.contentOrNull
                    ?: throw HermesFailure.CreateRefused("Host did not return a session ID.")
                target = HermesConversationTarget.ExistingSession(currentTarget.profile, key)
                key
            }
        }

        // Step 2: Identity session.resume (retries 4007/4009 for up to 60s)
        val identityResume = resumeWithTransientRetry(currentRpc, storedKey, profile)
        val runtimeId = identityResume["session_id"]?.jsonPrimitive?.contentOrNull ?: storedKey
        val resolvedStoredKey = identityResume["stored_session_id"]?.jsonPrimitive?.contentOrNull
            ?: identityResume["session_key"]?.jsonPrimitive?.contentOrNull
            ?: storedKey
        val subscriptionId = identityResume["subscription_id"]?.jsonPrimitive?.contentOrNull
        if (subscriptionId != null) {
            gw.retainSubscription(profile, runtimeId, subscriptionId)
        }
        val newEpoch = identityResume["replay_epoch"]?.jsonPrimitive?.contentOrNull ?: gw.replayEpoch
        var replayWasReset = replayEpoch != null && newEpoch != null && replayEpoch != newEpoch
        replayEpoch = newEpoch

        // Step 3: Replay missed events via session.events.since
        if (lastSeq > 0L) {
            runCatching {
                val since = currentRpc.sessionEventsSince(
                    sessionId = runtimeId,
                    lastSeen = lastSeq,
                    profile = profile,
                    replayEpoch = replayEpoch,
                )
                val truncated = since["truncated"]?.jsonPrimitive?.booleanOrNull == true
                val latest = since["latest_seq"]?.jsonPrimitive?.longOrNull ?: lastSeq
                val sinceEpoch = since["epoch"]?.jsonPrimitive?.contentOrNull
                if (truncated || latest < lastSeq || (sinceEpoch != null && replayEpoch != null && sinceEpoch != replayEpoch)) {
                    replayWasReset = true
                } else {
                    since["events"]?.jsonArray?.forEach { elem ->
                        val obj = elem as? JsonObject ?: return@forEach
                        val ev = parseEventObject(obj) ?: return@forEach
                        applyEvent(ev, isLive = false)
                    }
                }
            }.onFailure {
                replayWasReset = true
            }
        }

        // Step 4: Authoritative snapshot session.resume
        val snapshot = currentRpc.sessionResume(sessionId = resolvedStoredKey, profile = profile, omitMessages = true)
        applyResumeSnapshot(snapshot, runtimeId, resolvedStoredKey, profile)

        // Step 5: Load settled history via REST when empty or after replay reset
        if (_state.value.messages.isEmpty() || replayWasReset) {
            loadLatestHistoryPages(resolvedStoredKey, profile)
        }

        // Step 6: Release buffered frames with seq > lastSeq
        val toRelease = synchronized(heldFrames) {
            val copy = heldFrames.toList()
            heldFrames.clear()
            copy
        }
        if (toRelease.size >= MAX_HELD_FRAMES) {
            loadLatestHistoryPages(resolvedStoredKey, profile)
        } else {
            toRelease.forEach { ev ->
                val seq = ev.seq
                if (seq == null || seq > lastSeq) {
                    applyEvent(ev, isLive = true)
                }
            }
        }

        _state.update { it.copy(phase = HermesAttachPhase.CONNECTED, errorMessage = null) }

        // Background refresh of delegated workers
        scope.launch { refreshSubagents() }
        return _state.value
    }

    fun acknowledgeReplacedBotChatNotice() {
        replacedChatWriteBlocked = false
        _state.update { it.copy(followedReplacedBotChat = false) }
    }

    // --- Write Operations ---

    suspend fun sendPrompt(
        text: String,
        attachments: List<Pair<String, String>> = emptyList(),
        titlePreview: String? = null,
    ): String? = withResubscribeRetry { currentRpc, runtimeId, profile ->
        val reply = currentRpc.promptSubmit(
            sessionId = runtimeId,
            text = text,
            profile = profile,
            queued = true,
            attachments = attachments,
            titlePreview = titlePreview,
        )
        reply["admission_id"]?.jsonPrimitive?.contentOrNull
    }

    suspend fun steer(text: String): String = withResubscribeRetry { currentRpc, runtimeId, profile ->
        dismissConnectionIfOpen(currentRpc, runtimeId)
        val reply = currentRpc.sessionSteer(
            sessionId = runtimeId,
            text = text,
            profile = profile,
            executionGeneration = _state.value.executionGeneration,
        )
        reply["status"]?.jsonPrimitive?.contentOrNull ?: "queued"
    }

    suspend fun redirect(text: String): String = withResubscribeRetry { currentRpc, runtimeId, profile ->
        val reply = currentRpc.sessionRedirect(
            sessionId = runtimeId,
            text = text,
            profile = profile,
            executionGeneration = _state.value.executionGeneration,
        )
        reply["status"]?.jsonPrimitive?.contentOrNull ?: "redirected"
    }

    suspend fun stop(holdQueue: Boolean = true) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        val isCanonical = gateway?.speaksCanonicalProtocol == true
        if (isCanonical && !holdQueue) {
            _state.value.pendingAdmissions.forEach { pending ->
                runCatching { currentRpc.promptCancel(runtimeId, profile, pending.admissionId) }
            }
        }
        currentRpc.sessionInterrupt(
            sessionId = runtimeId,
            holdQueue = holdQueue,
            profile = profile,
            executionGeneration = _state.value.executionGeneration,
        )
    }

    suspend fun replaceQueuedPrompt(admissionId: String, newText: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.promptReplaceQueued(runtimeId, profile, admissionId, newText)
    }

    suspend fun steerQueuedPrompt(admissionId: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.promptSteerQueued(runtimeId, profile, admissionId)
    }

    suspend fun cancelQueuedPrompt(admissionId: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.promptCancel(runtimeId, profile, admissionId)
    }

    suspend fun resumeHeldQueue() = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.promptResumeQueue(runtimeId, profile)
        _state.update { it.copy(queueHeld = false) }
    }

    suspend fun discardUnknownTurn(admissionId: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.promptResolveUnknown(runtimeId, admissionId, profile, _state.value.executionGeneration)
    }

    // --- Blocking Prompt Responses ---

    suspend fun answerApproval(prompt: HermesBlockingPrompt.Approval, choice: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.approvalRespond(
            sessionId = runtimeId,
            requestId = prompt.requestId,
            choice = choice,
            profile = profile,
            executionGeneration = prompt.executionGeneration ?: _state.value.executionGeneration,
        )
        removePrompt(prompt.requestId)
    }

    suspend fun enableYoloAndApprove(prompt: HermesBlockingPrompt.Approval) {
        withResubscribeRetry { currentRpc, runtimeId, profile ->
            currentRpc.configSet(
                key = "yolo",
                value = "on",
                sessionId = runtimeId,
                profile = profile,
                scope = "session",
            )
        }
        answerApproval(prompt, "once")
    }

    suspend fun answerClarifySingle(prompt: HermesBlockingPrompt.Clarify, answer: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.clarifyRespond(
            sessionId = runtimeId,
            requestId = prompt.requestId,
            answer = answer,
            profile = profile,
            executionGeneration = prompt.executionGeneration ?: _state.value.executionGeneration,
        )
        removePrompt(prompt.requestId)
    }

    suspend fun answerClarifyBatchQuestion(prompt: HermesBlockingPrompt.Clarify, questionId: String, answer: String) = withResubscribeRetry { currentRpc, _, _ ->
        val reply = currentRpc.clarifyLock(prompt.requestId, questionId, answer)
        val remaining = reply["remaining"]?.jsonArray.orEmpty()
        if (remaining.isEmpty()) {
            removePrompt(prompt.requestId)
        } else {
            _state.update { current ->
                current.copy(
                    blockingPrompts = current.blockingPrompts.map { item ->
                        if (item is HermesBlockingPrompt.Clarify && item.requestId == prompt.requestId) {
                            item.copy(
                                questions = item.questions.map { q ->
                                    if (q.qid == questionId) q.copy(lockedAnswer = answer) else q
                                },
                            )
                        } else {
                            item
                        }
                    },
                )
            }
        }
    }

    suspend fun skipClarify(prompt: HermesBlockingPrompt.Clarify) {
        if (!prompt.isBatch) {
            answerClarifySingle(prompt, "")
            return
        }
        prompt.questions.filter { it.lockedAnswer == null }.forEach { q ->
            answerClarifyBatchQuestion(prompt, q.qid, "")
        }
    }

    suspend fun answerCredential(prompt: HermesBlockingPrompt.Credential, value: String) = withResubscribeRetry { currentRpc, _, _ ->
        currentRpc.requestAnswer(prompt.requestId, buildJsonObject { put("value", value) })
        removePrompt(prompt.requestId)
    }

    suspend fun answerVaultSaveLogin(prompt: HermesBlockingPrompt.Credential, identifier: String, password: String) {
        val encoded = HermesJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("identifier", identifier)
                put("password", password)
            },
        )
        answerCredential(prompt, encoded)
    }

    suspend fun respondConnectionTarget(opId: String, targetName: String, approved: Boolean, env: Map<String, String> = emptyMap()) = withResubscribeRetry { currentRpc, runtimeId, _ ->
        val result = buildJsonObject {
            put("targets", buildJsonArray {
                add(buildJsonObject {
                    put("name", targetName)
                    put("status", if (approved) "approved" else "skipped")
                    if (approved && env.isNotEmpty()) {
                        put("env", buildJsonObject { env.forEach { (k, v) -> put(k, v) } })
                    }
                })
            })
        }
        val reply = currentRpc.connectionRespond(opId, runtimeId, result)
        if (reply["settled"]?.jsonPrimitive?.booleanOrNull == true) {
            _state.update { it.copy(pendingConnection = null) }
        }
    }

    suspend fun continueWithoutConnection(opId: String) = withResubscribeRetry { currentRpc, runtimeId, _ ->
        currentRpc.connectionRespond(opId, runtimeId, buildJsonObject { put("settled_by", "continue") })
        _state.update { it.copy(pendingConnection = null) }
    }

    // --- Context Breakdown, Subagents, Model/Reasoning/Fast/Personality ---

    suspend fun loadContextBreakdown(): HermesContextBreakdown? {
        val (currentRpc, runtimeId, profile) = requireAttached()
        val obj = currentRpc.sessionContextBreakdown(runtimeId, profile)
        val parsed = runCatching { HermesJson.decodeFromJsonElement<HermesContextBreakdown>(obj) }.getOrNull()
        if (parsed != null) {
            _state.update { it.copy(contextBreakdown = parsed) }
        }
        return parsed
    }

    suspend fun refreshSubagents(): List<HermesSubagentInfo> {
        val (currentRpc, runtimeId, _) = runCatching { requireAttached() }.getOrNull() ?: return emptyList()
        val obj = runCatching { currentRpc.subagentList(runtimeId) }.getOrNull() ?: return emptyList()
        val list = obj["subagents"]?.jsonArray?.take(64)?.mapNotNull { elem ->
            runCatching { HermesJson.decodeFromJsonElement<HermesSubagentInfo>(elem) }.getOrNull()
        }.orEmpty()
        _state.update { it.copy(subagents = list) }
        return list
    }

    suspend fun subagentTail(subagentId: String): String {
        val (currentRpc, runtimeId, _) = requireAttached()
        val obj = currentRpc.subagentTail(runtimeId, subagentId)
        return obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty().takeLast(16 * 1024)
    }

    suspend fun interruptSubagent(subagentId: String): Boolean {
        val (currentRpc, runtimeId, _) = requireWritable()
        val fresh = refreshSubagents().firstOrNull { it.subagentId == subagentId } ?: return false
        val previous = _state.value.subagents.firstOrNull { it.subagentId == subagentId }
        if (previous != null && (previous.startedAt != fresh.startedAt || previous.delegationId != fresh.delegationId)) {
            return false
        }
        val reply = currentRpc.subagentInterrupt(runtimeId, subagentId)
        refreshSubagents()
        return reply["found"]?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun steerSubagent(subagentId: String, text: String): String {
        val (currentRpc, runtimeId, _) = requireWritable()
        val reply = currentRpc.subagentSteer(runtimeId, subagentId, text.trim())
        return reply["status"]?.jsonPrimitive?.contentOrNull ?: "queued"
    }

    suspend fun setModel(model: String, provider: String, confirm: Boolean = false): JsonObject =
        withResubscribeRetry(retryFenceRefusal = true) { currentRpc, runtimeId, profile ->
            val reply = if (gateway?.speaksCanonicalProtocol == true) {
                currentRpc.sessionMutate(
                    sessionId = runtimeId,
                    profile = profile,
                    operation = "model",
                    payload = buildJsonObject {
                        put("model", model)
                        if (provider.isNotBlank()) put("provider", provider)
                    },
                    expectedRevision = _state.value.revision,
                    expectedGeneration = _state.value.executionGeneration,
                )
            } else {
                val value = if (provider.isNotBlank()) "$model --provider $provider --session" else "$model --session"
                currentRpc.configSet(
                    key = "model",
                    value = value,
                    sessionId = runtimeId,
                    profile = profile,
                    scope = "session",
                    confirmExpensiveModel = confirm,
                )
            }
            val updatedModel = reply["model"]?.jsonPrimitive?.contentOrNull ?: model
            val updatedProvider = reply["provider"]?.jsonPrimitive?.contentOrNull
                ?: provider.takeIf { it.isNotBlank() }
            val updatedRevision = reply["revision"]?.jsonPrimitive?.longOrNull
            val updatedGeneration = reply["execution_generation"]?.jsonPrimitive?.longOrNull
            _state.update {
                it.copy(
                    model = updatedModel,
                    provider = updatedProvider ?: it.provider,
                    revision = updatedRevision ?: it.revision,
                    executionGeneration = updatedGeneration ?: it.executionGeneration,
                )
            }
            reply
        }

    suspend fun setWorkspace(cwd: String): JsonObject =
        withResubscribeRetry { currentRpc, runtimeId, profile ->
            val key = _state.value.storedSessionKey ?: runtimeId
            val reply = currentRpc.sessionWorkspaceMove(sessionKey = key, cwd = cwd, profile = profile)
            _state.update { it.copy(cwd = cwd) }
            reply
        }

    suspend fun setReasoningEffort(effort: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.configSet(
            key = "reasoning",
            value = effort,
            sessionId = runtimeId,
            profile = profile,
            scope = "session",
        )
    }

    suspend fun setFastMode(enabled: Boolean) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.configSet(
            key = "fast",
            value = if (enabled) "fast" else "normal",
            sessionId = runtimeId,
            profile = profile,
            scope = "session",
        )
    }

    suspend fun setPersonality(name: String) = withResubscribeRetry { currentRpc, runtimeId, profile ->
        currentRpc.configSet(
            key = "personality",
            value = name,
            sessionId = runtimeId,
            profile = profile,
            scope = null,
        )
    }

    suspend fun compress(focusTopic: String? = null): JsonObject =
        withResubscribeRetry(retryFenceRefusal = true) { currentRpc, runtimeId, profile ->
            if (gateway?.speaksCanonicalProtocol == true) {
                currentRpc.sessionMutate(
                    sessionId = runtimeId,
                    profile = profile,
                    operation = "compress",
                    payload = buildJsonObject {
                        if (!focusTopic.isNullOrBlank()) put("focus", focusTopic)
                    },
                    expectedRevision = _state.value.revision,
                    expectedGeneration = _state.value.executionGeneration,
                    timeoutMillis = 660_000L,
                )
            } else {
                currentRpc.sessionCompress(runtimeId, profile, focusTopic)
            }
        }

    suspend fun undo(lastUserRowId: Long? = null): JsonObject =
        withResubscribeRetry(retryFenceRefusal = true) { currentRpc, runtimeId, profile ->
            if (gateway?.speaksCanonicalProtocol == true && lastUserRowId != null) {
                currentRpc.sessionMutate(
                    sessionId = runtimeId,
                    profile = profile,
                    operation = "rewind",
                    payload = buildJsonObject { put("target_message_id", lastUserRowId) },
                    expectedRevision = _state.value.revision,
                    expectedGeneration = _state.value.executionGeneration,
                )
            } else {
                currentRpc.sessionUndo(runtimeId)
            }
        }

    fun dismissHostNotice(notice: HermesHostNotice) {
        _state.update { current ->
            current.copy(
                hostNotices = current.hostNotices.filterNot {
                    (notice.key != null && it.key == notice.key) ||
                        (notice.id != null && it.id == notice.id) ||
                        it === notice
                },
            )
        }
    }

    fun detach() {
        reconnectJob?.cancel()
        subagentDebounceJob?.cancel()
        eventCollectorJob?.cancel()
        requestCollectorJob?.cancel()
        disconnectCollectorJob?.cancel()
        val runtimeId = _state.value.runtimeSessionId
        if (runtimeId != null) {
            gateway?.releaseSubscription(_state.value.profile, runtimeId)
        }
        _state.update { it.copy(phase = HermesAttachPhase.DISCONNECTED) }
    }

    fun close() {
        detach()
        scope.cancel()
    }

    // --- Internals ---

    private fun subscribeToGatewayStreams(gw: HermesGatewayClient) {
        eventCollectorJob?.cancel()
        requestCollectorJob?.cancel()
        disconnectCollectorJob?.cancel()

        eventCollectorJob = scope.launch {
            gw.events.collect { event ->
                val runtimeId = _state.value.runtimeSessionId
                val storedKey = _state.value.storedSessionKey
                if (event.sessionId != null && runtimeId != null &&
                    event.sessionId != runtimeId && event.sessionId != storedKey
                ) {
                    return@collect
                }
                if (_state.value.phase == HermesAttachPhase.RECOVERING || _state.value.phase == HermesAttachPhase.ATTACHING) {
                    synchronized(heldFrames) {
                        if (heldFrames.size < MAX_HELD_FRAMES) {
                            heldFrames.add(event)
                        }
                    }
                } else {
                    applyEvent(event, isLive = true)
                }
            }
        }

        requestCollectorJob = scope.launch {
            gw.serverRequests.collect { req ->
                val reqSession = req.params["session_id"]?.jsonPrimitive?.contentOrNull
                val runtimeId = _state.value.runtimeSessionId
                if (reqSession != null && runtimeId != null && reqSession != runtimeId) return@collect
                handleServerRequest(req)
            }
        }

        disconnectCollectorJob = scope.launch {
            gw.disconnects.collect {
                if (_state.value.phase == HermesAttachPhase.CONNECTED) {
                    scheduleReconnect()
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            val delays = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)
            var attempt = 0
            while (true) {
                _state.update { it.copy(phase = HermesAttachPhase.RECOVERING) }
                delay(delays[attempt.coerceAtMost(delays.lastIndex)])
                val ok = runCatching { attach(); true }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    false
                }
                if (ok) break
                attempt += 1
            }
        }
    }

    private suspend fun resumeWithTransientRetry(
        currentRpc: HermesRpc,
        storedKey: String,
        profile: String?,
    ): JsonObject {
        val deadline = System.currentTimeMillis() + 60_000L
        val delays = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)
        var attempt = 0
        while (true) {
            try {
                return currentRpc.sessionResume(sessionId = storedKey, profile = profile, omitMessages = true)
            } catch (error: HermesFailure.RpcError) {
                if ((error.code == 4007 || error.code == 4009) && System.currentTimeMillis() < deadline) {
                    delay(delays[attempt.coerceAtMost(delays.lastIndex)])
                    attempt += 1
                    continue
                }
                throw error
            }
        }
    }

    private fun applyResumeSnapshot(
        snapshot: JsonObject,
        runtimeId: String,
        storedKey: String,
        profile: String?,
    ) {
        val info = snapshot["info"] as? JsonObject ?: JsonObject(emptyMap())
        val running = snapshot["running"]?.jsonPrimitive?.booleanOrNull
            ?: info["running"]?.jsonPrimitive?.booleanOrNull
            ?: false
        val turnStarted = snapshot["turn_started_at"]?.jsonPrimitive?.doubleOrNull
            ?: info["turn_started_at"]?.jsonPrimitive?.doubleOrNull
        val revision = snapshot["revision"]?.jsonPrimitive?.longOrNull
            ?: info["revision"]?.jsonPrimitive?.longOrNull
            ?: _state.value.revision
        val generation = snapshot["execution_generation"]?.jsonPrimitive?.longOrNull
            ?: _state.value.executionGeneration
        val pending = parsePendingAdmissions(snapshot["pending"] ?: info["pending"])
        val queueHeld = snapshot["queue_held"]?.jsonPrimitive?.booleanOrNull
            ?: info["queue_held"]?.jsonPrimitive?.booleanOrNull
            ?: false
        val prompts = parsePromptsList(snapshot["prompts"], isCanonical = true) +
            parseOpenRequestsList(snapshot["open_requests"], isCanonical = gateway?.speaksCanonicalProtocol == true)
        val pendingConnection = snapshot["pending_connection"]?.let {
            runCatching { HermesJson.decodeFromJsonElement<HermesConnectionOperation>(it) }.getOrNull()
        }?.takeIf { !it.settled }
        val todoState = parseTodoState(snapshot["todo_state"])
        val inflight = snapshot["inflight"] as? JsonObject
        val inflightAssistant = inflight?.get("assistant")?.jsonPrimitive?.contentOrNull.orEmpty()
        val warmUntil = extractPromptCacheWarmUntil(info) ?: extractPromptCacheWarmUntil(snapshot)

        _state.update { current ->
            current.copy(
                storedSessionKey = storedKey,
                runtimeSessionId = runtimeId,
                profile = profile,
                title = info["title"]?.jsonPrimitive?.contentOrNull ?: current.title,
                model = info["model"]?.jsonPrimitive?.contentOrNull ?: current.model,
                provider = info["provider"]?.jsonPrimitive?.contentOrNull ?: current.provider,
                cwd = info["cwd"]?.jsonPrimitive?.contentOrNull ?: current.cwd,
                terminalBackend = info["terminal_backend"]?.jsonPrimitive?.contentOrNull ?: current.terminalBackend,
                reasoningEffort = info["reasoning_effort"]?.jsonPrimitive?.contentOrNull ?: current.reasoningEffort,
                reasoningEffortWire = info["reasoning_effort_wire"]?.jsonPrimitive?.contentOrNull ?: current.reasoningEffortWire,
                fastMode = info["fast"]?.jsonPrimitive?.booleanOrNull ?: current.fastMode,
                yoloMode = info["yolo"]?.jsonPrimitive?.booleanOrNull ?: current.yoloMode,
                approvalMode = info["approval_mode"]?.jsonPrimitive?.contentOrNull ?: current.approvalMode,
                isRunning = running,
                turnStartedAtEpochSeconds = turnStarted ?: current.turnStartedAtEpochSeconds,
                streamingText = if (running && inflightAssistant.isNotEmpty()) inflightAssistant else current.streamingText,
                pendingAdmissions = pending,
                queueHeld = queueHeld,
                blockingPrompts = prompts.distinctBy { it.requestId },
                pendingConnection = pendingConnection,
                todoState = todoState ?: current.todoState,
                promptCacheWarmUntilEpochSeconds = warmUntil ?: current.promptCacheWarmUntilEpochSeconds,
                revision = revision,
                executionGeneration = generation,
            )
        }
    }

    internal suspend fun loadLatestHistoryPages(storedKey: String, profile: String?) {
        val (mapped, hasMore) = fetchHistoryPage(storedKey, profile, limit = 100, offset = 0)
        _state.update { it.copy(messages = mapped, hasOlderMessages = hasMore) }
    }

    /**
     * Fetches an older page of history messages from the gateway REST messages endpoint.
     */
    suspend fun fetchHistoryPage(
        storedKey: String,
        profile: String?,
        limit: Int = 50,
        offset: Int = 0,
    ): Pair<List<ChatMessage>, Boolean> {
        val query = linkedMapOf<String, String?>(
            "order" to "latest",
            "limit" to limit.toString(),
            "offset" to offset.toString(),
            "include_compacted" to "true",
        )
        if (!profile.isNullOrBlank()) {
            query["profile"] = profile
        }
        val response = pool.connection.getJson(
            relativePath = "/api/sessions/$storedKey/messages",
            queryParameters = query,
        ).jsonObject
        val rawMessages = response["messages"]?.jsonArray.orEmpty()
        val hasMore = response["has_more"]?.jsonPrimitive?.booleanOrNull
            ?: (rawMessages.size >= limit)
        val mapped = rawMessages.mapIndexedNotNull { idx, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            mapHistoryMessage(storedKey, offset + idx, obj)
        }
        return mapped to hasMore
    }

    internal fun applyEvent(event: HermesGatewayEvent, isLive: Boolean) {
        event.seq?.let { seq ->
            if (seq > lastSeq) lastSeq = seq
        }
        val p = event.payload
        when (event.type) {
            "message.start" -> {
                sawMessageComplete = false
                sawSessionIdle = false
                pendingEndOutcome = null
                val startedAdmission = event.admissionId ?: p["admission_id"]?.jsonPrimitive?.contentOrNull
                _state.update { current ->
                    current.copy(
                        isRunning = true,
                        isCompacting = false,
                        streamingText = "",
                        streamingReasoning = "",
                        liveTools = emptyList(),
                        screenUseActive = false,
                        lastTurnOutcome = null,
                        pendingAdmissions = if (startedAdmission != null) {
                            current.pendingAdmissions.filterNot { it.admissionId == startedAdmission }
                        } else {
                            current.pendingAdmissions
                        },
                        executionGeneration = event.executionGeneration ?: current.executionGeneration,
                    )
                }
            }

            "message.delta" -> {
                val chunk = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (chunk.isNotEmpty()) {
                    _state.update { it.copy(streamingText = it.streamingText + chunk, isCompacting = false) }
                }
            }

            "message.interim" -> {
                val text = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val alreadyStreamed = p["already_streamed"]?.jsonPrimitive?.booleanOrNull == true
                if (text.isNotEmpty() && !alreadyStreamed) {
                    _state.update { current ->
                        val msg = ChatMessage(
                            id = "interim-${UUID.randomUUID()}",
                            role = "assistant",
                            content = text,
                            timestamp = System.currentTimeMillis() / 1000.0,
                        )
                        current.copy(messages = current.messages + msg)
                    }
                }
            }

            "reasoning.delta" -> {
                val chunk = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (chunk.isNotEmpty()) {
                    _state.update { it.copy(streamingReasoning = it.streamingReasoning + chunk, isCompacting = false) }
                }
            }

            "thinking.delta", "reasoning.available" -> {
                _state.update { it.copy(isCompacting = false) }
            }

            "tool.start" -> {
                val toolId = p["tool_id"]?.jsonPrimitive?.contentOrNull ?: "tool-${UUID.randomUUID()}"
                val name = p["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = (p["args"] as? JsonObject) ?: (p["arguments"] as? JsonObject) ?: JsonObject(emptyMap())
                val screenHit = isLive && name == "computer_use"
                _state.update { current ->
                    current.copy(
                        isCompacting = false,
                        screenUseActive = current.screenUseActive || screenHit,
                        liveTools = current.liveTools + HermesLiveToolActivity(
                            toolId = toolId,
                            name = name,
                            args = args,
                            isRunning = true,
                        ),
                    )
                }
            }

            "tool.complete" -> {
                val toolId = p["tool_id"]?.jsonPrimitive?.contentOrNull
                val name = p["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val result = p["result"]?.let {
                    if (it is JsonPrimitive) it.contentOrNull else it.toString()
                }
                val isError = p["is_error"]?.jsonPrimitive?.booleanOrNull == true
                val duration = p["duration_s"]?.jsonPrimitive?.doubleOrNull
                val imagePath = p["image_path"]?.jsonPrimitive?.contentOrNull
                _state.update { current ->
                    val updated = current.liveTools.map { item ->
                        if ((toolId != null && item.toolId == toolId) || (toolId == null && item.name == name && item.isRunning)) {
                            item.copy(
                                result = result,
                                isError = isError,
                                durationSeconds = duration,
                                imagePath = imagePath ?: item.imagePath,
                                isRunning = false,
                            )
                        } else {
                            item
                        }
                    }
                    current.copy(liveTools = updated)
                }
            }

            "session.title" -> {
                val title = p["title"]?.jsonPrimitive?.contentOrNull
                val sid = p["session_id"]?.jsonPrimitive?.contentOrNull
                if (!title.isNullOrBlank() && (sid == null || sid == _state.value.storedSessionKey || sid == _state.value.runtimeSessionId)) {
                    _state.update { it.copy(title = title) }
                }
            }

            "session.usage" -> {
                val usageObj = p["usage"] as? JsonObject ?: p
                val snapshot = parseContextWindow(usageObj)
                val warmUntil = extractPromptCacheWarmUntil(p)
                _state.update { current ->
                    current.copy(
                        contextWindow = snapshot ?: current.contextWindow,
                        promptCacheWarmUntilEpochSeconds = resolveNextPromptCacheWarmUntil(current.promptCacheWarmUntilEpochSeconds, p, warmUntil),
                    )
                }
            }

            "session.info" -> {
                val running = p["running"]?.jsonPrimitive?.booleanOrNull
                val pending = p["pending"]?.let(::parsePendingAdmissions)
                val queueHeld = p["queue_held"]?.jsonPrimitive?.booleanOrNull
                val warmUntil = extractPromptCacheWarmUntil(p)
                val usageObj = p["usage"] as? JsonObject
                _state.update { current ->
                    current.copy(
                        title = p["title"]?.jsonPrimitive?.contentOrNull ?: current.title,
                        model = p["model"]?.jsonPrimitive?.contentOrNull ?: current.model,
                        provider = p["provider"]?.jsonPrimitive?.contentOrNull ?: current.provider,
                        cwd = p["cwd"]?.jsonPrimitive?.contentOrNull ?: current.cwd,
                        terminalBackend = p["terminal_backend"]?.jsonPrimitive?.contentOrNull ?: current.terminalBackend,
                        reasoningEffort = p["reasoning_effort"]?.jsonPrimitive?.contentOrNull ?: current.reasoningEffort,
                        reasoningEffortWire = p["reasoning_effort_wire"]?.jsonPrimitive?.contentOrNull ?: current.reasoningEffortWire,
                        fastMode = p["fast"]?.jsonPrimitive?.booleanOrNull ?: current.fastMode,
                        yoloMode = p["yolo"]?.jsonPrimitive?.booleanOrNull ?: current.yoloMode,
                        approvalMode = p["approval_mode"]?.jsonPrimitive?.contentOrNull ?: current.approvalMode,
                        turnStartedAtEpochSeconds = p["turn_started_at"]?.jsonPrimitive?.doubleOrNull ?: current.turnStartedAtEpochSeconds,
                        pendingAdmissions = pending ?: current.pendingAdmissions,
                        queueHeld = queueHeld ?: current.queueHeld,
                        contextWindow = usageObj?.let(::parseContextWindow) ?: current.contextWindow,
                        promptCacheWarmUntilEpochSeconds = warmUntil ?: current.promptCacheWarmUntilEpochSeconds,
                        revision = p["revision"]?.jsonPrimitive?.longOrNull ?: current.revision,
                    )
                }
                if (running == false) {
                    sawSessionIdle = true
                    maybeSettleTurn()
                }
            }

            "session.updated" -> {
                _state.update { current ->
                    current.copy(
                        revision = p["revision"]?.jsonPrimitive?.longOrNull ?: current.revision,
                        executionGeneration = p["execution_generation"]?.jsonPrimitive?.longOrNull ?: current.executionGeneration,
                    )
                }
            }

            "message.complete" -> {
                // Ignore canonical withdrawn-admission frames that carry admission_id without execution_generation
                if (event.admissionId != null && event.executionGeneration == null) return
                val status = p["status"]?.jsonPrimitive?.contentOrNull ?: "completed"
                val finalText = p["text"]?.jsonPrimitive?.contentOrNull
                val errorSurface = p["error_surface"] as? JsonObject
                val errorText = errorSurface?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: p["error"]?.jsonPrimitive?.contentOrNull
                    ?: p["failure_reason"]?.jsonPrimitive?.contentOrNull
                val billingUrl = (p["billing"] as? JsonObject)?.get("billing_url")?.jsonPrimitive?.contentOrNull
                val warning = p["warning"]?.jsonPrimitive?.contentOrNull
                val recoverable = p["recoverable"]?.jsonPrimitive?.booleanOrNull == true
                val resetsAt = errorSurface?.get("resets_at")?.jsonPrimitive?.contentOrNull
                val usageObj = p["usage"] as? JsonObject
                val warmUntil = extractPromptCacheWarmUntil(p)

                pendingEndOutcome = HermesTurnOutcome(
                    status = status,
                    errorMessage = errorText,
                    billingUrl = billingUrl,
                    warning = warning,
                    recoverable = recoverable,
                    resetsAt = resetsAt,
                )
                sawMessageComplete = true

                _state.update { current ->
                    val resolvedText = finalText ?: current.streamingText
                    val nextMessages = if (resolvedText.isNotEmpty() || current.liveTools.isNotEmpty()) {
                        current.messages + ChatMessage(
                            id = "turn-${UUID.randomUUID()}",
                            role = "assistant",
                            content = resolvedText,
                            reasoning = current.streamingReasoning.takeIf { it.isNotBlank() }
                                ?.let { listOf(ReasoningSegment(text = it)) },
                            timestamp = System.currentTimeMillis() / 1000.0,
                            toolCalls = current.liveTools.map { t ->
                                ToolCall(
                                    id = t.toolId,
                                    name = t.name,
                                    args = t.args,
                                    result = t.result?.let(::JsonPrimitive),
                                    isError = t.isError,
                                )
                            }.takeIf { it.isNotEmpty() },
                        )
                    } else {
                        current.messages
                    }
                    current.copy(
                        messages = nextMessages,
                        streamingText = "",
                        streamingReasoning = "",
                        liveTools = emptyList(),
                        contextWindow = usageObj?.let(::parseContextWindow) ?: current.contextWindow,
                        promptCacheWarmUntilEpochSeconds = resolveNextPromptCacheWarmUntil(current.promptCacheWarmUntilEpochSeconds, p, warmUntil),
                        lastTurnOutcome = pendingEndOutcome,
                    )
                }
                maybeSettleTurn()
            }

            "approval.request" -> {
                val prompt = parseApprovalPrompt(p, fallbackId = p["prompt_id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString(), isCanonical = true)
                addPrompt(prompt)
            }

            "clarify.request" -> {
                val prompt = parseClarifyPrompt(p, fallbackId = p["prompt_id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString(), isCanonical = true)
                addPrompt(prompt)
            }

            "approval.settled", "clarify.settled" -> {
                val promptId = p["prompt_id"]?.jsonPrimitive?.contentOrNull ?: return
                removePrompt(promptId)
            }

            "request.cancel" -> {
                val id = p["id"]?.jsonPrimitive?.contentOrNull ?: return
                removePrompt(id)
            }

            "connection.request", "connection.update" -> {
                val op = runCatching { HermesJson.decodeFromJsonElement<HermesConnectionOperation>(p) }.getOrNull() ?: return
                _state.update { current ->
                    val existing = current.pendingConnection
                    if (existing != null && existing.opId == op.opId && op.seq < existing.seq) {
                        current
                    } else {
                        current.copy(pendingConnection = if (op.settled) null else op)
                    }
                }
            }

            "todo.updated" -> {
                val next = parseTodoState(p) ?: return
                _state.update { current ->
                    val prevRev = current.todoState?.revision ?: -1L
                    if (next.revision >= prevRev) current.copy(todoState = next) else current
                }
            }

            "subagent.spawn_requested", "subagent.start", "subagent.progress", "subagent.tool", "subagent.complete" -> {
                subagentDebounceJob?.cancel()
                subagentDebounceJob = scope.launch {
                    delay(200L)
                    refreshSubagents()
                }
            }

            "status.update" -> {
                val kind = p["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val text = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                when {
                    kind == "compacting" || kind == "compressing" -> _state.update { it.copy(isCompacting = true) }
                    kind == "compacted" || (kind == "status" && text == "ready") -> _state.update { it.copy(isCompacting = false) }
                }
            }

            "notification.show" -> {
                val notice = runCatching { HermesJson.decodeFromJsonElement<HermesHostNotice>(p) }.getOrNull() ?: return
                _state.update { current ->
                    val deduped = current.hostNotices.filterNot { notice.key != null && it.key == notice.key }
                    current.copy(hostNotices = deduped + notice)
                }
                val ttl = notice.ttlMs
                if (notice.kind == "ttl" && ttl != null && ttl > 0L) {
                    scope.launch {
                        delay(ttl)
                        dismissHostNotice(notice)
                    }
                }
            }

            "notification.clear" -> {
                val key = p["key"]?.jsonPrimitive?.contentOrNull ?: return
                _state.update { current ->
                    current.copy(hostNotices = current.hostNotices.filterNot { it.key == key })
                }
            }

            "session.reclaimed" -> {
                val sid = p["session_id"]?.jsonPrimitive?.contentOrNull
                val stored = p["stored_session_id"]?.jsonPrimitive?.contentOrNull
                if (sid == _state.value.runtimeSessionId || stored == _state.value.storedSessionKey) {
                    scope.launch { runCatching { attach() } }
                }
            }

            "error" -> {
                val msg = p["message"]?.jsonPrimitive?.contentOrNull ?: "Hermes turn failed."
                _state.update {
                    it.copy(
                        isRunning = false,
                        errorMessage = msg,
                        lastTurnOutcome = HermesTurnOutcome(status = "error", errorMessage = msg),
                    )
                }
            }
        }
    }

    private fun handleServerRequest(req: HermesServerRequest) {
        val isCanonical = gateway?.speaksCanonicalProtocol == true
        when (req.method) {
            // Auto-answer Desktop theme requests so the agent turn never stalls
            "theme.apply" -> {
                scope.launch {
                    val value = HermesJson.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject {
                            put("success", false)
                            put("error", "Theme changes from the agent are applied on Desktop.")
                        },
                    )
                    runCatching { rpc?.requestAnswer(req.id, buildJsonObject { put("value", value) }) }
                }
            }
            "theme.pick" -> {
                scope.launch {
                    runCatching { rpc?.requestAnswer(req.id, buildJsonObject { put("said", "Theme picker is available in Hermex Appearance settings.") }) }
                }
            }
            "approval" -> addPrompt(parseApprovalPrompt(req.params, fallbackId = req.id, isCanonical = isCanonical))
            "clarify" -> addPrompt(parseClarifyPrompt(req.params, fallbackId = req.id, isCanonical = isCanonical))
            "sudo", "secret", "vault.unlock_prompt", "vault.save_login", "vault.code" -> {
                addPrompt(
                    HermesBlockingPrompt.Credential(
                        requestId = req.id,
                        method = req.method,
                        envVar = req.params["env_var"]?.jsonPrimitive?.contentOrNull,
                        prompt = req.params["prompt"]?.jsonPrimitive?.contentOrNull,
                        backend = req.params["backend"]?.jsonPrimitive?.contentOrNull,
                        displayName = req.params["display_name"]?.jsonPrimitive?.contentOrNull,
                        origin = req.params["origin"]?.jsonPrimitive?.contentOrNull,
                        site = req.params["site"]?.jsonPrimitive?.contentOrNull,
                        hint = req.params["hint"]?.jsonPrimitive?.contentOrNull,
                        isCanonical = isCanonical,
                    ),
                )
            }
            "tour", "terminal.read", "window.read", "preview.read", "preview.act" -> {
                addPrompt(HermesBlockingPrompt.DesktopTask(requestId = req.id, method = req.method))
            }
        }
    }

    private fun maybeSettleTurn() {
        if (sawMessageComplete && sawSessionIdle) {
            _state.update { it.copy(isRunning = false, screenUseActive = false) }
        }
    }

    private fun addPrompt(prompt: HermesBlockingPrompt) {
        _state.update { current ->
            val filtered = current.blockingPrompts.filterNot { it.requestId == prompt.requestId }
            current.copy(blockingPrompts = filtered + prompt)
        }
    }

    private fun removePrompt(requestId: String) {
        _state.update { current ->
            current.copy(blockingPrompts = current.blockingPrompts.filterNot { it.requestId == requestId })
        }
    }

    private suspend fun dismissConnectionIfOpen(currentRpc: HermesRpc, runtimeId: String) {
        val op = _state.value.pendingConnection ?: return
        runCatching {
            currentRpc.connectionRespond(op.opId, runtimeId, buildJsonObject { put("settled_by", "continue") })
        }
        _state.update { it.copy(pendingConnection = null) }
    }

    private fun requireAttached(): Triple<HermesRpc, String, String?> {
        val currentRpc = rpc ?: throw HermesFailure.Transport("Conversation is not attached.")
        val runtimeId = _state.value.runtimeSessionId ?: throw HermesFailure.Transport("Session is not attached.")
        return Triple(currentRpc, runtimeId, _state.value.profile)
    }

    private fun requireWritable(): Triple<HermesRpc, String, String?> {
        if (replacedChatWriteBlocked) {
            throw HermesFailure.ResumeRefused("This Bot Chat was replaced on the host. Acknowledge the notice before sending.")
        }
        return requireAttached()
    }

    /**
     * Ensures the conversation has an active gateway socket and a live subscription for the
     * current session before issuing a write RPC. Without this, a WebSocket reconnect between
     * `attach()` and `prompt.submit`/`session.mutate` sends the RPC on a fresh unsubscribed
     * socket and the gateway refuses it with `permission_denied (field=subscription, resume required)`.
     */
    private suspend fun ensureWritable(): Triple<HermesRpc, String, String?> {
        if (replacedChatWriteBlocked) {
            throw HermesFailure.ResumeRefused("This Bot Chat was replaced on the host. Acknowledge the notice before sending.")
        }
        val currentGw = gateway
        val currentRpc = rpc
        val currentState = _state.value
        val runtimeId = currentState.runtimeSessionId
        val needsAttach = currentGw == null ||
            currentRpc == null ||
            runtimeId == null ||
            currentState.phase != HermesAttachPhase.CONNECTED ||
            !currentGw.hasSubscription(currentState.profile, runtimeId)
        if (needsAttach) {
            attach()
        }
        return requireWritable()
    }

    private suspend fun <T> withResubscribeRetry(
        retryFenceRefusal: Boolean = false,
        block: suspend (HermesRpc, String, String?) -> T,
    ): T {
        val (currentRpc, runtimeId, profile) = ensureWritable()
        return try {
            block(currentRpc, runtimeId, profile)
        } catch (error: HermesFailure.RpcError) {
            if (isSubscriptionPermissionError(error)) {
                attach()
                val (retryRpc, retryRuntimeId, retryProfile) = requireWritable()
                block(retryRpc, retryRuntimeId, retryProfile)
            } else {
                throw error
            }
        } catch (error: HermesFailure.FenceRefusal) {
            if (retryFenceRefusal) {
                attach()
                val (retryRpc, retryRuntimeId, retryProfile) = requireWritable()
                block(retryRpc, retryRuntimeId, retryProfile)
            } else {
                throw error
            }
        }
    }

    companion object {
        private const val MAX_HELD_FRAMES = 512

        internal fun isSubscriptionPermissionError(error: HermesFailure.RpcError): Boolean {
            val reason = error.data?.get("reason")?.jsonPrimitive?.contentOrNull
            val field = error.data?.get("field")?.jsonPrimitive?.contentOrNull
            val detail = error.data?.get("detail")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (reason == "permission_denied" && (field == "subscription" || detail.contains("resume", ignoreCase = true))) {
                return true
            }
            val msg = error.message.orEmpty()
            return msg.contains("resume required", ignoreCase = true) ||
                (msg.contains("permission_denied", ignoreCase = true) && msg.contains("subscription", ignoreCase = true))
        }

        internal fun parseEventObject(obj: JsonObject): HermesGatewayEvent? {
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
            val payload = (obj["payload"] as? JsonObject) ?: JsonObject(emptyMap())
            return HermesGatewayEvent(
                type = type,
                sessionId = obj["session_id"]?.jsonPrimitive?.contentOrNull,
                seq = obj["seq"]?.jsonPrimitive?.longOrNull,
                executionGeneration = obj["execution_generation"]?.jsonPrimitive?.longOrNull,
                admissionId = obj["admission_id"]?.jsonPrimitive?.contentOrNull,
                payload = payload,
                rawParams = obj,
            )
        }

        internal fun parsePendingAdmissions(element: JsonElement?): List<HermesPendingAdmission> =
            (element as? JsonArray)?.mapNotNull { item ->
                runCatching { HermesJson.decodeFromJsonElement<HermesPendingAdmission>(item) }.getOrNull()
            }?.filterNot { it.isHidden }.orEmpty()

        internal fun parsePromptsList(element: JsonElement?, isCanonical: Boolean): List<HermesBlockingPrompt> =
            (element as? JsonArray)?.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: obj["method"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val id = obj["prompt_id"]?.jsonPrimitive?.contentOrNull ?: obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                when (kind) {
                    "approval" -> parseApprovalPrompt(obj, id, isCanonical)
                    "clarify" -> parseClarifyPrompt(obj, id, isCanonical)
                    else -> null
                }
            }.orEmpty()

        internal fun parseOpenRequestsList(element: JsonElement?, isCanonical: Boolean): List<HermesBlockingPrompt> =
            (element as? JsonArray)?.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val params = (obj["params"] as? JsonObject) ?: obj
                when (method) {
                    "approval" -> parseApprovalPrompt(params, id, isCanonical)
                    "clarify" -> parseClarifyPrompt(params, id, isCanonical)
                    "sudo", "secret", "vault.unlock_prompt", "vault.save_login", "vault.code" ->
                        HermesBlockingPrompt.Credential(
                            requestId = id,
                            method = method,
                            envVar = params["env_var"]?.jsonPrimitive?.contentOrNull,
                            prompt = params["prompt"]?.jsonPrimitive?.contentOrNull,
                            backend = params["backend"]?.jsonPrimitive?.contentOrNull,
                            displayName = params["display_name"]?.jsonPrimitive?.contentOrNull,
                            origin = params["origin"]?.jsonPrimitive?.contentOrNull,
                            site = params["site"]?.jsonPrimitive?.contentOrNull,
                            hint = params["hint"]?.jsonPrimitive?.contentOrNull,
                            isCanonical = isCanonical,
                        )
                    "tour", "terminal.read", "window.read", "preview.read", "preview.act" ->
                        HermesBlockingPrompt.DesktopTask(requestId = id, method = method)
                    else -> null
                }
            }.orEmpty()

        internal fun parseApprovalPrompt(
            params: JsonObject,
            fallbackId: String,
            isCanonical: Boolean,
        ): HermesBlockingPrompt.Approval {
            val id = params["prompt_id"]?.jsonPrimitive?.contentOrNull
                ?: params["request_id"]?.jsonPrimitive?.contentOrNull
                ?: fallbackId
            val rawChoices = (params["choices"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.filter { it in setOf("once", "session", "always", "deny") }
                .orEmpty()
            val safeChoices = rawChoices.ifEmpty { listOf("deny") }
            val patternKeys = buildList {
                (params["pattern_keys"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.forEach(::add)
                params["pattern_key"]?.jsonPrimitive?.contentOrNull?.let(::add)
            }.distinct()
            return HermesBlockingPrompt.Approval(
                requestId = id,
                command = params["command"]?.jsonPrimitive?.contentOrNull,
                description = params["description"]?.jsonPrimitive?.contentOrNull,
                cwd = params["cwd"]?.jsonPrimitive?.contentOrNull,
                toolName = params["tool_name"]?.jsonPrimitive?.contentOrNull,
                choices = safeChoices,
                patternKeys = patternKeys,
                smartDenied = params["smart_denied"]?.jsonPrimitive?.booleanOrNull == true,
                allowSession = params["allow_session"]?.jsonPrimitive?.booleanOrNull != false,
                allowPermanent = params["allow_permanent"]?.jsonPrimitive?.booleanOrNull != false,
                kind = params["kind"]?.jsonPrimitive?.contentOrNull,
                path = params["path"]?.jsonPrimitive?.contentOrNull,
                access = params["access"]?.jsonPrimitive?.contentOrNull,
                host = params["host"]?.jsonPrimitive?.contentOrNull,
                label = params["label"]?.jsonPrimitive?.contentOrNull,
                risk = params["risk"]?.jsonPrimitive?.contentOrNull,
                executionGeneration = params["execution_generation"]?.jsonPrimitive?.longOrNull,
                isCanonical = isCanonical,
            )
        }

        internal fun parseClarifyPrompt(
            params: JsonObject,
            fallbackId: String,
            isCanonical: Boolean,
        ): HermesBlockingPrompt.Clarify {
            val id = params["prompt_id"]?.jsonPrimitive?.contentOrNull
                ?: params["request_id"]?.jsonPrimitive?.contentOrNull
                ?: fallbackId
            val lockedAnswers = (params["answers"] as? JsonObject)
                ?.mapValues { it.value.jsonPrimitive.contentOrNull }
                .orEmpty()
            val batch = (params["questions"] as? JsonArray)?.mapNotNull { elem ->
                val qObj = elem as? JsonObject ?: return@mapNotNull null
                val qid = qObj["qid"]?.jsonPrimitive?.contentOrNull
                    ?: qObj["id"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                val qText = qObj["question"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val qChoices = (qObj["choices"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                HermesBlockingPrompt.ClarifyQuestion(
                    qid = qid,
                    question = qText,
                    choices = qChoices,
                    multiSelect = qObj["multi_select"]?.jsonPrimitive?.booleanOrNull == true,
                    lockedAnswer = lockedAnswers[qid],
                )
            }.orEmpty()
            return HermesBlockingPrompt.Clarify(
                requestId = id,
                question = params["question"]?.jsonPrimitive?.contentOrNull,
                choices = (params["choices"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                multiSelect = params["multi_select"]?.jsonPrimitive?.booleanOrNull == true,
                questions = batch,
                executionGeneration = params["execution_generation"]?.jsonPrimitive?.longOrNull,
                isCanonical = isCanonical,
            )
        }

        internal fun parseTodoState(element: JsonElement?): HermesTodoState? {
            val obj = element as? JsonObject ?: return null
            val revision = obj["revision"]?.jsonPrimitive?.longOrNull ?: 0L
            val items = (obj["items"] as? JsonArray)?.mapNotNull { item ->
                runCatching { HermesJson.decodeFromJsonElement<HermesTodoItem>(item) }.getOrNull()
            }.orEmpty()
            return HermesTodoState(revision = revision, items = items)
        }

        internal fun parseContextWindow(usage: JsonObject): ContextWindowSnapshot? {
            val used = usage["context_used"]?.jsonPrimitive?.intOrNull ?: return null
            val max = usage["context_max"]?.jsonPrimitive?.intOrNull ?: return null
            if (max <= 0) return null
            return ContextWindowSnapshot(
                contextLength = max,
                thresholdTokens = max,
                lastPromptTokens = used,
                inputTokens = usage["input"]?.jsonPrimitive?.intOrNull,
                outputTokens = usage["output"]?.jsonPrimitive?.intOrNull,
            )
        }

        internal fun extractPromptCacheWarmUntil(frame: JsonObject): Double? {
            frame["prompt_cache_warm_until"]?.jsonPrimitive?.doubleOrNull?.let { return it }
            val usage = frame["usage"] as? JsonObject ?: return null
            return usage["cache_warm_until"]?.jsonPrimitive?.doubleOrNull
        }

        internal fun resolveNextPromptCacheWarmUntil(
            current: Double?,
            frame: JsonObject,
            extracted: Double?,
        ): Double? {
            if (extracted != null) return extracted
            val usage = frame["usage"] as? JsonObject
            return if (usage?.containsKey("calls") == true) null else current
        }

        internal fun mapHistoryMessage(storedKey: String, index: Int, obj: JsonObject): ChatMessage {
            val rowId = obj["id"]?.jsonPrimitive?.contentOrNull ?: index.toString()
            val role = obj["role"]?.jsonPrimitive?.contentOrNull ?: "assistant"
            val content = obj["content"]?.let {
                when (it) {
                    is JsonPrimitive -> it.contentOrNull.orEmpty()
                    else -> it.toString()
                }
            }.orEmpty()
            val reasoning = obj["reasoning"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf(ReasoningSegment(text = it)) }
            val ts = obj["timestamp"]?.jsonPrimitive?.doubleOrNull
                ?: obj["created_at"]?.jsonPrimitive?.doubleOrNull
            val toolCalls = (obj["tool_calls"] as? JsonArray)?.mapNotNull { tc ->
                runCatching { HermesJson.decodeFromJsonElement<ToolCall>(tc) }.getOrNull()
            }?.takeIf { it.isNotEmpty() }
            return ChatMessage(
                id = "$storedKey/row-$rowId",
                messageId = "$storedKey/row-$rowId",
                role = role,
                content = content,
                reasoning = reasoning,
                timestamp = ts,
                toolCalls = toolCalls,
            )
        }
    }
}
