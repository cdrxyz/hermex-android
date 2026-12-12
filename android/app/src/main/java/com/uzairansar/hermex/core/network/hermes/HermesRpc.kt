package com.uzairansar.hermex.core.network.hermes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Typed JSON-RPC 2.0 adapter handling both Canonical Session Protocol (`session_authority == true`)
 * and Legacy Dashboard Protocol transparently. Mirrors iOS `HermesCall.swift` & `HermesCanonicalProtocol.swift`.
 */
class HermesRpc(
    private val gateway: HermesGatewayClient,
    private val connection: HermesConnection,
) {
    private val isCanonical: Boolean get() = gateway.speaksCanonicalProtocol

    // --- Profiles ---

    suspend fun profilesList(includeSessions: Boolean = false): JsonObject =
        gateway.call(
            "profiles.list",
            buildJsonObject { put("include_sessions", includeSessions) },
        ).jsonObject

    suspend fun profilesDescribe(name: String): JsonObject =
        gateway.call("profiles.describe", buildJsonObject { put("name", name) }).jsonObject

    suspend fun profilesCreate(params: JsonObject): JsonObject =
        gateway.call("profiles.create", params, timeoutMillis = 60_000L).jsonObject

    suspend fun profilesConfigure(params: JsonObject): JsonObject =
        gateway.call("profiles.configure", params, timeoutMillis = 60_000L).jsonObject

    suspend fun profilesGetAsset(name: String, asset: String = "avatar"): JsonObject =
        gateway.call(
            "profiles.get_asset",
            buildJsonObject {
                put("name", name)
                put("asset", asset)
            },
        ).jsonObject

    suspend fun profilesSetAsset(
        name: String,
        asset: String = "avatar",
        dataUrl: String? = null,
        clear: Boolean = false,
    ): JsonObject = gateway.call(
        "profiles.set_asset",
        buildJsonObject {
            put("name", name)
            put("asset", asset)
            if (clear) {
                put("clear", true)
            } else if (dataUrl != null) {
                put("data", dataUrl)
            }
        },
        timeoutMillis = 60_000L,
    ).jsonObject

    // --- Sessions ---

    suspend fun sessionList(
        profile: String? = null,
        title: String? = null,
        includeHidden: Boolean = false,
    ): JsonObject = gateway.call(
        "session.list",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            if (!title.isNullOrBlank()) put("title", title)
            if (includeHidden) put("include_hidden", true)
        },
    ).jsonObject

    suspend fun sessionMostRecent(profile: String? = null): JsonObject =
        gateway.call(
            "session.most_recent",
            buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun sessionActiveList(profile: String? = null): JsonObject =
        gateway.call(
            "session.active_list",
            buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun sessionCreate(
        profile: String? = null,
        cwd: String? = null,
        model: String? = null,
        provider: String? = null,
        title: String? = null,
        hidden: Boolean = false,
        followProfileConfig: Boolean = false,
        closeOnDisconnect: Boolean = false,
    ): JsonObject = gateway.call(
        "session.create",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("source", "gui")
            if (!cwd.isNullOrBlank()) put("cwd", cwd)
            if (!model.isNullOrBlank()) put("model", model)
            if (!provider.isNullOrBlank()) put("provider", provider)
            if (!title.isNullOrBlank()) put("title", title)
            if (hidden) put("hidden", true)
            if (followProfileConfig) put("follow_profile_config", true)
            if (closeOnDisconnect && !isCanonical) put("close_on_disconnect", true)
        },
    ).jsonObject

    suspend fun sessionResume(
        sessionId: String,
        profile: String? = null,
        omitMessages: Boolean = true,
    ): JsonObject = gateway.call(
        "session.resume",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("session_id", sessionId)
            put("source", "gui")
            put("omit_messages", omitMessages)
            if (!isCanonical) {
                put("close_on_disconnect", false)
            }
        },
    ).jsonObject

    suspend fun sessionEventsSince(
        sessionId: String,
        lastSeen: Long,
        profile: String? = null,
        replayEpoch: String? = null,
    ): JsonObject = gateway.call(
        "session.events.since",
        buildJsonObject {
            put("session_id", sessionId)
            put("last_seen", lastSeen)
            if (isCanonical) {
                if (!profile.isNullOrBlank()) put("profile", profile)
                if (!replayEpoch.isNullOrBlank()) put("replay_epoch", replayEpoch)
            }
        },
    ).jsonObject

    suspend fun sessionClose(sessionId: String): JsonObject =
        gateway.call("session.close", buildJsonObject { put("session_id", sessionId) }).jsonObject

    suspend fun sessionDelete(sessionId: String, profile: String? = null): JsonObject =
        gateway.call(
            "session.delete",
            buildJsonObject {
                put("session_id", sessionId)
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun sessionTitle(sessionId: String, title: String): JsonObject =
        gateway.call(
            "session.title",
            buildJsonObject {
                put("session_id", sessionId)
                put("title", title)
            },
        ).jsonObject

    suspend fun sessionBranch(
        sessionId: String,
        name: String? = null,
        count: Int? = null,
    ): JsonObject = gateway.call(
        "session.branch",
        buildJsonObject {
            put("session_id", sessionId)
            if (!name.isNullOrBlank()) put("name", name)
            if (count != null) put("count", count)
        },
    ).jsonObject

    suspend fun sessionUndo(sessionId: String): JsonObject =
        gateway.call("session.undo", buildJsonObject { put("session_id", sessionId) }).jsonObject

    suspend fun sessionCompress(
        sessionId: String,
        profile: String? = null,
        focusTopic: String? = null,
    ): JsonObject = gateway.call(
        "session.compress",
        buildJsonObject {
            put("session_id", sessionId)
            if (!profile.isNullOrBlank()) put("profile", profile)
            if (!focusTopic.isNullOrBlank()) put("focus_topic", focusTopic)
        },
        timeoutMillis = 660_000L,
    ).jsonObject

    suspend fun sessionWorkspaceMove(
        sessionKey: String,
        cwd: String,
        profile: String? = null,
    ): JsonObject = gateway.call(
        "session.workspace.move",
        buildJsonObject {
            put("session_key", sessionKey)
            put("cwd", cwd)
            if (!profile.isNullOrBlank()) put("profile", profile)
        },
    ).jsonObject

    suspend fun sessionMutate(
        sessionId: String,
        profile: String?,
        operation: String,
        payload: JsonObject,
        expectedRevision: Long,
        expectedGeneration: Long? = null,
        requestId: String = UUID.randomUUID().toString(),
        timeoutMillis: Long = HermesGatewayClient.DEFAULT_RPC_TIMEOUT_MS,
    ): JsonObject = gateway.call(
        "session.mutate",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("session_id", sessionId)
            put("request_id", requestId)
            put("expected_revision", expectedRevision)
            if (expectedGeneration != null && operation != "rename") {
                put("expected_generation", expectedGeneration)
            }
            put("operation", operation)
            put("payload", payload)
        },
        timeoutMillis = timeoutMillis,
    ).jsonObject

    suspend fun sessionContextBreakdown(
        sessionId: String,
        profile: String? = null,
    ): JsonObject = gateway.call(
        "session.context_breakdown",
        buildJsonObject {
            put("session_id", sessionId)
            if (!profile.isNullOrBlank()) put("profile", profile)
        },
    ).jsonObject

    // --- Prompts & Queue Management ---

    suspend fun promptSubmit(
        sessionId: String,
        text: String,
        profile: String? = null,
        queued: Boolean = true,
        attachments: List<Pair<String, String>> = emptyList(),
        titlePreview: String? = null,
        submissionId: String = UUID.randomUUID().toString(),
        truncateBeforeRowId: Long? = null,
        confirmDeepTruncate: Boolean = false,
    ): JsonObject = gateway.call(
        "prompt.submit",
        buildJsonObject {
            put("session_id", sessionId)
            put("text", text)
            put("queued", queued)
            if (attachments.isNotEmpty()) {
                put("attachments", buildJsonArray {
                    attachments.take(10).forEach { (path, mime) ->
                        add(buildJsonObject {
                            put("path", path)
                            put("mime", mime)
                        })
                    }
                })
            }
            val serverVersion = connection.topology?.version
            if (!titlePreview.isNullOrBlank() && HermesCompatibility.supportsTitlePreview(serverVersion)) {
                put("title_preview", titlePreview.take(1000))
            }
            if (isCanonical) {
                put("submission_id", submissionId)
                if (!profile.isNullOrBlank()) put("profile", profile)
            }
            if (truncateBeforeRowId != null && !isCanonical) {
                put("truncate_before_row_id", truncateBeforeRowId)
                put("confirm_truncate", true)
                put("confirm_empty_truncate", true)
                if (confirmDeepTruncate) put("confirm_deep_truncate", true)
            }
        },
    ).jsonObject

    suspend fun sessionSteer(
        sessionId: String,
        text: String,
        profile: String? = null,
        executionGeneration: Long? = null,
    ): JsonObject = gateway.call(
        "session.steer",
        buildJsonObject {
            put("session_id", sessionId)
            put("text", text)
            if (isCanonical) {
                if (!profile.isNullOrBlank()) put("profile", profile)
                if (executionGeneration != null) put("execution_generation", executionGeneration)
            }
        },
    ).jsonObject

    suspend fun sessionRedirect(
        sessionId: String,
        text: String,
        profile: String? = null,
        executionGeneration: Long? = null,
    ): JsonObject = gateway.call(
        "session.redirect",
        buildJsonObject {
            put("session_id", sessionId)
            put("text", text)
            if (isCanonical) {
                if (!profile.isNullOrBlank()) put("profile", profile)
                if (executionGeneration != null) put("execution_generation", executionGeneration)
            }
        },
    ).jsonObject

    suspend fun sessionInterrupt(
        sessionId: String,
        holdQueue: Boolean = true,
        profile: String? = null,
        executionGeneration: Long? = null,
    ): JsonObject = gateway.call(
        "session.interrupt",
        buildJsonObject {
            put("session_id", sessionId)
            if (holdQueue) put("hold_queue", true)
            if (isCanonical) {
                if (!profile.isNullOrBlank()) put("profile", profile)
                if (executionGeneration != null) put("execution_generation", executionGeneration)
            }
        },
    ).jsonObject

    suspend fun promptReplaceQueued(
        sessionId: String,
        profile: String?,
        admissionId: String,
        text: String,
        submissionId: String = UUID.randomUUID().toString(),
    ): JsonObject = gateway.call(
        "prompt.replace_queued",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("session_id", sessionId)
            put("admission_id", admissionId)
            put("submission_id", submissionId)
            put("text", text)
        },
    ).jsonObject

    suspend fun promptSteerQueued(
        sessionId: String,
        profile: String?,
        admissionId: String,
    ): JsonObject = gateway.call(
        "prompt.steer_queued",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("session_id", sessionId)
            put("admission_id", admissionId)
        },
    ).jsonObject

    suspend fun promptCancel(
        sessionId: String,
        profile: String?,
        admissionId: String,
    ): JsonObject = gateway.call(
        "prompt.cancel",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("session_id", sessionId)
            put("admission_id", admissionId)
        },
    ).jsonObject

    suspend fun promptResumeQueue(
        sessionId: String,
        profile: String?,
    ): JsonObject = gateway.call(
        "prompt.resume_queue",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("session_id", sessionId)
        },
    ).jsonObject

    suspend fun promptResolveUnknown(
        sessionId: String,
        admissionId: String,
        profile: String?,
        executionGeneration: Long? = null,
    ): JsonObject = gateway.call(
        "prompt.resolve_unknown",
        buildJsonObject {
            put("session_id", sessionId)
            put("admission_id", admissionId)
            if (!profile.isNullOrBlank()) put("profile", profile)
            if (executionGeneration != null) put("execution_generation", executionGeneration)
        },
    ).jsonObject

    suspend fun promptBtw(sessionId: String, text: String): JsonObject =
        gateway.call(
            "prompt.btw",
            buildJsonObject {
                put("session_id", sessionId)
                put("text", text)
            },
            timeoutMillis = 420_000L,
        ).jsonObject

    suspend fun promptBackground(sessionId: String, text: String): JsonObject =
        gateway.call(
            "prompt.background",
            buildJsonObject {
                put("session_id", sessionId)
                put("text", text)
            },
        ).jsonObject

    // --- Approvals, Clarifications, Credentials, Connections ---

    suspend fun approvalRespond(
        sessionId: String,
        requestId: String,
        choice: String,
        profile: String? = null,
        executionGeneration: Long? = null,
    ): JsonObject = gateway.call(
        "approval.respond",
        buildJsonObject {
            put("session_id", sessionId)
            if (isCanonical) {
                put("prompt_id", requestId)
                if (!profile.isNullOrBlank()) put("profile", profile)
                if (executionGeneration != null) put("execution_generation", executionGeneration)
            } else {
                put("request_id", requestId)
            }
            put("choice", choice)
        },
    ).jsonObject

    suspend fun clarifyRespond(
        sessionId: String,
        requestId: String,
        answer: String,
        profile: String? = null,
        executionGeneration: Long? = null,
    ): JsonObject = if (isCanonical) {
        gateway.call(
            "clarify.respond",
            buildJsonObject {
                put("session_id", sessionId)
                put("prompt_id", requestId)
                put("answer", answer)
                if (!profile.isNullOrBlank()) put("profile", profile)
                if (executionGeneration != null) put("execution_generation", executionGeneration)
            },
        ).jsonObject
    } else {
        requestAnswer(requestId, buildJsonObject { put("answer", answer) })
    }

    suspend fun clarifyLock(
        requestId: String,
        questionId: String,
        answer: String,
    ): JsonObject = gateway.call(
        "clarify.lock",
        buildJsonObject {
            put("request_id", requestId)
            put("question_id", questionId)
            put("answer", answer)
        },
    ).jsonObject

    suspend fun requestAnswer(
        requestId: String,
        result: JsonObject,
    ): JsonObject = if (isCanonical) {
        gateway.sendServerRequestReply(requestId, result)
        buildJsonObject { put("status", "ok") }
    } else {
        gateway.call(
            "request.answer",
            buildJsonObject {
                put("id", requestId)
                put("result", result)
            },
        ).jsonObject
    }

    suspend fun connectionRespond(
        opId: String,
        sessionId: String,
        result: JsonObject,
    ): JsonObject = gateway.call(
        "connection.respond",
        buildJsonObject {
            put("op_id", opId)
            if (HermesCompatibility.supportsOwnerObject(connection.topology?.version)) {
                put("owner", buildJsonObject {
                    put("type", "session")
                    put("session_id", sessionId)
                })
            } else {
                put("session_id", sessionId)
            }
            put("result", result)
        },
    ).jsonObject

    suspend fun llmOneshot(
        instructions: String? = null,
        input: String? = null,
        template: String? = null,
        variables: JsonObject? = null,
        profile: String? = null,
        sessionId: String? = null,
        maxTokens: Int? = null,
        temperature: Double? = null,
        timeoutMillis: Long = 20_000L,
    ): String? {
        val reply = gateway.call(
            "llm.oneshot",
            buildJsonObject {
                if (instructions != null) put("instructions", instructions)
                if (input != null) put("input", input)
                if (template != null) put("template", template)
                if (variables != null) put("variables", variables)
                if (!profile.isNullOrBlank()) put("profile", profile)
                if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
                if (maxTokens != null) put("max_tokens", maxTokens)
                if (temperature != null) put("temperature", temperature)
            },
            timeoutMillis = timeoutMillis,
        ).jsonObject
        return reply["text"]?.jsonPrimitive?.contentOrNull
    }

    // --- Model, Config, Commands, Paths, Attachments ---

    suspend fun modelOptions(
        sessionId: String? = null,
        profile: String? = null,
        refresh: Boolean = false,
        includeUnconfigured: Boolean? = null,
    ): JsonObject = gateway.call(
        "model.options",
        buildJsonObject {
            if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
            if (!profile.isNullOrBlank()) put("profile", profile)
            if (refresh) put("refresh", true)
            if (includeUnconfigured != null) put("include_unconfigured", includeUnconfigured)
        },
    ).jsonObject

    suspend fun configSet(
        key: String,
        value: String,
        sessionId: String? = null,
        profile: String? = null,
        scope: String? = null,
        confirmExpensiveModel: Boolean = false,
    ): JsonObject = gateway.call(
        "config.set",
        buildJsonObject {
            put("key", key)
            put("value", value)
            if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
            if (!profile.isNullOrBlank()) put("profile", profile)
            val omitScopeOnCanonical = isCanonical && (key == "yolo" || key == "fast")
            if (!scope.isNullOrBlank() && !omitScopeOnCanonical) {
                put("scope", scope)
            }
            if (confirmExpensiveModel) put("confirm_expensive_model", true)
        },
    ).jsonObject

    suspend fun commandsCatalog(sessionId: String): JsonObject =
        gateway.call("commands.catalog", buildJsonObject { put("session_id", sessionId) }).jsonObject

    suspend fun completeSlash(text: String, sessionId: String): JsonObject =
        gateway.call(
            "complete.slash",
            buildJsonObject {
                put("text", text)
                put("session_id", sessionId)
            },
        ).jsonObject

    suspend fun completePath(
        word: String,
        sessionId: String? = null,
        cwd: String? = null,
        profile: String? = null,
    ): JsonObject = gateway.call(
        "complete.path",
        buildJsonObject {
            put("word", word)
            if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
            if (!cwd.isNullOrBlank()) put("cwd", cwd)
            if (!profile.isNullOrBlank()) put("profile", profile)
        },
    ).jsonObject

    suspend fun commandDispatch(name: String, arg: String, sessionId: String): JsonObject =
        gateway.call(
            "command.dispatch",
            buildJsonObject {
                put("name", name)
                put("arg", arg)
                put("session_id", sessionId)
            },
        ).jsonObject

    suspend fun slashExec(sessionId: String, command: String): JsonObject =
        gateway.call(
            "slash.exec",
            buildJsonObject {
                put("session_id", sessionId)
                put("command", command)
            },
            timeoutMillis = 60_000L,
        ).jsonObject

    suspend fun fileAttach(sessionId: String, name: String, dataUrl: String): JsonObject =
        gateway.call(
            "file.attach",
            buildJsonObject {
                put("session_id", sessionId)
                put("name", name)
                put("data_url", dataUrl)
            },
            timeoutMillis = 60_000L,
        ).jsonObject

    // --- Control, Subagents, Rollback, Projects, Insights, Plugins ---

    suspend fun sessionControlRead(sessionId: String, profile: String? = null): JsonObject =
        gateway.call(
            "session.control.read",
            buildJsonObject {
                put("session_id", sessionId)
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun sessionControl(sessionId: String, action: String, profile: String? = null): JsonObject =
        gateway.call(
            "session.control",
            buildJsonObject {
                put("session_id", sessionId)
                put("action", action)
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun subagentList(sessionId: String): JsonObject =
        gateway.call("subagent.list", buildJsonObject { put("session_id", sessionId) }).jsonObject

    suspend fun subagentRoster(profile: String? = null): JsonObject =
        gateway.call(
            "subagent.roster",
            buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun subagentTail(sessionId: String, subagentId: String): JsonObject =
        gateway.call(
            "subagent.tail",
            buildJsonObject {
                put("session_id", sessionId)
                put("subagent_id", subagentId)
            },
        ).jsonObject

    suspend fun subagentInterrupt(sessionId: String, subagentId: String): JsonObject =
        gateway.call(
            "subagent.interrupt",
            buildJsonObject {
                put("session_id", sessionId)
                put("subagent_id", subagentId)
            },
        ).jsonObject

    suspend fun subagentSteer(sessionId: String, subagentId: String, text: String): JsonObject =
        gateway.call(
            "subagent.steer",
            buildJsonObject {
                put("session_id", sessionId)
                put("subagent_id", subagentId)
                put("text", text)
            },
        ).jsonObject

    suspend fun rollbackList(sessionId: String): JsonObject =
        gateway.call("rollback.list", buildJsonObject { put("session_id", sessionId) }).jsonObject

    suspend fun rollbackDiff(sessionId: String, hash: String): JsonObject =
        gateway.call(
            "rollback.diff",
            buildJsonObject {
                put("session_id", sessionId)
                put("hash", hash)
            },
        ).jsonObject

    suspend fun rollbackRestore(sessionId: String, hash: String, filePath: String? = null): JsonObject =
        gateway.call(
            "rollback.restore",
            buildJsonObject {
                put("session_id", sessionId)
                put("hash", hash)
                if (!filePath.isNullOrBlank()) put("file_path", filePath)
            },
        ).jsonObject

    suspend fun projectsTree(profile: String? = null): JsonObject =
        gateway.call(
            "projects.tree",
            buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun projectsCreate(
        name: String,
        folder: String,
        profile: String? = null,
        color: String? = null,
    ): JsonObject = gateway.call(
        "projects.create",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("name", name)
            put("folders", buildJsonArray { add(JsonPrimitive(folder)) })
            put("primary_path", folder)
            if (!color.isNullOrBlank()) put("color", color)
        },
    ).jsonObject

    suspend fun projectsUpdate(
        id: String,
        name: String,
        profile: String? = null,
        color: String? = null,
    ): JsonObject = gateway.call(
        "projects.update",
        buildJsonObject {
            if (!profile.isNullOrBlank()) put("profile", profile)
            put("id", id)
            put("name", name)
            if (!color.isNullOrBlank()) put("color", color)
        },
    ).jsonObject

    suspend fun projectsDelete(id: String, profile: String? = null): JsonObject =
        gateway.call(
            "projects.delete",
            buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
                put("id", id)
            },
        ).jsonObject

    suspend fun insightsGet(days: Int, profile: String? = null): JsonObject =
        gateway.call(
            "insights.get",
            buildJsonObject {
                put("days", days)
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        ).jsonObject

    suspend fun pluginsManage(
        action: String,
        profile: String? = null,
        name: String? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject = gateway.call(
        "plugins.manage",
        buildJsonObject {
            put("action", action)
            if (!profile.isNullOrBlank()) put("profile", profile)
            if (!name.isNullOrBlank()) put("name", name)
            extra.forEach { (k, v) -> put(k, v) }
        },
        timeoutMillis = 120_000L,
    ).jsonObject
}
