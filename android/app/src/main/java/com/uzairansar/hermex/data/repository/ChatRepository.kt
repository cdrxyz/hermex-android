package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.model.ChatMessage
import com.uzairansar.hermex.core.model.ChatMessagePageMerger
import com.uzairansar.hermex.core.model.ChatStartRequest
import com.uzairansar.hermex.core.model.CompressionAnchorResolver
import com.uzairansar.hermex.core.model.CompressionReferenceCard
import com.uzairansar.hermex.core.model.ContextWindowSnapshot
import com.uzairansar.hermex.core.model.ApprovalChoice
import com.uzairansar.hermex.core.model.ApprovalPendingResponse
import com.uzairansar.hermex.core.model.ApprovalRespondResponse
import com.uzairansar.hermex.core.model.BackgroundStartResponse
import com.uzairansar.hermex.core.model.BtwStartResponse
import com.uzairansar.hermex.core.model.ChatCancelResponse
import com.uzairansar.hermex.core.model.ChatSteerResponse
import com.uzairansar.hermex.core.model.ClarificationPendingResponse
import com.uzairansar.hermex.core.model.ClarificationRespondResponse
import com.uzairansar.hermex.core.model.FileResponse
import com.uzairansar.hermex.core.model.ModelSummary
import com.uzairansar.hermex.core.model.NewSessionRequest
import com.uzairansar.hermex.core.model.PendingApproval
import com.uzairansar.hermex.core.model.PendingClarification
import com.uzairansar.hermex.core.model.SessionYoloResponse
import com.uzairansar.hermex.core.model.PersonalitySetResponse
import com.uzairansar.hermex.core.model.PersonalitySummary
import com.uzairansar.hermex.core.model.ProfilesResponse
import com.uzairansar.hermex.core.model.ProfileSwitchResponse
import com.uzairansar.hermex.core.model.ProfileSummary
import com.uzairansar.hermex.core.model.ReasoningResponse
import com.uzairansar.hermex.core.model.SessionCompressResponse
import com.uzairansar.hermex.core.model.SessionDetail
import com.uzairansar.hermex.core.model.SessionMutationResponse
import com.uzairansar.hermex.core.model.SessionRetryResponse
import com.uzairansar.hermex.core.model.SessionStatusResponse
import com.uzairansar.hermex.core.model.SessionSummary
import com.uzairansar.hermex.core.model.SessionUndoResponse
import com.uzairansar.hermex.core.model.SkillSummary
import com.uzairansar.hermex.core.model.ToolCallGroup
import com.uzairansar.hermex.core.model.ToolCallGroupResolver
import com.uzairansar.hermex.core.model.TranscribeResponse
import com.uzairansar.hermex.core.model.TranscriptMediaReference
import com.uzairansar.hermex.core.model.UploadResponse
import com.uzairansar.hermex.core.model.WorkspacesResponse
import com.uzairansar.hermex.core.model.compressionAnchorMetadata
import com.uzairansar.hermex.core.model.contextWindowSnapshot
import com.uzairansar.hermex.core.model.hasOlderMessages
import com.uzairansar.hermex.core.model.isConfirmedMutation
import com.uzairansar.hermex.core.model.resolvedMessagesOffset
import com.uzairansar.hermex.core.network.HermesApiClient
import com.uzairansar.hermex.core.network.ApiError
import com.uzairansar.hermex.core.network.SseEvent
import com.uzairansar.hermex.core.network.SseReplayCursor
import com.uzairansar.hermex.core.network.SseStreamClient
import com.uzairansar.hermex.core.network.ToolStreamEvent
import com.uzairansar.hermex.core.network.hermes.HermesBlockingPrompt
import com.uzairansar.hermex.core.network.hermes.HermesConversationEngine
import com.uzairansar.hermex.core.network.hermes.HermesConversationTarget
import com.uzairansar.hermex.core.network.hermes.HermesFailure
import com.uzairansar.hermex.core.network.hermes.HermesRpc
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.data.db.CacheDao
import com.uzairansar.hermex.data.db.CachedMessageEntity
import com.uzairansar.hermex.data.db.CachedSessionEntity
import com.uzairansar.hermex.data.db.ServerCacheOwnership
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private const val MESSAGE_PAGE_LIMIT = 50
internal const val HERMES_STREAM_PREFIX = "hermes-stream:"

/**
 * Synthetic session id prefix for canonical bot chats. `bot-chat:<profile>` routes the
 * whole session pipeline (ChatViewModel/ChatRoute) onto the profile's canonical Bot Chat
 * conversation instead of an ExistingSession, so bot chats render exactly like sessions.
 */
const val BOT_CHAT_SESSION_PREFIX = "bot-chat:"

fun botChatProfile(sessionId: String): String? =
    sessionId.takeIf { it.startsWith(BOT_CHAT_SESSION_PREFIX) }
        ?.removePrefix(BOT_CHAT_SESSION_PREFIX)
        ?.takeIf { it.isNotBlank() }

fun botChatSessionId(profile: String): String = "$BOT_CHAT_SESSION_PREFIX$profile"

data class ChatSessionSnapshot(
    val messages: List<ChatMessage>,
    val messagesOffset: Int = 0,
    val hasOlderMessages: Boolean = false,
    val compressionReferenceCard: CompressionReferenceCard? = null,
    val completedToolCallGroups: List<ToolCallGroup> = emptyList(),
    val contextWindowSnapshot: ContextWindowSnapshot? = null,
    val title: String? = null,
    val workspace: String? = null,
    val model: String? = null,
    val modelProvider: String? = null,
    val profile: String? = null,
    val activeStreamId: String? = null,
    val isStreaming: Boolean = false,
)

data class ChatSessionConfiguration(
    val workspace: String? = null,
    val model: String? = null,
    val modelProvider: String? = null,
)

data class ChatSessionClearResult(
    val snapshot: ChatSessionSnapshot? = null,
    val error: String? = null,
)

class ChatRepository(
    private val client: HermesApiClient,
    private val cacheDao: CacheDao,
    private val cacheOwnership: ServerCacheOwnership,
    private val sse: SseStreamClient,
    val hermesSession: HermesServerSession? = null,
) {
    val serverUrl: String = client.baseUrl.toString()
    val isDirectHermes: Boolean get() = hermesSession != null
    private val streamEventIds = ConcurrentHashMap<String, String>()
    private val streamCacheGenerations = ConcurrentHashMap<String, Long>()
    private val hermesConversations = ConcurrentHashMap<String, HermesConversationEngine>()

    fun hermesConversation(sessionId: String): HermesConversationEngine? = hermesConversations[sessionId]

    /** Returns (creating if needed) the Direct Hermes engine for a session or bot-chat key. */
    fun ensureHermesConversation(sessionId: String): HermesConversationEngine? {
        if (hermesSession == null) return null
        return getOrCreateHermesConversation(sessionId)
    }

    private fun getOrCreateHermesConversation(
        sessionId: String,
        profile: String? = null,
    ): HermesConversationEngine {
        val hermes = requireNotNull(hermesSession)
        return hermesConversations.computeIfAbsent(sessionId) { key ->
            val botProfile = botChatProfile(key)
            if (botProfile != null) {
                hermes.createConversation(HermesConversationTarget.CanonicalBotChat(profile = botProfile))
            } else {
                hermes.createConversation(HermesConversationTarget.ExistingSession(profile = profile, sessionKey = key))
            }
        }
    }

    fun closeHermesConversation(sessionId: String) {
        hermesConversations.remove(sessionId)?.close()
    }

    suspend fun loadCachedSessionSnapshot(sessionId: String): ChatSessionSnapshot? =
        loadCachedSessionSnapshot(
            sessionId = sessionId,
            now = System.currentTimeMillis(),
            operationGeneration = cacheOwnership.generation(serverUrl),
        )

    suspend fun loadSessionSnapshot(sessionId: String): ResultState<ChatSessionSnapshot> {
        val operationGeneration = cacheOwnership.generation(serverUrl)
        val now = System.currentTimeMillis()
        return try {
            if (hermesSession != null) {
                val engine = getOrCreateHermesConversation(sessionId)
                val convState = engine.attach()
                val detail = SessionDetail(
                    sessionId = convState.storedSessionKey ?: sessionId,
                    title = convState.title,
                    workspace = convState.cwd,
                    model = convState.model,
                    modelProvider = convState.provider,
                    profile = convState.profile,
                    messages = convState.messages,
                    isStreaming = convState.isRunning,
                    activeStreamId = if (convState.isRunning) "$HERMES_STREAM_PREFIX$sessionId" else null,
                )
                cacheSessionSnapshot(sessionId, detail, convState.messages, now, operationGeneration)
                return ResultState.Data(
                    ChatSessionSnapshot(
                        messages = convState.messages,
                        hasOlderMessages = convState.hasOlderMessages,
                        contextWindowSnapshot = convState.contextWindow,
                        title = convState.title,
                        workspace = convState.cwd,
                        model = convState.model,
                        modelProvider = convState.provider,
                        profile = convState.profile,
                        activeStreamId = if (convState.isRunning) "$HERMES_STREAM_PREFIX$sessionId" else null,
                        isStreaming = convState.isRunning,
                    ),
                )
            }
            val session = client.session(sessionId).session
                ?: throw ApiError.InvalidResponse("The server did not return this conversation.")
            val messages = session.messages.orEmpty()
            cacheSessionSnapshot(sessionId, session, messages, now, operationGeneration)
            ResultState.Data(snapshotFromSession(session))
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (error is ApiError.Unauthorized) return ResultState.Error(error.userMessage(), error)
            if (error is ApiError.Http && error.statusCode == 404) {
                cacheOwnership.writeIfCurrent(serverUrl, operationGeneration) {
                    cacheDao.purgeSession(serverUrl, sessionId)
                }
                return ResultState.Error(error.userMessage(), error)
            }
            if (!error.isChatCacheFallbackEligible()) return ResultState.Error(error.userMessage(), error)
            val cached = loadCachedSessionSnapshot(sessionId, now, operationGeneration)
                ?: return ResultState.Error(error.userMessage(), error)
            ResultState.Data(cached, fromCache = true)
        }
    }

    suspend fun snapshotFromCompletedSession(
        sessionId: String,
        session: SessionDetail,
        streamId: String? = null,
        turnTokensPerSecond: Double? = null,
    ): ChatSessionSnapshot {
        val operationGeneration = streamId?.let(streamCacheGenerations::remove)
            ?: cacheOwnership.generation(serverUrl)
        val messages = session.messages.orEmpty().withLatestAssistantResponseSpeed(turnTokensPerSecond)
        val now = System.currentTimeMillis()
        val resolvedSessionId = session.sessionId?.takeIf { it.isNotBlank() } ?: sessionId
        replaceCachedMessages(resolvedSessionId, messages, now, operationGeneration)
        return snapshotFromSession(session, messagesOverride = messages)
    }

    suspend fun cacheMessages(sessionId: String, messages: List<ChatMessage>) {
        replaceCachedMessages(sessionId, messages)
    }

    suspend fun send(
        sessionId: String?,
        message: String,
        model: ModelSummary? = null,
        profile: ProfileSummary? = null,
        profileName: String? = null,
        explicitModelPick: Boolean = false,
        attachments: List<UploadResponse> = emptyList(),
        workspace: String? = null,
    ): String? {
        val operationGeneration = cacheOwnership.generation(serverUrl)
        if (hermesSession != null) {
            val resolvedProfile = profile?.name ?: profile?.displayName ?: profileName
            val engine = if (sessionId.isNullOrBlank()) {
                val created = hermesSession.createConversation(
                    HermesConversationTarget.NewSession(
                        profile = resolvedProfile,
                        cwd = workspace,
                        model = model?.id ?: model?.name,
                        provider = model?.provider,
                    ),
                )
                val attached = created.attach()
                val key = attached.storedSessionKey ?: attached.runtimeSessionId ?: return null
                hermesConversations[key] = created
                created
            } else {
                getOrCreateHermesConversation(sessionId, resolvedProfile).also { eng ->
                    if (eng.state.value.runtimeSessionId == null) eng.attach()
                }
            }
            val attachmentPairs = attachments.mapNotNull { att ->
                val path = att.path?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val mime = att.mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                path to mime
            }
            engine.sendPrompt(text = message, attachments = attachmentPairs)
            // Keep the conversation map key (e.g. `bot-chat:<profile>` or stored session key)
            // so `stream()` and `cancel()` always resolve the exact same engine instance.
            val streamKey = sessionId?.takeIf { it.isNotBlank() }
                ?: engine.state.value.storedSessionKey
                ?: engine.state.value.runtimeSessionId
                ?: return null
            val streamId = "$HERMES_STREAM_PREFIX$streamKey"
            streamCacheGenerations[streamId] = operationGeneration
            return streamId
        }
        val streamId = client.chatStart(
            ChatStartRequest(
                sessionId = sessionId,
                message = message,
                workspace = workspace,
                model = model?.id ?: model?.name,
                modelProvider = model?.provider,
                profile = profile?.name ?: profile?.displayName ?: profileName,
                explicitModelPick = explicitModelPick,
                attachments = attachments.ifEmpty { null },
            ),
        ).streamId
        streamId?.let { streamCacheGenerations[it] = operationGeneration }
        return streamId
    }

    fun stream(streamId: String, replayAfterSeq: Int? = null): Flow<SseEvent> {
        if (hermesSession != null) {
            if (streamId.startsWith(HERMES_STREAM_PREFIX)) {
                val sessionKey = streamId.removePrefix(HERMES_STREAM_PREFIX)
                return streamDirectHermes(sessionKey)
            }
            // Never fall through to the webui SSE client on a Direct host (no Direct cookie jar -> 401 logout).
            return flow {
                throw ApiError.InvalidResponse("Direct Hermes streams require a gateway stream ID.")
            }
        }
        return sse.stream(client.streamUrl(streamId, replayAfterSeq)) { eventId ->
            streamEventIds[streamId] = eventId
        }
    }

    private fun streamDirectHermes(sessionKey: String): Flow<SseEvent> = channelFlow {
        val hermes = requireNotNull(hermesSession)
        val engine = getOrCreateHermesConversation(sessionKey)
        val state = engine.state.value
        val gw = hermes.pool.forProfile(state.profile)
        var sawComplete = false
        var sawIdle = false
        gw.events.collect { event ->
            val runtimeId = engine.state.value.runtimeSessionId
            val storedKey = engine.state.value.storedSessionKey
            if (event.sessionId != null && runtimeId != null &&
                event.sessionId != runtimeId && event.sessionId != storedKey
            ) {
                return@collect
            }
            val p = event.payload
            when (event.type) {
                "message.delta" -> {
                    val chunk = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (chunk.isNotEmpty()) send(SseEvent.Token(chunk))
                }
                "message.interim" -> {
                    val text = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val already = p["already_streamed"]?.jsonPrimitive?.booleanOrNull
                    if (text.isNotEmpty()) send(SseEvent.InterimAssistant(text, already))
                }
                "reasoning.delta" -> {
                    val chunk = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (chunk.isNotEmpty()) send(SseEvent.Reasoning(chunk))
                }
                "tool.start" -> {
                    send(
                        SseEvent.ToolStarted(
                            ToolStreamEvent(
                                eventType = "tool",
                                name = p["name"]?.jsonPrimitive?.contentOrNull,
                                args = (p["args"] as? JsonObject) ?: (p["arguments"] as? JsonObject),
                                toolCallId = p["tool_id"]?.jsonPrimitive?.contentOrNull,
                            ),
                        ),
                    )
                }
                "tool.complete" -> {
                    send(
                        SseEvent.ToolCompleted(
                            ToolStreamEvent(
                                eventType = "tool_complete",
                                name = p["name"]?.jsonPrimitive?.contentOrNull,
                                preview = p["result"]?.let { if (it is JsonPrimitive) it.contentOrNull else it.toString() },
                                duration = p["duration_s"]?.jsonPrimitive?.doubleOrNull,
                                isError = p["is_error"]?.jsonPrimitive?.booleanOrNull,
                                toolCallId = p["tool_id"]?.jsonPrimitive?.contentOrNull,
                            ),
                        ),
                    )
                }
                "session.title" -> {
                    send(SseEvent.Title(storedKey ?: sessionKey, p["title"]?.jsonPrimitive?.contentOrNull))
                }
                "approval.request" -> {
                    val prompt = HermesConversationEngine.parseApprovalPrompt(p, p["prompt_id"]?.jsonPrimitive?.contentOrNull.orEmpty(), isCanonical = true)
                    send(
                        SseEvent.ApprovalPending(
                            ApprovalPendingResponse(
                                pending = PendingApproval(
                                    approvalId = prompt.requestId,
                                    id = prompt.requestId,
                                    command = prompt.command ?: prompt.path ?: prompt.host,
                                    description = prompt.description ?: prompt.label,
                                ),
                                pendingCount = 1,
                            ),
                        ),
                    )
                }
                "clarify.request" -> {
                    val prompt = HermesConversationEngine.parseClarifyPrompt(p, p["prompt_id"]?.jsonPrimitive?.contentOrNull.orEmpty(), isCanonical = true)
                    send(
                        SseEvent.ClarificationPending(
                            ClarificationPendingResponse(
                                pending = PendingClarification(
                                    clarifyId = prompt.requestId,
                                    question = prompt.question ?: prompt.questions.firstOrNull()?.question,
                                    choicesOffered = prompt.choices.ifEmpty { prompt.questions.firstOrNull()?.choices },
                                ),
                                pendingCount = 1,
                            ),
                        ),
                    )
                }
                "message.complete" -> {
                    if (event.admissionId != null && event.executionGeneration == null) return@collect
                    sawComplete = true
                    val status = p["status"]?.jsonPrimitive?.contentOrNull
                    if (status == "interrupted") {
                        send(SseEvent.Cancelled(sessionId = storedKey ?: sessionKey))
                        close()
                    } else if (status == "error") {
                        val msg = p["error"]?.jsonPrimitive?.contentOrNull ?: "Hermes turn failed."
                        send(SseEvent.Error(message = msg, sessionId = storedKey ?: sessionKey))
                        close()
                    } else if (sawIdle) {
                        val snap = engine.state.value
                        send(
                            SseEvent.Done(
                                sessionId = storedKey ?: sessionKey,
                                usage = snap.contextWindow,
                                session = SessionDetail(
                                    sessionId = storedKey ?: sessionKey,
                                    title = snap.title,
                                    workspace = snap.cwd,
                                    model = snap.model,
                                    modelProvider = snap.provider,
                                    profile = snap.profile,
                                    messages = snap.messages,
                                ),
                            ),
                        )
                        send(SseEvent.StreamEnd)
                        close()
                    }
                }
                "session.info" -> {
                    if (p["running"]?.jsonPrimitive?.booleanOrNull == false) {
                        sawIdle = true
                        if (sawComplete) {
                            val snap = engine.state.value
                            send(
                                SseEvent.Done(
                                    sessionId = storedKey ?: sessionKey,
                                    usage = snap.contextWindow,
                                    session = SessionDetail(
                                        sessionId = storedKey ?: sessionKey,
                                        title = snap.title,
                                        workspace = snap.cwd,
                                        model = snap.model,
                                        modelProvider = snap.provider,
                                        profile = snap.profile,
                                        messages = snap.messages,
                                    ),
                                ),
                            )
                            send(SseEvent.StreamEnd)
                            close()
                        }
                    }
                }
                "error" -> {
                    send(SseEvent.Error(message = p["message"]?.jsonPrimitive?.contentOrNull ?: "Hermes stream error.", sessionId = storedKey ?: sessionKey))
                    close()
                }
            }
        }
    }

    suspend fun cancel(streamId: String): ChatCancelResponse {
        if (hermesSession != null && streamId.startsWith(HERMES_STREAM_PREFIX)) {
            val sessionKey = streamId.removePrefix(HERMES_STREAM_PREFIX)
            hermesConversations[sessionKey]?.stop(holdQueue = true)
            streamCacheGenerations.remove(streamId)
            return ChatCancelResponse(ok = true, cancelled = true)
        }
        return client.chatCancel(streamId).also {
            streamCacheGenerations.remove(streamId)
        }
    }
    suspend fun chatStreamStatus(streamId: String): SessionStatusResponse {
        if (hermesSession != null || streamId.startsWith(HERMES_STREAM_PREFIX)) {
            val sessionKey = streamId.removePrefix(HERMES_STREAM_PREFIX)
            val engine = hermesConversations[sessionKey]
            val isRunning = engine?.state?.value?.isRunning == true
            return SessionStatusResponse(
                active = isRunning,
                streamId = if (isRunning) streamId else null,
                isStreaming = isRunning,
                error = engine?.state?.value?.errorMessage,
            )
        }
        return client.chatStreamStatus(streamId)
    }
    fun replayAfterSeq(streamId: String): Int? = SseReplayCursor.afterSeqFromEventId(streamEventIds[streamId])
    fun clearStreamCursor(streamId: String) {
        streamEventIds.remove(streamId)
        streamCacheGenerations.remove(streamId)
    }
    suspend fun steer(sessionId: String, text: String): ChatSteerResponse {
        if (hermesSession != null) {
            getOrCreateHermesConversation(sessionId).steer(text)
            return ChatSteerResponse(accepted = true)
        }
        return client.chatSteer(sessionId, text)
    }
    suspend fun startBtw(sessionId: String, question: String): BtwStartResponse {
        if (hermesSession != null) {
            val eng = getOrCreateHermesConversation(sessionId)
            val runtimeId = eng.state.value.runtimeSessionId ?: sessionId
            val rpc = HermesRpc(hermesSession.pool.forProfile(eng.state.value.profile), hermesSession.connection)
            val reply = rpc.promptBtw(runtimeId, question)
            return BtwStartResponse(
                sessionId = reply["session_id"]?.jsonPrimitive?.contentOrNull ?: runtimeId,
                parentSessionId = sessionId,
            )
        }
        return client.startBtw(sessionId, question)
    }
    suspend fun startBackground(sessionId: String, prompt: String): BackgroundStartResponse {
        if (hermesSession != null) {
            val eng = getOrCreateHermesConversation(sessionId)
            val runtimeId = eng.state.value.runtimeSessionId ?: sessionId
            val rpc = HermesRpc(hermesSession.pool.forProfile(eng.state.value.profile), hermesSession.connection)
            val reply = rpc.promptBackground(runtimeId, prompt)
            return BackgroundStartResponse(
                taskId = reply["task_id"]?.jsonPrimitive?.contentOrNull,
                sessionId = runtimeId,
            )
        }
        return client.startBackground(sessionId, prompt)
    }
    suspend fun backgroundStatus(sessionId: String) = client.backgroundStatus(sessionId)
    suspend fun submitGoal(
        sessionId: String,
        args: String,
        workspace: String?,
        model: ModelSummary?,
        profile: ProfileSummary?,
    ) =
        client.submitGoal(
            sessionId = sessionId,
            args = args,
            workspace = workspace,
            model = model?.id ?: model?.name,
            modelProvider = model?.provider,
            profile = profile?.name,
        )
    suspend fun compressSession(sessionId: String, focusTopic: String?): SessionCompressResponse {
        val operationGeneration = cacheOwnership.generation(serverUrl)
        if (hermesSession != null) {
            val engine = getOrCreateHermesConversation(sessionId)
            engine.compress(focusTopic)
            val refreshed = engine.attach()
            val detail = SessionDetail(
                sessionId = refreshed.storedSessionKey ?: sessionId,
                title = refreshed.title,
                workspace = refreshed.cwd,
                model = refreshed.model,
                modelProvider = refreshed.provider,
                profile = refreshed.profile,
                messages = refreshed.messages,
            )
            replaceCachedMessages(sessionId, refreshed.messages, generation = operationGeneration)
            return SessionCompressResponse(ok = true, session = detail, focusTopic = focusTopic)
        }
        return client.compressSession(sessionId, focusTopic).also { response ->
            if (response.isConfirmedMutation()) {
                response.session?.let { session ->
                    val resolvedSessionId = session.sessionId?.takeIf { it.isNotBlank() } ?: sessionId
                    replaceCachedMessages(resolvedSessionId, session.messages.orEmpty(), generation = operationGeneration)
                }
            }
        }
    }

    suspend fun undoSession(sessionId: String): SessionUndoResponse {
        if (hermesSession != null) {
            val engine = getOrCreateHermesConversation(sessionId)
            val reply = engine.undo()
            val removed = reply["removed_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            return SessionUndoResponse(ok = true, removedCount = removed ?: 1)
        }
        return client.undoSession(sessionId)
    }

    suspend fun retrySession(sessionId: String): SessionRetryResponse {
        if (hermesSession != null) {
            return SessionRetryResponse(
                ok = false,
                error = "Retrying the last turn directly is not supported on Direct Hermes hosts.",
            )
        }
        return client.retrySession(sessionId)
    }

    suspend fun renameSession(sessionId: String, title: String): SessionMutationResponse {
        val operationGeneration = cacheOwnership.generation(serverUrl)
        val response = if (hermesSession != null) {
            val engine = getOrCreateHermesConversation(sessionId)
            val key = engine.state.value.storedSessionKey ?: sessionId
            hermesSession.sessions.patchSessionMetadata(key, engine.state.value.profile, "title", JsonPrimitive(title))
        } else {
            client.renameSession(sessionId, title)
        }
        if (response.isConfirmedMutation()) {
            cacheOwnership.writeIfCurrent(serverUrl, operationGeneration) {
                cacheDao.updateSessionTitle(serverUrl, sessionId, title)
            }
        }
        return response
    }

    suspend fun branchSession(sessionId: String, title: String? = null, keepCount: Int? = null): SessionDuplicateResult {
        if (hermesSession != null) {
            val engine = getOrCreateHermesConversation(sessionId)
            val key = engine.state.value.storedSessionKey ?: sessionId
            val resp = hermesSession.sessions.branchSession(
                sessionKey = key,
                profile = engine.state.value.profile,
                title = title,
                expectedRevision = engine.state.value.revision,
            )
            val branchId = resp.sessionId?.takeIf { it.isNotBlank() }
                ?: return SessionDuplicateResult(errorMessage = resp.error ?: "The server did not return the forked session ID.")
            return SessionDuplicateResult(
                session = SessionSummary(
                    sessionId = branchId,
                    title = title ?: resp.title,
                    profile = engine.state.value.profile,
                    workspace = engine.state.value.cwd,
                    model = engine.state.value.model,
                    modelProvider = engine.state.value.provider,
                ),
            )
        }
        val response = client.branchSession(sessionId, keepCount = keepCount, title = title)
        val branchId = response.sessionId?.takeIf { it.isNotBlank() }
            ?: return SessionDuplicateResult(errorMessage = response.error ?: "The server did not return the forked session ID.")
        val branch = client.session(branchId, includeMessages = false, limit = null).session
            ?: return SessionDuplicateResult(errorMessage = "The server did not return the forked session.")
        return SessionDuplicateResult(session = branch.toSummary())
    }

    suspend fun sessionYolo(sessionId: String): SessionYoloResponse {
        if (hermesSession != null) {
            // Direct Hermes hosts have no webui yolo state; approvals arrive as WS prompts.
            return SessionYoloResponse(ok = true, yoloEnabled = false)
        }
        return client.sessionYolo(sessionId)
    }

    suspend fun setSessionYolo(sessionId: String, enabled: Boolean): SessionYoloResponse {
        if (hermesSession != null) {
            return SessionYoloResponse(
                ok = true,
                yoloEnabled = false,
                error = "Approval bypass is not available on Direct Hermes hosts. Answer the approval with \"Allow for session\" instead.",
            )
        }
        return client.setSessionYolo(sessionId, enabled)
    }

    suspend fun truncateSessionSnapshot(sessionId: String, keepCount: Int): ChatSessionSnapshot {
        if (hermesSession != null) {
            throw ApiError.InvalidResponse("Editing or truncating earlier messages is not supported on Direct Hermes hosts.")
        }
        val response = client.truncateSession(sessionId, keepCount)
        val session = response.session
            ?: throw ApiError.InvalidResponse("The server did not return the truncated session.")
        val messages = session.messages
            ?: throw ApiError.InvalidResponse("The server did not return the truncated transcript.")
        val resolvedSessionId = session.sessionId?.takeIf { value -> value.isNotBlank() } ?: sessionId
        replaceCachedMessagesAfterMutation(resolvedSessionId, messages)
        return snapshotFromSession(session)
    }

    suspend fun clearSessionSnapshot(sessionId: String): ChatSessionClearResult {
        if (hermesSession != null) {
            return ChatSessionClearResult(
                error = "Clearing a conversation in place is not supported on Direct Hermes hosts. Start a new chat instead.",
            )
        }
        val response = client.clearSession(sessionId)
        val error = response.error?.trim()?.takeIf { it.isNotBlank() }
        if (!response.isConfirmedMutation()) {
            return ChatSessionClearResult(error = error ?: "The server could not clear this conversation.")
        }

        val session = response.session
            ?: return ChatSessionClearResult(error = "The server did not return the cleared session.")
        val clearedMessages = session.messages.orEmpty()
        val resolvedSessionId = session.sessionId?.takeIf { it.isNotBlank() } ?: sessionId
        replaceCachedMessagesAfterMutation(resolvedSessionId, clearedMessages)
        return ChatSessionClearResult(snapshot = snapshotFromSession(session, messagesOverride = clearedMessages))
    }

    suspend fun updateSessionConfiguration(
        sessionId: String,
        workspace: String?,
        model: ModelSummary?,
    ): ChatSessionConfiguration {
        if (hermesSession != null) {
            val engine = getOrCreateHermesConversation(sessionId)
            val modelId = (model?.id ?: model?.name)?.trim()?.takeIf { it.isNotBlank() }
            val provider = model?.provider?.trim().orEmpty()
            val cleanWorkspace = workspace?.trim()?.takeIf { it.isNotBlank() }
            var resolvedModel = engine.state.value.model ?: modelId
            var resolvedProvider = engine.state.value.provider ?: provider.takeIf { it.isNotBlank() }
            var resolvedWorkspace = engine.state.value.cwd ?: cleanWorkspace

            val modelChanged = modelId != null && (
                modelId != engine.state.value.model ||
                    (provider.isNotBlank() && provider != engine.state.value.provider)
                )
            if (modelChanged) {
                val reply = engine.setModel(model = modelId, provider = provider, confirm = true)
                resolvedModel = reply["model"]?.jsonPrimitive?.contentOrNull ?: modelId
                resolvedProvider = reply["provider"]?.jsonPrimitive?.contentOrNull
                    ?: provider.takeIf { it.isNotBlank() }
                    ?: engine.state.value.provider
            }
            if (cleanWorkspace != null && cleanWorkspace != engine.state.value.cwd && botChatProfile(sessionId) == null) {
                engine.setWorkspace(cleanWorkspace)
                resolvedWorkspace = engine.state.value.cwd ?: cleanWorkspace
            }
            return ChatSessionConfiguration(
                workspace = resolvedWorkspace,
                model = resolvedModel,
                modelProvider = resolvedProvider,
            )
        }
        val response = client.updateSession(
            sessionId = sessionId,
            workspace = workspace?.trim()?.takeIf { it.isNotBlank() },
            model = model?.id ?: model?.name,
            modelProvider = model?.provider,
        )
        val session = response.session
            ?: throw ApiError.InvalidResponse("The server did not return the updated session configuration.")
        return ChatSessionConfiguration(
            workspace = session.workspace ?: workspace,
            model = session.model ?: (model?.id ?: model?.name),
            modelProvider = session.modelProvider ?: model?.provider,
        )
    }

    suspend fun loadOlderSessionSnapshot(
        sessionId: String,
        before: Int,
        currentMessages: List<ChatMessage>,
    ): ChatSessionSnapshot {
        val operationGeneration = cacheOwnership.generation(serverUrl)
        if (hermesSession != null) {
            val engine = getOrCreateHermesConversation(sessionId)
            val convState = engine.state.value
            val key = convState.storedSessionKey ?: sessionId
            val (olderMessages, hasMore) = engine.fetchHistoryPage(
                storedKey = key,
                profile = convState.profile,
                limit = MESSAGE_PAGE_LIMIT,
                offset = currentMessages.size,
            )
            val messages = ChatMessagePageMerger.prependOlderMessages(
                olderMessages = olderMessages,
                currentMessages = currentMessages,
            )
            val now = System.currentTimeMillis()
            replaceCachedMessages(sessionId, messages, now, operationGeneration)
            return ChatSessionSnapshot(
                messages = messages,
                hasOlderMessages = hasMore,
                contextWindowSnapshot = convState.contextWindow,
                title = convState.title,
                workspace = convState.cwd,
                model = convState.model,
                modelProvider = convState.provider,
                profile = convState.profile,
                activeStreamId = if (convState.isRunning) "$HERMES_STREAM_PREFIX$sessionId" else null,
                isStreaming = convState.isRunning,
            )
        }
        val session = client.session(
            id = sessionId,
            includeMessages = true,
            limit = MESSAGE_PAGE_LIMIT,
            before = before,
        ).session ?: throw ApiError.InvalidResponse("The server did not return the requested conversation page.")
        val olderMessages = session.messages
            ?: throw ApiError.InvalidResponse("The server did not return messages for the requested conversation page.")
        val messages = ChatMessagePageMerger.prependOlderMessages(
            olderMessages = olderMessages,
            currentMessages = currentMessages,
        )
        val now = System.currentTimeMillis()
        replaceCachedMessages(sessionId, messages, now, operationGeneration)
        return snapshotFromSession(session, messagesOverride = messages)
    }

    suspend fun createSession(
        workspace: String?,
        model: ModelSummary?,
        profile: ProfileSummary?,
    ): SessionSummary? {
        if (hermesSession != null) {
            val profileName = profile?.name?.trim()?.takeIf { it.isNotBlank() }
            val gw = hermesSession.pool.forProfile(profileName)
            val created = HermesRpc(gw, hermesSession.connection).sessionCreate(
                profile = profileName,
                cwd = workspace?.trim()?.takeIf { it.isNotBlank() },
                model = model?.id ?: model?.name,
                provider = model?.provider,
            )
            val key = created["stored_session_id"]?.jsonPrimitive?.contentOrNull
                ?: created["session_id"]?.jsonPrimitive?.contentOrNull
                ?: return null
            return SessionSummary(
                sessionId = key,
                profile = profileName,
                workspace = workspace?.trim()?.takeIf { it.isNotBlank() },
                model = model?.id ?: model?.name,
                modelProvider = model?.provider,
            )
        }
        return client.newSession(
            NewSessionRequest(
                workspace = workspace?.trim()?.takeIf { it.isNotBlank() },
                model = model?.id ?: model?.name,
                modelProvider = model?.provider,
                profile = profile?.name,
            ),
        ).session
    }

    suspend fun approvalPending(sessionId: String): ApprovalPendingResponse {
        if (hermesSession != null) {
            // webui-only REST endpoint; on a gateway host read the live WS prompts instead.
            return HermesPromptMapping.approvalPending(
                getOrCreateHermesConversation(sessionId).state.value.blockingPrompts,
            )
        }
        return client.approvalPending(sessionId)
    }
    suspend fun respondApproval(sessionId: String, choice: ApprovalChoice, approvalId: String?): ApprovalRespondResponse {
        if (hermesSession != null) {
            val eng = getOrCreateHermesConversation(sessionId)
            val prompt = eng.state.value.blockingPrompts
                .filterIsInstance<HermesBlockingPrompt.Approval>()
                .firstOrNull { approvalId == null || it.requestId == approvalId }
                ?: HermesBlockingPrompt.Approval(requestId = approvalId.orEmpty())
            val choiceWire = when (choice) {
                ApprovalChoice.Once -> "once"
                ApprovalChoice.Session -> "session"
                ApprovalChoice.Always -> "always"
                ApprovalChoice.Deny -> "deny"
            }
            eng.answerApproval(prompt, choiceWire)
            return ApprovalRespondResponse(ok = true, choice = choice)
        }
        return client.respondApproval(sessionId, choice, approvalId)
    }
    suspend fun clarificationPending(sessionId: String): ClarificationPendingResponse {
        if (hermesSession != null) {
            // webui-only REST endpoint; on a gateway host read the live WS prompts instead.
            return HermesPromptMapping.clarificationPending(
                getOrCreateHermesConversation(sessionId).state.value.blockingPrompts,
                sessionId,
            )
        }
        return client.clarifyPending(sessionId)
    }
    suspend fun respondClarification(sessionId: String, response: String, clarifyId: String?): ClarificationRespondResponse {
        if (hermesSession != null) {
            val eng = getOrCreateHermesConversation(sessionId)
            val prompt = eng.state.value.blockingPrompts
                .filterIsInstance<HermesBlockingPrompt.Clarify>()
                .firstOrNull { clarifyId == null || it.requestId == clarifyId }
                ?: HermesBlockingPrompt.Clarify(requestId = clarifyId.orEmpty())
            eng.answerClarifySingle(prompt, response)
            return ClarificationRespondResponse(ok = true)
        }
        return client.respondClarification(sessionId, response, clarifyId)
    }
    suspend fun upload(sessionId: String, file: File, mimeType: String?): UploadResponse {
        if (hermesSession != null) {
            val bytes = file.readBytes()
            val resolvedMime = mimeType ?: "application/octet-stream"
            return if (resolvedMime.startsWith("image/", ignoreCase = true)) {
                val uploaded = hermesSession.audioAndMedia.uploadImage(file.name, bytes, resolvedMime)
                UploadResponse(filename = file.name, path = uploaded.path, mime = uploaded.mimeType, size = bytes.size.toLong(), isImage = true)
            } else {
                val eng = getOrCreateHermesConversation(sessionId)
                val runtimeId = eng.state.value.runtimeSessionId ?: sessionId
                val attached = hermesSession.audioAndMedia.attachDocument(runtimeId, file.name, bytes, resolvedMime, eng.state.value.profile)
                UploadResponse(filename = file.name, path = attached.path, mime = resolvedMime, size = bytes.size.toLong(), isImage = false)
            }
        }
        return client.upload(sessionId, file, mimeType)
    }
    suspend fun transcribe(file: File): TranscribeResponse {
        if (hermesSession != null) {
            return hermesSession.audioAndMedia.transcribeAudio(file.readBytes(), "audio/mp4")
        }
        return client.transcribe(file)
    }
    suspend fun transcriptMediaData(sessionId: String, reference: TranscriptMediaReference): ByteArray {
        if (hermesSession != null) {
            return hermesSession.workspace.downloadFile(path = reference.rawReference, sessionId = sessionId).bytes
        }
        return client.transcriptMediaData(reference, sessionId)
    }
    suspend fun attachmentFile(sessionId: String, path: String): FileResponse {
        if (hermesSession != null) {
            val cwd = hermesConversations[sessionId]?.state?.value?.cwd ?: ""
            return hermesSession.workspace.readTextFile(cwd, path)
        }
        return client.file(sessionId, path)
    }
    suspend fun synthesizeSpeech(text: String, voice: String = "en-US-AriaNeural"): ByteArray {
        if (hermesSession != null) {
            return hermesSession.audioAndMedia.speakText(text)
        }
        return client.synthesizeSpeech(text, voice)
    }
    suspend fun models(): List<ModelSummary> {
        if (hermesSession != null) {
            val rpc = HermesRpc(hermesSession.pool.shared(), hermesSession.connection)
            return PanelsRepository.mapHermesModelCatalog(rpc.modelOptions()).flattenedModels
        }
        return client.models().flattenedModels
    }
    suspend fun commands() = if (hermesSession != null) {
        // Gateway hosts expose no slash-command catalog; skill suggestions still apply.
        emptyList()
    } else {
        client.commands().commands.orEmpty()
    }
    suspend fun profilesResponse(): ProfilesResponse {
        if (hermesSession != null) {
            val rpc = HermesRpc(hermesSession.pool.shared(), hermesSession.connection)
            val active = hermesSession.sessions.activeProfile()
            val list = (rpc.profilesList(false)["profiles"] as? JsonArray)?.mapNotNull { elem ->
                val p = elem as? JsonObject ?: return@mapNotNull null
                val name = p["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                ProfileSummary(name = name, displayName = p["display_name"]?.jsonPrimitive?.contentOrNull ?: name, isActive = name == active)
            }.orEmpty()
            return ProfilesResponse(profiles = list, active = active)
        }
        return client.profiles()
    }
    suspend fun profiles(): List<ProfileSummary> = profilesResponse().profiles.orEmpty()
    suspend fun skills(): List<SkillSummary> =
        hermesSession?.skills?.listSkills() ?: client.skills().skills.orEmpty()
    suspend fun personalities(): List<PersonalitySummary> =
        if (hermesSession != null) emptyList() else client.personalities().personalities.orEmpty()
    suspend fun setPersonality(sessionId: String, name: String): PersonalitySetResponse {
        if (hermesSession != null) {
            getOrCreateHermesConversation(sessionId).setPersonality(name)
            return PersonalitySetResponse(ok = true, personality = name)
        }
        return client.setPersonality(sessionId, name)
    }
    suspend fun switchProfile(profile: ProfileSummary): ProfileSwitchResponse {
        val name = requireNotNull(profile.name?.takeIf { it.isNotBlank() }) {
            "The server did not provide a profile name."
        }
        if (hermesSession != null) {
            return ProfileSwitchResponse(active = name)
        }
        val response = client.switchProfile(name)
        require(response.error.isNullOrBlank()) { response.error ?: "Could not switch profile." }
        return response
    }
    suspend fun reasoning(model: ModelSummary?): ReasoningResponse =
        if (hermesSession != null) ReasoningResponse(
            supportsReasoningEffort = true,
            supportedEfforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max"),
        )
        else client.reasoning(model?.id ?: model?.name, model?.provider)
    suspend fun workspaces(): WorkspacesResponse {
        if (hermesSession != null) {
            val roots = hermesSession.sessions.loadProjects().mapNotNull { p ->
                p.name?.let { com.uzairansar.hermex.core.model.WorkspaceRoot(path = it, name = it) }
            }
            return WorkspacesResponse(workspaces = roots)
        }
        return client.workspaces()
    }
    suspend fun workspaceSuggestions(prefix: String): List<String> =
        if (hermesSession != null) emptyList() else client.workspaceSuggestions(prefix).suggestions.orEmpty()
    suspend fun setReasoning(effort: String, model: ModelSummary?) {
        if (hermesSession != null) {
            hermesConversations.values.firstOrNull()?.setReasoningEffort(effort)
            return
        }
        client.setReasoning(effort, model?.id ?: model?.name, model?.provider)
    }

    suspend fun setReasoningDisplay(display: String): ReasoningResponse = client.setReasoningDisplay(display)

    private suspend fun replaceCachedMessages(
        sessionId: String,
        messages: List<ChatMessage>,
        now: Long = System.currentTimeMillis(),
        generation: Long = cacheOwnership.generation(serverUrl),
    ) {
        cacheOwnership.writeIfCurrent(serverUrl, generation) {
            cacheDao.replaceMessages(
                serverUrl,
                sessionId,
                messages.mapIndexed { index, message ->
                    CachedMessageEntity.from(serverUrl, sessionId, message, index, now)
                },
                now,
            )
        }
    }

    private suspend fun loadCachedSessionSnapshot(
        sessionId: String,
        now: Long,
        operationGeneration: Long,
    ): ChatSessionSnapshot? = cacheOwnership.readIfCurrent(serverUrl, operationGeneration) {
        val messages = cacheDao.cachedMessages(serverUrl, sessionId, now, MESSAGE_PAGE_LIMIT)
            .mapNotNull { it.toMessage() }
        val metadata = cacheDao.cachedSessions(serverUrl, now, includeArchived = true)
            .firstOrNull { it.sessionId == sessionId }
            ?.toSummary()
        if (messages.isEmpty() && metadata == null) null else snapshotFromCachedSession(messages, metadata)
    }

    private suspend fun cacheSessionSnapshot(
        requestedSessionId: String,
        session: SessionDetail,
        messages: List<ChatMessage>,
        now: Long,
        generation: Long,
    ) {
        val resolvedSessionId = session.sessionId?.takeIf { it.isNotBlank() } ?: requestedSessionId
        val sessionEntity = CachedSessionEntity.from(serverUrl, session.toSummary(), now)
        cacheOwnership.writeIfCurrent(serverUrl, generation) {
            sessionEntity?.let { cacheDao.upsertSessions(listOf(it)) }
            cacheDao.replaceMessages(
                serverUrl,
                resolvedSessionId,
                messages.mapIndexed { index, message ->
                    CachedMessageEntity.from(serverUrl, resolvedSessionId, message, index, now)
                },
                now,
            )
        }
    }

    private suspend fun replaceCachedMessagesAfterMutation(
        sessionId: String,
        messages: List<ChatMessage>,
    ) {
        val now = System.currentTimeMillis()
        cacheOwnership.invalidateAndClear(serverUrl) {
            cacheDao.replaceMessages(
                serverUrl,
                sessionId,
                messages.mapIndexed { index, message ->
                    CachedMessageEntity.from(serverUrl, sessionId, message, index, now)
                },
                now,
            )
        }
    }

    private fun snapshotFromSession(
        session: SessionDetail?,
        messagesOverride: List<ChatMessage>? = null,
    ): ChatSessionSnapshot {
        val messages = messagesOverride ?: session?.messages.orEmpty()
        val messagesOffset = session?.resolvedMessagesOffset(messages.size) ?: 0
        val activeStreamId = session?.activeStreamId?.trim()?.takeIf { it.isNotBlank() }
        return ChatSessionSnapshot(
            messages = messages,
            messagesOffset = messagesOffset,
            hasOlderMessages = session?.hasOlderMessages(messages.size) ?: false,
            compressionReferenceCard = CompressionAnchorResolver.resolve(
                messages = messages,
                messagesOffset = messagesOffset,
                metadata = session?.compressionAnchorMetadata(),
            ),
            completedToolCallGroups = ToolCallGroupResolver.groups(
                messages = messages,
                messagesOffset = messagesOffset,
                persistedToolCalls = session?.toolCalls,
            ),
            contextWindowSnapshot = session?.contextWindowSnapshot(),
            title = session?.title,
            workspace = session?.workspace,
            model = session?.model,
            modelProvider = session?.modelProvider,
            profile = session?.profile,
            activeStreamId = activeStreamId,
            isStreaming = session?.isStreaming == true || activeStreamId != null,
        )
    }

    private fun snapshotFromCachedSession(
        messages: List<ChatMessage>,
        session: SessionSummary?,
    ): ChatSessionSnapshot = ChatSessionSnapshot(
        messages = messages,
        title = session?.title,
        workspace = session?.workspace,
        model = session?.model,
        modelProvider = session?.modelProvider,
        profile = session?.profile,
        activeStreamId = session?.activeStreamId,
        isStreaming = session?.isStreaming == true || !session?.activeStreamId.isNullOrBlank(),
    )
}

internal fun List<ChatMessage>.withLatestAssistantResponseSpeed(tokensPerSecond: Double?): List<ChatMessage> {
    val speed = tokensPerSecond?.takeIf { it.isFinite() && it > 0.0 } ?: return this
    val assistantIndex = indexOfLast { message ->
        message.role == "assistant" && message.displayText.isNotBlank()
    }
    if (assistantIndex < 0) return this
    return mapIndexed { index, message ->
        if (index == assistantIndex) message.copy(turnTokensPerSecond = speed) else message
    }
}

private fun Throwable.isChatCacheFallbackEligible(): Boolean = when (this) {
    is ApiError.Network -> true
    is ApiError.Http -> statusCode in setOf(408, 502, 503, 504)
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
    tokensPerSecond = tokensPerSecond,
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
