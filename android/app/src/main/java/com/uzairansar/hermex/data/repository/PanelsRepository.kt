package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.model.*
import com.uzairansar.hermex.core.network.HermesApiClient
import com.uzairansar.hermex.core.network.hermes.HermesRpc
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class PanelsRepository(
    private val client: HermesApiClient,
    private val hermesSession: HermesServerSession? = null,
) {
    suspend fun crons(): List<CronJob> {
        hermesSession?.let { return it.cron.listJobs() }
        val response = client.crons()
        return response.crons ?: response.jobs.orEmpty()
    }

    suspend fun createCron(request: CronCreateRequest): CronMutationResponse =
        hermesSession?.cron?.createJob(request) ?: client.createCron(request)

    suspend fun updateCron(request: CronUpdateRequest): CronMutationResponse =
        hermesSession?.cron?.updateJob(request) ?: client.updateCron(request)

    suspend fun runCron(jobId: String): CronMutationResponse =
        hermesSession?.cron?.triggerJob(jobId) ?: client.runCron(jobId)

    suspend fun cancelCron(jobId: String, profile: String? = null): CronMutationResponse =
        hermesSession?.cron?.cancelRunningJob(jobId, profile)
            ?: CronMutationResponse(ok = false, error = "Stopping running tasks requires a Direct Hermes host.")

    suspend fun pauseCron(jobId: String, reason: String? = null): CronMutationResponse =
        hermesSession?.cron?.pauseJob(jobId) ?: client.pauseCron(jobId, reason)

    suspend fun resumeCron(jobId: String): CronMutationResponse =
        hermesSession?.cron?.resumeJob(jobId) ?: client.resumeCron(jobId)

    suspend fun deleteCron(jobId: String): CronMutationResponse =
        hermesSession?.cron?.deleteJob(jobId) ?: client.deleteCron(jobId)

    suspend fun cronStatus(): CronStatusResponse =
        hermesSession?.cron?.status() ?: client.cronStatus()

    suspend fun cronOutput(jobId: String): CronOutputResponse =
        hermesSession?.cron?.latestOutput(jobId) ?: client.cronOutput(jobId)

    suspend fun cronHistory(jobId: String, offset: Int? = null, limit: Int? = 50): CronHistoryResponse =
        hermesSession?.cron?.runHistory(jobId, limit = limit ?: 50) ?: client.cronHistory(jobId, offset, limit)

    suspend fun cronDeliveryOptions(): CronDeliveryOptionsResponse =
        hermesSession?.cron?.deliveryTargets() ?: client.cronDeliveryOptions()

    suspend fun insights(days: Int = 30): InsightsResponse =
        hermesSession?.insights?.loadInsights(days) ?: client.insights(days)

    suspend fun sessions(): List<SessionSummary> =
        hermesSession?.sessions?.listSessions(includeArchived = true)?.sessions
            ?: client.sessions(includeArchived = true).sessions.orEmpty()

    suspend fun skills(): List<SkillSummary> =
        hermesSession?.skills?.listSkills() ?: client.skills().skills.orEmpty()

    suspend fun skillContent(name: String, file: String? = null): SkillContentResponse =
        hermesSession?.skills?.skillContent(name) ?: client.skillContent(name, file)

    suspend fun toggleSkill(name: String, enabled: Boolean): ToggleSkillResponse =
        hermesSession?.skills?.toggleSkill(name, enabled) ?: client.toggleSkill(name, enabled)

    suspend fun memory(): MemoryResponse =
        hermesSession?.memory?.loadMemory() ?: client.memory()

    suspend fun writeMemory(section: String, content: String): MemoryWriteResponse =
        hermesSession?.memory?.writeMemory(section, content) ?: client.writeMemory(section, content)

    suspend fun settings(): SettingsResponse =
        if (hermesSession != null) SettingsResponse(showCliSessions = true) else client.settings()

    suspend fun updateSettings(showCliSessions: Boolean): SettingsResponse =
        if (hermesSession != null) SettingsResponse(showCliSessions = showCliSessions) else client.updateSettings(showCliSessions)

    suspend fun updateClaudeCodeSessionVisibility(enabled: Boolean): SettingsResponse =
        if (hermesSession != null) SettingsResponse() else client.updateClaudeCodeSessionVisibility(enabled)

    suspend fun updatesCheck(): UpdatesCheckResponse =
        hermesSession?.updates?.check(force = false) ?: client.updatesCheck()

    suspend fun updatesCheckForced(): UpdatesCheckResponse =
        hermesSession?.updates?.check(force = true) ?: client.updatesCheckForced()

    suspend fun applyUpdate(target: String = "webui"): UpdatesApplyResponse =
        hermesSession?.updates?.startUpdate() ?: client.applyUpdate(target)

    suspend fun models(): ModelCatalogResponse {
        val hermes = hermesSession ?: return client.models()
        val rpc = HermesRpc(hermes.pool.shared(), hermes.connection)
        val obj = rpc.modelOptions(refresh = false)
        return mapHermesModelCatalog(obj)
    }

    suspend fun providers(): ProvidersResponse {
        val hermes = hermesSession ?: return client.providers()
        val catalog = models()
        return ProvidersResponse(providers = catalog.providers)
    }

    suspend fun modelsLive(): ModelsLiveResponse {
        val hermes = hermesSession ?: return client.modelsLive()
        val rpc = HermesRpc(hermes.pool.shared(), hermes.connection)
        val obj = rpc.modelOptions(refresh = true)
        val catalog = mapHermesModelCatalog(obj)
        return ModelsLiveResponse(models = catalog.models)
    }

    suspend fun saveDefaultModel(model: String, provider: String? = null): DefaultModelResponse {
        val hermes = hermesSession ?: return client.defaultModel(model, provider)
        val rpc = HermesRpc(hermes.pool.shared(), hermes.connection)
        val activeProfile = hermes.sessions.activeProfile()
        rpc.profilesConfigure(
            buildJsonObject {
                put("name", activeProfile)
                put("model", model)
                if (!provider.isNullOrBlank()) put("provider", provider)
            },
        )
        return DefaultModelResponse(ok = true, model = model, provider = provider)
    }

    suspend fun profiles(): ProfilesResponse {
        val hermes = hermesSession ?: return client.profiles()
        val rpc = HermesRpc(hermes.pool.shared(), hermes.connection)
        val active = hermes.sessions.activeProfile()
        val obj = rpc.profilesList(includeSessions = false)
        val list = (obj["profiles"] as? JsonArray)?.mapNotNull { elem ->
            val p = elem as? JsonObject ?: return@mapNotNull null
            val name = p["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            ProfileSummary(
                name = name,
                displayName = p["display_name"]?.jsonPrimitive?.contentOrNull ?: name,
                isDefault = p["is_default"]?.jsonPrimitive?.booleanOrNull == true,
                isActive = name == active,
                model = p["model"]?.jsonPrimitive?.contentOrNull,
            )
        }.orEmpty()
        return ProfilesResponse(profiles = list, active = active)
    }

    suspend fun switchProfile(profile: String): ProfileSwitchResponse {
        val hermes = hermesSession ?: return client.switchProfile(profile)
        return ProfileSwitchResponse(active = profile)
    }

    suspend fun createProfile(
        name: String,
        cloneConfig: Boolean = false,
        defaultModel: String? = null,
        modelProvider: String? = null,
        baseUrl: String? = null,
        apiKey: String? = null,
    ): ProfileCreateResponse {
        val hermes = hermesSession ?: return client.createProfile(name, cloneConfig, defaultModel, modelProvider, baseUrl, apiKey)
        val rpc = HermesRpc(hermes.pool.shared(), hermes.connection)
        rpc.profilesCreate(
            buildJsonObject {
                put("name", name)
                if (cloneConfig) put("clone_from", "default")
                if (!defaultModel.isNullOrBlank()) put("model", defaultModel)
                if (!modelProvider.isNullOrBlank()) put("provider", modelProvider)
                put("share_auth", true)
            },
        )
        return ProfileCreateResponse(ok = true, profile = ProfileSummary(name = name, displayName = name))
    }

    suspend fun reasoning(model: String? = null, provider: String? = null): ReasoningResponse {
        if (hermesSession != null) {
            return ReasoningResponse(
                supportsReasoningEffort = true,
                supportedEfforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max"),
            )
        }
        return client.reasoning(model, provider)
    }

    companion object {
        internal fun mapHermesModelCatalog(obj: JsonObject): ModelCatalogResponse {
            val activeModel = obj["model"]?.jsonPrimitive?.contentOrNull
            val activeProvider = obj["provider"]?.jsonPrimitive?.contentOrNull
            val providers = mutableListOf<ProviderSummary>()
            val models = mutableListOf<ModelSummary>()
            (obj["providers"] as? JsonArray)?.forEach { elem ->
                val p = elem as? JsonObject ?: return@forEach
                val slug = p["slug"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val label = p["label"]?.jsonPrimitive?.contentOrNull
                    ?: p["name"]?.jsonPrimitive?.contentOrNull
                    ?: slug
                val authenticated = p["authenticated"]?.jsonPrimitive?.booleanOrNull == true
                providers += ProviderSummary(
                    id = slug,
                    name = label,
                    configured = authenticated,
                )
                (p["models"] as? JsonArray)?.forEach { mElem ->
                    val modelId = (mElem as? JsonPrimitive)?.contentOrNull ?: return@forEach
                    models += ModelSummary(
                        id = modelId,
                        name = modelId,
                        provider = slug,
                        providerId = slug,
                    )
                }
            }
            return ModelCatalogResponse(
                models = models,
                providers = providers,
                activeProvider = activeProvider,
                defaultModel = activeModel,
            )
        }
    }
}
