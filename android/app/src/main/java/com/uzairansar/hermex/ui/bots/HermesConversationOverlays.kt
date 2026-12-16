package com.uzairansar.hermex.ui.bots

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.network.hermes.HermesBlockingPrompt
import com.uzairansar.hermex.core.network.hermes.HermesConnectionOperation
import com.uzairansar.hermex.core.network.hermes.HermesHostNotice
import com.uzairansar.hermex.core.network.hermes.HermesPendingAdmission
import com.uzairansar.hermex.core.network.hermes.HermesSubagentInfo
import com.uzairansar.hermex.core.network.hermes.HermesTurnOutcome
import com.uzairansar.hermex.ui.localization.localizedString

/**
 * Reusable Direct Hermes conversation overlays (Blocking Prompts, Connection Operations,
 * Queued Admissions + Held Queue Resume, Host Notices, Turn Outcome errors, and Delegated Workers).
 * Shared between `ChatRoute` (session and canonical bot-chat modes) and `BotRoomRoute`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HermesBlockingPromptCard(
    prompt: HermesBlockingPrompt,
    onAnswerApproval: (HermesBlockingPrompt.Approval, String) -> Unit,
    onEnableYolo: (HermesBlockingPrompt.Approval) -> Unit,
    onAnswerClarifySingle: (HermesBlockingPrompt.Clarify, String) -> Unit,
    onAnswerClarifyBatch: (HermesBlockingPrompt.Clarify, String, String) -> Unit,
    onSkipClarify: (HermesBlockingPrompt.Clarify) -> Unit,
    onAnswerCredential: (HermesBlockingPrompt.Credential, String) -> Unit,
    onAnswerVaultSaveLogin: (HermesBlockingPrompt.Credential, String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (prompt) {
                is HermesBlockingPrompt.Approval -> {
                    val title = when (prompt.kind) {
                        "access" -> "Sandbox folder access"
                        "network" -> "Sandbox website access"
                        else -> localizedString("Approval Required")
                    }
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    prompt.description?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    val detailLine = when (prompt.kind) {
                        "access" -> listOfNotNull(prompt.path, prompt.access?.let { "($it)" }).joinToString(" ")
                        "network" -> prompt.host ?: prompt.label
                        else -> prompt.command ?: prompt.toolName
                    }
                    if (!detailLine.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                        ) {
                            Text(
                                text = detailLine,
                                modifier = Modifier.fillMaxWidth().padding(8.dp),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        prompt.effectiveChoices.forEach { choice ->
                            val label = when (choice) {
                                "once" -> localizedString("Allow Once")
                                "session" -> localizedString("Allow Session")
                                "always" -> localizedString("Always Allow")
                                "deny" -> localizedString("Deny")
                                else -> choice
                            }
                            if (choice == "deny") {
                                OutlinedButton(onClick = { onAnswerApproval(prompt, choice) }) {
                                    Text(label)
                                }
                            } else {
                                Button(onClick = { onAnswerApproval(prompt, choice) }) {
                                    Text(label)
                                }
                            }
                        }
                        if (!prompt.isSandboxApproval) {
                            TextButton(onClick = { onEnableYolo(prompt) }) {
                                Text(localizedString("YOLO (Session)"))
                            }
                        }
                    }
                }

                is HermesBlockingPrompt.Clarify -> {
                    Text(
                        localizedString("Clarification Needed"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (!prompt.isBatch) {
                        var answerText by remember(prompt.requestId) { mutableStateOf("") }
                        val selectedMulti = remember(prompt.requestId) { mutableStateMapOf<String, Boolean>() }
                        prompt.question?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        if (prompt.choices.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                prompt.choices.forEach { option ->
                                    if (prompt.multiSelect) {
                                        val checked = selectedMulti[option] == true
                                        FilterChip(
                                            selected = checked,
                                            onClick = { selectedMulti[option] = !checked },
                                            label = { Text(option) },
                                        )
                                    } else {
                                        OutlinedButton(onClick = { onAnswerClarifySingle(prompt, option) }) {
                                            Text(option)
                                        }
                                    }
                                }
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = answerText,
                                onValueChange = { answerText = it },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text(localizedString("Type an answer…")) },
                                singleLine = true,
                            )
                            Button(
                                onClick = {
                                    val combined = if (prompt.multiSelect) {
                                        val picked = selectedMulti.filterValues { it }.keys.toMutableList()
                                        if (answerText.isNotBlank()) picked += answerText.trim()
                                        picked.joinToString(", ")
                                    } else {
                                        answerText.trim()
                                    }
                                    onAnswerClarifySingle(prompt, combined)
                                },
                            ) {
                                Text(localizedString("Send"))
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { onSkipClarify(prompt) }) {
                                Text(localizedString("Skip"))
                            }
                        }
                    } else {
                        val activeQ = prompt.questions.firstOrNull { it.lockedAnswer == null }
                        val answeredCount = prompt.questions.count { it.lockedAnswer != null }
                        Text(
                            "Question ${answeredCount + 1} of ${prompt.questions.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (activeQ != null) {
                            var answerText by remember(activeQ.qid) { mutableStateOf("") }
                            val selectedMulti = remember(activeQ.qid) { mutableStateMapOf<String, Boolean>() }
                            Text(activeQ.question, style = MaterialTheme.typography.bodyMedium)
                            if (activeQ.choices.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    activeQ.choices.forEach { option ->
                                        if (activeQ.multiSelect) {
                                            val checked = selectedMulti[option] == true
                                            FilterChip(
                                                selected = checked,
                                                onClick = { selectedMulti[option] = !checked },
                                                label = { Text(option) },
                                            )
                                        } else {
                                            OutlinedButton(
                                                onClick = { onAnswerClarifyBatch(prompt, activeQ.qid, option) },
                                            ) {
                                                Text(option)
                                            }
                                        }
                                    }
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = answerText,
                                    onValueChange = { answerText = it },
                                    modifier = Modifier.weight(1f),
                                    placeholder = { Text(localizedString("Type an answer…")) },
                                    singleLine = true,
                                )
                                Button(
                                    onClick = {
                                        val combined = if (activeQ.multiSelect) {
                                            val picked = selectedMulti.filterValues { it }.keys.toMutableList()
                                            if (answerText.isNotBlank()) picked += answerText.trim()
                                            picked.joinToString(", ")
                                        } else {
                                            answerText.trim()
                                        }
                                        onAnswerClarifyBatch(prompt, activeQ.qid, combined)
                                    },
                                ) {
                                    Text(localizedString("Next"))
                                }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { onSkipClarify(prompt) }) {
                                    Text(localizedString("Skip remaining"))
                                }
                            }
                        }
                    }
                }

                is HermesBlockingPrompt.Credential -> {
                    val isSaveLogin = prompt.method == "vault.save_login"
                    val isOtp = prompt.method == "vault.code"
                    val title = when (prompt.method) {
                        "sudo" -> "Sudo password required"
                        "secret" -> "Secret required: ${prompt.envVar ?: "credential"}"
                        "vault.unlock_prompt" -> "Unlock ${prompt.displayName ?: prompt.backend ?: "Vault"}"
                        "vault.save_login" -> "Save login for ${prompt.site ?: prompt.origin ?: "site"}"
                        "vault.code" -> "Verification code for ${prompt.site ?: prompt.origin ?: "login"}"
                        else -> "Credential required"
                    }
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    prompt.prompt?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    prompt.hint?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (isSaveLogin) {
                        var identifier by remember(prompt.requestId) { mutableStateOf("") }
                        var password by remember(prompt.requestId) { mutableStateOf("") }
                        OutlinedTextField(
                            value = identifier,
                            onValueChange = { identifier = it },
                            label = { Text(localizedString("Username or Email")) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text(localizedString("Password")) },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = identifier.isNotBlank() && password.isNotBlank(),
                                onClick = { onAnswerVaultSaveLogin(prompt, identifier.trim(), password) },
                            ) {
                                Text(localizedString("Save"))
                            }
                            OutlinedButton(onClick = { onAnswerCredential(prompt, "") }) {
                                Text(localizedString("Cancel"))
                            }
                        }
                    } else {
                        var secret by remember(prompt.requestId) { mutableStateOf("") }
                        OutlinedTextField(
                            value = secret,
                            onValueChange = { secret = it },
                            label = { Text(if (isOtp) "One-time code" else "Value") },
                            visualTransformation = if (isOtp) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = if (isOtp) KeyboardType.Number else KeyboardType.Password,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = secret.isNotBlank(),
                                onClick = { onAnswerCredential(prompt, secret) },
                            ) {
                                Text(localizedString("Submit"))
                            }
                            OutlinedButton(onClick = { onAnswerCredential(prompt, "") }) {
                                Text(localizedString("Cancel"))
                            }
                        }
                    }
                }

                is HermesBlockingPrompt.DesktopTask -> {
                    Text(
                        "Waiting on Hermes Desktop (${prompt.method})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        localizedString("This step requires your desktop app to respond before the bot can continue."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
fun HermesConnectionOperationCard(
    operation: HermesConnectionOperation,
    onApproveTarget: (opId: String, targetName: String, env: Map<String, String>) -> Unit,
    onSkipTarget: (opId: String, targetName: String) -> Unit,
    onContinueWithout: (opId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                localizedString("Connection Setup Requested"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            operation.targets.forEach { target ->
                val envValues = remember(operation.opId, target.name) {
                    mutableStateMapOf<String, String>().apply {
                        target.requiredEnv.forEach { put(it.name, it.default.orEmpty()) }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${target.name} (${target.kind} · ${target.action})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    target.detail?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    target.instructions?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    target.requiredEnv.forEach { envField ->
                        OutlinedTextField(
                            value = envValues[envField.name].orEmpty(),
                            onValueChange = { envValues[envField.name] = it },
                            label = { Text(envField.prompt ?: envField.name) },
                            visualTransformation = if (envField.secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                    }
                    if (target.state == "pending") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    onApproveTarget(
                                        operation.opId,
                                        target.name,
                                        envValues.filterValues { it.isNotBlank() },
                                    )
                                },
                            ) {
                                Text(localizedString("Approve"))
                            }
                            OutlinedButton(onClick = { onSkipTarget(operation.opId, target.name) }) {
                                Text(localizedString("Skip"))
                            }
                        }
                    } else {
                        Text(
                            "Status: ${target.state}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { onContinueWithout(operation.opId) }) {
                    Text(localizedString("Continue without connecting"))
                }
            }
        }
    }
}

@Composable
fun HermesQueuedPromptsPanel(
    admissions: List<HermesPendingAdmission>,
    queueHeld: Boolean,
    onEdit: (admissionId: String, newText: String) -> Unit,
    onSteer: (admissionId: String) -> Unit,
    onCancel: (admissionId: String) -> Unit,
    onResumeQueue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val visible = admissions.filterNot { it.isHidden }
    if (visible.isEmpty() && !queueHeld) return
    var editing by remember { mutableStateOf<HermesPendingAdmission?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (queueHeld) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        localizedString("Queue paused after stopping"),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    TextButton(onClick = onResumeQueue) {
                        Text(localizedString("Resume Queue"))
                    }
                }
            }
        }
        visible.forEach { item ->
            Card(
                shape = RoundedCornerShape(10.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (item.steering) "Steering…" else "Queued",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            item.text,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (item.canEdit) {
                        TextButton(onClick = { editing = item }) { Text(localizedString("Edit")) }
                    }
                    if (item.canSteer && !item.steering) {
                        TextButton(onClick = { onSteer(item.admissionId) }) { Text(localizedString("Steer")) }
                    }
                    TextButton(onClick = { onCancel(item.admissionId) }) { Text(localizedString("Delete")) }
                }
            }
        }
    }

    editing?.let { target ->
        var editedText by remember(target.admissionId) { mutableStateOf(target.text) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(localizedString("Edit queued message")) },
            text = {
                OutlinedTextField(
                    value = editedText,
                    onValueChange = { editedText = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
            },
            confirmButton = {
                Button(
                    enabled = editedText.isNotBlank(),
                    onClick = {
                        onEdit(target.admissionId, editedText.trim())
                        editing = null
                    },
                ) {
                    Text(localizedString("Save"))
                }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text(localizedString("Cancel")) }
            },
        )
    }
}

@Composable
fun HermesHostNoticesBar(
    notices: List<HermesHostNotice>,
    modifier: Modifier = Modifier,
) {
    if (notices.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        notices.takeLast(3).forEach { notice ->
            val container = when (notice.level) {
                "error" -> MaterialTheme.colorScheme.errorContainer
                "warning" -> Color(0xFF4A3500)
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
            val content = when (notice.level) {
                "error" -> MaterialTheme.colorScheme.onErrorContainer
                "warning" -> Color(0xFFFFE082)
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = container,
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(notice.text, style = MaterialTheme.typography.bodySmall, color = content)
                    notice.detail?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = content.copy(alpha = 0.85f))
                    }
                }
            }
        }
    }
}

@Composable
fun HermesTurnOutcomeBanner(
    outcome: HermesTurnOutcome,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (outcome.status != "error" && outcome.warning.isNullOrBlank()) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                outcome.errorMessage ?: outcome.warning ?: "Turn ended with an error.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            outcome.resetsAt?.let {
                Text(
                    "Resets at: $it",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                )
            }
            outcome.billingUrl?.let {
                Text(
                    "Billing: $it",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            if (onRetry != null && outcome.status == "error") {
                OutlinedButton(
                    onClick = onRetry,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                ) {
                    Text(localizedString("Retry"))
                }
            }
        }
    }
}

@Composable
fun HermesSubagentsDialog(
    subagents: List<HermesSubagentInfo>,
    onLoadTail: suspend (String) -> String,
    onSteer: (String, String) -> Unit,
    onInterrupt: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    var tailText by remember { mutableStateOf("") }
    var steerInput by remember { mutableStateOf("") }

    LaunchedEffect(selectedId) {
        val id = selectedId ?: return@LaunchedEffect
        tailText = runCatching { onLoadTail(id) }.getOrElse { "Could not load worker output." }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delegated Workers (${subagents.size})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (subagents.isEmpty()) {
                    Text(localizedString("No active delegated workers."), style = MaterialTheme.typography.bodySmall)
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 260.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(subagents, key = { it.subagentId }) { worker ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selectedId == worker.subagentId) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                onClick = { selectedId = worker.subagentId },
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            worker.goal?.takeIf { it.isNotBlank() } ?: worker.subagentId,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            worker.status,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                    Text(
                                        listOfNotNull(
                                            worker.model,
                                            "${worker.toolCount} tools",
                                            worker.lastTool?.let { "last: $it" },
                                        ).joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (worker.status == "running") {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TextButton(onClick = { onInterrupt(worker.subagentId) }) {
                                                Text(localizedString("Stop"))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (selectedId != null) {
                        HorizontalDivider()
                        if (tailText.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp),
                            ) {
                                Text(
                                    tailText.takeLast(1200),
                                    modifier = Modifier.padding(8.dp),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = steerInput,
                                onValueChange = { steerInput = it },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text(localizedString("Steer worker…")) },
                                singleLine = true,
                            )
                            Button(
                                enabled = steerInput.isNotBlank(),
                                onClick = {
                                    val id = selectedId ?: return@Button
                                    onSteer(id, steerInput.trim())
                                    steerInput = ""
                                },
                            ) {
                                Text(localizedString("Steer"))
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
