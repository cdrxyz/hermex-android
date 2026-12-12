package com.uzairansar.hermex.ui.bots

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.network.bots.BotProfile
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.ui.localization.localizedString

enum class HermesHomeTab {
    BOTS,
    SESSIONS,
}

/**
 * Unified Direct Hermes home shell combining the **Bots** inbox and **Sessions** list
 * behind a clean bottom tab switcher, plus a live cross-chat `"<bot> needs you"` banner
 * whenever a background bot waits for approval or clarification.
 */
@Composable
fun HermesHomeShell(
    hermesSession: HermesServerSession,
    initialTab: HermesHomeTab = HermesHomeTab.BOTS,
    onOpenBotChat: (profileName: String) -> Unit,
    onOpenBotRoom: (roomId: String) -> Unit,
    onOpenBotScreen: (profileName: String) -> Unit,
    onOpenPanels: () -> Unit,
    onOpenSettings: () -> Unit,
    sessionsContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    var activeTab by rememberSaveable(hermesSession.serverId, initialTab) { mutableStateOf(initialTab) }
    var attentionBot by rememberSaveable(hermesSession.serverId) { mutableStateOf<String?>(null) }
    var attentionBotName by rememberSaveable(hermesSession.serverId) { mutableStateOf<String?>(null) }

    Column(modifier = modifier.fillMaxSize()) {
        if (attentionBot != null && attentionBotName != null) {
            val targetId = attentionBot!!
            val targetName = attentionBotName!!
            Surface(
                color = Color(0xFF4A3500),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenBotChat(targetId) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "$targetName needs you",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color(0xFFFFE082),
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(onClick = { onOpenBotChat(targetId) }) {
                        Text(localizedString("Open"), color = Color(0xFFFFE082))
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (activeTab) {
                HermesHomeTab.BOTS -> BotsInboxRoute(
                    hermesSession = hermesSession,
                    onOpenBotChat = onOpenBotChat,
                    onOpenBotRoom = onOpenBotRoom,
                    onOpenBotScreen = onOpenBotScreen,
                    onOpenPanels = onOpenPanels,
                    onOpenSettings = onOpenSettings,
                    onAttentionBotDetected = { bot: BotProfile? ->
                        attentionBot = bot?.id
                        attentionBotName = bot?.displayName
                    },
                )
                HermesHomeTab.SESSIONS -> sessionsContent()
            }
        }

        HorizontalDivider()
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HermesHomeTabChip(
                    label = "Bots",
                    selected = activeTab == HermesHomeTab.BOTS,
                    onClick = { activeTab = HermesHomeTab.BOTS },
                    modifier = Modifier.weight(1f),
                )
                HermesHomeTabChip(
                    label = localizedString("Sessions"),
                    selected = activeTab == HermesHomeTab.SESSIONS,
                    onClick = { activeTab = HermesHomeTab.SESSIONS },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HermesHomeTabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        },
    ) {
        Box(
            modifier = Modifier.padding(vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}
