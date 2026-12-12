package com.uzairansar.hermex.ui.git

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.network.hermes.HermesGitClient
import com.uzairansar.hermex.core.network.hermes.HermesGitShipInfo
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.launch

enum class GitReviewScope(val label: String) {
    UNCOMMITTED("Uncommitted"),
    THIS_BRANCH("This Branch"),
}

data class GitLineReviewComment(
    val id: String,
    val filePath: String,
    val lineNumber: Int?,
    val lineSnippet: String,
    val comment: String,
)

/**
 * Policies for unified Git diff review:
 * - Smart auto-collapse for lockfiles and large diffs (> 400 lines)
 * - Batched line-comment prompt formatting
 */
object GitDiffReviewPolicy {
    const val AUTO_COLLAPSE_LINE_THRESHOLD = 400

    private val LOCKFILE_NAMES = setOf(
        "package-lock.json",
        "pnpm-lock.yaml",
        "yarn.lock",
        "cargo.lock",
        "podfile.lock",
        "poetry.lock",
        "uv.lock",
        "gradle.lockfile",
        "composer.lock",
        "gemfile.lock",
        "go.sum",
    )

    fun shouldAutoCollapse(path: String, totalChangedLines: Int): Boolean {
        val fileName = path.substringAfterLast('/').lowercase()
        if (fileName in LOCKFILE_NAMES) return true
        return totalChangedLines > AUTO_COLLAPSE_LINE_THRESHOLD
    }

    fun formatBatchReviewPrompt(comments: List<GitLineReviewComment>): String {
        if (comments.isEmpty()) return ""
        return buildString {
            appendLine("Please address these diff review comments:")
            appendLine()
            comments.forEachIndexed { idx, item ->
                val loc = item.lineNumber?.let { "${item.filePath}:$it" } ?: item.filePath
                appendLine("${idx + 1}. `$loc`")
                if (item.lineSnippet.isNotBlank()) {
                    appendLine("   > ${item.lineSnippet.trim().take(120)}")
                }
                appendLine("   ${item.comment.trim()}")
            }
        }.trim()
    }
}

@Composable
fun GitReviewScopeBar(
    scope: GitReviewScope,
    onSelectScope: (GitReviewScope) -> Unit,
    viewedCount: Int,
    totalCount: Int,
    canCreatePr: Boolean,
    onOpenCreatePr: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GitReviewScope.entries.forEach { option ->
                FilterChip(
                    selected = scope == option,
                    onClick = { onSelectScope(option) },
                    label = { Text(option.label) },
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (totalCount > 0) {
                Text(
                    "$viewedCount/$totalCount viewed",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (canCreatePr) {
                OutlinedButton(onClick = onOpenCreatePr) {
                    Text(localizedString("Create PR"))
                }
            }
        }
    }
}

@Composable
fun GitReviewCommentsBar(
    comments: List<GitLineReviewComment>,
    onCopyPrompt: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (comments.isEmpty()) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${comments.size} review comment${if (comments.size == 1) "" else "s"} staged",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onClear) { Text(localizedString("Clear")) }
                Button(onClick = { onCopyPrompt(GitDiffReviewPolicy.formatBatchReviewPrompt(comments)) }) {
                    Text(localizedString("Copy Review"))
                }
            }
        }
    }
}

@Composable
fun GitCreatePrDialog(
    cwd: String,
    branch: String,
    hermesGitClient: HermesGitClient,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var shipInfo by remember { mutableStateOf<HermesGitShipInfo?>(null) }
    var loading by remember { mutableStateOf(true) }
    var title by remember { mutableStateOf(branch.replace('-', ' ').replace('_', ' ')) }
    var body by remember { mutableStateOf("") }
    var baseBranch by remember { mutableStateOf("main") }
    var draft by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var createdUrl by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cwd) {
        loading = true
        runCatching { hermesGitClient.shipInfo(cwd) }
            .onSuccess { shipInfo = it }
            .onFailure { errorMessage = it.message }
        loading = false
    }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(localizedString("Create GitHub Pull Request")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else if (createdUrl != null) {
                    Text(localizedString("Pull Request created:"), style = MaterialTheme.typography.labelLarge)
                    Text(
                        createdUrl!!,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    shipInfo?.prUrl?.let { existing ->
                        Text(
                            "Existing PR #${shipInfo?.prNumber ?: ""}: $existing",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(localizedString("PR Title")) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = baseBranch,
                        onValueChange = { baseBranch = it },
                        label = { Text(localizedString("Base Branch")) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        label = { Text(localizedString("Description")) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(localizedString("Create as Draft PR"), style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = draft, onCheckedChange = { draft = it })
                    }
                    errorMessage?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            if (createdUrl != null) {
                Button(onClick = onDismiss) { Text(localizedString("Done")) }
            } else {
                Button(
                    enabled = !loading && !submitting && title.isNotBlank(),
                    onClick = {
                        submitting = true
                        errorMessage = null
                        scope.launch {
                            runCatching {
                                hermesGitClient.createPullRequest(
                                    cwd = cwd,
                                    title = title.trim(),
                                    body = body.trim(),
                                    base = baseBranch.trim().takeIf { it.isNotBlank() },
                                    draft = draft,
                                )
                            }.onSuccess { url ->
                                submitting = false
                                createdUrl = url
                            }.onFailure { err ->
                                submitting = false
                                errorMessage = err.message ?: "Could not create Pull Request."
                            }
                        }
                    },
                ) {
                    if (submitting) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(localizedString("Create PR"))
                    }
                }
            }
        },
        dismissButton = {
            if (createdUrl == null) {
                TextButton(enabled = !submitting, onClick = onDismiss) { Text(localizedString("Cancel")) }
            }
        },
    )
}
