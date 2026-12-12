package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.model.TranscribeResponse
import com.uzairansar.hermex.core.model.UpdateTargetInfo
import com.uzairansar.hermex.core.model.UpdatesApplyResponse
import com.uzairansar.hermex.core.model.UpdatesCheckResponse
import com.uzairansar.hermex.core.network.HermesJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.UUID

/**
 * Direct Hermes server-update lifecycle including Hermes 1.0 blocking-work inspection,
 * Cancel Update, Force/Escalate Update, receipt lookup, and health restart watch.
 */
class HermesUpdateClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun check(force: Boolean = false): UpdatesCheckResponse {
        val query = if (force) mapOf("force" to "true") else emptyMap()
        val obj = conn.getJson("/api/hermes/update/check", query).jsonObject
        val updateAvailable = obj["update_available"]?.jsonPrimitive?.booleanOrNull == true
        val behind = obj["behind"]?.jsonPrimitive?.intOrNull ?: if (updateAvailable) 1 else 0
        return UpdatesCheckResponse(
            agent = UpdateTargetInfo(
                name = "Hermes",
                behind = behind,
                currentSha = obj["current_version"]?.jsonPrimitive?.contentOrNull,
                latestSha = obj["latest_version"]?.jsonPrimitive?.contentOrNull,
                error = if (!updateAvailable) null else obj["message"]?.jsonPrimitive?.contentOrNull,
            ),
            checkedAt = System.currentTimeMillis() / 1000.0,
        )
    }

    suspend fun startUpdate(escalate: Boolean = false, actionId: String? = null): UpdatesApplyResponse {
        val body = if (escalate) {
            buildJsonObject {
                put("escalate", true)
                if (!actionId.isNullOrBlank()) put("action_id", actionId)
            }
        } else {
            null
        }
        val obj = conn.postJson(
            "/api/hermes/update",
            body,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        return UpdatesApplyResponse(
            ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true,
            message = obj["message"]?.jsonPrimitive?.contentOrNull
                ?: obj["error"]?.jsonPrimitive?.contentOrNull,
            target = "agent",
        )
    }

    suspend fun pollStatus(lines: Int = 40): HermesUpdateStatusResponse {
        val obj = conn.getJson("/api/actions/hermes-update/status", mapOf("lines" to lines.toString())).jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    suspend fun cancelUpdate(actionId: String? = null): Boolean {
        val body = buildJsonObject {
            if (!actionId.isNullOrBlank()) put("action_id", actionId)
        }
        val obj = conn.postJson("/api/hermes/update/cancel", body).jsonObject
        return obj["ok"]?.jsonPrimitive?.booleanOrNull != false
    }

    suspend fun receipt(): JsonObject? = runCatching {
        conn.getJson("/api/hermes/update/receipt").jsonObject
    }.getOrNull()

    suspend fun healthVersion(): String? = runCatching {
        conn.getPublicJson("/api/health").jsonObject["version"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
}

/**
 * Direct Hermes per-profile `.env` / API keys manager (`GET/PUT/DELETE /api/env`).
 */
class HermesEnvironmentClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun listEnv(profile: String? = null): List<HermesEnvEntry> {
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        val obj = conn.getJson("/api/env", query).jsonObject
        return obj.entries.mapNotNull { (key, value) ->
            val entryObj = value as? JsonObject ?: return@mapNotNull null
            if (entryObj["channel_managed"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
            HermesEnvEntry(
                key = key,
                category = entryObj["category"]?.jsonPrimitive?.contentOrNull ?: "custom",
                providerLabel = entryObj["provider_label"]?.jsonPrimitive?.contentOrNull,
                description = entryObj["description"]?.jsonPrimitive?.contentOrNull,
                isSet = entryObj["is_set"]?.jsonPrimitive?.booleanOrNull == true,
                redactedValue = entryObj["redacted_value"]?.jsonPrimitive?.contentOrNull,
                advanced = entryObj["advanced"]?.jsonPrimitive?.booleanOrNull == true,
                channelManaged = false,
            )
        }.sortedWith(compareBy({ it.category }, { it.key }))
    }

    suspend fun setEnv(key: String, value: String, profile: String? = null) {
        conn.putJson(
            "/api/env",
            buildJsonObject {
                put("key", key.trim())
                put("value", value)
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        )
    }

    suspend fun deleteEnv(key: String, profile: String? = null) {
        conn.deleteJson(
            "/api/env",
            buildJsonObject {
                put("key", key.trim())
                if (!profile.isNullOrBlank()) put("profile", profile)
            },
        )
    }
}

/**
 * Direct Hermes plugin management & marketplace client.
 */
class HermesPluginsClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun listInstalled(profile: String? = null): List<HermesPluginSummary> {
        val rpc = HermesRpc(pool.shared(), conn)
        val obj = rpc.pluginsManage(action = "list", profile = profile)
        return (obj["plugins"] as? JsonArray)?.mapNotNull { elem ->
            runCatching { HermesJson.decodeFromJsonElement<HermesPluginSummary>(elem) }.getOrNull()
        }.orEmpty()
    }

    suspend fun setEnabled(name: String, enabled: Boolean, profile: String? = null): JsonObject {
        val rpc = HermesRpc(pool.shared(), conn)
        return rpc.pluginsManage(
            action = if (enabled) "enable" else "disable",
            profile = profile,
            name = name,
        )
    }

    suspend fun install(identifier: String, ref: String? = null, enable: Boolean = true, force: Boolean = true): JsonObject =
        conn.postJson(
            "/api/dashboard/agent-plugins/install",
            buildJsonObject {
                put("identifier", identifier)
                if (!ref.isNullOrBlank()) put("ref", ref)
                put("enable", enable)
                put("force", force)
            },
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject

    suspend fun remove(name: String, profile: String? = null): JsonObject =
        runCatching {
            conn.deleteJson("/api/dashboard/agent-plugins/$name", deadline = HermesConnection.Deadline.PROVISIONING).jsonObject
        }.getOrElse {
            HermesRpc(pool.shared(), conn).pluginsManage(action = "remove", profile = profile, name = name)
        }

    suspend fun discoverCatalog(profile: String? = null): List<HermesPluginSummary> {
        val rpc = HermesRpc(pool.shared(), conn)
        val obj = runCatching { rpc.pluginsManage(action = "discover", profile = profile) }.getOrNull() ?: return emptyList()
        return (obj["plugins"] as? JsonArray ?: obj["items"] as? JsonArray)?.mapNotNull { elem ->
            runCatching { HermesJson.decodeFromJsonElement<HermesPluginSummary>(elem) }.getOrNull()
        }.orEmpty()
    }
}

/**
 * Direct Hermes Connected Apps (Nous Portal OAuth integrations) client.
 */
class HermesConnectedAppsClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun listApps(profile: String? = null): List<HermesConnectedApp> {
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        val obj = conn.getJson("/api/connected-apps", query).jsonObject
        val arr = (obj["apps"] as? JsonArray) ?: (obj["items"] as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { elem ->
            runCatching { HermesJson.decodeFromJsonElement<HermesConnectedApp>(elem) }.getOrNull()
        }
    }

    suspend fun beginConnect(slug: String, profile: String? = null): String? {
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        val obj = conn.postJson(
            "/api/connected-apps/$slug/connect",
            buildJsonObject {},
            queryParameters = query,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        return obj["connect_url"]?.jsonPrimitive?.contentOrNull ?: obj["url"]?.jsonPrimitive?.contentOrNull
    }

    suspend fun disconnect(slug: String, profile: String? = null) {
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        conn.deleteJson("/api/connected-apps/$slug", queryParameters = query)
    }
}

/**
 * Gateway multi-profile migration ("Serve Every Profile") client.
 */
class HermesMultiplexClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun migrationPlan(): HermesMigratePlan {
        val obj = conn.getJson("/api/gateway/migrate/plan").jsonObject
        return HermesJson.decodeFromJsonElement(obj)
    }

    suspend fun runMigration(): Boolean {
        val obj = conn.postJson(
            "/api/gateway/migrate",
            body = null,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        return obj["ok"]?.jsonPrimitive?.booleanOrNull == true
    }
}

/**
 * Direct Hermes image upload, document attach, artifact download, STT dictation, and TTS playback.
 */
class HermesAudioAndMediaClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    data class UploadedImage(
        val path: String,
        val mimeType: String,
    )

    data class AttachedDocument(
        val path: String,
        val refText: String,
    )

    suspend fun uploadImage(
        filename: String,
        bytes: ByteArray,
        mimeType: String,
        profile: String? = null,
    ): UploadedImage {
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val dataUrl = "data:$mimeType;base64,$b64"
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        val obj = conn.postJson(
            "/api/chat/image-upload",
            buildJsonObject {
                put("filename", filename)
                put("data_url", dataUrl)
            },
            queryParameters = query,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        val path = obj["path"]?.jsonPrimitive?.contentOrNull
            ?: throw HermesFailure.Transport("Host did not return uploaded image path.")
        val resolvedMime = obj["mime_type"]?.jsonPrimitive?.contentOrNull ?: mimeType
        return UploadedImage(path = path, mimeType = resolvedMime)
    }

    suspend fun attachDocument(
        runtimeSessionId: String,
        filename: String,
        bytes: ByteArray,
        mimeType: String,
        profile: String? = null,
    ): AttachedDocument {
        val gw = pool.forProfile(profile)
        val rpc = HermesRpc(gw, conn)
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val dataUrl = "data:$mimeType;base64,$b64"
        val uniqueName = "${UUID.randomUUID()}-$filename"
        val obj = rpc.fileAttach(runtimeSessionId, uniqueName, dataUrl)
        val path = obj["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val refText = obj["ref_text"]?.jsonPrimitive?.contentOrNull ?: "@file:$path"
        return AttachedDocument(path = path, refText = refText)
    }

    suspend fun transcribeAudio(
        bytes: ByteArray,
        mimeType: String,
        profile: String? = null,
    ): TranscribeResponse {
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val dataUrl = "data:$mimeType;base64,$b64"
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        val obj = conn.postJson(
            "/api/audio/transcribe",
            buildJsonObject {
                put("data_url", dataUrl)
                put("mime_type", mimeType)
            },
            queryParameters = query,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        val transcriptText = obj["text"]?.jsonPrimitive?.contentOrNull
            ?: obj["transcript"]?.jsonPrimitive?.contentOrNull
        return TranscribeResponse(
            ok = !transcriptText.isNullOrBlank(),
            transcript = transcriptText,
            error = obj["error"]?.jsonPrimitive?.contentOrNull,
        )
    }

    suspend fun speakText(
        text: String,
        profile: String? = null,
    ): ByteArray {
        val query = if (!profile.isNullOrBlank()) mapOf("profile" to profile) else emptyMap()
        val obj = conn.postJson(
            "/api/audio/speak",
            buildJsonObject { put("text", text) },
            queryParameters = query,
            deadline = HermesConnection.Deadline.PROVISIONING,
        ).jsonObject
        val dataUrl = obj["data_url"]?.jsonPrimitive?.contentOrNull
            ?: throw HermesFailure.Transport("Host did not return TTS audio.")
        val base64Part = dataUrl.substringAfter("base64,", missingDelimiterValue = "")
        if (base64Part.isEmpty()) throw HermesFailure.Transport("Invalid TTS audio payload.")
        return Base64.getDecoder().decode(base64Part)
    }
}
