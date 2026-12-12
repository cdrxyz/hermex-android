package com.uzairansar.hermex.core.network.bots

import com.uzairansar.hermex.core.network.HermesJson
import com.uzairansar.hermex.core.network.hermes.HermesConnection
import com.uzairansar.hermex.core.network.hermes.HermesFailure
import com.uzairansar.hermex.core.network.hermes.HermesGatewayPool
import com.uzairansar.hermex.core.network.hermes.HermesRpc
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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
import kotlinx.serialization.json.put
import java.util.Base64

data class BotSectionGroup(
    val id: String?,
    val title: String?,
    val bots: List<BotProfile>,
)

data class BotRosterSnapshot(
    val bots: List<BotProfile>,
    val rooms: List<BotGroupRoom>,
    val roomCapabilities: BotRoomCapabilities,
)

data class BotChatSearchHit(
    val bot: BotProfile,
    val snippet: String,
    val lastActive: Double,
)

/**
 * Complete Bot Roster, Inbox organization, CRUD (create/duplicate/edit/delete),
 * avatar fetch/upload/"Describe It" AI generation, and search client.
 *
 * Mirrors iOS `BotInbox.swift`, `BotCreator.swift`, `BotProfileEditor.swift`, `BotAvatarGeneration.swift`.
 */
class BotInboxClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun loadRoster(
        unreadLastSeen: Map<String, Double> = emptyMap(),
    ): BotRosterSnapshot {
        val gw = pool.shared()
        gw.connect()
        val rpc = HermesRpc(gw, conn)

        val profilesObj = rpc.profilesList(includeSessions = true)
        val rawProfiles = (profilesObj["profiles"] as? JsonArray).orEmpty()

        val activeList = runCatching { rpc.sessionActiveList(profile = null) }.getOrNull()
        val statusByKey = buildLiveStatusMap(activeList)

        val parsedBots = rawProfiles.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            parseBotProfile(obj, unreadLastSeen)
        }

        // Uniquely match session_key to canonicalSessionId or canonicalTipId
        val keyCounts = mutableMapOf<String, Int>()
        parsedBots.forEach { bot ->
            bot.canonicalSessionId?.let { keyCounts[it] = (keyCounts[it] ?: 0) + 1 }
            bot.canonicalTipId?.takeIf { it != bot.canonicalSessionId }?.let { keyCounts[it] = (keyCounts[it] ?: 0) + 1 }
        }
        val botsWithStatus = parsedBots.map { bot ->
            val candidateKeys = listOfNotNull(bot.canonicalSessionId, bot.canonicalTipId).distinct()
            val status = candidateKeys
                .filter { keyCounts[it] == 1 }
                .mapNotNull { statusByKey[it] }
                .minByOrNull { it.priorityRank }
                ?: BotLiveStatus.IDLE
            bot.copy(liveStatus = status)
        }

        val roomClient = BotRoomClient(pool)
        val caps = runCatching { roomClient.capabilities() }.getOrDefault(BotRoomCapabilities())
        val rooms = if (caps.enabled) {
            runCatching { roomClient.listRooms() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        return BotRosterSnapshot(
            bots = botsWithStatus,
            rooms = rooms,
            roomCapabilities = caps,
        )
    }

    /**
     * Refreshes only `session.active_list` for lightweight 5s polling while any bot is busy.
     */
    suspend fun pollLiveStatuses(bots: List<BotProfile>): List<BotProfile> {
        val rpc = HermesRpc(pool.shared(), conn)
        val activeList = rpc.sessionActiveList(profile = null)
        val statusByKey = buildLiveStatusMap(activeList)
        val keyCounts = mutableMapOf<String, Int>()
        bots.forEach { bot ->
            bot.canonicalSessionId?.let { keyCounts[it] = (keyCounts[it] ?: 0) + 1 }
            bot.canonicalTipId?.takeIf { it != bot.canonicalSessionId }?.let { keyCounts[it] = (keyCounts[it] ?: 0) + 1 }
        }
        return bots.map { bot ->
            val status = listOfNotNull(bot.canonicalSessionId, bot.canonicalTipId).distinct()
                .filter { keyCounts[it] == 1 }
                .mapNotNull { statusByKey[it] }
                .minByOrNull { it.priorityRank }
                ?: BotLiveStatus.IDLE
            bot.copy(liveStatus = status)
        }
    }

    // --- Organize: Pin, Hide, Move to Section ---

    suspend fun setPinned(bot: BotProfile, pinned: Boolean): Boolean =
        updateBotUiMeta(bot, mapOf("pinned" to JsonPrimitive(pinned)))

    suspend fun setHidden(bot: BotProfile, hidden: Boolean): Boolean =
        updateBotUiMeta(bot, mapOf("hidden" to JsonPrimitive(hidden)))

    suspend fun moveToSection(bot: BotProfile, sectionId: String?, sectionName: String?): Boolean {
        val patch = if (sectionId == null || sectionName == null) {
            // Must send explicit null keys so Desktop merges over local copy cleanly
            mapOf("sectionId" to JsonNull, "sectionName" to JsonNull)
        } else {
            mapOf("sectionId" to JsonPrimitive(sectionId), "sectionName" to JsonPrimitive(sectionName))
        }
        return updateBotUiMeta(bot, patch)
    }

    private suspend fun updateBotUiMeta(bot: BotProfile, overrides: Map<String, kotlinx.serialization.json.JsonElement>): Boolean {
        val merged = buildJsonObject {
            bot.rawBotMeta.forEach { (k, v) -> put(k, v) }
            overrides.forEach { (k, v) -> put(k, v) }
        }
        val rpc = HermesRpc(pool.shared(), conn)
        val reply = rpc.profilesConfigure(
            buildJsonObject {
                put("name", bot.id)
                put("ui_meta", buildJsonObject { put("hermes-bots", merged) })
                put("ui_meta_expected_revisions", buildJsonObject { put("hermes-bots", bot.lookRevision) })
            },
        )
        val applied = reply["applied"] as? JsonObject
        val ok = applied?.get("ui_meta")?.jsonPrimitive?.booleanOrNull == true
        if (!ok && applied?.containsKey("ui_meta_conflicts") == true) {
            throw HermesFailure.FenceRefusal("ui_meta_conflict")
        }
        return ok
    }

    // --- Create & Duplicate (3-step resumable) ---

    data class CreateBotRequest(
        val slug: String,
        val displayTitle: String = slug,
        val description: String = "",
        val soul: String = "",
        val cloneFrom: String? = null,
        val model: String? = null,
        val provider: String? = null,
        val sharesCredentials: Boolean = true,
        val shape: BotAvatarShape = BotAvatarShape.SQUIRCLE,
        val colorHex: String = "#8b5cf6",
        val expression: BotAvatarExpression = BotAvatarExpression.NEUTRAL,
        val generatedAvatar: BotGeneratedAvatar? = null,
    )

    suspend fun createBot(request: CreateBotRequest): String {
        val gw = pool.shared()
        gw.connect()
        val rpc = HermesRpc(gw, conn)

        // Step 1: profiles.create
        val createParams = buildJsonObject {
            put("name", request.slug)
            if (request.description.isNotBlank()) put("description", request.description.trim())
            if (!request.cloneFrom.isNullOrBlank()) {
                put("clone_from", request.cloneFrom)
            } else {
                if (request.soul.isNotBlank()) put("soul", request.soul)
                put("no_skills", true)
            }
            if (!request.model.isNullOrBlank()) put("model", request.model)
            if (!request.provider.isNullOrBlank()) put("provider", request.provider)
            if (request.sharesCredentials) {
                put("share_auth", true)
            } else {
                put("mirror_credentials", false)
            }
        }
        val createReply = rpc.profilesCreate(createParams)
        if (createReply["ok"]?.jsonPrimitive?.booleanOrNull == false) {
            throw HermesFailure.RpcError(4062, "Could not create bot '${request.slug}'.")
        }

        // Step 2: profiles.configure look (non-fatal if it fails)
        runCatching {
            val look = buildJsonObject {
                put("title", request.displayTitle.ifBlank { request.slug })
                if (request.description.isNotBlank()) put("description", request.description.trim())
                put("shape", request.shape.wireName)
                put("color", request.colorHex)
                put("custom", true)
                put("imageKind", "shape")
                put("expression", request.expression.wireName)
                request.generatedAvatar?.let { gen ->
                    put("hermexAvatar", HermesJson.encodeToJsonElement(BotGeneratedAvatar.serializer(), gen))
                }
            }
            rpc.profilesConfigure(
                buildJsonObject {
                    put("name", request.slug)
                    put("ui_meta", buildJsonObject { put("hermes-bots", look) })
                    put("ui_meta_expected_revisions", buildJsonObject { put("hermes-bots", 0) })
                },
            )
        }

        // Step 3: ensure canonical "Bot Chat" session exists
        ensureCanonicalBotChat(request.slug)
        return request.slug
    }

    suspend fun ensureCanonicalBotChat(profileName: String) {
        val gw = pool.forProfile(profileName)
        val rpc = HermesRpc(gw, conn)
        val existing = runCatching {
            rpc.sessionList(profile = profileName, title = "Bot Chat", includeHidden = true)
        }.getOrNull()
        val hasExisting = (existing?.get("sessions") as? JsonArray)?.isNotEmpty() == true
        if (hasExisting) return

        conn.keepPlatformNote(profileName)
        val created = rpc.sessionCreate(
            profile = profileName,
            title = "Bot Chat",
            hidden = true,
            followProfileConfig = true,
        )
        if (!gw.speaksCanonicalProtocol) {
            val runtimeId = created["session_id"]?.jsonPrimitive?.contentOrNull
            if (runtimeId != null) {
                runCatching { rpc.sessionTitle(runtimeId, "Bot Chat") }
            }
        }
    }

    // --- Edit, Delete & Avatar Assets ---

    suspend fun describeBot(profileName: String): BotProfileDetail {
        val rpc = HermesRpc(pool.shared(), conn)
        val obj = rpc.profilesDescribe(profileName)
        val modelObj = obj["model"] as? JsonObject
        val skills = (obj["skills"] as? JsonArray)?.mapNotNull { elem ->
            val s = elem as? JsonObject ?: return@mapNotNull null
            val n = s["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            BotToggleItem(name = n, enabled = s["enabled"]?.jsonPrimitive?.booleanOrNull != false)
        }.orEmpty()
        val toolsets = (obj["toolsets"] as? JsonArray)?.mapNotNull { elem ->
            val t = elem as? JsonObject ?: return@mapNotNull null
            val n = t["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            BotToggleItem(
                name = n,
                label = t["label"]?.jsonPrimitive?.contentOrNull ?: n,
                description = t["description"]?.jsonPrimitive?.contentOrNull,
                count = t["tool_count"]?.jsonPrimitive?.intOrNull,
                enabled = t["enabled"]?.jsonPrimitive?.booleanOrNull != false,
            )
        }.orEmpty()
        val mcps = (obj["mcp_servers"] as? JsonArray)?.mapNotNull { elem ->
            val m = elem as? JsonObject ?: return@mapNotNull null
            val n = m["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            BotToggleItem(
                name = n,
                description = m["transport"]?.jsonPrimitive?.contentOrNull,
                enabled = m["enabled"]?.jsonPrimitive?.booleanOrNull != false,
            )
        }.orEmpty()
        return BotProfileDetail(
            name = obj["name"]?.jsonPrimitive?.contentOrNull ?: profileName,
            description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            soul = obj["soul"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            defaultModel = modelObj?.get("default")?.jsonPrimitive?.contentOrNull,
            defaultProvider = modelObj?.get("provider")?.jsonPrimitive?.contentOrNull,
            skills = skills,
            toolsets = toolsets,
            mcpServers = mcps,
        )
    }

    suspend fun saveBotProfile(
        profileName: String,
        description: String? = null,
        soul: String? = null,
        model: String? = null,
        provider: String? = null,
        confirmExpensiveModel: Boolean = false,
        disabledSkills: List<String>? = null,
        enabledToolsets: List<String>? = null,
        enabledMcpServers: List<String>? = null,
        uiMeta: JsonObject? = null,
        expectedLookRevision: Int = 0,
    ): JsonObject {
        val rpc = HermesRpc(pool.shared(), conn)
        val params = buildJsonObject {
            put("name", profileName)
            description?.let { put("description", it) }
            soul?.let { put("soul", it) }
            model?.let { put("model", it) }
            provider?.let { put("provider", it) }
            if (confirmExpensiveModel) put("confirm_expensive_model", true)
            disabledSkills?.let { list ->
                put("disabled_skills", buildJsonArray { list.forEach { add(JsonPrimitive(it)) } })
            }
            enabledToolsets?.let { list ->
                put("enabled_toolsets", buildJsonArray { list.forEach { add(JsonPrimitive(it)) } })
            }
            enabledMcpServers?.let { list ->
                put("enabled_mcp_servers", buildJsonArray { list.forEach { add(JsonPrimitive(it)) } })
            }
            uiMeta?.let { meta ->
                put("ui_meta", buildJsonObject { put("hermes-bots", meta) })
                put("ui_meta_expected_revisions", buildJsonObject { put("hermes-bots", expectedLookRevision) })
            }
        }
        return rpc.profilesConfigure(params)
    }

    suspend fun deleteBot(profileName: String) {
        if (profileName.equals("default", ignoreCase = true)) {
            throw IllegalArgumentException("The default Hermes profile cannot be deleted.")
        }
        conn.deleteJson("/api/profiles/$profileName")
    }

    suspend fun fetchAvatarBytes(profileName: String): ByteArray? {
        val rpc = HermesRpc(pool.shared(), conn)
        val obj = rpc.profilesGetAsset(profileName, asset = "avatar")
        if (obj["found"]?.jsonPrimitive?.booleanOrNull != true) return null
        val dataUrl = obj["data"]?.jsonPrimitive?.contentOrNull ?: return null
        val b64 = dataUrl.substringAfter("base64,", missingDelimiterValue = "")
        if (b64.isEmpty()) return null
        return runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
    }

    suspend fun setAvatarPhoto(profileName: String, imageBytes: ByteArray?, mimeType: String = "image/jpeg"): Boolean {
        val rpc = HermesRpc(pool.shared(), conn)
        val reply = if (imageBytes == null) {
            rpc.profilesSetAsset(profileName, asset = "avatar", clear = true)
        } else {
            val dataUrl = "data:$mimeType;base64,${Base64.getEncoder().encodeToString(imageBytes)}"
            rpc.profilesSetAsset(profileName, asset = "avatar", dataUrl = dataUrl)
        }
        return reply["ok"]?.jsonPrimitive?.booleanOrNull == true
    }

    /**
     * Generates a custom SVG path avatar via `"Describe It"` (`session.create` hidden draft -> `prompt.btw` -> cleanup).
     */
    suspend fun generateAvatarFromDescription(
        description: String,
        profileName: String = "default",
    ): BotGeneratedAvatar? {
        val gw = pool.forProfile(profileName)
        val rpc = HermesRpc(gw, conn)
        val draft = rpc.sessionCreate(
            profile = profileName,
            hidden = true,
            followProfileConfig = true,
            closeOnDisconnect = true,
        )
        val runtimeId = draft["session_id"]?.jsonPrimitive?.contentOrNull ?: return null
        val storedId = draft["stored_session_id"]?.jsonPrimitive?.contentOrNull ?: runtimeId
        return try {
            val prompt = """
                Design a minimalist cute bot silhouette SVG path in a 100x100 viewBox for: "$description".
                Reply ONLY with valid JSON: {"name":"short-name","path":"M... Z","eyes":{"x":50,"y":46,"spacing":16,"scale":1.0}}
                Use only M, L, C, Q, Z commands. Keep under 40 segments. Ensure both eyes sit inside the filled silhouette.
            """.trimIndent()
            val reply = rpc.promptBtw(runtimeId, prompt)
            val text = reply["answer"]?.jsonPrimitive?.contentOrNull
                ?: reply["text"]?.jsonPrimitive?.contentOrNull
                ?: return null
            val jsonStart = text.indexOf('{')
            val jsonEnd = text.lastIndexOf('}')
            if (jsonStart < 0 || jsonEnd <= jsonStart) return null
            val parsed = HermesJson.decodeFromString<BotGeneratedAvatar>(text.substring(jsonStart, jsonEnd + 1))
            parsed.takeIf { it.path.isNotBlank() && isValidSvgPath(it.path) }
        } finally {
            runCatching { rpc.sessionClose(runtimeId) }
            runCatching {
                if (gw.speaksCanonicalProtocol) {
                    rpc.sessionMutate(storedId, profileName, "delete", JsonObject(emptyMap()), expectedRevision = 0)
                } else {
                    rpc.sessionDelete(storedId, profileName)
                }
            }
        }
    }

    suspend fun searchBotChats(query: String, roster: List<BotProfile>): List<BotChatSearchHit> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val hits = mutableListOf<BotChatSearchHit>()
        for (bot in roster) {
            val resp = runCatching {
                conn.getJson(
                    "/api/sessions/search",
                    mapOf(
                        "q" to clean,
                        "profile" to bot.id,
                        "limit" to "100",
                        "exclude_sources" to "cron,kanban,oneshot,subagent,tool",
                    ),
                ).jsonObject
            }.getOrNull() ?: continue
            val match = (resp["results"] as? JsonArray)?.firstOrNull { elem ->
                val obj = elem as? JsonObject ?: return@firstOrNull false
                val sid = obj["session_id"]?.jsonPrimitive?.contentOrNull ?: obj["id"]?.jsonPrimitive?.contentOrNull
                sid == bot.canonicalSessionId || sid == bot.canonicalTipId
            } as? JsonObject ?: continue
            hits += BotChatSearchHit(
                bot = bot,
                snippet = match["snippet"]?.jsonPrimitive?.contentOrNull ?: match["preview"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                lastActive = match["last_active"]?.jsonPrimitive?.doubleOrNull ?: bot.lastActiveEpochSeconds,
            )
        }
        return hits.sortedByDescending { it.lastActive }
    }

    companion object {
        private val VALID_SVG_CMD_REGEX = Regex("^[MmLlCcQqZz0-9.,\\s+-]+$")

        internal fun isValidSvgPath(path: String): Boolean =
            path.length <= 4096 && VALID_SVG_CMD_REGEX.matches(path.trim()) && path.trim().startsWith("M", ignoreCase = true)

        /**
         * Groups non-pinned bots by Desktop `sectionId`, ordered by custom section order then A–Z,
         * with attention-first sorting inside each section (`waiting` -> `working` -> `unread` -> `idle`).
         */
        fun groupIntoSections(
            bots: List<BotProfile>,
            showHidden: Boolean = false,
            customSectionOrder: List<String> = emptyList(),
        ): Pair<List<BotProfile>, List<BotSectionGroup>> {
            val visible = bots.filter { showHidden || !it.hidden }
            val pinned = visible.filter { it.pinned }.sortedWith(attentionComparator)
            val unpinned = visible.filterNot { it.pinned }

            val bySection = linkedMapOf<String, MutableList<BotProfile>>()
            val unfiled = mutableListOf<BotProfile>()
            unpinned.forEach { bot ->
                val sid = bot.sectionId?.takeIf { it.isNotBlank() }
                val sname = bot.sectionName?.takeIf { it.isNotBlank() }
                if (sid != null && sname != null) {
                    bySection.getOrPut(sid) { mutableListOf() }.add(bot)
                } else {
                    unfiled.add(bot)
                }
            }

            val namedSections = bySection.map { (sectionId, members) ->
                val majorityName = members
                    .mapNotNull { it.sectionName?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    .groupingBy { it }
                    .eachCount()
                    .maxByOrNull { it.value }
                    ?.key
                    ?: sectionId
                BotSectionGroup(
                    id = sectionId,
                    title = majorityName,
                    bots = members.sortedWith(attentionComparator),
                )
            }

            val orderIndex = customSectionOrder.withIndex().associate { (i, id) -> id to i }
            val orderedSections = namedSections.sortedWith(
                compareBy<BotSectionGroup>(
                    { orderIndex[it.id] ?: Int.MAX_VALUE },
                    { it.title?.lowercase().orEmpty() },
                    { it.id.orEmpty() },
                ),
            ).toMutableList()

            if (unfiled.isNotEmpty()) {
                orderedSections += BotSectionGroup(
                    id = null,
                    title = if (orderedSections.isNotEmpty()) "Other chats" else null,
                    bots = unfiled.sortedWith(attentionComparator),
                )
            }
            return pinned to orderedSections
        }

        val attentionComparator: Comparator<BotProfile> = compareBy<BotProfile>(
            { it.attentionRank },
            { -it.lastActiveEpochSeconds },
            { it.id },
        )

        private fun buildLiveStatusMap(activeList: JsonObject?): Map<String, BotLiveStatus> {
            val map = mutableMapOf<String, BotLiveStatus>()
            (activeList?.get("sessions") as? JsonArray)?.forEach { elem ->
                val obj = elem as? JsonObject ?: return@forEach
                val key = obj["session_key"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val raw = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val mapped = when (raw) {
                    "waiting" -> BotLiveStatus.WAITING
                    "working", "starting", "streaming" -> BotLiveStatus.WORKING
                    else -> BotLiveStatus.IDLE
                }
                val prev = map[key]
                if (prev == null || mapped.priorityRank < prev.priorityRank) {
                    map[key] = mapped
                }
            }
            return map
        }

        internal fun parseBotProfile(
            obj: JsonObject,
            unreadLastSeen: Map<String, Double>,
        ): BotProfile? {
            val id = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val isDefault = obj["is_default"]?.jsonPrimitive?.booleanOrNull == true || id == "default"
            val uiMeta = (obj["ui_meta"] as? JsonObject)?.get("hermes-bots") as? JsonObject ?: JsonObject(emptyMap())
            val revisions = obj["ui_meta_revisions"] as? JsonObject
            val lookRev = revisions?.get("hermes-bots")?.jsonPrimitive?.intOrNull ?: 0
            val canonical = obj["canonical_session"] as? JsonObject

            val title = uiMeta["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["display_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: if (isDefault) "Hermes" else id
            val desc = uiMeta["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val (defaultShape, defaultColor) = BotAvatarShape.defaultForProfile(id)
            val shape = BotAvatarShape.fromWire(uiMeta["shape"]?.jsonPrimitive?.contentOrNull) ?: defaultShape
            val colorHex = uiMeta["color"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: defaultColor
            val expression = BotAvatarExpression.fromWire(uiMeta["expression"]?.jsonPrimitive?.contentOrNull)
            val generatedAvatar = uiMeta["hermexAvatar"]?.let {
                runCatching { HermesJson.decodeFromJsonElement<BotGeneratedAvatar>(it) }.getOrNull()
            }
            val lastActive = canonical?.get("last_active")?.jsonPrimitive?.doubleOrNull ?: 0.0
            val lastSeen = unreadLastSeen[id]
            val isUnread = lastSeen != null && lastActive > lastSeen

            return BotProfile(
                id = id,
                isDefault = isDefault,
                displayName = title,
                description = desc,
                model = obj["model"]?.jsonPrimitive?.contentOrNull,
                hasAvatarAsset = obj["has_avatar"]?.jsonPrimitive?.booleanOrNull == true,
                canonicalSessionId = canonical?.get("id")?.jsonPrimitive?.contentOrNull,
                canonicalTipId = canonical?.get("resolved_id")?.jsonPrimitive?.contentOrNull,
                preview = canonical?.get("preview")?.jsonPrimitive?.contentOrNull,
                lastActiveEpochSeconds = lastActive,
                pinned = uiMeta["pinned"]?.jsonPrimitive?.booleanOrNull == true,
                hidden = uiMeta["hidden"]?.jsonPrimitive?.booleanOrNull == true,
                sectionId = uiMeta["sectionId"]?.jsonPrimitive?.contentOrNull,
                sectionName = uiMeta["sectionName"]?.jsonPrimitive?.contentOrNull,
                shape = shape,
                colorHex = colorHex,
                imageKind = uiMeta["imageKind"]?.jsonPrimitive?.contentOrNull ?: "shape",
                expression = expression,
                generatedAvatar = generatedAvatar,
                lookRevision = lookRev,
                rawBotMeta = uiMeta,
                isUnread = isUnread,
            )
        }
    }
}
