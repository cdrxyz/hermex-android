package com.uzairansar.hermex.ui.panels

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.model.CronJob
import kotlin.math.max
import com.uzairansar.hermex.ui.localization.localizedString

enum class TasksAgendaFilter(val label: String) {
    ALL("All"),
    LIVE("Live"),
    PAUSED("Paused"),
    ERRORS("Errors"),
}

data class TasksAgendaBucket(
    val title: String,
    val jobs: List<CronJob>,
)

/**
 * Pure Tasks Agenda bucketing, filtering, and ANSI stripping for scheduled job run logs.
 */
object TasksAgendaPolicy {
    private val ANSI_ESCAPE_REGEX = Regex("""\u001B\[[0-9;]*[A-Za-z]""")

    fun stripAnsi(raw: String): String = raw.replace(ANSI_ESCAPE_REGEX, "")

    fun filterJobs(jobs: List<CronJob>, filter: TasksAgendaFilter): List<CronJob> =
        when (filter) {
            TasksAgendaFilter.ALL -> jobs
            TasksAgendaFilter.LIVE -> jobs.filter { it.enabled == true && it.lastStatus != "error" }
            TasksAgendaFilter.PAUSED -> jobs.filter { it.enabled == false }
            TasksAgendaFilter.ERRORS -> jobs.filter { it.lastStatus.equals("error", ignoreCase = true) || !it.lastError.isNullOrBlank() }
        }

    fun bucketize(jobs: List<CronJob>): List<TasksAgendaBucket> {
        val errors = jobs.filter { it.lastStatus.equals("error", ignoreCase = true) || !it.lastError.isNullOrBlank() }
        val errorIds = errors.mapNotNull { it.id }.toSet()
        val live = jobs.filter { it.enabled == true && it.id !in errorIds }
        val paused = jobs.filter { it.enabled == false && it.id !in errorIds }

        return buildList {
            if (errors.isNotEmpty()) add(TasksAgendaBucket("Needs Attention", errors))
            if (live.isNotEmpty()) add(TasksAgendaBucket("Upcoming", live))
            if (paused.isNotEmpty()) add(TasksAgendaBucket("Paused", paused))
        }
    }
}

data class UsageBarPoint(
    val label: String,
    val costUsd: Double,
    val totalTokens: Long,
)

/**
 * Interactive 24h / 7d / 30d Usage bar chart with tap-to-inspect scrub bar & Cost/Tokens mode toggle.
 */
@Composable
fun UsageInteractiveChartCard(
    points: List<UsageBarPoint>,
    modifier: Modifier = Modifier,
) {
    if (points.isEmpty()) return
    var showCost by remember { mutableStateOf(true) }
    var selectedIdx by remember(points.size) { mutableIntStateOf(points.lastIndex.coerceAtLeast(0)) }
    val clampedIdx = selectedIdx.coerceIn(0, points.lastIndex)
    val selected = points[clampedIdx]

    val maxVal = remember(points, showCost) {
        val raw = if (showCost) points.maxOf { it.costUsd } else points.maxOf { it.totalTokens.toDouble() }
        max(raw, 0.0001)
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        selected.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (showCost) {
                            String.format("$%.4f", selected.costUsd)
                        } else {
                            "${selected.totalTokens} tokens"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = showCost,
                        onClick = { showCost = true },
                        label = { Text(localizedString("Cost")) },
                    )
                    FilterChip(
                        selected = !showCost,
                        onClick = { showCost = false },
                        label = { Text(localizedString("Tokens")) },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().height(96.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                points.forEachIndexed { idx, pt ->
                    val value = if (showCost) pt.costUsd else pt.totalTokens.toDouble()
                    val ratio = (value / maxVal).toFloat().coerceIn(0.08f, 1f)
                    val isSelected = idx == clampedIdx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height((90f * ratio).dp)
                            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                            .background(
                                if (isSelected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                                },
                            )
                            .clickable { selectedIdx = idx },
                    )
                }
            }
        }
    }
}
