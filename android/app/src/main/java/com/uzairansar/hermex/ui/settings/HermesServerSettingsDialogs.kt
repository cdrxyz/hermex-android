package com.uzairansar.hermex.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.network.hermes.HermesConnectedApp
import com.uzairansar.hermex.core.network.hermes.HermesEnvEntry
import com.uzairansar.hermex.core.network.hermes.HermesMigratePlan
import com.uzairansar.hermex.core.network.hermes.HermesPluginSummary
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.core.network.hermes.HermesUpdateStatusResponse
import com.uzairansar.hermex.data.preferences.AppearancePreferences
import com.uzairansar.hermex.data.preferences.HermexAccentSwatch
import com.uzairansar.hermex.data.preferences.HermexColorTheme
import com.uzairansar.hermex.data.preferences.HermexFontChoice
import com.uzairansar.hermex.data.preferences.ThinkingSliderLook
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Direct Hermes Server Management & iOS v1.6–v2.6 Settings Dialogs:
 * - Appearance customization (7 light/dark themes, 8 accents, font, text scale, code font, 15 Thinking looks, Prompt Cache, App Lock)
 * - Hermes Server Update + Blocking Work (Cancel / Force Restart)
 * - API Keys & Environment (`/api/env`)
 * - Plugins & Marketplace (`/api/plugins`)
 * - Connected Apps (`/api/connected-apps`)
 * - Multiplex "Serve Every Profile" helper
 * - Diagnostics & Sanitized Support Details
 * - Move to Hermes guided migration sheet
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppearanceCustomizationDialog(
    current: AppearancePreferences,
    onUpdate: (AppearancePreferences) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(current) { mutableStateOf(current) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Appearance & Security")) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(localizedString("Light Theme Palette"), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    HermexColorTheme.entries.forEach { theme ->
                        FilterChip(
                            selected = draft.lightTheme == theme,
                            onClick = { draft = draft.copy(lightTheme = theme); onUpdate(draft) },
                            label = { Text(theme.displayName) },
                        )
                    }
                }

                Text(localizedString("Dark Theme Palette"), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    HermexColorTheme.entries.forEach { theme ->
                        FilterChip(
                            selected = draft.darkTheme == theme,
                            onClick = { draft = draft.copy(darkTheme = theme); onUpdate(draft) },
                            label = { Text(theme.displayName) },
                        )
                    }
                }

                Text(localizedString("Accent Color"), style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HermexAccentSwatch.entries.forEach { swatch ->
                        val selected = draft.accent == swatch
                        Surface(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .clickable { draft = draft.copy(accent = swatch); onUpdate(draft) },
                            shape = CircleShape,
                            color = swatch.color(isDark = false),
                            border = BorderStroke(
                                if (selected) 3.dp else 1.dp,
                                if (selected) MaterialTheme.colorScheme.onSurface else Color.Gray.copy(alpha = 0.5f),
                            ),
                        ) {}
                    }
                }

                HorizontalDivider()
                Text(localizedString("Font Family"), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HermexFontChoice.entries.forEach { font ->
                        FilterChip(
                            selected = draft.fontChoice == font,
                            onClick = { draft = draft.copy(fontChoice = font); onUpdate(draft) },
                            label = { Text(font.displayName) },
                        )
                    }
                }

                Text(
                    "Text Size: ${(draft.clampedTextScale() * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(
                    value = draft.clampedTextScale(),
                    onValueChange = { next ->
                        draft = draft.copy(textScale = next)
                        onUpdate(draft)
                    },
                    valueRange = 0.85f..1.35f,
                    steps = 9,
                )

                Text(
                    "Code Font Size: ${draft.clampedCodeFontSizeSp()}sp",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(
                    value = draft.clampedCodeFontSizeSp().toFloat(),
                    onValueChange = { next ->
                        draft = draft.copy(codeFontSizeSp = next.toInt())
                        onUpdate(draft)
                    },
                    valueRange = 10f..20f,
                    steps = 9,
                )

                HorizontalDivider()
                Text(localizedString("Thinking Slider Look"), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ThinkingSliderLook.entries.forEach { look ->
                        FilterChip(
                            selected = draft.thinkingSliderLook == look,
                            onClick = { draft = draft.copy(thinkingSliderLook = look); onUpdate(draft) },
                            label = { Text(look.displayName) },
                        )
                    }
                }

                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(localizedString("Prompt Cache Timer"), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            localizedString("Show warm/cold prompt cache countdown in chat."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = draft.showPromptCacheTimer,
                        onCheckedChange = { next -> draft = draft.copy(showPromptCacheTimer = next); onUpdate(draft) },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(localizedString("App Lock"), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            localizedString("Require screen lock after 60s in background and shield app switcher."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = draft.appLockEnabled,
                        onCheckedChange = { next -> draft = draft.copy(appLockEnabled = next); onUpdate(draft) },
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}

@Composable
fun HermesServerToolsDialog(
    hermesSession: HermesServerSession,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var activeSubDialog by remember { mutableStateOf<String?>(null) }
    var multiplexNotice by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Direct Hermes Server")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Host: ${hermesSession.serverId}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = { activeSubDialog = "update" }, modifier = Modifier.fillMaxWidth()) {
                    Text(localizedString("Hermes Update & Active Work"))
                }
                OutlinedButton(onClick = { activeSubDialog = "env" }, modifier = Modifier.fillMaxWidth()) {
                    Text(localizedString("API Keys & Environment"))
                }
                OutlinedButton(onClick = { activeSubDialog = "plugins" }, modifier = Modifier.fillMaxWidth()) {
                    Text(localizedString("Plugins & Marketplace"))
                }
                OutlinedButton(onClick = { activeSubDialog = "apps" }, modifier = Modifier.fillMaxWidth()) {
                    Text(localizedString("Connected Apps"))
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            multiplexNotice = runCatching {
                                val plan = hermesSession.multiplex.migrationPlan()
                                if (plan.alreadyMultiplexed) {
                                    "Already serving all profiles (${plan.liveServed.joinToString(", ")})."
                                } else if (plan.blockers.isNotEmpty()) {
                                    "Blockers: ${plan.blockers.joinToString("; ")}"
                                } else {
                                    val ok = hermesSession.multiplex.runMigration()
                                    if (ok) "Multiplex enabled for all profiles." else "Migration did not complete."
                                }
                            }.getOrElse { it.message ?: "Could not enable profile multiplexing." }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(localizedString("Serve Every Profile (Multiplex)"))
                }
                OutlinedButton(onClick = { activeSubDialog = "migrate" }, modifier = Modifier.fillMaxWidth()) {
                    Text(localizedString("Move to Hermes Guide"))
                }
                OutlinedButton(
                    onClick = {
                        val details = buildSanitizedSupportDetails(hermesSession)
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Hermex Support Details", details))
                        Toast.makeText(context, "Copied sanitized diagnostics", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(localizedString("Copy Sanitized Support Details"))
                }
                multiplexNotice?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )

    when (activeSubDialog) {
        "update" -> HermesServerUpdateDialog(hermesSession) { activeSubDialog = null }
        "env" -> HermesApiKeysDialog(hermesSession) { activeSubDialog = null }
        "plugins" -> HermesPluginsDialog(hermesSession) { activeSubDialog = null }
        "apps" -> HermesConnectedAppsDialog(hermesSession) { activeSubDialog = null }
        "migrate" -> MoveToHermesDialog(hermesSession) { activeSubDialog = null }
    }
}

@Composable
private fun HermesServerUpdateDialog(
    hermesSession: HermesServerSession,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<HermesUpdateStatusResponse?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(hermesSession.serverId) {
        while (isActive) {
            runCatching { hermesSession.updates.pollStatus() }
                .onSuccess { status = it; error = null }
                .onFailure { error = it.message }
            loading = false
            delay(3_000L)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Hermes Update")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                status?.let { s ->
                    Text(
                        when {
                            s.waitingForIdle -> "Waiting for ${s.activeWork.size} active task(s) to finish…"
                            s.running -> "Updating Hermes…"
                            s.exitCode == 0 -> "Update complete."
                            else -> "Ready to check for updates."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (s.activeWork.isNotEmpty()) {
                        s.activeWork.forEach { work ->
                            Text(
                                "• ${work.title ?: work.kind} (${work.profile ?: "default"})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (s.canCancel && !s.cancelling) {
                                OutlinedButton(onClick = {
                                    scope.launch { runCatching { hermesSession.updates.cancelUpdate(s.actionId) } }
                                }) {
                                    Text(localizedString("Cancel"))
                                }
                            }
                            Button(onClick = {
                                scope.launch { runCatching { hermesSession.updates.startUpdate(escalate = true, actionId = s.actionId) } }
                            }) {
                                Text(localizedString("Force Restart"))
                            }
                        }
                    }
                    if (s.lines.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
                        ) {
                            Text(
                                s.lines.takeLast(30).joinToString("\n"),
                                modifier = Modifier.padding(8.dp).verticalScroll(rememberScrollState()),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            )
                        }
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                enabled = status?.running != true,
                onClick = {
                    scope.launch {
                        runCatching { hermesSession.updates.startUpdate() }
                            .onFailure { error = it.message }
                    }
                },
            ) {
                Text(localizedString("Update Now"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}

@Composable
private fun HermesApiKeysDialog(
    hermesSession: HermesServerSession,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<HermesEnvEntry>>(emptyList()) }
    var editingKey by remember { mutableStateOf("") }
    var editingValue by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(hermesSession.serverId) {
        runCatching { hermesSession.env.listEnv() }
            .onSuccess { entries = it }
            .onFailure { message = it.message }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("API Keys & Environment")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                OutlinedTextField(
                    value = editingKey,
                    onValueChange = { editingKey = it.uppercase() },
                    label = { Text(localizedString("Variable Name (e.g. OPENAI_API_KEY)")) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = editingValue,
                    onValueChange = { editingValue = it },
                    label = { Text(localizedString("Secret Value")) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Button(
                    enabled = editingKey.isNotBlank() && editingValue.isNotBlank(),
                    onClick = {
                        scope.launch {
                            runCatching { hermesSession.env.setEnv(editingKey.trim(), editingValue) }
                                .onSuccess {
                                    message = "Saved ${editingKey.trim()}."
                                    editingValue = ""
                                    entries = runCatching { hermesSession.env.listEnv() }.getOrDefault(entries)
                                }
                                .onFailure { message = it.message }
                        }
                    },
                ) {
                    Text(localizedString("Save"))
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                HorizontalDivider()
                LazyColumn(modifier = Modifier.heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(entries, key = { it.key }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { editingKey = item.key }
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.key, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                                Text(
                                    if (item.isSet) item.redactedValue ?: "Configured" else "Not set",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (item.isSet) {
                                TextButton(onClick = {
                                    scope.launch {
                                        runCatching { hermesSession.env.deleteEnv(item.key) }
                                        entries = runCatching { hermesSession.env.listEnv() }.getOrDefault(entries)
                                    }
                                }) {
                                    Text(localizedString("Delete"))
                                }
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

@Composable
private fun HermesPluginsDialog(
    hermesSession: HermesServerSession,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var plugins by remember { mutableStateOf<List<HermesPluginSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(hermesSession.serverId) {
        runCatching { hermesSession.plugins.listInstalled() }
            .onSuccess { plugins = it }
            .onFailure { error = it.message }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Plugins")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loading) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                if (!loading && plugins.isEmpty()) {
                    Text(localizedString("No plugins reported by this host."), style = MaterialTheme.typography.bodySmall)
                }
                LazyColumn(modifier = Modifier.heightIn(max = 280.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(plugins, key = { it.name }) { plugin ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(plugin.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                plugin.description?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Switch(
                                checked = plugin.enabled,
                                onCheckedChange = { next ->
                                    scope.launch {
                                        runCatching { hermesSession.plugins.setEnabled(plugin.name, next) }
                                        plugins = runCatching { hermesSession.plugins.listInstalled() }.getOrDefault(plugins)
                                    }
                                },
                            )
                        }
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}

@Composable
private fun HermesConnectedAppsDialog(
    hermesSession: HermesServerSession,
    onDismiss: () -> Unit,
) {
    var apps by remember { mutableStateOf<List<HermesConnectedApp>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(hermesSession.serverId) {
        runCatching { hermesSession.connectedApps.listApps() }
            .onSuccess { apps = it }
            .onFailure { error = it.message }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Connected Apps")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loading) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                if (!loading && apps.isEmpty()) {
                    Text(localizedString("No connected external apps configured."), style = MaterialTheme.typography.bodySmall)
                }
                apps.forEach { app ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(app.name.ifBlank { app.slug.ifBlank { app.id } }, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (app.connected) "Connected" else "Disconnected",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (app.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}

@Composable
fun MoveToHermesDialog(
    hermesSession: HermesServerSession?,
    onDismiss: () -> Unit,
) {
    val steps = remember {
        listOf(
            "1. Upgrade hermes-agent on your host to 0.21.3 or newer (`hermes update`).",
            "2. Start the built-in Hermes Webapp / Gateway (`hermes serve` on default port 9119, or enable Gateway Webapp in Hermes Desktop).",
            "3. In Hermex Settings -> Add Server, enter your Hermes host address directly (no hermes-webui required).",
            "4. Sign in with Password, Open LAN, or Browser PKCE sign-in, then optionally remove the legacy WebUI server entry.",
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Move to Direct Hermes")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    localizedString("Direct Hermes unlocks Bot Mode, Group Bot Rooms, Bot Screen, live WebSocket JSON-RPC streaming, and multi-profile workspaces without hermes-webui."),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (hermesSession != null) {
                    Text(
                        "You are already connected directly to ${hermesSession.serverId}.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                steps.forEach { step ->
                    Text(step, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}

internal fun buildSanitizedSupportDetails(hermesSession: HermesServerSession): String {
    val topology = hermesSession.connection.topology
    return buildString {
        appendLine("Hermex Android Diagnostics (Sanitized)")
        appendLine("Server: ${hermesSession.serverId.replace(Regex("https?://[^/]+"), "<redacted-host>")}")
        appendLine("Kind: Direct Hermes")
        appendLine("Gateway Kind: ${topology?.gatewayKind ?: "unknown"}")
        appendLine("Hermes Version: ${topology?.version ?: "unknown"}")
        appendLine("Canonical Protocol: ${hermesSession.pool.shared().speaksCanonicalProtocol}")
        appendLine("Per-Profile Sockets: ${topology?.usesPerProfileSockets ?: false}")
    }
}
