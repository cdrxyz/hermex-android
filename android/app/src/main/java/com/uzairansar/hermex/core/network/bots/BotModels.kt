package com.uzairansar.hermex.core.network.bots

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Locale

enum class BotLiveStatus(val priorityRank: Int, val label: String?) {
    WAITING(0, "Waiting for you"),
    WORKING(1, "Working"),
    IDLE(3, null),
}

enum class BotAvatarShape(val wireName: String, val isClassic: Boolean = false) {
    CIRCLE("circle", isClassic = true),
    BLOB("blob", isClassic = true),
    SQUIRCLE("squircle", isClassic = true),
    PILL("pill", isClassic = true),
    TRIANGLE("triangle", isClassic = true),
    HEXAGON("hexagon", isClassic = true),
    CLOUD("cloud", isClassic = true),
    DROP("drop", isClassic = true),
    // 21 Open Bot Avatar ready-made shapes
    ACORN("acorn"),
    ANVIL("anvil"),
    ARCH("arch"),
    BADGE("badge"),
    BEAN("bean"),
    BELL("bell"),
    CAPSULE("capsule"),
    CLOVER("clover"),
    CREST("crest"),
    CROWN("crown"),
    DIAMOND("diamond"),
    DOME("dome"),
    FLOWER("flower"),
    GEM("gem"),
    LEAF("leaf"),
    OCTAGON("octagon"),
    PEBBLE("pebble"),
    PENTAGON("pentagon"),
    SHIELD("shield"),
    SPARK("spark"),
    STAR("star");

    companion object {
        private val SEED_SHAPES = listOf(CIRCLE, SQUIRCLE, PILL, TRIANGLE, HEXAGON, CLOUD, DROP)
        private val PALETTE = listOf(
            "#8b5cf6", "#38bdf8", "#34d399", "#fbbf24", "#fb7185",
            "#a78bfa", "#22d3ee", "#4ade80", "#f97316", "#f472b6",
        )

        fun fromWire(name: String?): BotAvatarShape? =
            entries.firstOrNull { it.wireName.equals(name?.trim(), ignoreCase = true) }

        fun defaultForProfile(profileName: String): Pair<BotAvatarShape, String> {
            if (profileName.equals("default", ignoreCase = true)) {
                return SQUIRCLE to "#8b5cf6"
            }
            val hash = fnv1a32(profileName.lowercase(Locale.ROOT))
            val shape = SEED_SHAPES[(hash and 0x7FFFFFFF) % SEED_SHAPES.size]
            val color = PALETTE[((hash ushr 8) and 0x7FFFFFFF) % PALETTE.size]
            return shape to color
        }

        private fun fnv1a32(value: String): Int {
            var hash = 0x811c9dc5.toInt()
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                hash = hash xor (byte.toInt() and 0xFF)
                hash *= 0x01000193
            }
            return hash
        }
    }
}

enum class BotAvatarExpression(val wireName: String) {
    NEUTRAL("neutral"),
    ATTENTIVE("attentive"),
    SURPRISED("surprised"),
    EXCITED("excited"),
    HAPPY("happy"),
    LAUGHING("laughing"),
    ANGRY("angry"),
    SAD("sad"),
    SCARED("scared"),
    WARY("wary"),
    CONFUSED("confused"),
    CURIOUS("curious"),
    PROUD("proud"),
    SHY("shy"),
    BORED("bored"),
    SLEEPY("sleepy");

    companion object {
        fun fromWire(name: String?): BotAvatarExpression =
            entries.firstOrNull { it.wireName.equals(name?.trim(), ignoreCase = true) } ?: NEUTRAL
    }
}

@Serializable
data class BotGeneratedAvatarEyes(
    val x: Double = 50.0,
    val y: Double = 46.0,
    val spacing: Double = 16.0,
    val scale: Double = 1.0,
)

@Serializable
data class BotGeneratedAvatar(
    val name: String = "",
    val path: String = "",
    val eyes: BotGeneratedAvatarEyes = BotGeneratedAvatarEyes(),
)

data class BotProfile(
    val id: String,
    val isDefault: Boolean = false,
    val displayName: String,
    val description: String = "",
    val model: String? = null,
    val hasAvatarAsset: Boolean = false,
    val canonicalSessionId: String? = null,
    val canonicalTipId: String? = null,
    val preview: String? = null,
    val lastActiveEpochSeconds: Double = 0.0,
    val pinned: Boolean = false,
    val hidden: Boolean = false,
    val sectionId: String? = null,
    val sectionName: String? = null,
    val shape: BotAvatarShape = BotAvatarShape.SQUIRCLE,
    val colorHex: String = "#8b5cf6",
    val imageKind: String = "shape",
    val expression: BotAvatarExpression = BotAvatarExpression.NEUTRAL,
    val generatedAvatar: BotGeneratedAvatar? = null,
    val lookRevision: Int = 0,
    val rawBotMeta: JsonObject = JsonObject(emptyMap()),
    val liveStatus: BotLiveStatus = BotLiveStatus.IDLE,
    val isUnread: Boolean = false,
) {
    val handle: String get() = if (isDefault || id == "default") "hermes" else id
    val isPhotoAvatar: Boolean get() = imageKind == "photo" && hasAvatarAsset

    val attentionRank: Int
        get() = when {
            liveStatus == BotLiveStatus.WAITING -> 0
            liveStatus == BotLiveStatus.WORKING -> 1
            isUnread -> 2
            else -> 3
        }
}

data class BotProfileDetail(
    val name: String,
    val description: String = "",
    val soul: String = "",
    val defaultModel: String? = null,
    val defaultProvider: String? = null,
    val skills: List<BotToggleItem> = emptyList(),
    val toolsets: List<BotToggleItem> = emptyList(),
    val mcpServers: List<BotToggleItem> = emptyList(),
)

data class BotToggleItem(
    val name: String,
    val label: String = name,
    val description: String? = null,
    val count: Int? = null,
    val enabled: Boolean = true,
)

/**
 * Validates bot profile slugs matching iOS `BotProfileName`.
 */
object BotProfileName {
    private val VALID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
    private val RESERVED = setOf("hermes", "default", "all", "everyone", "test", "tmp", "root", "sudo")

    fun slugify(input: String): String {
        val decomposed = Normalizer.normalize(input.trim(), Normalizer.Form.NFD)
        val ascii = decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return ascii.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .trim('-', '_')
            .take(64)
    }

    fun validate(slug: String, existingIds: Set<String> = emptySet()): String? {
        val normalized = slug.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return "Enter a bot name."
        if (!VALID_REGEX.matches(normalized)) {
            return "Use lowercase letters, numbers, hyphens, or underscores (starting with a letter or number)."
        }
        if (normalized in RESERVED) return "'$normalized' is reserved and cannot be used."
        if (normalized in existingIds) return "A bot named '$normalized' already exists."
        return null
    }
}

/**
 * Generates Desktop-compatible section IDs: `sec-<epoch_ms_base36>-<5_random_base36>`.
 */
object BotSectionId {
    private val BASE36 = "0123456789abcdefghijklmnopqrstuvwxyz"
    private val RANDOM = SecureRandom()

    fun generate(nowMillis: Long = System.currentTimeMillis()): String {
        val ts = java.lang.Long.toString(nowMillis, 36)
        val suffix = buildString(5) {
            repeat(5) { append(BASE36[RANDOM.nextInt(BASE36.length)]) }
        }
        return "sec-$ts-$suffix"
    }
}

/**
 * Teammate `@mention` autocomplete, Desktop prompt resolution note injection, and display stripping.
 * Mirrors iOS `BotMentions.swift`.
 */
object BotMentions {
    private val TRIGGER_REGEX = Regex("""(^|\s)@([a-z0-9_-]*)$""", RegexOption.IGNORE_CASE)
    private val MENTION_TOKEN_REGEX = Regex("""(?<!\S)@([a-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val RESERVED_FORMS = setOf("all", "everyone", "user", "default", "hermes")
    private const val NOTE_PREFIX = "\n\n[@mentions resolved from the Bot Mode roster — the user is referring to: "
    private const val NOTE_SUFFIX =
        ". If they want one of these agents contacted, compose your own message and send it with your message_agent tool.]"

    data class MentionCandidate(
        val bot: BotProfile,
        val handle: String,
    )

    fun extractActiveQuery(draftText: String): String? =
        TRIGGER_REGEX.find(draftText)?.groupValues?.get(2)

    fun applyCompletion(draftText: String, handle: String): String {
        val match = TRIGGER_REGEX.find(draftText) ?: return draftText
        val prefix = draftText.substring(0, match.range.first)
        val leadingSpace = match.groupValues[1]
        return "$prefix$leadingSpace@$handle "
    }

    fun autocomplete(
        query: String,
        roster: List<BotProfile>,
        activeBotId: String?,
        limit: Int = 8,
    ): List<MentionCandidate> {
        val q = query.trim().lowercase(Locale.ROOT)
        return roster.asSequence()
            .filter { it.id != activeBotId && !it.hidden }
            .filter { bot ->
                q.isEmpty() ||
                    bot.handle.lowercase(Locale.ROOT).contains(q) ||
                    bot.displayName.lowercase(Locale.ROOT).contains(q) ||
                    bot.id.lowercase(Locale.ROOT).contains(q)
            }
            .take(limit)
            .map { MentionCandidate(bot = it, handle = it.handle) }
            .toList()
    }

    /**
     * Resolves `@mentions` outside code spans and appends Desktop's roster resolution note.
     */
    fun annotatePrompt(
        prompt: String,
        roster: List<BotProfile>,
        activeBotId: String?,
    ): String {
        val strippedCode = prompt
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("`[^`]*`"), " ")
        val formMap = buildUniqueFormMap(roster, activeBotId)
        val matched = linkedMapOf<String, Pair<String, BotProfile>>()
        MENTION_TOKEN_REGEX.findAll(strippedCode).forEach { match ->
            val raw = match.groupValues[1].lowercase(Locale.ROOT)
            val bot = formMap[raw] ?: return@forEach
            if (bot.id !in matched) {
                matched[bot.id] = "@$raw" to bot
            }
        }
        if (matched.isEmpty()) return prompt
        val summary = matched.values.joinToString("; ") { (handle, bot) ->
            """$handle = agent profile "${bot.id}" ("${bot.displayName}")"""
        }
        return "$prompt$NOTE_PREFIX$summary$NOTE_SUFFIX"
    }

    /**
     * Strips the trailing Desktop mention-resolution note when displaying user messages.
     */
    fun displayText(rawText: String): String {
        val idx = rawText.indexOf(NOTE_PREFIX)
        return if (idx >= 0) rawText.substring(0, idx) else rawText
    }

    private fun buildUniqueFormMap(roster: List<BotProfile>, activeBotId: String?): Map<String, BotProfile> {
        val claims = linkedMapOf<String, MutableList<BotProfile>>()
        roster.filter { it.id != activeBotId }.forEach { bot ->
            val forms = buildSet {
                add(bot.id.lowercase(Locale.ROOT))
                add(bot.handle.lowercase(Locale.ROOT))
                val slug = BotProfileName.slugify(bot.displayName)
                if (slug.isNotEmpty()) {
                    add(slug)
                    add(slug.replace("-", "").replace("_", ""))
                }
            }
            forms.forEach { form ->
                val isOwnHandle = form == bot.handle.lowercase(Locale.ROOT) || form == bot.id.lowercase(Locale.ROOT)
                if (form !in RESERVED_FORMS || isOwnHandle) {
                    claims.getOrPut(form) { mutableListOf() }.add(bot)
                }
            }
        }
        return claims.mapNotNull { (form, bots) ->
            if (bots.size == 1) form to bots.single() else null
        }.toMap()
    }
}

// --- Group Bot Room Models ---

@Serializable
data class BotRoomMember(
    @SerialName("member_id") val memberId: String = "",
    val profile: String = "",
    val handle: String = "",
    @SerialName("display_name") val displayName: String? = null,
)

@Serializable
data class BotRoomCapabilities(
    val driver: Boolean = false,
    @SerialName("authority_gateway_id") val authorityGatewayId: String? = null,
    @SerialName("max_log_limit") val maxLogLimit: Int = 200,
    val methods: List<String> = emptyList(),
    @SerialName("seatable_profiles") val seatableProfiles: List<String> = emptyList(),
) {
    val enabled: Boolean
        get() = driver &&
            "groups.list" in methods &&
            "groups.state" in methods &&
            "groups.log" in methods

    val canCreate: Boolean
        get() = enabled && "groups.create" in methods
}

@Serializable
data class BotGroupRoom(
    @SerialName("room_id") val roomId: String = "",
    val name: String = "",
    val members: List<BotRoomMember> = emptyList(),
    @SerialName("updated_at") val updatedAt: Double = 0.0,
    @SerialName("latest_seq") val latestSeq: Long = 0L,
    @SerialName("authority_gateway_id") val authorityGatewayId: String? = null,
    @SerialName("authority_epoch") val authorityEpoch: String? = null,
    @SerialName("disbanded_at") val disbandedAt: Double? = null,
) {
    val isDisbanded: Boolean get() = disbandedAt != null
}

@Serializable
data class BotRoomActor(
    val id: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    val profile: String? = null,
)

@Serializable
data class BotRoomEventPayload(
    val text: String? = null,
    @SerialName("thread_id") val threadId: String? = null,
    @SerialName("member_id") val memberId: String? = null,
    val error: String? = null,
    val name: String? = null,
)

@Serializable
data class BotRoomEvent(
    val seq: Long = 0L,
    @SerialName("event_id") val eventId: String = "",
    val kind: String = "",
    val actor: BotRoomActor? = null,
    val payload: BotRoomEventPayload = BotRoomEventPayload(),
    @SerialName("created_at") val createdAt: Double = 0.0,
) {
    val isVisible: Boolean
        get() = kind in VISIBLE_KINDS

    companion object {
        private val VISIBLE_KINDS = setOf(
            "message.user",
            "message.member",
            "turn.failed",
            "turn.cancelled",
            "room.stop_requested",
            "room.renamed",
        )
    }
}

@Serializable
data class BotRoomPendingAction(
    val kind: String = "", // "approval" | "retry" | "discard"
    @SerialName("member_id") val memberId: String = "",
    @SerialName("task_id") val taskId: String = "",
    @SerialName("execution_generation") val executionGeneration: Long? = null,
    @SerialName("request_id") val requestId: String? = null,
    val command: String? = null,
    val description: String? = null,
    val error: String? = null,
)

data class BotRoomDriverStatus(
    val working: Boolean = false,
    val blocked: Boolean = false,
    val queuedCount: Int = 0,
    val runningCount: Int = 0,
    val stoppingCount: Int = 0,
    val pendingActions: List<BotRoomPendingAction> = emptyList(),
) {
    val isBusy: Boolean get() = working || blocked || stoppingCount > 0
}
