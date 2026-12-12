package com.uzairansar.hermex.ui.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.model.WorkspaceEntry
import com.uzairansar.hermex.core.network.hermes.HermesWorkspaceClient
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.launch

/**
 * Per-workspace lazy tree expansion memory + two-tier fuzzy file search policy.
 * Mirrors iOS Workspace file tree & whole-workspace search (`complete.path`).
 */
object WorkspaceSearchPolicy {
    private val expandedByWorkspace = mutableMapOf<String, MutableSet<String>>()

    fun expandedFolders(workspaceKey: String): Set<String> =
        expandedByWorkspace[workspaceKey]?.toSet().orEmpty()

    fun toggleFolder(workspaceKey: String, relativePath: String): Set<String> {
        val set = expandedByWorkspace.getOrPut(workspaceKey) { linkedSetOf() }
        if (!set.add(relativePath)) {
            set.remove(relativePath)
        }
        return set.toSet()
    }

    /**
     * Subsequence / substring fuzzy match against currently loaded entries for instant tier-1 results.
     */
    fun localFuzzyFilter(entries: List<WorkspaceEntry>, query: String): List<WorkspaceEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return entries
        return entries.mapNotNull { entry ->
            val target = (entry.path ?: entry.name).orEmpty().lowercase()
            val score = fuzzyScore(target, q) ?: return@mapNotNull null
            entry to score
        }.sortedByDescending { it.second }.map { it.first }
    }

    internal fun fuzzyScore(candidate: String, query: String): Int? {
        if (candidate.contains(query)) {
            val fileName = candidate.substringAfterLast('/')
            return if (fileName.startsWith(query)) 200 else 120
        }
        var qi = 0
        var streak = 0
        var score = 0
        for (ch in candidate) {
            if (qi < query.length && ch == query[qi]) {
                qi++
                streak++
                score += 10 + streak * 2
            } else {
                streak = 0
            }
        }
        return if (qi == query.length) score else null
    }
}

@Composable
fun WorkspaceWholeSearchDialog(
    cwd: String,
    localEntries: List<WorkspaceEntry>,
    hermesWorkspaceClient: HermesWorkspaceClient?,
    onSelectRelativePath: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var serverMatches by remember { mutableStateOf<List<String>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }

    val localMatches = remember(query, localEntries) {
        WorkspaceSearchPolicy.localFuzzyFilter(localEntries, query).take(20)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Search Workspace Files")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text(localizedString("Filter or search all files…")) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    if (hermesWorkspaceClient != null) {
                        Button(
                            enabled = query.isNotBlank() && !searching,
                            onClick = {
                                searching = true
                                scope.launch {
                                    serverMatches = runCatching {
                                        hermesWorkspaceClient.searchWorkspaceFiles(cwd = cwd, query = query)
                                    }.getOrDefault(emptyList())
                                    searching = false
                                }
                            },
                        ) {
                            if (searching) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Text(localizedString("Deep"))
                            }
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (serverMatches.isNotEmpty()) {
                        item(key = "srv-hdr") {
                            Text(
                                localizedString("Whole Workspace"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        items(serverMatches, key = { "srv-$it" }) { relPath ->
                            Text(
                                text = relPath,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onSelectRelativePath(relPath)
                                        onDismiss()
                                    }
                                    .padding(vertical = 6.dp),
                            )
                        }
                        item(key = "div") { HorizontalDivider() }
                    }
                    items(localMatches, key = { "loc-${it.path ?: it.name}" }) { entry ->
                        val rel = entry.path ?: entry.name.orEmpty()
                        Text(
                            text = rel,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelectRelativePath(rel)
                                    onDismiss()
                                }
                                .padding(vertical = 6.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}
