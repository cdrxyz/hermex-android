package com.uzairansar.hermex.ui.bots

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.R
import com.uzairansar.hermex.core.network.bots.BotChatSearchHit
import com.uzairansar.hermex.core.network.bots.BotGroupRoom
import com.uzairansar.hermex.core.network.bots.BotInboxClient
import com.uzairansar.hermex.core.network.bots.BotLiveStatus
import com.uzairansar.hermex.core.network.bots.BotProfile
import com.uzairansar.hermex.core.network.bots.BotRoomCapabilities
import com.uzairansar.hermex.core.network.hermes.HermesGatewayPool
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Bots Inbox screen (`BotsInboxRoute`) for Direct Hermes hosts.
 *
 * Renders pinned bots in a 3-column grid, Desktop sections (`sectionId`), unfiled bots,
 * Group Bot Rooms, hidden bots toggle, live status rings, search across bots & messages,
 * and full create / duplicate / edit / organize / delete workflows.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun BotsInboxRoute(
    hermesSession: HermesServerSession,
    onOpenBotChat: (profileName: String) -> Unit,
    onOpenBotRoom: (roomId: String) -> Unit,
    onOpenBotScreen: (profileName: String) -> Unit,
    onOpenPanels: () -> Unit,
    onOpenSettings: () -> Unit,
    onAttentionBotDetected: (BotProfile?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var bots by remember { mutableStateOf<List<BotProfile>>(emptyList()) }
    var rooms by remember { mutableStateOf<List<BotGroupRoom>>(emptyList()) }
    var roomCaps by remember { mutableStateOf(BotRoomCapabilities()) }
    var loading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showHidden by remember { mutableStateOf(false) }
    var showSearchDialog by remember { mutableStateOf(false) }
    var showNewBotDialog by remember { mutableStateOf(false) }
    var duplicateTarget by remember { mutableStateOf<BotProfile?>(null) }
    var editTarget by remember { mutableStateOf<BotProfile?>(null) }
    var moveSectionTarget by remember { mutableStateOf<BotProfile?>(null) }
    var showNewGroupDialog by remember { mutableStateOf(false) }
    var showCreateMenu by remember { mutableStateOf(false) }
    val lastSeenByBot = remember { mutableStateMapOf<String, Double>() }

    suspend fun refreshRoster(silent: Boolean = false) {
        if (!silent) loading = true
        runCatching { hermesSession.bots.loadRoster(lastSeenByBot.toMap()) }
            .onSuccess { snap ->
                bots = snap.bots
                rooms = snap.rooms
                roomCaps = snap.roomCapabilities
                errorMessage = null
                onAttentionBotDetected(snap.bots.firstOrNull { it.liveStatus == BotLiveStatus.WAITING })
            }
            .onFailure { err ->
                errorMessage = err.message ?: "Could not load bots."
            }
        loading = false
    }

    LaunchedEffect(hermesSession.serverId) {
        refreshRoster(silent = false)
    }

    // Coalesced server change notifications
    LaunchedEffect(hermesSession.serverId) {
        hermesSession.pool.changes.collect { topic ->
            if (topic == HermesGatewayPool.ChangeTopic.SESSIONS) {
                refreshRoster(silent = true)
            }
        }
    }

    // Lightweight 5s status polling ONLY while any bot is working or waiting
    val anyBusy = remember(bots) {
        bots.any { it.liveStatus == BotLiveStatus.WORKING || it.liveStatus == BotLiveStatus.WAITING }
    }
    LaunchedEffect(hermesSession.serverId, anyBusy) {
        if (!anyBusy) return@LaunchedEffect
        while (isActive) {
            delay(5_000L)
            runCatching { hermesSession.bots.pollLiveStatuses(bots) }
                .onSuccess { updated ->
                    bots = updated
                    onAttentionBotDetected(updated.firstOrNull { it.liveStatus == BotLiveStatus.WAITING })
                }
        }
    }

    val (pinnedBots, sections) = remember(bots, showHidden) {
        BotInboxClient.groupIntoSections(bots, showHidden = showHidden)
    }
    val hiddenCount = remember(bots) { bots.count { it.hidden } }
    val existingSections = remember(sections) {
        sections.mapNotNull { sec ->
            val id = sec.id ?: return@mapNotNull null
            val title = sec.title ?: return@mapNotNull null
            id to title
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(localizedString("Bots")) },
            actions = {
                IconButton(onClick = { showSearchDialog = true }) {
                    Icon(
                        painter = painterResource(R.drawable.ic_hermex_search),
                        contentDescription = localizedString("Search"),
                    )
                }
                Box {
                    IconButton(onClick = { showCreateMenu = true }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hermex_plus),
                            contentDescription = "New Bot or Group Chat",
                        )
                    }
                    DropdownMenu(expanded = showCreateMenu, onDismissRequest = { showCreateMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(localizedString("New Bot")) },
                            onClick = {
                                showCreateMenu = false
                                showNewBotDialog = true
                            },
                        )
                        if (roomCaps.enabled) {
                            DropdownMenuItem(
                                text = { Text(localizedString("New Group Chat")) },
                                onClick = {
                                    showCreateMenu = false
                                    showNewGroupDialog = true
                                },
                            )
                        }
                    }
                }
                IconButton(onClick = onOpenPanels) {
                    Icon(
                        painter = painterResource(R.drawable.ic_lucide_columns_3),
                        contentDescription = localizedString("Panels"),
                    )
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        painter = painterResource(R.drawable.ic_hermex_tools_wrench),
                        contentDescription = localizedString("Settings"),
                    )
                }
            },
        )

        if (loading && bots.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(strokeWidth = 2.dp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                errorMessage?.let { err ->
                    item(key = "error") {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { scope.launch { refreshRoster() } }) {
                                    Text(localizedString("Retry"))
                                }
                            }
                        }
                    }
                }

                // Pinned 3-column grid
                if (pinnedBots.isNotEmpty()) {
                    item(key = "pinned-header") {
                        Text(
                            localizedString("Pinned"),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(pinnedBots.chunked(3), key = { row -> "pin-${row.joinToString("-") { it.id }}" }) { rowBots ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            rowBots.forEach { bot ->
                                PinnedBotTile(
                                    bot = bot,
                                    onClick = {
                                        lastSeenByBot[bot.id] = bot.lastActiveEpochSeconds
                                        onOpenBotChat(bot.id)
                                    },
                                    onPinToggle = {
                                        scope.launch {
                                            runCatching { hermesSession.bots.setPinned(bot, !bot.pinned) }
                                            refreshRoster(silent = true)
                                        }
                                    },
                                    onOpenScreen = { onOpenBotScreen(bot.id) },
                                    onEdit = { editTarget = bot },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            repeat(3 - rowBots.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                // Group Bot Rooms
                if (rooms.isNotEmpty()) {
                    item(key = "rooms-header") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                localizedString("Group Chats"),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (roomCaps.enabled) {
                                TextButton(onClick = { showNewGroupDialog = true }) {
                                    Text(localizedString("+ New Group"))
                                }
                            }
                        }
                    }
                    items(rooms, key = { "room-${it.roomId}" }) { room ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenBotRoom(room.roomId) },
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Surface(
                                    modifier = Modifier.size(40.dp),
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            "${room.members.size}",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        room.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        room.members.joinToString(", ") { "@${it.handle.ifBlank { it.profile }}" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                // Desktop-shared Bot sections + unfiled bots
                sections.forEach { section ->
                    section.title?.let { title ->
                        item(key = "sec-header-${section.id ?: "unfiled"}") {
                            Text(
                                title,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                    items(section.bots, key = { "bot-${it.id}" }) { bot ->
                        BotInboxRow(
                            bot = bot,
                            onClick = {
                                lastSeenByBot[bot.id] = bot.lastActiveEpochSeconds
                                onOpenBotChat(bot.id)
                            },
                            onTogglePin = {
                                scope.launch {
                                    runCatching { hermesSession.bots.setPinned(bot, !bot.pinned) }
                                    refreshRoster(silent = true)
                                }
                            },
                            onToggleHidden = {
                                scope.launch {
                                    runCatching { hermesSession.bots.setHidden(bot, !bot.hidden) }
                                    refreshRoster(silent = true)
                                }
                            },
                            onMoveSection = { moveSectionTarget = bot },
                            onOpenScreen = { onOpenBotScreen(bot.id) },
                            onEdit = { editTarget = bot },
                            onDuplicate = { duplicateTarget = bot },
                        )
                    }
                }

                if (hiddenCount > 0) {
                    item(key = "hidden-toggle") {
                        TextButton(
                            onClick = { showHidden = !showHidden },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (showHidden) "Hide hidden bots" else "Show hidden ($hiddenCount)")
                        }
                    }
                }

                item(key = "bottom-spacer") {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }

    if (showNewBotDialog || duplicateTarget != null) {
        BotCreatorDialog(
            existingIds = bots.map { it.id }.toSet(),
            cloneFrom = duplicateTarget,
            hermesSession = hermesSession,
            onCreated = { createdSlug ->
                showNewBotDialog = false
                duplicateTarget = null
                scope.launch { refreshRoster(silent = true) }
                onOpenBotChat(createdSlug)
            },
            onDismiss = {
                showNewBotDialog = false
                duplicateTarget = null
            },
        )
    }

    editTarget?.let { target ->
        BotProfileEditorDialog(
            bot = target,
            hermesSession = hermesSession,
            onSaved = {
                editTarget = null
                scope.launch { refreshRoster(silent = true) }
            },
            onDeleted = {
                editTarget = null
                scope.launch { refreshRoster(silent = true) }
            },
            onDismiss = { editTarget = null },
        )
    }

    moveSectionTarget?.let { target ->
        MoveBotToSectionDialog(
            bot = target,
            existingSections = existingSections,
            onMove = { sid, sname ->
                scope.launch {
                    runCatching { hermesSession.bots.moveToSection(target, sid, sname) }
                    refreshRoster(silent = true)
                }
            },
            onDismiss = { moveSectionTarget = null },
        )
    }

    if (showNewGroupDialog) {
        CreateGroupRoomDialog(
            seatableProfiles = roomCaps.seatableProfiles,
            roster = bots,
            maxMembers = 6,
            hermesSession = hermesSession,
            onCreated = { roomId ->
                showNewGroupDialog = false
                scope.launch { refreshRoster(silent = true) }
                onOpenBotRoom(roomId)
            },
            onDismiss = { showNewGroupDialog = false },
        )
    }

    if (showSearchDialog) {
        BotSearchDialog(
            roster = bots,
            hermesSession = hermesSession,
            onOpenBot = { botId ->
                showSearchDialog = false
                onOpenBotChat(botId)
            },
            onDismiss = { showSearchDialog = false },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinnedBotTile(
    bot: BotProfile,
    onClick: () -> Unit,
    onPinToggle: () -> Unit,
    onOpenScreen: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menuExpanded = true },
                ),
        ) {
            Column(
                modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BotAvatarView(bot = bot, size = 46.dp, showStatusRing = true)
                Text(
                    bot.displayName,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(text = { Text(localizedString("Unpin")) }, onClick = { menuExpanded = false; onPinToggle() })
            DropdownMenuItem(text = { Text(localizedString("Open Screen")) }, onClick = { menuExpanded = false; onOpenScreen() })
            DropdownMenuItem(text = { Text(localizedString("Edit")) }, onClick = { menuExpanded = false; onEdit() })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BotInboxRow(
    bot: BotProfile,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleHidden: () -> Unit,
    onMoveSection: () -> Unit,
    onOpenScreen: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (bot.hidden) 0.25f else 0.48f),
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menuExpanded = true },
                ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BotAvatarView(bot = bot, size = 42.dp, showStatusRing = true)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            bot.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (bot.isUnread || bot.liveStatus == BotLiveStatus.WAITING) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (bot.liveStatus == BotLiveStatus.WAITING) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = Color(0xFFF59E0B).copy(alpha = 0.2f),
                            ) {
                                Text(
                                    localizedString("Needs you"),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFF59E0B),
                                )
                            }
                        } else if (bot.liveStatus == BotLiveStatus.WORKING) {
                            Text(
                                localizedString("Working…"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Text(
                        bot.preview?.takeIf { it.isNotBlank() }
                            ?: bot.description.takeIf { it.isNotBlank() }
                            ?: "@${bot.id}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        painter = painterResource(R.drawable.ic_hermex_ellipsis),
                        contentDescription = "Bot actions",
                    )
                }
            }
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(
                text = { Text(if (bot.pinned) "Unpin" else "Pin to top") },
                onClick = { menuExpanded = false; onTogglePin() },
            )
            DropdownMenuItem(
                text = { Text(localizedString("Move to Section…")) },
                onClick = { menuExpanded = false; onMoveSection() },
            )
            DropdownMenuItem(
                text = { Text(localizedString("Open Screen")) },
                onClick = { menuExpanded = false; onOpenScreen() },
            )
            DropdownMenuItem(
                text = { Text(localizedString("Edit Profile")) },
                onClick = { menuExpanded = false; onEdit() },
            )
            DropdownMenuItem(
                text = { Text(localizedString("Duplicate Bot")) },
                onClick = { menuExpanded = false; onDuplicate() },
            )
            DropdownMenuItem(
                text = { Text(if (bot.hidden) "Unhide" else "Hide") },
                onClick = { menuExpanded = false; onToggleHidden() },
            )
        }
    }
}

@Composable
private fun BotSearchDialog(
    roster: List<BotProfile>,
    hermesSession: HermesServerSession,
    onOpenBot: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var scopeTab by remember { mutableStateOf("all") } // all | bots | messages
    var searching by remember { mutableStateOf(false) }
    var messageHits by remember { mutableStateOf<List<BotChatSearchHit>>(emptyList()) }

    val botMatches = remember(query, roster) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) emptyList()
        else roster.filter {
            it.displayName.lowercase().contains(q) ||
                it.id.lowercase().contains(q) ||
                it.description.lowercase().contains(q)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Search Bots")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text(localizedString("Search bots or messages…")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    Button(
                        enabled = query.isNotBlank() && !searching,
                        onClick = {
                            searching = true
                            scope.launch {
                                messageHits = runCatching {
                                    hermesSession.bots.searchBotChats(query, roster)
                                }.getOrDefault(emptyList())
                                searching = false
                            }
                        },
                    ) {
                        Text(localizedString("Go"))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("all" to "All", "bots" to "Bots", "messages" to "Messages").forEach { (key, label) ->
                        FilterChip(
                            selected = scopeTab == key,
                            onClick = { scopeTab = key },
                            label = { Text(label) },
                        )
                    }
                }
                if (searching) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                LazyColumn(
                    modifier = Modifier.height(220.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (scopeTab != "messages") {
                        items(botMatches, key = { "b-${it.id}" }) { bot ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenBot(bot.id) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                BotAvatarView(bot = bot, size = 30.dp, showStatusRing = false)
                                Column {
                                    Text(bot.displayName, style = MaterialTheme.typography.bodyMedium)
                                    Text("@${bot.id}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    if (scopeTab != "bots") {
                        items(messageHits, key = { "m-${it.bot.id}" }) { hit ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenBot(hit.bot.id) }
                                    .padding(vertical = 6.dp),
                            ) {
                                Text(hit.bot.displayName, style = MaterialTheme.typography.labelLarge)
                                Text(
                                    hit.snippet,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}
