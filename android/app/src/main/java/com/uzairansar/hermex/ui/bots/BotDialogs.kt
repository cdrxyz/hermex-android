package com.uzairansar.hermex.ui.bots

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.network.bots.BotAvatarExpression
import com.uzairansar.hermex.core.network.bots.BotAvatarShape
import com.uzairansar.hermex.core.network.bots.BotGeneratedAvatar
import com.uzairansar.hermex.core.network.bots.BotInboxClient
import com.uzairansar.hermex.core.network.bots.BotProfile
import com.uzairansar.hermex.core.network.bots.BotProfileDetail
import com.uzairansar.hermex.core.network.bots.BotProfileName
import com.uzairansar.hermex.core.network.bots.BotSectionId
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val BOT_COLOR_SWATCHES = listOf(
    "#8b5cf6", "#3b82f6", "#06b6d4", "#10b981",
    "#f59e0b", "#ef4444", "#ec4899", "#6366f1",
    "#14b8a6", "#f97316", "#84cc16", "#ffffff",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BotCreatorDialog(
    existingIds: Set<String>,
    cloneFrom: BotProfile? = null,
    hermesSession: HermesServerSession,
    onCreated: (slug: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var displayTitle by remember { mutableStateOf(cloneFrom?.let { "${it.displayName} Copy" }.orEmpty()) }
    var slug by remember {
        mutableStateOf(
            cloneFrom?.let { BotProfileName.slugify("${it.id}-copy") }.orEmpty(),
        )
    }
    var slugManuallyEdited by remember { mutableStateOf(cloneFrom != null) }
    var description by remember { mutableStateOf(cloneFrom?.description.orEmpty()) }
    var instructions by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(cloneFrom?.model.orEmpty()) }
    var shareCredentials by remember { mutableStateOf(true) }
    var shape by remember { mutableStateOf(cloneFrom?.shape ?: BotAvatarShape.SQUIRCLE) }
    var colorHex by remember { mutableStateOf(cloneFrom?.colorHex ?: "#8b5cf6") }
    var expression by remember { mutableStateOf(cloneFrom?.expression ?: BotAvatarExpression.NEUTRAL) }
    var generatedAvatar by remember { mutableStateOf<BotGeneratedAvatar?>(cloneFrom?.generatedAvatar) }
    var describePrompt by remember { mutableStateOf("") }
    var generatingAvatar by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val slugValidationError = remember(slug, existingIds) {
        if (slug.isBlank()) "Enter a bot name" else BotProfileName.validate(slug, existingIds)
    }

    AlertDialog(
        onDismissRequest = { if (!creating) onDismiss() },
        title = { Text(if (cloneFrom != null) "Duplicate Bot" else "New Bot") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    BotAvatarView(
                        bot = BotProfile(
                            id = slug.ifBlank { "new-bot" },
                            isDefault = false,
                            displayName = displayTitle.ifBlank { "New Bot" },
                            shape = shape,
                            colorHex = colorHex,
                            expression = expression,
                            generatedAvatar = generatedAvatar,
                        ),
                        size = 64.dp,
                        showStatusRing = false,
                    )
                }

                OutlinedTextField(
                    value = displayTitle,
                    onValueChange = { next ->
                        displayTitle = next
                        if (!slugManuallyEdited) {
                            slug = BotProfileName.slugify(next)
                        }
                    },
                    label = { Text(localizedString("Display Name")) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = slug,
                    onValueChange = {
                        slugManuallyEdited = true
                        slug = it.lowercase()
                    },
                    label = { Text(localizedString("Profile Handle (@slug)")) },
                    supportingText = {
                        Text(
                            slugValidationError ?: "Valid handle: @$slug",
                            color = if (slugValidationError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(localizedString("Short Description")) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                if (cloneFrom == null) {
                    OutlinedTextField(
                        value = instructions,
                        onValueChange = { instructions = it },
                        label = { Text(localizedString("Instructions (SOUL.md)")) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 5,
                    )
                }
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text(localizedString("Model Override (optional)")) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(localizedString("Share host credentials"), style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = shareCredentials, onCheckedChange = { shareCredentials = it })
                }

                HorizontalDivider()
                Text(localizedString("Avatar Color"), style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BOT_COLOR_SWATCHES.forEach { hex ->
                        val parsed = runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(Color.Gray)
                        Surface(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .clickable { colorHex = hex },
                            shape = CircleShape,
                            color = parsed,
                            border = BorderStroke(
                                width = if (colorHex.equals(hex, ignoreCase = true)) 2.5.dp else 1.dp,
                                color = if (colorHex.equals(hex, ignoreCase = true)) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.5f),
                            ),
                        ) {}
                    }
                }

                Text(localizedString("Avatar Shape"), style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BotAvatarShape.entries.take(12).forEach { candidate ->
                        FilterChip(
                            selected = generatedAvatar == null && shape == candidate,
                            onClick = {
                                generatedAvatar = null
                                shape = candidate
                            },
                            label = { Text(candidate.wireName) },
                        )
                    }
                }

                Text(localizedString("Expression"), style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BotAvatarExpression.entries.forEach { expr ->
                        FilterChip(
                            selected = expression == expr,
                            onClick = { expression = expr },
                            label = { Text(expr.wireName) },
                        )
                    }
                }

                HorizontalDivider()
                Text(localizedString("Describe It (AI Silhouette)"), style = MaterialTheme.typography.labelMedium)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = describePrompt,
                        onValueChange = { describePrompt = it },
                        placeholder = { Text(localizedString("e.g. tiny owl with headphones")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    OutlinedButton(
                        enabled = describePrompt.isNotBlank() && !generatingAvatar,
                        onClick = {
                            generatingAvatar = true
                            errorMessage = null
                            scope.launch {
                                runCatching {
                                    hermesSession.bots.generateAvatarFromDescription(describePrompt.trim())
                                }.onSuccess { gen ->
                                    if (gen != null) {
                                        generatedAvatar = gen
                                    } else {
                                        errorMessage = "Could not generate an avatar silhouette."
                                    }
                                }.onFailure { err ->
                                    errorMessage = err.message ?: "Avatar generation failed."
                                }
                                generatingAvatar = false
                            }
                        },
                    ) {
                        if (generatingAvatar) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Text(localizedString("Generate"))
                        }
                    }
                }

                errorMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = slugValidationError == null && !creating,
                onClick = {
                    creating = true
                    errorMessage = null
                    scope.launch {
                        runCatching {
                            hermesSession.bots.createBot(
                                BotInboxClient.CreateBotRequest(
                                    slug = slug.trim(),
                                    displayTitle = displayTitle.trim().ifBlank { slug.trim() },
                                    description = description.trim(),
                                    soul = instructions.trim(),
                                    cloneFrom = cloneFrom?.id,
                                    model = model.trim().takeIf { it.isNotBlank() },
                                    sharesCredentials = shareCredentials,
                                    shape = shape,
                                    colorHex = colorHex,
                                    expression = expression,
                                    generatedAvatar = generatedAvatar,
                                ),
                            )
                        }.onSuccess { createdSlug ->
                            creating = false
                            onCreated(createdSlug)
                        }.onFailure { err ->
                            creating = false
                            errorMessage = err.message ?: "Could not create bot."
                        }
                    }
                },
            ) {
                if (creating) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Text(if (cloneFrom != null) "Duplicate" else "Create")
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !creating, onClick = onDismiss) {
                Text(localizedString("Cancel"))
            }
        },
    )
}

@Composable
fun BotProfileEditorDialog(
    bot: BotProfile,
    hermesSession: HermesServerSession,
    onSaved: () -> Unit,
    onDeleted: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var detail by remember { mutableStateOf<BotProfileDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    var displayTitle by remember(bot.id) { mutableStateOf(bot.displayName) }
    var description by remember(bot.id) { mutableStateOf(bot.description) }
    var soul by remember(bot.id) { mutableStateOf("") }
    var model by remember(bot.id) { mutableStateOf(bot.model.orEmpty()) }
    var shape by remember(bot.id) { mutableStateOf(bot.shape) }
    var colorHex by remember(bot.id) { mutableStateOf(bot.colorHex) }
    var expression by remember(bot.id) { mutableStateOf(bot.expression) }
    val skillEnabled = remember(bot.id) { mutableStateMapOf<String, Boolean>() }
    val toolsetEnabled = remember(bot.id) { mutableStateMapOf<String, Boolean>() }
    val mcpEnabled = remember(bot.id) { mutableStateMapOf<String, Boolean>() }

    LaunchedEffect(bot.id) {
        loading = true
        runCatching { hermesSession.bots.describeBot(bot.id) }
            .onSuccess { d ->
                detail = d
                if (d.description.isNotBlank()) description = d.description
                soul = d.soul
                if (!d.defaultModel.isNullOrBlank()) model = d.defaultModel
                d.skills.forEach { skillEnabled[it.name] = it.enabled }
                d.toolsets.forEach { toolsetEnabled[it.name] = it.enabled }
                d.mcpServers.forEach { mcpEnabled[it.name] = it.enabled }
            }
            .onFailure { errorMessage = it.message }
        loading = false
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("Edit ${bot.displayName}") },
        text = {
            if (loading) {
                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(strokeWidth = 2.dp)
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(
                        value = displayTitle,
                        onValueChange = { displayTitle = it },
                        label = { Text(localizedString("Display Name")) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text(localizedString("Description")) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text(localizedString("Default Model")) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = soul,
                        onValueChange = { soul = it },
                        label = { Text(localizedString("Instructions (SOUL.md)")) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 6,
                    )

                    Text(localizedString("Avatar Color"), style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BOT_COLOR_SWATCHES.forEach { hex ->
                            val parsed = runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(Color.Gray)
                            Surface(
                                modifier = Modifier.size(28.dp).clip(CircleShape).clickable { colorHex = hex },
                                shape = CircleShape,
                                color = parsed,
                                border = BorderStroke(
                                    if (colorHex.equals(hex, ignoreCase = true)) 2.5.dp else 1.dp,
                                    if (colorHex.equals(hex, ignoreCase = true)) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.5f),
                                ),
                            ) {}
                        }
                    }

                    Text(localizedString("Expression"), style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BotAvatarExpression.entries.forEach { expr ->
                            FilterChip(
                                selected = expression == expr,
                                onClick = { expression = expr },
                                label = { Text(expr.wireName) },
                            )
                        }
                    }

                    detail?.toolsets?.takeIf { it.isNotEmpty() }?.let { toolsets ->
                        HorizontalDivider()
                        Text(localizedString("Toolsets"), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        toolsets.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(item.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                Checkbox(
                                    checked = toolsetEnabled[item.name] != false,
                                    onCheckedChange = { toolsetEnabled[item.name] = it },
                                )
                            }
                        }
                    }

                    detail?.skills?.takeIf { it.isNotEmpty() }?.let { skills ->
                        HorizontalDivider()
                        Text(localizedString("Skills"), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        skills.take(15).forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(item.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                Checkbox(
                                    checked = skillEnabled[item.name] != false,
                                    onCheckedChange = { skillEnabled[item.name] = it },
                                )
                            }
                        }
                    }

                    detail?.mcpServers?.takeIf { it.isNotEmpty() }?.let { mcps ->
                        HorizontalDivider()
                        Text(localizedString("MCP Servers"), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        mcps.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(item.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                Checkbox(
                                    checked = mcpEnabled[item.name] != false,
                                    onCheckedChange = { mcpEnabled[item.name] = it },
                                )
                            }
                        }
                    }

                    if (!bot.isDefault) {
                        HorizontalDivider()
                        TextButton(
                            onClick = { confirmDelete = true },
                        ) {
                            Text(localizedString("Delete Bot"), color = MaterialTheme.colorScheme.error)
                        }
                    }

                    errorMessage?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !loading && !saving,
                onClick = {
                    saving = true
                    errorMessage = null
                    scope.launch {
                        runCatching {
                            val mergedMeta = buildJsonObject {
                                bot.rawBotMeta.forEach { (k, v) -> put(k, v) }
                                put("title", displayTitle.trim().ifBlank { bot.id })
                                put("description", description.trim())
                                put("shape", shape.wireName)
                                put("color", colorHex)
                                put("expression", expression.wireName)
                            }
                            hermesSession.bots.saveBotProfile(
                                profileName = bot.id,
                                description = description.trim(),
                                soul = soul,
                                model = model.trim().takeIf { it.isNotBlank() },
                                disabledSkills = detail?.skills?.filter { skillEnabled[it.name] == false }?.map { it.name },
                                enabledToolsets = detail?.toolsets?.filter { toolsetEnabled[it.name] != false }?.map { it.name },
                                enabledMcpServers = detail?.mcpServers?.filter { mcpEnabled[it.name] != false }?.map { it.name },
                                uiMeta = mergedMeta,
                                expectedLookRevision = bot.lookRevision,
                            )
                        }.onSuccess {
                            saving = false
                            onSaved()
                        }.onFailure { err ->
                            saving = false
                            errorMessage = err.message ?: "Failed to save bot profile."
                        }
                    }
                },
            ) {
                Text(localizedString("Save"))
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text(localizedString("Cancel")) }
        },
    )

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${bot.displayName}?") },
            text = { Text("This permanently deletes profile '${bot.id}' from the Hermes server.") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        saving = true
                        scope.launch {
                            runCatching { hermesSession.bots.deleteBot(bot.id) }
                                .onSuccess {
                                    saving = false
                                    onDeleted()
                                }
                                .onFailure { err ->
                                    saving = false
                                    errorMessage = err.message ?: "Failed to delete bot."
                                }
                        }
                    },
                ) {
                    Text(localizedString("Delete"))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(localizedString("Cancel")) }
            },
        )
    }
}

@Composable
fun CreateGroupRoomDialog(
    seatableProfiles: List<String>,
    roster: List<BotProfile>,
    maxMembers: Int,
    hermesSession: HermesServerSession,
    onCreated: (roomId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }
    var creating by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val availableBots = remember(seatableProfiles, roster) {
        val seatSet = seatableProfiles.toSet()
        if (seatSet.isEmpty()) roster else roster.filter { it.id in seatSet }
    }

    AlertDialog(
        onDismissRequest = { if (!creating) onDismiss() },
        title = { Text(localizedString("New Group Chat")) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(localizedString("Group Name")) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Text(
                    "Choose 2–$maxMembers bots (${selected.size} selected)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                availableBots.forEach { bot ->
                    val checked = bot.id in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (checked) {
                                    selected.remove(bot.id)
                                } else if (selected.size < maxMembers) {
                                    selected.add(bot.id)
                                }
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = {
                                if (checked) selected.remove(bot.id) else if (selected.size < maxMembers) selected.add(bot.id)
                            },
                        )
                        BotAvatarView(bot = bot, size = 30.dp, showStatusRing = false)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(bot.displayName, style = MaterialTheme.typography.bodyMedium)
                            Text("@${bot.id}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                errorMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank() && selected.size in 2..maxMembers && !creating,
                onClick = {
                    creating = true
                    errorMessage = null
                    scope.launch {
                        runCatching {
                            hermesSession.botRooms.createRoom(
                                name = title.trim(),
                                memberProfiles = selected.map { id ->
                                    id to roster.firstOrNull { it.id == id }?.displayName
                                },
                            )
                        }.onSuccess { room ->
                            creating = false
                            onCreated(room.roomId)
                        }.onFailure { err ->
                            creating = false
                            errorMessage = err.message ?: "Failed to create group chat."
                        }
                    }
                },
            ) {
                Text(localizedString("Create"))
            }
        },
        dismissButton = {
            TextButton(enabled = !creating, onClick = onDismiss) { Text(localizedString("Cancel")) }
        },
    )
}

@Composable
fun MoveBotToSectionDialog(
    bot: BotProfile,
    existingSections: List<Pair<String, String>>,
    onMove: (sectionId: String?, sectionName: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var newSectionName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move ${bot.displayName} to Section") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        onMove(null, null)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(localizedString("No Section (Other chats)"))
                }
                existingSections.forEach { (id, name) ->
                    OutlinedButton(
                        onClick = {
                            onMove(id, name)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(name)
                    }
                }
                HorizontalDivider()
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = newSectionName,
                        onValueChange = { newSectionName = it },
                        placeholder = { Text(localizedString("New section name")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    Button(
                        enabled = newSectionName.isNotBlank(),
                        onClick = {
                            onMove(BotSectionId.generate(), newSectionName.trim())
                            onDismiss()
                        },
                    ) {
                        Text(localizedString("Add"))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Cancel")) }
        },
    )
}
