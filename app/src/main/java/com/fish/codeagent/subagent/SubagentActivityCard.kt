package com.fish.codeagent.subagent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.StatusBadgeChip

@Composable
fun SubagentActivityCard(
    runs: List<SubagentRunSnapshot>,
    onClearCompleted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (runs.isEmpty()) return

    val runningRuns = remember(runs) { runs.filter { it.status == SubagentRunStatus.RUNNING } }
    val hasRunning = runningRuns.isNotEmpty()
    val latestRun = remember(runs, runningRuns) { runningRuns.lastOrNull() ?: runs.last() }
    var expanded by rememberSaveable { mutableStateOf(hasRunning) }
    LaunchedEffect(hasRunning) { if (hasRunning) expanded = true }

    Surface(
        color = if (hasRunning) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.50f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (hasRunning) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant,
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (hasRunning) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 1.8.dp)
                } else {
                    Icon(
                        imageVector = Icons.Default.Groups,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (hasRunning) "子代理执行中 (${runningRuns.size})" else "子代理记录 (${runs.size})",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        SubagentRolePill(latestRun.agentName, latestRun.readOnly)
                        Text(
                            text = "${latestRun.currentStep}/${latestRun.maxSteps} 步",
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val subtitle = when {
                        latestRun.status == SubagentRunStatus.RUNNING && !latestRun.activeTool.isNullOrBlank() ->
                            "${latestRun.description} · 正在调用 ${latestRun.activeTool}"
                        latestRun.status != SubagentRunStatus.RUNNING && latestRun.summary.isNotBlank() ->
                            "${latestRun.description} · ${latestRun.summary}"
                        else -> latestRun.description
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起子代理" else "展开子代理",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(start = 11.dp, end = 11.dp, bottom = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        runs.asReversed().forEach { run -> key(run.runId) { SubagentRunRow(run) } }
                    }
                    if (!hasRunning) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Text(
                                text = "清空子代理记录",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClearCompleted)
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubagentRunRow(run: SubagentRunSnapshot) {
    var showPreview by remember(run.runId) { mutableStateOf(false) }
    val hasPreview = run.transcriptPreview.isNotBlank() || run.summary.isNotBlank()

    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().clickable(enabled = hasPreview) { showPreview = !showPreview },
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SubagentStatusIcon(run.status)
                SubagentRolePill(run.agentName, run.readOnly)
                Text(
                    text = run.description,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${run.currentStep}/${run.maxSteps}",
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (hasPreview) {
                    Icon(
                        imageVector = if (showPreview) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val activeLabel = when {
                    run.status == SubagentRunStatus.RUNNING && !run.activeTool.isNullOrBlank() -> "工具：${run.activeTool}"
                    run.status == SubagentRunStatus.RUNNING -> "模型思考中..."
                    run.toolsUsed.isNotEmpty() -> "${run.status.displayName} · 工具：${run.toolsUsed.joinToString(", ")}"
                    else -> run.status.displayName
                }
                Text(
                    text = activeLabel,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                run.endedAt?.let { end ->
                    val durationSec = ((end - run.startedAt).coerceAtLeast(0L) / 100L) / 10.0
                    Text(
                        text = "${durationSec}s",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            AnimatedVisibility(visible = showPreview && hasPreview) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                        .padding(8.dp),
                ) {
                    Text(
                        text = run.transcriptPreview.ifBlank { run.summary },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 10,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SubagentStatusIcon(status: SubagentRunStatus) {
    if (status == SubagentRunStatus.RUNNING) {
        CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.6.dp)
        return
    }
    val (icon, tint) = when (status) {
        SubagentRunStatus.COMPLETED -> Icons.Default.CheckCircle to MaterialTheme.colorScheme.tertiary
        SubagentRunStatus.FAILED -> Icons.Default.ErrorOutline to MaterialTheme.colorScheme.error
        else -> Icons.Default.Cancel to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Icon(icon, contentDescription = status.displayName, tint = tint, modifier = Modifier.size(14.dp))
}

@Composable
internal fun SubagentRolePill(agentName: String, readOnly: Boolean) {
    val dark = isSystemInDarkTheme()
    val (bg, fg) = when {
        readOnly -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.primary
        dark -> Color(0xFF451A03) to Color(0xFFFCD34D)
        else -> Color(0xFFFEF3C7) to Color(0xFFB45309)
    }
    StatusBadgeChip(
        text = agentName,
        containerColor = bg,
        contentColor = fg,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.5.sp,
    )
}
