package com.uzairansar.hermex.ui.bots

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.R
import com.uzairansar.hermex.core.network.bots.BotLiveStatus
import com.uzairansar.hermex.core.network.bots.BotMentions
import com.uzairansar.hermex.core.network.bots.BotProfile
import com.uzairansar.hermex.core.network.hermes.HermesAttachPhase
import com.uzairansar.hermex.core.network.hermes.HermesConversationTarget
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.ui.chat.ChatUxPolicies
import com.uzairansar.hermex.ui.chat.ContextBreakdownDialog
import com.uzairansar.hermex.ui.chat.MarkdownText
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.launch

/**
 * Direct Hermes canonical Bot Chat screen (`BotChatRoute`).
 *
 * Uses [HermesConversationTarget.CanonicalBotChat] so it seamlessly shares the exact
 * canonical `"Bot Chat"` conversation with Hermes Desktop, including live reasoning/tools,
 * `@` teammate mentions, inline Bot Screen card, blocking prompts, queued prompts, and
 * delegated subagent worker controls.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotChatRoute(
    profileName: String,
    hermesSession: HermesServerSession,
    onBack: () -> Unit,
    onOpenScreen: (profileName: String, autoTakeOver: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val engine = remember(hermesSession.serverId, profileName) {
        hermesSession.createConversation(HermesConversationTarget.CanonicalBotChat(profileName))
    }
    val state by engine.state.collectAsState()
    var roster by remember { mutableStateOf<List<BotProfile>>(emptyList()) }
    var bot by remember { mutableStateOf<BotProfile?>(null) }
    var composerText by remember { mutableStateOf("") }
    var lastSentText by remember { mutableStateOf<String?>(null) }
    var showWorkersDialog by remember { mutableStateOf(false) }
    var showEditSheet by remember { mutableStateOf(false) }
    var showContextDialog by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(engine) {
        launch {
            runCatching {
                val snap = hermesSession.bots.loadRoster()
                roster = snap.bots
                bot = snap.bots.firstOrNull { it.id == profileName }
            }
        }
        runCatching { engine.attach() }.onFailure { err ->
            actionError = err.message ?: "Could not attach to bot chat."
        }
    }

    DisposableEffect(engine) {
        onDispose { engine.detach() }
    }

    LaunchedEffect(state.messages.size, state.streamingText.length, state.liveTools.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1)
        }
    }

    val mentionQuery = remember(composerText) { BotMentions.extractActiveQuery(composerText) }
    val mentionMatches = remember(mentionQuery, roster, profileName) {
        if (mentionQuery == null) {
            emptyList()
        } else {
            BotMentions.autocomplete(
                query = mentionQuery,
                roster = roster,
                activeBotId = profileName,
            )
        }
    }

    val liveStatus = when {
        state.activeBlockingPrompt != null || state.pendingConnection != null -> BotLiveStatus.WAITING
        state.isRunning -> BotLiveStatus.WORKING
        else -> BotLiveStatus.IDLE
    }

    val displayBot = bot ?: BotProfile(
        id = profileName,
        isDefault = profileName == "default",
        displayName = if (profileName == "default") "Hermes" else profileName,
        liveStatus = liveStatus,
    )

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hermex_chevron_left),
                            contentDescription = localizedString("Back"),
                        )
                    }
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.clickable { showEditSheet = true },
                    ) {
                        BotAvatarView(
                            bot = displayBot.copy(liveStatus = liveStatus),
                            size = 34.dp,
                            showStatusRing = true,
                        )
                        Column {
                            Text(
                                text = displayBot.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = when {
                                    state.phase == HermesAttachPhase.ATTACHING -> "Connecting…"
                                    state.phase == HermesAttachPhase.RECOVERING -> "Reconnecting…"
                                    state.isCompacting -> "Compacting context…"
                                    liveStatus == BotLiveStatus.WAITING -> "Needs your reply"
                                    liveStatus == BotLiveStatus.WORKING -> "Working…"
                                    else -> state.model ?: displayBot.model ?: "@${displayBot.id}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (liveStatus == BotLiveStatus.WAITING) {
                                    Color(0xFFF59E0B)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    if (state.subagents.isNotEmpty()) {
                        TextButton(onClick = { showWorkersDialog = true }) {
                            Text("Workers (${state.subagents.size})")
                        }
                    }
                    state.contextWindow?.let { cw ->
                        val pct = ((cw.percentage ?: 0.0).toInt()).coerceIn(0, 100)
                        TextButton(onClick = {
                            scope.launch { runCatching { engine.loadContextBreakdown() } }
                            showContextDialog = true
                        }) {
                            Text("$pct%")
                        }
                    }
                    TextButton(onClick = { onOpenScreen(profileName, false) }) {
                        Text(localizedString("Screen"))
                    }
                    IconButton(onClick = { showEditSheet = true }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hermex_tools_wrench),
                            contentDescription = "Bot settings",
                        )
                    }
                },
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                if (mentionMatches.isNotEmpty()) {
                    HorizontalDivider()
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                    ) {
                        items(mentionMatches, key = { it.handle }) { candidate ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        composerText = BotMentions.applyCompletion(composerText, candidate.handle)
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "@${candidate.handle}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    candidate.bot.displayName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = composerText,
                        onValueChange = { composerText = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Message ${displayBot.displayName} (@ to mention)…") },
                        maxLines = 5,
                        shape = RoundedCornerShape(18.dp),
                    )
                    if (state.isRunning && composerText.isBlank()) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    runCatching { engine.stop(holdQueue = true) }
                                        .onFailure { actionError = it.message }
                                }
                            },
                        ) {
                            Text(localizedString("Stop"))
                        }
                    } else {
                        Button(
                            enabled = composerText.isNotBlank() && !state.followedReplacedBotChat,
                            onClick = {
                                val raw = composerText.trim()
                                val annotated = BotMentions.annotatePrompt(raw, roster, profileName)
                                composerText = ""
                                lastSentText = raw
                                scope.launch {
                                    runCatching {
                                        if (state.isRunning) {
                                            engine.steer(annotated)
                                        } else {
                                            engine.sendPrompt(annotated, titlePreview = raw.take(80))
                                        }
                                    }.onFailure { err ->
                                        actionError = err.message ?: "Failed to send message."
                                    }
                                }
                            },
                        ) {
                            Text(if (state.isRunning) "Steer" else localizedString("Send"))
                        }
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.followedReplacedBotChat) {
                item(key = "replaced-notice") {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                localizedString("This bot's main chat was replaced on another device. Tap Continue to write here."),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = { engine.acknowledgeReplacedBotChatNotice() }) {
                                Text(localizedString("Continue"))
                            }
                        }
                    }
                }
            }

            if (actionError != null || state.errorMessage != null) {
                item(key = "error-banner") {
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
                                actionError ?: state.errorMessage.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                actionError = null
                                scope.launch { runCatching { engine.attach() } }
                            }) {
                                Text(localizedString("Retry"))
                            }
                        }
                    }
                }
            }

            if (state.hostNotices.isNotEmpty()) {
                item(key = "host-notices") {
                    HermesHostNoticesBar(notices = state.hostNotices)
                }
            }

            if (state.phase == HermesAttachPhase.ATTACHING && state.messages.isEmpty()) {
                item(key = "loading") {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp)
                    }
                }
            }

            if (state.messages.isEmpty() && state.phase == HermesAttachPhase.CONNECTED) {
                item(key = "empty-bot") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        BotAvatarView(bot = displayBot, size = 64.dp, showStatusRing = false)
                        Text(displayBot.displayName, style = MaterialTheme.typography.titleLarge)
                        if (displayBot.description.isNotBlank()) {
                            Text(
                                displayBot.description,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            items(
                items = state.messages,
                key = { msg -> msg.id ?: "${msg.role}-${msg.timestamp}-${msg.content.hashCode()}" },
            ) { msg ->
                val isUser = msg.role == "user"
                val rawContent = msg.content.orEmpty()
                val shownText = remember(rawContent, isUser) {
                    if (isUser) BotMentions.displayText(rawContent) else rawContent
                }
                val tools = msg.toolCalls.orEmpty()
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    if (!isUser && tools.isNotEmpty()) {
                        val summary = remember(tools) {
                            ChatUxPolicies.summarizeToolCalls(tools)
                                .ifBlank { "Used ${tools.size} tool${if (tools.size == 1) "" else "s"}" }
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            modifier = Modifier.padding(bottom = 4.dp),
                        ) {
                            Text(
                                summary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    val foldable = isUser && ChatUxPolicies.shouldFoldUserMessage(shownText)
                    var userExpanded by remember(msg.id, shownText.length) { mutableStateOf(false) }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isUser) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        modifier = Modifier.widthIn(max = 340.dp),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                            if (isUser) {
                                Text(
                                    text = shownText.ifBlank { "…" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = if (foldable && !userExpanded) {
                                        ChatUxPolicies.LONG_USER_MESSAGE_COLLAPSED_LINES
                                    } else {
                                        Int.MAX_VALUE
                                    },
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                if (foldable) {
                                    TextButton(onClick = { userExpanded = !userExpanded }) {
                                        Text(if (userExpanded) "Show less" else "Show more")
                                    }
                                }
                            } else {
                                MarkdownText(
                                    markdown = shownText.ifBlank { "…" },
                                    isStreaming = false,
                                )
                            }
                        }
                    }
                }
            }

            if (state.streamingReasoning.isNotBlank() || state.liveTools.isNotEmpty() || state.streamingText.isNotBlank()) {
                item(key = "live-turn") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.streamingReasoning.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            ) {
                                Text(
                                    state.streamingReasoning.takeLast(500),
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (state.liveTools.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    state.liveTools.takeLast(6).forEach { tool ->
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (tool.isRunning) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(12.dp),
                                                    strokeWidth = 1.5.dp,
                                                )
                                            }
                                            Text(
                                                text = tool.name + (tool.durationSeconds?.let { " (${String.format("%.1fs", it)})" } ?: ""),
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                color = if (tool.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (state.streamingText.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.widthIn(max = 340.dp),
                            ) {
                                Text(
                                    state.streamingText,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            }

            if (state.screenUseActive) {
                item(key = "bot-screen-card") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "${displayBot.displayName} is using a screen",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    localizedString("Watch live or take over pointer & keyboard"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { onOpenScreen(profileName, false) }) {
                                    Text(localizedString("Open"))
                                }
                                Button(onClick = { onOpenScreen(profileName, true) }) {
                                    Text(localizedString("Take Over"))
                                }
                            }
                        }
                    }
                }
            }

            state.activeBlockingPrompt?.let { prompt ->
                item(key = "blocking-${prompt.requestId}") {
                    HermesBlockingPromptCard(
                        prompt = prompt,
                        onAnswerApproval = { p, choice -> scope.launch { runCatching { engine.answerApproval(p, choice) } } },
                        onEnableYolo = { p -> scope.launch { runCatching { engine.enableYoloAndApprove(p) } } },
                        onAnswerClarifySingle = { p, ans -> scope.launch { runCatching { engine.answerClarifySingle(p, ans) } } },
                        onAnswerClarifyBatch = { p, qid, ans -> scope.launch { runCatching { engine.answerClarifyBatchQuestion(p, qid, ans) } } },
                        onSkipClarify = { p -> scope.launch { runCatching { engine.skipClarify(p) } } },
                        onAnswerCredential = { p, value -> scope.launch { runCatching { engine.answerCredential(p, value) } } },
                        onAnswerVaultSaveLogin = { p, id, pw -> scope.launch { runCatching { engine.answerVaultSaveLogin(p, id, pw) } } },
                    )
                }
            }

            state.pendingConnection?.let { op ->
                item(key = "connection-${op.opId}") {
                    HermesConnectionOperationCard(
                        operation = op,
                        onApproveTarget = { opId, target, env ->
                            scope.launch { runCatching { engine.respondConnectionTarget(opId, target, approved = true, env = env) } }
                        },
                        onSkipTarget = { opId, target ->
                            scope.launch { runCatching { engine.respondConnectionTarget(opId, target, approved = false) } }
                        },
                        onContinueWithout = { opId ->
                            scope.launch { runCatching { engine.continueWithoutConnection(opId) } }
                        },
                    )
                }
            }

            if (state.pendingAdmissions.isNotEmpty() || state.queueHeld) {
                item(key = "queued-admissions") {
                    HermesQueuedPromptsPanel(
                        admissions = state.pendingAdmissions,
                        queueHeld = state.queueHeld,
                        onEdit = { id, txt -> scope.launch { runCatching { engine.replaceQueuedPrompt(id, txt) } } },
                        onSteer = { id -> scope.launch { runCatching { engine.steerQueuedPrompt(id) } } },
                        onCancel = { id -> scope.launch { runCatching { engine.cancelQueuedPrompt(id) } } },
                        onResumeQueue = { scope.launch { runCatching { engine.resumeHeldQueue() } } },
                    )
                }
            }

            state.lastTurnOutcome?.let { outcome ->
                if (outcome.status == "error" || !outcome.warning.isNullOrBlank()) {
                    item(key = "turn-outcome") {
                        HermesTurnOutcomeBanner(
                            outcome = outcome,
                            onRetry = lastSentText?.let { retryText ->
                                {
                                    scope.launch {
                                        runCatching { engine.sendPrompt(BotMentions.annotatePrompt(retryText, roster, profileName)) }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (showContextDialog) {
        val breakdown = state.contextBreakdown ?: com.uzairansar.hermex.core.network.hermes.HermesContextBreakdown(
            contextUsed = state.contextWindow?.tokensUsed,
            contextMax = state.contextWindow?.contextLength,
        )
        ContextBreakdownDialog(
            breakdown = breakdown,
            promptCacheStatus = ChatUxPolicies.evaluatePromptCache(state.promptCacheWarmUntilEpochSeconds),
            onDismiss = { showContextDialog = false },
        )
    }

    if (showWorkersDialog) {
        HermesSubagentsDialog(
            subagents = state.subagents,
            onLoadTail = { id -> engine.subagentTail(id) },
            onSteer = { id, text -> scope.launch { runCatching { engine.steerSubagent(id, text) } } },
            onInterrupt = { id -> scope.launch { runCatching { engine.interruptSubagent(id) } } },
            onDismiss = { showWorkersDialog = false },
        )
    }

    if (showEditSheet) {
        BotProfileEditorDialog(
            bot = displayBot,
            hermesSession = hermesSession,
            onSaved = {
                showEditSheet = false
                scope.launch {
                    runCatching {
                        val snap = hermesSession.bots.loadRoster()
                        roster = snap.bots
                        bot = snap.bots.firstOrNull { it.id == profileName }
                    }
                }
            },
            onDeleted = {
                showEditSheet = false
                onBack()
            },
            onDismiss = { showEditSheet = false },
        )
    }
}
