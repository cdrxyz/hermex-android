package com.uzairansar.hermex.ui.bots

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uzairansar.hermex.core.network.bots.BotRoomEngine
import com.uzairansar.hermex.core.network.bots.BotRoomEvent
import com.uzairansar.hermex.core.network.bots.BotRoomPendingAction
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.launch

/**
 * Group Bot Room flat chronological timeline screen with inline Reply, member `@` autocomplete,
 * pending_actions Approve/Deny/Retry/Discard cards, Stop, Rename, and Disband.
 *
 * Mirrors iOS `BotRoomView.swift` & `BotRoomComposerView.swift`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotRoomRoute(
    hermesSession: HermesServerSession,
    roomId: String,
    localAuthorityGatewayId: String? = null,
    onBack: () -> Unit,
) {
    val engine = remember(hermesSession, roomId) {
        BotRoomEngine(hermesSession.botRooms, roomId, localAuthorityGatewayId)
    }
    val state by engine.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf("") }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }
    var showDisbandConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(engine) { engine.start() }
    DisposableEffect(engine) { onDispose { engine.close() } }

    LaunchedEffect(state.isDisbanded) {
        if (state.isDisbanded) onBack()
    }

    val activeMentionQuery = remember(draft) {
        Regex("""(^|\s)@([a-z0-9_-]*)$""", RegexOption.IGNORE_CASE).find(draft)?.groupValues?.get(2)
    }
    val mentionSuggestions = remember(activeMentionQuery, state.room) {
        val q = activeMentionQuery ?: return@remember emptyList()
        val members = state.room?.members.orEmpty().map { it.handle to (it.displayName ?: it.handle) } +
            listOf("all" to "Everyone", "everyone" to "Everyone")
        members.filter { (handle, name) ->
            q.isEmpty() || handle.contains(q, ignoreCase = true) || name.contains(q, ignoreCase = true)
        }.take(6)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = state.room?.name?.takeIf { it.isNotBlank() } ?: "Group Chat",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val memberSummary = state.room?.members.orEmpty()
                            .joinToString(", ") { it.displayName ?: "@${it.handle}" }
                        if (memberSummary.isNotBlank()) {
                            Text(
                                text = memberSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text(localizedString("Back")) }
                },
                actions = {
                    if (!state.isReadOnlyForeignAuthority) {
                        if (state.driverStatus.isBusy) {
                            TextButton(onClick = { scope.launch { runCatching { engine.stop() } } }) {
                                Text(localizedString("Stop"))
                            }
                        }
                        TextButton(onClick = {
                            renameText = state.room?.name.orEmpty()
                            showRenameDialog = true
                        }) {
                            Text(localizedString("Rename"))
                        }
                        TextButton(onClick = { showDisbandConfirm = true }) {
                            Text(localizedString("Disband"))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
        ) {
            if (state.isReadOnlyForeignAuthority) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = localizedString("Managed by another Hermes host (read-only)."),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            state.errorMessage?.let { err ->
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Text(err, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.hasEarlierEvents) {
                    item(key = "load-earlier") {
                        TextButton(
                            onClick = { engine.loadMoreEarlier() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(localizedString("Load earlier messages"))
                        }
                    }
                }
                items(state.visibleTimeline, key = { "${it.seq}-${it.eventId}" }) { event ->
                    RoomTimelineRow(
                        event = event,
                        onReply = {
                            engine.selectReplyTarget(event)
                            val handle = event.actor?.profile?.let { if (it == "default") "hermes" else it }
                            if (event.kind == "message.member" && !handle.isNullOrBlank() && !draft.startsWith("@$handle ")) {
                                draft = "@$handle $draft"
                            }
                        },
                    )
                }
                if (state.driverStatus.pendingActions.isNotEmpty()) {
                    items(state.driverStatus.pendingActions, key = { "${it.kind}-${it.taskId}-${it.requestId}" }) { action ->
                        RoomPendingActionCard(
                            action = action,
                            onApprove = { allow -> scope.launch { runCatching { engine.approve(action, allow) } } },
                            onRetry = { scope.launch { runCatching { engine.retry(action) } } },
                            onDiscard = { scope.launch { runCatching { engine.discard(action) } } },
                        )
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }

            if (!state.isReadOnlyForeignAuthority) {
                state.replyTarget?.let { reply ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Replying to ${reply.actorName}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (reply.quoteLine.isNotBlank()) {
                                    Text(
                                        text = reply.quoteLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            TextButton(onClick = { engine.clearReplyTarget() }) {
                                Text(localizedString("Cancel"))
                            }
                        }
                    }
                }

                if (mentionSuggestions.isNotEmpty()) {
                    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                            mentionSuggestions.forEach { (handle, label) ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            draft = draft.replace(Regex("""@([a-z0-9_-]*)$""", RegexOption.IGNORE_CASE), "@$handle ")
                                        }
                                        .padding(vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text("@$handle", fontWeight = FontWeight.SemiBold)
                                    Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = { Text(localizedString("Message room… (@handle to address a bot)")) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(20.dp),
                        maxLines = 4,
                    )
                    Button(
                        enabled = draft.isNotBlank() && state.pendingInFlightClientEventId == null,
                        onClick = {
                            val text = draft.trim()
                            draft = ""
                            scope.launch { runCatching { engine.send(text) } }
                        },
                    ) {
                        Text(localizedString("Send"))
                    }
                }
            }
        }
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text(localizedString("Rename Group Room")) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text(localizedString("Room name")) },
                )
            },
            confirmButton = {
                Button(
                    enabled = renameText.isNotBlank(),
                    onClick = {
                        showRenameDialog = false
                        scope.launch {
                            runCatching { hermesSession.botRooms.renameRoom(roomId, renameText) }
                            runCatching { engine.refreshOnce() }
                        }
                    },
                ) { Text(localizedString("Save")) }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text(localizedString("Cancel")) }
            },
        )
    }

    if (showDisbandConfirm) {
        AlertDialog(
            onDismissRequest = { showDisbandConfirm = false },
            title = { Text(localizedString("Disband Group Room?")) },
            text = { Text(localizedString("This permanently ends the group chat for all bots in the room.")) },
            confirmButton = {
                Button(onClick = {
                    showDisbandConfirm = false
                    scope.launch {
                        runCatching { hermesSession.botRooms.disbandRoom(roomId) }
                        onBack()
                    }
                }) { Text(localizedString("Disband")) }
            },
            dismissButton = {
                TextButton(onClick = { showDisbandConfirm = false }) { Text(localizedString("Cancel")) }
            },
        )
    }
}

@Composable
private fun RoomTimelineRow(
    event: BotRoomEvent,
    onReply: () -> Unit,
) {
    val isUser = event.kind == "message.user"
    val isSystem = event.kind !in setOf("message.user", "message.member")
    if (isSystem) {
        val text = when (event.kind) {
            "room.renamed" -> "Room renamed to ${event.payload.name.orEmpty()}"
            "room.stop_requested" -> "Stopped active room turns."
            "turn.failed" -> "Turn failed: ${event.payload.error ?: "Unknown error"}"
            "turn.cancelled" -> "Turn cancelled."
            else -> event.kind
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        return
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isUser) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isUser) "You" else (event.actor?.displayName ?: event.actor?.profile ?: "Bot"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(onClick = onReply) { Text(localizedString("Reply")) }
            }
            Text(
                text = event.payload.text.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun RoomPendingActionCard(
    action: BotRoomPendingAction,
    onApprove: (Boolean) -> Unit,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "${action.memberId} · ${action.kind.replaceFirstChar { it.uppercase() }}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            val detail = action.command ?: action.description ?: action.error
            if (!detail.isNullOrBlank()) {
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (action.kind) {
                    "approval" -> {
                        Button(onClick = { onApprove(true) }) { Text(localizedString("Allow once")) }
                        OutlinedButton(onClick = { onApprove(false) }) { Text(localizedString("Deny")) }
                    }
                    "retry" -> {
                        Button(onClick = onRetry) { Text(localizedString("Retry")) }
                    }
                    "discard" -> {
                        OutlinedButton(onClick = onDiscard) { Text(localizedString("Discard")) }
                    }
                }
            }
        }
    }
}
