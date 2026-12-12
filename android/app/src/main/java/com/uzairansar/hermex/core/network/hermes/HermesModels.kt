package com.uzairansar.hermex.core.network.hermes

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Distinguishes direct Hermes Agent hosts from legacy `hermes-webui` servers.
 */
@Serializable
enum class ServerKind {
    @SerialName("webui")
    WEBUI,

    @SerialName("hermes")
    HERMES,
}

@Serializable
enum class HermesAuthMode {
    @SerialName("password")
    PASSWORD,

    @SerialName("open")
    OPEN,

    @SerialName("browser_pkce")
    BROWSER_PKCE,
}

@Serializable
enum class HermesGatewayKind {
    @SerialName("dashboard")
    DASHBOARD,

    @SerialName("webapp")
    WEBAPP,
}

enum class HermesSignInMethod {
    OPEN,
    PASSWORD,
    BROWSER_PKCE,
}

/**
 * Secure credential payload stored per Direct Hermes server in `SecretStore`.
 */
@Serializable
data class HermesServerCredentials(
    val connectionId: String,
    val authMode: HermesAuthMode = HermesAuthMode.PASSWORD,
    val username: String? = null,
    val password: String? = null,
    val installId: String? = null,
    val serverVersion: String? = null,
    val oauthProvider: String? = null,
    val oauthUserId: String? = null,
    val oauthRefreshToken: String? = null,
    val gatewayKind: HermesGatewayKind = HermesGatewayKind.DASHBOARD,
)

/**
 * Compatibility version gates matching upstream iOS Hermex (`HermesCompatibility`).
 */
object HermesCompatibility {
    const val MINIMUM_VERSION = "0.21.3"
    const val TESTED_VERSION = "1.0.0"
    const val TITLE_PREVIEW_VERSION = "0.21.6"
    const val OWNER_WRAPPER_VERSION = "0.21.5"
    const val BOT_REPLACEMENT_VERSION = "0.22.3"

    data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {
        override fun compareTo(other: SemVer): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            return patch.compareTo(other.patch)
        }
    }

    private val SEMVER_REGEX = Regex("""(\d+)\.(\d+)\.(\d+)""")

    fun parseVersion(raw: String?): SemVer? {
        val match = raw?.trim()?.let { SEMVER_REGEX.find(it) } ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        return SemVer(major, minor, patch)
    }

    fun isAtLeast(version: String?, minimum: String): Boolean {
        val current = parseVersion(version) ?: return true
        val target = parseVersion(minimum) ?: return true
        return current >= target
    }

    fun supportsMinimum(version: String?): Boolean = isAtLeast(version, MINIMUM_VERSION)
    fun supportsTitlePreview(version: String?): Boolean = isAtLeast(version, TITLE_PREVIEW_VERSION)
    fun supportsOwnerObject(version: String?): Boolean = isAtLeast(version, OWNER_WRAPPER_VERSION)
}

/**
 * Dynamic topology detected from public + signed-in `GET /api/status`.
 */
data class HermesTopology(
    val authRequired: Boolean,
    val version: String? = null,
    val publicInstallId: String? = null,
    val signedInInstallId: String? = null,
    val relaysSessions: Boolean = false,
    val servesWebapp: Boolean = false,
    val offeredSignInMethods: List<HermesSignInMethod> = emptyList(),
    val multiplexStandaloneReason: String? = null,
    val parkedProfiles: List<String> = emptyList(),
    val profiles: List<String> = emptyList(),
) {
    val effectiveInstallId: String?
        get() = signedInInstallId?.takeIf { it.isNotBlank() } ?: publicInstallId?.takeIf { it.isNotBlank() }

    val gatewayKind: HermesGatewayKind
        get() = if (servesWebapp) HermesGatewayKind.WEBAPP else HermesGatewayKind.DASHBOARD

    val usesPerProfileSockets: Boolean
        get() = servesWebapp || relaysSessions

    val handshakeTimeoutMillis: Long
        get() = if (relaysSessions) 75_000L else 45_000L
}

sealed interface HermesProbeResult {
    data class HermesDetected(val topology: HermesTopology) : HermesProbeResult
    data class InvalidHostHeader(val detail: String) : HermesProbeResult
    data class AccessProxyBlocked(val statusCode: Int, val detail: String) : HermesProbeResult
    data class NotHermes(val reason: String? = null) : HermesProbeResult
}

/**
 * Typed Direct Hermes failure hierarchy mirroring iOS `BotFailure` / `HermesFenceRefusal`.
 */
sealed class HermesFailure(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class Outdated(val detectedVersion: String, val requiredVersion: String = HermesCompatibility.MINIMUM_VERSION) :
        HermesFailure("This Hermes host is running $detectedVersion. Hermex requires Hermes $requiredVersion or later.")

    class DifferentHost(val expectedInstallId: String, val actualInstallId: String) :
        HermesFailure("A different Hermes host answered at this address. Sign in again or add it as a new server.")

    class GatewayListener :
        HermesFailure("Open Hermes gateway listeners without authentication are not supported yet. Use `hermes serve` or enable authentication.")

    class SignInChanged(val nowRequiresAuth: Boolean) :
        HermesFailure(
            if (nowRequiresAuth) {
                "This Hermes host now requires sign-in."
            } else {
                "This Hermes host no longer requires sign-in."
            },
        )

    class SignInExpired :
        HermesFailure("Your sign-in session expired. Sign in again.")

    class BrowserSignInFailed(detail: String) :
        HermesFailure(detail)

    class InvalidHostHeader(detail: String) :
        HermesFailure("Host rejected this address ($detail). Set dashboard.public_url on your Hermes host.")

    class AccessProxyBlocked(val statusCode: Int) :
        HermesFailure("An access proxy blocked this request (HTTP $statusCode). Add proxy headers such as Cloudflare Access headers.")

    class ProfileNotServed(val profile: String, val reason: String?) :
        HermesFailure(reason?.takeIf { it.isNotBlank() } ?: "Profile '$profile' is not currently served by this Hermes gateway.")

    class Unauthorized(detail: String = "Sign in failed. Check your credentials.") :
        HermesFailure(detail)

    class Http(val statusCode: Int, detail: String, val body: String? = null) :
        HermesFailure(detail)

    class Transport(detail: String, cause: Throwable? = null) :
        HermesFailure(detail, cause)

    class GatewayUnavailable(val closeCode: Int, val reason: String?) :
        HermesFailure(reason?.takeIf { it.isNotBlank() } ?: "Hermes gateway is unavailable (code $closeCode).")

    class UpgradeRefused(val statusCode: Int, detail: String = "WebSocket upgrade refused (HTTP $statusCode).") :
        HermesFailure(detail)

    class RpcError(val code: Int, val rpcMessage: String, val data: JsonObject? = null) :
        HermesFailure(rpcMessage.ifBlank { "Hermes RPC error ($code)." })

    class ResumeRefused(val reason: String) :
        HermesFailure(reason)

    class CreateRefused(val reason: String) :
        HermesFailure(reason)

    class FenceRefusal(val reason: String, val revision: Long? = null, val generation: Long? = null) :
        HermesFailure("This conversation changed on another device ($reason).")
}

// --- Gateway JSON-RPC 2.0 Frames ---

data class HermesGatewayEvent(
    val type: String,
    val sessionId: String? = null,
    val seq: Long? = null,
    val executionGeneration: Long? = null,
    val admissionId: String? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
    val rawParams: JsonObject = JsonObject(emptyMap()),
)

data class HermesServerRequest(
    val id: String,
    val method: String,
    val params: JsonObject = JsonObject(emptyMap()),
)

// --- Direct Hermes Core DTOs ---

@Serializable
data class HermesPendingAdmission(
    @SerialName("admission_id") val admissionId: String,
    val status: String = "queued",
    val steering: Boolean = false,
    @SerialName("display_kind") val displayKind: String? = null,
    val text: String = "",
    val controls: List<String> = emptyList(),
    @SerialName("execution_generation") val executionGeneration: Long? = null,
) {
    val isHidden: Boolean get() = displayKind == "hidden"
    val canEdit: Boolean get() = "replace" in controls
    val canSteer: Boolean get() = "steer" in controls
}

@Serializable
data class HermesContextBreakdownCategory(
    val id: String = "",
    val label: String = "",
    val tokens: Int = 0,
)

@Serializable
data class HermesContextBreakdownFile(
    val label: String = "",
    @SerialName("est_tokens") val estimatedTokens: Int = 0,
    val loaded: Boolean = true,
)

@Serializable
data class HermesContextBreakdown(
    val categories: List<HermesContextBreakdownCategory> = emptyList(),
    @SerialName("estimated_total") val estimatedTotal: Int? = null,
    @SerialName("context_files") val contextFiles: List<HermesContextBreakdownFile> = emptyList(),
    @SerialName("context_estimated") val contextEstimated: Boolean? = null,
    @SerialName("context_used") val contextUsed: Int? = null,
    @SerialName("context_max") val contextMax: Int? = null,
    val input: Int? = null,
    val output: Int? = null,
)

@Serializable
data class HermesHostNotice(
    val key: String? = null,
    val id: String? = null,
    val text: String = "",
    val detail: String? = null,
    val level: String = "info",
    val kind: String? = null,
    @SerialName("ttl_ms") val ttlMs: Long? = null,
)

@Serializable
data class HermesSubagentInfo(
    @SerialName("subagent_id") val subagentId: String,
    @SerialName("parent_id") val parentId: String? = null,
    val depth: Int = 0,
    val goal: String? = null,
    @SerialName("delegation_id") val delegationId: String? = null,
    val model: String? = null,
    @SerialName("started_at") val startedAt: Double? = null,
    val status: String = "running",
    @SerialName("tool_count") val toolCount: Int = 0,
    @SerialName("last_tool") val lastTool: String? = null,
)

@Serializable
data class HermesTodoItem(
    val id: String? = null,
    val content: String = "",
    val status: String = "pending",
)

@Serializable
data class HermesTodoState(
    val revision: Long = 0L,
    val items: List<HermesTodoItem> = emptyList(),
)

@Serializable
data class HermesConnectionRequiredEnv(
    val name: String,
    val required: Boolean = true,
    val secret: Boolean = false,
    val default: String? = null,
    val prompt: String? = null,
)

@Serializable
data class HermesConnectionTarget(
    val name: String,
    val kind: String = "mcp",
    val action: String = "connect",
    val state: String = "pending",
    val detail: String? = null,
    val instructions: String? = null,
    @SerialName("discovery_error") val discoveryError: String? = null,
    @SerialName("connect_url") val connectUrl: String? = null,
    @SerialName("required_env") val requiredEnv: List<HermesConnectionRequiredEnv> = emptyList(),
)

@Serializable
data class HermesConnectionOperation(
    @SerialName("op_id") val opId: String,
    val seq: Long = 0L,
    @SerialName("deadline_at") val deadlineAt: Double? = null,
    val settled: Boolean = false,
    val targets: List<HermesConnectionTarget> = emptyList(),
)

/**
 * Unified blocking prompt envelope covering approvals (including sandbox folder/website),
 * single/batch clarification questions, credentials/vault/OTP, and desktop-only wait tasks.
 */
sealed interface HermesBlockingPrompt {
    val requestId: String
    val method: String

    data class Approval(
        override val requestId: String,
        val command: String? = null,
        val description: String? = null,
        val cwd: String? = null,
        val toolName: String? = null,
        val choices: List<String> = listOf("once", "deny"),
        val patternKeys: List<String> = emptyList(),
        val smartDenied: Boolean = false,
        val allowSession: Boolean = true,
        val allowPermanent: Boolean = true,
        val kind: String? = null, // "access" (sandbox folder) | "network" (sandbox website) | null
        val path: String? = null,
        val access: String? = null, // "read" | "read_write"
        val host: String? = null,
        val label: String? = null,
        val risk: String? = null,
        val executionGeneration: Long? = null,
        val isCanonical: Boolean = false,
    ) : HermesBlockingPrompt {
        override val method: String = "approval"
        val isSandboxApproval: Boolean get() = kind == "access" || kind == "network"
        val effectiveChoices: List<String>
            get() = if (isSandboxApproval) choices.filterNot { it == "session" } else choices
    }

    data class ClarifyQuestion(
        val qid: String,
        val question: String,
        val choices: List<String> = emptyList(),
        val multiSelect: Boolean = false,
        val lockedAnswer: String? = null,
    )

    data class Clarify(
        override val requestId: String,
        val question: String? = null,
        val choices: List<String> = emptyList(),
        val multiSelect: Boolean = false,
        val questions: List<ClarifyQuestion> = emptyList(),
        val executionGeneration: Long? = null,
        val isCanonical: Boolean = false,
    ) : HermesBlockingPrompt {
        override val method: String = "clarify"
        val isBatch: Boolean get() = questions.isNotEmpty()
    }

    data class Credential(
        override val requestId: String,
        override val method: String, // "sudo" | "secret" | "vault.unlock_prompt" | "vault.save_login" | "vault.code"
        val envVar: String? = null,
        val prompt: String? = null,
        val backend: String? = null,
        val displayName: String? = null,
        val origin: String? = null,
        val site: String? = null,
        val hint: String? = null,
        val isCanonical: Boolean = false,
    ) : HermesBlockingPrompt

    data class DesktopTask(
        override val requestId: String,
        override val method: String, // "tour" | "terminal.read" | "window.read" | "preview.read" | "preview.act"
    ) : HermesBlockingPrompt
}

@Serializable
data class HermesActiveWorkItem(
    val kind: String = "chat",
    val title: String? = null,
    @SerialName("session_id") val sessionId: String? = null,
    val profile: String? = null,
    @SerialName("current_tool") val currentTool: String? = null,
    @SerialName("elapsed_s") val elapsedSeconds: Double? = null,
    @SerialName("waiting_for_user") val waitingForUser: Boolean = false,
)

@Serializable
data class HermesUpdateStatusResponse(
    val running: Boolean = false,
    @SerialName("exit_code") val exitCode: Int? = null,
    val pid: Int? = null,
    val lines: List<String> = emptyList(),
    @SerialName("waiting_for_idle") val waitingForIdle: Boolean = false,
    @SerialName("action_id") val actionId: String? = null,
    @SerialName("wait_remaining_s") val waitRemainingSeconds: Double? = null,
    @SerialName("can_cancel") val canCancel: Boolean = false,
    val cancelling: Boolean = false,
    val cancelled: Boolean = false,
    @SerialName("active_work") val activeWork: List<HermesActiveWorkItem> = emptyList(),
    val receipt: JsonElement? = null,
)

@Serializable
data class HermesEnvEntry(
    val key: String = "",
    val category: String = "custom",
    @SerialName("provider_label") val providerLabel: String? = null,
    val description: String? = null,
    @SerialName("is_set") val isSet: Boolean = false,
    @SerialName("redacted_value") val redactedValue: String? = null,
    val advanced: Boolean = false,
    @SerialName("channel_managed") val channelManaged: Boolean = false,
)

@Serializable
data class HermesPluginSummary(
    val name: String = "",
    val version: String? = null,
    val description: String? = null,
    val enabled: Boolean = false,
    val source: String? = null,
    val category: String? = null,
    @SerialName("update_available") val updateAvailable: Boolean = false,
    val warning: String? = null,
    @SerialName("requires_restart") val requiresRestart: Boolean = false,
)

@Serializable
data class HermesConnectedApp(
    val id: String = "",
    val slug: String = "",
    val name: String = "",
    val category: String? = null,
    val description: String? = null,
    val connected: Boolean = false,
    @SerialName("account_label") val accountLabel: String? = null,
    @SerialName("connect_url") val connectUrl: String? = null,
)

@Serializable
data class HermesMigratePlan(
    val blockers: List<String> = emptyList(),
    val notices: List<String> = emptyList(),
    @SerialName("already_multiplexed") val alreadyMultiplexed: Boolean = false,
    @SerialName("live_served") val liveServed: List<String> = emptyList(),
)
